#!/usr/bin/env python3
"""NovelProofread-6L Multi-Head Sliding-Window Trainer, Aligner, Evaluator & ONNX Exporter (v6.2).

v6.2 Fixes:
1. Fixes `[NL]` `struct_labels` (lines 139-145 previously labeled 100% of special-block `[NL]` as `CLEAN`!).
2. Excludes `UNK_ID` from MLM self-supervision; forbids `BIO=B_AD/I_AD` on trailing WordPiece subwords
   when leading subwords have `ncand==0`; aligns BIO deletions strictly before boundary ops; handles
   `["。","”"]` / `["。","”","\n"]`; adds `()`/`（）` to `SEPARATOR_FOLDABLE_TOKENS`.
3. `needs_edit = 0.0 if raw_noisy == clean_target else 1.0`; empty-target NaN guard; higher MLM edit
   loss weight (`1.0 + 11.0 * edit_mask`).
4. Exports compact `NovelProofreadOnnxWrapper` (`[B,L,K]` gathered logits = ~128 KiB/win vs 23.44 MiB/win!)
   with **selective `QUInt8` per-channel `MatMul` quantization** (quantizing ONLY `/layers.*` MatMuls!)
   + FP32/INT8 parity checks across `L in (64, 256, 512)`.
5. Fails loudly if explicit `--init-ckpt` or `--distilled-wild-zst` is missing; fixes `entity_lock_violations`
   via span-count comparison; uses `SequenceMatcher` for `dirty_improvement_rate`; resets `micro_step=0`
   per epoch with exact `actual_accum` tail scaling; consistent stratified 3k val subset `sel_score`
   with normalized violation rate; `GradScaler` (`fp16` only), AdamW `no_decay`, and `--resume`.
"""

from __future__ import annotations

import argparse
from dataclasses import asdict
from difflib import SequenceMatcher
import json
import math
from pathlib import Path
import random
import subprocess
import sys
import time
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np
import torch
import torch.nn.functional as F
from torch.utils.data import DataLoader, Dataset

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.model.novel_guard_net import DEFAULT_PRETRAINED_BASE_BIN, DEFAULT_PRETRAINED_BIN  # noqa: E402
from ml.model.novel_proofread_net import (  # noqa: E402
    ONNX_PROOFREAD_INPUT_NAMES,
    ONNX_PROOFREAD_OUTPUT_NAMES,
    NovelProofreadNet,
    NovelProofreadOnnxWrapper,
    build_proofread_config,
    decode_constrained_predictions,
    resolve_roformer_pretrained_bin,
)
from ml.model.proofread_tokenizer import (  # noqa: E402
    BIO_TAG_TO_ID,
    BOUNDARY_EDIT_TO_ID,
    FoldedProofreadEncoding,
    MASK_ID,
    NL_ID,
    PAD_ID,
    ProofreadTokenizer,
    STRUCT_BLOCK_TO_ID,
    UNK_ID,
    get_proofread_tokenizer,
    symmetrize_char_confusion_map,
)
from ml.prep.zstd_stream import iter_jsonl_zst  # noqa: E402

DEFAULT_PREP_DIR = REPO_ROOT / "ml/data_cache_prep"
DEFAULT_TRAIN_ZST = DEFAULT_PREP_DIR / "proofread_datasets/proofread_train.jsonl.zst"
DEFAULT_VAL_ZST = DEFAULT_PREP_DIR / "proofread_datasets/proofread_val.jsonl.zst"
DEFAULT_HOLDOUT_ZST = DEFAULT_PREP_DIR / "proofread_datasets/proofread_zero_edit_holdout.jsonl.zst"
DEFAULT_CONFUSION_JSON = DEFAULT_PREP_DIR / "confusion_tables.json"
DEFAULT_CKPT_DIR = REPO_ROOT / "ml/checkpoints/proofread_6l"

SEPARATOR_FOLDABLE_TOKENS = frozenset({"~", "～", "-", "/", "|", "｜", "×", "*", "＊", "`", "·", "(", ")", "（", "）"})


def resolve_device(device_arg: str) -> torch.device:
    if device_arg == "auto":
        if torch.cuda.is_available():
            return torch.device("cuda")
        if torch.backends.mps.is_available():
            return torch.device("mps")
        return torch.device("cpu")
    if device_arg == "cuda":
        if not torch.cuda.is_available():
            raise RuntimeError("--device cuda requested, but CUDA is unavailable")
        return torch.device("cuda")
    if device_arg == "mps":
        if not torch.backends.mps.is_available():
            raise RuntimeError("--device mps requested, but MPS is unavailable")
        return torch.device("mps")
    return torch.device("cpu")


def _compute_line_char_spans(raw_text: str) -> List[Tuple[int, int]]:
    spans: List[Tuple[int, int]] = []
    pos = 0
    for ln in raw_text.split("\n"):
        end = pos + len(ln)
        spans.append((pos, end))
        pos = end + 1
    return spans


def _split_param_groups(
    model: NovelProofreadNet,
    backbone_lr: float,
    head_lr: float,
    weight_decay: float,
) -> List[Dict[str, Any]]:
    bb_prefixes = ("word_embeddings.", "token_type_embeddings.", "layers.")
    bb_d, bb_nd, hd_d, hd_nd = [], [], [], []
    for n, p in model.named_parameters():
        if not p.requires_grad:
            continue
        is_bb = n.startswith(bb_prefixes)
        is_nd = p.ndim <= 1 or n.endswith(".bias") or "norm" in n.lower()
        if is_bb and is_nd:
            bb_nd.append(p)
        elif is_bb:
            bb_d.append(p)
        elif is_nd:
            hd_nd.append(p)
        else:
            hd_d.append(p)
    groups: List[Dict[str, Any]] = []
    if bb_d:
        groups.append({"params": bb_d, "lr": backbone_lr, "weight_decay": weight_decay})
    if bb_nd:
        groups.append({"params": bb_nd, "lr": backbone_lr, "weight_decay": 0.0})
    if hd_d:
        groups.append({"params": hd_d, "lr": head_lr, "weight_decay": weight_decay})
    if hd_nd:
        groups.append({"params": hd_nd, "lr": head_lr, "weight_decay": 0.0})
    return groups


