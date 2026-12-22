#!/usr/bin/env python3
"""Unified A100 Exact-FP32 + Real-INT8 Parity-Gated Stage F1 -> F2 -> G Supervisor for Colab v10g4.

Runs on the warm NVIDIA A100-SXM4-80GB:
  - Phase F1: Verify existing FP32/INT8 ONNX, run parity self-test (<1e-4), calibrate V9ModelThresholds
              using full 4,800 val + val_full_chapter on A100 FP32 + real CPU ORT INT8 (600 val + 400 full),
              enforce pooled/per-archetype FPR & quant F1 drop < 0.005, emit calibrated/config.json.
  - Phase F2: Evaluate Blind-1000-v2, Complete-202, WildNoise-Stress (+ WildNoise-Base-100 delta) on A100
              FP32 + 300-sample real CPU ORT INT8 audit slice, emit blind_eval/v10_blind_eval_report.{json,md}.
  - Phase G:  Run all 4 real-world tracks (63 App bookshelf + live anomalies, 1,075 quarantined pirate books,
              Val-236 + Complete-150 marathon, 19-site 300-book wild raw crawl) on A100 FP32 + 100% real
              CPU ORT INT8 on Track 1b live anomalies & clean_long_80 + 240-chapter stratified audit slice,
              emit blind_eval/v10_real_world_challenge_report.{json,md}.
  - Mirrors every deliverable atomically to Google Drive (/content/drive/MyDrive/reader_v10_cloud/).
"""

from __future__ import annotations

import importlib.util
import json
import os
from pathlib import Path
import shutil
import sys
import time
import traceback
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np
import onnx

READER = Path("/content/reader")
DRIVE = Path("/content/drive/MyDrive/reader_v10_cloud")
if str(READER) not in sys.path:
    sys.path.insert(0, str(READER))

LOG = READER / "ml/data_cache_v10/colab_stage_f.log"
FAIL_STAMP = Path("/content/stage_f_failed.stamp")
F1_STAMP = Path("/content/f1_a100_done.stamp")
F2_STAMP = Path("/content/f2_a100_done.stamp")
G_STAMP = Path("/content/g_a100_done.stamp")

CKPT_PATH = READER / "ml/checkpoints/v10_student_stage2c/stage2_best.pt"
CAL_DIR = READER / "ml/checkpoints/v10_student/calibrated"
FP32_ONNX = CAL_DIR / "novel_guard_fp32.onnx"
INT8_ONNX = CAL_DIR / "model_quantized.onnx"
CONFIG_JSON = CAL_DIR / "config.json"
BLIND_DIR = READER / "ml/checkpoints/v10_student/blind_eval"
VAL_PATH = READER / "ml/data_cache_v10/val.jsonl"
FULL_VAL_PATH = READER / "ml/data_cache_v10/val_full_chapter.jsonl"
AUDIT_MANIFEST = READER / "ml/data_cache_v10/audit_manifest.jsonl"
BLIND_1000_PATH = READER / "ml/data_cache/blind_1000_v2/corpus_blind_1000_v2_clean.json"
COMPLETE_202_PATH = READER / "ml/data_cache/blind_1000_v2/corpus_complete_v2_all_clean.jsonl"

SEQ_LEN = 1280
FULL_SEQ_LEN = 2048
MAX_PARAS = 96
ORT_WORKERS = min(12, os.cpu_count() or 8)

from ml.eval import fast_a100_eval_engine as eng  # noqa: E402
from ml.eval import v10_eval_all_blind_suites as blind_mod  # noqa: E402
from ml.model.export_onnx import export_fp32_onnx, quantize_int8_onnx  # noqa: E402
from ml.model.tokenizer import get_default_tokenizer  # noqa: E402
from ml.train import calibrate as cal_mod  # noqa: E402
from ml.train.train_student import load_jsonl_records, verify_audit_manifest  # noqa: E402


def log(msg: str) -> None:
    ts = time.strftime("%Y-%m-%d %H:%M:%S", time.gmtime())
    line = f"[{ts}Z] {msg}\n"
    LOG.parent.mkdir(parents=True, exist_ok=True)
    with LOG.open("a", encoding="utf-8") as f:
        f.write(line)
        f.flush()
    print(line, end="", flush=True)


def mirror(src_path: Path, dst_rel: str) -> None:
    if not DRIVE.is_dir() or not src_path.exists():
        log(f"[DRIVE-MIRROR] SKIP {src_path} -> {dst_rel}")
        return
    dst = DRIVE / dst_rel
    dst.parent.mkdir(parents=True, exist_ok=True)
    tmp = dst.with_name(dst.name + ".tmp")
    shutil.copy2(src_path, tmp)
    os.replace(tmp, dst)
    log(f"[DRIVE-MIRROR] {src_path.name} -> {dst_rel} ({dst.stat().st_size} bytes)")


def _ensure_onnx_files(exclude_last_n_layers: int = 2) -> None:
    ok = False
    if FP32_ONNX.is_file() and INT8_ONNX.is_file():
        try:
            onnx.checker.check_model(str(FP32_ONNX))
            onnx.checker.check_model(str(INT8_ONNX))
            log(
                f"[ONNX-OK] Reusing checked FP32 ({FP32_ONNX.stat().st_size} B) & "
                f"INT8 ({INT8_ONNX.stat().st_size} B)"
            )
            ok = True
        except Exception as exc:
            log(f"[ONNX-CHECK-FAIL] Re-exporting ONNX due to: {exc}")
    if not ok:
        CAL_DIR.mkdir(parents=True, exist_ok=True)
        cpu_model = cal_mod.load_model_from_checkpoint(CKPT_PATH)
        export_fp32_onnx(cpu_model, FP32_ONNX, opset_version=17)
        exclude_prefs = tuple(f"/layers.{12 - k}/" for k in range(exclude_last_n_layers, 0, -1))
        log(f"[ONNX-EXPORT] Quantizing with exclude_layer_prefixes={exclude_prefs}")
        quantize_int8_onnx(FP32_ONNX, INT8_ONNX, per_channel=True, exclude_layer_prefixes=exclude_prefs)
        onnx.checker.check_model(str(FP32_ONNX))
        onnx.checker.check_model(str(INT8_ONNX))
        log(
            f"[ONNX-EXPORT-OK] FP32 ({FP32_ONNX.stat().st_size} B) & "
            f"INT8 ({INT8_ONNX.stat().st_size} B)"
        )


def _evenly_pick(items: Sequence[Any], cap: int) -> List[Any]:
    if len(items) <= cap:
        return list(items)
    return [items[int(round(i * (len(items) - 1) / max(1, cap - 1)))] for i in range(cap)]


