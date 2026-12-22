#!/usr/bin/env python3
"""Zero-CPU Post-3000 Stage A -> Stage B1 -> Stage B2 Automatic Handoff Watcher.

Strictly enforces the decoupling principle:
  1. While Stage A is still downloading (< 3,000 raw books or status != RAW_DOWNLOAD_COMPLETED),
     does ZERO cleaning, ZERO disk scans on `raw_complete_books.jsonl`, and sleeps quietly (10s interval).
  2. Immediately upon `status == "RAW_DOWNLOAD_COMPLETED"` and `rawCompleteBooks >= 3000`,
     launches Stage B1 (`v10_clean_seven_gates.py --workers 8`), then Stage B2
     (`v10_deep_corpus_verifier.py --random-books 60`) using `.venv-ml/bin/python`.
  3. HARD-STOPS at `STAGE_B_COMPLETED_AWAITING_MANUAL_REVIEW` — never launches dataset build,
     teacher distillation, or student training before human review confirmation.
"""

from __future__ import annotations

from datetime import datetime, timezone
import fcntl
import json
import os
from pathlib import Path
import subprocess
import sys
import time

REPO_ROOT = Path(__file__).resolve().parents[2]
V10_DIR = REPO_ROOT / "ml/data_cache_v10"
VENV_PY = REPO_ROOT / ".venv-ml/bin/python"
PYTHON_EXE = str(VENV_PY) if VENV_PY.is_file() else sys.executable


def _write_status(payload: dict) -> None:
    payload["updatedAt"] = datetime.now(timezone.utc).isoformat()
    st_path = V10_DIR / "stage_b_status.json"
    tmp = st_path.with_name(f"stage_b_status.json.tmp.{os.getpid()}")
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(str(tmp), str(st_path))


def main() -> None:
    V10_DIR.mkdir(parents=True, exist_ok=True)
    lock_path = V10_DIR / ".v10_stage_b_handoff.lock"
    lock_fh = lock_path.open("a+", encoding="utf-8")
    try:
        fcntl.flock(lock_fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        print("[v10-handoff] watcher already active; exiting duplicate.", flush=True)
        return

    lp_path = V10_DIR / "live_progress.json"
    raw_path = V10_DIR / "raw_complete_books.jsonl"
    b1_log = V10_DIR / "v10_stage_b1_clean.log"
    b2_log = V10_DIR / "v10_stage_b2_verify.log"

    _write_status(
        {
            "phase": "WAITING_FOR_STAGE_A_3000_COMPLETION",
            "watcherPid": os.getpid(),
            "pythonExe": PYTHON_EXE,
            "cleaningStarted": False,
            "note": "Zero-CPU idle polling live_progress.json every 10s; strictly waiting for RAW_DOWNLOAD_COMPLETED (3000 books).",
        }
    )

    while True:
        try:
            if lp_path.is_file():
                lp = json.loads(lp_path.read_text(encoding="utf-8"))
                status = str(lp.get("status") or "")
                raw_books = int(lp.get("rawCompleteBooks") or 0)
                target_books = int(lp.get("targetRawBooks") or 3000)
                if status == "RAW_DOWNLOAD_COMPLETED" and raw_books >= target_books:
                    break
        except Exception:
            pass
        time.sleep(10.0)

    with raw_path.open("rb") as f_rb:
        raw_lines = sum(1 for _ in f_rb)

    t_b1 = time.monotonic()
    _write_status(
        {
            "phase": "RUNNING_STAGE_B1_SEVEN_GATE_CLEANER",
            "watcherPid": os.getpid(),
            "pythonExe": PYTHON_EXE,
            "cleaningStarted": True,
            "rawMasterLinesVerified": raw_lines,
            "stageB1StartedAt": datetime.now(timezone.utc).isoformat(),
            "logPath": str(b1_log),
        }
    )

    cmd_b1 = [
        PYTHON_EXE,
        "-u",
        str(REPO_ROOT / "ml/data/v10_clean_seven_gates.py"),
        "--shards",
        str(raw_path),
        "--out-dir",
        str(V10_DIR),
        "--workers",
        "8",
    ]
    with b1_log.open("w", encoding="utf-8") as fb1:
        rc_b1 = subprocess.call(cmd_b1, cwd=str(REPO_ROOT), stdout=fb1, stderr=subprocess.STDOUT)

    if rc_b1 != 0:
        _write_status(
            {
                "phase": "STAGE_B1_FAILED",
                "returnCode": rc_b1,
                "logPath": str(b1_log),
            }
        )
        sys.exit(rc_b1)

    b1_elapsed = round(time.monotonic() - t_b1, 2)
    t_b2 = time.monotonic()
    _write_status(
        {
            "phase": "RUNNING_STAGE_B2_DEEP_8D_VERIFIER",
            "watcherPid": os.getpid(),
            "pythonExe": PYTHON_EXE,
            "cleaningStarted": True,
            "stageB1ElapsedSeconds": b1_elapsed,
            "stageB2StartedAt": datetime.now(timezone.utc).isoformat(),
            "logPath": str(b2_log),
        }
    )

    cmd_b2 = [
        PYTHON_EXE,
        "-u",
        str(REPO_ROOT / "ml/data/v10_deep_corpus_verifier.py"),
        "--raw",
        str(raw_path),
        "--clean-dir",
        str(V10_DIR),
        "--random-books",
        "60",
    ]
    with b2_log.open("w", encoding="utf-8") as fb2:
        rc_b2 = subprocess.call(cmd_b2, cwd=str(REPO_ROOT), stdout=fb2, stderr=subprocess.STDOUT)

    if rc_b2 != 0:
        _write_status(
            {
                "phase": "STAGE_B2_FAILED",
                "returnCode": rc_b2,
                "logPath": str(b2_log),
            }
        )
        sys.exit(rc_b2)

    b2_elapsed = round(time.monotonic() - t_b2, 2)
    _write_status(
        {
            "phase": "STAGE_B_COMPLETED_AWAITING_MANUAL_REVIEW",
            "cleaningStarted": True,
            "stageB1ElapsedSeconds": b1_elapsed,
            "stageB2ElapsedSeconds": b2_elapsed,
            "manualReviewGateLocked": True,
            "cleanCorpusPath": str(V10_DIR / "clean_complete_1200.jsonl"),
            "manualReviewReportPath": str(V10_DIR / "manual_review_report.md"),
            "deepAuditReportPath": str(V10_DIR / "deep_edge_and_random_audit_report.md"),
        }
    )


if __name__ == "__main__":
    main()
