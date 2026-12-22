#!/usr/bin/env python3
"""Shared A100 Exact-FP32 + Real-INT8 CPU ORT Hybrid Evaluation Engine for V10 Stage F & G.

Strict numerical parity guarantees:
  - Disables TF32 matmul/cuDNN on CUDA so PyTorch FP32 matches unpadded batch=1 ONNX FP32 (<1e-4).
  - Reuses calibrate._pack_ort_inputs, _build_pred_record, _should_retry_full_resolution,
    and sequential 4-anchor memory rollout semantics identically.
  - Variable-length padded batch outputs are sliced per sample using P_real = para_positions.shape[1],
    preserving cut_logits[:, -1:] (no_cut_logit) at the tail index.
  - Real INT8 CPU ORT verification shards by book_id across isolated subprocesses with
    intra_op_num_threads=1 and inter_op_num_threads=1 (zero OpenMP contention, zero SemLock).
"""

from __future__ import annotations

from collections import defaultdict
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np
import onnxruntime as ort
import torch

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.model.novel_guard_net import (  # noqa: E402
    ONNX_INPUT_NAMES,
    ONNX_OUTPUT_NAMES,
    NovelGuardNet,
)
from ml.model.tokenizer import V9Tokenizer, get_default_tokenizer  # noqa: E402
from ml.train import calibrate as cal_mod  # noqa: E402
from ml.train.train_student import _split_anchor_paragraphs  # noqa: E402

PARA_SEQ_OUTPUTS = ("para_contam_logits", "para_gain_pred", "para_probe_summary")


def configure_strict_fp32() -> None:
    """Disable TF32 so CUDA FP32 matmuls/convs match CPU ONNX FP32 tightly."""
    if torch.cuda.is_available():
        torch.backends.cuda.matmul.allow_tf32 = False
        torch.backends.cudnn.allow_tf32 = False


def load_strict_fp32_cuda_model(ckpt_path: Path, device: str = "cuda") -> NovelGuardNet:
    configure_strict_fp32()
    model = cal_mod.load_model_from_checkpoint(ckpt_path)
    model = model.to(device=device, dtype=torch.float32)
    model.eval()
    return model


def _run_padded_gpu_batch(
    model: NovelGuardNet,
    ort_inputs_list: Sequence[Dict[str, np.ndarray]],
    device: str = "cuda",
) -> List[List[np.ndarray]]:
    """Run a padded batch on GPU in strict FP32 and slice each item back to its unpadded shapes."""
    if not ort_inputs_list:
        return []
    b = len(ort_inputs_list)
    s_max = max(int(item["input_ids"].shape[1]) for item in ort_inputs_list)
    p_max = max(1, max(int(item["para_positions"].shape[1]) for item in ort_inputs_list))
    mem_dim = int(ort_inputs_list[0]["mem_style_in"].shape[2])

    b_ids = np.zeros((b, s_max), dtype=np.int64)
    b_am = np.zeros((b, s_max), dtype=np.int64)
    b_seg = np.zeros((b, s_max), dtype=np.int64)
    b_pp = np.zeros((b, p_max), dtype=np.int64)
    b_pm = np.zeros((b, p_max), dtype=np.float32)
    b_ms = np.zeros((b, 8, mem_dim), dtype=np.float32)
    b_mp = np.zeros((b, 16, mem_dim), dtype=np.float32)
    p_reals: List[int] = []

    for i, item in enumerate(ort_inputs_list):
        s_i = int(item["input_ids"].shape[1])
        p_i = int(item["para_positions"].shape[1])
        p_reals.append(p_i)
        b_ids[i, :s_i] = item["input_ids"][0]
        b_am[i, :s_i] = item["attention_mask"][0]
        b_seg[i, :s_i] = item["segment_ids"][0]
        if p_i > 0:
            b_pp[i, :p_i] = item["para_positions"][0]
            b_pm[i, :p_i] = item["para_mask"][0]
        b_ms[i] = item["mem_style_in"][0]
        b_mp[i] = item["mem_plot_in"][0]

    with torch.no_grad():
        gpu_outs = model(
            torch.from_numpy(b_ids).to(device),
            torch.from_numpy(b_am).to(device),
            torch.from_numpy(b_seg).to(device),
            torch.from_numpy(b_pp).to(device),
            torch.from_numpy(b_pm).to(device),
            torch.from_numpy(b_ms).to(device),
            torch.from_numpy(b_mp).to(device),
        )
        cpu_outs = [t.detach().cpu().numpy() for t in gpu_outs]

    per_item: List[List[np.ndarray]] = []
    for i, p_i in enumerate(p_reals):
        outs_i: List[np.ndarray] = []
        for name, arr in zip(ONNX_OUTPUT_NAMES, cpu_outs):
            sub = arr[i : i + 1]
            if name in PARA_SEQ_OUTPUTS:
                sub = sub[:, :p_i]
            elif name == "cut_logits":
                # Index -1 is no_cut_logit (see novel_guard_net.py:787-789).
                sub = np.concatenate([sub[:, :p_i], sub[:, -1:]], axis=1)
            outs_i.append(np.ascontiguousarray(sub))
        per_item.append(outs_i)
    return per_item


