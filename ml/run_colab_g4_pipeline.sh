#!/usr/bin/env bash
# Turnkey Colab G4 Training Pipeline for Reader v6.10
# (Qwen4-35B-A3B-FP8 Teacher + NovelBase CPT + NovelProofread-6L + Compact Selective QUInt8 ONNX)
set -euo pipefail

export REPO_SRC="${REPO_SRC:-/content/drive/MyDrive/reader_v11_workspace/reader}"
export REPO_DIR="${REPO_DIR:-/content/reader}"
export DRIVE_CORPORA_ROOT="${DRIVE_CORPORA_ROOT:-/content/drive/MyDrive/reader_v10_cloud/corpora}"
export LOCAL_CORPORA_ROOT="${LOCAL_CORPORA_ROOT:-/content/corpora}"
export DRIVE_RUNS_ROOT="${DRIVE_RUNS_ROOT:-/content/drive/MyDrive/reader_v11_runs}"
export HF_HOME="${HF_HOME:-/content/hf_cache}"
export HF_HUB_ENABLE_HF_TRANSFER="${HF_HUB_ENABLE_HF_TRANSFER:-1}"
export HF_XET_HIGH_PERFORMANCE="${HF_XET_HIGH_PERFORMANCE:-1}"
export VLLM_WORKER_MULTIPROC_METHOD="${VLLM_WORKER_MULTIPROC_METHOD:-spawn}"
export TEACHER_MODEL_ID="${TEACHER_MODEL_ID:-Qwen/Qwen4-35B-A3B-FP8}"
export RUN_V9_BASE_CPT="${RUN_V9_BASE_CPT:-0}"
export RUN_HOLDOUT_CLEAN="${RUN_HOLDOUT_CLEAN:-0}"

echo "=== [0/5] System Deps, Local NVMe Staging, Disk Check ==="
df -h /content
mkdir -p "${HF_HOME}" "${LOCAL_CORPORA_ROOT}/clean_complete_v10" "${DRIVE_RUNS_ROOT}/novel_base_cpt" "${DRIVE_RUNS_ROOT}/proofread_6l"

if ! command -v zstd >/dev/null 2>&1; then
  apt-get update -qq && apt-get install -y -qq zstd
fi
pip install -q --upgrade "transformers>=5.0" huggingface_hub hf_transfer zstandard onnx onnxruntime "vllm>=0.8" || \
  pip install -q --upgrade "transformers>=5.0" huggingface_hub hf_transfer zstandard onnx onnxruntime

# Copy repo & read-only mother corpus to local NVMe SSD for 10x I/O speed
if [[ "${REPO_SRC}" != "${REPO_DIR}" && -d "${REPO_SRC}" ]]; then
  rsync -a --delete --exclude '.git' --exclude '.venv*' --exclude 'ml/data_cache_corpora' "${REPO_SRC}/" "${REPO_DIR}/"
fi
export PYTHONPATH="${REPO_DIR}:${PYTHONPATH:-}"
cd "${REPO_DIR}"

MOTHER_SRC="${DRIVE_CORPORA_ROOT}/clean_complete_v10/clean_complete_1200.jsonl.zst"
MOTHER_LOCAL="${LOCAL_CORPORA_ROOT}/clean_complete_v10/clean_complete_1200.jsonl.zst"
if [[ -f "${MOTHER_SRC}" && ! -f "${MOTHER_LOCAL}" ]]; then
  cp "${MOTHER_SRC}" "${MOTHER_LOCAL}"
fi
ACTIVE_MOTHER="${MOTHER_LOCAL}"
[[ -f "${ACTIVE_MOTHER}" ]] || ACTIVE_MOTHER="${MOTHER_SRC}"

echo "=== [1/5] GPU & Manifest SHA-256 Preflight Verification ==="
ACTIVE_MOTHER="${ACTIVE_MOTHER}" python3 - << 'PY'
import hashlib, json, os
from pathlib import Path
import torch

