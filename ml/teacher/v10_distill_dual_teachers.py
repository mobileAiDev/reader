#!/usr/bin/env python3
"""V10 Hybrid-Attention Dual-Teacher Mechanistic Distillation Engine (MLX 4-bit).

Designed specifically for the 3:1 Gated-DeltaNet + Qwen3NextAttention hybrid architecture of:
  - Primary Scale Teacher (Stage 2A, ~7,200 samples): `mlx-community/Qwen3.5-35B-A3B-4bit`
      40 layers: 30 Gated-DeltaNet linear recurrent layers + 10 Full-Softmax gated attention
      layers `[3, 7, 11, 15, 19, 23, 27, 31, 35, 39]` (16 Q heads, 2 KV heads, 256 experts / top-8).
  - Hard-Example Arbiter Teacher (Stage 2B, ~1,500 mined hard samples): `mlx-community/Qwen3.8-27B-4bit`
      64 layers: 48 Gated-DeltaNet linear recurrent layers + 16 Full-Softmax gated attention
      layers `[3, 7, 11, 15, 19, 23, 27, 31, 35, 39, 43, 47, 51, 55, 59, 63]` (24 Q heads, 4 KV heads).

Key V10 architectural upgrades over `distill_teacher.py` (Qwen2.5-7B):
  1. Exact `Qwen3NextAttention` Mechanistic Probing: Handles 2x gated `q_proj` (`queries, gate`),
     per-head `q_norm` & `k_norm`, partial RoPE (`partial_rotary_factor=0.25`), and `sigmoid(gate)`
     strictly on `fullAttentionLayers` (`layer.is_linear == False`).
  2. O(1) Bit-Exact Hybrid Prefix Cache Snapshot (`HybridPrefixCacheManager`): Snapshots immutable
     `(conv_state, delta_state)` tuples on `ArraysCache` linear layers while `.trim(L_test)`ing
     `KVCache` full-attention layers, enabling 4,096-token prefix reuse with zero state corruption.
  3. Zero-Leakage Length-Bucketed `H_prior` Micro-Batching: Replaces Qwen2 2D block-diagonal packed
     masks (which leak across `GatedDeltaNet` conv1d & recurrent states) with causal right-padded
     `[B, S_bucket]` micro-batches (`cache=None`).
  4. 4,096-Token Multi-Anchor Context Budget (`max_ctx_tokens=4096`, `max_test_tokens=1280`):
     9x larger book memory horizon than V9-v3's 460-token budget.
  5. Automatic 48-Sample Specialist Head Calibration + 35B->27B Hard-Example Arbitration & Fusion:
     Empirically discovers top-8 `r_book`, `r_local`, and `r_sink` heads per model via ROC-AUC,
     mines the 1,500 most ambiguous/same-author/POV-cutaway samples after 35B pass, arbitrates with
     dense 27B, and fuses `(0.40 * 35B + 0.60 * 27B)` into `teacher_soft_labels.jsonl`.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import gc
import hashlib
import json
import math
import os
from pathlib import Path
import random
import time
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np
from sklearn.metrics import roc_auc_score

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_V10_DIR = REPO_ROOT / "ml/data_cache_v10"
DEFAULT_MANIFEST_PATH = DEFAULT_V10_DIR / "teacher_models_manifest.json"
DEFAULT_TEACHER_CORE = DEFAULT_V10_DIR / "teacher_core.jsonl"
DEFAULT_OUT_35B = DEFAULT_V10_DIR / "teacher_soft_labels_35b.jsonl"
DEFAULT_OUT_27B = DEFAULT_V10_DIR / "teacher_soft_labels_27b_arbiter.jsonl"
DEFAULT_OUT_FUSED = DEFAULT_V10_DIR / "teacher_soft_labels.jsonl"

PRIMARY_MODEL_ID = "mlx-community/Qwen3.5-35B-A3B-4bit"
ARBITER_MODEL_ID = "mlx-community/Qwen3.8-27B-4bit"
LN2 = math.log(2.0)

# Default candidate Full-Softmax layers for 48-sample empirical specialist-head calibration
CANDIDATE_FA_LAYERS_35B = [15, 19, 23, 27, 31, 35]
CANDIDATE_FA_LAYERS_27B = [23, 27, 31, 35, 39, 43, 47, 51, 55]


def resolve_local_teacher_dir(model_id: str, manifest_path: Path = DEFAULT_MANIFEST_PATH) -> Tuple[bool, str, dict]:
    """Resolve verified local snapshot directory and layer topology from manifest or HF cache."""
    meta: dict = {}
    if manifest_path.is_file():
        try:
            man = json.loads(manifest_path.read_text(encoding="utf-8"))
            for entry in man.get("teachers", []):
                if entry.get("repoId") == model_id:
                    meta = entry
                    ldir = str(entry.get("localDir", ""))
                    if ldir and os.path.isdir(ldir) and os.path.isfile(os.path.join(ldir, "config.json")):
                        return True, ldir, meta
        except Exception:
            pass

    try:
        from huggingface_hub import snapshot_download

        local_dir = snapshot_download(repo_id=model_id, local_files_only=True)
        cfg_path = os.path.join(local_dir, "config.json")
        if not os.path.isfile(cfg_path):
            return False, f"Missing config.json in {local_dir}", meta
        index_path = os.path.join(local_dir, "model.safetensors.index.json")
        if os.path.isfile(index_path):
            idx = json.loads(Path(index_path).read_text(encoding="utf-8"))
            shards = set(idx.get("weight_map", {}).values())
            missing = [
                s
                for s in shards
                if not os.path.isfile(os.path.join(local_dir, s))
                or os.path.getsize(os.path.join(local_dir, s)) == 0
            ]
            if missing:
                return False, f"Missing shards in {local_dir}: {missing[:3]}", meta
        return True, local_dir, meta
    except Exception as exc:
        return False, str(exc), meta


def _unwrap_qwen35_components(model: Any) -> Tuple[Any, Any, List[Any]]:
    """Unwrap `(text_model, backbone, layers)` across `qwen3_5.Model` / `qwen3_5_moe.Model`."""
    text_model = model.language_model if hasattr(model, "language_model") else model
    backbone = text_model.model
    layers = list(backbone.pipeline_layers) if hasattr(backbone, "pipeline_layers") else list(backbone.layers)
    return text_model, backbone, layers


def load_local_mlx_teacher(model_id: str, manifest_path: Path = DEFAULT_MANIFEST_PATH):
    """Lazily import MLX (requiring Metal device) and load verified local 4-bit teacher."""
    from mlx_lm import load as mlx_lm_load

    ready, local_dir, meta = resolve_local_teacher_dir(model_id, manifest_path=manifest_path)
    if not ready:
        raise RuntimeError(f"Teacher {model_id} is not locally ready: {local_dir}")
    t0 = time.perf_counter()
    model, tokenizer = mlx_lm_load(local_dir)
    return model, tokenizer, meta, time.perf_counter() - t0


def clip_anchor_text(text: str, budget: int = 950) -> str:
    """Clip a single anchor excerpt cleanly at line boundaries within char budget."""
    lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
    picked: List[str] = []
    acc = 0
    for ln in lines:
        if acc > 0 and acc + len(ln) > budget:
            break
        picked.append(ln)
        acc += len(ln)
        if acc >= budget:
            break
    if not picked and text:
        picked = [text[:budget]]
    return "\n".join(picked)


def build_ctx_text_from_anchors(anchor_texts: Sequence[str], per_anchor_chars: int = 950) -> str:
    """Construct rich multi-anchor book trajectory context within ~4,096 tokens."""
    return "\n\n".join(clip_anchor_text(a, budget=per_anchor_chars) for a in anchor_texts if a)


def anchor_sort_key(sample: dict) -> Tuple[int, Tuple[str, ...], str]:
    anchors = sample.get("anchor_texts") or []
    ah_tuple = tuple(hashlib.md5(a.encode("utf-8")).hexdigest()[:12] for a in anchors)
    return (int(sample.get("book_id", -1)), ah_tuple, str(sample.get("sample_id", "")))


def _cap_single_para_tokens(p_ids: List[int], max_single_tokens: int) -> List[int]:
    if len(p_ids) <= max_single_tokens:
        return p_ids
    head_n = math.ceil(0.6 * max_single_tokens)
    tail_n = max_single_tokens - head_n
    return p_ids[:head_n] + (p_ids[-tail_n:] if tail_n > 0 else [])


def truncate_paragraphs_to_budget(
    raw_para_ids: List[List[int]],
    cut_para_idx: int,
    max_test_tokens: int = 1280,
) -> Tuple[List[int], List[List[int]]]:
    """Select kept paragraph indices and token IDs within max_test_tokens, preserving cut_para_idx ± 1."""
    T = len(raw_para_ids)
    non_empty_all = [i for i in range(T) if len(raw_para_ids[i]) > 0]
    if not non_empty_all:
        return [], []

    total_all = sum(len(raw_para_ids[i]) + 1 for i in non_empty_all)
    if max_test_tokens <= 0 or total_all <= max_test_tokens:
        return non_empty_all, [list(raw_para_ids[i]) for i in non_empty_all]

    work_ids = [_cap_single_para_tokens(list(p), 128) if len(p) > 128 else list(p) for p in raw_para_ids]

    if 0 <= cut_para_idx < T:
        c = cut_para_idx
        if len(work_ids[c]) == 0:
            c = min(non_empty_all, key=lambda idx: abs(idx - cut_para_idx))

        left_seed = max(0, c - 1)
        while left_seed > 0 and len(work_ids[left_seed]) == 0:
            left_seed -= 1
        right_seed = min(T - 1, c + 1)
        while right_seed < T - 1 and len(work_ids[right_seed]) == 0:
            right_seed += 1

        seed_indices = sorted({left_seed, c, right_seed})
        if sum(len(work_ids[i]) + 1 for i in seed_indices) > max_test_tokens // 2:
            per_cap = max(36, (max_test_tokens // 2) // max(1, len(seed_indices)) - 1)
            for i in seed_indices:
                work_ids[i] = _cap_single_para_tokens(work_ids[i], per_cap)

        lo = left_seed
        hi = c
        used = sum(len(work_ids[i]) + 1 for i in range(lo, hi + 1) if len(work_ids[i]) > 0)
        if right_seed > c and len(work_ids[right_seed]) > 0:
            cost_r = len(work_ids[right_seed]) + 1
            if used + cost_r <= max_test_tokens:
                hi = right_seed
                used += cost_r

        prefer_left = True
        while True:
            cand_l = lo - 1
            while cand_l >= 0 and len(work_ids[cand_l]) == 0:
                cand_l -= 1
            cand_r = hi + 1
            while cand_r < T and len(work_ids[cand_r]) == 0:
                cand_r += 1

            can_l = cand_l >= 0 and (used + len(work_ids[cand_l]) + 1 <= max_test_tokens)
            can_r = cand_r < T and (used + len(work_ids[cand_r]) + 1 <= max_test_tokens)
            if not can_l and not can_r:
                break

            if can_l and can_r:
                left_cnt = c - lo
                right_cnt = hi - c
                if left_cnt < right_cnt:
                    take_left = True
                elif right_cnt < left_cnt:
                    take_left = False
                else:
                    take_left = prefer_left
                prefer_left = not prefer_left
            else:
                take_left = can_l

            if take_left:
                used += len(work_ids[cand_l]) + 1
                lo = cand_l
            else:
                used += len(work_ids[cand_r]) + 1
                hi = cand_r

        kept = [i for i in range(lo, hi + 1) if len(work_ids[i]) > 0]
        return kept, [work_ids[i] for i in kept]

    if len(work_ids[non_empty_all[0]]) + 1 > max_test_tokens // 2:
        work_ids[non_empty_all[0]] = _cap_single_para_tokens(work_ids[non_empty_all[0]], max_test_tokens // 3)
    kept = []
    used = 0
    for idx in non_empty_all:
        p_ids = work_ids[idx]
        cost = len(p_ids) + 1
        if kept and used + cost > max_test_tokens:
            break
        if not kept and cost > max_test_tokens:
            p_ids = _cap_single_para_tokens(p_ids, max_test_tokens - 1)
            work_ids[idx] = p_ids
            cost = len(p_ids) + 1
        kept.append(idx)
        used += cost
    return kept, [work_ids[i] for i in kept]


def prepare_aligned_sample_tokens(
    tokenizer: Any,
    ctx_text: str,
    prev_tail: str,
    paragraphs: Sequence[str],
    cut_para_idx: int = -1,
    max_test_tokens: int = 1280,
    max_ctx_tokens: int = 4096,
) -> dict:
    """Tokenize [header + book_anchors (+ optional prev_tail)] and kept test paragraphs."""
    header_ids = tokenizer.encode("小说正文：\n", add_special_tokens=False)
    sep_ids = tokenizer.encode("\n", add_special_tokens=False)
    if not sep_ids:
        sep_ids = [header_ids[-1]]
    elif len(sep_ids) > 1:
        sep_ids = [sep_ids[-1]]

    anchor_ctx_ids = tokenizer.encode(ctx_text, add_special_tokens=False) if ctx_text else []
    prev_tail_ids = tokenizer.encode(prev_tail, add_special_tokens=False) if prev_tail else []
    sep_gap_ids = tokenizer.encode("\n\n", add_special_tokens=False) if (anchor_ctx_ids and prev_tail_ids) else []

    # Exclude `prev_tail` from `ctx_span` so book-memory attention `r_book` measures TRUE anchor-book recall!
    if max_ctx_tokens > 0:
        tail_cap = min(len(prev_tail_ids), max(64, max_ctx_tokens // 4))
        kept_tail_ids = prev_tail_ids[-tail_cap:] if tail_cap > 0 else []
        anchor_budget = max(0, max_ctx_tokens - len(kept_tail_ids) - len(sep_gap_ids))
        if len(anchor_ctx_ids) > anchor_budget:
            keep_front = int(anchor_budget * 0.45)
            keep_back = anchor_budget - keep_front
            anchor_ctx_ids = (
                anchor_ctx_ids[:keep_front] + (anchor_ctx_ids[-keep_back:] if keep_back > 0 else [])
            )
    else:
        kept_tail_ids = prev_tail_ids

    ctx_ids = list(anchor_ctx_ids) + list(sep_gap_ids) + list(kept_tail_ids)
    raw_para_ids = [tokenizer.encode(p, add_special_tokens=False) for p in paragraphs]
    kept_indices, para_ids_kept = truncate_paragraphs_to_budget(
        raw_para_ids=raw_para_ids,
        cut_para_idx=cut_para_idx,
        max_test_tokens=max_test_tokens,
    )

    prefix_ids = list(header_ids) + ctx_ids
    ctx_span = (len(header_ids), len(header_ids) + len(anchor_ctx_ids))
    sink_end = min(4, len(header_ids))

    test_ids: List[int] = []
    para_spans_global: List[Tuple[int, int]] = []
    para_spans_noctx: List[Tuple[int, int]] = []
    for p_ids in para_ids_kept:
        test_ids.extend(sep_ids)
        ps_g = len(prefix_ids) + len(test_ids)
        ps_n = len(header_ids) + len(test_ids)
        test_ids.extend(p_ids)
        pe_g = len(prefix_ids) + len(test_ids)
        pe_n = len(header_ids) + len(test_ids)
        para_spans_global.append((ps_g, pe_g))
        para_spans_noctx.append((ps_n, pe_n))

    return {
        "n_orig_paras": len(paragraphs),
        "kept_para_indices": kept_indices,
        "header_ids": header_ids,
        "sep_ids": sep_ids,
        "prefix_ids": prefix_ids,
        "ctx_span": ctx_span,
        "sink_end": sink_end,
        "test_ids": test_ids,
        "para_ids_kept": para_ids_kept,
        "para_spans_global": para_spans_global,
        "para_spans_noctx": para_spans_noctx,
        "noctx_ids": list(header_ids) + test_ids,
    }


def _build_layer_head_map(head_spec: Dict[str, List[Tuple[int, int]]]) -> Dict[int, List[int]]:
    by_layer: Dict[int, set[int]] = defaultdict(set)
    for heads in head_spec.values():
        for layer_idx, head_idx in heads:
            by_layer[int(layer_idx)].add(int(head_idx))
    return {l_i: sorted(hs) for l_i, hs in sorted(by_layer.items())}


class HybridPrefixCacheManager:
    """Bit-exact O(1) prefix state snapshot & reuse for hybrid Gated-DeltaNet + Full-Softmax models.

    - Full-Softmax layers (`KVCache`) support `.trim()` after running `test_ids`.
    - Linear Gated-DeltaNet layers (`ArraysCache`) store `(conv_state, delta_state)` array references
      which are functionally replaced (never slice-mutated in-place) during forward passes, so saving
      and restoring `(c[0], c[1])` tuples achieves exact O(1) state rollback without copying buffers.
    - Also supports forward-extension LCP (`prefix_ids` starts with `cached_prefix_ids`)!
    """

    def __init__(self, model: Any, max_kv_reset: int = 8192) -> None:
        import mlx.core as mx
        from mlx_lm.models.cache import make_prompt_cache

        self._mx = mx
        self._make_prompt_cache = make_prompt_cache
        self.model = model
        self.text_model, self.backbone, self.layers = _unwrap_qwen35_components(model)
        self.max_kv_reset = max_kv_reset
        self.cache = make_prompt_cache(self.text_model)
        self.cached_prefix_ids: List[int] = []
        self.linear_snapshots: Dict[int, Tuple[Any, Any]] = {}
        self.prefix_len: int = 0

    def _capture_snapshot(self, plen: int) -> None:
        self.prefix_len = plen
        self.linear_snapshots.clear()
        for idx, (layer, c) in enumerate(zip(self.layers, self.cache)):
            if getattr(layer, "is_linear", False):
                self.linear_snapshots[idx] = (c[0], c[1])

    def restore_to_prefix(self) -> None:
        """Roll back hybrid cache strictly to `self.prefix_len` after a `test_ids` pass."""
        for idx, (layer, c) in enumerate(zip(self.layers, self.cache)):
            if getattr(layer, "is_linear", False):
                snap0, snap1 = self.linear_snapshots[idx]
                c[0] = snap0
                c[1] = snap1
                c.lengths = None
                c.left_padding = None
            else:
                if c.offset > self.prefix_len:
                    c.trim(c.offset - self.prefix_len)

    def prepare_prefix(self, prefix_ids: List[int], chunk_size: int = 1024) -> int:
        mx = self._mx
        # Exact match: O(1) reuse
        if prefix_ids == self.cached_prefix_ids and self.prefix_len == len(prefix_ids):
            self.restore_to_prefix()
            return 0

        # Check if new prefix strictly extends cached_prefix_ids (common when adding prev_tail to same anchors)
        lcp = 0
        for a, b in zip(self.cached_prefix_ids, prefix_ids):
            if a == b:
                lcp += 1
            else:
                break

        fa_buf_len = 0
        if self.backbone.fa_idx is not None:
            fa_c = self.cache[self.backbone.fa_idx]
            if getattr(fa_c, "keys", None) is not None:
                fa_buf_len = int(fa_c.keys.shape[2])

        can_extend = (
            len(self.cached_prefix_ids) > 0
            and lcp == len(self.cached_prefix_ids)
            and len(prefix_ids) > lcp
            and fa_buf_len <= self.max_kv_reset
        )

        if can_extend:
            self.restore_to_prefix()
            start_pos = lcp
        else:
            self.cache = self._make_prompt_cache(self.text_model)
            self.linear_snapshots.clear()
            start_pos = 0

        new_tokens = len(prefix_ids) - start_pos
        for s in range(start_pos, len(prefix_ids), chunk_size):
            e = min(len(prefix_ids), s + chunk_size)
            inp = mx.array(prefix_ids[s:e], dtype=mx.int32)[None, :]
            _ = self.backbone(inp, cache=self.cache)
            mx.eval([c.state for c in self.cache])

        self.cached_prefix_ids = list(prefix_ids)
        self._capture_snapshot(len(prefix_ids))
        return new_tokens


def _compute_nll_from_hidden(text_model: Any, backbone: Any, h_slice: Any, target_ids: Any) -> Any:
    import mlx.core as mx
    import mlx.nn as nn

    if text_model.args.tie_word_embeddings:
        logits = backbone.embed_tokens.as_linear(h_slice)
    else:
        logits = text_model.lm_head(h_slice)
    return nn.losses.cross_entropy(logits.astype(mx.float32), target_ids, reduction="none")


def _extract_chunked_selected_attn(
    q_probe: Any,
    k_sel: Any,
    scale: float,
    L_test_start: int,
    L_total: int,
    R_para: Any,
    Q_para: Any,
    chunk_q: int = 512,
) -> Any:
    import mlx.core as mx

    L_probe_q = q_probe.shape[2]
    k_sel_t = k_sel.transpose(0, 1, 3, 2)
    k_pos = np.arange(L_total)[None, :]

    if L_probe_q <= chunk_q:
        q_pos = np.arange(L_test_start, L_total)[:, None]
        mask_mx = mx.array((q_pos >= k_pos)[None, None, :, :], dtype=mx.bool_)
        scores = mx.matmul(q_probe, k_sel_t) * scale
        scores = mx.where(mask_mx, scores, mx.array(-1e9, dtype=scores.dtype))
        weights = mx.softmax(scores.astype(mx.float32), axis=-1)[0]
        mass = mx.matmul(weights, R_para)
        return mx.matmul(Q_para, mass)

    mass_chunks = []
    for qs in range(0, L_probe_q, chunk_q):
        qe = min(L_probe_q, qs + chunk_q)
        q_pos = np.arange(L_test_start + qs, L_test_start + qe)[:, None]
        mask_mx = mx.array((q_pos >= k_pos)[None, None, :, :], dtype=mx.bool_)
        scores = mx.matmul(q_probe[:, :, qs:qe, :], k_sel_t) * scale
        scores = mx.where(mask_mx, scores, mx.array(-1e9, dtype=scores.dtype))
        weights = mx.softmax(scores.astype(mx.float32), axis=-1)[0]
        mass_chunks.append(mx.matmul(weights, R_para))
    mass_full = mx.concatenate(mass_chunks, axis=1)
    return mx.matmul(Q_para, mass_full)


def run_hybrid_cached_book_pass(
    cache_mgr: HybridPrefixCacheManager,
    prefix_len: int,
    test_ids: List[int],
    para_spans_global: List[Tuple[int, int]],
    sink_end: int,
    ctx_span: Tuple[int, int],
    layer_heads: Dict[int, List[int]],
) -> Tuple[List[float], Dict[Tuple[int, int], np.ndarray]]:
    """Run hybrid Gated-DeltaNet + Full-Softmax forward pass with exact Qwen3NextAttention probing."""
    import mlx.core as mx
    from mlx_lm.models.base import (
        create_attention_mask,
        create_ssm_mask,
        scaled_dot_product_attention,
    )

    text_model = cache_mgr.text_model
    backbone = cache_mgr.backbone
    layers = cache_mgr.layers
    cache = cache_mgr.cache

    L_test = len(test_ids)
    L_total = prefix_len + L_test
    L_test_start = para_spans_global[0][0]
    L_probe_q = L_total - L_test_start
    sep_offset = L_test_start - prefix_len
    T = len(para_spans_global)

    R_np = np.zeros((L_total, 2 + T), dtype=np.float32)
    R_np[:sink_end, 0] = 1.0
    if ctx_span[1] > ctx_span[0]:
        R_np[ctx_span[0] : ctx_span[1], 1] = 1.0
    for u, (ps, pe) in enumerate(para_spans_global):
        R_np[ps:pe, 2 + u] = 1.0
    R_para = mx.array(R_np, dtype=mx.float32)

    Q_np = np.zeros((T, L_probe_q), dtype=np.float32)
    for t, (ps, pe) in enumerate(para_spans_global):
        cnt = max(1, pe - ps)
        Q_np[t, (ps - L_test_start) : (pe - L_test_start)] = 1.0 / cnt
    Q_para = mx.array(Q_np, dtype=mx.float32)

    inp = mx.array(test_ids, dtype=mx.int32)[None, :]
    h = backbone.embed_tokens(inp)

    fa_mask = create_attention_mask(h, cache[backbone.fa_idx]) if backbone.fa_idx is not None else "causal"
    ssm_mask = create_ssm_mask(h, cache[backbone.ssm_idx]) if backbone.ssm_idx is not None else None

    probe_set = set(layer_heads.keys())
    attn_tensors: Dict[int, Any] = {}

    for l_idx, (layer, c) in enumerate(zip(layers, cache)):
        is_lin = getattr(layer, "is_linear", False)
        if (not is_lin) and (l_idx in probe_set):
            xn = layer.input_layernorm(h)
            sa = layer.self_attn
            q_proj_out = sa.q_proj(xn)
            queries, gate = mx.split(
                q_proj_out.reshape(1, L_test, sa.num_attention_heads, -1), 2, axis=-1
            )
            gate = gate.reshape(1, L_test, -1)
            keys = sa.k_proj(xn)
            values = sa.v_proj(xn)

            queries = sa.q_norm(queries).transpose(0, 2, 1, 3)
            keys = sa.k_norm(keys.reshape(1, L_test, sa.num_key_value_heads, -1)).transpose(0, 2, 1, 3)
            values = values.reshape(1, L_test, sa.num_key_value_heads, -1).transpose(0, 2, 1, 3)

            queries = sa.rope(queries, offset=c.offset)
            keys = sa.rope(keys, offset=c.offset)
            k_full, v_full = c.update_and_fetch(keys, values)

            out = scaled_dot_product_attention(
                queries, k_full, v_full, cache=c, scale=sa.scale, mask=fa_mask
            )
            out = out.transpose(0, 2, 1, 3).reshape(1, L_test, -1)
            h_mid = h + sa.o_proj(out * mx.sigmoid(gate))
            h = h_mid + layer.mlp(layer.post_attention_layernorm(h_mid))

            sel_q = layer_heads[l_idx]
            n_rep = sa.num_attention_heads // sa.num_key_value_heads
            sel_kv = [qh // n_rep for qh in sel_q]
            q_probe = queries[:, mx.array(sel_q, dtype=mx.int32), sep_offset:, :]
            k_sel = k_full[:, mx.array(sel_kv, dtype=mx.int32), :, :]
            attn_tensors[l_idx] = _extract_chunked_selected_attn(
                q_probe=q_probe,
                k_sel=k_sel,
                scale=sa.scale,
                L_test_start=L_test_start,
                L_total=L_total,
                R_para=R_para,
                Q_para=Q_para,
            )
            mx.eval(h, attn_tensors[l_idx])
        else:
            h = layer(h, mask=(ssm_mask if is_lin else fa_mask), cache=c)

    h_norm = backbone.norm(h)
    h_pred = h_norm[:, sep_offset - 1 : L_test - 1, :]
    targets = mx.array(test_ids[sep_offset:], dtype=mx.int32)[None, :]
    nll = _compute_nll_from_hidden(text_model, backbone, h_pred, targets)[0]

    mx.eval(nll, *attn_tensors.values())
    nll_np = np.array(nll, dtype=np.float32)

    bits_per_para: List[float] = []
    for ps, pe in para_spans_global:
        seg = nll_np[(ps - L_test_start) : (pe - L_test_start)]
        bits_per_para.append(float(np.mean(seg) / LN2) if len(seg) > 0 else 0.0)

    per_head_stats: Dict[Tuple[int, int], np.ndarray] = {}
    for l_idx, t_arr in attn_tensors.items():
        arr_np = np.array(t_arr, dtype=np.float32)
        for qi, qh in enumerate(layer_heads[l_idx]):
            per_head_stats[(l_idx, qh)] = arr_np[qi]

    cache_mgr.restore_to_prefix()
    return bits_per_para, per_head_stats


def run_noctx_pass(
    model: Any,
    noctx_ids: List[int],
    para_spans_noctx: List[Tuple[int, int]],
) -> List[float]:
    """Run uncached no-context forward pass returning per-paragraph H_noctx (bits/token)."""
    import mlx.core as mx

    text_model, backbone, _ = _unwrap_qwen35_components(model)
    L = len(noctx_ids)
    L_test_start = para_spans_noctx[0][0]
    inp = mx.array(noctx_ids, dtype=mx.int32)[None, :]
    h = backbone(inp, cache=None)
    h_pred = h[:, L_test_start - 1 : L - 1, :]
    targets = mx.array(noctx_ids[L_test_start:L], dtype=mx.int32)[None, :]
    nll = _compute_nll_from_hidden(text_model, backbone, h_pred, targets)[0]
    mx.eval(nll)
    nll_np = np.array(nll, dtype=np.float32)
    bits_per_para: List[float] = []
    for ps, pe in para_spans_noctx:
        seg = nll_np[(ps - L_test_start) : (pe - L_test_start)]
        bits_per_para.append(float(np.mean(seg) / LN2) if len(seg) > 0 else 0.0)
    return bits_per_para


def run_prior_microbatched_pass(
    model: Any,
    header_ids: List[int],
    para_ids_list: List[List[int]],
    micro_batch_size: int = 8,
) -> List[float]:
    """Compute H_prior(p_t) via length-sorted causal right-padded micro-batches `[B, S_bucket]`.

    Completely avoids 2D block-diagonal sequence concatenation so linear `GatedDeltaNet` conv1d
    and recurrent states NEVER leak across paragraphs, while running B=8 paragraphs in parallel.
    """
    import mlx.core as mx

    text_model, backbone, _ = _unwrap_qwen35_components(model)
    L_hdr = len(header_ids)
    pad_tok = header_ids[-1] if header_ids else 0

    indexed_seqs = [(idx, list(header_ids) + list(p_ids)) for idx, p_ids in enumerate(para_ids_list)]
    indexed_seqs.sort(key=lambda pair: len(pair[1]))

    bits_out = [0.0] * len(para_ids_list)

    for lo in range(0, len(indexed_seqs), micro_batch_size):
        chunk = indexed_seqs[lo : lo + micro_batch_size]
        bsz = len(chunk)
        max_len = max(len(seq) for _, seq in chunk)
        arr = np.full((bsz, max_len), pad_tok, dtype=np.int32)
        for b_i, (_, seq) in enumerate(chunk):
            arr[b_i, : len(seq)] = seq

        inp = mx.array(arr, dtype=mx.int32)
        h = backbone(inp, cache=None)
        # Slice prediction states [:, L_hdr - 1 : max_len - 1, :]
        h_pred = h[:, L_hdr - 1 : max_len - 1, :]
        targets = mx.array(arr[:, L_hdr:max_len], dtype=mx.int32)
        nll = _compute_nll_from_hidden(text_model, backbone, h_pred, targets)
        mx.eval(nll)
        nll_np = np.array(nll, dtype=np.float32)

        for b_i, (orig_idx, seq) in enumerate(chunk):
            p_len = len(seq) - L_hdr
            if p_len > 0:
                bits_out[orig_idx] = float(np.mean(nll_np[b_i, :p_len]) / LN2)
            else:
                bits_out[orig_idx] = 0.0

    return bits_out


def cusum_detect(seq: np.ndarray, kappa_scale: float = 0.25) -> dict:
    T = len(seq)
    if T < 4:
        return {"online_max": 0.0, "k_online": -1}
    n_base = min(3, max(2, T // 4))
    mu0 = float(np.mean(seq[:n_base]))
    sigma0 = float(max(np.std(seq[:n_base]), np.std(seq) * 0.5, 0.08))
    kappa = kappa_scale * sigma0
    C = np.zeros(T, dtype=np.float64)
    for t in range(T):
        prev = C[t - 1] if t > 0 else 0.0
        C[t] = max(0.0, prev + (mu0 - seq[t] - kappa))
    t_peak = int(np.argmax(C))
    online_max = float(C[t_peak])
    k_online = 1
    for u in range(t_peak, -1, -1):
        if C[u] <= 1e-9:
            k_online = min(T - 1, u + 1)
            break
    return {"online_max": online_max, "k_online": int(k_online)}


def compute_attention_curves(
    per_head_stats: Dict[Tuple[int, int], np.ndarray],
    head_spec: Dict[str, List[Tuple[int, int]]],
    T_kept: int,
) -> Dict[str, List[float]]:
    r_book_t = np.mean([per_head_stats[lh][:, 1] for lh in head_spec["r_book"]], axis=0)
    r_sink_t = np.mean([per_head_stats[lh][:, 0] for lh in head_spec["r_sink"]], axis=0)

    P_local = np.mean([per_head_stats[lh][:, 2:] for lh in head_spec["r_local"]], axis=0)
    r_local_t = np.zeros(T_kept, dtype=np.float32)
    r_prefix_t = np.zeros(T_kept, dtype=np.float32)
    for t in range(1, T_kept):
        u_lo = max(0, t - 2)
        r_local_t[t] = float(np.sum(P_local[t, u_lo:t]))
        if t >= 3:
            u_pref = min(3, t - 2)
            r_prefix_t[t] = float(np.sum(P_local[t, :u_pref]))

    return {
        "r_book": [float(np.clip(v, 0.0, 1.0)) for v in r_book_t],
        "r_local": [float(np.clip(v, 0.0, 1.0)) for v in r_local_t],
        "r_sink": [float(np.clip(v, 0.0, 1.0)) for v in r_sink_t],
        "r_prefix": [float(np.clip(v, 0.0, 1.0)) for v in r_prefix_t],
    }


def load_or_calibrate_specialist_heads(
    model: Any,
    tokenizer: Any,
    model_id: str,
    records: Sequence[dict],
    out_json_path: Path,
    max_ctx_tokens: int = 4096,
    max_test_tokens: int = 1280,
    per_anchor_chars: int = 950,
    calib_samples: int = 48,
    seed: int = 20261219,
) -> Dict[str, List[Tuple[int, int]]]:
    """Load cached specialist `(layer, head)` map or calibrate empirically across Full-Softmax layers."""
    if out_json_path.is_file():
        raw = json.loads(out_json_path.read_text(encoding="utf-8"))
        spec = {
            k: [(int(pair[0]), int(pair[1])) for pair in raw["heads"][k]]
            for k in ("r_book", "r_local", "r_sink", "r_prefix")
        }
        print(f"[HEAD-SPEC] Loaded cached specialist heads for {model_id} from {out_json_path}", flush=True)
        return spec

    import mlx.core as mx

    text_model, _, layers = _unwrap_qwen35_components(model)
    all_fa_layers = [idx for idx, lyr in enumerate(layers) if not getattr(lyr, "is_linear", False)]
    n_heads = int(text_model.args.num_attention_heads)

    pref_cand = CANDIDATE_FA_LAYERS_35B if "35B" in model_id else CANDIDATE_FA_LAYERS_27B
    probe_fa = [l_i for l_i in pref_cand if l_i in all_fa_layers]
    if not probe_fa:
        probe_fa = all_fa_layers[len(all_fa_layers) // 3 :] or all_fa_layers

    all_layer_heads = {l_i: list(range(n_heads)) for l_i in probe_fa}

    rng = random.Random(seed)
    by_arch: Dict[str, List[dict]] = defaultdict(list)
    for r in records:
        by_arch[str(r["archetype"])].append(r)

    calib_pool: List[dict] = []
    per_bucket = max(4, calib_samples // 6)
    for arch in (
        "CLEAN_POV_CUTAWAY",
        "CLEAN_CONTIGUOUS",
        "WHOLE_FOREIGN_SAME_AUTHOR",
        "WHOLE_FOREIGN_SAME_GENRE",
        "VIP_FRAGMENT_SOUP",
        "MID_CHAPTER_SPLICE",
    ):
        b_list = list(by_arch.get(arch, []))
        rng.shuffle(b_list)
        calib_pool.extend(b_list[:per_bucket])
    calib_pool = calib_pool[:calib_samples]
    calib_pool.sort(key=anchor_sort_key)

    print(
        f"[HEAD-CALIB] Probing {len(probe_fa)} Full-Softmax layers x {n_heads} heads on {len(calib_pool)} samples for {model_id}...",
        flush=True,
    )
    cache_mgr = HybridPrefixCacheManager(model)
    head_book_scores: Dict[Tuple[int, int], List[float]] = defaultdict(list)
    head_local_scores: Dict[Tuple[int, int], List[float]] = defaultdict(list)
    head_sink_scores: Dict[Tuple[int, int], List[float]] = defaultdict(list)
    sample_archs: List[str] = []

    t_cal_start = time.perf_counter()
    for cal_idx, s in enumerate(calib_pool, 1):
        t_s0 = time.perf_counter()
        ctx_text = build_ctx_text_from_anchors(s.get("anchor_texts", []), per_anchor_chars=per_anchor_chars)
        tok = prepare_aligned_sample_tokens(
            tokenizer=tokenizer,
            ctx_text=ctx_text,
            prev_tail=str(s.get("prev_tail") or ""),
            paragraphs=s["paragraphs"],
            cut_para_idx=int(s.get("cut_para_idx", -1)),
            max_test_tokens=min(860, max_test_tokens),
            max_ctx_tokens=min(2048, max_ctx_tokens),
        )
        T_k = len(tok["kept_para_indices"])
        if T_k < 3:
            continue
        cache_mgr.prepare_prefix(tok["prefix_ids"])
        _, per_head_stats = run_hybrid_cached_book_pass(
            cache_mgr=cache_mgr,
            prefix_len=len(tok["prefix_ids"]),
            test_ids=tok["test_ids"],
            para_spans_global=tok["para_spans_global"],
            sink_end=tok["sink_end"],
            ctx_span=tok["ctx_span"],
            layer_heads=all_layer_heads,
        )
        sample_archs.append(str(s["archetype"]))
        for lh, mat in per_head_stats.items():
            head_book_scores[lh].append(float(np.mean(mat[:, 1])))
            head_sink_scores[lh].append(float(np.mean(mat[:, 0])))
            P_loc = mat[:, 2:]
            loc_vals = [float(np.sum(P_loc[t, max(0, t - 2) : t])) for t in range(1, T_k)]
            head_local_scores[lh].append(float(np.mean(loc_vals)) if loc_vals else 0.0)
        mx.clear_cache()
        if cal_idx == 1 or cal_idx % 4 == 0 or cal_idx == len(calib_pool):
            el = time.perf_counter() - t_cal_start
            print(
                f"  [HEAD-CALIB {cal_idx:2d}/{len(calib_pool)}] {s['sample_id']} "
                f"({time.perf_counter() - t_s0:.2f}s) | avg={el / cal_idx:.2f}s/sample",
                flush=True,
            )

    mx.clear_cache()

    clean_idx = [i for i, a in enumerate(sample_archs) if a in ("CLEAN_POV_CUTAWAY", "CLEAN_CONTIGUOUS")]
    wf_idx = [i for i, a in enumerate(sample_archs) if a.startswith("WHOLE_FOREIGN_")]
    soup_idx = [i for i, a in enumerate(sample_archs) if a == "VIP_FRAGMENT_SOUP"]
    coh_idx = clean_idx + wf_idx

    def _rank_heads(score_map: Dict[Tuple[int, int], List[float]], pos_i: List[int], neg_i: List[int], invert: bool = False):
        ranked = []
        for lh, vals in score_map.items():
            if len(pos_i) >= 2 and len(neg_i) >= 2:
                y = [1] * len(pos_i) + [0] * len(neg_i)
                sc = [(-vals[i] if invert else vals[i]) for i in pos_i] + [
                    (-vals[i] if invert else vals[i]) for i in neg_i
                ]
                auc = float(roc_auc_score(y, sc))
            else:
                auc = float(np.mean([vals[i] for i in range(len(vals))]))
            ranked.append((auc, lh))
        ranked.sort(key=lambda x: (-x[0], x[1]))
        return [lh for _, lh in ranked[:8]], {f"L{lh[0]}_H{lh[1]}": round(auc, 4) for auc, lh in ranked[:8]}

    top_book, auc_book = _rank_heads(head_book_scores, clean_idx, wf_idx, invert=False)
    top_local, auc_local = _rank_heads(head_local_scores, coh_idx, soup_idx, invert=False)
    top_sink, auc_sink = _rank_heads(head_sink_scores, soup_idx, coh_idx, invert=False)

    spec = {
        "r_book": top_book,
        "r_local": top_local,
        "r_sink": top_sink,
        "r_prefix": list(top_local),
    }
    out_json_path.parent.mkdir(parents=True, exist_ok=True)
    out_json_path.write_text(
        json.dumps(
            {
                "modelId": model_id,
                "probedFullAttentionLayers": probe_fa,
                "calibrationSamples": len(sample_archs),
                "heads": {k: [list(p) for p in v] for k, v in spec.items()},
                "topHeadAUCs": {"r_book": auc_book, "r_local": auc_local, "r_sink": auc_sink},
            },
            ensure_ascii=False,
            indent=2,
        ),
        encoding="utf-8",
    )
    print(f"[HEAD-CALIB] Saved calibrated specialist heads to {out_json_path} | book_aucs={auc_book}", flush=True)
    return spec


def extract_hybrid_teacher_soft_label(
    model: Any,
    tokenizer: Any,
    cache_mgr: HybridPrefixCacheManager,
    head_spec: Dict[str, List[Tuple[int, int]]],
    teacher_tag: str,
    sample: dict,
    max_test_tokens: int = 1280,
    max_ctx_tokens: int = 4096,
    per_anchor_chars: int = 950,
    prior_batch_size: int = 8,
) -> Tuple[dict, dict]:
    """Run 3 aligned hybrid passes (snapshot-cached book, noctx, micro-batched prior)."""
    t0 = time.perf_counter()
    ctx_text = sample.get("ctx_text") or build_ctx_text_from_anchors(
        sample.get("anchor_texts", []), per_anchor_chars=per_anchor_chars
    )
    prev_tail = str(sample.get("prev_tail") or "")
    cut_idx_gt = int(sample.get("cut_para_idx", -1))

    tok = prepare_aligned_sample_tokens(
        tokenizer=tokenizer,
        ctx_text=ctx_text,
        prev_tail=prev_tail,
        paragraphs=sample["paragraphs"],
        cut_para_idx=cut_idx_gt,
        max_test_tokens=max_test_tokens,
        max_ctx_tokens=max_ctx_tokens,
    )
    n_orig = tok["n_orig_paras"]
    kept_indices = tok["kept_para_indices"]
    layer_heads = _build_layer_head_map(head_spec)

    if not kept_indices:
        empty_arr = [0.0] * n_orig
        rec = {
            "sample_id": sample["sample_id"],
            "teacher_model": teacher_tag,
            "num_orig_paras": n_orig,
            "kept_para_indices": [],
            "para_valid_mask": list(empty_arr),
            "para_g_total": list(empty_arr),
            "para_g_book": list(empty_arr),
            "para_g_local": list(empty_arr),
            "para_r_book": list(empty_arr),
            "para_r_local": list(empty_arr),
            "para_r_sink": list(empty_arr),
            "para_r_prefix": list(empty_arr),
            "cusum_cut_idx": -1,
            "min_g_cut_idx": -1,
        }
        return rec, {"elapsed_sec": time.perf_counter() - t0, "new_ctx_tokens": 0, "test_tokens": 0}

    t_pref0 = time.perf_counter()
    new_ctx_toks = cache_mgr.prepare_prefix(tok["prefix_ids"])
    t_pref = time.perf_counter() - t_pref0

    t_book0 = time.perf_counter()
    h_book_kept, per_head_stats = run_hybrid_cached_book_pass(
        cache_mgr=cache_mgr,
        prefix_len=len(tok["prefix_ids"]),
        test_ids=tok["test_ids"],
        para_spans_global=tok["para_spans_global"],
        sink_end=tok["sink_end"],
        ctx_span=tok["ctx_span"],
        layer_heads=layer_heads,
    )
    t_book = time.perf_counter() - t_book0

    t_noctx0 = time.perf_counter()
    h_noctx_kept = run_noctx_pass(model, tok["noctx_ids"], tok["para_spans_noctx"])
    t_noctx = time.perf_counter() - t_noctx0

    t_prior0 = time.perf_counter()
    h_prior_kept = run_prior_microbatched_pass(
        model, tok["header_ids"], tok["para_ids_kept"], micro_batch_size=prior_batch_size
    )
    t_prior = time.perf_counter() - t_prior0

    g_total_kept = [hp - hb for hp, hb in zip(h_prior_kept, h_book_kept)]
    g_book_kept = [hn - hb for hn, hb in zip(h_noctx_kept, h_book_kept)]
    g_local_kept = [hp - hn for hp, hn in zip(h_prior_kept, h_noctx_kept)]
    attn_kept = compute_attention_curves(per_head_stats, head_spec, len(kept_indices))

    def _scatter(vals_kept: List[float]) -> List[float]:
        out = [0.0] * n_orig
        for orig_idx, val in zip(kept_indices, vals_kept):
            out[orig_idx] = round(float(val), 6) if math.isfinite(val) else 0.0
        return out

    para_valid_mask = [0.0] * n_orig
    for orig_idx in kept_indices:
        para_valid_mask[orig_idx] = 1.0

    cusum_res = cusum_detect(np.array(g_total_kept, dtype=np.float64))
    cusum_cut_idx = -1
    if cusum_res["online_max"] >= 0.80 and 1 <= cusum_res["k_online"] < len(kept_indices):
        cusum_cut_idx = int(kept_indices[cusum_res["k_online"]])

    min_g_cut_idx = -1
    if len(kept_indices) >= 5:
        sub_gt = g_total_kept[2:-1]
        best_rel = int(np.argmin(sub_gt))
        if float(sub_gt[best_rel]) < 0.12:
            min_g_cut_idx = int(kept_indices[2 + best_rel])
    elif len(kept_indices) >= 3:
        sub_gt = g_total_kept[2:]
        best_rel = int(np.argmin(sub_gt))
        if float(sub_gt[best_rel]) < 0.12:
            min_g_cut_idx = int(kept_indices[2 + best_rel])

    record = {
        "sample_id": sample["sample_id"],
        "teacher_model": teacher_tag,
        "num_orig_paras": n_orig,
        "kept_para_indices": kept_indices,
        "para_valid_mask": para_valid_mask,
        "para_g_total": _scatter(g_total_kept),
        "para_g_book": _scatter(g_book_kept),
        "para_g_local": _scatter(g_local_kept),
        "para_r_book": _scatter(attn_kept["r_book"]),
        "para_r_local": _scatter(attn_kept["r_local"]),
        "para_r_sink": _scatter(attn_kept["r_sink"]),
        "para_r_prefix": _scatter(attn_kept["r_prefix"]),
        "cusum_cut_idx": cusum_cut_idx,
        "min_g_cut_idx": min_g_cut_idx,
    }
    stats = {
        "elapsed_sec": time.perf_counter() - t0,
        "pref_sec": t_pref,
        "book_sec": t_book,
        "noctx_sec": t_noctx,
        "prior_sec": t_prior,
        "prefix_tokens": len(tok["prefix_ids"]),
        "new_ctx_tokens": new_ctx_toks,
        "test_tokens": len(tok["test_ids"]),
        "kept_paras": len(kept_indices),
        "orig_paras": n_orig,
    }
    return record, stats


def load_jsonl(path: Path) -> List[dict]:
    out: List[dict] = []
    if not path.is_file():
        return out
    with path.open("r", encoding="utf-8") as f:
        for ln in f:
            s = ln.strip()
            if s:
                out.append(json.loads(s))
    return out


def _estimate_sample_anomaly_prob(t_rec: dict) -> float:
    """Compute chapter-level teacher anomaly score z in [0, 1] matching train_student.py formula."""
    kept = t_rec.get("kept_para_indices") or []
    if not kept:
        return 0.5
    gb = np.array([float(t_rec["para_g_book"][k]) for k in kept], dtype=np.float64)
    gt = np.array([float(t_rec["para_g_total"][k]) for k in kept], dtype=np.float64)
    rb = np.array([float(t_rec["para_r_book"][k]) for k in kept], dtype=np.float64)
    rl = np.array([float(t_rec["para_r_local"][k]) for k in kept], dtype=np.float64)
    rs = np.array([float(t_rec["para_r_sink"][k]) for k in kept], dtype=np.float64)

    p_book = 1.0 / (1.0 + np.exp(np.clip(12.0 * gb + 10.0 * (rb - 0.155), -30.0, 30.0)))
    p_loc = 1.0 / (
        1.0 + np.exp(np.clip(1.2 * (gt - 1.15) + 16.0 * (rl - 0.130) - 10.0 * (rs - 0.320), -30.0, 30.0))
    )
    z = np.maximum(p_book, p_loc)
    return float(np.mean(z))


def select_hard_samples_for_27b_arbiter(
    core_records: Sequence[dict],
    labels_35b: Dict[str, dict],
    arbiter_budget: int = 1500,
) -> List[dict]:
    """Mine top `arbiter_budget` ambiguous / same-author / POV-cutaway / boundary samples for 27B."""
    scored: List[Tuple[float, dict]] = []
    for s in core_records:
        sid = str(s["sample_id"])
        t35 = labels_35b.get(sid)
        if t35 is None:
            continue
        z35 = _estimate_sample_anomaly_prob(t35)
        ch_lbl = int(s.get("chapter_label", 0))
        arch = str(s.get("archetype", ""))

        is_gt_anom = 1.0 if ch_lbl in (1, 2, 3) else 0.0
        disagree = abs(is_gt_anom - z35)
        uncertainty = 1.0 - min(1.0, abs(z35 - 0.5) * 2.0)  # peaks at z35 == 0.5

        arch_bonus = 0.0
        if arch == "WHOLE_FOREIGN_SAME_AUTHOR":
            arch_bonus = 0.45
        elif arch == "CLEAN_POV_CUTAWAY":
            arch_bonus = 0.40
        elif arch == "MID_CHAPTER_SPLICE":
            cut_gt = int(s.get("cut_para_idx", -1))
            cut_pred = int(t35.get("min_g_cut_idx", -1))
            arch_bonus = 0.35 if (cut_gt >= 0 and (cut_pred < 0 or abs(cut_pred - cut_gt) > 1)) else 0.15
        elif arch == "WHOLE_FOREIGN_SAME_GENRE":
            arch_bonus = 0.20

        priority = 1.4 * disagree + 0.9 * uncertainty + arch_bonus
        scored.append((priority, s))

    scored.sort(key=lambda pair: (-pair[0], str(pair[1]["sample_id"])))
    picked = [s for _, s in scored[: min(arbiter_budget, len(scored))]]
    picked.sort(key=anchor_sort_key)
    return picked


def fuse_dual_teacher_labels(
    core_records: Sequence[dict],
    out_35b_path: Path,
    out_27b_path: Path,
    fused_out_path: Path,
    w_27b: float = 0.60,
) -> dict:
    """Fuse 35B-A3B primary labels with 27B-Dense arbiter labels (0.40 * 35B + 0.60 * 27B on hard set)."""
    map_35b = {str(r["sample_id"]): r for r in load_jsonl(out_35b_path)}
    map_27b = {str(r["sample_id"]): r for r in load_jsonl(out_27b_path)}
    src_by_id = {str(r["sample_id"]): r for r in core_records}
    w_35b = 1.0 - w_27b

    float_keys = (
        "para_g_total",
        "para_g_book",
        "para_g_local",
        "para_r_book",
        "para_r_local",
        "para_r_sink",
        "para_r_prefix",
    )

    # Compute per-teacher z-score stats on `para_g_total` / `para_g_book` so opposite-sign scales fuse cleanly!
    def _teacher_stats(t_map: Dict[str, dict], fk: str) -> Tuple[float, float]:
        vals: List[float] = []
        for rec in t_map.values():
            for idx in rec.get("kept_para_indices") or ():
                vals.append(float(rec[fk][idx]))
        if len(vals) < 10:
            return 0.0, 1.0
        arr = np.array(vals, dtype=np.float64)
        return float(np.mean(arr)), max(1e-4, float(np.std(arr)))

    g35_mu, g35_sd = _teacher_stats(map_35b, "para_g_total")
    g27_mu, g27_sd = _teacher_stats(map_27b, "para_g_total")
    gb35_mu, gb35_sd = _teacher_stats(map_35b, "para_g_book")
    gb27_mu, gb27_sd = _teacher_stats(map_27b, "para_g_book")

    fused_rows: List[dict] = []
    arbitrated_n = 0

    for sid, r35 in map_35b.items():
        if sid not in map_27b:
            n_orig = int(r35["num_orig_paras"])
            z_arr = [0.0] * n_orig
            for idx in r35["kept_para_indices"]:
                z_val = 0.65 * ((float(r35["para_g_total"][idx]) - g35_mu) / g35_sd) + 0.35 * (
                    (float(r35["para_g_book"][idx]) - gb35_mu) / gb35_sd
                )
                z_arr[idx] = round(float(1.0 / (1.0 + math.exp(max(-12.0, min(12.0, z_val))))), 6)
            fused_rows.append({**r35, "para_z_teacher": z_arr})
            continue

        r27 = map_27b[sid]
        arbitrated_n += 1
        n_orig = int(r35["num_orig_paras"])
        kept_union = sorted(set(r35["kept_para_indices"]) | set(r27["kept_para_indices"]))
        set35 = set(r35["kept_para_indices"])
        set27 = set(r27["kept_para_indices"])

        valid_mask = [1.0 if i in kept_union else 0.0 for i in range(n_orig)]
        merged_arrays: Dict[str, List[float]] = {}
        for fk in float_keys:
            arr = [0.0] * n_orig
            for idx in kept_union:
                in35 = idx in set35
                in27 = idx in set27
                if in35 and in27:
                    val = w_35b * float(r35[fk][idx]) + w_27b * float(r27[fk][idx])
                elif in27:
                    val = float(r27[fk][idx])
                else:
                    val = float(r35[fk][idx])
                if fk.startswith("para_r_"):
                    val = min(1.0, max(0.0, val))
                arr[idx] = round(val, 6)
            merged_arrays[fk] = arr

        # Calibrated logistic `para_z_teacher` (per-teacher standardized, higher = more anomalous!)
        z_arr = [0.0] * n_orig
        for idx in kept_union:
            z_parts: List[Tuple[float, float]] = []
            if idx in set35:
                z35 = 0.65 * ((float(r35["para_g_total"][idx]) - g35_mu) / g35_sd) + 0.35 * (
                    (float(r35["para_g_book"][idx]) - gb35_mu) / gb35_sd
                )
                z_parts.append((w_35b, z35))
            if idx in set27:
                z27 = 0.65 * ((float(r27["para_g_total"][idx]) - g27_mu) / g27_sd) + 0.35 * (
                    (float(r27["para_g_book"][idx]) - gb27_mu) / gb27_sd
                )
                z_parts.append((w_27b, z27))
            w_sum = sum(w for w, _ in z_parts)
            z_mix = sum(w * z for w, z in z_parts) / max(1e-6, w_sum)
            z_arr[idx] = round(float(1.0 / (1.0 + math.exp(max(-12.0, min(12.0, z_mix))))), 6)

        # NO oracle `gt_cut` peek! Prefer 27B arbiter cut, falling back to 35B.
        c27 = int(r27.get("min_g_cut_idx", -1))
        c35 = int(r35.get("min_g_cut_idx", -1))
        min_g_cut = c27 if c27 >= 0 else c35

        cusum_cut = int(r27["cusum_cut_idx"]) if int(r27["cusum_cut_idx"]) >= 0 else int(r35["cusum_cut_idx"])

        fused_rows.append(
            {
                "sample_id": sid,
                "teacher_model": "Qwen4-35B-A3B+Qwen3.8-27B-Fused",
                "num_orig_paras": n_orig,
                "kept_para_indices": kept_union,
                "para_valid_mask": valid_mask,
                **merged_arrays,
                "para_z_teacher": z_arr,
                "cusum_cut_idx": cusum_cut,
                "min_g_cut_idx": min_g_cut,
            }
        )

    tmp_p = fused_out_path.with_suffix(".jsonl.tmp")
    with tmp_p.open("w", encoding="utf-8") as f:
        for row in fused_rows:
            f.write(json.dumps(row, ensure_ascii=False) + "\n")
    tmp_p.replace(fused_out_path)

    summary = {
        "totalDistilled": len(fused_rows),
        "primary35BCount": len(map_35b),
        "arbiter27BCount": arbitrated_n,
        "fusedOutputPath": str(fused_out_path),
    }
    print("[DUAL-TEACHER-FUSED]", json.dumps(summary, ensure_ascii=False), flush=True)
    return summary


def run_model_distillation_loop(
    model_id: str,
    teacher_tag: str,
    samples: List[dict],
    all_core_for_calib: Sequence[dict],
    out_path: Path,
    heads_cache_path: Path,
    manifest_path: Path,
    max_ctx_tokens: int,
    max_test_tokens: int,
    per_anchor_chars: int,
    flush_every: int = 20,
    resume: bool = True,
) -> None:
    """Distill `samples` with `model_id` incrementally (supports `--resume`)."""
    import mlx.core as mx

    # Cap MLX Metal recycling pool to 256 MiB so 19 GiB 35B weights never trigger SSD swap on 32 GiB RAM
    if hasattr(mx, "set_cache_limit"):
        mx.set_cache_limit(256 * 1024 * 1024)
    elif hasattr(mx, "metal") and hasattr(mx.metal, "set_cache_limit"):
        mx.metal.set_cache_limit(256 * 1024 * 1024)

    out_path.parent.mkdir(parents=True, exist_ok=True)
    existing_ids = {str(r["sample_id"]) for r in load_jsonl(out_path)} if (resume and out_path.is_file()) else set()
    todo = [s for s in samples if str(s["sample_id"]) not in existing_ids]
    print(
        f"[{teacher_tag}] total={len(samples)} already_done={len(existing_ids)} remaining={len(todo)}",
        flush=True,
    )
    if not todo:
        return

    model, tokenizer, _meta, t_load = load_local_mlx_teacher(model_id, manifest_path=manifest_path)
    print(f"[{teacher_tag}] Loaded {model_id} in {t_load:.2f}s", flush=True)

    head_spec = load_or_calibrate_specialist_heads(
        model=model,
        tokenizer=tokenizer,
        model_id=model_id,
        records=all_core_for_calib,
        out_json_path=heads_cache_path,
        max_ctx_tokens=max_ctx_tokens,
        max_test_tokens=max_test_tokens,
        per_anchor_chars=per_anchor_chars,
    )

    cache_mgr = HybridPrefixCacheManager(model)
    mode = "a" if (resume and out_path.is_file() and existing_ids) else "w"
    buf: List[str] = []
    times: List[float] = []

    with out_path.open(mode, encoding="utf-8") as f_out:
        for i, sample in enumerate(todo):
            rec, st = extract_hybrid_teacher_soft_label(
                model=model,
                tokenizer=tokenizer,
                cache_mgr=cache_mgr,
                head_spec=head_spec,
                teacher_tag=teacher_tag,
                sample=sample,
                max_test_tokens=max_test_tokens,
                max_ctx_tokens=max_ctx_tokens,
                per_anchor_chars=per_anchor_chars,
            )
            assert len(rec["para_g_total"]) == len(sample["paragraphs"])
            buf.append(json.dumps(rec, ensure_ascii=False) + "\n")
            times.append(st["elapsed_sec"])
            mx.clear_cache()

            if i == 0 or len(buf) >= flush_every or (i + 1) == len(todo):
                f_out.writelines(buf)
                f_out.flush()
                buf.clear()
                avg_recent = float(np.mean(times[-50:]))
                avg_all = float(np.mean(times))
                eta_h = avg_all * (len(todo) - i - 1) / 3600.0
                print(
                    f"  [{teacher_tag} {len(existing_ids) + i + 1:5d}/{len(samples)}] "
                    f"{sample['sample_id']} ({st['elapsed_sec']:.2f}s, pref={st['new_ctx_tokens']}/{st['prefix_tokens']}, "
                    f"test={st['test_tokens']}) | avg50={avg_recent:.2f}s | ETA={eta_h:.2f}h",
                    flush=True,
                )
                gc.collect()

    del model, tokenizer, cache_mgr
    mx.clear_cache()
    gc.collect()


def dry_run_dual_teachers(args: argparse.Namespace) -> None:
    """CPU-only verification of both downloaded 35B/27B snapshots, layer topologies, tokenizers, and LCP reuse."""
    from transformers import AutoTokenizer

    for role, mid in (("PRIMARY-35B-A3B", PRIMARY_MODEL_ID), ("ARBITER-27B-DENSE", ARBITER_MODEL_ID)):
        ready, ldir, meta = resolve_local_teacher_dir(mid, manifest_path=Path(args.manifest))
        assert ready, f"{role} ({mid}) failed readiness check: {ldir}"
        fa_layers = meta.get("fullAttentionLayers") or []
        lin_layers = meta.get("linearAttentionLayers") or []
        print(
            f"[DRY-RUN {role}] VERIFIED dir={ldir} | layers={meta.get('numHiddenLayers')} "
            f"(FullSoftmax={len(fa_layers)}: {fa_layers}, GatedDeltaNet={len(lin_layers)}) | "
            f"heads={meta.get('numAttentionHeads')}/{meta.get('numKeyValueHeads')}",
            flush=True,
        )

    _, dir_35b, _ = resolve_local_teacher_dir(PRIMARY_MODEL_ID, manifest_path=Path(args.manifest))
    _, dir_27b, _ = resolve_local_teacher_dir(ARBITER_MODEL_ID, manifest_path=Path(args.manifest))
    tok_35b = AutoTokenizer.from_pretrained(dir_35b, local_files_only=True)
    tok_27b = AutoTokenizer.from_pretrained(dir_27b, local_files_only=True)

    records = load_jsonl(Path(args.input))
    if not records:
        raise FileNotFoundError(f"No teacher_core records found at {args.input}")
    records_sorted = sorted(records, key=anchor_sort_key)

    prev_prefix: List[int] = []
    prefix_lens: List[int] = []
    reused_exact_or_ext = 0
    test_lens: List[int] = []
    splice_total = 0
    splice_preserved = 0

    for idx, s in enumerate(records_sorted):
        ctx_text = build_ctx_text_from_anchors(s.get("anchor_texts", []), per_anchor_chars=args.per_anchor_chars)
        cut_gt = int(s.get("cut_para_idx", -1))
        tok = prepare_aligned_sample_tokens(
            tokenizer=tok_35b,
            ctx_text=ctx_text,
            prev_tail=str(s.get("prev_tail") or ""),
            paragraphs=s["paragraphs"],
            cut_para_idx=cut_gt,
            max_test_tokens=args.max_test_tokens,
            max_ctx_tokens=args.max_ctx_tokens,
        )
        if idx < 5:
            # Cross-check 27B tokenizer compatibility on first 5 samples
            tok2 = prepare_aligned_sample_tokens(
                tokenizer=tok_27b,
                ctx_text=ctx_text,
                prev_tail=str(s.get("prev_tail") or ""),
                paragraphs=s["paragraphs"],
                cut_para_idx=cut_gt,
                max_test_tokens=args.max_test_tokens,
                max_ctx_tokens=args.max_ctx_tokens,
            )
            assert len(tok2["kept_para_indices"]) >= 1

        pids = tok["prefix_ids"]
        if prev_prefix and (pids == prev_prefix or (len(pids) > len(prev_prefix) and pids[: len(prev_prefix)] == prev_prefix)):
            reused_exact_or_ext += 1
        prev_prefix = pids
        prefix_lens.append(len(pids))
        test_lens.append(len(tok["test_ids"]))
        if cut_gt >= 0:
            splice_total += 1
            if cut_gt in tok["kept_para_indices"]:
                splice_preserved += 1

    buckets = Counter(str(r["archetype"]) for r in records_sorted)
    print(f"[DRY-RUN CORE] samples={len(records_sorted)} books={len({r['book_id'] for r in records_sorted})} buckets={dict(buckets)}")
    print(
        f"[DRY-RUN BUDGET] ctx_tokens mean={np.mean(prefix_lens):.1f} p90={np.percentile(prefix_lens, 90):.1f} max={np.max(prefix_lens)} (cap={args.max_ctx_tokens}) | "
        f"hybrid_snapshot_reuse={reused_exact_or_ext}/{len(records_sorted)} ({reused_exact_or_ext/max(1,len(records_sorted)):.1%})"
    )
    print(
        f"[DRY-RUN TEST] test_tokens mean={np.mean(test_lens):.1f} max={np.max(test_lens)} (cap={args.max_test_tokens}) | "
        f"splice_cut_preserved={splice_preserved}/{splice_total}"
    )
    assert splice_preserved == splice_total, f"Lost splice cut boundary: {splice_preserved}/{splice_total}"
    print("[DRY-RUN PASS] Dual teachers (35B-A3B + 27B-Dense), tokenizers, 4096-ctx budgets, and cut preservation 100% verified!")


def benchmark_hybrid_cache_equivalence(args: argparse.Namespace) -> None:
    """Metal GPU self-check proving O(1) hybrid snapshot cache matches fresh uncached forward (<1e-3)."""
    import mlx.core as mx

    records = sorted(load_jsonl(Path(args.input)), key=anchor_sort_key)[:8]
    model, tokenizer, _meta, t_load = load_local_mlx_teacher(PRIMARY_MODEL_ID, manifest_path=Path(args.manifest))
    print(f"[BENCHMARK-HYBRID] Loaded {PRIMARY_MODEL_ID} in {t_load:.2f}s", flush=True)
    head_spec = {
        "r_book": [(19, 0), (23, 0), (27, 0), (31, 0)],
        "r_local": [(19, 1), (23, 1), (27, 1), (31, 1)],
        "r_sink": [(15, 0), (19, 2), (23, 2), (27, 2)],
        "r_prefix": [(19, 1), (23, 1), (27, 1), (31, 1)],
    }
    cm = HybridPrefixCacheManager(model)
    max_g_diff = 0.0
    times = []
    for i, s in enumerate(records):
        rec_cached, st = extract_hybrid_teacher_soft_label(
            model, tokenizer, cm, head_spec, "Qwen3.5-35B-A3B-4bit", s,
            max_test_tokens=args.max_test_tokens, max_ctx_tokens=args.max_ctx_tokens, per_anchor_chars=args.per_anchor_chars,
        )
        times.append(st["elapsed_sec"])
        if i < 2:
            cm_fresh = HybridPrefixCacheManager(model)
            rec_fresh, _ = extract_hybrid_teacher_soft_label(
                model, tokenizer, cm_fresh, head_spec, "Qwen3.5-35B-A3B-4bit", s,
                max_test_tokens=args.max_test_tokens, max_ctx_tokens=args.max_ctx_tokens, per_anchor_chars=args.per_anchor_chars,
            )
            diff = float(np.max(np.abs(np.array(rec_cached["para_g_total"]) - np.array(rec_fresh["para_g_total"]))))
            max_g_diff = max(max_g_diff, diff)
        print(f"  [{i+1}/{len(records)}] {s['sample_id']} elapsed={st['elapsed_sec']:.2f}s new_ctx={st['new_ctx_tokens']}", flush=True)

    mx.clear_cache()
    print(f"[BENCHMARK-HYBRID DONE] mean_s={np.mean(times):.2f}s | max_snapshot_diff={max_g_diff:.6f}", flush=True)
    assert max_g_diff < 1e-3, f"Hybrid snapshot drift detected: {max_g_diff}"


def main() -> None:
    parser = argparse.ArgumentParser(description="V10 Hybrid Dual-Teacher (35B-A3B + 27B-Dense) MLX Distillation.")
    parser.add_argument("--input", default=str(DEFAULT_TEACHER_CORE))
    parser.add_argument("--manifest", default=str(DEFAULT_MANIFEST_PATH))
    parser.add_argument("--out-35b", default=str(DEFAULT_OUT_35B))
    parser.add_argument("--out-27b", default=str(DEFAULT_OUT_27B))
    parser.add_argument("--out", default=str(DEFAULT_OUT_FUSED))
    parser.add_argument("--heads-35b", default=str(DEFAULT_V10_DIR / "specialist_heads_35b.json"))
    parser.add_argument("--heads-27b", default=str(DEFAULT_V10_DIR / "specialist_heads_27b.json"))
    parser.add_argument("--phase", choices=("all", "primary-35b", "arbiter-27b", "fuse-only"), default="all")
    parser.add_argument("--arbiter-budget", type=int, default=1500)
    parser.add_argument("--arbiter-weight", type=float, default=0.60)
    parser.add_argument("--max-ctx-tokens", type=int, default=4096)
    parser.add_argument("--max-test-tokens", type=int, default=1280)
    parser.add_argument("--per-anchor-chars", type=int, default=950)
    parser.add_argument("--flush-every", type=int, default=20)
    parser.add_argument("--resume", action="store_true", default=True)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--benchmark-hybrid", action="store_true")
    args = parser.parse_args()

    if args.dry_run:
        dry_run_dual_teachers(args)
        return
    if args.benchmark_hybrid:
        benchmark_hybrid_cache_equivalence(args)
        return

    core_records = sorted(load_jsonl(Path(args.input)), key=anchor_sort_key)
    if not core_records:
        raise FileNotFoundError(f"Empty or missing teacher_core: {args.input}")

    if args.phase in ("all", "primary-35b"):
        run_model_distillation_loop(
            model_id=PRIMARY_MODEL_ID,
            teacher_tag="Qwen3.5-35B-A3B-4bit",
            samples=core_records,
            all_core_for_calib=core_records,
            out_path=Path(args.out_35b),
            heads_cache_path=Path(args.heads_35b),
            manifest_path=Path(args.manifest),
            max_ctx_tokens=args.max_ctx_tokens,
            max_test_tokens=args.max_test_tokens,
            per_anchor_chars=args.per_anchor_chars,
            flush_every=args.flush_every,
            resume=args.resume,
        )

    if args.phase in ("all", "arbiter-27b"):
        labels_35b = {str(r["sample_id"]): r for r in load_jsonl(Path(args.out_35b))}
        if not labels_35b:
            raise RuntimeError(f"Cannot run 27B arbiter before 35B output exists at {args.out_35b}")
        hard_samples = select_hard_samples_for_27b_arbiter(
            core_records=core_records,
            labels_35b=labels_35b,
            arbiter_budget=args.arbiter_budget,
        )
        run_model_distillation_loop(
            model_id=ARBITER_MODEL_ID,
            teacher_tag="Qwen3.8-27B-4bit",
            samples=hard_samples,
            all_core_for_calib=core_records,
            out_path=Path(args.out_27b),
            heads_cache_path=Path(args.heads_27b),
            manifest_path=Path(args.manifest),
            max_ctx_tokens=args.max_ctx_tokens,
            max_test_tokens=args.max_test_tokens,
            per_anchor_chars=args.per_anchor_chars,
            flush_every=max(10, args.flush_every // 2),
            resume=args.resume,
        )

    if args.phase in ("all", "arbiter-27b", "fuse-only"):
        fuse_dual_teacher_labels(
            core_records=core_records,
            out_35b_path=Path(args.out_35b),
            out_27b_path=Path(args.out_27b),
            fused_out_path=Path(args.out),
            w_27b=args.arbiter_weight,
        )


if __name__ == "__main__":
    main()