def _iter_length_sorted_batches(
    lengths: Sequence[Tuple[int, int]],
    batch_size: int,
) -> List[List[int]]:
    order = sorted(range(len(lengths)), key=lambda idx: lengths[idx])
    return [order[i : i + batch_size] for i in range(0, len(order), batch_size)]


def rollout_anchors_batched_gpu(
    model: NovelGuardNet,
    tokenizer: V9Tokenizer,
    records: Sequence[Dict[str, Any]],
    anchor_max_seq_len: int = 512,
    max_paras: int = 96,
    mem_dim: int = 384,
    batch_size: int = 32,
    device: str = "cuda",
) -> Dict[Tuple[int, Tuple[str, ...]], Tuple[np.ndarray, np.ndarray, np.ndarray]]:
    """Batched GPU exact replica of calibrate._rollout_ort_anchors across unique (book_id, anchors)."""
    unique_keys: List[Tuple[int, Tuple[str, ...]]] = []
    seen: set[Tuple[int, Tuple[str, ...]]] = set()
    for rec in records:
        anchors = tuple((rec.get("anchor_texts") or [])[:4])
        key = (int(rec["book_id"]), anchors)
        if key not in seen:
            seen.add(key)
            unique_keys.append(key)

    mem_style_map: Dict[Tuple[int, Tuple[str, ...]], np.ndarray] = {
        k: np.zeros((1, 8, mem_dim), dtype=np.float32) for k in unique_keys
    }
    mem_plot_map: Dict[Tuple[int, Tuple[str, ...]], np.ndarray] = {
        k: np.zeros((1, 16, mem_dim), dtype=np.float32) for k in unique_keys
    }
    style_vecs_map: Dict[Tuple[int, Tuple[str, ...]], List[np.ndarray]] = {
        k: [] for k in unique_keys
    }

    for slot_idx in range(4):
        active_keys = [k for k in unique_keys if len(k[1]) > slot_idx]
        if not active_keys:
            break
        packed_items: List[Dict[str, np.ndarray]] = []
        lengths: List[Tuple[int, int]] = []
        for k in active_keys:
            ort_in, _, _ = cal_mod._pack_ort_inputs(
                tokenizer=tokenizer,
                prev_tail=None,
                paragraphs=_split_anchor_paragraphs(k[1][slot_idx]),
                next_head=None,
                max_seq_len=anchor_max_seq_len,
                max_paras=max_paras,
                mem_style=mem_style_map[k],
                mem_plot=mem_plot_map[k],
            )
            packed_items.append(ort_in)
            lengths.append((int(ort_in["input_ids"].shape[1]), int(ort_in["para_positions"].shape[1])))

        for batch_idxs in _iter_length_sorted_batches(lengths, batch_size):
            batch_in = [packed_items[idx] for idx in batch_idxs]
            batch_outs = _run_padded_gpu_batch(model, batch_in, device=device)
            for idx, outs in zip(batch_idxs, batch_outs):
                k = active_keys[idx]
                out_map = dict(zip(ONNX_OUTPUT_NAMES, outs))
                style_vecs_map[k].append(out_map["style_vec"][0].astype(np.float32))
                mem_style_map[k][0, slot_idx % 8, :] = out_map["mem_style_next"][0].mean(axis=0)
                mem_plot_map[k][0, slot_idx % 16, :] = out_map["mem_plot_next"][0].mean(axis=0)

    anchor_cache: Dict[Tuple[int, Tuple[str, ...]], Tuple[np.ndarray, np.ndarray, np.ndarray]] = {}
    for k in unique_keys:
        s_vecs = style_vecs_map[k]
        if s_vecs:
            centroid = np.mean(s_vecs, axis=0)
            norm = float(np.linalg.norm(centroid))
            if norm > 1e-12:
                centroid = centroid / norm
        else:
            centroid = np.zeros((128,), dtype=np.float32)
        anchor_cache[k] = (mem_style_map[k], mem_plot_map[k], centroid.astype(np.float32))
    return anchor_cache


