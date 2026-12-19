#!/usr/bin/env python3
"""Build book-disjoint, zero-leakage 7-archetype training, validation, and
Teacher Core datasets from clean crawled + existing Chinese web-novel corpora.

Outputs:
  - ml/data_cache/train.jsonl (~32,000 samples)
  - ml/data_cache/val.jsonl (~3,500 samples)
  - ml/data_cache/teacher_core.jsonl (4,000 hardest samples from train)
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from concurrent.futures import ProcessPoolExecutor
from dataclasses import dataclass
import hashlib
import json
import math
import os
from pathlib import Path
import random
import re
import sys
import time
from typing import Any
import zlib

import numpy as np
from sklearn.feature_extraction.text import TfidfVectorizer

# Allow running both as `python ml/data/build_dataset.py` and `python -m ml.data.build_dataset`
REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.data.crawl_extra_books import (  # noqa: E402
    canonicalize_author,
    load_author_aliases,
)
from ml.data.entity_desensitizer import (  # noqa: E402
    desensitize_chapter,
    extract_entities,
)

BGE_EVAL_DIR = Path(
    "/Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/bge_eval"
)
V6_EVAL_DIR = Path(
    "/Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/v6_live_eval"
)
EXTRA_BOOKS_PATH = REPO_ROOT / "ml/data_cache/extra_train_books.json"
OUT_DIR = REPO_ROOT / "ml/data_cache"

CHROME_LINE_RE = re.compile(
    r"(?i)(?:首发域名|天才一秒记住|一秒记住|请记住本书|请收藏本站|最新网址|最新地址|"
    r"本章未完[，,]?请翻页|点击下一页继续阅读|穿越小说推荐各位书友|"
    r"l\s*u\s*o\s*x\s*i\s*a|落[·\s]*霞[·^\s]*读[·\s]*书|"
    r"开\s*心\s*文\s*学|xbotaodz|2kk\.la|wxscs\.com|kk169\.la|sangshixs|"
    r"https?://|www\.)"
)
INLINE_CHROME_RE = re.compile(
    r"(?i)(?:\(\s*穿越小说\s*[^)]*\)|（\s*本章未完[^）]*）|\(\s*第\s*\d+\s*/\s*\d+\s*页\s*\)|"
    r"最新网址[:：]\s*\S+|开\s*心\s*文\s*学\s*[Ww]?)"
)

# 15 verified zero-FP Tier-1 site-tail / JS / URL / HTML / PUA / anti-censor regexes (r01-r15).
# Never match unanchored generic terms like 书屋, 猫扑, 起点, 纵横, or 红袖.
TIER1_LINE_DROP_RULES: dict[str, re.Pattern[str]] = {
    "r01_kk169_ctrl_line": re.compile(
        r"(?:^(?:如果您中途有事离开[，,]?\s*请按|CTRL\+D|键保存当前页面至收藏夹[，,]?以便以后接着观看[！!]?)$"
        r"|kk169\.(?:net|la|com))",
        re.I,
    ),
    "r15_site_tail_line": re.compile(
        r"^(?:更新最快的[^\s，。！？]{2,16}|求收藏求点击求推荐[^\n]{0,20}"
        r"|[（(]\s*新的一天[，,]?\s*求推荐[，,]?\s*求收藏\s*[）)]"
        r"|全部章节\s+(?=第[零〇一二三四五六七八九十百千万\d]+章))$",
    ),
}

TIER1_INLINE_RULES: list[tuple[str, re.Pattern[str], str]] = [
    (
        "r01_kk169_ctrl_inline",
        re.compile(
            r"(?i)(?:如果您中途有事离开[，,]?\s*请按\s*CTRL\+D\s*键保存当前页面至收藏夹[，,]?(?:以便以后接着观看[！!]?)?"
            r"|如果您中途有事离开[，,]?\s*请按"
            r"|(?<![A-Za-z0-9])CTRL\+D(?![A-Za-z0-9])"
            r"|键保存当前页面至收藏夹[，,]?\s*以便以后接着观看[！!]?"
            r"|kk169\.(?:net|la|com))"
        ),
        "",
    ),
    ("r02_js_call", re.compile(r"(?i)\b(?:zj_bktj|readx)\s*\(\s*\)\s*;?\s*"), ""),
    (
        "r03_maopu_zh",
        re.compile(
            r"(?i)(?:百度搜索阅读最新最全的\s*猫扑中文"
            r"|更新快无弹窗纯文字猫扑中文"
            r"|[(（]\s*猫扑中文\s*[)）](?:\s*[(（]\s*[)）])?\s*(?:恋上你\d+[，,][^。！？!\n]{1,25}最新章节[！!]?\s*)?"
            r"|猫扑中文网?"
            r"|(?:[\^_~〒▽\-]{2,}\s*)?猫扑中文\s*$)"
        ),
        "",
    ),
    (
        "r04_gaosu_shoufa",
        re.compile(
            r"(?:高速文字首发[，,]?\s*本站域名[^\s_。！？]{0,20}_"
            r"(?:第[一二三四五六七八九十\d]+更送上[，,]?\s*还有更[。.]?|今天[一二三四五六七八九十\d]+更[，,]?\s*先送上第[一二三四五六七八九十\d]+更[。.]?)?"
            r"|高速文字首发"
            r"|^本首发[。.]?$"
            r"|(?<=[。！？])首发(?=[”\"」』]?$)"
            r"|//\s*看最新章节\s*//)"
        ),
        "",
    ),
    (
        "r05_ziwu_shuwu",
        re.compile(
            r"(?i)子午书屋(?:\s*[a-zａ-ｚ0-9０-９\s_\.\*#·。．]{3,32}(?:com|org|net|cn|ｃｏｍ|ｏｒｇ|ｎｅｔ)?)?"
        ),
        "",
    ),
    (
        "r06_obfuscated_url",
        re.compile(
            r"(?i)(?:w\s*/\s*w\s*/\s*w\s*[.。·][⑴-⑿\d a-z]{2,15}\.(?:com|net|cn|cc|org)"
            r"|[a-zａ-ｚ0-9\uff10-\uff19\u2474-\u249b/]{2,}\s*[._*#·。．]\s*"
            r"(?:81zw|258zw|weilishi|ziwushuwu|biquge|xbiquge|wxscs|2kk|kk169|sangshixs|xbotaodz|luoxiadushu)\S*"
            r"|\.(?:81ZW|258ZW)\."
            r"|\b(?:we\s*ilishi|ziwu\s*shuwu)\s*[._*#·。．]\s*(?:org|com|ｏｒｇ|ｃｏｍ)\b"
            r"|(?<![a-zA-Z0-9_])(?:[a-zａ-ｚ0-9\uff10-\uff19\u2474-\u249b]{2,}\s*[._*#·。．]\s*){1,3}"
            r"(?:com|net|org|la|cc|info|ｃｏｍ|ｎｅｔ|ｏｒｇ)\b"
            r"|[(（]\s*83中文网\s*\.?\s*[)）]"
            r"|[\[\【]\s*记住网址\s*\.?\s*三五中文网\s*[\]\】]"
            r"|[(（]\s*纯文字站\s*[)）]"
            r"|レ思路客レ"
            r"|(?<=[。！？…”」』])顶点小说$"
            r"|[。.]?(?:顶点)?手机版(?:更新最快)?网址[:：]\s*$"
            r"|^https?:\s*$"
            r"|^最快更新[，,]?\s*无弹窗阅读请[。.]?$"
            r"|^为了方便下次访问[，,]?\s*请牢记[，,]?\s*您的支持是我们最大的动力[。.]?$"
            r"|^欢迎广大书友光临阅读[，,]?\s*最新、最快、最火的连载作品尽在[！!]?$"
            r"|^先定个小目标[，,]?\s*比如1秒记住[:：]\s*书客居\s*$"
            r"|[，,]?如欲知后事如何[，,]?\s*请登陆[^，。\n]{1,15}[，,]?\s*章节更多[，,]?\s*支持作者[，,]?\s*支持正版阅读[！!]?)"
        ),
        "",
    ),
    (
        "r07_anticensor_split",
        re.compile(r"(?:更\s*[\]］】]\s*新[。.]?|全\s*[\]］】]\s*文\s*字\s*[ｏoO]?)"),
        "",
    ),
    (
        "r08_html_tags",
        re.compile(
            r"(?i)(?:</?(?:br|p|div|span|font|strong|em|b|i|u|a|h[1-6]|script|style|ins|center|table|tr|td|li|ul|ol|img|hr)\b[^>]*\/?>"
            r"|\?BR>"
            r"|(?:\[bkid=\d+,bknae=《[^》]{1,30}》\])+"
            r"|\?spanhref=\"tag\.php[^\"]*\"onclick=\"tagshow\(event\)\"class=\"t_tag\">"
            r"|netbsp;|&nbsp;)"
        ),
        "",
    ),
    (
        "r09_end_marker",
        re.compile(
            r"(?:[（(]\s*(?:未完待续|本章完)[。.！!]*\s*[）)]>?|\(\s*\)v$|\(\s*\)(?=\s*[\u4e00-\u9fff“]))"
        ),
        "",
    ),
    ("r10_xuan1", re.compile(r"【\s*(?:选\s*\d+\s*最多|得票最多的是)[^】\n]{1,60}】"), ""),
    ("r11_bom", re.compile(r"[\ufeff\u200b-\u200f\u202a-\u202e\u00ad\ufffe]+"), ""),
    ("r12_pua_ws", re.compile(r"[\ue4c6\ue5e5]+"), " "),
    ("r12_pua_comma", re.compile(r"\ue01a"), "，"),
    ("r12_pua_colon", re.compile(r"\ue019"), "："),
    ("r12_pua", re.compile(r"[\ue000-\uf8ff]+"), ""),
    ("r13_yinwei_suoyi", re.compile(r"[∵∴]+"), ""),
    ("r14_single_cjk_bracket", re.compile(r"[『〖]([\u4e00-\u9fff])[』〗]"), r"\1"),
    ("r15_kk169_prefix", re.compile(r"^全部章节\s+(?=第[零〇一二三四五六七八九十百千万\d]+章)"), ""),
]

TIER1_REGEX_MAP: dict[str, re.Pattern[str]] = {
    "r01": TIER1_INLINE_RULES[0][1],
    "r02": TIER1_INLINE_RULES[1][1],
    "r03": TIER1_INLINE_RULES[2][1],
    "r04": TIER1_INLINE_RULES[3][1],
    "r05": TIER1_INLINE_RULES[4][1],
    "r06": TIER1_INLINE_RULES[5][1],
    "r07": TIER1_INLINE_RULES[6][1],
    "r08": TIER1_INLINE_RULES[7][1],
    "r09": TIER1_INLINE_RULES[8][1],
    "r10": TIER1_INLINE_RULES[9][1],
    "r11": TIER1_INLINE_RULES[10][1],
    "r12": TIER1_INLINE_RULES[14][1],
    "r13": TIER1_INLINE_RULES[15][1],
    "r14": TIER1_INLINE_RULES[16][1],
    "r15": TIER1_LINE_DROP_RULES["r15_site_tail_line"],
}

HEADER_APPEAL_LINE_RE = re.compile(
    r"^(?:[，,、\s]*(?:推荐收藏支持老鱼|需要大家的推荐和收藏|求收藏求推荐|求推荐[，,。]?\s*求收藏)[^\n]{0,24}$"
    r"|[―—\-=*·]{4,}\s*正文如下[:：]?\s*[―—\-=*·]*$)"
)
HEADER_APPEAL_INLINE_RE = re.compile(
    r"【[^】]*(?:求推荐|求收藏|求月票)[^】]*】"
    r"|【[^】\n]*新书期急需点击[^】\n]*】"
    r"|需要大家的推荐和收藏】"
    r"|求推荐[，,。]?\s*求收藏[！!。]?"
)
EMPTY_WRAPPER_RE = re.compile(r"^[()（）\[\]【】\s]+$")
SENT_CHUNK_RE = re.compile(r".*?(?:[。！？…]+[”’」』）)]*|\n+|$)")

GENRE_LIST = [
    "xianxia",
    "eastern_fantasy",
    "western_fantasy",
    "scifi",
    "urban",
    "urban_supernatural",
    "modern_romance",
    "ancient_romance",
    "historical",
    "mystery_horror",
    "game_esports",
    "wuxia",
    "light_novel",
    "military_spy",
]
GENRE_TO_ID = {g: i for i, g in enumerate(GENRE_LIST)}

ARCHETYPE_RATIOS = [
    ("CLEAN_CONTIGUOUS", 0.25),
    ("CLEAN_POV_CUTAWAY", 0.15),
    ("WHOLE_FOREIGN_CROSS_GENRE", 0.075),
    ("WHOLE_FOREIGN_SAME_GENRE", 0.075),
    ("WHOLE_FOREIGN_SAME_AUTHOR", 0.08),
    ("MID_CHAPTER_SPLICE", 0.18),
    ("VIP_FRAGMENT_SOUP", 0.12),
    ("NON_STORY_AND_STUB", 0.07),
]

TEACHER_CORE_QUOTAS = {
    "CLEAN_POV_CUTAWAY": 800,
    "MID_CHAPTER_SPLICE": 900,
    "VIP_FRAGMENT_SOUP": 650,
    "WHOLE_FOREIGN_SAME_AUTHOR": 550,
    "WHOLE_FOREIGN_SAME_GENRE": 500,
    "CLEAN_CONTIGUOUS": 350,
    "WHOLE_FOREIGN_CROSS_GENRE": 100,
    "NON_STORY_AND_STUB": 150,
}


@dataclass
class CleanChapter:
    index: int
    title: str
    text: str
    paragraphs: list[str]
    sentences: list[str]


@dataclass
class CleanBook:
    book_id: int
    title: str
    norm_title: str
    author: str
    author_key: str
    author_id: int
    genre: str
    genre_id: int
    source: str
    chapters: list[CleanChapter]
    anchor_cast: set[str]
    pov_candidates: list[tuple[int, float]]  # (ch_pos, hardness_score)
    wide_span_positions: list[int]


def normalize_title(title: str) -> str:
    s = re.sub(r"[（(].*", "", str(title or "")).strip()
    return s.replace("《", "").replace("》", "").strip()


def normalize_author(author: str) -> str:
    return canonicalize_author(author)


def load_frozen_test_titles() -> dict[str, set[str]]:
    """Return mapping of frozen test set file -> normalized title set."""
    frozen_map: dict[str, set[str]] = {}

    for p in (
        BGE_EVAL_DIR / "corpus_holdout_100.json",
        BGE_EVAL_DIR / "corpus_widespan_40.json",
    ):
        data = json.loads(p.read_text(encoding="utf-8"))
        frozen_map[p.name] = {
            normalize_title(b.get("title") or b.get("bookName") or "")
            for b in data.get("books", [])
            if normalize_title(b.get("title") or b.get("bookName") or "")
        }

    kw_path = V6_EVAL_DIR / "kouwen_real_full_tail.json"
    kw_data = json.loads(kw_path.read_text(encoding="utf-8"))
    frozen_map[kw_path.name] = {normalize_title(kw_data.get("title", ""))} - {""}

    rp_path = V6_EVAL_DIR / "real_pirate_samples.json"
    rp_data = json.loads(rp_path.read_text(encoding="utf-8"))
    rp_titles = set()
    for k in ("controls", "livePirateBooks"):
        for b in rp_data.get(k, []):
            nt = normalize_title(b.get("bookName") or b.get("title") or "")
            if nt:
                rp_titles.add(nt)
    frozen_map[rp_path.name] = rp_titles
    return frozen_map


def clean_paragraph_line(raw_line: str) -> str:
    """Clean one raw line using chrome rules, Tier-1 regexes r01-r15, and header-appeal filters."""
    line = re.sub(r"\s+", " ", str(raw_line or "")).strip()
    if not line:
        return ""
    if CHROME_LINE_RE.search(line) or HEADER_APPEAL_LINE_RE.search(line):
        return ""
    for rx in TIER1_LINE_DROP_RULES.values():
        if rx.search(line):
            return ""
    line = INLINE_CHROME_RE.sub("", line)
    for _name, rx, repl in TIER1_INLINE_RULES:
        line = rx.sub(repl, line)
    line = HEADER_APPEAL_INLINE_RE.sub("", line)
    line = re.sub(r"\s+", " ", line).strip()
    if not line or EMPTY_WRAPPER_RE.match(line):
        return ""
    if CHROME_LINE_RE.search(line) or HEADER_APPEAL_LINE_RE.search(line):
        return ""
    for rx in TIER1_LINE_DROP_RULES.values():
        if rx.search(line):
            return ""
    return line


def _split_sentences(text: str) -> list[str]:
    """Split text into sentences while keeping closing quotes/brackets attached and quote pairs intact."""
    chunks: list[str] = []
    buf = ""
    quote_depth = 0
    for m in SENT_CHUNK_RE.finditer(text):
        part = m.group(0)
        if not part:
            continue
        buf += part
        quote_depth += part.count("“") - part.count("”")
        quote_depth += part.count("「") - part.count("」")
        quote_depth += part.count("『") - part.count("』")
        quote_depth = max(0, quote_depth)
        if quote_depth == 0:
            s = buf.strip()
            if s:
                chunks.append(s)
            buf = ""
    if buf.strip():
        chunks.append(buf.strip())
    return chunks


def split_clean_paragraphs(text: str) -> list[str]:
    lines: list[str] = []
    for raw_line in text.splitlines():
        line = clean_paragraph_line(raw_line)
        if line:
            lines.append(line)

    # If a chapter has few long paragraphs (< 8), split long paragraphs at sentence boundaries
    if 0 < len(lines) < 8:
        expanded: list[str] = []
        for para in lines:
            if len(para) <= 180:
                expanded.append(para)
                continue
            sents = _split_sentences(para)
            buf = ""
            for s in sents:
                if len(buf) + len(s) <= 170:
                    buf = (buf + s) if buf else s
                else:
                    if buf:
                        expanded.append(buf)
                    buf = s
            if buf:
                expanded.append(buf)
        lines = expanded
    return lines


def extract_sentences(paragraphs: list[str]) -> list[str]:
    out: list[str] = []
    for p in paragraphs:
        for s in _split_sentences(p):
            s = s.strip()
            if len(s) >= 6 and s.count("“") == s.count("”"):
                out.append(s)
    return out


def window_paragraphs(
    paras: list[str],
    rng: random.Random,
    max_paras: int = 34,
    prefer_start: bool = False,
    min_paras: int | None = None,
) -> list[str]:
    target = rng.randint(min_paras, max_paras) if min_paras is not None else max_paras
    if len(paras) <= target:
        return list(paras)
    if prefer_start or rng.random() < 0.70:
        return list(paras[:target])
    start = rng.randint(0, len(paras) - target)
    return list(paras[start : start + target])


def _winnow_shingles(text: str, k: int = 24, w: int = 32, max_chars: int = 1500) -> set[str]:
    """Shift-invariant O(N) winnowing fingerprints for chapter/book duplicate detection."""
    from collections import deque

    comp = re.sub(r"[^\u4e00-\u9fffa-zA-Z0-9]", "", text[:max_chars])
    if len(comp) < k:
        return set()
    n = len(comp) - k + 1
    hashes = [zlib.crc32(comp[i : i + k].encode("utf-8")) for i in range(n)]
    if n <= w:
        m_idx = min(range(n), key=hashes.__getitem__)
        return {comp[m_idx : m_idx + k]}
    out: set[str] = set()
    dq: deque[int] = deque()
    for i, h in enumerate(hashes):
        while dq and hashes[dq[-1]] >= h:
            dq.pop()
        dq.append(i)
        if dq[0] <= i - w:
            dq.popleft()
        if i >= w - 1:
            idx = dq[0]
            out.add(comp[idx : idx + k])
    return out


def load_and_merge_books(frozen_all: set[str]) -> list[CleanBook]:
    """Load extra_train_books + corpus_200 + corpus_multigenre + corpus, deduplicating
    and strictly excluding all frozen test sets."""
    aliases_cfg = load_author_aliases()
    title_overrides = {
        normalize_title(k): str(v)
        for k, v in aliases_cfg.get("title_author_overrides", {}).items()
    }
    quarantined_whole_titles: set[str] = {
        normalize_title(entry.get("title", ""))
        for entry in aliases_cfg.get("quarantined_whole_books", [])
        if normalize_title(entry.get("title", ""))
    }
    quarantined_ch_by_title: dict[str, tuple[set[int], list[str]]] = {}
    for entry in aliases_cfg.get("quarantined_chapters", []):
        q_nt = normalize_title(entry.get("title", ""))
        if not q_nt:
            continue
        idx_set, pats = quarantined_ch_by_title.setdefault(q_nt, (set(), []))
        idx_set.update(int(x) for x in entry.get("chapter_indexes", []))
        pats.extend(str(p) for p in entry.get("patterns", []) if p)

    alias_genre_list = [str(g) for g in aliases_cfg.get("genre_list", GENRE_LIST)]
    author_fixes_by_title: dict[str, str] = {}
    genre_fixes_by_title: dict[str, str] = {}
    for fx in aliases_cfg.get("book_metadata_fixes", []):
        fx_nt = normalize_title(fx.get("title", ""))
        if not fx_nt:
            continue
        true_author = str(fx.get("true_author", "")).strip()
        if true_author:
            author_fixes_by_title[fx_nt] = true_author
        if "new_genre_id" in fx and fx["new_genre_id"] is not None:
            new_gid = int(fx["new_genre_id"])
            if not (0 <= new_gid < len(alias_genre_list)):
                raise ValueError(
                    f"Out-of-range new_genre_id={new_gid} in book_metadata_fixes for {fx_nt!r}"
                )
            genre_fixes_by_title[fx_nt] = alias_genre_list[new_gid]

    sources: list[tuple[str, Path]] = [
        ("extra_train_books", EXTRA_BOOKS_PATH),
        ("corpus_200", BGE_EVAL_DIR / "corpus_200.json"),
        ("corpus_multigenre", BGE_EVAL_DIR / "corpus_multigenre.json"),
        ("corpus", BGE_EVAL_DIR / "corpus.json"),
    ]

    raw_records: list[tuple[str, dict]] = []
    for tag, path in sources:
        if not path.is_file():
            print(f"[warn] optional corpus missing: {path}")
            continue
        data = json.loads(path.read_text(encoding="utf-8"))
        for b in data.get("books", []):
            raw_records.append((tag, b))

    seen_titles: set[str] = set()
    seen_hashes: set[str] = set()
    seen_book_shingles: dict[str, str] = {}
    kept_raw: list[dict] = []
    excluded_frozen: list[str] = []
    excluded_quarantined_books: list[str] = []
    dropped_quarantined_chapters = 0

    for _tag, b in raw_records:
        title = str(b.get("title", "")).strip()
        nt = normalize_title(title)
        if not nt:
            continue
        if nt in frozen_all:
            excluded_frozen.append(nt)
            continue
        if nt in quarantined_whole_titles:
            excluded_quarantined_books.append(nt)
            continue
        if nt in seen_titles:
            continue

        clean_chs: list[CleanChapter] = []
        seen_ch_sigs: set[str] = set()
        seen_ch_shingles: list[set[str]] = []
        q_ch_indexes, q_ch_patterns = quarantined_ch_by_title.get(nt, (set(), []))
        for pos, ch in enumerate(sorted(b.get("chapters", []), key=lambda c: int(c.get("index", 0)))):
            ch_idx = int(ch.get("index", pos))
            ch_title = str(ch.get("title", "")).strip()
            ch_text = str(ch.get("text", "")).strip()
            if ch_idx in q_ch_indexes:
                dropped_quarantined_chapters += 1
                continue
            if q_ch_patterns:
                ch_haystack = f"{ch_title}\n{ch_text}"
                if any(pat in ch_haystack for pat in q_ch_patterns):
                    dropped_quarantined_chapters += 1
                    continue
            if len(ch_text) < 420 or "\ufffd" in ch_text:
                continue
            paras = split_clean_paragraphs(ch_text)
            if len(paras) < 6:
                continue
            joined = "\n".join(paras)
            if len(joined) < 400:
                continue
            sig = re.sub(r"[^\u4e00-\u9fffa-zA-Z0-9]", "", joined)[:220]
            if sig in seen_ch_sigs:
                continue
            ch_sh = _winnow_shingles(joined)
            if ch_sh and any(
                (len(ch_sh & prev_sh) >= 6 and len(ch_sh & prev_sh) / min(len(ch_sh), len(prev_sh)) >= 0.45)
                for prev_sh in seen_ch_shingles
            ):
                continue
            seen_ch_sigs.add(sig)
            if ch_sh:
                seen_ch_shingles.append(ch_sh)
            clean_chs.append(
                CleanChapter(
                    index=int(ch.get("index", pos)),
                    title=ch_title,
                    text=joined,
                    paragraphs=paras,
                    sentences=extract_sentences(paras),
                )
            )
        if len(clean_chs) < 10:
            continue

        head_compact = "".join(re.sub(r"\s+", "", c.text[:400]) for c in clean_chs[:3])
        h = hashlib.md5(head_compact.encode("utf-8")).hexdigest()
        if h in seen_hashes:
            continue

        book_sh: set[str] = set()
        for c in clean_chs[:8]:
            book_sh |= _winnow_shingles(c.text, max_chars=1200)
        sh_hits = Counter(seen_book_shingles[s] for s in book_sh if s in seen_book_shingles)
        top_dup = sh_hits.most_common(1)
        if top_dup and top_dup[0][1] >= 8:
            print(f"[dedup-book] skipping {title!r} (duplicate shingles with {top_dup[0][0]!r})")
            continue

        raw_author = author_fixes_by_title.get(nt, title_overrides.get(nt, b.get("author", "")))
        canon_author = canonicalize_author(raw_author, aliases_cfg)
        if not canon_author:
            raise ValueError(
                f"Empty canonical author for book {title!r} (raw_author={raw_author!r})"
            )
        if canon_author.lower() == nt.lower():
            raise ValueError(
                f"Corrupt author metadata: canonical author equals norm_title for {title!r}: {canon_author!r}"
            )

        raw_genre = str(b.get("genre", "unknown")).strip() or "unknown"
        fixed_genre = genre_fixes_by_title.get(nt, raw_genre)

        seen_titles.add(nt)
        seen_hashes.add(h)
        for s in book_sh:
            seen_book_shingles.setdefault(s, nt)
        kept_raw.append(
            {
                "title": title,
                "norm_title": nt,
                "author": canon_author,
                "genre": fixed_genre,
                "source": str(b.get("source", "")).strip(),
                "chapters": clean_chs,
            }
        )

    print(
        f"CORPUS_MERGED unique_clean_books={len(kept_raw)} excluded_frozen_hits={len(set(excluded_frozen))} "
        f"excluded_quarantined_books={len(set(excluded_quarantined_books))} "
        f"dropped_quarantined_chapters={dropped_quarantined_chapters}"
    )

    # Assign deterministic IDs and pre-mine anchor casts, POV cutaways, and wide-span chapters
    kept_raw.sort(key=lambda r: (r["genre"], r["norm_title"]))
    author_to_id: dict[str, int] = {}
    books: list[CleanBook] = []

    for book_id, rec in enumerate(kept_raw):
        auth = canonicalize_author(rec["author"], aliases_cfg)
        if not auth:
            raise ValueError(f"Empty canonical author for book {rec['title']!r}")
        if auth.lower() == rec["norm_title"].lower():
            raise ValueError(
                f"Corrupt author metadata: canonical author equals norm_title for {rec['title']!r}: {auth!r}"
            )
        auth_key = auth.lower()
        if auth_key not in author_to_id:
            author_to_id[auth_key] = len(author_to_id)
        genre = rec["genre"]
        if genre not in GENRE_TO_ID:
            GENRE_TO_ID[genre] = len(GENRE_TO_ID)
            GENRE_LIST.append(genre)

        chs: list[CleanChapter] = rec["chapters"]
        early_refs = [c.text[:1800] for c in chs[: min(5, len(chs))]]
        anchor_cat = extract_entities(early_refs)
        anchor_cast = set(anchor_cat.persons)

        # Mine real low-cast-overlap chapters for CLEAN_POV_CUTAWAY
        pov_scored: list[tuple[int, int, int, float]] = []
        for pos, ch in enumerate(chs):
            own_hits = sum(ch.text.count(p) for p in anchor_cast)
            if pos < 5 and len(chs) > 8:
                # Prefer later/non-first chapters if possible, but keep low-overlap ones
                pass
            ch_cat = extract_entities([ch.text[:2200]])
            foreign_pers = len(set(ch_cat.persons) - anchor_cast)
            # Hardness higher when anchor cast hits are low and new characters appear
            hardness = (
                1.0 / (1.0 + own_hits)
                + 0.15 * min(4, foreign_pers)
                + 0.1 * (abs(ch.index - chs[0].index) >= 20)
            )
            pov_scored.append((own_hits, -foreign_pers, pos, hardness))

        # Keep chapters with <=1 anchor cast hits or bottom 30% of book's cast hits
        pov_scored.sort(key=lambda t: (t[0], 0 if t[2] >= 4 else 1, t[1], -t[2]))
        top_k = max(2, min(6, len(chs) // 3))
        pov_candidates: list[tuple[int, float]] = []
        for own_hits, _neg_fp, pos, hardness in pov_scored[:top_k]:
            pov_candidates.append((pos, hardness))
        if not pov_candidates:
            pov_candidates = [(len(chs) - 1, 0.5)]

        # Identify wide-span chapters (index gap >= 15 from chs[3])
        ref_idx = chs[min(3, len(chs) - 1)].index
        wide_pos = [
            pos for pos, ch in enumerate(chs) if pos >= 5 and (ch.index - ref_idx) >= 15
        ]

        books.append(
            CleanBook(
                book_id=book_id,
                title=rec["title"],
                norm_title=rec["norm_title"],
                author=auth,
                author_key=auth_key,
                author_id=author_to_id[auth_key],
                genre=genre,
                genre_id=GENRE_TO_ID[genre],
                source=rec["source"],
                chapters=chs,
                anchor_cast=anchor_cast,
                pov_candidates=pov_candidates,
                wide_span_positions=wide_pos,
            )
        )
    for pair in aliases_cfg.get("do_not_merge_pairs", ()):
        ca = canonicalize_author(str(pair[0]), aliases_cfg).lower()
        cb = canonicalize_author(str(pair[1]), aliases_cfg).lower()
        if ca in author_to_id and cb in author_to_id and author_to_id[ca] == author_to_id[cb]:
            raise ValueError(f"do_not_merge_pairs collision on author_id: {pair!r}")
    return books


def split_train_val_books(
    books: list[CleanBook],
    val_ratio: float = 0.15,
    seed: int = 20261215,
) -> tuple[list[CleanBook], list[CleanBook]]:
    """Split books 85% train / 15% val stratified by genre and author-group.

    Keeping entire author groups together guarantees:
      1. Strict zero book overlap between train and val.
      2. Strict zero author overlap between train and val.
      3. Multi-book same-author pairs exist inside BOTH train and val.
    """
    rng = random.Random(seed)
    by_author: dict[str, list[CleanBook]] = defaultdict(list)
    for b in books:
        by_author[b.author_key].append(b)

    multi_groups: list[tuple[str, list[CleanBook]]] = []
    single_groups: list[tuple[str, list[CleanBook]]] = []
    for ak, grp in sorted(by_author.items()):
        if len(grp) >= 2:
            multi_groups.append((ak, grp))
        else:
            for b in grp:
                single_groups.append((f"{ak}__{b.book_id}", [b]))

    # Stratify multi-book author groups by primary genre (smallest groups first or balanced)
    multi_by_genre: dict[str, list[list[CleanBook]]] = defaultdict(list)
    for _ak, grp in multi_groups:
        top_genre = Counter(b.genre for b in grp).most_common(1)[0][0]
        multi_by_genre[top_genre].append(grp)

    val_books: list[CleanBook] = []
    train_books: list[CleanBook] = []

    target_val_books = int(round(len(books) * val_ratio))
    target_val_multi_books = int(round(sum(len(g[1]) for g in multi_groups) * val_ratio))

    # Pick ~15% of multi-book groups across different genres for val (prefer 2-3 book groups)
    multi_pool: list[tuple[str, list[CleanBook]]] = []
    for g, grps in sorted(multi_by_genre.items()):
        rng.shuffle(grps)
        for grp in grps:
            multi_pool.append((g, grp))
    # Sort so different genres are interleaved and 2-3 book authors appear early
    multi_pool.sort(key=lambda item: (len(item[1]), rng.random()))

    val_multi_genres_used: set[str] = set()
    val_multi_count = 0
    val_multi_authors: set[str] = set()
    # First pass: 1 multi-book author per genre until ~target_val_multi_books
    for g, grp in multi_pool:
        if val_multi_count >= target_val_multi_books:
            break
        if g in val_multi_genres_used:
            continue
        if val_multi_count + len(grp) <= target_val_multi_books + 2:
            val_books.extend(grp)
            val_multi_genres_used.add(g)
            val_multi_count += len(grp)
            val_multi_authors.add(grp[0].author_key)
    for _g, grp in multi_pool:
        ak = grp[0].author_key
        if ak in val_multi_authors:
            continue
        if val_multi_count < target_val_multi_books and val_multi_count + len(grp) <= target_val_multi_books + 1:
            val_books.extend(grp)
            val_multi_count += len(grp)
            val_multi_authors.add(ak)
        else:
            train_books.extend(grp)

    # Now stratify single-book authors by genre to hit target_val_books cleanly
    singles_by_genre: dict[str, list[CleanBook]] = defaultdict(list)
    for _k, grp in single_groups:
        singles_by_genre[grp[0].genre].append(grp[0])

    genre_val_deficit = {}
    for g in GENRE_LIST:
        total_g = sum(1 for b in books if b.genre == g)
        already_val_g = sum(1 for b in val_books if b.genre == g)
        desired_val_g = max(0, round(total_g * val_ratio) - already_val_g)
        genre_val_deficit[g] = desired_val_g

    remaining_singles: list[CleanBook] = []
    for g, sbooks in sorted(singles_by_genre.items()):
        rng.shuffle(sbooks)
        take = min(len(sbooks), genre_val_deficit.get(g, 0))
        if len(val_books) + take > target_val_books:
            take = max(0, target_val_books - len(val_books))
        val_books.extend(sbooks[:take])
        remaining_singles.extend(sbooks[take:])

    rng.shuffle(remaining_singles)
    while len(val_books) < target_val_books and remaining_singles:
        val_books.append(remaining_singles.pop())
    train_books.extend(remaining_singles)

    # Strict assertions
    train_titles = {b.norm_title for b in train_books}
    val_titles = {b.norm_title for b in val_books}
    assert not (train_titles & val_titles), "Train/val book overlap!"

    train_authors = {b.author_key for b in train_books}
    val_authors = {b.author_key for b in val_books}
    assert not (train_authors & val_authors), (
        f"Train/val author leakage: {train_authors & val_authors}"
    )

    return train_books, val_books


class SplitDonorIndex:
    """Precomputed donor lookup tables strictly scoped to one split (train OR val)."""

    def __init__(self, split_books: list[CleanBook]) -> None:
        self.books = split_books
        self.by_id = {b.book_id: b for b in split_books}
        self.by_genre: dict[str, list[CleanBook]] = defaultdict(list)
        self.by_author: dict[str, list[CleanBook]] = defaultdict(list)
        for b in split_books:
            self.by_genre[b.genre].append(b)
            self.by_author[b.author_key].append(b)

        self.same_author_partners: dict[int, list[CleanBook]] = {}
        for b in split_books:
            partners = [o for o in self.by_author[b.author_key] if o.book_id != b.book_id]
            self.same_author_partners[b.book_id] = partners

        self.books_with_author_pair = [
            b for b in split_books if self.same_author_partners[b.book_id]
        ]

        # Compute char 2-3gram TF-IDF cosine matrix inside split for hardest same/cross-genre matching
        docs = ["\n".join(c.text[:1500] for c in b.chapters[:6]) for b in split_books]
        vec = TfidfVectorizer(
            analyzer="char",
            ngram_range=(2, 3),
            min_df=2,
            max_features=30000,
            sublinear_tf=True,
        )
        mat = vec.fit_transform(docs)
        sim = (mat @ mat.T).toarray()

        self.tfidf_same_genre: dict[int, list[tuple[CleanBook, float]]] = {}
        self.tfidf_cross_genre: dict[int, list[tuple[CleanBook, float]]] = {}
        for i, b in enumerate(split_books):
            same_list: list[tuple[CleanBook, float]] = []
            cross_list: list[tuple[CleanBook, float]] = []
            for j, other in enumerate(split_books):
                if other.book_id == b.book_id or other.author_key == b.author_key:
                    continue
                score = float(sim[i, j])
                if other.genre == b.genre:
                    same_list.append((other, score))
                else:
                    cross_list.append((other, score))
            same_list.sort(key=lambda x: -x[1])
            cross_list.sort(key=lambda x: -x[1])
            self.tfidf_same_genre[b.book_id] = same_list[:8]
            self.tfidf_cross_genre[b.book_id] = cross_list[:10]

        self.books_with_same_genre = [
            b for b in split_books if self.tfidf_same_genre[b.book_id]
        ]
        self.books_with_cross_genre = [
            b for b in split_books if self.tfidf_cross_genre[b.book_id]
        ]


def _pick_anchors(
    book: CleanBook,
    exclude_pos: set[int],
    rng: random.Random,
    n_anchors: int = 4,
    prefer_early: bool = False,
) -> list[str]:
    chs = book.chapters
    if prefer_early:
        pool = [i for i in range(min(6, len(chs))) if i not in exclude_pos]
        if len(pool) < 3:
            pool = [i for i in range(len(chs)) if i not in exclude_pos]
        chosen = pool[:n_anchors]
    else:
        early_pool = [i for i in range(min(8, len(chs))) if i not in exclude_pos]
        if len(early_pool) >= n_anchors:
            chosen = sorted(rng.sample(early_pool, n_anchors))
        else:
            rest = [i for i in range(len(chs)) if i not in exclude_pos and i not in early_pool]
            chosen = sorted((early_pool + rest)[:n_anchors])
    return [chs[i].text[:1600] for i in chosen]


def _prev_tail_for(book: CleanBook, pos: int, rng: random.Random, drop_prob: float = 0.25) -> str:
    if pos <= 0 or rng.random() < drop_prob:
        return ""
    prev_ch = book.chapters[pos - 1]
    if abs(book.chapters[pos].index - prev_ch.index) > 3:
        return ""
    return prev_ch.text[-520:]


def _next_head_for(book: CleanBook, pos: int, rng: random.Random, drop_prob: float = 0.25) -> str:
    if pos + 1 >= len(book.chapters) or rng.random() < drop_prob:
        return ""
    next_ch = book.chapters[pos + 1]
    if abs(next_ch.index - book.chapters[pos].index) > 3:
        return ""
    return next_ch.text[:520]


def _build_author_note_paragraphs(book: CleanBook, rng: random.Random) -> list[str]:
    """Generate diverse, clean benign author notes / updates / extras (label=4) across 2..12 paras."""
    cast_names = sorted(book.anchor_cast)
    mc = rng.choice(cast_names) if cast_names else "主角"
    other = rng.choice([c for c in cast_names if c != mc]) if len(cast_names) > 1 else "配角"
    ch_num = rng.randint(45, max(60, book.chapters[-1].index + 30))
    target_len = rng.randint(2, 12)
    variant = rng.random()

    if variant < 0.28:
        # Leave notice / update delay
        titles = [
            "请假一天",
            "请假条",
            "请假，明天恢复更新",
            "抱歉，今天卡文请假一天",
            f"第{ch_num}章 明天补更，今日请假",
        ]
        reasons = [
            "今天状态实在不好，坐了一下午才写了几百字，越写越觉得不对劲，干脆停下来整理一下后续细纲。",
            "家里临时有点事要处理，刚忙完回来已经很晚了，实在来不及码字，只能跟大家请个假。",
            "连续更新了一个多月，这两天感冒发烧头昏脑胀，硬写怕把质量写崩，休息一晚明天恢复两更。",
            "接下来这一卷的转折点比较关键，我得把前面埋的几个伏笔重新捋一遍，今晚先欠着，明天一并补上。",
            f"本来写好了两千字，但回头看觉得{mc}在这里的心理转折不够自然，干脆全删重写了。",
            "今天单位临时加班到深夜，眼睛实在撑不住了，请允许我喘口气。",
        ]
        progress_notes = [
            f"关于{mc}接下来的剧情走向已经理顺，高潮马上就要到了，保证不会让大家失望。",
            f"这一卷后面{mc}和{other}会有几场关键对手戏，节奏会明显加快。",
            "前面铺垫的线索将在下周集中回收，感谢各位的耐心等待。",
            "大纲细节已经重新核对过，不会出现前后设定冲突的情况。",
        ]
        closings = [
            "实在抱歉让各位书友久等了，明天中午十二点准时更新，欠下的字数本周内一定补齐。",
            "谢谢大家一直以来的追读和月票支持，早点休息，我们明天不见不散！",
            "再次致歉，明天恢复正常两更，祝大家阅读愉快。",
            "天气转凉，各位书友也注意保重身体，别像我一样熬夜着凉了。",
        ]
        pool = [
            rng.choice(titles),
            "各位书友大家好：",
            *rng.sample(reasons, k=min(len(reasons), 4)),
            *rng.sample(progress_notes, k=min(len(progress_notes), 3)),
            *rng.sample(closings, k=min(len(closings), 3)),
        ]
        if target_len == 2:
            return [rng.choice(titles), rng.choice(reasons)]
        return pool[:target_len]
    elif variant < 0.56:
        # Monthly summary / milestone / ticket appeal
        titles = [
            "本月总结及求月票",
            "上架感言",
            "完本感言",
            "单章感谢各位盟主与书友",
            "突破百万字，写给书友的一封信",
        ]
        words = rng.randint(18, 85)
        body = [
            f"不知不觉这本书已经写了{words}万字了，真心感谢每一位从开书一直追读到现在的书友。",
            f"写{mc}这条线的时候其实压力挺大的，好在大家的评论和建议给了我很多灵感，让我能一路坚持下来。",
            f"很多人问起{other}的结局安排，其实从大纲最初定稿那天起就已经想好了，后面一定会交代清楚。",
            "下个月开始每天保底两更六千字以上，遇到周末或者月票加更条件达标还会继续加更。",
            "这段时间评论区特别热闹，每条长评我都有认真看完，大家的鼓励我都记在心里。",
            "接下来进入新卷后，世界观和人物群像都会进一步展开，希望能写出更扎实的故事。",
            "另外也感谢这段时间打赏和投推荐票的老书友，名单太长就不一一列举了，抱拳致谢！",
            "如果觉得最近几章节奏还可以，麻烦顺手点个追读和收藏，这对本书真的很重要。",
            "下周我会找时间把前面的错别字统一校对一遍，顺便梳理一下人物关系表。",
            "手里还有保底月票和推荐票的兄弟姐妹麻烦投一投，你们的支持就是作者码字的最大动力！",
            "最后祝各位生活顺心，咱们正文见！",
        ]
        if target_len == 2:
            return [rng.choice(titles), body[0]]
        picked = rng.sample(body[1:-1], k=min(len(body) - 2, target_len - 2))
        return [rng.choice(titles), body[0], *picked, body[-1]][:target_len]
    elif variant < 0.80:
        # Structured chapter revision log (matches V8ChapterQualityGate.isStructuredRevisionLog)
        c_cur = rng.randint(10, 35)
        rev_templates = [
            f"精修了前半段对话描写，调整了时间线错漏。",
            f"重写了{mc}突破时的细节伏笔，修正了几处错别字。",
            f"补充了场景衔接段落，删改了部分冗余设定说明。",
            f"调整了{other}出场时的铺垫节奏，使前后逻辑更顺畅。",
            "统一了前文出现的地名与官职简称，避免阅读混淆。",
            "修正了战斗场面中的动作描写和距离表述。",
            "补充了两段人物内心独白，交代了动机转变的缘由。",
            "精简了重复的旁白过渡句，提升阅读连贯性。",
            "核对了此前遗留的时间跨度，补全了日期细节。",
            "微调了结尾悬念的切入位置，方便衔接下一章。",
        ]
        rng.shuffle(rev_templates)
        lines = ["修改进度与精修说明"]
        if target_len >= 5:
            lines.append("近期抽空对前文几处细节做了集中精修，具体调整章节如下：")
        n_items = max(1, target_len - len(lines) - (1 if target_len >= 3 else 0))
        for j in range(n_items):
            c_cur += rng.randint(2, 9)
            lines.append(f"第{c_cur}章：{rev_templates[j % len(rev_templates)]}")
        if len(lines) < target_len:
            lines.append("以上章节均已精修完毕，不影响正常阅读，大家可以放心继续往后看。")
        return lines[:target_len]
    else:
        # Lighthearted character Q&A / 番外小剧场 (benign non-story/extra)
        qa_pairs = [
            (
                f"问：为什么{mc}每次遇到麻烦都要先留一手？",
                "答：因为吃过亏啊，谨慎一点总没错。",
            ),
            (
                f"问：{other}后面还会出场吗？",
                "答：会的，下一卷会有不少戏份，这里先不剧透啦。",
            ),
            (
                "问：主角团平时私下关系怎么样？",
                "答：嘴上互相嫌弃，真出事了一个比一个护短。",
            ),
            (
                "问：这一卷大概还会写多少章？",
                "答：预计还有三十章左右收尾，重要支线都会交代清楚。",
            ),
            (
                "问：会有日常轻松一点的番外吗？",
                "答：有的，卷末空闲的时候会写一两篇小剧场调剂一下气氛。",
            ),
        ]
        rng.shuffle(qa_pairs)
        lines = ["番外小剧场：日常问答"]
        if target_len >= 4:
            lines.append("最近在评论区看到不少读者提问，统一挑几个有意思的问题回答一下。")
        for q, a in qa_pairs:
            if len(lines) >= target_len - (1 if target_len >= 3 else 0):
                break
            if target_len >= 7 and len(lines) + 2 <= target_len - 1:
                lines.append(q)
                lines.append(a)
            else:
                lines.append(f"{q}{a}")
        if len(lines) < target_len:
            lines.append("大家如果还有想看的番外主题可以在书评区留言，有空会慢慢写给大家看。")
        while len(lines) < target_len:
            q, a = qa_pairs[len(lines) % len(qa_pairs)]
            lines.insert(-1, f"{q}{a}")
        return lines[:target_len]


def _build_stub_paragraphs(book: CleanBook, pos: int, rng: random.Random) -> list[str]:
    """Generate truncated '正在手打中' placeholder stubs (label=1)."""
    ch = book.chapters[pos]
    ch_title = ch.title or f"第{ch.index + 1}章"
    placeholders = [
        "章节内容正在手打中，请稍等片刻，内容更新后，请重新刷新页面，即可获取最新更新！",
        "正在加载章节内容中，请稍后刷新重试……",
        "当前章节内容未加载，请开启JavaScript或更换书源重试。",
        "抱歉，本章节转码失败，网站正在修复中，请稍后再来查看。",
    ]
    if rng.random() < 0.55:
        return [
            ch_title,
            rng.choice(placeholders),
            "如长时间未恢复，请尝试切换其他线路阅读。",
        ]
    # Half-truncated 1-2 prefix paragraphs + placeholder
    prefix = [p[: max(12, len(p) // 2)] for p in ch.paragraphs[: rng.randint(1, 2)]]
    return prefix + [rng.choice(placeholders)]


def _build_soup_paragraphs(
    donor_books: list[CleanBook],
    rng: random.Random,
    target_paras: int,
    sentence_level: bool,
) -> list[str]:
    """Assemble multi-book fragment soup from 4-6 distinct donor books without length/quote artifacts."""
    if len(donor_books) < 4:
        raise ValueError(f"VIP_FRAGMENT_SOUP requires >= 4 distinct donor books, got {len(donor_books)}")
    n_donors = rng.randint(4, min(6, len(donor_books)))
    chosen_books = rng.sample(donor_books, n_donors)
    fragments: list[str] = []
    attempts = 0
    while len(fragments) < target_paras and attempts < target_paras * 6:
        attempts += 1
        db = rng.choice(chosen_books)
        dch = rng.choice(db.chapters)
        if sentence_level and rng.random() < 0.50:
            p = rng.choice(dch.paragraphs)
            sents = [s for s in _split_sentences(p) if len(s) >= 6 and s.count("“") == s.count("”")]
            if len(sents) >= 2:
                start = rng.randint(0, len(sents) - 1)
                span = 1 if rng.random() < 0.65 else 2
                frag = "".join(sents[start : start + span]).strip()
                if len(frag) >= 6 and "”“" not in frag:
                    fragments.append(frag)
                    continue
            elif sents:
                fragments.append(sents[0])
                continue
        fragments.append(rng.choice(dch.paragraphs))
    while len(fragments) < target_paras:
        db = rng.choice(chosen_books)
        dch = rng.choice(db.chapters)
        fragments.append(rng.choice(dch.paragraphs))
    rng.shuffle(fragments)
    return fragments[:target_paras]


def generate_split_samples(
    split_name: str,
    split_books: list[CleanBook],
    total_samples: int,
    seed: int,
) -> list[dict[str, Any]]:
    """Generate stratified 7-archetype raw samples (with internal hardness metadata)."""
    rng = random.Random(seed)
    donor_idx = SplitDonorIndex(split_books)

    # Exact counts per archetype
    counts: dict[str, int] = {}
    assigned = 0
    for idx, (arch, ratio) in enumerate(ARCHETYPE_RATIOS):
        if idx == len(ARCHETYPE_RATIOS) - 1:
            counts[arch] = total_samples - assigned
        else:
            c = int(round(total_samples * ratio))
            counts[arch] = c
            assigned += c

    records: list[dict[str, Any]] = []
    sample_counter = 0

    def next_id(arch: str) -> str:
        nonlocal sample_counter
        sid = f"{split_name}_{sample_counter:05d}_{arch.lower()}"
        sample_counter += 1
        return sid

    # 1. CLEAN_CONTIGUOUS (25%): ~60% adjacent, ~40% wide-span
    wide_books = [b for b in split_books if b.wide_span_positions]
    for i in range(counts["CLEAN_CONTIGUOUS"]):
        is_widespan = bool(wide_books) and (i % 5 in (3, 4))  # 40% wide-span
        if is_widespan:
            book = wide_books[i % len(wide_books)]
            pos = rng.choice(book.wide_span_positions)
            anchors = _pick_anchors(book, exclude_pos={pos}, rng=rng, n_anchors=4, prefer_early=True)
            prev_tail = _prev_tail_for(book, pos, rng, drop_prob=0.65)
            next_head = _next_head_for(book, pos, rng, drop_prob=0.45)
            hardness = 0.85
        else:
            book = split_books[i % len(split_books)]
            pos = rng.randint(3, len(book.chapters) - 1)
            anchors = _pick_anchors(book, exclude_pos={pos}, rng=rng, n_anchors=rng.randint(3, 5))
            prev_tail = _prev_tail_for(book, pos, rng, drop_prob=0.20)
            next_head = _next_head_for(book, pos, rng, drop_prob=0.25)
            hardness = 0.20 + (0.25 if not prev_tail else 0.0)
        paras = window_paragraphs(book.chapters[pos].paragraphs, rng, max_paras=34, min_paras=12)
        records.append({
            "sample_id": next_id("CLEAN_CONTIGUOUS"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "donor_book_id": -1,
            "donor_author_id": -1,
            "donor_genre_id": -1,
            "archetype": "CLEAN_CONTIGUOUS",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": next_head,
            "para_labels": [0.0] * len(paras),
            "cut_para_idx": -1,
            "chapter_label": 0,
            "is_soup": 0.0,
            "_hardness": hardness,
            "_is_widespan": is_widespan,
        })

    # 2. CLEAN_POV_CUTAWAY (15%): mined real low-cast-overlap chapters inside same book
    for i in range(counts["CLEAN_POV_CUTAWAY"]):
        book = split_books[i % len(split_books)]
        pos, pov_hard = book.pov_candidates[i % len(book.pov_candidates)]
        anchors = _pick_anchors(book, exclude_pos={pos}, rng=rng, n_anchors=rng.randint(3, 5), prefer_early=True)
        prev_tail = _prev_tail_for(book, pos, rng, drop_prob=0.60)
        # Optional clean next_head bridge chapter (~55% have clean bridge)
        if rng.random() < 0.55:
            next_head = _next_head_for(book, pos, rng, drop_prob=0.0)
            if not next_head:
                # Pick another anchor-connected chapter head as bridge cue
                bridge_pool = [j for j in range(len(book.chapters)) if j != pos]
                next_head = book.chapters[rng.choice(bridge_pool)].text[:500]
        else:
            next_head = ""
        paras = window_paragraphs(book.chapters[pos].paragraphs, rng, max_paras=34, min_paras=12)
        records.append({
            "sample_id": next_id("CLEAN_POV_CUTAWAY"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "donor_book_id": -1,
            "donor_author_id": -1,
            "donor_genre_id": -1,
            "archetype": "CLEAN_POV_CUTAWAY",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": next_head,
            "para_labels": [0.0] * len(paras),
            "cut_para_idx": -1,
            "chapter_label": 0,
            "is_soup": 0.0,
            "_hardness": pov_hard + (0.2 if not next_head else 0.0),
        })

    # 3a. WHOLE_FOREIGN_CROSS_GENRE (7.5%)
    for i in range(counts["WHOLE_FOREIGN_CROSS_GENRE"]):
        book = split_books[i % len(split_books)]
        cross_pool = donor_idx.tfidf_cross_genre[book.book_id]
        if cross_pool and rng.random() < 0.65:
            donor, sim_score = rng.choice(cross_pool[:5])
        else:
            other_genres = [
                o for o in split_books if o.genre != book.genre and o.author_key != book.author_key
            ]
            if not other_genres:
                raise ValueError(
                    f"WHOLE_FOREIGN_CROSS_GENRE empty cross-genre donor pool in split={split_name!r} for book_id={book.book_id}"
                )
            donor = rng.choice(other_genres)
            sim_score = 0.05
        dch = rng.choice(donor.chapters)
        pos = rng.randint(3, len(book.chapters) - 1)
        anchors = _pick_anchors(book, exclude_pos={pos}, rng=rng, n_anchors=4)
        prev_tail = _prev_tail_for(book, pos, rng, drop_prob=0.30)
        next_head = _next_head_for(book, pos, rng, drop_prob=0.50)
        paras = window_paragraphs(dch.paragraphs, rng, max_paras=34, min_paras=12)
        records.append({
            "sample_id": next_id("WHOLE_FOREIGN_CROSS_GENRE"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "donor_book_id": donor.book_id,
            "donor_author_id": donor.author_id,
            "donor_genre_id": donor.genre_id,
            "archetype": "WHOLE_FOREIGN_CROSS_GENRE",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": next_head,
            "para_labels": [1.0] * len(paras),
            "cut_para_idx": -1,
            "chapter_label": 1,
            "is_soup": 0.0,
            "_hardness": sim_score,
        })

    # 3b. WHOLE_FOREIGN_SAME_GENRE (7.5%)
    same_genre_books = donor_idx.books_with_same_genre
    if not same_genre_books:
        raise ValueError(
            f"WHOLE_FOREIGN_SAME_GENRE empty same-genre different-author pool in split={split_name!r}"
        )
    for i in range(counts["WHOLE_FOREIGN_SAME_GENRE"]):
        book = same_genre_books[i % len(same_genre_books)]
        same_pool = donor_idx.tfidf_same_genre[book.book_id]
        if not same_pool:
            raise ValueError(
                f"WHOLE_FOREIGN_SAME_GENRE empty same-genre pool for book_id={book.book_id} ({book.title})"
            )
        donor, sim_score = rng.choice(same_pool[:5]) if rng.random() < 0.70 else rng.choice(same_pool)
        dch = rng.choice(donor.chapters)
        pos = rng.randint(3, len(book.chapters) - 1)
        anchors = _pick_anchors(book, exclude_pos={pos}, rng=rng, n_anchors=4)
        prev_tail = _prev_tail_for(book, pos, rng, drop_prob=0.30)
        next_head = _next_head_for(book, pos, rng, drop_prob=0.50)
        paras = window_paragraphs(dch.paragraphs, rng, max_paras=34, min_paras=12)
        records.append({
            "sample_id": next_id("WHOLE_FOREIGN_SAME_GENRE"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "donor_book_id": donor.book_id,
            "donor_author_id": donor.author_id,
            "donor_genre_id": donor.genre_id,
            "archetype": "WHOLE_FOREIGN_SAME_GENRE",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": next_head,
            "para_labels": [1.0] * len(paras),
            "cut_para_idx": -1,
            "chapter_label": 1,
            "is_soup": 0.0,
            "_hardness": 0.5 + sim_score,
        })

    # 4. WHOLE_FOREIGN_SAME_AUTHOR (8%) — strictly pure same-author partners, fail loudly if empty
    pair_books = donor_idx.books_with_author_pair
    if not pair_books:
        raise ValueError(
            f"WHOLE_FOREIGN_SAME_AUTHOR empty same-author book pairs in split={split_name!r}"
        )
    for i in range(counts["WHOLE_FOREIGN_SAME_AUTHOR"]):
        book = pair_books[i % len(pair_books)]
        partners = donor_idx.same_author_partners[book.book_id]
        if not partners:
            raise ValueError(
                f"WHOLE_FOREIGN_SAME_AUTHOR empty partners for book_id={book.book_id} ({book.title})"
            )
        donor = rng.choice(partners)
        dch = rng.choice(donor.chapters)
        pos = rng.randint(3, len(book.chapters) - 1)
        anchors = _pick_anchors(book, exclude_pos={pos}, rng=rng, n_anchors=4)
        prev_tail = _prev_tail_for(book, pos, rng, drop_prob=0.35)
        next_head = _next_head_for(book, pos, rng, drop_prob=0.55)
        paras = window_paragraphs(dch.paragraphs, rng, max_paras=34, min_paras=12)
        records.append({
            "sample_id": next_id("WHOLE_FOREIGN_SAME_AUTHOR"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "donor_book_id": donor.book_id,
            "donor_author_id": donor.author_id,
            "donor_genre_id": donor.genre_id,
            "archetype": "WHOLE_FOREIGN_SAME_AUTHOR",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": next_head,
            "para_labels": [1.0] * len(paras),
            "cut_para_idx": -1,
            "chapter_label": 1,
            "is_soup": 0.0,
            "_hardness": 1.0,
            "_true_same_author": True,
        })

    # 5. MID_CHAPTER_SPLICE (18%)
    for i in range(counts["MID_CHAPTER_SPLICE"]):
        book = split_books[i % len(split_books)]
        pos = rng.randint(3, len(book.chapters) - 1)
        ch = book.chapters[pos]

        # Mix donor difficulty: same-author / same-genre / cross-genre
        mode_roll = rng.random()
        partners = donor_idx.same_author_partners[book.book_id]
        same_pool = donor_idx.tfidf_same_genre[book.book_id]
        cross_pool = donor_idx.tfidf_cross_genre[book.book_id]
        if mode_roll < 0.25 and partners:
            donor = rng.choice(partners)
            splice_diff = 0.95
        elif mode_roll < 0.65 and same_pool:
            donor, sim_score = rng.choice(same_pool[:5])
            splice_diff = 0.75 + 0.2 * sim_score
        else:
            if cross_pool:
                donor, _ = rng.choice(cross_pool[:6])
            else:
                other_books = [o for o in split_books if o.book_id != book.book_id]
                if not other_books:
                    raise ValueError(
                        f"MID_CHAPTER_SPLICE empty donor pool in split={split_name!r} for book_id={book.book_id}"
                    )
                donor = rng.choice(other_books)
            splice_diff = 0.45

        dch = rng.choice(donor.chapters)
        own_pool = window_paragraphs(ch.paragraphs, rng, max_paras=28, prefer_start=True)
        for_pool = window_paragraphs(dch.paragraphs, rng, max_paras=28, prefer_start=False)

        max_total = min(34, max(10, len(own_pool) + len(for_pool)))
        min_total = min(10, max_total)
        total_p = rng.randint(min_total, max_total)
        min_k = max(2, math.ceil(0.15 * total_p))
        max_k = min(len(own_pool), total_p - 2, math.floor(0.85 * total_p))
        if max_k < min_k:
            k_star = max(2, min(len(own_pool), total_p - 2))
        else:
            k_star = rng.randint(min_k, max_k)
        # Ensure 0.15 <= k_star / (k_star + suf_len) <= 0.85 strictly
        max_suf_for_ratio = max(2, int(k_star * 0.85 / 0.15))
        min_suf_for_ratio = max(2, math.ceil(k_star * 0.15 / 0.85))
        suf_len = max(min_suf_for_ratio, min(len(for_pool), max_suf_for_ratio, total_p - k_star))
        suf_len = min(len(for_pool), max(2, suf_len))
        if k_star / (k_star + suf_len) < 0.15:
            suf_len = max(2, min(len(for_pool), int(k_star * 0.85 / 0.15)))
        if k_star / (k_star + suf_len) > 0.85:
            k_star = max(2, min(len(own_pool), int(suf_len * 0.85 / 0.15)))

        prefix_paras = list(own_pool[:k_star])
        suffix_paras = list(for_pool[:suf_len])

        # ~15% simulate mid-sentence truncation at the prefix boundary
        if rng.random() < 0.15 and len(prefix_paras[-1]) > 14:
            cut_ch = rng.randint(max(6, len(prefix_paras[-1]) // 3), len(prefix_paras[-1]) - 3)
            prefix_paras[-1] = prefix_paras[-1][:cut_ch].rstrip("，。！？、；： ")

        # ~12% include embedded fake chapter heading at the splice point (mix CJK numerals to avoid digit/space shortcut)
        has_fake_heading = rng.random() < 0.12
        if has_fake_heading:
            if dch.title and rng.random() < 0.50:
                fake_heading = re.sub(r"\s+", "", dch.title)
            else:
                cn_digits = "零一二三四五六七八九"
                ch_n = rng.randint(10, 999)
                cn_num = "".join(cn_digits[int(c)] for c in str(ch_n))
                fake_heading = f"第{cn_num}章异界风云"
            suffix_paras = [fake_heading] + suffix_paras[:-1] if len(suffix_paras) >= 3 else [fake_heading] + suffix_paras
            splice_diff -= 0.15

        paras = prefix_paras + suffix_paras
        labels = [0.0] * len(prefix_paras) + [1.0] * len(suffix_paras)
        cut_idx = len(prefix_paras)

        anchors = _pick_anchors(book, exclude_pos={pos}, rng=rng, n_anchors=4)
        prev_tail = _prev_tail_for(book, pos, rng, drop_prob=0.25)
        next_roll = rng.random()
        if next_roll < 0.40:
            next_head = _next_head_for(book, pos, rng, drop_prob=0.0)
        elif next_roll < 0.70:
            next_head = ""
        else:
            next_head = dch.text[:500]

        records.append({
            "sample_id": next_id("MID_CHAPTER_SPLICE"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "donor_book_id": donor.book_id,
            "donor_author_id": donor.author_id,
            "donor_genre_id": donor.genre_id,
            "archetype": "MID_CHAPTER_SPLICE",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": next_head,
            "para_labels": labels,
            "cut_para_idx": cut_idx,
            "chapter_label": 2,
            "is_soup": 0.0,
            "_hardness": splice_diff + (0.15 if 0.25 <= cut_idx / len(paras) <= 0.75 else 0.0),
        })

    # 6. VIP_FRAGMENT_SOUP (12%)
    fake_notice_headings = [
        "请假一天",
        "修改进度",
        "第328章 修改进度说明",
        "关于本书更新的说明",
        "单章请假条",
    ]
    for i in range(counts["VIP_FRAGMENT_SOUP"]):
        book = split_books[i % len(split_books)]
        pos = rng.randint(3, len(book.chapters) - 1)
        ch = book.chapters[pos]
        all_donors = [o for o in split_books if o.book_id != book.book_id]
        if len(all_donors) < 4:
            raise ValueError(
                f"VIP_FRAGMENT_SOUP requires >= 4 distinct donor books in split={split_name!r}, got {len(all_donors)}"
            )
        same_genre_donors = [o for o in all_donors if o.genre_id == book.genre_id]
        donor_pool = (
            same_genre_donors
            if (len(same_genre_donors) >= 4 and rng.random() < 0.50)
            else all_donors
        )

        soup_mode = rng.random()
        sentence_level = rng.random() < 0.55
        if soup_mode < 0.45:
            # Whole-chapter multi-book fragment soup across 10..34 paras
            target_p = rng.randint(10, 34)
            paras = _build_soup_paragraphs(donor_pool, rng, target_p, sentence_level=sentence_level)
            labels = [1.0] * len(paras)
            cut_idx = -1
            hardness = 0.70 + (0.15 if sentence_level else 0.0)
        elif soup_mode < 0.90:
            # Clean-prefix + multi-book fragment soup suffix totaling 10..34 paras
            total_p = rng.randint(10, 34)
            own_pool = window_paragraphs(ch.paragraphs, rng, max_paras=16, prefer_start=True)
            max_k = min(len(own_pool), max(2, total_p - 6), 14)
            k_star = rng.randint(2, max(2, max_k))
            prefix_paras = list(own_pool[:k_star])
            suf_target = max(4, total_p - len(prefix_paras))
            suffix_paras = _build_soup_paragraphs(donor_pool, rng, suf_target, sentence_level=sentence_level)
            paras = prefix_paras + suffix_paras
            labels = [0.0] * len(prefix_paras) + [1.0] * len(suffix_paras)
            cut_idx = len(prefix_paras)
            hardness = 0.95 + (0.10 if sentence_level else 0.0)
        else:
            # Fake author-notice title hiding multi-book soup (total 10..34 paras)
            target_p = rng.randint(9, 33)
            soup_paras = _build_soup_paragraphs(donor_pool, rng, target_p, sentence_level=sentence_level)
            paras = [rng.choice(fake_notice_headings)] + soup_paras
            labels = [1.0] * len(paras)
            cut_idx = -1
            hardness = 1.05

        anchors = _pick_anchors(book, exclude_pos={pos}, rng=rng, n_anchors=4)
        prev_tail = _prev_tail_for(book, pos, rng, drop_prob=0.35)
        next_head = _next_head_for(book, pos, rng, drop_prob=0.60)
        records.append({
            "sample_id": next_id("VIP_FRAGMENT_SOUP"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "donor_book_id": -1,
            "donor_author_id": -1,
            "donor_genre_id": -1,
            "archetype": "VIP_FRAGMENT_SOUP",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": next_head,
            "para_labels": labels,
            "cut_para_idx": cut_idx,
            "chapter_label": 3,
            "is_soup": 1.0,
            "_hardness": hardness,
        })

    # 7. NON_STORY_AND_STUB (7%)
    for i in range(counts["NON_STORY_AND_STUB"]):
        book = split_books[i % len(split_books)]
        pos = rng.randint(3, len(book.chapters) - 1)
        anchors = _pick_anchors(book, exclude_pos={pos}, rng=rng, n_anchors=4)
        prev_tail = _prev_tail_for(book, pos, rng, drop_prob=0.35)
        next_head = _next_head_for(book, pos, rng, drop_prob=0.45)

        sub_roll = rng.random()
        if sub_roll < 0.55:
            # Clean benign author notes / updates / extras -> chapter_label=4, para_labels all 0
            paras = _build_author_note_paragraphs(book, rng)
            ch_label = 4
            labels = [0.0] * len(paras)
            hardness = 0.80
        else:
            # Truncated placeholder stubs -> chapter_label=4 (NON_STORY / BAD_EXTRACTION), para_labels all 1
            paras = _build_stub_paragraphs(book, pos, rng)
            ch_label = 4
            labels = [1.0] * len(paras)
            hardness = 0.45

        records.append({
            "sample_id": next_id("NON_STORY_AND_STUB"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "donor_book_id": -1,
            "donor_author_id": -1,
            "donor_genre_id": -1,
            "archetype": "NON_STORY_AND_STUB",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": next_head,
            "para_labels": labels,
            "cut_para_idx": -1,
            "chapter_label": ch_label,
            "is_soup": 0.0,
            "_hardness": hardness,
        })

    rng.shuffle(records)
    return records


def _desensitize_worker(task: tuple[list[str], list[str]]) -> list[str]:
    paras, ctx = task
    desens, _ = desensitize_chapter(paras, context_texts=ctx)
    return desens


def apply_desensitization_parallel(
    records: list[dict[str, Any]],
    workers: int,
) -> None:
    tasks: list[tuple[list[str], list[str]]] = []
    for rec in records:
        ctx = list(rec["anchor_texts"])
        if rec["prev_tail"]:
            ctx.append(rec["prev_tail"])
        if rec["next_head"]:
            ctx.append(rec["next_head"])
        tasks.append((rec["paragraphs"], ctx))

    if workers <= 1:
        results = [_desensitize_worker(t) for t in tasks]
    else:
        with ProcessPoolExecutor(max_workers=workers) as pool:
            results = list(pool.map(_desensitize_worker, tasks, chunksize=128))

    for rec, desens in zip(records, results):
        rec["desensitized_paragraphs"] = desens


SCHEMA_KEYS = (
    "sample_id",
    "book_id",
    "book_title",
    "author_id",
    "genre_id",
    "donor_book_id",
    "donor_author_id",
    "donor_genre_id",
    "archetype",
    "anchor_texts",
    "prev_tail",
    "paragraphs",
    "next_head",
    "para_labels",
    "cut_para_idx",
    "chapter_label",
    "is_soup",
    "desensitized_paragraphs",
)


def strip_and_validate_record(rec: dict[str, Any]) -> dict[str, Any]:
    out = {k: rec[k] for k in SCHEMA_KEYS}
    p_len = len(out["paragraphs"])
    assert p_len >= 1, f"Empty paragraphs in {out['sample_id']}"
    assert len(out["para_labels"]) == p_len
    assert len(out["desensitized_paragraphs"]) == p_len
    assert out["chapter_label"] in (0, 1, 2, 3, 4)
    arch = out["archetype"]
    if arch == "WHOLE_FOREIGN_SAME_AUTHOR":
        assert out["donor_book_id"] >= 0 and out["donor_book_id"] != out["book_id"], out["sample_id"]
        assert out["donor_author_id"] == out["author_id"], out["sample_id"]
    elif arch == "WHOLE_FOREIGN_SAME_GENRE":
        assert out["donor_book_id"] >= 0 and out["donor_book_id"] != out["book_id"], out["sample_id"]
        assert out["donor_genre_id"] == out["genre_id"], out["sample_id"]
        assert out["donor_author_id"] != out["author_id"], out["sample_id"]
    elif arch == "WHOLE_FOREIGN_CROSS_GENRE":
        assert out["donor_book_id"] >= 0 and out["donor_book_id"] != out["book_id"], out["sample_id"]
        assert out["donor_genre_id"] >= 0 and out["donor_genre_id"] != out["genre_id"], out["sample_id"]
        assert out["donor_author_id"] != out["author_id"], out["sample_id"]
    elif arch == "MID_CHAPTER_SPLICE":
        assert out["donor_book_id"] >= 0 and out["donor_book_id"] != out["book_id"], out["sample_id"]
    else:
        assert out["donor_book_id"] == -1 and out["donor_author_id"] == -1 and out["donor_genre_id"] == -1, out["sample_id"]
    cut = out["cut_para_idx"]
    if cut != -1:
        assert 0 < cut < p_len, f"Bad cut_para_idx={cut} for len={p_len}"
        assert all(v == 0.0 for v in out["para_labels"][:cut])
        assert all(v == 1.0 for v in out["para_labels"][cut:])
    return out


def sample_teacher_core(
    train_records: list[dict[str, Any]],
    target_size: int = 4000,
    seed: int = 20261215,
) -> list[dict[str, Any]]:
    """Sample stratified Teacher Core of `target_size` hardest samples from train."""
    rng = random.Random(seed)
    by_arch: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for rec in train_records:
        by_arch[rec["archetype"]].append(rec)

    selected: list[dict[str, Any]] = []
    for arch, quota in TEACHER_CORE_QUOTAS.items():
        pool = list(by_arch.get(arch, []))
        if arch == "NON_STORY_AND_STUB":
            # Stratify evenly between benign author notes (para_labels=0) and placeholder stubs (para_labels=1)
            pool_benign = [r for r in pool if max(r.get("para_labels") or [0.0]) < 0.5]
            pool_stub = [r for r in pool if max(r.get("para_labels") or [0.0]) >= 0.5]
            q_benign = quota // 2
            q_stub = quota - q_benign
            sub_groups = [(pool_benign, q_benign), (pool_stub, q_stub)]
        else:
            sub_groups = [(pool, quota)]

        for sub_pool, sub_quota in sub_groups:
            sub_pool.sort(key=lambda r: (-float(r.get("_hardness", 0.0)), rng.random()))
            chosen: list[dict[str, Any]] = []
            per_book: Counter[int] = Counter()
            leftover: list[dict[str, Any]] = []
            for r in sub_pool:
                if len(chosen) >= sub_quota:
                    break
                if per_book[r["book_id"]] < 8:
                    chosen.append(r)
                    per_book[r["book_id"]] += 1
                else:
                    leftover.append(r)
            for r in leftover:
                if len(chosen) >= sub_quota:
                    break
                chosen.append(r)
            selected.extend(chosen)

    rng.shuffle(selected)
    assert len(selected) == target_size, f"Expected {target_size} teacher_core, got {len(selected)}"
    return selected


def write_jsonl_atomic(path: Path, records: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    with tmp.open("w", encoding="utf-8") as f:
        for rec in records:
            clean = strip_and_validate_record(rec)
            f.write(json.dumps(clean, ensure_ascii=False) + "\n")
    os.replace(str(tmp), str(path))


def main() -> None:
    parser = argparse.ArgumentParser(description="Build V9 7-archetype train, val, and teacher_core JSONL datasets.")
    parser.add_argument("--train-size", type=int, default=32000)
    parser.add_argument("--val-size", type=int, default=3500)
    parser.add_argument("--teacher-size", type=int, default=4000)
    parser.add_argument("--workers", type=int, default=min(8, os.cpu_count() or 4))
    parser.add_argument("--seed", type=int, default=20261215)
    parser.add_argument("--out-dir", default=str(OUT_DIR))
    args = parser.parse_args()

    t0 = time.monotonic()
    out_dir = Path(args.out_dir)

    frozen_map = load_frozen_test_titles()
    frozen_all = set().union(*frozen_map.values())
    print(
        "FROZEN_TEST_SETS:",
        {k: len(v) for k, v in frozen_map.items()},
        f"total_unique_frozen={len(frozen_all)}",
    )

    books = load_and_merge_books(frozen_all)
    assert len(books) >= 200, f"Too few clean books: {len(books)}"

    train_books, val_books = split_train_val_books(books, val_ratio=0.15, seed=args.seed)

    # Hard zero-leakage assertions across all frozen test sets and train/val
    all_titles = {b.norm_title for b in books}
    for fname, fset in frozen_map.items():
        overlap = all_titles & fset
        assert not overlap, f"FATAL LEAKAGE with {fname}: {sorted(overlap)}"

    train_records = generate_split_samples("train", train_books, args.train_size, seed=args.seed + 1)
    val_records = generate_split_samples("val", val_books, args.val_size, seed=args.seed + 2)
    print(
        f"GENERATED raw samples: train={len(train_records)} val={len(val_records)} "
        f"({time.monotonic()-t0:.1f}s), desensitizing with {args.workers} workers..."
    )

    t1 = time.monotonic()
    apply_desensitization_parallel(train_records, workers=args.workers)
    apply_desensitization_parallel(val_records, workers=args.workers)
    print(f"DESENSITIZED all samples in {time.monotonic()-t1:.1f}s")

    teacher_records = sample_teacher_core(train_records, target_size=args.teacher_size, seed=args.seed + 3)

    # Verify zero title overlap in serialized records
    train_rec_titles = {normalize_title(r["book_title"]) for r in train_records}
    val_rec_titles = {normalize_title(r["book_title"]) for r in val_records}
    teacher_rec_titles = {normalize_title(r["book_title"]) for r in teacher_records}
    assert not (train_rec_titles & val_rec_titles)
    assert not (train_rec_titles & frozen_all)
    assert not (val_rec_titles & frozen_all)
    assert not (teacher_rec_titles & val_rec_titles)

    train_path = out_dir / "train.jsonl"
    val_path = out_dir / "val.jsonl"
    teacher_path = out_dir / "teacher_core.jsonl"
    write_jsonl_atomic(train_path, train_records)
    write_jsonl_atomic(val_path, val_records)
    write_jsonl_atomic(teacher_path, teacher_records)

    # Print comprehensive audit statistics
    train_authors = {b.author_key for b in train_books}
    val_authors = {b.author_key for b in val_books}
    train_multi = sum(1 for _a, c in Counter(b.author_key for b in train_books).items() if c >= 2)
    val_multi = sum(1 for _a, c in Counter(b.author_key for b in val_books).items() if c >= 2)

    print("\n=== DATASET BUILD SUMMARY ===")
    print(f"TOTAL_CLEAN_BOOKS={len(books)} | TRAIN_BOOKS={len(train_books)} ({len(train_books)/len(books):.1%}) | VAL_BOOKS={len(val_books)} ({len(val_books)/len(books):.1%})")
    print(f"AUTHORS: train_unique={len(train_authors)} (multi_book={train_multi}) | val_unique={len(val_authors)} (multi_book={val_multi}) | train_val_author_overlap={len(train_authors & val_authors)}")
    print(f"ZERO_OVERLAP_CHECK: train_val_books=0 | holdout_100=0 | widespan_40=0 | kouwen=0 | real_pirate=0")

    for name, recs in [("TRAIN", train_records), ("VAL", val_records), ("TEACHER_CORE", teacher_records)]:
        arch_c = Counter(r["archetype"] for r in recs)
        lbl_c = Counter(r["chapter_label"] for r in recs)
        soup_c = sum(1 for r in recs if r["is_soup"] > 0.5)
        splice_c = sum(1 for r in recs if r["cut_para_idx"] != -1)
        print(f"\n[{name}] total={len(recs)} soup={soup_c} partial_cut={splice_c}")
        print("  archetypes:", dict(sorted(arch_c.items())))
        print("  chapter_labels:", dict(sorted(lbl_c.items())))

    print(f"\nWRITTEN:\n  {train_path}\n  {val_path}\n  {teacher_path}\nTotal elapsed={time.monotonic()-t0:.1f}s")


if __name__ == "__main__":
    main()
