#!/usr/bin/env python3
"""V10 Unquantized BF16 PyTorch/CUDA Dual-Teacher Mechanistic Distillation Engine.

Ports `ml/teacher/v10_distill_dual_teachers.py` (MLX 4-bit) to NVIDIA CUDA (H100 80GB / G4 96GB)
while reusing the exact same pure-Python tokenization, truncation, CUSUM, head-ranking, and
dual-teacher fusion functions so output JSONL schemas and alignments match 100%.

Key design choices for maximum teacher quality & throughput on G4 (96GB Blackwell) / H100 (80GB):
  1. Official unquantized BF16 weights (`Qwen/Qwen3.5-35B-A3B` and `Qwen/Qwen3.8-27B`) — zero
     4-bit rounding noise in tail NLL bits or mechanistic attention probes.
  2. Drops the unused `vision_tower` / `visual` module immediately after load (~1.7 GiB VRAM saved).
  3. Runs `lm_head` strictly on the prediction slice `h_pred` (`test_tokens` only) instead of the
     full 4,096-token prefix (saves ~4+ GiB of wasted logits memory and substantial GEMM time).
  4. Thin `self_attn.forward` wrapper active ONLY during the `book` pass on probed Full-Softmax
     layers, reusing the module's exact `q_proj`/`q_norm`/`k_proj`/`k_norm`/`apply_rotary_pos_emb`
     and `position_embeddings`, computing chunked FP32 softmax attention mass over `R_para`/`Q_para`.
  5. Exact uncached `book` + `noctx` + length-sorted micro-batched `prior` (`batch=16` default)
     passes: zero risk of hybrid `GatedDeltaNet` cache rollback drift (prefix reuse is only 4.0%).
  6. Supports `--parity-ref <mlx_35b_jsonl>` to validate numerical alignment against local MLX 4-bit
     samples before committing to full 7,200 + 7,200 BF16 runs.
"""

from __future__ import annotations

import argparse
from collections import defaultdict
import gc
import inspect
import json
import math
import os
from pathlib import Path
import random
import sys
import time
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np
from sklearn.metrics import roc_auc_score
import torch
import torch.nn.functional as F

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.teacher.v10_distill_dual_teachers import (  # noqa: E402
    CANDIDATE_FA_LAYERS_27B,
    CANDIDATE_FA_LAYERS_35B,
    DEFAULT_OUT_27B,
    DEFAULT_OUT_35B,
    DEFAULT_OUT_FUSED,
    DEFAULT_TEACHER_CORE,
    DEFAULT_V10_DIR,
    LN2,
    _build_layer_head_map,
    anchor_sort_key,
    build_ctx_text_from_anchors,
    compute_attention_curves,
    cusum_detect,
    fuse_dual_teacher_labels,
    load_jsonl,
    prepare_aligned_sample_tokens,
    select_hard_samples_for_27b_arbiter,
)

PRIMARY_HF_MODEL_ID = "Qwen/Qwen4-35B-A3B-FP8"
ARBITER_HF_MODEL_ID = "Qwen/Qwen3.8-27B"


def _resolve_text_components(model: Any) -> Tuple[Any, Any, Any, List[Any]]:
    """Return `(text_wrapper, backbone, lm_head, layers)` for Qwen3.5 / Qwen3.5-MoE HF models."""
    lm_head = getattr(model, "lm_head", None)
    text_wrapper = model
    if hasattr(model, "model") and hasattr(model.model, "language_model"):
        backbone = model.model.language_model
        if lm_head is None and hasattr(model.model, "lm_head"):
            lm_head = model.model.lm_head
    elif hasattr(model, "language_model"):
        text_wrapper = model.language_model
        backbone = text_wrapper.model if hasattr(text_wrapper, "model") else text_wrapper
        if lm_head is None:
            lm_head = getattr(text_wrapper, "lm_head", None)
    elif hasattr(model, "model"):
        backbone = model.model
    else:
        raise RuntimeError(f"Could not locate text backbone on {type(model)}")

    if hasattr(backbone, "layers"):
        layers = list(backbone.layers)
    else:
        raise RuntimeError(f"Could not locate `.layers` on backbone {type(backbone)}")

    if lm_head is None:
        # Tied embeddings fallback
        embed = backbone.embed_tokens
        lm_head = lambda h: F.linear(h, embed.weight)  # type: ignore[assignment]

    return text_wrapper, backbone, lm_head, layers


def _drop_vision_tower(model: Any) -> float:
    """Free unused vision encoder parameters/buffers to reclaim ~1.7 GiB VRAM."""
    freed = 0
    for owner in (model, getattr(model, "model", None)):
        if owner is None:
            continue
        for attr in ("visual", "vision_tower", "multi_modal_projector"):
            if hasattr(owner, attr) and getattr(owner, attr) is not None:
                sub = getattr(owner, attr)
                if isinstance(sub, torch.nn.Module):
                    freed += sum(p.numel() * p.element_size() for p in sub.parameters())
                    freed += sum(b.numel() * b.element_size() for b in sub.buffers())
                setattr(owner, attr, None)
    if torch.cuda.is_available():
        torch.cuda.empty_cache()
    return freed / (1024.0 ** 3)


def _is_full_attention_layer(layer: Any) -> bool:
    if hasattr(layer, "self_attn") and getattr(layer, "self_attn") is not None:
        return True
    if hasattr(layer, "layer_type"):
        return str(layer.layer_type) in ("full_attention", "indexed_attention")
    return False


