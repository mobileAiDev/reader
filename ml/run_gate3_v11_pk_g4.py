#!/usr/bin/env python3
"""End-to-End Gate 3 Autonomous Supervisor on 96GB G4 (`v11g4`):
Trains `NovelGuard-V11` on `Qwen/Qwen4-35B-A3B-FP8` + Zero-Leakage `NovelBase-Base (12L-768d, v9)`
and runs the identical 6-Suite Blind + 4-Track Real-World Head-to-Head PK against `NovelGuard-V10`.
"""

from __future__ import annotations

import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import time
import traceback

READER = Path("/content/reader")
V10_DRIVE = Path("/content/drive/MyDrive/reader_v10_cloud")
V11_RUNS = Path("/content/drive/MyDrive/reader_v11_runs/novel_guard_v11")
LOG_PATH = Path("/content/gate3_v11_pk.log")
FAIL_STAMP = Path("/content/gate3_v11_failed.stamp")


def log(msg: str) -> None:
    ts = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    line = f"[{ts}] {msg}\n"
    V11_RUNS.mkdir(parents=True, exist_ok=True)
    with LOG_PATH.open("a", encoding="utf-8") as f:
        f.write(line)
        f.flush()
    try:
        shutil.copy2(LOG_PATH, V11_RUNS / "gate3_v11_pk.log")
    except Exception:
        pass
    print(line, end="", flush=True)


def mirror_file(src: Path, dst_rel: str) -> None:
    if not src.is_file():
        return
    dst = V11_RUNS / dst_rel
    dst.parent.mkdir(parents=True, exist_ok=True)
    tmp = dst.with_name(dst.name + ".tmp")
    shutil.copy2(src, tmp)
    os.replace(tmp, dst)
    log(f"[MIRROR] {src} -> {dst} ({dst.stat().st_size / 1048576:.2f} MiB)")


def wc_lines(p: Path) -> int:
    if not p.is_file():
        return 0
    with p.open("rb") as fh:
        return sum(1 for _ in fh)


def run_step(name: str, stamp_name: str, cmd: list[str], env: dict[str, str]) -> None:
    stamp = V11_RUNS / "stamps" / stamp_name
    stamp.parent.mkdir(parents=True, exist_ok=True)
    if stamp.is_file():
        log(f"=== [SKIP] {name} (stamp exists: {stamp}) ===")
        return
    log(f"=== [START] {name}: {' '.join(cmd)} ===")
    t0 = time.monotonic()
    with LOG_PATH.open("a", encoding="utf-8") as lf:
        proc = subprocess.Popen(cmd, cwd=str(READER), env=env, stdout=lf, stderr=subprocess.STDOUT)
        while proc.poll() is None:
            time.sleep(20)
            try:
                shutil.copy2(LOG_PATH, V11_RUNS / "gate3_v11_pk.log")
            except Exception:
                pass
        rc = proc.returncode
    elapsed = time.monotonic() - t0
    log(f"=== [END] {name} rc={rc} elapsed={elapsed:.1f}s ===")
    if rc != 0:
        FAIL_STAMP.write_text(f"{name} failed with rc={rc}\n", encoding="utf-8")
        sys.exit(rc)
    stamp.write_text(f"OK elapsed={elapsed:.1f}s ts={time.time()}\n", encoding="utf-8")


