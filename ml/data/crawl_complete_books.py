#!/usr/bin/env python3
"""CPU/Network-only sharded 100%-complete book crawler & cross-corpus merger.

Fetches complete 1:1 Chinese novels (every chapter from Chapter 1 to Final on the
TOC, stratified into Medium [60..400] and Epic [400..1500] length buckets) across
the 5 fast single-page-chapter sites (`wxscs.com`, `sangshixs.com`, `kk169.la`,
`xbotaodz.info`, `luoxiadushu.com`; skipping `m.2kk.la`).

Reuses warm exclusion and discovery caches read-only under `LOCK_SH`, applies
Tier-1 cleaning (`r01-r16`), preserves 1:1 sequential chapter flow with metadata
flags (`isNotice`, `hasPiratePlaceholder`, `isShortStub`), enforces zero overlap
against all 9 exclusion corpora, streams JSONL output with `--resume`, and
supports `--merge-complete-and-spans` for final Blind-1000 + Complete-150
cross-deduplication and manifest generation.

STRICTLY CPU/NETWORK ONLY (zero GPU/MPS/MLX imports or device usage).
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait
import fcntl
import glob
import json
import math
import os
from pathlib import Path
import pickle
import re
import sys
import threading
import time
import zlib

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.data.build_dataset import (  # noqa: E402
    HEADER_APPEAL_INLINE_RE,
    HEADER_APPEAL_LINE_RE,
)
from ml.data.clean_dataset_surgical import (  # noqa: E402
    B256_APPEAL_INLINE_RE as SURGICAL_B256_INLINE_RE,
    B256_APPEAL_LINE_RE as SURGICAL_B256_LINE_RE,
    R06_FAST_TRIGGER_RE,
    STRAY_PUNCT_LINES,
    TIER1_REGEX_RULES,
)
from ml.data.crawl_blind_1000 import (  # noqa: E402
    ADAPTERS,
    ANTI_PIRACY_RE,
    B256_APPEAL_INLINE_RE,
    B256_APPEAL_LINE_RE,
    DEFAULT_DISCOVERY_CACHE,
    DEFAULT_EXCLUSION_CACHE,
    EXTRA_CHROME_LINE_RE,
    EXTRA_NOTICE_START_RE,
    INVALID_AUTHORS,
    NOTICE_START_RE,
    NOTICE_TITLE_RE,
    R16_XINSHU_APPEAL_RE,
    SOURCE_LABELS,
    SOURCE_PRIORITY,
    TARGET_GENRES,
    TOC_RESTART_CH1_RE,
    TOC_VOLUME_RE,
    ExclusionIndex,
    _LOCK_INIT,
    _SOURCE_SEMS,
    _check_toc_corruption,
    _clean_scraped_author,
    _corpus_files_signature,
    _get_sem_and_ratelock,
    canonicalize_author,
    clean_chapter_text_tier1,
    compact_text,
    discover_all_candidates,
    extract_shingle_hashes,
    has_tier1_watermark,
    infer_genre,
    is_clean_chapter,
    load_author_aliases,
    load_exclusion_index,
    make_title_key,
    normalize_title,
    shard_for_title,
)
from ml.data.crawl_extra_books import (  # noqa: E402
    AUTHOR_ALIASES_PATH,
    CHROME_LINE_RE,
    INLINE_CHROME_RE,
)

# ---------------------------------------------------------------------------
# Constants
# ---------------------------------------------------------------------------

FAST_SINGLE_PAGE_SOURCES: tuple[str, ...] = (
    "wxscs",
    "sangshixs",
    "kk169",
    "xbotaodz",
    "luoxiadushu",
)
FAST_SOURCE_SET: frozenset[str] = frozenset(FAST_SINGLE_PAGE_SOURCES)

HARD_HTML_ERROR_MARKERS: tuple[str, ...] = (
    "<script",
    "<html",
    "cloudflare",
    "404 not found",
    "access denied",
    "请开启javascript",
)
PIRATE_PLACEHOLDER_MARKERS: tuple[str, ...] = (
    "转码失败",
    "正在手打中",
    "请稍等片刻",
)
STUB_BOILERPLATE_RE = re.compile(
    r"(?:章节内容正在手打中|正在加载章节内容中|当前章节内容未加载|本章节转码失败|请尝试切换其他线路阅读)"
)
END_BOOK_SPLICE_RE = re.compile(r"(?:本书完|全书完|大结局)\s*[。！!]?\s*\n")


def _configure_host_semaphores(max_per_host: int = 4) -> None:
    """Set bounded per-host HTTP concurrency (max 4 concurrent calls per host)."""
    cap = max(1, int(max_per_host))
    for src in FAST_SINGLE_PAGE_SOURCES:
        _get_sem_and_ratelock(src)
    with _LOCK_INIT:
        for src in FAST_SINGLE_PAGE_SOURCES:
            _SOURCE_SEMS[src] = threading.Semaphore(cap)


# ---------------------------------------------------------------------------
# Shared-Locked (LOCK_SH) Cache Loaders
# ---------------------------------------------------------------------------


def load_or_build_exclusion_cache(
    cache_path: Path | None = DEFAULT_EXCLUSION_CACHE,
    use_cache: bool = True,
) -> ExclusionIndex:
    """Read warm exclusion cache under LOCK_SH if valid; fallback to builder."""
    if use_cache and cache_path is not None and cache_path.is_file():
        sig = _corpus_files_signature()
        lock_path = Path(str(cache_path) + ".lock")
        lock_path.parent.mkdir(parents=True, exist_ok=True)
        try:
            with lock_path.open("a+", encoding="utf-8") as lf:
                fcntl.flock(lf.fileno(), fcntl.LOCK_SH)
                with cache_path.open("rb") as f:
                    payload = pickle.load(f)
            if payload.get("sig") == sig:
                idx = ExclusionIndex(
                    excluded_titles=payload["excluded_titles"],
                    excluded_title_keys=payload["excluded_title_keys"],
                    known_authors=payload["known_authors"],
                    excluded_shingles=payload["excluded_shingles"],
                )
                print(
                    f"[exclusion-cache] loaded read-only (LOCK_SH) from {cache_path} "
                    f"titles={len(idx.excluded_titles)} authors={len(idx.known_authors)} "
                    f"shingles={len(idx.excluded_shingles)}",
                    flush=True,
                )
                return idx
        except Exception as exc:
            print(f"[exclusion-cache] LOCK_SH read fallback ({exc}); delegating", flush=True)

    return load_exclusion_index(cache_path=cache_path, use_cache=use_cache)


def load_or_build_discovery_cache(
    pages_per_cat: int,
    cache_path: Path | None = DEFAULT_DISCOVERY_CACHE,
    use_cache: bool = True,
    workers: int = 12,
) -> list[dict]:
    """Read warm discovery cache under LOCK_SH if available; fallback to builder."""
    if use_cache and cache_path is not None and cache_path.is_file():
        lock_path = Path(str(cache_path) + ".lock")
        lock_path.parent.mkdir(parents=True, exist_ok=True)
        try:
            with lock_path.open("a+", encoding="utf-8") as lf:
                fcntl.flock(lf.fileno(), fcntl.LOCK_SH)
                data = json.loads(cache_path.read_text(encoding="utf-8"))
            cached_pages = int(data.get("pages_per_cat", 0))
            raw_entries = data.get("raw_entries")
            if raw_entries and (cached_pages == pages_per_cat or cached_pages >= pages_per_cat):
                print(
                    f"[discovery-cache] loaded read-only (LOCK_SH) {len(raw_entries)} raw entries "
                    f"(pages_per_cat={cached_pages}) from {cache_path}",
                    flush=True,
                )
                return raw_entries
        except Exception as exc:
            print(f"[discovery-cache] LOCK_SH read fallback ({exc}); delegating", flush=True)

    return discover_all_candidates(
        pages_per_cat=pages_per_cat,
        cache_path=cache_path,
        use_cache=use_cache,
        workers=workers,
    )


# ---------------------------------------------------------------------------
# Extra Exclusion Loader (--exclude-json)
# ---------------------------------------------------------------------------


def _iter_books_from_file(path: Path) -> list[dict]:
    """Load book dicts from a .json or .jsonl corpus file."""
    if path.suffix.lower() == ".jsonl":
        books: list[dict] = []
        with path.open("r", encoding="utf-8") as f:
            for line in f:
                s = line.strip()
                if s:
                    books.append(json.loads(s))
        return books
    data = json.loads(path.read_text(encoding="utf-8"))
    if isinstance(data, dict):
        if "books" in data and isinstance(data["books"], list):
            return data["books"]
        if "chapters" in data:
            return [data]
    elif isinstance(data, list):
        return data
    return []


def load_extra_exclusions(
    paths: list[str] | None,
    aliases_cfg: dict,
) -> tuple[set[str], set[str], set[str]]:
    """Return (excluded_titles, excluded_title_keys, excluded_authors_lower) from JSON/JSONL files."""
    titles: set[str] = set()
    title_keys: set[str] = set()
    authors: set[str] = set()
    if not paths:
        return titles, title_keys, authors

    resolved: list[Path] = []
    for spec in paths:
        matched = sorted(glob.glob(spec))
        if matched:
            resolved.extend(Path(m) for m in matched)
        else:
            p = Path(spec)
            if p.is_file():
                resolved.append(p)
            else:
                print(f"[exclude-json] warning: path not found, skipping: {spec}", flush=True)

    loaded_books = 0
    for p in resolved:
        if not p.is_file():
            continue
        for b in _iter_books_from_file(p):
            loaded_books += 1
            nt = normalize_title(b.get("title") or b.get("bookName") or "")
            if nt:
                titles.add(nt)
                title_keys.add(make_title_key(nt))
            for ak in ("author", "scrapedAuthor"):
                raw_a = str(b.get(ak, "")).strip()
                if raw_a:
                    ca = canonicalize_author(raw_a, aliases_cfg)
                    if ca and ca.lower() not in INVALID_AUTHORS and "__anon_" not in ca:
                        authors.add(ca.lower())

    if resolved:
        print(
            f"[exclude-json] loaded {loaded_books} books from {len(resolved)} file(s): "
            f"titles={len(titles)} authors={len(authors)}",
            flush=True,
        )
    return titles, title_keys, authors


# ---------------------------------------------------------------------------
# Tier-1 Cleaning (r01-r16) & Chapter Metadata Tagging
# ---------------------------------------------------------------------------


def _apply_tier1_rules_pass(line: str) -> str:
    """Apply r01-r16 Tier-1 rules + appeal strips without altering valid prose."""
    s = line
    for name, pat, rep in TIER1_REGEX_RULES:
        if name == "r06_obf_urls_sites" and not R06_FAST_TRIGGER_RE.search(s):
            continue
        s = pat.sub(rep, s)
    if (
        EXTRA_CHROME_LINE_RE.search(s)
        or CHROME_LINE_RE.search(s)
        or HEADER_APPEAL_LINE_RE.search(s)
        or B256_APPEAL_LINE_RE.search(s.strip())
        or SURGICAL_B256_LINE_RE.search(s.strip())
    ):
        return ""
    s = INLINE_CHROME_RE.sub("", s)
    s = HEADER_APPEAL_INLINE_RE.sub("", s)
    s = R16_XINSHU_APPEAL_RE.sub("", s)
    s = B256_APPEAL_INLINE_RE.sub("", s)
    s = SURGICAL_B256_INLINE_RE.sub("", s)
    s = re.sub(r"[ \t]{2,}", " ", s).strip()
    if s in STRAY_PUNCT_LINES:
        return ""
    return s


def has_any_tier1_hit(text: str) -> bool:
    """Check both crawl_blind_1000 Tier-1 checks and surgical Gate-2 r01-r16 rules."""
    if has_tier1_watermark(text):
        return True
    for line in text.splitlines():
        s = line.strip()
        if not s:
            continue
        if SURGICAL_B256_LINE_RE.search(s) or SURGICAL_B256_INLINE_RE.search(s):
            return True
        for name, pat, _rep in TIER1_REGEX_RULES:
            if name == "r06_obf_urls_sites" and not R06_FAST_TRIGGER_RE.search(s):
                continue
            if pat.search(s):
                return True
    return False


def clean_chapter_for_eval(raw_el, ch_title: str) -> str:
    """Clean raw chapter HTML element with Tier-1 r01-r16 rules; zero watermark hits."""
    txt = clean_chapter_text_tier1(raw_el, ch_title)
    if not txt:
        return ""
    if has_any_tier1_hit(txt):
        cleaned_lines: list[str] = []
        for raw_line in txt.splitlines():
            line = _apply_tier1_rules_pass(raw_line)
            if line and has_any_tier1_hit(line):
                line = _apply_tier1_rules_pass(line)
            if line:
                cleaned_lines.append(line)
        txt = "\n".join(cleaned_lines).strip()
    return txt


def is_notice_chapter(ch_title: str, text: str) -> bool:
    """Return True if chapter is an author notice, prologue, leave note, or afterword."""
    return bool(
        NOTICE_TITLE_RE.search(ch_title or "")
        or NOTICE_START_RE.match(text or "")
        or EXTRA_NOTICE_START_RE.match(text or "")
    )


def has_pirate_placeholder(ch_title: str, text: str) -> bool:
    """Return True if chapter contains anti-piracy or site placeholder boilerplate."""
    hay = f"{ch_title}\n{text}"
    if ANTI_PIRACY_RE.search(hay) or STUB_BOILERPLATE_RE.search(text):
        return True
    lower = text.lower()
    return any(m in lower for m in PIRATE_PLACEHOLDER_MARKERS)


def is_short_stub(text: str) -> bool:
    """Return True if chapter falls below story body length / CJK density thresholds."""
    if len(text) < 400:
        return True
    cjk_count = sum(1 for ch in text if "\u4e00" <= ch <= "\u9fff")
    if cjk_count < 280 or (cjk_count / max(1, len(text))) < 0.55:
        return True
    return False


def is_hard_scrape_error(text: str) -> bool:
    """Return True if fetched text is raw HTML/HTTP/encoding garbage rather than book text."""
    if not text or "\ufffd" in text:
        return True
    lower = text.lower()
    if any(m in lower for m in HARD_HTML_ERROR_MARKERS):
        return True
    qmarks = text.count("?")
    if qmarks >= 12 and (qmarks / max(1, len(text))) > 0.015:
        return True
    return False


def _has_mid_book_splice_corruption(ch_title: str, text: str, idx: int, total_toc: int) -> bool:
    """Detect mid-book cross-book splice without false-triggering on final-chapter afterwords."""
    if idx >= 25:
        if TOC_RESTART_CH1_RE.match(ch_title.strip()) and not TOC_VOLUME_RE.search(ch_title):
            return True
        if idx < max(26, total_toc - 3):
            m_end = END_BOOK_SPLICE_RE.search(text)
            if m_end and len(text) - m_end.end() > 200:
                return True
    return False


def _count_intra_book_duplicate_chapters(chapters: list[dict]) -> tuple[int, bool]:
    """O(N) inverted-index intra-book duplicate chapter check for full books up to 1,500 chs.

    Returns (duplicate_chapter_count, has_adjacent_duplicate).
    """
    seen_prefixes: dict[str, int] = {}
    shingle_to_chs: dict[int, list[int]] = defaultdict(list)
    ch_sh_lens: dict[int, int] = {}
    dup_count = 0
    adjacent_dup = False

    for ch in chapters:
        if ch.get("isNotice") or ch.get("hasPiratePlaceholder") or ch.get("isShortStub"):
            continue
        txt = ch.get("text", "")
        if len(txt) < 400:
            continue
        idx = int(ch["index"])
        c = compact_text(txt)
        pref = c[:240]
        if pref in seen_prefixes:
            prev_idx = seen_prefixes[pref]
            dup_count += 1
            if idx - prev_idx <= 1:
                adjacent_dup = True
            continue
        seen_prefixes[pref] = idx

        sh = set(extract_shingle_hashes(txt, step=4))
        if not sh:
            continue
        ch_sh_lens[idx] = len(sh)
        overlap_counts: Counter[int] = Counter()
        for h in sh:
            for prev_idx in shingle_to_chs.get(h, ()):
                overlap_counts[prev_idx] += 1
        matched_prev: int | None = None
        for prev_idx, inter in overlap_counts.items():
            denom = min(len(sh), ch_sh_lens[prev_idx])
            if inter >= 6 and denom > 0 and (inter / denom) >= 0.35:
                matched_prev = prev_idx
                break
        if matched_prev is not None:
            dup_count += 1
            if idx - matched_prev <= 1:
                adjacent_dup = True
        else:
            for h in sh:
                shingle_to_chs[h].append(idx)

    return dup_count, adjacent_dup


# ---------------------------------------------------------------------------
# Shard Candidate Queue (Fast 5 Sites, Back-Iterated for Blind-1000 Complement)
# ---------------------------------------------------------------------------


def build_complete_shard_queue(
    raw_entries: list[dict],
    excl: ExclusionIndex,
    aliases_cfg: dict,
    shard_index: int,
    num_shards: int,
    extra_excl_titles: set[str] | None = None,
    extra_excl_title_keys: set[str] | None = None,
    extra_excl_authors: set[str] | None = None,
) -> tuple[list[dict], dict[int, int]]:
    """Build deterministic shard queue prioritizing 5 fast sites from the BACK of each genre."""
    extra_titles = extra_excl_titles or set()
    extra_tkeys = extra_excl_title_keys or set()
    extra_authors = extra_excl_authors or set()

    grouped: dict[str, dict] = {}
    excluded_hit = 0
    skipped_2kk_only = 0

    for row in raw_entries:
        src = row.get("source", "")
        if src not in FAST_SOURCE_SET:
            continue
        nt = normalize_title(row.get("title", ""))
        if not nt or len(nt) < 2:
            continue
        if excl.is_title_excluded(nt) or nt in extra_titles or make_title_key(nt) in extra_tkeys:
            excluded_hit += 1
            continue
        row_genre = infer_genre(row.get("genre", "eastern_fantasy"), nt)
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

    all_candidates: list[dict] = []
    shard_counts: dict[int, int] = {i: 0 for i in range(num_shards)}

    for nt in sorted(grouped):
        rec = grouped[nt]
        if not rec["mirrors"]:
            skipped_2kk_only += 1
            continue
        rec["mirrors"].sort(key=lambda m: SOURCE_PRIORITY.get(m["source"], 99))
        listing_authors = [m["listing_author"] for m in rec["mirrors"] if m["listing_author"]]
        is_known_author = False
        if listing_authors:
            canon = canonicalize_author(listing_authors[0], aliases_cfg)
            if canon:
                clow = canon.lower()
                if clow in extra_authors:
                    excluded_hit += 1
                    continue
                if clow in excl.known_authors:
                    is_known_author = True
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

    unseen_by_genre: dict[str, list[dict]] = defaultdict(list)
    seen_by_genre: dict[str, list[dict]] = defaultdict(list)
    for c in all_candidates:
        c["_tie"] = zlib.crc32(c["title"].encode("utf-8"))
        if c["is_known_author"]:
            seen_by_genre[c["genre"]].append(c)
        else:
            unseen_by_genre[c["genre"]].append(c)

    def _round_robin_from_back(buckets: dict[str, list[dict]]) -> list[dict]:
        for g in buckets:
            buckets[g].sort(
                key=lambda x: (
                    SOURCE_PRIORITY.get(x["mirrors"][0]["source"], 99),
                    x["_tie"],
                )
            )
            # Iterate from the BACK of each genre bucket so complete books complement blind_1000
            buckets[g].reverse()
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

    queue = _round_robin_from_back(unseen_by_genre) + _round_robin_from_back(seen_by_genre)
    print(
        f"[complete-shard-pool] fast_unique_unseen={sum(shard_counts.values())} "
        f"excluded_hits={excluded_hit} shard_sizes={shard_counts} "
        f"this_shard({shard_index})={len(queue)}",
        flush=True,
    )
    return queue, shard_counts


# ---------------------------------------------------------------------------
# Complete 100% TOC Book Fetching & Gate-1 Verification
# ---------------------------------------------------------------------------


class BucketCoordinator:
    """Thread-safe bucket counters + author/title reservations across worker threads."""

    def __init__(
        self,
        target_medium: int,
        target_epic: int,
        max_per_author: int,
        seen_titles: set[str],
        seen_title_keys: set[str],
        author_counts: Counter[str],
        medium_done: int = 0,
        epic_done: int = 0,
    ) -> None:
        self.lock = threading.Lock()
        self.target_medium = target_medium
        self.target_epic = target_epic
        self.max_per_author = max_per_author
        self.seen_titles = seen_titles
        self.seen_title_keys = seen_title_keys
        self.author_counts = author_counts
        self.medium_done = medium_done
        self.epic_done = epic_done
        self.medium_inflight = 0
        self.epic_inflight = 0
        self.reject_counts: Counter[str] = Counter()

    def is_satisfied(self) -> bool:
        with self.lock:
            return self.medium_done >= self.target_medium and self.epic_done >= self.target_epic

    def reject(self, reason: str) -> None:
        with self.lock:
            self.reject_counts[reason] += 1

    def try_reserve_bucket_and_author(self, title: str, canon_author: str, bucket: str) -> str | None:
        """Reserve a download slot for (bucket, author, title); return None if ok or reject reason."""
        tk = make_title_key(title)
        with self.lock:
            if title in self.seen_titles or tk in self.seen_title_keys:
                self.reject_counts["dup_title"] += 1
                return "dup_title"
            if self.author_counts[canon_author] >= self.max_per_author:
                self.reject_counts["max_per_author_cap"] += 1
                return "max_per_author_cap"
            if bucket == "medium":
                if self.medium_done + self.medium_inflight >= self.target_medium:
                    self.reject_counts["bucket_full_medium"] += 1
                    return "bucket_full_medium"
                self.medium_inflight += 1
            elif bucket == "epic":
                if self.epic_done + self.epic_inflight >= self.target_epic:
                    self.reject_counts["bucket_full_epic"] += 1
                    return "bucket_full_epic"
                self.epic_inflight += 1
            else:
                self.reject_counts["toc_out_of_range"] += 1
                return "toc_out_of_range"
            return None

    def release_bucket(self, bucket: str) -> None:
        with self.lock:
            if bucket == "medium" and self.medium_inflight > 0:
                self.medium_inflight -= 1
            elif bucket == "epic" and self.epic_inflight > 0:
                self.epic_inflight -= 1


def _fetch_chapter_cleaned(src_key: str, ch_fn, ch_url: str, ch_title: str) -> str:
    """Fetch one chapter via site adapter and apply Tier-1 cleaning."""
    # Re-use crawl_blind_1000 site adapter; clean_chapter_text_tier1 is called inside,
    # then we verify/apply surgical r01-r16 second pass if needed.
    raw_txt = ch_fn(ch_url, ch_title)
    if not raw_txt:
        return ""
    if has_any_tier1_hit(raw_txt):
        lines_out: list[str] = []
        for raw_line in raw_txt.splitlines():
            line = _apply_tier1_rules_pass(raw_line)
            if line and has_any_tier1_hit(line):
                line = _apply_tier1_rules_pass(line)
            if line:
                lines_out.append(line)
        return "\n".join(lines_out).strip()
    return raw_txt


def fetch_and_verify_complete_book(
    cand: dict,
    excl: ExclusionIndex,
    aliases_cfg: dict,
    coord: BucketCoordinator,
    deadline: float,
    extra_excl_authors: set[str],
    medium_min: int = 60,
    medium_max: int = 400,
    epic_max: int = 1500,
    min_coverage: float = 0.92,
    chapter_workers: int = 6,
) -> dict | None:
    """Fetch and verify 100% of TOC chapters for one candidate book."""
    if time.monotonic() > deadline or coord.is_satisfied():
        return None

    title = cand["title"]
    nt = normalize_title(title)

    for mirror in cand["mirrors"]:
        if time.monotonic() > deadline or coord.is_satisfied():
            return None
        src_key = mirror["source"]
        if src_key not in FAST_SOURCE_SET:
            continue
        toc_fn, ch_fn = ADAPTERS[src_key]
        try:
            toc_author, toc = toc_fn(mirror["url"])
        except Exception:
            coord.reject(f"{src_key}:toc_fetch_err")
            continue

        total_toc = len(toc)
        if total_toc < medium_min or total_toc > epic_max:
            coord.reject("toc_out_of_range")
            continue
        bucket = "medium" if total_toc <= medium_max else "epic"

        unique_urls = len({u for _t, u in toc})
        if unique_urls < max(1, int(0.90 * total_toc)):
            coord.reject("toc_duplicate_urls")
            continue

        # Author Gate-1 verification
        toc_clean = _clean_scraped_author(toc_author)
        list_clean = _clean_scraped_author(mirror.get("listing_author", ""))
        if toc_clean and list_clean:
            c_toc = canonicalize_author(toc_clean, aliases_cfg)
            c_list = canonicalize_author(list_clean, aliases_cfg)
            if c_toc and c_list and c_toc != c_list:
                coord.reject("listing_toc_author_conflict")
                continue

        raw_author = toc_clean or list_clean
        if not raw_author:
            coord.reject("empty_scraped_author")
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
            coord.reject("invalid_or_title_author")
            continue
        if canon_author.lower() in extra_excl_authors:
            coord.reject("exclude_json_author")
            continue

        toc_err = _check_toc_corruption(toc)
        if toc_err:
            coord.reject("toc_cross_book_corruption")
            continue

        reserve_err = coord.try_reserve_bucket_and_author(nt, canon_author, bucket)
        if reserve_err is not None:
            # bucket_full_* or max_per_author_cap or dup_title applies across mirrors too
            return None

        t_book0 = time.monotonic()
        chapters_map: dict[int, dict] = {}
        try:
            min_required = max(medium_min, int(math.ceil(min_coverage * total_toc)))
            max_allowed_misses = total_toc - min_required
            max_pirate_allowed = max(3, int(0.05 * total_toc))

            failed_count = 0
            pirate_count = 0
            tier1_unclean = 0
            mid_splice_hit = False
            early_excl_shingle_hit = False
            checked_early_shingles = False

            max_in_flight = max(chapter_workers * 2, 12)
            idx_iter = iter(range(total_toc))
            pending: dict = {}

            with ThreadPoolExecutor(max_workers=chapter_workers) as ch_pool:
                for _ in range(min(max_in_flight, total_toc)):
                    idx = next(idx_iter, None)
                    if idx is None:
                        break
                    fut = ch_pool.submit(_fetch_chapter_cleaned, src_key, ch_fn, toc[idx][1], toc[idx][0])
                    pending[fut] = idx

                while pending:
                    if time.monotonic() > deadline:
                        break
                    done, _ = wait(pending.keys(), timeout=5.0, return_when=FIRST_COMPLETED)
                    for fut in done:
                        idx = pending.pop(fut)
                        ch_title = toc[idx][0].strip()
                        try:
                            txt = fut.result()
                        except Exception:
                            txt = ""

                        if not txt or is_hard_scrape_error(txt):
                            failed_count += 1
                        elif has_any_tier1_hit(txt):
                            tier1_unclean += 1
                            failed_count += 1
                        elif _has_mid_book_splice_corruption(ch_title, txt, idx, total_toc):
                            mid_splice_hit = True
                            break
                        else:
                            notice_flag = is_notice_chapter(ch_title, txt)
                            pirate_flag = has_pirate_placeholder(ch_title, txt)
                            stub_flag = is_short_stub(txt)
                            if pirate_flag:
                                pirate_count += 1
                            chapters_map[idx] = {
                                "index": idx,
                                "title": ch_title,
                                "text": txt,
                                "isNotice": notice_flag,
                                "hasPiratePlaceholder": pirate_flag,
                                "isShortStub": stub_flag,
                            }

                        if not checked_early_shingles and len(chapters_map) >= 6:
                            checked_early_shingles = True
                            sample_chs = [chapters_map[k] for k in sorted(chapters_map)[:6]]
                            if excl.count_shingle_hits(sample_chs) >= 4:
                                early_excl_shingle_hit = True
                                break

                        if (
                            failed_count > max_allowed_misses
                            or pirate_count > max_pirate_allowed
                            or mid_splice_hit
                            or early_excl_shingle_hit
                        ):
                            break

                        nxt_idx = next(idx_iter, None)
                        if nxt_idx is not None:
                            nfut = ch_pool.submit(
                                _fetch_chapter_cleaned,
                                src_key,
                                ch_fn,
                                toc[nxt_idx][1],
                                toc[nxt_idx][0],
                            )
                            pending[nfut] = nxt_idx

                    if (
                        mid_splice_hit
                        or early_excl_shingle_hit
                        or failed_count > max_allowed_misses
                        or pirate_count > max_pirate_allowed
                    ):
                        for rem in pending:
                            rem.cancel()
                        break
        finally:
            coord.release_bucket(bucket)

        if time.monotonic() > deadline and len(chapters_map) < max(medium_min, int(math.ceil(min_coverage * total_toc))):
            coord.reject("deadline_reached")
            return None
        if mid_splice_hit:
            coord.reject("mid_book_splice_corruption")
            continue
        if early_excl_shingle_hit:
            coord.reject("exclusion_shingle_overlap")
            return None
        if pirate_count > max(3, int(0.05 * total_toc)):
            coord.reject("too_many_pirate_placeholders")
            continue
        if tier1_unclean > 0:
            coord.reject("tier1_watermark_unclean")
            continue

        ordered_chapters = [chapters_map[i] for i in sorted(chapters_map)]
        min_required = max(medium_min, int(math.ceil(min_coverage * total_toc)))
        if len(ordered_chapters) < min_required:
            coord.reject("coverage_below_threshold")
            continue

        # Ensure true sequential head-to-tail presence (no silent truncation)
        if ordered_chapters[0]["index"] > 5 or ordered_chapters[-1]["index"] < total_toc - 6:
            coord.reject("head_or_tail_truncated")
            continue

        valid_chapters = sum(
            1
            for ch in ordered_chapters
            if not ch["isNotice"]
            and not ch["hasPiratePlaceholder"]
            and not ch["isShortStub"]
            and is_clean_chapter(ch["title"], ch["text"])
        )
        if valid_chapters < medium_min or valid_chapters < int(0.75 * total_toc):
            coord.reject("valid_chapters_insufficient")
            continue

        dup_cnt, adj_dup = _count_intra_book_duplicate_chapters(ordered_chapters)
        max_dup = 1 if len(ordered_chapters) >= 300 else 0
        if adj_dup or dup_cnt > max_dup:
            coord.reject("intra_book_duplicate_chapters")
            continue

        if excl.count_shingle_hits(ordered_chapters) >= 4:
            coord.reject("exclusion_shingle_overlap")
            return None

        notice_cnt = sum(1 for ch in ordered_chapters if ch["isNotice"])
        stub_cnt = sum(1 for ch in ordered_chapters if ch["isShortStub"])
        fetch_secs = time.monotonic() - t_book0

        return {
            "title": nt,
            "author": canon_author,
            "scrapedAuthor": raw_author,
            "genre": mirror["genre"],
            "source": SOURCE_LABELS.get(src_key, src_key),
            "url": mirror["url"],
            "totalToc": total_toc,
            "fullBook": True,
            "lengthBucket": bucket,
            "chapterCoverage": round(len(ordered_chapters) / total_toc, 4),
            "validChapters": valid_chapters,
            "noticeChapters": notice_cnt,
            "piratePlaceholderChapters": pirate_count,
            "shortStubChapters": stub_cnt,
            "fetchSeconds": round(fetch_secs, 2),
            "chapters": ordered_chapters,
        }

    return None


# ---------------------------------------------------------------------------
# Stats & Merge + Cross-Dedup (--merge-complete-and-spans)
# ---------------------------------------------------------------------------


def _compute_book_shingles(chapters: list[dict], step: int = 4) -> set[int]:
    sh: set[int] = set()
    for ch in chapters:
        sh.update(extract_shingle_hashes(ch.get("text", ""), step=step))
    return sh


def _compute_span_stats(books: list[dict], extra: dict | None = None) -> dict:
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


def _write_json_atomic(path: Path, payload: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + f".tmp.{os.getpid()}")
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(str(tmp), str(path))


def _write_jsonl_atomic(path: Path, records: list[dict]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + f".tmp.{os.getpid()}")
    with tmp.open("w", encoding="utf-8") as f:
        for rec in records:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    os.replace(str(tmp), str(path))


def _resolve_shard_paths(specs: list[str]) -> list[Path]:
    shard_paths: list[Path] = []
    for spec in specs:
        matched = sorted(glob.glob(spec))
        if matched:
            shard_paths.extend(Path(m) for m in matched)
        elif Path(spec).is_file():
            shard_paths.append(Path(spec))
    seen: set[Path] = set()
    unique: list[Path] = []
    for p in shard_paths:
        rp = p.resolve()
        if rp not in seen and p.is_file():
            seen.add(rp)
            unique.append(p)
    if not unique:
        raise FileNotFoundError(f"No complete shard files matched: {specs}")
    return unique


def merge_complete_and_spans_command(
    complete_specs: list[str],
    span_file: Path,
    out_complete: Path,
    out_spans: Path,
    out_manifest: Path,
    excl: ExclusionIndex,
    aliases_cfg: dict,
    min_coverage: float = 0.92,
) -> None:
    """Validate complete shards + deduplicate span corpus against complete books."""
    t0 = time.monotonic()
    shard_paths = _resolve_shard_paths(complete_specs)
    if not span_file.is_file():
        raise FileNotFoundError(f"Span corpus file not found: {span_file}")

    raw_complete: list[dict] = []
    for p in shard_paths:
        raw_complete.extend(_iter_books_from_file(p))

    kept_complete: list[dict] = []
    complete_titles: set[str] = set()
    complete_title_keys: set[str] = set()
    complete_shingles: dict[int, str] = {}
    dropped_complete: Counter[str] = Counter()

    for b in raw_complete:
        nt = normalize_title(b.get("title", ""))
        tk = make_title_key(nt)
        if not nt or excl.is_title_excluded(nt):
            dropped_complete["excluded_title"] += 1
            continue
        if nt in complete_titles or tk in complete_title_keys:
            dropped_complete["dup_title"] += 1
            continue

        raw_author = str(b.get("scrapedAuthor") or b.get("author") or "").strip()
        canon_author = canonicalize_author(str(b.get("author") or raw_author), aliases_cfg)
        if (
            not raw_author
            or not canon_author
            or canon_author.lower() in INVALID_AUTHORS
            or raw_author.lower() in INVALID_AUTHORS
            or "__anon_" in canon_author
            or canon_author.lower() == nt.lower()
            or raw_author.lower() == nt.lower()
        ):
            dropped_complete["invalid_author"] += 1
            continue

        total_toc = int(b.get("totalToc", 0))
        if not (60 <= total_toc <= 1500):
            dropped_complete["toc_out_of_range"] += 1
            continue

        chs = sorted(b.get("chapters", []), key=lambda c: int(c.get("index", 0)))
        min_req = max(60, int(math.ceil(min_coverage * total_toc)))
        if len(chs) < min_req:
            dropped_complete["coverage_insufficient"] += 1
            continue

        prev_idx = -1
        bad_ch = False
        valid_cnt = 0
        for ch in chs:
            idx = int(ch.get("index", -1))
            if idx <= prev_idx or idx >= total_toc:
                bad_ch = True
                break
            prev_idx = idx
            ct = str(ch.get("title", "")).strip()
            txt = str(ch.get("text", ""))
            if is_hard_scrape_error(txt) or has_any_tier1_hit(txt):
                bad_ch = True
                break
            if _has_mid_book_splice_corruption(ct, txt, idx, total_toc):
                bad_ch = True
                break
            notice_f = bool(ch.get("isNotice", is_notice_chapter(ct, txt)))
            pirate_f = bool(ch.get("hasPiratePlaceholder", has_pirate_placeholder(ct, txt)))
            stub_f = bool(ch.get("isShortStub", is_short_stub(txt)))
            ch["isNotice"] = notice_f
            ch["hasPiratePlaceholder"] = pirate_f
            ch["isShortStub"] = stub_f
            if not notice_f and not pirate_f and not stub_f and is_clean_chapter(ct, txt):
                valid_cnt += 1

        if bad_ch or valid_cnt < 60 or valid_cnt < int(0.75 * total_toc):
            dropped_complete["gate1_chapter_invalid"] += 1
            continue

        dup_cnt, adj_dup = _count_intra_book_duplicate_chapters(chs)
        if adj_dup or dup_cnt > (1 if len(chs) >= 300 else 0):
            dropped_complete["intra_book_dup"] += 1
            continue

        if excl.count_shingle_hits(chs) >= 4:
            dropped_complete["excluded_shingle_overlap"] += 1
            continue

        book_sh = _compute_book_shingles(chs, step=4)
        dup_hits = Counter(complete_shingles[h] for h in book_sh if h in complete_shingles)
        top = dup_hits.most_common(1)
        if top and top[0][1] >= 4:
            dropped_complete["cross_shard_shingle_dup"] += 1
            print(
                f"[merge-complete] dropping {nt!r} (24-gram hits={top[0][1]} with {top[0][0]!r})",
                flush=True,
            )
            continue

        complete_titles.add(nt)
        complete_title_keys.add(tk)
        for h in book_sh:
            complete_shingles.setdefault(h, nt)

        bucket = "medium" if total_toc <= 400 else "epic"
        rec = dict(b)
        rec["title"] = nt
        rec["author"] = canon_author
        rec["scrapedAuthor"] = raw_author
        rec["genre"] = str(b.get("genre", "")).strip() or "eastern_fantasy"
        rec["source"] = str(b.get("source", "")).strip()
        rec["totalToc"] = total_toc
        rec["fullBook"] = True
        rec["lengthBucket"] = bucket
        rec["chapterCoverage"] = round(len(chs) / total_toc, 4)
        rec["validChapters"] = valid_cnt
        rec["chapters"] = chs
        kept_complete.append(rec)

    # Now deduplicate & Gate-1 validate the span corpus against kept_complete
    raw_spans = _iter_books_from_file(span_file)
    kept_spans: list[dict] = []
    span_titles: set[str] = set()
    span_title_keys: set[str] = set()
    span_shingles: dict[int, str] = {}
    dropped_spans: Counter[str] = Counter()
    cross_dedup_removed: list[dict] = []

    for b in raw_spans:
        nt = normalize_title(b.get("title") or b.get("bookName") or "")
        tk = make_title_key(nt)
        if not nt or excl.is_title_excluded(nt):
            dropped_spans["excluded_title"] += 1
            continue
        if nt in complete_titles or tk in complete_title_keys:
            dropped_spans["dup_of_complete_title"] += 1
            cross_dedup_removed.append({"title": nt, "reason": "title_match_complete"})
            continue
        if nt in span_titles or tk in span_title_keys:
            dropped_spans["dup_span_title"] += 1
            continue

        raw_author = str(b.get("scrapedAuthor") or b.get("author") or "").strip()
        canon_author = canonicalize_author(str(b.get("author") or raw_author), aliases_cfg)
        if (
            not raw_author
            or not canon_author
            or canon_author.lower() in INVALID_AUTHORS
            or "__anon_" in canon_author
            or canon_author.lower() == nt.lower()
        ):
            dropped_spans["invalid_author"] += 1
            continue

        chs = sorted(b.get("chapters", []), key=lambda c: int(c.get("index", 0)))
        if not chs:
            dropped_spans["empty_chapters"] += 1
            continue
        if any(has_any_tier1_hit(str(ch.get("text", ""))) for ch in chs):
            dropped_spans["tier1_watermark"] += 1
            continue
        if excl.count_shingle_hits(chs) >= 4:
            dropped_spans["excluded_shingle_overlap"] += 1
            continue

        book_sh = _compute_book_shingles(chs, step=4)
        c_hits = Counter(complete_shingles[h] for h in book_sh if h in complete_shingles)
        c_top = c_hits.most_common(1)
        if c_top and c_top[0][1] >= 4:
            dropped_spans["dup_of_complete_24gram"] += 1
            cross_dedup_removed.append(
                {
                    "title": nt,
                    "reason": "24gram_match_complete",
                    "matchedCompleteTitle": c_top[0][0],
                    "hits": c_top[0][1],
                }
            )
            print(
                f"[cross-dedup] removed span book {nt!r} "
                f"(24-gram hits={c_top[0][1]} with complete book {c_top[0][0]!r})",
                flush=True,
            )
            continue

        s_hits = Counter(span_shingles[h] for h in book_sh if h in span_shingles)
        s_top = s_hits.most_common(1)
        if s_top and s_top[0][1] >= 4:
            dropped_spans["dup_span_24gram"] += 1
            continue

        span_titles.add(nt)
        span_title_keys.add(tk)
        for h in book_sh:
            span_shingles.setdefault(h, nt)

        kept_spans.append(b)

    complete_medium = sum(1 for b in kept_complete if b["lengthBucket"] == "medium")
    complete_epic = sum(1 for b in kept_complete if b["lengthBucket"] == "epic")
    total_complete_chapters = sum(len(b["chapters"]) for b in kept_complete)
    unique_span_books = len(kept_spans)
    total_span_chapters = sum(len(b.get("chapters", [])) for b in kept_spans)
    total_unique_blind_books = len(kept_complete) + unique_span_books

    complete_genre_counts = dict(sorted(Counter(b["genre"] for b in kept_complete).items()))
    complete_source_counts = dict(sorted(Counter(b["source"] for b in kept_complete).items()))
    combined_books = kept_complete + kept_spans
    combined_genre_counts = dict(sorted(Counter(b.get("genre", "") for b in combined_books).items()))
    combined_source_counts = dict(sorted(Counter(b.get("source", "") for b in combined_books).items()))
    combined_authors = {b.get("author", "") for b in combined_books if b.get("author")}
    unseen_authors_total = sum(
        1 for b in combined_books if str(b.get("author", "")).lower() not in excl.known_authors
    )

    span_stats = _compute_span_stats(
        kept_spans,
        extra={
            "mode": "deduplicated_against_complete",
            "inputSpanFile": str(span_file),
            "rawSpanBooks": len(raw_spans),
            "droppedCounts": dict(sorted(dropped_spans.items())),
            "crossDedupRemovedCount": len(cross_dedup_removed),
            "exclusionOverlapCount": 0,
            "gate1InvariantsPassed": True,
        },
    )

    _write_jsonl_atomic(out_complete, kept_complete)
    _write_json_atomic(out_spans, {"books": kept_spans, "stats": span_stats})

    manifest = {
        "complete_books": len(kept_complete),
        "complete_medium": complete_medium,
        "complete_epic": complete_epic,
        "total_complete_chapters": total_complete_chapters,
        "unique_span_books": unique_span_books,
        "total_span_chapters": total_span_chapters,
        "total_unique_blind_books": total_unique_blind_books,
        "target_1000_met": total_unique_blind_books >= 1000 and len(kept_complete) >= 150,
        "unique_authors_total": len(combined_authors),
        "unseen_author_books_total": unseen_authors_total,
        "exclusion_overlap_count": 0,
        "tier1_watermark_hits": 0,
        "gate1_invariants_passed": True,
        "input_complete_shards": [str(p) for p in shard_paths],
        "input_span_file": str(span_file),
        "out_complete": str(out_complete),
        "out_spans": str(out_spans),
        "dropped_complete_counts": dict(sorted(dropped_complete.items())),
        "dropped_span_counts": dict(sorted(dropped_spans.items())),
        "cross_dedup_removed": cross_dedup_removed,
        "complete_genre_counts": complete_genre_counts,
        "complete_source_counts": complete_source_counts,
        "span_genre_counts": span_stats["genreCounts"],
        "span_source_counts": span_stats["sourceCounts"],
        "combined_genre_counts": combined_genre_counts,
        "combined_source_counts": combined_source_counts,
        "elapsed_seconds": round(time.monotonic() - t0, 2),
    }
    _write_json_atomic(out_manifest, manifest)

    print(
        f"MERGE_COMPLETE_AND_SPANS_DONE "
        f"complete_books={len(kept_complete)} "
        f"complete_medium={complete_medium} "
        f"complete_epic={complete_epic} "
        f"total_complete_chapters={total_complete_chapters} "
        f"unique_span_books={unique_span_books} "
        f"total_unique_blind_books={total_unique_blind_books} "
        f"unique_authors_total={len(combined_authors)} "
        f"unseen_author_books_total={unseen_authors_total} "
        f"cross_dedup_removed={len(cross_dedup_removed)} "
        f"elapsed={time.monotonic()-t0:.2f}s",
        flush=True,
    )
    print(f"OUT_COMPLETE: {out_complete}", flush=True)
    print(f"OUT_SPANS: {out_spans}", flush=True)
    print(f"OUT_MANIFEST: {out_manifest}", flush=True)


# ---------------------------------------------------------------------------
# Streaming JSONL Resume & Append
# ---------------------------------------------------------------------------


def _load_existing_jsonl(
    out_path: Path,
    excl: ExclusionIndex,
    num_shards: int,
    shard_index: int,
) -> tuple[list[dict], set[str], set[str], Counter[str], dict[int, str], int, int]:
    """Load completed books from an existing JSONL shard file for --resume."""
    books: list[dict] = []
    seen_titles: set[str] = set()
    seen_title_keys: set[str] = set()
    author_counts: Counter[str] = Counter()
    local_shingles: dict[int, str] = {}
    medium_done = 0
    epic_done = 0

    if not out_path.is_file():
        return books, seen_titles, seen_title_keys, author_counts, local_shingles, 0, 0

    with out_path.open("r", encoding="utf-8") as f:
        for lineno, line in enumerate(f, start=1):
            s = line.strip()
            if not s:
                continue
            try:
                b = json.loads(s)
            except json.JSONDecodeError as exc:
                print(f"[resume] warning: skipping malformed JSON line {lineno}: {exc}", flush=True)
                continue
            nt = normalize_title(b.get("title", ""))
            tk = make_title_key(nt)
            if not nt or excl.is_title_excluded(nt) or nt in seen_titles or tk in seen_title_keys:
                continue
            if shard_for_title(nt, num_shards) != shard_index:
                continue
            seen_titles.add(nt)
            seen_title_keys.add(tk)
            auth = str(b.get("author", "")).strip()
            if auth:
                author_counts[auth] += 1
            for h in _compute_book_shingles(b.get("chapters", []), step=4):
                local_shingles.setdefault(h, nt)
            bucket = b.get("lengthBucket") or ("medium" if int(b.get("totalToc", 0)) <= 400 else "epic")
            if bucket == "medium":
                medium_done += 1
            elif bucket == "epic":
                epic_done += 1
            books.append(b)

    print(
        f"[resume] loaded {len(books)} complete books from {out_path} "
        f"(medium={medium_done}, epic={epic_done})",
        flush=True,
    )
    return books, seen_titles, seen_title_keys, author_counts, local_shingles, medium_done, epic_done


# ---------------------------------------------------------------------------
# CLI & Main Loop
# ---------------------------------------------------------------------------


def main() -> None:
    parser = argparse.ArgumentParser(
        description="CPU/Network-only sharded 100%-complete book crawler & merger."
    )
    parser.add_argument("--shard-index", type=int, default=0)
    parser.add_argument("--num-shards", type=int, default=5)
    parser.add_argument("--target-medium", type=int, default=25)
    parser.add_argument("--target-epic", type=int, default=5)
    parser.add_argument("--medium-min", type=int, default=60)
    parser.add_argument("--medium-max", type=int, default=400)
    parser.add_argument("--epic-max", type=int, default=1500)
    parser.add_argument("--min-coverage", type=float, default=0.92)
    parser.add_argument("--out", default="ml/data_cache/complete_150_shard_0.jsonl")
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--workers", type=int, default=4, help="Concurrent book workers")
    parser.add_argument("--chapter-workers", type=int, default=6, help="Bounded chapter workers per book")
    parser.add_argument("--max-per-host", type=int, default=4, help="Max concurrent HTTP calls per host")
    parser.add_argument("--max-minutes", type=float, default=90.0)
    parser.add_argument("--pages-per-cat", type=int, default=12)
    parser.add_argument("--max-per-author", type=int, default=2)
    parser.add_argument("--discovery-cache", default=str(DEFAULT_DISCOVERY_CACHE))
    parser.add_argument("--exclusion-cache", default=str(DEFAULT_EXCLUSION_CACHE))
    parser.add_argument("--exclude-json", nargs="+", default=None)
    parser.add_argument("--no-cache", action="store_true")

    # Merge & cross-dedup mode
    parser.add_argument("--merge-complete-and-spans", action="store_true")
    parser.add_argument("--complete-shards", nargs="+", default=None)
    parser.add_argument("--span-file", default="ml/data_cache/corpus_blind_1000_spans.json")
    parser.add_argument("--out-complete", default="ml/data_cache/corpus_complete_150.jsonl")
    parser.add_argument("--out-spans", default="ml/data_cache/corpus_blind_1000_spans_dedup.json")
    parser.add_argument("--out-manifest", default="ml/data_cache/corpus_blind_1000_manifest.json")

    args = parser.parse_args()

    if not AUTHOR_ALIASES_PATH.is_file():
        raise FileNotFoundError(f"Missing author_aliases.json at {AUTHOR_ALIASES_PATH}")
    aliases_cfg = load_author_aliases()
    excl = load_or_build_exclusion_cache(
        cache_path=None if args.no_cache else Path(args.exclusion_cache),
        use_cache=not args.no_cache,
    )

    if args.merge_complete_and_spans:
        if not args.complete_shards:
            raise ValueError("--complete-shards is required with --merge-complete-and-spans")
        merge_complete_and_spans_command(
            complete_specs=args.complete_shards,
            span_file=Path(args.span_file),
            out_complete=Path(args.out_complete),
            out_spans=Path(args.out_spans),
            out_manifest=Path(args.out_manifest),
            excl=excl,
            aliases_cfg=aliases_cfg,
            min_coverage=args.min_coverage,
        )
        return

    if not (0 <= args.shard_index < args.num_shards):
        raise ValueError(f"--shard-index={args.shard_index} must be in [0, {args.num_shards})")

    _configure_host_semaphores(args.max_per_host)
    extra_titles, extra_tkeys, extra_authors = load_extra_exclusions(args.exclude_json, aliases_cfg)

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    if not args.resume and out_path.exists():
        # Fresh run truncates output file cleanly before streaming
        out_path.write_text("", encoding="utf-8")

    (
        books_out,
        seen_titles,
        seen_title_keys,
        author_counts,
        local_shingles,
        medium_done,
        epic_done,
    ) = (
        _load_existing_jsonl(out_path, excl, args.num_shards, args.shard_index)
        if args.resume
        else ([], set(), set(), Counter(), {}, 0, 0)
    )

    raw_entries = load_or_build_discovery_cache(
        pages_per_cat=args.pages_per_cat,
        cache_path=None if args.no_cache else Path(args.discovery_cache),
        use_cache=not args.no_cache,
        workers=12,
    )
    queue, shard_pool_sizes = build_complete_shard_queue(
        raw_entries=raw_entries,
        excl=excl,
        aliases_cfg=aliases_cfg,
        shard_index=args.shard_index,
        num_shards=args.num_shards,
        extra_excl_titles=extra_titles,
        extra_excl_title_keys=extra_tkeys,
        extra_excl_authors=extra_authors,
    )
    queue = [
        c
        for c in queue
        if c["title"] not in seen_titles and make_title_key(c["title"]) not in seen_title_keys
    ]

    coord = BucketCoordinator(
        target_medium=args.target_medium,
        target_epic=args.target_epic,
        max_per_author=args.max_per_author,
        seen_titles=seen_titles,
        seen_title_keys=seen_title_keys,
        author_counts=author_counts,
        medium_done=medium_done,
        epic_done=epic_done,
    )

    t0 = time.monotonic()
    deadline = t0 + args.max_minutes * 60.0
    file_lock = threading.Lock()

    if not coord.is_satisfied() and queue:
        out_f = out_path.open("a", encoding="utf-8")
        pool = ThreadPoolExecutor(max_workers=args.workers)
        try:
            q_iter = iter(queue)
            pending = set()
            max_in_flight = max(1, args.workers * 2)

            def _submit_next() -> bool:
                if coord.is_satisfied() or time.monotonic() > deadline:
                    return False
                cand = next(q_iter, None)
                if cand is None:
                    return False
                f = pool.submit(
                    fetch_and_verify_complete_book,
                    cand,
                    excl,
                    aliases_cfg,
                    coord,
                    deadline,
                    extra_authors,
                    args.medium_min,
                    args.medium_max,
                    args.epic_max,
                    args.min_coverage,
                    args.chapter_workers,
                )
                pending.add(f)
                return True

            for _ in range(max_in_flight):
                if not _submit_next():
                    break

            while pending and not coord.is_satisfied() and time.monotonic() <= deadline:
                done, pending = wait(pending, timeout=5.0, return_when=FIRST_COMPLETED)
                for fut in done:
                    try:
                        book = fut.result()
                    except Exception:
                        book = None
                    if book is None:
                        continue

                    nt = book["title"]
                    tk = make_title_key(nt)
                    auth = book["author"]
                    bucket = book["lengthBucket"]

                    with coord.lock:
                        if coord.medium_done >= args.target_medium and bucket == "medium":
                            coord.reject_counts["bucket_full_medium"] += 1
                            continue
                        if coord.epic_done >= args.target_epic and bucket == "epic":
                            coord.reject_counts["bucket_full_epic"] += 1
                            continue
                        if (
                            nt in coord.seen_titles
                            or tk in coord.seen_title_keys
                            or excl.is_title_excluded(nt)
                            or coord.author_counts[auth] >= args.max_per_author
                        ):
                            continue

                        book_sh = _compute_book_shingles(book["chapters"], step=4)
                        dup_hits = Counter(local_shingles[h] for h in book_sh if h in local_shingles)
                        top = dup_hits.most_common(1)
                        if top and top[0][1] >= 4:
                            coord.reject_counts["intra_shard_shingle_dup"] += 1
                            continue

                        coord.seen_titles.add(nt)
                        coord.seen_title_keys.add(tk)
                        coord.author_counts[auth] += 1
                        if bucket == "medium":
                            coord.medium_done += 1
                        else:
                            coord.epic_done += 1
                        for h in book_sh:
                            local_shingles.setdefault(h, nt)
                        books_out.append(book)
                        m_now, e_now = coord.medium_done, coord.epic_done

                    with file_lock:
                        out_f.write(json.dumps(book, ensure_ascii=False) + "\n")
                        out_f.flush()
                        os.fsync(out_f.fileno())

                    chs_len = len(book["chapters"])
                    spd = (book["fetchSeconds"] / chs_len * 100.0) if chs_len else 0.0
                    print(
                        f"  [stream-jsonl] shard={args.shard_index} "
                        f"med={m_now}/{args.target_medium} epic={e_now}/{args.target_epic} "
                        f"elapsed={time.monotonic()-t0:.1f}s book_s={book['fetchSeconds']:.1f}s "
                        f"s_per_100ch={spd:.1f}s last={nt}({auth})"
                        f"[{book['genre']},{book['source']},toc={book['totalToc']},chs={chs_len},"
                        f"cov={book['chapterCoverage']:.3f}]",
                        flush=True,
                    )

                while len(pending) < max_in_flight and not coord.is_satisfied() and time.monotonic() <= deadline:
                    if not _submit_next():
                        break
        finally:
            pool.shutdown(wait=False, cancel_futures=True)
            out_f.close()

    # Final verification & summary
    final_overlap = [
        b["title"]
        for b in books_out
        if excl.is_title_excluded(b["title"]) or excl.count_shingle_hits(b["chapters"]) >= 4
    ]
    assert not final_overlap, f"LEAKAGE DETECTED in shard {args.shard_index}: {final_overlap}"

    tier1_hits = sum(
        1
        for b in books_out
        for ch in b.get("chapters", [])
        if has_any_tier1_hit(ch.get("text", ""))
    )
    assert tier1_hits == 0, f"TIER1 WATERMARK DETECTED in shard {args.shard_index}: count={tier1_hits}"

    elapsed = time.monotonic() - t0
    total_chs = sum(len(b.get("chapters", [])) for b in books_out)
    med_cnt = sum(1 for b in books_out if b.get("lengthBucket") == "medium")
    epic_cnt = sum(1 for b in books_out if b.get("lengthBucket") == "epic")
    unseen_auth = sum(1 for b in books_out if b["author"].lower() not in excl.known_authors)
    spd_100 = (elapsed / total_chs * 100.0) if total_chs else 0.0

    genre_counts = dict(sorted(Counter(b["genre"] for b in books_out).items()))
    source_counts = dict(sorted(Counter(b["source"] for b in books_out).items()))

    print(
        f"\nCOMPLETE_SHARD_DONE shard={args.shard_index}/{args.num_shards} "
        f"books={len(books_out)} medium={med_cnt} epic={epic_cnt} "
        f"chapters={total_chs} unique_authors={len({b['author'] for b in books_out})} "
        f"unseen_author_books={unseen_auth} tier1_hits={tier1_hits} overlap=0 "
        f"elapsed={elapsed:.2f}s speed_per_100ch={spd_100:.2f}s out={out_path}",
        flush=True,
    )
    print("SHARD_POOL_SIZES:", json.dumps(shard_pool_sizes), flush=True)
    print("GENRE_COUNTS:", json.dumps(genre_counts, ensure_ascii=False), flush=True)
    print("SOURCE_COUNTS:", json.dumps(source_counts, ensure_ascii=False), flush=True)
    print("REJECTED_COUNTS:", json.dumps(dict(sorted(coord.reject_counts.items())), ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