def collect_a100_fp32_predictions(
    model: NovelGuardNet,
    records: Sequence[Dict[str, Any]],
    tokenizer: Optional[V9Tokenizer] = None,
    seq_len: int = 1280,
    max_paras: int = 96,
    adaptive_full_seq_len: Optional[int] = None,
    retry_thresholds: Optional[Dict[str, Any]] = None,
    mem_dim: int = 384,
    batch_size: int = 32,
    retry_batch_size: int = 16,
    device: str = "cuda",
    log_prefix: str = "[A100-FP32]",
) -> List[Dict[str, Any]]:
    """Collect exact FP32 predictions on A100 GPU with optional adaptive 1280 -> 2048 retry."""
    if not records:
        return []
    configure_strict_fp32()
    tok = tokenizer if tokenizer is not None else get_default_tokenizer()
    t0 = time.monotonic()

    anchor_cache = rollout_anchors_batched_gpu(
        model=model,
        tokenizer=tok,
        records=records,
        anchor_max_seq_len=512,
        max_paras=max_paras,
        mem_dim=mem_dim,
        batch_size=batch_size,
        device=device,
    )
    t_anc = time.monotonic()

    # Pass 1: fast_seq_len (1280)
    n = len(records)
    packed_fast: List[Dict[str, np.ndarray]] = []
    spans_fast: List[List[List[int]]] = []
    trunc_fast: List[bool] = []
    anchors_list: List[Tuple[str, ...]] = []
    centroids_list: List[np.ndarray] = []
    mem_s_list: List[np.ndarray] = []
    mem_p_list: List[np.ndarray] = []
    lengths_fast: List[Tuple[int, int]] = []

    for rec in records:
        anchors = tuple((rec.get("anchor_texts") or [])[:4])
        mem_s, mem_p, centroid = anchor_cache[(int(rec["book_id"]), anchors)]
        ort_in, spans, was_trunc = cal_mod._pack_ort_inputs(
            tokenizer=tok,
            prev_tail=rec.get("prev_tail") or None,
            paragraphs=rec["paragraphs"],
            next_head=None,
            max_seq_len=seq_len,
            max_paras=max_paras,
            mem_style=mem_s,
            mem_plot=mem_p,
        )
        packed_fast.append(ort_in)
        spans_fast.append(spans)
        trunc_fast.append(was_trunc)
        anchors_list.append(anchors)
        centroids_list.append(centroid)
        mem_s_list.append(mem_s)
        mem_p_list.append(mem_p)
        lengths_fast.append((int(ort_in["input_ids"].shape[1]), int(ort_in["para_positions"].shape[1])))

    preds: List[Optional[Dict[str, Any]]] = [None] * n
    batches_fast = _iter_length_sorted_batches(lengths_fast, batch_size)
    for b_idx, batch_idxs in enumerate(batches_fast):
        batch_in = [packed_fast[idx] for idx in batch_idxs]
        batch_outs = _run_padded_gpu_batch(model, batch_in, device=device)
        for idx, outs in zip(batch_idxs, batch_outs):
            preds[idx] = cal_mod._build_pred_record(
                records[idx], anchors_list[idx], centroids_list[idx], outs, spans_fast[idx]
            )
        if len(batches_fast) >= 40 and ((b_idx + 1) % 40 == 0 or (b_idx + 1) == len(batches_fast)):
            print(
                f"{log_prefix} pass1 batch {b_idx + 1}/{len(batches_fast)} "
                f"({min(n, (b_idx + 1) * batch_size)}/{n}) elapsed={time.monotonic() - t0:.1f}s",
                flush=True,
            )

    # Pass 2: adaptive retry at full_seq_len (2048)
    retry_count = 0
    if adaptive_full_seq_len is not None and adaptive_full_seq_len > seq_len:
        retry_indices: List[int] = []
        retry_in: List[Dict[str, np.ndarray]] = []
        retry_spans: List[List[List[int]]] = []
        retry_lengths: List[Tuple[int, int]] = []
        for idx in range(n):
            p_cur = preds[idx]
            assert p_cur is not None
            if cal_mod._should_retry_full_resolution(p_cur, trunc_fast[idx], retry_thresholds):
                full_in, full_spans, _ = cal_mod._pack_ort_inputs(
                    tokenizer=tok,
                    prev_tail=records[idx].get("prev_tail") or None,
                    paragraphs=records[idx]["paragraphs"],
                    next_head=None,
                    max_seq_len=adaptive_full_seq_len,
                    max_paras=max_paras,
                    mem_style=mem_s_list[idx],
                    mem_plot=mem_p_list[idx],
                )
                if full_in["input_ids"].shape[1] != packed_fast[idx]["input_ids"].shape[1]:
                    retry_indices.append(idx)
                    retry_in.append(full_in)
                    retry_spans.append(full_spans)
                    retry_lengths.append((int(full_in["input_ids"].shape[1]), int(full_in["para_positions"].shape[1])))
        retry_count = len(retry_indices)
        if retry_indices:
            batches_retry = _iter_length_sorted_batches(retry_lengths, retry_batch_size)
            for b_idx, local_idxs in enumerate(batches_retry):
                batch_in = [retry_in[li] for li in local_idxs]
                batch_outs = _run_padded_gpu_batch(model, batch_in, device=device)
                for li, outs in zip(local_idxs, batch_outs):
                    orig_idx = retry_indices[li]
                    preds[orig_idx] = cal_mod._build_pred_record(
                        records[orig_idx],
                        anchors_list[orig_idx],
                        centroids_list[orig_idx],
                        outs,
                        retry_spans[li],
                    )
                if len(batches_retry) >= 30 and ((b_idx + 1) % 30 == 0 or (b_idx + 1) == len(batches_retry)):
                    print(
                        f"{log_prefix} pass2(retry) batch {b_idx + 1}/{len(batches_retry)} "
                        f"elapsed={time.monotonic() - t0:.1f}s",
                        flush=True,
                    )

    total_dt = time.monotonic() - t0
    print(
        f"{log_prefix} DONE n={n} uniq_anchors={len(anchor_cache)} retries={retry_count} "
        f"anc={t_anc - t0:.1f}s total={total_dt:.1f}s ({n / max(1e-3, total_dt):.1f} ch/s)",
        flush=True,
    )
    return [p for p in preds if p is not None]


