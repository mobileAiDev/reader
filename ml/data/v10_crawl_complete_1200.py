#!/usr/bin/env python3
"""Isolated V10 1,200+ True-Complete Novel Crawler & Inline 7-Gate Surgical Pipeline.

Full unthrottled M1 Pro throughput edition:
  1. High-speed Keep-Alive `HTTPAdapter(pool_maxsize=32)` per thread + per-host
     `Semaphore(max_per_host)` patched onto both `crawl_blind_1000` and
     `crawl_blind_1000_v2` (eliminating the legacy 55ms serial `_SOURCE_RATE_LOCKS`
     bottleneck and `pool_maxsize=10` TLS reconnect thrashing, plus preventing 404
     probes from tripping `_DEAD_SOURCES`).
  2. Per-Host Balanced Book Lanes (`max_books_per_host=4` across all 5 complete-book
     hosts simultaneously so fast single-page hosts are never starved by multi-page
     or epic downloads on a single host).
  3. Multi-book author prioritization (2..5 books/author, targeting >=220 multi-book
     authors) interleaved across hosts and all 13 genres, targeting >=1,260 PASS
     complete books (including >=350 epic >=350-chapter novels).
  4. Inline 100%-chapter 7-Gate Deep Surgical Sanitization + atomic streaming JSONL
     checkpointing (`--resume`) + final global 24-gram deduplicated seal.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict, deque
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, as_completed, wait
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import random
import re
import sys
import threading
import time
from typing import Any
import urllib.parse
import zlib

from bs4 import BeautifulSoup
import requests
from requests.adapters import HTTPAdapter

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

import ml.data.crawl_blind_1000 as cb1  # noqa: E402
import ml.data.crawl_blind_1000_v2 as cb2  # noqa: E402
from ml.data.crawl_blind_1000 import (  # noqa: E402
    HEADERS,
    INVALID_AUTHORS,
    SOURCE_LABELS,
    TARGET_GENRES,
    ExclusionIndex,
    _check_toc_corruption,
    _clean_scraped_author,
    _parse_listing_page,
    extract_shingle_hashes,
    infer_genre,
    make_title_key,
)
from ml.data.crawl_blind_1000_v2 import (  # noqa: E402
    ADAPTERS_V2,
    _build_listing_tasks_v2,
    _pick_three_span_indices_v2,
    evaluate_book_gate1_v2,
)
from ml.data.crawl_complete_books import (  # noqa: E402
    _has_mid_book_splice_corruption,
    _write_json_atomic,
    has_pirate_placeholder,
    is_hard_scrape_error,
    is_notice_chapter,
    is_short_stub,
)
from ml.data.crawl_extra_books import (  # noqa: E402
    _decode_bytes,
    canonicalize_author,
    load_author_aliases,
    normalize_title,
)
from ml.data.v10_clean_seven_gates import (  # noqa: E402
    ANTHOLOGY_TITLE_RE,
    COMPLETE_STATUS_RE,
    DEFAULT_V2_DIR,
    DEFAULT_V10_CACHE_DIR,
    DEFAULT_V10_DIR,
    ENDING_TEXT_RE,
    ENDING_TITLE_RE,
    FOREIGN_AUTHOR_PREFIX_RE,
    SERIAL_ONGOING_STATUS_RE,
    TRANSLATED_CLASSIC_TITLE_RE,
    build_or_load_v10_blind_firewall,
    run_batch_seven_gate_clean,
    sanitize_and_audit_complete_book_v10,
)

FAST_COMPLETE_SOURCES: tuple[str, ...] = (
    "sangshixs",
    "xbotaodz",
    "kk169",
    "luoxiadushu",
    "wxscs",
)
SOURCE_PRIORITY_V10: dict[str, int] = {
    "sangshixs": 0,
    "xbotaodz": 1,
    "kk169": 2,
    "luoxiadushu": 3,
    "wxscs": 4,
}

STATUS_META_SELECTORS = (
    'meta[property="og:novel:status"]',
    'meta[name="og:novel:status"]',
)
STATUS_TEXT_RE = re.compile(
    r"(?:状态|连载状态|小说状态|写作进程)\s*[:：]?\s*(已完结|完结|全本|完本|连载中|连载|未完)"
)

# ---------------------------------------------------------------------------
# High-Throughput Keep-Alive Per-Host Semaphore HTTP Engine
# ---------------------------------------------------------------------------

_V10_TLS = threading.local()
_V10_HOST_SEMS: dict[str, threading.Semaphore] = {}
_V10_SEM_LOCK = threading.Lock()
_V10_MAX_PER_HOST = 12


def _get_v10_session() -> requests.Session:
    sess = getattr(_V10_TLS, "session", None)
    if sess is None:
        sess = requests.Session()
        sess.headers.update(HEADERS)
        adapter = HTTPAdapter(pool_connections=32, pool_maxsize=32, max_retries=0)
        sess.mount("http" + "://", adapter)
        sess.mount("https" + "://", adapter)
        _V10_TLS.session = sess
    return sess


def _get_v10_host_sem(source_key: str) -> threading.Semaphore:
    sem = _V10_HOST_SEMS.get(source_key)
    if sem is not None:
        return sem
    with _V10_SEM_LOCK:
        if source_key not in _V10_HOST_SEMS:
            _V10_HOST_SEMS[source_key] = threading.Semaphore(_V10_MAX_PER_HOST)
        return _V10_HOST_SEMS[source_key]


def _v10_fast_http_fetch(
    source_key: str,
    url: str,
    timeout: float | tuple[float, float] = (3.5, 7.5),
    retries: int = 2,
) -> tuple[str, str]:
    """Keep-Alive pooled HTTP fetcher bounded purely by per-host concurrency semaphore."""
    sem = _get_v10_host_sem(source_key)
    eff_timeout = (3.5, float(timeout)) if isinstance(timeout, (int, float)) else timeout
    last_exc: Exception | None = None
    for attempt in range(retries):
        with sem:
            sess = _get_v10_session()
            try:
                r = sess.get(url, timeout=eff_timeout)
                if r.status_code in (429, 500, 502, 503, 504):
                    raise requests.HTTPError(f"HTTP {r.status_code}", response=r)
                r.raise_for_status()
                return r.url, _decode_bytes(r.content)
            except Exception as exc:
                last_exc = exc
                if isinstance(exc, requests.HTTPError) and getattr(exc.response, "status_code", 0) == 404:
                    break
        if attempt + 1 < retries:
            time.sleep(0.25 * (attempt + 1) + random.uniform(0.0, 0.12))
    assert last_exc is not None
    raise last_exc


def _install_v10_fast_http(max_per_host: int = 12) -> None:
    global _V10_MAX_PER_HOST
    _V10_MAX_PER_HOST = max(2, int(max_per_host))
    with _V10_SEM_LOCK:
        for src in (*FAST_COMPLETE_SOURCES, "2kk"):
            _V10_HOST_SEMS[src] = threading.Semaphore(_V10_MAX_PER_HOST)
    cb1._DEAD_SOURCES.clear()
    cb1._SOURCE_FAILS.clear()
    cb1._http_fetch = _v10_fast_http_fetch
    cb2._http_fetch = _v10_fast_http_fetch


def _extract_status_from_html(html_text: str) -> str:
    soup = BeautifulSoup(html_text[:14000], "lxml")
    for sel in STATUS_META_SELECTORS:
        el = soup.select_one(sel)
        if el and el.get("content"):
            return el["content"].strip()
    head_txt = soup.get_text(" ", strip=True)[:1800]
    m = STATUS_TEXT_RE.search(head_txt)
    return m.group(1).strip() if m else ""


def _fetch_toc_and_status_v10(
    source_key: str,
    book_url: str,
) -> tuple[str, str, list[tuple[str, str]]]:
    """Single-request TOC + author + completion status parser."""
    final_u, html_text = _v10_fast_http_fetch(source_key, book_url)
    status = _extract_status_from_html(html_text)
    soup = BeautifulSoup(html_text, "lxml")
    author = ""

    if source_key in ("wxscs", "sangshixs", "kk169"):
        meta_a = soup.select_one('meta[property="og:novel:author"], meta[property="og:author"]')
        if meta_a and meta_a.get("content"):
            author = meta_a["content"].strip()
    elif source_key == "xbotaodz":
        li0 = soup.select_one(".novelinfo-l li")
        if li0:
            author = re.sub(r"^作者[:：]\s*", "", li0.get_text(strip=True))
    elif source_key == "luoxiadushu":
        for p_el in soup.select(".book-describe > p"):
            t_txt = p_el.get_text(strip=True)
            if "作者" in t_txt:
                author = re.sub(r"^.*?作者[:：]\s*", "", t_txt)
                break

    if source_key == "wxscs":
        links = soup.select("#all-chapter a")
    elif source_key == "sangshixs":
        links = soup.select("#booklist li a")
    elif source_key == "kk169":
        toc_a = soup.select_one("a.b_hot")
        if toc_a and toc_a.get("href"):
            final_u, html_toc = _v10_fast_http_fetch("kk169", urllib.parse.urljoin(final_u, toc_a["href"]))
            soup = BeautifulSoup(html_toc, "lxml")
        links = soup.select(".chapter a")
    elif source_key == "xbotaodz":
        links = soup.select(".fulldir ul li a")
    elif source_key == "luoxiadushu":
        links = soup.select("#content-list ul li a")
    else:
        toc_fn, _ = ADAPTERS_V2[source_key]
        a_fb, toc_fb = toc_fn(book_url)
        return a_fb, status, toc_fb

    toc = [
        (a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"]))
        for a in links
        if a.get("href")
    ]
    return _clean_scraped_author(author), status, toc


# ---------------------------------------------------------------------------
# Stage 1: Discovery Pool Loader & Complete-Feed-Boosted Expansion
# ---------------------------------------------------------------------------


def _build_deep_listing_tasks_v10(
    max_pages_per_cat: int,
    already_fetched_urls: set[str],
    include_complete_tops: bool = True,
) -> list[tuple[str, str, str]]:
    tasks: list[tuple[str, str, str]] = []
    seen_task_urls: set[str] = set(already_fetched_urls)

    for src, genre, u in _build_listing_tasks_v2(min(max_pages_per_cat, 65)):
        if src in FAST_COMPLETE_SOURCES and u not in seen_task_urls:
            seen_task_urls.add(u)
            tasks.append((src, genre, u))

    seed_tasks = _build_listing_tasks_v2(2)

    if include_complete_tops:
        for src, genre, u1 in seed_tasks:
            if src == "kk169" and "fulltop" in u1 and u1.endswith("/2.html"):
                for p in range(3, 135):
                    cu = f"{u1[:-7]}/{p}.html"
                    if cu not in seen_task_urls:
                        seen_task_urls.add(cu)
                        tasks.append((src, genre, cu))
            elif src == "xbotaodz" and u1.endswith("/over/"):
                for p in range(2, 45):
                    cu = f"{u1}{p}/"
                    if cu not in seen_task_urls:
                        seen_task_urls.add(cu)
                        tasks.append((src, genre, cu))

    if max_pages_per_cat > 25:
        for src, genre, u2 in seed_tasks:
            if src not in FAST_COMPLETE_SOURCES:
                continue
            if src == "sangshixs":
                cap_for_src = min(max_pages_per_cat, 25)
            elif src == "xbotaodz":
                cap_for_src = min(max_pages_per_cat, 25)
            elif src == "kk169":
                cap_for_src = min(max_pages_per_cat, 110)
            else:
                cap_for_src = max_pages_per_cat

            for p in range(3, cap_for_src + 1):
                cand_u = ""
                if u2.endswith("_p2.html"):
                    cand_u = f"{u2[:-8]}_p{p}.html"
                elif u2.endswith("index_2.html"):
                    cand_u = f"{u2[:-12]}index_{p}.html"
                elif u2.endswith("/2.html"):
                    cand_u = f"{u2[:-7]}/{p}.html"
                elif u2.endswith("/2/"):
                    cand_u = f"{u2[:-3]}/{p}/"
                if cand_u and cand_u not in seen_task_urls:
                    seen_task_urls.add(cand_u)
                    tasks.append((src, genre, cand_u))

    return tasks


def build_or_load_v10_discovery_pool(
    cache_dir: Path = DEFAULT_V10_CACHE_DIR,
    pages_per_cat: int = 50,
    expand_live: bool = True,
    workers: int = 24,
) -> list[dict]:
    cache_dir.mkdir(parents=True, exist_ok=True)
    disc_path = cache_dir / "v10_discovery_pool.json"

    raw_entries: list[dict] = []
    seen_keys: set[tuple[str, str]] = set()
    fetched_listing_urls: set[str] = set()
    cached_horizon = 0
    has_complete_tops = False

    def _add_rows(rows: list[dict], from_complete_feed: bool = False) -> None:
        for row in rows:
            src = row.get("source", "")
            url = row.get("url", "")
            if src in FAST_COMPLETE_SOURCES and url and (src, url) not in seen_keys:
                seen_keys.add((src, url))
                r_copy = dict(row)
                if from_complete_feed or "fulltop" in url or "/over/" in url:
                    r_copy["fromCompleteFeed"] = True
                raw_entries.append(r_copy)

    if disc_path.is_file():
        data = json.loads(disc_path.read_text(encoding="utf-8"))
        cached_horizon = int(data.get("pages_per_cat", 0))
        has_complete_tops = bool(data.get("has_complete_tops", False))
        fetched_listing_urls.update(data.get("fetched_listing_urls", []))
        _add_rows(data.get("raw_entries", []))
        if raw_entries and (not expand_live or (cached_horizon >= pages_per_cat and has_complete_tops)):
            print(
                f"[v10-discovery] loaded {len(raw_entries)} cached entries "
                f"(horizon={cached_horizon}, complete_tops={has_complete_tops}) from {disc_path}",
                flush=True,
            )
            return raw_entries

    v2_disc = DEFAULT_V2_DIR / "cache/discovery_pool.json"
    if v2_disc.is_file():
        v2_data = json.loads(v2_disc.read_text(encoding="utf-8"))
        _add_rows(v2_data.get("raw_entries", []))
        for src_45, _g_45, u_45 in _build_listing_tasks_v2(45):
            if src_45 in FAST_COMPLETE_SOURCES:
                fetched_listing_urls.add(u_45)

    if expand_live:
        t0 = time.monotonic()
        delta_tasks = _build_deep_listing_tasks_v10(
            pages_per_cat,
            fetched_listing_urls,
            include_complete_tops=True,
        )
        if delta_tasks:
            done_cnt = 0
            new_hits = 0
            with ThreadPoolExecutor(max_workers=workers) as pool:
                futs = {
                    pool.submit(_parse_listing_page, src, g, u): (u, ("fulltop" in u or "/over/" in u))
                    for src, g, u in delta_tasks
                }
                for fut in as_completed(futs):
                    u_done, is_cfeed = futs[fut]
                    fetched_listing_urls.add(u_done)
                    done_cnt += 1
                    try:
                        before = len(raw_entries)
                        _add_rows(fut.result(), from_complete_feed=is_cfeed)
                        new_hits += len(raw_entries) - before
                    except Exception:
                        pass
                    if done_cnt % 150 == 0 or done_cnt == len(delta_tasks):
                        print(
                            f"  [v10-discovery-live] {done_cnt}/{len(delta_tasks)} new pages "
                            f"(+{new_hits} books, total={len(raw_entries)}) "
                            f"elapsed={time.monotonic()-t0:.1f}s",
                            flush=True,
                        )
        has_complete_tops = True

    new_horizon = max(cached_horizon, pages_per_cat if expand_live else 45)
    _write_json_atomic(
        disc_path,
        {
            "pages_per_cat": new_horizon,
            "has_complete_tops": has_complete_tops,
            "entry_count": len(raw_entries),
            "built_at": datetime.now(timezone.utc).isoformat(),
            "fetched_listing_urls": sorted(fetched_listing_urls),
            "raw_entries": raw_entries,
        },
    )
    print(
        f"[v10-discovery] total unique fast-source entries={len(raw_entries)} "
        f"(horizon={new_horizon}, complete_tops={has_complete_tops}) -> {disc_path}",
        flush=True,
    )
    return raw_entries


# ---------------------------------------------------------------------------
# Stage 2: Per-Host Balanced & Multi-Author-Prioritized Candidate Lanes
# ---------------------------------------------------------------------------


def build_v10_per_host_lanes(
    raw_entries: list[dict],
    firewall: ExclusionIndex,
    aliases_cfg: dict,
    already_done_titles: set[str],
    already_done_tkeys: set[str],
    active_author_counts: Counter[str] | None = None,
) -> dict[str, deque[dict[str, Any]]]:
    """Build 5 per-host deques (each internally interleaved across multi-author + 13 genres)."""
    grouped: dict[str, dict[str, Any]] = {}

    for row in raw_entries:
        src = row.get("source", "")
        if src not in FAST_COMPLETE_SOURCES:
            continue
        nt = normalize_title(row.get("title", ""))
        tk = make_title_key(nt)
        if not nt or len(nt) < 2:
            continue
        if nt in already_done_titles or tk in already_done_tkeys:
            continue
        if firewall.is_title_excluded(nt) or tk in firewall.excluded_title_keys:
            continue

        raw_la = _clean_scraped_author(str(row.get("author", "")))
        canon_la = canonicalize_author(raw_la, aliases_cfg) if raw_la else ""
        if canon_la:
            if canon_la.lower() in firewall.known_authors:
                continue
            if FOREIGN_AUTHOR_PREFIX_RE.search(canon_la) or ("·" in canon_la and len(canon_la) >= 4):
                continue

        row_genre = infer_genre(row.get("genre", "eastern_fantasy"), nt)
        url = row.get("url", "")
        is_cfeed = bool(row.get("fromCompleteFeed") or "fulltop" in url or "/over/" in url)
        if nt not in grouped:
            grouped[nt] = {
                "title": nt,
                "genre": row_genre,
                "known_author": canon_la,
                "from_complete_feed": is_cfeed,
                "mirrors": [],
                "seen_urls": set(),
            }
        rec = grouped[nt]
        if canon_la and not rec["known_author"]:
            rec["known_author"] = canon_la
        if is_cfeed:
            rec["from_complete_feed"] = True
        if url and url not in rec["seen_urls"]:
            rec["seen_urls"].add(url)
            rec["mirrors"].append(
                {
                    "source": src,
                    "url": url,
                    "listing_author": raw_la,
                    "genre": row_genre,
                }
            )

    author_cand_counts: Counter[str] = Counter()
    if active_author_counts:
        author_cand_counts.update(active_author_counts)
    for rec in grouped.values():
        ka = rec["known_author"]
        if ka and ka.lower() not in INVALID_AUTHORS and "__anon_" not in ka:
            author_cand_counts[ka] += 1

    # Partition by primary host so all 5 hosts always stay busy in parallel
    host_multi: dict[str, dict[str, list[dict]]] = {h: defaultdict(list) for h in FAST_COMPLETE_SOURCES}
    host_general: dict[str, dict[str, list[dict]]] = {h: defaultdict(list) for h in FAST_COMPLETE_SOURCES}

    for nt, rec in grouped.items():
        rec["mirrors"].sort(key=lambda m: SOURCE_PRIORITY_V10.get(m["source"], 99))
        primary_host = rec["mirrors"][0]["source"]
        ka = rec["known_author"]
        is_multi = bool(ka and author_cand_counts[ka] >= 2)
        item = {
            "title": nt,
            "genre": rec["genre"],
            "known_author": ka,
            "is_multi_author": is_multi,
            "from_complete_feed": rec["from_complete_feed"],
            "primary_host": primary_host,
            "mirrors": rec["mirrors"],
            "_tie": zlib.crc32(nt.encode("utf-8")),
        }
        if is_multi:
            host_multi[primary_host][rec["genre"]].append(item)
        else:
            host_general[primary_host][rec["genre"]].append(item)

    def _interleave_genre_buckets(buckets: dict[str, list[dict]], reverse_tie: bool = False) -> list[dict]:
        for g in buckets:
            buckets[g].sort(
                key=lambda x: (
                    0 if x["from_complete_feed"] else 1,
                    -x["_tie"] if reverse_tie else x["_tie"],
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

    lanes: dict[str, deque[dict[str, Any]]] = {}
    lane_sizes: dict[str, int] = {}
    total_multi = 0
    for h in FAST_COMPLETE_SOURCES:
        m_list = _interleave_genre_buckets(host_multi[h])
        g_list = _interleave_genre_buckets(host_general[h], reverse_tie=(h == "wxscs"))
        total_multi += len(m_list)
        lanes[h] = deque(m_list + g_list)
        lane_sizes[h] = len(lanes[h])

    multi_auth_total = sum(1 for _a, c in author_cand_counts.items() if c >= 2)
    print(
        f"[v10-lanes] total_unseen={sum(lane_sizes.values())} "
        f"(multi_author_books={total_multi} across {multi_auth_total} multi-book authors) "
        f"by_primary_host={lane_sizes}",
        flush=True,
    )
    return lanes


# ---------------------------------------------------------------------------
# Stage 3: Single-Book Fetch + Pre-Screen + Inline 7-Gate Surgical Audit
# ---------------------------------------------------------------------------


class V10HarvestCoordinator:
    def __init__(
        self,
        target_total: int,
        min_epic_target: int,
        max_per_author: int,
        seen_titles: set[str],
        seen_tkeys: set[str],
        author_counts: Counter[str],
        global_shingles: dict[int, str],
        pass_count: int = 0,
        epic_count: int = 0,
    ) -> None:
        self.lock = threading.Lock()
        self.target_total = target_total
        self.min_epic_target = min_epic_target
        self.max_per_author = max_per_author
        self.seen_titles = seen_titles
        self.seen_tkeys = seen_tkeys
        self.author_counts = author_counts
        self.global_shingles = global_shingles
        self.pass_count = pass_count
        self.epic_count = epic_count
        self.inflight_titles: set[str] = set()
        self.reject_counts: Counter[str] = Counter()
        self.quarantine_gate_counts: Counter[str] = Counter()

    def is_done(self) -> bool:
        with self.lock:
            return self.pass_count >= self.target_total and self.epic_count >= self.min_epic_target

    def reject(self, reason: str) -> None:
        with self.lock:
            self.reject_counts[reason] += 1

    def try_claim(self, nt: str, canon_author: str, is_epic: bool) -> str | None:
        tk = make_title_key(nt)
        with self.lock:
            if nt in self.seen_titles or tk in self.seen_tkeys or nt in self.inflight_titles:
                return "dup_or_inflight_title"
            if self.author_counts[canon_author] >= self.max_per_author:
                self.reject_counts["max_per_author_cap"] += 1
                return "max_per_author_cap"
            if self.pass_count >= self.target_total and not is_epic and self.epic_count < self.min_epic_target:
                return "need_epic_only"
            self.inflight_titles.add(nt)
            return None

    def release_claim(self, nt: str) -> None:
        with self.lock:
            self.inflight_titles.discard(nt)


def fetch_and_clean_one_complete_book_v10(
    cand: dict[str, Any],
    firewall: ExclusionIndex,
    aliases_cfg: dict[str, Any],
    coord: V10HarvestCoordinator,
    deadline: float,
    min_toc: int = 85,
    max_toc: int = 1600,
    min_clean_story_chapters: int = 80,
    chapter_workers: int = 10,
) -> tuple[dict[str, Any] | None, dict[str, Any] | None]:
    if time.monotonic() > deadline or coord.is_done():
        return None, None

    nt = normalize_title(cand["title"])
    last_quar: dict[str, Any] | None = None

    for mirror in cand["mirrors"]:
        if time.monotonic() > deadline or coord.is_done():
            return None, None
        src_key = mirror["source"]
        _, ch_fn = ADAPTERS_V2[src_key]
        try:
            toc_author, site_status, toc = _fetch_toc_and_status_v10(src_key, mirror["url"])
        except Exception:
            coord.reject(f"{src_key}:toc_err")
            continue

        if site_status and SERIAL_ONGOING_STATUS_RE.search(site_status) and not COMPLETE_STATUS_RE.search(site_status):
            coord.reject("toc_status_ongoing")
            continue

        total_toc = len(toc)
        if total_toc < min_toc or total_toc > max_toc:
            coord.reject("toc_len_out_of_range")
            continue

        unique_urls = len({u for _t, u in toc})
        if unique_urls < int(0.90 * total_toc):
            coord.reject("toc_duplicate_urls")
            continue

        list_author = _clean_scraped_author(mirror.get("listing_author", ""))
        if toc_author and list_author:
            ca_t = canonicalize_author(toc_author, aliases_cfg)
            ca_l = canonicalize_author(list_author, aliases_cfg)
            if ca_t and ca_l and ca_t != ca_l:
                coord.reject("author_conflict")
                continue
        raw_author = toc_author or list_author
        if not raw_author:
            coord.reject("empty_author")
            continue
        canon_author = canonicalize_author(raw_author, aliases_cfg)
        if (
            not canon_author
            or canon_author.lower() in INVALID_AUTHORS
            or raw_author.lower() in INVALID_AUTHORS
            or "__anon_" in canon_author
            or canon_author.lower() == nt.lower()
            or FOREIGN_AUTHOR_PREFIX_RE.search(raw_author)
            or FOREIGN_AUTHOR_PREFIX_RE.search(canon_author)
            or ("·" in canon_author and len(canon_author) >= 4)
        ):
            coord.reject("invalid_or_foreign_author")
            continue
        if canon_author.lower() in firewall.known_authors:
            coord.reject("firewall_excluded_author")
            return None, None

        toc_titles = [t for t, _u in toc]
        if sum(1 for t in toc_titles if ANTHOLOGY_TITLE_RE.search(t or "")) >= 2:
            coord.reject("toc_anthology")
            continue
        if any(TRANSLATED_CLASSIC_TITLE_RE.search(t or "") for t in toc_titles):
            coord.reject("toc_translated_classic")
            continue
        if _check_toc_corruption(toc):
            coord.reject("toc_restart_corruption")
            continue

        has_site_complete = bool(site_status and COMPLETE_STATUS_RE.search(site_status))
        has_toc_ending_title = any(ENDING_TITLE_RE.search(t or "") for t in toc_titles[-10:])

        is_epic = total_toc >= 360
        claim_err = coord.try_claim(nt, canon_author, is_epic=is_epic)
        if claim_err is not None:
            return None, None

        t_b0 = time.monotonic()
        try:
            spans = _pick_three_span_indices_v2(toc)
            early_6 = spans[0] if spans else list(range(min(6, total_toc)))
            mid_6 = spans[1] if spans else list(range(max(0, total_toc // 2 - 3), min(total_toc, total_toc // 2 + 3)))
            tail_6 = list(range(max(0, total_toc - 6), total_toc))
            probe_indices = sorted(set(early_6 + mid_6 + tail_6))
            probe_set = set(probe_indices)

            chapters_map: dict[int, dict[str, Any]] = {}
            with ThreadPoolExecutor(max_workers=chapter_workers) as ch_pool:
                futs = {
                    ch_pool.submit(ch_fn, toc[idx][1], toc[idx][0]): idx
                    for idx in probe_indices
                }
                for fut in as_completed(futs):
                    idx = futs[fut]
                    ct = toc[idx][0].strip()
                    try:
                        txt = fut.result()
                    except Exception:
                        txt = ""
                    if not txt or is_hard_scrape_error(txt):
                        continue
                    chapters_map[idx] = {
                        "index": idx,
                        "title": ct,
                        "text": txt,
                        "isNotice": is_notice_chapter(ct, txt),
                        "hasPiratePlaceholder": has_pirate_placeholder(ct, txt),
                        "isShortStub": is_short_stub(txt),
                    }

            probe_chs = [chapters_map[i] for i in sorted(chapters_map)]
            if len(probe_chs) < max(13, len(probe_indices) - 4):
                coord.reject("prescreen_low_fetch")
                continue

            tail_fetched = [chapters_map[i] for i in tail_6 if i in chapters_map]
            has_tail_ending_txt = any(ENDING_TEXT_RE.search(c["text"][-900:]) for c in tail_fetched)
            if not (has_site_complete or has_toc_ending_title or has_tail_ending_txt):
                coord.reject("prescreen_no_completion_evidence")
                continue

            if firewall.count_shingle_hits(probe_chs) >= 4:
                coord.reject("prescreen_firewall_shingle_hit")
                return None, None

            pre_err, _ = evaluate_book_gate1_v2(probe_chs, toc_titles=toc_titles, is_complete=False)
            if pre_err is not None:
                coord.reject(f"prescreen_{pre_err}")
                continue

            rem_indices = [i for i in range(total_toc) if i not in probe_set]
            max_misses = max(6, int(0.10 * total_toc))
            misses = len(probe_indices) - len(probe_chs)
            pirate_hits = sum(1 for c in probe_chs if c["hasPiratePlaceholder"])
            max_pirate = max(3, int(0.03 * total_toc))
            mid_splice_abort = False

            idx_iter = iter(rem_indices)
            in_flight_cap = max(chapter_workers * 3, 24)
            pending: dict = {}

            with ThreadPoolExecutor(max_workers=chapter_workers) as ch_pool:
                for _ in range(min(in_flight_cap, len(rem_indices))):
                    nxt = next(idx_iter, None)
                    if nxt is None:
                        break
                    pending[ch_pool.submit(ch_fn, toc[nxt][1], toc[nxt][0])] = nxt

                while pending:
                    if time.monotonic() > deadline:
                        break
                    done, _ = wait(pending.keys(), timeout=5.0, return_when=FIRST_COMPLETED)
                    for fut in done:
                        idx = pending.pop(fut)
                        ct = toc[idx][0].strip()
                        try:
                            txt = fut.result()
                        except Exception:
                            txt = ""
                        if not txt or is_hard_scrape_error(txt):
                            misses += 1
                        elif _has_mid_book_splice_corruption(ct, txt, idx, total_toc):
                            mid_splice_abort = True
                            break
                        else:
                            pf = has_pirate_placeholder(ct, txt)
                            if pf:
                                pirate_hits += 1
                            chapters_map[idx] = {
                                "index": idx,
                                "title": ct,
                                "text": txt,
                                "isNotice": is_notice_chapter(ct, txt),
                                "hasPiratePlaceholder": pf,
                                "isShortStub": is_short_stub(txt),
                            }
                        if misses > max_misses or pirate_hits > max_pirate or mid_splice_abort:
                            break
                        nxt = next(idx_iter, None)
                        if nxt is not None:
                            pending[ch_pool.submit(ch_fn, toc[nxt][1], toc[nxt][0])] = nxt

                    if misses > max_misses or pirate_hits > max_pirate or mid_splice_abort:
                        for rem_f in pending:
                            rem_f.cancel()
                        break

            if mid_splice_abort or misses > max_misses or pirate_hits > max_pirate:
                coord.reject("full_fetch_aborted_quality")
                continue
            if time.monotonic() > deadline and len(chapters_map) < int(0.90 * total_toc):
                return None, None

            raw_book = {
                "title": nt,
                "author": canon_author,
                "scrapedAuthor": raw_author,
                "genre": mirror["genre"],
                "source": SOURCE_LABELS.get(src_key, src_key),
                "url": mirror["url"],
                "siteStatus": site_status,
                "totalToc": total_toc,
                "fetchSeconds": round(time.monotonic() - t_b0, 2),
                "chapters": [chapters_map[i] for i in sorted(chapters_map)],
            }

            cleaned, audit_rec = sanitize_and_audit_complete_book_v10(
                raw_book,
                firewall=firewall,
                aliases_cfg=aliases_cfg,
                min_clean_story_chapters=min_clean_story_chapters,
            )
            if cleaned is not None:
                cleaned["fetchSeconds"] = raw_book["fetchSeconds"]
                audit_rec["fetchSeconds"] = raw_book["fetchSeconds"]
                return cleaned, audit_rec

            with coord.lock:
                coord.quarantine_gate_counts[f"{audit_rec['failedGate']}:{audit_rec['reason']}"] += 1
            last_quar = audit_rec
            continue
        finally:
            coord.release_claim(nt)

    return None, last_quar


# ---------------------------------------------------------------------------
# Resume Loader & Per-Host Balanced Multi-Wave Orchestrator
# ---------------------------------------------------------------------------


def _load_resume_state(
    stream_path: Path,
    audit_stream_path: Path,
    quar_stream_path: Path,
    firewall: ExclusionIndex,
    aliases_cfg: dict[str, Any],
) -> tuple[int, int, set[str], set[str], set[str], Counter[str], Counter[str], Counter[str], dict[int, str], int, int]:
    pass_cnt = 0
    epic_cnt = 0
    seen_titles: set[str] = set()
    seen_tkeys: set[str] = set()
    quar_titles: set[str] = set()
    author_counts: Counter[str] = Counter()
    genre_counts: Counter[str] = Counter()
    source_counts: Counter[str] = Counter()
    global_shingles: dict[int, str] = {}
    total_chs = 0
    quar_cnt = 0

    if quar_stream_path.is_file():
        with quar_stream_path.open("r", encoding="utf-8") as fq:
            for ln in fq:
                s = ln.strip()
                if not s:
                    continue
                try:
                    qr = json.loads(s)
                except json.JSONDecodeError:
                    continue
                qt = normalize_title(qr.get("title", ""))
                if qt:
                    quar_titles.add(qt)
                quar_cnt += 1

    if not stream_path.is_file():
        return (
            0,
            0,
            seen_titles,
            seen_tkeys,
            quar_titles,
            author_counts,
            genre_counts,
            source_counts,
            global_shingles,
            0,
            quar_cnt,
        )

    rewritten_books: list[dict[str, Any]] = []
    rewritten_audits: list[dict[str, Any]] = []
    needs_rewrite = False

    with stream_path.open("r", encoding="utf-8") as f:
        for ln in f:
            s = ln.strip()
            if not s:
                continue
            try:
                b = json.loads(s)
            except json.JSONDecodeError:
                continue
            nt = normalize_title(b.get("title", ""))
            tk = make_title_key(nt)
            if not nt or nt in seen_titles or tk in seen_tkeys or firewall.is_title_excluded(nt):
                continue
            re_clean, re_audit = sanitize_and_audit_complete_book_v10(
                b,
                firewall=firewall,
                aliases_cfg=aliases_cfg,
            )
            if re_clean is not None:
                if re_clean["genre"] != b.get("genre"):
                    needs_rewrite = True
                b = re_clean
                rewritten_audits.append(re_audit)
            rewritten_books.append(b)

            seen_titles.add(nt)
            seen_tkeys.add(tk)
            auth = str(b.get("author", "")).strip()
            if auth:
                author_counts[auth] += 1
            genre_counts[str(b.get("genre", ""))] += 1
            source_counts[str(b.get("source", ""))] += 1
            n_c = int(b.get("storyChapterCount", len(b.get("chapters", []))))
            total_chs += n_c
            pass_cnt += 1
            if n_c >= 350:
                epic_cnt += 1
            chs = b.get("chapters", [])
            for idx_c, ch in enumerate(chs):
                if idx_c < 8 or idx_c >= len(chs) - 8 or (idx_c % 5 == 0):
                    for h in extract_shingle_hashes(ch.get("text", ""), step=4):
                        global_shingles.setdefault(h, nt)

    if needs_rewrite and rewritten_books:
        tmp_s = stream_path.with_name(stream_path.name + f".tmp.{os.getpid()}")
        with tmp_s.open("w", encoding="utf-8") as fs:
            for rb in rewritten_books:
                fs.write(json.dumps(rb, ensure_ascii=False) + "\n")
        os.replace(str(tmp_s), str(stream_path))
        if rewritten_audits:
            tmp_a = audit_stream_path.with_name(audit_stream_path.name + f".tmp.{os.getpid()}")
            with tmp_a.open("w", encoding="utf-8") as fa:
                for ra in rewritten_audits:
                    fa.write(json.dumps(ra, ensure_ascii=False) + "\n")
            os.replace(str(tmp_a), str(audit_stream_path))

    print(
        f"[v10-resume] restored {pass_cnt} PASS complete books (epic={epic_cnt}, "
        f"chapters={total_chs}, quar={quar_cnt}, genres={dict(genre_counts)}, "
        f"multi_authors={sum(1 for _a,c in author_counts.items() if c>=2)})",
        flush=True,
    )
    return (
        pass_cnt,
        epic_cnt,
        seen_titles,
        seen_tkeys,
        quar_titles,
        author_counts,
        genre_counts,
        source_counts,
        global_shingles,
        total_chs,
        quar_cnt,
    )


def run_v10_pipeline(args: argparse.Namespace) -> None:
    out_dir = Path(args.out_dir)
    cache_dir = out_dir / "cache"
    out_dir.mkdir(parents=True, exist_ok=True)
    cache_dir.mkdir(parents=True, exist_ok=True)

    _install_v10_fast_http(args.max_per_host)
    aliases_cfg = load_author_aliases()
    firewall = build_or_load_v10_blind_firewall(cache_dir)

    stream_clean_path = out_dir / "clean_complete_stream.jsonl"
    stream_audit_path = out_dir / "audit_manifest_stream.jsonl"
    stream_quar_path = out_dir / "quarantine_manifest_stream.jsonl"
    progress_path = out_dir / "live_progress.json"

    if not args.resume:
        for p in (stream_clean_path, stream_audit_path, stream_quar_path):
            if p.exists():
                p.unlink()

    (
        pass_cnt,
        epic_cnt,
        seen_titles,
        seen_tkeys,
        quar_titles,
        author_counts,
        genre_counts,
        source_counts,
        global_shingles,
        total_story_chapters,
        quar_written,
    ) = _load_resume_state(stream_clean_path, stream_audit_path, stream_quar_path, firewall, aliases_cfg)

    coord = V10HarvestCoordinator(
        target_total=args.target_books,
        min_epic_target=args.min_epic_books,
        max_per_author=args.max_per_author,
        seen_titles=seen_titles,
        seen_tkeys=seen_tkeys,
        author_counts=author_counts,
        global_shingles=global_shingles,
        pass_count=pass_cnt,
        epic_count=epic_cnt,
    )

    t0 = time.monotonic()
    deadline = t0 + args.max_minutes * 60.0
    io_lock = threading.Lock()
    attempted_titles: set[str] = set(seen_titles) | set(quar_titles)
    attempted_tkeys: set[str] = set(seen_tkeys) | {make_title_key(qt) for qt in quar_titles}
    current_horizon = args.pages_per_cat
    active_per_host: Counter[str] = Counter()

    def _write_live_progress(status_str: str) -> None:
        elapsed = max(0.1, time.monotonic() - t0)
        new_books = max(0, coord.pass_count - pass_cnt)
        b_per_min = (new_books / elapsed) * 60.0
        rem = max(0, args.target_books - coord.pass_count)
        eta_min = round(rem / b_per_min, 1) if b_per_min > 0.05 else None
        multi_a = sum(1 for _a, c in coord.author_counts.items() if c >= 2)
        multi_b = sum(c for _a, c in coord.author_counts.items() if c >= 2)
        payload = {
            "status": status_str,
            "updatedAt": datetime.now(timezone.utc).isoformat(),
            "discoveryPagesPerCat": current_horizon,
            "passCompleteBooks": coord.pass_count,
            "targetBooks": args.target_books,
            "epicBooksGe350Ch": coord.epic_count,
            "minEpicTarget": args.min_epic_books,
            "totalStoryChapters": total_story_chapters,
            "uniqueAuthors": len(coord.author_counts),
            "multiBookAuthors": multi_a,
            "multiBookAuthorBooks": multi_b,
            "quarantinedPostDownload": quar_written,
            "booksPerMinute": round(b_per_min, 2),
            "etaMinutes": eta_min,
            "elapsedSeconds": round(elapsed, 1),
            "activeBooksPerHost": dict(active_per_host),
            "genreCounts": dict(sorted(genre_counts.items())),
            "sourceCounts": dict(sorted(source_counts.items())),
            "topFastRejects": dict(coord.reject_counts.most_common(12)),
            "top7GateQuarantines": dict(coord.quarantine_gate_counts.most_common(12)),
        }
        _write_json_atomic(progress_path, payload)

    _write_live_progress("DISCOVERING")

    horizons = (
        [args.pages_per_cat]
        if args.skip_live_discovery
        else [
            args.pages_per_cat,
            max(args.pages_per_cat + 45, 100),
            max(args.pages_per_cat + 95, 150),
        ]
    )

    for wave_idx, horizon in enumerate(horizons):
        if coord.is_done() or time.monotonic() > deadline:
            break
        current_horizon = horizon
        _write_live_progress(f"DISCOVERING_WAVE_{wave_idx + 1}")
        raw_entries = build_or_load_v10_discovery_pool(
            cache_dir=cache_dir,
            pages_per_cat=horizon,
            expand_live=not args.skip_live_discovery,
            workers=max(24, args.book_workers),
        )
        lanes = build_v10_per_host_lanes(
            raw_entries=raw_entries,
            firewall=firewall,
            aliases_cfg=aliases_cfg,
            already_done_titles=attempted_titles,
            already_done_tkeys=attempted_tkeys,
            active_author_counts=coord.author_counts,
        )
        if not any(lanes.values()):
            continue

        _write_live_progress(f"RUNNING_WAVE_{wave_idx + 1}")
        f_clean = stream_clean_path.open("a", encoding="utf-8")
        f_audit = stream_audit_path.open("a", encoding="utf-8")
        f_quar = stream_quar_path.open("a", encoding="utf-8")

        max_books_per_host = max(2, args.max_books_per_host)
        total_worker_slots = max(args.book_workers, max_books_per_host * len(FAST_COMPLETE_SOURCES))
        pool = ThreadPoolExecutor(max_workers=total_worker_slots)
        pending_to_host: dict[Any, str] = {}
        host_cursor = 0
        last_progress_write = time.monotonic()

        try:
            def _fill_per_host_lanes() -> int:
                nonlocal host_cursor
                submitted = 0
                if coord.is_done() or time.monotonic() > deadline:
                    return 0
                # Round-robin across the 5 hosts until every non-empty host has `max_books_per_host` active books
                made_progress = True
                while made_progress and len(pending_to_host) < total_worker_slots:
                    made_progress = False
                    for _ in range(len(FAST_COMPLETE_SOURCES)):
                        h = FAST_COMPLETE_SOURCES[host_cursor % len(FAST_COMPLETE_SOURCES)]
                        host_cursor += 1
                        if active_per_host[h] >= max_books_per_host or not lanes[h]:
                            continue
                        while lanes[h]:
                            cand = lanes[h].popleft()
                            ct = cand["title"]
                            ctk = make_title_key(ct)
                            if ct in attempted_titles or ctk in attempted_tkeys:
                                continue
                            attempted_titles.add(ct)
                            attempted_tkeys.add(ctk)
                            fut = pool.submit(
                                fetch_and_clean_one_complete_book_v10,
                                cand,
                                firewall,
                                aliases_cfg,
                                coord,
                                deadline,
                                args.min_toc,
                                args.max_toc,
                                args.min_story_chapters,
                                args.chapter_workers,
                            )
                            pending_to_host[fut] = h
                            active_per_host[h] += 1
                            submitted += 1
                            made_progress = True
                            break
                return submitted

            _fill_per_host_lanes()

            while pending_to_host and not coord.is_done() and time.monotonic() <= deadline:
                done, _ = wait(pending_to_host.keys(), timeout=4.0, return_when=FIRST_COMPLETED)
                for fut in done:
                    h_done = pending_to_host.pop(fut)
                    active_per_host[h_done] = max(0, active_per_host[h_done] - 1)
                    try:
                        cleaned, audit_rec = fut.result()
                    except Exception:
                        cleaned, audit_rec = None, None

                    if cleaned is None:
                        if audit_rec is not None:
                            with io_lock:
                                quar_written += 1
                                f_quar.write(json.dumps(audit_rec, ensure_ascii=False) + "\n")
                                f_quar.flush()
                        continue

                    nt = cleaned["title"]
                    tk = make_title_key(nt)
                    auth = cleaned["author"]
                    n_chs = cleaned["storyChapterCount"]
                    is_ep = n_chs >= 350

                    accepted = False
                    with coord.lock:
                        if (
                            nt not in coord.seen_titles
                            and tk not in coord.seen_tkeys
                            and coord.author_counts[auth] < args.max_per_author
                        ):
                            book_sh = {
                                h
                                for idx_c, ch in enumerate(cleaned["chapters"])
                                if idx_c < 8 or idx_c >= n_chs - 8 or (idx_c % 5 == 0)
                                for h in extract_shingle_hashes(ch["text"], step=4)
                            }
                            dup_hits = Counter(
                                coord.global_shingles[h] for h in book_sh if h in coord.global_shingles
                            )
                            top = dup_hits.most_common(1)
                            if top and top[0][1] >= 4:
                                coord.reject_counts["intra_v10_24gram_clone"] += 1
                            else:
                                coord.seen_titles.add(nt)
                                coord.seen_tkeys.add(tk)
                                coord.author_counts[auth] += 1
                                coord.pass_count += 1
                                if is_ep:
                                    coord.epic_count += 1
                                for h in book_sh:
                                    coord.global_shingles.setdefault(h, nt)
                                genre_counts[cleaned["genre"]] += 1
                                source_counts[cleaned["source"]] += 1
                                total_story_chapters += n_chs
                                p_now = coord.pass_count
                                e_now = coord.epic_count
                                accepted = True

                    if accepted:
                        with io_lock:
                            f_clean.write(json.dumps(cleaned, ensure_ascii=False) + "\n")
                            f_clean.flush()
                            os.fsync(f_clean.fileno())
                            f_audit.write(json.dumps(audit_rec, ensure_ascii=False) + "\n")
                            f_audit.flush()
                        _write_live_progress(f"RUNNING_WAVE_{wave_idx + 1}")
                        last_progress_write = time.monotonic()
                        multi_a = sum(1 for _a, c in coord.author_counts.items() if c >= 2)
                        print(
                            f"  [v10-pass] {p_now}/{args.target_books} (epic={e_now}/{args.min_epic_books}, "
                            f"multi_auth={multi_a}, chs_total={total_story_chapters}) "
                            f"elapsed={time.monotonic()-t0:.1f}s fetch_s={cleaned['fetchSeconds']:.1f}s "
                            f"last={nt}({auth})[{cleaned['genre']},{cleaned['source']},"
                            f"story_chs={n_chs},med={cleaned['medianChapterChars']},"
                            f"trim={cleaned['surgicallyTrimmedTailCount']}]",
                            flush=True,
                        )

                _fill_per_host_lanes()
                if time.monotonic() - last_progress_write >= 10.0:
                    _write_live_progress(f"RUNNING_WAVE_{wave_idx + 1}")
                    last_progress_write = time.monotonic()
        finally:
            pool.shutdown(wait=False, cancel_futures=True)
            active_per_host.clear()
            f_clean.close()
            f_audit.close()
            f_quar.close()

    _write_live_progress("SEALING_FINAL_AUDIT")
    summary = run_batch_seven_gate_clean(
        input_shards=[stream_clean_path],
        out_dir=out_dir,
        min_clean_story_chapters=args.min_story_chapters,
    )
    _write_live_progress("COMPLETED" if summary["passCompleteBooks"] >= 1200 else "PARTIAL_CHECKPOINT")


def main() -> None:
    parser = argparse.ArgumentParser(description="Isolated V10 1,200+ True-Complete Novel Crawler & 7-Gate Cleaner.")
    parser.add_argument("--out-dir", default=str(DEFAULT_V10_DIR))
    parser.add_argument("--target-books", type=int, default=1260)
    parser.add_argument("--min-epic-books", type=int, default=350)
    parser.add_argument("--min-toc", type=int, default=85)
    parser.add_argument("--max-toc", type=int, default=1600)
    parser.add_argument("--min-story-chapters", type=int, default=80)
    parser.add_argument("--max-per-author", type=int, default=5)
    parser.add_argument("--pages-per-cat", type=int, default=50)
    parser.add_argument("--max-books-per-host", type=int, default=4)
    parser.add_argument("--book-workers", type=int, default=20)
    parser.add_argument("--chapter-workers", type=int, default=10)
    parser.add_argument("--max-per-host", type=int, default=12)
    parser.add_argument("--max-minutes", type=float, default=420.0)
    parser.add_argument("--skip-live-discovery", action="store_true")
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    run_v10_pipeline(args)


if __name__ == "__main__":
    main()