assert torch.cuda.is_available(), "CUDA GPU not detected! Select Colab G4 (96GB) runtime."
dev_name = torch.cuda.get_device_name(0)
vram_gb = torch.cuda.get_device_properties(0).total_memory / (1024 ** 3)
print(f"[GPU] {dev_name} | VRAM={vram_gb:.1f} GiB | BF16={torch.cuda.is_bf16_supported()}")

manifest_p = Path("ml/data_cache_prep/colab_g4_upload_manifest.json")
assert manifest_p.is_file(), f"Missing {manifest_p}"
manifest = json.loads(manifest_p.read_text(encoding="utf-8"))
assert manifest.get("deep_audit_status") == "PASS", f"Manifest audit != PASS: {manifest.get('deep_audit_status')}"

for item in manifest["new_prep_upload_artifacts"]:
    p = Path(item["path"])
    assert p.is_file() and p.stat().st_size > 0, f"Missing/empty artifact: {p}"
    expected_sha = item.get("sha256")
    if expected_sha:
        h = hashlib.sha256()
        with p.open("rb") as fh:
            for chunk in iter(lambda: fh.read(1024 * 1024), b""):
                h.update(chunk)
        actual_sha = h.hexdigest()
        assert actual_sha == expected_sha, f"SHA-256 mismatch for {p}: got {actual_sha} != {expected_sha}"
    print(f"  [OK SHA256] {item['key']:28s} -> {p.stat().st_size / 1048576:7.2f} MiB")

mother = Path(os.environ["ACTIVE_MOTHER"])
assert mother.is_file() and mother.stat().st_size > 0, f"Missing mother corpus: {mother}"
print(f"  [OK MOTHER] {mother} -> {mother.stat().st_size / 1048576:7.2f} MiB")
PY

echo "=== [2/5] Stage 1a: NovelBase-Small Zero-Leakage CPT (proofread tokenizer, --resume) ==="
CPT_RESUME_ARG=()
[[ -f "${DRIVE_RUNS_ROOT}/novel_base_cpt/novel_base_small_last.pt" ]] && \
  CPT_RESUME_ARG=(--resume "${DRIVE_RUNS_ROOT}/novel_base_cpt/novel_base_small_last.pt")
python3 ml/train/train_novel_base_cpt.py \
  --arch small --tokenizer-mode proofread \
  --device cuda --amp \
  --clean-zst "${ACTIVE_MOTHER}" \
  --split-index ml/data_cache_prep/book_split_index.json \
  --confusion-json ml/data_cache_prep/confusion_tables.json \
  --batch-size 32 --grad-accum-steps 2 --max-steps 12000 --val-blocks 237 \
  --out-dir "${DRIVE_RUNS_ROOT}/novel_base_cpt" \
  ${CPT_RESUME_ARG[@]+"${CPT_RESUME_ARG[@]}"}

if [[ "${RUN_V9_BASE_CPT}" == "1" ]]; then
  echo "=== [2b/5] Optional Stage 1b: NovelBase-Base CPT (v9 tokenizer, for NovelGuard-V11) ==="
  CPT_V9_RESUME=()
  [[ -f "${DRIVE_RUNS_ROOT}/novel_base_cpt/novel_base_base_v9_last.pt" ]] && \
    CPT_V9_RESUME=(--resume "${DRIVE_RUNS_ROOT}/novel_base_cpt/novel_base_base_v9_last.pt")
  python3 ml/train/train_novel_base_cpt.py \
    --arch base --tokenizer-mode v9 \
    --device cuda --amp \
    --clean-zst "${ACTIVE_MOTHER}" \
    --split-index ml/data_cache_prep/book_split_index.json \
    --confusion-json ml/data_cache_prep/confusion_tables.json \
    --batch-size 16 --grad-accum-steps 4 --max-steps 15000 --val-blocks 237 \
    --out-dir "${DRIVE_RUNS_ROOT}/novel_base_cpt" \
    ${CPT_V9_RESUME[@]+"${CPT_V9_RESUME[@]}"}
fi

