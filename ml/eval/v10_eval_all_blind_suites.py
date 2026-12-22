#!/usr/bin/env python3
"""Unified Stage 6/7 V10 Calibration, L10+L11 Mixed-Precision INT8 Export & 5-Suite Blind Evaluator.

Orchestrates:
  1. Stage 6 (`--run-calibrate`):
     - Exports FP32 ONNX (`opset=17`) and selective per-channel INT8 ONNX keeping `layers.10`
       and `layers.11` in FP32 (`--exclude-last-n-layers 2`) so late-layer probe geometry and
       style projections suffer <0.5% quantization F1 drop.
     - Calibrates `V9ModelThresholds` strictly on `val.jsonl` + `val_full_chapter.jsonl`
       (never touching any blind suite).
  2. Stage 7 (`Holdout-100`, `WideSpan-40`, `LivePirate`, `Blind-1000-v2`, `Complete-202`):
     - Evaluates frozen `model_quantized.onnx` + `config.json` across all 5 blind benchmarks
       using zero-SemLock `subprocess.Popen` workers (macOS sandbox safe) and exact Kotlin
       `V9CognitiveChapterValidator` parity (`next_head=None`, 4-anchor memory rollout,
       ordinal-continuity `prevContiguous` guard, adaptive 1280 -> 2048 retry).
     - Emits `v10_blind_eval_report.json` and `v10_blind_eval_report.md` comparing V10 against
       V8, V9-v2, and V9-v3 baselines.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import hashlib
import json
import math
import os
from pathlib import Path
import random
import re
import shutil
import subprocess
import sys
import time
from typing import Any, Sequence

import numpy as np
from sklearn.metrics import f1_score

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.data.crawl_blind_1000 import extract_chapter_num  # noqa: E402
from ml.data.crawl_extra_books import BGE_EVAL_DIR, V6_EVAL_DIR, normalize_title  # noqa: E402
from ml.data.v10_build_dataset import apply_symmetric_wild_noise_immunization  # noqa: E402
from ml.model.tokenizer import get_default_tokenizer  # noqa: E402
from ml.train import calibrate as cal_mod  # noqa: E402

DEFAULT_BLIND_1000_V2_PATH = REPO_ROOT / "ml/data_cache/blind_1000_v2/corpus_blind_1000_v2_clean.json"
DEFAULT_COMPLETE_202_PATH = REPO_ROOT / "ml/data_cache/blind_1000_v2/corpus_complete_v2_all_clean.jsonl"
DEFAULT_HOLDOUT_100_PATH = BGE_EVAL_DIR / "corpus_holdout_100.json"
DEFAULT_WIDESPAN_40_PATH = BGE_EVAL_DIR / "corpus_widespan_40.json"
DEFAULT_LIVE_PIRATE_PATH = V6_EVAL_DIR / "real_pirate_samples.json"
DEFAULT_KOUWEN_TAIL_PATH = V6_EVAL_DIR / "kouwen_real_full_tail.json"

VOLUME_MARKER_RE = re.compile(r"第\s*[零〇一二两三四五六七八九十百千万\d]+\s*[卷部集篇]")

HISTORICAL_BASELINES: dict[str, dict[str, Any]] = {
    "V8_ARM64": {
        "Holdout-100_F1": 0.8431,
        "WideSpan-40_Cross_F1": 0.9328,
    },
    "V9_v2_6L_384d": {
        "Holdout-100_F1": 0.8160,
        "Holdout-100_FPR": 0.0224,
        "LivePirate_F1": 0.9752,
        "LivePirate_FPR": 0.0351,
    },
    "V9_v3_12L_768d": {
        "Holdout-100_F1": 0.7133,
        "Holdout-100_FPR": 0.0318,
        "LivePirate_F1": 0.9874,
        "LivePirate_CutAccPm1": 0.9870,
    },
}


# ---------------------------------------------------------------------------
# Kotlin-Isomorphic Paragraph Splitting & Ordinal Contiguity Guard
# ---------------------------------------------------------------------------


def split_raw_paragraphs(text: str) -> list[str]:
    return [ln.strip() for ln in (text or "").splitlines() if ln.strip()]


def extract_prev_tail(text: str, max_chars: int = 360) -> str:
    paras = split_raw_paragraphs(text)
    if not paras:
        return ""
    acc: list[str] = []
    total = 0
    for p in reversed(paras):
        acc.append(p)
        total += len(p)
        if total >= max_chars:
            break
    return "\n".join(reversed(acc))[-max_chars:]


def are_chapters_ordinal_contiguous(
    prev_idx: int,
    prev_title: str,
    curr_idx: int,
    curr_title: str,
) -> bool:
    """Mirror Kotlin V9CognitiveChapterValidator.areChaptersOrdinalContiguous."""
    if curr_idx - prev_idx != 1:
        return False
    prev_ord = extract_chapter_num(prev_title or "")
    curr_ord = extract_chapter_num(curr_title or "")
    if prev_ord is None or curr_ord is None:
        return True
    if curr_ord == prev_ord + 1 or curr_ord == prev_ord:
        return True
    if curr_ord == 1 and bool(VOLUME_MARKER_RE.search(curr_title or "")):
        return True
    return False


# ---------------------------------------------------------------------------
# Deterministic Eval Record Builders for Each Frozen Blind Suite
# ---------------------------------------------------------------------------


def _stable_rng(seed_tag: str) -> random.Random:
    digest = hashlib.sha256(seed_tag.encode("utf-8")).digest()
    return random.Random(int.from_bytes(digest[:8], "big"))


def _extract_book_chapters(book: dict[str, Any]) -> list[dict[str, Any]]:
    raw = (
        book.get("chapters")
        or book.get("tail")
        or book.get("rawFront")
        or []
    )
    out = []
    for pos, ch in enumerate(raw):
        txt = str(ch.get("text", "")).strip()
        if len(txt) < 200:
            continue
        out.append(
            {
                "index": int(ch.get("index", pos)),
                "title": str(ch.get("title", "")).strip(),
                "text": txt,
                "prevContiguous": ch.get("prevContiguous"),
                "isDirty": ch.get("isDirty"),
                "chapterLabel": ch.get("chapter_label"),
                "cutParaIdx": ch.get("cut_para_idx", -1),
            }
        )
    out.sort(key=lambda c: c["index"])
    return out


def build_suite_eval_records(
    books: Sequence[dict[str, Any]],
    suite_name: str,
    max_books: int = 0,
    full_book_mode: bool = False,
) -> list[dict[str, Any]]:
    """Construct deterministic clean + whole-foreign + mid-splice + soup eval cases from unseen books."""
    rng = _stable_rng(f"v10_blind_suite::{suite_name}")
    valid_books: list[dict[str, Any]] = []
    for b_idx, b in enumerate(books):
        chs = _extract_book_chapters(b)
        if len(chs) < 6:
            continue
        valid_books.append(
            {
                "book_id": b_idx + 1,
                "title": normalize_title(b.get("title") or b.get("bookName") or f"book_{b_idx}"),
                "author": str(b.get("author") or b.get("scrapedAuthor") or "").strip(),
                "genre": str(b.get("genre") or "unknown").strip(),
                "anchors": [str(a.get("text", "")) for a in (b.get("anchors") or []) if str(a.get("text", "")).strip()],
                "chapters": chs,
            }
        )
    if max_books > 0:
        valid_books = valid_books[:max_books]
    if not valid_books:
        return []

    by_author: dict[str, list[dict[str, Any]]] = defaultdict(list)
    by_genre: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for vb in valid_books:
        if vb["author"]:
            by_author[vb["author"].lower()].append(vb)
        by_genre[vb["genre"]].append(vb)

    records: list[dict[str, Any]] = []
    for vb in valid_books:
        chs = vb["chapters"]
        anchors = vb["anchors"][:4] if vb["anchors"] else [c["text"] for c in chs[:4]]
        eval_start = 0 if vb["anchors"] else min(4, len(chs) - 2)

        if full_book_mode:
            # Evaluate up to 40 evenly strided chapters across the full novel + synthetic injections
            cand_positions = list(range(eval_start, len(chs)))
            if len(cand_positions) > 40:
                step = len(cand_positions) / 40.0
                cand_positions = sorted({cand_positions[min(len(cand_positions) - 1, int(i * step))] for i in range(40)})
        else:
            cand_positions = list(range(eval_start, min(len(chs), eval_start + 14)))
            if len(chs) > eval_start + 14:
                tail_positions = list(range(max(eval_start + 14, len(chs) - 6), len(chs)))
                cand_positions = sorted(set(cand_positions[:8] + tail_positions))

        # 1. Clean chapters respecting exact ordinal-continuity guard for prev_tail
        for pos in cand_positions:
            ch = chs[pos]
            paras = split_raw_paragraphs(ch["text"])
            if len(paras) < 3:
                continue
            prev_tail = ""
            if pos > 0:
                prev_ch = chs[pos - 1]
                explicit_contig = ch.get("prevContiguous")
                is_contig = (
                    bool(explicit_contig)
                    if explicit_contig is not None
                    else are_chapters_ordinal_contiguous(
                        prev_ch["index"], prev_ch["title"], ch["index"], ch["title"]
                    )
                )
                if is_contig:
                    prev_tail = extract_prev_tail(prev_ch["text"])

            records.append(
                {
                    "sample_id": f"{suite_name}::b{vb['book_id']}::clean_{ch['index']}",
                    "book_id": vb["book_id"],
                    "book_title": vb["title"],
                    "genre": vb["genre"],
                    "archetype": "CLEAN_CONTIGUOUS" if prev_tail else "CLEAN_NO_PREV",
                    "chapter_label": 0,
                    "is_soup": 0,
                    "cut_para_idx": -1,
                    "para_labels": [0] * len(paras),
                    "anchor_texts": anchors,
                    "prev_tail": prev_tail,
                    "paragraphs": paras,
                }
            )

        if len(valid_books) < 2:
            continue

        # Pick a clean base chapter with a valid contiguous prev_tail for positive anomaly probes
        contig_positions = [
            pos
            for pos in range(max(1, eval_start), len(chs))
            if len(split_raw_paragraphs(chs[pos]["text"])) >= 6
            and are_chapters_ordinal_contiguous(
                chs[pos - 1]["index"], chs[pos - 1]["title"], chs[pos]["index"], chs[pos]["title"]
            )
        ]
        if not contig_positions:
            contig_positions = [pos for pos in range(eval_start, len(chs)) if len(split_raw_paragraphs(chs[pos]["text"])) >= 6]
        if not contig_positions:
            continue

        base_pos = contig_positions[len(contig_positions) // 2]
        base_ch = chs[base_pos]
        base_paras = split_raw_paragraphs(base_ch["text"])
        base_prev_tail = extract_prev_tail(chs[base_pos - 1]["text"]) if base_pos > 0 else ""

        # 2. Whole-Foreign (cross-genre, same-genre, and same-author when available)
        cross_pool = [ob for ob in valid_books if ob["book_id"] != vb["book_id"] and ob["genre"] != vb["genre"]]
        same_g_pool = [
            ob for ob in by_genre.get(vb["genre"], [])
            if ob["book_id"] != vb["book_id"] and ob["author"].lower() != vb["author"].lower()
        ]
        same_a_pool = [
            ob for ob in by_author.get(vb["author"].lower(), [])
            if vb["author"] and ob["book_id"] != vb["book_id"]
        ]

        donor_specs = []
        if cross_pool:
            donor_specs.append(("WHOLE_FOREIGN_CROSS_GENRE", rng.choice(cross_pool)))
        if same_g_pool:
            donor_specs.append(("WHOLE_FOREIGN_SAME_GENRE", rng.choice(same_g_pool)))
        if same_a_pool:
            donor_specs.append(("WHOLE_FOREIGN_SAME_AUTHOR", rng.choice(same_a_pool)))

        for arch_name, donor in donor_specs:
            d_ch = donor["chapters"][len(donor["chapters"]) // 2]
            d_paras = split_raw_paragraphs(d_ch["text"])
            if len(d_paras) < 3:
                continue
            records.append(
                {
                    "sample_id": f"{suite_name}::b{vb['book_id']}::{arch_name}",
                    "book_id": vb["book_id"],
                    "book_title": vb["title"],
                    "genre": vb["genre"],
                    "archetype": arch_name,
                    "chapter_label": 1,
                    "is_soup": 0,
                    "cut_para_idx": 0,
                    "para_labels": [1] * len(d_paras),
                    "anchor_texts": anchors,
                    "prev_tail": base_prev_tail,
                    "paragraphs": d_paras,
                }
            )

        # 3. Mid-Chapter Splice (prefix from host book + suffix from foreign donor)
        splice_donor_pool = same_g_pool or cross_pool
        if splice_donor_pool and len(base_paras) >= 8:
            s_donor = rng.choice(splice_donor_pool)
            s_ch = s_donor["chapters"][-1]
            s_paras = split_raw_paragraphs(s_ch["text"])
            if len(s_paras) >= 6:
                cut_idx = max(3, min(len(base_paras) - 3, len(base_paras) // 2))
                tail_take = min(len(s_paras), max(4, len(base_paras) - cut_idx))
                spliced = base_paras[:cut_idx] + s_paras[:tail_take]
                p_labels = [0] * cut_idx + [1] * tail_take
                records.append(
                    {
                        "sample_id": f"{suite_name}::b{vb['book_id']}::MID_SPLICE_TAIL",
                        "book_id": vb["book_id"],
                        "book_title": vb["title"],
                        "genre": vb["genre"],
                        "archetype": "MID_SPLICE_TAIL",
                        "chapter_label": 2,
                        "is_soup": 0,
                        "cut_para_idx": cut_idx,
                        "para_labels": p_labels,
                        "anchor_texts": anchors,
                        "prev_tail": base_prev_tail,
                        "paragraphs": spliced,
                    }
                )

        # 4. Multi-Book Fragment Soup (shuffled disjoint paragraphs from >=3 foreign books)
        other_books = [ob for ob in valid_books if ob["book_id"] != vb["book_id"]]
        if len(other_books) >= 3:
            chosen_donors = rng.sample(other_books, min(5, len(other_books)))
            soup_paras: list[str] = []
            for ob in chosen_donors:
                och = ob["chapters"][len(ob["chapters"]) // 2]
                ops = [p for p in split_raw_paragraphs(och["text"]) if len(p) >= 24]
                if ops:
                    soup_paras.extend(rng.sample(ops, min(3, len(ops))))
            rng.shuffle(soup_paras)
            if len(soup_paras) >= 6:
                records.append(
                    {
                        "sample_id": f"{suite_name}::b{vb['book_id']}::FRAGMENT_SOUP",
                        "book_id": vb["book_id"],
                        "book_title": vb["title"],
                        "genre": vb["genre"],
                        "archetype": "FRAGMENT_SOUP",
                        "chapter_label": 3,
                        "is_soup": 1,
                        "cut_para_idx": 0,
                        "para_labels": [1] * len(soup_paras),
                        "anchor_texts": anchors,
                        "prev_tail": base_prev_tail,
                        "paragraphs": soup_paras,
                    }
                )

    return records


def build_wild_noise_stress_records(holdout_records: Sequence[dict[str, Any]]) -> list[dict[str, Any]]:
    """Build 6th blind suite WildNoise-Stress by symmetrically perturbing 100% of Holdout-100 records with N1-N6 wild noise."""
    stressed: list[dict[str, Any]] = []
    for rec in holdout_records:
        copy_rec = {
            **rec,
            "sample_id": f"WildNoise-Stress::{rec['sample_id']}",
            "paragraphs": list(rec["paragraphs"]),
            "para_labels": list(rec["para_labels"]),
            "anchor_texts": list(rec.get("anchor_texts") or []),
        }
        rng = _stable_rng(f"v10_wild_noise_stress::{rec['sample_id']}")
        apply_symmetric_wild_noise_immunization(copy_rec, rng=rng, wild_noise_prob=1.0)
        stressed.append(copy_rec)
    return stressed


def load_live_pirate_records(pirate_path: Path, kouwen_path: Path | None = None) -> list[dict[str, Any]]:
    """Load real-world LivePirate benchmark cases (clean controls + real pirate corruptions)."""
    if not pirate_path.is_file():
        return []
    data = json.loads(pirate_path.read_text(encoding="utf-8"))
    records: list[dict[str, Any]] = []
    book_seq = 0

    def _ingest_book_group(group: Sequence[dict[str, Any]], default_dirty: bool | None) -> None:
        nonlocal book_seq
        for b in group:
            book_seq += 1
            b_title = normalize_title(b.get("bookName") or b.get("title") or f"pirate_{book_seq}")
            chs = b.get("chapters", [])
            raw_anchors = [str(a.get("text", "")) for a in (b.get("anchors") or []) if str(a.get("text", "")).strip()]
            clean_chs = [c for c in chs if not c.get("isDirty", False) and str(c.get("text", "")).strip()]
            anchors = raw_anchors[:4] if raw_anchors else [str(c.get("text", "")) for c in clean_chs[:4]]

            for idx_c, ch in enumerate(chs):
                txt = str(ch.get("text", "")).strip()
                paras = split_raw_paragraphs(txt)
                if len(paras) < 2:
                    continue
                is_dirty = bool(ch.get("isDirty", default_dirty if default_dirty is not None else False))
                if "chapter_label" in ch:
                    lbl = int(ch["chapter_label"])
                else:
                    lbl = (3 if ch.get("isSoup") else 2 if int(ch.get("cut_para_idx", -1)) > 0 else 1) if is_dirty else 0
                cut_idx = int(ch.get("cut_para_idx", ch.get("cutParaIdx", 0 if is_dirty else -1)))
                prev_tail = str(ch.get("prev_tail") or "")
                if not prev_tail and idx_c > 0 and not chs[idx_c - 1].get("isDirty", False):
                    prev_tail = extract_prev_tail(str(chs[idx_c - 1].get("text", "")))

                p_labels = ch.get("para_labels")
                if not p_labels:
                    if not is_dirty:
                        p_labels = [0] * len(paras)
                    elif 0 < cut_idx < len(paras):
                        p_labels = [0] * cut_idx + [1] * (len(paras) - cut_idx)
                    else:
                        p_labels = [1] * len(paras)

                records.append(
                    {
                        "sample_id": f"LivePirate::b{book_seq}::c{idx_c}",
                        "book_id": 100_000 + book_seq,
                        "book_title": b_title,
                        "genre": str(b.get("genre", "live_pirate")),
                        "archetype": str(ch.get("archetype") or ("LIVE_PIRATE_DIRTY" if is_dirty else "CLEAN_CONTIGUOUS")),
                        "chapter_label": lbl,
                        "is_soup": 1 if (lbl == 3 or ch.get("isSoup")) else 0,
                        "cut_para_idx": cut_idx if is_dirty else -1,
                        "para_labels": p_labels,
                        "anchor_texts": anchors,
                        "prev_tail": prev_tail,
                        "paragraphs": paras,
                    }
                )

    if isinstance(data, dict):
        if "controls" in data or "livePirateBooks" in data:
            _ingest_book_group(data.get("controls", []), default_dirty=False)
            _ingest_book_group(data.get("livePirateBooks", []), default_dirty=None)
        elif "samples" in data:
            for idx_s, s in enumerate(data["samples"]):
                paras = s.get("paragraphs") or split_raw_paragraphs(str(s.get("text", "")))
                if not paras:
                    continue
                lbl = int(s.get("chapter_label", 1 if s.get("isDirty") else 0))
                records.append(
                    {
                        "sample_id": str(s.get("sample_id", f"LivePirate::s{idx_s}")),
                        "book_id": int(s.get("book_id", 200_000 + idx_s)),
                        "book_title": str(s.get("book_title", "")),
                        "genre": str(s.get("genre", "live_pirate")),
                        "archetype": str(s.get("archetype", "LIVE_PIRATE")),
                        "chapter_label": lbl,
                        "is_soup": int(s.get("is_soup", 1 if lbl == 3 else 0)),
                        "cut_para_idx": int(s.get("cut_para_idx", -1)),
                        "para_labels": s.get("para_labels") or ([0] * len(paras) if lbl == 0 else [1] * len(paras)),
                        "anchor_texts": s.get("anchor_texts") or [],
                        "prev_tail": str(s.get("prev_tail") or ""),
                        "paragraphs": paras,
                    }
                )
        elif "books" in data:
            _ingest_book_group(data["books"], default_dirty=None)

    return records


# ---------------------------------------------------------------------------
# Zero-SemLock Multi-Process ONNX Runtime Runner
# ---------------------------------------------------------------------------


def _run_ort_subprocess_worker(
    shard_in: Path,
    shard_out: Path,
    onnx_path: Path,
    config_path: Path,
    seq_len: int,
    full_seq_len: int,
    max_paras: int,
) -> None:
    cfg_payload = json.loads(config_path.read_text(encoding="utf-8"))
    thresholds = cfg_payload.get("thresholds", cfg_payload)
    indexed_recs: list[tuple[int, dict[str, Any]]] = []
    with shard_in.open("r", encoding="utf-8") as f:
        for line in f:
            s = line.strip()
            if not s:
                continue
            orig_idx, rec = json.loads(s)
            indexed_recs.append((int(orig_idx), rec))

    preds = cal_mod._ort_worker_chunk(
        (
            str(onnx_path),
            indexed_recs,
            seq_len,
            max_paras,
            full_seq_len,
            thresholds,
            2,
            384,
        )
    )
    # Convert numpy arrays to compact lists for JSON IPC
    with shard_out.open("w", encoding="utf-8") as f_out:
        for orig_idx, p in preds:
            serial = dict(p)
            serial["chapter_probs"] = [float(x) for x in p["chapter_probs"]]
            serial["para_contam_probs"] = [float(x) for x in p["para_contam_probs"]]
            serial["cut_probs"] = [float(x) for x in p["cut_probs"]]
            serial.pop("para_probes", None)
            f_out.write(json.dumps([orig_idx, serial], ensure_ascii=False) + "\n")


def run_ort_predictions_multiprocess(
    onnx_path: Path,
    config_path: Path,
    records: Sequence[dict[str, Any]],
    thresholds: dict[str, Any],
    seq_len: int = 1280,
    full_seq_len: int = 2048,
    max_paras: int = 96,
    workers: int = 6,
) -> list[dict[str, Any]]:
    if not records:
        return []
    eff_workers = max(1, min(int(workers), len(records) // 24 or 1))
    if eff_workers <= 1:
        tokenizer = get_default_tokenizer()
        return cal_mod.collect_ort_predictions(
            onnx_path=onnx_path,
            val_records=records,
            tokenizer=tokenizer,
            seq_len=seq_len,
            max_paras=max_paras,
            ort_workers=1,
            adaptive_full_seq_len=full_seq_len,
            retry_thresholds=thresholds,
            mem_dim=384,
        )

    tmp_dir = Path(f"/tmp/v10_ort_eval_{os.getpid()}_{int(time.time() * 1000)}")
    tmp_dir.mkdir(parents=True, exist_ok=True)
    try:
        by_book: dict[int, list[tuple[int, dict[str, Any]]]] = defaultdict(list)
        for idx, rec in enumerate(records):
            by_book[int(rec["book_id"])].append((idx, rec))
        shards: list[list[tuple[int, dict[str, Any]]]] = [[] for _ in range(eff_workers)]
        for b_i, grp in enumerate(sorted(by_book.values(), key=lambda g: -len(g))):
            shards[b_i % eff_workers].extend(grp)
        non_empty = [s for s in shards if s]

        procs: list[subprocess.Popen[bytes]] = []
        out_files: list[Path] = []
        for wi, shard in enumerate(non_empty):
            s_in = tmp_dir / f"in_{wi}.jsonl"
            s_out = tmp_dir / f"out_{wi}.jsonl"
            out_files.append(s_out)
            with s_in.open("w", encoding="utf-8") as f:
                for orig_idx, rec in shard:
                    f.write(json.dumps([orig_idx, rec], ensure_ascii=False) + "\n")
            cmd = [
                sys.executable,
                str(Path(__file__).resolve()),
                "--worker-in",
                str(s_in),
                "--worker-out",
                str(s_out),
                "--int8-onnx",
                str(onnx_path),
                "--config-json",
                str(config_path),
                "--seq-len",
                str(seq_len),
                "--full-seq-len",
                str(full_seq_len),
                "--max-paras",
                str(max_paras),
            ]
            procs.append(subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE))

        for wi, p in enumerate(procs):
            _, err_b = p.communicate()
            if p.returncode != 0:
                raise RuntimeError(f"ORT eval worker {wi} failed: {err_b.decode('utf-8', 'replace')[-800:]}")

        ordered: list[dict[str, Any] | None] = [None] * len(records)
        for s_out in out_files:
            with s_out.open("r", encoding="utf-8") as f:
                for line in f:
                    if not line.strip():
                        continue
                    orig_idx, pred = json.loads(line)
                    pred["chapter_probs"] = np.asarray(pred["chapter_probs"], dtype=np.float32)
                    pred["para_contam_probs"] = np.asarray(pred["para_contam_probs"], dtype=np.float32)
                    pred["cut_probs"] = np.asarray(pred["cut_probs"], dtype=np.float32)
                    ordered[int(orig_idx)] = pred
        return [p for p in ordered if p is not None]
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)


def summarize_suite_metrics(
    records: Sequence[dict[str, Any]],
    preds: Sequence[dict[str, Any]],
    thresholds: dict[str, Any],
) -> dict[str, Any]:
    base = cal_mod.evaluate_validator_rule(preds, thresholds, compute_auc=True)
    arch_diag = cal_mod.compute_archetype_diagnostics(preds, thresholds)

    cut_pm1_hits = 0
    cut_gt0_total = 0
    clean_books_total: set[int] = set()
    clean_books_fp: set[int] = set()

    for rec, p in zip(records, preds):
        is_wrong, cut_pred, _ = cal_mod._eval_single_pred(p, thresholds)
        if int(p["chapter_label"]) == 0:
            bid = int(rec["book_id"])
            clean_books_total.add(bid)
            if is_wrong:
                clean_books_fp.add(bid)
        if int(p["cut_para_idx"]) > 0:
            cut_gt0_total += 1
            pred_c = cut_pred
            if pred_c is None and p["num_slots"] > 0:
                pred_c = int(np.argmax(p["cut_probs"][: p["num_slots"]]))
            if pred_c is not None and abs(pred_c - int(p["cut_para_idx"])) <= 1:
                cut_pm1_hits += 1

    zero_fp_book_rate = (
        float((len(clean_books_total) - len(clean_books_fp)) / len(clean_books_total))
        if clean_books_total
        else float("nan")
    )
    return {
        "totalSamples": len(preds),
        "uniqueBooks": len({int(r["book_id"]) for r in records}),
        "binaryAnomalyF1": round(float(base["binary_anomaly_f1"]), 4),
        "chapterMacroF1": round(float(base["chapter_macro_f1"]), 4),
        "cleanFpr": round(float(base["clean_fpr"]), 4),
        "cleanContiguousFpr": round(float(base["clean_contiguous_fpr"]), 4),
        "soupRecall": None if math.isnan(base["soup_recall"]) else round(float(base["soup_recall"]), 4),
        "cutAccPm1": round(float(cut_pm1_hits / cut_gt0_total), 4) if cut_gt0_total > 0 else None,
        "booksZeroFpRate": None if math.isnan(zero_fp_book_rate) else round(zero_fp_book_rate, 4),
        "perArchetype": arch_diag,
    }


def _load_books_from_path(path: Path) -> list[dict[str, Any]]:
    if not path.is_file():
        return []
    if path.suffix == ".jsonl":
        books = []
        with path.open("r", encoding="utf-8") as f:
            for ln in f:
                if ln.strip():
                    books.append(json.loads(ln))
        return books
    data = json.loads(path.read_text(encoding="utf-8"))
    if isinstance(data, dict):
        return list(data.get("books", []))
    return list(data) if isinstance(data, list) else []


def write_markdown_report(report: dict[str, Any], out_md: Path) -> None:
    lines = [
        "# V10 双盲六套基准集（含 WildNoise-Stress 抗噪压力）统一验收报告",
        "",
        f"- 模型权重 (`INT8` L10+L11 FP32 混合精度): `{report['int8Onnx']}`",
        f"- 冻结阈值配置: `{report['configJson']}`",
        "",
        "## 一、六大盲测集核心指标总表",
        "",
        "| 盲测集 | 样本数 | 书籍数 | Binary F1 | Clean FPR | Cut(±1) | 零误报整书率 |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for s_name, m in report.get("suites", {}).items():
        if m.get("status") != "EVALUATED":
            lines.append(f"| {s_name} | - | - | `{m.get('status')}` | - | - | - |")
            continue
        f1_s = f"{m['binaryAnomalyF1']*100:.2f}%"
        fpr_s = f"{m['cleanFpr']*100:.2f}%"
        cut_s = f"{m['cutAccPm1']*100:.2f}%" if m.get("cutAccPm1") is not None else "-"
        zfp_s = f"{m['booksZeroFpRate']*100:.2f}%" if m.get("booksZeroFpRate") is not None else "-"
        lines.append(
            f"| {s_name} | {m['totalSamples']} | {m['uniqueBooks']} | **{f1_s}** | **{fpr_s}** | {cut_s} | {zfp_s} |"
        )
    lines.extend(
        [
            "",
            "## 二、历史基线对照 (`V8` / `V9-v2` / `V9-v3`)",
            "",
            "- `V8 ARM64`: Holdout-100 F1 = `84.31%`, WideSpan-40 Cross F1 = `93.28%`",
            "- `V9-v2 (6L-384d)`: Holdout-100 F1 = `81.60%` (`FPR=2.24%`), LivePirate F1 = `97.52%` (`FPR=3.51%`)",
            "- `V9-v3 (12L-768d)`: Holdout-100 F1 = `71.33%` (`FPR=3.18%`), LivePirate F1 = `98.74%`, Cut(±1) = `98.70%`",
            "",
        ]
    )
    out_md.parent.mkdir(parents=True, exist_ok=True)
    out_md.write_text("\n".join(lines) + "\n", encoding="utf-8")


def main(argv: Sequence[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description="Stage 6/7 V10 Calibration, L10+L11 Mixed-Precision Export & 5-Suite Blind Eval.")
    parser.add_argument("--checkpoint", type=Path, default=None, help="Optional .pt checkpoint to export & calibrate first.")
    parser.add_argument("--run-calibrate", action="store_true", help="Run Stage 6 val-only calibration + L10+L11 FP32 INT8 export.")
    parser.add_argument("--val-path", type=Path, default=REPO_ROOT / "ml/data_cache_v10/val.jsonl")
    parser.add_argument("--full-chapter-val-path", type=Path, default=REPO_ROOT / "ml/data_cache_v10/val_full_chapter.jsonl")
    parser.add_argument("--audit-manifest", type=Path, default=REPO_ROOT / "ml/data_cache_v10/audit_manifest.jsonl")
    parser.add_argument("--exclude-last-n-layers", type=int, default=2, choices=(0, 1, 2, 3), help="Default 2 keeps L10+L11 in FP32.")
    parser.add_argument("--int8-onnx", type=Path, default=REPO_ROOT / "ml/checkpoints/v10_student/calibrated/model_quantized.onnx")
    parser.add_argument("--config-json", type=Path, default=REPO_ROOT / "ml/checkpoints/v10_student/calibrated/config.json")
    parser.add_argument("--out-dir", type=Path, default=REPO_ROOT / "ml/checkpoints/v10_student/blind_eval")
    parser.add_argument("--holdout-path", type=Path, default=DEFAULT_HOLDOUT_100_PATH)
    parser.add_argument("--widespan-path", type=Path, default=DEFAULT_WIDESPAN_40_PATH)
    parser.add_argument("--live-pirate-path", type=Path, default=DEFAULT_LIVE_PIRATE_PATH)
    parser.add_argument("--blind-1000-path", type=Path, default=DEFAULT_BLIND_1000_V2_PATH)
    parser.add_argument("--complete-202-path", type=Path, default=DEFAULT_COMPLETE_202_PATH)
    parser.add_argument("--max-books-per-suite", type=int, default=0, help="Optional cap for rapid sanity checks (0 = full suite).")
    parser.add_argument("--workers", type=int, default=min(6, os.cpu_count() or 4))
    parser.add_argument("--seq-len", type=int, default=1280)
    parser.add_argument("--full-seq-len", type=int, default=2048)
    parser.add_argument("--max-paras", type=int, default=96)
    parser.add_argument("--smoke-check", action="store_true", help="Verify all 5 blind suite files & record builders without needing trained V10 checkpoint yet.")
    parser.add_argument("--worker-in", type=Path, default=None, help=argparse.SUPPRESS)
    parser.add_argument("--worker-out", type=Path, default=None, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    if args.worker_in is not None and args.worker_out is not None:
        _run_ort_subprocess_worker(
            shard_in=args.worker_in,
            shard_out=args.worker_out,
            onnx_path=args.int8_onnx,
            config_path=args.config_json,
            seq_len=args.seq_len,
            full_seq_len=args.full_seq_len,
            max_paras=args.max_paras,
        )
        return

    suite_files = {
        "Holdout-100": args.holdout_path,
        "WideSpan-40": args.widespan_path,
        "LivePirate": args.live_pirate_path,
        "Blind-1000-v2": args.blind_1000_path,
        "Complete-202": args.complete_202_path,
    }

    if args.smoke_check:
        smoke_report: dict[str, Any] = {"mode": "SMOKE_CHECK", "suites": {}}
        for name, spath in suite_files.items():
            exists = spath.is_file()
            sample_records = 0
            book_cnt = 0
            if exists:
                if name == "LivePirate":
                    recs = load_live_pirate_records(spath, DEFAULT_KOUWEN_TAIL_PATH)
                    sample_records = len(recs)
                    book_cnt = len({r["book_id"] for r in recs})
                elif spath.suffix == ".jsonl":
                    sample_books: list[dict[str, Any]] = []
                    with spath.open("r", encoding="utf-8") as f:
                        for ln in f:
                            if ln.strip():
                                if len(sample_books) < 3:
                                    sample_books.append(json.loads(ln))
                                book_cnt += 1
                    sample_records = len(build_suite_eval_records(sample_books, name, max_books=3, full_book_mode=True))
                else:
                    all_b = _load_books_from_path(spath)
                    book_cnt = len(all_b)
                    sample_records = len(build_suite_eval_records(all_b[:3], name, max_books=3))
            smoke_report["suites"][name] = {
                "path": str(spath),
                "exists": exists,
                "totalBooksOrGroups": book_cnt,
                "smokeBuiltRecordsFrom3Books": sample_records,
            }
        wn_src_path = args.holdout_path if args.holdout_path.is_file() else args.blind_1000_path
        if wn_src_path.is_file():
            hb = _load_books_from_path(wn_src_path)[:3]
            h_recs = build_suite_eval_records(hb, "Holdout-100", max_books=3)
            wn_recs = build_wild_noise_stress_records(h_recs)
            smoke_report["suites"]["WildNoise-Stress"] = {
                "path": f"derived_from::{wn_src_path}",
                "exists": True,
                "totalBooksOrGroups": 100 if wn_src_path == args.blind_1000_path else len(hb),
                "smokeBuiltRecordsFrom3Books": len(wn_recs),
            }
        print("V10_BLIND_EVAL_SMOKE_OK:", json.dumps(smoke_report, ensure_ascii=False, indent=2), flush=True)
        return

    if args.run_calibrate:
        if args.checkpoint is None:
            raise ValueError("--checkpoint is required when --run-calibrate is set")
        cal_dir = args.int8_onnx.parent
        cal_argv = [
            "--checkpoint",
            str(args.checkpoint),
            "--val-path",
            str(args.val_path),
            "--full-chapter-val-path",
            str(args.full_chapter_val_path),
            "--audit-manifest",
            str(args.audit_manifest),
            "--out-dir",
            str(cal_dir),
            "--int8-out",
            str(args.int8_onnx),
            "--config-out",
            str(args.config_json),
            "--ort-workers",
            "1",
            "--exclude-last-n-layers",
            str(args.exclude_last_n_layers),
            "--seq-len",
            str(args.seq_len),
            "--full-seq-len",
            str(args.full_seq_len),
            "--max-paras",
            str(args.max_paras),
        ]
        cal_mod.main(cal_argv)

    if not args.int8_onnx.is_file() or not args.config_json.is_file():
        raise FileNotFoundError(
            f"Missing calibrated INT8 ONNX ({args.int8_onnx}) or config.json ({args.config_json})."
        )

    t0 = time.monotonic()
    cfg_payload = json.loads(args.config_json.read_text(encoding="utf-8"))
    thresholds = cfg_payload.get("thresholds", cfg_payload)

    suite_results: dict[str, Any] = {}
    holdout_cached_recs: list[dict[str, Any]] = []
    for s_name, spath in suite_files.items():
        if not spath.is_file():
            suite_results[s_name] = {"status": "MISSING_FILE", "path": str(spath)}
            continue
        ts = time.monotonic()
        if s_name == "LivePirate":
            recs = load_live_pirate_records(spath, DEFAULT_KOUWEN_TAIL_PATH)
        else:
            books = _load_books_from_path(spath)
            recs = build_suite_eval_records(
                books,
                suite_name=s_name,
                max_books=args.max_books_per_suite,
                full_book_mode=(s_name == "Complete-202"),
            )
            if s_name == "Holdout-100":
                holdout_cached_recs = recs
            elif s_name == "Blind-1000-v2" and not holdout_cached_recs:
                holdout_cached_recs = build_suite_eval_records(
                    books[: (args.max_books_per_suite if args.max_books_per_suite > 0 else 100)],
                    suite_name="WildNoise-Base-100",
                    max_books=(args.max_books_per_suite if args.max_books_per_suite > 0 else 100),
                )
        preds = run_ort_predictions_multiprocess(
            onnx_path=args.int8_onnx,
            config_path=args.config_json,
            records=recs,
            thresholds=thresholds,
            seq_len=args.seq_len,
            full_seq_len=args.full_seq_len,
            max_paras=args.max_paras,
            workers=args.workers,
        )
        metrics = summarize_suite_metrics(recs, preds, thresholds)
        metrics["status"] = "EVALUATED"
        metrics["elapsedSec"] = round(time.monotonic() - ts, 2)
        suite_results[s_name] = metrics
        print(f"[BLIND-EVAL] {s_name}: {json.dumps(metrics, ensure_ascii=False)}", flush=True)

    if holdout_cached_recs:
        ts_wn = time.monotonic()
        wn_recs = build_wild_noise_stress_records(holdout_cached_recs)
        wn_preds = run_ort_predictions_multiprocess(
            onnx_path=args.int8_onnx,
            config_path=args.config_json,
            records=wn_recs,
            thresholds=thresholds,
            seq_len=args.seq_len,
            full_seq_len=args.full_seq_len,
            max_paras=args.max_paras,
            workers=args.workers,
        )
        wn_metrics = summarize_suite_metrics(wn_recs, wn_preds, thresholds)
        wn_metrics["status"] = "EVALUATED"
        wn_metrics["elapsedSec"] = round(time.monotonic() - ts_wn, 2)
        h_m = suite_results.get("Holdout-100", {})
        if h_m.get("status") != "EVALUATED":
            base_preds = run_ort_predictions_multiprocess(
                onnx_path=args.int8_onnx,
                config_path=args.config_json,
                records=holdout_cached_recs,
                thresholds=thresholds,
                seq_len=args.seq_len,
                full_seq_len=args.full_seq_len,
                max_paras=args.max_paras,
                workers=args.workers,
            )
            h_m = {**summarize_suite_metrics(holdout_cached_recs, base_preds, thresholds), "status": "EVALUATED"}
        if h_m.get("status") == "EVALUATED":
            d_fpr = round(float(wn_metrics["cleanFpr"]) - float(h_m["cleanFpr"]), 4)
            d_f1 = round(float(wn_metrics["binaryAnomalyF1"]) - float(h_m["binaryAnomalyF1"]), 4)
            wn_metrics["deltaCleanFprVsHoldout"] = d_fpr
            wn_metrics["deltaBinaryF1VsHoldout"] = d_f1
            wn_metrics["wildNoiseStressGatePass"] = bool(d_fpr <= 0.004 and d_f1 >= -0.003)
        suite_results["WildNoise-Stress"] = wn_metrics
        print(f"[BLIND-EVAL] WildNoise-Stress: {json.dumps(wn_metrics, ensure_ascii=False)}", flush=True)

    args.out_dir.mkdir(parents=True, exist_ok=True)
    report_json = args.out_dir / "v10_blind_eval_report.json"
    report_md = args.out_dir / "v10_blind_eval_report.md"
    report_payload = {
        "int8Onnx": str(args.int8_onnx),
        "configJson": str(args.config_json),
        "historicalBaselines": HISTORICAL_BASELINES,
        "suites": suite_results,
        "totalElapsedSec": round(time.monotonic() - t0, 2),
    }
    report_json.write_text(json.dumps(report_payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    write_markdown_report(report_payload, report_md)
    print(f"V10_BLIND_EVAL_ALL_DONE: json={report_json} md={report_md}", flush=True)


if __name__ == "__main__":
    main()