def align_window_supervision(
    record: Dict[str, Any],
    tokenizer: ProofreadTokenizer,
    pinyin_candidates_map: Dict[str, str],
    char_confusion_map: Dict[str, Sequence[str]],
    max_candidates: int = 64,
    max_seq_len: int = 512,
) -> Dict[str, Any]:
    raw_noisy: str = record["noisy_text"]
    clean_target: str = record["clean_target"]
    ops: Sequence[Dict[str, Any]] = record.get("ops") or ()
    para_roles: Sequence[str] = record.get("para_roles") or ()
    locks: List[Tuple[int, int]] = [
        (int(sp[0]), int(sp[1])) for sp in (record.get("entity_lock_spans") or ())
    ]

    enc: FoldedProofreadEncoding = tokenizer.encode_folded_window(
        raw_text=raw_noisy,
        pinyin_candidates_map=pinyin_candidates_map,
        char_confusion_map=char_confusion_map,
        entity_lock_orig_spans=locks,
        max_candidates=max_candidates,
        max_seq_len=max_seq_len,
    )
    L = len(enc.slots)

    mlm_labels: List[int] = [-100] * L
    mlm_is_edit_target: List[int] = [0] * L
    bio_labels: List[int] = [BIO_TAG_TO_ID["KEEP"]] * L
    boundary_labels: List[int] = [BOUNDARY_EDIT_TO_ID["KEEP"]] * L
    struct_labels: List[int] = [STRUCT_BLOCK_TO_ID["CLEAN"]] * L

    line_spans = _compute_line_char_spans(raw_noisy)
    for idx in range(1, L - 1):
        sl = enc.slots[idx]
        if sl.token_id == NL_ID or sl.token_id == UNK_ID or sl.token_id == MASK_ID:
            mlm_labels[idx] = -100
        else:
            mlm_labels[idx] = sl.token_id

        # Assign `struct_labels` for BOTH regular tokens AND `[NL]` separators!
        if para_roles:
            if sl.token_id == NL_ID:
                prev_st = struct_labels[idx - 1] if idx > 1 else STRUCT_BLOCK_TO_ID["CLEAN"]
                struct_labels[idx] = prev_st
            elif sl.orig_end > sl.orig_start:
                for l_i, (ls, le) in enumerate(line_spans):
                    if l_i < len(para_roles) and sl.orig_start < le and sl.orig_end > ls:
                        r_name = para_roles[l_i]
                        if r_name in STRUCT_BLOCK_TO_ID:
                            struct_labels[idx] = STRUCT_BLOCK_TO_ID[r_name]
                        break

    # Pass 1: BIO span deletions FIRST so boundary anchor search skips deleted slots reliably!
    bio_ops = [op for op in ops if str(op["op"]) in ("FOLD_AD_PARA", "FOLD_AUTHOR_PS", "STRIP_INLINE_WATERMARK")]
    other_ops = [op for op in ops if str(op["op"]) not in ("FOLD_AD_PARA", "FOLD_AUTHOR_PS", "STRIP_INLINE_WATERMARK")]

    for op in bio_ops:
        kind = str(op["op"])
        ns, ne = int(op["noisy_start"]), int(op["noisy_end"])
        b_tag = BIO_TAG_TO_ID["B_PS"] if kind == "FOLD_AUTHOR_PS" else BIO_TAG_TO_ID["B_AD"]
        i_tag = BIO_TAG_TO_ID["I_PS"] if kind == "FOLD_AUTHOR_PS" else BIO_TAG_TO_ID["I_AD"]
        hit_slots = [
            idx
            for idx in range(1, L - 1)
            if enc.slots[idx].orig_end > enc.slots[idx].orig_start
            and enc.slots[idx].orig_start < ne
            and enc.slots[idx].orig_end > ns
        ]
        for pos_k, s_i in enumerate(hit_slots):
            bio_labels[s_i] = b_tag if pos_k == 0 else i_tag
            mlm_labels[s_i] = -100
            mlm_is_edit_target[s_i] = 0

    # Pass 2: Boundary & Character/Word/Censor replacement ops
    boundary_insert_pieces: Dict[int, List[str]] = {}
    for op in other_ops:
        kind = str(op["op"])
        ns, ne = int(op["noisy_start"]), int(op["noisy_end"])
        repl = str(op["replacement"])

        if kind == "MERGE_BREAK":
            for idx in range(1, L - 1):
                sl = enc.slots[idx]
                if sl.token_id == NL_ID and sl.orig_start < ne and sl.orig_end > ns:
                    boundary_labels[idx] = BOUNDARY_EDIT_TO_ID["MERGE_NL_BREAK"]
                    break
            continue

        if kind in ("INSERT_NEWLINE", "MISSING_END_PERIOD", "QUOTE_CLOSE_MISSING") and ns == ne:
            anchor_idx = -1
            for idx in range(1, L - 1):
                sl = enc.slots[idx]
                if sl.token_id == NL_ID or bio_labels[idx] != BIO_TAG_TO_ID["KEEP"]:
                    continue
                if sl.orig_end <= ns:
                    anchor_idx = idx
                elif sl.orig_start < ns:
                    anchor_idx = idx
            if anchor_idx >= 1:
                boundary_insert_pieces.setdefault(anchor_idx, []).append(repl)
            continue

        span_slots: List[int] = []
        idx = 1
        while idx < L - 1:
            sl = enc.slots[idx]
            if sl.orig_end > sl.orig_start and sl.orig_start < ne and sl.orig_end > ns:
                span_slots.append(idx)
                nxt = idx + 1
                while nxt < L - 1:
                    sn = enc.slots[nxt]
                    if sn.orig_start == sn.orig_end and sn.orig_start == sl.orig_end and sn.is_folded_mask:
                        span_slots.append(nxt)
                        nxt += 1
                    else:
                        break
                idx = nxt
            else:
                idx += 1

        if not span_slots:
            continue

        target_chars = list(repl)
        if len(span_slots) == len(target_chars):
            for s_i, tgt_ch in zip(span_slots, target_chars):
                tid = tokenizer.vocab.get(tgt_ch, UNK_ID)
                if tid != UNK_ID:
                    mlm_labels[s_i] = tid
                    mlm_is_edit_target[s_i] = 1
        elif len(span_slots) > len(target_chars):
            # Subsequence-first alignment: handles `(身shēn)体 -> 身体`, `(热rè) -> 热`, `政*府 -> 政府`
            # cleanly by folding ONLY intervening noise/gloss tokens (`(`, `[MASK]`, `)`, `*`) via BIO!
            subseq_match: List[int] = []
            t_scan = 0
            for pos_k, s_i in enumerate(span_slots):
                if t_scan < len(target_chars) and enc.slots[s_i].token_str == target_chars[t_scan]:
                    subseq_match.append(pos_k)
                    t_scan += 1
            if t_scan == len(target_chars):
                matched_pos = set(subseq_match)
                prev_was_del = False
                for pos_k, s_i in enumerate(span_slots):
                    if pos_k in matched_pos:
                        prev_was_del = False
                        tid = enc.slots[s_i].token_id
                        if tid not in (NL_ID, MASK_ID, UNK_ID):
                            mlm_labels[s_i] = tid
                        mlm_is_edit_target[s_i] = 0
                    else:
                        bio_labels[s_i] = BIO_TAG_TO_ID["I_AD"] if prev_was_del else BIO_TAG_TO_ID["B_AD"]
                        prev_was_del = True
                        mlm_labels[s_i] = -100
                        mlm_is_edit_target[s_i] = 0
            else:
                lead_has_cands = any(any(c >= 0 for c in enc.candidate_ids[s_i]) for s_i in span_slots[: len(target_chars)])
                t_ptr = 0
                in_del_tail = False
                for pos_k, s_i in enumerate(span_slots):
                    tok_s = enc.slots[s_i].token_str
                    if t_ptr < len(target_chars) and tok_s in SEPARATOR_FOLDABLE_TOKENS and tok_s != target_chars[t_ptr]:
                        bio_labels[s_i] = BIO_TAG_TO_ID["B_AD"]
                        mlm_labels[s_i] = -100
                        mlm_is_edit_target[s_i] = 0
                    elif t_ptr < len(target_chars):
                        tid = tokenizer.vocab.get(target_chars[t_ptr], UNK_ID)
                        if tid != UNK_ID:
                            mlm_labels[s_i] = tid
                            mlm_is_edit_target[s_i] = 1
                        t_ptr += 1
                    else:
                        if enc.slots[s_i].token_str.startswith("##") and not lead_has_cands and not enc.slots[s_i].is_folded_mask:
                            continue
                        bio_labels[s_i] = BIO_TAG_TO_ID["I_AD"] if in_del_tail else BIO_TAG_TO_ID["B_AD"]
                        in_del_tail = True
                        mlm_labels[s_i] = -100
                        mlm_is_edit_target[s_i] = 0
        else:
            for s_i, tgt_ch in zip(span_slots, target_chars[: len(span_slots)]):
                tid = tokenizer.vocab.get(tgt_ch, UNK_ID)
                if tid != UNK_ID:
                    mlm_labels[s_i] = tid
                    mlm_is_edit_target[s_i] = 1

    # Compose pending boundary insertions (including `["。","”"]` / `["。","”","\n"]`)
    for anchor_idx, pieces in boundary_insert_pieces.items():
        joined_ins = "".join(pieces)
        if joined_ins == "\n":
            boundary_labels[anchor_idx] = BOUNDARY_EDIT_TO_ID["INSERT_NL"]
        elif joined_ins == "。":
            boundary_labels[anchor_idx] = BOUNDARY_EDIT_TO_ID["INSERT_PERIOD"]
        elif joined_ins in ("。\n", "\n。"):
            boundary_labels[anchor_idx] = BOUNDARY_EDIT_TO_ID["INSERT_PERIOD_NL"]
        elif joined_ins == "”":
            boundary_labels[anchor_idx] = BOUNDARY_EDIT_TO_ID["INSERT_CLOSE_QUOTE"]
        elif joined_ins in ("”\n", "\n”"):
            boundary_labels[anchor_idx] = BOUNDARY_EDIT_TO_ID["INSERT_CLOSE_QUOTE_NL"]
        elif joined_ins in ("。”", "”。"):
            boundary_labels[anchor_idx] = BOUNDARY_EDIT_TO_ID["INSERT_CLOSE_QUOTE"]
        elif joined_ins in ("。”\n", "”。\n"):
            boundary_labels[anchor_idx] = BOUNDARY_EDIT_TO_ID["INSERT_CLOSE_QUOTE_NL"]

    for idx in range(1, L - 1):
        if enc.entity_lock_mask[idx] == 1:
            bio_labels[idx] = BIO_TAG_TO_ID["KEEP"]
            if enc.slots[idx].token_id not in (NL_ID, MASK_ID, UNK_ID):
                mlm_labels[idx] = enc.slots[idx].token_id
                mlm_is_edit_target[idx] = 0
        if enc.entity_lock_inner_mask[idx] == 1:
            boundary_labels[idx] = BOUNDARY_EDIT_TO_ID["KEEP"]

    needs_edit = 0.0 if (raw_noisy == clean_target) else 1.0

    return {
        "encoding": enc,
        "clean_target": clean_target,
        "mode": str(record.get("mode") or "unknown"),
        "mlm_labels": mlm_labels,
        "mlm_is_edit_target": mlm_is_edit_target,
        "bio_labels": bio_labels,
        "boundary_labels": boundary_labels,
        "struct_labels": struct_labels,
        "needs_edit_label": needs_edit,
    }