echo "=== [3/5] Stage 2a: 64-Sample Probe for ${TEACHER_MODEL_ID} ==="
DISTILL_BACKEND="auto"
if ! python3 ml/teacher/distill_proofread_35b_cuda.py \
  --model-id "${TEACHER_MODEL_ID}" --backend auto --dtype auto \
  --batch-size 8 --max-samples 64 --flush-every 32 --no-resume \
  --input-zst ml/data_cache_prep/noise_banks/wild_compound_dirty_for_35b.jsonl.zst \
  --out-zst /tmp/probe_qwen4.jsonl.zst \
  --report-json /tmp/probe_qwen4_report.json; then
  echo "[WARN] auto/vllm probe failed; retrying with --backend hf --dtype auto"
  DISTILL_BACKEND="hf"
fi
rm -f /tmp/probe_qwen4.jsonl.zst /tmp/probe_qwen4*.progress.jsonl /tmp/probe_qwen4_report.json

echo "=== [3b/5] Stage 2: Full ${TEACHER_MODEL_ID} Wild Proofreading Distillation (Drive Flush + Resume) ==="
python3 ml/teacher/distill_proofread_35b_cuda.py \
  --task wild_distill \
  --model-id "${TEACHER_MODEL_ID}" --backend "${DISTILL_BACKEND}" --dtype auto \
  --batch-size 8 --flush-every 50 --resume \
  --input-zst ml/data_cache_prep/noise_banks/wild_compound_dirty_for_35b.jsonl.zst \
  --out-zst "${DRIVE_RUNS_ROOT}/proofread_35b_wild_distilled.jsonl.zst" \
  --report-json "${DRIVE_RUNS_ROOT}/proofread_35b_rejection_report.json"

if [[ "${RUN_HOLDOUT_CLEAN}" == "1" ]]; then
  echo "=== [3c/5] Optional Stage 2b: ${TEACHER_MODEL_ID} Holdout Cleaning Audit ==="
  python3 ml/teacher/distill_proofread_35b_cuda.py \
    --task holdout_clean \
    --model-id "${TEACHER_MODEL_ID}" --backend "${DISTILL_BACKEND}" --dtype auto \
    --batch-size 8 --flush-every 100 --resume \
    --input-zst ml/data_cache_prep/proofread_datasets/proofread_zero_edit_holdout.jsonl.zst \
    --out-zst "${DRIVE_RUNS_ROOT}/proofread_zero_edit_holdout_qwen4_clean.jsonl.zst" \
    --report-json "${DRIVE_RUNS_ROOT}/holdout_clean_report.json"
fi

echo "=== [4/5] Stage 3: NovelProofread-6L Training (--resume) + Selective QUInt8 Compact ONNX Export ==="
PRF_RESUME_ARG=()
[[ -f "${DRIVE_RUNS_ROOT}/proofread_6l/proofread_6l_last.pt" ]] && \
  PRF_RESUME_ARG=(--resume "${DRIVE_RUNS_ROOT}/proofread_6l/proofread_6l_last.pt")
python3 ml/train/train_proofread_6l.py \
  --arch small --device cuda --amp \
  --init-ckpt "${DRIVE_RUNS_ROOT}/novel_base_cpt/novel_base_small_best.pt" \
  --distilled-wild-zst "${DRIVE_RUNS_ROOT}/proofread_35b_wild_distilled.jsonl.zst" \
  --wild-oversample 3 \
  --batch-size 64 --epochs 3 \
  --max-candidates 64 \
  --max-val-samples 16000 --eval-val-subset 3000 --eval-every 2000 \
  --max-holdout-samples 10000 \
  --out-dir "${DRIVE_RUNS_ROOT}/proofread_6l" \
  --export-onnx "${DRIVE_RUNS_ROOT}/proofread_6l/novel_proofread_6l.onnx" \
  ${PRF_RESUME_ARG[@]+"${PRF_RESUME_ARG[@]}"}

echo "=== [5/5] ALL STAGES COMPLETE! Artifacts saved under ${DRIVE_RUNS_ROOT} ==="