def stage_real_world_corpora() -> None:
    log("=== [G3.0] Staging 4-Track Real-World Evaluation Corpora & V10 Scripts ===")
    out_dir = Path("/content/real_eval_corpora")
    out_dir.mkdir(parents=True, exist_ok=True)
    drv_corp = V10_DRIVE / "corpora"

    # Copy Stage G script to /content/run_stage_g_real_world_challenge.py
    src_g = V10_DRIVE / "scripts/run_stage_g_real_world_challenge.py"
    if src_g.is_file():
        shutil.copy2(src_g, "/content/run_stage_g_real_world_challenge.py")

    # Extract Track 1 real App bookshelf tar if not extracted
    r1_dir = out_dir / "r1_real_app_bookshelf"
    r1_tar = drv_corp / "r1_real_app_bookshelf.tar.gz"
    if r1_tar.is_file() and not (r1_dir / "book_manifest_rel.tsv").is_file():
        r1_dir.mkdir(parents=True, exist_ok=True)
        log(f"Extracting {r1_tar} -> {r1_dir}")
        with tarfile.open(r1_tar, "r:gz") as tf:
            tf.extractall(r1_dir)

    # Symlink remaining corpora files (r2_*, r3_*, r5_*) directly from mounted Drive to preserve NVMe space
    for p in sorted(drv_corp.iterdir()):
        if p.is_file() and (p.name.startswith(("r2_", "r3_", "r5_"))):
            dst = out_dir / p.name
            if not dst.exists():
                os.symlink(str(p), str(dst))
    log(f"[G3.0] Real-world corpora ready under {out_dir} ({len(list(out_dir.iterdir()))} items)")


