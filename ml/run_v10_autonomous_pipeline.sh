#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="/Users/macbook/Documents/project/reader"
cd "$REPO_ROOT"

PY="$REPO_ROOT/.venv-ml/bin/python"
V10_DIR="$REPO_ROOT/ml/data_cache_v10"
CKPT_DIR="$REPO_ROOT/ml/checkpoints/v10_student"
CKPT_S2C_DIR="$REPO_ROOT/ml/checkpoints/v10_student_stage2c"
STATUS_JSON="$V10_DIR/v10_pipeline_status.json"
PID_FILE="$V10_DIR/v10_pipeline.pid"

export PYTHONUNBUFFERED=1

echo "$$" > "$PID_FILE"
CURRENT_STAGE="INIT"

update_status() {
  local st="$1"
  local msg="$2"
  CURRENT_STAGE="$st"
  "$PY" - "$STATUS_JSON" "$st" "$msg" "$$" << 'PYEOF'
import datetime as dt, json, os, sys
path, st, msg, pid = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4])
payload = {
    "stage": st,
    "detail": msg,
    "pid": pid,
    "updatedAt": dt.datetime.now(dt.timezone.utc).astimezone().isoformat(),
}
tmp = path + ".tmp"
with open(tmp, "w", encoding="utf-8") as f:
    json.dump(payload, f, ensure_ascii=False, indent=2)
    f.write("\n")
os.replace(tmp, path)
PYEOF
}

on_error() {
  local code=$?
  update_status "FAILED_AT_${CURRENT_STAGE}" "Pipeline exited with code=${code} during ${CURRENT_STAGE}"
  exit "$code"
}
on_signal() {
  local sig="$1"
  update_status "INTERRUPTED_AT_${CURRENT_STAGE}" "Pipeline received ${sig} during ${CURRENT_STAGE}"
  exit 143
}
trap on_error ERR
trap 'on_signal SIGHUP' HUP
trap 'on_signal SIGINT' INT
trap 'on_signal SIGTERM' TERM

echo "=================================================================="
echo "[V10-PIPELINE] Starting Autonomous V10 Training & Blind-Eval Run"
echo "  PID=$$ | Started=$(date -Iseconds)"
echo "=================================================================="

# ------------------------------------------------------------------------------
# Stage C: Build 56k/4.8k/7.2k V10 Trajectory Dataset + Symmetric N1-N8 Vaccine
# ------------------------------------------------------------------------------
if [ -s "$V10_DIR/v10_dataset_summary.json" ] && [ -s "$V10_DIR/train.jsonl" ] && [ -s "$V10_DIR/val.jsonl" ] && [ -s "$V10_DIR/teacher_core.jsonl" ] && [ -s "$V10_DIR/audit_manifest.jsonl" ]; then
  echo "[V10-PIPELINE] Stage C dataset artifacts already verified; skipping rebuild."
else
  update_status "STAGE_C_DATASET_BUILD" "Building 56,000 train / 4,800 val / 7,200 teacher_core with N1-N8 symmetric wild-noise immunization"
  "$PY" ml/data/v10_build_dataset.py \
    --corpus-path "$V10_DIR/clean_complete_1200.jsonl" \
    --out-dir "$V10_DIR" \
    --min-books 1800 \
    --max-adv-books 2400 \
    --train-size 56000 \
    --val-size 4800 \
    --teacher-core-size 7200 \
    --wild-noise-prob 0.20 \
    --workers 8
fi

# ------------------------------------------------------------------------------
# Pre-Flight Gate: Verify Audit Manifest (100% PASS), Dual Teachers & Student Schema
# ------------------------------------------------------------------------------
PREFLIGHT_STAMP="$V10_DIR/.v10_preflight_verified.stamp"
if [ -s "$PREFLIGHT_STAMP" ] && [ "$PREFLIGHT_STAMP" -nt "$V10_DIR/v10_dataset_summary.json" ]; then
  echo "[V10-PIPELINE] Pre-Flight & Dual-Teacher Dry-Run already verified ($(cat "$PREFLIGHT_STAMP")); jumping straight to GPU stages."
else
  update_status "PREFLIGHT_VERIFICATION" "Verifying 100% audit_manifest PASS lock, dual-teacher 4096-ctx budgets, and 12L-768d student schema"
  "$PY" - << 'PYVERIFY'
from pathlib import Path
import json
from ml.train.train_student import build_student_config, load_jsonl_records, verify_audit_manifest