def _single_thread_ort_worker_main(
    shard_in: Path,
    shard_out: Path,
    onnx_path: Path,
    seq_len: int,
    max_paras: int,
    adaptive_full_seq_len: Optional[int],
    retry_thresholds_json: Optional[str],
    mem_dim: int,
) -> None:
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 1
    opts.inter_op_num_threads = 1
    opts.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
    sess = ort.InferenceSession(str(onnx_path), sess_options=opts, providers=["CPUExecutionProvider"])
    tok = get_default_tokenizer()
    retry_thresholds = json.loads(retry_thresholds_json) if retry_thresholds_json else None

    anchor_cache: Dict[Tuple[int, Tuple[str, ...]], Tuple[np.ndarray, np.ndarray, np.ndarray]] = {}
    with shard_in.open("r", encoding="utf-8") as fin, shard_out.open("w", encoding="utf-8") as fout:
        for ln in fin:
            s = ln.strip()
            if not s:
                continue
            orig_idx, rec = json.loads(s)
            anchors = tuple((rec.get("anchor_texts") or [])[:4])
            key = (int(rec["book_id"]), anchors)
            if key not in anchor_cache:
                anchor_cache[key] = cal_mod._rollout_ort_anchors(
                    sess=sess,
                    tokenizer=tok,
                    anchor_texts=anchors,
                    anchor_max_seq_len=512,
                    max_paras=max_paras,
                    mem_dim=mem_dim,
                )
            mem_s, mem_p, centroid = anchor_cache[key]
            ort_in, spans, was_trunc = cal_mod._pack_ort_inputs(
                tokenizer=tok,
                prev_tail=rec.get("prev_tail") or None,
                paragraphs=rec["paragraphs"],
                next_head=None,
                max_seq_len=seq_len,
                max_paras=max_paras,
                mem_style=mem_s,
                mem_plot=mem_p,
            )
            outs = sess.run(list(ONNX_OUTPUT_NAMES), ort_in)
            pred = cal_mod._build_pred_record(rec, anchors, centroid, outs, spans)
            if (
                adaptive_full_seq_len is not None
                and adaptive_full_seq_len > seq_len
                and cal_mod._should_retry_full_resolution(pred, was_trunc, retry_thresholds)
            ):
                full_in, full_spans, _ = cal_mod._pack_ort_inputs(
                    tokenizer=tok,
                    prev_tail=rec.get("prev_tail") or None,
                    paragraphs=rec["paragraphs"],
                    next_head=None,
                    max_seq_len=adaptive_full_seq_len,
                    max_paras=max_paras,
                    mem_style=mem_s,
                    mem_plot=mem_p,
                )
                if full_in["input_ids"].shape[1] != ort_in["input_ids"].shape[1]:
                    full_outs = sess.run(list(ONNX_OUTPUT_NAMES), full_in)
                    pred = cal_mod._build_pred_record(rec, anchors, centroid, full_outs, full_spans)

            serial = dict(pred)
            serial["chapter_probs"] = [float(x) for x in pred["chapter_probs"]]
            serial["para_contam_probs"] = [float(x) for x in pred["para_contam_probs"]]
            serial["para_probes"] = pred["para_probes"].tolist()
            serial["cut_probs"] = [float(x) for x in pred["cut_probs"]]
            fout.write(json.dumps([int(orig_idx), serial], ensure_ascii=False) + "\n")


