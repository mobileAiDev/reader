"""NovelGuardNet student architecture built on RoFormerV2-Chinese-Char-Small.

Implements:
- Pretrained 6-layer bias-free RoFormerV2 backbone with parameter-free RMSNorm.
- Pure real-arithmetic NTK-RoPE (base=100000.0, max_pos=4096) for text tokens, with
  25 unrotated prefix memory tokens ([SINK], 8 style memory slots, 16 plot memory slots).
- Float32-safe RMSNorm and attention softmax (safe under MPS/CUDA fp16 autocast).
- Inside-forward mechanistic attention probe extraction on layers 3, 4, 5 -> [B, P, 108]
  with zero L x L matrices emitted from forward().
- Four ONNX-compatible inference heads + optional training-only adversarial GRL heads
  via ``forward_train()``.
"""

from __future__ import annotations

import math
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import torch
import torch.nn as nn
import torch.nn.functional as F

DEFAULT_PRETRAINED_BIN = Path(
    "/Users/macbook/.cache/huggingface/hub/"
    "models--junnyu--roformer_v2_chinese_char_small/snapshots/"
    "da2234d6aef756525bb9622d2e9be18c1f4b2130/pytorch_model.bin"
)
DEFAULT_PRETRAINED_BASE_BIN = Path(
    "/Users/macbook/.cache/huggingface/hub/"
    "models--junnyu--roformer_v2_chinese_char_base/snapshots/"
    "27c46a7c48fd720fac0a9a4318323ffeaa303588/pytorch_model.bin"
)

ONNX_INPUT_NAMES: Tuple[str, ...] = (
    "input_ids",
    "attention_mask",
    "segment_ids",
    "para_positions",
    "para_mask",
    "mem_style_in",
    "mem_plot_in",
)

ONNX_OUTPUT_NAMES: Tuple[str, ...] = (
    "style_vec",
    "style_match",
    "para_contam_logits",
    "para_gain_pred",
    "para_probe_summary",
    "chapter_logits",
    "soup_logit",
    "cut_logits",
    "mem_style_next",
    "mem_plot_next",
    "ttt_embed",
)


@dataclass(frozen=True)
class NovelGuardConfig:
    vocab_size: int = 12000
    hidden_size: int = 384
    mem_dim: int = 384
    num_hidden_layers: int = 6
    num_attention_heads: int = 6
    intermediate_size: int = 1536
    type_vocab_size: int = 2
    layer_norm_eps: float = 1e-12
    rope_base: float = 100000.0
    max_pos: int = 4096
    num_style_mem: int = 8
    num_plot_mem: int = 16
    probe_layers: Tuple[int, ...] = (3, 4, 5)
    num_probe_regions: int = 6
    head_hidden_size: int = 192
    style_dim: int = 128
    num_chapter_classes: int = 5
    num_adv_books: int = 200
    num_adv_genres: int = 16

    @property
    def prefix_len(self) -> int:
        return 1 + self.num_style_mem + self.num_plot_mem

    @property
    def head_dim(self) -> int:
        return self.hidden_size // self.num_attention_heads

    @property
    def probe_dim(self) -> int:
        return len(self.probe_layers) * self.num_attention_heads * self.num_probe_regions


def rms_norm(x: torch.Tensor, eps: float = 1e-12) -> torch.Tensor:
    """Parameter-free RMSNorm computed in float32 for fp16/MPS autocast safety."""
    x_f32 = x.float()
    inv_rms = torch.rsqrt(x_f32.pow(2).mean(dim=-1, keepdim=True) + eps)
    return (x_f32 * inv_rms).to(x.dtype)