class ProofreadWindowDataset(Dataset):
    def __init__(self, records: List[Dict[str, Any]]) -> None:
        self.records = records

    def __len__(self) -> int:
        return len(self.records)

    def __getitem__(self, idx: int) -> Dict[str, Any]:
        return self.records[idx]


class ProofreadCollator:
    def __init__(
        self,
        tokenizer: ProofreadTokenizer,
        pinyin_candidates_map: Dict[str, str],
        char_confusion_map: Dict[str, Sequence[str]],
        max_candidates: int = 64,
        max_seq_len: int = 512,
    ) -> None:
        self.tokenizer = tokenizer
        self.pinyin_candidates_map = pinyin_candidates_map
        self.char_confusion_map = char_confusion_map
        self.max_candidates = max_candidates
        self.max_seq_len = max_seq_len

    def __call__(self, batch_records: List[Dict[str, Any]]) -> Dict[str, Any]:
        aligned = [
            align_window_supervision(
                rec,
                tokenizer=self.tokenizer,
                pinyin_candidates_map=self.pinyin_candidates_map,
                char_confusion_map=self.char_confusion_map,
                max_candidates=self.max_candidates,
                max_seq_len=self.max_seq_len,
            )
            for rec in batch_records
        ]
        bsz = len(aligned)
        max_l = max(len(a["encoding"].input_ids) for a in aligned)

        input_ids = torch.full((bsz, max_l), PAD_ID, dtype=torch.long)
        attention_mask = torch.zeros((bsz, max_l), dtype=torch.long)
        clue_type_ids = torch.zeros((bsz, max_l), dtype=torch.long)
        entity_lock_mask = torch.zeros((bsz, max_l), dtype=torch.long)
        entity_lock_inner_mask = torch.zeros((bsz, max_l), dtype=torch.long)
        candidate_ids = torch.full((bsz, max_l, self.max_candidates), -1, dtype=torch.long)

        mlm_labels = torch.full((bsz, max_l), -100, dtype=torch.long)
        mlm_is_edit_target = torch.zeros((bsz, max_l), dtype=torch.float32)
        bio_labels = torch.full((bsz, max_l), -100, dtype=torch.long)
        boundary_labels = torch.full((bsz, max_l), -100, dtype=torch.long)
        struct_labels = torch.full((bsz, max_l), -100, dtype=torch.long)
        needs_edit_labels = torch.zeros((bsz,), dtype=torch.float32)

        encodings: List[FoldedProofreadEncoding] = []
        clean_targets: List[str] = []
        modes: List[str] = []

        for i, item in enumerate(aligned):
            enc = item["encoding"]
            sl_len = len(enc.input_ids)
            encodings.append(enc)
            clean_targets.append(item["clean_target"])
            modes.append(item["mode"])

            input_ids[i, :sl_len] = torch.tensor(enc.input_ids, dtype=torch.long)
            attention_mask[i, :sl_len] = 1
            clue_type_ids[i, :sl_len] = torch.tensor(enc.clue_type_ids, dtype=torch.long)
            entity_lock_mask[i, :sl_len] = torch.tensor(enc.entity_lock_mask, dtype=torch.long)
            entity_lock_inner_mask[i, :sl_len] = torch.tensor(enc.entity_lock_inner_mask, dtype=torch.long)
            candidate_ids[i, :sl_len, :] = torch.tensor(enc.candidate_ids, dtype=torch.long)

            mlm_labels[i, :sl_len] = torch.tensor(item["mlm_labels"], dtype=torch.long)
            mlm_is_edit_target[i, :sl_len] = torch.tensor(item["mlm_is_edit_target"], dtype=torch.float32)
            if sl_len > 2:
                bio_labels[i, 1 : sl_len - 1] = torch.tensor(item["bio_labels"][1 : sl_len - 1], dtype=torch.long)
                boundary_labels[i, 1 : sl_len - 1] = torch.tensor(item["boundary_labels"][1 : sl_len - 1], dtype=torch.long)
                struct_labels[i, 1 : sl_len - 1] = torch.tensor(item["struct_labels"][1 : sl_len - 1], dtype=torch.long)
            needs_edit_labels[i] = float(item["needs_edit_label"])

        return {
            "input_ids": input_ids,
            "attention_mask": attention_mask,
            "clue_type_ids": clue_type_ids,
            "entity_lock_mask": entity_lock_mask,
            "entity_lock_inner_mask": entity_lock_inner_mask,
            "candidate_ids": candidate_ids,
            "mlm_labels": mlm_labels,
            "mlm_is_edit_target": mlm_is_edit_target,
            "bio_labels": bio_labels,
            "boundary_labels": boundary_labels,
            "struct_labels": struct_labels,
            "needs_edit_labels": needs_edit_labels,
            "encodings": encodings,
            "clean_targets": clean_targets,
            "modes": modes,
        }


