#!/usr/bin/env python3
"""Two-stage student training & Pure-7B distillation pipeline for V9 NovelGuardNet.

Implements:
- Exact backbone & ONNX contract: NovelGuardConfig(num_adv_books=400, num_adv_genres=16)
  with strict book_id / genre_id bounds checks.
- Pure-7B Core 3x oversampling + weakly-supervised teacher probe/gain/soft-BCE distillation
  masked cleanly to teacher-distilled paragraphs.
- Strict fail-loud guard on missing/incomplete teacher_soft_labels.jsonl unless
  --dry-run --allow-missing-teacher is explicitly passed.
- Sequential 2-step anchor_texts memory rollout + 50%-batch mismatched-book negative memory
  sampling for style_match & ttt_embed learning without same-author label contradiction.
- Dual-view desensitized_paragraphs style invariance + linear 0.0 -> 0.5 GRL annealing.
- Two-stage sequence curriculum (Stage 1: 1024; Stage 2: [1280, 2048, 4096]) with gradient
  checkpointing and float32-safe loss/norm/softmax/GRL/probe computation.
"""

from __future__ import annotations

import argparse
from dataclasses import asdict
import json
import math
from pathlib import Path
import random
import re
import sys
import time
import zlib
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np
from sklearn.metrics import f1_score, roc_auc_score
import torch
import torch.nn as nn
import torch.nn.functional as F
from torch.utils.data import DataLoader, Dataset

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.model.novel_guard_net import (  # noqa: E402
    NovelGuardConfig,
    NovelGuardNet,
    rms_norm,
)
from ml.model.tokenizer import V9Tokenizer, get_default_tokenizer  # noqa: E402
from ml.prep.zstd_stream import open_zst_text  # noqa: E402

DEFAULT_TRAIN_PATH = REPO_ROOT / "ml/data_cache_clean/train.jsonl"
DEFAULT_VAL_PATH = REPO_ROOT / "ml/data_cache_clean/val.jsonl"
DEFAULT_TEACHER_PATH = REPO_ROOT / "ml/data_cache_clean/teacher_soft_labels.jsonl"
DEFAULT_AUDIT_MANIFEST_PATH = REPO_ROOT / "ml/data_cache_clean/audit_manifest.jsonl"
DEFAULT_CKPT_DIR = REPO_ROOT / "ml/checkpoints"

REQUIRED_SAMPLE_KEYS = (
    "sample_id",
    "book_id",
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

REQUIRED_TEACHER_KEYS = (
    "sample_id",
    "para_g_total",
    "para_g_book",
    "para_g_local",
    "para_r_book",
    "para_r_local",
    "para_r_sink",
    "cusum_cut_idx",
    "min_g_cut_idx",
)

# Prioritize clean-chapter stability paired with raised VIP_SOUP/WF weights and hard-FP focal penalties.
CHAPTER_CLASS_WEIGHTS = (1.50, 1.05, 1.05, 1.00, 1.25)
STAGE2B_CHAPTER_CLASS_WEIGHTS = (2.00, 1.00, 1.05, 1.15, 1.20)
STAGE2C_CHAPTER_CLASS_WEIGHTS = (1.55, 1.20, 1.25, 1.15, 1.20)
STAGE2B_FROZEN_EXACT_NAMES = frozenset({"sink_embed", "prefix_slot_embed"})
STAGE2B_FROZEN_PREFIXES = (
    "word_embeddings.",
    "token_type_embeddings.",
    "segment_embeddings.",
    "mem_in_proj.",
    "layers.0.",
    "layers.1.",
    "layers.2.",
    "layers.3.",
    "layers.4.",
    "layers.5.",
    "layers.6.",
    "layers.7.",
    "layers.8.",
)
STAGE2C_FROZEN_PREFIXES = (
    "word_embeddings.",
    "token_type_embeddings.",
    "segment_embeddings.",
    "layers.0.",
    "layers.1.",
    "layers.2.",
    "layers.3.",
    "layers.4.",
    "layers.5.",
)


def set_seed(seed: int) -> None:
    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)


def resolve_device(device_arg: str) -> torch.device:
    if device_arg == "cpu":
        return torch.device("cpu")
    if device_arg == "cuda":
        if not torch.cuda.is_available():
            raise RuntimeError("--device cuda requested, but CUDA is unavailable")
        return torch.device("cuda")
    if device_arg == "mps":
        if not torch.backends.mps.is_available():
            raise RuntimeError("--device mps requested, but MPS is unavailable")
        return torch.device("mps")
    raise ValueError(f"Unsupported --device {device_arg!r}; expected one of cpu, cuda, mps")


def build_student_config(
    num_adv_books: int = 400,
    num_adv_genres: int = 16,
    arch: str = "small",
) -> NovelGuardConfig:
    """Build NovelGuardConfig for either small (6L-384d) or base (12L-768d, mem_dim=384) student."""
    if arch == "base":
        return NovelGuardConfig(
            vocab_size=12000,
            hidden_size=768,
            mem_dim=384,
            num_hidden_layers=12,
            num_attention_heads=12,
            intermediate_size=3072,
            num_style_mem=8,
            num_plot_mem=16,
            probe_layers=(9, 10, 11),
            head_hidden_size=256,
            num_adv_books=num_adv_books,
            num_adv_genres=num_adv_genres,
        )
    if arch != "small":
        raise ValueError(f"Unsupported arch={arch!r}; expected 'small' or 'base'")
    return NovelGuardConfig(
        vocab_size=12000,
        hidden_size=384,
        mem_dim=384,
        num_hidden_layers=6,
        num_attention_heads=6,
        intermediate_size=1536,
        num_style_mem=8,
        num_plot_mem=16,
        num_adv_books=num_adv_books,
        num_adv_genres=num_adv_genres,
    )


def enable_layer_grad_checkpointing(model: NovelGuardNet) -> None:
    """Enable activation checkpointing on RoFormerV2 layers without modifying novel_guard_net.py."""
    if getattr(model, "_train_grad_ckpt_enabled", False):
        return
    for layer in model.layers:
        orig_forward = layer.forward

        def _make_wrapped(mod: nn.Module, fn: Any) -> Any:
            def _wrapped(
                hidden_states: torch.Tensor,
                cos_pos: torch.Tensor,
                sin_pos: torch.Tensor,
                attn_bias: torch.Tensor,
                para_q_idx: Optional[torch.Tensor] = None,
            ) -> Tuple[torch.Tensor, Optional[torch.Tensor]]:
                if mod.training and torch.is_grad_enabled() and hidden_states.requires_grad:
                    return torch.utils.checkpoint.checkpoint(
                        fn,
                        hidden_states,
                        cos_pos,
                        sin_pos,
                        attn_bias,
                        para_q_idx,
                        use_reentrant=False,
                    )
                return fn(hidden_states, cos_pos, sin_pos, attn_bias, para_q_idx=para_q_idx)

            return _wrapped

        layer.forward = _make_wrapped(layer, orig_forward)  # type: ignore[method-assign]
    model._train_grad_ckpt_enabled = True  # type: ignore[attr-defined]


def is_stage2b_frozen_param(name: str) -> bool:
    """Return True if parameter belongs to the 60 pre-layer-9 frozen tensors in Stage 2b."""
    return name in STAGE2B_FROZEN_EXACT_NAMES or name.startswith(STAGE2B_FROZEN_PREFIXES)


def is_stage2c_frozen_param(name: str) -> bool:
    """Return True if parameter belongs to layers.0..5/embeddings/slot-embeds frozen in Stage 2c."""
    return name in STAGE2B_FROZEN_EXACT_NAMES or name.startswith(STAGE2C_FROZEN_PREFIXES)


def wrap_frozen_prefix_layers_no_grad(model: NovelGuardNet, freeze_until_layer: int = 9) -> int:
    """Wrap layers[0..freeze_until_layer-1].forward in torch.no_grad() to avoid prefix graph retention."""
    if getattr(model, "_prefix_no_grad_wrapped", False):
        return 0
    wrapped_count = 0
    for idx in range(min(freeze_until_layer, len(model.layers))):
        layer = model.layers[idx]
        orig_forward = layer.forward

        def _make_no_grad_forward(fn: Any) -> Any:
            def _wrapped(*args: Any, **kwargs: Any) -> Any:
                with torch.no_grad():
                    return fn(*args, **kwargs)

            return _wrapped

        layer.forward = _make_no_grad_forward(orig_forward)  # type: ignore[method-assign]
        wrapped_count += 1
    model._prefix_no_grad_wrapped = True  # type: ignore[attr-defined]
    return wrapped_count


def load_jsonl_records(
    path: Path,
    config: NovelGuardConfig,
    max_samples: int = 0,
    split_name: str = "dataset",
) -> List[Dict[str, Any]]:
    """Load and strictly validate train/val JSONL records and ID bounds."""
    if not path.is_file():
        raise FileNotFoundError(f"Missing {split_name} file: {path}")

    records: List[Dict[str, Any]] = []
    with open_zst_text(path) as f:
        for line_no, raw in enumerate(f, start=1):
            line = raw.strip()
            if not line:
                continue
            rec = json.loads(line)
            for k in REQUIRED_SAMPLE_KEYS:
                if k not in rec:
                    raise ValueError(f"{path}:{line_no} missing required key {k!r}")

            book_id = int(rec["book_id"])
            genre_id = int(rec["genre_id"])
            assert 0 <= book_id < config.num_adv_books, (
                f"{path}:{line_no} book_id={book_id} out of bounds [0, {config.num_adv_books})"
            )
            assert 0 <= genre_id < config.num_adv_genres, (
                f"{path}:{line_no} genre_id={genre_id} out of bounds [0, {config.num_adv_genres})"
            )

            n_paras = len(rec["paragraphs"])
            if n_paras < 1:
                raise ValueError(f"{path}:{line_no} has empty paragraphs")
            if len(rec["para_labels"]) != n_paras:
                raise ValueError(f"{path}:{line_no} para_labels length mismatch")
            if len(rec["desensitized_paragraphs"]) != n_paras:
                raise ValueError(f"{path}:{line_no} desensitized_paragraphs length mismatch")
            if int(rec["chapter_label"]) not in (0, 1, 2, 3, 4):
                raise ValueError(f"{path}:{line_no} invalid chapter_label={rec['chapter_label']}")
            cut_idx = int(rec["cut_para_idx"])
            if cut_idx != -1 and not (0 <= cut_idx < n_paras):
                raise ValueError(f"{path}:{line_no} out-of-range cut_para_idx={cut_idx} for n_paras={n_paras}")

            records.append(rec)
            if max_samples > 0 and len(records) >= max_samples:
                break

    if not records:
        raise ValueError(f"Loaded 0 records from {path}")
    return records


def verify_audit_manifest(
    manifest_path: Path,
    train_records: Sequence[Dict[str, Any]],
    val_records: Sequence[Dict[str, Any]],
) -> set[int]:
    """Enforce 100% PASS verdict coverage in audit_manifest.jsonl for all train/val book_ids."""
    if not manifest_path.is_file():
        raise FileNotFoundError(f"Missing audit manifest file: {manifest_path}")

    verdicts_by_book: Dict[int, set[str]] = {}
    with open_zst_text(manifest_path) as f:
        for line_no, raw in enumerate(f, start=1):
            line = raw.strip()
            if not line:
                continue
            rec = json.loads(line)
            if "book_id" not in rec or "verdict" not in rec:
                raise ValueError(f"{manifest_path}:{line_no} missing required 'book_id' or 'verdict'")
            bid = int(rec["book_id"])
            verdict = str(rec["verdict"]).strip()
            verdicts_by_book.setdefault(bid, set()).add(verdict)

    used_books = {int(r["book_id"]) for r in train_records} | {int(r["book_id"]) for r in val_records}
    missing_books = sorted(bid for bid in used_books if bid not in verdicts_by_book)
    non_pass_books = sorted(
        (bid, sorted(verdicts_by_book[bid]))
        for bid in used_books
        if bid in verdicts_by_book and verdicts_by_book[bid] != {"PASS"}
    )
    if missing_books or non_pass_books:
        raise ValueError(
            f"Audit manifest admission lock failed ({manifest_path}): "
            f"missing_books={missing_books[:20]} (total={len(missing_books)}), "
            f"non_pass_books={non_pass_books[:20]} (total={len(non_pass_books)})"
        )
    return used_books


def _normalize_teacher_arrays(
    t_rec: Dict[str, Any],
    n_orig: int,
    source_desc: str,
) -> Dict[str, Any]:
    """Align teacher arrays to n_orig paragraphs and construct clean paragraph-level validity mask."""
    kept_indices: Optional[List[int]] = None
    for idx_key in ("kept_para_indices", "aligned_para_indices"):
        if idx_key in t_rec and t_rec[idx_key] is not None:
            kept_indices = [int(i) for i in t_rec[idx_key]]
            break

    float_fields = (
        "para_g_total",
        "para_g_book",
        "para_g_local",
        "para_r_book",
        "para_r_local",
        "para_r_sink",
    )
    out_arrays: Dict[str, List[float]] = {}
    valid_mask = [0.0] * n_orig

    if kept_indices is not None:
        for idx in kept_indices:
            if not (0 <= idx < n_orig):
                raise ValueError(f"{source_desc}: kept index {idx} out of [0, {n_orig})")
        for key in float_fields:
            vals = t_rec[key]
            if len(vals) == n_orig:
                arr = [float(v) for v in vals]
            elif len(vals) == len(kept_indices):
                arr = [0.0] * n_orig
                for k_i, v in zip(kept_indices, vals):
                    arr[k_i] = float(v)
            else:
                raise ValueError(
                    f"{source_desc}: field {key} length {len(vals)} matches neither n_orig={n_orig} "
                    f"nor kept_para_indices={len(kept_indices)}"
                )
            if not all(math.isfinite(v) for v in arr):
                raise ValueError(f"{source_desc}: non-finite values in {key}")
            out_arrays[key] = arr

        mask_key = (
            "valid_para_mask"
            if ("valid_para_mask" in t_rec and t_rec["valid_para_mask"] is not None)
            else ("para_valid_mask" if ("para_valid_mask" in t_rec and t_rec["para_valid_mask"] is not None) else None)
        )
        if mask_key is not None:
            v_mask = t_rec[mask_key]
            if len(v_mask) != n_orig:
                raise ValueError(f"{source_desc}: {mask_key} length {len(v_mask)} != {n_orig}")
            valid_mask = [1.0 if float(m) > 0.5 else 0.0 for m in v_mask]
        else:
            for k_i in kept_indices:
                valid_mask[k_i] = 1.0
    else:
        for key in float_fields:
            vals = t_rec[key]
            if len(vals) != n_orig:
                raise ValueError(f"{source_desc}: field {key} length {len(vals)} != n_orig={n_orig}")
            arr = [float(v) for v in vals]
            if not all(math.isfinite(v) for v in arr):
                raise ValueError(f"{source_desc}: non-finite values in {key}")
            out_arrays[key] = arr

        mask_key = (
            "valid_para_mask"
            if ("valid_para_mask" in t_rec and t_rec["valid_para_mask"] is not None)
            else ("para_valid_mask" if ("para_valid_mask" in t_rec and t_rec["para_valid_mask"] is not None) else None)
        )
        if mask_key is not None:
            v_mask = t_rec[mask_key]
            if len(v_mask) != n_orig:
                raise ValueError(f"{source_desc}: {mask_key} length {len(v_mask)} != {n_orig}")
            valid_mask = [1.0 if float(m) > 0.5 else 0.0 for m in v_mask]
        else:
            for i in range(n_orig):
                probe_mass = (
                    abs(out_arrays["para_r_book"][i])
                    + abs(out_arrays["para_r_local"][i])
                    + abs(out_arrays["para_r_sink"][i])
                    + abs(out_arrays["para_g_total"][i])
                )
                valid_mask[i] = 1.0 if probe_mass > 0.0 else 0.0

    for probe_key in ("para_r_book", "para_r_local", "para_r_sink"):
        clamped: List[float] = []
        for i, v in enumerate(out_arrays[probe_key]):
            if valid_mask[i] > 0.5 and (v < -1e-4 or v > 1.0 + 1e-4):
                raise ValueError(f"{source_desc}: {probe_key}[{i}]={v} outside [0, 1]")
            clamped.append(min(1.0, max(0.0, v)))
        out_arrays[probe_key] = clamped

    return {
        **out_arrays,
        "valid_para_mask": valid_mask,
        "cusum_cut_idx": int(t_rec["cusum_cut_idx"]),
        "min_g_cut_idx": int(t_rec["min_g_cut_idx"]),
        "teacher_model": str(t_rec.get("teacher_model", "unknown")),
    }


def load_teacher_soft_labels(
    teacher_path: Path,
    train_records: Sequence[Dict[str, Any]],
    dry_run: bool,
    allow_missing_teacher: bool,
    min_teacher_samples: int,
) -> Dict[str, Dict[str, Any]]:
    """Load & align teacher_soft_labels.jsonl, failing loudly on missing/incomplete data."""
    if allow_missing_teacher and not dry_run:
        raise ValueError("--allow-missing-teacher is only permitted when --dry-run is explicitly passed.")

    if not teacher_path.is_file():
        if dry_run and allow_missing_teacher:
            print(
                f"[DRY-RUN WARNING] Teacher soft labels missing at {teacher_path}; "
                "continuing with teacher distillation masked out (--allow-missing-teacher).",
                flush=True,
            )
            return {}
        raise FileNotFoundError(f"Missing required teacher soft labels file: {teacher_path}")

    train_by_id = {r["sample_id"]: r for r in train_records}
    teacher_map: Dict[str, Dict[str, Any]] = {}
    with open_zst_text(teacher_path) as f:
        for line_no, raw in enumerate(f, start=1):
            line = raw.strip()
            if not line:
                continue
            t_rec = json.loads(line)
            for k in REQUIRED_TEACHER_KEYS:
                if k not in t_rec:
                    raise ValueError(f"{teacher_path}:{line_no} missing required teacher key {k!r}")
            sid = str(t_rec["sample_id"])
            if sid not in train_by_id:
                continue
            if sid in teacher_map:
                raise ValueError(f"{teacher_path}:{line_no} duplicate sample_id {sid!r}")
            n_orig = len(train_by_id[sid]["paragraphs"])
            teacher_map[sid] = _normalize_teacher_arrays(t_rec, n_orig, f"{teacher_path}:{line_no}({sid})")

    effective_min = 0 if (dry_run and allow_missing_teacher) else min_teacher_samples
    if len(teacher_map) < effective_min:
        raise ValueError(
            f"Incomplete teacher soft labels at {teacher_path}: matched {len(teacher_map)} samples "
            f"against train split, expected >= {effective_min}"
        )
    return teacher_map


def detect_intrabook_soup_ids(train_records: Sequence[Dict[str, Any]]) -> set[str]:
    """Identify intrabook VIP_FRAGMENT_SOUP records (mode_c_intrabook) via 10-char stride-6 shingles."""
    shingle_books: Dict[str, Any] = {}

    def _index_text(text: str, bid: int) -> None:
        t = text.strip()
        if len(t) < 10:
            return
        for pos in range(0, len(t) - 9, 6):
            sh = t[pos : pos + 10]
            cur = shingle_books.get(sh)
            if cur is None:
                shingle_books[sh] = bid
            elif isinstance(cur, int):
                if cur != bid:
                    shingle_books[sh] = {cur, bid}
            else:
                cur.add(bid)

    for rec in train_records:
        bid = int(rec["book_id"])
        ch_lbl = int(rec["chapter_label"])
        arch = str(rec["archetype"])
        if ch_lbl == 0:
            for p in rec["paragraphs"]:
                _index_text(p, bid)
        elif arch == "MID_CHAPTER_SPLICE":
            for p, lbl in zip(rec["paragraphs"], rec["para_labels"]):
                if float(lbl) < 0.5:
                    _index_text(p, bid)
        for anc in (rec.get("anchor_texts") or []):
            for ln in anc.splitlines():
                _index_text(ln, bid)

    flagged: set[str] = set()
    for rec in train_records:
        if str(rec["archetype"]) != "VIP_FRAGMENT_SOUP":
            continue
        if int(rec["cut_para_idx"]) != -1:
            continue
        sid = str(rec["sample_id"])
        if not sid.startswith("train_v3_"):
            continue
        bid = int(rec["book_id"])
        tot_p = 0
        own_p = 0
        for_p = 0
        for p in rec["paragraphs"]:
            t = p.strip()
            if len(t) < 10:
                continue
            tot_p += 1
            p_own = False
            p_for = False
            for pos in range(0, len(t) - 9, 6):
                cur = shingle_books.get(t[pos : pos + 10])
                if cur is None:
                    continue
                if isinstance(cur, int):
                    if cur == bid:
                        p_own = True
                    else:
                        p_for = True
                else:
                    if bid in cur:
                        p_own = True
                    elif cur:
                        p_for = True
            if p_own:
                own_p += 1
            if p_for:
                for_p += 1
        if tot_p > 0:
            own_frac = own_p / float(tot_p)
            foreign_frac = for_p / float(tot_p)
            if own_frac >= 0.35 and foreign_frac <= 0.10:
                flagged.add(sid)
    return flagged