def collect_real_int8_ort_predictions(
    onnx_path: Path,
    records: Sequence[Dict[str, Any]],
    seq_len: int = 1280,
    max_paras: int = 96,
    adaptive_full_seq_len: Optional[int] = None,
    retry_thresholds: Optional[Dict[str, Any]] = None,
    mem_dim: int = 384,
    workers: int = 12,
    log_prefix: str = "[INT8-ORT]",
) -> List[Dict[str, Any]]:
    """Run real CPU ORT INT8 inference sharded by book_id across workers x 1-thread subprocesses."""
    if not records:
        return []
    t0 = time.monotonic()
    eff_workers = max(1, min(int(workers), len(records)))
    tmp_dir = Path(f"/tmp/v10_real_int8_{os.getpid()}_{int(time.time() * 1000)}")
    tmp_dir.mkdir(parents=True, exist_ok=True)
    try:
        by_book: Dict[int, List[Tuple[int, Dict[str, Any]]]] = defaultdict(list)
        for idx, rec in enumerate(records):
            by_book[int(rec["book_id"])].append((idx, rec))
        shards: List[List[Tuple[int, Dict[str, Any]]]] = [[] for _ in range(eff_workers)]
        for b_i, grp in enumerate(sorted(by_book.values(), key=lambda g: -len(g))):
            shards[b_i % eff_workers].extend(grp)
        non_empty = [s for s in shards if s]

        env = os.environ.copy()
        env["OMP_NUM_THREADS"] = "1"
        env["MKL_NUM_THREADS"] = "1"
        env["OPENBLAS_NUM_THREADS"] = "1"
        env["NUMEXPR_NUM_THREADS"] = "1"
        env["PYTHONPATH"] = str(REPO_ROOT)

        th_json = json.dumps(retry_thresholds) if retry_thresholds is not None else ""
        procs: List[subprocess.Popen[bytes]] = []
        out_files: List[Path] = []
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
                "--ort-worker-in",
                str(s_in),
                "--ort-worker-out",
                str(s_out),
                "--onnx-path",
                str(onnx_path),
                "--seq-len",
                str(seq_len),
                "--max-paras",
                str(max_paras),
                "--mem-dim",
                str(mem_dim),
            ]
            if adaptive_full_seq_len is not None:
                cmd.extend(["--adaptive-full-seq-len", str(adaptive_full_seq_len)])
            if th_json:
                cmd.extend(["--retry-thresholds-json", th_json])
            procs.append(subprocess.Popen(cmd, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE))

        for wi, proc in enumerate(procs):
            _, err_b = proc.communicate()
            if proc.returncode != 0:
                raise RuntimeError(
                    f"Real INT8 ORT worker {wi} failed rc={proc.returncode}: "
                    f"{err_b.decode('utf-8', 'replace')[-1000:]}"
                )

        ordered: List[Optional[Dict[str, Any]]] = [None] * len(records)
        for s_out in out_files:
            with s_out.open("r", encoding="utf-8") as f:
                for ln in f:
                    if not ln.strip():
                        continue
                    orig_idx, pred = json.loads(ln)
                    pred["chapter_probs"] = np.asarray(pred["chapter_probs"], dtype=np.float32)
                    pred["para_contam_probs"] = np.asarray(pred["para_contam_probs"], dtype=np.float32)
                    pred["para_probes"] = np.asarray(pred["para_probes"], dtype=np.float32)
                    pred["cut_probs"] = np.asarray(pred["cut_probs"], dtype=np.float32)
                    ordered[int(orig_idx)] = pred

        assert all(p is not None for p in ordered)
        dt = time.monotonic() - t0
        print(
            f"{log_prefix} DONE n={len(records)} workers={len(non_empty)}x1t "
            f"total={dt:.1f}s ({len(records) / max(1e-3, dt):.2f} ch/s)",
            flush=True,
        )
        return [p for p in ordered if p is not None]
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)