v10 = Path("ml/data_cache_v10")
summary = json.loads((v10 / "v10_dataset_summary.json").read_text(encoding="utf-8"))
assert summary["wildNoiseShortcutGate"]["shortcutGatePassed"] is True, f"Shortcut gate failed: {summary}"
cfg = build_student_config(num_adv_books=2400, num_adv_genres=16, arch="base")
tr = load_jsonl_records(v10 / "train.jsonl", cfg, split_name="train")
va = load_jsonl_records(v10 / "val.jsonl", cfg, split_name="val")
books = verify_audit_manifest(v10 / "audit_manifest.jsonl", tr, va)
print(f"[PREFLIGHT-OK] train={len(tr)} val={len(va)} verified_books={len(books)} shortcut_auc={summary['wildNoiseShortcutGate']['wildNoiseShortcutRocAuc']}")
PYVERIFY

  "$PY" ml/teacher/v10_distill_dual_teachers.py \
    --input "$V10_DIR/teacher_core.jsonl" \
    --manifest "$V10_DIR/teacher_models_manifest.json" \
    --dry-run
  date -Iseconds > "$PREFLIGHT_STAMP"
fi

# ------------------------------------------------------------------------------
# Stage D: Dual 4-Bit MLX Hybrid-Attention Teachers (Qwen3.5-35B-A3B + Qwen3.8-27B)
# ------------------------------------------------------------------------------
FUSED_LINES=0
if [ -s "$V10_DIR/teacher_soft_labels.jsonl" ]; then
  FUSED_LINES=$(wc -l < "$V10_DIR/teacher_soft_labels.jsonl" | tr -d ' ')
fi

if [ "$FUSED_LINES" -ge 7200 ]; then
  echo "[V10-PIPELINE] Stage D teacher_soft_labels.jsonl already complete ($FUSED_LINES lines); skipping distillation."
else
  update_status "STAGE_D_DUAL_TEACHER_DISTILL" "Distilling 7,200 core samples with Qwen3.5-35B-A3B-4bit + 1,500 hard samples with Qwen3.8-27B-4bit"
  "$PY" ml/teacher/v10_distill_dual_teachers.py \
    --input "$V10_DIR/teacher_core.jsonl" \
    --manifest "$V10_DIR/teacher_models_manifest.json" \
    --out-35b "$V10_DIR/teacher_soft_labels_35b.jsonl" \
    --out-27b "$V10_DIR/teacher_soft_labels_27b_arbiter.jsonl" \
    --out "$V10_DIR/teacher_soft_labels.jsonl" \
    --heads-35b "$V10_DIR/specialist_heads_35b.json" \
    --heads-27b "$V10_DIR/specialist_heads_27b.json" \
    --phase all \
    --arbiter-budget 1500 \
    --arbiter-weight 0.60 \
    --max-ctx-tokens 4096 \
    --max-test-tokens 1280 \
    --flush-every 5 \
    --resume
fi

# ------------------------------------------------------------------------------
# Stage E0: 12L-768d Bi-Encoder Representation Warmup
# ------------------------------------------------------------------------------
mkdir -p "$CKPT_DIR" "$CKPT_S2C_DIR"
if [ -s "$CKPT_DIR/stage0_best.pt" ] && [ -s "$CKPT_DIR/stage0_last.pt" ]; then
  echo "[V10-PIPELINE] Stage E0 (stage0_best.pt) already exists; skipping."
else
  update_status "STAGE_E0_BIENCODER_WARMUP" "Training 12L-768d Stage-0 bi-encoder warmup (360 steps)"
  "$PY" ml/train/train_student.py \
    --arch base \
    --stage 0 \
    --device mps \
    --amp \
    --grad-checkpointing \
    --num-adv-books 2400 \
    --drop-next-head \
    --train-path "$V10_DIR/train.jsonl" \
    --val-path "$V10_DIR/val.jsonl" \
    --audit-manifest "$V10_DIR/audit_manifest.jsonl" \
    --out-dir "$CKPT_DIR" \
    --batch-size 16 \
    --max-steps 360 \
    --backbone-lr 5e-5 \
    --lr 3e-4
fi

# ------------------------------------------------------------------------------
# Stage E1: 12L-768d Full Memory Rollout & Dual-Teacher Mechanistic Distillation (1024)
# ------------------------------------------------------------------------------
if [ -s "$CKPT_DIR/stage1_best.pt" ] && [ -s "$CKPT_DIR/stage1_last.pt" ]; then
  echo "[V10-PIPELINE] Stage E1 (stage1_best.pt) already exists; skipping."
else
  update_status "STAGE_E1_DISTILL_1024" "Training 12L-768d Stage-1 memory rollout & dual-teacher distillation (seq=1024, 1800 opt steps)"
  "$PY" ml/train/train_student.py \
    --arch base \
    --stage 1 \
    --device mps \
    --amp \
    --grad-checkpointing \
    --num-adv-books 2400 \
    --drop-next-head \
    --online-punct-jitter-prob 0.02 \
    --train-path "$V10_DIR/train.jsonl" \
    --val-path "$V10_DIR/val.jsonl" \
    --teacher-path "$V10_DIR/teacher_soft_labels.jsonl" \
    --audit-manifest "$V10_DIR/audit_manifest.jsonl" \
    --init-checkpoint "$CKPT_DIR/stage0_best.pt" \
    --out-dir "$CKPT_DIR" \
    --epochs 1 \
    --max-steps 1800 \
    --batch-size 8 \
    --grad-accum-steps 4 \
    --backbone-lr 2e-5 \
    --lr 3e-4 \
    --freeze-backbone-steps 100 \
    --grl-start 0.0 \
    --grl-end 0.35