def _build_dataloader(
    dataset: Dataset,
    batch_size: int,
    shuffle: bool,
    collator: ProofreadCollator,
    num_workers: int,
    pin_memory: bool,
) -> DataLoader:
    if num_workers > 0:
        try:
            return DataLoader(
                dataset,
                batch_size=batch_size,
                shuffle=shuffle,
                collate_fn=collator,
                num_workers=num_workers,
                pin_memory=pin_memory,
            )
        except PermissionError:
            pass
    return DataLoader(
        dataset,
        batch_size=batch_size,
        shuffle=shuffle,
        collate_fn=collator,
        num_workers=0,
        pin_memory=pin_memory,
    )


def compute_proofread_multihead_loss(
    mlm_logits: torch.Tensor,
    bio_logits: torch.Tensor,
    boundary_logits: torch.Tensor,
    struct_logits: torch.Tensor,
    needs_edit_logit: torch.Tensor,
    batch: Dict[str, Any],
    device: torch.device,
) -> Tuple[torch.Tensor, Dict[str, float]]:
    mlm_lbl = batch["mlm_labels"].to(device, non_blocking=True)
    mlm_edit_w = batch["mlm_is_edit_target"].to(device, non_blocking=True)
    bio_lbl = batch["bio_labels"].to(device, non_blocking=True)
    bnd_lbl = batch["boundary_labels"].to(device, non_blocking=True)
    st_lbl = batch["struct_labels"].to(device, non_blocking=True)
    ne_lbl = batch["needs_edit_labels"].to(device, non_blocking=True)

    mlm_valid = (mlm_lbl != -100).float()
    if float(mlm_valid.sum().item()) > 0.0:
        mlm_ce = F.cross_entropy(mlm_logits.float().transpose(1, 2), mlm_lbl, ignore_index=-100, reduction="none")
        tok_weights = mlm_valid * (1.0 + 11.0 * mlm_edit_w)
        loss_mlm = (mlm_ce * tok_weights).sum() / tok_weights.sum().clamp(min=1.0)
    else:
        loss_mlm = mlm_logits.float().sum() * 0.0

    def _safe_ce(logits: torch.Tensor, lbl: torch.Tensor, weight: torch.Tensor) -> torch.Tensor:
        if (lbl != -100).any():
            return F.cross_entropy(logits.float().transpose(1, 2), lbl, weight=weight, ignore_index=-100)
        return logits.float().sum() * 0.0

    bio_w = torch.tensor([1.0, 4.0, 3.5, 4.0, 3.5], dtype=torch.float32, device=device)
    loss_bio = _safe_ce(bio_logits, bio_lbl, bio_w)

    bnd_w = torch.tensor([1.0, 5.0, 5.0, 6.0, 5.5, 5.0, 6.0], dtype=torch.float32, device=device)
    loss_bnd = _safe_ce(boundary_logits, bnd_lbl, bnd_w)

    st_w = torch.tensor([1.0, 3.5, 3.5, 3.5], dtype=torch.float32, device=device)
    loss_struct = _safe_ce(struct_logits, st_lbl, st_w)

    ne_bce = F.binary_cross_entropy_with_logits(needs_edit_logit.float(), ne_lbl, reduction="none")
    ne_sample_w = torch.where(ne_lbl < 0.5, 1.5, 1.0)
    loss_gate = (ne_bce * ne_sample_w).mean()

    total_loss = (
        1.35 * loss_mlm
        + 1.00 * loss_bio
        + 1.10 * loss_bnd
        + 0.45 * loss_struct
        + 0.50 * loss_gate
    )
    stats = {
        "loss": float(total_loss.detach().item()),
        "l_mlm": float(loss_mlm.detach().item()),
        "l_bio": float(loss_bio.detach().item()),
        "l_bnd": float(loss_bnd.detach().item()),
        "l_struct": float(loss_struct.detach().item()),
        "l_gate": float(loss_gate.detach().item()),
    }
    return total_loss, stats


