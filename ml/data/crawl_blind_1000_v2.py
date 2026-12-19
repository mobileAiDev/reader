#!/usr/bin/env python3
"""CPU/Network-only sharded live crawler, Gate-1 validator & merger for Blind-1000 v2.

Fixes wxscs.com multi-page pagination (previously truncated at Page 1 because
`.page a` only holds numbered page links while `"下一页"` sits outside `.page`),
strips luoxiadushu.com inline `*小说` SEO ads, enforces strict crawl-time Gate-1
quality filters (completeness, anti-soup, anti-anthology, anti-script, Tier-1
watermarks), enforces zero-leakage exclusion against ml/data_cache_v3/,
corpus_complete_150.jsonl, frozen/base sets, and verified clean Blind-1000 books,
and supports four subcommands via `--mode`:
  - prep: build shared exclusion index, clean existing Blind-1000 subset, and
    expanded >=4,000-candidate multi-site discovery pool under cache/
  - spans: crawl 18-chapter (6 early + 6 mid + 6 tail) clean span books
  - complete: crawl 100%-complete TOC books (medium + epic) with 18-ch fast-fail
  - merge: deduplicate & merge clean existing + span shards + complete shards

STRICTLY CPU/NETWORK ONLY (zero GPU/MPS/MLX imports or device usage).
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, as_completed, wait
import fcntl
import glob
import html as html_lib
import json
import math
import os
from pathlib import Path
import pickle
import random
import re
import statistics
import sys
import threading
import time
import urllib.parse
import zlib

from bs4 import BeautifulSoup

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
from ml.data.clean_dataset_surgical import (  # noqa: E402
    B256_APPEAL_INLINE_RE as SURGICAL_B256_INLINE_RE,
    B256_APPEAL_LINE_RE as SURGICAL_B256_LINE_RE,
    R06_FAST_TRIGGER_RE,
    STRAY_PUNCT_LINES,
    TIER1_REGEX_RULES,
)
from ml.data.crawl_blind_1000 import (  # noqa: E402
    ANTI_PIRACY_RE,
    B256_APPEAL_INLINE_RE,
    B256_APPEAL_LINE_RE,
    DEFAULT_DISCOVERY_CACHE as V1_DISCOVERY_CACHE,
    DEFAULT_EXCLUSION_CACHE as V1_EXCLUSION_CACHE,
    EXCLUSION_CORPUS_PATHS,
    EXTRA_CHROME_LINE_RE,
    EXTRA_NOTICE_START_RE,
    INVALID_AUTHORS,
    R16_XINSHU_APPEAL_RE,
    SOURCE_LABELS,
    TARGET_GENRES,
    TOC_RESTART_CH1_RE,
    TOC_VOLUME_RE,
    ExclusionIndex,
    _LOCK_INIT,
    _SOURCE_SEMS,
    _check_toc_corruption,
    _clean_scraped_author,
    _get_sem_and_ratelock,
    _has_intra_book_duplicate_chapters,
    _http_fetch,
    _parse_listing_page,
    _toc_2kk,
    _toc_kk169,
    _toc_luoxiadushu,
    _toc_sangshixs,
    _toc_wxscs,
    _toc_xbotaodz,
    compact_text,
    extract_chapter_num,
    extract_shingle_hashes,
    has_antipiracy_or_corruption,
    has_tier1_watermark,
    infer_genre,
    is_clean_chapter,
    make_title_key,
    shard_for_title,
)
from ml.data.crawl_complete_books import (  # noqa: E402
    BucketCoordinator,
    _apply_tier1_rules_pass,
    _count_intra_book_duplicate_chapters,
    _has_mid_book_splice_corruption,
    _write_json_atomic,
    _write_jsonl_atomic,
    has_any_tier1_hit,
    has_pirate_placeholder,
    is_hard_scrape_error,
    is_notice_chapter,
    is_short_stub,
)
from ml.data.crawl_extra_books import (  # noqa: E402
    AUTHOR_ALIASES_PATH,
    CHROME_LINE_RE,
    INLINE_CHROME_RE,
    NOTICE_TITLE_RE,
    canonicalize_author,
    load_author_aliases,
    normalize_title,
)
from ml.data.entity_desensitizer import extract_entities  # noqa: E402

# ---------------------------------------------------------------------------
# Paths & Source Configuration
# ---------------------------------------------------------------------------

DEFAULT_V2_DIR = REPO_ROOT / "ml/data_cache/blind_1000_v2"
DEFAULT_CACHE_DIR = DEFAULT_V2_DIR / "cache"
DEFAULT_V3_DIR = REPO_ROOT / "ml/data_cache_v3"
DEFAULT_CLEAN_DIR = REPO_ROOT / "ml/data_cache_clean"
DEFAULT_COMPLETE_150 = REPO_ROOT / "ml/data_cache/corpus_complete_150.jsonl"
DEFAULT_BLIND_1000_DEDUP = REPO_ROOT / "ml/data_cache/corpus_blind_1000_spans_dedup.json"

SOURCE_PRIORITY_SPANS: dict[str, int] = {
    "sangshixs": 0,
    "wxscs": 1,
    "xbotaodz": 2,
    "luoxiadushu": 3,
    "kk169": 4,
    "2kk": 5,
}
SOURCE_PRIORITY_COMPLETE: dict[str, int] = {
    "sangshixs": 0,
    "xbotaodz": 1,
    "luoxiadushu": 2,
    "wxscs": 3,
    "kk169": 4,
}
FAST_COMPLETE_SOURCES: frozenset[str] = frozenset(SOURCE_PRIORITY_COMPLETE.keys())

# ---------------------------------------------------------------------------
# Gate-1 Quality & Cleaning Regexes
# ---------------------------------------------------------------------------

TERM_PUNCT_RE = re.compile(r"[。！？…”』」!?…]$")
SOUP_MARKER_RE = re.compile(
    r"(?:此为防盗章|转码失败|免费阅读\.|防盗版|占坑待更|稍后替换为|本书由.{0,12}首发|"
    r"166阅读网|情人阁)"
)
ANTHOLOGY_TITLE_RE = re.compile(
    r"短篇\d+|第[零〇一二三四五六七八九十百千万\d]+周|读后感|书评|影评|"
    r"(?:^|[\s:：\-—【\[])(?:跋|后记)(?:$|[\s:：\-—】\]])"
)
SCRIPT_COLON_RE = re.compile(r"^[^：\n]{1,12}：")
CH_NUM_OR_SECTION_RE = re.compile(
    r"第\s*[零〇一二两三四五六七八九十百千万\d]+\s*[章节回话]|^\s*\d+[.、\s]|分节阅读"
)
CJK_CUT_END_RE = re.compile(r"[\u4e00-\u9fff·]$")

LUOXIA_SEO_LINE_RE = re.compile(r"^[\u4e00-\u9fffA-Za-z0-9·_\-]{1,18}小说$")
LUOXIA_SEO_INLINE_RE = re.compile(
    r"([。！？…][”’』」]?)\s*(?![的了着过地得是在这那一部本篇个])[\u4e00-\u9fffA-Za-z0-9·]{2,14}小说$"
)
EXTRA_WATERMARK_INLINE_RE = re.compile(
    r"(?:166阅读网|情人阁|本书由.{0,15}首发[，,]?\s*请勿转载[！!]?|\bb3939221\b)"
)
STRAY_TAIL_PUNCT_RE = re.compile(r"([。！？…”』」!?…])\s*[！~．]+$")
STRAY_ONLY_PUNCT_LINE_RE = re.compile(r"^[！~．\.。,\s]+$")
WXSCS_TOTALPAGE_RE = re.compile(r"var\s+totalpage\s*=\s*(\d+)\s*;")
_NON_CJK_RE = re.compile(r"[^\u4e00-\u9fff]+")


def _configure_host_semaphores(max_per_host: int = 4) -> None:
    cap = max(1, int(max_per_host))
    sources = ("wxscs", "sangshixs", "kk169", "xbotaodz", "luoxiadushu", "2kk")
    for src in sources:
        _get_sem_and_ratelock(src)
    with _LOCK_INIT:
        for src in sources:
            _SOURCE_SEMS[src] = threading.Semaphore(cap)


# ---------------------------------------------------------------------------
# Text Cleaning (Tier-1 + Surgical r01-r16 + Luoxiadushu SEO Ad Stripping)
# ---------------------------------------------------------------------------


def _is_luoxia_seo_line(line: str) -> bool:
    s = line.strip()
    if not s or len(s) > 20 or not s.endswith("小说"):
        return False
    if LUOXIA_SEO_LINE_RE.match(s):
        return True
    return not bool(re.search(r"[。！？…”“：:]|^第\S+章", s))


def clean_text_lines_v2(raw_text: str, ch_title: str = "") -> str:
    """Apply Tier-1, surgical r01-r16, and SEO ad/watermark stripping line-by-line."""
    if not raw_text:
        return ""
    raw = html_lib.unescape(raw_text).replace("\xa0", " ").replace("\u3000", " ")
    norm_ch_title = re.sub(r"\s+", "", ch_title or "")
    lines_out: list[str] = []

    for raw_line in raw.splitlines():
        line = clean_paragraph_line(raw_line)
        if not line:
            continue
        if _is_luoxia_seo_line(line):
            continue
        if EXTRA_CHROME_LINE_RE.search(line) or B256_APPEAL_LINE_RE.search(line):
            continue
        line = R16_XINSHU_APPEAL_RE.sub("", line)
        line = B256_APPEAL_INLINE_RE.sub("", line)
        line = EXTRA_WATERMARK_INLINE_RE.sub("", line)
        line = LUOXIA_SEO_INLINE_RE.sub(r"\1", line)
        line = STRAY_TAIL_PUNCT_RE.sub(r"\1", line)
        line = re.sub(r"\s+", " ", line).strip()
        if not line or _is_luoxia_seo_line(line) or STRAY_ONLY_PUNCT_LINE_RE.match(line):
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
        if has_any_tier1_hit(line):
            line = _apply_tier1_rules_pass(line)
            if line and has_any_tier1_hit(line):
                line = _apply_tier1_rules_pass(line)
        if not line or line in STRAY_PUNCT_LINES or STRAY_ONLY_PUNCT_LINE_RE.match(line) or _is_luoxia_seo_line(line):
            continue
        if not lines_out and norm_ch_title:
            compact_line = re.sub(r"\s+", "", line)
            compact_novol = re.sub(r"^(?:第[^\s:：]+卷[:：]?默认|正文)", "", compact_line)
            if compact_line == norm_ch_title or compact_novol == norm_ch_title:
                continue
            if compact_novol.startswith(norm_ch_title) and len(compact_novol) > len(norm_ch_title) + 20:
                raw_pat = r"^(?:第\s*[^\s:：]+\s*卷\s*[:：]?\s*默认\s*|正文\s*)?" + r"\s*".join(
                    re.escape(c) for c in norm_ch_title
                )
                stripped = re.sub(raw_pat, "", line, count=1).strip()
                if stripped:
                    line = stripped
        lines_out.append(line)

    return "\n".join(lines_out).strip()


def clean_chapter_element_v2(raw_el, ch_title: str) -> str:
    if raw_el is None:
        return ""
    for bad in raw_el.select("script, style, ins, .ad, .ads"):
        bad.decompose()
    return clean_text_lines_v2(raw_el.get_text("\n"), ch_title)


# ---------------------------------------------------------------------------
# Fixed Site Chapter Adapters (Fixes wxscs.com Pagination)
# ---------------------------------------------------------------------------


def _chapter_wxscs_v2(ch_url: str, ch_title: str, max_pages: int = 12) -> str:
    """Fetch all pages of a wxscs.com chapter (fixing `.page a` vs `"下一页"` mismatch)."""
    pages: list[str] = []
    cur_url = ch_url
    base_stem = ch_url.rsplit(".", 1)[0]
    visited: set[str] = set()
    expected_total = 1

    for page_idx in range(1, max_pages + 1):
        if cur_url in visited:
            break
        visited.add(cur_url)
        final_u, html = _http_fetch("wxscs", cur_url)
        if page_idx == 1:
            m_tot = WXSCS_TOTALPAGE_RE.search(html)
            if m_tot:
                expected_total = max(1, min(max_pages, int(m_tot.group(1))))
        soup = BeautifulSoup(html, "lxml")
        txt = clean_chapter_element_v2(soup.select_one("#cont-body"), ch_title)
        if txt:
            pages.append(txt)

        next_a = None
        for a in soup.find_all("a"):
            if "下一页" in a.get_text():
                href = urllib.parse.urljoin(final_u, a.get("href", ""))
                if href != cur_url and base_stem in href and "_" in href:
                    next_a = href
                    break
        if not next_a and page_idx < expected_total:
            cand_next = f"{base_stem}_{page_idx + 1}.html"
            if cand_next not in visited:
                next_a = cand_next
        if not next_a:
            break
        cur_url = next_a

    # Fail-closed if multi-page chapter returned fewer pages than declared totalpage
    if expected_total > 1 and len(pages) < expected_total:
        return ""
    return "\n".join(pages).strip()


def _chapter_sangshixs_v2(ch_url: str, ch_title: str) -> str:
    _, html = _http_fetch("sangshixs", ch_url)
    soup = BeautifulSoup(html, "lxml")
    return clean_chapter_element_v2(soup.select_one("#content"), ch_title)


def _chapter_kk169_v2(ch_url: str, ch_title: str) -> str:
    _, html = _http_fetch("kk169", ch_url)
    soup = BeautifulSoup(html, "lxml")
    return clean_chapter_element_v2(soup.select_one("div.acontent"), ch_title)


def _chapter_xbotaodz_v2(ch_url: str, ch_title: str) -> str:
    _, html = _http_fetch("xbotaodz", ch_url)
    soup = BeautifulSoup(html, "lxml")
    return clean_chapter_element_v2(soup.select_one("#chaptercontent"), ch_title)


def _chapter_luoxiadushu_v2(ch_url: str, ch_title: str) -> str:
    _, html = _http_fetch("luoxiadushu", ch_url)
    soup = BeautifulSoup(html, "lxml")
    return clean_chapter_element_v2(soup.select_one("#nr1"), ch_title)


def _chapter_2kk_v2(ch_url: str, ch_title: str) -> str:
    pages: list[str] = []
    cur_url = ch_url
    base_stem = ch_url.rsplit(".", 1)[0]
    visited: set[str] = set()
    for _ in range(6):
        if cur_url in visited:
            break
        visited.add(cur_url)
        final_u, html = _http_fetch("2kk", cur_url)
        soup = BeautifulSoup(html, "lxml")
        txt = clean_chapter_element_v2(soup.select_one("#chaptercontent"), ch_title)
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


ADAPTERS_V2 = {
    "wxscs": (_toc_wxscs, _chapter_wxscs_v2),
    "sangshixs": (_toc_sangshixs, _chapter_sangshixs_v2),
    "kk169": (_toc_kk169, _chapter_kk169_v2),
    "xbotaodz": (_toc_xbotaodz, _chapter_xbotaodz_v2),
    "luoxiadushu": (_toc_luoxiadushu, _chapter_luoxiadushu_v2),
    "2kk": (_toc_2kk, _chapter_2kk_v2),
}

# ---------------------------------------------------------------------------
# Gate-1 Quality Validators (Completeness, Anti-Soup, Anti-Anthology/Script)
# ---------------------------------------------------------------------------


def _cjk_top_bigrams(text: str, top_k: int = 120) -> set[str]:
    s = _NON_CJK_RE.sub("", text)
    if len(s) < 2:
        return set()
    counts = Counter(s[i : i + 2] for i in range(len(s) - 1))
    return {bg for bg, _cnt in counts.most_common(top_k)}


def _has_mid_cut_entity_jump(raw_lines: list[str], pers: set[str]) -> bool:
    """O(L * P) check for mid-sentence bare-CJK cut followed by disjoint entity jump."""
    if len(raw_lines) < 3 or len(pers) < 2:
        return False
    line_pers = [{p for p in pers if p in ln} for ln in raw_lines]
    n = len(raw_lines)
    pref_sets: list[set[str]] = [set()] * n
    suff_sets: list[set[str]] = [set()] * n
    acc: set[str] = set()
    for i in range(n):
        acc = acc | line_pers[i]
        pref_sets[i] = acc
    acc = set()
    for i in range(n - 1, -1, -1):
        acc = acc | line_pers[i]
        suff_sets[i] = acc

    start_i = 1 if len(raw_lines[0]) < 40 else 0
    for i in range(start_i, n - 1):
        ln = raw_lines[i]
        nxt = raw_lines[i + 1]
        if len(ln) >= 25 and CJK_CUT_END_RE.search(ln) and (len(ln) > 45 or len(nxt) > 45):
            pre_p = pref_sets[i]
            post_p = suff_sets[i + 1]
            if pre_p and post_p and not (pre_p & post_p):
                return True
    return False


def evaluate_book_gate1_v2(
    chapters: list[dict],
    toc_titles: list[str] | None = None,
    is_complete: bool = False,
) -> tuple[str | None, dict]:
    """Run Gate-1 completeness, anti-soup, anti-anthology, and anti-script checks.

    Returns (reject_reason_or_None, metrics_dict).
    """
    if not chapters:
        return "empty_chapters", {}

    if is_complete and len(chapters) > 24:
        story = [
            c
            for c in chapters
            if not c.get("isNotice") and not c.get("hasPiratePlaceholder") and not c.get("isShortStub")
        ]
        if len(story) < 18:
            story = chapters
        early = story[:6]
        mid_idx = len(story) // 2
        m_start = max(6, mid_idx - 3)
        mid = story[m_start : m_start + 6]
        tail = story[-6:]
        sampled = early + mid + tail
    else:
        sampled = chapters
        early = chapters[:6]
        mid = chapters[6:12]
        tail = chapters[12:] if len(chapters) > 12 else []

    ml = sampled[6:] if len(sampled) > 6 else sampled
    med_chars = statistics.median(len(c["text"]) for c in sampled)
    missing_term = sum(
        1 for c in sampled if not TERM_PUNCT_RE.search(c["text"].rstrip())
    ) / max(1, len(sampled))

    # 1. Full-chapter completeness gate (blocks Page-1 truncation)
    if med_chars < 1750 and missing_term > 0.30:
        return "incomplete_lt1750_nt30", {
            "medianChapterChars": int(med_chars),
            "terminalPunctRate": round(1.0 - missing_term, 4),
        }

    # 2. Known anti-piracy / soup markers + Tier-1 watermarks
    for c in sampled:
        hay = f"{c.get('title', '')}\n{c.get('text', '')}"
        if SOUP_MARKER_RE.search(hay) or ANTI_PIRACY_RE.search(hay):
            return "soup_marker", {}
        if has_any_tier1_hit(c.get("text", "")):
            return "tier1_watermark", {}

    # 3. Anti-anthology & anti-script checks
    titles_to_check = toc_titles if toc_titles else [c.get("title", "") for c in chapters]
    anth_cnt = sum(1 for t in titles_to_check if ANTHOLOGY_TITLE_RE.search(t or ""))
    if anth_cnt >= 3 or (not toc_titles and anth_cnt >= 2):
        return f"anthology_toc_{anth_cnt}", {}

    all_lines = [
        ln.strip()
        for c in sampled
        for ln in c.get("text", "").splitlines()
        if ln.strip()
    ]
    if all_lines:
        scr_cnt = sum(
            1
            for ln in all_lines
            if SCRIPT_COLON_RE.match(ln) and not TERM_PUNCT_RE.search(ln)
        )
        if (scr_cnt / len(all_lines)) > 0.40:
            return "script_colon_gt40", {}

    # 4. Early-to-mid/tail length collapse (catches VIP preview + short soup padding)
    em = statistics.median(len(c["text"]) for c in early)
    mm = statistics.median(len(c["text"]) for c in mid) if mid else em
    lm = statistics.median(len(c["text"]) for c in tail) if tail else mm
    min_ml = min(mm, lm)
    if em >= 1750 and min_ml < 1350 and (min_ml / max(1.0, em)) < 0.65:
        return "soup_length_collapse", {}

    # 5. Entity continuity + intra-chapter person isolation + mid-cut jump
    e_pers = extract_entities([c["text"] for c in early]).persons
    e_freq = {p: sum(c["text"].count(p) for c in early) for p in e_pers}
    top_e = sorted(e_freq, key=lambda p: -e_freq[p])[:10]
    tail_hits = sum(
        1 for c in ml if any(p in c["text"][len(c["text"]) // 3 :] for p in top_e)
    )

    hi_iso = 0
    dp_list: list[int] = []
    cut_jump_chs = 0
    for c in ml:
        txt = c.get("text", "")
        pers = set(extract_entities([txt]).persons)
        raw_lns = [ln.strip() for ln in txt.splitlines() if ln.strip()]
        lns = [ln for ln in raw_lns if len(ln) >= 15]
        single = sum(1 for p in pers if sum(1 for ln in lns if p in ln) == 1)
        para_sets = [set(p for p in pers if p in ln) for ln in lns]
        nonempty = [s for s in para_sets if s]
        dp = 0
        for i, s in enumerate(nonempty):
            if not any(s & o for j, o in enumerate(nonempty) if i != j):
                dp += 1
        dp_list.append(dp)
        if (single >= 3 and (single / max(1, len(pers))) >= 0.70) or dp >= 3:
            hi_iso += 1
        if _has_mid_cut_entity_jump(raw_lns, pers):
            cut_jump_chs += 1

    avg_dp = sum(dp_list) / max(1, len(dp_list))
    if (
        hi_iso >= 4
        or (hi_iso >= 3 and tail_hits <= 8)
        or (tail_hits <= 1 and hi_iso >= 2)
        or avg_dp >= 1.45
        or (cut_jump_chs >= 2 and tail_hits <= 2)
    ):
        return "entity_soup_divergence", {}

    # 6. Non-novel essay collection or zero lexical/entity continuity
    num_ch_frac = sum(
        1 for c in sampled if CH_NUM_OR_SECTION_RE.search(c.get("title", ""))
    ) / max(1, len(sampled))
    eb = _cjk_top_bigrams("\n".join(c["text"] for c in early))
    lb = _cjk_top_bigrams("\n".join(c["text"] for c in (tail or mid or early)))
    bi_ov = len(eb & lb) / max(1, min(len(eb), len(lb)))
    if (num_ch_frac < 0.15 and tail_hits == 0) or (tail_hits == 0 and bi_ov < 0.14):
        return "zero_continuity_or_essay", {}

    return None, {
        "medianChapterChars": int(med_chars),
        "terminalPunctRate": round(1.0 - missing_term, 4),
    }


def _is_contiguous_span_v2(toc: list[tuple[str, str]], indices: list[int]) -> bool:
    """Require 6 contiguous chapters with no multi-chapter TOC gap."""
    if len(indices) != 6:
        return False
    if (indices[-1] - indices[0]) > 7:
        return False
    for a, b in zip(indices, indices[1:]):
        if (b - a) > 2:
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
        if b < a or (b - a) > 2:
            return False
    return True


def _pick_three_span_indices_v2(
    toc: list[tuple[str, str]],
) -> tuple[list[int], list[int], list[int]] | None:
    """Pick 3 contiguous 6-chapter spans (18 total): head (~4..9), mid (~45%), tail (~88%)."""
    if len(toc) < 40:
        return None
    story_indices = [
        i for i in range(2, len(toc)) if not NOTICE_TITLE_RE.search(toc[i][0])
    ]
    if len(story_indices) < 34:
        return None

    def _find_contiguous_window(start_pos: int, search_radius: int = 8) -> list[int] | None:
        max_pos = len(story_indices) - 6
        cands = [start_pos]
        for d in range(1, search_radius + 1):
            cands.append(start_pos + d)
            cands.append(start_pos - d)
        for p in cands:
            if 0 <= p <= max_pos:
                win = story_indices[p : p + 6]
                if _is_contiguous_span_v2(toc, win):
                    return win
        return None

    head_pos = 0
    for pos, toc_idx in enumerate(story_indices):
        if toc_idx >= 4:
            head_pos = pos
            break
    if head_pos + 18 > len(story_indices):
        head_pos = 0
    head_6 = _find_contiguous_window(head_pos, search_radius=6)
    if head_6 is None:
        return None

    mid_target = max(head_pos + 8, min(len(story_indices) - 14, int(len(story_indices) * 0.45) - 3))
    mid_6 = _find_contiguous_window(mid_target, search_radius=8)
    if mid_6 is None or mid_6[0] <= head_6[-1]:
        return None

    late_target = max(mid_target + 8, min(len(story_indices) - 6, int(len(story_indices) * 0.88) - 3))
    late_6 = _find_contiguous_window(late_target, search_radius=8)
    if late_6 is None or late_6[0] <= mid_6[-1]:
        return None

    return head_6, mid_6, late_6


# ---------------------------------------------------------------------------
# Shared Zero-Leakage Exclusion Index & Clean Existing Blind-1000 Extraction
# ---------------------------------------------------------------------------


def _ingest_jsonl_titles_and_shingles(
    path: Path,
    add_title,
    add_author,
    add_text,
) -> int:
    count = 0
    if not path.is_file():
        return 0
    with path.open("r", encoding="utf-8") as f:
        for line in f:
            s = line.strip()
            if not s:
                continue
            count += 1
            rec = json.loads(s)
            add_title(rec.get("book_title") or rec.get("title") or "")
            for ak in ("true_author", "author", "scrapedAuthor"):
                if rec.get(ak):
                    add_author(str(rec[ak]))
            for k in ("anchor_texts", "paragraphs"):
                items = rec.get(k, [])
                if items:
                    add_text("\n".join(str(x) for x in items))
            for k in ("prev_tail", "next_head"):
                val = rec.get(k, "")
                if val:
                    add_text(str(val))
            for ch in rec.get("chapters", []):
                add_text(str(ch.get("text", "")))
    return count


def _ingest_json_titles_and_shingles(
    path: Path,
    add_title,
    add_author,
    add_text,
) -> int:
    if not path.is_file():
        return 0
    data = json.loads(path.read_text(encoding="utf-8"))
    count = 0
    if isinstance(data, dict):
        if "books" in data:
            for b in data["books"]:
                count += 1
                add_title(b.get("title") or b.get("bookName") or "")
                add_author(b.get("author", ""))
                for k in ("chapters", "rawFront", "anchors", "tail", "altChapters"):
                    for ch in b.get(k, []):
                        add_text(str(ch.get("text", "")))
        if "chapters" in data:
            count += 1
            add_title(data.get("title", ""))
            add_author(data.get("author", ""))
            for ch in data["chapters"]:
                add_text(str(ch.get("text", "")))
        for k in ("controls", "livePirateBooks"):
            for b in data.get(k, []):
                count += 1
                add_title(b.get("bookName") or b.get("title") or "")
                add_author(b.get("author", ""))
                for ch in b.get("chapters", []):
                    add_text(str(ch.get("text", "")))
    return count


def extract_clean_existing_blind_1000(
    blind_path: Path = DEFAULT_BLIND_1000_DEDUP,
    aliases_cfg: dict | None = None,
) -> tuple[list[dict], Counter[str]]:
    """Filter corpus_blind_1000_spans_dedup.json through strict Gate-1 rules.

    Drops all 720 Page-1 truncated wxscs.com books plus soup/anthology/script
    books, cleans any residual SEO ads/Tier-1 rules, and retains ~214 verified clean books.
    """
    cfg = load_author_aliases() if aliases_cfg is None else aliases_cfg
    if not blind_path.is_file():
        raise FileNotFoundError(f"Missing Blind-1000 file: {blind_path}")
    data = json.loads(blind_path.read_text(encoding="utf-8"))
    raw_books = data.get("books", [])

    kept: list[dict] = []
    rejected: Counter[str] = Counter()

    for b in raw_books:
        src = str(b.get("source", "")).strip()
        if src == "wxscs.com":
            rejected["wxscs_page1_truncated"] += 1
            continue
        nt = normalize_title(b.get("title") or b.get("bookName") or "")
        if not nt:
            rejected["empty_title"] += 1
            continue
        raw_auth = str(b.get("scrapedAuthor") or b.get("author") or "").strip()
        canon_auth = canonicalize_author(str(b.get("author") or raw_auth), cfg)
        if (
            not raw_auth
            or not canon_auth
            or canon_auth.lower() in INVALID_AUTHORS
            or "__anon_" in canon_auth
            or canon_auth.lower() == nt.lower()
        ):
            rejected["invalid_author"] += 1
            continue

        cleaned_chs: list[dict] = []
        for ch in sorted(b.get("chapters", []), key=lambda c: int(c.get("index", 0))):
            ct = str(ch.get("title", "")).strip()
            idx = int(ch.get("index", 0))
            txt = clean_text_lines_v2(str(ch.get("text", "")), ct)
            if (
                not txt
                or has_antipiracy_or_corruption(ct, txt, idx)
                or has_any_tier1_hit(txt)
                or not is_clean_chapter(ct, txt)
            ):
                continue
            cleaned_chs.append({"index": idx, "title": ct, "text": txt})

        if len(cleaned_chs) < 14 or _has_intra_book_duplicate_chapters(cleaned_chs):
            rejected["clean_chs_or_dup"] += 1
            continue

        rej_reason, metrics = evaluate_book_gate1_v2(cleaned_chs, is_complete=False)
        if rej_reason is not None:
            rejected[rej_reason] += 1
            continue

        kept.append(
            {
                "title": nt,
                "author": canon_auth,
                "scrapedAuthor": raw_auth,
                "genre": str(b.get("genre", "")).strip() or "eastern_fantasy",
                "source": src,
                "totalToc": int(b.get("totalToc", 0)),
                "isFullChapterVerified": True,
                "medianChapterChars": metrics.get("medianChapterChars", 0),
                "terminalPunctRate": metrics.get("terminalPunctRate", 1.0),
                "chapters": cleaned_chs,
            }
        )

    return kept, rejected


def build_v2_exclusion_index(
    aliases_cfg: dict,
    clean_existing_books: list[dict] | None = None,
    include_clean_existing: bool = True,
    include_complete_150: bool = True,
) -> ExclusionIndex:
    """Build strict zero-leakage exclusion index across v3, complete_150, frozen & clean Blind-1000."""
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
        if ca and ca.lower() not in INVALID_AUTHORS and "__anon_" not in ca:
            known_authors.add(ca.lower())

    def _add_text(text: str) -> None:
        if not text or len(text) < 24 or text in seen_texts:
            return
        seen_texts.add(text)
        excluded_shingles.update(extract_shingle_hashes(text, step=8))

    # 1. Bootstrap frozen sets & base corpora from v1 exclusion cache if present
    if V1_EXCLUSION_CACHE.is_file():
        payload = pickle.loads(V1_EXCLUSION_CACHE.read_bytes())
        excluded_titles.update(payload.get("excluded_titles", ()))
        excluded_title_keys.update(payload.get("excluded_title_keys", ()))
        known_authors.update(payload.get("known_authors", ()))
        excluded_shingles.update(payload.get("excluded_shingles", ()))

    # 2. Any existing EXCLUSION_CORPUS_PATHS on disk
    for p in EXCLUSION_CORPUS_PATHS:
        if not p.is_file():
            continue
        if p.suffix == ".jsonl":
            _ingest_jsonl_titles_and_shingles(p, _add_title, _add_author, _add_text)
        else:
            _ingest_json_titles_and_shingles(p, _add_title, _add_author, _add_text)

    # 3. Quarantined whole books from author_aliases.json
    for qb in aliases_cfg.get("quarantined_whole_books", []):
        _add_title(qb.get("title", ""))

    # 4. ALL ml/data_cache_v3/ books (and ml/data_cache_clean/ if v1 cache absent)
    v3_files = ("train.jsonl", "val.jsonl", "val_full_chapter.jsonl", "audit_manifest.jsonl")
    if DEFAULT_V3_DIR.is_dir():
        for fname in v3_files:
            _ingest_jsonl_titles_and_shingles(DEFAULT_V3_DIR / fname, _add_title, _add_author, _add_text)
    if DEFAULT_CLEAN_DIR.is_dir():
        clean_files = ("audit_manifest.jsonl", "val_full_chapter.jsonl") if V1_EXCLUSION_CACHE.is_file() else v3_files
        for fname in clean_files:
            _ingest_jsonl_titles_and_shingles(DEFAULT_CLEAN_DIR / fname, _add_title, _add_author, _add_text)

    # 5. Existing corpus_complete_150.jsonl (all 150 books)
    if include_complete_150 and DEFAULT_COMPLETE_150.is_file():
        _ingest_jsonl_titles_and_shingles(DEFAULT_COMPLETE_150, _add_title, _add_author, _add_text)

    # 6. Verified clean existing Blind-1000 books
    if include_clean_existing and clean_existing_books:
        for b in clean_existing_books:
            _add_title(b.get("title", ""))
            _add_author(b.get("author", ""))
            for ch in b.get("chapters", []):
                _add_text(str(ch.get("text", "")))

    print(
        f"[exclusion-v2] built in {time.monotonic()-t0:.2f}s "
        f"titles={len(excluded_titles)} authors={len(known_authors)} "
        f"shingles={len(excluded_shingles)}",
        flush=True,
    )
    return ExclusionIndex(
        excluded_titles=excluded_titles,
        excluded_title_keys=excluded_title_keys,
        known_authors=known_authors,
        excluded_shingles=excluded_shingles,
    )


def load_v2_exclusion_index(cache_dir: Path = DEFAULT_CACHE_DIR) -> ExclusionIndex:
    excl_path = cache_dir / "exclusion_index.pkl"
    if not excl_path.is_file():
        raise FileNotFoundError(
            f"Missing v2 exclusion cache at {excl_path}; run `--mode prep` first."
        )
    lock_path = Path(str(excl_path) + ".lock")
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    with lock_path.open("a+", encoding="utf-8") as lf:
        fcntl.flock(lf.fileno(), fcntl.LOCK_SH)
        payload = pickle.loads(excl_path.read_bytes())
    idx = ExclusionIndex(
        excluded_titles=payload["excluded_titles"],
        excluded_title_keys=payload["excluded_title_keys"],
        known_authors=payload["known_authors"],
        excluded_shingles=payload["excluded_shingles"],
    )
    print(
        f"[exclusion-v2] loaded LOCK_SH from {excl_path} "
        f"titles={len(idx.excluded_titles)} authors={len(idx.known_authors)} "
        f"shingles={len(idx.excluded_shingles)}",
        flush=True,
    )
    return idx


# ---------------------------------------------------------------------------
# Expanded Multi-Site Discovery (>= 4,000 Unseen Candidates)
# ---------------------------------------------------------------------------


def _build_listing_tasks_v2(pages_per_cat: int) -> list[tuple[str, str, str]]:
    tasks: list[tuple[str, str, str]] = []

    # 1. wxscs.com (deepest clean catalog: up to 65 pages/cat, 10 books/page)
    wxscs_cats = [
        ("xuanhuan", "eastern_fantasy", min(pages_per_cat, 65)),
        ("xianxia", "xianxia", min(pages_per_cat, 65)),
        ("dushi", "urban", min(pages_per_cat, 65)),
        ("lishi", "historical", min(pages_per_cat, 45)),
        ("kehuan", "scifi", min(pages_per_cat, 55)),
        ("kongbu", "mystery_horror", min(pages_per_cat, 30)),
        ("yanqing", "modern_romance", min(pages_per_cat, 55)),
        ("chunai", "modern_romance", min(pages_per_cat, 45)),
        ("erciyuan", "western_fantasy", min(pages_per_cat, 22)),
    ]
    for slug, genre, max_p in wxscs_cats:
        for p in range(1, max_p + 1):
            u = (
                f"https://www.wxscs.com/nav/{slug}.html"
                if p == 1
                else f"https://www.wxscs.com/nav/{slug}_p{p}.html"
            )
            tasks.append(("wxscs", genre, u))

    # 2. sangshixs.com (cleanest/fastest, 25 books/page)
    sangshi_cats = [
        ("xuanhuan", "eastern_fantasy", min(pages_per_cat, 10)),
        ("yanqing", "modern_romance", min(pages_per_cat, 40)),
        ("chuanyue", "ancient_romance", min(pages_per_cat, 8)),
        ("lishi", "historical", min(pages_per_cat, 4)),
        ("lingyi", "mystery_horror", min(pages_per_cat, 6)),
        ("wangyou", "game_esports", min(pages_per_cat, 3)),
        ("danmei", "modern_romance", min(pages_per_cat, 15)),
        ("wenxue", "urban", min(pages_per_cat, 12)),
    ]
    for slug, genre, max_p in sangshi_cats:
        for p in range(1, max_p + 1):
            u = (
                f"https://www.sangshixs.com/{slug}/"
                if p == 1
                else f"https://www.sangshixs.com/{slug}/index_{p}.html"
            )
            tasks.append(("sangshixs", genre, u))

    # 3. kk169.la (deep catalog, word-count filter >= 100k inside parser)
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
        for p in range(1, min(pages_per_cat, 28) + 1):
            tasks.append(("kk169", genre, f"http://www.kk169.la/book/sort{sid}/0/{p}.html"))
        for p in range(1, min(pages_per_cat, 10) + 1):
            tasks.append(("kk169", genre, f"http://www.kk169.la/book/topallvisit/{sid}/{p}.html"))
    for p in range(1, min(pages_per_cat, 14) + 1):
        tasks.append(("kk169", "modern_romance", f"http://www.kk169.la/fulltop/allvisit/{p}.html"))

    # 4. xbotaodz.info (categories + paginated tops)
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
        ("over", "historical"),
    ]
    for slug, genre in xb_cats:
        tasks.append(("xbotaodz", genre, f"http://www.xbotaodz.info/{slug}/"))
    for top_slug, genre in (
        ("top/allvisit", "eastern_fantasy"),
        ("top/votenum", "xianxia"),
        ("top/marknum", "urban_supernatural"),
        ("top/monthvisit", "eastern_fantasy"),
    ):
        for p in range(1, min(pages_per_cat, 15) + 1):
            u = (
                f"http://www.xbotaodz.info/{top_slug}/"
                if p == 1
                else f"http://www.xbotaodz.info/{top_slug}/{p}/"
            )
            tasks.append(("xbotaodz", genre, u))

    # 5. luoxiadushu.com
    lx_cats = [
        ("wuxia", "wuxia"),
        ("kehuan", "scifi"),
        ("xuanyi", "mystery_horror"),
        ("tuili", "mystery_horror"),
        ("yanqing", "modern_romance"),
        ("dan", "modern_romance"),
        ("dangdai", "urban"),
        ("xiandai", "historical"),
        ("mingzhu", "historical"),
        ("jingdian", "urban"),
        ("hot", "eastern_fantasy"),
    ]
    for slug, genre in lx_cats:
        tasks.append(("luoxiadushu", genre, f"https://luoxiadushu.com/{slug}/"))

    # 6. m.2kk.la (fallback for spans)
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

    return tasks


def discover_v2_candidates(pages_per_cat: int = 45, workers: int = 18) -> list[dict]:
    t0 = time.monotonic()
    tasks = _build_listing_tasks_v2(pages_per_cat)
    raw_entries: list[dict] = []
    seen_keys: set[tuple[str, str]] = set()
    source_hits: Counter[str] = Counter()
    source_errs: Counter[str] = Counter()

    def _add_rows(rows: list[dict]) -> None:
        for row in rows:
            k = (row.get("source", ""), row.get("url", ""))
            if k[0] and k[1] and k not in seen_keys:
                seen_keys.add(k)
                raw_entries.append(row)
                source_hits[k[0]] += 1

    # Seed from v1 discovery cache if present so zero valid URLs are lost
    if V1_DISCOVERY_CACHE.is_file():
        v1_data = json.loads(V1_DISCOVERY_CACHE.read_text(encoding="utf-8"))
        _add_rows(v1_data.get("raw_entries", []))

    done_cnt = 0
    with ThreadPoolExecutor(max_workers=workers) as pool:
        futs = {
            pool.submit(_parse_listing_page, src, g, u): src
            for src, g, u in tasks
        }
        for fut in as_completed(futs):
            src = futs[fut]
            done_cnt += 1
            try:
                _add_rows(fut.result())
            except Exception:
                source_errs[src] += 1
            if done_cnt % 150 == 0 or done_cnt == len(tasks):
                print(
                    f"  [discovery-v2] {done_cnt}/{len(tasks)} pages "
                    f"unique_entries={len(raw_entries)} elapsed={time.monotonic()-t0:.1f}s",
                    flush=True,
                )

    print(
        f"[discovery-v2] done in {time.monotonic()-t0:.1f}s "
        f"unique_entries={len(raw_entries)} by_source={dict(sorted(source_hits.items()))} "
        f"errs={dict(sorted(source_errs.items()))}",
        flush=True,
    )
    return raw_entries


def load_v2_discovery_pool(cache_dir: Path = DEFAULT_CACHE_DIR) -> list[dict]:
    disc_path = cache_dir / "discovery_pool.json"
    if not disc_path.is_file():
        raise FileNotFoundError(
            f"Missing discovery pool at {disc_path}; run `--mode prep` first."
        )
    lock_path = Path(str(disc_path) + ".lock")
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    with lock_path.open("a+", encoding="utf-8") as lf:
        fcntl.flock(lf.fileno(), fcntl.LOCK_SH)
        data = json.loads(disc_path.read_text(encoding="utf-8"))
    raw_entries = data.get("raw_entries", [])
    print(f"[discovery-v2] loaded LOCK_SH {len(raw_entries)} entries from {disc_path}", flush=True)
    return raw_entries


# ---------------------------------------------------------------------------
# Shard Queue Builder
# ---------------------------------------------------------------------------


def build_v2_shard_queue(
    raw_entries: list[dict],
    excl: ExclusionIndex,
    aliases_cfg: dict,
    shard_index: int,
    num_shards: int,
    mode: str,
) -> tuple[list[dict], dict[int, int], int]:
    """Group discovery entries, exclude seen titles, and partition deterministically."""
    allowed_sources = FAST_COMPLETE_SOURCES if mode == "complete" else frozenset(ADAPTERS_V2.keys())
    priority_map = SOURCE_PRIORITY_COMPLETE if mode == "complete" else SOURCE_PRIORITY_SPANS

    grouped: dict[str, dict] = {}
    for row in raw_entries:
        src = row.get("source", "")
        if src not in allowed_sources:
            continue
        nt = normalize_title(row.get("title", ""))
        if not nt or len(nt) < 2 or excl.is_title_excluded(nt):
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
        rec["mirrors"].sort(key=lambda m: priority_map.get(m["source"], 99))
        listing_authors = [m["listing_author"] for m in rec["mirrors"] if m["listing_author"]]
        is_known_author = False
        if listing_authors:
            canon = canonicalize_author(listing_authors[0], aliases_cfg)
            if canon and canon.lower() in excl.known_authors:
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

    def _round_robin(buckets: dict[str, list[dict]]) -> list[dict]:
        for g in buckets:
            buckets[g].sort(
                key=lambda x: (
                    priority_map.get(x["mirrors"][0]["source"], 99),
                    -x["_tie"] if mode == "complete" else x["_tie"],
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
    total_unseen = sum(shard_counts.values())
    print(
        f"[shard-pool:{mode}] total_unseen={total_unseen} shard_sizes={shard_counts} "
        f"this_shard({shard_index})={len(queue)}",
        flush=True,
    )
    return queue, shard_counts, total_unseen


# ---------------------------------------------------------------------------
# Author Verification Helper
# ---------------------------------------------------------------------------


def _verify_author(
    toc_author: str,
    listing_author: str,
    norm_title: str,
    aliases_cfg: dict,
) -> tuple[str | None, str | None, str | None]:
    """Return (canon_author, raw_author, reject_reason_or_None)."""
    toc_clean = _clean_scraped_author(toc_author)
    list_clean = _clean_scraped_author(listing_author)
    if toc_clean and list_clean:
        c_toc = canonicalize_author(toc_clean, aliases_cfg)
        c_list = canonicalize_author(list_clean, aliases_cfg)
        if c_toc and c_list and c_toc != c_list:
            return None, None, "listing_toc_author_conflict"
    raw_author = toc_clean or list_clean
    if not raw_author:
        return None, None, "empty_scraped_author"
    canon_author = canonicalize_author(raw_author, aliases_cfg)
    if (
        not canon_author
        or canon_author.lower() in INVALID_AUTHORS
        or raw_author.lower() in INVALID_AUTHORS
        or "__anon_" in canon_author
        or canon_author.lower() == norm_title.lower()
        or raw_author.lower() == norm_title.lower()
    ):
        return None, None, "invalid_or_title_author"
    return canon_author, raw_author, None


# ---------------------------------------------------------------------------
# Mode 1: --mode prep
# ---------------------------------------------------------------------------


def run_prep_mode(args: argparse.Namespace) -> None:
    t0 = time.monotonic()
    cache_dir = Path(args.cache_dir)
    cache_dir.mkdir(parents=True, exist_ok=True)
    aliases_cfg = load_author_aliases()

    # 1. Extract verified clean existing Blind-1000 books
    clean_existing, rej_existing = extract_clean_existing_blind_1000(
        DEFAULT_BLIND_1000_DEDUP, aliases_cfg=aliases_cfg
    )
    clean_existing_path = cache_dir / "clean_existing_blind_1000.json"
    _write_json_atomic(
        clean_existing_path,
        {
            "books": clean_existing,
            "stats": {
                "totalCleanExisting": len(clean_existing),
                "rejectedCounts": dict(sorted(rej_existing.items())),
                "sourceCounts": dict(sorted(Counter(b["source"] for b in clean_existing).items())),
            },
        },
    )
    print(
        f"[prep] clean_existing_blind_1000={len(clean_existing)} "
        f"rejected={dict(sorted(rej_existing.items()))}",
        flush=True,
    )

    # 2. Build shared zero-leakage exclusion index
    excl = build_v2_exclusion_index(
        aliases_cfg=aliases_cfg,
        clean_existing_books=clean_existing,
        include_clean_existing=True,
        include_complete_150=True,
    )
    excl_path = cache_dir / "exclusion_index.pkl"
    tmp_excl = excl_path.with_name(excl_path.name + f".tmp.{os.getpid()}")
    with tmp_excl.open("wb") as f:
        pickle.dump(
            {
                "excluded_titles": excl.excluded_titles,
                "excluded_title_keys": excl.excluded_title_keys,
                "known_authors": excl.known_authors,
                "excluded_shingles": excl.excluded_shingles,
            },
            f,
            protocol=pickle.HIGHEST_PROTOCOL,
        )
    os.replace(str(tmp_excl), str(excl_path))

    # 3. Discover >= 4,000 unseen candidates across clean sites
    raw_entries = discover_v2_candidates(
        pages_per_cat=args.pages_per_cat,
        workers=max(12, args.workers),
    )
    disc_path = cache_dir / "discovery_pool.json"
    _write_json_atomic(
        disc_path,
        {"pages_per_cat": args.pages_per_cat, "raw_entries": raw_entries},
    )

    unseen_titles: set[str] = set()
    unseen_by_src: Counter[str] = Counter()
    for row in raw_entries:
        nt = normalize_title(row.get("title", ""))
        if nt and len(nt) >= 2 and not excl.is_title_excluded(nt):
            unseen_titles.add(nt)
            unseen_by_src[row.get("source", "")] += 1

    prep_manifest = {
        "clean_existing_blind_1000": len(clean_existing),
        "clean_existing_rejected": dict(sorted(rej_existing.items())),
        "excluded_titles": len(excl.excluded_titles),
        "excluded_authors": len(excl.known_authors),
        "excluded_shingles": len(excl.excluded_shingles),
        "discovery_raw_entries": len(raw_entries),
        "discovery_unique_unseen_titles": len(unseen_titles),
        "discovery_unseen_entries_by_source": dict(sorted(unseen_by_src.items())),
        "elapsed_seconds": round(time.monotonic() - t0, 2),
    }
    _write_json_atomic(cache_dir / "prep_manifest.json", prep_manifest)
    print("PREP_DONE:", json.dumps(prep_manifest, ensure_ascii=False), flush=True)
    if len(unseen_titles) < 4000:
        raise RuntimeError(
            f"Discovery pool too small: unique unseen={len(unseen_titles)} < 4000"
        )


# ---------------------------------------------------------------------------
# Mode 2: --mode spans (18 chapters/book: 6 early + 6 mid + 6 tail)
# ---------------------------------------------------------------------------


def fetch_and_verify_span_book_v2(
    cand: dict,
    excl: ExclusionIndex,
    aliases_cfg: dict,
    deadline: float,
    reject_counts: Counter[str],
    reject_lock: threading.Lock,
    chapter_workers: int = 4,
) -> dict | None:
    if time.monotonic() > deadline:
        return None

    def _rej(reason: str) -> None:
        with reject_lock:
            reject_counts[reason] += 1

    nt = normalize_title(cand["title"])

    for mirror in cand["mirrors"]:
        if time.monotonic() > deadline:
            return None
        src_key = mirror["source"]
        toc_fn, ch_fn = ADAPTERS_V2[src_key]
        try:
            toc_author, toc = toc_fn(mirror["url"])
        except Exception:
            _rej(f"{src_key}:toc_fetch_err")
            continue

        if len(toc) < 40:
            _rej("toc_lt_40")
            continue

        canon_author, raw_author, auth_err = _verify_author(
            toc_author, mirror.get("listing_author", ""), nt, aliases_cfg
        )
        if auth_err:
            _rej(auth_err)
            continue

        toc_titles = [t for t, _u in toc]
        if sum(1 for t in toc_titles if ANTHOLOGY_TITLE_RE.search(t or "")) >= 3:
            _rej("anthology_toc")
            continue
        if _check_toc_corruption(toc):
            _rej("toc_cross_book_corruption")
            continue

        spans = _pick_three_span_indices_v2(toc)
        if spans is None:
            _rej("span_pick_failed")
            continue
        head_6, mid_6, late_6 = spans
        head_set, mid_set, late_set = set(head_6), set(mid_6), set(late_6)
        wanted = head_6 + mid_6 + late_6

        chapters_map: dict[int, dict] = {}
        antipiracy_hit = False
        with ThreadPoolExecutor(max_workers=chapter_workers) as ch_pool:
            futs = {ch_pool.submit(ch_fn, toc[idx][1], toc[idx][0]): idx for idx in wanted}
            for fut in as_completed(futs):
                idx = futs[fut]
                ch_title = toc[idx][0].strip()
                try:
                    txt = fut.result()
                except Exception:
                    continue
                if not txt or is_hard_scrape_error(txt):
                    continue
                if has_antipiracy_or_corruption(ch_title, txt, idx) or SOUP_MARKER_RE.search(txt):
                    antipiracy_hit = True
                    continue
                if has_any_tier1_hit(txt):
                    continue
                if is_clean_chapter(ch_title, txt):
                    chapters_map[idx] = {"index": idx, "title": ch_title, "text": txt}

        if antipiracy_hit:
            _rej("antipiracy_or_soup_marker")
            continue

        clean_chapters = [chapters_map[idx] for idx in sorted(chapters_map)]
        n_head = sum(1 for idx in chapters_map if idx in head_set)
        n_mid = sum(1 for idx in chapters_map if idx in mid_set)
        n_tail = sum(1 for idx in chapters_map if idx in late_set)
        if len(clean_chapters) < 16 or n_head < 5 or n_mid < 5 or n_tail < 5:
            _rej("span_coverage_lt_16")
            continue

        if _has_intra_book_duplicate_chapters(clean_chapters):
            _rej("intra_book_duplicate_chapters")
            continue

        gate_err, metrics = evaluate_book_gate1_v2(
            clean_chapters, toc_titles=toc_titles, is_complete=False
        )
        if gate_err is not None:
            _rej(f"gate1:{gate_err}")
            continue

        if excl.count_shingle_hits(clean_chapters) >= 4:
            _rej("exclusion_shingle_overlap")
            return None

        return {
            "title": nt,
            "author": canon_author,
            "scrapedAuthor": raw_author,
            "genre": mirror["genre"],
            "source": SOURCE_LABELS.get(src_key, src_key),
            "url": mirror["url"],
            "totalToc": len(toc),
            "isFullChapterVerified": True,
            "medianChapterChars": metrics["medianChapterChars"],
            "terminalPunctRate": metrics["terminalPunctRate"],
            "chapters": clean_chapters,
        }

    return None


def _load_existing_spans_jsonl(
    out_path: Path,
    excl: ExclusionIndex,
    num_shards: int,
    shard_index: int,
) -> tuple[list[dict], set[str], set[str], Counter[str], dict[int, str]]:
    books: list[dict] = []
    seen_titles: set[str] = set()
    seen_title_keys: set[str] = set()
    author_counts: Counter[str] = Counter()
    local_shingles: dict[int, str] = {}
    if not out_path.is_file():
        return books, seen_titles, seen_title_keys, author_counts, local_shingles
    with out_path.open("r", encoding="utf-8") as f:
        for line in f:
            s = line.strip()
            if not s:
                continue
            try:
                b = json.loads(s)
            except json.JSONDecodeError:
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
            for ch in b.get("chapters", []):
                for h in extract_shingle_hashes(ch.get("text", ""), step=4):
                    local_shingles.setdefault(h, nt)
            books.append(b)
    print(f"[resume:spans] loaded {len(books)} books from {out_path}", flush=True)
    return books, seen_titles, seen_title_keys, author_counts, local_shingles


def run_spans_mode(args: argparse.Namespace) -> None:
    if not (0 <= args.shard_index < args.num_shards):
        raise ValueError(f"--shard-index={args.shard_index} must be in [0, {args.num_shards})")

    cache_dir = Path(args.cache_dir)
    aliases_cfg = load_author_aliases()
    excl = load_v2_exclusion_index(cache_dir)
    raw_entries = load_v2_discovery_pool(cache_dir)
    _configure_host_semaphores(args.max_per_host)

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    if not args.resume and out_path.exists():
        out_path.write_text("", encoding="utf-8")

    (
        books_out,
        seen_titles,
        seen_title_keys,
        author_counts,
        local_shingles,
    ) = (
        _load_existing_spans_jsonl(out_path, excl, args.num_shards, args.shard_index)
        if args.resume
        else ([], set(), set(), Counter(), {})
    )

    queue, shard_pool_sizes, _ = build_v2_shard_queue(
        raw_entries, excl, aliases_cfg, args.shard_index, args.num_shards, mode="spans"
    )
    queue = [
        c
        for c in queue
        if c["title"] not in seen_titles and make_title_key(c["title"]) not in seen_title_keys
    ]

    t0 = time.monotonic()
    deadline = t0 + args.max_minutes * 60.0
    lock = threading.Lock()
    file_lock = threading.Lock()
    reject_counts: Counter[str] = Counter()

    if len(books_out) < args.target_books and queue:
        out_f = out_path.open("a", encoding="utf-8")
        pool = ThreadPoolExecutor(max_workers=args.workers)
        try:
            q_iter = iter(queue)
            pending = set()
            max_in_flight = max(1, args.workers * 2)

            def _submit_next() -> bool:
                if len(books_out) >= args.target_books or time.monotonic() > deadline:
                    return False
                cand = next(q_iter, None)
                if cand is None:
                    return False
                f = pool.submit(
                    fetch_and_verify_span_book_v2,
                    cand,
                    excl,
                    aliases_cfg,
                    deadline,
                    reject_counts,
                    lock,
                    args.chapter_workers,
                )
                pending.add(f)
                return True

            for _ in range(max_in_flight):
                if not _submit_next():
                    break

            while pending and len(books_out) < args.target_books and time.monotonic() <= deadline:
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
                    accepted = False
                    with lock:
                        if (
                            len(books_out) < args.target_books
                            and nt not in seen_titles
                            and tk not in seen_title_keys
                            and not excl.is_title_excluded(nt)
                            and author_counts[auth] < args.max_per_author
                        ):
                            book_sh = {
                                h
                                for ch in book["chapters"]
                                for h in extract_shingle_hashes(ch["text"], step=4)
                            }
                            dup_hits = Counter(
                                local_shingles[h] for h in book_sh if h in local_shingles
                            )
                            top = dup_hits.most_common(1)
                            if top and top[0][1] >= 4:
                                reject_counts["intra_shard_shingle_dup"] += 1
                            else:
                                seen_titles.add(nt)
                                seen_title_keys.add(tk)
                                author_counts[auth] += 1
                                for h in book_sh:
                                    local_shingles.setdefault(h, nt)
                                books_out.append(book)
                                accepted = True
                        elif author_counts[auth] >= args.max_per_author:
                            reject_counts["max_per_author_cap"] += 1

                    if accepted:
                        with file_lock:
                            out_f.write(json.dumps(book, ensure_ascii=False) + "\n")
                            out_f.flush()
                            os.fsync(out_f.fileno())
                        n_now = len(books_out)
                        if args.target_books <= 20 or n_now % 10 == 0:
                            print(
                                f"  [spans] shard={args.shard_index} {n_now}/{args.target_books} "
                                f"elapsed={time.monotonic()-t0:.1f}s last={nt}({auth})"
                                f"[{book['source']},chs={len(book['chapters'])},"
                                f"med={book['medianChapterChars']},tp={book['terminalPunctRate']:.2f}]",
                                flush=True,
                            )
                while (
                    len(pending) < max_in_flight
                    and len(books_out) < args.target_books
                    and time.monotonic() <= deadline
                ):
                    if not _submit_next():
                        break
        finally:
            pool.shutdown(wait=False, cancel_futures=True)
            out_f.close()

    print(
        f"\nSPANS_SHARD_DONE shard={args.shard_index}/{args.num_shards} "
        f"books={len(books_out)}/{args.target_books} elapsed={time.monotonic()-t0:.1f}s "
        f"sources={dict(sorted(Counter(b['source'] for b in books_out).items()))} "
        f"rejected={dict(sorted(reject_counts.items()))} out={out_path}",
        flush=True,
    )


# ---------------------------------------------------------------------------
# Mode 3: --mode complete (100% TOC Complete Books with 18-ch Pre-Screen)
# ---------------------------------------------------------------------------


def fetch_and_verify_complete_book_v2(
    cand: dict,
    excl: ExclusionIndex,
    aliases_cfg: dict,
    coord: BucketCoordinator,
    deadline: float,
    medium_min: int = 60,
    medium_max: int = 400,
    epic_max: int = 1500,
    min_coverage: float = 0.92,
    chapter_workers: int = 5,
) -> dict | None:
    if time.monotonic() > deadline or coord.is_satisfied():
        return None

    nt = normalize_title(cand["title"])

    for mirror in cand["mirrors"]:
        if time.monotonic() > deadline or coord.is_satisfied():
            return None
        src_key = mirror["source"]
        if src_key not in FAST_COMPLETE_SOURCES:
            continue
        toc_fn, ch_fn = ADAPTERS_V2[src_key]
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

        canon_author, raw_author, auth_err = _verify_author(
            toc_author, mirror.get("listing_author", ""), nt, aliases_cfg
        )
        if auth_err:
            coord.reject(auth_err)
            continue

        toc_titles = [t for t, _u in toc]
        if sum(1 for t in toc_titles if ANTHOLOGY_TITLE_RE.search(t or "")) >= 3:
            coord.reject("anthology_toc")
            continue
        if _check_toc_corruption(toc):
            coord.reject("toc_cross_book_corruption")
            continue

        reserve_err = coord.try_reserve_bucket_and_author(nt, canon_author, bucket)
        if reserve_err is not None:
            return None

        t_book0 = time.monotonic()
        chapters_map: dict[int, dict] = {}
        try:
            # 18-chapter fast-fail pre-screen (6 early + 6 mid + 6 tail) before downloading full TOC
            probe_spans = _pick_three_span_indices_v2(toc)
            probe_indices = (
                probe_spans[0] + probe_spans[1] + probe_spans[2]
                if probe_spans
                else sorted(
                    set(
                        list(range(min(6, total_toc)))
                        + list(range(max(0, total_toc // 2 - 3), min(total_toc, total_toc // 2 + 3)))
                        + list(range(max(0, total_toc - 6), total_toc))
                    )
                )
            )
            probe_set = set(probe_indices)

            with ThreadPoolExecutor(max_workers=chapter_workers) as ch_pool:
                probe_futs = {
                    ch_pool.submit(ch_fn, toc[idx][1], toc[idx][0]): idx
                    for idx in probe_indices
                }
                for fut in as_completed(probe_futs):
                    idx = probe_futs[fut]
                    ch_title = toc[idx][0].strip()
                    try:
                        txt = fut.result()
                    except Exception:
                        txt = ""
                    if not txt or is_hard_scrape_error(txt) or has_any_tier1_hit(txt):
                        continue
                    if _has_mid_book_splice_corruption(ch_title, txt, idx, total_toc):
                        continue
                    chapters_map[idx] = {
                        "index": idx,
                        "title": ch_title,
                        "text": txt,
                        "isNotice": is_notice_chapter(ch_title, txt),
                        "hasPiratePlaceholder": has_pirate_placeholder(ch_title, txt),
                        "isShortStub": is_short_stub(txt),
                    }

            probe_ordered = [chapters_map[i] for i in sorted(chapters_map)]
            if len(probe_ordered) < max(12, len(probe_indices) - 4):
                coord.reject("probe_coverage_low")
                continue
            if excl.count_shingle_hits(probe_ordered[:6]) >= 4:
                coord.reject("exclusion_shingle_overlap")
                return None
            probe_err, _ = evaluate_book_gate1_v2(
                probe_ordered, toc_titles=toc_titles, is_complete=False
            )
            if probe_err is not None:
                coord.reject(f"probe_gate1:{probe_err}")
                continue

            # Pre-screen passed! Fetch remaining chapters
            rem_indices = [i for i in range(total_toc) if i not in probe_set]
            min_required = max(medium_min, int(math.ceil(min_coverage * total_toc)))
            max_allowed_misses = total_toc - min_required
            max_pirate_allowed = max(3, int(0.05 * total_toc))

            failed_count = len(probe_indices) - len(probe_ordered)
            pirate_count = sum(1 for c in probe_ordered if c["hasPiratePlaceholder"])
            tier1_unclean = 0
            mid_splice_hit = False

            max_in_flight = max(chapter_workers * 2, 10)
            idx_iter = iter(rem_indices)
            pending: dict = {}

            with ThreadPoolExecutor(max_workers=chapter_workers) as ch_pool:
                for _ in range(min(max_in_flight, len(rem_indices))):
                    idx = next(idx_iter, None)
                    if idx is None:
                        break
                    pending[ch_pool.submit(ch_fn, toc[idx][1], toc[idx][0])] = idx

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
                            pirate_f = has_pirate_placeholder(ch_title, txt)
                            if pirate_f:
                                pirate_count += 1
                            chapters_map[idx] = {
                                "index": idx,
                                "title": ch_title,
                                "text": txt,
                                "isNotice": is_notice_chapter(ch_title, txt),
                                "hasPiratePlaceholder": pirate_f,
                                "isShortStub": is_short_stub(txt),
                            }
                        if (
                            failed_count > max_allowed_misses
                            or pirate_count > max_pirate_allowed
                            or mid_splice_hit
                        ):
                            break
                        nxt_idx = next(idx_iter, None)
                        if nxt_idx is not None:
                            pending[ch_pool.submit(ch_fn, toc[nxt_idx][1], toc[nxt_idx][0])] = nxt_idx

                    if (
                        mid_splice_hit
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
        if adj_dup or dup_cnt > (1 if len(ordered_chapters) >= 300 else 0):
            coord.reject("intra_book_duplicate_chapters")
            continue

        gate_err, metrics = evaluate_book_gate1_v2(
            ordered_chapters, toc_titles=toc_titles, is_complete=True
        )
        if gate_err is not None:
            coord.reject(f"gate1:{gate_err}")
            continue

        if excl.count_shingle_hits(ordered_chapters) >= 4:
            coord.reject("exclusion_shingle_overlap")
            return None

        notice_cnt = sum(1 for ch in ordered_chapters if ch["isNotice"])
        stub_cnt = sum(1 for ch in ordered_chapters if ch["isShortStub"])
        return {
            "title": nt,
            "author": canon_author,
            "scrapedAuthor": raw_author,
            "genre": mirror["genre"],
            "source": SOURCE_LABELS.get(src_key, src_key),
            "url": mirror["url"],
            "totalToc": total_toc,
            "fullBook": True,
            "isFullChapterVerified": True,
            "lengthBucket": bucket,
            "medianChapterChars": metrics["medianChapterChars"],
            "terminalPunctRate": metrics["terminalPunctRate"],
            "chapterCoverage": round(len(ordered_chapters) / total_toc, 4),
            "validChapters": valid_chapters,
            "noticeChapters": notice_cnt,
            "piratePlaceholderChapters": pirate_count,
            "shortStubChapters": stub_cnt,
            "fetchSeconds": round(time.monotonic() - t_book0, 2),
            "chapters": ordered_chapters,
        }

    return None


def _load_existing_complete_jsonl(
    out_path: Path,
    excl: ExclusionIndex,
    num_shards: int,
    shard_index: int,
) -> tuple[list[dict], set[str], set[str], Counter[str], dict[int, str], int, int]:
    books: list[dict] = []
    seen_titles: set[str] = set()
    seen_title_keys: set[str] = set()
    author_counts: Counter[str] = Counter()
    local_shingles: dict[int, str] = {}
    med_done = 0
    epic_done = 0
    if not out_path.is_file():
        return books, seen_titles, seen_title_keys, author_counts, local_shingles, 0, 0
    with out_path.open("r", encoding="utf-8") as f:
        for line in f:
            s = line.strip()
            if not s:
                continue
            try:
                b = json.loads(s)
            except json.JSONDecodeError:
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
            for ch in b.get("chapters", []):
                for h in extract_shingle_hashes(ch.get("text", ""), step=4):
                    local_shingles.setdefault(h, nt)
            bucket = b.get("lengthBucket") or ("medium" if int(b.get("totalToc", 0)) <= 400 else "epic")
            if bucket == "medium":
                med_done += 1
            else:
                epic_done += 1
            books.append(b)
    print(
        f"[resume:complete] loaded {len(books)} books (med={med_done}, epic={epic_done}) from {out_path}",
        flush=True,
    )
    return books, seen_titles, seen_title_keys, author_counts, local_shingles, med_done, epic_done


def run_complete_mode(args: argparse.Namespace) -> None:
    if not (0 <= args.shard_index < args.num_shards):
        raise ValueError(f"--shard-index={args.shard_index} must be in [0, {args.num_shards})")

    cache_dir = Path(args.cache_dir)
    aliases_cfg = load_author_aliases()
    excl = load_v2_exclusion_index(cache_dir)
    raw_entries = load_v2_discovery_pool(cache_dir)
    _configure_host_semaphores(args.max_per_host)

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    if not args.resume and out_path.exists():
        out_path.write_text("", encoding="utf-8")

    (
        books_out,
        seen_titles,
        seen_title_keys,
        author_counts,
        local_shingles,
        med_done,
        epic_done,
    ) = (
        _load_existing_complete_jsonl(out_path, excl, args.num_shards, args.shard_index)
        if args.resume
        else ([], set(), set(), Counter(), {}, 0, 0)
    )

    queue, _shard_sizes, _ = build_v2_shard_queue(
        raw_entries, excl, aliases_cfg, args.shard_index, args.num_shards, mode="complete"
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
        medium_done=med_done,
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
                    fetch_and_verify_complete_book_v2,
                    cand,
                    excl,
                    aliases_cfg,
                    coord,
                    deadline,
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
                    accepted = False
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
                        book_sh = {
                            h
                            for ch in book["chapters"]
                            for h in extract_shingle_hashes(ch["text"], step=4)
                        }
                        dup_hits = Counter(
                            local_shingles[h] for h in book_sh if h in local_shingles
                        )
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
                        accepted = True

                    if accepted:
                        with file_lock:
                            out_f.write(json.dumps(book, ensure_ascii=False) + "\n")
                            out_f.flush()
                            os.fsync(out_f.fileno())
                        print(
                            f"  [complete] shard={args.shard_index} med={m_now}/{args.target_medium} "
                            f"epic={e_now}/{args.target_epic} elapsed={time.monotonic()-t0:.1f}s "
                            f"last={nt}({auth})[{book['source']},chs={len(book['chapters'])},"
                            f"med_c={book['medianChapterChars']}]",
                            flush=True,
                        )
                while (
                    len(pending) < max_in_flight
                    and not coord.is_satisfied()
                    and time.monotonic() <= deadline
                ):
                    if not _submit_next():
                        break
        finally:
            pool.shutdown(wait=False, cancel_futures=True)
            out_f.close()

    print(
        f"\nCOMPLETE_SHARD_DONE shard={args.shard_index}/{args.num_shards} "
        f"books={len(books_out)} (med={coord.medium_done}/{args.target_medium}, "
        f"epic={coord.epic_done}/{args.target_epic}) elapsed={time.monotonic()-t0:.1f}s "
        f"sources={dict(sorted(Counter(b['source'] for b in books_out).items()))} "
        f"rejected={dict(sorted(coord.reject_counts.items()))} out={out_path}",
        flush=True,
    )


# ---------------------------------------------------------------------------
# Mode 4: --mode merge (Spans + Complete Cross-Dedup & Manifest)
# ---------------------------------------------------------------------------


def _resolve_glob_paths(specs: list[str]) -> list[Path]:
    paths: list[Path] = []
    for spec in specs:
        matched = sorted(glob.glob(spec))
        if matched:
            paths.extend(Path(m) for m in matched)
        elif Path(spec).is_file():
            paths.append(Path(spec))
    seen: set[Path] = set()
    unique: list[Path] = []
    for p in paths:
        rp = p.resolve()
        if rp not in seen and p.is_file():
            seen.add(rp)
            unique.append(p)
    return unique


def _iter_records(path: Path) -> list[dict]:
    if path.suffix.lower() == ".jsonl":
        out: list[dict] = []
        with path.open("r", encoding="utf-8") as f:
            for line in f:
                s = line.strip()
                if s:
                    out.append(json.loads(s))
        return out
    data = json.loads(path.read_text(encoding="utf-8"))
    if isinstance(data, dict) and "books" in data:
        return data["books"]
    if isinstance(data, list):
        return data
    return []


def _shingles_for_book(chapters: list[dict], step: int = 4) -> set[int]:
    return {
        h
        for ch in chapters
        for h in extract_shingle_hashes(ch.get("text", ""), step=step)
    }


def _dedup_complete_list(
    raw_books: list[dict],
    base_excl: ExclusionIndex,
    aliases_cfg: dict,
    min_coverage: float,
    seen_titles: set[str],
    seen_title_keys: set[str],
    seen_shingles: dict[int, str],
    dropped: Counter[str],
) -> list[dict]:
    kept: list[dict] = []
    for b in raw_books:
        nt = normalize_title(b.get("title", ""))
        tk = make_title_key(nt)
        if not nt or base_excl.is_title_excluded(nt):
            dropped["base_excluded_title"] += 1
            continue
        if nt in seen_titles or tk in seen_title_keys:
            dropped["dup_title"] += 1
            continue
        canon_auth, raw_auth, auth_err = _verify_author(
            str(b.get("scrapedAuthor") or b.get("author") or ""),
            str(b.get("author") or ""),
            nt,
            aliases_cfg,
        )
        if auth_err:
            dropped[auth_err] += 1
            continue
        total_toc = int(b.get("totalToc", 0))
        if not (60 <= total_toc <= 1500):
            dropped["toc_out_of_range"] += 1
            continue

        chs_clean: list[dict] = []
        skip_reclean = bool(b.get("isFullChapterVerified"))
        for ch in sorted(b.get("chapters", []), key=lambda c: int(c.get("index", 0))):
            ct = str(ch.get("title", "")).strip()
            raw_txt = str(ch.get("text", ""))
            txt = raw_txt if skip_reclean else clean_text_lines_v2(raw_txt, ct)
            if not txt or is_hard_scrape_error(txt) or has_any_tier1_hit(txt):
                continue
            chs_clean.append(
                {
                    "index": int(ch.get("index", 0)),
                    "title": ct,
                    "text": txt,
                    "isNotice": bool(ch.get("isNotice", is_notice_chapter(ct, txt))),
                    "hasPiratePlaceholder": bool(
                        ch.get("hasPiratePlaceholder", has_pirate_placeholder(ct, txt))
                    ),
                    "isShortStub": bool(ch.get("isShortStub", is_short_stub(txt))),
                }
            )
        min_req = max(60, int(math.ceil(min_coverage * total_toc)))
        if len(chs_clean) < min_req:
            dropped["coverage_insufficient"] += 1
            continue
        dup_cnt, adj_dup = _count_intra_book_duplicate_chapters(chs_clean)
        if adj_dup or dup_cnt > (1 if len(chs_clean) >= 300 else 0):
            dropped["intra_book_dup"] += 1
            continue

        gate_err, metrics = evaluate_book_gate1_v2(chs_clean, is_complete=True)
        if gate_err is not None:
            dropped[f"gate1:{gate_err}"] += 1
            continue
        probe_chs = (
            chs_clean[:8] + chs_clean[len(chs_clean) // 2 : len(chs_clean) // 2 + 8] + chs_clean[-8:]
            if len(chs_clean) > 30
            else chs_clean
        )
        if base_excl.count_shingle_hits(probe_chs) >= 4:
            dropped["base_excluded_shingle"] += 1
            continue

        book_sh = _shingles_for_book(chs_clean, step=4)
        hits = Counter(seen_shingles[h] for h in book_sh if h in seen_shingles)
        top = hits.most_common(1)
        if top and top[0][1] >= 4:
            dropped["cross_24gram_dup"] += 1
            continue

        seen_titles.add(nt)
        seen_title_keys.add(tk)
        for h in book_sh:
            seen_shingles.setdefault(h, nt)

        rec = dict(b)
        rec["title"] = nt
        rec["author"] = canon_auth
        rec["scrapedAuthor"] = raw_auth
        rec["genre"] = str(b.get("genre", "")).strip() or "eastern_fantasy"
        rec["source"] = str(b.get("source", "")).strip()
        rec["totalToc"] = total_toc
        rec["fullBook"] = True
        rec["isFullChapterVerified"] = True
        rec["lengthBucket"] = "medium" if total_toc <= 400 else "epic"
        rec["medianChapterChars"] = metrics["medianChapterChars"]
        rec["terminalPunctRate"] = metrics["terminalPunctRate"]
        rec["chapters"] = chs_clean
        kept.append(rec)
    return kept


def run_merge_mode(args: argparse.Namespace) -> None:
    t0 = time.monotonic()
    out_dir = Path(args.out_dir)
    cache_dir = Path(args.cache_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    aliases_cfg = load_author_aliases()

    # Use cached base_exclusion_index.pkl if present, else build & cache it
    base_excl_cache = cache_dir / "base_exclusion_index.pkl"
    if base_excl_cache.is_file():
        payload = pickle.loads(base_excl_cache.read_bytes())
        base_excl = ExclusionIndex(
            excluded_titles=payload["excluded_titles"],
            excluded_title_keys=payload["excluded_title_keys"],
            known_authors=payload["known_authors"],
            excluded_shingles=payload["excluded_shingles"],
        )
    else:
        base_excl = build_v2_exclusion_index(
            aliases_cfg=aliases_cfg,
            clean_existing_books=None,
            include_clean_existing=False,
            include_complete_150=False,
        )
        tmp_base = base_excl_cache.with_name(base_excl_cache.name + f".tmp.{os.getpid()}")
        tmp_base.write_bytes(
            pickle.dumps(
                {
                    "excluded_titles": base_excl.excluded_titles,
                    "excluded_title_keys": base_excl.excluded_title_keys,
                    "known_authors": base_excl.known_authors,
                    "excluded_shingles": base_excl.excluded_shingles,
                },
                protocol=pickle.HIGHEST_PROTOCOL,
            )
        )
        os.replace(str(tmp_base), str(base_excl_cache))

    # 1. Clean existing corpus_complete_150.jsonl
    c150_raw = _iter_records(DEFAULT_COMPLETE_150) if DEFAULT_COMPLETE_150.is_file() else []
    c150_titles_all: set[str] = set()
    c150_tkeys_all: set[str] = set()
    c150_shingles_all: set[int] = set()
    for b in c150_raw:
        nt = normalize_title(b.get("title", ""))
        if nt:
            c150_titles_all.add(nt)
            c150_tkeys_all.add(make_title_key(nt))
        for ch in b.get("chapters", []):
            c150_shingles_all.update(extract_shingle_hashes(ch.get("text", ""), step=8))

    comp_seen_titles: set[str] = set()
    comp_seen_tkeys: set[str] = set()
    comp_seen_shingles: dict[int, str] = {}
    dropped_c150: Counter[str] = Counter()
    c150_non_wx = [b for b in c150_raw if str(b.get("source", "")) != "wxscs.com"]
    dropped_c150["wxscs_page1_truncated"] = len(c150_raw) - len(c150_non_wx)
    kept_c150_clean = _dedup_complete_list(
        c150_non_wx,
        base_excl,
        aliases_cfg,
        args.min_coverage,
        comp_seen_titles,
        comp_seen_tkeys,
        comp_seen_shingles,
        dropped_c150,
    )

    # 2. Merge new complete shards into corpus_complete_v2_extra.jsonl & corpus_complete_v2_all_clean.jsonl
    comp_shard_specs = args.complete_shards or [str(out_dir / "complete_shard_*.jsonl")]
    comp_shard_paths = _resolve_glob_paths(comp_shard_specs)
    raw_comp_extra: list[dict] = []
    for p in comp_shard_paths:
        raw_comp_extra.extend(_iter_records(p))

    dropped_comp_extra: Counter[str] = Counter()
    # Enforce zero overlap against ALL 150 books in corpus_complete_150.jsonl as well
    comp_extra_candidates: list[dict] = []
    for b in raw_comp_extra:
        nt = normalize_title(b.get("title", ""))
        tk = make_title_key(nt)
        if nt in c150_titles_all or tk in c150_tkeys_all:
            dropped_comp_extra["overlap_complete_150_title"] += 1
            continue
        sh_hits = sum(
            1
            for ch in (b.get("chapters", [])[:8] + b.get("chapters", [])[-8:])
            for h in extract_shingle_hashes(ch.get("text", ""), step=1)
            if h in c150_shingles_all
        )
        if sh_hits >= 4:
            dropped_comp_extra["overlap_complete_150_24gram"] += 1
            continue
        comp_extra_candidates.append(b)

    kept_comp_extra = _dedup_complete_list(
        comp_extra_candidates,
        base_excl,
        aliases_cfg,
        args.min_coverage,
        comp_seen_titles,
        comp_seen_tkeys,
        comp_seen_shingles,
        dropped_comp_extra,
    )
    kept_comp_all_clean = kept_c150_clean + kept_comp_extra

    out_comp_extra = out_dir / "corpus_complete_v2_extra.jsonl"
    out_comp_all = out_dir / "corpus_complete_v2_all_clean.jsonl"
    _write_jsonl_atomic(out_comp_extra, kept_comp_extra)
    _write_jsonl_atomic(out_comp_all, kept_comp_all_clean)

    # 3. Merge clean existing Blind-1000 + new span shards -> corpus_blind_1000_v2_clean.json
    clean_existing_path = cache_dir / "clean_existing_blind_1000.json"
    if clean_existing_path.is_file():
        existing_spans = _iter_records(clean_existing_path)
    else:
        existing_spans, _ = extract_clean_existing_blind_1000(
            DEFAULT_BLIND_1000_DEDUP, aliases_cfg=aliases_cfg
        )

    span_shard_specs = args.span_shards or [str(out_dir / "spans_shard_*.jsonl")]
    span_shard_paths = _resolve_glob_paths(span_shard_specs)
    new_spans: list[dict] = []
    for p in span_shard_paths:
        new_spans.extend(_iter_records(p))

    kept_spans: list[dict] = []
    span_seen_titles: set[str] = set()
    span_seen_tkeys: set[str] = set()
    span_seen_shingles: dict[int, str] = {}
    dropped_spans: Counter[str] = Counter()

    for b in existing_spans + new_spans:
        nt = normalize_title(b.get("title") or b.get("bookName") or "")
        tk = make_title_key(nt)
        if not nt or base_excl.is_title_excluded(nt):
            dropped_spans["base_excluded_title"] += 1
            continue
        if nt in c150_titles_all or tk in c150_tkeys_all:
            dropped_spans["overlap_complete_150_title"] += 1
            continue
        if nt in comp_seen_titles or tk in comp_seen_tkeys:
            dropped_spans["overlap_complete_v2_title"] += 1
            continue
        if nt in span_seen_titles or tk in span_seen_tkeys:
            dropped_spans["dup_span_title"] += 1
            continue

        canon_auth, raw_auth, auth_err = _verify_author(
            str(b.get("scrapedAuthor") or b.get("author") or ""),
            str(b.get("author") or ""),
            nt,
            aliases_cfg,
        )
        if auth_err:
            dropped_spans[auth_err] += 1
            continue

        chs_clean: list[dict] = []
        skip_reclean = bool(b.get("isFullChapterVerified"))
        for ch in sorted(b.get("chapters", []), key=lambda c: int(c.get("index", 0))):
            ct = str(ch.get("title", "")).strip()
            idx = int(ch.get("index", 0))
            raw_txt = str(ch.get("text", ""))
            txt = raw_txt if skip_reclean else clean_text_lines_v2(raw_txt, ct)
            if (
                not txt
                or has_antipiracy_or_corruption(ct, txt, idx)
                or has_any_tier1_hit(txt)
                or not is_clean_chapter(ct, txt)
            ):
                continue
            chs_clean.append({"index": idx, "title": ct, "text": txt})

        if not (14 <= len(chs_clean) <= 18) or _has_intra_book_duplicate_chapters(chs_clean):
            dropped_spans["bad_chapter_count_or_dup"] += 1
            continue

        gate_err, metrics = evaluate_book_gate1_v2(chs_clean, is_complete=False)
        if gate_err is not None:
            dropped_spans[f"gate1:{gate_err}"] += 1
            continue
        if base_excl.count_shingle_hits(chs_clean) >= 4:
            dropped_spans["base_excluded_shingle"] += 1
            continue

        book_sh = _shingles_for_book(chs_clean, step=4)
        book_sh_step1 = {
            h
            for ch in chs_clean
            for h in extract_shingle_hashes(ch.get("text", ""), step=1)
        }
        if sum(1 for h in book_sh_step1 if h in c150_shingles_all) >= 4:
            dropped_spans["overlap_complete_150_24gram"] += 1
            continue
        if sum(1 for h in book_sh_step1 if h in comp_seen_shingles) >= 4:
            dropped_spans["overlap_complete_v2_24gram"] += 1
            continue
        s_hits = Counter(span_seen_shingles[h] for h in book_sh_step1 if h in span_seen_shingles)
        s_top = s_hits.most_common(1)
        if s_top and s_top[0][1] >= 4:
            dropped_spans["cross_shard_span_24gram"] += 1
            continue

        span_seen_titles.add(nt)
        span_seen_tkeys.add(tk)
        for h in book_sh:
            span_seen_shingles.setdefault(h, nt)

        kept_spans.append(
            {
                "title": nt,
                "author": canon_auth,
                "scrapedAuthor": raw_auth,
                "genre": str(b.get("genre", "")).strip() or "eastern_fantasy",
                "source": str(b.get("source", "")).strip(),
                "totalToc": int(b.get("totalToc", 0)),
                "isFullChapterVerified": True,
                "medianChapterChars": metrics["medianChapterChars"],
                "terminalPunctRate": metrics["terminalPunctRate"],
                "chapters": chs_clean,
            }
        )

    span_stats = {
        "totalBooks": len(kept_spans),
        "totalChapters": sum(len(b["chapters"]) for b in kept_spans),
        "uniqueAuthors": len({b["author"] for b in kept_spans}),
        "genreCounts": dict(sorted(Counter(b["genre"] for b in kept_spans).items())),
        "sourceCounts": dict(sorted(Counter(b["source"] for b in kept_spans).items())),
        "droppedCounts": dict(sorted(dropped_spans.items())),
        "medianBookChapterChars": int(
            statistics.median(b["medianChapterChars"] for b in kept_spans)
        )
        if kept_spans
        else 0,
        "gate1InvariantsPassed": True,
    }
    out_spans = out_dir / "corpus_blind_1000_v2_clean.json"
    _write_json_atomic(out_spans, {"books": kept_spans, "stats": span_stats})

    manifest = {
        "blind_1000_v2_clean_books": len(kept_spans),
        "blind_1000_v2_clean_chapters": span_stats["totalChapters"],
        "existing_clean_input": len(existing_spans),
        "new_span_shards_input": len(new_spans),
        "complete_150_clean_retained": len(kept_c150_clean),
        "complete_v2_extra_books": len(kept_comp_extra),
        "complete_v2_extra_medium": sum(1 for b in kept_comp_extra if b["lengthBucket"] == "medium"),
        "complete_v2_extra_epic": sum(1 for b in kept_comp_extra if b["lengthBucket"] == "epic"),
        "complete_v2_all_clean_books": len(kept_comp_all_clean),
        "complete_v2_all_clean_medium": sum(1 for b in kept_comp_all_clean if b["lengthBucket"] == "medium"),
        "complete_v2_all_clean_epic": sum(1 for b in kept_comp_all_clean if b["lengthBucket"] == "epic"),
        "span_shard_files": [str(p) for p in span_shard_paths],
        "complete_shard_files": [str(p) for p in comp_shard_paths],
        "dropped_spans": dict(sorted(dropped_spans.items())),
        "dropped_c150": dict(sorted(dropped_c150.items())),
        "dropped_complete_extra": dict(sorted(dropped_comp_extra.items())),
        "span_source_counts": span_stats["sourceCounts"],
        "span_genre_counts": span_stats["genreCounts"],
        "complete_all_source_counts": dict(sorted(Counter(b["source"] for b in kept_comp_all_clean).items())),
        "out_spans": str(out_spans),
        "out_complete_extra": str(out_comp_extra),
        "out_complete_all_clean": str(out_comp_all),
        "elapsed_seconds": round(time.monotonic() - t0, 2),
    }
    _write_json_atomic(out_dir / "merge_manifest.json", manifest)
    print("MERGE_V2_DONE:", json.dumps(manifest, ensure_ascii=False), flush=True)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Sharded live crawler, Gate-1 validator & merger for Blind-1000 v2."
    )
    parser.add_argument(
        "--mode",
        required=True,
        choices=("prep", "spans", "complete", "merge"),
    )
    parser.add_argument("--cache-dir", default=str(DEFAULT_CACHE_DIR))
    parser.add_argument("--out-dir", default=str(DEFAULT_V2_DIR))
    parser.add_argument("--out", default=None)
    parser.add_argument("--shard-index", type=int, default=0)
    parser.add_argument("--num-shards", type=int, default=4)
    parser.add_argument("--target-books", type=int, default=210)
    parser.add_argument("--target-medium", type=int, default=35)
    parser.add_argument("--target-epic", type=int, default=10)
    parser.add_argument("--medium-min", type=int, default=60)
    parser.add_argument("--medium-max", type=int, default=400)
    parser.add_argument("--epic-max", type=int, default=1500)
    parser.add_argument("--min-coverage", type=float, default=0.92)
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--workers", type=int, default=5)
    parser.add_argument("--chapter-workers", type=int, default=4)
    parser.add_argument("--max-per-host", type=int, default=4)
    parser.add_argument("--max-minutes", type=float, default=90.0)
    parser.add_argument("--pages-per-cat", type=int, default=45)
    parser.add_argument("--max-per-author", type=int, default=2)
    parser.add_argument("--span-shards", nargs="+", default=None)
    parser.add_argument("--complete-shards", nargs="+", default=None)
    args = parser.parse_args()

    if not AUTHOR_ALIASES_PATH.is_file():
        raise FileNotFoundError(f"Missing author_aliases.json at {AUTHOR_ALIASES_PATH}")

    if args.mode == "prep":
        run_prep_mode(args)
    elif args.mode == "spans":
        if not args.out:
            args.out = str(Path(args.out_dir) / f"spans_shard_{args.shard_index}.jsonl")
        run_spans_mode(args)
    elif args.mode == "complete":
        if not args.out:
            args.out = str(Path(args.out_dir) / f"complete_shard_{args.shard_index}.jsonl")
        run_complete_mode(args)
    elif args.mode == "merge":
        run_merge_mode(args)


if __name__ == "__main__":
    main()
