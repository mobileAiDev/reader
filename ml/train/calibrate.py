#!/usr/bin/env python3
"""ONNX FP32/INT8 export, validation-only evaluation, and V9ModelThresholds calibration.

Strictly evaluates ONLY on ml/data_cache_clean/val.jsonl (never frozen holdout/widespan/live sets),
sweeps deterministic thresholds aligned to V9CognitiveChapterValidator.kt subject to clean
FPR <= 0.02, verifies INT8 vs FP32 F1 drop < 0.5%, and emits V9 config.json.
"""

from __future__ import annotations

from concurrent.futures import ProcessPoolExecutor
import argparse
import json
import math
import os
from pathlib import Path
import pickle
import sys
import time
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np
import onnxruntime as ort
from sklearn.metrics import f1_score, roc_auc_score
import torch

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.model.export_onnx import export_fp32_onnx, quantize_int8_onnx  # noqa: E402
from ml.model.novel_guard_net import (  # noqa: E402
    ONNX_INPUT_NAMES,
    ONNX_OUTPUT_NAMES,
    NovelGuardConfig,
    NovelGuardNet,
)
from ml.model.tokenizer import (  # noqa: E402
    OMNIBUS_RAW_BODY_TOKEN_THRESHOLD,
    TOKENS_PER_ADAPTIVE_SLOT,
    TOKENS_PER_ADAPTIVE_SLOT_OMNIBUS,
    V9Tokenizer,
    get_default_tokenizer,
)
from ml.train.train_student import (  # noqa: E402
    DEFAULT_AUDIT_MANIFEST_PATH,
    DEFAULT_VAL_PATH,
    _split_anchor_paragraphs,
    build_student_config,
    load_jsonl_records,
    verify_audit_manifest,
)

DEFAULT_FULL_CHAPTER_VAL_PATH = REPO_ROOT / "ml/data_cache_clean/val_full_chapter.jsonl"


def _sigmoid_np(x: np.ndarray | float) -> np.ndarray | float:
    return 1.0 / (1.0 + np.exp(-np.clip(x, -60.0, 60.0)))


def _softmax_np(logits: np.ndarray) -> np.ndarray:
    shifted = logits - np.max(logits)
    exps = np.exp(shifted)
    denom = float(np.sum(exps))
    return exps / (denom if denom > 0.0 else 1.0)


def _cosine_np(a: np.ndarray, b: np.ndarray) -> float:
    denom = float(np.linalg.norm(a) * np.linalg.norm(b))
    if denom <= 1e-12:
        return 0.0
    return float(np.dot(a, b) / denom)


def _safe_auc(y_true: Sequence[int], y_score: Sequence[float]) -> float:
    if len(set(y_true)) < 2:
        return float("nan")
    return float(roc_auc_score(y_true, y_score))


def load_model_from_checkpoint(ckpt_path: Path) -> NovelGuardNet:
    """Load NovelGuardNet weights from a training .pt checkpoint without silent fallback."""
    if not ckpt_path.is_file():
        raise FileNotFoundError(f"Missing checkpoint: {ckpt_path}")
    payload = torch.load(str(ckpt_path), map_location="cpu", weights_only=True)
    if isinstance(payload, dict) and "model_state_dict" in payload:
        sd = payload["model_state_dict"]
        raw_cfg = payload.get("model_config")
        if raw_cfg is not None:
            cfg_dict = dict(raw_cfg)
            if "probe_layers" in cfg_dict and isinstance(cfg_dict["probe_layers"], list):
                cfg_dict["probe_layers"] = tuple(cfg_dict["probe_layers"])
            config = NovelGuardConfig(**cfg_dict)
        else:
            config = build_student_config(
                num_adv_books=int(sd["book_adv_head.weight"].shape[0]),
                num_adv_genres=int(sd["genre_adv_head.weight"].shape[0]),
            )
    else:
        sd = payload
        config = build_student_config(
            num_adv_books=int(sd["book_adv_head.weight"].shape[0]),
            num_adv_genres=int(sd["genre_adv_head.weight"].shape[0]),
        )

    model = NovelGuardNet(config=config, pretrained_bin=None)
    model.load_state_dict(sd, strict=True)
    model.eval()
    return model


def _pack_ort_inputs(
    tokenizer: V9Tokenizer,
    prev_tail: Optional[str],
    paragraphs: Sequence[str],
    next_head: Optional[str],
    max_seq_len: int,
    max_paras: int,
    mem_style: np.ndarray,
    mem_plot: np.ndarray,
) -> Tuple[Dict[str, np.ndarray], List[List[int]], bool]:
    packed = tokenizer.pack_chapter(
        prev_tail=prev_tail,
        paragraphs=paragraphs,
        next_head=next_head,
        max_seq_len=max_seq_len,
        max_paras=max_paras,
        pad_to_max_len=False,
        pad_to_max_paras=False,
    )
    ort_in = {
        "input_ids": np.asarray([packed["input_ids"]], dtype=np.int64),
        "attention_mask": np.asarray([packed["attention_mask"]], dtype=np.int64),
        "segment_ids": np.asarray([packed["segment_ids"]], dtype=np.int64),
        "para_positions": np.asarray([packed["para_positions"]], dtype=np.int64),
        "para_mask": np.asarray([packed["para_mask"]], dtype=np.float32),
        "mem_style_in": mem_style.astype(np.float32, copy=False),
        "mem_plot_in": mem_plot.astype(np.float32, copy=False),
    }
    return ort_in, packed["para_spans"], bool(packed.get("was_truncated", False))


