"""V9 Mechanistic Probes on Qwen2.5-7B-Instruct-4bit (MLX).

Implements all 4 scientific paradigms in a memory-safe, single-pass streaming pipeline:
  1. Titans / TTT Prototype: Online 2-layer residual MLP W_book (d->64->d) on Qwen
     hidden representations across context -> test chapter.
  2. Mechanistic Attention Probes: Explicit attention weights on probe layers (14..24)
     reduced immediately to per-paragraph region statistics (r_book, r_local, r_sink,
     r_prefix, T x T paragraph-to-paragraph attention) without ever saving L x L matrices.
  3. LLM-as-Compressor + CUSUM / BOCPD: Per-paragraph compression gain G(p_t) = H_prior(p_t)
     - H_book(p_t | ctx, p_{<t}) (plus G_book = H_noctx - H_book decomposition), and
     CUSUM / BOCPD changepoint localization on HALF_SPLICE.
  4. Entity-Desensitized Style Gain: Same compression gain computed after masking character
     and location names to [人物] / [地点].

Strictly enforces local_files_only=True when checking/loading Qwen2.5-7B-Instruct-4bit
so it never initiates a duplicate HuggingFace download.
"""

from __future__ import annotations

import argparse
import gc
import json
import math
import os
import time
from typing import Dict, List, Optional, Tuple

import mlx.core as mx
import mlx.nn as nn
import numpy as np
from huggingface_hub import snapshot_download
from mlx_lm import load as mlx_lm_load
from sklearn.metrics import roc_auc_score

DEFAULT_DATASET_PATH = os.path.join(os.path.dirname(__file__), "probe_dataset.json")
DEFAULT_OUT_PATH = os.path.join(os.path.dirname(__file__), "probe_results_7b.json")

MODEL_7B_ID = "mlx-community/Qwen2.5-7B-Instruct-4bit"
MODEL_3B_ID = "mlx-community/Qwen2.5-3B-Instruct-4bit"
LN2 = math.log(2.0)


def check_local_model_ready(model_id: str) -> Tuple[bool, str]:
    """Verify via local_files_only=True that all model snapshot files exist locally and are complete."""
    try:
        local_dir = snapshot_download(repo_id=model_id, local_files_only=True)
        cfg_path = os.path.join(local_dir, "config.json")
        if not os.path.exists(cfg_path):
            return False, f"Missing config.json in {local_dir}"
        repo_root = os.path.dirname(os.path.dirname(local_dir))
        blobs_dir = os.path.join(repo_root, "blobs")
        if os.path.isdir(blobs_dir):
            incompletes = [f for f in os.listdir(blobs_dir) if f.endswith(".incomplete")]
            if incompletes:
                return False, f"Download still in progress ({len(incompletes)} .incomplete blobs in {blobs_dir})"
        # Check for missing index shards or broken symlinks
        index_path = os.path.join(local_dir, "model.safetensors.index.json")
        if os.path.exists(index_path):
            with open(index_path, "r", encoding="utf-8") as f:
                idx = json.load(f)
            shards = set(idx.get("weight_map", {}).values())
            missing = [
                s for s in shards
                if not os.path.exists(os.path.join(local_dir, s)) or os.path.getsize(os.path.join(local_dir, s)) == 0
            ]
            if missing:
                return False, f"Missing/empty {len(missing)} safetensors shards in {local_dir}: {missing[:3]}"
        else:
            single = os.path.join(local_dir, "model.safetensors")
            if not os.path.exists(single) or os.path.getsize(single) == 0:
                return False, f"No complete model.safetensors found in {local_dir}"
        return True, local_dir
    except Exception as exc:
        return False, str(exc)


# ==============================================================================
# Paradigm 1: Titans / TTT Residual Memory MLP (d -> 64 -> d)
# ==============================================================================

class TitansMemoryMLP(nn.Module):
    """2-layer residual MLP memory module (d -> 64 -> d) for online TTT."""

    def __init__(self, hidden_dim: int, bottleneck_dim: int = 64, alpha: float = 1.0):
        super().__init__()
        self.alpha = alpha
        self.w1 = nn.Linear(hidden_dim, bottleneck_dim, bias=True)
        self.w2 = nn.Linear(bottleneck_dim, hidden_dim, bias=True)

    def __call__(self, x: mx.array) -> mx.array:
        delta = self.w2(nn.gelu(self.w1(x)))
        return x + self.alpha * delta


def _init_titans_mlp(hidden_dim: int, bottleneck_dim: int = 64, w2_scale: float = 0.20, seed: int = 1234) -> TitansMemoryMLP:
    mx.random.seed(seed)
    mlp = TitansMemoryMLP(hidden_dim=hidden_dim, bottleneck_dim=bottleneck_dim, alpha=1.0)
    mlp.w1.weight = mx.random.normal(mlp.w1.weight.shape) * (1.0 / math.sqrt(hidden_dim))
    mlp.w1.bias = mx.zeros(mlp.w1.bias.shape)
    mlp.w2.weight = mx.random.normal(mlp.w2.weight.shape) * (w2_scale / math.sqrt(bottleneck_dim))
    mlp.w2.bias = mx.zeros(mlp.w2.bias.shape)
    mx.eval(mlp.parameters())
    return mlp


def _l2_normalize_rows(h: mx.array) -> mx.array:
    norms = mx.sqrt(mx.sum(h * h, axis=-1, keepdims=True) + 1e-8)
    return h / norms


def _flatten_tree_vecs(tree: dict) -> mx.array:
    parts = []
    for k in ("w1", "w2"):
        sub = tree[k]
        for p in ("weight", "bias"):
            parts.append(sub[p].reshape(-1))
    return mx.concatenate(parts, axis=0)


def _ttt_loss_fn(model: TitansMemoryMLP, x: mx.array, y: mx.array) -> mx.array:
    pred = model(x)
    diff = pred - y
    return mx.mean(mx.sum(diff * diff, axis=-1))


