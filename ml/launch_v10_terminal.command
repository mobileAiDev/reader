#!/bin/bash
set -euo pipefail

REPO="/Users/macbook/Documents/project/reader"
cd "$REPO"

PID_FILE="$REPO/ml/data_cache_v10/v10_pipeline.pid"
LOG_FILE="$REPO/ml/data_cache_v10/v10_pipeline_live.log"

if [ -f "$PID_FILE" ]; then
  OLD_PID="$(cat "$PID_FILE" 2>/dev/null || true)"
  if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
    echo "[V10] 训练流水线已在运行中 (PID=$OLD_PID)，无需重复启动。"
    exit 0
  fi
fi

export HF_HUB_OFFLINE=1
export TRANSFORMERS_OFFLINE=1
export PYTHONUNBUFFERED=1

echo "=================================================================="
echo "[V10] 正在启动本机 Apple Silicon GPU 离线训练与盲测流水线（已开启 caffeinate 防休眠）"
echo "⚠️ 重要：请将此终端窗口【最小化 (⌘M) 或隐藏 (⌘H)】，切勿关闭窗口！"
echo "   （关闭窗口会触发 macOS Terminal 向窗口进程组发送 SIGTERM 终止 GPU 训练）"
echo "=================================================================="

/usr/bin/caffeinate -dimsu /bin/bash "$REPO/ml/run_v10_autonomous_pipeline.sh" 2>&1 | /usr/bin/tee -a "$LOG_FILE"