fi

# ------------------------------------------------------------------------------
# Stage E2: 12L-768d Multi-Length [1280, 2048, 4096] Trajectory Curriculum
# ------------------------------------------------------------------------------
if [ -s "$CKPT_DIR/stage2_best.pt" ] && [ -s "$CKPT_DIR/stage2_last.pt" ]; then
  echo "[V10-PIPELINE] Stage E2 (stage2_best.pt) already exists; skipping."
else
  update_status "STAGE_E2_LONG_SEQ_4096" "Training 12L-768d Stage-2 long-sequence [1280, 2048, 4096] curriculum (600 opt steps)"
  "$PY" ml/train/train_student.py \
    --arch base \
    --stage 2 \
    --device mps \
    --amp \
    --grad-checkpointing \
    --num-adv-books 2400 \
    --drop-next-head \
    --online-punct-jitter-prob 0.02 \
    --train-path "$V10_DIR/train.jsonl" \
    --val-path "$V10_DIR/val.jsonl" \
    --teacher-path "$V10_DIR/teacher_soft_labels.jsonl" \
    --audit-manifest "$V10_DIR/audit_manifest.jsonl" \
    --init-checkpoint "$CKPT_DIR/stage1_best.pt" \
    --out-dir "$CKPT_DIR" \
    --epochs 1 \
    --max-steps 600 \
    --early-gate-step 300 \
    --batch-size 4 \
    --grad-accum-steps 8 \
    --backbone-lr 6e-6 \
    --lr 8e-5 \
    --mem-noise-max 0.03 \
    --grl-start 0.25 \
    --grl-end 0.50
fi

# ------------------------------------------------------------------------------
# Stage E2c: Rebalanced Layers 6..11 + Cold-Start & Low-FPR Polish
# ------------------------------------------------------------------------------
if [ -s "$CKPT_S2C_DIR/stage2_best.pt" ] && [ -s "$CKPT_S2C_DIR/stage2_last.pt" ]; then
  echo "[V10-PIPELINE] Stage E2c (v10_student_stage2c/stage2_best.pt) already exists; skipping."
else
  update_status "STAGE_E2C_LOWFPR_POLISH" "Training 12L-768d Stage-2c layers.6..11 low-FPR & wild-noise polish (240 opt steps)"
  "$PY" ml/train/train_student.py \
    --arch base \
    --stage 2 \
    --stage2c-mode \
    --device mps \
    --amp \
    --grad-checkpointing \
    --num-adv-books 2400 \
    --drop-next-head \
    --online-punct-jitter-prob 0.02 \
    --train-path "$V10_DIR/train.jsonl" \
    --val-path "$V10_DIR/val.jsonl" \
    --teacher-path "$V10_DIR/teacher_soft_labels.jsonl" \
    --audit-manifest "$V10_DIR/audit_manifest.jsonl" \
    --init-checkpoint "$CKPT_DIR/stage2_best.pt" \
    --out-dir "$CKPT_S2C_DIR" \
    --epochs 1 \
    --max-steps 240 \
    --early-gate-step 120 \
    --batch-size 4 \
    --grad-accum-steps 8 \
    --backbone-lr 1.2e-5 \
    --lr 3.5e-5 \
    --mem-noise-max 0.03
fi

# ------------------------------------------------------------------------------
# Stage F: L10+L11 FP32 Mixed-Precision INT8 ONNX Export, Val Calibration & 6-Suite Blind Eval
# ------------------------------------------------------------------------------
update_status "STAGE_F_CALIBRATE_AND_BLIND_EVAL" "Exporting L10+L11 FP32 INT8 ONNX, calibrating thresholds on val, and evaluating all blind suites + WildNoise-Stress"
"$PY" ml/eval/v10_eval_all_blind_suites.py \
  --run-calibrate \
  --checkpoint "$CKPT_S2C_DIR/stage2_best.pt" \
  --val-path "$V10_DIR/val.jsonl" \
  --full-chapter-val-path "$V10_DIR/val_full_chapter.jsonl" \
  --audit-manifest "$V10_DIR/audit_manifest.jsonl" \
  --exclude-last-n-layers 2 \
  --int8-onnx "$CKPT_DIR/calibrated/model_quantized.onnx" \
  --config-json "$CKPT_DIR/calibrated/config.json" \
  --out-dir "$CKPT_DIR/blind_eval"

update_status "V10_PIPELINE_ALL_COMPLETED" "All V10 stages (C -> D -> E0/E1/E2/E2c -> F 6-suite blind eval) completed successfully"
echo "[V10-PIPELINE] ALL STAGES COMPLETED SUCCESSFULLY at $(date -Iseconds)!"