def _stratified_pick_records(records: Sequence[Dict[str, Any]], max_n: int) -> List[int]:
    if not records or max_n <= 0:
        return []
    return cal_mod._select_stratified_indices(records, max_n)


def run_phase_f1(model: Any) -> Dict[str, Any]:
    t0 = time.monotonic()
    log("=== [PHASE-F1] A100-FP32 + Real-INT8 Hybrid Calibration ===")
    mem_dim = int(model.config.mem_dim)
    assert mem_dim == 384, f"Expected mem_dim=384, got {mem_dim}"
    tok = get_default_tokenizer()

    val_records = load_jsonl_records(VAL_PATH, model.config, max_samples=0, split_name="val")
    audited_books = verify_audit_manifest(AUDIT_MANIFEST, [], val_records)
    log(f"[F1-AUDIT] Verified 100% PASS lock for {len(audited_books)} val book_ids")

    full_val_records = load_jsonl_records(
        FULL_VAL_PATH, model.config, max_samples=0, split_name="full_chapter_val"
    )
    log(f"[F1-LOAD] val={len(val_records)} full_chapter_val={len(full_val_records)}")

    # Strict parity assertion between batched A100 FP32 and CPU ONNX FP32
    max_pt_fp32_diff = eng.verify_engine_parity_against_fp32_onnx(
        model=model,
        fp32_onnx_path=FP32_ONNX,
        sample_records=val_records[:8],
        seq_len=SEQ_LEN,
        max_paras=MAX_PARAS,
        mem_dim=mem_dim,
        max_tol=1e-4,
    )

    # Full 4,800 val predictions on A100 FP32
    val_fp32_all = eng.collect_a100_fp32_predictions(
        model=model,
        records=val_records,
        tokenizer=tok,
        seq_len=SEQ_LEN,
        max_paras=MAX_PARAS,
        adaptive_full_seq_len=None,
        retry_thresholds=None,
        mem_dim=mem_dim,
        batch_size=32,
        log_prefix="[F1-VAL-FP32]",
    )

    # Real CPU ORT INT8 on stratified 600-sample val subset
    fp32_idx = cal_mod._select_stratified_indices(val_records, 600)
    val_int8_sub_recs = [val_records[i] for i in fp32_idx]
    val_int8_sub = eng.collect_real_int8_ort_predictions(
        onnx_path=INT8_ONNX,
        records=val_int8_sub_recs,
        seq_len=SEQ_LEN,
        max_paras=MAX_PARAS,
        adaptive_full_seq_len=None,
        retry_thresholds=None,
        mem_dim=mem_dim,
        workers=ORT_WORKERS,
        log_prefix="[F1-VAL-INT8-600]",
    )
    val_fp32_sub = [val_fp32_all[i] for i in fp32_idx]
    hybrid_val_preds = list(val_fp32_all)
    for pos, orig_i in enumerate(fp32_idx):
        hybrid_val_preds[orig_i] = val_int8_sub[pos]

    thresholds, _ = cal_mod.calibrate_thresholds(
        hybrid_val_preds,
        max_clean_fpr=0.020,
        max_contig_fpr=0.015,
        max_pov_fpr=0.035,
        fast_seq_len=SEQ_LEN,
        full_seq_len=FULL_SEQ_LEN,
        max_paras=MAX_PARAS,
    )

    # Full val_full_chapter predictions on A100 FP32 (adaptive 1280 -> 2048 retry)
    full_fp32_all = eng.collect_a100_fp32_predictions(
        model=model,
        records=full_val_records,
        tokenizer=tok,
        seq_len=SEQ_LEN,
        max_paras=MAX_PARAS,
        adaptive_full_seq_len=FULL_SEQ_LEN,
        retry_thresholds=thresholds,
        mem_dim=mem_dim,
        batch_size=32,
        retry_batch_size=16,
        log_prefix="[F1-FULLVAL-FP32]",
    )

    # Real CPU ORT INT8 on stratified 400-sample full_val subset
    full_fp32_idx = cal_mod._select_stratified_indices(full_val_records, 400)
    full_int8_sub_recs = [full_val_records[i] for i in full_fp32_idx]
    full_int8_sub = eng.collect_real_int8_ort_predictions(
        onnx_path=INT8_ONNX,
        records=full_int8_sub_recs,
        seq_len=SEQ_LEN,
        max_paras=MAX_PARAS,
        adaptive_full_seq_len=FULL_SEQ_LEN,
        retry_thresholds=thresholds,
        mem_dim=mem_dim,
        workers=ORT_WORKERS,
        log_prefix="[F1-FULLVAL-INT8-400]",
    )
    full_fp32_sub = [full_fp32_all[i] for i in full_fp32_idx]
    hybrid_full_preds = list(full_fp32_all)
    for pos, orig_i in enumerate(full_fp32_idx):
        hybrid_full_preds[orig_i] = full_int8_sub[pos]

    # Pass-2 polish with progressive FPR tightening so BOTH hybrid full-val & real-INT8 meet gates
    cap_schedule = [
        (0.020, 0.015, 0.035, 0.035),
        (0.018, 0.0135, 0.032, 0.030),
        (0.016, 0.012, 0.028, 0.025),
    ]
    chosen_th = thresholds
    for attempt_i, (c_fpr, c_ctg, c_pov, c_full) in enumerate(cap_schedule):
        cand = cal_mod.polish_thresholds(
            hybrid_val_preds,
            thresholds if attempt_i == 0 else chosen_th,
            max_clean_fpr=c_fpr,
            max_contig_fpr=c_ctg,
            max_pov_fpr=c_pov,
            full_val_preds=hybrid_full_preds,
        )
        m_hyb = cal_mod.evaluate_validator_rule(hybrid_val_preds, cand, compute_auc=False)
        m_full_hyb = cal_mod.evaluate_validator_rule(hybrid_full_preds, cand, compute_auc=False)
        m_i8_sub = cal_mod.evaluate_validator_rule(val_int8_sub, cand, compute_auc=False)
        m_full_i8_sub = cal_mod.evaluate_validator_rule(full_int8_sub, cand, compute_auc=False)
        log(
            f"[F1-POLISH try={attempt_i} caps=({c_fpr},{c_ctg},{c_pov},{c_full})] "
            f"hyb_fpr={m_hyb['clean_fpr']:.4f} ctg={m_hyb['clean_contiguous_fpr']:.4f} "
            f"pov={m_hyb['clean_pov_cutaway_fpr']:.4f} full_fpr={m_full_hyb['clean_fpr']:.4f} | "
            f"i8sub_fpr={m_i8_sub['clean_fpr']:.4f} full_i8sub_fpr={m_full_i8_sub['clean_fpr']:.4f}"
        )
        chosen_th = cand
        if (
            m_hyb["clean_fpr"] <= 0.020
            and m_hyb["clean_contiguous_fpr"] <= 0.015
            and m_hyb["clean_pov_cutaway_fpr"] <= 0.035
            and m_full_hyb["clean_fpr"] <= 0.035
            and m_i8_sub["clean_fpr"] <= 0.025
            and m_full_i8_sub["clean_fpr"] <= 0.035
        ):
            break
    thresholds = chosen_th
    thresholds["borderline_low"] = 0.35
    thresholds["borderline_high"] = 0.85

    # Exact 400-sample Cold-Start sweep on A100 FP32 (matching calibrate.py:1836-1959)
    cold_source = list(full_val_records) + list(val_records)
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
    cold_clean = _evenly_pick(cold_clean_pool, 200)
    cold_wf = _evenly_pick(cold_wf_pool, 200)
    cold_start_summary: Optional[Dict[str, Any]] = None
    if cold_clean and cold_wf:
        cold_records = cold_clean + cold_wf
        cold_preds = eng.collect_a100_fp32_predictions(
            model=model,
            records=cold_records,
            tokenizer=tok,
            seq_len=SEQ_LEN,
            max_paras=MAX_PARAS,
            adaptive_full_seq_len=FULL_SEQ_LEN,
            retry_thresholds=thresholds,
            mem_dim=mem_dim,
            batch_size=32,
            retry_batch_size=16,
            log_prefix="[F1-COLD-FP32]",
        )

        def _score_cold(trial: Dict[str, Any]) -> Tuple[float, float]:
            cm = cal_mod.evaluate_validator_rule(cold_preds, trial, compute_auc=False)
            ad = cal_mod.compute_archetype_diagnostics(cold_preds, trial)
            wft = sum(
                ad.get(a, {}).get("triggered", 0)
                for a in ("WHOLE_FOREIGN_CROSS_GENRE", "WHOLE_FOREIGN_SAME_GENRE", "WHOLE_FOREIGN_SAME_AUTHOR")
            )
            wfn = sum(
                ad.get(a, {}).get("total", 0)
                for a in ("WHOLE_FOREIGN_CROSS_GENRE", "WHOLE_FOREIGN_SAME_GENRE", "WHOLE_FOREIGN_SAME_AUTHOR")
            )
            return (float(wft / wfn) if wfn > 0 else 0.0), float(cm["clean_fpr"])

        def _sweep_wf_cp0_rl(fixed_c_lo: float) -> Tuple[float, float, float]:
            best_ok = None
            best_fb = None
            for rl_min in (0.0, 0.05, 0.08, 0.115):
                for c_wf in (0.45, 0.55, 0.65, 0.75, 0.80, 0.85, 0.90, 0.92, 0.94, 0.96, 0.98, 0.99):
                    for c_cp0 in (0.005, 0.01, 0.02, 0.03, 0.05, 0.08, 0.10, 0.15, 0.20, 0.25):
                        trial = dict(thresholds)
                        trial["cold_start_local_probe_min"] = float(rl_min)
                        trial["cold_start_foreign_prob_threshold"] = float(c_wf)
                        trial["cold_start_max_clean_prob"] = float(c_cp0)
                        trial["cold_start_foreign_log_odds_threshold"] = float(fixed_c_lo)
                        wf_rec, c_fpr = _score_cold(trial)
                        if c_fpr <= 0.020:
                            sc = (wf_rec, -c_fpr, float(c_wf), -float(rl_min))
                            if best_ok is None or sc > best_ok[0]:
                                best_ok = (sc, (float(c_wf), float(c_cp0), float(rl_min)))
                        fb = (-c_fpr, wf_rec, float(c_wf))
                        if best_fb is None or fb > best_fb[0]:
                            best_fb = (fb, (float(c_wf), float(c_cp0), float(rl_min)))
            return best_ok[1] if best_ok is not None else best_fb[1]

        def _sweep_c_lo(c_wf: float, c_cp0: float, rl_min: float) -> float:
            best_ok = None
            best_fb = None
            for c_lo in (1.5, 2.0, 2.5, 2.8, 3.0, 3.2, 3.5, 3.8, 4.0, 4.5, 5.0, 6.0, 100.0):
                trial = dict(thresholds)
                trial["cold_start_foreign_prob_threshold"] = float(c_wf)
                trial["cold_start_max_clean_prob"] = float(c_cp0)
                trial["cold_start_local_probe_min"] = float(rl_min)
                trial["cold_start_foreign_log_odds_threshold"] = float(c_lo)
                wf_rec, c_fpr = _score_cold(trial)
                if c_fpr <= 0.020:
                    sc = (wf_rec, -c_fpr, float(c_lo))
                    if best_ok is None or sc > best_ok[0]:
                        best_ok = (sc, float(c_lo))
                fb = (-c_fpr, wf_rec, float(c_lo))
                if best_fb is None or fb > best_fb[0]:
                    best_fb = (fb, float(c_lo))
            return best_ok[1] if best_ok is not None else best_fb[1]

        a_wf, a_cp0, a_rl = _sweep_wf_cp0_rl(100.0)
        a_lo = _sweep_c_lo(a_wf, a_cp0, a_rl)
        seed_lo = _sweep_c_lo(0.99, 0.0, 0.0)
        b_wf, b_cp0, b_rl = _sweep_wf_cp0_rl(seed_lo)
        b_lo = _sweep_c_lo(b_wf, b_cp0, b_rl)
        best_cold = None
        for cand in ((a_wf, a_cp0, a_rl, a_lo), (b_wf, b_cp0, b_rl, b_lo)):
            trial = dict(thresholds)
            trial["cold_start_foreign_prob_threshold"] = cand[0]
            trial["cold_start_max_clean_prob"] = cand[1]
            trial["cold_start_local_probe_min"] = cand[2]
            trial["cold_start_foreign_log_odds_threshold"] = cand[3]
            wf_rec, c_fpr = _score_cold(trial)
            key = (1 if c_fpr <= 0.020 else 0, wf_rec if c_fpr <= 0.020 else -c_fpr, -c_fpr, cand[0], cand[3])
            if best_cold is None or key > best_cold[0]:
                best_cold = (key, cand)
        assert best_cold is not None
        chosen_cold = best_cold[1]
        thresholds["cold_start_foreign_prob_threshold"] = chosen_cold[0]
        thresholds["cold_start_max_clean_prob"] = chosen_cold[1]
        thresholds["cold_start_local_probe_min"] = chosen_cold[2]
        thresholds["cold_start_foreign_log_odds_threshold"] = chosen_cold[3]
        cold_eval_m = cal_mod.evaluate_validator_rule(cold_preds, thresholds, compute_auc=False)
        cold_start_summary = {
            "eval_backend": "a100_fp32",
            "clean_samples": len(cold_clean),
            "wf_samples": len(cold_wf),
            "clean_fpr": float(cold_eval_m["clean_fpr"]),
            "binary_anomaly_f1": float(cold_eval_m["binary_anomaly_f1"]),
            "per_archetype_recall": cal_mod.compute_archetype_diagnostics(cold_preds, thresholds),
        }

    # Final metrics on hybrid full sets + pure real-INT8 subsets
    fp32_sub_metrics = cal_mod.evaluate_validator_rule(val_fp32_sub, thresholds)
    int8_sub_metrics = cal_mod.evaluate_validator_rule(val_int8_sub, thresholds)
    hybrid_val_metrics = cal_mod.evaluate_validator_rule(hybrid_val_preds, thresholds)

    full_fp32_sub_metrics = cal_mod.evaluate_validator_rule(full_fp32_sub, thresholds)
    full_int8_sub_metrics = cal_mod.evaluate_validator_rule(full_int8_sub, thresholds)
    hybrid_full_metrics = cal_mod.evaluate_validator_rule(hybrid_full_preds, thresholds)

    binary_f1_drop = fp32_sub_metrics["binary_anomaly_f1"] - int8_sub_metrics["binary_anomaly_f1"]
    macro_f1_drop = fp32_sub_metrics["chapter_macro_f1"] - int8_sub_metrics["chapter_macro_f1"]
    full_binary_f1_drop = full_fp32_sub_metrics["binary_anomaly_f1"] - full_int8_sub_metrics["binary_anomaly_f1"]
    full_macro_f1_drop = full_fp32_sub_metrics["chapter_macro_f1"] - full_int8_sub_metrics["chapter_macro_f1"]
    quant_ok = bool(binary_f1_drop < 0.005 and macro_f1_drop < 0.005)
    pooled_fpr_ok = hybrid_val_metrics["clean_fpr"] <= 0.020
    per_arch_fpr_ok = (
        hybrid_val_metrics["clean_contiguous_fpr"] <= 0.015
        and hybrid_val_metrics["clean_pov_cutaway_fpr"] <= 0.035
    )

    val_agreement = eng.compute_decision_agreement(val_fp32_sub, val_int8_sub, thresholds)
    full_agreement = eng.compute_decision_agreement(full_fp32_sub, full_int8_sub, thresholds)

    # prev_tail-present val diagnostic
    prev_idx = [i for i, r in enumerate(val_records) if bool(r.get("prev_tail"))]
    prev_preds = [hybrid_val_preds[i] for i in prev_idx]
    prev_only_summary = {
        "samples": len(prev_preds),
        "int8": cal_mod.evaluate_validator_rule(prev_preds, thresholds),
        "per_archetype_recall": cal_mod.compute_archetype_diagnostics(prev_preds, thresholds),
    } if prev_preds else None

    # wf_noctx 500-sample diagnostic on A100 FP32
    clean_pool = [r for r in val_records if int(r["chapter_label"]) == 0]
    wf_pool = [r for r in val_records if str(r["archetype"]).startswith("WHOLE_FOREIGN_")]
    noctx_summary = None
    if clean_pool and wf_pool:
        noctx_slice = [
            {**r, "prev_tail": "", "next_head": ""}
            for r in (_evenly_pick(clean_pool, 250) + _evenly_pick(wf_pool, 250))
        ]
        noctx_preds = eng.collect_a100_fp32_predictions(
            model=model,
            records=noctx_slice,
            tokenizer=tok,
            seq_len=SEQ_LEN,
            max_paras=MAX_PARAS,
            mem_dim=mem_dim,
            batch_size=32,
            log_prefix="[F1-WFNOCTX-FP32]",
        )
        ny = [1 if p["chapter_label"] == 1 else 0 for p in noctx_preds]
        na = [1.0 - float(p["chapter_probs"][0]) for p in noctx_preds]
        nsy = [1 if p["chapter_label"] == 1 else 0 for p in noctx_preds if p["has_anchors"] and p["archetype"] != "WHOLE_FOREIGN_SAME_AUTHOR"]
        nss = [-float(p["style_match_prob"]) for p in noctx_preds if p["has_anchors"] and p["archetype"] != "WHOLE_FOREIGN_SAME_AUTHOR"]
        nm = cal_mod.evaluate_validator_rule(noctx_preds, thresholds)
        noctx_summary = {
            "eval_backend": "a100_fp32",
            "samples": len(noctx_preds),
            "anom_prob_auc": cal_mod._safe_auc(ny, na),
            "style_match_auc": cal_mod._safe_auc(nsy, nss),
            "clean_fpr": float(nm["clean_fpr"]),
            "binary_anomaly_f1": float(nm["binary_anomaly_f1"]),
            "per_archetype_recall": cal_mod.compute_archetype_diagnostics(noctx_preds, thresholds),
        }

    cal_metrics: Dict[str, Any] = {
        "eval_backend": "hybrid_a100_fp32_plus_real_cpu_ort_int8",
        "val_samples": len(val_records),
        "fp32_eval_samples": len(val_fp32_sub),
        "real_int8_val_samples": len(val_int8_sub),
        "pt_vs_fp32_max_abs": float(max_pt_fp32_diff),
        "fpr_constraint_satisfied": bool(pooled_fpr_ok and per_arch_fpr_ok),
        "per_archetype_fpr_satisfied": bool(per_arch_fpr_ok),
        "quant_f1_drop_satisfied": quant_ok,
        "binary_f1_drop": float(binary_f1_drop),
        "macro_f1_drop": float(macro_f1_drop),
        "fp32": fp32_sub_metrics,
        "int8": hybrid_val_metrics,
        "real_int8_val_sub": int8_sub_metrics,
        "val_fp32_vs_int8_agreement": val_agreement,
        "per_archetype_recall": cal_mod.compute_archetype_diagnostics(hybrid_val_preds, thresholds),
        "full_chapter_val": {
            "val_samples": len(full_val_records),
            "fp32_eval_samples": len(full_fp32_sub),
            "real_int8_full_val_samples": len(full_int8_sub),
            "fp32": full_fp32_sub_metrics,
            "int8": hybrid_full_metrics,
            "real_int8_full_val_sub": full_int8_sub_metrics,
            "full_fp32_vs_int8_agreement": full_agreement,
            "per_archetype_recall": cal_mod.compute_archetype_diagnostics(hybrid_full_preds, thresholds),
            "binary_f1_drop": float(full_binary_f1_drop),
            "macro_f1_drop": float(full_macro_f1_drop),
        },
        "elapsed_sec": round(time.monotonic() - t0, 2),
    }
    if prev_only_summary is not None:
        cal_metrics["prev_tail_present_val"] = prev_only_summary
    if cold_start_summary is not None:
        cal_metrics["cold_start_val"] = cold_start_summary
    if noctx_summary is not None:
        cal_metrics["wf_noctx_val"] = noctx_summary

    cfg_payload = {
        "model_type": "novel_guard_v9",
        "schema_version": 1,
        "thresholds": thresholds,
        "calibration_metrics": cal_metrics,
    }
    CONFIG_JSON.parent.mkdir(parents=True, exist_ok=True)
    CONFIG_JSON.write_text(json.dumps(cfg_payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    log(
        f"[PHASE-F1] DONE in {cal_metrics['elapsed_sec']}s | "
        f"val_f1={hybrid_val_metrics['binary_anomaly_f1']:.4f} val_macro={hybrid_val_metrics['chapter_macro_f1']:.4f} "
        f"val_fpr={hybrid_val_metrics['clean_fpr']:.4f} ctg={hybrid_val_metrics['clean_contiguous_fpr']:.4f} "
        f"pov={hybrid_val_metrics['clean_pov_cutaway_fpr']:.4f} | "
        f"full_fpr={hybrid_full_metrics['clean_fpr']:.4f} full_f1={hybrid_full_metrics['binary_anomaly_f1']:.4f} | "
        f"quant_drop=(bin={binary_f1_drop:.4f}, mac={macro_f1_drop:.4f}) "
        f"full_quant_drop=(bin={full_binary_f1_drop:.4f}, mac={full_macro_f1_drop:.4f}) | "
        f"agree_val={val_agreement['decisionAgreementRate']} agree_full={full_agreement['decisionAgreementRate']}"
    )
    mirror(INT8_ONNX, "checkpoints/v10_student/calibrated/model_quantized.onnx")
    mirror(CONFIG_JSON, "checkpoints/v10_student/calibrated/config.json")
    mirror(LOG, "data_cache_v10/colab_stage_f.log")

    # Strict gate checks (still wrote config.json for inspection if failing)
    if not quant_ok:
        raise ValueError(
            f"Real INT8 vs FP32 F1 drop exceeded 0.005: binary_drop={binary_f1_drop:.4f}, macro_drop={macro_f1_drop:.4f}"
        )
    if not (pooled_fpr_ok and per_arch_fpr_ok):
        raise ValueError(
            f"Hybrid val FPR exceeded gate: clean={hybrid_val_metrics['clean_fpr']:.4f} "
            f"ctg={hybrid_val_metrics['clean_contiguous_fpr']:.4f} pov={hybrid_val_metrics['clean_pov_cutaway_fpr']:.4f}"
        )
    if hybrid_full_metrics["clean_fpr"] > 0.035:
        raise ValueError(f"Hybrid full_chapter_val clean FPR {hybrid_full_metrics['clean_fpr']:.4f} > 0.035")
    return cfg_payload


def run_phase_f2(model: Any, thresholds: Dict[str, Any]) -> Dict[str, Any]:
    t0 = time.monotonic()
    log("=== [PHASE-F2] Standard Blind Suites on A100-FP32 + 300-Sample Real-INT8 Audit ===")
    tok = get_default_tokenizer()
    mem_dim = int(model.config.mem_dim)

    suite_results: Dict[str, Any] = {}
    audit_pairs: Dict[str, Tuple[List[Dict[str, Any]], List[Dict[str, Any]]]] = {}

    b1000_recs: List[Dict[str, Any]] = []
    if BLIND_1000_PATH.is_file():
        ts = time.monotonic()
        books = blind_mod._load_books_from_path(BLIND_1000_PATH)
        b1000_recs = blind_mod.build_suite_eval_records(books, suite_name="Blind-1000-v2", max_books=0)
        b1000_preds = eng.collect_a100_fp32_predictions(
            model=model, records=b1000_recs, tokenizer=tok, seq_len=SEQ_LEN, max_paras=MAX_PARAS,
            adaptive_full_seq_len=FULL_SEQ_LEN, retry_thresholds=thresholds, mem_dim=mem_dim,
            batch_size=32, retry_batch_size=16, log_prefix="[F2-B1000]",
        )
        m = blind_mod.summarize_suite_metrics(b1000_recs, b1000_preds, thresholds)
        m["status"] = "EVALUATED"
        m["evalBackend"] = "a100_fp32"
        m["elapsedSec"] = round(time.monotonic() - ts, 2)
        suite_results["Blind-1000-v2"] = m
        idxs = _stratified_pick_records(b1000_recs, 100)
        audit_pairs["Blind-1000-v2"] = ([b1000_recs[i] for i in idxs], [b1000_preds[i] for i in idxs])
        log(f"[F2] Blind-1000-v2: F1={m['binaryAnomalyF1']} FPR={m['cleanFpr']} cut±1={m['cutAccPm1']} zfpBook={m['booksZeroFpRate']}")

        # WildNoise-Base-100 + WildNoise-Stress (100 books)
        ts_wn = time.monotonic()
        base100_recs = blind_mod.build_suite_eval_records(books[:100], suite_name="WildNoise-Base-100", max_books=100)
        base100_preds = eng.collect_a100_fp32_predictions(
            model=model, records=base100_recs, tokenizer=tok, seq_len=SEQ_LEN, max_paras=MAX_PARAS,
            adaptive_full_seq_len=FULL_SEQ_LEN, retry_thresholds=thresholds, mem_dim=mem_dim,
            batch_size=32, retry_batch_size=16, log_prefix="[F2-WN-BASE100]",
        )
        h_m = blind_mod.summarize_suite_metrics(base100_recs, base100_preds, thresholds)
        h_m["status"] = "EVALUATED"
        h_m["evalBackend"] = "a100_fp32"
        suite_results["WildNoise-Base-100"] = h_m

        wn_recs = blind_mod.build_wild_noise_stress_records(base100_recs)
        wn_preds = eng.collect_a100_fp32_predictions(
            model=model, records=wn_recs, tokenizer=tok, seq_len=SEQ_LEN, max_paras=MAX_PARAS,
            adaptive_full_seq_len=FULL_SEQ_LEN, retry_thresholds=thresholds, mem_dim=mem_dim,
            batch_size=32, retry_batch_size=16, log_prefix="[F2-WN-STRESS]",
        )
        wn_m = blind_mod.summarize_suite_metrics(wn_recs, wn_preds, thresholds)
        d_fpr = round(float(wn_m["cleanFpr"]) - float(h_m["cleanFpr"]), 4)
        d_f1 = round(float(wn_m["binaryAnomalyF1"]) - float(h_m["binaryAnomalyF1"]), 4)
        wn_m.update({
            "status": "EVALUATED",
            "evalBackend": "a100_fp32",
            "deltaCleanFprVsBase100": d_fpr,
            "deltaBinaryF1VsBase100": d_f1,
            "wildNoiseStressGatePass": bool(d_fpr <= 0.004 and d_f1 >= -0.003),
            "elapsedSec": round(time.monotonic() - ts_wn, 2),
        })
        suite_results["WildNoise-Stress"] = wn_m
        idxs = _stratified_pick_records(wn_recs, 100)
        audit_pairs["WildNoise-Stress"] = ([wn_recs[i] for i in idxs], [wn_preds[i] for i in idxs])
        log(f"[F2] WildNoise-Stress: F1={wn_m['binaryAnomalyF1']} (Δ={d_f1}) FPR={wn_m['cleanFpr']} (Δ={d_fpr}) pass={wn_m['wildNoiseStressGatePass']}")
    else:
        suite_results["Blind-1000-v2"] = {"status": "MISSING_FILE", "path": str(BLIND_1000_PATH)}

    if COMPLETE_202_PATH.is_file():
        ts = time.monotonic()
        c_books = blind_mod._load_books_from_path(COMPLETE_202_PATH)
        c_recs = blind_mod.build_suite_eval_records(c_books, suite_name="Complete-202", max_books=0, full_book_mode=True)
        c_preds = eng.collect_a100_fp32_predictions(
            model=model, records=c_recs, tokenizer=tok, seq_len=SEQ_LEN, max_paras=MAX_PARAS,
            adaptive_full_seq_len=FULL_SEQ_LEN, retry_thresholds=thresholds, mem_dim=mem_dim,
            batch_size=32, retry_batch_size=16, log_prefix="[F2-C202]",
        )
        m = blind_mod.summarize_suite_metrics(c_recs, c_preds, thresholds)
        m["status"] = "EVALUATED"
        m["evalBackend"] = "a100_fp32"
        m["elapsedSec"] = round(time.monotonic() - ts, 2)
        suite_results["Complete-202"] = m
        idxs = _stratified_pick_records(c_recs, 100)
        audit_pairs["Complete-202"] = ([c_recs[i] for i in idxs], [c_preds[i] for i in idxs])
        log(f"[F2] Complete-202: F1={m['binaryAnomalyF1']} FPR={m['cleanFpr']} cut±1={m['cutAccPm1']} zfpBook={m['booksZeroFpRate']}")
    else:
        suite_results["Complete-202"] = {"status": "MISSING_FILE", "path": str(COMPLETE_202_PATH)}

    for opt_name, opt_path in (
        ("Holdout-100", blind_mod.DEFAULT_HOLDOUT_100_PATH),
        ("WideSpan-40", blind_mod.DEFAULT_WIDESPAN_40_PATH),
        ("LivePirate", blind_mod.DEFAULT_LIVE_PIRATE_PATH),
    ):
        suite_results.setdefault(opt_name, {"status": "MISSING_FILE", "path": str(opt_path)})

    # Combined 300-record real CPU ORT INT8 parity audit
    audit_recs: List[Dict[str, Any]] = []
    audit_fp32: List[Dict[str, Any]] = []
    for s_name in ("Blind-1000-v2", "Complete-202", "WildNoise-Stress"):
        if s_name in audit_pairs:
            rs, ps = audit_pairs[s_name]
            audit_recs.extend(rs)
            audit_fp32.extend(ps)
    int8_audit_summary: Dict[str, Any] = {}
    if audit_recs:
        # Remap book_id uniquely across suites so anchor cache never collides between suites
        remapped_recs = [{**r, "book_id": idx + 1} for idx, r in enumerate(audit_recs)]
        audit_int8 = eng.collect_real_int8_ort_predictions(
            onnx_path=INT8_ONNX,
            records=remapped_recs,
            seq_len=SEQ_LEN,
            max_paras=MAX_PARAS,
            adaptive_full_seq_len=FULL_SEQ_LEN,
            retry_thresholds=thresholds,
            mem_dim=mem_dim,
            workers=ORT_WORKERS,
            log_prefix="[F2-INT8-AUDIT-300]",
        )
        ag = eng.compute_decision_agreement(audit_fp32, audit_int8, thresholds)
        mf = cal_mod.evaluate_validator_rule(audit_fp32, thresholds, compute_auc=False)
        mi = cal_mod.evaluate_validator_rule(audit_int8, thresholds, compute_auc=False)
        int8_audit_summary = {
            **ag,
            "fp32BinaryF1": round(float(mf["binary_anomaly_f1"]), 4),
            "int8BinaryF1": round(float(mi["binary_anomaly_f1"]), 4),
            "fp32CleanFpr": round(float(mf["clean_fpr"]), 4),
            "int8CleanFpr": round(float(mi["clean_fpr"]), 4),
        }
        log(f"[F2-INT8-AUDIT] {json.dumps(int8_audit_summary, ensure_ascii=False)}")

    BLIND_DIR.mkdir(parents=True, exist_ok=True)
    report_json = BLIND_DIR / "v10_blind_eval_report.json"
    report_md = BLIND_DIR / "v10_blind_eval_report.md"
    payload = {
        "int8Onnx": str(INT8_ONNX),
        "configJson": str(CONFIG_JSON),
        "evalBackend": "a100_fp32_with_real_int8_300_audit",
        "historicalBaselines": blind_mod.HISTORICAL_BASELINES,
        "suites": suite_results,
        "int8ParityAudit": int8_audit_summary,
        "totalElapsedSec": round(time.monotonic() - t0, 2),
    }
    report_json.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    blind_mod.write_markdown_report(payload, report_md)
    if int8_audit_summary:
        extra_md = [
            "",
            "## 三、Real CPU ORT `INT8`（300 样本分层审计）一致性校验",
            "",
            f"- 审计样本数: **{int8_audit_summary['samples']}**（`Blind-1000-v2` / `Complete-202` / `WildNoise-Stress` 各 100）",
            f"- 判定一致率 (`decisionAgreementRate`): **`{int8_audit_summary['decisionAgreementRate']*100:.2f}%`**",
            f"- FP32 vs INT8 Binary F1: **`{int8_audit_summary['fp32BinaryF1']*100:.2f}%`** vs **`{int8_audit_summary['int8BinaryF1']*100:.2f}%`**",
            f"- FP32 vs INT8 Clean FPR: **`{int8_audit_summary['fp32CleanFpr']*100:.2f}%`** vs **`{int8_audit_summary['int8CleanFpr']*100:.2f}%`**",
            "",
        ]
        report_md.write_text(report_md.read_text(encoding="utf-8") + "\n".join(extra_md), encoding="utf-8")
    mirror(report_json, "checkpoints/v10_student/blind_eval/v10_blind_eval_report.json")
    mirror(report_md, "checkpoints/v10_student/blind_eval/v10_blind_eval_report.md")
    mirror(LOG, "data_cache_v10/colab_stage_f.log")
    log(f"[PHASE-F2] DONE in {payload['totalElapsedSec']}s")
    return payload


def run_phase_g(model: Any, thresholds: Dict[str, Any]) -> Dict[str, Any]:
    t0 = time.monotonic()
    log("=== [PHASE-G] 4-Track Real-World Multi-Thousand-Book Challenge on A100-FP32 + Real-INT8 ===")
    spec = importlib.util.spec_from_file_location("stage_g_mod", "/content/run_stage_g_real_world_challenge.py")
    assert spec is not None and spec.loader is not None
    stage_g = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(stage_g)

    tok = get_default_tokenizer()
    mem_dim = int(model.config.mem_dim)

    captured_calls: List[Tuple[str, List[Dict[str, Any]], List[Dict[str, Any]]]] = []
    call_counter = {"n": 0}

    def _a100_adapter(
        onnx_path: Path,
        config_path: Path,
        records: Sequence[Dict[str, Any]],
        thresholds: Dict[str, Any],
        seq_len: int = SEQ_LEN,
        full_seq_len: int = FULL_SEQ_LEN,
        max_paras: int = MAX_PARAS,
        workers: int = ORT_WORKERS,
    ) -> List[Dict[str, Any]]:
        call_counter["n"] += 1
        tag = f"G-CALL-{call_counter['n']}"
        recs_l = list(records)
        preds = eng.collect_a100_fp32_predictions(
            model=model,
            records=recs_l,
            tokenizer=tok,
            seq_len=seq_len,
            max_paras=max_paras,
            adaptive_full_seq_len=full_seq_len,
            retry_thresholds=thresholds,
            mem_dim=mem_dim,
            batch_size=32,
            retry_batch_size=16,
            log_prefix=f"[{tag}]",
        )
        captured_calls.append((tag, recs_l, preds))
        return preds

    stage_g.run_ort_predictions_multiprocess = _a100_adapter

    t1 = stage_g.run_track1(INT8_ONNX, CONFIG_JSON, thresholds, ORT_WORKERS)
    t2 = stage_g.run_track2(INT8_ONNX, CONFIG_JSON, thresholds, ORT_WORKERS)
    t3 = stage_g.run_track3(INT8_ONNX, CONFIG_JSON, thresholds, ORT_WORKERS)
    t4 = stage_g.run_track4(INT8_ONNX, CONFIG_JSON, thresholds, ORT_WORKERS)

    # Real CPU ORT INT8 verification on:
    #   (a) 100% of Track 1b live anomalies (sample_id startswith 'NC::')
    #   (b) 100% of clean_long_80 (archetype == 'CLEAN_LONG_80')
    #   (c) 240 stratified chapters across all 4 tracks
    nc_recs: List[Dict[str, Any]] = []
    nc_fp32: List[Dict[str, Any]] = []
    cl80_recs: List[Dict[str, Any]] = []
    cl80_fp32: List[Dict[str, Any]] = []
    track_pools: Dict[str, List[Tuple[Dict[str, Any], Dict[str, Any]]]] = {
        "R1": [], "R2": [], "R3": [], "C150": [], "R5": [],
    }
    for _, recs_l, preds_l in captured_calls:
        for r, p in zip(recs_l, preds_l):
            sid = str(r.get("sample_id", ""))
            if sid.startswith("NC::"):
                nc_recs.append(r)
                nc_fp32.append(p)
            elif r.get("archetype") == "CLEAN_LONG_80":
                cl80_recs.append(r)
                cl80_fp32.append(p)
            if sid.startswith("R1::"):
                track_pools["R1"].append((r, p))
            elif sid.startswith("R2::"):
                track_pools["R2"].append((r, p))
            elif sid.startswith("R3::"):
                track_pools["R3"].append((r, p))
            elif sid.startswith("Complete-150::"):
                track_pools["C150"].append((r, p))
            elif sid.startswith("R5::"):
                track_pools["R5"].append((r, p))

    audit_recs: List[Dict[str, Any]] = []
    audit_fp32: List[Dict[str, Any]] = []
    for k, cap in (("R1", 50), ("R2", 60), ("R3", 50), ("C150", 20), ("R5", 60)):
        picked = _evenly_pick(track_pools[k], cap)
        for r, p in picked:
            audit_recs.append(r)
            audit_fp32.append(p)

    # Deduplicate combined INT8 batch by sample_id so each chapter runs once on CPU ORT
    comb_recs: List[Dict[str, Any]] = []
    comb_fp32: List[Dict[str, Any]] = []
    sid_to_pos: Dict[str, int] = {}
    book_key_to_uid: Dict[Tuple[str, int], int] = {}
    for r, p in list(zip(nc_recs, nc_fp32)) + list(zip(cl80_recs, cl80_fp32)) + list(zip(audit_recs, audit_fp32)):
        sid = str(r["sample_id"])
        if sid not in sid_to_pos:
            sid_to_pos[sid] = len(comb_recs)
            bkey = (sid.split("::", 1)[0], int(r["book_id"]))
            if bkey not in book_key_to_uid:
                book_key_to_uid[bkey] = len(book_key_to_uid) + 1
            comb_recs.append({**r, "book_id": book_key_to_uid[bkey]})
            comb_fp32.append(p)

    comb_int8 = eng.collect_real_int8_ort_predictions(
        onnx_path=INT8_ONNX,
        records=comb_recs,
        seq_len=SEQ_LEN,
        max_paras=MAX_PARAS,
        adaptive_full_seq_len=FULL_SEQ_LEN,
        retry_thresholds=thresholds,
        mem_dim=mem_dim,
        workers=ORT_WORKERS,
        log_prefix=f"[G-REAL-INT8-{len(comb_recs)}]",
    )

    def _lookup_int8(recs_sub: Sequence[Dict[str, Any]]) -> List[Dict[str, Any]]:
        return [comb_int8[sid_to_pos[str(r["sample_id"])]] for r in recs_sub]

    nc_int8 = _lookup_int8(nc_recs)
    cl80_int8 = _lookup_int8(cl80_recs)
    audit_int8 = _lookup_int8(audit_recs)

    nc_int8_rows: List[Dict[str, Any]] = []
    for r, pf, pi in zip(nc_recs, nc_fp32, nc_int8):
        ev_f = stage_g._eval_pred_summary(pf, thresholds)
        ev_i = stage_g._eval_pred_summary(pi, thresholds)
        nc_int8_rows.append({
            "sample_id": r["sample_id"],
            "tag": r["archetype"],
            "title": r.get("book_title", ""),
            "mode": f"anchored_{len(r.get('anchor_texts') or [])}" if r.get("anchor_texts") else "cold_start",
            "fp32IsWrong": ev_f["isWrong"],
            "int8IsWrong": ev_i["isWrong"],
            "agree": bool(ev_f["isWrong"] == ev_i["isWrong"]),
            "int8ChapterProbs": ev_i["chapterProbs"],
            "int8SoupProb": ev_i["soupProb"],
            "int8StyleMatchProb": ev_i["styleMatchProb"],
            "int8StyleCos": ev_i["styleCos"],
        })

    cl80_i8_flagged = sum(1 for p in cl80_int8 if cal_mod._eval_single_pred(p, thresholds)[0])
    real_int8_verif = {
        "uniqueChaptersVerified": len(comb_recs),
        "liveNcAnomaliesInt8": nc_int8_rows,
        "liveNcAgreement": eng.compute_decision_agreement(nc_fp32, nc_int8, thresholds) if nc_recs else {},
        "cleanLong80Int8": {
            "total": len(cl80_int8),
            "flagged": cl80_i8_flagged,
            "fpr": round(cl80_i8_flagged / max(1, len(cl80_int8)), 4) if cl80_int8 else None,
            "agreement": eng.compute_decision_agreement(cl80_fp32, cl80_int8, thresholds) if cl80_recs else {},
        },
        "stratified240Agreement": eng.compute_decision_agreement(audit_fp32, audit_int8, thresholds) if audit_recs else {},
    }

    report = {
        "int8Onnx": str(INT8_ONNX),
        "configJson": str(CONFIG_JSON),
        "evalBackend": "a100_fp32_with_real_int8_track1b_cl80_and_240_audit",
        "track1_app_bookshelf": t1,
        "track2_wild_quarantine": t2,
        "track3_curated_marathon": t3,
        "track4_wild_crawl_sweep": t4,
        "realInt8Verification": real_int8_verif,
        "totalElapsedSec": round(time.monotonic() - t0, 2),
    }
    BLIND_DIR.mkdir(parents=True, exist_ok=True)
    rj = BLIND_DIR / "v10_real_world_challenge_report.json"
    rm = BLIND_DIR / "v10_real_world_challenge_report.md"
    rj.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    stage_g.write_md(report, rm)

    # Append Real-INT8 verification section to markdown report
    md_extra = [
        "",
        "## Real CPU ORT `INT8` 实机核验（100% 线上脏章 + 100% `clean_long_80` + 240 章分层审计）",
        f"- 核验总章节数（去重）: **{real_int8_verif['uniqueChaptersVerified']}**",
        f"- `clean_long_80` Real-INT8: **{cl80_i8_flagged} / {len(cl80_int8)}**（FPR = **`{((real_int8_verif['cleanLong80Int8']['fpr'] or 0)*100):.2f}%`**）",
        f"- 240 章跨四轨分层判定一致率: **`{real_int8_verif['stratified240Agreement'].get('decisionAgreementRate', 0)*100:.2f}%`**",
        "",
        "| `sample_id` | Tag | 模式 | FP32 `isWrong` | **Real-INT8 `isWrong`** | `chapterProbs` | `soupProb` | `styleMatch` |",
        "| --- | --- | --- | --- | --- | --- | ---: | ---: |",
    ]
    for row in nc_int8_rows:
        md_extra.append(
            f"| `{row['sample_id']}` | {row['tag']} | {row['mode']} | {row['fp32IsWrong']} | "
            f"**{row['int8IsWrong']}** | `{row['int8ChapterProbs']}` | {row['int8SoupProb']:.4f} | {row['int8StyleMatchProb']:.4f} |"
        )
    rm.write_text(rm.read_text(encoding="utf-8") + "\n".join(md_extra) + "\n", encoding="utf-8")

    mirror(rj, "checkpoints/v10_student/blind_eval/v10_real_world_challenge_report.json")
    mirror(rm, "checkpoints/v10_student/blind_eval/v10_real_world_challenge_report.md")
    mirror(LOG, "data_cache_v10/colab_stage_f.log")
    log(
        f"[PHASE-G] DONE in {report['totalElapsedSec']}s | "
        f"cl80_i8={cl80_i8_flagged}/{len(cl80_int8)} | "
        f"audit240_agree={real_int8_verif['stratified240Agreement'].get('decisionAgreementRate')}"
    )
    return report


def main() -> None:
    try:
        if FAIL_STAMP.exists():
            FAIL_STAMP.unlink()
        log(f"=== [STAGE-FG-A100] START cpu_count={os.cpu_count()} ORT_WORKERS={ORT_WORKERS} ===")
        _ensure_onnx_files(exclude_last_n_layers=2)
        model = eng.load_strict_fp32_cuda_model(CKPT_PATH, device="cuda")
        log("[MODEL] Loaded stage2_best.pt on A100 CUDA strict FP32 (TF32 disabled)")

        if not F1_STAMP.exists() or not CONFIG_JSON.is_file():
            cfg_payload = run_phase_f1(model)
            F1_STAMP.write_text(f"OK {time.time()}\n", encoding="utf-8")
        else:
            log("[PHASE-F1] SKIP (stamp & config.json exist)")
            cfg_payload = json.loads(CONFIG_JSON.read_text(encoding="utf-8"))
        thresholds = cfg_payload.get("thresholds", cfg_payload)

        if not F2_STAMP.exists():
            run_phase_f2(model, thresholds)
            F2_STAMP.write_text(f"OK {time.time()}\n", encoding="utf-8")
        else:
            log("[PHASE-F2] SKIP (stamp exists)")

        if not G_STAMP.exists():
            run_phase_g(model, thresholds)
            G_STAMP.write_text(f"OK {time.time()}\n", encoding="utf-8")
        else:
            log("[PHASE-G] SKIP (stamp exists)")

        log("=== [STAGE-FG-A100] ALL COMPLETE! ===")
    except Exception:
        tb = traceback.format_exc()
        log("[STAGE-FG-A100] EXCEPTION:\n" + tb)
        FAIL_STAMP.write_text(tb, encoding="utf-8")
        mirror(LOG, "data_cache_v10/colab_stage_f.log")
        sys.exit(1)


if __name__ == "__main__":
    main()