def _rollout_ort_anchors(
    sess: ort.InferenceSession,
    tokenizer: V9Tokenizer,
    anchor_texts: Sequence[str],
    anchor_max_seq_len: int = 512,
    max_paras: int = 96,
    mem_dim: int = 384,
) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Simulate Kotlin V9CognitiveChapterValidator sequential anchor warm-start on ORT."""
    mem_style = np.zeros((1, 8, mem_dim), dtype=np.float32)
    mem_plot = np.zeros((1, 16, mem_dim), dtype=np.float32)
    style_vecs: List[np.ndarray] = []

    for slot_idx, a_text in enumerate(anchor_texts[:4]):
        ort_in, _, _ = _pack_ort_inputs(
            tokenizer=tokenizer,
            prev_tail=None,
            paragraphs=_split_anchor_paragraphs(a_text),
            next_head=None,
            max_seq_len=anchor_max_seq_len,
            max_paras=max_paras,
            mem_style=mem_style,
            mem_plot=mem_plot,
        )
        outs = sess.run(list(ONNX_OUTPUT_NAMES), ort_in)
        out_map = dict(zip(ONNX_OUTPUT_NAMES, outs))
        style_vecs.append(out_map["style_vec"][0].astype(np.float32))
        mem_style[0, slot_idx % 8, :] = out_map["mem_style_next"][0].mean(axis=0)
        mem_plot[0, slot_idx % 16, :] = out_map["mem_plot_next"][0].mean(axis=0)

    if style_vecs:
        centroid = np.mean(style_vecs, axis=0)
        norm = float(np.linalg.norm(centroid))
        if norm > 1e-12:
            centroid = centroid / norm
    else:
        centroid = np.zeros((128,), dtype=np.float32)
    return mem_style, mem_plot, centroid.astype(np.float32)


def _build_pred_record(
    rec: Dict[str, Any],
    anchors: Sequence[str],
    style_centroid: np.ndarray,
    outs: Sequence[np.ndarray],
    spans: Sequence[Sequence[int]],
) -> Dict[str, Any]:
    out_map = dict(zip(ONNX_OUTPUT_NAMES, outs))
    style_vec = out_map["style_vec"][0].astype(np.float32)
    style_cos = _cosine_np(style_vec, style_centroid) if anchors else 1.0
    style_match_prob = float(_sigmoid_np(float(out_map["style_match"][0])))
    chapter_probs = _softmax_np(out_map["chapter_logits"][0].astype(np.float32))
    soup_prob = float(_sigmoid_np(float(out_map["soup_logit"][0])))
    slot_contam_probs = _sigmoid_np(out_map["para_contam_logits"][0].astype(np.float32))
    slot_probes = out_map["para_probe_summary"][0].astype(np.float32)
    cut_probs = _softmax_np(out_map["cut_logits"][0].astype(np.float32))

    orig_para_count = len(rec["paragraphs"])
    para_contam = np.zeros((orig_para_count,), dtype=np.float32)
    para_probes = np.zeros((orig_para_count, 3), dtype=np.float32)
    for s_idx, (a, b) in enumerate(spans):
        para_contam[a:b] = float(slot_contam_probs[s_idx])
        para_probes[a:b, :] = slot_probes[s_idx]

    num_slots = len(spans)
    best_all_idx = int(np.argmax(cut_probs))
    best_all_prob = float(cut_probs[best_all_idx])
    best_slot_cut_orig = int(spans[best_all_idx][0]) if best_all_idx < num_slots else None

    return {
        "sample_id": rec["sample_id"],
        "archetype": rec["archetype"],
        "chapter_label": int(rec["chapter_label"]),
        "is_soup": int(float(rec["is_soup"]) > 0.5),
        "cut_para_idx": int(rec["cut_para_idx"]),
        "para_labels": [int(float(v) > 0.5) for v in rec["para_labels"]],
        "has_anchors": bool(anchors),
        "has_prev_tail": bool(rec.get("prev_tail")),
        "style_cos": float(style_cos),
        "style_match_prob": style_match_prob,
        "chapter_probs": chapter_probs,
        "soup_prob": soup_prob,
        "para_contam_probs": para_contam,
        "para_probes": para_probes,
        "mean_r_local": float(np.mean(para_probes[:, 1])) if orig_para_count > 0 else 0.0,
        "cut_probs": cut_probs,
        "best_cut_all_idx": best_all_idx,
        "best_cut_all_prob": best_all_prob,
        "best_cut_orig_idx": best_slot_cut_orig,
        "slot_starts": [int(a) for a, _ in spans],
        "num_slots": num_slots,
    }


def _should_retry_full_resolution(
    pred: Dict[str, Any],
    was_truncated: bool,
    retry_thresholds: Optional[Dict[str, Any]],
) -> bool:
    """Mirror Kotlin V9NovelGuardModel.shouldRetryFullResolution semantics."""
    low = float(retry_thresholds.get("borderline_low", 0.25)) if retry_thresholds else 0.25
    high = float(retry_thresholds.get("borderline_high", 0.75)) if retry_thresholds else 0.75
    max_contam = float(np.max(pred["para_contam_probs"])) if len(pred["para_contam_probs"]) > 0 else 0.0
    cp = pred["chapter_probs"]
    story_anom = float(cp[1]) + float(cp[2]) + float(cp[3])
    is_borderline = (
        (low <= max_contam <= high)
        or (low <= pred["soup_prob"] <= high)
        or (low <= story_anom <= high)
    )
    if is_borderline:
        return True
    if not was_truncated:
        return False
    if retry_thresholds is None:
        return (
            max_contam >= 0.25
            or pred["soup_prob"] >= 0.25
            or story_anom >= 0.25
            or float(cp[4]) >= 0.25
            or pred["best_cut_orig_idx"] is not None
        )
    cut_loc_floor = min(
        float(retry_thresholds["cut_prob_threshold"]),
        float(retry_thresholds.get("cut_localization_min_prob", 0.45)),
    )
    pc = pred["para_contam_probs"]
    cut_orig = pred["best_cut_orig_idx"]
    cut_trig = False
    if (
        cut_orig is not None
        and pred["best_cut_all_prob"] >= max(cut_loc_floor, float(retry_thresholds["cut_prob_threshold"]))
        and float(cp[0]) < 0.55
    ):
        if (float(cp[2]) + float(cp[3])) >= 0.25:
            cut_trig = True
        elif cut_orig < len(pc) and float(np.max(pc[cut_orig:])) >= float(retry_thresholds["para_contam_threshold"]):
            cut_trig = True
    flags = pc >= float(retry_thresholds["para_contam_threshold"])
    max_run = 0
    cur_run = 0
    for f in flags:
        if bool(f):
            cur_run += 1
            if cur_run > max_run:
                max_run = cur_run
        else:
            cur_run = 0
    n_p = len(pred["para_contam_probs"])
    return (
        pred["soup_prob"] >= float(retry_thresholds["soup_prob_threshold"])
        or float(cp[3]) >= float(retry_thresholds["soup_prob_threshold"])
        or float(cp[1]) >= float(retry_thresholds["foreign_chapter_prob_threshold"])
        or float(cp[2]) >= float(retry_thresholds["mid_splice_prob_threshold"])
        or story_anom >= float(retry_thresholds.get("story_anomaly_prob_threshold", 1.0))
        or float(cp[4]) >= float(retry_thresholds["non_story_prob_threshold"])
        or cut_trig
        or (n_p > 0 and max_run >= max(2, n_p // 4))
    )


def _ort_worker_chunk(task: Tuple[str, List[Tuple[int, Dict[str, Any]]], int, int, Optional[int], Optional[Dict[str, Any]], int, int]) -> List[Tuple[int, Dict[str, Any]]]:
    onnx_path_str, indexed_recs, seq_len, max_paras, adaptive_full_seq_len, retry_thresholds, threads_per_worker, mem_dim = task
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = max(1, int(threads_per_worker))
    sess = ort.InferenceSession(onnx_path_str, sess_options=opts, providers=["CPUExecutionProvider"])
    tokenizer = get_default_tokenizer()
    anchor_cache: Dict[Tuple[int, Tuple[str, ...]], Tuple[np.ndarray, np.ndarray, np.ndarray]] = {}
    out_items: List[Tuple[int, Dict[str, Any]]] = []

    for orig_idx, rec in indexed_recs:
        anchors = tuple((rec.get("anchor_texts") or [])[:4])
        cache_key = (int(rec["book_id"]), anchors)
        if cache_key not in anchor_cache:
            anchor_cache[cache_key] = _rollout_ort_anchors(
                sess=sess,
                tokenizer=tokenizer,
                anchor_texts=anchors,
                anchor_max_seq_len=512,
                max_paras=max_paras,
                mem_dim=mem_dim,
            )
        mem_style, mem_plot, style_centroid = anchor_cache[cache_key]

        ort_in, spans, was_truncated = _pack_ort_inputs(
            tokenizer=tokenizer,
            prev_tail=rec.get("prev_tail") or None,
            paragraphs=rec["paragraphs"],
            next_head=None,
            max_seq_len=seq_len,
            max_paras=max_paras,
            mem_style=mem_style,
            mem_plot=mem_plot,
        )
        outs = sess.run(list(ONNX_OUTPUT_NAMES), ort_in)
        pred = _build_pred_record(rec, anchors, style_centroid, outs, spans)
        if (
            adaptive_full_seq_len is not None
            and adaptive_full_seq_len > seq_len
            and _should_retry_full_resolution(pred, was_truncated, retry_thresholds)
        ):
            full_in, full_spans, _ = _pack_ort_inputs(
                tokenizer=tokenizer,
                prev_tail=rec.get("prev_tail") or None,
                paragraphs=rec["paragraphs"],
                next_head=None,
                max_seq_len=adaptive_full_seq_len,
                max_paras=max_paras,
                mem_style=mem_style,
                mem_plot=mem_plot,
            )
            if full_in["input_ids"].shape[1] != ort_in["input_ids"].shape[1]:
                full_outs = sess.run(list(ONNX_OUTPUT_NAMES), full_in)
                pred = _build_pred_record(rec, anchors, style_centroid, full_outs, full_spans)
        out_items.append((orig_idx, pred))
    return out_items


def collect_ort_predictions(
    onnx_path: Path,
    val_records: Sequence[Dict[str, Any]],
    tokenizer: V9Tokenizer,
    seq_len: int = 1280,
    max_paras: int = 96,
    ort_workers: int = 1,
    adaptive_full_seq_len: Optional[int] = None,
    retry_thresholds: Optional[Dict[str, Any]] = None,
    mem_dim: int = 384,
) -> List[Dict[str, Any]]:
    """Run ONNX Runtime inference using raw paragraphs + anchor rollout (with optional book-sharded multiprocessing)."""
    if not val_records:
        return []
    workers = max(1, int(ort_workers))
    if workers <= 1 or len(val_records) < 32:
        threads = max(1, min(6, os.cpu_count() or 4))
        items = _ort_worker_chunk((
            str(onnx_path),
            list(enumerate(val_records)),
            seq_len,
            max_paras,
            adaptive_full_seq_len,
            retry_thresholds,
            threads,
            mem_dim,
        ))
        return [p for _, p in items]

    # Shard by book_id so every worker keeps anchor_cache hot cleanly.
    by_book: Dict[int, List[Tuple[int, Dict[str, Any]]]] = {}
    for idx, rec in enumerate(val_records):
        by_book.setdefault(int(rec["book_id"]), []).append((idx, rec))
    shards: List[List[Tuple[int, Dict[str, Any]]]] = [[] for _ in range(workers)]
    for b_idx, b_group in enumerate(sorted(by_book.values(), key=lambda g: -len(g))):
        shards[b_idx % workers].extend(b_group)
    non_empty = [s for s in shards if s]
    threads_per = max(1, min(2, (os.cpu_count() or 4) // max(1, len(non_empty))))
    tasks = [
        (
            str(onnx_path),
            shard,
            seq_len,
            max_paras,
            adaptive_full_seq_len,
            retry_thresholds,
            threads_per,
            mem_dim,
        )
        for shard in non_empty
    ]
    ordered: List[Optional[Dict[str, Any]]] = [None] * len(val_records)
    with ProcessPoolExecutor(max_workers=len(non_empty)) as pool:
        for res_chunk in pool.map(_ort_worker_chunk, tasks):
            for idx, pred in res_chunk:
                ordered[idx] = pred
    assert all(p is not None for p in ordered)
    return [p for p in ordered if p is not None]


def _sweep_binary_threshold(
    y_true: Sequence[int],
    scores: Sequence[float],
    grid: Sequence[float],
    max_fpr: float,
    greater_equal: bool = True,
) -> Tuple[float, float, float, bool]:
    """Sweep threshold deterministically maximizing F1 subject to FPR <= max_fpr."""
    y_arr = np.asarray(y_true, dtype=np.int32)
    s_arr = np.asarray(scores, dtype=np.float64)
    neg_mask = y_arr == 0
    n_neg = int(np.sum(neg_mask))

    best_ok: Optional[Tuple[float, float, float]] = None
    best_fallback: Optional[Tuple[float, float, float, float]] = None

    for th in grid:
        pred = (s_arr >= th) if greater_equal else (s_arr < th)
        pred_i = pred.astype(np.int32)
        fpr = float(np.sum(pred_i[neg_mask]) / n_neg) if n_neg > 0 else 0.0
        f1 = float(f1_score(y_arr, pred_i, average="binary", zero_division=0))
        cand = (f1, -fpr, float(th))
        if fpr <= max_fpr:
            if best_ok is None or cand > best_ok:
                best_ok = cand
        # Prefer lower FPR, then higher F1, then more conservative threshold (higher if >=, lower if <).
        conserv = float(th) if greater_equal else -float(th)
        fb = (-fpr, f1, conserv, float(th))
        if best_fallback is None or fb > best_fallback:
            best_fallback = fb

    if best_ok is not None:
        return best_ok[2], best_ok[0], -best_ok[1], True
    assert best_fallback is not None
    return best_fallback[3], best_fallback[1], -best_fallback[0], False


def _eval_single_pred(p: Dict[str, Any], th: Dict[str, Any]) -> Tuple[bool, Optional[int], bool]:
    """Evaluate shared V9 single-chapter decision rule returning (is_wrong, cut_para_idx, soup_triggered)."""
    cp = p["chapter_probs"]
    cut_loc_floor = min(th["cut_prob_threshold"], th.get("cut_localization_min_prob", 0.45))
    cut_para_idx = (
        p["best_cut_orig_idx"]
        if (p["best_cut_orig_idx"] is not None and p["best_cut_all_prob"] >= cut_loc_floor)
        else None
    )

    struct_prob = float(cp[2]) + float(cp[3])
    story_anom_prob = float(cp[1]) + struct_prob
    story_anom_th = float(th.get("story_anomaly_prob_threshold", 1.0))

    foreign_log_odds = math.log((float(cp[1]) + 1e-6) / (float(cp[0]) + 1e-6))
    if p["has_anchors"]:
        joint_wf_fail = (
            float(cp[1]) >= float(th.get("joint_foreign_prob_threshold", 0.92))
            and float(p["style_match_prob"]) < float(th.get("joint_foreign_max_style_match", 0.18))
            and float(p["style_cos"]) < float(th.get("joint_foreign_max_style_cos", 0.35))
            and float(cp[0]) < float(th.get("joint_foreign_max_clean_prob", 0.05))
        )
        foreign_lo_fail = (
            float(cp[1]) >= 0.50
            and foreign_log_odds >= float(th.get("foreign_log_odds_threshold", 100.0))
        )
        style_passes = (
            (not joint_wf_fail)
            and (not foreign_lo_fail)
            and p["style_cos"] >= th["style_cosine_threshold"]
            and p["style_match_prob"] >= th["style_match_prob_threshold"]
            and float(cp[1]) < th["foreign_chapter_prob_threshold"]
            and story_anom_prob < story_anom_th
        )
    else:
        cold_discont = (
            (
                float(cp[1]) >= 0.38
                and len(p["para_contam_probs"]) > 0
                and float(p["mean_r_local"]) < float(th.get("cold_start_local_probe_min", 0.115))
            )
            or (
                float(cp[1]) >= float(th.get("cold_start_foreign_prob_threshold", 0.70))
                and float(cp[0]) < float(th.get("cold_start_max_clean_prob", 0.25))
            )
            or (
                float(cp[1]) >= 0.45
                and foreign_log_odds >= float(th.get("cold_start_foreign_log_odds_threshold", 100.0))
            )
        )
        style_passes = (
            (not cold_discont)
            and float(cp[1]) < th["foreign_chapter_prob_threshold"]
            and story_anom_prob < story_anom_th
        )

    max_soup_signal = max(float(p["soup_prob"]), float(cp[3]))
    soup_th = float(th["soup_prob_threshold"])
    uncond_th = float(th.get("soup_unconditional_threshold", 0.92))
    corrob_max_match = float(th.get("soup_style_corroboration_max_match", 0.65))
    borderline_soup = soup_th <= max_soup_signal < uncond_th
    strong_style_contradicts_soup = (
        bool(p["has_anchors"])
        and borderline_soup
        and float(p["style_match_prob"]) >= corrob_max_match
        and float(p["style_cos"]) >= 0.45
        and float(cp[3]) < uncond_th
    )
    soup_triggered = bool(max_soup_signal >= soup_th and (not strong_style_contradicts_soup))
    soup_low = not soup_triggered

    pc = p["para_contam_probs"]
    n_p = len(pc)
    min_run = max(2, n_p // 4)
    pc_th = th["para_contam_threshold"]
    contam_run_triggers = False
    if n_p > 0:
        flags = pc >= pc_th
        if int(np.count_nonzero(flags)) >= min_run:
            cur_run = 0
            for flag in flags:
                if bool(flag):
                    cur_run += 1
                    if cur_run >= min_run:
                        contam_run_triggers = True
                        break
                else:
                    cur_run = 0

    cut_triggers_splice = False
    if (
        cut_para_idx is not None
        and p["best_cut_all_prob"] >= th["cut_prob_threshold"]
        and float(cp[0]) < 0.55
    ):
        if (float(cp[2]) + float(cp[3])) >= 0.25:
            cut_triggers_splice = True
        elif cut_para_idx < n_p and float(np.max(pc[cut_para_idx:])) >= pc_th:
            cut_triggers_splice = True
    has_mid_splice = (
        float(cp[2]) >= th["mid_splice_prob_threshold"]
        or cut_triggers_splice
        or contam_run_triggers
    )
    local_coherence_healthy = (
        n_p > 0
        and p["mean_r_local"] >= th["local_coherence_probe_min"]
        and float(cp[4]) < th["non_story_prob_threshold"]
    )
    is_wrong = not (style_passes and soup_low and local_coherence_healthy and not has_mid_splice)
    return is_wrong, cut_para_idx, soup_triggered


def evaluate_validator_rule(
    preds: Sequence[Dict[str, Any]],
    thresholds: Dict[str, Any],
    compute_auc: bool = True,
) -> Dict[str, float]:
    """Evaluate exact V9CognitiveChapterValidator decision logic on ONNX predictions."""
    ch_true: List[int] = []
    ch_pred: List[int] = []
    anom_true: List[int] = []
    anom_pred: List[int] = []
    soup_true: List[int] = []
    soup_score: List[float] = []
    contam_true: List[int] = []
    contam_score: List[float] = []
    cut_errs: List[int] = []
    cut_detected = 0
    cut_total = 0
    soup_detected = 0
    soup_total = 0
    contig_fp = 0
    contig_total = 0
    pov_fp = 0
    pov_total = 0

    for p in preds:
        cp = p["chapter_probs"]
        yt = p["chapter_label"]
        ch_true.append(yt)
        ch_pred.append(int(np.argmax(cp)))

        if compute_auc:
            soup_max = max(p["soup_prob"], float(cp[3]))
            soup_true.append(p["is_soup"])
            soup_score.append(soup_max)

            for yl, sp in zip(p["para_labels"], p["para_contam_probs"]):
                contam_true.append(yl)
                contam_score.append(float(sp))

        is_wrong, cut_para_idx, soup_triggered = _eval_single_pred(p, thresholds)
        if p["cut_para_idx"] != -1:
            cut_total += 1
            if cut_para_idx is not None:
                cut_detected += 1
                cut_errs.append(abs(cut_para_idx - p["cut_para_idx"]))
            else:
                slot_probs = p["cut_probs"][: p["num_slots"]]
                if len(slot_probs) > 0:
                    best_s = int(np.argmax(slot_probs))
                    slot_starts = p.get("slot_starts")
                    pred_para = int(slot_starts[best_s]) if (slot_starts is not None and best_s < len(slot_starts)) else best_s
                    cut_errs.append(abs(pred_para - p["cut_para_idx"]))

        if p["is_soup"] == 1:
            soup_total += 1
            if soup_triggered:
                soup_detected += 1

        if yt != 4:
            anom_true.append(1 if yt in (1, 2, 3) else 0)
            anom_pred.append(1 if is_wrong else 0)
            if yt == 0:
                arch = p.get("archetype", "")
                if arch == "CLEAN_CONTIGUOUS":
                    contig_total += 1
                    if is_wrong:
                        contig_fp += 1
                elif arch == "CLEAN_POV_CUTAWAY":
                    pov_total += 1
                    if is_wrong:
                        pov_fp += 1

    clean_idx = [i for i, y in enumerate(anom_true) if y == 0]
    clean_fpr = sum(1 for i in clean_idx if anom_pred[i] == 1) / len(clean_idx) if clean_idx else 0.0
    clean_contiguous_fpr = float(contig_fp / contig_total) if contig_total > 0 else 0.0
    clean_pov_cutaway_fpr = float(pov_fp / pov_total) if pov_total > 0 else 0.0
    anom_f1 = float(f1_score(anom_true, anom_pred, average="binary", zero_division=0)) if anom_true else 0.0
    macro_f1 = float(f1_score(ch_true, ch_pred, average="macro", zero_division=0))

    return {
        "binary_anomaly_f1": anom_f1,
        "chapter_macro_f1": macro_f1,
        "clean_fpr": float(clean_fpr),
        "clean_contiguous_fpr": clean_contiguous_fpr,
        "clean_pov_cutaway_fpr": clean_pov_cutaway_fpr,
        "soup_auc": _safe_auc(soup_true, soup_score) if compute_auc else float("nan"),
        "soup_recall": float(soup_detected / soup_total) if soup_total > 0 else float("nan"),
        "para_contam_auc": _safe_auc(contam_true, contam_score) if compute_auc else float("nan"),
        "cut_recall": float(cut_detected / cut_total) if cut_total > 0 else float("nan"),
        "cut_mae": float(np.mean(cut_errs)) if cut_errs else float("nan"),
    }


def _joint_wf_and_struct_init(
    preds: Sequence[Dict[str, Any]],
    base_cfg: Dict[str, Any],
    max_clean_fpr: float,
    max_contig_fpr: float,
    max_pov_fpr: float,
    max_soup_threshold: float = 0.65,
    max_mid_splice_threshold: float = 0.85,
    max_foreign_threshold: float = 0.96,
) -> Dict[str, Any]:
    """Two-stage vectorized joint search: Stage A (WF/style) + Stage B (story_anom/soup/cut/mid_splice)."""
    story_preds = [p for p in preds if int(p["chapter_label"]) != 4]
    if not story_preds:
        return dict(base_cfg)

    n = len(story_preds)
    y_pos = np.array([int(p["chapter_label"]) in (1, 2, 3) for p in story_preds], dtype=bool)
    y_clean = np.array([int(p["chapter_label"]) == 0 for p in story_preds], dtype=bool)
    y_wf = np.array([int(p["chapter_label"]) == 1 for p in story_preds], dtype=bool)
    y_contig = np.array([str(p.get("archetype", "")) == "CLEAN_CONTIGUOUS" for p in story_preds], dtype=bool)
    y_pov = np.array([str(p.get("archetype", "")) == "CLEAN_POV_CUTAWAY" for p in story_preds], dtype=bool)
    has_prev = np.array([bool(p.get("has_prev_tail", False)) for p in story_preds], dtype=bool)
    if not bool(has_prev.any()):
        has_prev = np.ones((n,), dtype=bool)

    y_clean_prev = y_clean & has_prev
    y_wf_prev = y_wf & has_prev
    y_pos_prev = y_pos & has_prev

    n_pos = int(y_pos.sum())
    n_pos_prev = int(y_pos_prev.sum())
    n_wf = int(y_wf.sum())
    n_wf_prev = int(y_wf_prev.sum())
    n_clean = max(1, int(y_clean.sum()))
    n_contig = max(1, int(y_contig.sum()))
    n_pov = max(1, int(y_pov.sum()))

    cp1_arr = np.array([float(p["chapter_probs"][1]) for p in story_preds], dtype=np.float32)
    has_anc_arr = np.array([bool(p["has_anchors"]) for p in story_preds], dtype=bool)
    sc_arr = np.array([float(p["style_cos"]) for p in story_preds], dtype=np.float32)
    sm_arr = np.array([float(p["style_match_prob"]) for p in story_preds], dtype=np.float32)

    sa_arr = np.array(
        [float(p["chapter_probs"][1] + p["chapter_probs"][2] + p["chapter_probs"][3]) for p in story_preds],
        dtype=np.float32,
    )
    corrob_max_match = float(base_cfg.get("soup_style_corroboration_max_match", 0.65))
    uncond_th = float(base_cfg.get("soup_unconditional_threshold", 0.92))
    soup_vals: List[float] = []
    for p in story_preds:
        cp = p["chapter_probs"]
        mx_soup = max(float(p["soup_prob"]), float(cp[3]))
        if mx_soup >= uncond_th or (not p["has_anchors"]):
            soup_vals.append(mx_soup)
        elif (
            float(p["style_match_prob"]) >= corrob_max_match
            and float(p["style_cos"]) >= 0.45
            and float(cp[3]) < uncond_th
        ):
            soup_vals.append(-1.0)
        else:
            soup_vals.append(mx_soup)
    soup_arr = np.array(soup_vals, dtype=np.float32)

    pc_th = float(base_cfg["para_contam_threshold"])
    loc_min = float(base_cfg["local_coherence_probe_min"])
    ns_th = float(base_cfg["non_story_prob_threshold"])
    cut_vals: List[float] = []
    for p in story_preds:
        cp = p["chapter_probs"]
        pc = p["para_contam_probs"]
        ci = p["best_cut_orig_idx"]
        cut_ok = False
        if ci is not None and float(cp[0]) < 0.55:
            if (float(cp[2]) + float(cp[3])) >= 0.25:
                cut_ok = True
            elif ci < len(pc) and float(np.max(pc[ci:])) >= pc_th:
                cut_ok = True
        cut_vals.append(float(p["best_cut_all_prob"]) if cut_ok else 0.0)
    cut_arr = np.array(cut_vals, dtype=np.float32)
    ms_arr = np.array([float(p["chapter_probs"][2]) for p in story_preds], dtype=np.float32)

    # Precompute fixed non-Stage-A / non-Stage-B triggers (para_contam run + local coherence / non_story).
    other_trig = np.zeros((n,), dtype=bool)
    for idx, p in enumerate(story_preds):
        cp = p["chapter_probs"]
        pc = p["para_contam_probs"]
        n_p = len(pc)
        min_run = max(2, n_p // 4)
        pc_trig = False
        if n_p > 0:
            flags = pc >= pc_th
            if int(np.count_nonzero(flags)) >= min_run:
                cur_run = 0
                for fl in flags:
                    if bool(fl):
                        cur_run += 1
                        if cur_run >= min_run:
                            pc_trig = True
                            break
                    else:
                        cur_run = 0
        loc_ok = n_p > 0 and p["mean_r_local"] >= loc_min and float(cp[4]) < ns_th
        other_trig[idx] = pc_trig or (not loc_ok)

    # Stage A: sweep (foreign, style_cos, style_match) at 4 split clean-FPR caps.
    raw_wf_grid = [0.40, 0.45, 0.50, 0.55, 0.60, 0.65, 0.70, 0.75, 0.80, 0.85, 0.88, 0.90, 0.92, 0.94, 0.95, 0.96, 0.97, 0.98]
    wf_grid = [v for v in raw_wf_grid if v <= max_foreign_threshold + 1e-9] or [float(max_foreign_threshold)]
    sc_grid = [-0.15, -0.10, -0.05, 0.00, 0.05, 0.10, 0.15, 0.20, 0.25, 0.30, 0.35, 0.40]
    sm_grid = [0.05, 0.10, 0.15, 0.20, 0.25, 0.30, 0.35, 0.40]
    fpr_caps = [0.006, 0.009, 0.012, 0.015]

    sm_fail_mat = has_anc_arr[None, :] & (sm_arr[None, :] < np.asarray(sm_grid, dtype=np.float32)[:, None])
    lowest_fpr_fb: Optional[Tuple[Tuple[float, float, int], Tuple[float, float, float]]] = None
    best_active_fb: Optional[Tuple[Tuple[float, float], Tuple[float, float, float]]] = None

    def _sweep_stage_a(
        cand_wf_grid: Sequence[float],
    ) -> Dict[float, Dict[Tuple[float, float, float, float], Tuple[Tuple[float, int, float, float], Tuple[float, float, float]]]]:
        nonlocal lowest_fpr_fb, best_active_fb
        pools: Dict[float, Dict[Tuple[float, float, float, float], Tuple[Tuple[float, int, float, float], Tuple[float, float, float]]]] = {
            cap: {} for cap in fpr_caps
        }
        for wf_th in cand_wf_grid:
            m_wf = cp1_arr >= wf_th
            for sc_th in sc_grid:
                m_wf_sc = m_wf | (has_anc_arr & (sc_arr < sc_th))
                pred_sm = m_wf_sc[None, :] | sm_fail_mat
                fp_all = (pred_sm & y_clean[None, :]).sum(axis=1)
                tp_all = (pred_sm & y_wf[None, :]).sum(axis=1)
                fp_prev = (pred_sm & y_clean_prev[None, :]).sum(axis=1)
                tp_prev = (pred_sm & y_wf_prev[None, :]).sum(axis=1)

                for s_i, sm_th in enumerate(sm_grid):
                    fp_a = int(fp_all[s_i])
                    tp_a = int(tp_all[s_i])
                    fpr_a = fp_a / n_clean
                    denom_a = 2 * tp_a + fp_a + (n_wf - tp_a)
                    f1_a = (2.0 * tp_a / denom_a) if denom_a > 0 else 0.0

                    fp_p = int(fp_prev[s_i])
                    tp_p = int(tp_prev[s_i])
                    denom_p = 2 * tp_p + fp_p + (n_wf_prev - tp_p)
                    f1_p = (2.0 * tp_p / denom_p) if denom_p > 0 else f1_a

                    score_a = 0.5 * f1_a + 0.5 * f1_p
                    is_active = 1 if (wf_th <= max_foreign_threshold + 1e-9 and sc_th >= -0.25) else 0

                    fb_key = (-fpr_a, score_a, is_active)
                    if lowest_fpr_fb is None or fb_key > lowest_fpr_fb[0]:
                        lowest_fpr_fb = (fb_key, (wf_th, sc_th, sm_th))

                    if is_active and fpr_a <= max_clean_fpr:
                        act_key = (score_a, -fpr_a)
                        if best_active_fb is None or act_key > best_active_fb[0]:
                            best_active_fb = (act_key, (wf_th, sc_th, sm_th))

                    sig = (round(score_a, 6), round(f1_a, 6), round(f1_p, 6), round(fpr_a, 6))
                    cand_rank = (score_a + (0.001 if is_active else 0.0), is_active, -fpr_a, -abs(wf_th - 0.85))
                    for cap in fpr_caps:
                        if fpr_a <= cap + 1e-9:
                            prev_entry = pools[cap].get(sig)
                            if prev_entry is None or cand_rank > prev_entry[0]:
                                pools[cap][sig] = (cand_rank, (wf_th, sc_th, sm_th))
        return pools

    budget_pools = _sweep_stage_a(wf_grid)
    stage_a_seeds: List[Tuple[float, float, float]] = []
    seen_seeds: set[Tuple[float, float, float]] = set()
    for cap in fpr_caps:
        ranked = sorted(budget_pools[cap].values(), key=lambda item: item[0], reverse=True)
        for _, seed in ranked[:2]:
            if seed not in seen_seeds:
                seen_seeds.add(seed)
                stage_a_seeds.append(seed)
    if best_active_fb is not None and best_active_fb[1] not in seen_seeds:
        seen_seeds.add(best_active_fb[1])
        stage_a_seeds.append(best_active_fb[1])
    if len(stage_a_seeds) < 2 and max_foreign_threshold > 0.98:
        # Fallback for saturated models (clean_cp1_p99 > 0.98) so style_cos/match still calibrate.
        fb_pools = _sweep_stage_a((0.985, 0.99, 0.995, 0.998, 1.0))
        for cap in fpr_caps:
            ranked = sorted(fb_pools[cap].values(), key=lambda item: item[0], reverse=True)
            for _, seed in ranked[:2]:
                if seed not in seen_seeds:
                    seen_seeds.add(seed)
                    stage_a_seeds.append(seed)
    if not stage_a_seeds:
        if lowest_fpr_fb is not None:
            stage_a_seeds.append(lowest_fpr_fb[1])
        base_seed = (
            min(float(base_cfg["foreign_chapter_prob_threshold"]), float(max_foreign_threshold)),
            float(base_cfg["style_cosine_threshold"]),
            float(base_cfg["style_match_prob_threshold"]),
        )
        if base_seed not in seen_seeds:
            stage_a_seeds.append(base_seed)

    # Stage B: sweep (story_anomaly, soup, cut, mid_splice) atop each Stage-A seed.
    sa_grid = [0.55, 0.60, 0.65, 0.70, 0.75, 0.80, 0.85, 0.88, 0.90, 0.92, 0.94, 0.95, 0.96, 0.97, 0.98, 0.99, 1.0]
    soup_grid = [v for v in [0.40, 0.45, 0.50, 0.55, 0.60, 0.65, 0.70, 0.80, 0.90, 0.95, 0.98, 0.995] if v <= max_soup_threshold + 1e-9] or [float(max_soup_threshold)]
    cut_grid = [0.55, 0.60, 0.65, 0.70, 0.75, 0.80, 0.85, 0.90, 0.93, 0.96, 0.99, 1.0]
    ms_grid = [v for v in [0.45, 0.50, 0.55, 0.60, 0.65, 0.70, 0.75, 0.80, 0.85, 0.90, 0.95, 0.99, 1.0] if v <= max_mid_splice_threshold + 1e-9] or [float(max_mid_splice_threshold)]
    ms_mat = ms_arr[None, :] >= np.asarray(ms_grid, dtype=np.float32)[:, None]

    best_ok: Optional[Tuple[Tuple[float, int, float, float, float], Tuple[float, float, float, float, float, float, float]]] = None
    best_fb: Optional[Tuple[Tuple[float, float, float, int], Tuple[float, float, float, float, float, float, float]]] = None

    for wf_th, sc_th, sm_th in stage_a_seeds:
        sp_ok = (cp1_arr < wf_th) & ((~has_anc_arr) | ((sc_arr >= sc_th) & (sm_arr >= sm_th)))
        base_trig = other_trig | (~sp_ok)
        is_active = 1 if (wf_th <= max_foreign_threshold + 1e-9 and sc_th >= -0.25) else 0

        for sa_th in sa_grid:
            m_sa = base_trig | (sa_arr >= sa_th)
            fpr_sa = int((m_sa & y_clean).sum()) / n_clean
            if best_ok is not None and (
                fpr_sa > max_clean_fpr
                or int((m_sa & y_contig).sum()) / n_contig > max_contig_fpr
                or int((m_sa & y_pov).sum()) / n_pov > max_pov_fpr
            ):
                continue
            if best_ok is None and fpr_sa > max_clean_fpr + 0.05:
                continue

            for soup_th in soup_grid:
                m_sp = m_sa | (soup_arr >= soup_th)
                fpr_sp = int((m_sp & y_clean).sum()) / n_clean
                if best_ok is not None and (
                    fpr_sp > max_clean_fpr
                    or int((m_sp & y_contig).sum()) / n_contig > max_contig_fpr
                    or int((m_sp & y_pov).sum()) / n_pov > max_pov_fpr
                ):
                    continue
                if best_ok is None and fpr_sp > max_clean_fpr + 0.05:
                    continue

                for cut_th in cut_grid:
                    m_ct = m_sp | (cut_arr >= cut_th)
                    if best_ok is not None and (
                        int((m_ct & y_clean).sum()) / n_clean > max_clean_fpr
                        or int((m_ct & y_contig).sum()) / n_contig > max_contig_fpr
                        or int((m_ct & y_pov).sum()) / n_pov > max_pov_fpr
                    ):
                        continue

                    pred_mat = m_ct[None, :] | ms_mat
                    fp_vec = (pred_mat & y_clean[None, :]).sum(axis=1)
                    cfpr_vec = (pred_mat & y_contig[None, :]).sum(axis=1) / n_contig
                    pfpr_vec = (pred_mat & y_pov[None, :]).sum(axis=1) / n_pov
                    tp_vec = (pred_mat & y_pos[None, :]).sum(axis=1)
                    fp_prev_vec = (pred_mat & y_clean_prev[None, :]).sum(axis=1)
                    tp_prev_vec = (pred_mat & y_pos_prev[None, :]).sum(axis=1)

                    for m_i, ms_th in enumerate(ms_grid):
                        fp = int(fp_vec[m_i])
                        fpr = fp / n_clean
                        cfpr = float(cfpr_vec[m_i])
                        pfpr = float(pfpr_vec[m_i])
                        tp = int(tp_vec[m_i])
                        denom = 2 * tp + fp + (n_pos - tp)
                        f1_all = (2.0 * tp / denom) if denom > 0 else 0.0

                        fp_p = int(fp_prev_vec[m_i])
                        tp_p = int(tp_prev_vec[m_i])
                        denom_p = 2 * tp_p + fp_p + (n_pos_prev - tp_p)
                        f1_prev = (2.0 * tp_p / denom_p) if denom_p > 0 else f1_all
                        dual_f1 = 0.5 * f1_all + 0.5 * f1_prev

                        if fpr <= max_clean_fpr and cfpr <= max_contig_fpr and pfpr <= max_pov_fpr:
                            sc = (dual_f1 + (0.002 if is_active else 0.0), is_active, dual_f1, -fpr, -cfpr)
                            if best_ok is None or sc > best_ok[0]:
                                best_ok = (sc, (wf_th, sc_th, sm_th, sa_th, soup_th, cut_th, ms_th))
                        elif best_ok is None:
                            excess = max(0.0, fpr - max_clean_fpr) + max(0.0, cfpr - max_contig_fpr) + max(0.0, pfpr - max_pov_fpr)
                            fb_sc = (-excess, dual_f1, -fpr, is_active)
                            if best_fb is None or fb_sc > best_fb[0]:
                                best_fb = (fb_sc, (wf_th, sc_th, sm_th, sa_th, soup_th, cut_th, ms_th))

    if best_ok is not None:
        chosen = best_ok[1]
    elif best_fb is not None:
        chosen = best_fb[1]
    else:
        return dict(base_cfg)

    out = dict(base_cfg)
    out["foreign_chapter_prob_threshold"] = float(chosen[0])
    out["style_cosine_threshold"] = float(chosen[1])
    out["style_match_prob_threshold"] = float(chosen[2])
    out["story_anomaly_prob_threshold"] = float(chosen[3])
    out["soup_prob_threshold"] = float(chosen[4])
    out["cut_prob_threshold"] = float(chosen[5])
    out["mid_splice_prob_threshold"] = float(chosen[6])
    return out


def calibrate_thresholds(
    preds: Sequence[Dict[str, Any]],
    max_clean_fpr: float = 0.02,
    max_contig_fpr: float = 0.015,
    max_pov_fpr: float = 0.035,
    fast_seq_len: int = 1280,
    full_seq_len: int = 4096,
    max_paras: int = 96,
    max_soup_threshold: float = 0.65,
    max_mid_splice_threshold: float = 0.85,
    max_foreign_threshold: float = 0.96,
) -> Tuple[Dict[str, Any], bool]:
    """Deterministically sweep & refine all V9ModelThresholds keys subject to pooled + per-archetype FPR gates."""
    prob_grid = [round(0.15 + 0.02 * i, 2) for i in range(38)] + [0.91, 0.93, 0.95, 0.97, 0.98, 0.99, 0.995]
    local_grid = [round(0.01 + 0.01 * i, 2) for i in range(20)]  # 0.01 .. 0.20

    soup_th, _, _, _ = _sweep_binary_threshold(
        [p["is_soup"] for p in preds],
        [max(p["soup_prob"], float(p["chapter_probs"][3])) for p in preds],
        prob_grid,
        max_fpr=0.008,
    )

    para_y = [yl for p in preds for yl in p["para_labels"]]
    para_s = [float(sp) for p in preds for sp in p["para_contam_probs"]]
    para_th, _, _, _ = _sweep_binary_threshold(para_y, para_s, prob_grid, max_fpr=0.02)

    cut_y = [1 if p["cut_para_idx"] != -1 else 0 for p in preds]
    cut_s = [
        p["best_cut_all_prob"] if p["best_cut_orig_idx"] is not None else 0.0
        for p in preds
    ]
    cut_th, _, _, _ = _sweep_binary_threshold(cut_y, cut_s, prob_grid, max_fpr=0.01)

    splice_th, _, _, _ = _sweep_binary_threshold(
        [1 if p["chapter_label"] == 2 else 0 for p in preds],
        [float(p["chapter_probs"][2]) for p in preds],
        prob_grid,
        max_fpr=0.01,
    )
    foreign_th, _, _, _ = _sweep_binary_threshold(
        [1 if p["chapter_label"] == 1 else 0 for p in preds],
        [float(p["chapter_probs"][1]) for p in preds],
        prob_grid,
        max_fpr=0.01,
    )
    ns_subset = [p for p in preds if int(p["chapter_label"]) in (0, 4)]
    ns_grid = [0.45, 0.50, 0.55, 0.60, 0.65, 0.70, 0.75, 0.80, 0.85, 0.90, 0.95]
    if ns_subset:
        non_story_th, _, _, _ = _sweep_binary_threshold(
            [1 if int(p["chapter_label"]) == 4 else 0 for p in ns_subset],
            [float(p["chapter_probs"][4]) for p in ns_subset],
            ns_grid,
            max_fpr=0.002,
        )
    else:
        non_story_th = 0.60

    style_subset = [
        p
        for p in preds
        if p["has_anchors"]
        and p["archetype"] in ("CLEAN_CONTIGUOUS", "CLEAN_POV_CUTAWAY", "WHOLE_FOREIGN_CROSS_GENRE", "WHOLE_FOREIGN_SAME_GENRE")
    ]
    if style_subset:
        style_y = [0 if p["chapter_label"] == 0 else 1 for p in style_subset]
        style_cos_th, _, _, _ = _sweep_binary_threshold(
            style_y, [p["style_cos"] for p in style_subset], prob_grid, max_fpr=0.008, greater_equal=False
        )
        style_match_th, _, _, _ = _sweep_binary_threshold(
            style_y, [p["style_match_prob"] for p in style_subset], prob_grid, max_fpr=0.008, greater_equal=False
        )
    else:
        style_cos_th = 0.45
        style_match_th = 0.40

    soup_vs_clean = [p for p in preds if p["chapter_label"] == 0 or p["is_soup"] == 1]
    if soup_vs_clean:
        local_min, _, _, _ = _sweep_binary_threshold(
            [p["is_soup"] for p in soup_vs_clean],
            [p["mean_r_local"] for p in soup_vs_clean],
            local_grid,
            max_fpr=0.005,
            greater_equal=False,
        )
    else:
        local_min = 0.05

    thresholds: Dict[str, Any] = {
        "soup_prob_threshold": float(soup_th),
        "soup_style_corroboration_max_match": 0.65,
        "soup_unconditional_threshold": 0.92,
        "para_contam_threshold": float(para_th),
        "cut_prob_threshold": float(cut_th),
        "style_cosine_threshold": float(style_cos_th),
        "style_match_prob_threshold": float(style_match_th),
        "foreign_chapter_prob_threshold": float(foreign_th),
        "story_anomaly_prob_threshold": 1.0,
        "mid_splice_prob_threshold": float(splice_th),
        "cut_localization_min_prob": 0.45,
        "non_story_prob_threshold": float(non_story_th),
        "local_coherence_probe_min": float(local_min),
        "borderline_low": 0.25,
        "borderline_high": 0.75,
        "fast_seq_len": int(fast_seq_len),
        "full_seq_len": int(full_seq_len),
        "max_paras": int(max_paras),
        "joint_foreign_prob_threshold": 0.99,
        "joint_foreign_max_style_match": 0.0,
        "joint_foreign_max_style_cos": -1.0,
        "joint_foreign_max_clean_prob": 0.0,
        "cold_start_foreign_prob_threshold": 0.70,
        "cold_start_max_clean_prob": 0.25,
        "cold_start_local_probe_min": 0.115,
        "foreign_log_odds_threshold": 100.0,
        "cold_start_foreign_log_odds_threshold": 100.0,
    }

    # Joint coordinate refinement from both per-head init and conservative clean-first init
    # so clean FPR <= max_clean_fpr cannot deadlock when multiple untrained heads fire.
    upper_tail = [0.88, 0.90, 0.92, 0.94, 0.95, 0.96, 0.97, 0.98, 0.985, 0.988, 0.99, 0.992, 0.994, 0.995, 0.997, 0.998]
    style_grid = [-1.0, -0.25, -0.20, -0.15, -0.10, -0.05, 0.0, 0.05, 0.08, 0.10, 0.12, 0.15, 0.18, 0.20, 0.25, 0.30, 0.35, 0.40, 0.45, 0.50, 0.55, 0.60, 0.65, 0.70, 0.75]
    high_tail = [round(0.25 + 0.05 * i, 2) for i in range(14)] + [0.45, 0.55, 0.65, 0.75, 0.85] + upper_tail
    story_anom_tail = sorted(set(high_tail + [0.9985, 0.999, 0.9995, 1.0]))
    capped_wf_tail = sorted(set([v for v in high_tail if v <= max_foreign_threshold + 1e-9] + [float(max_foreign_threshold)]))
    capped_soup_tail = sorted(set([v for v in high_tail if v <= max_soup_threshold + 1e-9] + [float(max_soup_threshold)]))
    capped_ms_tail = sorted(set([v for v in high_tail if v <= max_mid_splice_threshold + 1e-9] + [float(max_mid_splice_threshold)]))
    corrob_grid = [0.50, 0.55, 0.60, 0.65, 0.70, 0.75]
    log_odds_grid = [2.5, 2.8, 3.0, 3.2, 3.5, 3.8, 4.0, 4.2, 4.5, 4.8, 5.0, 5.5, 6.0, 6.5, 7.0, 100.0]
    thresholds["foreign_chapter_prob_threshold"] = min(float(thresholds["foreign_chapter_prob_threshold"]), float(max_foreign_threshold))
    thresholds["soup_prob_threshold"] = min(float(thresholds["soup_prob_threshold"]), float(max_soup_threshold))
    thresholds["mid_splice_prob_threshold"] = min(float(thresholds["mid_splice_prob_threshold"]), float(max_mid_splice_threshold))
    sweep_specs: List[Tuple[str, List[float], bool]] = [
        ("foreign_chapter_prob_threshold", capped_wf_tail, True),
        ("foreign_log_odds_threshold", log_odds_grid, True),
        ("story_anomaly_prob_threshold", story_anom_tail, True),
        ("mid_splice_prob_threshold", capped_ms_tail, True),
        ("soup_prob_threshold", capped_soup_tail, True),
        ("soup_style_corroboration_max_match", corrob_grid, False),
        ("para_contam_threshold", [round(0.30 + 0.05 * i, 2) for i in range(13)] + upper_tail, True),
        ("cut_prob_threshold", [round(0.20 + 0.05 * i, 2) for i in range(15)] + upper_tail, True),
        ("style_cosine_threshold", style_grid, False),
        ("style_match_prob_threshold", style_grid, False),
        ("local_coherence_probe_min", [round(0.0 + 0.02 * i, 2) for i in range(11)], False),
    ]

    conservative_init = dict(thresholds)
    conservative_init.update(
        {
            "soup_prob_threshold": min(0.998, float(max_soup_threshold)),
            "soup_style_corroboration_max_match": 0.65,
            "soup_unconditional_threshold": 0.92,
            "para_contam_threshold": 0.998,
            "cut_prob_threshold": 0.998,
            "foreign_chapter_prob_threshold": float(max_foreign_threshold),
            "story_anomaly_prob_threshold": 1.0,
            "mid_splice_prob_threshold": min(0.998, float(max_mid_splice_threshold)),
            "non_story_prob_threshold": float(non_story_th),
            "cut_localization_min_prob": 0.45,
            "style_cosine_threshold": -1.0,
            "style_match_prob_threshold": 0.0,
            "local_coherence_probe_min": 0.0,
            "joint_foreign_prob_threshold": 0.99,
            "joint_foreign_max_style_match": 0.0,
            "joint_foreign_max_style_cos": -1.0,
            "joint_foreign_max_clean_prob": 0.0,
            "cold_start_foreign_prob_threshold": 0.70,
            "cold_start_max_clean_prob": 0.25,
            "cold_start_local_probe_min": 0.115,
            "foreign_log_odds_threshold": 100.0,
            "cold_start_foreign_log_odds_threshold": 100.0,
        }
    )

    def _is_all_fpr_ok(m: Dict[str, float]) -> bool:
        return (
            m["clean_fpr"] <= max_clean_fpr
            and m["clean_contiguous_fpr"] <= max_contig_fpr
            and m["clean_pov_cutaway_fpr"] <= max_pov_fpr
        )

    joint_init = _joint_wf_and_struct_init(
        preds,
        conservative_init,
        max_clean_fpr=max_clean_fpr,
        max_contig_fpr=max_contig_fpr,
        max_pov_fpr=max_pov_fpr,
        max_soup_threshold=max_soup_threshold,
        max_mid_splice_threshold=max_mid_splice_threshold,
        max_foreign_threshold=max_foreign_threshold,
    )
    decoupled_init = dict(conservative_init)
    decoupled_init.update(
        {
            "story_anomaly_prob_threshold": 0.9995,
            "soup_prob_threshold": min(0.55, float(max_soup_threshold)),
            "mid_splice_prob_threshold": min(0.70, float(max_mid_splice_threshold)),
            "cut_prob_threshold": 0.75,
            "style_cosine_threshold": -0.05,
        }
    )
    decoupled_specs = [
        ("soup_prob_threshold", capped_soup_tail, True),
        ("soup_style_corroboration_max_match", corrob_grid, False),
        ("mid_splice_prob_threshold", capped_ms_tail, True),
        ("cut_prob_threshold", sorted(set([round(0.20 + 0.05 * i, 2) for i in range(15)] + upper_tail)), True),
        ("foreign_chapter_prob_threshold", capped_wf_tail, True),
        ("foreign_log_odds_threshold", log_odds_grid, True),
        ("style_cosine_threshold", sorted(set([-1.0, -0.20, -0.15, -0.10, -0.05, 0.0, 0.05, 0.10, 0.15, 0.20] + style_grid)), False),
        ("style_match_prob_threshold", style_grid, False),
        ("story_anomaly_prob_threshold", story_anom_tail, True),
        ("para_contam_threshold", sorted(set([round(0.30 + 0.05 * i, 2) for i in range(13)] + upper_tail)), True),
        ("local_coherence_probe_min", [round(0.0 + 0.02 * i, 2) for i in range(11)], False),
    ]

    cand_a = polish_thresholds(
        preds,
        thresholds,
        max_clean_fpr=max_clean_fpr,
        max_contig_fpr=max_contig_fpr,
        max_pov_fpr=max_pov_fpr,
        max_soup_threshold=max_soup_threshold,
        max_mid_splice_threshold=max_mid_splice_threshold,
        max_foreign_threshold=max_foreign_threshold,
        specs=sweep_specs,
    )
    cand_b = polish_thresholds(
        preds,
        conservative_init,
        max_clean_fpr=max_clean_fpr,
        max_contig_fpr=max_contig_fpr,
        max_pov_fpr=max_pov_fpr,
        max_soup_threshold=max_soup_threshold,
        max_mid_splice_threshold=max_mid_splice_threshold,
        max_foreign_threshold=max_foreign_threshold,
        specs=sweep_specs,
    )
    cand_c = polish_thresholds(
        preds,
        joint_init,
        max_clean_fpr=max_clean_fpr,
        max_contig_fpr=max_contig_fpr,
        max_pov_fpr=max_pov_fpr,
        max_soup_threshold=max_soup_threshold,
        max_mid_splice_threshold=max_mid_splice_threshold,
        max_foreign_threshold=max_foreign_threshold,
        specs=sweep_specs,
    )
    cand_d = polish_thresholds(
        preds,
        decoupled_init,
        max_clean_fpr=max_clean_fpr,
        max_contig_fpr=max_contig_fpr,
        max_pov_fpr=max_pov_fpr,
        max_soup_threshold=max_soup_threshold,
        max_mid_splice_threshold=max_mid_splice_threshold,
        max_foreign_threshold=max_foreign_threshold,
        specs=decoupled_specs,
    )
    cand_e = polish_thresholds(
        preds,
        conservative_init,
        max_clean_fpr=max_clean_fpr,
        max_contig_fpr=max_contig_fpr,
        max_pov_fpr=max_pov_fpr,
        max_soup_threshold=max_soup_threshold,
        max_mid_splice_threshold=max_mid_splice_threshold,
        max_foreign_threshold=max_foreign_threshold,
        specs=decoupled_specs,
    )

    def _cand_key(cfg: Dict[str, Any]) -> Tuple[int, int, float, int, float, float, float, float]:
        mc, _, obj_f1 = _eval_dual_metrics(preds, cfg)
        is_active = 1 if (cfg["foreign_chapter_prob_threshold"] <= max_foreign_threshold + 1e-9 and cfg["style_cosine_threshold"] >= -0.25) else 0
        return (
            1 if _is_all_fpr_ok(mc) else 0,
            1 if mc["clean_fpr"] <= max_clean_fpr else 0,
            obj_f1 + (0.002 if is_active else 0.0),
            is_active,
            obj_f1,
            -mc["clean_fpr"],
            -mc["clean_contiguous_fpr"],
            -mc["clean_pov_cutaway_fpr"],
        )

    thresholds = max((cand_a, cand_b, cand_c, cand_d, cand_e), key=_cand_key)

    final_metrics = evaluate_validator_rule(preds, thresholds)
    fpr_ok = _is_all_fpr_ok(final_metrics)

    # Keep borderline retry window focused so truncated 1280 long chapters retry at full_seq_len (2048).
    thresholds["borderline_low"] = 0.35
    thresholds["borderline_high"] = 0.85
    return thresholds, fpr_ok


def _eval_dual_metrics(
    preds: Sequence[Dict[str, Any]],
    cfg: Dict[str, Any],
    full_val_preds: Optional[Sequence[Dict[str, Any]]] = None,
) -> Tuple[Dict[str, float], float, float]:
    """Single-pass evaluation across all val preds, prev_tail!=empty subset, and optional full_val_preds."""
    anom_tp = anom_fp = anom_fn = 0
    prev_tp = prev_fp = prev_fn = 0
    contig_fp = contig_tot = 0
    pov_fp = pov_tot = 0
    has_any_prev = False

    for p in preds:
        yt = p["chapter_label"]
        if yt == 4:
            continue
        is_wrong, _, _ = _eval_single_pred(p, cfg)
        is_pos = yt in (1, 2, 3)
        is_prev = bool(p.get("has_prev_tail", False))
        if is_prev:
            has_any_prev = True
        if is_pos:
            if is_wrong:
                anom_tp += 1
                if is_prev:
                    prev_tp += 1
            else:
                anom_fn += 1
                if is_prev:
                    prev_fn += 1
        else:
            if is_wrong:
                anom_fp += 1
                if is_prev:
                    prev_fp += 1
            arch = p.get("archetype", "")
            if arch == "CLEAN_CONTIGUOUS":
                contig_tot += 1
                if is_wrong:
                    contig_fp += 1
            elif arch == "CLEAN_POV_CUTAWAY":
                pov_tot += 1
                if is_wrong:
                    pov_fp += 1

    denom_all = 2 * anom_tp + anom_fp + anom_fn
    f1_all = (2.0 * anom_tp / denom_all) if denom_all > 0 else 0.0
    n_clean_all = sum(1 for p in preds if p["chapter_label"] == 0)
    clean_fpr = (anom_fp / n_clean_all) if n_clean_all > 0 else 0.0
    contig_fpr = (contig_fp / contig_tot) if contig_tot > 0 else 0.0
    pov_fpr = (pov_fp / pov_tot) if pov_tot > 0 else 0.0

    if has_any_prev:
        denom_prev = 2 * prev_tp + prev_fp + prev_fn
        f1_prev = (2.0 * prev_tp / denom_prev) if denom_prev > 0 else 0.0
    else:
        f1_prev = f1_all

    full_clean_fpr = 0.0
    if full_val_preds:
        f_tp = f_fp = f_fn = 0
        f_clean = 0
        for p in full_val_preds:
            yt = p["chapter_label"]
            if yt == 4:
                continue
            is_wrong, _, _ = _eval_single_pred(p, cfg)
            if yt in (1, 2, 3):
                if is_wrong:
                    f_tp += 1
                else:
                    f_fn += 1
            else:
                f_clean += 1
                if is_wrong:
                    f_fp += 1
        f_denom = 2 * f_tp + f_fp + f_fn
        f1_full = (2.0 * f_tp / f_denom) if f_denom > 0 else 0.0
        full_clean_fpr = (f_fp / f_clean) if f_clean > 0 else 0.0
        obj_f1 = 0.25 * f1_all + 0.45 * f1_prev + 0.30 * f1_full
    else:
        obj_f1 = 0.35 * f1_all + 0.65 * f1_prev

    m_all = {
        "binary_anomaly_f1": float(f1_all),
        "prev_binary_anomaly_f1": float(f1_prev),
        "clean_fpr": float(clean_fpr),
        "clean_contiguous_fpr": float(contig_fpr),
        "clean_pov_cutaway_fpr": float(pov_fpr),
    }
    return m_all, float(full_clean_fpr), float(obj_f1)


def polish_thresholds(
    preds: Sequence[Dict[str, Any]],
    start_cfg: Dict[str, Any],
    max_clean_fpr: float = 0.02,
    max_contig_fpr: float = 0.015,
    max_pov_fpr: float = 0.035,
    max_soup_threshold: float = 0.65,
    max_mid_splice_threshold: float = 0.85,
    max_foreign_threshold: float = 0.96,
    full_val_preds: Optional[Sequence[Dict[str, Any]]] = None,
    specs: Optional[Sequence[Tuple[str, List[float], bool]]] = None,
) -> Dict[str, Any]:
    """Coordinate-polish thresholds over dual (all + prev_tail) and optional Pass-2 full_val_preds."""
    if specs is None:
        upper_tail = [0.88, 0.90, 0.92, 0.94, 0.95, 0.96, 0.97, 0.98, 0.985, 0.988, 0.99, 0.992, 0.994, 0.995, 0.997, 0.998]
        style_grid = [-1.0, -0.25, -0.20, -0.15, -0.10, -0.05, 0.0, 0.05, 0.08, 0.10, 0.12, 0.15, 0.18, 0.20, 0.25, 0.30, 0.35, 0.40, 0.45, 0.50, 0.55, 0.60, 0.65, 0.70, 0.75]
        high_tail = [round(0.25 + 0.05 * i, 2) for i in range(14)] + [0.45, 0.55, 0.65, 0.75, 0.85] + upper_tail
        story_anom_tail = sorted(set(high_tail + [0.9985, 0.999, 0.9995, 1.0]))
        capped_wf_tail = sorted(set([v for v in high_tail if v <= max_foreign_threshold + 1e-9] + [float(max_foreign_threshold)]))
        capped_soup_tail = sorted(set([v for v in high_tail if v <= max_soup_threshold + 1e-9] + [float(max_soup_threshold)]))
        capped_ms_tail = sorted(set([v for v in high_tail if v <= max_mid_splice_threshold + 1e-9] + [float(max_mid_splice_threshold)]))
        corrob_grid = [0.50, 0.55, 0.60, 0.65, 0.70, 0.75]
        log_odds_grid = [2.5, 2.8, 3.0, 3.2, 3.5, 3.8, 4.0, 4.2, 4.5, 4.8, 5.0, 5.5, 6.0, 6.5, 7.0, 100.0]
        active_specs: Sequence[Tuple[str, List[float], bool]] = [
            ("foreign_chapter_prob_threshold", capped_wf_tail, True),
            ("foreign_log_odds_threshold", log_odds_grid, True),
            ("story_anomaly_prob_threshold", story_anom_tail, True),
            ("mid_splice_prob_threshold", capped_ms_tail, True),
            ("soup_prob_threshold", capped_soup_tail, True),
            ("soup_style_corroboration_max_match", corrob_grid, False),
            ("para_contam_threshold", [round(0.30 + 0.05 * i, 2) for i in range(13)] + upper_tail, True),
            ("cut_prob_threshold", [round(0.20 + 0.05 * i, 2) for i in range(15)] + upper_tail, True),
            ("style_cosine_threshold", style_grid, False),
            ("style_match_prob_threshold", style_grid, False),
            ("local_coherence_probe_min", [round(0.0 + 0.02 * i, 2) for i in range(11)], False),
        ]
    else:
        active_specs = specs

    cur = dict(start_cfg)
    for _round in range(2):
        for key, vals, upper_is_conserv in active_specs:
            candidates = sorted(set(vals + [cur[key]]))
            best_ok: Optional[Tuple[float, int, float, int, float, float, float, float, float]] = None
            best_fb: Optional[Tuple[float, float, float, float, float, float]] = None
            for v in candidates:
                trial = dict(cur)
                trial[key] = float(v)
                m_all, full_fpr, obj_f1 = _eval_dual_metrics(preds, trial, full_val_preds=full_val_preds)
                fpr_val = m_all["clean_fpr"]
                contig_fpr = m_all["clean_contiguous_fpr"]
                pov_fpr = m_all["clean_pov_cutaway_fpr"]
                all_ok = (
                    fpr_val <= max_clean_fpr
                    and contig_fpr <= max_contig_fpr
                    and pov_fpr <= max_pov_fpr
                    and (full_val_preds is None or full_fpr <= 0.025)
                )
                is_active = 1 if (trial["foreign_chapter_prob_threshold"] <= max_foreign_threshold + 1e-9 and trial["style_cosine_threshold"] >= -0.25) else 0
                if all_ok:
                    target_contig_bonus = 1 if contig_fpr <= 0.010 else 0
                    score = (
                        obj_f1 + (0.002 if is_active else 0.0),
                        is_active,
                        obj_f1,
                        target_contig_bonus,
                        -fpr_val,
                        -pov_fpr,
                        -contig_fpr,
                        -abs(float(v) - cur[key]),
                        float(v),
                    )
                    if best_ok is None or score > best_ok:
                        best_ok = score
                excess = (
                    max(0.0, fpr_val - max_clean_fpr)
                    + max(0.0, contig_fpr - max_contig_fpr)
                    + max(0.0, pov_fpr - max_pov_fpr)
                    + (max(0.0, full_fpr - 0.025) if full_val_preds is not None else 0.0)
                )
                conserv = float(v) if upper_is_conserv else -float(v)
                fb_score = (
                    -excess,
                    -max(fpr_val, contig_fpr, pov_fpr),
                    -fpr_val,
                    obj_f1,
                    conserv,
                    float(v),
                )
                if best_fb is None or fb_score > best_fb:
                    best_fb = fb_score
            if best_ok is not None:
                cur[key] = best_ok[8]
            elif best_fb is not None:
                cur[key] = best_fb[5]

        # Joint coupled tuple sweep for jointStyleForeignFailure.
        joint_candidates = [
            (0.99, 0.00, -1.00, 0.00),
            (0.98, 0.30, 0.25, 0.015),
            (0.97, 0.30, 0.25, 0.02),
            (0.96, 0.35, 0.30, 0.02),
            (0.96, 0.30, 0.25, 0.03),
            (0.95, 0.25, 0.25, 0.04),
            (0.94, 0.35, 0.30, 0.03),
            (0.94, 0.30, 0.15, 0.06),
            (0.93, 0.25, 0.20, 0.06),
            (0.92, 0.18, 0.35, 0.05),
            (0.90, 0.35, 0.30, 0.04),
            (0.90, 0.25, 0.35, 0.08),
            (0.88, 0.28, 0.35, 0.10),
            (0.85, 0.35, 0.30, 0.05),
            (0.85, 0.25, 0.25, 0.10),
            (0.82, 0.30, 0.25, 0.12),
            (0.80, 0.32, 0.25, 0.15),
            (0.75, 0.35, 0.20, 0.15),
        ]
        cur_tuple = (
            float(cur.get("joint_foreign_prob_threshold", 0.99)),
            float(cur.get("joint_foreign_max_style_match", 0.0)),
            float(cur.get("joint_foreign_max_style_cos", -1.0)),
            float(cur.get("joint_foreign_max_clean_prob", 0.0)),
        )
        if cur_tuple not in joint_candidates:
            joint_candidates.append(cur_tuple)
        best_j_ok: Optional[Tuple[Tuple[float, float, float, float], Tuple[float, float, float, float]]] = None
        best_j_fb: Optional[Tuple[Tuple[float, float, float], Tuple[float, float, float, float]]] = None
        for wf_j, sm_j, sc_j, cp0_j in joint_candidates:
            trial = dict(cur)
            trial["joint_foreign_prob_threshold"] = wf_j
            trial["joint_foreign_max_style_match"] = sm_j
            trial["joint_foreign_max_style_cos"] = sc_j
            trial["joint_foreign_max_clean_prob"] = cp0_j
            m_all, full_fpr, obj_f1 = _eval_dual_metrics(preds, trial, full_val_preds=full_val_preds)
            fpr_val = m_all["clean_fpr"]
            contig_fpr = m_all["clean_contiguous_fpr"]
            pov_fpr = m_all["clean_pov_cutaway_fpr"]
            all_ok = (
                fpr_val <= max_clean_fpr
                and contig_fpr <= max_contig_fpr
                and pov_fpr <= max_pov_fpr
                and (full_val_preds is None or full_fpr <= 0.025)
            )
            if all_ok:
                j_score = (obj_f1, -fpr_val, -pov_fpr, -contig_fpr)
                if best_j_ok is None or j_score > best_j_ok[0]:
                    best_j_ok = (j_score, (wf_j, sm_j, sc_j, cp0_j))
            excess = (
                max(0.0, fpr_val - max_clean_fpr)
                + max(0.0, contig_fpr - max_contig_fpr)
                + max(0.0, pov_fpr - max_pov_fpr)
                + (max(0.0, full_fpr - 0.025) if full_val_preds is not None else 0.0)
            )
            j_fb = (-excess, -fpr_val, obj_f1)
            if best_j_fb is None or j_fb > best_j_fb[0]:
                best_j_fb = (j_fb, (wf_j, sm_j, sc_j, cp0_j))
        chosen_j = best_j_ok[1] if best_j_ok is not None else (best_j_fb[1] if best_j_fb is not None else cur_tuple)
        cur["joint_foreign_prob_threshold"] = chosen_j[0]
        cur["joint_foreign_max_style_match"] = chosen_j[1]
        cur["joint_foreign_max_style_cos"] = chosen_j[2]
        cur["joint_foreign_max_clean_prob"] = chosen_j[3]
    return cur


def compute_archetype_diagnostics(
    preds: Sequence[Dict[str, Any]],
    thresholds: Dict[str, Any],
) -> Dict[str, Dict[str, float]]:
    """Compute per-archetype trigger/recall rates under exact Kotlin validator decision rule."""
    counts: Dict[str, List[int]] = {}
    for p in preds:
        is_wrong, _, _ = _eval_single_pred(p, thresholds)
        arch = str(p.get("archetype", "UNKNOWN"))
        c = counts.setdefault(arch, [0, 0])
        c[0] += 1
        c[1] += int(is_wrong)

    return {
        arch: {"total": int(tot), "triggered": int(trig), "rate": float(trig / tot) if tot > 0 else 0.0}
        for arch, (tot, trig) in sorted(counts.items())
    }


def _select_stratified_indices(records: Sequence[Dict[str, Any]], max_n: int) -> List[int]:
    """Deterministically select balanced indices spanning every archetype."""
    if max_n <= 0 or max_n >= len(records):
        return list(range(len(records)))
    by_arch: Dict[str, List[int]] = {}
    for i, r in enumerate(records):
        by_arch.setdefault(str(r["archetype"]), []).append(i)
    n_tot = len(records)
    chosen: List[int] = []
    for arch in sorted(by_arch.keys()):
        bucket = by_arch[arch]
        q = max(1, min(len(bucket), int(round(max_n * (len(bucket) / float(n_tot))))))
        if q == len(bucket):
            chosen.extend(bucket)
        elif q == 1:
            chosen.append(bucket[0])
        else:
            idxs = [bucket[int(round(k * (len(bucket) - 1) / (q - 1)))] for k in range(q)]
            chosen.extend(idxs)
    chosen = sorted(set(chosen))
    return chosen


def _load_or_collect_cached(
    cache_path: Optional[Path],
    cache_key: str,
    onnx_path: Path,
    records: Sequence[Dict[str, Any]],
    tokenizer: V9Tokenizer,
    seq_len: int,
    max_paras: int,
    ort_workers: int,
    adaptive_full_seq_len: Optional[int],
    retry_thresholds: Optional[Dict[str, Any]],
    mem_dim: int,
) -> List[Dict[str, Any]]:
    st = onnx_path.stat()
    fingerprint = (
        onnx_path.name,
        int(st.st_size),
        int(st.st_mtime_ns),
        int(seq_len),
        int(max_paras),
        "next_head_none_v2",
        int(TOKENS_PER_ADAPTIVE_SLOT),
        int(TOKENS_PER_ADAPTIVE_SLOT_OMNIBUS),
        int(OMNIBUS_RAW_BODY_TOKEN_THRESHOLD),
        int(adaptive_full_seq_len) if adaptive_full_seq_len is not None else None,
        tuple((k, retry_thresholds[k]) for k in sorted(retry_thresholds)) if retry_thresholds else None,
        len(records),
        records[0]["sample_id"] if records else "",
        records[-1]["sample_id"] if records else "",
    )
    cache_db: Dict[str, Any] = {}
    if cache_path is not None and cache_path.is_file():
        try:
            with cache_path.open("rb") as f:
                loaded = pickle.load(f)
            if isinstance(loaded, dict):
                cache_db = loaded
        except Exception:
            cache_db = {}
    entry = cache_db.get(cache_key)
    if isinstance(entry, dict) and entry.get("fingerprint") == fingerprint:
        print(f"[CACHE HIT] {cache_key} ({len(entry['preds'])} preds) from {cache_path}", flush=True)
        return entry["preds"]

    preds = collect_ort_predictions(
        onnx_path=onnx_path,
        val_records=records,
        tokenizer=tokenizer,
        seq_len=seq_len,
        max_paras=max_paras,
        ort_workers=ort_workers,
        adaptive_full_seq_len=adaptive_full_seq_len,
        retry_thresholds=retry_thresholds,
        mem_dim=mem_dim,
    )
    if cache_path is not None:
        cache_path.parent.mkdir(parents=True, exist_ok=True)
        cache_db[cache_key] = {"fingerprint": fingerprint, "preds": preds}
        tmp = cache_path.with_suffix(cache_path.suffix + ".tmp")
        with tmp.open("wb") as f:
            pickle.dump(cache_db, f, protocol=pickle.HIGHEST_PROTOCOL)
        tmp.replace(cache_path)
    return preds


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Export FP32/INT8 ONNX and calibrate V9ModelThresholds on val.jsonl.")
    parser.add_argument("--checkpoint", type=Path, required=True)
    parser.add_argument("--val-path", type=Path, default=DEFAULT_VAL_PATH)
    parser.add_argument(
        "--audit-manifest",
        type=Path,
        default=DEFAULT_AUDIT_MANIFEST_PATH,
        help="Path to audit_manifest.jsonl enforcing 100%% PASS verdict coverage on val book_ids (skipped under --dry-run).",
    )
    parser.add_argument(
        "--full-chapter-val-path",
        type=Path,
        default=DEFAULT_FULL_CHAPTER_VAL_PATH,
        help="Optional full-chapter val JSONL evaluated when present (or required if explicitly overridden).",
    )
    parser.add_argument("--out-dir", type=Path, default=None)
    parser.add_argument("--fp32-out", type=Path, default=None)
    parser.add_argument("--int8-out", type=Path, default=None)
    parser.add_argument("--config-out", type=Path, default=None)
    parser.add_argument("--preds-cache", type=Path, default=None, help="Optional .pkl path caching ORT val predictions.")
    parser.add_argument("--fp32-check-samples", type=int, default=600, help="Stratified subset size for FP32 vs INT8 parity (0 = full).")
    parser.add_argument("--ort-workers", type=int, default=4, help="Parallel book-sharded ONNX Runtime worker processes.")
    parser.add_argument("--device", choices=("cpu",), default="cpu")
    parser.add_argument("--seq-len", type=int, default=1280)
    parser.add_argument("--full-seq-len", type=int, default=2048)
    parser.add_argument("--max-paras", type=int, default=96)
    parser.add_argument("--max-clean-fpr", type=float, default=0.02)
    parser.add_argument("--max-contig-fpr", type=float, default=0.015)
    parser.add_argument("--max-pov-fpr", type=float, default=0.035)
    parser.add_argument("--max-soup-threshold", type=float, default=0.65, help="Upper cap on calibrated soup_prob_threshold.")
    parser.add_argument("--max-mid-splice-threshold", type=float, default=0.85, help="Upper cap on calibrated mid_splice_prob_threshold.")
    parser.add_argument("--max-foreign-threshold", type=float, default=0.96, help="Upper cap on calibrated foreign_chapter_prob_threshold.")
    parser.add_argument("--max-quant-f1-drop", type=float, default=0.005)
    parser.add_argument("--val-max-samples", type=int, default=0)
    parser.add_argument("--full-val-max-samples", type=int, default=0, help="Optional stratified cap on full_chapter_val samples (0 = full).")
    parser.add_argument("--skip-export", action="store_true", help="Reuse existing FP32/INT8 ONNX files in --out-dir.")
    parser.add_argument("--skip-wf-noctx", action="store_true", help="Skip the uncached wf_noctx_val diagnostic pass.")
    parser.add_argument("--exclude-probe-layers", action="store_true", help="Keep layers 9..11 in FP32 during selective INT8 quantization.")
    parser.add_argument(
        "--exclude-last-n-layers",
        type=int,
        default=1,
        choices=(0, 1, 2, 3),
        help="Keep the top N transformer layers (from layer 11 downward) in FP32 during INT8 quantization (default 1 = /layers.11/).",
    )
    parser.add_argument("--dry-run", action="store_true")
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> None:
    args = parse_args(argv)
    out_dir = args.out_dir if args.out_dir is not None else (args.checkpoint.parent / "calibrated")
    out_dir.mkdir(parents=True, exist_ok=True)
    fp32_out = args.fp32_out if args.fp32_out is not None else (out_dir / "novel_guard_fp32.onnx")
    int8_out = args.int8_out if args.int8_out is not None else (out_dir / "model_quantized.onnx")
    config_out = args.config_out if args.config_out is not None else (out_dir / "config.json")

    t0 = time.perf_counter()
    model = load_model_from_checkpoint(args.checkpoint)
    assert model.config.mem_dim == 384, (
        f"Kotlin V9BookMemorySnapshot requires mem_dim=384, got {model.config.mem_dim}"
    )
    mem_dim = model.config.mem_dim
    tokenizer = get_default_tokenizer()
    val_records = load_jsonl_records(args.val_path, model.config, max_samples=args.val_max_samples, split_name="val")
    if args.audit_manifest is not None:
        if args.dry_run:
            print(f"[DRY-RUN] Skipping --audit-manifest strict admission lock ({args.audit_manifest}).", flush=True)
        else:
            audited_books = verify_audit_manifest(args.audit_manifest, [], val_records)
            print(
                f"[AUDIT] Verified 100% PASS admission lock for {len(audited_books)} val book_ids from {args.audit_manifest}",
                flush=True,
            )

    full_val_records: Optional[List[Dict[str, Any]]] = None
    if args.full_chapter_val_path is not None:
        if args.full_chapter_val_path.is_file():
            full_val_records = load_jsonl_records(
                args.full_chapter_val_path,
                model.config,
                max_samples=args.val_max_samples,
                split_name="full_chapter_val",
            )
            if args.full_val_max_samples > 0 and args.full_val_max_samples < len(full_val_records):
                sel_idx = _select_stratified_indices(full_val_records, args.full_val_max_samples)
                full_val_records = [full_val_records[i] for i in sel_idx]
        elif args.full_chapter_val_path.resolve() != DEFAULT_FULL_CHAPTER_VAL_PATH.resolve():
            raise FileNotFoundError(
                f"Missing explicitly provided --full-chapter-val-path: {args.full_chapter_val_path}"
            )

    if not (args.skip_export and fp32_out.is_file() and int8_out.is_file()):
        export_fp32_onnx(model, fp32_out, opset_version=17)
        n_layers = int(model.config.num_hidden_layers)
        n_excl = max(int(args.exclude_last_n_layers), 3 if args.exclude_probe_layers else 0)
        exclude_prefs = tuple(f"/layers.{n_layers - k}/" for k in range(min(n_excl, n_layers), 0, -1))
        print(f"[QUANT] n_layers={n_layers} exclude_layer_prefixes={exclude_prefs}", flush=True)
        quantize_int8_onnx(fp32_out, int8_out, per_channel=True, exclude_layer_prefixes=exclude_prefs)
    else:
        print(f"[SKIP-EXPORT] Reusing existing ONNX files: {fp32_out} & {int8_out}", flush=True)

    # Verify PyTorch vs ONNX FP32 exact parity on real val[0]
    s0 = val_records[0]
    zero_s = np.zeros((1, 8, mem_dim), dtype=np.float32)
    zero_p = np.zeros((1, 16, mem_dim), dtype=np.float32)
    ort_in0, _, _ = _pack_ort_inputs(
        tokenizer,
        s0.get("prev_tail") or None,
        s0["paragraphs"],
        s0.get("next_head") or None,
        args.seq_len,
        args.max_paras,
        zero_s,
        zero_p,
    )
    with torch.no_grad():
        pt_outs = [
            t.numpy()
            for t in model(*(torch.from_numpy(ort_in0[k]) for k in ONNX_INPUT_NAMES))
        ]
    sess_fp32_check = ort.InferenceSession(str(fp32_out), providers=["CPUExecutionProvider"])
    fp32_outs0 = sess_fp32_check.run(list(ONNX_OUTPUT_NAMES), ort_in0)
    max_pt_fp32_diff = max(float(np.max(np.abs(a - b))) for a, b in zip(pt_outs, fp32_outs0))
    if max_pt_fp32_diff >= 1e-4:
        raise AssertionError(f"PyTorch vs ONNX FP32 parity failed: max_abs={max_pt_fp32_diff:.6f} >= 1e-4")

    int8_preds = _load_or_collect_cached(
        cache_path=args.preds_cache,
        cache_key="val_int8",
        onnx_path=int8_out,
        records=val_records,
        tokenizer=tokenizer,
        seq_len=args.seq_len,
        max_paras=args.max_paras,
        ort_workers=args.ort_workers,
        adaptive_full_seq_len=None,
        retry_thresholds=None,
        mem_dim=mem_dim,
    )

    fp32_idx = _select_stratified_indices(val_records, args.fp32_check_samples)
    fp32_records = [val_records[i] for i in fp32_idx]
    fp32_preds = _load_or_collect_cached(
        cache_path=args.preds_cache,
        cache_key=f"val_fp32_{len(fp32_records)}",
        onnx_path=fp32_out,
        records=fp32_records,
        tokenizer=tokenizer,
        seq_len=args.seq_len,
        max_paras=args.max_paras,
        ort_workers=args.ort_workers,
        adaptive_full_seq_len=None,
        retry_thresholds=None,
        mem_dim=mem_dim,
    )
    int8_sub_preds = [int8_preds[i] for i in fp32_idx]

    thresholds, fpr_ok = calibrate_thresholds(
        int8_preds,
        max_clean_fpr=args.max_clean_fpr,
        max_contig_fpr=args.max_contig_fpr,
        max_pov_fpr=args.max_pov_fpr,
        fast_seq_len=args.seq_len,
        full_seq_len=args.full_seq_len,
        max_paras=args.max_paras,
        max_soup_threshold=args.max_soup_threshold,
        max_mid_splice_threshold=args.max_mid_splice_threshold,
        max_foreign_threshold=args.max_foreign_threshold,
    )

    full_chapter_val_summary: Optional[Dict[str, Any]] = None
    full_int8_preds: Optional[List[Dict[str, Any]]] = None
    full_fp32_preds: Optional[List[Dict[str, Any]]] = None
    full_fp32_idx: List[int] = []
    full_fp32_records: List[Dict[str, Any]] = []
    if full_val_records is not None:
        full_int8_preds = _load_or_collect_cached(
            cache_path=args.preds_cache,
            cache_key="val_full_int8",
            onnx_path=int8_out,
            records=full_val_records,
            tokenizer=tokenizer,
            seq_len=args.seq_len,
            max_paras=args.max_paras,
            ort_workers=args.ort_workers,
            adaptive_full_seq_len=args.full_seq_len,
            retry_thresholds=thresholds,
            mem_dim=mem_dim,
        )
        full_fp32_idx = _select_stratified_indices(full_val_records, args.fp32_check_samples)
        full_fp32_records = [full_val_records[i] for i in full_fp32_idx]
        full_fp32_preds = _load_or_collect_cached(
            cache_path=args.preds_cache,
            cache_key=f"val_full_fp32_{len(full_fp32_records)}",
            onnx_path=fp32_out,
            records=full_fp32_records,
            tokenizer=tokenizer,
            seq_len=args.seq_len,
            max_paras=args.max_paras,
            ort_workers=args.ort_workers,
            adaptive_full_seq_len=args.full_seq_len,
            retry_thresholds=thresholds,
            mem_dim=mem_dim,
        )
        # Pass-2 coordinate polish jointly considering full_val_preds alongside all + prev_tail subsets.
        thresholds = polish_thresholds(
            int8_preds,
            thresholds,
            max_clean_fpr=args.max_clean_fpr,
            max_contig_fpr=args.max_contig_fpr,
            max_pov_fpr=args.max_pov_fpr,
            max_soup_threshold=args.max_soup_threshold,
            max_mid_splice_threshold=args.max_mid_splice_threshold,
            max_foreign_threshold=args.max_foreign_threshold,
            full_val_preds=full_int8_preds,
        )

    # Zero-memory Cold-Start calibration on prev_tail-present val records with anchors stripped.
    cold_source = (list(full_val_records) if full_val_records else []) + list(val_records)
    cold_seen_ids: set[str] = set()
    cold_clean_pool: List[Dict[str, Any]] = []
    cold_wf_pool: List[Dict[str, Any]] = []
    for r in cold_source:
        sid = str(r["sample_id"])
        if sid in cold_seen_ids or not bool(r.get("prev_tail")):
            continue
        cold_seen_ids.add(sid)
        lbl = int(r["chapter_label"])
        if lbl == 0:
            cold_clean_pool.append({**r, "anchor_texts": []})
        elif lbl == 1:
            cold_wf_pool.append({**r, "anchor_texts": []})

    def _evenly_cold(pool: List[Dict[str, Any]], cap: int = 200) -> List[Dict[str, Any]]:
        if len(pool) <= cap:
            return pool
        return [pool[int(round(i * (len(pool) - 1) / max(1, cap - 1)))] for i in range(cap)]

    cold_clean = _evenly_cold(cold_clean_pool, 200)
    cold_wf = _evenly_cold(cold_wf_pool, 200)
    cold_start_summary: Optional[Dict[str, Any]] = None
    if cold_clean and cold_wf:
        cold_records = cold_clean + cold_wf
        cold_preds = _load_or_collect_cached(
            cache_path=args.preds_cache,
            cache_key="val_cold_start_int8",
            onnx_path=int8_out,
            records=cold_records,
            tokenizer=tokenizer,
            seq_len=args.seq_len,
            max_paras=args.max_paras,
            ort_workers=args.ort_workers,
            adaptive_full_seq_len=args.full_seq_len,
            retry_thresholds=thresholds,
            mem_dim=mem_dim,
        )
        def _score_cold_trial(trial: Dict[str, Any]) -> Tuple[float, float]:
            cm = evaluate_validator_rule(cold_preds, trial, compute_auc=False)
            arch_diag = compute_archetype_diagnostics(cold_preds, trial)
            wf_trig = sum(
                arch_diag.get(a, {}).get("triggered", 0)
                for a in ("WHOLE_FOREIGN_CROSS_GENRE", "WHOLE_FOREIGN_SAME_GENRE", "WHOLE_FOREIGN_SAME_AUTHOR")
            )
            wf_tot = sum(
                arch_diag.get(a, {}).get("total", 0)
                for a in ("WHOLE_FOREIGN_CROSS_GENRE", "WHOLE_FOREIGN_SAME_GENRE", "WHOLE_FOREIGN_SAME_AUTHOR")
            )
            wf_rec = float(wf_trig / wf_tot) if wf_tot > 0 else 0.0
            return wf_rec, float(cm["clean_fpr"])

        def _sweep_wf_cp0_rl(fixed_c_lo: float) -> Tuple[float, float, float]:
            best_ok: Optional[Tuple[Tuple[float, float, float, float], Tuple[float, float, float]]] = None
            best_fb: Optional[Tuple[Tuple[float, float, float], Tuple[float, float, float]]] = None
            for rl_min in (0.0, 0.05, 0.08, 0.115):
                for c_wf in (0.45, 0.55, 0.65, 0.75, 0.80, 0.85, 0.90, 0.92, 0.94, 0.96, 0.98, 0.99):
                    for c_cp0 in (0.005, 0.01, 0.02, 0.03, 0.05, 0.08, 0.10, 0.15, 0.20, 0.25):
                        trial = dict(thresholds)
                        trial["cold_start_local_probe_min"] = float(rl_min)
                        trial["cold_start_foreign_prob_threshold"] = float(c_wf)
                        trial["cold_start_max_clean_prob"] = float(c_cp0)
                        trial["cold_start_foreign_log_odds_threshold"] = float(fixed_c_lo)
                        wf_rec, c_fpr = _score_cold_trial(trial)
                        if c_fpr <= 0.020:
                            score = (wf_rec, -c_fpr, float(c_wf), -float(rl_min))
                            if best_ok is None or score > best_ok[0]:
                                best_ok = (score, (float(c_wf), float(c_cp0), float(rl_min)))
                        fb = (-c_fpr, wf_rec, float(c_wf))
                        if best_fb is None or fb > best_fb[0]:
                            best_fb = (fb, (float(c_wf), float(c_cp0), float(rl_min)))
            return best_ok[1] if best_ok is not None else best_fb[1]

        def _sweep_c_lo(c_wf: float, c_cp0: float, rl_min: float) -> float:
            best_ok: Optional[Tuple[Tuple[float, float, float], float]] = None
            best_fb: Optional[Tuple[Tuple[float, float, float], float]] = None
            for c_lo in (1.5, 2.0, 2.5, 2.8, 3.0, 3.2, 3.5, 3.8, 4.0, 4.5, 5.0, 6.0, 100.0):
                trial = dict(thresholds)
                trial["cold_start_foreign_prob_threshold"] = float(c_wf)
                trial["cold_start_max_clean_prob"] = float(c_cp0)
                trial["cold_start_local_probe_min"] = float(rl_min)
                trial["cold_start_foreign_log_odds_threshold"] = float(c_lo)
                wf_rec, c_fpr = _score_cold_trial(trial)
                if c_fpr <= 0.020:
                    sc = (wf_rec, -c_fpr, float(c_lo))
                    if best_ok is None or sc > best_ok[0]:
                        best_ok = (sc, float(c_lo))
                fb = (-c_fpr, wf_rec, float(c_lo))
                if best_fb is None or fb > best_fb[0]:
                    best_fb = (fb, float(c_lo))
            return best_ok[1] if best_ok is not None else best_fb[1]

        # Seed A: wf/cp0/rl_min first, then c_lo; Seed B: c_lo first, then wf/cp0/rl_min + refine c_lo.
        a_wf, a_cp0, a_rl = _sweep_wf_cp0_rl(100.0)
        a_lo = _sweep_c_lo(a_wf, a_cp0, a_rl)
        seed_lo = _sweep_c_lo(0.99, 0.0, 0.0)
        b_wf, b_cp0, b_rl = _sweep_wf_cp0_rl(seed_lo)
        b_lo = _sweep_c_lo(b_wf, b_cp0, b_rl)

        best_cold_pair: Optional[Tuple[Tuple[int, float, float, float, float], Tuple[float, float, float, float]]] = None
        for cand_cold in ((a_wf, a_cp0, a_rl, a_lo), (b_wf, b_cp0, b_rl, b_lo)):
            trial = dict(thresholds)
            trial["cold_start_foreign_prob_threshold"] = cand_cold[0]
            trial["cold_start_max_clean_prob"] = cand_cold[1]
            trial["cold_start_local_probe_min"] = cand_cold[2]
            trial["cold_start_foreign_log_odds_threshold"] = cand_cold[3]
            wf_rec, c_fpr = _score_cold_trial(trial)
            key = (1 if c_fpr <= 0.020 else 0, wf_rec if c_fpr <= 0.020 else -c_fpr, -c_fpr, cand_cold[0], cand_cold[3])
            if best_cold_pair is None or key > best_cold_pair[0]:
                best_cold_pair = (key, cand_cold)
        assert best_cold_pair is not None
        chosen_cold = best_cold_pair[1]
        thresholds["cold_start_foreign_prob_threshold"] = chosen_cold[0]
        thresholds["cold_start_max_clean_prob"] = chosen_cold[1]
        thresholds["cold_start_local_probe_min"] = chosen_cold[2]
        thresholds["cold_start_foreign_log_odds_threshold"] = chosen_cold[3]
        cold_eval_m = evaluate_validator_rule(cold_preds, thresholds, compute_auc=False)
        cold_start_summary = {
            "clean_samples": len(cold_clean),
            "wf_samples": len(cold_wf),
            "clean_fpr": float(cold_eval_m["clean_fpr"]),
            "binary_anomaly_f1": float(cold_eval_m["binary_anomaly_f1"]),
            "per_archetype_recall": compute_archetype_diagnostics(cold_preds, thresholds),
        }

    fp32_metrics = evaluate_validator_rule(fp32_preds, thresholds)
    int8_sub_metrics = evaluate_validator_rule(int8_sub_preds, thresholds)
    int8_metrics = evaluate_validator_rule(int8_preds, thresholds)

    pooled_fpr_ok = int8_metrics["clean_fpr"] <= args.max_clean_fpr
    per_archetype_fpr_ok = (
        int8_metrics["clean_contiguous_fpr"] <= args.max_contig_fpr
        and int8_metrics["clean_pov_cutaway_fpr"] <= args.max_pov_fpr
    )
    fpr_ok = bool(pooled_fpr_ok and per_archetype_fpr_ok)
    binary_f1_drop = fp32_metrics["binary_anomaly_f1"] - int8_sub_metrics["binary_anomaly_f1"]
    macro_f1_drop = fp32_metrics["chapter_macro_f1"] - int8_sub_metrics["chapter_macro_f1"]
    quant_ok = (binary_f1_drop < args.max_quant_f1_drop) and (macro_f1_drop < args.max_quant_f1_drop)

    if full_val_records is not None and full_int8_preds is not None and full_fp32_preds is not None:
        full_fp32_metrics = evaluate_validator_rule(full_fp32_preds, thresholds)
        full_int8_sub_metrics = evaluate_validator_rule([full_int8_preds[i] for i in full_fp32_idx], thresholds)
        full_int8_metrics = evaluate_validator_rule(full_int8_preds, thresholds)
        full_chapter_val_summary = {
            "val_samples": len(full_val_records),
            "fp32_eval_samples": len(full_fp32_records),
            "fp32": full_fp32_metrics,
            "int8": full_int8_metrics,
            "per_archetype_recall": compute_archetype_diagnostics(full_int8_preds, thresholds),
            "binary_f1_drop": float(
                full_fp32_metrics["binary_anomaly_f1"] - full_int8_sub_metrics["binary_anomaly_f1"]
            ),
            "macro_f1_drop": float(
                full_fp32_metrics["chapter_macro_f1"] - full_int8_sub_metrics["chapter_macro_f1"]
            ),
        }

    # Diagnostic summary on prev_tail-present subset of val (matches sequential reading).
    prev_idx = [i for i, r in enumerate(val_records) if bool(r.get("prev_tail"))]
    prev_preds = [int8_preds[i] for i in prev_idx]
    prev_only_val_summary = (
        {
            "samples": len(prev_preds),
            "int8": evaluate_validator_rule(prev_preds, thresholds),
            "per_archetype_recall": compute_archetype_diagnostics(prev_preds, thresholds),
        }
        if prev_preds
        else None
    )

    calibration_metrics: Dict[str, Any] = {
        "val_samples": len(val_records),
        "fp32_eval_samples": len(fp32_records),
        "pt_vs_fp32_max_abs": max_pt_fp32_diff,
        "fpr_constraint_satisfied": bool(fpr_ok and pooled_fpr_ok and per_archetype_fpr_ok),
        "per_archetype_fpr_satisfied": bool(per_archetype_fpr_ok),
        "quant_f1_drop_satisfied": quant_ok,
        "binary_f1_drop": float(binary_f1_drop),
        "macro_f1_drop": float(macro_f1_drop),
        "fp32": fp32_metrics,
        "int8": int8_metrics,
        "per_archetype_recall": compute_archetype_diagnostics(int8_preds, thresholds),
    }
    if full_chapter_val_summary is not None:
        calibration_metrics["full_chapter_val"] = full_chapter_val_summary
    if prev_only_val_summary is not None:
        calibration_metrics["prev_tail_present_val"] = prev_only_val_summary
    if cold_start_summary is not None:
        calibration_metrics["cold_start_val"] = cold_start_summary

    # Stripped-context INT8 sanity evaluation (pure memory WHOLE_FOREIGN_* vs CLEAN)
    clean_pool = [r for r in val_records if int(r["chapter_label"]) == 0]
    wf_pool = [r for r in val_records if str(r["archetype"]).startswith("WHOLE_FOREIGN_")]
    if not args.skip_wf_noctx and clean_pool and wf_pool:
        def _evenly(pool: List[Dict[str, Any]], k: int = 250) -> List[Dict[str, Any]]:
            if len(pool) <= k:
                sub = pool
            else:
                sub = [pool[int(round(i * (len(pool) - 1) / max(1, k - 1)))] for i in range(k)]
            return [{**r, "prev_tail": "", "next_head": ""} for r in sub]

        noctx_slice = _evenly(clean_pool, 250) + _evenly(wf_pool, 250)
        noctx_preds = collect_ort_predictions(
            int8_out,
            noctx_slice,
            tokenizer,
            seq_len=args.seq_len,
            max_paras=args.max_paras,
            ort_workers=args.ort_workers,
            mem_dim=mem_dim,
        )
        noctx_y = [1 if p["chapter_label"] == 1 else 0 for p in noctx_preds]
        noctx_anom = [1.0 - float(p["chapter_probs"][0]) for p in noctx_preds]
        noctx_sm_y = [1 if p["chapter_label"] == 1 else 0 for p in noctx_preds if p["has_anchors"] and p["archetype"] != "WHOLE_FOREIGN_SAME_AUTHOR"]
        noctx_sm_s = [-float(p["style_match_prob"]) for p in noctx_preds if p["has_anchors"] and p["archetype"] != "WHOLE_FOREIGN_SAME_AUTHOR"]
        noctx_metrics = evaluate_validator_rule(noctx_preds, thresholds)
        calibration_metrics["wf_noctx_val"] = {
            "samples": len(noctx_preds),
            "anom_prob_auc": _safe_auc(noctx_y, noctx_anom),
            "style_match_auc": _safe_auc(noctx_sm_y, noctx_sm_s),
            "clean_fpr": float(noctx_metrics["clean_fpr"]),
            "binary_anomaly_f1": float(noctx_metrics["binary_anomaly_f1"]),
            "per_archetype_recall": compute_archetype_diagnostics(noctx_preds, thresholds),
        }

    config_payload = {
        "model_type": "novel_guard_v9",
        "schema_version": 1,
        "thresholds": thresholds,
        "calibration_metrics": calibration_metrics,
    }
    config_out.parent.mkdir(parents=True, exist_ok=True)
    config_out.write_text(json.dumps(config_payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    summary = {
        "checkpoint": str(args.checkpoint),
        "fp32_onnx": str(fp32_out),
        "int8_onnx": str(int8_out),
        "config_json": str(config_out),
        "elapsed_sec": round(time.perf_counter() - t0, 2),
        **config_payload["calibration_metrics"],
        "thresholds": thresholds,
    }
    print(json.dumps(summary, indent=2, ensure_ascii=False), flush=True)

    if not args.dry_run:
        if int8_metrics["clean_fpr"] > args.max_clean_fpr:
            raise ValueError(
                f"Calibration clean FPR {int8_metrics['clean_fpr']:.4f} exceeded max_clean_fpr={args.max_clean_fpr}"
            )
        if int8_metrics["clean_contiguous_fpr"] > args.max_contig_fpr:
            raise ValueError(
                f"Calibration CLEAN_CONTIGUOUS FPR {int8_metrics['clean_contiguous_fpr']:.4f} "
                f"exceeded max_contig_fpr={args.max_contig_fpr}"
            )
        if int8_metrics["clean_pov_cutaway_fpr"] > args.max_pov_fpr:
            raise ValueError(
                f"Calibration CLEAN_POV_CUTAWAY FPR {int8_metrics['clean_pov_cutaway_fpr']:.4f} "
                f"exceeded max_pov_fpr={args.max_pov_fpr}"
            )
        if not quant_ok:
            raise ValueError(
                f"INT8 vs FP32 F1 drop exceeded {args.max_quant_f1_drop:.4f}: "
                f"binary_drop={binary_f1_drop:.4f}, macro_drop={macro_f1_drop:.4f}"
            )
        if full_chapter_val_summary is not None:
            full_clean_fpr = float(full_chapter_val_summary["int8"]["clean_fpr"])
            if full_clean_fpr > 0.035:
                raise ValueError(
                    f"Full-chapter val INT8 clean FPR {full_clean_fpr:.4f} exceeded max 0.0350"
                )


if __name__ == "__main__":
    main()
