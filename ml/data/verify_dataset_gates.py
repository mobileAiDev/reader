#!/usr/bin/env python3
"""Standalone fail-loud Gate 1-3 verifier for cleaned V9 datasets.

Enforces:
  - Gate 1: Frozen-set zero title/text-shingle isolation, zero Train/Val book/author
            overlap, zero __anon_/empty/author==title, zero quarantined books/chapters,
            zero duplicate-book pairs, 100% pure-blood WHOLE_FOREIGN_SAME_AUTHOR, and
            100% teacher_soft_labels alignment (>= 1,000).
  - Gate 2: Zero Tier-1 regex hits (r01-r15) in ANY field (paragraphs, anchor_texts,
            prev_tail, next_head), plus calibrated Full-27 & Char/WM-14 surface
            classifier ROC-AUC caps across CLEAN vs WHOLE_FOREIGN / MID_SPLICE / VIP_SOUP.
  - Gate 3: 7B teacher reverse health check against exonerated_hard_positives whitelist
            + POV vs Foreign G_book AUC >= 0.780 & Coherent vs VIP_SOUP (-r_sink) >= 0.995.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import json
import math
from pathlib import Path
import re
import sys
from typing import Any, Sequence

import numpy as np
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import roc_auc_score
from sklearn.model_selection import GroupKFold
from sklearn.pipeline import make_pipeline
from sklearn.preprocessing import StandardScaler

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.data.clean_dataset_surgical import (  # noqa: E402
    B256_APPEAL_INLINE_RE,
    B256_APPEAL_LINE_RE,
    DEFAULT_ALIASES_PATH,
    DEFAULT_BGE_DIR,
    DEFAULT_RAW_DIR,
    DEFAULT_V6_DIR,
    R06_FAST_TRIGGER_RE,
    TIER1_REGEX_RULES,
    _best_chapters,
    build_source_book_index,
    canonicalize_author_name,
    clean_line_tier1,
    clean_multiline_text,
    normalize_title,
)
from ml.train.train_student import (  # noqa: E402
    build_student_config,
    load_jsonl_records,
    load_teacher_soft_labels,
    verify_audit_manifest,
)

# ---------------------------------------------------------------------------
# Gate 2A: Unified Tier-1 Watermark Patterns
# ---------------------------------------------------------------------------

GATE2_WATERMARK_RULES: list[tuple[str, re.Pattern[str]]] = [
    (name, pat) for name, pat, _rep in TIER1_REGEX_RULES
] + [
    ("b256_appeal_line", B256_APPEAL_LINE_RE),
    ("b256_appeal_inline", B256_APPEAL_INLINE_RE),
]

# ---------------------------------------------------------------------------
# Gate 2B/2C: Exact 27 Non-Content Surface Features & Char/WM-14 Subset
# ---------------------------------------------------------------------------

RE_ASCII_LATIN = re.compile(r"[A-Za-z]")
RE_DIGIT = re.compile(r"[0-9]")
RE_CJK = re.compile(r"[\u4e00-\u9fff]")
RE_BRACKET_ASCII = re.compile(r"[\(\)\[\]<>]")
RE_BRACKET_CJK = re.compile(r"[（）【】《》〔〕「」『』]")
RE_BRACKET_PAREN_ONLY = re.compile(r"[\(\)（）【】]")
RE_PUNCT_CJK = re.compile(r"[，。！？；：、…—·“”‘’]")
RE_PUNCT_ASCII = re.compile(r"[,.\!\?;:'\"`]")
RE_CONSEC_PUNCT = re.compile(r"(?:[、，,。\.!\?！？…—\-~·\*_=]{2,})")
RE_SPECIAL_SYM = re.compile(
    r"[^A-Za-z0-9\u4e00-\u9fff\s，。！？；：、…—·“”‘’（）【】《》〔〕「」『』\(\)\[\]<>,.\!\?;:'\"`]"
)
RE_TERM_END = re.compile(r"[。！？…”」』\"'）\)~—…!?.]$")
RE_DUNHAO_RUN = re.compile(r"、{3,}")
RE_ELLIPSIS_ASCII = re.compile(r"\.{3,}")

FEAT_NAMES = [
    # Group A (0..13): Char / punctuation / watermark stats (no length/count)
    "punct_cjk_ratio",
    "punct_ascii_ratio",
    "bracket_paren_ratio",
    "bracket_ascii_ratio",
    "bracket_cjk_ratio",
    "ascii_latin_ratio",
    "digit_ratio",
    "special_sym_ratio",
    "consec_punct_ratio",
    "dunhao_run_flag",
    "ascii_ellipsis_flag",
    "cjk_ratio",
    "space_ratio",
    "non_term_end_frac",
    # Group B (14..26): Structural paragraph count & length stats
    "para_count",
    "total_chars",
    "mean_para_len",
    "std_para_len",
    "cv_para_len",
    "min_para_len",
    "max_para_len",
    "first_para_len",
    "last_para_len",
    "first_to_mean_ratio",
    "last_to_mean_ratio",
    "short_para_frac_lt15",
    "short_para_frac_lt30",
]
CHAR_WM_14_IDX = list(range(14))
FULL_27_IDX = list(range(27))


def extract_surface_features(paras: Sequence[str]) -> list[float]:
    n = len(paras)
    lens = [len(p) for p in paras]
    tot = sum(lens)
    denom = max(1, tot)
    joined = "\n".join(paras)

    n_p_cjk = len(RE_PUNCT_CJK.findall(joined))
    n_p_asc = len(RE_PUNCT_ASCII.findall(joined))
    n_br_p = len(RE_BRACKET_PAREN_ONLY.findall(joined))
    n_br_a = len(RE_BRACKET_ASCII.findall(joined))
    n_br_c = len(RE_BRACKET_CJK.findall(joined))
    n_lat = len(RE_ASCII_LATIN.findall(joined))
    n_dig = len(RE_DIGIT.findall(joined))
    n_spc_sym = len(RE_SPECIAL_SYM.findall(joined))
    n_consec = sum(len(m.group(0)) for m in RE_CONSEC_PUNCT.finditer(joined))
    f_dunhao = 1.0 if RE_DUNHAO_RUN.search(joined) else 0.0
    f_ellip = 1.0 if RE_ELLIPSIS_ASCII.search(joined) else 0.0
    n_cjk = len(RE_CJK.findall(joined))
    n_ws = sum(p.count(" ") + p.count("\t") for p in paras)
    non_term = sum(1 for p in paras if p and not RE_TERM_END.search(p.strip())) / max(1, n)

    mean_l = tot / max(1, n)
    std_l = float(np.std(lens)) if n > 0 else 0.0
    cv_l = std_l / max(1.0, mean_l)
    min_l = float(min(lens)) if lens else 0.0
    max_l = float(max(lens)) if lens else 0.0
    first_l = float(lens[0]) if lens else 0.0
    last_l = float(lens[-1]) if lens else 0.0
    short15 = sum(1 for l in lens if l < 15) / max(1, n)
    short30 = sum(1 for l in lens if l < 30) / max(1, n)

    return [
        n_p_cjk / denom,
        n_p_asc / denom,
        n_br_p / denom,
        n_br_a / denom,
        n_br_c / denom,
        n_lat / denom,
        n_dig / denom,
        n_spc_sym / denom,
        n_consec / denom,
        f_dunhao,
        f_ellip,
        n_cjk / denom,
        n_ws / denom,
        non_term,
        float(n),
        float(tot),
        mean_l,
        std_l,
        cv_l,
        min_l,
        max_l,
        first_l,
        last_l,
        first_l / max(1.0, mean_l),
        last_l / max(1.0, mean_l),
        short15,
        short30,
    ]


# ---------------------------------------------------------------------------
# Frozen-set text-shingle builder (strictly read-only isolation verification)
# ---------------------------------------------------------------------------

def _compact_chars(text: str) -> str:
    return re.sub(r"[^\u4e00-\u9fffA-Za-z0-9]+", "", text)


def _shingles_15(text: str, step: int = 1) -> list[str]:
    c = _compact_chars(text)
    if len(c) < 15:
        return []
    return [
        c[i : i + 15]
        for i in range(0, len(c) - 14, step)
        if len(set(c[i : i + 15])) >= 6
    ]


STUB_BOILERPLATE_RE = re.compile(
    r"(?:章节内容正在手打中|正在加载章节内容中|当前章节内容未加载|本章节转码失败|请尝试切换其他线路阅读)"
)


def load_frozen_sets_for_gate1(
    bge_dir: Path,
    v6_dir: Path,
) -> tuple[dict[str, set[str]], dict[str, set[str]]]:
    """Return (frozen_titles_by_set, shingle_15_to_set_names) across all 4 frozen eval sets."""
    titles_by_set: dict[str, set[str]] = {}
    shingle_to_sets: dict[str, set[str]] = defaultdict(set)

    def _ingest_text(set_name: str, text: str) -> None:
        for sh in _shingles_15(text, step=5):
            shingle_to_sets[sh].add(set_name)

    for fname in ("corpus_holdout_100.json", "corpus_widespan_40.json"):
        p = bge_dir / fname
        data = json.loads(p.read_text(encoding="utf-8"))
        tset: set[str] = set()
        for b in data.get("books", []):
            nt = normalize_title(b.get("title") or b.get("bookName") or "")
            if nt:
                tset.add(nt)
            for key in ("chapters", "rawFront", "anchors", "tail", "altChapters"):
                for ch in b.get(key, []):
                    _ingest_text(fname, ch.get("text", ""))
        titles_by_set[fname] = tset

    kw_path = v6_dir / "kouwen_real_full_tail.json"
    kw_data = json.loads(kw_path.read_text(encoding="utf-8"))
    titles_by_set[kw_path.name] = {normalize_title(kw_data.get("title", ""))} - {""}
    for ch in kw_data.get("chapters", []):
        _ingest_text(kw_path.name, ch.get("text", ""))

    rp_path = v6_dir / "real_pirate_samples.json"
    rp_data = json.loads(rp_path.read_text(encoding="utf-8"))
    rp_titles: set[str] = set()
    for k in ("controls", "livePirateBooks"):
        for b in rp_data.get(k, []):
            nt = normalize_title(b.get("bookName") or b.get("title") or "")
            if nt:
                rp_titles.add(nt)
            for ch in b.get("chapters", []):
                _ingest_text(rp_path.name, ch.get("text", ""))
    titles_by_set[rp_path.name] = rp_titles

    return titles_by_set, shingle_to_sets


# ---------------------------------------------------------------------------
# Gate 1
# ---------------------------------------------------------------------------

def run_gate1(
    data_dir: Path,
    train_recs: list[dict[str, Any]],
    val_recs: list[dict[str, Any]],
    teacher_map: dict[str, dict[str, Any]],
    aliases_cfg: dict[str, Any],
    raw_dir: Path,
    bge_dir: Path,
    v6_dir: Path,
) -> dict[str, Any]:
    failures: list[str] = []

    # 1.1 Frozen title & 15-char shingle isolation
    frozen_titles, frozen_shingles = load_frozen_sets_for_gate1(bge_dir, v6_dir)
    all_recs = [("train", r) for r in train_recs] + [("val", r) for r in val_recs]

    for split_name, r in all_recs:
        nt = normalize_title(r["book_title"])
        for fname, ftitles in frozen_titles.items():
            if nt in ftitles:
                failures.append(f"Frozen title overlap ({fname}): {split_name}:{r['sample_id']} title={r['book_title']!r}")

    shingle_hits = 0
    text_hit_cache: dict[str, dict[str, set[str]]] = {}
    for split_name, r in all_recs:
        hit_sets: dict[str, set[str]] = defaultdict(set)
        is_stub = str(r["archetype"]) == "NON_STORY_AND_STUB"
        for text in list(r["paragraphs"]) + list(r["anchor_texts"]):
            if is_stub and STUB_BOILERPLATE_RE.search(text):
                continue
            cached = text_hit_cache.get(text)
            if cached is None:
                cached_hits: dict[str, set[str]] = {}
                c = _compact_chars(text)
                for i in range(max(0, len(c) - 14)):
                    sh = c[i : i + 15]
                    sets_for_sh = frozen_shingles.get(sh)
                    if sets_for_sh:
                        for sname in sets_for_sh:
                            cached_hits.setdefault(sname, set()).add(sh)
                text_hit_cache[text] = cached_hits
                cached = cached_hits
            for sname, sh_set in cached.items():
                hit_sets[sname] |= sh_set
        bad_sets = {k: len(v) for k, v in hit_sets.items() if len(v) >= 3}
        if bad_sets:
            shingle_hits += 1
            if shingle_hits <= 10:
                failures.append(
                    f"Frozen 15-char shingle overlap >=3: {split_name}:{r['sample_id']} book={r['book_title']} hits={bad_sets}"
                )

    # 1.2 Train vs Val disjointness (book_id, norm_title, author_id, canonical author)
    tr_books = {int(r["book_id"]) for r in train_recs}
    va_books = {int(r["book_id"]) for r in val_recs}
    if tr_books & va_books:
        failures.append(f"Train/Val book_id overlap: {sorted(tr_books & va_books)}")

    tr_titles = {normalize_title(r["book_title"]) for r in train_recs}
    va_titles = {normalize_title(r["book_title"]) for r in val_recs}
    if tr_titles & va_titles:
        failures.append(f"Train/Val title overlap: {sorted(tr_titles & va_titles)}")

    tr_auth_ids = {int(r["author_id"]) for r in train_recs}
    va_auth_ids = {int(r["author_id"]) for r in val_recs}
    if tr_auth_ids & va_auth_ids:
        failures.append(f"Train/Val author_id overlap: {sorted(tr_auth_ids & va_auth_ids)}")

    # 1.3 Audit manifest & canonical author checks (zero __anon_, empty, author == title)
    manifest_path = data_dir / "audit_manifest.jsonl"
    book_canon_auth: dict[int, str] = {}
    train_by_id_g1 = {str(r["sample_id"]): r for r in train_recs}
    val_by_id_g1 = {str(r["sample_id"]): r for r in val_recs}
    teacher_gate3_checked = 0
    if manifest_path.is_file():
        verify_audit_manifest(manifest_path, train_recs, val_recs)
        for ln in manifest_path.open("r", encoding="utf-8"):
            if not ln.strip():
                continue
            m = json.loads(ln)
            if m.get("record_type") == "book" and m.get("verdict") == "PASS":
                bid = int(m["book_id"])
                ta = canonicalize_author_name(m.get("true_author", ""), aliases_cfg)
                nt = normalize_title(m.get("title", ""))
                if not ta or "__anon_" in ta or ta == nt:
                    failures.append(f"Invalid canonical author in manifest book {bid}: {ta!r} (title={nt!r})")
                book_canon_auth[bid] = ta
            elif m.get("record_type") == "teacher_gate3":
                sid = str(m["sample_id"])
                if sid in train_by_id_g1:
                    teacher_gate3_checked += 1
                    tr_rec = train_by_id_g1[sid]
                    if int(m["book_id"]) != int(tr_rec["book_id"]):
                        failures.append(
                            f"Manifest teacher_gate3 book_id mismatch for {sid}: "
                            f"manifest={m['book_id']} != train={tr_rec['book_id']}"
                        )
                    if "title" in m and normalize_title(m["title"]) != normalize_title(tr_rec["book_title"]):
                        failures.append(
                            f"Manifest teacher_gate3 title mismatch for {sid}: "
                            f"manifest={m['title']!r} != train={tr_rec['book_title']!r}"
                        )
                elif sid in val_by_id_g1:
                    teacher_gate3_checked += 1
                    va_rec = val_by_id_g1[sid]
                    if int(m["book_id"]) != int(va_rec["book_id"]):
                        failures.append(
                            f"Manifest teacher_gate3 book_id mismatch for {sid}: "
                            f"manifest={m['book_id']} != val={va_rec['book_id']}"
                        )
        tr_canon = {book_canon_auth[b] for b in tr_books if b in book_canon_auth}
        va_canon = {book_canon_auth[b] for b in va_books if b in book_canon_auth}
        if tr_canon & va_canon:
            failures.append(f"Train/Val canonical author overlap: {sorted(tr_canon & va_canon)}")
    else:
        failures.append(f"Missing audit_manifest.jsonl at {manifest_path}")

    # 1.4 Quarantined whole books, quarantined chapters, duplicate pairs, explicit teacher IDs
    q_whole_ids = {int(q["book_id"]) for q in aliases_cfg["quarantined_whole_books"]}
    q_ch_map = {int(q["book_id"]): set(int(p) for p in q["positions"]) for q in aliases_cfg["quarantined_chapters"]}
    explicit_q_ids = set(aliases_cfg["explicit_quarantine_teacher_ids"])

    # Quarantine chapter patterns (anchored safely so no prose FPs)
    q_literal_patterns: list[tuple[int | None, str]] = [
        (None, "此为防盗章"),
        (8, "木挽心"),
        (8, "凤驰云"),
        (None, "扬州欢迎尔"),
        (157, "钟瑞峰"),
        (157, "后头有雷子"),
        (157, "众生繁华"),
        (157, "纪嫣然"),
        (157, "叶慎宽"),
        (None, "月初求月票 新的一周"),
        (295, "纪凡本尊的甘露经"),
        (None, "二舅身体总是发烧"),
        (None, "你妈比你结婚了没"),
        (None, "半夜酒醒说海瑞"),
        (None, "透视现实和剖析人性不是科幻小说的任务"),
        (None, "金宇澄谨白"),
        (None, "独家番外夫妻相性X问"),
        (None, "外传1 柯父"),
        (None, "外传2 楚玉嫣"),
        (None, "外传3 鹦鹉与皮冻"),
        (None, "龙入行写书五年"),
        (None, "龙今天求打赏"),
        (244, "柳钧"),
        (244, "余珊珊"),
        (None, "CS-gunner"),
    ]

    # Source-book index for donor/chapter tracing
    books, _anc_map, para_map, _tail_map, _head_map, _sent_map = build_source_book_index(
        raw_dir=raw_dir, bge_dir=bge_dir, v6_dir=v6_dir
    )
    # Build quarantined chapter unique-paragraph index (excluding paragraphs appearing in >1 clean chapter)
    q_ch_unique_paras: dict[str, tuple[int, int]] = {}
    for qbid, pos_set in q_ch_map.items():
        for pos in pos_set:
            for p in books[qbid].chapters[pos]["paragraphs"]:
                occ = set(para_map.get(p, []))
                if len(occ) == 1 and len(p) >= 20:
                    q_ch_unique_paras[p] = (qbid, pos)

    # Also build book-level meta lookup (author_id after fixes)
    book_author_id: dict[int, int] = {}
    for _, r in all_recs:
        book_author_id[int(r["book_id"])] = int(r["author_id"])

    wfsa_checked = 0
    wfsa_false = 0
    dup_pair_hits = 0
    q_text_hits = 0

    for split_name, r in all_recs:
        sid = str(r["sample_id"])
        bid = int(r["book_id"])
        arch = str(r["archetype"])

        if sid in explicit_q_ids:
            failures.append(f"explicit_quarantine_teacher_id survived in {split_name}: {sid}")
        if bid in q_whole_ids:
            failures.append(f"Quarantined whole book {bid} survived as host in {split_name}:{sid}")

        # Duplicate pair guard (106<->132, 255<->339)
        if bid in {132, 339}:
            dup_pair_hits += 1

        # Check quarantined patterns & quarantined chapter paragraphs in paragraphs + anchor_texts
        q_para_match_counts: Counter[tuple[int, int]] = Counter()
        for text in list(r["paragraphs"]) + list(r["anchor_texts"]):
            if text in q_ch_unique_paras:
                q_para_match_counts[q_ch_unique_paras[text]] += 1
            for req_bid, pat in q_literal_patterns:
                if (req_bid is None or bid == req_bid) and pat in text:
                    q_text_hits += 1
                    if q_text_hits <= 10:
                        failures.append(f"Quarantined pattern {pat!r} in {split_name}:{sid} (book={bid})")
        for (qb, qp), cnt in q_para_match_counts.items():
            if cnt >= 2:
                q_text_hits += 1
                if q_text_hits <= 10:
                    failures.append(f"Quarantined chapter text hit ({qb}, pos={qp}, paras={cnt}) in {split_name}:{sid}")

        if arch == "NON_STORY_AND_STUB" and int(r["chapter_label"]) == 1:
            failures.append(f"NON_STORY_AND_STUB poisoned as chapter_label=1 in {split_name}:{sid}")
        if int(r["chapter_label"]) == 1 and not arch.startswith("WHOLE_FOREIGN_"):
            failures.append(f"Non-WHOLE_FOREIGN archetype {arch!r} in chapter_label=1 in {split_name}:{sid}")

        # Check WHOLE_FOREIGN_SAME_AUTHOR pure-blood donor invariant
        if arch == "WHOLE_FOREIGN_SAME_AUTHOR":
            wfsa_checked += 1
            donor_hits = _best_chapters(r["paragraphs"], para_map, exclude_bid=bid)
            if not donor_hits:
                donor_hits = _best_chapters(r["paragraphs"], para_map)
            if not donor_hits:
                failures.append(f"Unmatched WFSA donor in {split_name}:{sid}")
            else:
                # Twin books (e.g. 255<->339) can tie on short slices; resolve to non-quarantined twin when present
                non_q = [h for h in donor_hits if h[0] not in q_whole_ids]
                if not non_q:
                    failures.append(f"WFSA quarantined donor book {donor_hits[0][0]} in {split_name}:{sid}")
                else:
                    dbid = non_q[0][0]
                    if dbid == bid:
                        failures.append(f"WFSA self-book collision in {split_name}:{sid} (bid={bid})")
                    else:
                        ha = book_author_id[bid]
                        if not any(book_author_id.get(b2, -999) == ha for (b2, _) in non_q):
                            da = book_author_id.get(dbid, -999)
                            wfsa_false += 1
                            if wfsa_false <= 10:
                                failures.append(
                                    f"False WFSA in {split_name}:{sid}: host_book={bid}(auth={ha}) vs donor_book={dbid}(auth={da})"
                                )

    if dup_pair_hits > 0:
        failures.append(f"Duplicate-book pair records survived: {dup_pair_hits}")

    # 1.5 Teacher soft-label alignment check (100% matched, >= 1000)
    raw_teacher_lines = [
        json.loads(ln)
        for ln in (data_dir / "teacher_soft_labels.jsonl").open("r", encoding="utf-8")
        if ln.strip()
    ]
    if len(raw_teacher_lines) != len(teacher_map):
        failures.append(
            f"Teacher soft labels match mismatch: file_lines={len(raw_teacher_lines)} vs train_matched={len(teacher_map)}"
        )
    if len(teacher_map) < 1000:
        failures.append(f"Teacher soft labels count {len(teacher_map)} < 1,000")

    train_by_id = {r["sample_id"]: r for r in train_recs}
    for t_raw in raw_teacher_lines:
        sid = str(t_raw["sample_id"])
        if sid in explicit_q_ids:
            failures.append(f"explicit_quarantine_teacher_id survived in teacher_soft_labels: {sid}")
        n_p = len(train_by_id[sid]["paragraphs"])
        if int(t_raw.get("num_orig_paras", -1)) != n_p:
            failures.append(f"Teacher num_orig_paras mismatch on {sid}: {t_raw.get('num_orig_paras')} != {n_p}")
        kept = [int(i) for i in t_raw["kept_para_indices"]]
        if not kept or any(not (0 <= i < n_p) for i in kept):
            failures.append(f"Teacher invalid kept_para_indices on {sid}: {kept} (n_p={n_p})")
        for cut_k in ("cusum_cut_idx", "min_g_cut_idx"):
            cv = int(t_raw[cut_k])
            if cv != -1 and not (0 <= cv < n_p):
                failures.append(f"Teacher {cut_k}={cv} out of range [0, {n_p}) on {sid}")

    summary = {
        "train_count": len(train_recs),
        "val_count": len(val_recs),
        "train_books": len(tr_books),
        "val_books": len(va_books),
        "teacher_matched": len(teacher_map),
        "teacher_gate3_checked": teacher_gate3_checked,
        "wfsa_checked": wfsa_checked,
        "wfsa_false": wfsa_false,
        "frozen_shingle_hits": shingle_hits,
        "quarantine_text_hits": q_text_hits,
    }
    if failures:
        raise AssertionError(
            f"GATE 1 FAILED ({len(failures)} violations):\n  - " + "\n  - ".join(failures[:25])
        )
    return summary


# ---------------------------------------------------------------------------
# Gate 2
# ---------------------------------------------------------------------------

def _eval_surface_pair(
    name: str,
    X_tr: np.ndarray,
    y_tr: np.ndarray,
    b_tr: np.ndarray,
    X_va: np.ndarray,
    y_va: np.ndarray,
    feat_idx: list[int],
) -> dict[str, Any]:
    Xt = X_tr[:, feat_idx]
    Xv = X_va[:, feat_idx]
    gkf = GroupKFold(n_splits=5)
    oof = np.zeros(len(y_tr))
    for ti, vi in gkf.split(Xt, y_tr, groups=b_tr):
        clf = make_pipeline(StandardScaler(), LogisticRegression(max_iter=1000))
        clf.fit(Xt[ti], y_tr[ti])
        oof[vi] = clf.predict_proba(Xt[vi])[:, 1]
    full = make_pipeline(StandardScaler(), LogisticRegression(max_iter=1000))
    full.fit(Xt, y_tr)
    va_prob = full.predict_proba(Xv)[:, 1]
    cv_auc = float(roc_auc_score(y_tr, oof))
    va_auc = float(roc_auc_score(y_va, va_prob))

    coefs = full.named_steps["logisticregression"].coef_[0]
    top_feats: list[tuple[str, float, float]] = []
    for k, fi in enumerate(feat_idx):
        try:
            u_auc = float(roc_auc_score(y_va, Xv[:, k]))
        except ValueError:
            u_auc = 0.5
        top_feats.append((FEAT_NAMES[fi], float(coefs[k]), u_auc))
    top_feats.sort(key=lambda t: (-max(t[2], 1.0 - t[2]), -abs(t[1])))

    return {
        "name": name,
        "group_cv_auc": cv_auc,
        "train_val_auc": va_auc,
        "top_features": top_feats[:5],
    }


FAST_WM_PRE_RE = re.compile(
    r"(?i)ctrl|zj_bktj|readx|猫扑|首发|子午|书屋|w\s*/\s*w|81zw|258zw|biquge|wxscs|2kk|kk169|sangshixs|xbotaodz|luoxia|weilishi|ziwu|"
    r"中文网|纯文字|看最新|思路客|顶点|网址|https?:|(?:\.|。|．)\s*(?:com|net|org|la|cc|info|ｃｏｍ|ｎｅｔ|ｏｒｇ)|"
    r"最快更新|为了方便|欢迎广大|书客居|武动|如欲知|更新最快|求收藏|求推荐|求月票|老鱼|正文如下|新的一天|新书期急需点击|"
    r"更\s*[\]］】]\s*新|全\s*[\]］】]\s*文|<|\?br>|netbsp|&nbsp|bkid=|tagshow|未完待续|本章完|\(\s*\)|"
    r"选\s*\d+\s*最多|得票最多|[\ufeff\u200b-\u200f\u202a-\u202e\u00ad\ufffe\ue000-\uf8ff∵∴『〖]|全部章节"
)


def _find_tier1_watermark_hits(
    splits: Sequence[tuple[str, Sequence[dict[str, Any]]]],
) -> tuple[Counter[str], list[str]]:
    tier1_hits: Counter[str] = Counter()
    tier1_examples: list[str] = []
    for split_name, recs in splits:
        for r in recs:
            sid = str(r["sample_id"])
            ch_lbl = int(r["chapter_label"])
            for field in ("paragraphs", "anchor_texts", "prev_tail", "next_head"):
                vals = r[field] if isinstance(r[field], list) else ([r[field]] if r[field] else [])
                for val in vals:
                    if not FAST_WM_PRE_RE.search(val):
                        continue
                    for ln in val.splitlines():
                        if not FAST_WM_PRE_RE.search(ln):
                            continue
                        for rname, rpat in GATE2_WATERMARK_RULES:
                            if rname == "r06_obf_urls_sites" and not R06_FAST_TRIGGER_RE.search(ln):
                                continue
                            if field == "paragraphs" and ch_lbl == 4 and rname.startswith("b256_appeal_"):
                                continue
                            m = rpat.search(ln)
                            if m:
                                tier1_hits[f"{split_name}:{field}:{rname}"] += 1
                                if len(tier1_examples) < 15:
                                    tier1_examples.append(
                                        f"{split_name}:{sid}:{field}:{rname} -> {m.group(0)!r} in {ln[:80]!r}"
                                    )
    return tier1_hits, tier1_examples


def _find_contiguous_slice(orig_paras: list[str], clean_paras: list[str]) -> tuple[int, int] | None:
    n_c = len(clean_paras)
    n_o = len(orig_paras)
    if n_c <= n_o:
        for s in range(0, n_o - n_c + 1):
            if orig_paras[s : s + n_c] == clean_paras:
                return s, s + n_c
    if n_c >= 2 and (n_c - 1) <= n_o and orig_paras[: n_c - 1] == clean_paras[1:]:
        return 0, n_c - 1
    return None


def verify_clean_contiguous_boundaries(
    raw_dir: Path,
    train_recs: Sequence[dict[str, Any]],
    val_recs: Sequence[dict[str, Any]],
) -> dict[str, Any]:
    """Verify 0.0% stale surgical boundaries on CLEAN_CONTIGUOUS across train & val."""
    checked = 0
    sliced_checked = 0
    stale_failures: list[str] = []

    for split_name, clean_recs in (("train", train_recs), ("val", val_recs)):
        cc_clean = [r for r in clean_recs if str(r["archetype"]) == "CLEAN_CONTIGUOUS"]
        wanted_ids = {str(r["sample_id"]) for r in cc_clean}
        raw_by_id: dict[str, dict[str, Any]] = {}
        with (raw_dir / f"{split_name}.jsonl").open("r", encoding="utf-8") as f:
            for ln in f:
                if not ln.strip():
                    continue
                raw_r = json.loads(ln)
                sid = str(raw_r["sample_id"])
                if sid in wanted_ids:
                    raw_by_id[sid] = raw_r

        for r in cc_clean:
            sid = str(r["sample_id"])
            raw_r = raw_by_id.get(sid)
            if raw_r is None:
                stale_failures.append(f"Missing raw record for {split_name}:{sid}")
                continue
            checked += 1
            is_b256 = int(raw_r["book_id"]) == 256
            allow_para_appeal = int(raw_r["chapter_label"]) != 4
            orig_paras = [
                clean_line_tier1(
                    p,
                    is_b256=is_b256,
                    is_leading_pos=(idx < 3),
                    allow_appeal_strip=allow_para_appeal,
                )
                for idx, p in enumerate(raw_r["paragraphs"])
            ]
            orig_paras = [p for p in orig_paras if p != ""]
            old_prev = clean_multiline_text(raw_r.get("prev_tail") or "", is_b256=is_b256)
            old_next = clean_multiline_text(raw_r.get("next_head") or "", is_b256=is_b256)

            clean_paras = list(r["paragraphs"])
            span = _find_contiguous_slice(orig_paras, clean_paras)
            if span is None:
                stale_failures.append(f"Slice alignment failed for {split_name}:{sid}")
                continue
            start, end = span
            orig_len = len(orig_paras)
            if start > 0 or end < orig_len:
                sliced_checked += 1

            cur_prev = r.get("prev_tail") or ""
            cur_next = r.get("next_head") or ""
            if start > 0 and old_prev:
                exp_prev = (old_prev + "\n" + "\n".join(orig_paras[:start]))[-520:]
                if cur_prev != exp_prev:
                    stale_failures.append(
                        f"Stale prev_tail boundary on {split_name}:{sid} (start={start}): "
                        f"got={cur_prev[-60:]!r} expected={exp_prev[-60:]!r}"
                    )
            elif cur_prev != old_prev:
                stale_failures.append(
                    f"Unexpected prev_tail modification on {split_name}:{sid} (start={start})"
                )

            if end < orig_len and old_next:
                exp_next = ("\n".join(orig_paras[end:]) + "\n" + old_next)[:520]
                if cur_next != exp_next:
                    stale_failures.append(
                        f"Stale next_head boundary on {split_name}:{sid} (end={end}/{orig_len}): "
                        f"got={cur_next[:60]!r} expected={exp_next[:60]!r}"
                    )
            elif cur_next != old_next:
                stale_failures.append(
                    f"Unexpected next_head modification on {split_name}:{sid} (end={end}/{orig_len})"
                )

    if stale_failures:
        raise AssertionError(
            f"CLEAN_CONTIGUOUS STALE BOUNDARY CHECK FAILED ({len(stale_failures)} violations):\n  - "
            + "\n  - ".join(stale_failures[:20])
        )
    return {
        "checked_clean_contiguous": checked,
        "sliced_checked": sliced_checked,
        "stale_boundaries": 0,
        "stale_rate": 0.0,
    }


def verify_val_full_chapter(
    data_dir: Path,
    cfg: Any,
    val_recs: Sequence[dict[str, Any]],
) -> dict[str, Any]:
    """Verify val_full_chapter.jsonl exists, matches val.jsonl IDs, has 0 watermarks, and median >= 30."""
    vf_path = data_dir / "val_full_chapter.jsonl"
    if not vf_path.is_file():
        raise AssertionError(f"Missing required val_full_chapter.jsonl at {vf_path}")
    vf_recs = load_jsonl_records(vf_path, cfg, split_name="val_full_chapter")

    val_ids = {str(r["sample_id"]) for r in val_recs}
    vf_ids = {str(r["sample_id"]) for r in vf_recs}
    if len(vf_recs) != len(val_recs) or vf_ids != val_ids:
        raise AssertionError(
            f"val_full_chapter.jsonl mismatch vs val.jsonl: "
            f"len={len(vf_recs)} vs {len(val_recs)}, "
            f"missing={len(val_ids - vf_ids)}, extra={len(vf_ids - val_ids)}"
        )

    for r in vf_recs:
        arch = str(r["archetype"])
        if arch == "NON_STORY_AND_STUB" and int(r["chapter_label"]) == 1:
            raise AssertionError(f"val_full_chapter has NON_STORY_AND_STUB in chapter_label=1: {r['sample_id']}")
        if int(r["chapter_label"]) == 1 and not arch.startswith("WHOLE_FOREIGN_"):
            raise AssertionError(f"val_full_chapter non-WF in chapter_label=1: {r['sample_id']} ({arch})")

    wm_hits, wm_examples = _find_tier1_watermark_hits([("val_full_chapter", vf_recs)])
    if wm_hits:
        raise AssertionError(
            f"val_full_chapter.jsonl failed Tier-1 watermark check ({sum(wm_hits.values())} hits): "
            f"{dict(wm_hits)} | samples={wm_examples}"
        )

    lens = [len(r["paragraphs"]) for r in vf_recs]
    med_len = float(np.median(lens))
    if med_len < 30.0:
        raise AssertionError(
            f"val_full_chapter.jsonl median paragraphs {med_len:.1f} < 30.0"
        )
    return {
        "count": len(vf_recs),
        "tier1_hits": 0,
        "median_paras": med_len,
        "ge_25_frac": sum(l >= 25 for l in lens) / len(lens),
        "ge_30_frac": sum(l >= 30 for l in lens) / len(lens),
    }


def run_gate2(
    train_recs: list[dict[str, Any]],
    val_recs: list[dict[str, Any]],
) -> dict[str, Any]:
    failures: list[str] = []

    # 2A: Zero Tier-1 regex hits in ANY field of train & val
    tier1_hits, tier1_examples = _find_tier1_watermark_hits([("train", train_recs), ("val", val_recs)])
    if tier1_hits:
        failures.append(
            f"Gate 2A failed with {sum(tier1_hits.values())} Tier-1 hits: {dict(tier1_hits)} | samples={tier1_examples}"
        )

    # Extract surface features
    X_tr = np.array([extract_surface_features(r["paragraphs"]) for r in train_recs], dtype=np.float64)
    y_tr = np.array([int(r["chapter_label"]) for r in train_recs])
    a_tr = np.array([str(r["archetype"]) for r in train_recs])
    b_tr = np.array([int(r["book_id"]) for r in train_recs])

    X_va = np.array([extract_surface_features(r["paragraphs"]) for r in val_recs], dtype=np.float64)
    y_va = np.array([int(r["chapter_label"]) for r in val_recs])
    a_va = np.array([str(r["archetype"]) for r in val_recs])

    checks = [
        ("CLEAN vs WHOLE_FOREIGN (Full-27)", lambda a: np.char.startswith(a, "WHOLE_FOREIGN"), FULL_27_IDX, 0.58, True),
        ("CLEAN vs WHOLE_FOREIGN (Char/WM-14)", lambda a: np.char.startswith(a, "WHOLE_FOREIGN"), CHAR_WM_14_IDX, 0.58, True),
        ("CLEAN vs MID_CHAPTER_SPLICE (Full-27)", lambda a: a == "MID_CHAPTER_SPLICE", FULL_27_IDX, 0.72, False),
        ("CLEAN vs MID_CHAPTER_SPLICE (Char/WM-14)", lambda a: a == "MID_CHAPTER_SPLICE", CHAR_WM_14_IDX, 0.68, False),
        ("CLEAN vs VIP_FRAGMENT_SOUP (Full-27)", lambda a: a == "VIP_FRAGMENT_SOUP", FULL_27_IDX, 0.78, False),
        ("CLEAN vs VIP_FRAGMENT_SOUP (Char/WM-14)", lambda a: a == "VIP_FRAGMENT_SOUP", CHAR_WM_14_IDX, 0.72, False),
    ]

    results: list[dict[str, Any]] = []
    for name, pos_fn, fidx, cap, check_group_cv in checks:
        mtr = (y_tr == 0) | pos_fn(a_tr)
        mva = (y_va == 0) | pos_fn(a_va)
        ybt = (y_tr[mtr] != 0).astype(int)
        ybv = (y_va[mva] != 0).astype(int)
        res = _eval_surface_pair(name, X_tr[mtr], ybt, b_tr[mtr], X_va[mva], ybv, fidx)
        res["cap"] = cap
        results.append(res)

        if res["train_val_auc"] > cap:
            failures.append(
                f"{name} Train->Val AUC {res['train_val_auc']:.4f} > {cap:.2f} | top={res['top_features']}"
            )
        if check_group_cv and res["group_cv_auc"] > cap:
            failures.append(
                f"{name} BookGroupCV AUC {res['group_cv_auc']:.4f} > {cap:.2f} | top={res['top_features']}"
            )

    if failures:
        raise AssertionError(
            "GATE 2 FAILED:\n  - " + "\n  - ".join(failures)
        )
    return {"tier1_hits": 0, "surface_checks": results}


# ---------------------------------------------------------------------------
# Gate 3
# ---------------------------------------------------------------------------

def run_gate3(
    data_dir: Path,
    train_recs: list[dict[str, Any]],
    teacher_map: dict[str, dict[str, Any]],
    aliases_cfg: dict[str, Any],
) -> dict[str, Any]:
    exonerated_ids = {
        str(sid)
        for item in aliases_cfg["exonerated_hard_positives"]
        for sid in item.get("sample_ids", [])
    }

    train_by_id = {str(r["sample_id"]): r for r in train_recs}
    flagged_all: list[dict[str, Any]] = []
    unexpected_flagged: list[dict[str, Any]] = []

    def _masked_mean(t_rec: dict[str, Any], key: str) -> float:
        vmask = t_rec["valid_para_mask"]
        vals = [t_rec[key][i] for i, m in enumerate(vmask) if m > 0.5]
        if not vals:
            raise ValueError(f"Zero valid paragraphs in teacher record {key}")
        return float(np.mean(vals))

    by_arch: dict[str, list[dict[str, Any]]] = defaultdict(list)

    for sid, t_rec in teacher_map.items():
        r = train_by_id[sid]
        arch = str(r["archetype"])
        by_arch[arch].append(t_rec)

        if int(r["chapter_label"]) != 0:
            continue

        valid_idx = [i for i, m in enumerate(t_rec["valid_para_mask"]) if m > 0.5]
        if not valid_idx:
            raise ValueError(f"Teacher sample {sid} has 0 valid paragraphs")
        tail_idx = valid_idx[len(valid_idx) // 2 :]

        mean_gb = float(np.mean([t_rec["para_g_book"][i] for i in valid_idx]))
        mean_rb = float(np.mean([t_rec["para_r_book"][i] for i in valid_idx]))
        tail_gl = float(np.mean([t_rec["para_g_local"][i] for i in tail_idx]))
        tail_rs = float(np.mean([t_rec["para_r_sink"][i] for i in tail_idx]))

        cond_a = (mean_gb <= -0.08 and mean_rb <= 0.135) or (mean_rb <= 0.06)
        cond_b = tail_gl <= 0.55
        cond_c = tail_rs >= 0.42

        if cond_a or cond_b or cond_c:
            entry = {
                "sample_id": sid,
                "book_id": int(r["book_id"]),
                "book_title": r["book_title"],
                "archetype": arch,
                "mean_g_book": round(mean_gb, 6),
                "mean_r_book": round(mean_rb, 6),
                "tail_g_local": round(tail_gl, 6),
                "tail_r_sink": round(tail_rs, 6),
                "rules": [
                    name
                    for flag, name in ((cond_a, "A_book_low"), (cond_b, "B_tail_gl_low"), (cond_c, "C_tail_rs_high"))
                    if flag
                ],
                "whitelisted": sid in exonerated_ids,
            }
            flagged_all.append(entry)
            if sid not in exonerated_ids:
                unexpected_flagged.append(entry)

    review_path = data_dir / "quarantine_review.jsonl"
    with review_path.open("w", encoding="utf-8") as f:
        for item in unexpected_flagged:
            f.write(json.dumps(item, ensure_ascii=False) + "\n")

    if unexpected_flagged:
        raise AssertionError(
            f"GATE 3 FAILED: {len(unexpected_flagged)} un-whitelisted label=0 teacher samples flagged "
            f"(written to {review_path}): {[x['sample_id'] for x in unexpected_flagged]}"
        )

    foreign_arches = ("WHOLE_FOREIGN_SAME_AUTHOR", "WHOLE_FOREIGN_SAME_GENRE", "WHOLE_FOREIGN_CROSS_GENRE")
    clean_arches = ("CLEAN_CONTIGUOUS", "CLEAN_POV_CUTAWAY")

    pov_recs = by_arch.get("CLEAN_POV_CUTAWAY", [])
    foreign_recs = [t for a in foreign_arches for t in by_arch.get(a, [])]
    coherent_recs = [t for a in (*clean_arches, *foreign_arches) for t in by_arch.get(a, [])]
    soup_recs = by_arch.get("VIP_FRAGMENT_SOUP", [])

    if not pov_recs or not foreign_recs or not soup_recs:
        raise AssertionError("GATE 3 FAILED: missing required teacher archetypes for AUC computation")

    pov_vs_foreign_gbook_auc = float(
        roc_auc_score(
            [1] * len(pov_recs) + [0] * len(foreign_recs),
            [_masked_mean(t, "para_g_book") for t in pov_recs]
            + [_masked_mean(t, "para_g_book") for t in foreign_recs],
        )
    )
    coherent_vs_soup_rsink_auc = float(
        roc_auc_score(
            [1] * len(coherent_recs) + [0] * len(soup_recs),
            [-_masked_mean(t, "para_r_sink") for t in coherent_recs]
            + [-_masked_mean(t, "para_r_sink") for t in soup_recs],
        )
    )
    coherent_vs_soup_rlocal_auc = float(
        roc_auc_score(
            [1] * len(coherent_recs) + [0] * len(soup_recs),
            [_masked_mean(t, "para_r_local") for t in coherent_recs]
            + [_masked_mean(t, "para_r_local") for t in soup_recs],
        )
    )

    if pov_vs_foreign_gbook_auc < 0.780:
        raise AssertionError(
            f"GATE 3 FAILED: POV vs Foreign G_book AUC {pov_vs_foreign_gbook_auc:.4f} < 0.780"
        )
    if coherent_vs_soup_rsink_auc < 0.995:
        raise AssertionError(
            f"GATE 3 FAILED: Coherent vs VIP_SOUP (-r_sink) AUC {coherent_vs_soup_rsink_auc:.4f} < 0.995"
        )

    return {
        "flagged_total": len(flagged_all),
        "flagged_whitelisted": [x["sample_id"] for x in flagged_all],
        "unexpected_flagged": len(unexpected_flagged),
        "review_path": str(review_path),
        "pov_vs_foreign_gbook_auc": pov_vs_foreign_gbook_auc,
        "coherent_vs_soup_neg_rsink_auc": coherent_vs_soup_rsink_auc,
        "coherent_vs_soup_rlocal_auc": coherent_vs_soup_rlocal_auc,
        "teacher_counts_by_arch": {k: len(v) for k, v in sorted(by_arch.items())},
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Verify V9 dataset Gates 1-3 (fail-loud).")
    parser.add_argument("--data-dir", type=Path, default=REPO_ROOT / "ml/data_cache_clean")
    parser.add_argument("--raw-dir", type=Path, default=DEFAULT_RAW_DIR)
    parser.add_argument("--aliases-path", type=Path, default=DEFAULT_ALIASES_PATH)
    parser.add_argument("--bge-dir", type=Path, default=DEFAULT_BGE_DIR)
    parser.add_argument("--v6-dir", type=Path, default=DEFAULT_V6_DIR)
    parser.add_argument(
        "--skip-raw-slice-diff",
        action="store_true",
        help="Skip comparing sample_ids against legacy raw ml/data_cache/ when verifying freshly rebuilt v3 datasets.",
    )
    args = parser.parse_args()

    cfg = build_student_config(num_adv_books=400, num_adv_genres=16)
    aliases_cfg = json.loads(args.aliases_path.read_text(encoding="utf-8"))

    train_recs = load_jsonl_records(args.data_dir / "train.jsonl", cfg, split_name="train")
    val_recs = load_jsonl_records(args.data_dir / "val.jsonl", cfg, split_name="val")
    teacher_map = load_teacher_soft_labels(
        args.data_dir / "teacher_soft_labels.jsonl",
        train_recs,
        dry_run=False,
        allow_missing_teacher=False,
        min_teacher_samples=1000,
    )

    g1 = run_gate1(
        data_dir=args.data_dir,
        train_recs=train_recs,
        val_recs=val_recs,
        teacher_map=teacher_map,
        aliases_cfg=aliases_cfg,
        raw_dir=args.raw_dir,
        bge_dir=args.bge_dir,
        v6_dir=args.v6_dir,
    )
    print(f"[GATE 1 PASS] {json.dumps(g1, ensure_ascii=False)}", flush=True)

    g2 = run_gate2(train_recs=train_recs, val_recs=val_recs)
    print(f"[GATE 2A PASS] tier1_hits={g2['tier1_hits']}", flush=True)
    for chk in g2["surface_checks"]:
        print(
            f"[GATE 2 PASS] {chk['name']:42s} | BookGroupCV={chk['group_cv_auc']:.4f} | "
            f"Train->Val={chk['train_val_auc']:.4f} (cap <= {chk['cap']:.2f})",
            flush=True,
        )

    g3 = run_gate3(
        data_dir=args.data_dir,
        train_recs=train_recs,
        teacher_map=teacher_map,
        aliases_cfg=aliases_cfg,
    )
    print(
        f"[GATE 3 PASS] flagged={g3['flagged_total']} (100% whitelisted: {g3['flagged_whitelisted']}) | "
        f"POV vs Foreign G_book AUC={g3['pov_vs_foreign_gbook_auc']:.4f} (>= 0.780) | "
        f"Coherent vs VIP_SOUP (-r_sink) AUC={g3['coherent_vs_soup_neg_rsink_auc']:.4f} (>= 0.995) | "
        f"r_local AUC={g3['coherent_vs_soup_rlocal_auc']:.4f}",
        flush=True,
    )
    print(f"Teacher retained counts: {g3['teacher_counts_by_arch']}", flush=True)

    if not args.skip_raw_slice_diff:
        bnd = verify_clean_contiguous_boundaries(
            raw_dir=args.raw_dir,
            train_recs=train_recs,
            val_recs=val_recs,
        )
        print(f"[BOUNDARY CHECK PASS] {json.dumps(bnd, ensure_ascii=False)}", flush=True)
    else:
        print("[BOUNDARY CHECK SKIPPED] Using freshly generated v3 self-aligned samples.", flush=True)

    vf = verify_val_full_chapter(
        data_dir=args.data_dir,
        cfg=cfg,
        val_recs=val_recs,
    )
    print(f"[VAL_FULL_CHAPTER PASS] {json.dumps(vf, ensure_ascii=False)}", flush=True)
    print("\nALL DATASET GATES (1, 2, 3) PASSED CLEANLY!", flush=True)


if __name__ == "__main__":
    main()
