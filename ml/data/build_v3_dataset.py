#!/usr/bin/env python3
"""Build realistic-length, multi-mode VIP soup, Gate 1-3 compliant V9-v3 dataset.

Preserves:
  - Exact 318 train / 55 val PASS book partition & canonical author_id/genre_id from ml/data_cache_clean/
  - All 1,085 verified 7B teacher records verbatim from ml/data_cache_clean/
  - Exact teacher_soft_labels.jsonl and audit_manifest.jsonl

Adds in ml/data_cache_v3/:
  - Realistic long chapters (25% 12-24 paras, 40% 25-55 paras, 35% 56-160+ paras full chapters)
    matched across CLEAN and WHOLE_FOREIGN classes (no length shortcut).
  - Context-aligned sliding windows and consecutive-foreign simulation (~30% of WHOLE_FOREIGN).
  - 4-mode VIP_FRAGMENT_SOUP covering 4-6 donor, 2-3 donor + own sentences (with/without
    stripped sentence punctuation), intra-book scrambled soup, and partial clean-prefix + soup suffix.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import copy
import json
import math
import os
from pathlib import Path
import random
import re
import shutil
import sys
import time
from typing import Any, Sequence

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.data.build_dataset import (  # noqa: E402
    GENRE_LIST,
    CleanBook,
    CleanChapter,
    SplitDonorIndex,
    _build_author_note_paragraphs,
    _build_stub_paragraphs,
    _split_sentences,
    extract_sentences,
)
from ml.data.clean_dataset_surgical import (  # noqa: E402
    DEFAULT_ALIASES_PATH,
    DEFAULT_BGE_DIR,
    DEFAULT_OUT_DIR as DEFAULT_CLEAN_DIR,
    DEFAULT_RAW_DIR,
    DEFAULT_V6_DIR,
    PATTERN_FALLBACK_QUARANTINE,
    SCHEMA_KEYS,
    _sync_desensitized_subset,
    _write_jsonl_atomic,
    build_source_book_index,
    clean_line_tier1,
    clean_multiline_text,
    normalize_title,
)
from ml.data.entity_desensitizer import extract_entities  # noqa: E402
from ml.data.verify_dataset_gates import (  # noqa: E402
    _compact_chars,
    load_frozen_sets_for_gate1,
)

DEFAULT_V3_DIR = REPO_ROOT / "ml/data_cache_v3"

V3_ARCHETYPE_RATIOS = [
    ("CLEAN_CONTIGUOUS", 0.24),
    ("CLEAN_POV_CUTAWAY", 0.15),
    ("WHOLE_FOREIGN_CROSS_GENRE", 0.07),
    ("WHOLE_FOREIGN_SAME_GENRE", 0.11),
    ("WHOLE_FOREIGN_SAME_AUTHOR", 0.08),
    ("MID_CHAPTER_SPLICE", 0.17),
    ("VIP_FRAGMENT_SOUP", 0.12),
    ("NON_STORY_AND_STUB", 0.06),
]

CH_HEAD_RE = re.compile(
    r"^(?:第[零〇一二三四五六七八九十百千万\d]+[章节回卷集部篇]|楔子|序章|引子|尾声|番外)"
)

# Mirror verify_dataset_gates.py literal quarantine patterns so zero chapters trigger Gate 1
EXTRA_QUARANTINE_LITERALS: list[tuple[int | None, str]] = [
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

BENIGN_DIVIDERS = ["* * *", "——————", "…………", "——"]


def _is_quarantined_text(book_id: int, haystack: str) -> bool:
    if PATTERN_FALLBACK_QUARANTINE.search(haystack):
        return True
    for req_bid, pat in EXTRA_QUARANTINE_LITERALS:
        if (req_bid is None or book_id == req_bid) and pat in haystack:
            return True
    return False


def _load_clean_manifest(clean_dir: Path) -> dict[int, dict[str, Any]]:
    manifest_books: dict[int, dict[str, Any]] = {}
    with (clean_dir / "audit_manifest.jsonl").open("r", encoding="utf-8") as f:
        for ln in f:
            if not ln.strip():
                continue
            r = json.loads(ln)
            if r.get("record_type") == "book":
                manifest_books[int(r["book_id"])] = r
    return manifest_books


def _build_verified_clean_books(
    clean_dir: Path,
    raw_dir: Path,
    bge_dir: Path,
    v6_dir: Path,
    aliases_cfg: dict[str, Any],
) -> tuple[list[CleanBook], list[CleanBook], dict[int, dict[str, Any]]]:
    manifest_books = _load_clean_manifest(clean_dir)
    q_whole_ids = {int(q["book_id"]) for q in aliases_cfg["quarantined_whole_books"]}
    q_ch_map = {int(q["book_id"]): set(int(p) for p in q["positions"]) for q in aliases_cfg["quarantined_chapters"]}
    _, frozen_shingles = load_frozen_sets_for_gate1(bge_dir, v6_dir)

    src_books, _, para_map, _, _, _ = build_source_book_index(raw_dir=raw_dir, bge_dir=bge_dir, v6_dir=v6_dir)
    assert len(src_books) == len(manifest_books), f"Book count mismatch: {len(src_books)} vs {len(manifest_books)}"

    train_books: list[CleanBook] = []
    val_books: list[CleanBook] = []

    for sb in src_books:
        bid = int(sb.book_id)
        m = manifest_books[bid]
        if bid in q_whole_ids or m["verdict"] != "PASS":
            continue
        is_b256 = bid == 256
        q_pos = q_ch_map.get(bid, set())
        clean_chs: list[CleanChapter] = []
        raw_match_count_per_ch: list[int] = []

        for pos, raw_ch in enumerate(sb.chapters):
            if pos in q_pos:
                continue
            raw_title = str(raw_ch["title"])
            clean_title = clean_line_tier1(raw_title, is_b256=is_b256, is_leading_pos=True, allow_appeal_strip=True)
            cleaned_paras = [
                clean_line_tier1(p, is_b256=is_b256, is_leading_pos=(i < 3), allow_appeal_strip=True)
                for i, p in enumerate(raw_ch["paragraphs"])
            ]
            cleaned_paras = [p for p in cleaned_paras if p]
            if len(cleaned_paras) < 6:
                continue
            joined = "\n".join(cleaned_paras)
            if len(joined) < 400:
                continue
            if _is_quarantined_text(bid, f"{clean_title}\n{joined}"):
                continue
            # Filter any raw chapter overlapping >= 3 frozen 15-char shingles
            sh_hits: dict[str, set[str]] = defaultdict(set)
            for txt in [clean_title] + cleaned_paras:
                comp = _compact_chars(txt)
                for i_sh in range(max(0, len(comp) - 14)):
                    sh = comp[i_sh : i_sh + 15]
                    sets_for_sh = frozen_shingles.get(sh)
                    if sets_for_sh:
                        for sname in sets_for_sh:
                            sh_hits[sname].add(sh)
            if any(len(v) >= 3 for v in sh_hits.values()):
                continue

            raw_hits = sum(1 for p in cleaned_paras if p in para_map)
            raw_match_count_per_ch.append(raw_hits)
            clean_chs.append(
                CleanChapter(
                    index=int(raw_ch["index"]),
                    title=clean_title,
                    text=joined,
                    paragraphs=cleaned_paras,
                    sentences=extract_sentences(cleaned_paras),
                )
            )

        assert len(clean_chs) >= 8, f"PASS book {bid} ({sb.title}) fell below 8 clean chapters: {len(clean_chs)}"
        aid = int(m["author_id"])
        gid = int(m["genre_id"])
        genre = GENRE_LIST[gid] if 0 <= gid < len(GENRE_LIST) else sb.genre
        true_author = str(m["true_author"])
        auth_key = true_author.lower()

        early_refs = [c.text[:1800] for c in clean_chs[: min(5, len(clean_chs))]]
        anchor_cast = set(extract_entities(early_refs).persons)

        pov_scored: list[tuple[int, int, int, float]] = []
        for pos, ch in enumerate(clean_chs):
            own_hits = sum(ch.text.count(p) for p in anchor_cast)
            ch_cat = extract_entities([ch.text[:2200]])
            foreign_pers = len(set(ch_cat.persons) - anchor_cast)
            hardness = (
                1.0 / (1.0 + own_hits)
                + 0.15 * min(4, foreign_pers)
                + 0.1 * (abs(ch.index - clean_chs[0].index) >= 20)
            )
            pov_scored.append((own_hits, -foreign_pers, pos, hardness))
        pov_scored.sort(key=lambda t: (t[0], 0 if t[2] >= 4 else 1, t[1], -t[2]))
        top_k = max(2, min(6, len(clean_chs) // 3))
        pov_candidates = [(pos, hardness) for _, _, pos, hardness in pov_scored[:top_k]]
        if not pov_candidates:
            pov_candidates = [(len(clean_chs) - 1, 0.5)]

        ref_idx = clean_chs[min(3, len(clean_chs) - 1)].index
        wide_pos = [pos for pos, ch in enumerate(clean_chs) if pos >= 5 and (ch.index - ref_idx) >= 15]

        cb = CleanBook(
            book_id=bid,
            title=sb.title,
            norm_title=normalize_title(sb.title),
            author=true_author,
            author_key=auth_key,
            author_id=aid,
            genre=genre,
            genre_id=gid,
            source=sb.source,
            chapters=clean_chs,
            anchor_cast=anchor_cast,
            pov_candidates=pov_candidates,
            wide_span_positions=wide_pos,
        )
        if m["split"] == "val":
            val_books.append(cb)
        else:
            train_books.append(cb)

    return train_books, val_books, manifest_books


def _pick_v3_anchors(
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
    out: list[str] = []
    for i in chosen:
        txt = chs[i].text[:1600]
        cl = clean_multiline_text(txt, is_b256=(book.book_id == 256))
        out.append(cl if cl else txt)
    return out


def _sample_target_len(avail: int, rng: random.Random, force_full: bool = False) -> int:
    if force_full:
        return min(avail, 160)
    r = rng.random()
    if r < 0.25:
        tgt = rng.randint(12, 24)
    elif r < 0.65:
        tgt = rng.randint(25, 55)
    else:
        tgt = avail if avail <= 160 else rng.randint(56, min(160, avail))
    return min(avail, max(min(avail, 10), tgt))


def _adj_prev_tail(book: CleanBook, pos: int, rng: random.Random, drop_prob: float) -> str:
    if pos <= 0 or rng.random() < drop_prob:
        return ""
    prev_ch = book.chapters[pos - 1]
    if abs(book.chapters[pos].index - prev_ch.index) > 3:
        return ""
    return clean_multiline_text(prev_ch.text[-520:], is_b256=(book.book_id == 256))


def _adj_next_head(book: CleanBook, pos: int, rng: random.Random, drop_prob: float) -> str:
    if pos + 1 >= len(book.chapters) or rng.random() < drop_prob:
        return ""
    next_ch = book.chapters[pos + 1]
    if abs(next_ch.index - book.chapters[pos].index) > 3:
        return ""
    return clean_multiline_text(next_ch.text[:520], is_b256=(book.book_id == 256))


def _extract_aligned_window(
    book: CleanBook,
    pos: int,
    rng: random.Random,
    prev_drop_prob: float,
    next_drop_prob: float,
    prefer_start: bool = False,
    force_full: bool = False,
    prepend_title_prob: float = 0.18,
) -> tuple[list[str], str, str]:
    ch = book.chapters[pos]
    orig_paras = list(ch.paragraphs)
    orig_len = len(orig_paras)
    tp = _sample_target_len(orig_len, rng, force_full=force_full)

    if tp >= orig_len:
        start, end = 0, orig_len
    elif prefer_start or rng.random() < 0.70:
        start, end = 0, tp
    else:
        start = rng.randint(0, orig_len - tp)
        end = start + tp

    paras = list(orig_paras[start:end])

    base_prev = _adj_prev_tail(book, pos, rng, drop_prob=prev_drop_prob)
    base_next = _adj_next_head(book, pos, rng, drop_prob=next_drop_prob)

    if start > 0:
        prefix_ctx = "\n".join(orig_paras[:start])
        if base_prev:
            prev_tail = (base_prev + "\n" + prefix_ctx)[-520:]
        elif rng.random() >= prev_drop_prob:
            prev_tail = prefix_ctx[-520:]
        else:
            prev_tail = ""
    else:
        prev_tail = base_prev

    if end < orig_len:
        suffix_ctx = "\n".join(orig_paras[end:])
        if base_next:
            next_head = (suffix_ctx + "\n" + base_next)[:520]
        elif rng.random() >= next_drop_prob:
            next_head = suffix_ctx[:520]
        else:
            next_head = ""
    else:
        next_head = base_next

    if start == 0 and paras and not CH_HEAD_RE.match(paras[0].strip()) and rng.random() < prepend_title_prob:
        if ch.title and 2 <= len(ch.title) <= 30:
            paras = [ch.title] + paras

    return paras, clean_multiline_text(prev_tail, is_b256=(book.book_id == 256)) if prev_tail else "", (
        clean_multiline_text(next_head, is_b256=(book.book_id == 256)) if next_head else ""
    )


def _gather_multi_chapter_paras(
    book: CleanBook,
    start_pos: int,
    min_paras: int,
    rng: random.Random,
) -> list[str]:
    paras = list(book.chapters[start_pos].paragraphs)
    if len(paras) >= min_paras:
        return paras
    pos = start_pos + 1
    while len(paras) < min_paras and pos < len(book.chapters):
        paras.extend(book.chapters[pos].paragraphs)
        pos += 1
    if len(paras) < min_paras:
        # Wrap safely to another random chapter of same book if near end
        for j in rng.sample(range(len(book.chapters)), min(3, len(book.chapters))):
            if j != start_pos:
                paras.extend(book.chapters[j].paragraphs)
                if len(paras) >= min_paras:
                    break
    return paras


def _collect_book_sentences(book: CleanBook, ch_positions: Sequence[int], min_len: int = 4) -> list[str]:
    out: list[str] = []
    for p_idx in ch_positions:
        ch = book.chapters[p_idx]
        srcs = ch.sentences if ch.sentences else _split_sentences(ch.text)
        for s in srcs:
            st = s.strip()
            if len(st) >= min_len and st.count("“") == st.count("”"):
                out.append(st)
    return out


def _collect_book_paras(book: CleanBook, ch_positions: Sequence[int], max_len: int = 160) -> list[str]:
    out: list[str] = []
    for p_idx in ch_positions:
        for p in book.chapters[p_idx].paragraphs:
            pt = p.strip()
            if 4 <= len(pt) <= max_len:
                out.append(pt)
    return out


def _strip_terminal_punct(s: str) -> str:
    return re.sub(r"[。！？!?…]+$", "", s).strip() or s


def _build_v3_soup_paragraphs(
    host_book: CleanBook,
    host_ch: CleanChapter,
    donor_pool: list[CleanBook],
    rng: random.Random,
    target_paras: int,
    mode: str,
) -> list[str]:
    """Assemble VIP fragment soup across 3 core multi-source / intra-book scrambled modes."""
    fragments: list[str] = []

    def _assemble_from_items(sents: list[str], raw_ps: list[str], n_tgt: int) -> list[str]:
        res: list[str] = []
        attempts = 0
        while len(res) < n_tgt and attempts < n_tgt * 8:
            attempts += 1
            roll = rng.random()
            if roll < 0.35 and raw_ps:
                res.append(rng.choice(raw_ps))
            elif roll < 0.58 and len(sents) >= 2:
                k_join = 2 if rng.random() < 0.75 else 3
                joined_s = "".join(rng.choice(sents) for _ in range(k_join))
                if len(joined_s) <= 180:
                    res.append(joined_s)
                else:
                    res.append(rng.choice(sents))
            elif sents:
                res.append(rng.choice(sents))
            elif raw_ps:
                res.append(rng.choice(raw_ps))
        while len(res) < n_tgt:
            pool = sents or raw_ps
            if not pool:
                break
            res.append(rng.choice(pool))
        rng.shuffle(res)
        return res[:n_tgt]

    if mode == "mode_c_intrabook" and len(host_book.chapters) >= 6:
        k_chs = min(len(host_book.chapters), rng.randint(4, 8))
        chosen_pos = rng.sample(range(len(host_book.chapters)), k_chs)
        sent_pool = _collect_book_sentences(host_book, chosen_pos, min_len=4)
        para_pool = _collect_book_paras(host_book, chosen_pos)
        if len(sent_pool) + len(para_pool) >= target_paras:
            return _assemble_from_items(sent_pool, para_pool, target_paras)

    if mode == "mode_b_two_donor_own":
        n_donors = rng.choice([2, 3])
        chosen_books = rng.sample(donor_pool, min(n_donors, len(donor_pool)))
        strip_punct = rng.random() < 0.10
        own_sents = [
            s.strip()
            for s in (host_ch.sentences or _split_sentences(host_ch.text))
            if len(s.strip()) >= 4 and s.count("“") == s.count("”")
        ]
        if len(own_sents) < 8:
            own_sents = _collect_book_sentences(
                host_book, rng.sample(range(len(host_book.chapters)), min(3, len(host_book.chapters))), min_len=4
            )
        own_raw = [p.strip() for p in host_ch.paragraphs if 4 <= len(p.strip()) <= 160]
        donor_sents: list[str] = []
        donor_raw: list[str] = []
        for db in chosen_books:
            d_idxs = rng.sample(range(len(db.chapters)), min(len(db.chapters), 3))
            donor_sents.extend(_collect_book_sentences(db, d_idxs, min_len=4))
            donor_raw.extend(_collect_book_paras(db, d_idxs))

        own_quota = int(round(target_paras * rng.uniform(0.15, 0.30))) if (own_sents or own_raw) else 0
        own_quota = min(own_quota, max(0, target_paras // 3))
        if own_quota > 0:
            fragments.extend(_assemble_from_items(own_sents, own_raw, own_quota))

        need_donor = target_paras - len(fragments)
        if need_donor > 0:
            fragments.extend(_assemble_from_items(donor_sents, donor_raw, need_donor))
        rng.shuffle(fragments)
        out = fragments[:target_paras]
        if strip_punct:
            out = [_strip_terminal_punct(s) if rng.random() < 0.35 else s for s in out]
        return out

    # Mode A: Classic 4-6 distinct foreign donor books
    n_donors = rng.randint(4, min(6, len(donor_pool)))
    chosen_books = rng.sample(donor_pool, n_donors)
    a_sents: list[str] = []
    a_raw: list[str] = []
    for db in chosen_books:
        d_idxs = rng.sample(range(len(db.chapters)), min(len(db.chapters), 3))
        a_sents.extend(_collect_book_sentences(db, d_idxs, min_len=4))
        a_raw.extend(_collect_book_paras(db, d_idxs))
    return _assemble_from_items(a_sents, a_raw, target_paras)


def generate_v3_split_samples(
    split_name: str,
    split_books: list[CleanBook],
    total_samples: int,
    seed: int,
    preserved_teacher_recs: list[dict[str, Any]] | None = None,
    force_full_chapters: bool = False,
) -> list[dict[str, Any]]:
    """Generate stratified V9-v3 records (optionally prepending preserved teacher core)."""
    rng = random.Random(seed)
    donor_idx = SplitDonorIndex(split_books)

    counts: dict[str, int] = {}
    assigned = 0
    for idx, (arch, ratio) in enumerate(V3_ARCHETYPE_RATIOS):
        if idx == len(V3_ARCHETYPE_RATIOS) - 1:
            counts[arch] = total_samples - assigned
        else:
            c = int(round(total_samples * ratio))
            counts[arch] = c
            assigned += c

    preserved = list(preserved_teacher_recs or [])
    preserved_counts = Counter(r["archetype"] for r in preserved)

    records: list[dict[str, Any]] = []
    sample_counter = 0

    def next_id(arch: str) -> str:
        nonlocal sample_counter
        sid = f"{split_name}_v3_{sample_counter:05d}_{arch.lower()}"
        sample_counter += 1
        return sid

    # 1. CLEAN_CONTIGUOUS
    need_cc = max(0, counts["CLEAN_CONTIGUOUS"] - preserved_counts["CLEAN_CONTIGUOUS"])
    wide_books = [b for b in split_books if b.wide_span_positions]
    for i in range(need_cc):
        is_widespan = bool(wide_books) and (i % 5 in (3, 4))
        if is_widespan:
            book = wide_books[i % len(wide_books)]
            pos = rng.choice(book.wide_span_positions)
            anchors = _pick_v3_anchors(book, {pos}, rng, n_anchors=4, prefer_early=True)
            paras, prev_tail, next_head = _extract_aligned_window(
                book, pos, rng, prev_drop_prob=0.55, next_drop_prob=0.35, force_full=force_full_chapters
            )
        else:
            book = split_books[i % len(split_books)]
            pos = rng.randint(min(3, len(book.chapters) - 1), len(book.chapters) - 1)
            anchors = _pick_v3_anchors(book, {pos}, rng, n_anchors=rng.randint(3, 5))
            paras, prev_tail, next_head = _extract_aligned_window(
                book, pos, rng, prev_drop_prob=0.20, next_drop_prob=0.25, force_full=force_full_chapters
            )
        # 5% benign mid-chapter formatting divider (teaches model not to misfire on separators)
        if not force_full_chapters and len(paras) >= 12 and rng.random() < 0.05:
            div_pos = rng.randint(len(paras) // 4, max(len(paras) // 4, (3 * len(paras)) // 4))
            paras = paras[:div_pos] + [rng.choice(BENIGN_DIVIDERS)] + paras[div_pos:]

        records.append({
            "sample_id": next_id("CLEAN_CONTIGUOUS"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "archetype": "CLEAN_CONTIGUOUS",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": next_head,
            "para_labels": [0.0] * len(paras),
            "cut_para_idx": -1,
            "chapter_label": 0,
            "is_soup": 0.0,
        })

    # 2. CLEAN_POV_CUTAWAY
    need_pov = max(0, counts["CLEAN_POV_CUTAWAY"] - preserved_counts["CLEAN_POV_CUTAWAY"])
    for i in range(need_pov):
        book = split_books[i % len(split_books)]
        pos, _ = book.pov_candidates[i % len(book.pov_candidates)]
        anchors = _pick_v3_anchors(book, {pos}, rng, n_anchors=rng.randint(3, 5), prefer_early=True)
        has_bridge = rng.random() < 0.55
        paras, prev_tail, next_head = _extract_aligned_window(
            book, pos, rng, prev_drop_prob=0.55, next_drop_prob=(0.0 if has_bridge else 1.0),
            force_full=force_full_chapters,
        )
        if has_bridge and not next_head:
            bridge_pool = [j for j in range(len(book.chapters)) if j != pos]
            next_head = clean_multiline_text(book.chapters[rng.choice(bridge_pool)].text[:500], is_b256=(book.book_id == 256))
        records.append({
            "sample_id": next_id("CLEAN_POV_CUTAWAY"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "archetype": "CLEAN_POV_CUTAWAY",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": next_head,
            "para_labels": [0.0] * len(paras),
            "cut_para_idx": -1,
            "chapter_label": 0,
            "is_soup": 0.0,
        })

    # 3. WHOLE_FOREIGN_CROSS_GENRE / SAME_GENRE / SAME_AUTHOR
    def _emit_whole_foreign(arch: str, n_need: int, book_pool: list[CleanBook]) -> None:
        for i in range(n_need):
            book = book_pool[i % len(book_pool)]
            if arch == "WHOLE_FOREIGN_SAME_AUTHOR":
                donor = rng.choice(donor_idx.same_author_partners[book.book_id])
            elif arch == "WHOLE_FOREIGN_SAME_GENRE":
                same_pool = donor_idx.tfidf_same_genre[book.book_id]
                donor, _ = rng.choice(same_pool[:5]) if rng.random() < 0.70 else rng.choice(same_pool)
            else:
                cross_pool = donor_idx.tfidf_cross_genre[book.book_id]
                if cross_pool and rng.random() < 0.65:
                    donor, _ = rng.choice(cross_pool[:5])
                else:
                    cands = [o for o in split_books if o.genre != book.genre and o.author_key != book.author_key]
                    donor = rng.choice(cands)

            dpos = rng.randrange(len(donor.chapters))
            pos = rng.randint(min(3, len(book.chapters) - 1), len(book.chapters) - 1)
            anchors = _pick_v3_anchors(book, {pos}, rng, n_anchors=4)
            prev_tail = _adj_prev_tail(book, pos, rng, drop_prob=0.30)

            # 30% simulate consecutive foreign cluster (coherent donor next_head!)
            is_consec_foreign = rng.random() < 0.30
            paras, _d_prev, d_next = _extract_aligned_window(
                donor, dpos, rng, prev_drop_prob=1.0, next_drop_prob=(0.0 if is_consec_foreign else 1.0),
                force_full=force_full_chapters,
            )
            if is_consec_foreign:
                next_head = d_next or clean_multiline_text(
                    donor.chapters[(dpos + 1) % len(donor.chapters)].text[:500], is_b256=(donor.book_id == 256)
                )
            else:
                next_head = _adj_next_head(book, pos, rng, drop_prob=0.50)

            records.append({
                "sample_id": next_id(arch),
                "book_id": book.book_id,
                "book_title": book.title,
                "author_id": book.author_id,
                "genre_id": book.genre_id,
                "archetype": arch,
                "anchor_texts": anchors,
                "prev_tail": prev_tail,
                "paragraphs": paras,
                "next_head": next_head,
                "para_labels": [1.0] * len(paras),
                "cut_para_idx": -1,
                "chapter_label": 1,
                "is_soup": 0.0,
            })

    _emit_whole_foreign(
        "WHOLE_FOREIGN_CROSS_GENRE",
        max(0, counts["WHOLE_FOREIGN_CROSS_GENRE"] - preserved_counts["WHOLE_FOREIGN_CROSS_GENRE"]),
        split_books,
    )
    _emit_whole_foreign(
        "WHOLE_FOREIGN_SAME_GENRE",
        max(0, counts["WHOLE_FOREIGN_SAME_GENRE"] - preserved_counts["WHOLE_FOREIGN_SAME_GENRE"]),
        donor_idx.books_with_same_genre,
    )
    _emit_whole_foreign(
        "WHOLE_FOREIGN_SAME_AUTHOR",
        max(0, counts["WHOLE_FOREIGN_SAME_AUTHOR"] - preserved_counts["WHOLE_FOREIGN_SAME_AUTHOR"]),
        donor_idx.books_with_author_pair,
    )

    # 4. MID_CHAPTER_SPLICE (12..100 paras, uniform 15%..85% cuts)
    need_splice = max(0, counts["MID_CHAPTER_SPLICE"] - preserved_counts["MID_CHAPTER_SPLICE"])
    for i in range(need_splice):
        book = split_books[i % len(split_books)]
        pos = rng.randint(min(3, len(book.chapters) - 1), len(book.chapters) - 1)
        ch = book.chapters[pos]

        mode_roll = rng.random()
        partners = donor_idx.same_author_partners[book.book_id]
        same_pool = donor_idx.tfidf_same_genre[book.book_id]
        cross_pool = donor_idx.tfidf_cross_genre[book.book_id]
        if mode_roll < 0.25 and partners:
            donor = rng.choice(partners)
        elif mode_roll < 0.65 and same_pool:
            donor, _ = rng.choice(same_pool[:5])
        elif cross_pool:
            donor, _ = rng.choice(cross_pool[:6])
        else:
            donor = rng.choice([o for o in split_books if o.book_id != book.book_id])

        dpos = rng.randrange(len(donor.chapters))
        dch = donor.chapters[dpos]

        target_pool_p = _sample_target_len(100, rng, force_full=force_full_chapters)
        target_p = max(12, min(100, rng.randint(30, 80) if force_full_chapters else target_pool_p))

        own_avail = _gather_multi_chapter_paras(book, pos, min_paras=max(12, target_p // 2), rng=rng)
        for_avail = _gather_multi_chapter_paras(donor, dpos, min_paras=max(12, target_p // 2), rng=rng)

        max_total = min(100, len(own_avail) + len(for_avail), max(12, target_p))
        total_p = max(min(12, max_total), min(target_p, max_total))
        min_k = max(2, math.ceil(0.15 * total_p))
        max_k = min(len(own_avail), total_p - 2, math.floor(0.85 * total_p))
        k_star = max(2, min(len(own_avail), total_p - 2)) if max_k < min_k else rng.randint(min_k, max_k)

        max_suf = max(2, int(k_star * 0.85 / 0.15))
        min_suf = max(2, math.ceil(k_star * 0.15 / 0.85))
        suf_len = min(len(for_avail), max(min_suf, min(max_suf, total_p - k_star)))
        if k_star / (k_star + suf_len) < 0.15:
            suf_len = max(2, min(len(for_avail), int(k_star * 0.85 / 0.15)))
        if k_star / (k_star + suf_len) > 0.85:
            k_star = max(2, min(len(own_avail), int(suf_len * 0.85 / 0.15)))

        f_start = 0 if len(for_avail) <= suf_len else rng.randint(0, len(for_avail) - suf_len)
        prefix_paras = list(own_avail[:k_star])
        suffix_paras = list(for_avail[f_start : f_start + suf_len])

        if rng.random() < 0.15 and len(prefix_paras[-1]) > 14:
            cut_ch = rng.randint(max(6, len(prefix_paras[-1]) // 3), len(prefix_paras[-1]) - 3)
            prefix_paras[-1] = prefix_paras[-1][:cut_ch].rstrip("，。！？、；： ") or prefix_paras[-1]

        if rng.random() < 0.12:
            if dch.title and rng.random() < 0.50:
                fake_heading = re.sub(r"\s+", "", dch.title)
            else:
                cn_digits = "零一二三四五六七八九"
                cn_num = "".join(cn_digits[int(c)] for c in str(rng.randint(10, 999)))
                fake_heading = f"第{cn_num}章异界风云"
            suffix_paras = [fake_heading] + suffix_paras[:-1] if len(suffix_paras) >= 3 else [fake_heading] + suffix_paras

        paras = prefix_paras + suffix_paras
        labels = [0.0] * len(prefix_paras) + [1.0] * len(suffix_paras)
        cut_idx = len(prefix_paras)

        anchors = _pick_v3_anchors(book, {pos}, rng, n_anchors=4)
        prev_tail = _adj_prev_tail(book, pos, rng, drop_prob=0.25)
        next_roll = rng.random()
        if next_roll < 0.40:
            next_head = _adj_next_head(book, pos, rng, drop_prob=0.0)
        elif next_roll < 0.70:
            next_head = ""
        else:
            next_head = clean_multiline_text(dch.text[:500], is_b256=(donor.book_id == 256))

        records.append({
            "sample_id": next_id("MID_CHAPTER_SPLICE"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "archetype": "MID_CHAPTER_SPLICE",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": next_head,
            "para_labels": labels,
            "cut_para_idx": cut_idx,
            "chapter_label": 2,
            "is_soup": 0.0,
        })

    # 5. VIP_FRAGMENT_SOUP (4 modes)
    fake_notice_headings = [
        "请假一天",
        "修改进度",
        "第328章 修改进度说明",
        "关于本书更新的说明",
        "单章请假条",
    ]
    need_soup = max(0, counts["VIP_FRAGMENT_SOUP"] - preserved_counts["VIP_FRAGMENT_SOUP"])
    for i in range(need_soup):
        book = split_books[i % len(split_books)]
        pos = rng.randint(min(3, len(book.chapters) - 1), len(book.chapters) - 1)
        ch = book.chapters[pos]
        all_donors = [o for o in split_books if o.book_id != book.book_id]
        same_genre_donors = [o for o in all_donors if o.genre_id == book.genre_id]
        donor_pool = same_genre_donors if (len(same_genre_donors) >= 4 and rng.random() < 0.50) else all_donors

        mode_r = rng.random()
        target_p = _sample_target_len(max(14, min(90, len(ch.paragraphs))), rng, force_full=force_full_chapters)

        if mode_r < 0.35:
            # Mode A: Classic 4-6 donors whole chapter
            paras = _build_v3_soup_paragraphs(book, ch, donor_pool, rng, target_p, mode="mode_a_multi_donor")
            labels = [1.0] * len(paras)
            cut_idx = -1
        elif mode_r < 0.70:
            # Mode B: 2-3 donors + own-book sentences
            paras = _build_v3_soup_paragraphs(book, ch, donor_pool, rng, target_p, mode="mode_b_two_donor_own")
            labels = [1.0] * len(paras)
            cut_idx = -1
        elif mode_r < 0.85:
            # Mode C: Intra-book scrambled soup (4-8 distant chapters of same book)
            paras = _build_v3_soup_paragraphs(book, ch, donor_pool, rng, target_p, mode="mode_c_intrabook")
            labels = [1.0] * len(paras)
            cut_idx = -1
        else:
            # Mode D: Clean prefix + soup suffix (or fake notice heading over whole soup)
            if rng.random() < 0.12:
                sub_mode = rng.choice(["mode_a_multi_donor", "mode_b_two_donor_own"])
                soup_ps = _build_v3_soup_paragraphs(book, ch, donor_pool, rng, max(10, target_p - 1), mode=sub_mode)
                paras = [rng.choice(fake_notice_headings)] + soup_ps
                labels = [1.0] * len(paras)
                cut_idx = -1
            else:
                total_p = max(12, target_p)
                own_avail = _gather_multi_chapter_paras(book, pos, min_paras=total_p // 2, rng=rng)
                max_k = min(len(own_avail), max(3, total_p - 8), total_p // 2)
                k_star = rng.randint(2, max(2, max_k))
                prefix_paras = list(own_avail[:k_star])
                suf_target = max(6, total_p - len(prefix_paras))
                sub_mode = rng.choice(["mode_a_multi_donor", "mode_b_two_donor_own"])
                suffix_paras = _build_v3_soup_paragraphs(book, ch, donor_pool, rng, suf_target, mode=sub_mode)
                paras = prefix_paras + suffix_paras
                labels = [0.0] * len(prefix_paras) + [1.0] * len(suffix_paras)
                cut_idx = len(prefix_paras)

        anchors = _pick_v3_anchors(book, {pos}, rng, n_anchors=4)
        prev_tail = _adj_prev_tail(book, pos, rng, drop_prob=0.35)
        next_head = _adj_next_head(book, pos, rng, drop_prob=0.60)
        records.append({
            "sample_id": next_id("VIP_FRAGMENT_SOUP"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "archetype": "VIP_FRAGMENT_SOUP",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": next_head,
            "para_labels": labels,
            "cut_para_idx": cut_idx,
            "chapter_label": 3,
            "is_soup": 1.0,
        })

    # 6. NON_STORY_AND_STUB
    need_ns = max(0, counts["NON_STORY_AND_STUB"] - preserved_counts["NON_STORY_AND_STUB"])
    for i in range(need_ns):
        book = split_books[i % len(split_books)]
        pos = rng.randint(min(3, len(book.chapters) - 1), len(book.chapters) - 1)
        anchors = _pick_v3_anchors(book, {pos}, rng, n_anchors=4)
        prev_tail = _adj_prev_tail(book, pos, rng, drop_prob=0.35)
        next_head = _adj_next_head(book, pos, rng, drop_prob=0.45)

        if rng.random() < 0.55:
            paras = _build_author_note_paragraphs(book, rng)
            paras = [clean_line_tier1(p, is_leading_pos=False, allow_appeal_strip=False) for p in paras]
            paras = [p for p in paras if p] or ["请假一天，明日恢复两更。"]
            labels = [0.0] * len(paras)
        else:
            paras = _build_stub_paragraphs(book, pos, rng)
            paras = [clean_line_tier1(p, is_leading_pos=False, allow_appeal_strip=True) for p in paras]
            paras = [p for p in paras if p] or ["章节内容正在手打中，请稍等片刻，内容更新后请刷新页面。"]
            labels = [1.0] * len(paras)

        records.append({
            "sample_id": next_id("NON_STORY_AND_STUB"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "archetype": "NON_STORY_AND_STUB",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": next_head,
            "para_labels": labels,
            "cut_para_idx": -1,
            "chapter_label": 4,
            "is_soup": 0.0,
        })

    rng.shuffle(records)
    return records


def main() -> None:
    parser = argparse.ArgumentParser(description="Build V9-v3 dataset preserving 1,085 7B teacher records.")
    parser.add_argument("--clean-dir", type=Path, default=DEFAULT_CLEAN_DIR)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_V3_DIR)
    parser.add_argument("--raw-dir", type=Path, default=DEFAULT_RAW_DIR)
    parser.add_argument("--aliases-path", type=Path, default=DEFAULT_ALIASES_PATH)
    parser.add_argument("--bge-dir", type=Path, default=DEFAULT_BGE_DIR)
    parser.add_argument("--v6-dir", type=Path, default=DEFAULT_V6_DIR)
    parser.add_argument("--train-size", type=int, default=34000)
    parser.add_argument("--val-size", type=int, default=3600)
    parser.add_argument("--workers", type=int, default=min(8, os.cpu_count() or 4))
    parser.add_argument("--seed", type=int, default=20261217)
    args = parser.parse_args()

    t0 = time.perf_counter()
    if args.out_dir.resolve() in (args.raw_dir.resolve(), args.clean_dir.resolve()):
        raise ValueError("Refusing to overwrite raw or clean directory.")

    aliases_cfg = json.loads(args.aliases_path.read_text(encoding="utf-8"))
    train_books, val_books, _ = _build_verified_clean_books(
        clean_dir=args.clean_dir,
        raw_dir=args.raw_dir,
        bge_dir=args.bge_dir,
        v6_dir=args.v6_dir,
        aliases_cfg=aliases_cfg,
    )
    print(f"[BOOKS] PASS train_books={len(train_books)} val_books={len(val_books)} ({time.perf_counter()-t0:.1f}s)", flush=True)

    # Load verified 1,085 7B teacher records verbatim from ml/data_cache_clean/
    teacher_rows = [
        json.loads(ln)
        for ln in (args.clean_dir / "teacher_soft_labels.jsonl").open("r", encoding="utf-8")
        if ln.strip()
    ]
    teacher_ids = {str(r["sample_id"]) for r in teacher_rows}
    clean_train_by_id = {}
    with (args.clean_dir / "train.jsonl").open("r", encoding="utf-8") as f:
        for ln in f:
            if not ln.strip():
                continue
            r = json.loads(ln)
            if str(r["sample_id"]) in teacher_ids:
                clean_train_by_id[str(r["sample_id"])] = r
    preserved_teacher = [clean_train_by_id[str(t["sample_id"])] for t in teacher_rows]
    assert len(preserved_teacher) == len(teacher_rows) == 1085, (
        f"Expected 1085 matched teacher records, got {len(preserved_teacher)}"
    )

    new_train = generate_v3_split_samples(
        split_name="train",
        split_books=train_books,
        total_samples=args.train_size,
        seed=args.seed + 1,
        preserved_teacher_recs=preserved_teacher,
        force_full_chapters=False,
    )
    new_val = generate_v3_split_samples(
        split_name="val",
        split_books=val_books,
        total_samples=args.val_size,
        seed=args.seed + 2,
        preserved_teacher_recs=None,
        force_full_chapters=False,
    )
    val_full = generate_v3_split_samples(
        split_name="val_full",
        split_books=val_books,
        total_samples=args.val_size,
        seed=args.seed + 3,
        preserved_teacher_recs=None,
        force_full_chapters=True,
    )
    # Match exact val sample_ids on val_full_chapter.jsonl (same book/archetype paired full-chapter set)
    val_full_ordered: list[dict[str, Any]] = []
    # Align val_full_chapter deterministically by rebuilding full chapters with identical RNG stream:
    # generate_v3_split_samples with matching seed & force_full_chapters=True emits exact 1-to-1 sample_id order if IDs match.
    val_by_arch: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for vf_rec in val_full:
        val_by_arch[vf_rec["archetype"]].append(vf_rec)
    for va_rec in new_val:
        vf_rec = copy.deepcopy(val_by_arch[va_rec["archetype"]].pop())
        vf_rec["sample_id"] = va_rec["sample_id"]
        val_full_ordered.append(vf_rec)

    print(
        f"[GENERATED] preserved_teacher={len(preserved_teacher)} new_train={len(new_train)} "
        f"val={len(new_val)} val_full={len(val_full_ordered)} | desensitizing...",
        flush=True,
    )
    t_des0 = time.perf_counter()
    _sync_desensitized_subset(new_train, list(range(len(new_train))), args.workers)
    _sync_desensitized_subset(new_val, list(range(len(new_val))), args.workers)
    _sync_desensitized_subset(val_full_ordered, list(range(len(val_full_ordered))), args.workers)
    print(f"[DESENSITIZED] All new v3 splits in {time.perf_counter()-t_des0:.1f}s", flush=True)

    full_train = preserved_teacher + new_train
    rng_shuf = random.Random(args.seed + 99)
    rng_shuf.shuffle(full_train)

    args.out_dir.mkdir(parents=True, exist_ok=True)
    _write_jsonl_atomic(args.out_dir / "train.jsonl", full_train, validate_keys=True)
    _write_jsonl_atomic(args.out_dir / "val.jsonl", new_val, validate_keys=True)
    _write_jsonl_atomic(args.out_dir / "val_full_chapter.jsonl", val_full_ordered, validate_keys=True)
    shutil.copy2(args.clean_dir / "teacher_soft_labels.jsonl", args.out_dir / "teacher_soft_labels.jsonl")
    shutil.copy2(args.clean_dir / "audit_manifest.jsonl", args.out_dir / "audit_manifest.jsonl")

    # Summary statistics
    lens = sorted(sum(len(p) for p in r["paragraphs"]) for r in full_train)
    pcounts = sorted(len(r["paragraphs"]) for r in full_train)
    n = len(full_train)
    print(f"\n=== V3 DATASET COMPLETE ({time.perf_counter()-t0:.1f}s) -> {args.out_dir} ===")
    print(
        f"TRAIN N={n}: chars p50={lens[n//2]} p90={lens[int(n*0.9)]} >2048={sum(x>2048 for x in lens)/n:.3f} | "
        f"paras p50={pcounts[n//2]} >34={sum(x>34 for x in pcounts)/n:.3f}"
    )


if __name__ == "__main__":
    main()
