#!/usr/bin/env python3
"""CPU/Network-only sharded live crawler + Gate-1 validator for Blind-1000 evaluation/corpus.

Discovers unseen Chinese novels across 6 live sources and 13 genres, partitions
deterministically across N shards (by normalized title hash), samples 3 spans
(pos 4..9, ~45%, ~85-95%; 18 chapters total, >=14 clean required), applies Tier-1
cleaning, enforces zero-leakage title + 24-gram shingle exclusion against all 9
existing corpora, and supports cross-shard merging with global 24-gram dedup.

STRICTLY CPU/NETWORK ONLY (zero GPU/MPS/MLX imports or device usage).
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, as_completed, wait
import fcntl
import glob
import hashlib
import html as html_lib
import json
import os
from pathlib import Path
import pickle
import random
import re
import sys
import threading
import time
import urllib.parse
import zlib

from bs4 import BeautifulSoup
import requests

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.data.build_dataset import (  # noqa: E402
    HEADER_APPEAL_INLINE_RE,
    HEADER_APPEAL_LINE_RE,
    TIER1_INLINE_RULES,
    TIER1_LINE_DROP_RULES,
    clean_paragraph_line,
)
from ml.data.crawl_extra_books import (  # noqa: E402
    BGE_EVAL_DIR,
    CHROME_LINE_RE,
    DIRTY_MARKERS,
    INLINE_CHROME_RE,
    NOTICE_START_RE,
    NOTICE_TITLE_RE,
    V6_EVAL_DIR,
    _decode_bytes,
    canonicalize_author,
    load_author_aliases,
    normalize_title,
)

# ---------------------------------------------------------------------------
# Constants & Exclusion Paths (read-only)
# ---------------------------------------------------------------------------

EXCLUSION_CORPUS_PATHS: tuple[Path, ...] = (
    REPO_ROOT / "ml/data_cache_clean/train.jsonl",
    REPO_ROOT / "ml/data_cache_clean/val.jsonl",
    REPO_ROOT / "ml/data_cache/extra_train_books.json",
    BGE_EVAL_DIR / "corpus_200.json",
    BGE_EVAL_DIR / "corpus_holdout_100.json",
    BGE_EVAL_DIR / "corpus_widespan_40.json",
    BGE_EVAL_DIR / "corpus_multigenre.json",
    V6_EVAL_DIR / "kouwen_real_full_tail.json",
    V6_EVAL_DIR / "real_pirate_samples.json",
)

DEFAULT_EXCLUSION_CACHE = Path("/tmp/v9_blind1000_exclusion_cache_v1.pkl")
DEFAULT_DISCOVERY_CACHE = Path("/tmp/v9_blind1000_discovery_cache_v1.json")

TARGET_GENRES: tuple[str, ...] = (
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
    "military_spy",
)

HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 "
        "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    ),
    "Accept-Language": "zh-CN,zh;q=0.9",
}

INVALID_AUTHORS = frozenset(
    {"", "未知", "佚名", "匿名", "网络作者", "无", "admin", "null", "none", "暂无"}
)

# Additional Tier-1 / surgical appeal filters from clean_dataset_surgical.py
B256_APPEAL_LINE_RE = re.compile(
    r"^(?:[，,、\s]*(?:推荐收藏支持老鱼|需要大家的推荐和收藏|求收藏求推荐|求推荐[，,。]?\s*求收藏)[^\n]{0,24}$"
    r"|[―—\-=*·]{4,}\s*正文如下[:：]?\s*[―—\-=*·]*$)"
)
B256_APPEAL_INLINE_RE = re.compile(
    r"[【\[（(][^】\]）)]*(?:求推荐|求收藏|求月票)[^】\]）)]*[】\]）)]"
    r"|需要大家的推荐和收藏】"
    r"|[…，,\s]*(?:推荐收藏支持老鱼[，,]?\s*(?:谢谢各位[！!]*)?|需要大家的推荐和收藏[！!]*\s*(?:老鱼拜谢[！!]*)?|求推荐[，,。]?\s*求收藏[！!。]?)"
)
R16_XINSHU_APPEAL_RE = re.compile(r"【[^】\n]*新书期急需点击[^】\n]*】")
EXTRA_CHROME_LINE_RE = re.compile(
    r"(?i)(?:xbotaodz\.info|kk169\.la|2kk\.la|wxscs\.com|sangshixs\.com|luoxiadushu\.com|"
    r"快眼看书|万相书城|九九藏书网|爱看小说|落霞读书|穿越小说网)"
)

EXTRA_NOTICE_START_RE = re.compile(
    r"^(?:各位书友|今天请假|抱歉今天|本月总结|求个月票|上架感言|新书发布|求订阅|求推荐票|请假条)"
)
ANTI_PIRACY_RE = re.compile(
    r"(?:此为|这是|本章为)?防盗章(?:节)?|防盗版内容|先发后改|占坑待更|稍后替换为正确章节|"
    r"本章内容重复|重复章节|正在更新中.{0,12}稍后刷新|防盗.{0,8}请.{0,8}(?:刷新|稍后|订阅正版)"
)
TOC_RESTART_CH1_RE = re.compile(
    r"^(?:正文\s*)?(?:第\s*[一1]\s*章|楔子|内容简介)(?:\s|$|[：:·\-—])"
)
TOC_VOLUME_RE = re.compile(r"[卷部篇集]")
TOC_CH_NUM_RE = re.compile(
    r"(?:第\s*([零〇一二两三四五六七八九十百千万\d]+)\s*[章节回话]|^\s*(\d+)[.、\s])"
)

NON_ALNUM_CJK_RE = re.compile(r"[^\u4e00-\u9fffA-Za-z0-9]+")
TITLE_KEY_STRIP_RE = re.compile(r"[\s·•・:：\-—_《》【】\[\]（）()]+")

# Preferred source ordering (fastest/cleanest first)
SOURCE_PRIORITY: dict[str, int] = {
    "wxscs": 0,
    "sangshixs": 1,
    "kk169": 2,
    "xbotaodz": 3,
    "luoxiadushu": 4,
    "2kk": 5,
}

SOURCE_LABELS: dict[str, str] = {
    "wxscs": "wxscs.com",
    "sangshixs": "sangshixs.com",
    "kk169": "kk169.la",
    "xbotaodz": "xbotaodz.info",
    "luoxiadushu": "luoxiadushu.com",
    "2kk": "m.2kk.la",
}

# ---------------------------------------------------------------------------
# Normalization & Shingling Helpers
# ---------------------------------------------------------------------------


def make_title_key(title: str) -> str:
    nt = normalize_title(title)
    return TITLE_KEY_STRIP_RE.sub("", nt).lower()


def compact_text(text: str) -> str:
    return NON_ALNUM_CJK_RE.sub("", text)


def shingle_hash_64(shingle_24: str) -> int:
    """Fast deterministic 64-bit hash via split-CRC32 on UTF-8 bytes."""
    b = shingle_24.encode("utf-8")
    mid = len(b) >> 1
    return (zlib.crc32(b[:mid]) << 32) | zlib.crc32(b[mid:])


def extract_shingle_hashes(text: str, step: int = 1, k: int = 24) -> list[int]:
    c = compact_text(text)
    n = len(c)
    if n < k:
        return []
    out: list[int] = []
    for i in range(0, n - k + 1, step):
        sh = c[i : i + k]
        if len(set(sh)) >= 6:
            out.append(shingle_hash_64(sh))
    return out


def shard_for_title(norm_title: str, num_shards: int) -> int:
    return zlib.crc32(norm_title.encode("utf-8")) % num_shards


def _parse_cn_or_int(raw: str) -> int | None:
    if not raw:
        return None
    if raw.isdigit():
        return int(raw)
    digits = {"零": 0, "〇": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}
    units = {"十": 10, "百": 100, "千": 1000, "万": 10000}
    total = 0
    section = 0
    num = 0
    seen = False
    for ch in raw:
        if ch in digits:
            num = digits[ch]
            seen = True
        elif ch in units:
            u = units[ch]
            if u == 10000:
                section = (section + num) * u
                total += section
                section = 0
                num = 0
            else:
                if num == 0 and not seen:
                    num = 1
                section += num * u
                num = 0
            seen = True
        else:
            return None
    val = total + section + num
    return val if seen and val > 0 else None


def extract_chapter_num(ch_title: str) -> int | None:
    m = TOC_CH_NUM_RE.search(ch_title or "")
    if not m:
        return None
    tok = m.group(1) or m.group(2) or ""
    return _parse_cn_or_int(tok)


# ---------------------------------------------------------------------------
# Genre Inference across 13 Target Genres
# ---------------------------------------------------------------------------

_KW_WESTERN_FANTASY = re.compile(r"魔法|巫师|领主|精灵|骑士|奥术|斗气|西幻|异界|法师|教廷|霍格沃茨|蒸汽|克苏鲁|魔兽|龙族|吸血鬼|巫妖|魔药|魔导|勇者|地下城与|矮人|兽人|圣骑士")
_KW_MILITARY_SPY = re.compile(r"特种兵|谍战|军统|特工|狙击|潜伏|雇佣兵|抗战|抗日|八路|远征军|军旅|兵王|狼牙|雪豹|特战|亮剑|军工|二战|国防|特种部队|战场|铁血|佣兵|团长|旅长|师长|军长|谍影|红警|海战|空战|舰队|潜艇|装甲")
_KW_WUXIA = re.compile(r"武侠|江湖|大侠|镖局|锦衣卫|少林|武当|剑客|刀客|武林|侠客|神雕|射雕|倚天|天龙|飞狐|笑傲|华山|六扇门|综武|神捕|捕快|明教|丐帮|峨眉|昆仑|唐门|陆小凤|楚留香|小李飞刀|绝代双骄|大唐双龙")
_KW_XIANXIA = re.compile(r"修仙|仙侠|修真|灵根|筑基|金丹|元婴|渡劫|飞升|长生|仙族|道果|仙途|炼丹|剑修|宗门|仙界|合欢宗|青云")
_KW_URBAN_SUPERNATURAL = re.compile(r"灵气|高武|御兽|超凡|武道|气血|武者|武馆|全民觉醒|异兽|凶兽|异能|诡异|都市修仙|天师|道士|风水|鉴宝|透视|神医|觉醒|捉鬼|阴阳|茅山|镇魂|诡秘|鬼差|神豪|古武|异界入侵")
_KW_ANCIENT_ROMANCE = re.compile(r"夫君|婆家|出族|休夫|和离|宠妻|王爷|皇帝|皇妃|贵妃|皇后|世子|侯爷|嫡女|庶女|清穿|古言|太子|郡主|王妃|暴君|摄政王|将军府|通房|闺阁|娘子|嫁|侯府|宫斗|宅斗")
_KW_MODERN_ROMANCE = re.compile(r"总裁|甜宠|婚|恋|竹马|校草|白月光|豪门|娱乐圈|暗恋|离婚|闪婚|娇妻|偏执|病娇|青梅|影帝|顶流|恋综")
_KW_MYSTERY_HORROR = re.compile(r"悬疑|推理|破案|刑侦|法医|鬼|怪谈|恐怖|惊悚|盗墓|冥婚|凶案|侦探|凶手|诡|灵异|密室|阴间|尸")
_KW_GAME_ESPORTS = re.compile(r"网游|电竞|游戏|全息|联盟|王者|荣耀|副本|玩家|NPC|公会|职业选手|LOL|吃鸡|刷怪|领地|领主游戏|赛区|夺冠|中单|打野")
_KW_SCIFI = re.compile(r"科幻|星际|末世|机甲|太空|虫族|废土|丧尸|赛博|宇宙|文明|基因|星海|人工智能|银河|战舰|黑科技")
_KW_HISTORICAL = re.compile(r"大明|大唐|大宋|大秦|三国|汉朝|明朝|宋朝|清朝|民国|朱元璋|崇祯|李世民|曹操|丞相|皇帝|科举|造反|皇位|帝国|乱世")


def infer_genre(default_genre: str, title: str, snippet: str = "") -> str:
    text = f"{title} {snippet[:120]}"
    if default_genre in ("eastern_fantasy", "western_fantasy"):
        if _KW_WESTERN_FANTASY.search(text):
            return "western_fantasy"
        if _KW_WUXIA.search(title) and not _KW_XIANXIA.search(text):
            return "wuxia"
        if _KW_MYSTERY_HORROR.search(title):
            return "mystery_horror"
        if _KW_GAME_ESPORTS.search(title):
            return "game_esports"
        if _KW_XIANXIA.search(text):
            return "xianxia"
        return default_genre
    if default_genre in ("xianxia", "wuxia"):
        if _KW_WUXIA.search(text) and not _KW_XIANXIA.search(text):
            return "wuxia"
        if _KW_XIANXIA.search(text):
            return "xianxia"
        return default_genre
    if default_genre in ("historical", "military_spy"):
        if _KW_ANCIENT_ROMANCE.search(title):
            return "ancient_romance"
        if _KW_MILITARY_SPY.search(text):
            return "military_spy"
        if _KW_WUXIA.search(title) and not _KW_HISTORICAL.search(title):
            return "wuxia"
        if _KW_HISTORICAL.search(text):
            return "historical"
        return default_genre
    if default_genre in ("urban", "urban_supernatural", "modern_romance"):
        if _KW_MILITARY_SPY.search(title) and not _KW_MODERN_ROMANCE.search(title):
            return "military_spy"
        if _KW_GAME_ESPORTS.search(title) and not _KW_MODERN_ROMANCE.search(title):
            return "game_esports"
        if _KW_URBAN_SUPERNATURAL.search(text):
            return "urban_supernatural"
        if _KW_ANCIENT_ROMANCE.search(text):
            return "ancient_romance"
        if _KW_MODERN_ROMANCE.search(text):
            return "modern_romance"
        return default_genre
    if default_genre in ("ancient_romance", "modern_romance"):
        if _KW_ANCIENT_ROMANCE.search(text):
            return "ancient_romance"
        if _KW_MODERN_ROMANCE.search(text):
            return "modern_romance"
        return default_genre
    if default_genre in ("scifi", "mystery_horror", "game_esports"):
        if _KW_GAME_ESPORTS.search(text):
            return "game_esports"
        if _KW_MYSTERY_HORROR.search(text):
            return "mystery_horror"
        if _KW_SCIFI.search(text):
            return "scifi"
        return default_genre
    return default_genre if default_genre in TARGET_GENRES else "eastern_fantasy"


# ---------------------------------------------------------------------------
# Strict Zero-Leakage Exclusion Index (All 9 Corpora)
# ---------------------------------------------------------------------------


class ExclusionIndex:
    def __init__(
        self,
        excluded_titles: set[str],
        excluded_title_keys: set[str],
        known_authors: set[str],
        excluded_shingles: set[int],
    ) -> None:
        self.excluded_titles = excluded_titles
        self.excluded_title_keys = excluded_title_keys
        self.known_authors = known_authors
        self.excluded_shingles = excluded_shingles

    def is_title_excluded(self, title: str) -> bool:
        nt = normalize_title(title)
        if not nt:
            return True
        if nt in self.excluded_titles:
            return True
        if make_title_key(nt) in self.excluded_title_keys:
            return True
        return False

    def count_shingle_hits(self, chapters: list[dict]) -> int:
        matched: set[int] = set()
        for ch in chapters:
            for h in extract_shingle_hashes(ch.get("text", ""), step=1):
                if h in self.excluded_shingles:
                    matched.add(h)
                    if len(matched) >= 4:
                        return len(matched)
        return len(matched)


def _corpus_files_signature() -> list[tuple[str, int, int]]:
    sig: list[tuple[str, int, int]] = []
    for p in EXCLUSION_CORPUS_PATHS:
        if p.is_file():
            st = p.stat()
            sig.append((str(p), st.st_mtime_ns, st.st_size))
        else:
            sig.append((str(p), 0, 0))
    return sig


def load_exclusion_index(
    cache_path: Path | None = DEFAULT_EXCLUSION_CACHE,
    use_cache: bool = True,
) -> ExclusionIndex:
    aliases_cfg = load_author_aliases()
    sig = _corpus_files_signature()

    if use_cache and cache_path is not None:
        lock_path = Path(str(cache_path) + ".lock")
        lock_path.parent.mkdir(parents=True, exist_ok=True)
        with lock_path.open("w") as lf:
            fcntl.flock(lf.fileno(), fcntl.LOCK_EX)
            if cache_path.is_file():
                try:
                    with cache_path.open("rb") as f:
                        payload = pickle.load(f)
                    if payload.get("sig") == sig:
                        return ExclusionIndex(
                            excluded_titles=payload["excluded_titles"],
                            excluded_title_keys=payload["excluded_title_keys"],
                            known_authors=payload["known_authors"],
                            excluded_shingles=payload["excluded_shingles"],
                        )
                except Exception:
                    pass
            idx = _build_exclusion_index_uncached(aliases_cfg)
            tmp = cache_path.with_name(cache_path.name + f".tmp.{os.getpid()}")
            with tmp.open("wb") as f:
                pickle.dump(
                    {
                        "sig": sig,
                        "excluded_titles": idx.excluded_titles,
                        "excluded_title_keys": idx.excluded_title_keys,
                        "known_authors": idx.known_authors,
                        "excluded_shingles": idx.excluded_shingles,
                    },
                    f,
                    protocol=pickle.HIGHEST_PROTOCOL,
                )
            os.replace(str(tmp), str(cache_path))
            return idx

    return _build_exclusion_index_uncached(aliases_cfg)


def _build_exclusion_index_uncached(aliases_cfg: dict) -> ExclusionIndex:
    t0 = time.monotonic()
    excluded_titles: set[str] = set()
    excluded_title_keys: set[str] = set()
    known_authors: set[str] = set()
    excluded_shingles: set[int] = set()
    seen_texts: set[str] = set()

    def _add_title(raw_t: str) -> None:
        nt = normalize_title(raw_t)
        if nt:
            excluded_titles.add(nt)
            excluded_title_keys.add(make_title_key(nt))

    def _add_author(raw_a: str) -> None:
        ca = canonicalize_author(str(raw_a or ""), aliases_cfg)
        if ca and ca not in INVALID_AUTHORS and "__anon_" not in ca:
            known_authors.add(ca.lower())

    def _add_text(text: str) -> None:
        if not text or len(text) < 24 or text in seen_texts:
            return
        seen_texts.add(text)
        excluded_shingles.update(extract_shingle_hashes(text, step=8))

    # Exclude quarantined whole books from author_aliases.json as well
    for qb in aliases_cfg.get("quarantined_whole_books", []):
        _add_title(qb.get("title", ""))

    for p in EXCLUSION_CORPUS_PATHS:
        if not p.is_file():
            raise FileNotFoundError(f"Required exclusion corpus missing: {p}")
        if p.suffix == ".jsonl":
            with p.open("r", encoding="utf-8") as f:
                for line in f:
                    if not line.strip():
                        continue
                    rec = json.loads(line)
                    _add_title(rec.get("book_title", ""))
                    for k in ("anchor_texts", "paragraphs"):
                        items = rec.get(k, [])
                        if items:
                            _add_text("\n".join(str(x) for x in items))
                            for x in items:
                                _add_text(str(x))
                    for k in ("prev_tail", "next_head"):
                        val = rec.get(k, "")
                        if val:
                            _add_text(str(val))
        else:
            data = json.loads(p.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                if "books" in data:
                    for b in data["books"]:
                        _add_title(b.get("title") or b.get("bookName") or "")
                        _add_author(b.get("author", ""))
                        for k in ("chapters", "rawFront", "anchors", "tail", "altChapters"):
                            for ch in b.get(k, []):
                                _add_text(str(ch.get("text", "")))
                if "chapters" in data:
                    _add_title(data.get("title", ""))
                    _add_author(data.get("author", ""))
                    for ch in data["chapters"]:
                        _add_text(str(ch.get("text", "")))
                for k in ("controls", "livePirateBooks"):
                    for b in data.get(k, []):
                        _add_title(b.get("bookName") or b.get("title") or "")
                        _add_author(b.get("author", ""))
                        for ch in b.get("chapters", []):
                            _add_text(str(ch.get("text", "")))

    print(
        f"[exclusion-index] built in {time.monotonic()-t0:.2f}s "
        f"titles={len(excluded_titles)} known_authors={len(known_authors)} "
        f"shingles={len(excluded_shingles)} unique_texts={len(seen_texts)}",
        flush=True,
    )
    return ExclusionIndex(
        excluded_titles=excluded_titles,
        excluded_title_keys=excluded_title_keys,
        known_authors=known_authors,
        excluded_shingles=excluded_shingles,
    )


# ---------------------------------------------------------------------------
# Polite HTTP Client (Retries + Per-Source Rate Limit + Semaphore)
# ---------------------------------------------------------------------------

_THREAD_LOCAL = threading.local()
_SOURCE_SEMS: dict[str, threading.Semaphore] = {}
_SOURCE_RATE_LOCKS: dict[str, threading.Lock] = {}
_SOURCE_LAST_REQ: dict[str, float] = {}
_LOCK_INIT = threading.Lock()
_SOURCE_FAILS: Counter[str] = Counter()
_DEAD_SOURCES: set[str] = set()

MIN_REQ_INTERVAL: dict[str, float] = {
    "wxscs": 0.12,
    "sangshixs": 0.15,
    "kk169": 0.12,
    "xbotaodz": 0.20,
    "luoxiadushu": 0.20,
    "2kk": 0.18,
}


def _get_session() -> requests.Session:
    sess = getattr(_THREAD_LOCAL, "session", None)
    if sess is None:
        sess = requests.Session()
        sess.headers.update(HEADERS)
        _THREAD_LOCAL.session = sess
    return sess


def _get_sem_and_ratelock(source_key: str) -> tuple[threading.Semaphore, threading.Lock]:
    with _LOCK_INIT:
        if source_key not in _SOURCE_SEMS:
            _SOURCE_SEMS[source_key] = threading.Semaphore(3)
            _SOURCE_RATE_LOCKS[source_key] = threading.Lock()
            _SOURCE_LAST_REQ[source_key] = 0.0
        return _SOURCE_SEMS[source_key], _SOURCE_RATE_LOCKS[source_key]


def _http_fetch(
    source_key: str,
    url: str,
    timeout: float = 10.0,
    retries: int = 3,
) -> tuple[str, str]:
    sem, rlock = _get_sem_and_ratelock(source_key)
    min_gap = MIN_REQ_INTERVAL.get(source_key, 0.15)
    last_exc: Exception | None = None
    for attempt in range(retries):
        if source_key in _DEAD_SOURCES:
            raise RuntimeError(f"Source {source_key} marked dead")
        with sem:
            with rlock:
                now = time.monotonic()
                wait_s = (_SOURCE_LAST_REQ[source_key] + min_gap) - now
                if wait_s > 0:
                    time.sleep(wait_s + random.uniform(0.0, 0.05))
                _SOURCE_LAST_REQ[source_key] = time.monotonic()
            sess = _get_session()
            try:
                r = sess.get(url, timeout=timeout)
                if r.status_code in (429, 500, 502, 503, 504):
                    raise requests.HTTPError(f"HTTP {r.status_code}", response=r)
                r.raise_for_status()
                _SOURCE_FAILS[source_key] = 0
                return r.url, _decode_bytes(r.content)
            except Exception as exc:
                last_exc = exc
                if attempt + 1 < retries:
                    time.sleep(0.4 * (2**attempt) + random.uniform(0.0, 0.25))
    _SOURCE_FAILS[source_key] += 1
    if _SOURCE_FAILS[source_key] >= 40:
        _DEAD_SOURCES.add(source_key)
    assert last_exc is not None
    raise last_exc


# ---------------------------------------------------------------------------
# Tier-1 Chapter Cleaning & Purity Checks
# ---------------------------------------------------------------------------


def clean_chapter_text_tier1(raw_el, ch_title: str) -> str:
    if raw_el is None:
        return ""
    for bad in raw_el.select("script, style, ins, .ad, .ads"):
        bad.decompose()
    raw = raw_el.get_text("\n")
    raw = html_lib.unescape(raw).replace("\xa0", " ").replace("\u3000", " ")
    norm_ch_title = re.sub(r"\s+", "", ch_title)
    lines_out: list[str] = []
    for raw_line in raw.splitlines():
        line = clean_paragraph_line(raw_line)
        if not line:
            continue
        if EXTRA_CHROME_LINE_RE.search(line) or B256_APPEAL_LINE_RE.search(line):
            continue
        line = R16_XINSHU_APPEAL_RE.sub("", line)
        line = B256_APPEAL_INLINE_RE.sub("", line)
        line = re.sub(r"\s+", " ", line).strip()
        if not line:
            continue
        if CHROME_LINE_RE.search(line) or HEADER_APPEAL_LINE_RE.search(line):
            continue
        if any(rx.search(line) for rx in TIER1_LINE_DROP_RULES.values()):
            continue
        if INLINE_CHROME_RE.search(line):
            line = INLINE_CHROME_RE.sub("", line).strip()
        for _name, rx, repl in TIER1_INLINE_RULES:
            line = rx.sub(repl, line)
        line = HEADER_APPEAL_INLINE_RE.sub("", line).strip()
        if not line:
            continue
        if not lines_out and norm_ch_title:
            compact_line = re.sub(r"\s+", "", line)
            compact_line_novol = re.sub(r"^(?:第[^\s:：]+卷[:：]?默认|正文)", "", compact_line)
            if compact_line == norm_ch_title or compact_line_novol == norm_ch_title:
                continue
            if compact_line_novol.startswith(norm_ch_title) and len(compact_line_novol) > len(norm_ch_title) + 20:
                # Strip inline leading volume + chapter title prefix on line 0
                raw_pat = r"^(?:第\s*[^\s:：]+\s*卷\s*[:：]?\s*默认\s*|正文\s*)?" + r"\s*".join(
                    re.escape(c) for c in norm_ch_title
                )
                stripped = re.sub(raw_pat, "", line, count=1).strip()
                if stripped:
                    line = stripped
        lines_out.append(line)
    return "\n".join(lines_out).strip()


def has_tier1_watermark(text: str) -> bool:
    for line in text.splitlines():
        s = line.strip()
        if not s:
            continue
        if any(rx.search(s) for rx in TIER1_LINE_DROP_RULES.values()):
            return True
        if B256_APPEAL_LINE_RE.search(s):
            return True
        for _name, rx, _repl in TIER1_INLINE_RULES:
            if rx.search(s):
                return True
        if B256_APPEAL_INLINE_RE.search(s) or R16_XINSHU_APPEAL_RE.search(s):
            return True
    return False


def is_clean_chapter(ch_title: str, text: str) -> bool:
    if len(text) < 400:
        return False
    if NOTICE_TITLE_RE.search(ch_title):
        return False
    if NOTICE_START_RE.match(text) or EXTRA_NOTICE_START_RE.match(text):
        return False
    lower = text.lower()
    if "\ufffd" in text or any(m in lower for m in DIRTY_MARKERS):
        return False
    qmarks = text.count("?")
    if qmarks >= 12 and (qmarks / max(1, len(text))) > 0.015:
        return False
    cjk_count = sum(1 for ch in text if "\u4e00" <= ch <= "\u9fff")
    if cjk_count < 280 or (cjk_count / max(1, len(text))) < 0.55:
        return False
    return True


def has_antipiracy_or_corruption(ch_title: str, text: str, ch_index: int) -> bool:
    hay = f"{ch_title}\n{text}"
    if ANTI_PIRACY_RE.search(hay):
        return True
    if ch_index >= 25:
        if TOC_RESTART_CH1_RE.match(ch_title.strip()) and not TOC_VOLUME_RE.search(ch_title):
            return True
        m_end = re.search(r"(?:本书完|全书完|大结局)\s*[。！!]?\s*\n", text)
        if m_end and len(text) - m_end.end() > 200:
            return True
    return False


# ---------------------------------------------------------------------------
# Source TOC & Chapter Adapters (6 Live Sources)
# ---------------------------------------------------------------------------


def _clean_scraped_author(raw: str) -> str:
    s = str(raw or "").strip()
    s = re.sub(r"^作者\s*[:：]\s*", "", s).strip()
    s = re.sub(r"\s*[/|]\s*著$", "", s).strip()
    return s


def _toc_wxscs(book_url: str) -> tuple[str, list[tuple[str, str]]]:
    final_u, html = _http_fetch("wxscs", book_url)
    soup = BeautifulSoup(html, "lxml")
    author = ""
    meta_a = soup.select_one('meta[property="og:novel:author"], meta[property="og:author"]')
    if meta_a and meta_a.get("content"):
        author = meta_a["content"].strip()
    links = soup.select("#all-chapter a")
    toc = [(a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"])) for a in links if a.get("href")]
    return _clean_scraped_author(author), toc


def _chapter_wxscs(ch_url: str, ch_title: str) -> str:
    pages: list[str] = []
    cur_url = ch_url
    base_stem = ch_url.rsplit(".", 1)[0]
    for _ in range(4):
        final_u, html = _http_fetch("wxscs", cur_url)
        soup = BeautifulSoup(html, "lxml")
        txt = clean_chapter_text_tier1(soup.select_one("#cont-body"), ch_title)
        if txt:
            pages.append(txt)
        next_a = None
        for a in soup.select(".page a"):
            if "下一页" in a.get_text():
                href = urllib.parse.urljoin(final_u, a.get("href", ""))
                if href != cur_url and base_stem in href and "_" in href:
                    next_a = href
                break
        if not next_a:
            break
        cur_url = next_a
    return "\n".join(pages).strip()


def _toc_sangshixs(book_url: str) -> tuple[str, list[tuple[str, str]]]:
    final_u, html = _http_fetch("sangshixs", book_url)
    soup = BeautifulSoup(html, "lxml")
    author = ""
    meta_a = soup.select_one('meta[property="og:novel:author"], meta[property="og:author"]')
    if meta_a and meta_a.get("content"):
        author = meta_a["content"].strip()
    links = soup.select("#booklist li a")
    toc = [(a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"])) for a in links if a.get("href")]
    return _clean_scraped_author(author), toc


def _chapter_sangshixs(ch_url: str, ch_title: str) -> str:
    _, html = _http_fetch("sangshixs", ch_url)
    soup = BeautifulSoup(html, "lxml")
    return clean_chapter_text_tier1(soup.select_one("#content"), ch_title)


def _toc_kk169(book_url: str) -> tuple[str, list[tuple[str, str]]]:
    final_u, html = _http_fetch("kk169", book_url)
    soup = BeautifulSoup(html, "lxml")
    author = ""
    meta_a = soup.select_one('meta[property="og:novel:author"], meta[property="og:author"]')
    if meta_a and meta_a.get("content"):
        author = meta_a["content"].strip()
    toc_a = soup.select_one("a.b_hot")
    if toc_a and toc_a.get("href"):
        final_u, html = _http_fetch("kk169", urllib.parse.urljoin(final_u, toc_a["href"]))
        soup = BeautifulSoup(html, "lxml")
    links = soup.select(".chapter a")
    toc = [(a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"])) for a in links if a.get("href")]
    return _clean_scraped_author(author), toc


def _chapter_kk169(ch_url: str, ch_title: str) -> str:
    _, html = _http_fetch("kk169", ch_url)
    soup = BeautifulSoup(html, "lxml")
    return clean_chapter_text_tier1(soup.select_one("div.acontent"), ch_title)


def _toc_2kk(book_url: str) -> tuple[str, list[tuple[str, str]]]:
    final_u, html = _http_fetch("2kk", book_url)
    soup = BeautifulSoup(html, "lxml")
    author = ""
    pa = soup.select_one("p.author")
    if pa:
        author = pa.get_text(strip=True)
    toc_a = soup.find("a", string=re.compile(r"完整目录|查看完整目录|全部章节"))
    if toc_a and toc_a.get("href"):
        final_u, html = _http_fetch("2kk", urllib.parse.urljoin(final_u, toc_a["href"]))
        soup = BeautifulSoup(html, "lxml")
    links = soup.select("#chapterlist p a") or soup.select("#chapterlist a")
    toc = [(a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"])) for a in links if a.get("href")]
    return _clean_scraped_author(author), toc


def _chapter_2kk(ch_url: str, ch_title: str) -> str:
    pages: list[str] = []
    cur_url = ch_url
    base_stem = ch_url.rsplit(".", 1)[0]
    for _ in range(5):
        final_u, html = _http_fetch("2kk", cur_url)
        soup = BeautifulSoup(html, "lxml")
        txt = clean_chapter_text_tier1(soup.select_one("#chaptercontent"), ch_title)
        if txt:
            pages.append(txt)
        next_a = soup.find("a", string=re.compile(r"下一页"))
        if next_a and next_a.get("href"):
            href = urllib.parse.urljoin(final_u, next_a["href"])
            if href != cur_url and base_stem in href and "_" in href:
                cur_url = href
                continue
        break
    return "\n".join(pages).strip()


def _toc_xbotaodz(book_url: str) -> tuple[str, list[tuple[str, str]]]:
    final_u, html = _http_fetch("xbotaodz", book_url)
    soup = BeautifulSoup(html, "lxml")
    author = ""
    li0 = soup.select_one(".novelinfo-l li")
    if li0:
        author = re.sub(r"^作者[:：]\s*", "", li0.get_text(strip=True))
    links = soup.select(".fulldir ul li a")
    toc = [(a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"])) for a in links if a.get("href")]
    return _clean_scraped_author(author), toc


def _chapter_xbotaodz(ch_url: str, ch_title: str) -> str:
    _, html = _http_fetch("xbotaodz", ch_url)
    soup = BeautifulSoup(html, "lxml")
    return clean_chapter_text_tier1(soup.select_one("#chaptercontent"), ch_title)


def _toc_luoxiadushu(book_url: str) -> tuple[str, list[tuple[str, str]]]:
    final_u, html = _http_fetch("luoxiadushu", book_url)
    soup = BeautifulSoup(html, "lxml")
    author = ""
    for p in soup.select(".book-describe > p"):
        t = p.get_text(strip=True)
        if "作者" in t:
            author = re.sub(r"^.*?作者[:：]\s*", "", t)
            break
    links = soup.select("#content-list ul li a")
    toc = [(a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"])) for a in links if a.get("href")]
    return _clean_scraped_author(author), toc


def _chapter_luoxiadushu(ch_url: str, ch_title: str) -> str:
    _, html = _http_fetch("luoxiadushu", ch_url)
    soup = BeautifulSoup(html, "lxml")
    return clean_chapter_text_tier1(soup.select_one("#nr1"), ch_title)


ADAPTERS = {
    "wxscs": (_toc_wxscs, _chapter_wxscs),
    "sangshixs": (_toc_sangshixs, _chapter_sangshixs),
    "kk169": (_toc_kk169, _chapter_kk169),
    "xbotaodz": (_toc_xbotaodz, _chapter_xbotaodz),
    "luoxiadushu": (_toc_luoxiadushu, _chapter_luoxiadushu),
    "2kk": (_toc_2kk, _chapter_2kk),
}

# ---------------------------------------------------------------------------
# Multi-Category Live Discovery Enumerator
# ---------------------------------------------------------------------------


def _build_listing_tasks(pages_per_cat: int) -> list[tuple[str, str, str]]:
    """Return list of (source_key, default_genre, listing_url) across all 6 sources & 13 genres."""
    tasks: list[tuple[str, str, str]] = []

    # 1. wxscs.com (fast, 10 books/page, ~60+ pages per cat)
    wxscs_cats = [
        ("xuanhuan", "eastern_fantasy", min(pages_per_cat, 45)),
        ("xianxia", "xianxia", min(pages_per_cat, 45)),
        ("dushi", "urban", min(pages_per_cat, 45)),
        ("lishi", "historical", min(pages_per_cat, 30)),
        ("kehuan", "scifi", min(pages_per_cat, 35)),
        ("kongbu", "mystery_horror", min(pages_per_cat, 30)),
        ("yanqing", "modern_romance", min(pages_per_cat, 35)),
        ("chunai", "modern_romance", min(pages_per_cat, 25)),
        ("erciyuan", "western_fantasy", min(pages_per_cat, 20)),
    ]
    for slug, genre, max_p in wxscs_cats:
        for p in range(1, max_p + 1):
            u = (
                f"https://www.wxscs.com/nav/{slug}.html"
                if p == 1
                else f"https://www.wxscs.com/nav/{slug}_p{p}.html"
            )
            tasks.append(("wxscs", genre, u))

    # 2. kk169.la (fast, 15-30 books/page, word-count filterable)
    kk_sorts = [
        (1, "eastern_fantasy"),
        (2, "xianxia"),
        (3, "urban"),
        (4, "historical"),
        (5, "mystery_horror"),
        (6, "game_esports"),
        (7, "scifi"),
        (8, "mystery_horror"),
        (9, "ancient_romance"),
        (10, "urban_supernatural"),
    ]
    for sid, genre in kk_sorts:
        for p in range(1, min(pages_per_cat, 20) + 1):
            tasks.append(("kk169", genre, f"http://www.kk169.la/book/sort{sid}/0/{p}.html"))
        for p in range(1, min(pages_per_cat, 8) + 1):
            tasks.append(("kk169", genre, f"http://www.kk169.la/book/topallvisit/{sid}/{p}.html"))
    for p in range(1, min(pages_per_cat, 10) + 1):
        tasks.append(("kk169", "modern_romance", f"http://www.kk169.la/fulltop/allvisit/{p}.html"))

    # 3. sangshixs.com (cleanest/fastest per chapter, 25 books/page)
    sangshi_cats = [
        ("xuanhuan", "eastern_fantasy", min(pages_per_cat, 7)),
        ("yanqing", "modern_romance", min(pages_per_cat, 25)),
        ("chuanyue", "ancient_romance", min(pages_per_cat, 6)),
        ("lishi", "historical", min(pages_per_cat, 3)),
        ("lingyi", "mystery_horror", min(pages_per_cat, 5)),
        ("wangyou", "game_esports", min(pages_per_cat, 2)),
        ("danmei", "modern_romance", min(pages_per_cat, 10)),
        ("wenxue", "urban", min(pages_per_cat, 9)),
    ]
    for slug, genre, max_p in sangshi_cats:
        for p in range(1, max_p + 1):
            u = (
                f"https://www.sangshixs.com/{slug}/"
                if p == 1
                else f"https://www.sangshixs.com/{slug}/index_{p}.html"
            )
            tasks.append(("sangshixs", genre, u))

    # 4. m.2kk.la (huge catalog, 20 books/page, up to 50 pages/cat)
    twokk_cats = [
        ("xs1", "eastern_fantasy", min(pages_per_cat, 25)),
        ("xs2", "xianxia", min(pages_per_cat, 25)),
        ("xs3", "urban", min(pages_per_cat, 25)),
        ("xs4", "historical", min(pages_per_cat, 25)),
        ("xs5", "scifi", min(pages_per_cat, 25)),
        ("xs6", "game_esports", min(pages_per_cat, 25)),
        ("xs7", "ancient_romance", min(pages_per_cat, 25)),
        ("quanben", "eastern_fantasy", min(pages_per_cat, 15)),
    ]
    for slug, genre, max_p in twokk_cats:
        for p in range(1, max_p + 1):
            u = (
                f"http://m.2kk.la/{slug}.html"
                if p == 1
                else f"http://m.2kk.la/{slug}_{p}.html"
            )
            tasks.append(("2kk", genre, u))

    # 5. xbotaodz.info (~15 books/page across categories & tops)
    xb_cats = [
        ("category/xuanhuan", "eastern_fantasy"),
        ("category/qihuan", "western_fantasy"),
        ("category/wuxia", "wuxia"),
        ("category/xianxia", "xianxia"),
        ("category/dushi", "urban"),
        ("category/lishi", "historical"),
        ("category/junshi", "military_spy"),
        ("category/youxi", "game_esports"),
        ("category/jingji", "game_esports"),
        ("category/kehuan", "scifi"),
        ("category/lingyi", "mystery_horror"),
        ("category/nvsheng", "ancient_romance"),
        ("top/allvisit", "eastern_fantasy"),
        ("top/votenum", "xianxia"),
        ("top/marknum", "urban_supernatural"),
        ("top/monthvisit", "eastern_fantasy"),
        ("over", "historical"),
    ]
    for slug, genre in xb_cats:
        tasks.append(("xbotaodz", genre, f"http://www.xbotaodz.info/{slug}/"))

    # 6. luoxiadushu.com (~15 books/page)
    lx_cats = [
        ("wuxia", "wuxia"),
        ("kehuan", "scifi"),
        ("xuanyi", "mystery_horror"),
        ("tuili", "mystery_horror"),
        ("yanqing", "modern_romance"),
        ("dan", "modern_romance"),
        ("dangdai", "urban"),
        ("xiandai", "historical"),
    ]
    for slug, genre in lx_cats:
        tasks.append(("luoxiadushu", genre, f"https://luoxiadushu.com/{slug}/"))

    return tasks


def _parse_listing_page(source_key: str, default_genre: str, url: str) -> list[dict]:
    final_u, html = _http_fetch(source_key, url, timeout=10.0, retries=2)
    soup = BeautifulSoup(html, "lxml")
    items: list[dict] = []

    if source_key == "wxscs":
        for card in soup.select(".media"):
            a = card.select_one(".media-title h4 a")
            if not a or not a.get("href"):
                continue
            title = normalize_title(a.get_text(strip=True))
            if not title:
                continue
            intro_el = card.select_one(".media-info")
            snippet = intro_el.get_text(" ", strip=True) if intro_el else ""
            items.append(
                {
                    "title": title,
                    "author": "",
                    "genre": infer_genre(default_genre, title, snippet),
                    "source": source_key,
                    "url": urllib.parse.urljoin(final_u, a["href"]),
                }
            )

    elif source_key == "kk169":
        rows = soup.select("div.c_row")
        if rows:
            for row in rows:
                subj_a = [
                    a
                    for a in row.select(".c_subject a")
                    if a.get("href")
                    and "/book/info/" in a["href"]
                    and a.get_text(strip=True)
                ]
                if not subj_a:
                    continue
                a = subj_a[0]
                title = normalize_title(a.get_text(strip=True))
                if not title:
                    continue
                spans = [sp.get_text(strip=True) for sp in row.select("div.c_tag span")]
                author = spans[1] if len(spans) > 1 and "作者" in spans[0] else ""
                wc = 0
                for idx_s, sp_txt in enumerate(spans):
                    if "字数" in sp_txt and idx_s + 1 < len(spans):
                        digits = re.sub(r"\D+", "", spans[idx_s + 1])
                        if digits:
                            wc = int(digits)
                if wc and wc < 100_000:
                    continue
                snippet_el = row.select_one(".c_description")
                snippet = snippet_el.get_text(" ", strip=True) if snippet_el else ""
                items.append(
                    {
                        "title": title,
                        "author": _clean_scraped_author(author),
                        "genre": infer_genre(default_genre, title, snippet),
                        "source": source_key,
                        "url": urllib.parse.urljoin(final_u, a["href"]),
                    }
                )
        else:
            for tr in soup.select("table tr"):
                a = tr.select_one("a[href*='/book/info/']")
                if not a or not a.get("href"):
                    continue
                title = normalize_title(a.get_text(strip=True))
                if not title:
                    continue
                tds = tr.select("td")
                author = tds[2].get_text(strip=True) if len(tds) > 2 else ""
                wc_txt = re.sub(r"\D+", "", tds[3].get_text(strip=True)) if len(tds) > 3 else ""
                if wc_txt and int(wc_txt) < 100_000:
                    continue
                items.append(
                    {
                        "title": title,
                        "author": _clean_scraped_author(author),
                        "genre": infer_genre(default_genre, title),
                        "source": source_key,
                        "url": urllib.parse.urljoin(final_u, a["href"]),
                    }
                )

    elif source_key == "sangshixs":
        for tr in soup.select("tbody tr"):
            a = tr.select_one("a")
            if not a or not a.get("href"):
                continue
            title = normalize_title(a.get_text(strip=True))
            if not title:
                continue
            tds = tr.select("td")
            author = tds[1].get_text(strip=True) if len(tds) >= 2 else ""
            items.append(
                {
                    "title": title,
                    "author": _clean_scraped_author(author),
                    "genre": infer_genre(default_genre, title),
                    "source": source_key,
                    "url": urllib.parse.urljoin(final_u, a["href"]),
                }
            )

    elif source_key == "2kk":
        for blk in soup.select(".hot_sale"):
            a = blk.select_one("a")
            p_title = blk.select_one("p.title")
            if not a or not a.get("href"):
                continue
            raw_t = p_title.get_text(strip=True) if p_title else a.get_text(strip=True)
            title = normalize_title(raw_t)
            if not title:
                continue
            p_auth = blk.select_one("p.author")
            author = p_auth.get_text(strip=True) if p_auth else ""
            rev = blk.select_one("p.review")
            snippet = rev.get_text(" ", strip=True) if rev else ""
            items.append(
                {
                    "title": title,
                    "author": _clean_scraped_author(author),
                    "genre": infer_genre(default_genre, title, snippet),
                    "source": source_key,
                    "url": urllib.parse.urljoin(final_u, a["href"]),
                }
            )

    elif source_key == "xbotaodz":
        for li in soup.select(".librarylist li"):
            a = li.select_one(".info a.novelname") or li.select_one(".info a")
            if not a or not a.get("href"):
                continue
            title = normalize_title(a.get_text(strip=True))
            if not title:
                continue
            spans = li.select(".info span")
            author = spans[1].get_text(strip=True) if len(spans) > 1 else ""
            intro_el = li.select_one("p.intro")
            snippet = intro_el.get_text(" ", strip=True) if intro_el else ""
            items.append(
                {
                    "title": title,
                    "author": _clean_scraped_author(author),
                    "genre": infer_genre(default_genre, title, snippet),
                    "source": source_key,
                    "url": urllib.parse.urljoin(final_u, a["href"]),
                }
            )

    elif source_key == "luoxiadushu":
        for li in soup.select("#content-list li"):
            a = li.select_one("a")
            if not a or not a.get("href"):
                continue
            tit_el = li.select_one(".pop-tit")
            auth_el = li.select_one(".pop-intro")
            title = normalize_title(tit_el.get_text(strip=True) if tit_el else a.get_text(strip=True))
            if not title:
                continue
            author = auth_el.get_text(strip=True) if auth_el else ""
            items.append(
                {
                    "title": title,
                    "author": _clean_scraped_author(author),
                    "genre": infer_genre(default_genre, title),
                    "source": source_key,
                    "url": urllib.parse.urljoin(final_u, a["href"]),
                }
            )

    return items


def discover_all_candidates(
    pages_per_cat: int,
    cache_path: Path | None,
    use_cache: bool,
    workers: int = 12,
) -> list[dict]:
    """Discover raw book entries across all 6 sources & 13 genres, caching under flock."""
    if use_cache and cache_path is not None:
        lock_path = Path(str(cache_path) + ".lock")
        lock_path.parent.mkdir(parents=True, exist_ok=True)
        with lock_path.open("w") as lf:
            fcntl.flock(lf.fileno(), fcntl.LOCK_EX)
            if cache_path.is_file():
                try:
                    data = json.loads(cache_path.read_text(encoding="utf-8"))
                    if data.get("pages_per_cat") == pages_per_cat and data.get("raw_entries"):
                        print(
                            f"[discovery-cache] loaded {len(data['raw_entries'])} raw entries "
                            f"from {cache_path}",
                            flush=True,
                        )
                        return data["raw_entries"]
                except Exception:
                    pass
            raw_entries = _run_live_discovery(pages_per_cat, workers=workers)
            tmp = cache_path.with_name(cache_path.name + f".tmp.{os.getpid()}")
            tmp.write_text(
                json.dumps(
                    {"pages_per_cat": pages_per_cat, "raw_entries": raw_entries},
                    ensure_ascii=False,
                ),
                encoding="utf-8",
            )
            os.replace(str(tmp), str(cache_path))
            return raw_entries

    return _run_live_discovery(pages_per_cat, workers=workers)


def _run_live_discovery(pages_per_cat: int, workers: int = 18) -> list[dict]:
    t0 = time.monotonic()
    tasks = _build_listing_tasks(pages_per_cat)
    raw_entries: list[dict] = []
    source_hits: Counter[str] = Counter()
    source_errs: Counter[str] = Counter()
    done_cnt = 0

    with ThreadPoolExecutor(max_workers=workers) as pool:
        futs = {
            pool.submit(_parse_listing_page, src, g, u): (src, g, u)
            for src, g, u in tasks
        }
        for fut in as_completed(futs):
            src, _g, _u = futs[fut]
            done_cnt += 1
            try:
                rows = fut.result()
                raw_entries.extend(rows)
                source_hits[src] += len(rows)
            except Exception:
                source_errs[src] += 1
            if done_cnt % 60 == 0 or done_cnt == len(tasks):
                print(
                    f"  [discovery-progress] {done_cnt}/{len(tasks)} pages "
                    f"raw_entries={len(raw_entries)} elapsed={time.monotonic()-t0:.1f}s",
                    flush=True,
                )

    print(
        f"[discovery-live] fetched {len(tasks)} listing pages in {time.monotonic()-t0:.1f}s "
        f"raw_entries={len(raw_entries)} by_source={dict(sorted(source_hits.items()))} "
        f"page_errs={dict(sorted(source_errs.items()))}",
        flush=True,
    )
    return raw_entries


def build_shard_queue(
    raw_entries: list[dict],
    excl: ExclusionIndex,
    aliases_cfg: dict,
    shard_index: int,
    num_shards: int,
) -> tuple[list[dict], dict[int, int]]:
    """Aggregate raw entries by norm_title, strip exclusions, interleave genres, and partition."""
    grouped: dict[str, dict] = {}
    excluded_hit = 0

    for row in raw_entries:
        nt = normalize_title(row.get("title", ""))
        if not nt or len(nt) < 2:
            continue
        if excl.is_title_excluded(nt):
            excluded_hit += 1
            continue
        src = row["source"]
        row_genre = infer_genre(row["genre"], nt)
        if nt not in grouped:
            grouped[nt] = {
                "title": nt,
                "genre": row_genre,
                "mirrors": [],
                "seen_urls": set(),
            }
        rec = grouped[nt]
        if row["url"] not in rec["seen_urls"]:
            rec["seen_urls"].add(row["url"])
            rec["mirrors"].append(
                {
                    "source": src,
                    "url": row["url"],
                    "listing_author": row.get("author", ""),
                    "genre": row_genre,
                }
            )

    # Sort mirrors inside each book by SOURCE_PRIORITY (fastest/cleanest first)
    all_candidates: list[dict] = []
    shard_counts: dict[int, int] = {i: 0 for i in range(num_shards)}

    for nt in sorted(grouped):
        rec = grouped[nt]
        rec["mirrors"].sort(key=lambda m: SOURCE_PRIORITY.get(m["source"], 99))
        # Determine unseen author bonus from known listing authors
        listing_authors = [m["listing_author"] for m in rec["mirrors"] if m["listing_author"]]
        is_known_author = False
        if listing_authors:
            canon = canonicalize_author(listing_authors[0], aliases_cfg)
            if canon and canon.lower() in excl.known_authors:
                is_known_author = True
        rec["is_known_author"] = is_known_author
        owner = shard_for_title(nt, num_shards)
        shard_counts[owner] += 1
        if owner == shard_index:
            all_candidates.append(
                {
                    "title": nt,
                    "genre": rec["genre"],
                    "is_known_author": is_known_author,
                    "mirrors": rec["mirrors"],
                }
            )

    # Interleave across genres (unseen authors first, then seen authors) for balanced harvesting
    unseen_by_genre: dict[str, list[dict]] = defaultdict(list)
    seen_by_genre: dict[str, list[dict]] = defaultdict(list)
    for c in all_candidates:
        c_hash = zlib.crc32(c["title"].encode("utf-8"))
        c["_tie"] = c_hash
        if c["is_known_author"]:
            seen_by_genre[c["genre"]].append(c)
        else:
            unseen_by_genre[c["genre"]].append(c)

    def _round_robin(buckets: dict[str, list[dict]]) -> list[dict]:
        for g in buckets:
            buckets[g].sort(
                key=lambda x: (
                    SOURCE_PRIORITY.get(x["mirrors"][0]["source"], 99),
                    x["_tie"],
                )
            )
        out: list[dict] = []
        genres = list(TARGET_GENRES) + sorted(g for g in buckets if g not in TARGET_GENRES)
        idx = 0
        while True:
            added = False
            for g in genres:
                lst = buckets.get(g)
                if lst and idx < len(lst):
                    out.append(lst[idx])
                    added = True
            if not added:
                break
            idx += 1
        return out

    queue = _round_robin(unseen_by_genre) + _round_robin(seen_by_genre)
    print(
        f"[shard-pool] total_unique_unseen={sum(shard_counts.values())} "
        f"excluded_title_hits={excluded_hit} shard_sizes={shard_counts} "
        f"this_shard({shard_index})={len(queue)}",
        flush=True,
    )
    return queue, shard_counts


# ---------------------------------------------------------------------------
# 3-Span Sampling & Gate-1 Acquisition
# ---------------------------------------------------------------------------


def _check_toc_corruption(toc: list[tuple[str, str]]) -> str | None:
    """Detect mid/tail TOC restarts or duplicate URLs indicative of cross-book TOC splice."""
    seen_high_ch = False
    for idx, (ch_title, _url) in enumerate(toc):
        num = extract_chapter_num(ch_title)
        if num is not None and num >= 25:
            seen_high_ch = True
        if idx >= 25 and seen_high_ch:
            t_strip = ch_title.strip()
            if TOC_RESTART_CH1_RE.match(t_strip) and not TOC_VOLUME_RE.search(t_strip):
                return f"toc_ch1_restart_at_{idx}({t_strip!r})"
    return None


def _is_contiguous_clean_span(toc: list[tuple[str, str]], indices: list[int]) -> bool:
    if len(indices) < 6:
        return False
    nums: list[int] = []
    urls: set[str] = set()
    for idx in indices:
        title, url = toc[idx]
        if url in urls:
            return False
        urls.add(url)
        n = extract_chapter_num(title)
        if n is not None:
            nums.append(n)
    for a, b in zip(nums, nums[1:]):
        if b < a or (b - a) > 25:
            return False
    return True


def _pick_three_span_indices(
    toc: list[tuple[str, str]],
) -> tuple[list[int], list[int], list[int]] | None:
    """Pick 3 spans of 6 chapters each (18 total): head pos 4..9, mid ~45%, late ~85-95%."""
    if len(toc) < 40:
        return None
    story_indices = [i for i in range(2, len(toc)) if not NOTICE_TITLE_RE.search(toc[i][0])]
    if len(story_indices) < 34:
        return None

    # 1. Head span: 6 story chapters starting around TOC index >= 4 (pos 4..9)
    head_pos = 0
    for pos, toc_idx in enumerate(story_indices):
        if toc_idx >= 4:
            head_pos = pos
            break
    if head_pos + 18 > len(story_indices):
        head_pos = 0
    head_6 = story_indices[head_pos : head_pos + 6]

    # 2. Mid span: 6 story chapters around ~45%
    min_mid_pos = head_pos + 8
    max_mid_pos = len(story_indices) - 14
    if min_mid_pos > max_mid_pos:
        min_mid_pos = head_pos + 6
        max_mid_pos = len(story_indices) - 12
    mid_target = int(len(story_indices) * 0.45) - 3
    mid_pos = max(min_mid_pos, min(max_mid_pos, mid_target))
    mid_6 = story_indices[mid_pos : mid_pos + 6]

    # 3. Late cold-start span: 6 story chapters around ~85-95% (target 88%)
    min_late_pos = mid_pos + 8
    max_late_pos = len(story_indices) - 6
    if min_late_pos > max_late_pos:
        min_late_pos = mid_pos + 6
    late_target = int(len(story_indices) * 0.88) - 3
    late_pos = max(min_late_pos, min(max_late_pos, late_target))
    late_6 = story_indices[late_pos : late_pos + 6]

    if len(head_6) != 6 or len(mid_6) != 6 or len(late_6) != 6:
        return None
    if head_6[-1] >= mid_6[0] or mid_6[-1] >= late_6[0]:
        return None
    if not (
        _is_contiguous_clean_span(toc, head_6)
        and _is_contiguous_clean_span(toc, mid_6)
        and _is_contiguous_clean_span(toc, late_6)
    ):
        return None
    return head_6, mid_6, late_6


def _has_intra_book_duplicate_chapters(chapters: list[dict]) -> bool:
    seen_prefixes: set[str] = set()
    sh_list: list[set[int]] = []
    for ch in chapters:
        c = compact_text(ch["text"])
        pref = c[:240]
        if pref in seen_prefixes:
            return True
        seen_prefixes.add(pref)
        sh = set(extract_shingle_hashes(ch["text"], step=4))
        if sh:
            for prev_sh in sh_list:
                inter = len(sh & prev_sh)
                if inter >= 6 and (inter / min(len(sh), len(prev_sh))) >= 0.35:
                    return True
            sh_list.append(sh)
    return False


def fetch_and_verify_book(
    cand: dict,
    excl: ExclusionIndex,
    aliases_cfg: dict,
    deadline: float,
    reject_counts: Counter[str],
    reject_lock: threading.Lock,
) -> dict | None:
    if time.monotonic() > deadline:
        return None

    def _rej(reason: str) -> None:
        with reject_lock:
            reject_counts[reason] += 1

    title = cand["title"]
    nt = normalize_title(title)

    for mirror in cand["mirrors"]:
        if time.monotonic() > deadline:
            return None
        src_key = mirror["source"]
        if src_key in _DEAD_SOURCES:
            continue
        toc_fn, ch_fn = ADAPTERS[src_key]
        try:
            toc_author, toc = toc_fn(mirror["url"])
        except Exception:
            _rej(f"{src_key}:toc_fetch_err")
            continue

        if len(toc) < 40:
            _rej("toc_lt_40")
            continue

        # Author Gate-1 verification (NO silent overwrite)
        toc_clean = _clean_scraped_author(toc_author)
        list_clean = _clean_scraped_author(mirror.get("listing_author", ""))
        if toc_clean and list_clean:
            c_toc = canonicalize_author(toc_clean, aliases_cfg)
            c_list = canonicalize_author(list_clean, aliases_cfg)
            if c_toc and c_list and c_toc != c_list:
                _rej("listing_toc_author_conflict")
                continue

        raw_author = toc_clean or list_clean
        if not raw_author:
            _rej("empty_scraped_author")
            continue
        canon_author = canonicalize_author(raw_author, aliases_cfg)
        if (
            not canon_author
            or canon_author.lower() in INVALID_AUTHORS
            or raw_author.lower() in INVALID_AUTHORS
            or "__anon_" in canon_author
            or canon_author.lower() == nt.lower()
            or raw_author.lower() == nt.lower()
        ):
            _rej("invalid_or_title_author")
            continue

        toc_err = _check_toc_corruption(toc)
        if toc_err:
            _rej("toc_cross_book_corruption")
            continue

        spans = _pick_three_span_indices(toc)
        if spans is None:
            _rej("span_pick_failed")
            continue
        head_6, mid_6, late_6 = spans
        head_set, mid_set, late_set = set(head_6), set(mid_6), set(late_6)
        wanted = head_6 + mid_6 + late_6

        chapters_map: dict[int, dict] = {}
        antipiracy_hit = False
        with ThreadPoolExecutor(max_workers=4) as ch_pool:
            futs = {
                ch_pool.submit(ch_fn, toc[idx][1], toc[idx][0]): idx
                for idx in wanted
            }
            for fut in as_completed(futs):
                idx = futs[fut]
                try:
                    txt = fut.result()
                except Exception:
                    continue
                ch_title = toc[idx][0].strip()
                if has_antipiracy_or_corruption(ch_title, txt, idx):
                    antipiracy_hit = True
                    continue
                if has_tier1_watermark(txt):
                    continue
                if is_clean_chapter(ch_title, txt):
                    chapters_map[idx] = {
                        "index": idx,
                        "title": ch_title,
                        "text": txt,
                    }

        if antipiracy_hit:
            _rej("antipiracy_or_midtail_corruption")
            continue

        clean_chapters = [chapters_map[idx] for idx in sorted(chapters_map)]
        if len(clean_chapters) < 14:
            _rej("clean_chapters_lt_14")
            continue

        n_head = sum(1 for idx in chapters_map if idx in head_set)
        n_mid = sum(1 for idx in chapters_map if idx in mid_set)
        n_late = sum(1 for idx in chapters_map if idx in late_set)
        if n_head < 4 or n_mid < 4 or n_late < 4:
            _rej("span_coverage_insufficient")
            continue

        if _has_intra_book_duplicate_chapters(clean_chapters):
            _rej("intra_book_duplicate_chapters")
            continue

        sh_hits = excl.count_shingle_hits(clean_chapters)
        if sh_hits >= 4:
            _rej("exclusion_shingle_overlap")
            continue

        return {
            "title": nt,
            "author": canon_author,
            "scrapedAuthor": raw_author,
            "genre": mirror["genre"],
            "source": SOURCE_LABELS.get(src_key, src_key),
            "totalToc": len(toc),
            "chapters": clean_chapters,
        }

    return None


# ---------------------------------------------------------------------------
# Stats, Save & Cross-Shard Merge
# ---------------------------------------------------------------------------


def compute_corpus_stats(books: list[dict], extra: dict | None = None) -> dict:
    genre_counts = dict(sorted(Counter(b.get("genre", "") for b in books).items()))
    source_counts = dict(sorted(Counter(b.get("source", "") for b in books).items()))
    authors = {b.get("author", "") for b in books if b.get("author")}
    late_indices = [
        max(int(ch["index"]) for ch in b["chapters"])
        for b in books
        if b.get("chapters")
    ]
    late_sorted = sorted(late_indices)
    stats = {
        "totalBooks": len(books),
        "totalChapters": sum(len(b.get("chapters", [])) for b in books),
        "uniqueAuthors": len(authors),
        "minChaptersPerBook": min((len(b.get("chapters", [])) for b in books), default=0),
        "maxChaptersPerBook": max((len(b.get("chapters", [])) for b in books), default=0),
        "genreCounts": genre_counts,
        "sourceCounts": source_counts,
        "lateSpanMaxIndex": {
            "min": late_sorted[0] if late_sorted else 0,
            "median": late_sorted[len(late_sorted) // 2] if late_sorted else 0,
            "max": late_sorted[-1] if late_sorted else 0,
            "ge500Count": sum(1 for x in late_sorted if x >= 500),
        },
    }
    if extra:
        stats.update(extra)
    return stats


def save_atomic(path: Path, books: list[dict], stats: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + f".tmp.{os.getpid()}")
    payload = {"books": books, "stats": stats}
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(str(tmp), str(path))


def merge_shards_command(
    shard_specs: list[str],
    merge_out: Path,
    excl: ExclusionIndex,
    aliases_cfg: dict,
) -> None:
    t0 = time.monotonic()
    shard_paths: list[Path] = []
    for spec in shard_specs:
        matched = sorted(glob.glob(spec))
        if matched:
            shard_paths.extend(Path(m) for m in matched)
        elif Path(spec).is_file():
            shard_paths.append(Path(spec))
    # Deduplicate preserving order
    seen_p: set[Path] = set()
    unique_paths: list[Path] = []
    for p in shard_paths:
        rp = p.resolve()
        if rp not in seen_p and p.is_file():
            seen_p.add(rp)
            unique_paths.append(p)
    if not unique_paths:
        raise FileNotFoundError(f"No shard files matched: {shard_specs}")

    raw_books: list[dict] = []
    for p in unique_paths:
        data = json.loads(p.read_text(encoding="utf-8"))
        raw_books.extend(data.get("books", []))

    kept_books: list[dict] = []
    seen_titles: set[str] = set()
    seen_title_keys: set[str] = set()
    global_book_shingles: dict[int, str] = {}
    dropped = Counter()

    for b in raw_books:
        title = str(b.get("title", "")).strip()
        nt = normalize_title(title)
        tk = make_title_key(nt)
        if not nt or excl.is_title_excluded(nt):
            dropped["excluded_title"] += 1
            continue
        if nt in seen_titles or tk in seen_title_keys:
            dropped["dup_title"] += 1
            continue

        raw_author = str(b.get("scrapedAuthor") or b.get("author") or "").strip()
        canon_author = canonicalize_author(str(b.get("author") or ""), aliases_cfg)
        if (
            not raw_author
            or not canon_author
            or canon_author.lower() in INVALID_AUTHORS
            or "__anon_" in canon_author
            or canon_author.lower() == nt.lower()
        ):
            dropped["invalid_author"] += 1
            continue
        if int(b.get("totalToc", 0)) < 40:
            dropped["toc_lt_40"] += 1
            continue

        chs = sorted(b.get("chapters", []), key=lambda c: int(c.get("index", 0)))
        if not (14 <= len(chs) <= 18):
            dropped["bad_chapter_count"] += 1
            continue
        bad_ch = False
        for ch in chs:
            ct = str(ch.get("title", "")).strip()
            txt = str(ch.get("text", ""))
            idx = int(ch.get("index", 0))
            if (
                not is_clean_chapter(ct, txt)
                or has_tier1_watermark(txt)
                or has_antipiracy_or_corruption(ct, txt, idx)
            ):
                bad_ch = True
                break
        if bad_ch or _has_intra_book_duplicate_chapters(chs):
            dropped["bad_or_dup_chapter"] += 1
            continue

        if excl.count_shingle_hits(chs) >= 4:
            dropped["excluded_shingle_overlap"] += 1
            continue

        # Cross-shard global 24-gram dedup across all merged books
        book_sh: set[int] = set()
        for ch in chs:
            book_sh.update(extract_shingle_hashes(ch["text"], step=4))
        dup_hits = Counter(global_book_shingles[h] for h in book_sh if h in global_book_shingles)
        top = dup_hits.most_common(1)
        if top and top[0][1] >= 4:
            dropped["cross_shard_shingle_dup"] += 1
            print(
                f"[merge-dedup] dropping {nt!r} (24-gram hits={top[0][1]} with {top[0][0]!r})",
                flush=True,
            )
            continue

        seen_titles.add(nt)
        seen_title_keys.add(tk)
        for h in book_sh:
            global_book_shingles.setdefault(h, nt)

        kept_books.append(
            {
                "title": nt,
                "author": canon_author,
                "scrapedAuthor": raw_author,
                "genre": str(b.get("genre", "")).strip() or "eastern_fantasy",
                "source": str(b.get("source", "")).strip(),
                "totalToc": int(b.get("totalToc", 0)),
                "chapters": chs,
            }
        )

    unseen_author_books = sum(
        1 for b in kept_books if b["author"].lower() not in excl.known_authors
    )
    stats = compute_corpus_stats(
        kept_books,
        extra={
            "mode": "merged",
            "inputShards": [str(p) for p in unique_paths],
            "rawMergedBooks": len(raw_books),
            "droppedCounts": dict(sorted(dropped.items())),
            "unseenAuthorBooks": unseen_author_books,
            "exclusionOverlapCount": 0,
            "gate1InvariantsPassed": True,
        },
    )
    save_atomic(merge_out, kept_books, stats)
    print(
        f"MERGE_DONE shards={len(unique_paths)} raw={len(raw_books)} kept={len(kept_books)} "
        f"chapters={stats['totalChapters']} unique_authors={stats['uniqueAuthors']} "
        f"unseen_author_books={unseen_author_books} dropped={dict(sorted(dropped.items()))} "
        f"elapsed={time.monotonic()-t0:.1f}s out={merge_out}",
        flush=True,
    )
    print("GENRE_COUNTS:", json.dumps(stats["genreCounts"], ensure_ascii=False), flush=True)
    print("SOURCE_COUNTS:", json.dumps(stats["sourceCounts"], ensure_ascii=False), flush=True)


# ---------------------------------------------------------------------------
# CLI & Main Crawl Loop
# ---------------------------------------------------------------------------


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Sharded live crawler & Gate-1 merger for Blind-1000 Chinese novel corpus."
    )
    parser.add_argument("--shard-index", type=int, default=0)
    parser.add_argument("--num-shards", type=int, default=5)
    parser.add_argument("--target", type=int, default=200)
    parser.add_argument("--out", default="ml/data_cache/blind_1000_shard_0.json")
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--workers", type=int, default=10)
    parser.add_argument("--max-minutes", type=float, default=25.0)
    parser.add_argument("--pages-per-cat", type=int, default=12)
    parser.add_argument("--max-per-author", type=int, default=2)
    parser.add_argument("--discovery-cache", default=str(DEFAULT_DISCOVERY_CACHE))
    parser.add_argument("--exclusion-cache", default=str(DEFAULT_EXCLUSION_CACHE))
    parser.add_argument("--no-cache", action="store_true")
    parser.add_argument("--merge-shards", nargs="+", default=None)
    parser.add_argument("--merge-out", default=None)
    args = parser.parse_args()

    aliases_cfg = load_author_aliases()
    excl = load_exclusion_index(
        cache_path=None if args.no_cache else Path(args.exclusion_cache),
        use_cache=not args.no_cache,
    )

    if args.merge_shards is not None:
        if not args.merge_out:
            raise ValueError("--merge-out is required when using --merge-shards")
        merge_shards_command(args.merge_shards, Path(args.merge_out), excl, aliases_cfg)
        return

    if not (0 <= args.shard_index < args.num_shards):
        raise ValueError(f"--shard-index={args.shard_index} must be in [0, {args.num_shards})")

    out_path = Path(args.out)
    books_out: list[dict] = []
    seen_titles: set[str] = set()
    author_counts: Counter[str] = Counter()

    if args.resume and out_path.is_file():
        prev = json.loads(out_path.read_text(encoding="utf-8"))
        for b in prev.get("books", []):
            nt = normalize_title(b.get("title", ""))
            if not nt or excl.is_title_excluded(nt) or nt in seen_titles:
                continue
            if shard_for_title(nt, args.num_shards) != args.shard_index:
                continue
            seen_titles.add(nt)
            author_counts[b.get("author", "")] += 1
            books_out.append(b)
        print(f"[resume] loaded {len(books_out)} existing books from {out_path}", flush=True)

    raw_entries = discover_all_candidates(
        pages_per_cat=args.pages_per_cat,
        cache_path=None if args.no_cache else Path(args.discovery_cache),
        use_cache=not args.no_cache,
        workers=max(18, args.workers),
    )
    queue, shard_pool_sizes = build_shard_queue(
        raw_entries=raw_entries,
        excl=excl,
        aliases_cfg=aliases_cfg,
        shard_index=args.shard_index,
        num_shards=args.num_shards,
    )
    queue = [c for c in queue if c["title"] not in seen_titles]

    t0 = time.monotonic()
    deadline = t0 + args.max_minutes * 60.0
    lock = threading.Lock()
    reject_counts: Counter[str] = Counter()
    local_shingles: dict[int, str] = {}
    for b in books_out:
        for ch in b.get("chapters", []):
            for h in extract_shingle_hashes(ch["text"], step=4):
                local_shingles.setdefault(h, b["title"])

    if len(books_out) < args.target and queue:
        pool = ThreadPoolExecutor(max_workers=args.workers)
        try:
            q_iter = iter(queue)
            pending = set()
            max_in_flight = args.workers * 2

            def _submit_next() -> bool:
                if len(books_out) >= args.target or time.monotonic() > deadline:
                    return False
                try:
                    cand = next(q_iter)
                except StopIteration:
                    return False
                f = pool.submit(
                    fetch_and_verify_book,
                    cand,
                    excl,
                    aliases_cfg,
                    deadline,
                    reject_counts,
                    lock,
                )
                pending.add(f)
                return True

            for _ in range(max_in_flight):
                if not _submit_next():
                    break

            while pending and len(books_out) < args.target and time.monotonic() <= deadline:
                done, pending = wait(pending, timeout=5.0, return_when=FIRST_COMPLETED)
                for fut in done:
                    try:
                        book = fut.result()
                    except Exception:
                        book = None
                    if book is not None:
                        with lock:
                            nt = book["title"]
                            auth = book["author"]
                            if (
                                len(books_out) < args.target
                                and nt not in seen_titles
                                and not excl.is_title_excluded(nt)
                                and author_counts[auth] < args.max_per_author
                            ):
                                book_sh: set[int] = set()
                                for ch in book["chapters"]:
                                    book_sh.update(extract_shingle_hashes(ch["text"], step=4))
                                dup_hits = Counter(
                                    local_shingles[h] for h in book_sh if h in local_shingles
                                )
                                top = dup_hits.most_common(1)
                                if top and top[0][1] >= 4:
                                    reject_counts["intra_shard_shingle_dup"] += 1
                                else:
                                    seen_titles.add(nt)
                                    author_counts[auth] += 1
                                    for h in book_sh:
                                        local_shingles.setdefault(h, nt)
                                    books_out.append(book)
                                    n_now = len(books_out)
                                    if args.target <= 20 or n_now % 10 == 0:
                                        if n_now % 10 == 0:
                                            ckpt_stats = compute_corpus_stats(
                                                books_out,
                                                extra={
                                                    "shardIndex": args.shard_index,
                                                    "numShards": args.num_shards,
                                                    "shardPoolSizes": shard_pool_sizes,
                                                    "rejectedCounts": dict(sorted(reject_counts.items())),
                                                },
                                            )
                                            save_atomic(out_path, books_out, ckpt_stats)
                                        print(
                                            f"  [ckpt] shard={args.shard_index} {n_now}/{args.target} "
                                            f"elapsed={time.monotonic()-t0:.1f}s "
                                            f"last={nt}({auth})[{book['genre']},{book['source']},toc={book['totalToc']},chs={len(book['chapters'])}]",
                                            flush=True,
                                        )
                            elif book is not None and author_counts[book["author"]] >= args.max_per_author:
                                reject_counts["max_per_author_cap"] += 1
                while len(pending) < max_in_flight and len(books_out) < args.target and time.monotonic() <= deadline:
                    if not _submit_next():
                        break
        finally:
            pool.shutdown(wait=False, cancel_futures=True)

    # Final verification & atomic save
    final_overlap = [
        b["title"]
        for b in books_out
        if excl.is_title_excluded(b["title"]) or excl.count_shingle_hits(b["chapters"]) >= 4
    ]
    assert not final_overlap, f"LEAKAGE DETECTED in shard {args.shard_index}: {final_overlap}"

    unseen_auth_books = sum(
        1 for b in books_out if b["author"].lower() not in excl.known_authors
    )
    stats = compute_corpus_stats(
        books_out,
        extra={
            "shardIndex": args.shard_index,
            "numShards": args.num_shards,
            "shardPoolSizes": shard_pool_sizes,
            "unseenAuthorBooks": unseen_auth_books,
            "exclusionOverlapCount": len(final_overlap),
            "rejectedCounts": dict(sorted(reject_counts.items())),
        },
    )
    save_atomic(out_path, books_out, stats)
    print(
        f"\nSHARD_DONE shard={args.shard_index}/{args.num_shards} books={len(books_out)} "
        f"chapters={stats['totalChapters']} unique_authors={stats['uniqueAuthors']} "
        f"unseen_author_books={unseen_auth_books} overlap=0 elapsed={time.monotonic()-t0:.1f}s "
        f"out={out_path}",
        flush=True,
    )
    print("SHARD_POOL_SIZES:", json.dumps(shard_pool_sizes), flush=True)
    print("GENRE_COUNTS:", json.dumps(stats["genreCounts"], ensure_ascii=False), flush=True)
    print("SOURCE_COUNTS:", json.dumps(stats["sourceCounts"], ensure_ascii=False), flush=True)
    print("REJECTED_COUNTS:", json.dumps(stats["rejectedCounts"], ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