def verify_engine_parity_against_fp32_onnx(
    model: NovelGuardNet,
    fp32_onnx_path: Path,
    sample_records: Sequence[Dict[str, Any]],
    seq_len: int = 1280,
    max_paras: int = 96,
    mem_dim: int = 384,
    max_tol: float = 1e-4,
) -> float:
    """Assert batched A100 FP32 predictions match CPU ONNX FP32 (<1e-4) across anchored records."""
    sub = list(sample_records[:8])
    if not sub:
        raise ValueError("Need at least 1 record for parity verification")
    tok = get_default_tokenizer()
    gpu_preds = collect_a100_fp32_predictions(
        model=model,
        records=sub,
        tokenizer=tok,
        seq_len=seq_len,
        max_paras=max_paras,
        adaptive_full_seq_len=None,
        retry_thresholds=None,
        mem_dim=mem_dim,
        batch_size=min(8, len(sub)),
        log_prefix="[PARITY-GPU]",
    )
    ort_preds = cal_mod.collect_ort_predictions(
        onnx_path=fp32_onnx_path,
        val_records=sub,
        tokenizer=tok,
        seq_len=seq_len,
        max_paras=max_paras,
        ort_workers=1,
        adaptive_full_seq_len=None,
        retry_thresholds=None,
        mem_dim=mem_dim,
    )
    worst = 0.0
    worst_field = ""
    for i, (gp, op) in enumerate(zip(gpu_preds, ort_preds)):
        for fld in ("chapter_probs", "para_contam_probs", "cut_probs"):
            d = float(np.max(np.abs(gp[fld] - op[fld])))
            if d > worst:
                worst = d
                worst_field = f"sample[{i}].{fld}"
        for fld in ("soup_prob", "style_cos", "style_match_prob", "mean_r_local"):
            d = abs(float(gp[fld]) - float(op[fld]))
            if d > worst:
                worst = d
                worst_field = f"sample[{i}].{fld}"
    print(f"[PARITY-CHECK] max_abs_diff={worst:.3e} ({worst_field}) tol={max_tol:.1e}", flush=True)
    if worst >= max_tol:
        raise AssertionError(
            f"A100 batched FP32 vs ONNX FP32 parity FAILED: {worst:.6f} >= {max_tol} ({worst_field})"
        )
    return worst