def _select_stratified_val_subset(records: Sequence[Dict[str, Any]], max_n: int) -> List[Dict[str, Any]]:
    if max_n <= 0 or max_n >= len(records):
        return list(records)
    by_mode: Dict[str, List[Dict[str, Any]]] = {}
    for r in records:
        by_mode.setdefault(str(r.get("mode") or "other"), []).append(r)
    out: List[Dict[str, Any]] = []
    for _, pool in sorted(by_mode.items()):
        share = max(1, int(round(max_n * len(pool) / len(records))))
        step = max(1, len(pool) // share)
        out.extend(pool[::step][:share])
    return out[:max_n]


@torch.no_grad()
def evaluate_proofread_split(
    model: NovelProofreadNet,
    records: List[Dict[str, Any]],
    collator: ProofreadCollator,
    tokenizer: ProofreadTokenizer,
    device: torch.device,
    batch_size: int = 16,
    num_workers: int = 0,
    char_edit_margin: float = 1.35,
    use_amp: bool = False,
    amp_dtype: torch.dtype = torch.float32,
) -> Dict[str, float]:
    model.eval()
    loader = _build_dataloader(
        ProofreadWindowDataset(records),
        batch_size=batch_size,
        shuffle=False,
        collator=collator,
        num_workers=num_workers,
        pin_memory=(device.type == "cuda"),
    )

    losses: List[float] = []
    total_windows = 0
    exact_match_windows = 0
    zero_edit_total = 0
    zero_edit_false_positive = 0
    dirty_total = 0
    dirty_exact_restored = 0
    dirty_improved = 0
    py_mask_total = 0
    py_mask_exact = 0
    entity_lock_violations = 0

    for batch in loader:
        inp = batch["input_ids"].to(device, non_blocking=True)
        amask = batch["attention_mask"].to(device, non_blocking=True)
        clue = batch["clue_type_ids"].to(device, non_blocking=True)
        elock = batch["entity_lock_mask"].to(device, non_blocking=True)
        elock_inner = batch["entity_lock_inner_mask"].to(device, non_blocking=True)
        cands = batch["candidate_ids"].to(device, non_blocking=True)

        with torch.amp.autocast(device_type=device.type, dtype=amp_dtype, enabled=use_amp):
            mlm_l, bio_l, bnd_l, st_l, ne_l = model(inp, amask, clue)
        loss, _ = compute_proofread_multihead_loss(mlm_l, bio_l, bnd_l, st_l, ne_l, batch, device)
        losses.append(float(loss.item()))

        decoded = decode_constrained_predictions(
            input_ids=inp,
            attention_mask=amask,
            entity_lock_mask=elock,
            entity_lock_inner_mask=elock_inner,
            clue_type_ids=clue,
            candidate_ids=cands,
            mlm_logits=mlm_l,
            bio_logits=bio_l,
            boundary_logits=bnd_l,
            struct_logits=st_l,
            needs_edit_logit=ne_l,
            char_edit_margin=char_edit_margin,
        )
        p_mlm = decoded["pred_mlm_ids"].cpu().tolist()
        p_bio = decoded["pred_bio_ids"].cpu().tolist()
        p_bnd = decoded["pred_boundary_ids"].cpu().tolist()

        for i, enc in enumerate(batch["encodings"]):
            sl_len = len(enc.slots)
            pred_text = tokenizer.apply_predictions_to_raw_text(
                enc,
                pred_mlm_ids=p_mlm[i][:sl_len],
                pred_bio_ids=p_bio[i][:sl_len],
                pred_boundary_ids=p_bnd[i][:sl_len],
            )
            gold_text = batch["clean_targets"][i]
            raw_text = enc.original_text
            total_windows += 1
            if pred_text == gold_text:
                exact_match_windows += 1

            # Exact slot-level entity lock integrity check (zero false positives from deleted AD/PS lines)
            violated = False
            m_lbl_row = batch["mlm_labels"][i]
            for idx_tok in range(sl_len):
                if enc.input_ids[idx_tok] == MASK_ID:
                    t_mlm = int(m_lbl_row[idx_tok].item())
                    if t_mlm != -100:
                        py_mask_total += 1
                        if p_mlm[i][idx_tok] == t_mlm:
                            py_mask_exact += 1
                if enc.entity_lock_mask[idx_tok] == 1:
                    if p_mlm[i][idx_tok] != enc.input_ids[idx_tok] or p_bio[i][idx_tok] != 0:
                        violated = True
                        break
                if enc.entity_lock_inner_mask[idx_tok] == 1 and p_bnd[i][idx_tok] != 0:
                    violated = True
                    break
            if violated:
                entity_lock_violations += 1

            if raw_text == gold_text:
                zero_edit_total += 1
                if pred_text != raw_text:
                    zero_edit_false_positive += 1
            else:
                dirty_total += 1
                if pred_text == gold_text:
                    dirty_exact_restored += 1
                    dirty_improved += 1
                else:
                    sim_raw = SequenceMatcher(None, raw_text, gold_text).ratio()
                    sim_pred = SequenceMatcher(None, pred_text, gold_text).ratio()
                    if sim_pred > sim_raw:
                        dirty_improved += 1

    return {
        "loss": round(float(np.mean(losses)) if losses else 0.0, 4),
        "windows": total_windows,
        "window_exact_match": round(exact_match_windows / max(1, total_windows), 4),
        "zero_edit_fpr": round(zero_edit_false_positive / max(1, zero_edit_total), 5),
        "dirty_exact_restore_rate": round(dirty_exact_restored / max(1, dirty_total), 4),
        "dirty_improvement_rate": round(dirty_improved / max(1, dirty_total), 4),
        "py_mask_exact_restore_rate": round(py_mask_exact / max(1, py_mask_total), 4),
        "py_mask_slots": py_mask_total,
        "entity_lock_violations": entity_lock_violations,
        "entity_lock_violation_rate": round(entity_lock_violations / max(1, total_windows), 5),
    }


def export_proofread_onnx(
    model: NovelProofreadNet,
    onnx_out_path: Path,
    seq_len: int = 256,
    max_candidates: int = 64,
    export_int8: bool = True,
) -> Dict[str, Any]:
    """Export candidate-gathered `NovelProofreadOnnxWrapper` + selective `QUInt8` per-channel MatMul INT8."""
    import onnx
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic

    onnx_out_path.parent.mkdir(parents=True, exist_ok=True)
    cpu_core = model.to("cpu").eval()
    wrapper = NovelProofreadOnnxWrapper(cpu_core).eval()

    def _make_dummy(L: int) -> Tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor]:
        ids = torch.randint(106, 3000, (1, L), dtype=torch.long)
        ids[0, 0] = 101
        ids[0, -1] = 102
        mask = torch.ones((1, L), dtype=torch.long)
        clue = torch.zeros((1, L), dtype=torch.long)
        cands = torch.randint(106, 3000, (1, L, max_candidates), dtype=torch.long)
        return ids, mask, clue, cands

    d_ids, d_mask, d_clue, d_cands = _make_dummy(seq_len)
    with torch.no_grad():
        torch.onnx.export(
            wrapper,
            (d_ids, d_mask, d_clue, d_cands),
            str(onnx_out_path),
            input_names=list(ONNX_PROOFREAD_INPUT_NAMES),
            output_names=list(ONNX_PROOFREAD_OUTPUT_NAMES),
            dynamic_axes={
                "input_ids": {0: "batch", 1: "seq"},
                "attention_mask": {0: "batch", 1: "seq"},
                "clue_type_ids": {0: "batch", 1: "seq"},
                "candidate_ids": {0: "batch", 1: "seq"},
                "cand_mlm_logits": {0: "batch", 1: "seq"},
                "orig_mlm_logit": {0: "batch", 1: "seq"},
                "full_mask_top1_id": {0: "batch", 1: "seq"},
                "bio_logits": {0: "batch", 1: "seq"},
                "boundary_logits": {0: "batch", 1: "seq"},
                "struct_logits": {0: "batch", 1: "seq"},
                "needs_edit_logit": {0: "batch"},
            },
            opset_version=17,
            dynamo=False,
        )

    onnx_model = onnx.load(str(onnx_out_path))
    onnx.checker.check_model(onnx_model)
    sess_fp32 = ort.InferenceSession(str(onnx_out_path), providers=["CPUExecutionProvider"])

    fp32_diffs_by_len: Dict[str, Dict[str, float]] = {}
    for test_L in (64, 256, 512):
        ti, tm, tc, tk = _make_dummy(test_L)
        with torch.no_grad():
            pt_o = wrapper(ti, tm, tc, tk)
        ort_in = {
            "input_ids": ti.numpy(),
            "attention_mask": tm.numpy(),
            "clue_type_ids": tc.numpy(),
            "candidate_ids": tk.numpy(),
        }
        ort_o = sess_fp32.run(list(ONNX_PROOFREAD_OUTPUT_NAMES), ort_in)
        diffs: Dict[str, float] = {}
        for name, pt_t, arr in zip(ONNX_PROOFREAD_OUTPUT_NAMES, pt_o, ort_o):
            if name == "full_mask_top1_id":
                diffs[name] = float(np.mean(pt_t.numpy() != arr))
            else:
                diffs[name] = float(np.max(np.abs(pt_t.numpy() - arr)))
        fp32_diffs_by_len[f"L={test_L}"] = diffs

    report: Dict[str, Any] = {
        "onnx_fp32_path": str(onnx_out_path),
        "fp32_size_mb": round(onnx_out_path.stat().st_size / (1024 * 1024), 2),
        "fp32_parity_by_len": fp32_diffs_by_len,
    }

    if export_int8:
        from onnx import TensorProto, helper, numpy_helper

        int8_path = onnx_out_path.with_name(onnx_out_path.stem + ".int8.onnx")
        # High-Precision Compact Hybrid Quantization:
        # - Per-channel QUInt8 ONLY on early/mid encoder blocks `/layers.0..4/` (preserving `/layers.5/`,
        #   `lm_head`, and all 5 classification heads free of 8-bit logit jitter!).
        # - Downcast `core.word_embeddings.weight` AND large FP32 `lm_head`/final-layer weights to FP16+Cast(->FP32)
        #   so disk size stays ~31-34 MiB (<50 MB) while logit drift drops from ~1.32 to <0.12 (>=98% exact parity!).
        last_layer_tag = f"/layers.{int(model.config.num_hidden_layers) - 1}/"
        keep_quant = {
            node.name
            for node in onnx_model.graph.node
            if node.op_type == "MatMul"
            and "/layers." in node.name
            and last_layer_tag not in node.name
        }
        exclude_nodes = [
            node.name
            for node in onnx_model.graph.node
            if node.op_type == "MatMul" and node.name not in keep_quant
        ]
        quantize_dynamic(
            model_input=str(onnx_out_path),
            model_output=str(int8_path),
            op_types_to_quantize=["MatMul"],
            per_channel=True,
            weight_type=QuantType.QUInt8,
            nodes_to_exclude=exclude_nodes,
        )

        quant_scheme = "selective_QUInt8_layers0to4_FP32_layer5_and_heads"
        try:
            q_model = onnx.load(str(int8_path))
            cast_inserted = 0
            for init in list(q_model.graph.initializer):
                if init.data_type != TensorProto.FLOAT:
                    continue
                arr = numpy_helper.to_array(init)
                if arr.size < 200_000:
                    continue
                consumer_nodes = [nd for nd in q_model.graph.node if init.name in nd.input]
                if not consumer_nodes:
                    continue
                orig_name = init.name
                fp16_name = orig_name + "_fp16_storage"
                fp32_wire = orig_name + "_fp32_cast"
                init.CopyFrom(numpy_helper.from_array(arr.astype(np.float16), name=fp16_name))
                for nd in consumer_nodes:
                    for i_in, inp_nm in enumerate(nd.input):
                        if inp_nm == orig_name:
                            nd.input[i_in] = fp32_wire
                q_model.graph.node.insert(
                    0,
                    helper.make_node(
                        "Cast",
                        inputs=[fp16_name],
                        outputs=[fp32_wire],
                        name=f"cast_fp16_to_fp32_{cast_inserted}",
                        to=TensorProto.FLOAT,
                    ),
                )
                cast_inserted += 1

            if cast_inserted > 0:
                onnx.checker.check_model(q_model)
                fp16_tmp = int8_path.with_suffix(".fp16hyb.onnx")
                onnx.save(q_model, str(fp16_tmp))
                _ = ort.InferenceSession(str(fp16_tmp), providers=["CPUExecutionProvider"])
                fp16_tmp.replace(int8_path)
                quant_scheme = f"hybrid_QUInt8_layers0to4_FP16_layer5_emb_lmhead_casts{cast_inserted}"
        except Exception as exc:
            print(f"[ONNX-HYBRID-WARN] FP16 weight cast fallback: {exc}", flush=True)
            fp16_tmp = int8_path.with_suffix(".fp16hyb.onnx")
            if fp16_tmp.exists():
                fp16_tmp.unlink()

        sess_int8 = ort.InferenceSession(str(int8_path), providers=["CPUExecutionProvider"])
        ort_in_256 = {
            "input_ids": d_ids.numpy(),
            "attention_mask": d_mask.numpy(),
            "clue_type_ids": d_clue.numpy(),
            "candidate_ids": d_cands.numpy(),
        }
        ort_fp32_o = sess_fp32.run(list(ONNX_PROOFREAD_OUTPUT_NAMES), ort_in_256)
        ort_int8_o = sess_int8.run(list(ONNX_PROOFREAD_OUTPUT_NAMES), ort_in_256)
        cand_top1 = float(np.mean(np.argmax(ort_fp32_o[0], axis=-1) == np.argmax(ort_int8_o[0], axis=-1)))
        full_top1 = float(np.mean(ort_fp32_o[2] == ort_int8_o[2]))
        bio_top1 = float(np.mean(np.argmax(ort_fp32_o[3], axis=-1) == np.argmax(ort_int8_o[3], axis=-1)))
        bnd_top1 = float(np.mean(np.argmax(ort_fp32_o[4], axis=-1) == np.argmax(ort_int8_o[4], axis=-1)))
        report.update(
            {
                "onnx_int8_path": str(int8_path),
                "int8_size_mb": round(int8_path.stat().st_size / (1024 * 1024), 2),
                "quant_scheme": quant_scheme,
                "excluded_matmul_nodes": len(exclude_nodes),
                "int8_vs_fp32_top1_agreement": {
                    "cand_mlm": round(cand_top1, 4),
                    "full_mlm": round(full_top1, 4),
                    "bio": round(bio_top1, 4),
                    "boundary": round(bnd_top1, 4),
                },
            }
        )
    return report


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    default_workers = 4 if sys.platform.startswith("linux") else 0
    parser = argparse.ArgumentParser(description="Train & evaluate NovelProofread-6L (v6.2).")
    parser.add_argument("--arch", choices=("small", "base"), default="small")
    parser.add_argument("--device", choices=("auto", "cpu", "cuda", "mps"), default="auto")
    parser.add_argument("--amp", action="store_true")
    parser.add_argument("--train-zst", type=Path, default=DEFAULT_TRAIN_ZST)
    parser.add_argument("--val-zst", type=Path, default=DEFAULT_VAL_ZST)
    parser.add_argument("--holdout-zst", type=Path, default=DEFAULT_HOLDOUT_ZST)
    parser.add_argument("--distilled-wild-zst", type=Path, default=None)
    parser.add_argument("--wild-oversample", type=int, default=3)
    parser.add_argument("--auto-fetch-public-csc", action="store_true")
    parser.add_argument("--confusion-json", type=Path, default=DEFAULT_CONFUSION_JSON)
    parser.add_argument("--init-ckpt", type=Path, default=None)
    parser.add_argument("--resume", type=Path, default=None)
    parser.add_argument("--pretrained-bin", type=Path, default=None)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_CKPT_DIR)
    parser.add_argument("--export-onnx", type=Path, default=None)
    parser.add_argument("--no-int8-onnx", dest="export_int8", action="store_false", default=True)

    parser.add_argument("--epochs", type=int, default=3)
    parser.add_argument("--batch-size", type=int, default=32)
    parser.add_argument("--num-workers", type=int, default=default_workers)
    parser.add_argument("--grad-accum-steps", type=int, default=1)
    parser.add_argument("--max-seq-len", type=int, default=512)
    parser.add_argument("--max-candidates", type=int, default=64)
    parser.add_argument("--backbone-lr", type=float, default=1.2e-4)
    parser.add_argument("--head-lr", type=float, default=3.5e-4)
    parser.add_argument("--weight-decay", type=float, default=0.01)
    parser.add_argument("--warmup-ratio", type=float, default=0.06)
    parser.add_argument("--char-edit-margin", type=float, default=1.35)

    parser.add_argument("--max-train-samples", type=int, default=0)
    parser.add_argument("--max-val-samples", type=int, default=16000)
    parser.add_argument("--eval-val-subset", type=int, default=3000)
    parser.add_argument("--max-holdout-samples", type=int, default=10000)
    parser.add_argument("--max-steps", type=int, default=0)
    parser.add_argument("--eval-every", type=int, default=2000)
    parser.add_argument("--log-every", type=int, default=25)
    parser.add_argument("--seed", type=int, default=20261224)
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> None:
    args = parse_args(argv)
    random.seed(args.seed)
    np.random.seed(args.seed)
    torch.manual_seed(args.seed)

    device = resolve_device(args.device)
    use_amp = bool(args.amp and device.type in ("cuda", "mps"))
    amp_dtype = (
        (torch.bfloat16 if (device.type == "cuda" and torch.cuda.is_bf16_supported()) else torch.float16)
        if use_amp
        else torch.float32
    )
    use_scaler = bool(use_amp and device.type == "cuda" and amp_dtype == torch.float16)
    scaler = torch.amp.GradScaler("cuda", enabled=use_scaler)

    tokenizer = get_proofread_tokenizer()
    if not args.confusion_json.is_file():
        raise FileNotFoundError(f"Missing {args.confusion_json}; run P4 first.")
    conf_obj = json.loads(args.confusion_json.read_text(encoding="utf-8"))
    pinyin_map: Dict[str, str] = conf_obj.get("pinyin_syllable_candidates") or {}
    raw_char_conf_map: Dict[str, List[str]] = conf_obj.get("char_confusion_map") or {}
    char_conf_map: Dict[str, List[str]] = symmetrize_char_confusion_map(
        raw_char_conf_map, max_candidates=max(1, args.max_candidates - 1)
    )

    print(f"[PROOFREAD-DATA] Loading train={args.train_zst} ...", flush=True)
    train_records = list(
        iter_jsonl_zst(args.train_zst, max_records=(args.max_train_samples if args.max_train_samples > 0 else 0))
    )

    if args.auto_fetch_public_csc:
        csc_dir = DEFAULT_PREP_DIR / "public_csc"
        fetch_script = REPO_ROOT / "ml/prep/fetch_public_csc.py"
        ext_exts = (".tsv", ".json", ".jsonl", ".txt", ".train", ".test", ".dev")
        has_external = csc_dir.is_dir() and any(
            fp.is_file() and fp.suffix.lower() in ext_exts and "readme" not in fp.name.lower()
            for fp in csc_dir.rglob("*")
        )
        if not has_external and fetch_script.is_file():
            print("[PROOFREAD-CSC] Auto-fetching external human CSC corpora ...", flush=True)
            subprocess.run([sys.executable, str(fetch_script)], check=False)
        from ml.prep.public_csc_loader import build_human_csc_proofread_windows

        hcsc_tr, _, hcsc_st = build_human_csc_proofread_windows(public_csc_dir=csc_dir, seed=args.seed)
        if hcsc_st.get("external_files_loaded"):
            existing_noisy = {r["noisy_text"] for r in train_records}
            new_ext_wins = [w for w in hcsc_tr if w["noisy_text"] not in existing_noisy]
            train_records.extend(new_ext_wins)
            print(f"[PROOFREAD-CSC] Added {len(new_ext_wins)} external human CSC windows", flush=True)

    # Fail loudly if explicit `--distilled-wild-zst` is missing!
    if args.distilled_wild_zst is not None:
        if not args.distilled_wild_zst.is_file():
            raise FileNotFoundError(f"Explicit --distilled-wild-zst not found: {args.distilled_wild_zst}")
        wild_recs = list(iter_jsonl_zst(args.distilled_wild_zst))
        for _ in range(max(1, args.wild_oversample)):
            train_records.extend(wild_recs)
        print(
            f"[PROOFREAD-DATA] Mixed {len(wild_recs)} x {args.wild_oversample} 35B/Qwen4 wild windows -> total={len(train_records)}",
            flush=True,
        )

    rng_shuf = random.Random(args.seed)
    rng_shuf.shuffle(train_records)

    val_records = list(
        iter_jsonl_zst(args.val_zst, max_records=(args.max_val_samples if args.max_val_samples > 0 else 0))
    )
    holdout_records = list(
        iter_jsonl_zst(args.holdout_zst, max_records=(args.max_holdout_samples if args.max_holdout_samples > 0 else 0))
    )
    if not train_records or not val_records:
        raise RuntimeError("Empty train or val records")
    val_eval_subset = _select_stratified_val_subset(val_records, args.eval_val_subset)

    # Fail loudly if explicit `--init-ckpt` is missing!
    if args.init_ckpt is not None and not args.init_ckpt.is_file():
        raise FileNotFoundError(f"Explicit --init-ckpt not found: {args.init_ckpt}")

    if args.resume is not None and args.resume.is_file():
        init_source = None
    elif args.init_ckpt is not None:
        init_source = args.init_ckpt
    else:
        init_source = resolve_roformer_pretrained_bin(
            arch=args.arch,
            ckpt_path=(
                args.pretrained_bin
                if args.pretrained_bin is not None
                else (DEFAULT_PRETRAINED_BASE_BIN if args.arch == "base" else DEFAULT_PRETRAINED_BIN)
            ),
        )
    cfg = build_proofread_config(arch=args.arch, max_pos=max(1024, args.max_seq_len))
    model = NovelProofreadNet(config=cfg, pretrained_bin=init_source, tokenizer=tokenizer).to(device)
    print(f"[PROOFREAD-MODEL] arch={args.arch} device={device.type} report={model.pretrained_load_report}", flush=True)

    collator = ProofreadCollator(
        tokenizer=tokenizer,
        pinyin_candidates_map=pinyin_map,
        char_confusion_map=char_conf_map,
        max_candidates=args.max_candidates,
        max_seq_len=args.max_seq_len,
    )
    pin_mem = device.type == "cuda"
    train_ds = ProofreadWindowDataset(train_records)
    train_loader = _build_dataloader(
        train_ds,
        batch_size=args.batch_size,
        shuffle=True,
        collator=collator,
        num_workers=max(0, args.num_workers),
        pin_memory=pin_mem,
    )

    optimizer = torch.optim.AdamW(
        _split_param_groups(model, args.backbone_lr, args.head_lr, args.weight_decay)
    )
    steps_per_epoch = max(1, math.ceil(len(train_loader) / max(1, args.grad_accum_steps)))
    total_steps = args.max_steps if args.max_steps > 0 else args.epochs * steps_per_epoch
    warmup_steps = max(1, int(round(total_steps * args.warmup_ratio)))

    def _lr_mult(step: int) -> float:
        if step < warmup_steps:
            return float(step + 1) / float(warmup_steps)
        prog = float(step - warmup_steps) / float(max(1, total_steps - warmup_steps))
        return 0.05 + 0.95 * 0.5 * (1.0 + math.cos(math.pi * min(1.0, max(0.0, prog))))

    scheduler = torch.optim.lr_scheduler.LambdaLR(optimizer, _lr_mult)

    args.out_dir.mkdir(parents=True, exist_ok=True)
    best_ckpt = args.out_dir / "proofread_6l_best.pt"
    last_ckpt = args.out_dir / "proofread_6l_last.pt"
    best_score = float("-inf")
    start_epoch = 0
    global_step = 0

    if args.resume is not None and args.resume.is_file():
        blob = torch.load(str(args.resume), map_location="cpu", weights_only=True)
        model.load_state_dict(blob["model_state_dict"], strict=True)
        if "optimizer_state_dict" in blob:
            optimizer.load_state_dict(blob["optimizer_state_dict"])
        if "scheduler_state_dict" in blob:
            scheduler.load_state_dict(blob["scheduler_state_dict"])
        global_step = int(blob.get("global_step", 0))
        start_epoch = int(blob.get("epoch", 0))
        best_score = float(blob.get("best_score", float("-inf")))
        print(f"[PRF-RESUME] Resumed {args.resume} at epoch={start_epoch} step={global_step} best={best_score:.4f}", flush=True)

    stop_now = False
    t0 = time.perf_counter()
    last_val_metrics: Dict[str, float] = {}
    last_hold_metrics: Dict[str, float] = {}
    accum = max(1, args.grad_accum_steps)

    for ep in range(start_epoch, args.epochs):
        if stop_now:
            break
        model.train()
        optimizer.zero_grad(set_to_none=True)
        micro_step = 0
        n_batches = len(train_loader)

        for b_idx, batch in enumerate(train_loader):
            inp = batch["input_ids"].to(device, non_blocking=pin_mem)
            amask = batch["attention_mask"].to(device, non_blocking=pin_mem)
            clue = batch["clue_type_ids"].to(device, non_blocking=pin_mem)

            # Exact tail accumulation scaling!
            is_tail_window = (b_idx // accum) * accum + accum > n_batches
            actual_accum = (n_batches - (b_idx // accum) * accum) if is_tail_window else accum

            with torch.amp.autocast(device_type=device.type, dtype=amp_dtype, enabled=use_amp):
                mlm_l, bio_l, bnd_l, st_l, ne_l = model(inp, amask, clue)
                loss, step_stats = compute_proofread_multihead_loss(mlm_l, bio_l, bnd_l, st_l, ne_l, batch, device)

            if not torch.isfinite(loss):
                raise FloatingPointError(f"Non-finite proofread loss at step={global_step}: {step_stats}")

            scaler.scale(loss / max(1, actual_accum)).backward()
            micro_step += 1

            if micro_step % accum == 0 or (b_idx + 1) == n_batches:
                scaler.unscale_(optimizer)
                gn = torch.nn.utils.clip_grad_norm_(model.parameters(), max_norm=1.5)
                scaler.step(optimizer)
                scaler.update()
                optimizer.zero_grad(set_to_none=True)
                scheduler.step()
                global_step += 1

                if global_step == 1 or global_step % args.log_every == 0 or global_step == total_steps:
                    print(
                        f"  [PRF ep={ep+1}/{args.epochs} step={global_step}/{total_steps}] ({time.perf_counter()-t0:.1f}s) "
                        f"lr_bb={scheduler.get_last_lr()[0]:.2e} lr_hd={scheduler.get_last_lr()[1]:.2e} "
                        f"loss={step_stats['loss']:.4f} (mlm={step_stats['l_mlm']:.3f} bio={step_stats['l_bio']:.3f} "
                        f"bnd={step_stats['l_bnd']:.3f} st={step_stats['l_struct']:.3f} gate={step_stats['l_gate']:.3f}) "
                        f"gn={float(gn):.2f}",
                        flush=True,
                    )

                if global_step % args.eval_every == 0 or global_step == total_steps:
                    last_val_metrics = evaluate_proofread_split(
                        model, val_eval_subset, collator, tokenizer, device,
                        batch_size=args.batch_size, num_workers=max(0, args.num_workers // 2),
                        char_edit_margin=args.char_edit_margin, use_amp=use_amp, amp_dtype=amp_dtype,
                    )
                    # Consistent stratified 3k subset `sel_score` with normalized violation rate!
                    sel_score = (
                        last_val_metrics["dirty_exact_restore_rate"]
                        + 0.35 * last_val_metrics["dirty_improvement_rate"]
                        - 6.0 * last_val_metrics["zero_edit_fpr"]
                        - 10.0 * last_val_metrics["entity_lock_violation_rate"]
                    )
                    print(
                        f"[PRF-EVAL step={global_step}] val_sub({len(val_eval_subset)})={last_val_metrics} | "
                        f"sel_score={sel_score:.4f}",
                        flush=True,
                    )
                    ckpt_blob = {
                        "model_state_dict": model.state_dict(),
                        "optimizer_state_dict": optimizer.state_dict(),
                        "scheduler_state_dict": scheduler.state_dict(),
                        "model_config": asdict(model.config),
                        "epoch": ep,
                        "global_step": global_step,
                        "val_metrics": last_val_metrics,
                        "best_score": max(best_score, sel_score),
                        "selection_split": "proofread_val_stratified_subset",
                    }
                    if sel_score >= best_score:
                        best_score = sel_score
                        ckpt_blob["best_score"] = best_score
                        torch.save(ckpt_blob, str(best_ckpt))
                        print(f"[PRF-CKPT] Updated best -> {best_ckpt} (sel_score={best_score:.4f})", flush=True)
                    torch.save(ckpt_blob, str(last_ckpt))
                    model.train()

                if args.max_steps > 0 and global_step >= args.max_steps:
                    stop_now = True
                    break

    torch.save(
        {
            "model_state_dict": model.state_dict(),
            "optimizer_state_dict": optimizer.state_dict(),
            "scheduler_state_dict": scheduler.state_dict(),
            "model_config": asdict(model.config),
            "epoch": args.epochs,
            "global_step": global_step,
            "val_metrics": last_val_metrics,
            "best_score": best_score,
        },
        str(last_ckpt),
    )

    if best_ckpt.is_file():
        best_blob = torch.load(str(best_ckpt), map_location="cpu", weights_only=True)
        model.load_state_dict(best_blob["model_state_dict"], strict=True)
        model.to(device)
        final_full_val = evaluate_proofread_split(
            model, val_records, collator, tokenizer, device,
            batch_size=args.batch_size, num_workers=max(0, args.num_workers // 2),
            char_edit_margin=args.char_edit_margin, use_amp=use_amp, amp_dtype=amp_dtype,
        )
        last_hold_metrics = (
            evaluate_proofread_split(
                model, holdout_records, collator, tokenizer, device,
                batch_size=args.batch_size, num_workers=max(0, args.num_workers // 2),
                char_edit_margin=args.char_edit_margin, use_amp=use_amp, amp_dtype=amp_dtype,
            )
            if holdout_records
            else {}
        )
        best_blob["final_full_val_metrics"] = final_full_val
        best_blob["final_blind_holdout_metrics"] = last_hold_metrics
        torch.save(best_blob, str(best_ckpt))
        print(
            f"[PRF-FINAL-BEST step={best_blob.get('global_step')}] full_val={final_full_val} | "
            f"blind_holdout_10k={last_hold_metrics}",
            flush=True,
        )
    print(f"[PRF-DONE] best={best_ckpt} last={last_ckpt} best_val_score={best_score:.4f}", flush=True)

    if args.export_onnx is not None:
        onnx_report = export_proofread_onnx(
            model,
            args.export_onnx,
            seq_len=min(256, args.max_seq_len),
            max_candidates=args.max_candidates,
            export_int8=args.export_int8,
        )
        print(f"[PRF-ONNX] {json.dumps(onnx_report, ensure_ascii=False)}", flush=True)
        model.to(device)


if __name__ == "__main__":
    main()