def run_ttt_episode(
    h_ctx_in: np.ndarray,
    h_ctx_out: np.ndarray,
    h_test_in: np.ndarray,
    h_test_out: np.ndarray,
    para_ranges_test: List[Tuple[int, int]],
    hidden_dim: int,
    bottleneck_dim: int = 64,
    lr: float = 0.55,
    step_lr: float = 0.30,
    momentum_beta: float = 0.7,
    weight_decay: float = 0.005,
    n_ctx_chunks: int = 8,
    n_epochs: int = 2,
) -> dict:
    """Run Titans momentum TTT from context hidden states onto test hidden states.

    Trains W_book (d -> 64 -> d) to map mid-layer representation h^(l_in) to upper-layer
    contextualized representation h^(l_out) across context chunks, then probes test chapter.
    """
    mlp = _init_titans_mlp(hidden_dim, bottleneck_dim=bottleneck_dim, w2_scale=0.20, seed=1234)
    loss_and_grad = nn.value_and_grad(mlp, _ttt_loss_fn)

    xc_all = _l2_normalize_rows(mx.array(h_ctx_in, dtype=mx.float32))
    yc_all = _l2_normalize_rows(mx.array(h_ctx_out, dtype=mx.float32))
    x_test = _l2_normalize_rows(mx.array(h_test_in, dtype=mx.float32))
    y_test = _l2_normalize_rows(mx.array(h_test_out, dtype=mx.float32))

    # Baseline untrained loss on test
    loss_init_test = float(_ttt_loss_fn(mlp, x_test, y_test).item())

    # Initialize momentum state S matching mlp parameters
    momentum = {
        "w1": {"weight": mx.zeros_like(mlp.w1.weight), "bias": mx.zeros_like(mlp.w1.bias)},
        "w2": {"weight": mx.zeros_like(mlp.w2.weight), "bias": mx.zeros_like(mlp.w2.bias)},
    }

    # Online Titans adaptation across context chunks
    L_c = xc_all.shape[0]
    chunk_edges = np.linspace(0, L_c, n_ctx_chunks + 1, dtype=int)
    ctx_losses = []
    ctx_surprises = []
    for _ in range(n_epochs):
        for i in range(n_ctx_chunks):
            a, b = int(chunk_edges[i]), int(chunk_edges[i + 1])
            if b - a < 3:
                continue
            xc = xc_all[a:b]
            yc = yc_all[a:b]
            l_val, grads = loss_and_grad(mlp, xc, yc)
            g_vec = _flatten_tree_vecs(grads)
            g_norm = float(mx.sqrt(mx.sum(g_vec * g_vec)).item())
            ctx_losses.append(float(l_val.item()))
            ctx_surprises.append(g_norm)

            for k in ("w1", "w2"):
                for p in ("weight", "bias"):
                    momentum[k][p] = momentum_beta * momentum[k][p] + (1.0 - momentum_beta) * grads[k][p]
                    param = getattr(getattr(mlp, k), p)
                    updated = (1.0 - weight_decay) * param - lr * momentum[k][p]
                    setattr(getattr(mlp, k), p, updated)
            mx.eval(mlp.parameters(), momentum)

    # Probe W_ctx on full test chapter (without modifying W_ctx yet)
    loss_ctx_test, grads_test = loss_and_grad(mlp, x_test, y_test)
    g_test_vec = _flatten_tree_vecs(grads_test)
    s_ctx_vec = _flatten_tree_vecs(momentum)
    g_test_norm = float(mx.sqrt(mx.sum(g_test_vec * g_test_vec)).item())
    s_ctx_norm = float(mx.sqrt(mx.sum(s_ctx_vec * s_ctx_vec)).item())
    cos_sim = float(
        (mx.sum(g_test_vec * s_ctx_vec) / (g_test_norm * s_ctx_norm + 1e-8)).item()
    )
    loss_ctx_test_val = float(loss_ctx_test.item())
    ctx_transfer_drop = loss_init_test - loss_ctx_test_val

    # 1-step loss drop (next-half generalization + self-step)
    mid = max(2, x_test.shape[0] // 2)
    loss_half2_before = float(_ttt_loss_fn(mlp, x_test[mid:], y_test[mid:]).item())
    _, grads_half1 = loss_and_grad(mlp, x_test[:mid], y_test[:mid])

    # Save weights to evaluate both 1-step variants cleanly
    saved_params = {
        k: {p: mx.array(getattr(getattr(mlp, k), p)) for p in ("weight", "bias")}
        for k in ("w1", "w2")
    }
    for k in ("w1", "w2"):
        for p in ("weight", "bias"):
            param = getattr(getattr(mlp, k), p)
            setattr(getattr(mlp, k), p, (1.0 - weight_decay) * param - step_lr * grads_half1[k][p])
    mx.eval(mlp.parameters())
    loss_half2_after = float(_ttt_loss_fn(mlp, x_test[mid:], y_test[mid:]).item())
    one_step_drop_next = loss_half2_before - loss_half2_after

    # Restore W_ctx and take 1 full test step for self-step drop
    for k in ("w1", "w2"):
        for p in ("weight", "bias"):
            setattr(getattr(mlp, k), p, (1.0 - weight_decay) * saved_params[k][p] - step_lr * grads_test[k][p])
    mx.eval(mlp.parameters())
    loss_self_after = float(_ttt_loss_fn(mlp, x_test, y_test).item())
    one_step_drop_self = loss_ctx_test_val - loss_self_after

    # Restore W_ctx and compute per-paragraph surprise across test paragraphs
    for k in ("w1", "w2"):
        for p in ("weight", "bias"):
            setattr(getattr(mlp, k), p, saved_params[k][p])
    mx.eval(mlp.parameters())

    para_surprises = []
    para_losses = []
    para_cos = []
    for s_rel, e_rel in para_ranges_test:
        if e_rel - s_rel < 2:
            para_surprises.append(float("nan"))
            para_losses.append(float("nan"))
            para_cos.append(float("nan"))
            continue
        xp = x_test[s_rel:e_rel]
        yp = y_test[s_rel:e_rel]
        lp, gp = loss_and_grad(mlp, xp, yp)
        gp_vec = _flatten_tree_vecs(gp)
        gp_norm = float(mx.sqrt(mx.sum(gp_vec * gp_vec)).item())
        p_cos = float((mx.sum(gp_vec * s_ctx_vec) / (gp_norm * s_ctx_norm + 1e-8)).item())
        para_losses.append(float(lp.item()))
        para_surprises.append(gp_norm)
        para_cos.append(p_cos)

    return {
        "loss_init_test": loss_init_test,
        "loss_ctx_test": loss_ctx_test_val,
        "ctx_transfer_drop": ctx_transfer_drop,
        "surprise": g_test_norm,
        "grad_momentum_cos": cos_sim,
        "one_step_drop_next": one_step_drop_next,
        "one_step_drop_self": one_step_drop_self,
        "ctx_mean_loss": float(np.mean(ctx_losses)) if ctx_losses else float("nan"),
        "ctx_mean_surprise": float(np.mean(ctx_surprises)) if ctx_surprises else float("nan"),
        "para_surprises": para_surprises,
        "para_losses": para_losses,
        "para_cos": para_cos,
    }


# ==============================================================================
# Paradigm 3: CUSUM & BOCPD Changepoint Detectors
# ==============================================================================

def cusum_detect(seq: np.ndarray, kappa_scale: float = 0.25) -> dict:
    """Detect downward step/spike changepoint in per-paragraph score sequence seq[0..T-1].

    Returns both:
      - online_max: max CUSUM statistic (binary detector score for HALF_SPLICE vs CLEAN)
      - k_online: causal changepoint index by backtracking from CUSUM peak to last zero
      - k_offline: standardized two-segment mean-drop changepoint MLE
      - offline_stat: max standardized two-segment mean drop
    """
    T = len(seq)
    if T < 4:
        return {"online_max": 0.0, "k_online": 0, "k_offline": 0, "offline_stat": 0.0, "cusum_curve": [0.0] * T}

    # Baseline estimate from opening 3 paragraphs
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
    # Backtrack to last zero before t_peak
    k_online = 1
    for u in range(t_peak, -1, -1):
        if C[u] <= 1e-9:
            k_online = min(T - 1, u + 1)
            break

    # Offline standardized step-change statistic (Darling-Erdos / two-sample bridge)
    best_k = 2
    best_stat = -1e9
    for k in range(2, T - 1):
        left = seq[:k]
        right = seq[k:]
        stat = math.sqrt((k * (T - k)) / T) * (float(np.mean(left)) - float(np.mean(right)))
        if stat > best_stat:
            best_stat = stat
            best_k = k

    return {
        "online_max": online_max,
        "k_online": int(k_online),
        "k_offline": int(best_k),
        "offline_stat": float(best_stat),
        "cusum_curve": [float(v) for v in C],
    }


def _student_t_pdf(x: float, df: float, loc: float, scale: float) -> float:
    z = (x - loc) / max(scale, 1e-6)
    c = math.exp(math.lgamma(0.5 * (df + 1.0)) - math.lgamma(0.5 * df)) / (math.sqrt(df * math.pi) * max(scale, 1e-6))
    return c * ((1.0 + (z * z) / df) ** (-0.5 * (df + 1.0)))


def bocpd_detect(seq: np.ndarray, hazard: float = 0.08) -> dict:
    """Bayesian Online Changepoint Detection (Adams & MacKay 2007) with NIG conjugate prior."""
    T = len(seq)
    if T < 4:
        return {"k_bocpd": 0, "max_cp_prob": 0.0, "max_erl_drop": 0.0, "cp_probs": [0.0] * T}

    # Weakly informative empirical prior initialized from global robust scale & opening mean
    mu0 = float(np.mean(seq[: min(3, T)]))
    scale_est = float(max(np.std(seq), 0.15))
    kappa0 = 0.5
    alpha0 = 2.0
    beta0 = alpha0 * (scale_est ** 2) * 0.6

    # Run-length state arrays (index r = 0..t)
    R = np.array([1.0], dtype=np.float64)
    mus = np.array([mu0], dtype=np.float64)
    kappas = np.array([kappa0], dtype=np.float64)
    alphas = np.array([alpha0], dtype=np.float64)
    betas = np.array([beta0], dtype=np.float64)

    cp_probs = []
    erl = []
    erl_drops = []

    for t in range(T):
        x = float(seq[t])
        # Predictive Student-t probability for each current run length
        pred = np.zeros(len(R), dtype=np.float64)
        for r in range(len(R)):
            df = 2.0 * alphas[r]
            sc = math.sqrt(betas[r] * (kappas[r] + 1.0) / (alphas[r] * kappas[r]))
            pred[r] = max(_student_t_pdf(x, df, mus[r], sc), 1e-12)

        growth = R * pred * (1.0 - hazard)
        cp = float(np.sum(R * pred * hazard))
        R_new = np.concatenate([[cp], growth])
        Z = float(np.sum(R_new))
        if Z > 0:
            R_new /= Z
        else:
            R_new = np.zeros_like(R_new)
            R_new[0] = 1.0

        # Update NIG sufficient statistics
        new_mus = np.concatenate([[mu0], (kappas * mus + x) / (kappas + 1.0)])
        new_kappas = np.concatenate([[kappa0], kappas + 1.0])
        new_alphas = np.concatenate([[alpha0], alphas + 0.5])
        new_betas = np.concatenate([[beta0], betas + 0.5 * (kappas * ((x - mus) ** 2)) / (kappas + 1.0)])

        R, mus, kappas, alphas, betas = R_new, new_mus, new_kappas, new_alphas, new_betas

        cur_erl = float(np.sum(np.arange(len(R)) * R))
        prev_erl = erl[-1] if erl else 0.0
        erl.append(cur_erl)
        # Expected run-length reset relative to growth (prev_erl + 1)
        erl_drops.append(max(0.0, (prev_erl + 1.0) - cur_erl) if t >= 2 else 0.0)
        # Posterior mass on short run length (0 or 1), weighted toward r=0..1 transition
        cp_probs.append(float(R[0] + (0.5 * R[1] if len(R) > 1 else 0.0)))

    # Predict changepoint k in [2 .. T-2] maximizing posterior run-length reset
    valid_range = range(2, max(3, T - 1))
    k_bocpd = max(valid_range, key=lambda idx: erl_drops[idx])
    k_cp0 = max(valid_range, key=lambda idx: cp_probs[idx])
    return {
        "k_bocpd": int(k_bocpd),
        "k_cp0": int(k_cp0),
        "max_cp_prob": float(max(cp_probs[2:]) if len(cp_probs) > 2 else 0.0),
        "max_erl_drop": float(max(erl_drops[2:]) if len(erl_drops) > 2 else 0.0),
        "cp_probs": cp_probs,
        "erl_drops": erl_drops,
    }


# ==============================================================================
# MLX Forward Pass with Streaming Attention Probing & NLL Extraction
# ==============================================================================

def _build_region_matrices(
    L: int,
    sink_end: int,
    ctx_span: Tuple[int, int],
    para_spans: List[Tuple[int, int]],
) -> Tuple[mx.array, mx.array, mx.array]:
    """Build compact index projection matrices for streaming layer-wise attention pooling.

    Returns:
      causal_mask_test: (1, 1, L_test, L) bool mask for queries in [L_test_start .. L-1]
      R_para: (L, 2 + T) float32 region indicator matrix (sink, ctx, p_0..p_{T-1})
      Q_para: (T, L_test) float32 query averaging matrix
    """
    T = len(para_spans)
    L_test_start = para_spans[0][0]
    L_test = L - L_test_start

    # Causal mask only for test query positions [L_test_start .. L-1]
    q_pos = np.arange(L_test_start, L)[:, None]
    k_pos = np.arange(L)[None, :]
    causal_np = (q_pos >= k_pos)[None, None, :, :]
    causal_mask_test = mx.array(causal_np, dtype=mx.bool_)

    # Key region indicator matrix: col 0 = sink, col 1 = ctx, col 2+u = paragraph u
    R_np = np.zeros((L, 2 + T), dtype=np.float32)
    R_np[:sink_end, 0] = 1.0
    cs, ce = ctx_span
    if ce > cs:
        R_np[cs:ce, 1] = 1.0
    for u, (ps, pe) in enumerate(para_spans):
        R_np[ps:pe, 2 + u] = 1.0
    R_para = mx.array(R_np, dtype=mx.float32)

    # Query paragraph pooling matrix: row t averages queries in [s_t - L_test_start, e_t - L_test_start)
    Q_np = np.zeros((T, L_test), dtype=np.float32)
    for t, (ps, pe) in enumerate(para_spans):
        cnt = max(1, pe - ps)
        Q_np[t, (ps - L_test_start) : (pe - L_test_start)] = 1.0 / cnt
    Q_para = mx.array(Q_np, dtype=mx.float32)

    return causal_mask_test, R_para, Q_para


def _compute_nll_from_hidden(
    model,
    h_slice: mx.array,
    target_ids: mx.array,
) -> np.ndarray:
    """Compute exact per-token NLL (nats) from final RMS-normed hidden slice."""
    if model.args.tie_word_embeddings:
        logits = model.model.embed_tokens.as_linear(h_slice)
    else:
        logits = model.lm_head(h_slice)
    nll = nn.losses.cross_entropy(logits.astype(mx.float32), target_ids, reduction="none")
    mx.eval(nll)
    return np.array(nll, dtype=np.float32)


def probe_sequence_mlx(
    model,
    token_ids: List[int],
    para_spans: List[Tuple[int, int]],
    probe_layers: Optional[List[int]] = None,
    sink_end: int = 4,
    ctx_span: Optional[Tuple[int, int]] = None,
    ttt_layers: Optional[Tuple[int, int]] = None,
) -> dict:
    """Run a single MLX forward pass returning per-paragraph bits/token, optional attention
    region statistics on probe_layers, and optional hidden states at ttt_layers (in, out).
    """
    L = len(token_ids)
    L_test_start = para_spans[0][0]
    inputs = mx.array(token_ids, dtype=mx.int32)[None, :]  # (1, L)
    h = model.model.embed_tokens(inputs)

    probe_set = set(probe_layers or [])
    if probe_set:
        assert ctx_span is not None
        causal_mask_test, R_para, Q_para = _build_region_matrices(L, sink_end, ctx_span, para_spans)
    else:
        causal_mask_test = R_para = Q_para = None

    attn_stats: Dict[int, np.ndarray] = {}
    ttt_target_set = set(ttt_layers) if ttt_layers is not None else set()
    h_ttt_map: Dict[int, np.ndarray] = {}

    for l_idx, layer in enumerate(model.model.layers):
        if l_idx in probe_set:
            x_norm = layer.input_layernorm(h)
            sa = layer.self_attn
            q = sa.q_proj(x_norm).reshape(1, L, sa.n_heads, -1).transpose(0, 2, 1, 3)
            k = sa.k_proj(x_norm).reshape(1, L, sa.n_kv_heads, -1).transpose(0, 2, 1, 3)
            v = sa.v_proj(x_norm).reshape(1, L, sa.n_kv_heads, -1).transpose(0, 2, 1, 3)
            q = sa.rope(q)
            k = sa.rope(k)

            # Fast Metal FlashAttention for exact forward trajectory
            out = mx.fast.scaled_dot_product_attention(q, k, v, scale=sa.scale, mask="causal")
            out = out.transpose(0, 2, 1, 3).reshape(1, L, -1)
            h_mid = h + sa.o_proj(out)
            h = h_mid + layer.mlp(layer.post_attention_layernorm(h_mid))

            # Explicit attention only for test query positions, immediately pooled to (n_heads, T, 2+T)
            n_rep = sa.n_heads // sa.n_kv_heads
            q_test = q[:, :, L_test_start:, :]
            k_rep = mx.repeat(k, n_rep, axis=1)
            scores = mx.matmul(q_test, k_rep.transpose(0, 1, 3, 2)) * sa.scale
            scores = mx.where(causal_mask_test, scores, mx.array(-1e9, dtype=scores.dtype))
            weights = mx.softmax(scores.astype(mx.float32), axis=-1)[0]  # (n_heads, L_test, L)
            mass_by_region = mx.matmul(weights, R_para)  # (n_heads, L_test, 2+T)
            para_region_attn = mx.matmul(Q_para, mass_by_region)  # (n_heads, T, 2+T)
            mx.eval(h, para_region_attn)
            attn_stats[l_idx] = np.array(para_region_attn, dtype=np.float32)
        else:
            h = layer(h, mask="causal", cache=None)

        if l_idx in ttt_target_set:
            mx.eval(h)
            h_ttt_map[l_idx] = np.array(h[0].astype(mx.float32), dtype=np.float32)

    h_norm = model.model.norm(h)
    # Only evaluate LM head on positions predicting [L_test_start .. L-1]
    h_pred = h_norm[:, L_test_start - 1 : L - 1, :]
    target_mx = mx.array(token_ids[L_test_start:L], dtype=mx.int32)[None, :]
    nll_test = _compute_nll_from_hidden(model, h_pred, target_mx)[0]  # (L_test,)

    bits_per_para = []
    para_tok_counts = []
    for ps, pe in para_spans:
        seg = nll_test[(ps - L_test_start) : (pe - L_test_start)]
        bits_per_para.append(float(np.mean(seg) / LN2) if len(seg) > 0 else 0.0)
        para_tok_counts.append(int(pe - ps))

    return {
        "bits_per_para": bits_per_para,
        "para_tok_counts": para_tok_counts,
        "attn_stats": attn_stats,
        "h_ttt_map": h_ttt_map,
    }


def compute_prior_bits_packed(
    model,
    header_ids: List[int],
    para_ids_list: List[List[int]],
    max_pack_tokens: int = 1200,
) -> List[float]:
    """Packed single-pass forward computing H_prior(p_t) with exact per-block RoPE & block-diagonal causal mask."""
    L_hdr = len(header_ids)
    head_dim = model.args.hidden_size // model.args.num_attention_heads
    inv_freq = 1.0 / (model.args.rope_theta ** (np.arange(0, head_dim, 2, dtype=np.float32) / head_dim))

    # Split into packed chunks if total packed tokens > max_pack_tokens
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
        cos_np = np.cos(angles)[None, None, :, :]
        sin_np = np.sin(angles)[None, None, :, :]

        h = model.model.embed_tokens(mx.array(flat_ids, dtype=mx.int32)[None, :])
        cos_mx = mx.array(cos_np, dtype=h.dtype)
        sin_mx = mx.array(sin_np, dtype=h.dtype)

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
        for a, b in para_slices:
            bits_prior.append(float(np.mean(nll[a:b]) / LN2) if b > a else 0.0)
    return bits_prior


# ==============================================================================
# Sample Preparation & Per-Sample Probe Execution
# ==============================================================================

def _prepare_aligned_tokens(
    tokenizer,
    ctx_text: str,
    paragraphs: List[str],
    max_total_tokens: int = 1400,
    max_ctx_tokens: int = 620,
) -> dict:
    header_ids = tokenizer.encode("小说正文：\n", add_special_tokens=False)
    sep_ids = tokenizer.encode("\n", add_special_tokens=False)
    if len(sep_ids) == 0:
        sep_ids = [header_ids[-1]]
    elif len(sep_ids) > 1:
        sep_ids = [sep_ids[-1]]

    ctx_ids = tokenizer.encode(ctx_text, add_special_tokens=False)
    para_ids_list = [tokenizer.encode(p, add_special_tokens=False) for p in paragraphs]
    # Ensure non-empty paragraphs
    non_empty_idx = [i for i, p in enumerate(para_ids_list) if len(p) >= 1]
    para_ids_list = [para_ids_list[i] for i in non_empty_idx]

    test_len = sum(len(sep_ids) + len(p) for p in para_ids_list)
    avail_ctx = min(max_ctx_tokens, max(250, max_total_tokens - len(header_ids) - test_len))
    if len(ctx_ids) > avail_ctx:
        # Keep tail of ctx_ids (most recent chapters)
        ctx_ids = ctx_ids[-avail_ctx:]

    # Build book sequence
    book_ids = list(header_ids)
    ctx_start = len(book_ids)
    book_ids.extend(ctx_ids)
    ctx_end = len(book_ids)

    book_para_spans: List[Tuple[int, int]] = []
    for p_ids in para_ids_list:
        book_ids.extend(sep_ids)
        ps = len(book_ids)
        book_ids.extend(p_ids)
        pe = len(book_ids)
        book_para_spans.append((ps, pe))

    # Build noctx sequence (identical para_ids_list!)
    noctx_ids = list(header_ids)
    noctx_para_spans: List[Tuple[int, int]] = []
    for p_ids in para_ids_list:
        noctx_ids.extend(sep_ids)
        ps = len(noctx_ids)
        noctx_ids.extend(p_ids)
        pe = len(noctx_ids)
        noctx_para_spans.append((ps, pe))

    return {
        "header_ids": header_ids,
        "ctx_span": (ctx_start, ctx_end),
        "para_ids_list": para_ids_list,
        "book_ids": book_ids,
        "book_para_spans": book_para_spans,
        "noctx_ids": noctx_ids,
        "noctx_para_spans": noctx_para_spans,
        "sink_end": min(4, len(header_ids)),
    }


def extract_sample_probes(
    model,
    tokenizer,
    sample: dict,
    probe_layers: List[int],
    ttt_layers: Tuple[int, int],
    run_masked: bool = True,
    run_attention: bool = True,
    run_ttt: bool = True,
) -> dict:
    """Run all 4 probe passes for a single sample and return compact scalar/vector metrics."""
    t0 = time.perf_counter()
    hidden_dim = int(model.args.hidden_size)

    raw_tok = _prepare_aligned_tokens(tokenizer, sample["ctx_text"], sample["paragraphs"])

    # 1. Book pass (NLL + Attention Probes + Context Hidden States for TTT)
    book_res = probe_sequence_mlx(
        model,
        token_ids=raw_tok["book_ids"],
        para_spans=raw_tok["book_para_spans"],
        probe_layers=probe_layers if run_attention else None,
        sink_end=raw_tok["sink_end"],
        ctx_span=raw_tok["ctx_span"],
        ttt_layers=ttt_layers if run_ttt else None,
    )

    # 2. No-Context pass (NLL + Test Hidden States for TTT)
    noctx_res = probe_sequence_mlx(
        model,
        token_ids=raw_tok["noctx_ids"],
        para_spans=raw_tok["noctx_para_spans"],
        probe_layers=None,
        ttt_layers=ttt_layers if run_ttt else None,
    )

    # 3. Prior packed pass (H_prior)
    H_prior = compute_prior_bits_packed(model, raw_tok["header_ids"], raw_tok["para_ids_list"])
    H_book = book_res["bits_per_para"]
    H_noctx = noctx_res["bits_per_para"]

    G_total = [hp - hb for hp, hb in zip(H_prior, H_book)]
    G_book = [hn - hb for hn, hb in zip(H_noctx, H_book)]
    G_local = [hp - hn for hp, hn in zip(H_prior, H_noctx)]

    # Paradigm 1: Titans/TTT
    ttt_metrics = None
    l_in, l_out = ttt_layers
    if run_ttt and l_in in book_res["h_ttt_map"] and l_out in book_res["h_ttt_map"]:
        cs, ce = raw_tok["ctx_span"]
        ts = raw_tok["noctx_para_spans"][0][0]
        h_ctx_in = book_res["h_ttt_map"][l_in][cs:ce]
        h_ctx_out = book_res["h_ttt_map"][l_out][cs:ce]
        h_test_in = noctx_res["h_ttt_map"][l_in][ts:]
        h_test_out = noctx_res["h_ttt_map"][l_out][ts:]
        para_ranges_rel = [(ps - ts, pe - ts) for ps, pe in raw_tok["noctx_para_spans"]]
        ttt_metrics = run_ttt_episode(
            h_ctx_in, h_ctx_out, h_test_in, h_test_out,
            para_ranges_rel, hidden_dim=hidden_dim,
        )

    # Paradigm 2: Attention Probe summaries per (layer, head)
    # Store compact per-(layer, head) paragraph-to-region arrays: (n_layers, n_heads, T, 2+T)
    # Wait: across 105 samples, storing full (11, 28, 18, 20) in memory is ~40 MB total,
    # and we reduce per-sample to compact summaries + layer*head scalar scores before saving!
    attn_summary = None
    if run_attention and book_res["attn_stats"]:
        layer_keys = sorted(book_res["attn_stats"].keys())
        # Stack to (n_layers, n_heads, T, 2+T)
        stacked = np.stack([book_res["attn_stats"][l] for l in layer_keys], axis=0)
        T = stacked.shape[2]
        r_sink_per_para = stacked[:, :, :, 0]  # (L_p, H, T)
        r_book_per_para = stacked[:, :, :, 1]  # (L_p, H, T)
        P_para = stacked[:, :, :, 2:]          # (L_p, H, T, T)

        # Inter-paragraph local coherence r_local[t] = sum of attention from para t to {t-1, t-2} (t >= 1)
        r_local_per_para = np.zeros((stacked.shape[0], stacked.shape[1], T), dtype=np.float32)
        r_prefix_per_para = np.zeros((stacked.shape[0], stacked.shape[1], T), dtype=np.float32)
        for t in range(1, T):
            u_lo = max(0, t - 2)
            r_local_per_para[:, :, t] = np.sum(P_para[:, :, t, u_lo:t], axis=-1)
            if t >= 3:
                u_pref = min(3, t - 2)
                r_prefix_per_para[:, :, t] = np.sum(P_para[:, :, t, :u_pref], axis=-1)

        # Layer-head chapter means (L_p, H)
        attn_summary = {
            "layers": layer_keys,
            "r_book_lh": np.mean(r_book_per_para, axis=-1).tolist(),
            "r_sink_lh": np.mean(r_sink_per_para, axis=-1).tolist(),
            "r_local_lh": np.mean(r_local_per_para[:, :, 1:], axis=-1).tolist() if T > 1 else np.zeros((len(layer_keys), stacked.shape[1])).tolist(),
            "r_prefix_lh": np.mean(r_prefix_per_para[:, :, 3:], axis=-1).tolist() if T > 3 else np.zeros((len(layer_keys), stacked.shape[1])).tolist(),
            # Also retain per-paragraph trajectories averaged over layers for quick analysis,
            # AND full (L_p, H, T) / (L_p, H, T, T) in-memory only for head-selection pass!
            "_r_book_lht": r_book_per_para,
            "_r_sink_lht": r_sink_per_para,
            "_r_local_lht": r_local_per_para,
            "_r_prefix_lht": r_prefix_per_para,
            "_P_para_lhtt": P_para,
        }

    elapsed_raw = time.perf_counter() - t0

    # Paradigm 4: Entity-Desensitized Style Gain
    style_metrics = None
    if run_masked:
        mask_tok = _prepare_aligned_tokens(tokenizer, sample["masked_ctx_text"], sample["masked_paragraphs"])
        m_book_res = probe_sequence_mlx(
            model,
            token_ids=mask_tok["book_ids"],
            para_spans=mask_tok["book_para_spans"],
            probe_layers=None,
            ttt_layers=None,
        )
        m_noctx_res = probe_sequence_mlx(
            model,
            token_ids=mask_tok["noctx_ids"],
            para_spans=mask_tok["noctx_para_spans"],
            probe_layers=None,
            ttt_layers=None,
        )
        m_H_prior = compute_prior_bits_packed(model, mask_tok["header_ids"], mask_tok["para_ids_list"])
        m_H_book = m_book_res["bits_per_para"]
        m_H_noctx = m_noctx_res["bits_per_para"]
        G_style = [hp - hb for hp, hb in zip(m_H_prior, m_H_book)]
        G_style_book = [hn - hb for hn, hb in zip(m_H_noctx, m_H_book)]
        style_metrics = {
            "H_prior_masked": m_H_prior,
            "H_book_masked": m_H_book,
            "H_noctx_masked": m_H_noctx,
            "G_style": G_style,
            "G_style_book": G_style_book,
            "mean_G_style": float(np.mean(G_style)),
            "mean_G_style_book": float(np.mean(G_style_book)),
            "head3_G_style": float(np.mean(G_style[:3])),
            "head3_G_style_book": float(np.mean(G_style_book[:3])),
        }

    # Paradigm 3: CUSUM & BOCPD on G_total, G_book, and joint drop
    cusum_total = cusum_detect(np.array(G_total, dtype=np.float64))
    cusum_book = cusum_detect(np.array(G_book, dtype=np.float64))
    bocpd_total = bocpd_detect(np.array(G_total, dtype=np.float64))
    bocpd_book = bocpd_detect(np.array(G_book, dtype=np.float64))
    # Joint changepoint combining step-drop (G_book) + spike-trough (G_total)
    g_joint = np.array(G_book, dtype=np.float64) + 0.35 * np.array(G_total, dtype=np.float64)
    cusum_joint = cusum_detect(g_joint)
    bocpd_joint = bocpd_detect(g_joint)
    min_g_total_k = int(2 + np.argmin(G_total[2:-1])) if len(G_total) >= 5 else 2

    elapsed = time.perf_counter() - t0
    return {
        "sample_id": sample["sample_id"],
        "category": sample["category"],
        "sub_category": sample["sub_category"],
        "label_is_clean": sample["label_is_clean"],
        "book_title": sample["book_title"],
        "genre": sample["genre"],
        "meta": sample["meta"],
        "mask_stats": sample["mask_stats"],
        "elapsed_sec": float(elapsed),
        "elapsed_raw_sec": float(elapsed_raw),
        "n_tokens_book": len(raw_tok["book_ids"]),
        "n_tokens_ctx": raw_tok["ctx_span"][1] - raw_tok["ctx_span"][0],
        "n_paras": len(raw_tok["para_ids_list"]),
        "para_tok_counts": book_res["para_tok_counts"],
        "compression": {
            "H_prior": H_prior,
            "H_book": H_book,
            "H_noctx": H_noctx,
            "G_total": G_total,
            "G_book": G_book,
            "G_local": G_local,
            "mean_G_total": float(np.mean(G_total)),
            "mean_G_book": float(np.mean(G_book)),
            "mean_G_local": float(np.mean(G_local)),
            "p0_G_total": float(G_total[0]),
            "head3_G_total": float(np.mean(G_total[:3])),
            "head3_G_book": float(np.mean(G_book[:3])),
            "tail_half_G_local": float(np.mean(G_local[len(G_local) // 2 :])) if len(G_local) >= 2 else float(G_local[0]),
        },
        "changepoints": {
            "cusum_total": cusum_total,
            "cusum_book": cusum_book,
            "cusum_joint": cusum_joint,
            "bocpd_total": bocpd_total,
            "bocpd_book": bocpd_book,
            "bocpd_joint": bocpd_joint,
            "min_g_total_k": min_g_total_k,
        },
        "ttt": ttt_metrics,
        "style": style_metrics,
        "attn": attn_summary,
    }


# ==============================================================================
# Cross-Validated Head Discovery & Full Evaluation Metrics
# ==============================================================================

def _safe_auc(y_true: List[int], y_score: List[float]) -> float:
    if len(set(y_true)) < 2:
        return float("nan")
    return float(roc_auc_score(y_true, y_score))


def _fisher_auc_matrix(pos_vals: np.ndarray, neg_vals: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
    """Compute per-(L_p, H) ROC-AUC and Fisher d' separating pos (N_pos, L_p, H) vs neg (N_neg, L_p, H)."""
    Lp, H = pos_vals.shape[1], pos_vals.shape[2]
    auc_mat = np.zeros((Lp, H), dtype=np.float64)
    d_mat = np.zeros((Lp, H), dtype=np.float64)
    y = [1] * len(pos_vals) + [0] * len(neg_vals)
    for li in range(Lp):
        for hi in range(H):
            p = pos_vals[:, li, hi]
            n = neg_vals[:, li, hi]
            auc_mat[li, hi] = roc_auc_score(y, np.concatenate([p, n]))
            denom = math.sqrt(0.5 * (float(np.var(p)) + float(np.var(n))) + 1e-12)
            d_mat[li, hi] = (float(np.mean(p)) - float(np.mean(n))) / denom
    return auc_mat, d_mat


def _detect_splice_cross_quadrant(P_para: np.ndarray, r_book: np.ndarray) -> dict:
    """Evaluate cross-quadrant attention drop on T x T paragraph attention matrix P_para (T, T)."""
    T = P_para.shape[0]
    best_k = 2
    best_score = -1e9
    drops = []
    for k in range(2, T - 1):
        # Within-prefix density (u < t < k)
        pref_vals = [P_para[t, u] for t in range(1, k) for u in range(t)]
        # Cross-quadrant density (t >= k, u < k)
        cross_vals = [P_para[t, u] for t in range(k, T) for u in range(k)]
        # Also drop in r_book before vs after k
        rb_drop = float(np.mean(r_book[:k]) - np.mean(r_book[k:]))
        cross_drop = (float(np.mean(pref_vals)) if pref_vals else 0.0) - (float(np.mean(cross_vals)) if cross_vals else 0.0)
        sc = cross_drop + 0.5 * rb_drop
        drops.append((k, sc, cross_drop, rb_drop))
        if sc > best_score:
            best_score = sc
            best_k = k
    return {"k_pred": int(best_k), "cross_quad_drop": float(best_score)}


def evaluate_and_summarize(main_results: List[dict], obs_results: List[dict]) -> dict:
    """Compute all 4 paradigm metrics, 5-fold CV head selection, and summaries."""
    by_cat: Dict[str, List[dict]] = {}
    for r in main_results:
        by_cat.setdefault(r["category"], []).append(r)

    # ------------------------------------------------------------------
    # Paradigm 2: Top-8 World Retrieval Heads & Top-8 Local Coherence Heads
    # ------------------------------------------------------------------
    probe_layers = main_results[0]["attn"]["layers"]
    n_lp = len(probe_layers)
    n_h = len(main_results[0]["attn"]["r_book_lh"][0])

    clean_recs = by_cat["CLEAN_CONTIGUOUS"] + by_cat["CLEAN_POV_CUTAWAY"] + by_cat["CLEAN_FIRST_PERSON"]
    foreign_recs = by_cat["WHOLE_FOREIGN"]
    soup_recs = by_cat["VIP_SOUP"]
    coherent_recs = clean_recs + foreign_recs

    # Build arrays (N, L_p, H)
    rb_clean = np.array([r["attn"]["r_book_lh"] for r in clean_recs])
    rb_foreign = np.array([r["attn"]["r_book_lh"] for r in foreign_recs])
    rb_auc, rb_d = _fisher_auc_matrix(rb_clean, rb_foreign)

    rl_coh = np.array([r["attn"]["r_local_lh"] for r in coherent_recs])
    rl_soup = np.array([r["attn"]["r_local_lh"] for r in soup_recs])
    rl_auc, rl_d = _fisher_auc_matrix(rl_coh, rl_soup)

    rs_soup = np.array([r["attn"]["r_sink_lh"] for r in soup_recs])
    rs_coh = np.array([r["attn"]["r_sink_lh"] for r in coherent_recs])
    rs_auc, rs_d = _fisher_auc_matrix(rs_soup, rs_coh)

    # Select Top-8 heads globally (for interpretability table) AND evaluate via 5-fold CV (zero overfitting!)
    def _top_k_heads(score_mat: np.ndarray, k: int = 8) -> List[Tuple[int, int, float]]:
        flat = [
            (li, hi, float(score_mat[li, hi]))
            for li in range(n_lp)
            for hi in range(n_h)
        ]
        flat.sort(key=lambda x: -x[2])
        return flat[:k]

    # Rank world heads by balanced (AUC + 0.1*d'), requiring non-trivial baseline mass
    world_score_mat = rb_auc + 0.05 * np.clip(rb_d, 0, 5)
    local_score_mat = rl_auc + 0.05 * np.clip(rl_d, 0, 5)
    sink_score_mat = rs_auc + 0.05 * np.clip(rs_d, 0, 5)

    top8_world = _top_k_heads(world_score_mat, 8)
    top8_local = _top_k_heads(local_score_mat, 8)
    top8_sink = _top_k_heads(sink_score_mat, 8)

    # 5-fold book-grouped CV for attention head selection
    all_books = sorted(set(r["book_title"] for r in main_results))
    book_fold = {b: i % 5 for i, b in enumerate(all_books)}

    oof_r_book = {}
    oof_r_local = {}
    oof_r_sink = {}
    oof_r_prefix = {}
    oof_cross_quad = {}

    for fold in range(5):
        tr_clean = [r for r in clean_recs if book_fold[r["book_title"]] != fold]
        tr_for = [r for r in foreign_recs if book_fold[r["book_title"]] != fold]
        tr_coh = [r for r in coherent_recs if book_fold[r["book_title"]] != fold]
        tr_soup = [r for r in soup_recs if book_fold[r["book_title"]] != fold]

        f_rb_auc, f_rb_d = _fisher_auc_matrix(
            np.array([r["attn"]["r_book_lh"] for r in tr_clean]),
            np.array([r["attn"]["r_book_lh"] for r in tr_for]),
        )
        f_rl_auc, f_rl_d = _fisher_auc_matrix(
            np.array([r["attn"]["r_local_lh"] for r in tr_coh]),
            np.array([r["attn"]["r_local_lh"] for r in tr_soup]),
        )
        f_rs_auc, f_rs_d = _fisher_auc_matrix(
            np.array([r["attn"]["r_sink_lh"] for r in tr_soup]),
            np.array([r["attn"]["r_sink_lh"] for r in tr_coh]),
        )

        f_w8 = _top_k_heads(f_rb_auc + 0.05 * np.clip(f_rb_d, 0, 5), 8)
        f_l8 = _top_k_heads(f_rl_auc + 0.05 * np.clip(f_rl_d, 0, 5), 8)
        f_s8 = _top_k_heads(f_rs_auc + 0.05 * np.clip(f_rs_d, 0, 5), 8)

        for r in main_results:
            if book_fold[r["book_title"]] != fold:
                continue
            sid = r["sample_id"]
            rb_arr = np.array(r["attn"]["r_book_lh"])
            rl_arr = np.array(r["attn"]["r_local_lh"])
            rs_arr = np.array(r["attn"]["r_sink_lh"])
            rp_arr = np.array(r["attn"]["r_prefix_lh"])
            oof_r_book[sid] = float(np.mean([rb_arr[li, hi] for li, hi, _ in f_w8]))
            oof_r_local[sid] = float(np.mean([rl_arr[li, hi] for li, hi, _ in f_l8]))
            oof_r_sink[sid] = float(np.mean([rs_arr[li, hi] for li, hi, _ in f_s8]))
            oof_r_prefix[sid] = float(np.mean([rp_arr[li, hi] for li, hi, _ in f_l8]))

            # Cross-quadrant drop using mean of top-8 local + top-8 world heads
            P_lhtt = r["attn"]["_P_para_lhtt"]
            rb_lht = r["attn"]["_r_book_lht"]
            P_mean = np.mean([P_lhtt[li, hi] for li, hi, _ in f_l8], axis=0)
            rb_mean_t = np.mean([rb_lht[li, hi] for li, hi, _ in f_w8], axis=0)
            oof_cross_quad[sid] = _detect_splice_cross_quadrant(P_mean, rb_mean_t)

    # Also compute global top-8 head scores on observational real_pirate_obs (zero-shot using top8 from main!)
    for r in obs_results:
        sid = r["sample_id"]
        rb_arr = np.array(r["attn"]["r_book_lh"])
        rl_arr = np.array(r["attn"]["r_local_lh"])
        rs_arr = np.array(r["attn"]["r_sink_lh"])
        rp_arr = np.array(r["attn"]["r_prefix_lh"])
        oof_r_book[sid] = float(np.mean([rb_arr[li, hi] for li, hi, _ in top8_world]))
        oof_r_local[sid] = float(np.mean([rl_arr[li, hi] for li, hi, _ in top8_local]))
        oof_r_sink[sid] = float(np.mean([rs_arr[li, hi] for li, hi, _ in top8_sink]))
        oof_r_prefix[sid] = float(np.mean([rp_arr[li, hi] for li, hi, _ in top8_local]))

    # Store per-sample scalar attention features back onto result dicts
    for r in main_results + obs_results:
        sid = r["sample_id"]
        r["attn_oof"] = {
            "r_book": oof_r_book[sid],
            "r_local": oof_r_local[sid],
            "r_sink": oof_r_sink[sid],
            "r_prefix": oof_r_prefix[sid],
            "r_local_minus_sink": oof_r_local[sid] - oof_r_sink[sid],
            **(oof_cross_quad.get(sid, {})),
        }
        # Also keep per-paragraph curves averaged over global top-8 heads for plotting before stripping raw arrays
        rb_lht = r["attn"]["_r_book_lht"]
        rl_lht = r["attn"]["_r_local_lht"]
        rs_lht = r["attn"]["_r_sink_lht"]
        r["attn_para_curves"] = {
            "r_book_t": np.mean([rb_lht[li, hi] for li, hi, _ in top8_world], axis=0).tolist(),
            "r_local_t": np.mean([rl_lht[li, hi] for li, hi, _ in top8_local], axis=0).tolist(),
            "r_sink_t": np.mean([rs_lht[li, hi] for li, hi, _ in top8_sink], axis=0).tolist(),
        }
        # Strip heavy temporary underscore arrays before JSON serialization
        for tmp_k in list(r["attn"].keys()):
            if tmp_k.startswith("_"):
                del r["attn"][tmp_k]

    # ------------------------------------------------------------------
    # Aggregate Metrics Across All 4 Paradigms
    # ------------------------------------------------------------------
    pov = by_cat["CLEAN_POV_CUTAWAY"]
    contig = by_cat["CLEAN_CONTIGUOUS"]
    fp10 = by_cat["CLEAN_FIRST_PERSON"]
    w_for = by_cat["WHOLE_FOREIGN"]
    h_spl = by_cat["HALF_SPLICE"]
    v_soup = by_cat["VIP_SOUP"]

    def _pair_auc(pos_list, neg_list, fn) -> float:
        y = [1] * len(pos_list) + [0] * len(neg_list)
        s = [fn(r) for r in pos_list] + [fn(r) for r in neg_list]
        return _safe_auc(y, s)

    metrics = {
        "paradigm1_ttt": {
            "pov_vs_foreign_surprise_auc": _pair_auc(pov, w_for, lambda r: -r["ttt"]["surprise"]),
            "pov_vs_foreign_cos_auc": _pair_auc(pov, w_for, lambda r: r["ttt"]["grad_momentum_cos"]),
            "pov_vs_foreign_ctx_drop_auc": _pair_auc(pov, w_for, lambda r: r["ttt"]["ctx_transfer_drop"]),
            "pov_vs_foreign_1step_next_auc": _pair_auc(pov, w_for, lambda r: r["ttt"]["one_step_drop_next"]),
            "pov_vs_foreign_1step_self_auc": _pair_auc(pov, w_for, lambda r: -r["ttt"]["one_step_drop_self"]),
            "clean_all_vs_foreign_surprise_auc": _pair_auc(clean_recs, w_for, lambda r: -r["ttt"]["surprise"]),
            "clean_all_vs_foreign_cos_auc": _pair_auc(clean_recs, w_for, lambda r: r["ttt"]["grad_momentum_cos"]),
            "clean_all_vs_foreign_ctx_drop_auc": _pair_auc(clean_recs, w_for, lambda r: r["ttt"]["ctx_transfer_drop"]),
            "means_by_cat": {
                cat: {
                    "surprise": float(np.mean([r["ttt"]["surprise"] for r in recs])),
                    "grad_momentum_cos": float(np.mean([r["ttt"]["grad_momentum_cos"] for r in recs])),
                    "ctx_transfer_drop": float(np.mean([r["ttt"]["ctx_transfer_drop"] for r in recs])),
                    "one_step_drop_next": float(np.mean([r["ttt"]["one_step_drop_next"] for r in recs])),
                    "one_step_drop_self": float(np.mean([r["ttt"]["one_step_drop_self"] for r in recs])),
                }
                for cat, recs in by_cat.items()
            },
        },
        "paradigm2_attention": {
            "probe_layers": probe_layers,
            "top8_world_heads": [
                {"layer": probe_layers[li], "head": hi, "auc": float(rb_auc[li, hi]), "d_prime": float(rb_d[li, hi])}
                for li, hi, _ in top8_world
            ],
            "top8_local_heads": [
                {"layer": probe_layers[li], "head": hi, "auc": float(rl_auc[li, hi]), "d_prime": float(rl_d[li, hi])}
                for li, hi, _ in top8_local
            ],
            "top8_sink_heads": [
                {"layer": probe_layers[li], "head": hi, "auc": float(rs_auc[li, hi]), "d_prime": float(rs_d[li, hi])}
                for li, hi, _ in top8_sink
            ],
            "rb_auc_heatmap": rb_auc.tolist(),
            "rl_auc_heatmap": rl_auc.tolist(),
            "rs_auc_heatmap": rs_auc.tolist(),
            # OOF evaluations
            "oof_vip_soup_r_local_auc": _pair_auc(coherent_recs, soup_recs, lambda r: r["attn_oof"]["r_local"]),
            "oof_vip_soup_r_sink_auc": _pair_auc(coherent_recs, soup_recs, lambda r: -r["attn_oof"]["r_sink"]),
            "oof_vip_soup_r_local_minus_sink_auc": _pair_auc(coherent_recs, soup_recs, lambda r: r["attn_oof"]["r_local_minus_sink"]),
            "oof_vip_soup_vs_clean_r_local_auc": _pair_auc(clean_recs, soup_recs, lambda r: r["attn_oof"]["r_local"]),
            "oof_pov_vs_foreign_r_book_auc": _pair_auc(pov, w_for, lambda r: r["attn_oof"]["r_book"]),
            "oof_pov_vs_foreign_r_local_auc": _pair_auc(pov, w_for, lambda r: r["attn_oof"]["r_local"]),
            "oof_clean_all_vs_foreign_r_book_auc": _pair_auc(clean_recs, w_for, lambda r: r["attn_oof"]["r_book"]),
            "oof_half_splice_cross_quad_auc": _pair_auc(clean_recs, h_spl, lambda r: -r["attn_oof"]["cross_quad_drop"]),
            "oof_half_splice_cut_mae": float(np.mean([abs(r["attn_oof"]["k_pred"] - r["meta"]["k_star"]) for r in h_spl])),
            "oof_half_splice_cut_acc_tol1": float(np.mean([abs(r["attn_oof"]["k_pred"] - r["meta"]["k_star"]) <= 1 for r in h_spl])),
            "oof_half_splice_cut_acc_tol2": float(np.mean([abs(r["attn_oof"]["k_pred"] - r["meta"]["k_star"]) <= 2 for r in h_spl])),
        },
        "paradigm3_compression": {
            "pov_vs_foreign_G_total_mean_auc": _pair_auc(pov, w_for, lambda r: r["compression"]["mean_G_total"]),
            "pov_vs_foreign_G_book_mean_auc": _pair_auc(pov, w_for, lambda r: r["compression"]["mean_G_book"]),
            "pov_vs_foreign_G_total_p0_auc": _pair_auc(pov, w_for, lambda r: r["compression"]["p0_G_total"]),
            "pov_vs_foreign_G_book_head3_auc": _pair_auc(pov, w_for, lambda r: r["compression"]["head3_G_book"]),
            "first_person_vs_foreign_G_total_mean_auc": _pair_auc(fp10, w_for, lambda r: r["compression"]["mean_G_total"]),
            "first_person_vs_foreign_G_book_mean_auc": _pair_auc(fp10, w_for, lambda r: r["compression"]["mean_G_book"]),
            "first_person_vs_foreign_G_total_p0_auc": _pair_auc(fp10, w_for, lambda r: r["compression"]["p0_G_total"]),
            "contig_vs_foreign_G_book_mean_auc": _pair_auc(contig, w_for, lambda r: r["compression"]["mean_G_book"]),
            "clean_all_vs_foreign_G_total_mean_auc": _pair_auc(clean_recs, w_for, lambda r: r["compression"]["mean_G_total"]),
            "clean_all_vs_foreign_G_book_mean_auc": _pair_auc(clean_recs, w_for, lambda r: r["compression"]["mean_G_book"]),
            "vip_soup_vs_coherent_G_local_auc": _pair_auc(coherent_recs, soup_recs, lambda r: r["compression"]["mean_G_local"]),
            "vip_soup_vs_coherent_G_local_tail_auc": _pair_auc(coherent_recs, soup_recs, lambda r: r["compression"]["tail_half_G_local"]),
            "vip_soup_vs_clean_G_total_auc": _pair_auc(clean_recs, soup_recs, lambda r: r["compression"]["mean_G_total"]),
            # Changepoint detection & localization on HALF_SPLICE
            "half_splice_cusum_book_detect_auc": _pair_auc(h_spl, clean_recs, lambda r: r["changepoints"]["cusum_book"]["online_max"]),
            "half_splice_cusum_total_detect_auc": _pair_auc(h_spl, clean_recs, lambda r: r["changepoints"]["cusum_total"]["online_max"]),
            "half_splice_cusum_joint_detect_auc": _pair_auc(h_spl, clean_recs, lambda r: r["changepoints"]["cusum_joint"]["online_max"]),
            "half_splice_bocpd_book_detect_auc": _pair_auc(h_spl, clean_recs, lambda r: r["changepoints"]["bocpd_book"]["max_erl_drop"]),
            "half_splice_bocpd_joint_detect_auc": _pair_auc(h_spl, clean_recs, lambda r: r["changepoints"]["bocpd_joint"]["max_erl_drop"]),
            "half_splice_cusum_book_online_mae": float(np.mean([abs(r["changepoints"]["cusum_book"]["k_online"] - r["meta"]["k_star"]) for r in h_spl])),
            "half_splice_cusum_book_offline_mae": float(np.mean([abs(r["changepoints"]["cusum_book"]["k_offline"] - r["meta"]["k_star"]) for r in h_spl])),
            "half_splice_cusum_total_offline_mae": float(np.mean([abs(r["changepoints"]["cusum_total"]["k_offline"] - r["meta"]["k_star"]) for r in h_spl])),
            "half_splice_cusum_joint_offline_mae": float(np.mean([abs(r["changepoints"]["cusum_joint"]["k_offline"] - r["meta"]["k_star"]) for r in h_spl])),
            "half_splice_bocpd_book_mae": float(np.mean([abs(r["changepoints"]["bocpd_book"]["k_bocpd"] - r["meta"]["k_star"]) for r in h_spl])),
            "half_splice_bocpd_total_mae": float(np.mean([abs(r["changepoints"]["bocpd_total"]["k_bocpd"] - r["meta"]["k_star"]) for r in h_spl])),
            "half_splice_bocpd_joint_mae": float(np.mean([abs(r["changepoints"]["bocpd_joint"]["k_bocpd"] - r["meta"]["k_star"]) for r in h_spl])),
            "half_splice_min_g_total_mae": float(np.mean([abs(r["changepoints"]["min_g_total_k"] - r["meta"]["k_star"]) for r in h_spl])),
            "half_splice_cusum_book_offline_tol1": float(np.mean([abs(r["changepoints"]["cusum_book"]["k_offline"] - r["meta"]["k_star"]) <= 1 for r in h_spl])),
            "half_splice_cusum_joint_offline_tol1": float(np.mean([abs(r["changepoints"]["cusum_joint"]["k_offline"] - r["meta"]["k_star"]) <= 1 for r in h_spl])),
            "half_splice_bocpd_book_tol1": float(np.mean([abs(r["changepoints"]["bocpd_book"]["k_bocpd"] - r["meta"]["k_star"]) <= 1 for r in h_spl])),
            "half_splice_bocpd_joint_tol1": float(np.mean([abs(r["changepoints"]["bocpd_joint"]["k_bocpd"] - r["meta"]["k_star"]) <= 1 for r in h_spl])),
            "means_by_cat": {
                cat: {
                    "G_total": float(np.mean([r["compression"]["mean_G_total"] for r in recs])),
                    "G_book": float(np.mean([r["compression"]["mean_G_book"] for r in recs])),
                    "G_local": float(np.mean([r["compression"]["mean_G_local"] for r in recs])),
                    "p0_G_total": float(np.mean([r["compression"]["p0_G_total"] for r in recs])),
                }
                for cat, recs in by_cat.items()
            },
        },
        "paradigm4_style_masked": {
            "pov_vs_foreign_G_style_mean_auc": _pair_auc(pov, w_for, lambda r: r["style"]["mean_G_style"]),
            "pov_vs_foreign_G_style_book_mean_auc": _pair_auc(pov, w_for, lambda r: r["style"]["mean_G_style_book"]),
            "pov_vs_foreign_G_style_head3_auc": _pair_auc(pov, w_for, lambda r: r["style"]["head3_G_style"]),
            "pov_vs_foreign_G_style_book_head3_auc": _pair_auc(pov, w_for, lambda r: r["style"]["head3_G_style_book"]),
            "first_person_vs_foreign_G_style_book_auc": _pair_auc(fp10, w_for, lambda r: r["style"]["mean_G_style_book"]),
            "clean_all_vs_foreign_G_style_mean_auc": _pair_auc(clean_recs, w_for, lambda r: r["style"]["mean_G_style"]),
            "clean_all_vs_foreign_G_style_book_auc": _pair_auc(clean_recs, w_for, lambda r: r["style"]["mean_G_style_book"]),
            "means_by_cat": {
                cat: {
                    "G_style": float(np.mean([r["style"]["mean_G_style"] for r in recs])),
                    "G_style_book": float(np.mean([r["style"]["mean_G_style_book"] for r in recs])),
                }
                for cat, recs in by_cat.items()
                if all(r.get("style") is not None for r in recs)
            },
        },
        "timing": {
            "n_samples": len(main_results),
            "mean_sec_per_sample": float(np.mean([r["elapsed_sec"] for r in main_results])),
            "mean_raw_sec_per_sample": float(np.mean([r["elapsed_raw_sec"] for r in main_results])),
            "median_raw_sec_per_sample": float(np.median([r["elapsed_raw_sec"] for r in main_results])),
            "total_sec": float(np.sum([r["elapsed_sec"] for r in main_results])),
            "mean_tokens_book": float(np.mean([r["n_tokens_book"] for r in main_results])),
        },
    }

    # Segregated Observational Check on real_pirate_samples.json
    if obs_results:
        obs_soup = [r for r in obs_results if r["category"] == "REAL_VIP_SOUP"]
        obs_ctrl = [r for r in obs_results if r["category"] == "REAL_CLEAN_CONTROL"]
        metrics["real_pirate_observational"] = {
            "n_soup": len(obs_soup),
            "n_ctrl": len(obs_ctrl),
            "obs_G_local_auc": _pair_auc(obs_ctrl, obs_soup, lambda r: r["compression"]["mean_G_local"]),
            "obs_G_local_tail_auc": _pair_auc(obs_ctrl, obs_soup, lambda r: r["compression"]["tail_half_G_local"]),
            "obs_G_total_auc": _pair_auc(obs_ctrl, obs_soup, lambda r: r["compression"]["mean_G_total"]),
            "obs_G_book_auc": _pair_auc(obs_ctrl, obs_soup, lambda r: r["compression"]["mean_G_book"]),
            "obs_r_local_auc": _pair_auc(obs_ctrl, obs_soup, lambda r: r["attn_oof"]["r_local"]),
            "obs_r_sink_auc": _pair_auc(obs_ctrl, obs_soup, lambda r: -r["attn_oof"]["r_sink"]),
            "obs_r_local_minus_sink_auc": _pair_auc(obs_ctrl, obs_soup, lambda r: r["attn_oof"]["r_local_minus_sink"]),
            "obs_r_book_auc": _pair_auc(obs_ctrl, obs_soup, lambda r: r["attn_oof"]["r_book"]),
            "obs_soup_means": {
                "G_total": float(np.mean([r["compression"]["mean_G_total"] for r in obs_soup])),
                "G_book": float(np.mean([r["compression"]["mean_G_book"] for r in obs_soup])),
                "G_local": float(np.mean([r["compression"]["mean_G_local"] for r in obs_soup])),
                "r_local": float(np.mean([r["attn_oof"]["r_local"] for r in obs_soup])),
                "r_sink": float(np.mean([r["attn_oof"]["r_sink"] for r in obs_soup])),
                "r_book": float(np.mean([r["attn_oof"]["r_book"] for r in obs_soup])),
            },
            "obs_ctrl_means": {
                "G_total": float(np.mean([r["compression"]["mean_G_total"] for r in obs_ctrl])),
                "G_book": float(np.mean([r["compression"]["mean_G_book"] for r in obs_ctrl])),
                "G_local": float(np.mean([r["compression"]["mean_G_local"] for r in obs_ctrl])),
                "r_local": float(np.mean([r["attn_oof"]["r_local"] for r in obs_ctrl])),
                "r_sink": float(np.mean([r["attn_oof"]["r_sink"] for r in obs_ctrl])),
                "r_book": float(np.mean([r["attn_oof"]["r_book"] for r in obs_ctrl])),
            },
        }
    return metrics


def run_benchmark(args):
    ready, info = check_local_model_ready(args.model_id)
    if not ready:
        print(f"[NOT READY] Model {args.model_id} is not fully cached locally: {info}")
        raise SystemExit(2)

    print(f"[READY] Loading local model {args.model_id} from {info}")
    t_load0 = time.perf_counter()
    model, tokenizer = mlx_lm_load(info)
    t_load = time.perf_counter() - t_load0
    print(f"Loaded in {t_load:.2f}s | layers={model.args.num_hidden_layers}, hidden={model.args.hidden_size}, heads={model.args.num_attention_heads}, kv_heads={model.args.num_key_value_heads}")

    # Scale probe layers & ttt layer pair gracefully for 3B vs 7B
    n_layers = int(model.args.num_hidden_layers)
    if n_layers == 28:
        probe_layers = list(range(14, 25))  # layers 14..24 inclusive
        ttt_layers = (14, 24)
    else:
        lo = n_layers // 2
        hi = min(n_layers - 2, int(n_layers * 0.88))
        probe_layers = list(range(lo, hi + 1))
        ttt_layers = (lo, hi)

    with open(args.dataset, "r", encoding="utf-8") as f:
        ds = json.load(f)

    samples = ds["samples"]
    obs_samples = ds["real_pirate_obs"] if args.include_obs else []

    if args.max_samples > 0:
        # Stratified subset for quick timing/pilot checks
        by_cat = {}
        for s in samples:
            by_cat.setdefault(s["category"], []).append(s)
        picked = []
        idx = 0
        while len(picked) < args.max_samples and any(idx < len(v) for v in by_cat.values()):
            for k in sorted(by_cat.keys()):
                if idx < len(by_cat[k]) and len(picked) < args.max_samples:
                    picked.append(by_cat[k][idx])
            idx += 1
        samples = picked

    print(f"Running probes on {len(samples)} main samples (+ {len(obs_samples)} observational) | probe_layers={probe_layers} ttt_layers={ttt_layers}", flush=True)

    masked_cats = {"CLEAN_CONTIGUOUS", "CLEAN_POV_CUTAWAY", "CLEAN_FIRST_PERSON", "WHOLE_FOREIGN"} if not args.masked_all else {s["category"] for s in samples}

    # Warmup 1 pass to compile Metal kernels before timing stats
    _ = extract_sample_probes(
        model, tokenizer, samples[0],
        probe_layers=probe_layers,
        ttt_layers=ttt_layers,
        run_masked=(not args.skip_masked) and (samples[0]["category"] in masked_cats),
    )
    mx.clear_cache()

    main_results = []
    for i, s in enumerate(samples):
        do_masked = (not args.skip_masked) and (s["category"] in masked_cats)
        res = extract_sample_probes(
            model, tokenizer, s,
            probe_layers=probe_layers,
            ttt_layers=ttt_layers,
            run_masked=do_masked,
        )
        main_results.append(res)
        if (i + 1) % 5 == 0 or i + 1 == len(samples):
            avg_s = np.mean([r["elapsed_sec"] for r in main_results])
            print(f"  [Main {i+1:3d}/{len(samples)}] last={s['sample_id']} ({res['elapsed_sec']:.2f}s) | running_avg={avg_s:.2f}s/sample", flush=True)
        if (i + 1) % 15 == 0:
            mx.clear_cache()
            gc.collect()

    if args.include_obs and obs_samples:
        ckpt_path = args.out + ".main_ckpt.json"
        with open(ckpt_path, "w", encoding="utf-8") as f:
            json.dump({"main_results": [
                {**r, "attn": {k: v for k, v in r["attn"].items() if not k.startswith("_")}} if r.get("attn") else r
                for r in main_results
            ]}, f, ensure_ascii=False)
        print(f"  Saved intermediate main checkpoint to {ckpt_path}", flush=True)

    obs_results = []
    for i, s in enumerate(obs_samples):
        res = extract_sample_probes(
            model, tokenizer, s,
            probe_layers=probe_layers,
            ttt_layers=ttt_layers,
            run_masked=False,  # Observational check focuses on compression + attention probes
        )
        obs_results.append(res)
        if (i + 1) % 5 == 0 or i + 1 == len(obs_samples):
            print(f"  [Obs  {i+1:3d}/{len(obs_samples)}] last={s['sample_id']} ({res['elapsed_sec']:.2f}s)", flush=True)

    summary = None
    if len(main_results) >= 60 and not args.timing_only:
        summary = evaluate_and_summarize(main_results, obs_results)
    else:
        # Strip raw temporary underscore arrays if partial timing run
        for r in main_results + obs_results:
            if r.get("attn"):
                for k in list(r["attn"].keys()):
                    if k.startswith("_"):
                        del r["attn"][k]
        summary = {
            "timing": {
                "n_samples": len(main_results),
                "mean_sec_per_sample": float(np.mean([r["elapsed_sec"] for r in main_results])),
                "mean_raw_sec_per_sample": float(np.mean([r["elapsed_raw_sec"] for r in main_results])),
                "median_raw_sec_per_sample": float(np.median([r["elapsed_raw_sec"] for r in main_results])),
                "total_sec": float(np.sum([r["elapsed_sec"] for r in main_results])),
                "mean_tokens_book": float(np.mean([r["n_tokens_book"] for r in main_results])),
            }
        }

    out_payload = {
        "model_id": args.model_id,
        "load_sec": float(t_load),
        "probe_layers": probe_layers,
        "ttt_layers": list(ttt_layers),
        "summary": summary,
        "main_results": main_results,
        "obs_results": obs_results,
    }
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(out_payload, f, ensure_ascii=False, indent=2)
    print(f"Saved probe results to {args.out}")
    print(json.dumps(summary, ensure_ascii=False, indent=2)[:4000])


def main():
    parser = argparse.ArgumentParser(description="Run V9 mechanistic probes on local Qwen MLX model.")
    parser.add_argument("--check-only", action="store_true", help="Only check local HF cache readiness (local_files_only=True)")
    parser.add_argument("--model-id", default=MODEL_7B_ID)
    parser.add_argument("--dataset", default=DEFAULT_DATASET_PATH)
    parser.add_argument("--out", default=DEFAULT_OUT_PATH)
    parser.add_argument("--max-samples", type=int, default=0, help="0 = all samples")
    parser.add_argument("--include-obs", action="store_true", help="Run segregated real_pirate_samples observational check")
    parser.add_argument("--skip-masked", action="store_true")
    parser.add_argument("--masked-all", action="store_true", help="Also run entity masking on HALF_SPLICE and VIP_SOUP")
    parser.add_argument("--timing-only", action="store_true")
    args = parser.parse_args()

    if args.check_only:
        for mid in (MODEL_7B_ID, MODEL_3B_ID):
            ok, msg = check_local_model_ready(mid)
            print(f"{mid}: ready={ok} | {msg}")
        return

    run_benchmark(args)


if __name__ == "__main__":
    main()