def compute_decision_agreement(
    fp32_preds: Sequence[Dict[str, Any]],
    int8_preds: Sequence[Dict[str, Any]],
    thresholds: Dict[str, Any],
) -> Dict[str, Any]:
    """Compare exact Kotlin decision rule outcomes between A100 FP32 and real CPU ORT INT8."""
    assert len(fp32_preds) == len(int8_preds)
    n = len(fp32_preds)
    agree = 0
    soup_agree = 0
    fp32_wrong = 0
    int8_wrong = 0
    disagreements: List[Dict[str, Any]] = []
    for pf, pi in zip(fp32_preds, int8_preds):
        wf, cf, sf = cal_mod._eval_single_pred(pf, thresholds)
        wi, ci, si = cal_mod._eval_single_pred(pi, thresholds)
        fp32_wrong += int(wf)
        int8_wrong += int(wi)
        if wf == wi:
            agree += 1
        elif len(disagreements) < 15:
            disagreements.append({
                "sample_id": pf.get("sample_id"),
                "archetype": pf.get("archetype"),
                "fp32_wrong": bool(wf),
                "int8_wrong": bool(wi),
                "fp32_cut": cf,
                "int8_cut": ci,
                "fp32_soup": round(float(pf["soup_prob"]), 4),
                "int8_soup": round(float(pi["soup_prob"]), 4),
            })
        if sf == si:
            soup_agree += 1
    return {
        "samples": n,
        "decisionAgreementCount": agree,
        "decisionAgreementRate": round(agree / max(1, n), 4),
        "soupAgreementRate": round(soup_agree / max(1, n), 4),
        "fp32Flagged": fp32_wrong,
        "int8Flagged": int8_wrong,
        "disagreementsPreview": disagreements,
    }


def _cli() -> None:
    import argparse

    ap = argparse.ArgumentParser()
    ap.add_argument("--ort-worker-in", type=Path, default=None)
    ap.add_argument("--ort-worker-out", type=Path, default=None)
    ap.add_argument("--onnx-path", type=Path, default=None)
    ap.add_argument("--seq-len", type=int, default=1280)
    ap.add_argument("--max-paras", type=int, default=96)
    ap.add_argument("--mem-dim", type=int, default=384)
    ap.add_argument("--adaptive-full-seq-len", type=int, default=None)
    ap.add_argument("--retry-thresholds-json", type=str, default=None)
    args = ap.parse_args()
    if args.ort_worker_in and args.ort_worker_out and args.onnx_path:
        _single_thread_ort_worker_main(
            shard_in=args.ort_worker_in,
            shard_out=args.ort_worker_out,
            onnx_path=args.onnx_path,
            seq_len=args.seq_len,
            max_paras=args.max_paras,
            adaptive_full_seq_len=args.adaptive_full_seq_len,
            retry_thresholds_json=args.retry_thresholds_json,
            mem_dim=args.mem_dim,
        )


if __name__ == "__main__":
    _cli()
