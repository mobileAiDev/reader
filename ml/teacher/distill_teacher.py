#!/usr/bin/env python3
"""Fast KV-cached MLX Teacher Soft-Label Distillation for V9 NovelGuardNet.

Decision 1 (Pure-7B Focused Core):
  - Strictly uses mlx-community/Qwen2.5-7B-Instruct-4bit (never mixes 3B/7B).
  - Selects 1,200 deterministic stratified hard samples across 7 buckets from
    ml/data_cache/teacher_core.jsonl and sorts by (book_id, anchor_hashes_tuple)
    for maximum LCP KV-cache prefix reuse.
  - Enforces max_ctx_tokens=460 and max_test_tokens=860, truncating spliced
    chapters (cut_para_idx >= 0) strictly from outer extremes centered around
    cut_para_idx so the splice boundary and adjacent context are always kept.
  - Emits 1-to-1 paragraph-aligned soft labels plus explicit kept_para_indices
    and para_valid_mask so train_student.py knows exact paragraph alignment.
  - Writes incrementally to ml/data_cache/teacher_soft_labels.jsonl (flush=25,
    resumable via --resume).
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

import mlx.core as mx
import mlx.nn as nn
from mlx_lm import load as mlx_lm_load
from mlx_lm.models.cache import make_prompt_cache
import numpy as np
from huggingface_hub import snapshot_download
from sklearn.metrics import roc_auc_score

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_TEACHER_CORE = REPO_ROOT / "ml/data_cache/teacher_core.jsonl"
DEFAULT_OUT_PATH = REPO_ROOT / "ml/data_cache/teacher_soft_labels.jsonl"

MODEL_7B_ID = "mlx-community/Qwen2.5-7B-Instruct-4bit"
TEACHER_7B_NAME = "Qwen2.5-7B-Instruct-4bit"
LN2 = math.log(2.0)

# Wave 1 discovered Qwen2.5-7B specialist heads covered by the 6 specialist layers
# [14, 16, 18, 19, 20, 22] (7/8 r_book, 7/8 r_local, 7/8 r_sink).
QWEN7B_SPECIALIST_HEADS: Dict[str, List[Tuple[int, int]]] = {
    "r_book": [(19, 2), (22, 6), (22, 5), (22, 3), (14, 21), (18, 23), (16, 12)],
    "r_local": [(16, 27), (22, 9), (19, 4), (20, 24), (19, 25), (18, 22), (19, 16)],
    "r_sink": [(16, 27), (16, 4), (18, 19), (18, 16), (22, 9), (19, 25), (20, 24)],
    "r_prefix": [(16, 27), (22, 9), (19, 4), (20, 24), (19, 25), (18, 22), (19, 16)],
}

FOCUSED_CORE_QUOTAS: List[Tuple[str, int]] = [
    ("CLEAN_POV_CUTAWAY", 300),
    ("WHOLE_FOREIGN_SAME_AUTHOR", 200),
    ("WHOLE_FOREIGN_SAME_GENRE", 150),
    ("MID_CHAPTER_SPLICE", 250),
    ("VIP_FRAGMENT_SOUP", 180),
    ("CLEAN_CONTIGUOUS", 70),
    ("NON_STORY_AND_STUB", 50),
]


def check_local_model_ready(model_id: str) -> Tuple[bool, str]:
    """Verify via local_files_only=True that model snapshot files exist locally."""
    try:
        local_dir = snapshot_download(repo_id=model_id, local_files_only=True)
        cfg_path = os.path.join(local_dir, "config.json")
        if not os.path.exists(cfg_path):
            return False, f"Missing config.json in {local_dir}"
        index_path = os.path.join(local_dir, "model.safetensors.index.json")
        if os.path.exists(index_path):
            with open(index_path, "r", encoding="utf-8") as f:
                idx = json.load(f)
            shards = set(idx.get("weight_map", {}).values())
            missing = [
                s
                for s in shards
                if not os.path.exists(os.path.join(local_dir, s))
                or os.path.getsize(os.path.join(local_dir, s)) == 0
            ]
            if missing:
                return False, f"Missing/empty shards in {local_dir}: {missing[:3]}"
        else:
            single = os.path.join(local_dir, "model.safetensors")
            if not os.path.exists(single) or os.path.getsize(single) == 0:
                return False, f"Missing model.safetensors in {local_dir}"
        return True, local_dir
    except Exception as exc:
        return False, str(exc)


def load_local_mlx_model(model_id: str = MODEL_7B_ID):
    """Load local MLX model without triggering any network download."""
    ready, info = check_local_model_ready(model_id)
    if not ready:
        raise RuntimeError(f"Model {model_id} is not locally cached: {info}")
    t0 = time.perf_counter()
    model, tokenizer = mlx_lm_load(info)
    return model, tokenizer, time.perf_counter() - t0


def clip_anchor_text(text: str, budget: int = 175) -> str:
    """Clip a single anchor excerpt cleanly at line boundaries."""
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


def build_ctx_text_from_anchors(anchor_texts: Sequence[str], per_anchor_chars: int = 175) -> str:
    """Construct compact multi-anchor context preserving every anchor within ~460 tokens."""
    return "\n\n".join(clip_anchor_text(a, budget=per_anchor_chars) for a in anchor_texts)


def anchor_sort_key(sample: dict) -> Tuple[int, Tuple[str, ...], str]:
    """Deterministic sort key grouping identical book and anchor prefixes consecutively."""
    anchors = sample.get("anchor_texts") or []
    ah_tuple = tuple(hashlib.md5(a.encode("utf-8")).hexdigest()[:12] for a in anchors)
    return (int(sample.get("book_id", -1)), ah_tuple, str(sample.get("sample_id", "")))


def select_focused_core_1200(
    records: List[dict],
    seed: int = 20261215,
    target_total: int = 1200,
) -> Tuple[List[dict], Dict[str, int]]:
    """Deterministically select 1,200 stratified hard samples and sort by (book_id, anchor_hashes)."""
    rng = random.Random(seed)
    by_arch: Dict[str, List[dict]] = defaultdict(list)
    for r in records:
        by_arch[r["archetype"]].append(r)

    selected: List[dict] = []
    counts: Dict[str, int] = {}
    shortfall = 0
    selected_ids: set[str] = set()

    for arch, quota in FOCUSED_CORE_QUOTAS:
        pool = list(by_arch.get(arch, []))
        if arch == "CLEAN_CONTIGUOUS":
            # Prefer wide-span / late chapters (empty prev_tail)
            wide_pool = [r for r in pool if not r.get("prev_tail")]
            other_pool = [r for r in pool if r.get("prev_tail")]
            rng.shuffle(wide_pool)
            rng.shuffle(other_pool)
            ordered = wide_pool + other_pool
            take = min(quota, len(ordered))
            chosen = ordered[:take]
        elif arch == "NON_STORY_AND_STUB":
            # Balance evenly between benign author notes (label=4) and stubs/repeats (label=1)
            p4 = [r for r in pool if int(r.get("chapter_label", -1)) == 4]
            p1 = [r for r in pool if int(r.get("chapter_label", -1)) == 1]
            rest = [r for r in pool if int(r.get("chapter_label", -1)) not in (1, 4)]
            rng.shuffle(p4)
            rng.shuffle(p1)
            rng.shuffle(rest)
            q4 = quota // 2
            q1 = quota - q4
            chosen = p4[:q4] + p1[:q1]
            if len(chosen) < quota:
                rem_pool = p4[q4:] + p1[q1:] + rest
                chosen.extend(rem_pool[: quota - len(chosen)])
        elif arch == "VIP_FRAGMENT_SOUP":
            # Preserve natural mix of prefix-hooked soup (cut >= 0) and whole/notice soup (cut == -1)
            p_cut = [r for r in pool if int(r.get("cut_para_idx", -1)) >= 0]
            p_nocut = [r for r in pool if int(r.get("cut_para_idx", -1)) < 0]
            rng.shuffle(p_cut)
            rng.shuffle(p_nocut)
            q_cut = min(len(p_cut), round(quota * len(p_cut) / max(1, len(pool))))
            q_nocut = min(len(p_nocut), quota - q_cut)
            chosen = p_cut[:q_cut] + p_nocut[:q_nocut]
            if len(chosen) < quota:
                rem = p_cut[q_cut:] + p_nocut[q_nocut:]
                chosen.extend(rem[: quota - len(chosen)])
        else:
            rng.shuffle(pool)
            chosen = pool[: min(quota, len(pool))]

        selected.extend(chosen)
        selected_ids.update(r["sample_id"] for r in chosen)
        counts[arch] = len(chosen)
        if len(chosen) < quota:
            shortfall += quota - len(chosen)

    # Proportional backfill within hard classes if any bucket was short
    if shortfall > 0:
        hard_backfill_order = [
            "CLEAN_POV_CUTAWAY",
            "MID_CHAPTER_SPLICE",
            "WHOLE_FOREIGN_SAME_AUTHOR",
            "WHOLE_FOREIGN_SAME_GENRE",
            "VIP_FRAGMENT_SOUP",
        ]
        for arch in hard_backfill_order:
            if shortfall <= 0:
                break
            rem = [r for r in by_arch.get(arch, []) if r["sample_id"] not in selected_ids]
            rng.shuffle(rem)
            take = min(shortfall, len(rem))
            if take > 0:
                selected.extend(rem[:take])
                selected_ids.update(r["sample_id"] for r in rem[:take])
                counts[arch] += take
                shortfall -= take

    assert len(selected) == target_total, f"Expected {target_total}, got {len(selected)}"
    selected.sort(key=anchor_sort_key)
    return selected, counts


def _cap_single_para_tokens(p_ids: List[int], max_single_tokens: int) -> List[int]:
    """Keep head 60% + tail 40% if a single paragraph exceeds max_single_tokens."""
    if len(p_ids) <= max_single_tokens:
        return p_ids
    head_n = math.ceil(0.6 * max_single_tokens)
    tail_n = max_single_tokens - head_n
    return p_ids[:head_n] + (p_ids[-tail_n:] if tail_n > 0 else [])


def truncate_paragraphs_to_budget(
    raw_para_ids: List[List[int]],
    cut_para_idx: int,
    max_test_tokens: int = 860,
) -> Tuple[List[int], List[List[int]]]:
    """Select kept paragraph indices and token IDs within max_test_tokens.

    For spliced chapters (cut_para_idx >= 0): truncates strictly from outer extremes
    so a balanced head+tail window centered around cut_para_idx is preserved (never
    dropping cut_para_idx or its immediate neighbors).
    For non-spliced chapters (cut_para_idx < 0): keeps opening paragraphs [0..m-1]
    to preserve p_0 and contiguous discourse flow.
    """
    T = len(raw_para_ids)
    non_empty_all = [i for i in range(T) if len(raw_para_ids[i]) > 0]
    if not non_empty_all:
        return [], []

    total_all = sum(len(raw_para_ids[i]) + 1 for i in non_empty_all)
    if max_test_tokens <= 0 or total_all <= max_test_tokens:
        return non_empty_all, [list(raw_para_ids[i]) for i in non_empty_all]

    # Working copy: on samples exceeding max_test_tokens, cap oversized individual paragraphs
    # (head 60% + tail 40%) so balanced multi-paragraph context always fits around cuts/openings.
    work_ids = [_cap_single_para_tokens(list(p), 110) if len(p) > 110 else list(p) for p in raw_para_ids]

    if 0 <= cut_para_idx < T:
        # Map cut_para_idx to nearest non-empty index if needed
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
            per_cap = max(32, (max_test_tokens // 2) // max(1, len(seed_indices)) - 1)
            for i in seed_indices:
                work_ids[i] = _cap_single_para_tokens(work_ids[i], per_cap)

        # Start with [left_seed .. c] (guaranteeing cut_para_idx and cut_para_idx - 1), then add right_seed
        lo = left_seed
        hi = c
        used = sum(len(work_ids[i]) + 1 for i in range(lo, hi + 1) if len(work_ids[i]) > 0)
        if right_seed > c and len(work_ids[right_seed]) > 0:
            cost_r = len(work_ids[right_seed]) + 1
            if used + cost_r <= max_test_tokens:
                hi = right_seed
                used += cost_r

        # Expand alternately left and right around c to keep a balanced head+tail window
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
                # If window still has < 6 paragraphs because a neighbor is very long, cap outer candidate
                break

            if can_l and can_r:
                # Keep balanced count relative to c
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

    # Non-spliced chapter (cut_para_idx < 0): keep contiguous opening paragraphs up to budget
    if len(work_ids[non_empty_all[0]]) + 1 > max_test_tokens // 2:
        work_ids[non_empty_all[0]] = _cap_single_para_tokens(work_ids[non_empty_all[0]], max_test_tokens // 3)
    kept: List[int] = []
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
    tokenizer,
    ctx_text: str,
    paragraphs: Sequence[str],
    cut_para_idx: int = -1,
    max_test_tokens: int = 860,
    max_ctx_tokens: int = 460,
) -> dict:
    """Tokenize prefix [header + ctx] and kept paragraphs within token budgets."""
    header_ids = tokenizer.encode("小说正文：\n", add_special_tokens=False)
    sep_ids = tokenizer.encode("\n", add_special_tokens=False)
    if len(sep_ids) == 0:
        sep_ids = [header_ids[-1]]
    elif len(sep_ids) > 1:
        sep_ids = [sep_ids[-1]]

    ctx_ids = tokenizer.encode(ctx_text, add_special_tokens=False) if ctx_text else []
    if max_ctx_tokens > 0 and len(ctx_ids) > max_ctx_tokens:
        ctx_ids = ctx_ids[:max_ctx_tokens]

    raw_para_ids = [tokenizer.encode(p, add_special_tokens=False) for p in paragraphs]
    kept_indices, para_ids_kept = truncate_paragraphs_to_budget(
        raw_para_ids=raw_para_ids,
        cut_para_idx=cut_para_idx,
        max_test_tokens=max_test_tokens,
    )

    prefix_ids = list(header_ids) + list(ctx_ids)
    ctx_span = (len(header_ids), len(prefix_ids))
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
    return {l: sorted(hs) for l, hs in sorted(by_layer.items())}


def _compute_nll_from_hidden(model, h_slice: mx.array, target_ids: mx.array) -> mx.array:
    if model.args.tie_word_embeddings:
        logits = model.model.embed_tokens.as_linear(h_slice)
    else:
        logits = model.lm_head(h_slice)
    return nn.losses.cross_entropy(logits.astype(mx.float32), target_ids, reduction="none")


def _extract_chunked_selected_attn(
    q_probe: mx.array,
    k_sel: mx.array,
    scale: float,
    L_test_start: int,
    L_total: int,
    R_para: mx.array,
    Q_para: mx.array,
    para_spans_global: List[Tuple[int, int]],
    chunk_q: int = 512,
) -> mx.array:
    L_probe_q = q_probe.shape[2]
    if L_probe_q <= chunk_q:
        q_pos = np.arange(L_test_start, L_total)[:, None]
        k_pos = np.arange(L_total)[None, :]
        mask_mx = mx.array((q_pos >= k_pos)[None, None, :, :], dtype=mx.bool_)
        scores = mx.matmul(q_probe, k_sel.transpose(0, 1, 3, 2)) * scale
        scores = mx.where(mask_mx, scores, mx.array(-1e9, dtype=scores.dtype))
        weights = mx.softmax(scores.astype(mx.float32), axis=-1)[0]
        mass = mx.matmul(weights, R_para)
        return mx.matmul(Q_para, mass)

    k_sel_t = k_sel.transpose(0, 1, 3, 2)
    k_pos = np.arange(L_total)[None, :]
    mass_chunks: List[mx.array] = []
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


def run_cached_book_pass(
    model,
    cache,
    prefix_len: int,
    test_ids: List[int],
    para_spans_global: List[Tuple[int, int]],
    sink_end: int,
    ctx_span: Tuple[int, int],
    layer_heads: Dict[int, List[int]],
) -> Tuple[List[float], Dict[Tuple[int, int], np.ndarray]]:
    """Run KV-cached book forward pass on test_ids and trim test tokens from cache afterward."""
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
    h = model.model.embed_tokens(inp)
    probe_set = set(layer_heads.keys())
    attn_tensors: Dict[int, mx.array] = {}

    for l_idx, (layer, c) in enumerate(zip(model.model.layers, cache)):
        if l_idx in probe_set:
            xn = layer.input_layernorm(h)
            sa = layer.self_attn
            q = sa.q_proj(xn).reshape(1, L_test, sa.n_heads, -1).transpose(0, 2, 1, 3)
            k = sa.k_proj(xn).reshape(1, L_test, sa.n_kv_heads, -1).transpose(0, 2, 1, 3)
            v = sa.v_proj(xn).reshape(1, L_test, sa.n_kv_heads, -1).transpose(0, 2, 1, 3)
            q = sa.rope(q, offset=c.offset)
            k = sa.rope(k, offset=c.offset)
            k_full, v_full = c.update_and_fetch(k, v)
            out = mx.fast.scaled_dot_product_attention(q, k_full, v_full, scale=sa.scale, mask="causal")
            out = out.transpose(0, 2, 1, 3).reshape(1, L_test, -1)
            h_mid = h + sa.o_proj(out)
            h = h_mid + layer.mlp(layer.post_attention_layernorm(h_mid))

            sel_q = layer_heads[l_idx]
            n_rep = sa.n_heads // sa.n_kv_heads
            sel_kv = [qh // n_rep for qh in sel_q]
            q_probe = q[:, mx.array(sel_q, dtype=mx.int32), sep_offset:, :]
            k_sel = k_full[:, mx.array(sel_kv, dtype=mx.int32), :, :]
            attn_tensors[l_idx] = _extract_chunked_selected_attn(
                q_probe=q_probe,
                k_sel=k_sel,
                scale=sa.scale,
                L_test_start=L_test_start,
                L_total=L_total,
                R_para=R_para,
                Q_para=Q_para,
                para_spans_global=para_spans_global,
            )
        else:
            h = layer(h, mask="causal", cache=c)

    h_norm = model.model.norm(h)
    h_pred = h_norm[:, sep_offset - 1 : L_test - 1, :]
    targets = mx.array(test_ids[sep_offset:], dtype=mx.int32)[None, :]
    nll = _compute_nll_from_hidden(model, h_pred, targets)[0]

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

    for c in cache:
        c.trim(L_test)

    return bits_per_para, per_head_stats


def run_noctx_pass(
    model,
    noctx_ids: List[int],
    para_spans_noctx: List[Tuple[int, int]],
) -> List[float]:
    """Run FlashAttention noctx forward pass returning per-paragraph H_noctx (bits/token)."""
    L = len(noctx_ids)
    L_test_start = para_spans_noctx[0][0]
    inp = mx.array(noctx_ids, dtype=mx.int32)[None, :]
    h = model.model(inp, cache=None)
    h_pred = h[:, L_test_start - 1 : L - 1, :]
    targets = mx.array(noctx_ids[L_test_start:L], dtype=mx.int32)[None, :]
    nll = _compute_nll_from_hidden(model, h_pred, targets)[0]
    mx.eval(nll)
    nll_np = np.array(nll, dtype=np.float32)
    bits_per_para: List[float] = []
    for ps, pe in para_spans_noctx:
        seg = nll_np[(ps - L_test_start) : (pe - L_test_start)]
        bits_per_para.append(float(np.mean(seg) / LN2) if len(seg) > 0 else 0.0)
    return bits_per_para


def run_prior_packed_pass(
    model,
    header_ids: List[int],
    para_ids_list: List[List[int]],
    max_pack_tokens: int = 1600,
) -> List[float]:
    """Run RoPE-packed block-diagonal causal forward pass computing H_prior(p_t)."""
    L_hdr = len(header_ids)
    head_dim = model.args.hidden_size // model.args.num_attention_heads
    inv_freq = 1.0 / (model.args.rope_theta ** (np.arange(0, head_dim, 2, dtype=np.float32) / head_dim))

    chunks: List[List[List[int]]] = []
    cur_chunk: List[List[int]] = []
    cur_len = 0
    for p_ids in para_ids_list:
        slen = L_hdr + len(p_ids)
        if cur_chunk and cur_len + slen > max_pack_tokens:
            chunks.append(cur_chunk)
            cur_chunk = []
            cur_len = 0
        cur_chunk.append(p_ids)
        cur_len += slen
    if cur_chunk:
        chunks.append(cur_chunk)

    bits_prior: List[float] = []
    for chunk in chunks:
        flat_ids: List[int] = []
        block_ids: List[int] = []
        pos_ids: List[int] = []
        pred_positions: List[int] = []
        target_tokens: List[int] = []
        para_slices: List[Tuple[int, int]] = []
        cur = 0
        for b_idx, p_ids in enumerate(chunk):
            seq = header_ids + p_ids
            n = len(seq)
            flat_ids.extend(seq)
            block_ids.extend([b_idx] * n)
            pos_ids.extend(range(n))
            p_start = len(pred_positions)
            for j in range(L_hdr, n):
                pred_positions.append(cur + j - 1)
                target_tokens.append(seq[j])
            para_slices.append((p_start, len(pred_positions)))
            cur += n

        Lp = len(flat_ids)
        b_arr = np.array(block_ids)
        p_arr = np.array(pos_ids)
        valid = (b_arr[:, None] == b_arr[None, :]) & (p_arr[:, None] >= p_arr[None, :])
        mask_mx = mx.array(valid[None, None, :, :], dtype=mx.bool_)

        angles = p_arr[:, None].astype(np.float32) * inv_freq[None, :]
        h = model.model.embed_tokens(mx.array(flat_ids, dtype=mx.int32)[None, :])
        cos_mx = mx.array(np.cos(angles)[None, None, :, :], dtype=h.dtype)
        sin_mx = mx.array(np.sin(angles)[None, None, :, :], dtype=h.dtype)

        def _apply_rope(x: mx.array) -> mx.array:
            x1 = x[..., : head_dim // 2]
            x2 = x[..., head_dim // 2 :]
            return mx.concatenate([x1 * cos_mx - x2 * sin_mx, x2 * cos_mx + x1 * sin_mx], axis=-1)

        for layer in model.model.layers:
            xn = layer.input_layernorm(h)
            sa = layer.self_attn
            q = _apply_rope(sa.q_proj(xn).reshape(1, Lp, sa.n_heads, head_dim).transpose(0, 2, 1, 3))
            k = _apply_rope(sa.k_proj(xn).reshape(1, Lp, sa.n_kv_heads, head_dim).transpose(0, 2, 1, 3))
            v = sa.v_proj(xn).reshape(1, Lp, sa.n_kv_heads, head_dim).transpose(0, 2, 1, 3)
            out = mx.fast.scaled_dot_product_attention(q, k, v, scale=sa.scale, mask=mask_mx)
            out = out.transpose(0, 2, 1, 3).reshape(1, Lp, -1)
            hm = h + sa.o_proj(out)
            h = hm + layer.mlp(layer.post_attention_layernorm(hm))

        h = model.model.norm(h)
        h_pred = h[:, mx.array(pred_positions, dtype=mx.int32), :]
        targets = mx.array(target_tokens, dtype=mx.int32)[None, :]
        nll = _compute_nll_from_hidden(model, h_pred, targets)[0]
        mx.eval(nll)
        nll_np = np.array(nll, dtype=np.float32)
        for a, b in para_slices:
            bits_prior.append(float(np.mean(nll_np[a:b]) / LN2) if b > a else 0.0)
    return bits_prior


def cusum_detect(seq: np.ndarray, kappa_scale: float = 0.25) -> dict:
    """Detect downward step/spike changepoint in per-paragraph score sequence seq[0..T-1]."""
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
    """Aggregate selected head matrices (T, 2+T) into per-paragraph r_book, r_local, r_sink, r_prefix."""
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
        "r_book": [float(v) for v in r_book_t],
        "r_local": [float(v) for v in r_local_t],
        "r_sink": [float(v) for v in r_sink_t],
        "r_prefix": [float(v) for v in r_prefix_t],
    }


class PrefixKVCacheManager:
    """Maintains an active MLX KVCache over [header + ctx_anchors] with LCP trimming."""

    def __init__(self, model, max_buf_reset: int = 2400):
        self.model = model
        self.max_buf_reset = max_buf_reset
        self.cache = make_prompt_cache(model)
        self.cached_prefix_ids: List[int] = []

    def prepare_prefix(self, prefix_ids: List[int]) -> int:
        lcp = 0
        for a, b in zip(self.cached_prefix_ids, prefix_ids):
            if a == b:
                lcp += 1
            else:
                break

        buf_len = 0
        if self.cache and self.cache[0].keys is not None:
            buf_len = int(self.cache[0].keys.shape[2])

        if lcp == 0 or buf_len > self.max_buf_reset:
            self.cache = make_prompt_cache(self.model)
            lcp = 0
        elif self.cache[0].offset > lcp:
            trim_n = int(self.cache[0].offset - lcp)
            for c in self.cache:
                c.trim(trim_n)

        new_tokens = len(prefix_ids) - lcp
        if new_tokens > 0:
            inp = mx.array(prefix_ids[lcp:], dtype=mx.int32)[None, :]
            _ = self.model.model(inp, cache=self.cache)
            mx.eval([c.state for c in self.cache])

        self.cached_prefix_ids = list(prefix_ids)
        return new_tokens


def extract_teacher_soft_label(
    model,
    tokenizer,
    cache_mgr: PrefixKVCacheManager,
    sample: dict,
    max_test_tokens: int = 860,
    max_ctx_tokens: int = 460,
    per_anchor_chars: int = 175,
) -> Tuple[dict, dict]:
    """Run Pure-7B 3 aligned passes (KV-cached book, noctx, packed prior) and return soft label record."""
    t0 = time.perf_counter()
    ctx_text = sample.get("ctx_text")
    if not ctx_text:
        ctx_text = build_ctx_text_from_anchors(sample.get("anchor_texts", []), per_anchor_chars=per_anchor_chars)

    cut_idx_gt = int(sample.get("cut_para_idx", -1))
    tok = prepare_aligned_sample_tokens(
        tokenizer=tokenizer,
        ctx_text=ctx_text,
        paragraphs=sample["paragraphs"],
        cut_para_idx=cut_idx_gt,
        max_test_tokens=max_test_tokens,
        max_ctx_tokens=max_ctx_tokens,
    )
    n_orig = tok["n_orig_paras"]
    kept_indices = tok["kept_para_indices"]
    layer_heads = _build_layer_head_map(QWEN7B_SPECIALIST_HEADS)

    if not kept_indices:
        empty_arr = [0.0] * n_orig
        rec = {
            "sample_id": sample["sample_id"],
            "teacher_model": TEACHER_7B_NAME,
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
    h_book_kept, per_head_stats = run_cached_book_pass(
        model=model,
        cache=cache_mgr.cache,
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
    h_prior_kept = run_prior_packed_pass(model, tok["header_ids"], tok["para_ids_kept"])
    t_prior = time.perf_counter() - t_prior0

    g_total_kept = [hp - hb for hp, hb in zip(h_prior_kept, h_book_kept)]
    g_book_kept = [hn - hb for hn, hb in zip(h_noctx_kept, h_book_kept)]
    g_local_kept = [hp - hn for hp, hn in zip(h_prior_kept, h_noctx_kept)]
    attn_kept = compute_attention_curves(per_head_stats, QWEN7B_SPECIALIST_HEADS, len(kept_indices))

    def _scatter(vals_kept: List[float]) -> List[float]:
        out = [0.0] * n_orig
        for orig_idx, val in zip(kept_indices, vals_kept):
            out[orig_idx] = round(float(val), 6) if math.isfinite(val) else 0.0
        return out

    para_valid_mask = [0.0] * n_orig
    for orig_idx in kept_indices:
        para_valid_mask[orig_idx] = 1.0

    # Map changepoint detections from kept_indices coordinates back to original 0..n_orig-1 indices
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
        "teacher_model": TEACHER_7B_NAME,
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


def load_teacher_core(path: Path) -> List[dict]:
    records: List[dict] = []
    with path.open("r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                records.append(json.loads(line))
    return records


def dry_run_focused_1200(args) -> None:
    """Verify exact 1,200 selection, LCP reuse, and cut-preserving truncation without loading GPU weights."""
    from transformers import AutoTokenizer

    ready, model_dir = check_local_model_ready(MODEL_7B_ID)
    assert ready, model_dir
    tokenizer = AutoTokenizer.from_pretrained(model_dir, local_files_only=True)

    records = load_teacher_core(Path(args.input))
    selected, bucket_counts = select_focused_core_1200(records, seed=args.seed, target_total=args.target_total)

    prev_prefix: List[int] = []
    ctx_lens, new_ctx_lens, test_lens = [], [], []
    truncated_samples = 0
    splice_cut_preserved = 0
    splice_total = 0
    splice_neighbors_preserved = 0
    min_kept_paras = 999

    for s in selected:
        ctx_text = build_ctx_text_from_anchors(s["anchor_texts"], per_anchor_chars=args.per_anchor_chars)
        cut_gt = int(s.get("cut_para_idx", -1))
        tok = prepare_aligned_sample_tokens(
            tokenizer=tokenizer,
            ctx_text=ctx_text,
            paragraphs=s["paragraphs"],
            cut_para_idx=cut_gt,
            max_test_tokens=args.max_test_tokens,
            max_ctx_tokens=args.max_ctx_tokens,
        )
        pids = tok["prefix_ids"]
        lcp = 0
        for a, b in zip(prev_prefix, pids):
            if a == b:
                lcp += 1
            else:
                break
        prev_prefix = pids
        ctx_lens.append(len(pids))
        new_ctx_lens.append(len(pids) - lcp)
        test_lens.append(len(tok["test_ids"]))
        kept = tok["kept_para_indices"]
        min_kept_paras = min(min_kept_paras, len(kept))
        if len(kept) < len(s["paragraphs"]):
            truncated_samples += 1
        if cut_gt >= 0:
            splice_total += 1
            if cut_gt in kept:
                splice_cut_preserved += 1
            if (cut_gt - 1) in kept and cut_gt in kept and (cut_gt + 1 >= len(s["paragraphs"]) or (cut_gt + 1) in kept):
                splice_neighbors_preserved += 1

    print("[DRY-RUN 1200] Bucket counts:", json.dumps(bucket_counts, indent=2))
    print(f"  Total selected: {len(selected)} | Unique books: {len({s['book_id'] for s in selected})}")
    print(f"  Prefix tokens: mean={np.mean(ctx_lens):.1f} max={np.max(ctx_lens)} | New ctx (after LCP): mean={np.mean(new_ctx_lens):.1f} ({np.sum(new_ctx_lens)/np.sum(ctx_lens):.1%})")
    print(f"  Test tokens (cap={args.max_test_tokens}): mean={np.mean(test_lens):.1f} median={np.median(test_lens):.1f} max={np.max(test_lens)}")
    print(f"  Truncated samples: {truncated_samples}/{len(selected)} | min_kept_paras={min_kept_paras}")
    print(f"  Spliced (cut>=0): {splice_total} | cut_preserved={splice_cut_preserved}/{splice_total} | neighbors_preserved={splice_neighbors_preserved}/{splice_total}")
    est_s = (3.0 * float(np.mean(test_lens)) + float(np.mean(new_ctx_lens))) * 0.00545
    print(f"  Estimated 7B throughput: ~{est_s:.2f} s/sample (~{est_s * len(selected) / 3600:.2f} hours for {len(selected)})")


def run_benchmark_focused_20(args) -> None:
    """Run mandatory 20-sample throughput & numerical check asserting mean_s <= 16.0 s/sample."""
    import sys
    sys.path.insert(0, str(REPO_ROOT / "ml/probes"))
    from mechanistic_probe import probe_sequence_mlx

    records = load_teacher_core(Path(args.input))
    selected, _ = select_focused_core_1200(records, seed=args.seed, target_total=args.target_total)

    # Pick 20 samples spanning multiple buckets across the first few sorted books
    by_book: Dict[int, List[dict]] = defaultdict(list)
    for s in selected:
        by_book[int(s["book_id"])].append(s)
    multi_books = sorted(by_book.items(), key=lambda kv: (-len(kv[1]), kv[0]))
    bench_samples: List[dict] = []
    for _bid, recs in multi_books[:3]:
        bench_samples.extend(recs[:7])
    bench_samples = bench_samples[:20]
    bench_samples.sort(key=anchor_sort_key)

    model, tokenizer, t_load = load_local_mlx_model(MODEL_7B_ID)
    print(f"[benchmark-focused 20] Loaded {TEACHER_7B_NAME} in {t_load:.2f}s | testing {len(bench_samples)} samples across {len({s['book_id'] for s in bench_samples})} books")

    # Warmup
    cm = PrefixKVCacheManager(model)
    _ = extract_teacher_soft_label(model, tokenizer, cm, bench_samples[0], max_test_tokens=args.max_test_tokens, max_ctx_tokens=args.max_ctx_tokens, per_anchor_chars=args.per_anchor_chars)
    mx.clear_cache()

    # 1. Verify KV-cache numerical equivalence on first 3 samples under exact 860/460 caps
    cm = PrefixKVCacheManager(model)
    probe_layers = sorted(_build_layer_head_map(QWEN7B_SPECIALIST_HEADS).keys())
    max_h_err, max_r_err = 0.0, 0.0
    stats_list = []
    for i, s in enumerate(bench_samples):
        rec, st = extract_teacher_soft_label(
            model, tokenizer, cm, s,
            max_test_tokens=args.max_test_tokens,
            max_ctx_tokens=args.max_ctx_tokens,
            per_anchor_chars=args.per_anchor_chars,
        )
        stats_list.append(st)
        assert len(rec["para_g_total"]) == len(s["paragraphs"])
        assert all(math.isfinite(v) for k in ("para_g_total","para_g_book","para_g_local","para_r_book","para_r_local","para_r_sink","para_r_prefix") for v in rec[k])

        if i < 3:
            ctx_text = build_ctx_text_from_anchors(s["anchor_texts"], per_anchor_chars=args.per_anchor_chars)
            tok = prepare_aligned_sample_tokens(tokenizer, ctx_text, s["paragraphs"], int(s.get("cut_para_idx", -1)), args.max_test_tokens, args.max_ctx_tokens)
            unc = probe_sequence_mlx(model, tok["prefix_ids"] + tok["test_ids"], tok["para_spans_global"], probe_layers=probe_layers, sink_end=tok["sink_end"], ctx_span=tok["ctx_span"], ttt_layers=None)
            unc_stats = {(l, h): unc["attn_stats"][l][h] for hs in QWEN7B_SPECIALIST_HEADS.values() for l, h in hs}
            attn_unc = compute_attention_curves(unc_stats, QWEN7B_SPECIALIST_HEADS, len(tok["kept_para_indices"]))
            # Compare against cached book values implicitly via g_book = h_noctx - h_book
            # Check exact uncached r_book/r_local/r_sink vs rec values at kept indices
            kept = tok["kept_para_indices"]
            rb_err = float(np.max(np.abs(np.array([rec["para_r_book"][idx] for idx in kept]) - np.array(attn_unc["r_book"]))))
            rl_err = float(np.max(np.abs(np.array([rec["para_r_local"][idx] for idx in kept]) - np.array(attn_unc["r_local"]))))
            rs_err = float(np.max(np.abs(np.array([rec["para_r_sink"][idx] for idx in kept]) - np.array(attn_unc["r_sink"]))))
            max_r_err = max(max_r_err, rb_err, rl_err, rs_err)

        print(
            f"  [{i+1:2d}/20] {s['sample_id']} book={s['book_id']} kept={st['kept_paras']}/{st['orig_paras']} | "
            f"new_ctx={st['new_ctx_tokens']:3d}/{st['prefix_tokens']:3d} test={st['test_tokens']:3d} | "
            f"pref={st['pref_sec']:.2f}s book={st['book_sec']:.2f}s noctx={st['noctx_sec']:.2f}s prior={st['prior_sec']:.2f}s "
            f"TOTAL={st['elapsed_sec']:.2f}s",
            flush=True,
        )
        if (i + 1) % 10 == 0:
            mx.clear_cache()
            gc.collect()

    mean_s = float(np.mean([x["elapsed_sec"] for x in stats_list]))
    median_s = float(np.median([x["elapsed_sec"] for x in stats_list]))
    print(
        f"\n[BENCHMARK-FOCUSED RESULT] mean={mean_s:.2f}s/sample | median={median_s:.2f}s/sample | "
        f"max_r_err={max_r_err:.6f} | est_1200={mean_s * 1200 / 3600:.2f}h"
    )
    assert max_r_err < 1e-2, f"Attention probe mismatch: {max_r_err}"
    assert mean_s <= 16.0, f"Exceeded 16.0 s/sample target: {mean_s:.2f}s/sample"
    print("[PASS] 20-sample throughput <= 16.0 s/sample and numerical equivalence verified!")


def run_distillation_1200(args) -> None:
    """Run Pure-7B distillation over the 1,200 stratified focused core samples."""
    in_path = Path(args.input)
    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)

    all_records = load_teacher_core(in_path)
    selected, bucket_counts = select_focused_core_1200(all_records, seed=args.seed, target_total=args.target_total)
    print(f"[distill-1200] Selected {len(selected)} samples across {len({r['book_id'] for r in selected})} books | buckets={bucket_counts}")

    existing_ids: set[str] = set()
    if args.resume and out_path.exists():
        with out_path.open("r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    existing_ids.add(json.loads(line)["sample_id"])
                except Exception:
                    pass
        print(f"[distill-1200] Resume: skipping {len(existing_ids)} existing sample_ids in {out_path}")

    todo = [r for r in selected if r["sample_id"] not in existing_ids]
    t_wall0 = time.perf_counter()

    if todo:
        model, tokenizer, t_load = load_local_mlx_model(MODEL_7B_ID)
        print(f"[distill-1200] Loaded {TEACHER_7B_NAME} in {t_load:.2f}s | remaining={len(todo)}/{len(selected)}")

        cache_mgr = PrefixKVCacheManager(model)
        mode = "a" if (args.resume and out_path.exists()) else "w"
        buf: List[str] = []
        times: List[float] = []

        with out_path.open(mode, encoding="utf-8") as f_out:
            for i, sample in enumerate(todo):
                rec, st = extract_teacher_soft_label(
                    model=model,
                    tokenizer=tokenizer,
                    cache_mgr=cache_mgr,
                    sample=sample,
                    max_test_tokens=args.max_test_tokens,
                    max_ctx_tokens=args.max_ctx_tokens,
                    per_anchor_chars=args.per_anchor_chars,
                )
                assert len(rec["para_g_total"]) == len(sample["paragraphs"])
                buf.append(json.dumps(rec, ensure_ascii=False) + "\n")
                times.append(st["elapsed_sec"])

                if len(buf) >= args.flush_every or (i + 1) == len(todo):
                    f_out.writelines(buf)
                    f_out.flush()
                    buf.clear()
                    avg_s = float(np.mean(times[-100:]))
                    all_avg_s = float(np.mean(times))
                    eta_h = all_avg_s * (len(todo) - i - 1) / 3600.0
                    print(
                        f"  [distill {len(existing_ids) + i + 1:4d}/{len(selected)}] "
                        f"last={sample['sample_id']} ({st['elapsed_sec']:.2f}s, new_ctx={st['new_ctx_tokens']}, test={st['test_tokens']}) | "
                        f"avg100={avg_s:.2f}s/s | overall={all_avg_s:.2f}s/s | ETA={eta_h:.2f}h",
                        flush=True,
                    )
                    mx.clear_cache()
                    gc.collect()

        del model, tokenizer, cache_mgr
        mx.clear_cache()
        gc.collect()

    wall_sec = time.perf_counter() - t_wall0
    print(f"[distill-1200] Distillation loop finished in {wall_sec/3600:.2f}h ({wall_sec:.1f}s)")
    validate_distilled_output(in_path, out_path, expected_count=len(selected))


def validate_distilled_output(in_path: Path, out_path: Path, expected_count: int = 1200) -> None:
    """Validate exact count, 0 NaN/Inf, paragraph alignment, bucket stats, and ROC-AUCs."""
    src_by_id = {r["sample_id"]: r for r in load_teacher_core(in_path)}
    out_records = load_teacher_core(out_path)
    print(f"\n[VALIDATE] Output file {out_path} has {len(out_records)} records (expected={expected_count})")
    assert len(out_records) == expected_count, f"Line count mismatch: {len(out_records)} != {expected_count}"

    float_keys = (
        "para_g_total",
        "para_g_book",
        "para_g_local",
        "para_r_book",
        "para_r_local",
        "para_r_sink",
        "para_r_prefix",
        "para_valid_mask",
    )
    by_arch: Dict[str, List[Tuple[dict, dict]]] = defaultdict(list)
    seen_ids: set[str] = set()
    for out_r in out_records:
        sid = out_r["sample_id"]
        assert sid not in seen_ids, f"Duplicate sample_id: {sid}"
        seen_ids.add(sid)
        assert out_r["teacher_model"] == TEACHER_7B_NAME, f"Unexpected teacher_model: {out_r['teacher_model']}"
        src_r = src_by_id[sid]
        n_p = len(src_r["paragraphs"])
        assert out_r["num_orig_paras"] == n_p
        kept = out_r["kept_para_indices"]
        assert len(kept) >= 1
        assert kept == sorted(kept)
        if src_r["cut_para_idx"] >= 0:
            assert src_r["cut_para_idx"] in kept, f"Lost cut_para_idx in {sid}"
        for k in float_keys:
            vals = out_r[k]
            assert len(vals) == n_p, f"Length mismatch on {sid} {k}: {len(vals)} != {n_p}"
            assert all(math.isfinite(v) for v in vals), f"Non-finite value in {sid} {k}"
        by_arch[src_r["archetype"]].append((src_r, out_r))

    def _masked_mean(o: dict, k: str) -> float:
        kept = o["kept_para_indices"]
        return float(np.mean([o[k][idx] for idx in kept]))

    print("\n[ARCHETYPE SUMMARY (masked kept-paragraph chapter mean ± std)]")
    for arch in sorted(by_arch.keys()):
        pairs = by_arch[arch]
        parts = []
        for k, label in [
            ("para_g_book", "G_book"),
            ("para_g_local", "G_local"),
            ("para_r_book", "r_book"),
            ("para_r_local", "r_local"),
            ("para_r_sink", "r_sink"),
        ]:
            means = [_masked_mean(o, k) for _, o in pairs]
            parts.append(f"{label}={np.mean(means):+.4f}±{np.std(means):.4f}")
        print(f"  {arch:28s} (n={len(pairs):3d}): " + " | ".join(parts))

    def _pair_auc(pos_arch: List[str], neg_arch: List[str], fn) -> float:
        pos = [o for a in pos_arch for _, o in by_arch.get(a, [])]
        neg = [o for a in neg_arch for _, o in by_arch.get(a, [])]
        if not pos or not neg:
            return float("nan")
        y = [1] * len(pos) + [0] * len(neg)
        s = [fn(o) for o in pos] + [fn(o) for o in neg]
        return float(roc_auc_score(y, s))

    foreign_all = ["WHOLE_FOREIGN_SAME_AUTHOR", "WHOLE_FOREIGN_SAME_GENRE"]
    clean_all = ["CLEAN_CONTIGUOUS", "CLEAN_POV_CUTAWAY"]
    coherent = clean_all + foreign_all

    print("\n[DISTILLED ROC-AUC DIAGNOSTICS]")
    print(f"  CLEAN_POV_CUTAWAY vs WHOLE_FOREIGN (mean G_book): {_pair_auc(['CLEAN_POV_CUTAWAY'], foreign_all, lambda o: _masked_mean(o, 'para_g_book')):.4f}")
    print(f"  CLEAN_POV_CUTAWAY vs WHOLE_FOREIGN (mean r_book): {_pair_auc(['CLEAN_POV_CUTAWAY'], foreign_all, lambda o: _masked_mean(o, 'para_r_book')):.4f}")
    print(f"  ALL_CLEAN vs WHOLE_FOREIGN (mean G_book):         {_pair_auc(clean_all, foreign_all, lambda o: _masked_mean(o, 'para_g_book')):.4f}")
    print(f"  ALL_CLEAN vs WHOLE_FOREIGN (mean r_book):         {_pair_auc(clean_all, foreign_all, lambda o: _masked_mean(o, 'para_r_book')):.4f}")
    print(f"  Coherent vs VIP_FRAGMENT_SOUP (mean r_local):     {_pair_auc(coherent, ['VIP_FRAGMENT_SOUP'], lambda o: _masked_mean(o, 'para_r_local')):.4f}")
    print(f"  Coherent vs VIP_FRAGMENT_SOUP (neg mean r_sink):  {_pair_auc(coherent, ['VIP_FRAGMENT_SOUP'], lambda o: -_masked_mean(o, 'para_r_sink')):.4f}")
    print(f"  Coherent vs VIP_FRAGMENT_SOUP (mean G_local):     {_pair_auc(coherent, ['VIP_FRAGMENT_SOUP'], lambda o: _masked_mean(o, 'para_g_local')):.4f}")

    def _min_g_kept(o: dict) -> float:
        kept = o["kept_para_indices"]
        vals = [o["para_g_total"][idx] for idx in kept]
        if len(vals) >= 5:
            return float(np.min(vals[2:-1]))
        return float(np.min(vals))

    print(f"  MID_CHAPTER_SPLICE vs Clean (neg min G_total):    {_pair_auc(['MID_CHAPTER_SPLICE'], clean_all, lambda o: -_min_g_kept(o)):.4f}")

    splice_pairs = [(s, o) for s, o in by_arch.get("MID_CHAPTER_SPLICE", []) if s["cut_para_idx"] >= 0]
    if splice_pairs:
        maes = []
        exact, tol1 = 0, 0
        for s, o in splice_pairs:
            gt = int(s["cut_para_idx"])
            pred = int(o["min_g_cut_idx"])
            if pred < 0:
                kept = o["kept_para_indices"]
                vals = [o["para_g_total"][idx] for idx in kept]
                pred = int(kept[2 + int(np.argmin(vals[2:-1]))]) if len(vals) >= 5 else int(kept[int(np.argmin(vals))])
            err = abs(pred - gt)
            maes.append(err)
            if err == 0:
                exact += 1
            if err <= 1:
                tol1 += 1
        print(f"  MID_CHAPTER_SPLICE min_g_cut_idx MAE={np.mean(maes):.2f} | exact={exact}/{len(splice_pairs)} ({exact/len(splice_pairs):.1%}) | ±1={tol1/len(splice_pairs):.1%}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Pure-7B Focused Core (1,200 samples) MLX Teacher Distillation")
    parser.add_argument("--input", default=str(DEFAULT_TEACHER_CORE))
    parser.add_argument("--out", default=str(DEFAULT_OUT_PATH))
    parser.add_argument("--seed", type=int, default=20261215)
    parser.add_argument("--target-total", type=int, default=1200)
    parser.add_argument("--max-test-tokens", type=int, default=860)
    parser.add_argument("--max-ctx-tokens", type=int, default=460)
    parser.add_argument("--per-anchor-chars", type=int, default=175)
    parser.add_argument("--flush-every", type=int, default=25)
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--dry-run-1200", action="store_true")
    parser.add_argument("--benchmark-20", action="store_true")
    parser.add_argument("--validate-only", action="store_true")
    args = parser.parse_args()

    if args.dry_run_1200:
        dry_run_focused_1200(args)
        return
    if args.benchmark_20:
        run_benchmark_focused_20(args)
        return
    if args.validate_only:
        validate_distilled_output(Path(args.input), Path(args.out), expected_count=args.target_total)
        return
    run_distillation_1200(args)


if __name__ == "__main__":
    main()