def rotate_half(x: torch.Tensor) -> torch.Tensor:
    """Exact RoFormer pairing [-x1, x0, -x3, x2, ...] using pure real ops."""
    b, h, l, d = x.shape
    x_pair = x.reshape(b, h, l, d // 2, 2)
    return torch.stack((-x_pair[..., 1], x_pair[..., 0]), dim=-1).reshape(b, h, l, d)


class _GradientReversalFn(torch.autograd.Function):
    @staticmethod
    def forward(ctx, x: torch.Tensor, lambd: float) -> torch.Tensor:
        ctx.lambd = lambd
        return x.view_as(x)

    @staticmethod
    def backward(ctx, grad_output: torch.Tensor):
        return -ctx.lambd * grad_output, None


def grad_reverse(x: torch.Tensor, lambd: float = 1.0) -> torch.Tensor:
    """Apply gradient reversal for adversarial domain/book invariance training."""
    return _GradientReversalFn.apply(x, lambd)


def _q_chunked_attention_loop(
    q: torch.Tensor,
    k: torch.Tensor,
    v: torch.Tensor,
    attn_bias: torch.Tensor,
    scale: float,
    chunk_size: int = 512,
) -> torch.Tensor:
    l_tot = q.shape[2]
    kt = k.transpose(-1, -2)
    chunks: List[torch.Tensor] = []
    start = 0
    while start < l_tot:
        end = min(start + chunk_size, l_tot)
        q_blk = q[:, :, start:end, :]
        scores = torch.matmul(q_blk, kt).float() * scale + attn_bias
        probs = F.softmax(scores, dim=-1)
        chunks.append(torch.matmul(probs.to(v.dtype), v))
        start = end
    return torch.cat(chunks, dim=2)


_SCRIPTED_Q_CHUNKED_ATTENTION = None


def _attention_with_q_chunks(
    q: torch.Tensor,
    k: torch.Tensor,
    v: torch.Tensor,
    attn_bias: torch.Tensor,
    scale: float,
    chunk_size: int = 512,
) -> torch.Tensor:
    """Compute exact scaled dot-product attention in bounded query chunks."""
    global _SCRIPTED_Q_CHUNKED_ATTENTION
    if torch.onnx.is_in_onnx_export():
        if hasattr(torch.jit, "script"):
            if _SCRIPTED_Q_CHUNKED_ATTENTION is None:
                _SCRIPTED_Q_CHUNKED_ATTENTION = torch.jit.script(_q_chunked_attention_loop)
            return _SCRIPTED_Q_CHUNKED_ATTENTION(q, k, v, attn_bias, scale, chunk_size)
        scores = torch.matmul(q, k.transpose(-1, -2)).float() * scale + attn_bias
        probs = F.softmax(scores, dim=-1)
        return torch.matmul(probs.to(v.dtype), v)
    if q.shape[2] <= chunk_size:
        scores = torch.matmul(q, k.transpose(-1, -2)).float() * scale + attn_bias
        probs = F.softmax(scores, dim=-1)
        return torch.matmul(probs.to(v.dtype), v)
    return _q_chunked_attention_loop(q, k, v, attn_bias, scale, chunk_size)


class RoFormerV2Layer(nn.Module):
    """Single bias-free RoFormerV2 encoder block with parameter-free RMSNorm."""

    def __init__(self, config: NovelGuardConfig) -> None:
        super().__init__()
        h = config.hidden_size
        self.num_heads = config.num_attention_heads
        self.head_dim = config.head_dim
        self.eps = config.layer_norm_eps
        self.scale = 1.0 / math.sqrt(self.head_dim)
        self.attn_chunk_size = 512

        self.query = nn.Linear(h, h, bias=False)
        self.key = nn.Linear(h, h, bias=False)
        self.value = nn.Linear(h, h, bias=False)
        self.attn_output_dense = nn.Linear(h, h, bias=False)
        self.intermediate_dense = nn.Linear(h, config.intermediate_size, bias=False)
        self.output_dense = nn.Linear(config.intermediate_size, h, bias=False)

    def forward(
        self,
        hidden_states: torch.Tensor,
        cos_pos: torch.Tensor,
        sin_pos: torch.Tensor,
        attn_bias: torch.Tensor,
        para_q_idx: Optional[torch.Tensor] = None,
    ) -> Tuple[torch.Tensor, Optional[torch.Tensor]]:
        b, l_tot, _ = hidden_states.shape
        q = self.query(hidden_states).view(b, l_tot, self.num_heads, self.head_dim).transpose(1, 2)
        k = self.key(hidden_states).view(b, l_tot, self.num_heads, self.head_dim).transpose(1, 2)
        v = self.value(hidden_states).view(b, l_tot, self.num_heads, self.head_dim).transpose(1, 2)

        q = q * cos_pos + rotate_half(q) * sin_pos
        k = k * cos_pos + rotate_half(k) * sin_pos

        ctx = _attention_with_q_chunks(q, k, v, attn_bias, self.scale, self.attn_chunk_size)
        ctx = ctx.transpose(1, 2).contiguous().view(b, l_tot, self.num_heads * self.head_dim)

        para_probs: Optional[torch.Tensor] = None
        if para_q_idx is not None:
            p = para_q_idx.shape[1]
            q_idx = para_q_idx[:, None, :, None].expand(b, self.num_heads, p, self.head_dim)
            q_para = torch.gather(q, dim=2, index=q_idx)
            para_scores = torch.matmul(q_para, k.transpose(-1, -2)).float() * self.scale
            if not torch.onnx.is_in_onnx_export() and attn_bias.shape[2] != 1:
                bias_idx = para_q_idx[:, None, :, None].expand(b, attn_bias.shape[1], p, l_tot)
                para_scores = para_scores + torch.gather(attn_bias, dim=2, index=bias_idx)
            else:
                para_scores = para_scores + attn_bias
            para_probs = F.softmax(para_scores, dim=-1)

        attn_out = rms_norm(self.attn_output_dense(ctx) + hidden_states, self.eps)

        ff_hidden = F.relu(self.intermediate_dense(attn_out))
        layer_out = rms_norm(self.output_dense(ff_hidden) + attn_out, self.eps)

        return layer_out, para_probs


class GatedMemoryUpdate(nn.Module):
    """GRU-style gated residual update shared in structure across style/plot slots."""

    def __init__(self, hidden_size: int) -> None:
        super().__init__()
        self.gate_z = nn.Linear(hidden_size * 2, hidden_size)
        self.gate_r = nn.Linear(hidden_size * 2, hidden_size)
        self.cand_h = nn.Linear(hidden_size * 2, hidden_size)

    def forward(self, mem_in: torch.Tensor, mem_out: torch.Tensor) -> torch.Tensor:
        joined = torch.cat((mem_in, mem_out), dim=-1)
        z = torch.sigmoid(self.gate_z(joined))
        r = torch.sigmoid(self.gate_r(joined))
        cand = torch.tanh(self.cand_h(torch.cat((r * mem_in, mem_out), dim=-1)))
        return (1.0 - z) * mem_in + z * cand


class NovelGuardNet(nn.Module):
    """Multi-head long-context novel quality, contamination, cut, and memory network."""

    def __init__(
        self,
        config: Optional[NovelGuardConfig] = None,
        pretrained_bin: Optional[str | Path] = None,
    ) -> None:
        super().__init__()
        self.config = config or NovelGuardConfig()
        c = self.config
        self.eps = c.layer_norm_eps
        self.prefix_len = c.prefix_len
        self.num_heads = c.num_attention_heads
        self.probe_layers = set(c.probe_layers)

        # Pretrained RoFormerV2 backbone weights (38 tensors total).
        self.word_embeddings = nn.Embedding(c.vocab_size, c.hidden_size, padding_idx=0)
        self.token_type_embeddings = nn.Embedding(c.type_vocab_size, c.hidden_size)
        self.layers = nn.ModuleList([RoFormerV2Layer(c) for _ in range(c.num_hidden_layers)])

        # Learned segment & prefix parameters (0=pad, 1=prev, 2=current, 3=next).
        self.segment_embeddings = nn.Embedding(4, c.hidden_size)
        nn.init.zeros_(self.segment_embeddings.weight)

        self.sink_embed = nn.Parameter(torch.randn(1, 1, c.hidden_size) * 0.02)
        self.prefix_slot_embed = nn.Parameter(
            torch.randn(1, c.num_style_mem + c.num_plot_mem, c.hidden_size) * 0.02
        )
        self.mem_in_proj: nn.Module = (
            nn.Identity()
            if c.mem_dim == c.hidden_size
            else nn.Linear(c.mem_dim, c.hidden_size, bias=False)
        )
        self.mem_style_down: nn.Module = (
            nn.Identity()
            if c.mem_dim == c.hidden_size
            else nn.Linear(c.hidden_size, c.mem_dim, bias=False)
        )
        self.mem_plot_down: nn.Module = (
            nn.Identity()
            if c.mem_dim == c.hidden_size
            else nn.Linear(c.hidden_size, c.mem_dim, bias=False)
        )
        self.plot_salience_scorer = nn.Linear(c.hidden_size, 1)

        # Precomputed NTK-RoPE buffers (pure real float32) for positions 0..max_pos-1.
        pos = torch.arange(c.max_pos, dtype=torch.float32)[:, None]
        idx = torch.arange(0, c.head_dim, 2, dtype=torch.float32)[None, :]
        inv_freq = 1.0 / (c.rope_base ** (idx / c.head_dim))
        angles = pos * inv_freq
        self.register_buffer(
            "cos_cache",
            torch.cos(angles).repeat_interleave(2, dim=-1)[None, None, :, :],
            persistent=False,
        )
        self.register_buffer(
            "sin_cache",
            torch.sin(angles).repeat_interleave(2, dim=-1)[None, None, :, :],
            persistent=False,
        )
        self.register_buffer(
            "prefix_cos",
            torch.ones(1, 1, c.prefix_len, c.head_dim, dtype=torch.float32),
            persistent=False,
        )
        self.register_buffer(
            "prefix_sin",
            torch.zeros(1, 1, c.prefix_len, c.head_dim, dtype=torch.float32),
            persistent=False,
        )

        # Constant [25, 6] region indicator for prefix positions 0..24.
        prefix_region = torch.zeros(c.prefix_len, c.num_probe_regions, dtype=torch.float32)
        prefix_region[0, 0] = 1.0  # r_sink: pos 0
        prefix_region[1 : 1 + c.num_style_mem, 1] = 1.0  # r_style: pos 1..8
        prefix_region[1 + c.num_style_mem :, 2] = 1.0  # r_plot: pos 9..24
        self.register_buffer("prefix_region", prefix_region, persistent=False)

        # Head 1: Style representation + style consistency match + training-only GRL heads.
        self.style_norm = nn.LayerNorm(c.hidden_size)
        self.style_proj = nn.Linear(c.hidden_size, c.style_dim)
        self.style_mem_proj = nn.Linear(c.mem_dim, c.style_dim)
        self.style_match_alpha = nn.Parameter(torch.tensor(4.0, dtype=torch.float32))
        self.style_mem_norm = nn.LayerNorm(c.mem_dim)
        self.para_plot_proj = nn.Linear(c.hidden_size, c.style_dim)
        self.para_style_proj = nn.Linear(c.hidden_size, c.style_dim)
        self.slot_plot_norm = nn.LayerNorm(c.mem_dim)
        self.slot_plot_proj = nn.Linear(c.mem_dim, c.style_dim)
        self.style_match_mlp = nn.Sequential(
            nn.Linear(c.style_dim * 3, 64),
            nn.ReLU(),
            nn.Linear(64, 1),
        )
        self.book_adv_head = nn.Linear(c.style_dim, c.num_adv_books)
        self.genre_adv_head = nn.Linear(c.style_dim, c.num_adv_genres)

        # Head 2: Per-paragraph & chapter anomaly / contamination / gain / soup detector.
        in_dim = c.hidden_size + c.probe_dim + 6  # 384 + 108 + 6 = 498
        hh = c.head_hidden_size  # 192
        self.head2_in_proj = nn.Linear(in_dim, hh)
        self.head2_in_norm = nn.LayerNorm(hh)
        self.head2_conv1 = nn.Conv1d(hh, hh, kernel_size=3, padding=1)
        self.head2_norm1 = nn.LayerNorm(hh)
        self.head2_conv2 = nn.Conv1d(hh, hh, kernel_size=5, padding=2)
        self.head2_norm2 = nn.LayerNorm(hh)

        self.para_contam_head = nn.Linear(hh, 1)
        self.mem_para_head = nn.Sequential(
            nn.Linear(6, 16),
            nn.ReLU(),
            nn.Linear(16, 1),
        )
        self.para_gain_head = nn.Linear(hh, 1)
        self.para_probe_summary_head = nn.Linear(hh, 3)

        self.chapter_fuse = nn.Linear(hh * 2 + 8, hh)
        self.chapter_head = nn.Linear(hh, c.num_chapter_classes)
        self.mem_chapter_head = nn.Sequential(
            nn.Linear(9, 32),
            nn.ReLU(),
            nn.Linear(32, c.num_chapter_classes),
        )
        self.soup_head = nn.Linear(hh, 1)

        # Head 3: Chapter cut-point detector (+ NO_CUT logit appended at index P).
        cut_in_dim = hh * 2 + c.probe_dim  # 192 + 192 + 108 = 492
        self.cut_head = nn.Sequential(
            nn.Linear(cut_in_dim, 128),
            nn.ReLU(),
            nn.Linear(128, 1),
        )
        self.no_cut_head = nn.Linear(hh, 1)

        # Head 4: Recurrent memory update (style & plot in fixed 384d mem_dim) + TTT embedding.
        self.style_gru = GatedMemoryUpdate(c.mem_dim)
        self.plot_gru = GatedMemoryUpdate(c.mem_dim)
        self.ttt_norm = nn.LayerNorm(c.hidden_size)
        self.ttt_proj = nn.Linear(c.hidden_size, c.style_dim)

        self.pretrained_load_report: Optional[Dict[str, object]] = None
        if pretrained_bin is not None:
            self.load_pretrained_backbone(pretrained_bin)

    def load_pretrained_backbone(
        self, ckpt_path: str | Path = DEFAULT_PRETRAINED_BIN
    ) -> Dict[str, object]:
        """Load all 38 RoFormerV2 backbone weights (from raw HF `.bin`, auto-downloaded on Colab, or `NovelBase` CPT `.pt`)."""
        p = Path(ckpt_path)
        if not p.is_file():
            if p not in (DEFAULT_PRETRAINED_BIN, DEFAULT_PRETRAINED_BASE_BIN):
                raise FileNotFoundError(f"Explicit pretrained backbone checkpoint not found: {p}")
            arch = "base" if self.config.num_hidden_layers >= 12 else "small"
            hub_dir = (
                Path.home()
                / ".cache/huggingface/hub"
                / f"models--junnyu--roformer_v2_chinese_char_{arch}"
                / "snapshots"
            )
            cands = sorted(hub_dir.glob("*/pytorch_model.bin")) if hub_dir.is_dir() else []
            if cands:
                p = cands[-1]
            else:
                from huggingface_hub import hf_hub_download

                p = Path(
                    hf_hub_download(
                        repo_id=f"junnyu/roformer_v2_chinese_char_{arch}",
                        filename="pytorch_model.bin",
                    )
                )

        raw_obj = torch.load(str(p), map_location="cpu", weights_only=True)
        backbone_targets = {
            "word_embeddings.weight",
            "token_type_embeddings.weight",
        }
        for i in range(self.config.num_hidden_layers):
            backbone_targets.update(
                {
                    f"layers.{i}.query.weight",
                    f"layers.{i}.key.weight",
                    f"layers.{i}.value.weight",
                    f"layers.{i}.attn_output_dense.weight",
                    f"layers.{i}.intermediate_dense.weight",
                    f"layers.{i}.output_dense.weight",
                }
            )

        mapped: Dict[str, torch.Tensor] = {}
        ignored: List[str] = []
        source_kind = "roformer_v2_pretrained_bin"

        if isinstance(raw_obj, dict) and ("backbone_state_dict" in raw_obj or "model_state_dict" in raw_obj):
            if raw_obj.get("is_novel_base_cpt"):
                tok_mode = str(raw_obj.get("tokenizer_mode") or "")
                if tok_mode != "v9":
                    raise RuntimeError(
                        f"Refusing to load CPT checkpoint {p} with tokenizer_mode={tok_mode!r}; "
                        "NovelGuardNet V11 strictly requires tokenizer_mode='v9' (Kotlin V9Tokenizer parity)!"
                    )
            source_kind = "novel_base_cpt" if raw_obj.get("is_novel_base_cpt") else "model_checkpoint"
            cand_sd = raw_obj.get("backbone_state_dict") or raw_obj["model_state_dict"]
            for k, v in cand_sd.items():
                if k in backbone_targets:
                    mapped[k] = v
                else:
                    ignored.append(k)
        else:
            for k, v in raw_obj.items():
                if k == "cls.predictions.decoder.weight":
                    ignored.append(k)
                    continue
                if k == "roformer.embeddings.word_embeddings.weight":
                    mapped["word_embeddings.weight"] = v
                elif k == "roformer.embeddings.token_type_embeddings.weight":
                    mapped["token_type_embeddings.weight"] = v
                elif k.startswith("roformer.encoder.layer."):
                    parts = k.split(".")
                    layer_idx = parts[3]
                    tail = ".".join(parts[4:])
                    tail_map = {
                        "attention.self.query.weight": f"layers.{layer_idx}.query.weight",
                        "attention.self.key.weight": f"layers.{layer_idx}.key.weight",
                        "attention.self.value.weight": f"layers.{layer_idx}.value.weight",
                        "attention.output.dense.weight": f"layers.{layer_idx}.attn_output_dense.weight",
                        "intermediate.dense.weight": f"layers.{layer_idx}.intermediate_dense.weight",
                        "output.dense.weight": f"layers.{layer_idx}.output_dense.weight",
                    }
                    if tail not in tail_map:
                        raise KeyError(f"Unexpected pretrained layer key: {k}")
                    mapped[tail_map[tail]] = v
                else:
                    raise KeyError(f"Unexpected pretrained key: {k}")

        missing = sorted(backbone_targets - set(mapped.keys()))
        unexpected = sorted(set(mapped.keys()) - backbone_targets)
        if missing or unexpected:
            raise RuntimeError(f"Backbone load mismatch: missing={missing}, unexpected={unexpected}")

        with torch.no_grad():
            own_sd = self.state_dict()
            for k, v in mapped.items():
                own_sd[k].copy_(v)
            # Initialize [SINK] from pretrained [CLS] (id 101) + token_type[0] embedding.
            cls_emb = self.word_embeddings.weight[101:102] + self.token_type_embeddings.weight[0:1]
            self.sink_embed.copy_(rms_norm(cls_emb, self.eps).unsqueeze(0))

        report = {
            "source": source_kind,
            "resolved_path": str(p),
            "num_loaded": len(mapped),
            "missing_keys": missing,
            "unexpected_keys": unexpected,
            "ignored_keys": ignored,
        }
        self.pretrained_load_report = report
        return report

    def _build_region_mask(
        self,
        segment_ids: torch.Tensor,
        attention_mask: torch.Tensor,
        para_positions: torch.Tensor,
        para_mask: torch.Tensor,
    ) -> torch.Tensor:
        """Build [B, P, 25+S, 6] float32 mask for the 6 mechanistic probe regions."""
        b, s = segment_ids.shape
        p = para_positions.shape[1]
        device = segment_ids.device

        p_valid = para_mask > 0.5  # [B, P]
        tok_pos = torch.arange(s, device=device, dtype=torch.int64)[None, None, :]  # [1, 1, S]
        ge_para = (tok_pos >= para_positions[:, :, None]) & p_valid[:, :, None]  # [B, P, S]
        tok_para_idx = ge_para.to(torch.int64).sum(dim=1) - 1  # [B, S]

        q_idx = torch.arange(p, device=device, dtype=torch.int64)[None, :, None]  # [1, P, 1]
        diff = q_idx - tok_para_idx[:, None, :]  # [B, P, S] == (p - k)

        valid_tok = attention_mask > 0
        is_cur = (segment_ids == 2) & valid_tok  # [B, S]
        is_prev = (segment_ids == 1) & valid_tok  # [B, S]
        is_next = (segment_ids == 3) & valid_tok  # [B, S]

        zero_text = torch.zeros((b, p, s), dtype=torch.float32, device=device)
        r_plot_text = is_prev[:, None, :].expand(b, p, s).to(torch.float32)
        r_local_prev = (is_cur[:, None, :] & (diff >= 1) & (diff <= 2)).to(torch.float32)
        r_local_next = ((is_cur[:, None, :] & (diff <= -1)) | is_next[:, None, :]).to(torch.float32)
        r_prefix = (is_cur[:, None, :] & (diff >= 1)).to(torch.float32)

        text_region = torch.stack(
            (zero_text, zero_text, r_plot_text, r_local_prev, r_local_next, r_prefix),
            dim=-1,
        )  # [B, P, S, 6]
        pref_region = self.prefix_region[None, None, :, :].expand(b, p, self.prefix_len, 6)
        region_mask = torch.cat((pref_region, text_region), dim=2)  # [B, P, 25+S, 6]
        return region_mask * para_mask[:, :, None, None].to(torch.float32)

    def _encode(
        self,
        input_ids: torch.Tensor,
        attention_mask: torch.Tensor,
        segment_ids: torch.Tensor,
        para_positions: torch.Tensor,
        para_mask: torch.Tensor,
        mem_style_in: torch.Tensor,
        mem_plot_in: torch.Tensor,
        compute_mem_attn_mass: bool = False,
    ) -> Tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor]:
        """Run RoFormerV2 backbone with 25 unrotated prefix tokens and extract probe sums."""
        b, s = input_ids.shape
        p = para_positions.shape[1]

        tok_type_ids = torch.zeros_like(input_ids)
        text_emb = (
            self.word_embeddings(input_ids)
            + self.token_type_embeddings(tok_type_ids)
            + self.segment_embeddings(segment_ids)
        )
        text_emb = rms_norm(text_emb, self.eps)

        # Key-mask empty memory slots (all-zero on chapter 1) BEFORE projecting mem_dim -> hidden_size
        # so text stays on pretrained manifold while prefix queries initialize mem_style_next / mem_plot_next.
        sink_active = torch.ones((b, 1), dtype=torch.float32, device=input_ids.device)
        style_active = (mem_style_in.abs().sum(dim=-1) > 1e-6).to(torch.float32)
        plot_active = (mem_plot_in.abs().sum(dim=-1) > 1e-6).to(torch.float32)
        text_active = attention_mask.to(torch.float32)
        full_key_mask = torch.cat((sink_active, style_active, plot_active, text_active), dim=1)
        attn_bias = (1.0 - full_key_mask)[:, None, None, :] * -1e9  # [B, 1, 1, 25+S]

        mem_cat = self.mem_in_proj(torch.cat((mem_style_in, mem_plot_in), dim=1))
        mem_emb = rms_norm(mem_cat + self.prefix_slot_embed, self.eps)
        sink_emb = rms_norm(self.sink_embed, self.eps).expand(b, -1, -1)
        x = torch.cat((sink_emb, mem_emb, text_emb), dim=1)  # [B, 25+S, hidden_size]

        cos_pos = torch.cat((self.prefix_cos, self.cos_cache[:, :, :s, :]), dim=2).to(x.dtype)
        sin_pos = torch.cat((self.prefix_sin, self.sin_cache[:, :, :s, :]), dim=2).to(x.dtype)

        region_mask = self._build_region_mask(segment_ids, attention_mask, para_positions, para_mask)
        para_q_idx = para_positions + self.prefix_len

        probe_chunks: List[torch.Tensor] = []
        mem_mass_chunks: List[torch.Tensor] = []
        para_mask_f = para_mask.to(torch.float32)
        for idx, layer in enumerate(self.layers):
            layer_q_idx = para_q_idx if idx in self.probe_layers else None
            x, para_probs = layer(x, cos_pos, sin_pos, attn_bias, para_q_idx=layer_q_idx)
            if para_probs is not None:
                layer_probes = torch.matmul(para_probs.permute(0, 2, 1, 3), region_mask)
                probe_chunks.append(
                    layer_probes.reshape(b, p, self.num_heads * self.config.num_probe_regions)
                )
                if compute_mem_attn_mass:
                    mem_mass_chunks.append(
                        para_probs[:, :, :, 1 : self.prefix_len].sum(dim=-1).mean(dim=1)
                    )

        attn_probes = torch.cat(probe_chunks, dim=-1) * para_mask_f[:, :, None]
        if compute_mem_attn_mass and mem_mass_chunks:
            mean_para_mem_mass = torch.stack(mem_mass_chunks, dim=0).mean(dim=0)  # [B, P]
            mem_attn_mass = (mean_para_mem_mass * para_mask_f).sum(dim=1) / para_mask_f.sum(dim=1).clamp(min=1.0)
        else:
            mem_attn_mass = torch.zeros((b,), dtype=torch.float32, device=input_ids.device)
        prefix_out = x[:, : self.prefix_len, :]
        text_out = x[:, self.prefix_len :, :]
        return prefix_out, text_out, attn_probes, x, mem_attn_mass

    def pool_chapter_representations(
        self,
        text_out: torch.Tensor,
        segment_ids: torch.Tensor,
        attention_mask: torch.Tensor,
    ) -> Tuple[torch.Tensor, torch.Tensor]:
        """Compute mean style pooling and salient-token plot pooling over current-chapter tokens."""
        cur_mask = ((segment_ids == 2) & (attention_mask > 0)).to(text_out.dtype)
        chapter_mean = (text_out * cur_mask[:, :, None]).sum(dim=1) / cur_mask.sum(
            dim=1, keepdim=True
        ).clamp(min=1.0)
        cur_mask_f = cur_mask.float()
        sal_scores = self.plot_salience_scorer(text_out).squeeze(-1).float()
        sal_logits = sal_scores * cur_mask_f + (1.0 - cur_mask_f) * -1e4
        sal_weights = F.softmax(sal_logits, dim=-1).to(text_out.dtype)
        salient_pool = (text_out * sal_weights[:, :, None]).sum(dim=1)
        chapter_plot_pool = 0.5 * chapter_mean + 0.5 * salient_pool
        return chapter_mean, chapter_plot_pool

    def _forward_core(
        self,
        input_ids: torch.Tensor,
        attention_mask: torch.Tensor,
        segment_ids: torch.Tensor,
        para_positions: torch.Tensor,
        para_mask: torch.Tensor,
        mem_style_in: torch.Tensor,
        mem_plot_in: torch.Tensor,
        return_train_aux: bool = False,
    ) -> Tuple[Tuple[torch.Tensor, ...], Optional[Dict[str, torch.Tensor]]]:
        b, _ = input_ids.shape
        p = para_positions.shape[1]
        para_mask_f = para_mask.to(torch.float32)

        prefix_out, text_out, attn_probes, _, mem_attn_mass = self._encode(
            input_ids=input_ids,
            attention_mask=attention_mask,
            segment_ids=segment_ids,
            para_positions=para_positions,
            para_mask=para_mask_f,
            mem_style_in=mem_style_in,
            mem_plot_in=mem_plot_in,
            compute_mem_attn_mass=return_train_aux,
        )

        m_style_out = prefix_out[:, 1 : 1 + self.config.num_style_mem, :]  # [B, 8, hidden_size]
        m_plot_out = prefix_out[:, 1 + self.config.num_style_mem :, :]  # [B, 16, hidden_size]

        chapter_mean, chapter_plot_pool = self.pool_chapter_representations(
            text_out=text_out,
            segment_ids=segment_ids,
            attention_mask=attention_mask,
        )

        # Active slot masks fix 2-slot vs 8/16-slot magnitude shifts and cold-start zeroing.
        style_active = (mem_style_in.abs().sum(dim=-1) > 1e-6).to(torch.float32)  # [B, 8]
        plot_active = (mem_plot_in.abs().sum(dim=-1) > 1e-6).to(torch.float32)    # [B, 16]
        has_style_mem = (style_active.sum(dim=1, keepdim=True) > 0.5).to(torch.float32)  # [B, 1]
        has_plot_mem = (plot_active.sum(dim=1, keepdim=True) > 0.5).to(torch.float32)    # [B, 1]

        mem_style_mean = (mem_style_in.float() * style_active[:, :, None]).sum(dim=1) / style_active.sum(
            dim=1, keepdim=True
        ).clamp(min=1.0)
        mem_plot_mean = (mem_plot_in.float() * plot_active[:, :, None]).sum(dim=1) / plot_active.sum(
            dim=1, keepdim=True
        ).clamp(min=1.0)

        # Head 1: Style representation & style match (pure chapter_mean eliminates prefix-memory echo)
        style_vec = F.normalize(
            self.style_proj(self.style_norm(chapter_mean)).float(),
            p=2,
            dim=-1,
            eps=1e-6,
        )
        mem_style_vec = F.normalize(
            self.style_mem_proj(self.style_mem_norm(mem_style_mean.to(text_out.dtype))).float(),
            p=2,
            dim=-1,
            eps=1e-6,
        )
        mem_plot_vec = F.normalize(
            self.slot_plot_proj(self.slot_plot_norm(mem_plot_mean.to(text_out.dtype))).float(),
            p=2,
            dim=-1,
            eps=1e-6,
        )
        style_cos = (style_vec * mem_style_vec).sum(dim=-1) * has_style_mem.squeeze(-1)
        msv_masked = mem_style_vec * has_style_mem
        mlp_in = torch.cat((style_vec, msv_masked, style_vec * msv_masked), dim=-1)
        if self.training:
            mlp_in = F.dropout(mlp_in, p=0.15, training=True)
        style_match = (
            self.style_match_alpha * style_cos
            + self.style_match_mlp(mlp_in).squeeze(-1)
        )

        # Head 4: Recurrent memory update (384d mem_dim) & salient plot TTT embedding.
        ch_style_mem = rms_norm(self.mem_style_down(chapter_mean).float(), self.eps)[:, None, :]
        ch_plot_mem = rms_norm(self.mem_plot_down(chapter_plot_pool).float(), self.eps)[:, None, :]
        m_style_down = self.mem_style_down(m_style_out).float()
        m_plot_down = self.mem_plot_down(m_plot_out).float()
        mem_style_next = ch_style_mem + 0.1 * self.style_gru(mem_style_in.float(), m_style_down)
        mem_plot_next = ch_plot_mem + 0.1 * self.plot_gru(mem_plot_in.float(), m_plot_down)
        ttt_embed = F.normalize(
            self.ttt_proj(self.ttt_norm(chapter_plot_pool)).float(),
            p=2,
            dim=-1,
            eps=1e-6,
        )
        plot_cos = (ttt_embed * mem_plot_vec).sum(dim=-1, keepdim=True) * has_plot_mem

        # Head 2: Per-paragraph & chapter anomaly/contamination/gain/soup with dual-space memory bridge
        para_idx_exp = para_positions[:, :, None].expand(b, p, self.config.hidden_size)
        para_hidden = torch.gather(text_out, dim=1, index=para_idx_exp) * para_mask_f[:, :, None].to(text_out.dtype)

        p_plot_emb = F.normalize(self.para_plot_proj(self.ttt_norm(para_hidden)).float(), p=2, dim=-1, eps=1e-6)  # [B, P, 128]
        p_style_emb = F.normalize(self.para_style_proj(self.style_norm(para_hidden)).float(), p=2, dim=-1, eps=1e-6)  # [B, P, 128]
        s_plot_emb = F.normalize(
            self.slot_plot_proj(self.slot_plot_norm(mem_plot_in.to(text_out.dtype))).float(),
            p=2,
            dim=-1,
            eps=1e-6,
        )  # [B, 16, 128]
        s_style_emb = F.normalize(
            self.style_mem_proj(self.style_mem_norm(mem_style_in.to(text_out.dtype))).float(),
            p=2,
            dim=-1,
            eps=1e-6,
        )  # [B, 8, 128]

        sim_p_plot = torch.matmul(p_plot_emb, s_plot_emb.transpose(1, 2))  # [B, P, 16]
        p_plot_mean = (
            (sim_p_plot * plot_active[:, None, :]).sum(dim=-1)
            / plot_active.sum(dim=1, keepdim=True).clamp(min=1.0)
        ) * has_plot_mem
        p_plot_max = (
            sim_p_plot * plot_active[:, None, :] + (1.0 - plot_active[:, None, :]) * -2.0
        ).max(dim=-1).values * has_plot_mem

        sim_p_style = torch.matmul(p_style_emb, s_style_emb.transpose(1, 2))  # [B, P, 8]
        p_style_mean = (
            (sim_p_style * style_active[:, None, :]).sum(dim=-1)
            / style_active.sum(dim=1, keepdim=True).clamp(min=1.0)
        ) * has_style_mem
        p_style_max = (
            sim_p_style * style_active[:, None, :] + (1.0 - style_active[:, None, :]) * -2.0
        ).max(dim=-1).values * has_style_mem

        para_mem_feats = torch.stack(
            (
                p_plot_max,
                p_plot_mean,
                p_style_max,
                p_style_mean,
                has_plot_mem.expand(b, p),
                has_style_mem.expand(b, p),
            ),
            dim=-1,
        ) * para_mask_f[:, :, None]

        h2_in = torch.cat((para_hidden, attn_probes.to(para_hidden.dtype), para_mem_feats.to(para_hidden.dtype)), dim=-1)
        h = F.relu(self.head2_in_norm(self.head2_in_proj(h2_in))) * para_mask_f[:, :, None].to(para_hidden.dtype)

        c1 = F.relu(self.head2_conv1(h.transpose(1, 2))).transpose(1, 2)
        h = self.head2_norm1(h + c1) * para_mask_f[:, :, None].to(h.dtype)
        c2 = F.relu(self.head2_conv2(h.transpose(1, 2))).transpose(1, 2)
        h = self.head2_norm2(h + c2) * para_mask_f[:, :, None].to(h.dtype)

        h_contam = F.dropout(h, p=0.15, training=True) if self.training else h
        para_contam_logits = (
            self.para_contam_head(h_contam).squeeze(-1)
            + self.mem_para_head(para_mem_feats.to(h.dtype)).squeeze(-1) * has_plot_mem.to(h.dtype)
        )
        para_gain_pred = self.para_gain_head(h).squeeze(-1)
        para_probe_summary = self.para_probe_summary_head(h)

        p_denom = para_mask_f.sum(dim=1, keepdim=True).clamp(min=1.0)
        h_mean = (h * para_mask_f[:, :, None].to(h.dtype)).sum(dim=1) / p_denom.to(h.dtype)
        has_para = (para_mask_f.sum(dim=1, keepdim=True) > 0.5).to(h.dtype)
        h_max = (h + (1.0 - para_mask_f[:, :, None].to(h.dtype)) * -1e4).max(dim=1).values * has_para

        ch_p_plot_mean = (p_plot_mean * para_mask_f).sum(dim=1, keepdim=True) / p_denom
        ch_p_plot_max = (p_plot_max * para_mask_f).sum(dim=1, keepdim=True) / p_denom
        ch_p_style_mean = (p_style_mean * para_mask_f).sum(dim=1, keepdim=True) / p_denom
        ch_p_style_max = (p_style_max * para_mask_f).sum(dim=1, keepdim=True) / p_denom
        ch_mem_feats = torch.cat(
            (
                style_cos[:, None],
                plot_cos,
                ch_p_plot_mean,
                ch_p_plot_max,
                ch_p_style_mean,
                ch_p_style_max,
                has_style_mem,
                has_plot_mem,
            ),
            dim=-1,
        ).to(h.dtype)

        ch_feat = F.relu(self.chapter_fuse(torch.cat((h_mean, h_max, ch_mem_feats), dim=-1)))
        ch_feat_in = F.dropout(ch_feat, p=0.20, training=True) if self.training else ch_feat
        mem_ch_in = torch.cat((ch_mem_feats, torch.sigmoid(style_match)[:, None].to(h.dtype)), dim=-1)
        chapter_logits = self.chapter_head(ch_feat_in) + self.mem_chapter_head(mem_ch_in) * has_plot_mem.to(h.dtype)
        soup_logit = self.soup_head(ch_feat).squeeze(-1)

        # Head 3: Cut-point detector [B, P+1]
        h_prev = torch.cat((h[:, :1, :], h[:, :-1, :]), dim=1)
        p_prev = torch.cat((attn_probes[:, :1, :], attn_probes[:, :-1, :]), dim=1)
        cut_feat = torch.cat(
            (h, h - h_prev, (attn_probes - p_prev).to(h.dtype)),
            dim=-1,
        )
        para_cut_logits = self.cut_head(cut_feat).squeeze(-1) + (1.0 - para_mask_f.to(h.dtype)) * -1e4
        no_cut_logit = self.no_cut_head(h_mean)  # [B, 1]
        cut_logits = torch.cat((para_cut_logits, no_cut_logit), dim=1)

        core_outputs = (
            style_vec,
            style_match,
            para_contam_logits,
            para_gain_pred,
            para_probe_summary,
            chapter_logits,
            soup_logit,
            cut_logits,
            mem_style_next,
            mem_plot_next,
            ttt_embed,
        )
        aux: Optional[Dict[str, torch.Tensor]] = None
        if return_train_aux:
            aux = {
                "style_cos": style_cos,
                "plot_cos": plot_cos.squeeze(-1),
                "mem_style_vec": mem_style_vec,
                "mem_plot_vec": mem_plot_vec,
                "para_plot_emb": p_plot_emb,
                "para_style_emb": p_style_emb,
                "mem_attn_mass": mem_attn_mass,
            }
        return core_outputs, aux

    def forward(
        self,
        input_ids: torch.Tensor,
        attention_mask: torch.Tensor,
        segment_ids: torch.Tensor,
        para_positions: torch.Tensor,
        para_mask: torch.Tensor,
        mem_style_in: torch.Tensor,
        mem_plot_in: torch.Tensor,
    ) -> Tuple[torch.Tensor, ...]:
        """ONNX-clean inference forward returning the exact 11-tensor contract."""
        outputs, _ = self._forward_core(
            input_ids=input_ids,
            attention_mask=attention_mask,
            segment_ids=segment_ids,
            para_positions=para_positions,
            para_mask=para_mask,
            mem_style_in=mem_style_in,
            mem_plot_in=mem_plot_in,
            return_train_aux=False,
        )
        return outputs

    def forward_train(
        self,
        input_ids: torch.Tensor,
        attention_mask: torch.Tensor,
        segment_ids: torch.Tensor,
        para_positions: torch.Tensor,
        para_mask: torch.Tensor,
        mem_style_in: torch.Tensor,
        mem_plot_in: torch.Tensor,
        grl_lambda: float = 0.0,
    ) -> Dict[str, torch.Tensor]:
        """Training forward returning dict of all 11 outputs + auxiliary memory/GRL signals."""
        outputs, aux = self._forward_core(
            input_ids=input_ids,
            attention_mask=attention_mask,
            segment_ids=segment_ids,
            para_positions=para_positions,
            para_mask=para_mask,
            mem_style_in=mem_style_in,
            mem_plot_in=mem_plot_in,
            return_train_aux=True,
        )
        out_dict = dict(zip(ONNX_OUTPUT_NAMES, outputs))
        if aux is not None:
            out_dict.update(aux)
        rev_style = grad_reverse(out_dict["style_vec"], grl_lambda)
        out_dict["book_adv_logits"] = self.book_adv_head(rev_style)
        out_dict["genre_adv_logits"] = self.genre_adv_head(rev_style)
        return out_dict