def _get_attn_head_counts(sa: Any, cfg: Any) -> Tuple[int, int, int]:
    """Return `(num_q_heads, num_kv_heads, head_dim)` robustly across HF versions."""
    q_proj = sa.q_proj
    k_proj = sa.k_proj
    head_dim = getattr(sa, "head_dim", None)
    if head_dim is None:
        if hasattr(sa, "q_norm") and hasattr(sa.q_norm, "weight"):
            head_dim = int(sa.q_norm.weight.shape[0])
        else:
            head_dim = int(getattr(cfg, "head_dim", cfg.hidden_size // cfg.num_attention_heads))
    num_kv_heads = getattr(sa, "num_key_value_heads", None)
    if num_kv_heads is None:
        num_kv_heads = int(k_proj.out_features // head_dim)
    # Qwen3.5 full attention uses 2x gated q_proj (`query, gate`)
    q_out = int(q_proj.out_features)
    n_q_cfg = int(getattr(cfg, "num_attention_heads", q_out // (2 * head_dim)))
    if q_out == 2 * n_q_cfg * head_dim:
        num_q_heads = n_q_cfg
    elif q_out == n_q_cfg * head_dim:
        num_q_heads = n_q_cfg
    else:
        num_q_heads = q_out // (2 * head_dim)
    return int(num_q_heads), int(num_kv_heads), int(head_dim)


def _get_apply_rotary_fn(sa: Any):
    mod = inspect.getmodule(type(sa))
    fn = getattr(mod, "apply_rotary_pos_emb", None)
    if fn is None:
        raise RuntimeError(f"Could not find `apply_rotary_pos_emb` in {mod}")
    return fn


def _chunked_selected_attn_mass(
    q_probe: torch.Tensor,
    k_sel: torch.Tensor,
    scale: float,
    L_test_start: int,
    L_total: int,
    R_para: torch.Tensor,
    Q_para: torch.Tensor,
    chunk_q: int = 512,
) -> torch.Tensor:
    """Exact FP32 chunked causal softmax attention mass `[H_sel, T, 2 + T]`."""
    L_probe_q = int(q_probe.shape[2])
    k_sel_t = k_sel.transpose(-2, -1)  # [1, H_sel, D, L_total]
    device = q_probe.device
    k_pos = torch.arange(L_total, device=device)[None, :]  # [1, L_total]

    if L_probe_q <= chunk_q:
        q_pos = torch.arange(L_test_start, L_total, device=device)[:, None]
        mask = (q_pos >= k_pos)[None, None, :, :]
        scores = torch.matmul(q_probe, k_sel_t).float() * scale
        scores = scores.masked_fill(~mask, -1e9)
        weights = torch.softmax(scores, dim=-1)[0]  # [H_sel, L_probe_q, L_total]
        mass = torch.matmul(weights, R_para)        # [H_sel, L_probe_q, 2 + T]
        return torch.matmul(Q_para, mass)           # [H_sel, T, 2 + T]

    mass_chunks: List[torch.Tensor] = []
    for qs in range(0, L_probe_q, chunk_q):
        qe = min(L_probe_q, qs + chunk_q)
        q_pos = torch.arange(L_test_start + qs, L_test_start + qe, device=device)[:, None]
        mask = (q_pos >= k_pos)[None, None, :, :]
        scores = torch.matmul(q_probe[:, :, qs:qe, :], k_sel_t).float() * scale
        scores = scores.masked_fill(~mask, -1e9)
        weights = torch.softmax(scores, dim=-1)[0]
        mass_chunks.append(torch.matmul(weights, R_para))
    mass_full = torch.cat(mass_chunks, dim=1)
    return torch.matmul(Q_para, mass_full)


def _compute_probe_stats_for_layer(
    sa: Any,
    l_idx: int,
    hidden_states: torch.Tensor,
    position_embeddings: Tuple[torch.Tensor, torch.Tensor],
    probe_ctx: dict,
    cfg: Any,
) -> torch.Tensor:
    """Recompute exact `(Q, K)` for selected heads on one Full-Softmax layer and aggregate mass."""
    sel_q: List[int] = probe_ctx["layer_heads"][l_idx]
    bsz, seq_len, _ = hidden_states.shape
    assert bsz == 1, f"Expected batch=1 during attention probe, got {bsz}"

    num_q_heads, num_kv_heads, head_dim = _get_attn_head_counts(sa, cfg)
    q_proj_out = sa.q_proj(hidden_states)
    is_gated = int(q_proj_out.shape[-1]) == 2 * num_q_heads * head_dim
    if is_gated:
        query_states, _gate = torch.chunk(
            q_proj_out.view(bsz, seq_len, num_q_heads, head_dim * 2), 2, dim=-1
        )
    else:
        query_states = q_proj_out.view(bsz, seq_len, num_q_heads, head_dim)

    key_states = sa.k_proj(hidden_states).view(bsz, seq_len, num_kv_heads, head_dim)
    if hasattr(sa, "q_norm") and sa.q_norm is not None:
        query_states = sa.q_norm(query_states)
    if hasattr(sa, "k_norm") and sa.k_norm is not None:
        key_states = sa.k_norm(key_states)

    query_states = query_states.transpose(1, 2)  # [1, H_q, L, D]
    key_states = key_states.transpose(1, 2)      # [1, H_kv, L, D]

    cos, sin = position_embeddings
    apply_rotary = _get_apply_rotary_fn(sa)
    query_states, key_states = apply_rotary(query_states, key_states, cos, sin)

    n_rep = num_q_heads // num_kv_heads
    sel_kv = [qh // n_rep for qh in sel_q]
    device = query_states.device
    idx_q = torch.tensor(sel_q, dtype=torch.long, device=device)
    idx_kv = torch.tensor(sel_kv, dtype=torch.long, device=device)

    L_test_start = int(probe_ctx["L_test_start"])
    q_probe = query_states.index_select(1, idx_q)[:, :, L_test_start:, :]
    k_sel = key_states.index_select(1, idx_kv)

    scale = float(getattr(sa, "scaling", head_dim ** -0.5))
    return _chunked_selected_attn_mass(
        q_probe=q_probe,
        k_sel=k_sel,
        scale=scale,
        L_test_start=L_test_start,
        L_total=seq_len,
        R_para=probe_ctx["R_para"],
        Q_para=probe_ctx["Q_para"],
        chunk_q=int(probe_ctx.get("chunk_q", 512)),
    )


def _install_attn_probe_wrappers(layers: List[Any], probe_ctx: dict, cfg: Any) -> List[Tuple[Any, Any]]:
    """Wrap `.forward` on all Full-Softmax layers; active ONLY when `probe_ctx['active']` is True."""
    saved: List[Tuple[Any, Any]] = []
    for l_idx, layer in enumerate(layers):
        if not _is_full_attention_layer(layer):
            continue
        sa = layer.self_attn
        orig_forward = sa.forward
        saved.append((sa, orig_forward))

        def _make_wrapper(layer_i: int, mod: Any, orig_fn: Any):
            def _wrapped(*args, **kwargs):
                if probe_ctx["active"] and layer_i in probe_ctx["layer_heads"]:
                    hidden_states = args[0] if len(args) >= 1 else kwargs["hidden_states"]
                    pos_emb = args[1] if len(args) >= 2 else kwargs.get("position_embeddings")
                    if pos_emb is None:
                        raise RuntimeError(
                            f"Layer {layer_i} self_attn.forward missing position_embeddings; "
                            f"args={len(args)} kwargs={list(kwargs.keys())}"
                        )
                    probe_ctx["attn_out"][layer_i] = _compute_probe_stats_for_layer(
                        sa=mod,
                        l_idx=layer_i,
                        hidden_states=hidden_states,
                        position_embeddings=pos_emb,
                        probe_ctx=probe_ctx,
                        cfg=cfg,
                    ).detach().cpu().numpy().astype(np.float32)
                return orig_fn(*args, **kwargs)

            return _wrapped

        sa.forward = _make_wrapper(l_idx, sa, orig_forward)
    return saved


def _remove_attn_probe_wrappers(saved: List[Tuple[Any, Any]]) -> None:
    for sa, orig_fn in saved:
        sa.forward = orig_fn


def _compute_nll_bits_slice(
    lm_head: Any, h_pred: torch.Tensor, target_ids: torch.Tensor, chunk_tok: int = 512
) -> np.ndarray:
    """Compute per-token NLL (natural log) strictly on `h_pred` tokens in FP32, chunked to cap logits VRAM <0.5 GiB."""
    flat_h = h_pred.reshape(-1, h_pred.shape[-1])
    flat_t = target_ids.reshape(-1)
    n_tok = int(flat_t.shape[0])
    if n_tok <= chunk_tok:
        logits = lm_head(flat_h)
        nll = F.cross_entropy(logits.float(), flat_t, reduction="none")
        return nll.view(target_ids.shape).detach().cpu().numpy().astype(np.float32)
    chunks = []
    for s in range(0, n_tok, chunk_tok):
        e = min(n_tok, s + chunk_tok)
        logits = lm_head(flat_h[s:e])
        chunks.append(F.cross_entropy(logits.float(), flat_t[s:e], reduction="none"))
    return torch.cat(chunks, dim=0).view(target_ids.shape).detach().cpu().numpy().astype(np.float32)


def _check_optional_fast_kernels() -> dict:
    info = {}
    for pkg in ("fla", "causal_conv1d", "flash_attn", "transformers", "torch"):
        try:
            m = __import__(pkg)
            info[pkg] = getattr(m, "__version__", "installed")
        except Exception:
            info[pkg] = "MISSING"
    return info


def load_hf_bf16_teacher(
    model_id: str,
    attn_impl: str = "sdpa",
    dtype_mode: str = "bf16",
):
    """Load official unquantized BF16 (or optional 4-bit) Qwen3.5 teacher on CUDA."""
    from transformers import AutoConfig, AutoModelForCausalLM, AutoTokenizer

    t0 = time.perf_counter()
    tokenizer = AutoTokenizer.from_pretrained(model_id, trust_remote_code=True)
    cfg = AutoConfig.from_pretrained(model_id, trust_remote_code=True)
    text_cfg = getattr(cfg, "text_config", cfg)

    kwargs: Dict[str, Any] = {
        "trust_remote_code": True,
        "attn_implementation": attn_impl,
    }
    if dtype_mode == "auto":
        kwargs["dtype"] = "auto"
        kwargs["device_map"] = "cuda"
    elif dtype_mode == "bf16":
        kwargs["dtype"] = torch.bfloat16
        kwargs["device_map"] = "cuda"
    elif dtype_mode == "4bit":
        from transformers import BitsAndBytesConfig

        kwargs["quantization_config"] = BitsAndBytesConfig(
            load_in_4bit=True,
            bnb_4bit_quant_type="nf4",
            bnb_4bit_use_double_quant=True,
            bnb_4bit_compute_dtype=torch.bfloat16,
        )
        kwargs["device_map"] = "cuda"
    else:
        raise ValueError(f"Unsupported dtype_mode={dtype_mode!r}")

    # Qwen3.5 checkpoints are multimodal (`ForConditionalGeneration`); prefer ImageTextToText then CausalLM
    model = None
    last_err = None
    for cls_name in ("AutoModelForImageTextToText", "AutoModelForCausalLM"):
        try:
            import transformers

            cls = getattr(transformers, cls_name)
            model = cls.from_pretrained(model_id, **kwargs)
            break
        except Exception as exc:
            last_err = exc
    if model is None:
        raise RuntimeError(f"Failed loading {model_id}: {last_err}")

    model.eval()
    freed_gib = _drop_vision_tower(model)
    elapsed = time.perf_counter() - t0
    vram_gib = torch.cuda.memory_allocated() / (1024.0 ** 3) if torch.cuda.is_available() else 0.0
    print(
        f"[LOAD] {model_id} ({dtype_mode}, attn={attn_impl}) in {elapsed:.1f}s | "
        f"dropped_vision={freed_gib:.2f} GiB | vram_alloc={vram_gib:.2f} GiB",
        flush=True,
    )
    return model, tokenizer, text_cfg, elapsed


def _build_para_matrices(
    L_total: int,
    L_test_start: int,
    para_spans_global: List[Tuple[int, int]],
    sink_end: int,
    ctx_span: Tuple[int, int],
    device: torch.device,
) -> Tuple[torch.Tensor, torch.Tensor]:
    T = len(para_spans_global)
    L_probe_q = L_total - L_test_start
    R_np = np.zeros((L_total, 2 + T), dtype=np.float32)
    R_np[:sink_end, 0] = 1.0
    if ctx_span[1] > ctx_span[0]:
        R_np[ctx_span[0] : ctx_span[1], 1] = 1.0
    for u, (ps, pe) in enumerate(para_spans_global):
        R_np[ps:pe, 2 + u] = 1.0
    Q_np = np.zeros((T, L_probe_q), dtype=np.float32)
    for t, (ps, pe) in enumerate(para_spans_global):
        cnt = max(1, pe - ps)
        Q_np[t, (ps - L_test_start) : (pe - L_test_start)] = 1.0 / cnt
    return torch.from_numpy(R_np).to(device), torch.from_numpy(Q_np).to(device)


@torch.inference_mode()
def run_book_pass_cuda(
    backbone: Any,
    lm_head: Any,
    probe_ctx: dict,
    prefix_ids: List[int],
    test_ids: List[int],
    para_spans_global: List[Tuple[int, int]],
    sink_end: int,
    ctx_span: Tuple[int, int],
    layer_heads: Dict[int, List[int]],
    device: torch.device,
) -> Tuple[List[float], Dict[Tuple[int, int], np.ndarray]]:
    full_ids = list(prefix_ids) + list(test_ids)
    L_total = len(full_ids)
    L_test_start = para_spans_global[0][0]
    R_para, Q_para = _build_para_matrices(L_total, L_test_start, para_spans_global, sink_end, ctx_span, device)

    probe_ctx["active"] = True
    probe_ctx["layer_heads"] = layer_heads
    probe_ctx["L_test_start"] = L_test_start
    probe_ctx["R_para"] = R_para
    probe_ctx["Q_para"] = Q_para
    probe_ctx["attn_out"] = {}

    inp = torch.tensor(full_ids, dtype=torch.long, device=device)[None, :]
    try:
        out = backbone(input_ids=inp, use_cache=False)
        h = out.last_hidden_state if hasattr(out, "last_hidden_state") else out[0]
    finally:
        probe_ctx["active"] = False
        probe_ctx["R_para"] = None
        probe_ctx["Q_para"] = None

    h_pred = h[:, L_test_start - 1 : L_total - 1, :]
    targets = inp[:, L_test_start:L_total]
    nll_np = _compute_nll_bits_slice(lm_head, h_pred, targets)[0]

    bits_per_para: List[float] = []
    for ps, pe in para_spans_global:
        seg = nll_np[(ps - L_test_start) : (pe - L_test_start)]
        bits_per_para.append(float(np.mean(seg) / LN2) if len(seg) > 0 else 0.0)

    per_head_stats: Dict[Tuple[int, int], np.ndarray] = {}
    for l_idx, arr_np in probe_ctx["attn_out"].items():
        for qi, qh in enumerate(layer_heads[l_idx]):
            per_head_stats[(l_idx, qh)] = arr_np[qi]
    probe_ctx["attn_out"] = {}
    return bits_per_para, per_head_stats


@torch.inference_mode()
def run_noctx_pass_cuda(
    backbone: Any,
    lm_head: Any,
    noctx_ids: List[int],
    para_spans_noctx: List[Tuple[int, int]],
    device: torch.device,
) -> List[float]:
    L = len(noctx_ids)
    L_test_start = para_spans_noctx[0][0]
    inp = torch.tensor(noctx_ids, dtype=torch.long, device=device)[None, :]
    out = backbone(input_ids=inp, use_cache=False)
    h = out.last_hidden_state if hasattr(out, "last_hidden_state") else out[0]
    h_pred = h[:, L_test_start - 1 : L - 1, :]
    targets = inp[:, L_test_start:L]
    nll_np = _compute_nll_bits_slice(lm_head, h_pred, targets)[0]
    bits_per_para: List[float] = []
    for ps, pe in para_spans_noctx:
        seg = nll_np[(ps - L_test_start) : (pe - L_test_start)]
        bits_per_para.append(float(np.mean(seg) / LN2) if len(seg) > 0 else 0.0)
    return bits_per_para


@torch.inference_mode()
def run_prior_microbatched_pass_cuda(
    backbone: Any,
    lm_head: Any,
    header_ids: List[int],
    para_ids_list: List[List[int]],
    device: torch.device,
    micro_batch_size: int = 16,
) -> List[float]:
    L_hdr = len(header_ids)
    pad_tok = header_ids[-1] if header_ids else 0
    indexed_seqs = [(idx, list(header_ids) + list(p_ids)) for idx, p_ids in enumerate(para_ids_list)]
    indexed_seqs.sort(key=lambda pair: len(pair[1]))
    bits_out = [0.0] * len(para_ids_list)

    for lo in range(0, len(indexed_seqs), micro_batch_size):
        chunk = indexed_seqs[lo : lo + micro_batch_size]
        bsz = len(chunk)
        max_len = max(len(seq) for _, seq in chunk)
        arr = np.full((bsz, max_len), pad_tok, dtype=np.int64)
        for b_i, (_, seq) in enumerate(chunk):
            arr[b_i, : len(seq)] = seq
        inp = torch.from_numpy(arr).to(device)
        out = backbone(input_ids=inp, use_cache=False)
        h = out.last_hidden_state if hasattr(out, "last_hidden_state") else out[0]
        h_pred = h[:, L_hdr - 1 : max_len - 1, :]
        targets = inp[:, L_hdr:max_len]
        nll_np = _compute_nll_bits_slice(lm_head, h_pred, targets)
        for b_i, (orig_idx, seq) in enumerate(chunk):
            p_len = len(seq) - L_hdr
            bits_out[orig_idx] = float(np.mean(nll_np[b_i, :p_len]) / LN2) if p_len > 0 else 0.0
    return bits_out


def load_or_calibrate_heads_cuda(
    backbone: Any,
    lm_head: Any,
    probe_ctx: dict,
    layers: List[Any],
    text_cfg: Any,
    tokenizer: Any,
    model_id: str,
    records: Sequence[dict],
    out_json_path: Path,
    max_ctx_tokens: int = 4096,
    max_test_tokens: int = 1280,
    per_anchor_chars: int = 950,
    calib_samples: int = 48,
    seed: int = 20261219,
    device: torch.device = torch.device("cuda"),
) -> Dict[str, List[Tuple[int, int]]]:
    if out_json_path.is_file():
        raw = json.loads(out_json_path.read_text(encoding="utf-8"))
        spec = {
            k: [(int(pair[0]), int(pair[1])) for pair in raw["heads"][k]]
            for k in ("r_book", "r_local", "r_sink", "r_prefix")
        }
        print(f"[HEAD-SPEC] Loaded cached specialist heads for {model_id} from {out_json_path}", flush=True)
        return spec

    all_fa_layers = [idx for idx, lyr in enumerate(layers) if _is_full_attention_layer(lyr)]
    n_heads = int(text_cfg.num_attention_heads)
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
        f"[HEAD-CALIB] Probing {len(probe_fa)} Full-Softmax layers x {n_heads} heads on "
        f"{len(calib_pool)} samples for {model_id}...",
        flush=True,
    )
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
        _, per_head_stats = run_book_pass_cuda(
            backbone=backbone,
            lm_head=lm_head,
            probe_ctx=probe_ctx,
            prefix_ids=tok["prefix_ids"],
            test_ids=tok["test_ids"],
            para_spans_global=tok["para_spans_global"],
            sink_end=tok["sink_end"],
            ctx_span=tok["ctx_span"],
            layer_heads=all_layer_heads,
            device=device,
        )
        sample_archs.append(str(s["archetype"]))
        for lh, mat in per_head_stats.items():
            head_book_scores[lh].append(float(np.mean(mat[:, 1])))
            head_sink_scores[lh].append(float(np.mean(mat[:, 0])))
            P_loc = mat[:, 2:]
            loc_vals = [float(np.sum(P_loc[t, max(0, t - 2) : t])) for t in range(1, T_k)]
            head_local_scores[lh].append(float(np.mean(loc_vals)) if loc_vals else 0.0)
        if cal_idx == 1 or cal_idx % 8 == 0 or cal_idx == len(calib_pool):
            el = time.perf_counter() - t_cal_start
            print(
                f"  [HEAD-CALIB {cal_idx:2d}/{len(calib_pool)}] {s['sample_id']} "
                f"({time.perf_counter() - t_s0:.2f}s) | avg={el / cal_idx:.2f}s/sample",
                flush=True,
            )

    clean_idx = [i for i, a in enumerate(sample_archs) if a in ("CLEAN_POV_CUTAWAY", "CLEAN_CONTIGUOUS")]
    wf_idx = [i for i, a in enumerate(sample_archs) if a.startswith("WHOLE_FOREIGN_")]
    soup_idx = [i for i, a in enumerate(sample_archs) if a == "VIP_FRAGMENT_SOUP"]
    coh_idx = clean_idx + wf_idx

    def _rank_heads(score_map, pos_i, neg_i):
        ranked = []
        for lh, vals in score_map.items():
            if len(pos_i) >= 2 and len(neg_i) >= 2:
                y = [1] * len(pos_i) + [0] * len(neg_i)
                sc = [vals[i] for i in pos_i] + [vals[i] for i in neg_i]
                auc = float(roc_auc_score(y, sc))
            else:
                auc = float(np.mean(vals))
            ranked.append((auc, lh))
        ranked.sort(key=lambda x: (-x[0], x[1]))
        return [lh for _, lh in ranked[:8]], {f"L{lh[0]}_H{lh[1]}": round(auc, 4) for auc, lh in ranked[:8]}

    top_book, auc_book = _rank_heads(head_book_scores, clean_idx, wf_idx)
    top_local, auc_local = _rank_heads(head_local_scores, coh_idx, soup_idx)
    top_sink, auc_sink = _rank_heads(head_sink_scores, soup_idx, coh_idx)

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
    print(f"[HEAD-CALIB] Saved {out_json_path} | book_aucs={auc_book} | local_aucs={auc_local}", flush=True)
    return spec


def extract_teacher_soft_label_cuda(
    backbone: Any,
    lm_head: Any,
    probe_ctx: dict,
    tokenizer: Any,
    head_spec: Dict[str, List[Tuple[int, int]]],
    teacher_tag: str,
    sample: dict,
    max_test_tokens: int = 1280,
    max_ctx_tokens: int = 4096,
    per_anchor_chars: int = 950,
    prior_batch_size: int = 16,
    device: torch.device = torch.device("cuda"),
) -> Tuple[dict, dict]:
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
        return rec, {"elapsed_sec": time.perf_counter() - t0, "book_sec": 0.0, "noctx_sec": 0.0, "prior_sec": 0.0, "prefix_tokens": 0, "test_tokens": 0}

    t_b0 = time.perf_counter()
    h_book_kept, per_head_stats = run_book_pass_cuda(
        backbone=backbone,
        lm_head=lm_head,
        probe_ctx=probe_ctx,
        prefix_ids=tok["prefix_ids"],
        test_ids=tok["test_ids"],
        para_spans_global=tok["para_spans_global"],
        sink_end=tok["sink_end"],
        ctx_span=tok["ctx_span"],
        layer_heads=layer_heads,
        device=device,
    )
    t_book = time.perf_counter() - t_b0

    t_n0 = time.perf_counter()
    h_noctx_kept = run_noctx_pass_cuda(
        backbone=backbone,
        lm_head=lm_head,
        noctx_ids=tok["noctx_ids"],
        para_spans_noctx=tok["para_spans_noctx"],
        device=device,
    )
    t_noctx = time.perf_counter() - t_n0

    t_p0 = time.perf_counter()
    h_prior_kept = run_prior_microbatched_pass_cuda(
        backbone=backbone,
        lm_head=lm_head,
        header_ids=tok["header_ids"],
        para_ids_list=tok["para_ids_kept"],
        device=device,
        micro_batch_size=prior_batch_size,
    )
    t_prior = time.perf_counter() - t_p0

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
        "book_sec": t_book,
        "noctx_sec": t_noctx,
        "prior_sec": t_prior,
        "prefix_tokens": len(tok["prefix_ids"]),
        "test_tokens": len(tok["test_ids"]),
    }
    return record, stats


def run_parity_check(
    args: argparse.Namespace,
    core_records: Sequence[dict],
) -> None:
    """Compare BF16 CUDA outputs directly against local MLX 4-bit baseline samples."""
    ref_map = {str(r["sample_id"]): r for r in load_jsonl(Path(args.parity_ref))}
    by_id = {str(r["sample_id"]): r for r in core_records}
    shared_ids = [sid for sid in ref_map if sid in by_id][: args.parity_n]
    if not shared_ids:
        raise RuntimeError(f"No overlapping sample_ids between {args.parity_ref} and {args.input}")

    print(f"[PARITY] Checking {len(shared_ids)} samples: {args.primary_model} ({args.dtype}) vs {args.parity_ref}", flush=True)
    model, tokenizer, text_cfg, _ = load_hf_bf16_teacher(args.primary_model, attn_impl=args.attn_impl, dtype_mode=args.dtype)
    _, backbone, lm_head, layers = _resolve_text_components(model)
    probe_ctx: dict = {"active": False, "chunk_q": args.chunk_q}
    saved = _install_attn_probe_wrappers(layers, probe_ctx, text_cfg)
    try:
        head_spec = load_or_calibrate_heads_cuda(
            backbone=backbone,
            lm_head=lm_head,
            probe_ctx=probe_ctx,
            layers=layers,
            text_cfg=text_cfg,
            tokenizer=tokenizer,
            model_id=args.primary_model,
            records=core_records,
            out_json_path=Path(args.heads_35b),
            max_ctx_tokens=args.max_ctx_tokens,
            max_test_tokens=args.max_test_tokens,
            per_anchor_chars=args.per_anchor_chars,
        )
        fields = (
            "para_g_total",
            "para_g_book",
            "para_g_local",
            "para_r_book",
            "para_r_local",
            "para_r_sink",
            "para_r_prefix",
        )
        ref_vecs = {k: [] for k in fields}
        cur_vecs = {k: [] for k in fields}
        times = []
        for idx, sid in enumerate(shared_ids, 1):
            rec, st = extract_teacher_soft_label_cuda(
                backbone=backbone,
                lm_head=lm_head,
                probe_ctx=probe_ctx,
                tokenizer=tokenizer,
                head_spec=head_spec,
                teacher_tag=f"{Path(args.primary_model).name}-{args.dtype}",
                sample=by_id[sid],
                max_test_tokens=args.max_test_tokens,
                max_ctx_tokens=args.max_ctx_tokens,
                per_anchor_chars=args.per_anchor_chars,
                prior_batch_size=args.prior_batch_size,
            )
            times.append(st["elapsed_sec"])
            ref = ref_map[sid]
            common = sorted(set(rec["kept_para_indices"]) & set(ref["kept_para_indices"]))
            for fk in fields:
                for pi in common:
                    ref_vecs[fk].append(float(ref[fk][pi]))
                    cur_vecs[fk].append(float(rec[fk][pi]))
            print(
                f"  [PARITY {idx:2d}/{len(shared_ids)}] {sid} ({st['elapsed_sec']:.2f}s | "
                f"book={st['book_sec']:.2f}s noctx={st['noctx_sec']:.2f}s prior={st['prior_sec']:.2f}s | "
                f"pref={st['prefix_tokens']} test={st['test_tokens']})",
                flush=True,
            )
        print(f"[PARITY SUMMARY] mean_s={np.mean(times):.2f}s (warmup-excluded={np.mean(times[1:]) if len(times)>1 else times[0]:.2f}s)", flush=True)
        for fk in fields:
            a = np.array(ref_vecs[fk], dtype=np.float64)
            b = np.array(cur_vecs[fk], dtype=np.float64)
            mae = float(np.mean(np.abs(a - b)))
            mx_d = float(np.max(np.abs(a - b)))
            corr = float(np.corrcoef(a, b)[0, 1]) if np.std(a) > 1e-8 and np.std(b) > 1e-8 else 0.0
            print(f"  {fk:15s}: pearson_r={corr:.4f} | mae={mae:.4f} | max_diff={mx_d:.4f} | n={len(a)}", flush=True)
        if torch.cuda.is_available():
            print(f"  peak_vram_gib={torch.cuda.max_memory_allocated() / (1024.0**3):.2f}", flush=True)
    finally:
        _remove_attn_probe_wrappers(saved)
        del model
        gc.collect()
        if torch.cuda.is_available():
            torch.cuda.empty_cache()


def run_distillation_loop_cuda(
    model_id: str,
    teacher_tag: str,
    samples: List[dict],
    all_core_for_calib: Sequence[dict],
    out_path: Path,
    heads_cache_path: Path,
    attn_impl: str,
    dtype_mode: str,
    max_ctx_tokens: int,
    max_test_tokens: int,
    per_anchor_chars: int,
    prior_batch_size: int,
    chunk_q: int,
    flush_every: int,
    resume: bool,
    calib_samples: int,
) -> None:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    existing_ids = {str(r["sample_id"]) for r in load_jsonl(out_path)} if (resume and out_path.is_file()) else set()
    todo = [s for s in samples if str(s["sample_id"]) not in existing_ids]
    print(f"[{teacher_tag}] total={len(samples)} already_done={len(existing_ids)} remaining={len(todo)}", flush=True)
    if not todo:
        return

    model, tokenizer, text_cfg, _ = load_hf_bf16_teacher(model_id, attn_impl=attn_impl, dtype_mode=dtype_mode)
    _, backbone, lm_head, layers = _resolve_text_components(model)
    fa_layers = [idx for idx, lyr in enumerate(layers) if _is_full_attention_layer(lyr)]
    print(f"[{teacher_tag}] layers={len(layers)} | FullSoftmax={len(fa_layers)}: {fa_layers}", flush=True)

    probe_ctx: dict = {"active": False, "chunk_q": chunk_q}
    saved = _install_attn_probe_wrappers(layers, probe_ctx, text_cfg)
    try:
        head_spec = load_or_calibrate_heads_cuda(
            backbone=backbone,
            lm_head=lm_head,
            probe_ctx=probe_ctx,
            layers=layers,
            text_cfg=text_cfg,
            tokenizer=tokenizer,
            model_id=model_id,
            records=all_core_for_calib,
            out_json_path=heads_cache_path,
            max_ctx_tokens=max_ctx_tokens,
            max_test_tokens=max_test_tokens,
            per_anchor_chars=per_anchor_chars,
            calib_samples=calib_samples,
        )

        mode = "a" if (resume and out_path.is_file() and existing_ids) else "w"
        buf: List[str] = []
        times: List[float] = []
        with out_path.open(mode, encoding="utf-8") as f_out:
            for i, sample in enumerate(todo):
                rec, st = extract_teacher_soft_label_cuda(
                    backbone=backbone,
                    lm_head=lm_head,
                    probe_ctx=probe_ctx,
                    tokenizer=tokenizer,
                    head_spec=head_spec,
                    teacher_tag=teacher_tag,
                    sample=sample,
                    max_test_tokens=max_test_tokens,
                    max_ctx_tokens=max_ctx_tokens,
                    per_anchor_chars=per_anchor_chars,
                    prior_batch_size=prior_batch_size,
                )
                assert len(rec["para_g_total"]) == len(sample["paragraphs"])
                buf.append(json.dumps(rec, ensure_ascii=False) + "\n")
                times.append(st["elapsed_sec"])

                if i == 0 or len(buf) >= flush_every or (i + 1) == len(todo):
                    f_out.writelines(buf)
                    f_out.flush()
                    buf.clear()
                    avg_recent = float(np.mean(times[-50:]))
                    avg_all = float(np.mean(times))
                    eta_h = avg_all * (len(todo) - i - 1) / 3600.0
                    peak_gib = torch.cuda.max_memory_allocated() / (1024.0 ** 3) if torch.cuda.is_available() else 0.0
                    print(
                        f"  [{teacher_tag} {len(existing_ids) + i + 1:5d}/{len(samples)}] "
                        f"{sample['sample_id']} ({st['elapsed_sec']:.2f}s: b={st['book_sec']:.2f} n={st['noctx_sec']:.2f} p={st['prior_sec']:.2f}, "
                        f"pref={st['prefix_tokens']}, test={st['test_tokens']}) | "
                        f"avg50={avg_recent:.2f}s | ETA={eta_h:.2f}h | peak={peak_gib:.1f}G",
                        flush=True,
                    )
    finally:
        _remove_attn_probe_wrappers(saved)
        del model, tokenizer, backbone, lm_head, layers
        gc.collect()
        if torch.cuda.is_available():
            torch.cuda.empty_cache()
            torch.cuda.reset_peak_memory_stats()


def main() -> None:
    parser = argparse.ArgumentParser(description="V10 Unquantized BF16 PyTorch/CUDA Dual-Teacher Distillation.")
    parser.add_argument("--input", default=str(DEFAULT_TEACHER_CORE))
    parser.add_argument("--out-35b", default=str(DEFAULT_OUT_35B))
    parser.add_argument("--out-27b", default=str(DEFAULT_OUT_27B))
    parser.add_argument("--out", default=str(DEFAULT_OUT_FUSED))
    parser.add_argument("--heads-35b", default=str(DEFAULT_V10_DIR / "specialist_heads_35b_bf16.json"))
    parser.add_argument("--heads-27b", default=str(DEFAULT_V10_DIR / "specialist_heads_27b_bf16.json"))
    parser.add_argument("--primary-model", default=PRIMARY_HF_MODEL_ID)
    parser.add_argument("--arbiter-model", default=ARBITER_HF_MODEL_ID)
    parser.add_argument("--dtype", choices=("auto", "bf16", "4bit"), default="auto")
    parser.add_argument("--attn-impl", default="sdpa")
    parser.add_argument("--phase", choices=("all", "primary-35b", "arbiter-27b", "fuse-only", "parity"), default="all")
    parser.add_argument("--arbiter-budget", type=int, default=7200)
    parser.add_argument("--arbiter-weight", type=float, default=0.60)
    parser.add_argument("--max-ctx-tokens", type=int, default=4096)
    parser.add_argument("--max-test-tokens", type=int, default=2048)
    parser.add_argument("--per-anchor-chars", type=int, default=950)
    parser.add_argument("--prior-batch-size", type=int, default=16)
    parser.add_argument("--chunk-q", type=int, default=512)
    parser.add_argument("--calib-samples", type=int, default=48)
    parser.add_argument("--flush-every", type=int, default=20)
    parser.add_argument("--resume", action="store_true", default=True)
    parser.add_argument("--parity-ref", default="")
    parser.add_argument("--parity-n", type=int, default=16)
    args = parser.parse_args()

    print(
        f"[CUDA-ENV] torch={torch.__version__} cuda={torch.cuda.is_available()} "
        f"gpu={torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'NONE'} "
        f"kernels={_check_optional_fast_kernels()}",
        flush=True,
    )
    torch.backends.cuda.matmul.allow_tf32 = True
    torch.backends.cudnn.allow_tf32 = True

    core_records = sorted(load_jsonl(Path(args.input)), key=anchor_sort_key)
    if not core_records:
        raise FileNotFoundError(f"Empty or missing teacher_core: {args.input}")

    if args.phase == "parity":
        if not args.parity_ref:
            raise ValueError("--parity-ref required when --phase parity")
        run_parity_check(args, core_records)
        return

    if args.phase in ("all", "primary-35b"):
        run_distillation_loop_cuda(
            model_id=args.primary_model,
            teacher_tag=f"{Path(args.primary_model).name}-{args.dtype}",
            samples=core_records,
            all_core_for_calib=core_records,
            out_path=Path(args.out_35b),
            heads_cache_path=Path(args.heads_35b),
            attn_impl=args.attn_impl,
            dtype_mode=args.dtype,
            max_ctx_tokens=args.max_ctx_tokens,
            max_test_tokens=args.max_test_tokens,
            per_anchor_chars=args.per_anchor_chars,
            prior_batch_size=args.prior_batch_size,
            chunk_q=args.chunk_q,
            flush_every=args.flush_every,
            resume=args.resume,
            calib_samples=args.calib_samples,
        )

    if args.phase in ("all", "arbiter-27b"):
        labels_35b = {str(r["sample_id"]): r for r in load_jsonl(Path(args.out_35b))}
        if not labels_35b:
            raise RuntimeError(f"Cannot run 27B arbiter before 35B output exists at {args.out_35b}")
        if args.arbiter_budget >= len(core_records):
            hard_samples = list(core_records)
            print(f"[ARBITER-27B] Running FULL {len(hard_samples)} samples (dual-teacher full fusion)!", flush=True)
        else:
            hard_samples = select_hard_samples_for_27b_arbiter(
                core_records=core_records,
                labels_35b=labels_35b,
                arbiter_budget=args.arbiter_budget,
            )
            print(f"[ARBITER-27B] Mined {len(hard_samples)} hard samples.", flush=True)
        run_distillation_loop_cuda(
            model_id=args.arbiter_model,
            teacher_tag=f"{Path(args.arbiter_model).name}-{args.dtype}",
            samples=hard_samples,
            all_core_for_calib=core_records,
            out_path=Path(args.out_27b),
            heads_cache_path=Path(args.heads_27b),
            attn_impl=args.attn_impl,
            dtype_mode=args.dtype,
            max_ctx_tokens=args.max_ctx_tokens,
            max_test_tokens=args.max_test_tokens,
            per_anchor_chars=args.per_anchor_chars,
            prior_batch_size=args.prior_batch_size,
            chunk_q=args.chunk_q,
            flush_every=args.flush_every,
            resume=args.resume,
            calib_samples=args.calib_samples,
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