class OversampledNovelDataset(Dataset):
    """Dataset supporting exact Nx oversampling of teacher-distilled core records with length-bucketed batching."""

    def __init__(
        self,
        records: List[Dict[str, Any]],
        teacher_ids: set[str],
        teacher_oversample: int = 3,
        long_clean_oversample: int = 1,
        seed: int = 42,
        batch_size: int = 8,
    ) -> None:
        self.records = records
        self.teacher_ids = teacher_ids
        self.teacher_oversample = max(1, int(teacher_oversample))
        self.long_clean_oversample = max(1, int(long_clean_oversample))
        self.seed = seed
        self.batch_size = max(1, int(batch_size))
        self.rec_lengths = [
            sum(len(p) for p in r["paragraphs"]) + len(r.get("prev_tail") or "") + len(r.get("next_head") or "")
            for r in records
        ]
        self.epoch_indices: List[int] = []
        self.set_epoch(0)

    def set_epoch(self, epoch: int) -> None:
        indices: List[int] = []
        for idx, rec in enumerate(self.records):
            reps = self.teacher_oversample if rec["sample_id"] in self.teacher_ids else 1
            if self.long_clean_oversample > 1 and int(rec["chapter_label"]) == 0:
                paras = rec["paragraphs"]
                if len(paras) >= 55 or sum(len(p) for p in paras) >= 2800:
                    reps = max(reps, self.long_clean_oversample)
            indices.extend([idx] * reps)
        rng = random.Random(self.seed + epoch)
        rng.shuffle(indices)
        bs = self.batch_size
        mega_size = max(bs, bs * 32)
        full_batches: List[List[int]] = []
        rem_batches: List[List[int]] = []
        for m_lo in range(0, len(indices), mega_size):
            mega = indices[m_lo : m_lo + mega_size]
            mega.sort(key=lambda r_idx: self.rec_lengths[r_idx])
            for b_lo in range(0, len(mega), bs):
                chunk = mega[b_lo : b_lo + bs]
                if len(chunk) == bs:
                    full_batches.append(chunk)
                else:
                    rem_batches.append(chunk)
        rng.shuffle(full_batches)
        self.epoch_indices = [r_idx for b in (full_batches + rem_batches) for r_idx in b]

    def __len__(self) -> int:
        return len(self.epoch_indices)

    def __getitem__(self, item: int) -> Dict[str, Any]:
        return self.records[self.epoch_indices[item]]


def _split_anchor_paragraphs(anchor_text: str) -> List[str]:
    paras = [ln.strip() for ln in anchor_text.splitlines() if ln.strip()]
    return paras if paras else [anchor_text[:400] or "正文"]


