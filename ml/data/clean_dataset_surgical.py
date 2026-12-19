#!/usr/bin/env python3
"""Deterministic surgical sanitization & debiasing for V9 cached datasets.

Reads immutable raw inputs from `ml/data_cache/` and writes sanitized outputs
to `ml/data_cache_clean/` (never modifying `ml/data_cache/`):
  - train.jsonl
  - val.jsonl
  - val_full_chapter.jsonl (clean, quarantine-filtered, un-sliced Val split)
  - teacher_soft_labels.jsonl (preserving sample_ids & 1-to-1 paragraph remapping)
  - surgical_clean_audit.jsonl (machine-readable log of every dropped/relabeled record)
  - audit_manifest.jsonl (per-book provenance + Gate-3 teacher audit entries)
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from concurrent.futures import ProcessPoolExecutor
import copy
from dataclasses import dataclass
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import random
import re
import sys
import time
from typing import Any, Sequence

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.data.entity_desensitizer import (  # noqa: E402
    desensitize_chapter,
    extract_entities,
)
from ml.train.train_student import (  # noqa: E402
    build_student_config,
    load_jsonl_records,
    load_teacher_soft_labels,
    verify_audit_manifest,
)

DEFAULT_RAW_DIR = REPO_ROOT / "ml/data_cache"
DEFAULT_OUT_DIR = REPO_ROOT / "ml/data_cache_clean"
DEFAULT_ALIASES_PATH = REPO_ROOT / "ml/data/author_aliases.json"
DEFAULT_BGE_DIR = Path(
    "/Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/bge_eval"
)
DEFAULT_V6_DIR = Path(
    "/Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/v6_live_eval"
)

SCHEMA_KEYS = (
    "sample_id",
    "book_id",
    "book_title",
    "author_id",
    "genre_id",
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

# ---------------------------------------------------------------------------
# Source-book reconstruction regexes (mirrors original build_dataset ingestion)
# ---------------------------------------------------------------------------

RAW_CHROME_LINE_RE = re.compile(
    r"(?i)(?:首发域名|天才一秒记住|一秒记住|请记住本书|请收藏本站|最新网址|最新地址|"
    r"本章未完[，,]?请翻页|点击下一页继续阅读|穿越小说推荐各位书友|"
    r"l\s*u\s*o\s*x\s*i\s*a|落[·\s]*霞[·^\s]*读[·\s]*书|"
    r"开\s*心\s*文\s*学|xbotaodz|2kk\.la|wxscs\.com|kk169\.la|sangshixs|"
    r"https?://|www\.)"
)
RAW_INLINE_CHROME_RE = re.compile(
    r"(?i)(?:\(\s*穿越小说\s*[^)]*\)|（\s*本章未完[^）]*）|\(\s*第\s*\d+\s*/\s*\d+\s*页\s*\)|"
    r"最新网址[:：]\s*\S+|开\s*心\s*文\s*学\s*[Ww]?)"
)
SENT_SPLIT_RE = re.compile(r"(?<=[。！？…”」』])\s*")
CH_HEAD_RE = re.compile(
    r"^(?:第[零〇一二三四五六七八九十百千万\d]+[章节回卷集部篇]|楔子|序章|引子|尾声|番外)"
)

# ---------------------------------------------------------------------------
# Tier-1 zero-FP regexes (r01-r15), VA:b256 appeal headers, and safe pinyin fixes
# ---------------------------------------------------------------------------

TIER1_REGEX_RULES: list[tuple[str, re.Pattern[str], str]] = [
    (
        "r01_kk169_ctrld",
        re.compile(
            r"(?i)(?:如果您中途有事离开[，,]?\s*请按\s*CTRL\+D\s*键保存当前页面至收藏夹[，,]?(?:以便以后接着观看[！!]?)?"
            r"|如果您中途有事离开[，,]?\s*请按"
            r"|(?<![A-Za-z0-9])CTRL\+D(?![A-Za-z0-9])"
            r"|键保存当前页面至收藏夹[，,]?\s*以便以后接着观看[！!]?"
            r"|kk169\.(?:net|la|com))"
        ),
        "",
    ),
    (
        "r02_js_calls",
        re.compile(r"(?i)(?:zj_bktj|readx)\s*\(\s*\)\s*;?\s*"),
        "",
    ),
    (
        "r03_maopu",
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
            r"|(?<=[。！？])首发(?=[”\"」』]?$))"
        ),
        "",
    ),
    (
        "r05_ziwu_shuwu",
        re.compile(
            r"(?i)子午书屋\s*[a-zａ-ｚ0-9０-９\s_\.\*#·。．]{4,32}(?:com|org|net|cn|ｃｏｍ|ｏｒｇ|ｎｅｔ)?"
        ),
        "",
    ),
    (
        "r06_obf_urls_sites",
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
            r"|//\s*看最新章节\s*//"
            r"|レ思路客レ"
            r"|(?<=[。！？…”」』])顶点小说$"
            r"|[。.]?(?:顶点)?手机版(?:更新最快)?网址[:：]\s*$"
            r"|^https?:\s*$"
            r"|^最快更新[，,]?\s*无弹窗阅读请[。.]?$"
            r"|^为了方便下次访问[，,]?\s*请牢记[，,]?\s*您的支持是我们最大的动力[。.]?$"
            r"|^欢迎广大书友光临阅读[，,]?\s*最新、最快、最火的连载作品尽在[！!]?$"
            r"|^先定个小目标[，,]?\s*比如1秒记住[:：]\s*书客居\s*$"
            r"|^更新最快的[^\s，。！？]{2,16}$"
            r"|^求收藏求点击求推荐[^\n]{0,20}$"
            r"|^[（(]\s*新的一天[，,]?\s*求推荐[，,]?\s*求收藏\s*[）)]$"
            r"|[，,]?如欲知后事如何[，,]?\s*请登陆[^，。\n]{1,15}[，,]?\s*章节更多[，,]?\s*支持作者[，,]?\s*支持正版阅读[！!]?)"
        ),
        "",
    ),
    (
        "r07_broken_inline_wm",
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
        "r09_unfin_nav",
        re.compile(
            r"(?:[(（]\s*(?:未完待续|本章完)[。.！!]*\s*[)）]>?|\(\s*\)v$|\(\s*\)(?=\s*[\u4e00-\u9fff“]))"
        ),
        "",
    ),
    (
        "r10_reader_poll",
        re.compile(r"【\s*(?:选\s*\d+\s*最多|得票最多的是)[^】\n]{1,60}】"),
        "",
    ),
    (
        "r11_bom_zw",
        re.compile(r"[\ufeff\u200b-\u200f\u202a-\u202e\u00ad\ufffe]+"),
        "",
    ),
    ("r12_pua_ws", re.compile(r"[\ue4c6\ue5e5]+"), " "),
    ("r12_pua_comma", re.compile(r"\ue01a"), "，"),
    ("r12_pua_colon", re.compile(r"\ue019"), "："),
    ("r12_pua_rest", re.compile(r"[\ue000-\uf8ff]+"), ""),
    ("r13_therefore_because", re.compile(r"[∵∴]+"), ""),
    ("r14_single_cjk_bracket", re.compile(r"[『〖]([\u4e00-\u9fff])[』〗]"), r"\1"),
    ("r15_kk169_all_chapters_prefix", re.compile(r"^全部章节\s+(?=第[零〇一二三四五六七八九十百千万\d]+章)"), ""),
    ("r16_xinshu_appeal", re.compile(r"【[^】\n]*新书期急需点击[^】\n]*】"), ""),
]

B256_APPEAL_LINE_RE = re.compile(
    r"^(?:[，,、\s]*(?:推荐收藏支持老鱼|需要大家的推荐和收藏|求收藏求推荐|求推荐[，,。]?\s*求收藏)[^\n]{0,24}$"
    r"|[―—\-=*·]{4,}\s*正文如下[:：]?\s*[―—\-=*·]*$)"
)
B256_APPEAL_INLINE_RE = re.compile(
    r"[【\[（(][^】\]）)]*(?:求推荐|求收藏|求月票)[^】\]）)]*[】\]）)]"
    r"|需要大家的推荐和收藏】"
    r"|[…，,\s]*(?:推荐收藏支持老鱼[，,]?\s*(?:谢谢各位[！!]*)?|需要大家的推荐和收藏[！!]*\s*(?:老鱼拜谢[！!]*)?|求推荐[，,。]?\s*求收藏[！!。]?)"
)
B256_SEP_DOTS_RE = re.compile(r"^[…\.]{3,}$")
R06_FAST_TRIGGER_RE = re.compile(
    r"(?i)[_*#·]|(?:\.|。|．)\s*(?:com|net|org|la|cc|info|ｃｏｍ|ｎｅｔ|ｏｒｇ|81zw|258zw|weilishi|ziwu)|"
    r"w\s*/\s*w\s*/\s*w|中文网|纯文字|看最新|思路客|顶点|网址|https?:|最快更新|为了方便|欢迎广大|书客居|武动乾坤|如欲知后事|更新最快的|求收藏|新的一天|"
    r"81zw|258zw|biquge|wxscs|2kk|kk169|sangshixs|xbotaodz|luoxia|weilishi|ziwushuwu"
)

STRAY_PUNCT_LINES = frozenset(
    {"", "。", ".", ",", "，", "；", ";", "：", ":", "()", "( )", "（）", "【】", "[]"}
)

# Unwrap 『pinyin』 (never touching （...） historical glosses!)
CORNER_PINYIN_RE = re.compile(r"『([a-zāáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜ\s]{1,12})』")
PAREN_GLOSS_RE = re.compile(r"（[a-zA-Zāáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜ\s]{1,24}）")

# Unambiguous compound/context pinyin fixes (applied strictly outside （gloss） spans)
PINYIN_COMPOUND_RULES: list[tuple[re.Pattern[str], str]] = [
    (re.compile(r"(灰|脸|神|金|白|蓝|黑|红|青|紫|黄|绿|血|银|暗|角|之|正|艳|出|特|本|春|夜|月|天|眼|面|颜|起|秋|暮|成|物|景|秀)sè"), r"\1色"),
    (re.compile(r"sè(泽|彩|狼|鬼|情|欲|诱|咪)"), r"色\1"),
    (re.compile(r"jīng(神|英|锐|通|巧|华|力|气|血|明|炼)"), r"精\1"),
    (re.compile(r"(妖|酒)jīng"), r"\1精"),
    (re.compile(r"(属|女|男|人|本|个|天|特|生|心|辅助|攻击)xìng"), r"\1性"),
    (re.compile(r"xìng(格|命|情|子|别)"), r"性\1"),
    (re.compile(r"rì(军|本|子|月|常|记|正当中)"), r"日\1"),
    (re.compile(r"(平|今|明|昨|当|昔|往|时|连|逐)rì"), r"\1日"),
    (re.compile(r"yù(望|焰|念|火)"), r"欲\1"),
    (re.compile(r"(食|情|色|贪|肉)yù"), r"\1欲"),
    (re.compile(r"冯yù祥"), "冯玉祥"),
    (re.compile(r"预jǐng"), "预警"),
    (re.compile(r"jǐng(惕|醒|察|卫|告|报)"), r"警\1"),
    (re.compile(r"nǎinǎi"), "奶奶"),
    (re.compile(r"zhèng\s*fǔ"), "政府"),
    (re.compile(r"běi\s*jīng"), "北京"),
    (re.compile(r"zhōng\s*yāng"), "中央"),
    (re.compile(r"zì\s*yóu"), "自由"),
    (re.compile(r"(销|心|灵|神)hún"), r"\1魂"),
    (re.compile(r"hún魄"), "魂魄"),
    (re.compile(r"yīn(气|谋|暗|险|沉)"), r"阴\1"),
    (re.compile(r"光yīn"), "光阴"),
    (re.compile(r"(双|大|小|一条|长)tuǐ"), r"\1腿"),
    (re.compile(r"tuǐ脚"), "腿脚"),
    (re.compile(r"暴[l1]ù"), "暴露"),
    (re.compile(r"[l1]ù出"), "露出"),
    (re.compile(r"[l1]ù珠"), "露珠"),
    (re.compile(r"内jiān"), "内奸"),
    (re.compile(r"jiān(猾|人|细)"), r"奸\1"),
    (re.compile(r"jī(动|烈)"), r"激\1"),
    (re.compile(r"刺jī"), "刺激"),
    (re.compile(r"(风|人)cháo"), r"\1潮"),
    (re.compile(r"cháo水"), "潮水"),
    (re.compile(r"cāo(控|作|纵)"), r"操\1"),
    (re.compile(r"yòuhuò"), "诱惑"),
    (re.compile(r"(困|疑)huò"), r"\1惑"),
    (re.compile(r"窃窃sī语"), "窃窃私语"),
    (re.compile(r"sī底下"), "私底下"),
    (re.compile(r"白huāhuā"), "白花花"),
    (re.compile(r"huā钱"), "花钱"),
    (re.compile(r"tiǎntiǎn嘴chún"), "舔舔嘴唇"),
    (re.compile(r"嘴chún"), "嘴唇"),
    (re.compile(r"chuáng(边|上)"), r"床\1"),
    (re.compile(r"(上|下)chuáng"), r"\1床"),
    (re.compile(r"sāo扰"), "骚扰"),
    (re.compile(r"猪ròu"), "猪肉"),
    (re.compile(r"ròu铺"), "肉铺"),
    (re.compile(r"(心|抹)xiōng"), r"\1胸"),
    (re.compile(r"mén(口|板|楼)"), r"门\1"),
    (re.compile(r"大mén"), "大门"),
]

PATTERN_FALLBACK_QUARANTINE = re.compile(
    r"(?:此为防盗章|扬州欢迎尔|半夜酒醒说海瑞|龙今天求打赏|金宇澄谨白|独家番外夫妻相性X问|CS-gunner)"
)


@dataclass
class SourceBook:
    book_id: int
    title: str
    norm_title: str
    raw_author: str
    genre: str
    source: str
    chapters: list[dict[str, Any]]


def normalize_title(title: str) -> str:
    s = re.sub(r"[（(].*", "", str(title or "")).strip()
    return s.replace("《", "").replace("》", "").strip()


def canonicalize_author_name(author: str, cfg: dict[str, Any]) -> str:
    s = str(author or "").strip()
    changed = True
    while changed and s:
        changed = False
        for pref in cfg.get("strip_prefixes", []):
            if s.startswith(pref):
                s = s[len(pref) :].strip()
                changed = True
    s = re.sub(r"\s+", "", s)
    for suf in cfg.get("strip_suffixes", []):
        if s.endswith(suf) and len(s) > len(suf) + 1:
            s = s[: -len(suf)]
    return str(cfg.get("author_aliases", {}).get(s, s))


def _split_clean_raw_paragraphs(text: str) -> list[str]:
    lines: list[str] = []
    for raw_line in text.splitlines():
        line = re.sub(r"\s+", " ", raw_line).strip()
        if not line or RAW_CHROME_LINE_RE.search(line):
            continue
        line = RAW_INLINE_CHROME_RE.sub("", line).strip()
        if line:
            lines.append(line)
    if 0 < len(lines) < 8:
        expanded: list[str] = []
        for para in lines:
            if len(para) <= 180:
                expanded.append(para)
                continue
            sents = [s.strip() for s in SENT_SPLIT_RE.split(para) if s.strip()]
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


def load_frozen_titles(bge_dir: Path, v6_dir: Path) -> set[str]:
    frozen: set[str] = set()
    for fname in ("corpus_holdout_100.json", "corpus_widespan_40.json"):
        p = bge_dir / fname
        data = json.loads(p.read_text(encoding="utf-8"))
        for b in data.get("books", []):
            nt = normalize_title(b.get("title") or b.get("bookName") or "")
            if nt:
                frozen.add(nt)
    kw = json.loads((v6_dir / "kouwen_real_full_tail.json").read_text(encoding="utf-8"))
    if normalize_title(kw.get("title", "")):
        frozen.add(normalize_title(kw["title"]))
    rp = json.loads((v6_dir / "real_pirate_samples.json").read_text(encoding="utf-8"))
    for k in ("controls", "livePirateBooks"):
        for b in rp.get(k, []):
            nt = normalize_title(b.get("bookName") or b.get("title") or "")
            if nt:
                frozen.add(nt)
    return frozen


def build_source_book_index(
    raw_dir: Path,
    bge_dir: Path,
    v6_dir: Path,
) -> tuple[
    list[SourceBook],
    dict[str, list[tuple[int, int]]],
    dict[str, list[tuple[int, int]]],
    dict[str, list[tuple[int, int]]],
    dict[str, list[tuple[int, int]]],
    dict[str, set[tuple[int, int]]],
]:
    """Reconstruct the exact 382 indexed books and fast chapter/paragraph signature maps."""
    frozen = load_frozen_titles(bge_dir, v6_dir)
    sources = [
        ("extra_train_books", raw_dir / "extra_train_books.json"),
        ("corpus_200", bge_dir / "corpus_200.json"),
        ("corpus_multigenre", bge_dir / "corpus_multigenre.json"),
        ("corpus", bge_dir / "corpus.json"),
    ]
    seen_titles: set[str] = set()
    seen_hashes: set[str] = set()
    kept_raw: list[dict[str, Any]] = []

    for _tag, path in sources:
        if not path.is_file():
            continue
        data = json.loads(path.read_text(encoding="utf-8"))
        for b in data.get("books", []):
            title = str(b.get("title", "")).strip()
            nt = normalize_title(title)
            if not nt or nt in frozen or nt in seen_titles:
                continue
            clean_chs: list[dict[str, Any]] = []
            seen_sigs: set[str] = set()
            for pos, ch in enumerate(
                sorted(b.get("chapters", []), key=lambda c: int(c.get("index", 0)))
            ):
                ch_text = str(ch.get("text", "")).strip()
                if len(ch_text) < 420 or "\ufffd" in ch_text:
                    continue
                paras = _split_clean_raw_paragraphs(ch_text)
                if len(paras) < 6:
                    continue
                joined = "\n".join(paras)
                if len(joined) < 400:
                    continue
                sig = joined[:300]
                if sig in seen_sigs:
                    continue
                seen_sigs.add(sig)
                clean_chs.append(
                    {
                        "index": int(ch.get("index", pos)),
                        "title": str(ch.get("title", "")).strip(),
                        "text": joined,
                        "paragraphs": paras,
                    }
                )
            if len(clean_chs) < 10:
                continue
            head_compact = "".join(re.sub(r"\s+", "", c["text"][:400]) for c in clean_chs[:3])
            h = hashlib.md5(head_compact.encode("utf-8")).hexdigest()
            if h in seen_hashes:
                continue
            seen_titles.add(nt)
            seen_hashes.add(h)
            kept_raw.append(
                {
                    "title": title,
                    "norm_title": nt,
                    "raw_author": str(b.get("author", "")).strip(),
                    "genre": str(b.get("genre", "unknown")).strip() or "unknown",
                    "source": str(b.get("source", "")).strip(),
                    "chapters": clean_chs,
                }
            )

    kept_raw.sort(key=lambda r: (r["genre"], r["norm_title"]))
    books: list[SourceBook] = []
    anc_map: dict[str, list[tuple[int, int]]] = defaultdict(list)
    para_map: dict[str, list[tuple[int, int]]] = defaultdict(list)
    tail_map: dict[str, list[tuple[int, int]]] = defaultdict(list)
    head_map: dict[str, list[tuple[int, int]]] = defaultdict(list)
    sent_map: dict[str, set[tuple[int, int]]] = defaultdict(set)

    for bid, rec in enumerate(kept_raw):
        sb = SourceBook(
            book_id=bid,
            title=rec["title"],
            norm_title=rec["norm_title"],
            raw_author=rec["raw_author"],
            genre=rec["genre"],
            source=rec["source"],
            chapters=rec["chapters"],
        )
        books.append(sb)
        for pos, ch in enumerate(sb.chapters):
            anc_map[ch["text"][:1600]].append((bid, pos))
            tail_map[ch["text"][-520:]].append((bid, pos))
            head_map[ch["text"][:520]].append((bid, pos))
            head_map[ch["text"][:500]].append((bid, pos))
            for p in ch["paragraphs"]:
                para_map[p].append((bid, pos))
                for s in SENT_SPLIT_RE.split(p):
                    s = s.strip()
                    if len(s) >= 14:
                        sent_map[s].add((bid, pos))

    return books, anc_map, para_map, tail_map, head_map, sent_map


def _best_chapters(
    paras_subset: Sequence[str],
    para_map: dict[str, list[tuple[int, int]]],
    restrict_bid: int | None = None,
    exclude_bid: int | None = None,
) -> list[tuple[int, int]]:
    counts: Counter[tuple[int, int]] = Counter()
    for p in paras_subset:
        for b2, p2 in set(para_map.get(p, [])):
            if restrict_bid is not None and b2 != restrict_bid:
                continue
            if exclude_bid is not None and b2 == exclude_bid:
                continue
            counts[(b2, p2)] += 1
    if not counts:
        return []
    mx = counts.most_common(1)[0][1]
    return [k for k, v in counts.items() if v == mx]


def _trace_record_provenance(
    rec: dict[str, Any],
    anc_map: dict[str, list[tuple[int, int]]],
    para_map: dict[str, list[tuple[int, int]]],
    tail_map: dict[str, list[tuple[int, int]]],
    head_map: dict[str, list[tuple[int, int]]],
    sent_map: dict[str, set[tuple[int, int]]],
) -> dict[str, Any]:
    bid = int(rec["book_id"])
    arch = str(rec["archetype"])
    paras = rec["paragraphs"]
    cut = int(rec["cut_para_idx"])

    anc_hits = {x for a in rec["anchor_texts"] for x in anc_map.get(a, []) if x[0] == bid}
    prev_hits = {x for x in tail_map.get(rec.get("prev_tail") or "", []) if x[0] == bid}
    next_h_hits = {x for x in head_map.get(rec.get("next_head") or "", []) if x[0] == bid}
    next_d_hits = {x for x in head_map.get(rec.get("next_head") or "", []) if x[0] != bid}

    host_hits: list[tuple[int, int]] = []
    donor_hits: list[tuple[int, int]] = []
    soup_hits: set[tuple[int, int]] = set()

    if arch in ("CLEAN_CONTIGUOUS", "CLEAN_POV_CUTAWAY"):
        host_hits = _best_chapters(paras, para_map, restrict_bid=bid)
    elif arch.startswith("WHOLE_FOREIGN"):
        donor_hits = _best_chapters(paras, para_map, exclude_bid=bid)
        if not donor_hits:
            donor_hits = _best_chapters(paras, para_map)
    elif arch == "MID_CHAPTER_SPLICE":
        host_hits = _best_chapters(paras[:cut], para_map, restrict_bid=bid)
        donor_hits = _best_chapters(paras[cut:], para_map, exclude_bid=bid)
        if not donor_hits:
            donor_hits = _best_chapters(paras[cut:], para_map)
    elif arch == "VIP_FRAGMENT_SOUP":
        if cut >= 0:
            host_hits = _best_chapters(paras[:cut], para_map, restrict_bid=bid)
        soup_ps = paras[cut:] if cut >= 0 else paras
        for p in soup_ps:
            if p in para_map:
                cands = {(b2, p2) for (b2, p2) in para_map[p] if b2 != bid}
                if len({b2 for b2, _ in cands}) == 1:
                    soup_hits |= cands
            else:
                for s in SENT_SPLIT_RE.split(p):
                    s = s.strip()
                    if s in sent_map:
                        cands = {(b2, p2) for (b2, p2) in sent_map[s] if b2 != bid}
                        if len({b2 for b2, _ in cands}) == 1:
                            soup_hits |= cands
    elif arch == "NON_STORY_AND_STUB" and int(rec["chapter_label"]) == 1:
        host_hits = _best_chapters(paras, para_map, restrict_bid=bid)

    return {
        "host_hits": host_hits,
        "anc_hits": anc_hits,
        "prev_hits": prev_hits,
        "next_h_hits": next_h_hits,
        "next_d_hits": next_d_hits,
        "donor_hits": donor_hits,
        "soup_hits": soup_hits,
    }


def _apply_safe_pinyin_fixes(text: str) -> str:
    s = CORNER_PINYIN_RE.sub(r"\1", text)
    if not any("ā" <= c <= "ǜ" or "À" <= c <= "ǜ" or c in "āáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜ" for c in s):
        return s

    # Preserve parenthetical historical glosses untouched
    parts = PAREN_GLOSS_RE.split(s)
    glosses = PAREN_GLOSS_RE.findall(s)
    cleaned_parts: list[str] = []
    for part in parts:
        p = part
        for pat, rep in PINYIN_COMPOUND_RULES:
            p = pat.sub(rep, p)
        cleaned_parts.append(p)
    out = [cleaned_parts[0]]
    for g, nxt in zip(glosses, cleaned_parts[1:]):
        out.append(g)
        out.append(nxt)
    return "".join(out)


def clean_line_tier1(
    line: str,
    is_b256: bool = False,
    is_leading_pos: bool = False,
    allow_appeal_strip: bool = True,
) -> str:
    s = line
    for name, pat, rep in TIER1_REGEX_RULES:
        if name == "r06_obf_urls_sites" and not R06_FAST_TRIGGER_RE.search(s):
            continue
        s = pat.sub(rep, s)
    if allow_appeal_strip:
        if B256_APPEAL_LINE_RE.search(s.strip()):
            return ""
        s = B256_APPEAL_INLINE_RE.sub("", s)
    if is_b256 and is_leading_pos and B256_SEP_DOTS_RE.match(s.strip()):
        return ""
    s = _apply_safe_pinyin_fixes(s)
    s = re.sub(r"[ \t]{2,}", " ", s).strip()
    if s in STRAY_PUNCT_LINES:
        return ""
    return s


def clean_multiline_text(text: str, is_b256: bool = False, allow_appeal_strip: bool = True) -> str:
    if not text:
        return ""
    lines = text.splitlines()
    out: list[str] = []
    for idx, raw_ln in enumerate(lines):
        cl = clean_line_tier1(
            raw_ln,
            is_b256=is_b256,
            is_leading_pos=(idx < 3),
            allow_appeal_strip=allow_appeal_strip,
        )
        if cl:
            out.append(cl)
    if not out:
        # Preserve non-empty safe fallback if all lines stripped (never observed on valid anchors/tails)
        fallback = re.sub(r"[ \t]{2,}", " ", text).strip()
        return fallback[:80] if fallback else ""
    return "\n".join(out)


def clean_record_fields_and_remap(
    rec: dict[str, Any],
    t_rec: dict[str, Any] | None,
) -> tuple[bool, dict[str, Any] | None]:
    """Clean paragraphs/anchors/prev_tail/next_head and remap teacher indices monotonically."""
    is_b256 = int(rec["book_id"]) == 256
    allow_para_appeal = int(rec["chapter_label"]) != 4
    orig_paras = list(rec["paragraphs"])
    cleaned_paras: list[str] = []
    for idx, p in enumerate(orig_paras):
        cleaned_paras.append(
            clean_line_tier1(
                p,
                is_b256=is_b256,
                is_leading_pos=(idx < 3),
                allow_appeal_strip=allow_para_appeal,
            )
        )

    kept_old = [i for i, p in enumerate(cleaned_paras) if p != ""]
    if not kept_old:
        raise ValueError(f"All paragraphs stripped in {rec['sample_id']} (book={rec['book_id']})")

    old_to_new = {old_i: new_i for new_i, old_i in enumerate(kept_old)}
    new_paras = [cleaned_paras[i] for i in kept_old]
    new_plabels = [float(rec["para_labels"][i]) for i in kept_old]

    orig_cut = int(rec["cut_para_idx"])
    if orig_cut == -1:
        new_cut = -1
    else:
        new_cut = sum(1 for oi in kept_old if oi < orig_cut)
        if not (0 < new_cut < len(new_paras)):
            raise ValueError(
                f"Invalid remapped cut_para_idx={new_cut} for {rec['sample_id']} (len={len(new_paras)})"
            )

    new_anchors = [clean_multiline_text(a, is_b256=is_b256) for a in rec["anchor_texts"]]
    new_anchors = [a for a in new_anchors if a]
    if not new_anchors:
        new_anchors = list(rec["anchor_texts"])

    new_prev = clean_multiline_text(rec.get("prev_tail") or "", is_b256=is_b256)
    new_next = clean_multiline_text(rec.get("next_head") or "", is_b256=is_b256)

    changed = (
        new_paras != orig_paras
        or new_anchors != rec["anchor_texts"]
        or new_prev != (rec.get("prev_tail") or "")
        or new_next != (rec.get("next_head") or "")
    )

    rec["paragraphs"] = new_paras
    rec["para_labels"] = new_plabels
    rec["cut_para_idx"] = new_cut
    rec["anchor_texts"] = new_anchors
    rec["prev_tail"] = new_prev
    rec["next_head"] = new_next

    if not changed:
        return False, dict(t_rec) if t_rec is not None else None

    # Update desensitized_paragraphs temporarily by index (exact V9EntityDesensitizer sync follows later)
    rec["desensitized_paragraphs"] = [rec["desensitized_paragraphs"][i] for i in kept_old]

    if t_rec is None:
        return True, None

    new_t = dict(t_rec)
    new_t["num_orig_paras"] = len(new_paras)
    new_t["kept_para_indices"] = [old_to_new[i] for i in t_rec["kept_para_indices"] if i in old_to_new]
    if not new_t["kept_para_indices"]:
        raise ValueError(f"Teacher record {rec['sample_id']} lost all kept_para_indices after clean")
    for arr_key in (
        "para_valid_mask",
        "para_g_total",
        "para_g_book",
        "para_g_local",
        "para_r_book",
        "para_r_local",
        "para_r_sink",
        "para_r_prefix",
    ):
        new_t[arr_key] = [t_rec[arr_key][i] for i in kept_old]

    # Eliminate phantom cuts landed on dropped boilerplate lines!
    c_cut = int(t_rec["cusum_cut_idx"])
    m_cut = int(t_rec["min_g_cut_idx"])
    new_t["cusum_cut_idx"] = old_to_new[c_cut] if c_cut in old_to_new else -1
    new_t["min_g_cut_idx"] = old_to_new[m_cut] if m_cut in old_to_new else -1
    return True, new_t


def _is_adjacent_next_head(
    old_next: str,
    books: list[SourceBook],
    tb: int,
    tp_pos: int,
) -> bool:
    """Return True iff `old_next` came from adjacent `books[tb].chapters[tp_pos + 1]`."""
    if not old_next or tp_pos + 1 >= len(books[tb].chapters):
        return False
    adj_raw = books[tb].chapters[tp_pos + 1]["text"][:700]
    adj_clean = clean_multiline_text(adj_raw, is_b256=(tb == 256))
    norm_old = re.sub(r"\s+", "", old_next)
    norm_adj = re.sub(r"\s+", "", adj_clean)
    if not norm_old or not norm_adj:
        return False
    probe = norm_old[:50]
    return probe in norm_adj[:200]


def _debias_non_teacher_record(
    rec: dict[str, Any],
    prov: dict[str, Any],
    books: list[SourceBook],
    rng: random.Random,
    cc_para_bank: Sequence[tuple[int, str]],
    q_whole_ids: set[int],
    q_ch_map: dict[int, set[int]],
) -> bool:
    """Apply Option B3-50% length-shortcut and surface debiasing ONLY to non-teacher records."""
    arch = str(rec["archetype"])
    ch_lbl = int(rec["chapter_label"])
    bid = int(rec["book_id"])
    orig_paras = list(rec["paragraphs"])
    orig_plabels = list(rec["para_labels"])
    orig_desens = list(rec["desensitized_paragraphs"])
    orig_len = len(orig_paras)
    old_prev = rec.get("prev_tail") or ""
    old_next = rec.get("next_head") or ""

    paras = list(orig_paras)
    plabels = list(orig_plabels)
    desens = list(orig_desens)
    changed = False

    if arch in ("CLEAN_CONTIGUOUS", "CLEAN_POV_CUTAWAY") or arch.startswith("WHOLE_FOREIGN"):
        start = 0
        end = orig_len
        if orig_len > 10 and rng.random() < 0.50:
            tp = rng.randint(10, min(21, orig_len))
            if tp < orig_len:
                if arch == "CLEAN_POV_CUTAWAY" and old_prev != "":
                    start = 0
                elif rng.random() < 0.65:
                    start = 0
                else:
                    start = rng.randint(0, orig_len - tp)
                end = start + tp
                paras = orig_paras[start:end]
                plabels = orig_plabels[start:end]
                desens = orig_desens[start:end]
                changed = True

                # Context-boundary repair (ONLY when old_prev / old_next was non-empty!)
                if arch == "CLEAN_CONTIGUOUS":
                    if start > 0 and old_prev:
                        rec["prev_tail"] = (old_prev + "\n" + "\n".join(orig_paras[:start]))[-520:]
                    if end < orig_len and old_next:
                        rec["next_head"] = ("\n".join(orig_paras[end:]) + "\n" + old_next)[:520]
                elif arch == "CLEAN_POV_CUTAWAY":
                    if end < orig_len and old_next:
                        hits = prov["host_hits"]
                        if hits and _is_adjacent_next_head(old_next, books, hits[0][0], hits[0][1]):
                            rec["next_head"] = ("\n".join(orig_paras[end:]) + "\n" + old_next)[:520]

        # Prepend real source chapter title ONLY when start == 0 (never onto mid-chapter prose)
        if start == 0 and paras and not CH_HEAD_RE.match(paras[0].strip()) and rng.random() < 0.22:
            hits = prov["donor_hits"] if arch.startswith("WHOLE_FOREIGN") else prov["host_hits"]
            if hits:
                tb, tp_pos = hits[0]
                ch_title = clean_line_tier1(books[tb].chapters[tp_pos]["title"], is_b256=(tb == 256))
                if ch_title and 2 <= len(ch_title) <= 30:
                    paras = [ch_title] + paras
                    plabels = [plabels[0]] + plabels
                    desens = [ch_title] + desens
                    changed = True

    elif arch == "MID_CHAPTER_SPLICE":
        if rng.random() < 0.40 and prov["donor_hits"] and len(paras) < 34:
            target = rng.randint(25, 34)
            if len(paras) < target:
                cut = int(rec["cut_para_idx"])
                tail_paras = paras[cut:] if cut >= 0 else paras
                last_p = tail_paras[-1] if tail_paras else ""
                for db, dp in prov["donor_hits"]:
                    if db in q_whole_ids or (db in q_ch_map and dp in q_ch_map[db]):
                        continue
                    d_raw = books[db].chapters[dp]["paragraphs"]
                    d_clean = [
                        clean_line_tier1(p, is_b256=(db == 256), is_leading_pos=(i < 3))
                        for i, p in enumerate(d_raw)
                    ]
                    d_clean = [p for p in d_clean if p]
                    idxs = [i for i, p in enumerate(d_clean) if p == last_p]
                    if not idxs:
                        continue
                    best_idx = idxs[-1]
                    if len(idxs) > 1 and len(tail_paras) >= 2:
                        for ix in idxs:
                            if ix > 0 and d_clean[ix - 1] == tail_paras[-2]:
                                best_idx = ix
                                break
                    need = target - len(paras)
                    extra = d_clean[best_idx + 1 : best_idx + 1 + need]
                    if extra:
                        paras.extend(extra)
                        plabels.extend([1.0] * len(extra))
                        desens.extend(extra)
                        changed = True
                    break

    elif arch == "VIP_FRAGMENT_SOUP":
        cut = int(rec["cut_para_idx"])
        start_s = cut if cut >= 0 else 0
        new_ps = list(paras[:start_s])
        new_ls = list(plabels[:start_s])
        new_ds = list(desens[:start_s])
        split_happened = False
        for p, lb, dp in zip(paras[start_s:], plabels[start_s:], desens[start_s:]):
            sents = [s.strip() for s in SENT_SPLIT_RE.split(p) if s.strip()]
            if (
                len(sents) >= 2
                and len(p) >= 85
                and min(len(s) for s in sents) >= 14
                and rng.random() < 0.30
            ):
                new_ps.extend(sents)
                new_ls.extend([lb] * len(sents))
                new_ds.extend(sents)
                split_happened = True
            else:
                new_ps.append(p)
                new_ls.append(lb)
                new_ds.append(dp)
        if split_happened:
            paras = new_ps[:34]
            plabels = new_ls[:34]
            desens = new_ds[:34]
            changed = True

        if rng.random() < 0.50 and len(paras) < 34 and cc_para_bank:
            target = rng.randint(25, 34)
            if len(paras) < target:
                need = target - len(paras)
                added: list[str] = []
                attempts = 0
                while len(added) < need and attempts < need * 12:
                    attempts += 1
                    ob, cand_p = cc_para_bank[rng.randrange(len(cc_para_bank))]
                    if ob != bid:
                        added.append(cand_p)
                if added:
                    paras = (paras + added)[:34]
                    plabels = (plabels + [1.0] * len(added))[:34]
                    desens = (desens + added)[:34]
                    changed = True

    elif arch == "NON_STORY_AND_STUB" and ch_lbl == 4 and len(paras) == 5:
        roll = rng.random()
        if roll < 0.35:
            # Slice 3..4 paras preserving title + opening context
            tp = rng.randint(3, 4)
            paras = paras[:tp]
            plabels = plabels[:tp]
            desens = desens[:tp]
            changed = True
        elif roll < 0.70:
            # Split multi-sentence author note paragraphs cleanly to reach 6..9 paras
            expanded: list[str] = []
            for p in paras:
                sents = [s.strip() for s in SENT_SPLIT_RE.split(p) if s.strip()]
                if len(sents) >= 2:
                    expanded.extend(sents)
                else:
                    expanded.append(p)
            if len(expanded) > 5:
                tp = rng.randint(6, min(9, len(expanded)))
                paras = expanded[:tp]
                plabels = [0.0] * len(paras)
                desens = list(paras)
                changed = True

    if changed:
        rec["paragraphs"] = paras
        rec["para_labels"] = plabels
        rec["desensitized_paragraphs"] = desens
    return changed


def _desensitize_worker(task: tuple[list[str], list[str]]) -> list[str]:
    paras, ctx = task
    desens, _ = desensitize_chapter(paras, context_texts=ctx)
    return desens


def _sync_desensitized_subset(
    records: Sequence[dict[str, Any]],
    indices: Sequence[int],
    workers: int,
) -> None:
    if not indices:
        return
    tasks: list[tuple[list[str], list[str]]] = []
    for idx in indices:
        rec = records[idx]
        ctx = list(rec["anchor_texts"])
        if rec.get("prev_tail"):
            ctx.append(rec["prev_tail"])
        if rec.get("next_head"):
            ctx.append(rec["next_head"])
        tasks.append((rec["paragraphs"], ctx))

    if workers <= 1:
        des_results = [_desensitize_worker(t) for t in tasks]
    else:
        with ProcessPoolExecutor(max_workers=workers) as pool:
            des_results = list(pool.map(_desensitize_worker, tasks, chunksize=128))
    for idx, des in zip(indices, des_results):
        records[idx]["desensitized_paragraphs"] = des


def _write_jsonl_atomic(path: Path, records: Sequence[dict[str, Any]], validate_keys: bool = False) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    with tmp.open("w", encoding="utf-8") as f:
        for rec in records:
            out = {k: rec[k] for k in SCHEMA_KEYS} if validate_keys else rec
            f.write(json.dumps(out, ensure_ascii=False) + "\n")
    os.replace(str(tmp), str(path))


def main() -> None:
    parser = argparse.ArgumentParser(description="Surgical V9 dataset cleaning & debiasing.")
    parser.add_argument("--raw-dir", type=Path, default=DEFAULT_RAW_DIR)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--aliases-path", type=Path, default=DEFAULT_ALIASES_PATH)
    parser.add_argument("--bge-dir", type=Path, default=DEFAULT_BGE_DIR)
    parser.add_argument("--v6-dir", type=Path, default=DEFAULT_V6_DIR)
    parser.add_argument("--workers", type=int, default=min(8, os.cpu_count() or 4))
    parser.add_argument("--seed", type=int, default=20261216)
    args = parser.parse_args()

    t0 = time.perf_counter()
    if args.out_dir.resolve() == args.raw_dir.resolve():
        raise ValueError("Refusing to overwrite raw --raw-dir in place; use a separate --out-dir.")

    aliases_cfg = json.loads(args.aliases_path.read_text(encoding="utf-8"))
    books, anc_map, para_map, tail_map, head_map, sent_map = build_source_book_index(
        raw_dir=args.raw_dir,
        bge_dir=args.bge_dir,
        v6_dir=args.v6_dir,
    )
    print(f"[STEP 1] Indexed {len(books)} source books in {time.perf_counter() - t0:.2f}s", flush=True)

    # Load raw splits & teacher soft labels
    raw_train = [json.loads(ln) for ln in (args.raw_dir / "train.jsonl").open(encoding="utf-8") if ln.strip()]
    raw_val = [json.loads(ln) for ln in (args.raw_dir / "val.jsonl").open(encoding="utf-8") if ln.strip()]
    raw_teacher = {
        r["sample_id"]: r
        for r in (json.loads(ln) for ln in (args.raw_dir / "teacher_soft_labels.jsonl").open(encoding="utf-8") if ln.strip())
    }
    print(
        f"[LOAD] raw train={len(raw_train)} | raw val={len(raw_val)} | raw teacher={len(raw_teacher)}",
        flush=True,
    )

    # Validate source metadata against raw splits & build canonical post-fix book metadata table
    orig_book_meta: dict[int, tuple[int, int, str, str]] = {}
    for split_name, recs in (("train", raw_train), ("val", raw_val)):
        for r in recs:
            bid = int(r["book_id"])
            sb = books[bid]
            assert sb.title == r["book_title"], f"Book title mismatch for bid={bid}: {sb.title} != {r['book_title']}"
            orig_book_meta[bid] = (int(r["author_id"]), int(r["genre_id"]), str(r["book_title"]), split_name)
    assert len(orig_book_meta) == len(books), f"Missing books in train+val: {len(orig_book_meta)} != {len(books)}"

    fixes_by_bid = {int(fx["book_id"]): fx for fx in aliases_cfg["book_metadata_fixes"]}
    q_whole_books = {int(q["book_id"]): q for q in aliases_cfg["quarantined_whole_books"]}
    q_whole_ids = set(q_whole_books.keys())

    # Validate quarantined chapters match exact chapter_indexes
    q_ch_map: dict[int, set[int]] = {}
    for qc in aliases_cfg["quarantined_chapters"]:
        bid = int(qc["book_id"])
        pos_list = [int(p) for p in qc["positions"]]
        actual_idxs = [books[bid].chapters[p]["index"] for p in pos_list]
        if actual_idxs != [int(x) for x in qc["chapter_indexes"]]:
            raise ValueError(
                f"Quarantined chapter index mismatch for bid={bid}: {actual_idxs} != {qc['chapter_indexes']}"
            )
        q_ch_map[bid] = set(pos_list)

    explicit_q_teacher_ids = set(aliases_cfg["explicit_quarantine_teacher_ids"])

    # Compute fixed metadata per book_id
    fixed_meta: dict[int, dict[str, Any]] = {}
    for bid, sb in enumerate(books):
        old_aid, old_gid, title, split_name = orig_book_meta[bid]
        raw_canon = canonicalize_author_name(sb.raw_author, aliases_cfg)
        true_author = str(aliases_cfg["title_author_overrides"].get(sb.norm_title, raw_canon))
        true_author = canonicalize_author_name(true_author, aliases_cfg)
        aid, gid = old_aid, old_gid
        if bid in fixes_by_bid:
            fx = fixes_by_bid[bid]
            assert int(fx["old_author_id"]) == old_aid, f"bid={bid} old_author_id mismatch"
            assert int(fx["old_genre_id"]) == old_gid, f"bid={bid} old_genre_id mismatch"
            aid = int(fx["new_author_id"])
            gid = int(fx["new_genre_id"])
            true_author = canonicalize_author_name(fx["true_author"], aliases_cfg)
        assert 0 <= bid < 400, f"Out of bounds book_id={bid}"
        assert 0 <= gid < 16, f"Out of bounds genre_id={gid}"
        fixed_meta[bid] = {
            "book_id": bid,
            "author_id": aid,
            "genre_id": gid,
            "true_author": true_author,
            "title": title,
            "norm_title": sb.norm_title,
            "split": split_name,
        }

    # Verify 1-to-1 author mapping and do_not_merge invariants across all retained books
    retained_auth_to_ids: dict[str, set[int]] = defaultdict(set)
    retained_id_to_auths: dict[int, set[str]] = defaultdict(set)
    for bid, meta in fixed_meta.items():
        if bid in q_whole_ids:
            continue
        ta = meta["true_author"]
        if not ta or "__anon_" in ta or ta == meta["norm_title"]:
            raise ValueError(f"Invalid canonical author on retained book {bid}: {meta}")
        retained_auth_to_ids[ta].add(meta["author_id"])
        retained_id_to_auths[meta["author_id"]].add(ta)
    for pair in aliases_cfg["do_not_merge_pairs"]:
        a1, a2 = canonicalize_author_name(pair[0], aliases_cfg), canonicalize_author_name(pair[1], aliases_cfg)
        if a1.lower() == a2.lower() or (retained_auth_to_ids.get(a1) & retained_auth_to_ids.get(a2, set())):
            raise ValueError(f"do_not_merge_pairs violated for {pair}")
    assert all(len(v) == 1 for v in retained_auth_to_ids.values()), f"Split author IDs: {retained_auth_to_ids}"
    assert all(len(v) == 1 for v in retained_id_to_auths.values()), f"Merged author IDs: {retained_id_to_auths}"

    audit_events: list[dict[str, Any]] = []
    retained_by_split: dict[str, list[tuple[dict[str, Any], dict[str, Any]]]] = {"train": [], "val": []}
    retained_meta_by_split: dict[str, list[tuple[bool, bool]]] = {"train": [], "val": []}
    val_full_records: list[dict[str, Any]] = []
    val_full_mod_indices: list[int] = []
    kept_teacher: dict[str, dict[str, Any]] = {}
    dropped_teacher_records: list[dict[str, Any]] = []
    seen_explicit_drops: set[str] = set()
    rng = random.Random(args.seed)

    # Step 2 + 3 + 4: Filter, fix metadata, trace & relabel WFSA, Tier-1 clean & remap
    modified_indices: dict[str, list[int]] = {"train": [], "val": []}

    for split_name, raw_recs in (("train", raw_train), ("val", raw_val)):
        for rec in raw_recs:
            sid = str(rec["sample_id"])
            bid = int(rec["book_id"])
            arch = str(rec["archetype"])
            is_teacher = sid in raw_teacher
            prov = _trace_record_provenance(rec, anc_map, para_map, tail_map, head_map, sent_map)

            drop_reason: str | None = None
            drop_detail: str = ""

            if sid in explicit_q_teacher_ids:
                drop_reason = "explicit_quarantine_teacher_id"
                seen_explicit_drops.add(sid)
            elif bid in q_whole_ids:
                drop_reason = "quarantined_whole_book_host"
                drop_detail = q_whole_books[bid]["reason"]
            elif any(b2 in q_ch_map and p2 in q_ch_map[b2] for (b2, p2) in prov["host_hits"]):
                drop_reason = "quarantined_host_chapter"
                drop_detail = str(prov["host_hits"])
            elif any(b2 in q_ch_map and p2 in q_ch_map[b2] for (b2, p2) in prov["anc_hits"]):
                drop_reason = "quarantined_anchor_chapter"
                drop_detail = str(sorted(prov["anc_hits"]))
            elif any(
                b2 in q_ch_map and p2 in q_ch_map[b2]
                for (b2, p2) in (prov["prev_hits"] | prov["next_h_hits"])
            ):
                drop_reason = "quarantined_prev_next_chapter"
                drop_detail = str(sorted(prov["prev_hits"] | prov["next_h_hits"]))
            elif any(
                b2 in q_whole_ids or (b2 in q_ch_map and p2 in q_ch_map[b2])
                for (b2, p2) in (prov["donor_hits"] + list(prov["next_d_hits"]) + list(prov["soup_hits"]))
            ):
                drop_reason = "quarantined_donor_book_or_chapter"
                drop_detail = str(prov["donor_hits"][:2] or list(prov["soup_hits"])[:2])
            else:
                all_text_chunks = (
                    list(rec["paragraphs"])
                    + list(rec["anchor_texts"])
                    + [rec.get("prev_tail") or "", rec.get("next_head") or ""]
                )
                for chunk in all_text_chunks:
                    m = PATTERN_FALLBACK_QUARANTINE.search(chunk)
                    if m:
                        drop_reason = "quarantined_pattern_hit"
                        drop_detail = m.group(0)
                        break

            # Step 3: Metadata fixes & WFSA purity checks
            if drop_reason is None:
                h_meta = fixed_meta[bid]
                rec["author_id"] = h_meta["author_id"]
                rec["genre_id"] = h_meta["genre_id"]

                if arch == "WHOLE_FOREIGN_SAME_AUTHOR":
                    if not prov["donor_hits"]:
                        raise ValueError(f"Unmatched WFSA donor for {sid} (book={bid})")
                    dbid = prov["donor_hits"][0][0]
                    if dbid == bid:
                        drop_reason = "duplicate_book_collision"
                        drop_detail = f"donor_book_id=={bid}"
                    else:
                        d_meta = fixed_meta[dbid]
                        if d_meta["author_id"] != h_meta["author_id"]:
                            if split_name == "val":
                                drop_reason = "false_wfsa_val_dropped"
                                drop_detail = (
                                    f"host_auth={h_meta['true_author']}({h_meta['author_id']}) "
                                    f"donor={dbid}:{d_meta['true_author']}({d_meta['author_id']})"
                                )
                            else:
                                new_arch = (
                                    "WHOLE_FOREIGN_SAME_GENRE"
                                    if d_meta["genre_id"] == h_meta["genre_id"]
                                    else "WHOLE_FOREIGN_CROSS_GENRE"
                                )
                                rec["archetype"] = new_arch
                                audit_events.append(
                                    {
                                        "action": "RELABEL_WFSA",
                                        "split": split_name,
                                        "sample_id": sid,
                                        "book_id": bid,
                                        "donor_book_id": dbid,
                                        "old_archetype": arch,
                                        "new_archetype": new_arch,
                                        "is_teacher": is_teacher,
                                    }
                                )
                elif arch == "WHOLE_FOREIGN_SAME_GENRE" and prov["donor_hits"]:
                    dbid = prov["donor_hits"][0][0]
                    if dbid == bid:
                        drop_reason = "duplicate_book_collision"
                        drop_detail = f"donor_book_id=={bid}"
                    elif fixed_meta[dbid]["author_id"] == h_meta["author_id"]:
                        # Repair split-author 金庸/月关 false WFSG into pure WFSA so style_match isn't contradicted
                        rec["archetype"] = "WHOLE_FOREIGN_SAME_AUTHOR"
                        audit_events.append(
                            {
                                "action": "RELABEL_WFSG_TO_WFSA",
                                "split": split_name,
                                "sample_id": sid,
                                "book_id": bid,
                                "donor_book_id": dbid,
                                "old_archetype": arch,
                                "new_archetype": "WHOLE_FOREIGN_SAME_AUTHOR",
                                "is_teacher": is_teacher,
                            }
                        )
                elif arch == "NON_STORY_AND_STUB" and int(rec["chapter_label"]) == 1:
                    joined_txt = " ".join(rec["paragraphs"])
                    is_placeholder_stub = any(
                        tok in joined_txt
                        for tok in (
                            "章节内容正在手打中",
                            "正在加载章节内容中",
                            "当前章节内容未加载",
                            "本章节转码失败",
                        )
                    )
                    if is_placeholder_stub:
                        rec["chapter_label"] = 4
                        audit_events.append(
                            {
                                "action": "RELABEL_STUB_TO_NON_STORY",
                                "split": split_name,
                                "sample_id": sid,
                                "book_id": bid,
                                "old_label": 1,
                                "new_label": 4,
                                "is_teacher": is_teacher,
                            }
                        )
                    else:
                        drop_reason = "duplicate_chapter_repeat_poison"
                        drop_detail = f"same_book_repeat_as_label1 (n_p={len(rec['paragraphs'])})"

            if drop_reason is not None:
                if sid in explicit_q_teacher_ids:
                    seen_explicit_drops.add(sid)
                audit_events.append(
                    {
                        "action": "DROP",
                        "split": split_name,
                        "sample_id": sid,
                        "book_id": bid,
                        "archetype": arch,
                        "is_teacher": is_teacher,
                        "reason": drop_reason,
                        "detail": drop_detail,
                    }
                )
                if is_teacher:
                    dropped_teacher_records.append(
                        {
                            "sample_id": sid,
                            "affected_book_id": bid,
                            "title": fixed_meta[bid]["title"],
                            "reason": drop_reason,
                        }
                    )
                continue

            # Step 4: Tier-1 cleaning + monotonic remapping
            t_in = raw_teacher.get(sid)
            t1_changed, new_t = clean_record_fields_and_remap(rec, t_in)

            retained_by_split[split_name].append((rec, prov))
            retained_meta_by_split[split_name].append((is_teacher, t1_changed))
            if split_name == "val":
                val_full_idx = len(val_full_records)
                val_full_records.append(copy.deepcopy(rec))
                if t1_changed:
                    val_full_mod_indices.append(val_full_idx)
            if new_t is not None:
                kept_teacher[sid] = new_t

        # Step 5: Build split-scoped retained CLEAN_CONTIGUOUS paragraph bank, then debias non-teacher records
        cc_para_bank: list[tuple[int, str]] = [
            (int(r["book_id"]), p)
            for r, _ in retained_by_split[split_name]
            if str(r["archetype"]) == "CLEAN_CONTIGUOUS"
            for p in r["paragraphs"]
            if p
        ]
        for idx_in_split, ((rec, prov), (is_teacher, t1_changed)) in enumerate(
            zip(retained_by_split[split_name], retained_meta_by_split[split_name])
        ):
            debias_changed = False
            if not is_teacher:
                debias_changed = _debias_non_teacher_record(
                    rec,
                    prov,
                    books,
                    rng,
                    cc_para_bank=cc_para_bank,
                    q_whole_ids=q_whole_ids,
                    q_ch_map=q_ch_map,
                )
            if t1_changed or debias_changed:
                modified_indices[split_name].append(idx_in_split)

    missing_explicit = explicit_q_teacher_ids - seen_explicit_drops
    if missing_explicit:
        raise RuntimeError(f"Explicit quarantine teacher IDs not removed: {sorted(missing_explicit)}")
    if len(kept_teacher) < 1000:
        raise RuntimeError(f"Retained teacher count {len(kept_teacher)} < required 1,000 floor!")

    print(
        f"[CLEAN & DEBIAS] train={len(raw_train)}->{len(retained_by_split['train'])} "
        f"(mod={len(modified_indices['train'])}), "
        f"val={len(raw_val)}->{len(retained_by_split['val'])} "
        f"(mod={len(modified_indices['val'])}), "
        f"teacher={len(raw_teacher)}->{len(kept_teacher)}",
        flush=True,
    )

    # Step 4c/5b: Parallel V9EntityDesensitizer re-sync ONLY on modified records (+ val_full_chapter Tier-1 changes)
    t_des0 = time.perf_counter()
    for split_name in ("train", "val"):
        split_recs = [rec for rec, _ in retained_by_split[split_name]]
        _sync_desensitized_subset(split_recs, modified_indices[split_name], args.workers)
    _sync_desensitized_subset(val_full_records, val_full_mod_indices, args.workers)

    print(
        f"[DESENSITIZE] Synced modified records (val_full_mod={len(val_full_mod_indices)}) "
        f"in {time.perf_counter() - t_des0:.2f}s",
        flush=True,
    )

    train_out = [rec for rec, _ in retained_by_split["train"]]
    val_out = [rec for rec, _ in retained_by_split["val"]]
    teacher_out = [kept_teacher[sid] for sid in raw_teacher if sid in kept_teacher]

    # Step 6: Build audit_manifest.jsonl (compatible with train_student.verify_audit_manifest)
    now_utc = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    manifest_rows: list[dict[str, Any]] = []
    for bid, sb in enumerate(books):
        meta = fixed_meta[bid]
        if bid in q_whole_ids:
            manifest_rows.append(
                {
                    "record_type": "book",
                    "book_id": bid,
                    "split": meta["split"],
                    "title": meta["title"],
                    "true_author": meta["true_author"],
                    "author_id": meta["author_id"],
                    "genre_id": meta["genre_id"],
                    "verdict": "QUARANTINE_BOOK",
                    "reason": q_whole_books[bid]["reason"],
                    "audit_source": "surgical_clean_v9",
                    "audit_timestamp": now_utc,
                }
            )
            continue

        dropped_pos = sorted(q_ch_map.get(bid, set()))
        retained_pos = [p for p in range(len(sb.chapters)) if p not in q_ch_map.get(bid, set())]
        first_ch = sb.chapters[retained_pos[0]]
        last_ch = sb.chapters[retained_pos[-1]]
        h_cat = extract_entities([first_ch["text"][:1800]])
        t_cat = extract_entities([last_ch["text"][:1800]])
        manifest_rows.append(
            {
                "record_type": "book",
                "book_id": bid,
                "split": meta["split"],
                "title": meta["title"],
                "true_author": meta["true_author"],
                "author_id": meta["author_id"],
                "genre_id": meta["genre_id"],
                "retained_chapters": len(retained_pos),
                "dropped_chapters": dropped_pos,
                "head_entities": list(h_cat.persons[:5]),
                "tail_entities": list(t_cat.persons[:5]),
                "verdict": "PASS",
                "audit_source": "surgical_clean_v9",
                "audit_timestamp": now_utc,
            }
        )

    # Add Gate-3 exonerated hard positives & quarantined teacher sample provenance
    train_id_to_rec = {r["sample_id"]: r for r in train_out}
    val_id_to_rec = {r["sample_id"]: r for r in val_out}
    all_id_to_rec = {**train_id_to_rec, **val_id_to_rec}
    for ex_entry in aliases_cfg["exonerated_hard_positives"]:
        ebid = int(ex_entry["book_id"])
        expected_title = normalize_title(ex_entry["title"])
        for esid in ex_entry.get("sample_ids", []):
            if esid in kept_teacher or esid.startswith("val_"):
                assert esid in all_id_to_rec, f"Exonerated sample {esid} missing from retained train/val"
                actual_rec = all_id_to_rec[esid]
                actual_title = normalize_title(actual_rec["book_title"])
                assert int(ebid) == int(actual_rec["book_id"]), (
                    f"Exonerated sample {esid} book_id mismatch: "
                    f"author_aliases.json={ebid} != dataset={actual_rec['book_id']}"
                )
                assert actual_title == expected_title, (
                    f"Exonerated sample {esid} title mismatch: "
                    f"dataset={actual_title!r} != author_aliases.json={expected_title!r}"
                )
                manifest_rows.append(
                    {
                        "record_type": "teacher_gate3",
                        "sample_id": esid,
                        "book_id": ebid,
                        "title": ex_entry["title"],
                        "verdict": "PASS",
                        "gate3_disposition": "EXONERATED_HARD_POSITIVE",
                        "note": ex_entry["note"],
                        "audit_source": "author_aliases.json",
                        "audit_timestamp": now_utc,
                    }
                )
    for dt in dropped_teacher_records:
        # Use book_id=-1 (retained book_id lives on affected_book_id) so verify_audit_manifest sees strictly PASS for all used books
        manifest_rows.append(
            {
                "record_type": "teacher_gate3",
                "sample_id": dt["sample_id"],
                "book_id": -1,
                "affected_book_id": dt["affected_book_id"],
                "title": dt["title"],
                "verdict": "QUARANTINED",
                "reason": dt["reason"],
                "audit_source": "surgical_clean_v9",
                "audit_timestamp": now_utc,
            }
        )

    # Atomic writes into ml/data_cache_clean/
    args.out_dir.mkdir(parents=True, exist_ok=True)
    _write_jsonl_atomic(args.out_dir / "train.jsonl", train_out, validate_keys=True)
    _write_jsonl_atomic(args.out_dir / "val.jsonl", val_out, validate_keys=True)
    _write_jsonl_atomic(args.out_dir / "val_full_chapter.jsonl", val_full_records, validate_keys=True)
    _write_jsonl_atomic(args.out_dir / "teacher_soft_labels.jsonl", teacher_out)
    _write_jsonl_atomic(args.out_dir / "surgical_clean_audit.jsonl", audit_events)
    _write_jsonl_atomic(args.out_dir / "audit_manifest.jsonl", manifest_rows)

    # Drop-in compatibility validation using train_student.py loaders directly
    cfg = build_student_config(num_adv_books=400, num_adv_genres=16)
    loaded_tr = load_jsonl_records(args.out_dir / "train.jsonl", cfg, split_name="train")
    loaded_va = load_jsonl_records(args.out_dir / "val.jsonl", cfg, split_name="val")
    loaded_vf = load_jsonl_records(args.out_dir / "val_full_chapter.jsonl", cfg, split_name="val_full_chapter")
    assert len(loaded_vf) == len(loaded_va), (
        f"val_full_chapter length {len(loaded_vf)} != val length {len(loaded_va)}"
    )
    assert [r["sample_id"] for r in loaded_vf] == [r["sample_id"] for r in loaded_va], (
        "val_full_chapter sample_ids diverged from val"
    )
    loaded_t = load_teacher_soft_labels(
        args.out_dir / "teacher_soft_labels.jsonl",
        loaded_tr,
        dry_run=False,
        allow_missing_teacher=False,
        min_teacher_samples=1000,
    )
    audited_books = verify_audit_manifest(args.out_dir / "audit_manifest.jsonl", loaded_tr, loaded_va)
    assert len(loaded_t) == len(teacher_out), "Teacher alignment mismatch!"
    assert len(train_id_to_rec) == len(loaded_tr)

    drop_reasons = Counter(e["reason"] for e in audit_events if e["action"] == "DROP")
    print(f"\n=== SURGICAL CLEAN COMPLETE ({time.perf_counter() - t0:.1f}s) ===")
    print(f"TRAIN: {len(raw_train)} -> {len(loaded_tr)} | VAL: {len(raw_val)} -> {len(loaded_va)}")
    print(f"TEACHER: {len(raw_teacher)} -> {len(loaded_t)} | AUDITED_BOOKS: {len(audited_books)}")
    print(f"DROP_REASONS: {dict(drop_reasons)}")
    print(f"WRITTEN TO: {args.out_dir}")


if __name__ == "__main__":
    main()