def main() -> None:
    try:
        if FAIL_STAMP.exists():
            FAIL_STAMP.unlink()
        V11_RUNS.mkdir(parents=True, exist_ok=True)
        env = os.environ.copy()
        env["PYTHONPATH"] = str(READER)
        env["HF_HOME"] = "/content/hf_cache"
        env["HF_HUB_DISABLE_IMPLICIT_TOKEN"] = "1"
        env["HF_XET_HIGH_PERFORMANCE"] = "1"
        env["PYTORCH_CUDA_ALLOC_CONF"] = "expandable_segments:True"
        env["PYTHONUNBUFFERED"] = "1"

        stage_real_world_corpora()

        # ------------------------------------------------------------------
        # Step 1: Zero-Leakage NovelBase-Base (12L-768d, tokenizer_mode=v9) CPT
        # ------------------------------------------------------------------
        cpt_dir = V11_RUNS / "novel_base_cpt"
        cpt_best = cpt_dir / "novel_base_base_v9_best.pt"
        cpt_last = cpt_dir / "novel_base_base_v9_last.pt"
        cpt_cmd = [
            sys.executable, "-u", "ml/train/train_novel_base_cpt.py",
            "--arch", "base",
            "--tokenizer-mode", "v9",
            "--device", "cuda",
            "--amp",
            "--clean-zst", "/content/corpora/clean_complete_v10/clean_complete_1200.jsonl.zst",
            "--split-index", "ml/data_cache_prep/book_split_index.json",
            "--confusion-json", "ml/data_cache_prep/confusion_tables.json",
            "--pretrained-bin", "/content/roformer_base.bin",
            "--out-dir", str(cpt_dir),
            "--seq-len", "1024",
            "--batch-size", "32",
            "--grad-accum-steps", "1",
            "--max-steps", "8000",
            "--eval-every", "1000",
            "--log-every", "100",
            "--lr", "1.0e-4",
        ]
        if cpt_last.is_file() and not (V11_RUNS / "stamps/g3_1_cpt_base_v9.done").is_file():
            cpt_cmd.extend(["--resume", str(cpt_last)])
        run_step("G3.1_NOVELBASE_BASE_12L_V9_CPT", "g3_1_cpt_base_v9.done", cpt_cmd, env)
        assert cpt_best.is_file(), f"Missing {cpt_best} after G3.1!"

        # ------------------------------------------------------------------
        # Step 2: Qwen/Qwen4-35B-A3B-FP8 Mechanistic Teacher Distillation (7,200) + Dual-Teacher Fusion
        # ------------------------------------------------------------------
        out_qwen4_35b = V11_RUNS / "teacher_soft_labels_qwen4_35b.jsonl"
        heads_qwen4_35b = V11_RUNS / "specialist_heads_qwen4_35b.json"
        out_27b = READER / "ml/data_cache_v10/teacher_soft_labels_27b_bf16.jsonl"
        out_fused_v11 = READER / "ml/data_cache_v10/teacher_soft_labels_v11.jsonl"

        if wc_lines(out_qwen4_35b) < 7200:
            # Remove stamp if incomplete so --resume finishes cleanly
            (V11_RUNS / "stamps/g3_2a_qwen4_35b_distill.done").unlink(missing_ok=True)
        run_step(
            "G3.2a_QWEN4_35B_MECHANISTIC_DISTILL_7200",
            "g3_2a_qwen4_35b_distill.done",
            [
                sys.executable, "-u", "ml/teacher/v10_distill_dual_teachers_cuda.py",
                "--phase", "primary-35b",
                "--primary-model", "Qwen/Qwen4-35B-A3B-FP8",
                "--dtype", "auto",
                "--input", "ml/data_cache_v10/teacher_core.jsonl",
                "--out-35b", str(out_qwen4_35b),
                "--heads-35b", str(heads_qwen4_35b),
                "--max-ctx-tokens", "4096",
                "--max-test-tokens", "2048",
                "--prior-batch-size", "16",
                "--flush-every", "25",
                "--resume",
            ],
            env,
        )
        n_q4 = wc_lines(out_qwen4_35b)
        assert n_q4 >= 7200, f"Expected >=7200 Qwen4-35B teacher labels, got {n_q4}"

        run_step(
            "G3.2b_FUSE_QWEN4_35B_AND_QWEN38_27B",
            "g3_2b_fuse_v11.done",
            [
                sys.executable, "-u", "ml/teacher/v10_distill_dual_teachers_cuda.py",
                "--phase", "fuse-only",
                "--arbiter-weight", "0.50",
                "--input", "ml/data_cache_v10/teacher_core.jsonl",
                "--out-35b", str(out_qwen4_35b),
                "--out-27b", str(out_27b),
                "--out", str(out_fused_v11),
            ],
            env,
        )
        mirror_file(out_fused_v11, "teacher_soft_labels_v11.jsonl")

        # ------------------------------------------------------------------
        # Step 3: NovelGuard-V11 4-Phase Student Curriculum (E0 -> E1 -> E2 -> E2c)
        # ------------------------------------------------------------------
        student_stages = [
            (
                "G3.3_E0_BIENCODER_FROM_NOVELBASE_V9",
                "g3_3_e0.done",
                [
                    sys.executable, "-u", "ml/train/train_student.py",
                    "--arch", "base", "--stage", "0",
                    "--device", "cuda", "--amp", "--num-adv-books", "2400", "--drop-next-head",
                    "--init-checkpoint", str(cpt_best),
                    "--train-path", "ml/data_cache_v10/train.jsonl",
                    "--val-path", "ml/data_cache_v10/val.jsonl",
                    "--audit-manifest", "ml/data_cache_v10/audit_manifest.jsonl",
                    "--out-dir", "ml/checkpoints/v11_student",
                    "--batch-size", "32", "--max-steps", "720", "--backbone-lr", "5e-5", "--lr", "3e-4",
                ],
                READER / "ml/checkpoints/v11_student/stage0_best.pt",
                "checkpoints/stage0_best.pt",
            ),
            (
                "G3.3_E1_STAGE1_QWEN4_DISTILL",
                "g3_3_e1.done",
                [
                    sys.executable, "-u", "ml/train/train_student.py",
                    "--arch", "base", "--stage", "1",
                    "--device", "cuda", "--amp", "--num-adv-books", "2400", "--drop-next-head",
                    "--online-punct-jitter-prob", "0.02",
                    "--train-path", "ml/data_cache_v10/train.jsonl",
                    "--val-path", "ml/data_cache_v10/val.jsonl",
                    "--teacher-path", str(out_fused_v11),
                    "--audit-manifest", "ml/data_cache_v10/audit_manifest.jsonl",
                    "--init-checkpoint", "ml/checkpoints/v11_student/stage0_best.pt",
                    "--out-dir", "ml/checkpoints/v11_student",
                    "--epochs", "2", "--max-steps", "0", "--batch-size", "16", "--grad-accum-steps", "2",
                    "--backbone-lr", "2e-5", "--lr", "3e-4", "--freeze-backbone-steps", "120",
                    "--grl-start", "0.0", "--grl-end", "0.35",
                ],
                READER / "ml/checkpoints/v11_student/stage1_best.pt",
                "checkpoints/stage1_best.pt",
            ),
            (
                "G3.3_E2_STAGE2_LONG_SEQ_CURRICULUM",
                "g3_3_e2.done",
                [
                    sys.executable, "-u", "ml/train/train_student.py",
                    "--arch", "base", "--stage", "2",
                    "--device", "cuda", "--amp", "--grad-checkpointing", "--num-adv-books", "2400", "--drop-next-head",
                    "--online-punct-jitter-prob", "0.02",
                    "--train-path", "ml/data_cache_v10/train.jsonl",
                    "--val-path", "ml/data_cache_v10/val.jsonl",
                    "--teacher-path", str(out_fused_v11),
                    "--audit-manifest", "ml/data_cache_v10/audit_manifest.jsonl",
                    "--init-checkpoint", "ml/checkpoints/v11_student/stage1_best.pt",
                    "--out-dir", "ml/checkpoints/v11_student",
                    "--epochs", "2", "--max-steps", "1600", "--early-gate-step", "600",
                    "--batch-size", "8", "--grad-accum-steps", "4",
                    "--backbone-lr", "6e-6", "--lr", "8e-5", "--mem-noise-max", "0.03",
                    "--grl-start", "0.25", "--grl-end", "0.50",
                ],
                READER / "ml/checkpoints/v11_student/stage2_best.pt",
                "checkpoints/stage2_best.pt",
            ),
            (
                "G3.3_E2C_STAGE2C_POLISH",
                "g3_3_e2c.done",
                [
                    sys.executable, "-u", "ml/train/train_student.py",
                    "--arch", "base", "--stage", "2", "--stage2c-mode",
                    "--device", "cuda", "--amp", "--grad-checkpointing", "--num-adv-books", "2400", "--drop-next-head",
                    "--online-punct-jitter-prob", "0.02",
                    "--train-path", "ml/data_cache_v10/train.jsonl",
                    "--val-path", "ml/data_cache_v10/val.jsonl",
                    "--teacher-path", str(out_fused_v11),
                    "--audit-manifest", "ml/data_cache_v10/audit_manifest.jsonl",
                    "--init-checkpoint", "ml/checkpoints/v11_student/stage2_best.pt",
                    "--out-dir", "ml/checkpoints/v11_student_stage2c",
                    "--epochs", "1", "--max-steps", "600", "--early-gate-step", "250",
                    "--batch-size", "8", "--grad-accum-steps", "4",
                    "--backbone-lr", "1.2e-5", "--lr", "3.5e-5", "--mem-noise-max", "0.03",
                ],
                READER / "ml/checkpoints/v11_student_stage2c/stage2_best.pt",
                "checkpoints/stage2c_best.pt",
            ),
        ]
        for s_name, s_stamp, s_cmd, ckpt_src, ckpt_dst in student_stages:
            # If resuming after Drive restore where stamp exists, ensure local ckpt_src exists
            if (V11_RUNS / "stamps" / s_stamp).is_file() and not ckpt_src.is_file() and (V11_RUNS / ckpt_dst).is_file():
                ckpt_src.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(V11_RUNS / ckpt_dst, ckpt_src)
            run_step(s_name, s_stamp, s_cmd, env)
            mirror_file(ckpt_src, ckpt_dst)

        # ------------------------------------------------------------------
        # Step 4: Stage F1 + F2 + G (4-Track Real-World Exam) + V11 vs V10 PK Scorecard
        # ------------------------------------------------------------------
        run_step(
            "G3.4_CALIBRATE_BLIND_4TRACK_AND_V11_VS_V10_PK",
            "g3_4_fg_pk.done",
            [sys.executable, "-u", "ml/eval/run_v11_fg_and_pk_g4.py"],
            env,
        )
        log("=== [ALL GATE 3 STAGES & V11 vs V10 PK COMPLETE!] ===")
    except Exception:
        tb = traceback.format_exc()
        log("[GATE-3 FATAL EXCEPTION]\n" + tb)
        FAIL_STAMP.write_text(tb, encoding="utf-8")
        sys.exit(1)


if __name__ == "__main__":
    main()