def _pack_batch_items(
    tokenizer: V9Tokenizer,
    items: Sequence[Tuple[Optional[str], Sequence[str], Optional[str]]],
    max_seq_len: int,
    max_paras: int,
) -> Tuple[Dict[str, torch.Tensor], List[List[List[int]]]]:
    """Pack and pad a list of (prev_tail, paragraphs, next_head) items into tensors."""
    packed_list = [
        tokenizer.pack_chapter(
            prev_tail=prev_t,
            paragraphs=paras,
            next_head=next_h,
            max_seq_len=max_seq_len,
            max_paras=max_paras,
            pad_to_max_len=False,
            pad_to_max_paras=False,
        )
        for prev_t, paras, next_h in items
    ]
    raw_seq_len = max(int(p["actual_seq_len"]) for p in packed_list)
    raw_num_paras = max(1, max(int(p["actual_num_paras"]) for p in packed_list))
    batch_seq_len = min(max_seq_len, ((raw_seq_len + 127) // 128) * 128) if max_seq_len > 1024 else raw_seq_len
    batch_num_paras = min(max_paras, ((raw_num_paras + 15) // 16) * 16) if max_seq_len > 1024 else raw_num_paras

    bsz = len(packed_list)
    input_ids = torch.zeros((bsz, batch_seq_len), dtype=torch.long)
    attention_mask = torch.zeros((bsz, batch_seq_len), dtype=torch.long)
    segment_ids = torch.zeros((bsz, batch_seq_len), dtype=torch.long)
    para_positions = torch.zeros((bsz, batch_num_paras), dtype=torch.long)
    para_mask = torch.zeros((bsz, batch_num_paras), dtype=torch.float32)
    spans_list: List[List[List[int]]] = []

    for i, p in enumerate(packed_list):
        sl = int(p["actual_seq_len"])
        np_i = int(p["actual_num_paras"])
        input_ids[i, :sl] = torch.tensor(p["input_ids"], dtype=torch.long)
        attention_mask[i, :sl] = torch.tensor(p["attention_mask"], dtype=torch.long)
        segment_ids[i, :sl] = torch.tensor(p["segment_ids"], dtype=torch.long)
        if np_i > 0:
            para_positions[i, :np_i] = torch.tensor(p["para_positions"], dtype=torch.long)
            para_mask[i, :np_i] = torch.tensor(p["para_mask"], dtype=torch.float32)
        spans_list.append(p["para_spans"])

    tensors = {
        "input_ids": input_ids,
        "attention_mask": attention_mask,
        "segment_ids": segment_ids,
        "para_positions": para_positions,
        "para_mask": para_mask,
    }
    return tensors, spans_list


def _split_balanced_sentences(paras: Sequence[str]) -> List[str]:
    """Split paragraphs at terminal punctuation without splitting inside balanced quotes."""
    sents: List[str] = []
    for p in paras:
        raw_parts = re.split(r"(?<=[。！？!?])", p)
        buf = ""
        for part in raw_parts:
            part = part.strip()
            if not part:
                continue
            buf = (buf + part) if buf else part
            open_dq = buf.count("“") - buf.count("”")
            open_cj = buf.count("「") - buf.count("」")
            odd_ascii_q = (buf.count('"') % 2) != 0
            if open_dq <= 0 and open_cj <= 0 and not odd_ascii_q:
                if len(buf) >= 4:
                    sents.append(buf)
                buf = ""
        if buf and len(buf) >= 4:
            sents.append(buf)
    return sents


def _apply_online_punct_jitter(paras: Sequence[str], rng: random.Random) -> List[str]:
    """Apply lightweight online half-width punctuation & whitespace jitter preserving paragraph count."""
    table = str.maketrans({"，": ",", "。": ".", "！": "!", "？": "?", "：": ":", "；": ";", "“": '"', "”": '"'})
    sent_prob = rng.uniform(0.18, 0.42)
    add_fw_indent = rng.random() < 0.45
    out: List[str] = []
    for p in paras:
        p_new = p.translate(table) if rng.random() < sent_prob else p
        if add_fw_indent and not p_new.startswith("\u3000"):
            p_new = "\u3000\u3000" + p_new
        out.append(p_new)
    return out


class BatchCollator:
    """Packs primary view, multi-step anchor texts, desensitized & stripped-clean views, and aligned targets."""

    def __init__(
        self,
        tokenizer: V9Tokenizer,
        teacher_map: Dict[str, Dict[str, Any]],
        max_paras: int = 96,
        anchor_max_seq_len: int = 512,
        desens_primary_aug_prob: float = 0.0,
        max_anchors_train: int = 4,
        context_drop_prob: float = 0.45,
        is_train: bool = True,
        seed: int = 42,
        stage2b_mode: bool = False,
        book_clean_chapters: Optional[Dict[str, Any]] = None,
        book_to_genre: Optional[Dict[int, int]] = None,
        val_drop_next_head: bool = False,
        drop_next_head: bool = False,
        online_punct_jitter_prob: float = 0.0,
    ) -> None:
        self.tokenizer = tokenizer
        self.teacher_map = teacher_map
        self.max_paras = max_paras
        self.anchor_max_seq_len = anchor_max_seq_len
        self.desens_primary_aug_prob = desens_primary_aug_prob
        self.max_anchors_train = max(2, int(max_anchors_train))
        self.context_drop_prob = float(context_drop_prob)
        self.is_train = is_train
        self.rng = random.Random(seed)
        self.current_max_seq_len = 1024
        self.stage2b_mode = bool(stage2b_mode)
        self.book_clean_chapters = book_clean_chapters or {}
        self.book_to_genre = book_to_genre or {}
        self.val_drop_next_head = bool(val_drop_next_head or drop_next_head)
        self.drop_next_head = bool(drop_next_head)
        self.online_punct_jitter_prob = float(online_punct_jitter_prob)

    def set_max_seq_len(self, max_seq_len: int) -> None:
        self.current_max_seq_len = max_seq_len

    def _synth_host_prev(self, bid: int, anchors: Sequence[str]) -> Optional[str]:
        chs = self.book_clean_chapters.get(bid)
        if chs:
            ch = self.rng.choice(chs)
            txt = "\n".join(ch)[-520:]
            if txt:
                return txt
        if anchors:
            txt = str(anchors[-1])[-520:]
            if txt:
                return txt
        return None

    def _synth_host_next(self, bid: int, anchors: Sequence[str]) -> Optional[str]:
        chs = self.book_clean_chapters.get(bid)
        if chs:
            ch = self.rng.choice(chs)
            txt = "\n".join(ch)[:520]
            if txt:
                return txt
        if anchors:
            txt = str(anchors[-1])[:520]
            if txt:
                return txt
        return None

    def _build_mode_e_soup(self, bid: int, gid: int) -> Optional[List[str]]:
        all_donor_bids = [b for b, chs in self.book_clean_chapters.items() if b != bid and chs]
        if not all_donor_bids:
            return None
        n_donors = self.rng.choice([1, 1, 2])
        same_genre_bids = [b for b in all_donor_bids if self.book_to_genre.get(b, -1) == gid]
        if same_genre_bids and self.rng.random() < 0.50:
            pool = same_genre_bids
        else:
            pool = all_donor_bids
        if n_donors <= len(pool):
            donor_bids = self.rng.sample(pool, n_donors)
        elif n_donors <= len(all_donor_bids):
            donor_bids = self.rng.sample(all_donor_bids, n_donors)
        else:
            donor_bids = [pool[0]]

        donor_sents: List[str] = []
        chosen_donor_chapters: List[List[str]] = []
        for d_bid in donor_bids:
            d_chs = self.book_clean_chapters[d_bid]
            k_chs = min(len(d_chs), self.rng.randint(2, 3))
            picked_chs = self.rng.sample(d_chs, k_chs) if len(d_chs) >= k_chs else list(d_chs)
            for ch_paras in picked_chs:
                chosen_donor_chapters.append(ch_paras)
                donor_sents.extend(_split_balanced_sentences(ch_paras))

        if not donor_sents:
            return None
        self.rng.shuffle(donor_sents)

        n_frag_paras = self.rng.randint(18, 52)
        frag_paras: List[str] = []
        s_idx = 0
        for _ in range(n_frag_paras):
            if s_idx >= len(donor_sents):
                self.rng.shuffle(donor_sents)
                s_idx = 0
            k_s = self.rng.choice([1, 2])
            chunk = donor_sents[s_idx : s_idx + k_s]
            s_idx += len(chunk)
            if chunk:
                frag_paras.append("".join(chunk))

        if chosen_donor_chapters and self.rng.random() < 0.50:
            cand_chs = [ch for ch in chosen_donor_chapters if len(ch) >= 2]
            if cand_chs:
                ch_src = self.rng.choice(cand_chs)
                st = self.rng.randrange(0, len(ch_src) - 1)
                target_chars = self.rng.randint(350, 450)
                contig_chunk: List[str] = []
                char_tot = 0
                for p in ch_src[st : st + 6]:
                    contig_chunk.append(p)
                    char_tot += len(p)
                    if len(contig_chunk) >= 2 and char_tot >= target_chars:
                        break
                frag_paras.extend(contig_chunk)

        if frag_paras and self.rng.random() < 0.50:
            strip_prob = self.rng.uniform(0.40, 0.70)
            out_paras: List[str] = []
            for fp in frag_paras:
                if self.rng.random() < strip_prob:
                    stripped = re.sub(r"[。！？!?…]+$", "", fp)
                    out_paras.append(stripped if stripped else fp)
                else:
                    out_paras.append(fp)
            frag_paras = out_paras

        return frag_paras if frag_paras else None

    def __call__(self, batch_records: List[Dict[str, Any]]) -> Dict[str, Any]:
        bsz = len(batch_records)
        max_seq_len = self.current_max_seq_len
        full_mem_batch = bool(self.is_train and self.stage2b_mode and self.rng.random() < 0.50)

        max_avail_anchors = max((len(r.get("anchor_texts") or []) for r in batch_records), default=2)
        if self.is_train:
            if self.stage2b_mode:
                n_roll = self.rng.choices([2, 3], weights=[0.60, 0.40], k=1)[0]
            else:
                n_roll = self.rng.choices([2, 3, 4], weights=[0.40, 0.35, 0.25], k=1)[0]
            n_roll = max(2, min(self.max_anchors_train, max_avail_anchors, n_roll))
        else:
            n_roll = 2

        primary_items: List[Tuple[Optional[str], Sequence[str], Optional[str]]] = []
        eff_plabels_list: List[Sequence[float]] = []
        eff_cut_orig_list: List[int] = []
        anchor_items_per_step: List[List[Tuple[Optional[str], Sequence[str], Optional[str]]]] = [
            [] for _ in range(n_roll)
        ]
        has_anchors_per_step: List[List[bool]] = [[] for _ in range(n_roll)]
        a0_hashes: List[int] = []
        desens_clean_indices: List[int] = []
        desens_clean_items: List[Tuple[Optional[str], Sequence[str], Optional[str]]] = []
        clean_cf_items: List[Tuple[Optional[str], Sequence[str], Optional[str]]] = []

        context_drop_eligible = {
            "CLEAN_CONTIGUOUS",
            "CLEAN_POV_CUTAWAY",
            "WHOLE_FOREIGN_CROSS_GENRE",
            "WHOLE_FOREIGN_SAME_GENRE",
            "WHOLE_FOREIGN_SAME_AUTHOR",
            "MID_CHAPTER_SPLICE",
        }

        for idx, rec in enumerate(batch_records):
            sid = rec["sample_id"]
            is_teacher = sid in self.teacher_map
            ch_label = int(rec["chapter_label"])
            arch = str(rec["archetype"])
            bid = int(rec["book_id"])
            gid = int(rec["genre_id"])

            eff_paras: Sequence[str] = rec["paragraphs"]
            eff_plabels: Sequence[float] = rec["para_labels"]
            eff_cut_orig: int = int(rec["cut_para_idx"])
            raw_prev: Optional[str] = rec.get("prev_tail") or None
            raw_next: Optional[str] = rec.get("next_head") or None
            anchors = rec.get("anchor_texts") or []
            popped_prefix = 0

            if not self.is_train:
                # Validation matches Decision 3 runtime (raw clean paragraphs passed to V9ChapterAnalyzer).
                prev_use = raw_prev
                next_use = None if self.val_drop_next_head else raw_next
            elif self.stage2b_mode:
                mode_e_applied = False
                if (
                    (not is_teacher)
                    and arch == "VIP_FRAGMENT_SOUP"
                    and self.book_clean_chapters
                    and self.rng.random() < 0.25
                ):
                    aug_paras = self._build_mode_e_soup(bid, gid)
                    if aug_paras:
                        eff_paras = aug_paras
                        eff_plabels = [1.0] * len(eff_paras)
                        eff_cut_orig = -1
                        mode_e_applied = True

                if (not mode_e_applied) and (not is_teacher) and ch_label != 0 and self.rng.random() < self.desens_primary_aug_prob:
                    eff_paras = rec["desensitized_paragraphs"]

                if (
                    (not is_teacher)
                    and arch == "MID_CHAPTER_SPLICE"
                    and len(eff_paras) > 25
                    and eff_cut_orig != -1
                    and self.rng.random() < 0.60
                ):
                    n_p = len(eff_paras)
                    target_len = self.rng.randint(25, min(65, n_p))
                    min_pre = min(4, eff_cut_orig)
                    min_suf = min(4, n_p - eff_cut_orig)
                    lo_min = max(0, eff_cut_orig + min_suf - target_len)
                    lo_max = min(eff_cut_orig - min_pre, n_p - target_len)
                    lo = self.rng.randint(lo_min, lo_max)
                    hi = lo + target_len
                    if lo > 0:
                        raw_prev = "\n".join(eff_paras[:lo])[-520:] or None
                    if hi < n_p:
                        raw_next = "\n".join(eff_paras[hi:])[:520] or None
                    eff_paras = eff_paras[lo:hi]
                    eff_plabels = eff_plabels[lo:hi]
                    eff_cut_orig = eff_cut_orig - lo

                u = self.rng.random()
                if u < 0.75:
                    next_use = None
                    if raw_prev:
                        prev_use = raw_prev
                    elif (not is_teacher) and arch == "CLEAN_CONTIGUOUS" and len(eff_paras) >= 20:
                        k = self.rng.randint(2, 4)
                        prev_use = "\n".join(eff_paras[:k])[-520:] or None
                        eff_paras = eff_paras[k:]
                        eff_plabels = eff_plabels[k:]
                        popped_prefix = k
                    elif (not is_teacher) and arch == "MID_CHAPTER_SPLICE" and eff_cut_orig >= 8:
                        k = self.rng.randint(2, 3)
                        prev_use = "\n".join(eff_paras[:k])[-520:] or None
                        eff_paras = eff_paras[k:]
                        eff_plabels = eff_plabels[k:]
                        eff_cut_orig = eff_cut_orig - k
                        popped_prefix = k
                    else:
                        prev_use = self._synth_host_prev(bid, anchors)
                elif u < 0.95:
                    prev_use = None
                    next_use = None
                else:
                    prev_use = raw_prev or self._synth_host_prev(bid, anchors)
                    next_use = raw_next or self._synth_host_next(bid, anchors)
            else:
                if (not is_teacher) and ch_label != 0 and self.rng.random() < self.desens_primary_aug_prob:
                    # Expose non-clean heads to [ENT_PER]/[ENT_LOC]/[ENT_ORG] without disturbing teacher raw match.
                    eff_paras = rec["desensitized_paragraphs"]
                prev_use = raw_prev
                next_use = raw_next
                if (
                    (not is_teacher)
                    and len(anchors) >= 1
                    and arch in context_drop_eligible
                    and self.context_drop_prob > 0.0
                ):
                    # 4-way asymmetric split mirrors Kotlin Policy 1 lookahead/lookback masking.
                    u = self.rng.random()
                    if u < 0.25:
                        prev_use = None
                        next_use = None
                    elif u < 0.40:
                        prev_use = None
                    elif u < 0.55:
                        next_use = None

            if self.is_train and (not is_teacher) and self.online_punct_jitter_prob > 0.0 and self.rng.random() < self.online_punct_jitter_prob:
                eff_paras = _apply_online_punct_jitter(eff_paras, self.rng)
            if self.drop_next_head:
                next_use = None
            primary_items.append((prev_use, eff_paras, next_use))
            eff_plabels_list.append(eff_plabels)
            eff_cut_orig_list.append(eff_cut_orig)

            if self.is_train and len(anchors) > n_roll:
                chosen_idx = sorted(self.rng.sample(range(len(anchors)), n_roll))
                chosen_anchors = [anchors[k] for k in chosen_idx]
            else:
                chosen_anchors = list(anchors[:n_roll])

            a0_hashes.append(zlib.crc32(chosen_anchors[0][:120].encode("utf-8")) if chosen_anchors else 0)

            for s_idx in range(n_roll):
                if s_idx < len(chosen_anchors):
                    has_anchors_per_step[s_idx].append(True)
                    anc_prev: Optional[str] = None
                    if full_mem_batch and s_idx >= 1 and self.rng.random() < 0.50:
                        anc_prev = chosen_anchors[s_idx - 1][-420:] or None
                    anchor_items_per_step[s_idx].append(
                        (anc_prev, _split_anchor_paragraphs(chosen_anchors[s_idx]), None)
                    )
                else:
                    has_anchors_per_step[s_idx].append(False)
                    anchor_items_per_step[s_idx].append((None, ["正文"], None))

            if self.is_train and ch_label == 0:
                desens_clean_indices.append(idx)
                des_paras = (
                    rec["desensitized_paragraphs"][popped_prefix:]
                    if popped_prefix > 0
                    else rec["desensitized_paragraphs"]
                )
                desens_clean_items.append((prev_use, des_paras, next_use))
                v = self.rng.random()
                if self.stage2b_mode:
                    if v < 0.70:
                        clean_cf_items.append((None, eff_paras, None))
                    elif v < 0.95:
                        cf_prev = prev_use if popped_prefix > 0 else (raw_prev or prev_use or self._synth_host_prev(bid, anchors))
                        clean_cf_items.append((cf_prev, eff_paras, None))
                    else:
                        cf_prev = prev_use if popped_prefix > 0 else (raw_prev or prev_use or self._synth_host_prev(bid, anchors))
                        cf_next = None if self.drop_next_head else (raw_next or self._synth_host_next(bid, anchors))
                        clean_cf_items.append((cf_prev, eff_paras, cf_next))
                else:
                    # Consecutive-foreign & stripped counterfactuals: 50% stripped, 25% next-only, 25% both coherent-foreign.
                    if v < 0.50:
                        clean_cf_items.append((None, eff_paras, None))
                    elif v < 0.75:
                        clean_cf_items.append((None, eff_paras, raw_next))
                    else:
                        clean_cf_items.append((raw_prev, eff_paras, raw_next))

        primary_tensors, primary_spans = _pack_batch_items(
            self.tokenizer, primary_items, max_seq_len=max_seq_len, max_paras=self.max_paras
        )
        anchor_tensors = [
            _pack_batch_items(
                self.tokenizer, anchor_items_per_step[s_idx], max_seq_len=self.anchor_max_seq_len, max_paras=self.max_paras
            )[0]
            for s_idx in range(n_roll)
        ]

        desens_tensors: Optional[Dict[str, torch.Tensor]] = None
        clean_noctx_tensors: Optional[Dict[str, torch.Tensor]] = None
        if desens_clean_items:
            desens_tensors, _ = _pack_batch_items(
                self.tokenizer, desens_clean_items, max_seq_len=max_seq_len, max_paras=self.max_paras
            )
            clean_noctx_tensors, _ = _pack_batch_items(
                self.tokenizer, clean_cf_items, max_seq_len=max_seq_len, max_paras=self.max_paras
            )

        p_max = primary_tensors["para_positions"].shape[1]
        para_labels = torch.zeros((bsz, p_max), dtype=torch.float32)
        cut_targets = torch.full((bsz,), p_max, dtype=torch.long)  # P_max is NO_CUT slot!
        chapter_labels = torch.zeros((bsz,), dtype=torch.long)
        is_soup = torch.zeros((bsz,), dtype=torch.float32)
        book_ids = torch.zeros((bsz,), dtype=torch.long)
        author_ids = torch.zeros((bsz,), dtype=torch.long)
        genre_ids = torch.zeros((bsz,), dtype=torch.long)
        adv_valid_mask = torch.zeros((bsz,), dtype=torch.float32)
        style_match_targets = torch.zeros((bsz,), dtype=torch.float32)
        style_match_mask = torch.zeros((bsz,), dtype=torch.float32)

        has_teacher = torch.zeros((bsz,), dtype=torch.float32)
        teacher_para_mask = torch.zeros((bsz, p_max), dtype=torch.float32)
        teacher_g_total = torch.zeros((bsz, p_max), dtype=torch.float32)
        teacher_g_book = torch.zeros((bsz, p_max), dtype=torch.float32)
        teacher_probe_targets = torch.zeros((bsz, p_max, 3), dtype=torch.float32)
        teacher_min_g_cut = torch.full((bsz,), -1, dtype=torch.long)

        orig_cut_idxs: List[int] = []
        archetypes: List[str] = []

        for i, rec in enumerate(batch_records):
            sid = rec["sample_id"]
            arch = str(rec["archetype"])
            archetypes.append(arch)
            ch_lbl = int(rec["chapter_label"])
            chapter_labels[i] = ch_lbl
            is_soup[i] = float(rec["is_soup"])
            book_ids[i] = int(rec["book_id"])
            author_ids[i] = int(rec["author_id"])
            genre_ids[i] = int(rec["genre_id"])

            if ch_lbl == 0:
                adv_valid_mask[i] = 1.0
                style_match_targets[i] = 1.0
                style_match_mask[i] = 1.0
            elif arch in ("WHOLE_FOREIGN_CROSS_GENRE", "WHOLE_FOREIGN_SAME_GENRE"):
                style_match_targets[i] = 0.0
                style_match_mask[i] = 1.0
            else:
                # Mask style_match on WHOLE_FOREIGN_SAME_AUTHOR (avoid same-author contradiction),
                # MID_CHAPTER_SPLICE (mixed), VIP_FRAGMENT_SOUP, and NON_STORY_AND_STUB.
                style_match_targets[i] = 0.0
                style_match_mask[i] = 0.0

            spans = primary_spans[i]
            raw_plabels = eff_plabels_list[i]
            cut_orig = eff_cut_orig_list[i]
            orig_cut_idxs.append(cut_orig)

            for slot_idx, (a, b) in enumerate(spans):
                para_labels[i, slot_idx] = max(float(raw_plabels[k]) for k in range(a, b))
                if cut_orig != -1 and a <= cut_orig < b:
                    cut_targets[i] = slot_idx

            if sid in self.teacher_map:
                t_rec = self.teacher_map[sid]
                has_teacher[i] = 1.0
                v_orig = t_rec["valid_para_mask"]
                for slot_idx, (a, b) in enumerate(spans):
                    valid_k = [k for k in range(a, b) if v_orig[k] > 0.5]
                    if valid_k:
                        teacher_para_mask[i, slot_idx] = 1.0
                        teacher_g_total[i, slot_idx] = sum(t_rec["para_g_total"][k] for k in valid_k) / len(valid_k)
                        teacher_g_book[i, slot_idx] = sum(t_rec["para_g_book"][k] for k in valid_k) / len(valid_k)
                        teacher_probe_targets[i, slot_idx, 0] = (
                            sum(t_rec["para_r_book"][k] for k in valid_k) / len(valid_k)
                        )
                        teacher_probe_targets[i, slot_idx, 1] = (
                            sum(t_rec["para_r_local"][k] for k in valid_k) / len(valid_k)
                        )
                        teacher_probe_targets[i, slot_idx, 2] = (
                            sum(t_rec["para_r_sink"][k] for k in valid_k) / len(valid_k)
                        )
                t_cut = int(t_rec["min_g_cut_idx"])
                if t_cut >= 0:
                    for slot_idx, (a, b) in enumerate(spans):
                        if a <= t_cut < b:
                            teacher_min_g_cut[i] = slot_idx
                            break

        return {
            "primary": primary_tensors,
            "primary_spans": primary_spans,
            "has_prev_tail": torch.tensor([bool(p[0]) for p in primary_items], dtype=torch.bool),
            "full_mem_batch": full_mem_batch,
            "anchors": anchor_tensors,
            "has_anchors": [torch.tensor(flags, dtype=torch.bool) for flags in has_anchors_per_step],
            "a0_hashes": a0_hashes,
            "desens_clean": desens_tensors,
            "clean_noctx": clean_noctx_tensors,
            "desens_clean_indices": torch.tensor(desens_clean_indices, dtype=torch.long),
            "is_pov_cutaway": torch.tensor(
                [1.0 if a == "CLEAN_POV_CUTAWAY" else 0.0 for a in archetypes], dtype=torch.float32
            ),
            "para_labels": para_labels,
            "cut_targets": cut_targets,
            "orig_cut_idxs": orig_cut_idxs,
            "chapter_labels": chapter_labels,
            "is_soup": is_soup,
            "book_ids": book_ids,
            "author_ids": author_ids,
            "genre_ids": genre_ids,
            "adv_valid_mask": adv_valid_mask,
            "style_match_targets": style_match_targets,
            "style_match_mask": style_match_mask,
            "has_teacher": has_teacher,
            "teacher_para_mask": teacher_para_mask,
            "teacher_g_total": teacher_g_total,
            "teacher_g_book": teacher_g_book,
            "teacher_probe_targets": teacher_probe_targets,
            "teacher_min_g_cut": teacher_min_g_cut,
            "archetypes": archetypes,
            "wild_noise_tags": [list(r.get("wild_noise_tags") or []) for r in batch_records],
        }


def _move_tensor_dict(td: Dict[str, torch.Tensor], device: torch.device) -> Dict[str, torch.Tensor]:
    return {k: v.to(device, non_blocking=False) for k, v in td.items()}


def _build_slot_memory_write(
    mem_style_prev: torch.Tensor,
    mem_plot_prev: torch.Tensor,
    mem_style_next: torch.Tensor,
    mem_plot_next: torch.Tensor,
    slot_idx_s: int | torch.Tensor,
    slot_idx_p: Optional[int | torch.Tensor] = None,
) -> Tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor]:
    """Mirror V9ThreeStateBranchMachine slot write (mean across slots -> slot[idx])."""
    bsz, s_slots, _ = mem_style_next.shape
    p_slots = mem_plot_next.shape[1]
    s_mean = mem_style_next.mean(dim=1)  # [B, 384]
    p_mean = mem_plot_next.mean(dim=1)   # [B, 384]

    if isinstance(slot_idx_s, int):
        idx_s_t = torch.full((bsz,), slot_idx_s, dtype=torch.long, device=mem_style_next.device)
    else:
        idx_s_t = slot_idx_s.to(dtype=torch.long, device=mem_style_next.device)

    if slot_idx_p is None:
        idx_p_t = idx_s_t
    elif isinstance(slot_idx_p, int):
        idx_p_t = torch.full((bsz,), slot_idx_p, dtype=torch.long, device=mem_plot_next.device)
    else:
        idx_p_t = slot_idx_p.to(dtype=torch.long, device=mem_plot_next.device)

    s_one_hot = F.one_hot(idx_s_t % s_slots, s_slots).to(mem_style_next.dtype)
    p_one_hot = F.one_hot(idx_p_t % p_slots, p_slots).to(mem_plot_next.dtype)
    new_style = mem_style_prev * (1.0 - s_one_hot[:, :, None]) + s_mean[:, None, :] * s_one_hot[:, :, None]
    new_plot = mem_plot_prev * (1.0 - p_one_hot[:, :, None]) + p_mean[:, None, :] * p_one_hot[:, :, None]
    return new_style, new_plot, s_mean, p_mean


class EmbeddingQueue:
    """FIFO detached embedding bank for queue-backed cross-book / cross-author InfoNCE."""

    def __init__(self, capacity: int, dim: int, device: torch.device) -> None:
        self.capacity = max(1, int(capacity))
        self.dim = int(dim)
        self.vecs = torch.zeros((self.capacity, self.dim), dtype=torch.float32, device=device)
        self.ids = torch.full((self.capacity,), -1, dtype=torch.long, device=device)
        self.ptr = 0

    @torch.no_grad()
    def push(self, vecs: torch.Tensor, ids: torch.Tensor, valid_mask: torch.Tensor) -> None:
        keep = torch.nonzero(valid_mask > 0.5, as_tuple=False).squeeze(-1)
        if keep.numel() == 0:
            return
        v_add = F.normalize(vecs[keep].detach().float(), p=2, dim=-1, eps=1e-6)
        i_add = ids[keep].detach().to(dtype=torch.long, device=self.ids.device)
        n = int(v_add.shape[0])
        if n >= self.capacity:
            self.vecs.copy_(v_add[-self.capacity :])
            self.ids.copy_(i_add[-self.capacity :])
            self.ptr = 0
            return
        end = self.ptr + n
        if end <= self.capacity:
            self.vecs[self.ptr : end] = v_add
            self.ids[self.ptr : end] = i_add
        else:
            first = self.capacity - self.ptr
            self.vecs[self.ptr :] = v_add[:first]
            self.ids[self.ptr :] = i_add[:first]
            rem = n - first
            self.vecs[:rem] = v_add[first:]
            self.ids[:rem] = i_add[first:]
        self.ptr = end % self.capacity


def rollout_anchor_memory(
    model: NovelGuardNet,
    batch: Dict[str, Any],
    device: torch.device,
    use_amp: bool,
    amp_dtype: torch.dtype,
    is_train: bool,
    zero_mem_prob: float = 0.08,
    slot_mode_prob: float = 1.0,
    rng: Optional[random.Random] = None,
    stage2b_mode: bool = False,
    only_zero_if_has_prev: bool = False,
) -> Tuple[
    torch.Tensor,
    torch.Tensor,
    torch.Tensor,
    torch.Tensor,
    torch.Tensor,
    torch.Tensor,
    torch.Tensor,
    torch.Tensor,
]:
    """Run multi-step slot-mode anchor rollout returning memory, anchor endpoints, and masks."""
    anchors = batch["anchors"]
    has_anchors = batch["has_anchors"]
    n_roll = len(anchors)

    bsz = anchors[0]["input_ids"].shape[0]
    c = model.config
    mem_s = torch.zeros((bsz, c.num_style_mem, c.mem_dim), dtype=torch.float32, device=device)
    mem_p = torch.zeros((bsz, c.num_plot_mem, c.mem_dim), dtype=torch.float32, device=device)

    a0_style_vec = torch.zeros((bsz, c.style_dim), dtype=torch.float32, device=device)
    a_last_style_vec = torch.zeros((bsz, c.style_dim), dtype=torch.float32, device=device)
    a0_ttt_embed = torch.zeros((bsz, c.style_dim), dtype=torch.float32, device=device)
    a_last_ttt_embed = torch.zeros((bsz, c.style_dim), dtype=torch.float32, device=device)
    has_any_anchor = torch.zeros((bsz,), dtype=torch.bool, device=device)

    if is_train and rng is not None:
        offset_s = torch.tensor([rng.randrange(c.num_style_mem) for _ in range(bsz)], dtype=torch.long, device=device)
        offset_p = torch.tensor([rng.randrange(c.num_plot_mem) for _ in range(bsz)], dtype=torch.long, device=device)
    else:
        offset_s = torch.zeros((bsz,), dtype=torch.long, device=device)
        offset_p = torch.zeros((bsz,), dtype=torch.long, device=device)

    hist_s: List[torch.Tensor] = []
    hist_p: List[torch.Tensor] = []
    hist_valid: List[torch.Tensor] = []

    for s_idx in range(n_roll):
        a_step = _move_tensor_dict(anchors[s_idx], device)
        has_s = has_anchors[s_idx].to(device=device, dtype=torch.bool)
        has_any_anchor = has_any_anchor | has_s
        is_last = s_idx == (n_roll - 1)

        # Before final gradient-bearing anchor step, backfill slots on Stage 2b full_mem_batch (all 8/8 & 16/16)
        # or on 28% of normal Stage 1/2 samples so all 24 prefix_slot_embed entries and steady states train.
        if is_last and is_train and rng is not None and hist_s:
            full_mem_batch = bool(batch.get("full_mem_batch", False)) if stage2b_mode else False
            if stage2b_mode:
                if full_mem_batch:
                    for i in range(bsz):
                        avail_s = [hist_s[k][i] for k in range(len(hist_s)) if bool(hist_valid[k][i].item())]
                        avail_p = [hist_p[k][i] for k in range(len(hist_p)) if bool(hist_valid[k][i].item())]
                        if not avail_s:
                            continue
                        for m in range(c.num_style_mem):
                            a = rng.randrange(len(avail_s))
                            b = rng.randrange(len(avail_s))
                            w = rng.random()
                            base_v = w * avail_s[a] + (1.0 - w) * avail_s[b] + torch.randn_like(avail_s[a]) * 0.03
                            mem_s[i, m] = rms_norm(base_v, c.layer_norm_eps) * rng.uniform(1.015, 1.045)
                        for m in range(c.num_plot_mem):
                            a = rng.randrange(len(avail_p))
                            b = rng.randrange(len(avail_p))
                            w = rng.random()
                            base_v = w * avail_p[a] + (1.0 - w) * avail_p[b] + torch.randn_like(avail_p[a]) * 0.03
                            mem_p[i, m] = rms_norm(base_v, c.layer_norm_eps) * rng.uniform(1.015, 1.045)
            else:
                for i in range(bsz):
                    if rng.random() >= 0.28:
                        continue
                    avail_s = [hist_s[k][i] for k in range(len(hist_s)) if bool(hist_valid[k][i].item())]
                    avail_p = [hist_p[k][i] for k in range(len(hist_p)) if bool(hist_valid[k][i].item())]
                    if not avail_s:
                        continue
                    n_fill_s = rng.randint(5, c.num_style_mem)
                    n_fill_p = rng.randint(5, c.num_plot_mem)
                    off_s_i = int(offset_s[i].item())
                    off_p_i = int(offset_p[i].item())
                    last_slot_s = (off_s_i + n_roll - 1) % c.num_style_mem
                    last_slot_p = (off_p_i + n_roll - 1) % c.num_plot_mem
                    for m in range(n_fill_s):
                        t_slot = (off_s_i + m) % c.num_style_mem
                        if n_fill_s < c.num_style_mem and t_slot == last_slot_s:
                            t_slot = (off_s_i + n_fill_s) % c.num_style_mem
                        base_v = avail_s[0] if len(avail_s) == 1 else (
                            0.7 * avail_s[m % len(avail_s)] + 0.3 * avail_s[(m + 1) % len(avail_s)]
                        )
                        mem_s[i, t_slot] = base_v + torch.randn_like(base_v) * 1e-3
                    for m in range(n_fill_p):
                        t_slot = (off_p_i + m) % c.num_plot_mem
                        if n_fill_p < c.num_plot_mem and t_slot == last_slot_p:
                            t_slot = (off_p_i + n_fill_p) % c.num_plot_mem
                        base_v = avail_p[0] if len(avail_p) == 1 else (
                            0.7 * avail_p[m % len(avail_p)] + 0.3 * avail_p[(m + 1) % len(avail_p)]
                        )
                        mem_p[i, t_slot] = base_v + torch.randn_like(base_v) * 1e-3

        ctx = torch.enable_grad() if (is_train and is_last) else torch.no_grad()
        with ctx:
            with torch.amp.autocast(device_type=device.type, dtype=amp_dtype, enabled=use_amp):
                out_s = model(
                    a_step["input_ids"],
                    a_step["attention_mask"],
                    a_step["segment_ids"],
                    a_step["para_positions"],
                    a_step["para_mask"],
                    mem_s,
                    mem_p,
                )
        step_sv = F.normalize(out_s[0].float(), p=2, dim=-1, eps=1e-6)
        step_ms = out_s[8].float()
        step_mp = out_s[9].float()
        step_ttt = F.normalize(out_s[10].float(), p=2, dim=-1, eps=1e-6)

        if slot_mode_prob >= 0.999 or (not is_train) or (rng is not None and rng.random() < slot_mode_prob):
            next_s, next_p, s_mean, p_mean = _build_slot_memory_write(
                mem_s,
                mem_p,
                step_ms,
                step_mp,
                slot_idx_s=offset_s + s_idx,
                slot_idx_p=offset_p + s_idx,
            )
            if not is_last:
                hist_s.append(s_mean.detach())
                hist_p.append(p_mean.detach())
                hist_valid.append(has_s)
        else:
            next_s, next_p = step_ms, step_mp

        mem_s = torch.where(has_s[:, None, None], next_s, mem_s)
        mem_p = torch.where(has_s[:, None, None], next_p, mem_p)

        if s_idx == 0:
            a0_style_vec = step_sv.detach() * has_s[:, None].float()
            a0_ttt_embed = step_ttt.detach() * has_s[:, None].float()
            a_last_style_vec = step_sv if is_last else step_sv.detach()
            a_last_ttt_embed = step_ttt if is_last else step_ttt.detach()
        else:
            prev_sv = a_last_style_vec if is_last else a_last_style_vec.detach()
            prev_tv = a_last_ttt_embed if is_last else a_last_ttt_embed.detach()
            a_last_style_vec = torch.where(has_s[:, None], step_sv, prev_sv)
            a_last_ttt_embed = torch.where(has_s[:, None], step_ttt, prev_tv)

    anchor_valid = has_any_anchor.float()
    mem_active = anchor_valid.clone()

    # Cold-start chapter-1 simulation during training (~8% zero memory; Stage 2c guards with has_prev_tail).
    if is_train and zero_mem_prob > 0.0 and rng is not None:
        has_prev = batch.get("has_prev_tail")
        keep_flags: List[float] = []
        for i in range(bsz):
            allow_zero = True
            if only_zero_if_has_prev and has_prev is not None:
                allow_zero = bool(has_prev[i].item())
            keep_flags.append(0.0 if (allow_zero and rng.random() < zero_mem_prob) else 1.0)
        keep_t = torch.tensor(keep_flags, dtype=torch.float32, device=device)
        mem_s = mem_s * keep_t[:, None, None]
        mem_p = mem_p * keep_t[:, None, None]
        mem_active = mem_active * keep_t

    return (
        mem_s,
        mem_p,
        a0_style_vec,
        a_last_style_vec,
        a0_ttt_embed,
        a_last_ttt_embed,
        mem_active,
        anchor_valid,
    )


def _masked_mean(loss_tensor: torch.Tensor, mask: torch.Tensor) -> torch.Tensor:
    denom = mask.sum()
    if float(denom.item()) <= 0.0:
        return loss_tensor.sum() * 0.0
    return (loss_tensor * mask).sum() / denom.clamp(min=1.0)


def _queued_infonce(
    queries: torch.Tensor,
    pos_keys: torch.Tensor,
    ids: torch.Tensor,
    valid_mask: torch.Tensor,
    queue: Optional[EmbeddingQueue] = None,
    tau: float = 0.07,
) -> torch.Tensor:
    """Compute cross-entity InfoNCE loss masking out matching IDs in batch & FIFO queue."""
    keep = torch.nonzero(valid_mask > 0.5, as_tuple=False).squeeze(-1)
    if keep.numel() == 0:
        return queries.sum() * 0.0

    q = F.normalize(queries[keep].float(), p=2, dim=-1, eps=1e-6)
    kp = F.normalize(pos_keys[keep].float(), p=2, dim=-1, eps=1e-6)
    q_ids = ids[keep].to(dtype=torch.long, device=q.device)

    l_pos = (q * kp).sum(dim=-1, keepdim=True) / tau  # [M, 1]
    if queue is not None:
        bank_vecs = torch.cat((kp.detach(), queue.vecs.to(device=q.device)), dim=0)
        bank_ids = torch.cat((q_ids, queue.ids.to(device=q.device)), dim=0)
    else:
        bank_vecs = kp.detach()
        bank_ids = q_ids

    valid_neg = (bank_ids[None, :] >= 0) & (bank_ids[None, :] != q_ids[:, None])
    has_neg = valid_neg.any(dim=-1)
    if not bool(has_neg.any().item()):
        return queries.sum() * 0.0

    q_h = q[has_neg]
    l_pos_h = l_pos[has_neg]
    v_neg_h = valid_neg[has_neg]
    l_neg = torch.matmul(q_h, bank_vecs.transpose(0, 1)) / tau
    l_neg_masked = torch.where(v_neg_h, l_neg, torch.full_like(l_neg, -1e4))
    logits = torch.cat((l_pos_h, l_neg_masked), dim=1)
    targets = torch.zeros((logits.shape[0],), dtype=torch.long, device=q.device)
    return F.cross_entropy(logits, targets)


def compute_student_losses(
    model: NovelGuardNet,
    out: Dict[str, torch.Tensor],
    batch: Dict[str, Any],
    device: torch.device,
    mem_active: torch.Tensor,
    anchor_valid: torch.Tensor,
    a0_style_vec: torch.Tensor,
    a_last_style_vec: torch.Tensor,
    a0_ttt_embed: torch.Tensor,
    a_last_ttt_embed: torch.Tensor,
    desens_out: Optional[Dict[str, torch.Tensor]],
    neg_out: Optional[Dict[str, torch.Tensor]] = None,
    neg_para_mask: Optional[torch.Tensor] = None,
    neg_diff_author_mask: Optional[torch.Tensor] = None,
    neg_dst_indices: Optional[torch.Tensor] = None,
    cf_scale: float = 1.0,
    backbone_frozen: bool = False,
    progress: float = 0.0,
    temp_bce: float = 2.0,
    logit_l2_weight: float = 1.5e-3,
    stage2b_mode: bool = False,
    stage2c_mode: bool = False,
) -> Tuple[torch.Tensor, Dict[str, float]]:
    """Compute student + distillation + same-space InfoNCE + memory alignment + counterfactual losses in float32."""
    para_mask = batch["primary"]["para_mask"].to(device=device, dtype=torch.float32)
    para_labels = batch["para_labels"].to(device=device, dtype=torch.float32)
    cut_targets = batch["cut_targets"].to(device=device, dtype=torch.long)
    chapter_labels = batch["chapter_labels"].to(device=device, dtype=torch.long)
    is_soup = batch["is_soup"].to(device=device, dtype=torch.float32)
    is_pov = batch["is_pov_cutaway"].to(device=device, dtype=torch.float32)
    book_ids = batch["book_ids"].to(device=device, dtype=torch.long)
    author_ids = batch["author_ids"].to(device=device, dtype=torch.long)
    style_match_targets = batch["style_match_targets"].to(device=device, dtype=torch.float32)

    has_teacher = batch["has_teacher"].to(device=device, dtype=torch.float32)
    teacher_para_mask = batch["teacher_para_mask"].to(device=device, dtype=torch.float32)
    teacher_g_total = batch["teacher_g_total"].to(device=device, dtype=torch.float32)
    teacher_g_book = batch["teacher_g_book"].to(device=device, dtype=torch.float32)
    teacher_probe_targets = batch["teacher_probe_targets"].to(device=device, dtype=torch.float32)
    teacher_min_g_cut = batch["teacher_min_g_cut"].to(device=device, dtype=torch.long)

    # Force all network outputs into float32 before any loss, softmax, norm, or summary op.
    style_vec = F.normalize(out["style_vec"].float(), p=2, dim=-1, eps=1e-6)
    style_match = out["style_match"].float()
    style_cos = out["style_cos"].float()
    mem_style_vec = F.normalize(out["mem_style_vec"].float(), p=2, dim=-1, eps=1e-6)
    mem_plot_vec = F.normalize(out["mem_plot_vec"].float(), p=2, dim=-1, eps=1e-6)
    para_plot_emb = F.normalize(out["para_plot_emb"].float(), p=2, dim=-1, eps=1e-6)
    para_style_emb = F.normalize(out["para_style_emb"].float(), p=2, dim=-1, eps=1e-6)
    mem_attn_mass = out["mem_attn_mass"].float()

    para_contam_logits = out["para_contam_logits"].float()
    para_gain_pred = out["para_gain_pred"].float()
    para_probe_summary = out["para_probe_summary"].float()
    chapter_logits = out["chapter_logits"].float()
    soup_logit = out["soup_logit"].float()
    cut_logits = out["cut_logits"].float()
    ttt_embed = F.normalize(out["ttt_embed"].float(), p=2, dim=-1, eps=1e-6)

    # Teacher anomaly signals & Gate 4 Dynamic Circuit-Breaker (strictly chapter_labels == 0, NEVER == 4).
    t_mask_para = para_mask * teacher_para_mask * has_teacher[:, None]
    r_book_t = teacher_probe_targets[..., 0]
    r_local_t = teacher_probe_targets[..., 1]
    r_sink_t = teacher_probe_targets[..., 2]

    p_book_anom = torch.sigmoid(-12.0 * teacher_g_book - 10.0 * (r_book_t - 0.155))
    p_local_anom = torch.sigmoid(
        -1.2 * (teacher_g_total - 1.15)
        - 16.0 * (r_local_t - 0.130)
        + 10.0 * (r_sink_t - 0.320)
    )
    z_teacher = torch.maximum(p_book_anom, p_local_anom)

    valid_cnt = t_mask_para.sum(dim=-1).clamp(min=1.0)
    frac_high_anom = ((z_teacher >= 0.88).float() * t_mask_para).sum(dim=-1) / valid_cnt
    disagree_clean = (
        (chapter_labels == 0)
        & (has_teacher > 0.5)
        & (t_mask_para.sum(dim=-1) > 0.5)
        & (frac_high_anom >= 0.43)
    )
    keep_gt = (~disagree_clean).float()
    clean_teacher_seen_t = ((chapter_labels == 0) & (has_teacher > 0.5)).sum()
    cb_triggered_t = disagree_clean.sum()

    style_match_mask = batch["style_match_mask"].to(device=device, dtype=torch.float32) * mem_active * keep_gt

    # 1. Ground-truth per-paragraph contamination BCE with 0.03 label smoothing (prevents [0.99+] clean saturation)
    para_labels_smooth = para_labels * 0.94 + 0.03
    loss_para_gt = _masked_mean(
        F.binary_cross_entropy_with_logits(para_contam_logits, para_labels_smooth, reduction="none"),
        para_mask * keep_gt[:, None],
    )

    # 2. Teacher-distilled soft losses (strictly masked to teacher-matched & kept paragraphs)
    raw_p_soft = torch.where(
        disagree_clean[:, None],
        z_teacher.detach(),
        0.75 * para_labels + 0.25 * z_teacher.detach(),
    )
    p_soft = torch.clamp(raw_p_soft, 0.02, 0.98)
    loss_para_soft = _masked_mean(
        F.binary_cross_entropy_with_logits(para_contam_logits / temp_bce, p_soft, reduction="none") * (temp_bce * temp_bce),
        t_mask_para,
    )

    loss_probe = _masked_mean(
        F.smooth_l1_loss(para_probe_summary, teacher_probe_targets, beta=0.05, reduction="none").mean(dim=-1),
        t_mask_para,
    )
    loss_gain = _masked_mean(
        F.smooth_l1_loss(para_gain_pred, teacher_g_total, beta=0.5, reduction="none"),
        t_mask_para,
    )

    # 3. Chapter 5-class CE + hard-FP CLEAN focal penalty + sharp binary clean-vs-anomaly & WF losses
    ch_weight_tuple = (
        STAGE2C_CHAPTER_CLASS_WEIGHTS
        if stage2c_mode
        else (STAGE2B_CHAPTER_CLASS_WEIGHTS if stage2b_mode else CHAPTER_CLASS_WEIGHTS)
    )
    ch_label_smooth = 0.005 if stage2c_mode else (0.05 if stage2b_mode else 0.01)
    ch_weights = torch.tensor(ch_weight_tuple, dtype=torch.float32, device=device)
    ch_ce_none = F.cross_entropy(
        chapter_logits,
        chapter_labels,
        weight=ch_weights,
        label_smoothing=ch_label_smooth,
        reduction="none",
    )
    with torch.no_grad():
        p_clean = F.softmax(chapter_logits, dim=-1)[:, 0]
        clean_focal = torch.where(
            chapter_labels == 0,
            (1.0 + 2.0 * (1.0 - p_clean).pow(2)) * torch.where(is_pov > 0.5, 1.25, 1.0),
            torch.ones_like(p_clean),
        )
    ch_denom = (ch_weights[chapter_labels] * clean_focal * keep_gt).sum()
    if float(ch_denom.item()) <= 0.0:
        loss_chapter = chapter_logits.sum() * 0.0
    else:
        loss_chapter = (ch_ce_none * clean_focal * keep_gt).sum() / ch_denom.clamp(min=1e-6)

    story_mask = (chapter_labels != 4).float() * keep_gt
    anom_y = ((chapter_labels >= 1) & (chapter_labels <= 3)).float()
    anom_logit = torch.logsumexp(chapter_logits[:, 1:4], dim=-1) - chapter_logits[:, 0]
    p_anom_det = torch.sigmoid(anom_logit.detach())
    asym_w = torch.where(
        anom_y < 0.5,
        1.8 * (1.0 + 2.0 * p_anom_det.pow(2)),
        torch.ones_like(p_anom_det),
    )
    loss_bin_anom = _masked_mean(
        F.binary_cross_entropy_with_logits(anom_logit, anom_y, reduction="none") * asym_w,
        story_mask,
    )

    wf_clean_mask = ((chapter_labels == 0) | (chapter_labels == 1)).float() * keep_gt
    wf_y = (chapter_labels == 1).float()
    wf_logit = chapter_logits[:, 1] - chapter_logits[:, 0]
    p_wf_det = torch.sigmoid(wf_logit.detach())
    wf_clean_base = 1.6 if stage2c_mode else 2.5
    wf_asym_w = torch.where(
        wf_y < 0.5,
        wf_clean_base * (1.0 + 2.5 * p_wf_det.pow(2)) * torch.where(is_pov > 0.5, 1.35, 1.0),
        torch.ones_like(p_wf_det),
    )
    loss_wf_lowfpr = _masked_mean(
        F.binary_cross_entropy_with_logits(wf_logit, wf_y, reduction="none") * wf_asym_w,
        wf_clean_mask,
    )
    loss_logit_l2 = float(logit_l2_weight) * chapter_logits.pow(2).mean()
    if stage2b_mode or stage2c_mode:
        loss_logit_l2 = loss_logit_l2 + 0.5 * float(logit_l2_weight) * soup_logit.pow(2).mean()
        clean_mask = (chapter_labels == 0).float() * keep_gt
        clean_margin = 0.8 if stage2c_mode else 1.5
        clean_margin_viol = F.relu(
            chapter_logits[:, 1:4].max(dim=-1).values - chapter_logits[:, 0] + clean_margin
        ).pow(2)
        clean_tail_w = clean_mask * torch.where(is_pov > 0.5, 1.5, 1.0)
        loss_clean_tail_hinge = _masked_mean(clean_margin_viol, clean_tail_w)
    else:
        loss_clean_tail_hinge = chapter_logits.sum() * 0.0

    p_soup_det = torch.sigmoid(soup_logit.detach())
    soup_asym_w = torch.where(
        is_soup < 0.5,
        1.8 * (1.0 + 2.0 * p_soup_det.pow(2)),
        torch.ones_like(p_soup_det),
    )
    loss_soup = _masked_mean(
        F.binary_cross_entropy_with_logits(soup_logit, is_soup, reduction="none") * soup_asym_w,
        keep_gt,
    )
    loss_cut_gt = _masked_mean(
        F.cross_entropy(cut_logits, cut_targets, reduction="none"),
        keep_gt,
    )

    # Soft teacher cut consistency on splice samples where teacher detected a cut within +/- 2 paras
    cut_log_probs = F.log_softmax(cut_logits, dim=-1)
    agree_cut = (
        (has_teacher > 0.5)
        & (teacher_min_g_cut >= 0)
        & (cut_targets < cut_logits.shape[1] - 1)
        & ((teacher_min_g_cut - cut_targets).abs() <= 2)
    )
    if bool(agree_cut.any().item()):
        loss_cut_soft = (-cut_log_probs[agree_cut, teacher_min_g_cut[agree_cut]]).mean()
    else:
        loss_cut_soft = cut_logits.sum() * 0.0

    # Derive neg_keep_gt cleanly from Gate 4 keep_gt on the corresponding host clean chapters.
    neg_keep_gt = (
        keep_gt[neg_dst_indices]
        if (neg_out is not None and neg_dst_indices is not None and neg_dst_indices.numel() > 0)
        else None
    )

    # 4. Calibrated Style-Match + Centered Cosine BCE + Direct plot_cos Separation
    alpha_val = model.style_match_alpha.float()
    loss_sm_own = _masked_mean(
        F.binary_cross_entropy_with_logits(style_match, style_match_targets, reduction="none"),
        style_match_mask,
    )
    loss_cos_own = _masked_mean(
        F.binary_cross_entropy_with_logits(alpha_val * (style_cos - 0.45), style_match_targets, reduction="none"),
        style_match_mask,
    )
    plot_cos = out["plot_cos"].float()
    wf_active = ((chapter_labels == 0) | (chapter_labels == 1)).float() * mem_active * keep_gt
    same_book_tgt = (chapter_labels == 0).float()
    loss_pc_own = _masked_mean(
        F.binary_cross_entropy_with_logits(6.0 * (plot_cos - 0.45), same_book_tgt, reduction="none"),
        wf_active,
    )
    if (
        neg_out is not None
        and neg_keep_gt is not None
        and float(neg_keep_gt.sum().item()) > 0.5
        and cf_scale > 0.0
    ):
        neg_pc = neg_out["plot_cos"].float()
        loss_pc_neg = _masked_mean(
            F.binary_cross_entropy_with_logits(6.0 * (neg_pc - 0.45), torch.zeros_like(neg_pc), reduction="none"),
            neg_keep_gt,
        )
        loss_plot_cos = (1.0 - 0.5 * cf_scale) * loss_pc_own + (0.5 * cf_scale) * loss_pc_neg
    else:
        loss_plot_cos = loss_pc_own

    if (
        neg_out is not None
        and neg_diff_author_mask is not None
        and neg_keep_gt is not None
        and float((neg_diff_author_mask * neg_keep_gt).sum().item()) > 0.5
        and cf_scale > 0.0
    ):
        neg_sm = neg_out["style_match"].float()
        neg_sc = neg_out["style_cos"].float()
        da_mask = neg_diff_author_mask * neg_keep_gt
        loss_sm_neg = _masked_mean(
            F.binary_cross_entropy_with_logits(neg_sm, torch.zeros_like(neg_sm), reduction="none"),
            da_mask,
        )
        loss_cos_neg = _masked_mean(
            F.binary_cross_entropy_with_logits(alpha_val * (neg_sc - 0.45), torch.zeros_like(neg_sc), reduction="none"),
            da_mask,
        )
        loss_sm_bce = (1.0 - 0.5 * cf_scale) * loss_sm_own + (0.5 * cf_scale) * loss_sm_neg
        loss_cos_bce = (1.0 - 0.5 * cf_scale) * loss_cos_own + (0.5 * cf_scale) * loss_cos_neg
    else:
        loss_sm_bce = loss_sm_own
        loss_cos_bce = loss_cos_own
    loss_style_match = 0.55 * loss_sm_bce + 0.45 * loss_cos_bce

    # 5. Dual-view desensitized style invariance (+ clean desensitized chapter consistency)
    c_idx = batch["desens_clean_indices"].to(device=device, dtype=torch.long)
    clean_active = ((chapter_labels == 0).float()) * mem_active * keep_gt
    if desens_out is not None and c_idx.numel() > 0:
        s_raw = style_vec[c_idx]
        s_des = F.normalize(desens_out["style_vec"].float(), p=2, dim=-1, eps=1e-6)
        cos_sim = (s_raw * s_des).sum(dim=-1)
        per_sample_inv = (s_raw - s_des).pow(2).mean(dim=-1) + torch.clamp(1.0 - cos_sim, min=0.0)
        loss_style_inv = (
            style_vec.sum() * 0.0
            if backbone_frozen
            else _masked_mean(per_sample_inv, keep_gt[c_idx])
        )
        des_ch_loss = _masked_mean(
            F.cross_entropy(
                desens_out["chapter_logits"].float(),
                chapter_labels[c_idx],
                label_smoothing=0.01,
                reduction="none",
            ),
            keep_gt[c_idx],
        )
    else:
        s_des = None
        loss_style_inv = style_vec.sum() * 0.0
        des_ch_loss = style_vec.sum() * 0.0

    # 6. Fresh In-Batch Same-Space InfoNCE (no stale FIFO queue) + Pure Memory-Slot Alignment
    tau_nce = 0.15
    a_last_s = F.normalize(a_last_style_vec.float(), p=2, dim=-1, eps=1e-6)
    a0_s = F.normalize(a0_style_vec.float().detach(), p=2, dim=-1, eps=1e-6)
    a_last_t = F.normalize(a_last_ttt_embed.float(), p=2, dim=-1, eps=1e-6)
    a0_t = F.normalize(a0_ttt_embed.float().detach(), p=2, dim=-1, eps=1e-6)

    anc_s_tgt = F.normalize(0.5 * (a0_s + a_last_s.detach()), p=2, dim=-1, eps=1e-6)
    anc_t_tgt = F.normalize(0.5 * (a0_t + a_last_t.detach()), p=2, dim=-1, eps=1e-6)
    mem_keep_mask = mem_active * keep_gt
    loss_mem_align = _masked_mean(1.0 - (mem_style_vec * anc_s_tgt).sum(dim=-1), mem_keep_mask) + _masked_mean(
        1.0 - (mem_plot_vec * anc_t_tgt).sum(dim=-1), mem_keep_mask
    )

    if backbone_frozen:
        loss_style_nce = style_vec.sum() * 0.0
        loss_plot_nce = ttt_embed.sum() * 0.0
    else:
        loss_style_anc = _queued_infonce(a_last_s, a0_s, author_ids, anchor_valid, queue=None, tau=tau_nce)
        loss_style_ch = _queued_infonce(style_vec, a_last_s.detach(), author_ids, clean_active, queue=None, tau=tau_nce)
        if s_des is not None and c_idx.numel() > 0:
            loss_style_des = _queued_infonce(
                s_des, a_last_s[c_idx].detach(), author_ids[c_idx], clean_active[c_idx], queue=None, tau=tau_nce
            )
            loss_style_nce = (loss_style_anc + loss_style_ch + loss_style_des) / 3.0
        else:
            loss_style_nce = 0.5 * (loss_style_anc + loss_style_ch)

        loss_plot_anc = _queued_infonce(a_last_t, a0_t, book_ids, anchor_valid, queue=None, tau=tau_nce)
        loss_plot_ch = _queued_infonce(ttt_embed, a_last_t.detach(), book_ids, clean_active, queue=None, tau=tau_nce)
        loss_plot_orth = torch.clamp((ttt_embed * style_vec.detach()).sum(dim=-1) - 0.70, min=0.0).pow(2).mean()
        loss_plot_nce = 0.5 * (loss_plot_anc + loss_plot_ch) + 0.10 * loss_plot_orth

    # 7. Dual-space per-paragraph memory alignment (book plot space + strict non-contradictory author style space)
    p_plot_cos = (para_plot_emb * mem_plot_vec[:, None, :]).sum(dim=-1)
    p_plot_loss_per = torch.where(
        para_labels < 0.5,
        1.0 - p_plot_cos,
        torch.clamp(p_plot_cos - 0.15, min=0.0).pow(2),
    )
    story_para_mask = para_mask * mem_active[:, None] * keep_gt[:, None] * (chapter_labels != 4).float()[:, None]
    loss_para_plot_own = _masked_mean(p_plot_loss_per, story_para_mask)

    p_style_cos = (para_style_emb * mem_style_vec[:, None, :]).sum(dim=-1)
    p_style_loss_per = torch.where(
        style_match_targets[:, None] > 0.5,
        1.0 - p_style_cos,
        torch.clamp(p_style_cos - 0.15, min=0.0).pow(2),
    )
    loss_para_style_own = _masked_mean(p_style_loss_per, style_match_mask[:, None] * para_mask)

    if neg_out is not None and neg_para_mask is not None and neg_keep_gt is not None and float(neg_keep_gt.sum().item()) > 0.5:
        neg_p_plot = F.normalize(neg_out["para_plot_emb"].float(), p=2, dim=-1, eps=1e-6)
        neg_m_plot = F.normalize(neg_out["mem_plot_vec"].float(), p=2, dim=-1, eps=1e-6)
        neg_p_plot_cos = (neg_p_plot * neg_m_plot[:, None, :]).sum(dim=-1)
        loss_para_plot_neg = _masked_mean(
            torch.clamp(neg_p_plot_cos - 0.15, min=0.0).pow(2),
            neg_para_mask * neg_keep_gt[:, None],
        )
        loss_para_plot_mem = 0.5 * (loss_para_plot_own + loss_para_plot_neg)

        if neg_diff_author_mask is not None and float((neg_diff_author_mask * neg_keep_gt).sum().item()) > 0.5:
            neg_p_style = F.normalize(neg_out["para_style_emb"].float(), p=2, dim=-1, eps=1e-6)
            neg_m_style = F.normalize(neg_out["mem_style_vec"].float(), p=2, dim=-1, eps=1e-6)
            neg_p_style_cos = (neg_p_style * neg_m_style[:, None, :]).sum(dim=-1)
            loss_para_style_neg = _masked_mean(
                torch.clamp(neg_p_style_cos - 0.15, min=0.0).pow(2),
                neg_diff_author_mask[:, None] * neg_para_mask * neg_keep_gt[:, None],
            )
            loss_para_style_mem = 0.5 * (loss_para_style_own + loss_para_style_neg)
        else:
            loss_para_style_mem = loss_para_style_own
    else:
        loss_para_plot_mem = loss_para_plot_own
        loss_para_style_mem = loss_para_style_own

    loss_para_mem = 0.60 * loss_para_plot_mem + 0.40 * loss_para_style_mem

    # 8. Counterfactual swapped-memory supervision (delayed until memory is warm via cf_scale)
    if (
        neg_out is not None
        and neg_para_mask is not None
        and neg_keep_gt is not None
        and float(neg_keep_gt.sum().item()) > 0.5
        and cf_scale > 0.0
    ):
        neg_ch_logits = neg_out["chapter_logits"].float()
        neg_ch_targets = torch.ones((neg_ch_logits.shape[0],), dtype=torch.long, device=device)
        loss_neg_ch = _masked_mean(
            F.cross_entropy(neg_ch_logits, neg_ch_targets, label_smoothing=ch_label_smooth, reduction="none"),
            neg_keep_gt,
        )
        neg_p_logits = neg_out["para_contam_logits"].float()
        neg_p_targets = torch.full_like(neg_p_logits, 0.97)
        loss_neg_para = _masked_mean(
            F.binary_cross_entropy_with_logits(neg_p_logits, neg_p_targets, reduction="none"),
            neg_para_mask * neg_keep_gt[:, None],
        )
        loss_neg_cf = cf_scale * (0.30 * loss_neg_ch + 0.25 * loss_neg_para)
    else:
        neg_ch_logits = None
        loss_neg_cf = chapter_logits.sum() * 0.0

    if stage2b_mode or stage2c_mode:
        cl_mask = (chapter_labels == 0) & (keep_gt > 0.5)
        wf_mask = (chapter_labels == 1) & (keep_gt > 0.5)
        cl_s = wf_logit[cl_mask]
        cl_w = torch.where(is_pov[cl_mask] > 0.5, 1.35, 1.0)
        wf_parts = [wf_logit[wf_mask]]
        if (
            neg_ch_logits is not None
            and neg_keep_gt is not None
            and float(neg_keep_gt.sum().item()) > 0.5
            and cf_scale > 0.0
        ):
            neg_wf_s = (neg_ch_logits[:, 1] - neg_ch_logits[:, 0])[neg_keep_gt > 0.5]
            if neg_wf_s.numel() > 0:
                wf_parts.append(neg_wf_s)
        all_wf_s = torch.cat(wf_parts, dim=0)
        wf_margin = 2.5 if stage2c_mode else 2.0
        if cl_s.numel() > 0 and all_wf_s.numel() > 0:
            pair_viol = F.relu(wf_margin - (all_wf_s[:, None] - cl_s[None, :])).pow(2)
            pair_w = cl_w[None, :].expand_as(pair_viol)
            loss_wf_pair_margin = (pair_viol * pair_w).sum() / pair_w.sum().clamp(min=1e-6)
        else:
            loss_wf_pair_margin = chapter_logits.sum() * 0.0

        if stage2c_mode:
            ms_mask = (chapter_labels == 2) & (keep_gt > 0.5)
            ms_logit = chapter_logits[:, 2] - chapter_logits[:, 0]
            ms_pos = ms_logit[ms_mask]
            ms_neg = ms_logit[cl_mask]
            if ms_neg.numel() > 0 and ms_pos.numel() > 0:
                ms_viol = F.relu(2.0 - (ms_pos[:, None] - ms_neg[None, :])).pow(2)
                ms_pw = cl_w[None, :].expand_as(ms_viol)
                loss_ms_pair_margin = (ms_viol * ms_pw).sum() / ms_pw.sum().clamp(min=1e-6)
            else:
                loss_ms_pair_margin = chapter_logits.sum() * 0.0
        else:
            loss_ms_pair_margin = chapter_logits.sum() * 0.0
    else:
        loss_wf_pair_margin = chapter_logits.sum() * 0.0
        loss_ms_pair_margin = chapter_logits.sum() * 0.0

    # Drop artificial prefix attention floor (proved unstable in ablation); keep metric logged.
    loss_mem_attn = chapter_logits.sum() * 0.0

    clean_hinge_w = 0.15 if stage2c_mode else 0.45
    wf_pair_w = 0.45 if stage2c_mode else 0.35
    total_loss = (
        1.40 * loss_chapter
        + 0.65 * loss_bin_anom
        + 0.75 * loss_wf_lowfpr
        + loss_logit_l2
        + clean_hinge_w * loss_clean_tail_hinge
        + wf_pair_w * loss_wf_pair_margin
        + (0.25 * loss_ms_pair_margin if stage2c_mode else 0.0)
        + 1.10 * loss_para_gt
        + 0.55 * loss_para_soft
        + 0.75 * loss_probe
        + 0.20 * loss_gain
        + 1.00 * loss_soup
        + 0.80 * loss_cut_gt
        + 0.20 * loss_cut_soft
        + 0.70 * loss_mem_align
        + 0.75 * loss_style_match
        + 0.70 * loss_plot_cos
        + 0.25 * loss_style_nce
        + 0.25 * loss_plot_nce
        + 0.35 * loss_para_mem
        + 0.40 * loss_style_inv
        + 0.25 * des_ch_loss
        + loss_neg_cf
        + loss_mem_attn
    )

    stats = {
        "loss": float(total_loss.item()),
        "l_chapter": float(loss_chapter.item()),
        "l_bin_anom": float(loss_bin_anom.item()),
        "l_wf_lowfpr": float(loss_wf_lowfpr.item()),
        "l_clean_hinge": float(loss_clean_tail_hinge.item()),
        "l_wf_pair": float(loss_wf_pair_margin.item()),
        "l_ms_pair": float(loss_ms_pair_margin.item()),
        "l_para_gt": float(loss_para_gt.item()),
        "l_para_soft": float(loss_para_soft.item()),
        "l_probe": float(loss_probe.item()),
        "l_gain": float(loss_gain.item()),
        "l_soup": float(loss_soup.item()),
        "l_cut": float(loss_cut_gt.item()),
        "l_mem_align": float(loss_mem_align.item()),
        "l_style_match": float(loss_style_match.item()),
        "l_plot_cos": float(loss_plot_cos.item()),
        "l_style_nce": float(loss_style_nce.item()),
        "l_plot_nce": float(loss_plot_nce.item()),
        "l_para_mem": float(loss_para_mem.item()),
        "l_neg_cf": float(loss_neg_cf.item()),
        "l_style_inv": float(loss_style_inv.item()),
        "mem_attn_mass": float(_masked_mean(mem_attn_mass, mem_active).item()) if float(mem_active.sum().item()) > 0.5 else 0.0,
        "cb_triggered": float(cb_triggered_t.item()),
        "clean_teacher_seen": float(clean_teacher_seen_t.item()),
    }
    return total_loss, stats


def _safe_auc(y_true: Sequence[int], y_score: Sequence[float]) -> float:
    if len(set(y_true)) < 2:
        return float("nan")
    return float(roc_auc_score(y_true, y_score))


def _best_f1_at_max_fpr(y_true: Sequence[int], scores: Sequence[float], max_fpr: float = 0.02) -> Tuple[float, float]:
    """Compute max binary F1 and recall subject to clean FPR <= max_fpr (tie-safe)."""
    if not y_true:
        return 0.0, 0.0
    y = np.asarray(y_true, dtype=np.int32)
    s = np.asarray(scores, dtype=np.float64)
    n_pos = int((y == 1).sum())
    n_neg = int((y == 0).sum())
    if n_pos == 0 or n_neg == 0:
        return 0.0, 0.0
    order = np.argsort(-s, kind="mergesort")
    s_sorted = s[order]
    y_sorted = y[order]
    tp = np.cumsum(y_sorted == 1)
    fp = np.cumsum(y_sorted == 0)
    distinct = np.where(np.r_[True, s_sorted[1:] != s_sorted[:-1], True])[0]
    end_idx = distinct[1:] - 1
    best_f1 = 0.0
    best_rec = 0.0
    for idx in end_idx:
        fpr = float(fp[idx]) / float(n_neg)
        if fpr <= max_fpr:
            tpi = float(tp[idx])
            fpi = float(fp[idx])
            denom = 2.0 * tpi + fpi + float(n_pos - tpi)
            f1 = (2.0 * tpi / denom) if denom > 0.0 else 0.0
            if f1 > best_f1:
                best_f1 = f1
                best_rec = tpi / float(n_pos)
    return best_f1, best_rec


def _select_stratified_val_records(val_records: Sequence[Dict[str, Any]], max_total: int) -> List[Dict[str, Any]]:
    """Deterministically select a balanced archetype-stratified subset of val_records."""
    if max_total <= 0 or len(val_records) <= max_total:
        return list(val_records)
    by_arch: Dict[str, List[Dict[str, Any]]] = {}
    for rec in val_records:
        by_arch.setdefault(str(rec["archetype"]), []).append(rec)
    total = len(val_records)
    selected: List[Dict[str, Any]] = []
    for arch in sorted(by_arch.keys()):
        bucket = by_arch[arch]
        quota = max(1, int(round(max_total * (len(bucket) / float(total)))))
        quota = min(len(bucket), quota)
        if quota == len(bucket):
            selected.extend(bucket)
        else:
            idxs = [int(round(i * (len(bucket) - 1) / max(1, quota - 1))) for i in range(quota)] if quota > 1 else [0]
            selected.extend(bucket[k] for k in idxs)
    return selected


def _select_noctx_records(val_records: Sequence[Dict[str, Any]], max_per_class: int) -> List[Dict[str, Any]]:
    """Build stripped-context (prev_tail="", next_head="") CLEAN and pure WHOLE_FOREIGN_* slice."""
    clean_pool = [r for r in val_records if int(r["chapter_label"]) == 0]
    wf_pool = [r for r in val_records if str(r["archetype"]).startswith("WHOLE_FOREIGN_")]

    def _pick(pool: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
        if len(pool) <= max_per_class:
            chosen = pool
        else:
            chosen = [pool[int(round(i * (len(pool) - 1) / max(1, max_per_class - 1)))] for i in range(max_per_class)]
        return [{**r, "prev_tail": "", "next_head": ""} for r in chosen]

    return _pick(clean_pool) + _pick(wf_pool)


@torch.no_grad()
def evaluate_validation(
    model: NovelGuardNet,
    val_records: List[Dict[str, Any]],
    tokenizer: V9Tokenizer,
    teacher_map: Dict[str, Dict[str, Any]],
    device: torch.device,
    batch_size: int = 8,
    seq_len: int = 1280,
    max_noctx_per_class: int = 250,
    use_amp: bool = False,
    amp_dtype: torch.dtype = torch.float32,
    stage2b_mode: bool = False,
    stage2c_mode: bool = False,
    val_drop_next_head: bool = False,
) -> Dict[str, float]:
    """Evaluate student model on val.jsonl + memory/stripped-context discrimination metrics."""
    model.eval()
    collator = BatchCollator(
        tokenizer=tokenizer,
        teacher_map=teacher_map,
        max_paras=96,
        anchor_max_seq_len=512,
        context_drop_prob=0.0,
        is_train=False,
        stage2b_mode=stage2b_mode,
        val_drop_next_head=val_drop_next_head,
    )
    collator.set_max_seq_len(seq_len)
    loader = DataLoader(val_records, batch_size=batch_size, shuffle=False, collate_fn=collator)

    ch_true: List[int] = []
    ch_pred: List[int] = []
    anom_true: List[int] = []
    anom_pred: List[int] = []
    anom_scores: List[float] = []
    prev_anom_true: List[int] = []
    prev_anom_scores: List[float] = []
    wf_clean_true: List[int] = []
    wf_clean_scores: List[float] = []
    clean_cp1_vals: List[float] = []
    wf_cp1_vals: List[float] = []
    clean_soup_vals: List[float] = []
    soup_true: List[int] = []
    soup_prob: List[float] = []
    contam_true: List[int] = []
    contam_prob: List[float] = []
    sm_true: List[int] = []
    sm_prob: List[float] = []
    sc_true: List[int] = []
    sc_score: List[float] = []
    ttt_true: List[int] = []
    ttt_score: List[float] = []
    mem_masses: List[float] = []
    cut_errs: List[int] = []
    val_losses: List[float] = []
    contig_fp = 0
    contig_total = 0
    pov_fp = 0
    pov_total = 0
    wn_clean_fp = 0
    wn_clean_total = 0
    benign_ps_fp = 0
    benign_ps_total = 0

    book_a0_pairs: Dict[int, Dict[str, Any]] = {}

    for batch in loader:
        mem_s, mem_p, a0_s, a_last_s, a0_t, a_last_t, mem_act, anchor_valid = rollout_anchor_memory(
            model, batch, device=device, use_amp=use_amp, amp_dtype=amp_dtype, is_train=False
        )
        prim = _move_tensor_dict(batch["primary"], device)
        with torch.amp.autocast(device_type=device.type, dtype=amp_dtype, enabled=use_amp):
            out = model.forward_train(
                prim["input_ids"],
                prim["attention_mask"],
                prim["segment_ids"],
                prim["para_positions"],
                prim["para_mask"],
                mem_s,
                mem_p,
                grl_lambda=0.0,
            )
        loss, _ = compute_student_losses(
            model,
            out,
            batch,
            device=device,
            mem_active=mem_act,
            anchor_valid=anchor_valid,
            a0_style_vec=a0_s,
            a_last_style_vec=a_last_s,
            a0_ttt_embed=a0_t,
            a_last_ttt_embed=a_last_t,
            desens_out=None,
            progress=1.0,
            stage2b_mode=stage2b_mode,
            stage2c_mode=stage2c_mode,
        )
        val_losses.append(float(loss.item()))

        ch_logits_np = out["chapter_logits"].float().cpu().numpy()
        c_probs = F.softmax(out["chapter_logits"].float(), dim=-1).cpu().numpy()
        s_probs = torch.sigmoid(out["soup_logit"].float()).cpu().numpy()
        p_probs = torch.sigmoid(out["para_contam_logits"].float()).cpu().numpy()
        sm_probs = torch.sigmoid(out["style_match"].float()).cpu().numpy()
        sc_vals = out["style_cos"].float().cpu().numpy()
        cut_probs = F.softmax(out["cut_logits"].float(), dim=-1).cpu().numpy()
        ttt_vecs = F.normalize(out["ttt_embed"].float(), p=2, dim=-1, eps=1e-6)
        a_last_t_n = F.normalize(a_last_t.float(), p=2, dim=-1, eps=1e-6)
        ttt_cos_vals = (ttt_vecs * a_last_t_n).sum(dim=-1).cpu().numpy()
        masses = out["mem_attn_mass"].float().cpu().numpy()

        a0_s_np = a0_s.cpu().numpy()
        a1_s_np = a_last_s.cpu().numpy()
        a0_t_np = a0_t.cpu().numpy()
        a1_t_np = a_last_t.cpu().numpy()
        a0_hashes = batch["a0_hashes"]
        b_ids = batch["book_ids"].numpy()
        a_ids = batch["author_ids"].numpy()
        has_a0_np = batch["has_anchors"][0].numpy()
        mem_a_np = mem_act.cpu().numpy()

        p_mask = batch["primary"]["para_mask"].numpy()
        p_lbls = batch["para_labels"].numpy()
        ch_lbls = batch["chapter_labels"].numpy()
        soup_lbls = batch["is_soup"].numpy()
        sm_lbls = batch["style_match_targets"].numpy()
        sm_masks = batch["style_match_mask"].numpy()
        cut_tgts = batch["cut_targets"].numpy()
        has_prev_np = batch["has_prev_tail"].numpy()
        archetypes = batch["archetypes"]
        wn_tags_batch = batch.get("wild_noise_tags") or [[] for _ in range(len(ch_lbls))]
        p_max = cut_probs.shape[1] - 1

        for i in range(len(ch_lbls)):
            yt = int(ch_lbls[i])
            yp = int(np.argmax(c_probs[i]))
            arch = str(archetypes[i])
            ch_true.append(yt)
            ch_pred.append(yp)

            bid = int(b_ids[i])
            if bool(has_a0_np[i]) and a0_hashes[i] != 0:
                entry = book_a0_pairs.setdefault(bid, {"aid": int(a_ids[i]), "hashes": [], "s": [], "t": []})
                if len(entry["hashes"]) < 2 and a0_hashes[i] not in entry["hashes"]:
                    entry["hashes"].append(a0_hashes[i])
                    entry["s"].append(a0_s_np[i])
                    entry["t"].append(a0_t_np[i])

            if mem_a_np[i] > 0.5:
                mem_masses.append(float(masses[i]))

            if yt == 0:
                clean_cp1_vals.append(float(c_probs[i, 1]))
                clean_soup_vals.append(max(float(s_probs[i]), float(c_probs[i, 3])))
            elif yt == 1:
                wf_cp1_vals.append(float(c_probs[i, 1]))
            if yt in (0, 1):
                wf_clean_true.append(1 if yt == 1 else 0)
                wf_clean_scores.append(float(ch_logits_np[i, 1] - ch_logits_np[i, 0]))

            if yt != 4:
                is_anom_true = 1 if yt in (1, 2, 3) else 0
                anom_p = float(c_probs[i, 1] + c_probs[i, 2] + c_probs[i, 3])
                anom_lse = float(
                    np.logaddexp(np.logaddexp(ch_logits_np[i, 1], ch_logits_np[i, 2]), ch_logits_np[i, 3])
                )
                anom_logit = float(anom_lse - ch_logits_np[i, 0])
                is_anom_pred = 1 if anom_p >= 0.5 else 0
                anom_true.append(is_anom_true)
                anom_pred.append(is_anom_pred)
                anom_scores.append(anom_logit)
                if bool(has_prev_np[i]):
                    prev_anom_true.append(is_anom_true)
                    prev_anom_scores.append(anom_logit)
                if yt == 0:
                    wn_i = set(wn_tags_batch[i])
                    if any(t.startswith(("N1_", "N2_", "N3_", "N4_", "N5_", "N6_")) for t in wn_i):
                        wn_clean_total += 1
                        if is_anom_pred == 1:
                            wn_clean_fp += 1
                    if "N3_benign_author_ps_tail" in wn_i:
                        benign_ps_total += 1
                        if is_anom_pred == 1 or yp == 2:
                            benign_ps_fp += 1
                    if arch == "CLEAN_CONTIGUOUS":
                        contig_total += 1
                        if is_anom_pred == 1:
                            contig_fp += 1
                    elif arch == "CLEAN_POV_CUTAWAY":
                        pov_total += 1
                        if is_anom_pred == 1:
                            pov_fp += 1
                if mem_a_np[i] > 0.5 and yt in (0, 1):
                    ttt_true.append(1 if yt == 1 else 0)
                    ttt_score.append(float(-ttt_cos_vals[i]))

            soup_true.append(int(soup_lbls[i] > 0.5))
            soup_prob.append(float(s_probs[i]))

            if sm_masks[i] > 0.5:
                sm_true.append(int(sm_lbls[i] > 0.5))
                sm_prob.append(float(sm_probs[i]))
                sc_true.append(int(sm_lbls[i] > 0.5))
                sc_score.append(float(sc_vals[i]))

            n_slots = int(p_mask[i].sum())
            for k in range(n_slots):
                contam_true.append(int(p_lbls[i, k] > 0.5))
                contam_prob.append(float(p_probs[i, k]))

            if cut_tgts[i] < p_max and n_slots > 0:
                pred_cut = int(np.argmax(cut_probs[i, :n_slots]))
                cut_errs.append(abs(pred_cut - int(cut_tgts[i])))

    # Pure-chapter zero-memory book & author separation AUC using TWO distinct a0 anchors per book!
    pure_s_y: List[int] = []
    pure_s_v: List[float] = []
    pure_t_y: List[int] = []
    pure_t_v: List[float] = []
    sa_s_y: List[int] = []
    sa_s_v: List[float] = []
    b_keys = sorted(bid for bid, e in book_a0_pairs.items() if len(e["s"]) >= 2)
    for bi in b_keys:
        ei = book_a0_pairs[bi]
        aid_i, s_i0, t_i0 = ei["aid"], ei["s"][0], ei["t"][0]
        for bj in b_keys:
            ej = book_a0_pairs[bj]
            aid_j, s_j1, t_j1 = ej["aid"], ej["s"][1], ej["t"][1]
            sc_ij = float(np.dot(s_i0, s_j1))
            tc_ij = float(np.dot(t_i0, t_j1))
            if bi == bj:
                pure_s_y.append(1)
                pure_s_v.append(sc_ij)
                pure_t_y.append(1)
                pure_t_v.append(tc_ij)
            else:
                pure_t_y.append(0)
                pure_t_v.append(tc_ij)
                if aid_i != aid_j:
                    pure_s_y.append(0)
                    pure_s_v.append(sc_ij)
                    sa_s_y.append(0)
                    sa_s_v.append(sc_ij)
                else:
                    sa_s_y.append(1)
                    sa_s_v.append(sc_ij)

    # Stripped-context (prev=None, next=None) WHOLE_FOREIGN vs CLEAN evaluation
    noctx_recs = _select_noctx_records(val_records, max_per_class=max_noctx_per_class)
    noctx_y: List[int] = []
    noctx_l10: List[float] = []
    noctx_sm_y: List[int] = []
    noctx_sm_s: List[float] = []
    noctx_ttt_y: List[int] = []
    noctx_ttt_s: List[float] = []
    noctx_pc_y: List[int] = []
    noctx_pc_s: List[float] = []
    if noctx_recs:
        nc_loader = DataLoader(noctx_recs, batch_size=batch_size, shuffle=False, collate_fn=collator)
        for batch in nc_loader:
            mem_s, mem_p, _a0s, _a1s, _a0t, a_last_t, mem_act, _av = rollout_anchor_memory(
                model, batch, device=device, use_amp=use_amp, amp_dtype=amp_dtype, is_train=False
            )
            prim = _move_tensor_dict(batch["primary"], device)
            with torch.amp.autocast(device_type=device.type, dtype=amp_dtype, enabled=use_amp):
                out = model.forward_train(
                    prim["input_ids"],
                    prim["attention_mask"],
                    prim["segment_ids"],
                    prim["para_positions"],
                    prim["para_mask"],
                    mem_s,
                    mem_p,
                    grl_lambda=0.0,
                )
            ch_l = out["chapter_logits"].float().cpu().numpy()
            sm_l = out["style_match"].float().cpu().numpy()
            pc_vals = out["plot_cos"].float().cpu().numpy()
            ttt_v = F.normalize(out["ttt_embed"].float(), p=2, dim=-1, eps=1e-6)
            a_tn = F.normalize(a_last_t.float(), p=2, dim=-1, eps=1e-6)
            t_cos = (ttt_v * a_tn).sum(dim=-1).cpu().numpy()
            ch_lbls = batch["chapter_labels"].numpy()
            sm_lbls = batch["style_match_targets"].numpy()
            sm_masks = batch["style_match_mask"].numpy()
            mem_np = mem_act.cpu().numpy()
            for i in range(len(ch_lbls)):
                yt = int(ch_lbls[i])
                noctx_y.append(1 if yt == 1 else 0)
                noctx_l10.append(float(ch_l[i, 1] - ch_l[i, 0]))
                if sm_masks[i] > 0.5:
                    noctx_sm_y.append(1 if sm_lbls[i] < 0.5 else 0)
                    noctx_sm_s.append(float(-sm_l[i]))
                if mem_np[i] > 0.5:
                    noctx_ttt_y.append(1 if yt == 1 else 0)
                    noctx_ttt_s.append(float(-t_cos[i]))
                    noctx_pc_y.append(1 if yt == 1 else 0)
                    noctx_pc_s.append(float(-pc_vals[i]))

    macro_f1 = float(f1_score(ch_true, ch_pred, average="macro", zero_division=0))
    anom_f1 = float(f1_score(anom_true, anom_pred, average="binary", zero_division=0)) if anom_true else 0.0
    f1_2pct, rec_2pct = _best_f1_at_max_fpr(anom_true, anom_scores, max_fpr=0.02)
    prev_f1_2pct, _ = _best_f1_at_max_fpr(prev_anom_true, prev_anom_scores, max_fpr=0.02)
    _, wf_rec_2pct = _best_f1_at_max_fpr(wf_clean_true, wf_clean_scores, max_fpr=0.02)
    clean_neg = [i for i, y in enumerate(anom_true) if y == 0]
    clean_fpr = (
        sum(1 for i in clean_neg if anom_pred[i] == 1) / len(clean_neg) if clean_neg else 0.0
    )
    clean_contiguous_fpr = float(contig_fp / contig_total) if contig_total > 0 else 0.0
    clean_pov_cutaway_fpr = float(pov_fp / pov_total) if pov_total > 0 else 0.0
    return {
        "val_loss": float(np.mean(val_losses)) if val_losses else float("nan"),
        "chapter_macro_f1": macro_f1,
        "anomaly_binary_f1": anom_f1,
        "binary_f1_at_2pct_fpr": float(f1_2pct),
        "prev_binary_f1_at_2pct_fpr": float(prev_f1_2pct),
        "recall_at_2pct_fpr": float(rec_2pct),
        "wf_vs_clean_auc": _safe_auc(wf_clean_true, wf_clean_scores),
        "wf_vs_clean_rec_at_2pct_fpr": float(wf_rec_2pct),
        "clean_cp1_p98": float(np.percentile(clean_cp1_vals, 98)) if clean_cp1_vals else float("nan"),
        "clean_cp1_p99": float(np.percentile(clean_cp1_vals, 99)) if clean_cp1_vals else float("nan"),
        "wf_cp1_p50": float(np.percentile(wf_cp1_vals, 50)) if wf_cp1_vals else float("nan"),
        "clean_soup_p99": float(np.percentile(clean_soup_vals, 99)) if clean_soup_vals else float("nan"),
        "clean_fpr": float(clean_fpr),
        "clean_contiguous_fpr": clean_contiguous_fpr,
        "clean_pov_cutaway_fpr": clean_pov_cutaway_fpr,
        "val_wild_noise_clean_fpr": float(wn_clean_fp / wn_clean_total) if wn_clean_total > 0 else 0.0,
        "val_benign_ps_tail_false_splice_rate": float(benign_ps_fp / benign_ps_total) if benign_ps_total > 0 else 0.0,
        "soup_auc": _safe_auc(soup_true, soup_prob),
        "para_contam_auc": _safe_auc(contam_true, contam_prob),
        "style_match_auc": _safe_auc(sm_true, sm_prob),
        "style_cos_auc": _safe_auc(sc_true, sc_score),
        "ttt_cos_auc": _safe_auc(ttt_true, ttt_score),
        "pure_book_style_auc": _safe_auc(pure_s_y, pure_s_v),
        "pure_book_ttt_auc": _safe_auc(pure_t_y, pure_t_v),
        "same_author_diff_book_style_auc": _safe_auc(sa_s_y, sa_s_v),
        "wf_noctx_auc": _safe_auc(noctx_y, noctx_l10),
        "wf_noctx_sm_auc": _safe_auc(noctx_sm_y, noctx_sm_s),
        "wf_noctx_ttt_auc": _safe_auc(noctx_ttt_y, noctx_ttt_s),
        "wf_noctx_plot_cos_auc": _safe_auc(noctx_pc_y, noctx_pc_s),
        "mem_attn_mass": float(np.mean(mem_masses)) if mem_masses else 0.0,
        "cut_mae": float(np.mean(cut_errs)) if cut_errs else float("nan"),
        "cut_acc_tol1": float(np.mean([e <= 1 for e in cut_errs])) if cut_errs else float("nan"),
    }


def _select_stage_seq_len(
    stage: int,
    step_idx: int,
    stage2_seq_lens: Sequence[int],
    rng: random.Random,
    stage1_seq_len: int = 1024,
    stage2_seq_weights: Optional[Sequence[float]] = None,
) -> int:
    if stage == 1:
        return int(stage1_seq_len)
    # Deterministic cycling during first len(stage2_seq_lens) steps ensures all lengths get exercised even in dry-run.
    if step_idx < len(stage2_seq_lens):
        return int(stage2_seq_lens[step_idx])
    if stage2_seq_weights is not None:
        if len(stage2_seq_weights) != len(stage2_seq_lens):
            raise ValueError(
                f"--stage2-seq-weights length ({len(stage2_seq_weights)}) must match "
                f"--stage2-seq-lens length ({len(stage2_seq_lens)})"
            )
        weights = [float(w) for w in stage2_seq_weights]
    elif len(stage2_seq_lens) == 3:
        weights = [0.5, 0.3, 0.2]
    else:
        weights = [1.0 / len(stage2_seq_lens)] * len(stage2_seq_lens)
    return int(rng.choices(list(stage2_seq_lens), weights=weights, k=1)[0])


def _build_lr_scheduler(
    optimizer: torch.optim.Optimizer,
    total_steps: int,
    warmup_steps: int,
    freeze_backbone_steps: int = 0,
    backbone_ramp_steps: int = 100,
    has_protected_group: bool = False,
) -> torch.optim.lr_scheduler.LambdaLR:
    total_steps = max(1, total_steps)
    warmup_steps = max(0, min(warmup_steps, total_steps))
    freeze_steps = max(0, int(freeze_backbone_steps))
    ramp_steps = max(1, int(backbone_ramp_steps))

    def _cosine_mult(step: int) -> float:
        if warmup_steps > 0 and step < warmup_steps:
            return float(step + 1) / float(warmup_steps)
        progress = float(step - warmup_steps) / float(max(1, total_steps - warmup_steps))
        return 0.05 + 0.95 * 0.5 * (1.0 + math.cos(math.pi * min(1.0, max(0.0, progress))))

    if not has_protected_group or len(optimizer.param_groups) < 2:
        return torch.optim.lr_scheduler.LambdaLR(optimizer, _cosine_mult)

    def _protected_mult(step: int) -> float:
        if step < freeze_steps:
            return 0.0
        ramp = min(1.0, float(step - freeze_steps + 1) / float(ramp_steps))
        return ramp * _cosine_mult(step)

    lambdas = [_protected_mult] + [_cosine_mult for _ in range(len(optimizer.param_groups) - 1)]
    return torch.optim.lr_scheduler.LambdaLR(optimizer, lambdas)


def _save_checkpoint(
    path: Path,
    model: NovelGuardNet,
    optimizer: torch.optim.Optimizer,
    scheduler: torch.optim.lr_scheduler.LambdaLR,
    epoch: int,
    stage: int,
    global_step: int,
    best_score: float,
    val_metrics: Dict[str, float],
    best_stage2_compliant: bool = False,
) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_suffix(".pt.tmp")
    payload = {
        "model_state_dict": model.state_dict(),
        "optimizer_state_dict": optimizer.state_dict(),
        "scheduler_state_dict": scheduler.state_dict(),
        "model_config": asdict(model.config),
        "epoch": epoch,
        "stage": stage,
        "global_step": global_step,
        "best_score": best_score,
        "best_stage2_compliant": best_stage2_compliant,
        "val_metrics": val_metrics,
    }
    torch.save(payload, str(tmp_path))
    tmp_path.replace(path)


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Train V9 NovelGuardNet student with Stage-0 bi-encoder warmup & Pure-7B distillation.")
    parser.add_argument("--arch", choices=("small", "base"), default="small")
    parser.add_argument("--stage", type=int, choices=(0, 1, 2), default=1)
    parser.add_argument("--device", choices=("cpu", "cuda", "mps"), default="cpu")
    parser.add_argument("--amp", action="store_true", help="Enable fp16 autocast ONLY for CUDA/MPS matmuls.")
    parser.add_argument("--grad-checkpointing", action="store_true")

    parser.add_argument("--train-path", type=Path, default=DEFAULT_TRAIN_PATH)
    parser.add_argument("--val-path", type=Path, default=DEFAULT_VAL_PATH)
    parser.add_argument("--teacher-path", type=Path, default=DEFAULT_TEACHER_PATH)
    parser.add_argument("--pretrained-bin", type=Path, default=None)
    parser.add_argument("--init-checkpoint", type=Path, default=None, help="Load model weights for Stage 1/2.")
    parser.add_argument("--resume", type=Path, default=None, help="Resume full training state from .pt checkpoint.")
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_CKPT_DIR)

    parser.add_argument("--epochs", type=int, default=4)
    parser.add_argument("--batch-size", type=int, default=8)
    parser.add_argument("--grad-accum-steps", type=int, default=1)
    parser.add_argument("--lr", type=float, default=3e-4)
    parser.add_argument("--backbone-lr", type=float, default=0.0, help="Protected backbone/Stage-0 projection LR (>0 enables differential LR).")
    parser.add_argument("--freeze-backbone-steps", type=int, default=0, help="Freeze protected backbone/Stage-0 projections for N optimizer steps in Stage 1/2.")
    parser.add_argument("--cf-start-step", type=int, default=250, help="Delay counterfactual neg_out forward/loss until optimizer step >= N.")
    parser.add_argument("--weight-decay", type=float, default=0.01)
    parser.add_argument("--warmup-ratio", type=float, default=0.08)
    parser.add_argument("--max-grad-norm", type=float, default=2.0)
    parser.add_argument("--teacher-oversample", type=int, default=3)
    parser.add_argument("--long-clean-oversample", type=int, default=1)
    parser.add_argument("--min-teacher-samples", type=int, default=1000)
    parser.add_argument("--anchor-max-seq-len", type=int, default=512)
    parser.add_argument("--max-anchors-train", type=int, default=4)
    parser.add_argument("--stage1-seq-len", type=int, default=1024)
    parser.add_argument("--stage0-warmup-seq-steps", type=int, default=-1)
    parser.add_argument("--stage2-seq-lens", type=int, nargs="+", default=[1280, 2048, 4096])
    parser.add_argument("--stage2-seq-weights", type=float, nargs="+", default=None)
    parser.add_argument("--stage2b-mode", action="store_true", help="Enable Stage 2b targeted fine-tuning pipeline.")
    parser.add_argument("--stage2c-mode", action="store_true", help="Enable Stage 2c rebalanced layers.6..11 + cold-start fine-tuning pipeline.")
    parser.add_argument("--drop-next-head", action="store_true", help="Strictly enforce next_head=None across all train/val/counterfactual views (V10 online parity).")
    parser.add_argument("--online-punct-jitter-prob", type=float, default=0.02, help="Light online half-width punctuation/indent jitter probability on non-teacher training batches.")

    parser.add_argument("--grl-start", type=float, default=None, help="Override GRL start lambda.")
    parser.add_argument("--grl-end", type=float, default=None, help="Override GRL end lambda.")
    parser.add_argument("--num-adv-books", type=int, default=400)
    parser.add_argument("--num-adv-genres", type=int, default=16)
    parser.add_argument("--split-index", type=Path, default=None, help="Optional P1 book_split_index.json for zero-holdout primary+donor guard.")
    parser.add_argument("--queue-size", type=int, default=256)
    parser.add_argument("--context-drop-prob", type=float, default=0.45)
    parser.add_argument(
        "--mem-noise-max",
        type=float,
        default=0.0,
        help="Max isotropic Gaussian noise std applied to active memory slots before primary/desens forward in training.",
    )
    parser.add_argument(
        "--logit-l2-weight",
        type=float,
        default=1.5e-3,
        help="L2 regularization coefficient on chapter_logits.",
    )
    parser.add_argument("--early-gate-step", type=int, default=0)
    parser.add_argument("--early-gate-samples", type=int, default=800)

    parser.add_argument("--seed", type=int, default=20261215)
    parser.add_argument("--log-every", type=int, default=25)
    parser.add_argument("--max-steps", type=int, default=0, help="Stop after N optimizer steps (0 = full).")
    parser.add_argument("--val-max-samples", type=int, default=0, help="Cap validation records (0 = full).")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--allow-missing-teacher", action="store_true")
    parser.add_argument(
        "--audit-manifest",
        type=Path,
        default=DEFAULT_AUDIT_MANIFEST_PATH,
        help="Path to audit_manifest.jsonl enforcing 100%% PASS verdict coverage on train & val book_ids (skipped under --dry-run).",
    )
    return parser.parse_args(argv)


def _encode_stage0_embeddings(
    model: NovelGuardNet,
    td: Dict[str, torch.Tensor],
    device: torch.device,
    use_amp: bool = False,
    amp_dtype: torch.dtype = torch.float32,
    return_mem_roundtrip: bool = False,
) -> Tuple[torch.Tensor, ...]:
    """Pure zero-memory text encoding for Stage-0 bi-encoder training (symmetric grad flow)."""
    td_dev = _move_tensor_dict(td, device)
    bsz = td_dev["input_ids"].shape[0]
    c = model.config
    zeros_s = torch.zeros((bsz, c.num_style_mem, c.mem_dim), dtype=torch.float32, device=device)
    zeros_p = torch.zeros((bsz, c.num_plot_mem, c.mem_dim), dtype=torch.float32, device=device)
    with torch.amp.autocast(device_type=device.type, dtype=amp_dtype, enabled=use_amp):
        _, text_out, _, _, _ = model._encode(
            input_ids=td_dev["input_ids"],
            attention_mask=td_dev["attention_mask"],
            segment_ids=td_dev["segment_ids"],
            para_positions=td_dev["para_positions"],
            para_mask=td_dev["para_mask"],
            mem_style_in=zeros_s,
            mem_plot_in=zeros_p,
            compute_mem_attn_mass=False,
        )
        chapter_mean, chapter_plot_pool = model.pool_chapter_representations(
            text_out=text_out,
            segment_ids=td_dev["segment_ids"],
            attention_mask=td_dev["attention_mask"],
        )
        style_vec = F.normalize(model.style_proj(model.style_norm(chapter_mean)).float(), p=2, dim=-1, eps=1e-6)
        ttt_embed = F.normalize(model.ttt_proj(model.ttt_norm(chapter_plot_pool)).float(), p=2, dim=-1, eps=1e-6)
        if not return_mem_roundtrip:
            return style_vec, ttt_embed
        ch_s_mem = rms_norm(model.mem_style_down(chapter_mean.detach()).float(), model.eps).to(text_out.dtype)
        ch_p_mem = rms_norm(model.mem_plot_down(chapter_plot_pool.detach()).float(), model.eps).to(text_out.dtype)
        mem_s_dec = F.normalize(model.style_mem_proj(model.style_mem_norm(ch_s_mem)).float(), p=2, dim=-1, eps=1e-6)
        mem_p_dec = F.normalize(model.slot_plot_proj(model.slot_plot_norm(ch_p_mem)).float(), p=2, dim=-1, eps=1e-6)
        return style_vec, ttt_embed, mem_s_dec, mem_p_dec


@torch.no_grad()
def _evaluate_stage0_noctx(
    model: NovelGuardNet,
    noctx_records: Sequence[Dict[str, Any]],
    tokenizer: V9Tokenizer,
    device: torch.device,
    batch_size: int = 16,
    seq_len: int = 512,
    use_amp: bool = False,
    amp_dtype: torch.dtype = torch.float32,
) -> Dict[str, float]:
    """Evaluate zero-memory primary vs 2-anchor cosine AUCs on stripped-context CLEAN vs WHOLE_FOREIGN."""
    model.eval()
    eval_collator = BatchCollator(
        tokenizer=tokenizer,
        teacher_map={},
        max_paras=96,
        anchor_max_seq_len=384,
        context_drop_prob=0.0,
        is_train=False,
    )
    eval_collator.set_max_seq_len(seq_len)

    y_wf: List[int] = []
    s_ttt: List[float] = []
    y_sm: List[int] = []
    s_sty: List[float] = []
    archs: List[str] = []

    for lo in range(0, len(noctx_records), batch_size):
        chunk = list(noctx_records[lo : lo + batch_size])
        batch = eval_collator(chunk)
        ep_s, ep_t = _encode_stage0_embeddings(model, batch["primary"], device, use_amp=use_amp, amp_dtype=amp_dtype)
        ea0_s, ea0_t = _encode_stage0_embeddings(model, batch["anchors"][0], device, use_amp=use_amp, amp_dtype=amp_dtype)
        ea1_s, ea1_t = _encode_stage0_embeddings(model, batch["anchors"][1], device, use_amp=use_amp, amp_dtype=amp_dtype)
        ea_s = F.normalize(0.5 * (ea0_s + ea1_s), p=2, dim=-1, eps=1e-6)
        ea_t = F.normalize(0.5 * (ea0_t + ea1_t), p=2, dim=-1, eps=1e-6)
        cos_s = (ep_s * ea_s).sum(dim=-1).cpu().numpy()
        cos_t = (ep_t * ea_t).sum(dim=-1).cpu().numpy()

        ch_lbls = batch["chapter_labels"].numpy()
        sm_tgts = batch["style_match_targets"].numpy()
        sm_masks = batch["style_match_mask"].numpy()
        for i in range(len(chunk)):
            yt = int(ch_lbls[i])
            y_wf.append(1 if yt == 1 else 0)
            s_ttt.append(float(-cos_t[i]))
            archs.append(str(chunk[i]["archetype"]))
            if sm_masks[i] > 0.5:
                y_sm.append(1 if sm_tgts[i] < 0.5 else 0)
                s_sty.append(float(-cos_s[i]))

    f1_2, rec_2 = _best_f1_at_max_fpr(y_wf, s_ttt, max_fpr=0.02)
    metrics: Dict[str, float] = {
        "wf_noctx_ttt_auc": _safe_auc(y_wf, s_ttt),
        "wf_noctx_style_auc": _safe_auc(y_sm, s_sty),
        "ttt_f1_at_2pct_fpr": float(f1_2),
        "ttt_rec_at_2pct_fpr": float(rec_2),
    }
    y_arr = np.asarray(y_wf)
    s_arr = np.asarray(s_ttt)
    for wf_a, short in (
        ("WHOLE_FOREIGN_CROSS_GENRE", "ttt_cross_auc"),
        ("WHOLE_FOREIGN_SAME_GENRE", "ttt_same_genre_auc"),
        ("WHOLE_FOREIGN_SAME_AUTHOR", "ttt_same_author_auc"),
    ):
        mask = np.array([(a.startswith("CLEAN_") or a == wf_a) for a in archs])
        metrics[short] = _safe_auc(y_arr[mask].tolist(), s_arr[mask].tolist()) if mask.sum() > 4 else float("nan")
    for cl_a, short in (("CLEAN_CONTIGUOUS", "ttt_vs_contig_auc"), ("CLEAN_POV_CUTAWAY", "ttt_vs_pov_auc")):
        mask = np.array([(a == cl_a or a.startswith("WHOLE_FOREIGN_")) for a in archs])
        metrics[short] = _safe_auc(y_arr[mask].tolist(), s_arr[mask].tolist()) if mask.sum() > 4 else float("nan")
    return metrics


def run_stage0_biencoder(
    args: argparse.Namespace,
    model: NovelGuardNet,
    tokenizer: V9Tokenizer,
    train_records: List[Dict[str, Any]],
    val_records: List[Dict[str, Any]],
    device: torch.device,
    use_amp: bool = False,
    amp_dtype: torch.dtype = torch.float32,
) -> None:
    """Stage-0 warmup: train RoFormerV2 + style/plot/salience/memory projections cleanly as a bi-encoder."""
    bb_prefixes = ("word_embeddings", "token_type_embeddings", "layers")
    stage0_proj_prefixes = (
        "style_norm",
        "style_proj",
        "ttt_norm",
        "ttt_proj",
        "plot_salience_scorer",
    )
    stage0_codec_prefixes = (
        "mem_style_down",
        "mem_plot_down",
        "style_mem_norm",
        "style_mem_proj",
        "slot_plot_norm",
        "slot_plot_proj",
    )

    bb_params: List[torch.nn.Parameter] = []
    proj_params: List[torch.nn.Parameter] = []
    codec_params: List[torch.nn.Parameter] = []
    frozen_other: List[torch.nn.Parameter] = []
    for name, param in model.named_parameters():
        if any(name == p or name.startswith(p + ".") for p in bb_prefixes):
            param.requires_grad = True
            bb_params.append(param)
        elif any(name == p or name.startswith(p + ".") for p in stage0_proj_prefixes):
            param.requires_grad = True
            proj_params.append(param)
        elif any(name == p or name.startswith(p + ".") for p in stage0_codec_prefixes):
            param.requires_grad = True
            codec_params.append(param)
        else:
            param.requires_grad = False
            frozen_other.append(param)

    stage0_recs = [
        {**r, "prev_tail": "", "next_head": ""}
        for r in train_records
        if int(r["chapter_label"]) in (0, 1) and len(r.get("anchor_texts") or []) >= 1
    ]
    if not stage0_recs:
        raise ValueError("Stage 0 requires chapter_label in (0, 1) records with anchors.")

    max_steps = args.max_steps if args.max_steps > 0 else 300
    bb_lr = args.backbone_lr if args.backbone_lr > 0.0 else 5e-5
    proj_lr = args.lr
    codec_lr = min(1e-3, proj_lr * 3.0)
    wd = args.weight_decay if args.weight_decay > 0.0 else 0.03
    max_gn = args.max_grad_norm if args.max_grad_norm > 0.0 else 1.0
    warmup_seq_steps = (
        int(args.stage0_warmup_seq_steps)
        if args.stage0_warmup_seq_steps >= 0
        else (60 if (model.config.num_hidden_layers >= 10 and not args.dry_run) else 0)
    )

    def _split_decay_groups(param_list: Sequence[torch.nn.Parameter], lr_val: float, wd_val: float) -> List[Dict[str, Any]]:
        d_p = [p for p in param_list if p.ndim > 1]
        nd_p = [p for p in param_list if p.ndim <= 1]
        out_g: List[Dict[str, Any]] = []
        if d_p:
            out_g.append({"params": d_p, "lr": lr_val, "weight_decay": wd_val})
        if nd_p:
            out_g.append({"params": nd_p, "lr": lr_val, "weight_decay": 0.0})
        return out_g

    opt_params = _split_decay_groups(bb_params, bb_lr, wd) + _split_decay_groups(proj_params, proj_lr, wd)
    if codec_params:
        opt_params.extend(_split_decay_groups(codec_params, codec_lr, wd))
    optimizer = torch.optim.AdamW(opt_params, lr=proj_lr)
    scheduler = _build_lr_scheduler(optimizer, total_steps=max_steps, warmup_steps=min(30, max_steps))
    stage0_clip_params = bb_params + proj_params + codec_params
    s0_scaler = torch.amp.GradScaler("cuda", enabled=bool(use_amp and device.type == "cuda" and amp_dtype == torch.float16))
    s0_accum = max(1, int(getattr(args, "grad_accum_steps", 1)))

    noctx_val = _select_noctx_records(val_records, max_per_class=250)
    rng = random.Random(args.seed)
    tr_collator = BatchCollator(
        tokenizer=tokenizer,
        teacher_map={},
        max_paras=96,
        anchor_max_seq_len=384,
        max_anchors_train=2,
        context_drop_prob=1.0,
        is_train=True,
        seed=args.seed,
    )
    tr_collator.set_max_seq_len(512)

    print(
        f"[STAGE 0] device={device.type} records={len(stage0_recs)} val_noctx={len(noctx_val)} "
        f"batch_size={args.batch_size} max_steps={max_steps} bb_lr={bb_lr:.2e} proj_lr={proj_lr:.2e} "
        f"codec_lr={codec_lr:.2e} warmup_seq_steps={warmup_seq_steps} wd={wd:.3f} max_gn={max_gn:.2f}",
        flush=True,
    )

    pool = list(stage0_recs)
    rng.shuffle(pool)
    cursor = 0

    def next_chunk() -> List[Dict[str, Any]]:
        nonlocal pool, cursor
        if cursor + args.batch_size > len(pool):
            rng.shuffle(pool)
            cursor = 0
        chunk = pool[cursor : cursor + args.batch_size]
        cursor += args.batch_size
        return chunk

    args.out_dir.mkdir(parents=True, exist_ok=True)
    best_path = args.out_dir / "stage0_best.pt"
    last_path = args.out_dir / "stage0_last.pt"
    best_score = float("-inf")
    running_loss = 0.0
    t0 = time.perf_counter()

    def _save_stage0(path: Path, step_i: int, score_val: float, metrics: Dict[str, float]) -> None:
        for p in frozen_other:
            p.requires_grad = True
        _save_checkpoint(
            path=path,
            model=model,
            optimizer=optimizer,
            scheduler=scheduler,
            epoch=0,
            stage=0,
            global_step=step_i,
            best_score=score_val,
            val_metrics=metrics,
            best_stage2_compliant=False,
        )
        for p in frozen_other:
            p.requires_grad = False

    last_metrics: Dict[str, float] = {}
    for step in range(1, max_steps + 1):
        model.train()
        if step <= warmup_seq_steps:
            tr_collator.set_max_seq_len(256)
            tr_collator.anchor_max_seq_len = 256
        else:
            tr_collator.set_max_seq_len(512)
            tr_collator.anchor_max_seq_len = 384
        chunk = next_chunk()
        batch = tr_collator(chunk)

        if (step - 1) % s0_accum == 0:
            optimizer.zero_grad(set_to_none=True)
        with torch.enable_grad():
            ep_s, ep_t, ep_ms_dec, ep_mp_dec = _encode_stage0_embeddings(
                model,
                batch["primary"],
                device,
                use_amp=use_amp,
                amp_dtype=amp_dtype,
                return_mem_roundtrip=True,
            )
            ea0_s, ea0_t = _encode_stage0_embeddings(
                model, batch["anchors"][0], device, use_amp=use_amp, amp_dtype=amp_dtype
            )
            ea1_s, ea1_t = _encode_stage0_embeddings(
                model, batch["anchors"][1], device, use_amp=use_amp, amp_dtype=amp_dtype
            )
            ea_s = F.normalize(0.5 * (ea0_s + ea1_s), p=2, dim=-1, eps=1e-6)
            ea_t = F.normalize(0.5 * (ea0_t + ea1_t), p=2, dim=-1, eps=1e-6)

            cl = batch["chapter_labels"].to(device=device, dtype=torch.long)
            bids = batch["book_ids"].to(device=device, dtype=torch.long)
            aids = batch["author_ids"].to(device=device, dtype=torch.long)
            sm_tgt = batch["style_match_targets"].to(device=device, dtype=torch.float32)
            sm_mask = batch["style_match_mask"].to(device=device, dtype=torch.float32)
            anc_val = (batch["has_anchors"][0] & batch["has_anchors"][1]).to(device=device, dtype=torch.float32)
            if float(anc_val.sum().item()) < 1.0:
                anc_val = batch["has_anchors"][0].to(device=device, dtype=torch.float32)

            loss_book_bce = F.binary_cross_entropy_with_logits(
                10.0 * ((ep_t * ea_t).sum(dim=-1) - 0.50), (cl == 0).float()
            )
            loss_book_nce = 0.5 * (
                _queued_infonce(ea0_t, ea1_t, bids, anc_val, queue=None, tau=0.10)
                + _queued_infonce(ea1_t, ea0_t, bids, anc_val, queue=None, tau=0.10)
            )

            loss_style_bce = _masked_mean(
                F.binary_cross_entropy_with_logits(
                    10.0 * ((ep_s * ea_s).sum(dim=-1) - 0.50), sm_tgt, reduction="none"
                ),
                sm_mask,
            )
            loss_style_nce = 0.5 * (
                _queued_infonce(ea0_s, ea1_s, aids, anc_val, queue=None, tau=0.10)
                + _queued_infonce(ea1_s, ea0_s, aids, anc_val, queue=None, tau=0.10)
            )

            c_idx = batch["desens_clean_indices"].to(device=device, dtype=torch.long)
            if batch["desens_clean"] is not None and c_idx.numel() > 0:
                des_s, _ = _encode_stage0_embeddings(
                    model, batch["desens_clean"], device, use_amp=use_amp, amp_dtype=amp_dtype
                )
                cos_des = (ep_s[c_idx] * des_s).sum(dim=-1)
                loss_des = ((ep_s[c_idx] - des_s).pow(2).mean(dim=-1) + torch.clamp(1.0 - cos_des, min=0.0)).mean()
            else:
                loss_des = ep_s.sum() * 0.0

            loss_orth = torch.clamp((ep_t * ep_s.detach()).sum(dim=-1) - 0.70, min=0.0).pow(2).mean()
            loss_mem_roundtrip = (
                (1.0 - (ep_ms_dec * ep_s.detach()).sum(dim=-1)).mean()
                + (1.0 - (ep_mp_dec * ep_t.detach()).sum(dim=-1)).mean()
            )
            loss = (
                loss_book_bce
                + 0.5 * loss_book_nce
                + 0.8 * loss_style_bce
                + 0.4 * loss_style_nce
                + 0.5 * loss_des
                + 0.10 * loss_orth
                + 0.5 * loss_mem_roundtrip
            )

        if not torch.isfinite(loss):
            raise FloatingPointError(f"Non-finite Stage-0 loss at step={step}")
        s0_scaler.scale(loss / s0_accum).backward()
        if step % s0_accum == 0 or step == max_steps:
            s0_scaler.unscale_(optimizer)
            gn = torch.nn.utils.clip_grad_norm_(stage0_clip_params, max_norm=max_gn)
            if not torch.isfinite(gn):
                raise FloatingPointError(f"Non-finite Stage-0 grad_norm={gn} at step={step}")
            s0_scaler.step(optimizer)
            s0_scaler.update()
            optimizer.zero_grad(set_to_none=True)
            scheduler.step()
        else:
            gn = torch.tensor(0.0)
        running_loss += float(loss.item())

        if step == 1 or step % args.log_every == 0 or step == max_steps:
            print(
                f"  [stage=0 step={step}/{max_steps}] ({time.perf_counter()-t0:.0f}s) "
                f"seq={tr_collator.current_max_seq_len} "
                f"lr_bb={scheduler.get_last_lr()[0]:.2e} lr_proj={scheduler.get_last_lr()[1]:.2e} "
                f"loss={float(loss.item()):.4f} (avg={running_loss/step:.4f}) "
                f"bk={loss_book_bce.item():.3f} bnce={loss_book_nce.item():.3f} "
                f"sb={loss_style_bce.item():.3f} snce={loss_style_nce.item():.3f} "
                f"des={loss_des.item():.3f} rt={loss_mem_roundtrip.item():.3f} gn={float(gn):.2f}",
                flush=True,
            )

        if step % 50 == 0 or step == max_steps:
            last_metrics = _evaluate_stage0_noctx(
                model, noctx_val, tokenizer, device, batch_size=16, seq_len=512, use_amp=use_amp, amp_dtype=amp_dtype
            )
            t_auc = last_metrics["wf_noctx_ttt_auc"]
            s_auc = last_metrics["wf_noctx_style_auc"]
            sel_score = (0.65 * t_auc if not math.isnan(t_auc) else 0.0) + (
                0.35 * s_auc if not math.isnan(s_auc) else 0.0
            )
            print(
                f"[VAL stage=0 step={step}] "
                + " | ".join(f"{k}={v:.4f}" for k, v in last_metrics.items())
                + f" | sel_score={sel_score:.4f}",
                flush=True,
            )
            if sel_score >= best_score:
                best_score = sel_score
                _save_stage0(best_path, step, best_score, last_metrics)
                print(f"[CKPT stage=0] Saved best bi-encoder to {best_path} (sel_score={best_score:.4f})", flush=True)

    _save_stage0(last_path, max_steps, best_score, last_metrics)
    for p in frozen_other:
        p.requires_grad = True
    print(f"[STAGE 0 DONE] best={best_path} last={last_path} best_score={best_score:.4f}", flush=True)


def main(argv: Optional[Sequence[str]] = None) -> None:
    args = parse_args(argv)
    if args.stage2c_mode:
        args.stage2b_mode = True
    if args.allow_missing_teacher and not args.dry_run:
        raise ValueError("--allow-missing-teacher is only allowed when --dry-run is explicitly passed.")
    if args.stage2b_mode and args.long_clean_oversample <= 1:
        args.long_clean_oversample = 2
    if args.stage2_seq_weights is not None:
        if len(args.stage2_seq_weights) != len(args.stage2_seq_lens):
            raise ValueError(
                f"--stage2-seq-weights length ({len(args.stage2_seq_weights)}) must match "
                f"--stage2-seq-lens length ({len(args.stage2_seq_lens)})"
            )
        if any(w < 0.0 for w in args.stage2_seq_weights) or sum(args.stage2_seq_weights) <= 0.0:
            raise ValueError("--stage2-seq-weights must be non-negative with positive sum")

    set_seed(args.seed)
    device = resolve_device(args.device)
    use_amp = bool(args.amp and device.type in ("cuda", "mps"))
    if args.amp and not use_amp:
        print(f"[INFO] Ignoring --amp on device={device.type}; running pure float32.", flush=True)
    amp_dtype = (
        (torch.bfloat16 if (device.type == "cuda" and torch.cuda.is_bf16_supported()) else torch.float16)
        if use_amp
        else torch.float32
    )

    # Auto-size `num_adv_books` if dataset contains higher `book_id` than default 400.
    eff_num_adv_books = args.num_adv_books
    if args.train_path.is_file():
        max_bid_seen = -1
        with open_zst_text(args.train_path) as _fh:
            for _i, _ln in enumerate(_fh):
                if not _ln.strip():
                    continue
                _rec = json.loads(_ln)
                if "book_id" in _rec:
                    max_bid_seen = max(max_bid_seen, int(_rec["book_id"]))
                if args.dry_run and _i >= 64:
                    break
        if max_bid_seen >= eff_num_adv_books:
            eff_num_adv_books = max_bid_seen + 1
            print(f"[AUTO-SIZE] Bumped num_adv_books: {args.num_adv_books} -> {eff_num_adv_books}", flush=True)

    config = build_student_config(num_adv_books=eff_num_adv_books, num_adv_genres=args.num_adv_genres, arch=args.arch)
    tokenizer = get_default_tokenizer()

    if args.pretrained_bin is not None:
        pretrained_bin = args.pretrained_bin
    else:
        from ml.model.novel_proofread_net import resolve_roformer_pretrained_bin
        pretrained_bin = resolve_roformer_pretrained_bin(
            arch="base" if args.arch == "base" else "small",
            ckpt_path=None,
        )
    max_train_load = 64 if (args.dry_run and args.max_steps > 0) else 0
    train_records = load_jsonl_records(args.train_path, config, max_samples=max_train_load, split_name="train")
    val_records = load_jsonl_records(args.val_path, config, max_samples=args.val_max_samples, split_name="val")

    # P1 Holdout Guard (checks primary + donor titles against `zero_edit_holdout`, plus train∩val!)
    if args.split_index is not None:
        if not args.split_index.is_file():
            raise FileNotFoundError(f"Missing --split-index: {args.split_index}")
        sp_meta = json.loads(args.split_index.read_text(encoding="utf-8"))
        hold_titles = {
            str(b["title"]).strip().lower()
            for b in sp_meta["books"]
            if b["split"] in ("zero_edit_holdout", "quarantined")
        }
        leaked_primary = 0
        leaked_donor = 0
        for _r in train_records:
            pt = str(_r.get("book_title") or _r.get("title") or "").strip().lower()
            if pt and pt in hold_titles:
                leaked_primary += 1
            for dt in (_r.get("donor_book_titles") or _r.get("donor_titles") or ()):
                if str(dt).strip().lower() in hold_titles:
                    leaked_donor += 1
        tr_titles = {str(_r.get("book_title") or _r.get("title") or "").strip().lower() for _r in train_records} - {""}
        va_titles = {str(_r.get("book_title") or _r.get("title") or "").strip().lower() for _r in val_records} - {""}
        tr_va_ov = len(tr_titles & va_titles)
        if leaked_primary or leaked_donor or tr_va_ov:
            raise AssertionError(
                f"P1 holdout/split leakage detected! primary_holdout={leaked_primary}, "
                f"donor_holdout={leaked_donor}, train∩val_titles={tr_va_ov}"
            )
        print("[SPLIT-GUARD] Verified 0 holdout (primary+donor) & 0 train∩val title overlap.", flush=True)
    if args.audit_manifest is not None:
        if args.dry_run:
            print(f"[DRY-RUN] Skipping --audit-manifest strict admission lock ({args.audit_manifest}).", flush=True)
        else:
            audited_books = verify_audit_manifest(args.audit_manifest, train_records, val_records)
            print(
                f"[AUDIT] Verified 100% PASS admission lock for {len(audited_books)} book_ids from {args.audit_manifest}",
                flush=True,
            )

    model = NovelGuardNet(
        config=config,
        pretrained_bin=pretrained_bin if (args.resume is None and args.init_checkpoint is None) else None,
    )
    if args.init_checkpoint is not None:
        ckpt = torch.load(str(args.init_checkpoint), map_location="cpu", weights_only=True)
        if isinstance(ckpt, dict) and ckpt.get("is_novel_base_cpt"):
            rep = model.load_pretrained_backbone(args.init_checkpoint)
            print(f"[INIT] Loaded NovelBase CPT (v9 verified) from {args.init_checkpoint}: {rep}", flush=True)
        else:
            sd = ckpt["model_state_dict"] if (isinstance(ckpt, dict) and "model_state_dict" in ckpt) else ckpt
            ckpt_stage = int(ckpt.get("stage", -1)) if isinstance(ckpt, dict) else -1
            if ckpt_stage == 0:
                missing, unexpected = model.load_state_dict(sd, strict=False)
                allowed_prefixes = ("mem_chapter_head.", "mem_para_head.")
                bad_missing = [k for k in missing if not k.startswith(allowed_prefixes)]
                if unexpected or bad_missing:
                    raise RuntimeError(
                        f"Stage-0 init checkpoint key mismatch: missing={bad_missing}, unexpected={unexpected}"
                    )
                with torch.no_grad():
                    if model.config.mem_dim == model.config.hidden_size:
                        model.style_mem_norm.load_state_dict(model.style_norm.state_dict())
                        model.style_mem_proj.load_state_dict(model.style_proj.state_dict())
                        model.slot_plot_norm.load_state_dict(model.ttt_norm.state_dict())
                        model.slot_plot_proj.load_state_dict(model.ttt_proj.state_dict())
                    model.para_plot_proj.load_state_dict(model.ttt_proj.state_dict())
                    model.para_style_proj.load_state_dict(model.style_proj.state_dict())
                    model.style_gru.cand_h.weight.mul_(0.05)
                    model.style_gru.cand_h.bias.zero_()
                    model.plot_gru.cand_h.weight.mul_(0.05)
                    model.plot_gru.cand_h.bias.zero_()
                print(
                    f"[INIT] Loaded Stage-0 bi-encoder checkpoint from {args.init_checkpoint} "
                    f"(mem_dim={model.config.mem_dim}) + warm-initialized memory readers & near-zero GRU residual (new heads: {missing})",
                    flush=True,
                )
            else:
                model.load_state_dict(sd, strict=True)
                print(f"[INIT] Loaded weights from {args.init_checkpoint} (stage={ckpt_stage})", flush=True)

    if args.grad_checkpointing:
        enable_layer_grad_checkpointing(model)
        print("[INFO] Gradient checkpointing enabled on RoFormerV2 layers.", flush=True)

    model.to(device)

    if args.stage == 0:
        run_stage0_biencoder(args, model, tokenizer, train_records, val_records, device, use_amp=use_amp, amp_dtype=amp_dtype)
        return

    book_clean_chapters: Dict[int, List[List[str]]] = {}
    book_to_genre: Dict[int, int] = {}
    if args.stage2b_mode:
        intrabook_soup_ids = detect_intrabook_soup_ids(train_records)
        before_n = len(train_records)
        if intrabook_soup_ids:
            train_records = [r for r in train_records if r["sample_id"] not in intrabook_soup_ids]
        print(
            f"[STAGE 2B FILTER] Excluded {before_n - len(train_records)} mode_c_intrabook "
            f"VIP_FRAGMENT_SOUP records (remaining={len(train_records)})",
            flush=True,
        )
        for rec in train_records:
            if int(rec["chapter_label"]) == 0:
                bid = int(rec["book_id"])
                book_clean_chapters.setdefault(bid, []).append(rec["paragraphs"])
                book_to_genre[bid] = int(rec["genre_id"])

    teacher_map = load_teacher_soft_labels(
        teacher_path=args.teacher_path,
        train_records=train_records,
        dry_run=args.dry_run,
        allow_missing_teacher=args.allow_missing_teacher,
        min_teacher_samples=1 if args.dry_run else args.min_teacher_samples,
    )

    dataset = OversampledNovelDataset(
        train_records,
        teacher_ids=set(teacher_map.keys()),
        teacher_oversample=args.teacher_oversample,
        long_clean_oversample=args.long_clean_oversample,
        seed=args.seed,
        batch_size=args.batch_size,
    )
    collator = BatchCollator(
        tokenizer=tokenizer,
        teacher_map=teacher_map,
        max_paras=config.num_plot_mem * 6,  # 96
        anchor_max_seq_len=args.anchor_max_seq_len,
        max_anchors_train=args.max_anchors_train,
        context_drop_prob=args.context_drop_prob,
        is_train=True,
        seed=args.seed,
        stage2b_mode=args.stage2b_mode,
        book_clean_chapters=book_clean_chapters,
        book_to_genre=book_to_genre,
        drop_next_head=args.drop_next_head,
        online_punct_jitter_prob=args.online_punct_jitter_prob,
    )

    stage2b_frozen_names: set[str] = set()
    if args.stage2c_mode:
        for name, param in model.named_parameters():
            if is_stage2c_frozen_param(name):
                param.requires_grad = False
                stage2b_frozen_names.add(name)
            else:
                param.requires_grad = True
        wrap_frozen_prefix_layers_no_grad(model, freeze_until_layer=6)
    elif args.stage2b_mode:
        for name, param in model.named_parameters():
            if is_stage2b_frozen_param(name):
                param.requires_grad = False
                stage2b_frozen_names.add(name)
            else:
                param.requires_grad = True
        wrap_frozen_prefix_layers_no_grad(model, freeze_until_layer=9)

    steps_per_epoch = max(1, math.ceil(len(dataset) / args.batch_size))
    opt_steps_per_epoch = max(1, math.ceil(steps_per_epoch / max(1, args.grad_accum_steps)))
    total_opt_steps = args.max_steps if args.max_steps > 0 else args.epochs * opt_steps_per_epoch
    warmup_steps = int(round(total_opt_steps * args.warmup_ratio))

    protected_prefixes = (
        "word_embeddings",
        "token_type_embeddings",
        "segment_embeddings",
        "sink_embed",
        "prefix_slot_embed",
        "layers",
        "style_norm",
        "style_proj",
        "ttt_norm",
        "ttt_proj",
        "plot_salience_scorer",
        "mem_style_down",
        "mem_plot_down",
        "style_mem_norm",
        "style_mem_proj",
        "slot_plot_norm",
        "slot_plot_proj",
    )
    protected_params: List[torch.nn.Parameter] = []
    head_params: List[torch.nn.Parameter] = []
    for name, param in model.named_parameters():
        if (not param.requires_grad) or (name in stage2b_frozen_names):
            continue
        if any(name == p or name.startswith(p + ".") for p in protected_prefixes):
            protected_params.append(param)
        else:
            head_params.append(param)

    if args.stage2b_mode:
        frozen_tensors = sum(1 for _, p in model.named_parameters() if not p.requires_grad)
        frozen_params_n = sum(p.numel() for _, p in model.named_parameters() if not p.requires_grad)
        train_tensors = sum(1 for _, p in model.named_parameters() if p.requires_grad)
        train_params_n = sum(p.numel() for _, p in model.named_parameters() if p.requires_grad)
        prot_params_n = sum(p.numel() for p in protected_params)
        head_params_n = sum(p.numel() for p in head_params)
        mode_tag = "STAGE 2C FREEZE" if args.stage2c_mode else "STAGE 2B FREEZE"
        print(
            f"[{mode_tag}] frozen={frozen_tensors} tensors ({frozen_params_n:,} params) | "
            f"trainable={train_tensors} tensors ({train_params_n:,} params) | "
            f"backbone_proj={len(protected_params)} ({prot_params_n:,}) | heads_gru={len(head_params)} ({head_params_n:,})",
            flush=True,
        )

    use_diff_lr = args.backbone_lr > 0.0
    bb_lr = args.backbone_lr if use_diff_lr else args.lr
    hd_lr = args.lr if use_diff_lr else args.lr * 2.0
    prot_d = [p for p in protected_params if p.ndim > 1]
    prot_nd = [p for p in protected_params if p.ndim <= 1]
    hd_d = [p for p in head_params if p.ndim > 1]
    hd_nd = [p for p in head_params if p.ndim <= 1]
    param_groups = []
    if prot_d:
        param_groups.append({"params": prot_d, "lr": bb_lr, "weight_decay": args.weight_decay})
    if prot_nd:
        param_groups.append({"params": prot_nd, "lr": bb_lr, "weight_decay": 0.0})
    if hd_d:
        param_groups.append({"params": hd_d, "lr": hd_lr, "weight_decay": args.weight_decay})
    if hd_nd:
        param_groups.append({"params": hd_nd, "lr": hd_lr, "weight_decay": 0.0})
    optimizer = torch.optim.AdamW(param_groups, lr=hd_lr)
    scaler = torch.amp.GradScaler("cuda", enabled=bool(use_amp and device.type == "cuda" and amp_dtype == torch.float16))
    scheduler = _build_lr_scheduler(
        optimizer,
        total_steps=total_opt_steps,
        warmup_steps=warmup_steps,
        freeze_backbone_steps=args.freeze_backbone_steps,
        backbone_ramp_steps=(1 if args.stage2b_mode else 100),
        has_protected_group=True,
    )

    start_epoch = 0
    global_step = 0
    best_score = float("-inf")
    best_stage2_compliant = False

    if args.resume is not None:
        ckpt = torch.load(str(args.resume), map_location="cpu", weights_only=True)
        model.load_state_dict(ckpt["model_state_dict"], strict=True)
        optimizer.load_state_dict(ckpt["optimizer_state_dict"])
        scheduler.load_state_dict(ckpt["scheduler_state_dict"])
        start_epoch = int(ckpt["epoch"]) + 1
        global_step = int(ckpt["global_step"])
        best_score = float(ckpt.get("best_score", float("-inf")))
        best_stage2_compliant = bool(ckpt.get("best_stage2_compliant", False))
        print(f"[RESUME] Resumed from {args.resume} at epoch={start_epoch} global_step={global_step}", flush=True)

    is_bb_frozen = bool(args.freeze_backbone_steps > 0 and global_step < args.freeze_backbone_steps)
    for p in protected_params:
        p.requires_grad = not is_bb_frozen
    if args.stage2b_mode:
        for name, param in model.named_parameters():
            if name in stage2b_frozen_names:
                param.requires_grad = False

    grl_start = args.grl_start if args.grl_start is not None else 0.0
    grl_end = args.grl_end if args.grl_end is not None else 0.0

    early_gate_val_records = _select_stratified_val_records(val_records, args.early_gate_samples)
    early_gate_done = False

    print(
        f"[TRAIN] stage={args.stage} device={device.type} train={len(train_records)} "
        f"teacher_matched={len(teacher_map)} oversampled_epoch_len={len(dataset)} val={len(val_records)} "
        f"grl=[{grl_start:.2f}->{grl_end:.2f}] ctx_drop={args.context_drop_prob:.2f} "
        f"bb_lr={bb_lr:.2e} hd_lr={hd_lr:.2e} freeze_bb={args.freeze_backbone_steps} cf_start={args.cf_start_step} "
        f"prot_params={len(protected_params)} head_params={len(head_params)} total_opt_steps={total_opt_steps}",
        flush=True,
    )

    rng = random.Random(args.seed + args.stage * 97)
    args.out_dir.mkdir(parents=True, exist_ok=True)
    last_ckpt_path = args.out_dir / f"stage{args.stage}_last.pt"
    best_ckpt_path = args.out_dir / f"stage{args.stage}_best.pt"

    stop_early = False
    for epoch in range(start_epoch, args.epochs):
        if stop_early:
            break
        dataset.set_epoch(epoch)
        model.train()
        optimizer.zero_grad(set_to_none=True)

        # Build explicit batch iterator per step so each batch picks its stage seq_len cleanly.
        epoch_indices = list(range(len(dataset)))
        num_batches = math.ceil(len(epoch_indices) / args.batch_size)
        running_stats: Dict[str, float] = {}
        t_ep0 = time.perf_counter()

        for b_idx in range(num_batches):
            seq_len_batch = _select_stage_seq_len(
                args.stage,
                global_step,
                args.stage2_seq_lens,
                rng,
                stage1_seq_len=args.stage1_seq_len,
                stage2_seq_weights=args.stage2_seq_weights,
            )
            collator.set_max_seq_len(seq_len_batch)

            lo = b_idx * args.batch_size
            hi = min(len(epoch_indices), lo + args.batch_size)
            batch = collator([dataset[k] for k in range(lo, hi)])

            progress = min(1.0, float(global_step) / float(max(1, total_opt_steps - 1)))
            grl_lambda = grl_start + (grl_end - grl_start) * progress

            if global_step < args.cf_start_step:
                cf_scale = 0.0
            elif args.cf_start_step <= 0:
                cf_scale = 1.0
            else:
                cf_scale = min(1.0, float(global_step - args.cf_start_step + 1) / 120.0)

            zero_mem_p = (
                (0.08 if batch.get("full_mem_batch", False) else 0.18)
                if args.stage2c_mode
                else ((0.0 if batch.get("full_mem_batch", False) else 0.06) if args.stage2b_mode else 0.08)
            )
            mem_s, mem_p, a0_style, a_last_style, a0_ttt, a_last_ttt, mem_act, anchor_valid = rollout_anchor_memory(
                model,
                batch,
                device=device,
                use_amp=use_amp,
                amp_dtype=amp_dtype,
                is_train=True,
                zero_mem_prob=zero_mem_p,
                slot_mode_prob=1.0,
                rng=rng,
                stage2b_mode=args.stage2b_mode,
                only_zero_if_has_prev=args.stage2c_mode,
            )

            mem_s_prim = mem_s
            mem_p_prim = mem_p
            if args.mem_noise_max > 0.0:
                sigmas = [
                    rng.uniform(0.0, args.mem_noise_max) if rng.random() < 0.70 else 0.0
                    for _ in range(mem_s.shape[0])
                ]
                sigma_t = torch.tensor(sigmas, dtype=mem_s.dtype, device=device).view(-1, 1, 1)
                s_act = (mem_s.abs().sum(dim=-1, keepdim=True) > 1e-6).to(mem_s.dtype)
                p_act = (mem_p.abs().sum(dim=-1, keepdim=True) > 1e-6).to(mem_p.dtype)
                if args.stage2b_mode:
                    rms_jit = torch.tensor(
                        [rng.uniform(1.015, 1.045) for _ in range(mem_s.shape[0])],
                        dtype=mem_s.dtype,
                        device=device,
                    ).view(-1, 1, 1)
                else:
                    rms_jit = 1.0
                mem_s_prim = torch.where(
                    s_act > 0.5,
                    rms_norm(mem_s + sigma_t * torch.randn_like(mem_s), model.eps) * rms_jit,
                    mem_s,
                )
                mem_p_prim = torch.where(
                    p_act > 0.5,
                    rms_norm(mem_p + sigma_t * torch.randn_like(mem_p), model.eps) * rms_jit,
                    mem_p,
                )

            prim = _move_tensor_dict(batch["primary"], device)
            with torch.amp.autocast(device_type=device.type, dtype=amp_dtype, enabled=use_amp):
                out = model.forward_train(
                    prim["input_ids"],
                    prim["attention_mask"],
                    prim["segment_ids"],
                    prim["para_positions"],
                    prim["para_mask"],
                    mem_s_prim,
                    mem_p_prim,
                    grl_lambda=grl_lambda,
                )

            desens_out: Optional[Dict[str, torch.Tensor]] = None
            run_desens_step = (args.grad_accum_steps <= 1) or (b_idx % 2 == 1) or (0 < args.max_steps <= 10)
            if run_desens_step and batch["desens_clean"] is not None and batch["desens_clean_indices"].numel() > 0:
                c_idx = batch["desens_clean_indices"].to(device=device, dtype=torch.long)
                des = _move_tensor_dict(batch["desens_clean"], device)
                with torch.amp.autocast(device_type=device.type, dtype=amp_dtype, enabled=use_amp):
                    desens_out = model.forward_train(
                        des["input_ids"],
                        des["attention_mask"],
                        des["segment_ids"],
                        des["para_positions"],
                        des["para_mask"],
                        mem_s_prim[c_idx].detach(),
                        mem_p_prim[c_idx].detach(),
                        grl_lambda=0.0,
                    )

            # Delayed counterfactual swapped-memory forward (only active once global_step >= cf_start_step)
            neg_out: Optional[Dict[str, torch.Tensor]] = None
            neg_para_mask: Optional[torch.Tensor] = None
            neg_diff_author_mask: Optional[torch.Tensor] = None
            neg_dst_indices: Optional[torch.Tensor] = None
            if (
                cf_scale > 0.0
                and (b_idx % 2 == 0)
                and batch["clean_noctx"] is not None
                and batch["desens_clean_indices"].numel() > 0
            ):
                ch_lbls = batch["chapter_labels"]
                b_ids = batch["book_ids"]
                a_ids = batch["author_ids"]
                mem_act_cpu = mem_act.detach().cpu()
                clean_pos_map = {int(bi): k for k, bi in enumerate(batch["desens_clean_indices"].tolist())}
                neg_src: List[int] = []
                neg_dst: List[int] = []
                neg_cn_idx: List[int] = []
                neg_da: List[float] = []
                for dst_i in range(len(ch_lbls)):
                    if int(ch_lbls[dst_i]) != 0 or float(mem_act_cpu[dst_i]) < 0.5 or dst_i not in clean_pos_map:
                        continue
                    diff_book_cands = [
                        j
                        for j in range(len(ch_lbls))
                        if float(mem_act_cpu[j]) > 0.5 and int(b_ids[j]) != int(b_ids[dst_i])
                    ]
                    if diff_book_cands:
                        j_pick = rng.choice(diff_book_cands)
                        neg_dst.append(dst_i)
                        neg_cn_idx.append(clean_pos_map[dst_i])
                        neg_src.append(j_pick)
                        neg_da.append(1.0 if int(a_ids[j_pick]) != int(a_ids[dst_i]) else 0.0)
                if neg_cn_idx:
                    cn = _move_tensor_dict(batch["clean_noctx"], device)
                    nc_t = torch.tensor(neg_cn_idx, dtype=torch.long, device=device)
                    src_t = torch.tensor(neg_src, dtype=torch.long, device=device)
                    with torch.amp.autocast(device_type=device.type, dtype=amp_dtype, enabled=use_amp):
                        neg_out = model.forward_train(
                            cn["input_ids"][nc_t],
                            cn["attention_mask"][nc_t],
                            cn["segment_ids"][nc_t],
                            cn["para_positions"][nc_t],
                            cn["para_mask"][nc_t],
                            mem_s[src_t].detach(),
                            mem_p[src_t].detach(),
                            grl_lambda=0.0,
                        )
                    neg_para_mask = cn["para_mask"][nc_t].to(device=device, dtype=torch.float32)
                    neg_diff_author_mask = torch.tensor(neg_da, dtype=torch.float32, device=device)
                    neg_dst_indices = torch.tensor(neg_dst, dtype=torch.long, device=device)

            loss, step_stats = compute_student_losses(
                model=model,
                out=out,
                batch=batch,
                device=device,
                mem_active=mem_act,
                anchor_valid=anchor_valid,
                a0_style_vec=a0_style,
                a_last_style_vec=a_last_style,
                a0_ttt_embed=a0_ttt,
                a_last_ttt_embed=a_last_ttt,
                desens_out=desens_out,
                neg_out=neg_out,
                neg_para_mask=neg_para_mask,
                neg_diff_author_mask=neg_diff_author_mask,
                neg_dst_indices=neg_dst_indices,
                cf_scale=cf_scale,
                backbone_frozen=is_bb_frozen,
                progress=progress,
                logit_l2_weight=args.logit_l2_weight,
                stage2b_mode=args.stage2b_mode,
                stage2c_mode=args.stage2c_mode,
            )

            if not torch.isfinite(loss):
                raise FloatingPointError(f"Non-finite loss at stage={args.stage} step={global_step}: {step_stats}")

            accum = max(1, args.grad_accum_steps)
            is_tail_window = (b_idx // accum) * accum + accum > num_batches
            actual_accum = (num_batches - (b_idx // accum) * accum) if is_tail_window else accum
            scaler.scale(loss / max(1, actual_accum)).backward()
            for k, v in step_stats.items():
                running_stats[k] = running_stats.get(k, 0.0) + v
            del out, desens_out, neg_out, loss, prim, mem_s, mem_p, mem_s_prim, mem_p_prim

            is_accum_boundary = ((b_idx + 1) % accum == 0) or ((b_idx + 1) == num_batches)
            if is_accum_boundary:
                scaler.unscale_(optimizer)
                active_clip_params = [p for p in model.parameters() if p.requires_grad and p.grad is not None]
                grad_norm = torch.nn.utils.clip_grad_norm_(active_clip_params, max_norm=args.max_grad_norm)
                if not torch.isfinite(grad_norm):
                    raise FloatingPointError(f"Non-finite grad_norm={grad_norm} at step={global_step}")
                scaler.step(optimizer)
                scaler.update()
                scheduler.step()
                optimizer.zero_grad(set_to_none=True)
                global_step += 1
                if device.type == "mps" and (global_step % 4 == 0 or seq_len_batch >= 2048):
                    torch.mps.empty_cache()

                if is_bb_frozen and global_step >= args.freeze_backbone_steps:
                    is_bb_frozen = False
                    for p in protected_params:
                        p.requires_grad = True
                    if args.stage2b_mode:
                        for name, param in model.named_parameters():
                            if name in stage2b_frozen_names:
                                param.requires_grad = False
                    print(
                        f"[UNFREEZE stage={args.stage} step={global_step}] "
                        f"Unfroze {len(protected_params)} protected backbone/Stage-0 params with 100-step LR ramp.",
                        flush=True,
                    )

                if global_step % args.log_every == 0 or global_step == 1 or (args.max_steps > 0 and global_step >= args.max_steps):
                    avg_loss = running_stats["loss"] / max(1, b_idx + 1)
                    cb_step = int(round(step_stats.get("cb_triggered", 0.0)))
                    cb_ep = int(round(running_stats.get("cb_triggered", 0.0)))
                    s2b_extra = (
                        f"hinge={step_stats['l_clean_hinge']:.3f} pair={step_stats['l_wf_pair']:.3f} ms={step_stats['l_ms_pair']:.3f} "
                        if args.stage2b_mode
                        else ""
                    )
                    print(
                        f"  [stage={args.stage} ep={epoch+1}/{args.epochs} step={global_step}] "
                        f"seq={seq_len_batch} lr_bb={scheduler.get_last_lr()[0]:.2e} lr_hd={scheduler.get_last_lr()[1]:.2e} "
                        f"loss={step_stats['loss']:.4f} (avg={avg_loss:.4f}) "
                        f"ch={step_stats['l_chapter']:.3f} para={step_stats['l_para_gt']:.3f} "
                        f"{s2b_extra}"
                        f"ma={step_stats['l_mem_align']:.3f} sm={step_stats['l_style_match']:.3f} "
                        f"pc={step_stats['l_plot_cos']:.3f} snce={step_stats['l_style_nce']:.3f} "
                        f"pnce={step_stats['l_plot_nce']:.3f} pmem={step_stats['l_para_mem']:.3f} "
                        f"cf={step_stats['l_neg_cf']:.3f} attn={step_stats['mem_attn_mass']:.4f} "
                        f"cb={cb_step}/{cb_ep} gnorm={float(grad_norm):.3f}",
                        flush=True,
                    )

                if (not early_gate_done) and args.early_gate_step > 0 and global_step >= args.early_gate_step:
                    early_gate_done = True
                    if device.type == "mps":
                        torch.mps.empty_cache()
                    gate_metrics = evaluate_validation(
                        model=model,
                        val_records=early_gate_val_records,
                        tokenizer=tokenizer,
                        teacher_map=teacher_map,
                        device=device,
                        batch_size=args.batch_size,
                        seq_len=1280,
                        max_noctx_per_class=160,
                        use_amp=use_amp,
                        amp_dtype=amp_dtype,
                        stage2b_mode=args.stage2b_mode,
                        stage2c_mode=args.stage2c_mode,
                        val_drop_next_head=(args.stage2b_mode or args.drop_next_head),
                    )
                    if device.type == "mps":
                        torch.mps.empty_cache()
                    print(
                        f"[EARLY_GATE stage={args.stage} step={global_step}] "
                        + " | ".join(f"{k}={v:.4f}" for k, v in gate_metrics.items()),
                        flush=True,
                    )
                    if args.stage == 2:
                        early_score = (
                            gate_metrics["binary_f1_at_2pct_fpr"]
                            + 0.25 * (gate_metrics["wf_noctx_auc"] if not math.isnan(gate_metrics["wf_noctx_auc"]) else 0.0)
                            + 0.15 * (gate_metrics["cut_acc_tol1"] if not math.isnan(gate_metrics["cut_acc_tol1"]) else 0.0)
                        )
                        early_ckpt_path = args.out_dir / "stage2_early.pt"
                        _save_checkpoint(
                            early_ckpt_path,
                            model,
                            optimizer,
                            scheduler,
                            epoch,
                            args.stage,
                            global_step,
                            early_score,
                            gate_metrics,
                            best_stage2_compliant=(gate_metrics["binary_f1_at_2pct_fpr"] >= 0.80),
                        )
                        print(
                            f"[CKPT] Saved stage2_early checkpoint to {early_ckpt_path} "
                            f"(score={early_score:.4f})",
                            flush=True,
                        )
                    model.train()

                if args.max_steps > 0 and global_step >= args.max_steps:
                    stop_early = True
                    break

        ep_cb_triggered = int(round(running_stats.get("cb_triggered", 0.0)))
        ep_clean_teacher_seen = int(round(running_stats.get("clean_teacher_seen", 0.0)))
        ep_cb_rate = (ep_cb_triggered / ep_clean_teacher_seen) if ep_clean_teacher_seen > 0 else 0.0
        print(
            f"[CB stage={args.stage} ep={epoch+1}] cb_triggered={ep_cb_triggered} "
            f"clean_teacher_seen={ep_clean_teacher_seen} rate={ep_cb_rate:.2%}",
            flush=True,
        )
        tiny_dry_run_exempt = bool(args.dry_run and (len(teacher_map) < 10 or ep_clean_teacher_seen < 10))
        if ep_clean_teacher_seen > 0 and ep_cb_rate > 0.05:
            if ep_clean_teacher_seen < 80 or tiny_dry_run_exempt:
                print(
                    f"[CB WARNING] cb_rate={ep_cb_rate:.2%} > 5.00% "
                    f"(exempt on small-step/dry-run subset: teacher_map={len(teacher_map)}, "
                    f"clean_teacher_seen={ep_clean_teacher_seen})",
                    flush=True,
                )
            else:
                raise RuntimeError(
                    f"Gate 4 circuit-breaker rate {ep_cb_rate:.2%} exceeded 5.00% at "
                    f"stage={args.stage} epoch={epoch+1} ({ep_cb_triggered}/{ep_clean_teacher_seen})"
                )

        val_seq_len = 1280
        if device.type == "mps":
            torch.mps.empty_cache()
        val_metrics = evaluate_validation(
            model=model,
            val_records=val_records,
            tokenizer=tokenizer,
            teacher_map=teacher_map,
            device=device,
            batch_size=args.batch_size,
            seq_len=val_seq_len,
            use_amp=use_amp,
            amp_dtype=amp_dtype,
            stage2b_mode=args.stage2b_mode,
            stage2c_mode=args.stage2c_mode,
            val_drop_next_head=(args.stage2b_mode or args.drop_next_head),
        )
        if device.type == "mps":
            torch.mps.empty_cache()
        contig_fpr = val_metrics["clean_contiguous_fpr"]
        pov_fpr = val_metrics["clean_pov_cutaway_fpr"]
        target_fpr_ok = val_metrics["binary_f1_at_2pct_fpr"] >= 0.85
        stage2_gate_ok = val_metrics["binary_f1_at_2pct_fpr"] >= 0.80
        score = (
            val_metrics["binary_f1_at_2pct_fpr"]
            + 0.25 * (val_metrics["wf_noctx_auc"] if not math.isnan(val_metrics["wf_noctx_auc"]) else 0.0)
            + 0.15 * (val_metrics["cut_acc_tol1"] if not math.isnan(val_metrics["cut_acc_tol1"]) else 0.0)
        )
        elapsed_ep = time.perf_counter() - t_ep0
        print(
            f"[VAL stage={args.stage} ep={epoch+1}] ({elapsed_ep:.1f}s) "
            + " | ".join(f"{k}={v:.4f}" for k, v in val_metrics.items())
            + f" | selection_score={score:.4f} | stage2_gate_ok={stage2_gate_ok}",
            flush=True,
        )

        if args.stage == 2:
            if stage2_gate_ok:
                promote_best = (not best_stage2_compliant) or (score >= best_score)
            else:
                promote_best = (not best_stage2_compliant) and (score >= best_score)
        else:
            promote_best = score >= best_score
        if promote_best:
            best_score = score
            if args.stage == 2 and stage2_gate_ok:
                best_stage2_compliant = True

        _save_checkpoint(
            last_ckpt_path,
            model,
            optimizer,
            scheduler,
            epoch,
            args.stage,
            global_step,
            best_score,
            val_metrics,
            best_stage2_compliant=best_stage2_compliant,
        )
        if promote_best:
            _save_checkpoint(
                best_ckpt_path,
                model,
                optimizer,
                scheduler,
                epoch,
                args.stage,
                global_step,
                best_score,
                val_metrics,
                best_stage2_compliant=best_stage2_compliant,
            )
            tag = "COMPLIANT" if (args.stage == 2 and stage2_gate_ok) else ("FALLBACK" if args.stage == 2 else "STAGE1")
            print(
                f"[CKPT] Saved new best checkpoint ({tag}) to {best_ckpt_path} "
                f"(score={best_score:.4f}, target_fpr_ok={target_fpr_ok}, "
                f"clean_contig_fpr={contig_fpr:.4f}, clean_pov_fpr={pov_fpr:.4f})",
                flush=True,
            )
        elif args.stage == 2 and (not stage2_gate_ok) and best_stage2_compliant:
            print(
                f"[WATCHDOG] Skipped best promotion at stage=2 ep={epoch+1}: "
                f"binary_f1_at_2pct_fpr={val_metrics['binary_f1_at_2pct_fpr']:.4f} (< 0.80) "
                "while compliant best exists.",
                flush=True,
            )


if __name__ == "__main__":
    main()
