"""NovelProofreadNet (`NovelProofread-6L`) & `NovelBase` RoFormerV2 architecture (v6.2).

v6.2 Fixes:
1. Zero-init residual `mlm_adapter` (preserving pretrained RoFormerV2 step-0 MLM PPL ~17.6 instead
   of jumping 2.4x to 42.1 under `mlm_norm(gelu(mlm_dense(x)))`) + `rope_base=10000.0` default
   matching `junnyu/roformer_v2_chinese_char_{small|base}`.
2. Strict `load_pretrained_or_cpt` validating `tokenizer_mode == "proofread"`, arch/key/shape parity,
   and `strict=True` on full proofread checkpoints (never silently loading 1/79 keys!).
3. Hardened `decode_constrained_predictions`:
   - Uses `sub_probs[..., 1:].max(dim=-1).values` (not `1.0 - sub_probs[..., 0]`) so flat probability
     distributions never misfire at `p=0.15`.
   - Bans `[:18]`, `[21:23]`, `[24:25]`, `[26:106]` (`□`, `█`, `＊`, `ā..ü`, `` ` ``, `_`, `■`,
     `[unused*]`, `[UNK]/[CLS]/[SEP]/[MASK]`, `<S>/<T>`) plus all `##*` subword tokens.
   - Zero CUDA host sync (removed `bool(need_full_vocab.any())`).
4. `NovelProofreadOnnxWrapper`: exports compact candidate-gathered `[B, L, K]` MLM logits +
   `orig_mlm_logit [B, L]` + `full_mask_top1_id [B, L]` (128 KiB/win vs 23.44 MiB/win full vocab!).
"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

import torch
import torch.nn as nn
import torch.nn.functional as F

from ml.model.novel_guard_net import (
    DEFAULT_PRETRAINED_BASE_BIN,
    DEFAULT_PRETRAINED_BIN,
    RoFormerV2Layer,
    rms_norm,
)
from ml.model.proofread_tokenizer import (
    BIO_TAG_TO_ID,
    BOUNDARY_EDIT_TO_ID,
    CLS_ID,
    MASK_ID,
    NL_ID,
    PAD_ID,
    ProofreadTokenizer,
    SEP_ID,
    STRUCT_BLOCK_TO_ID,
    get_proofread_tokenizer,
)

ONNX_PROOFREAD_INPUT_NAMES: Tuple[str, ...] = (
    "input_ids",
    "attention_mask",
    "clue_type_ids",
    "candidate_ids",
)

ONNX_PROOFREAD_OUTPUT_NAMES: Tuple[str, ...] = (
    "cand_mlm_logits",
    "orig_mlm_logit",
    "full_mask_top1_id",
    "bio_logits",
    "boundary_logits",
    "struct_logits",
    "needs_edit_logit",
)

_BAN_MASK_CACHE: Dict[Tuple[int, str], torch.Tensor] = {}


def build_special_mlm_ban_mask(
    vocab_size: int = 12000,
    tokenizer: Optional[ProofreadTokenizer] = None,
    device: Optional[torch.device] = None,
) -> torch.Tensor:
    """Return bool tensor `[vocab_size]` marking tokens forbidden from free MLM `[MASK]` emission."""
    dev = device or torch.device("cpu")
    key = (vocab_size, str(dev))
    cached = _BAN_MASK_CACHE.get(key)
    if cached is not None:
        return cached
    tok = tokenizer or get_proofread_tokenizer()
    ban = torch.zeros((vocab_size,), dtype=torch.bool)
    ban[: min(18, vocab_size)] = True
    if vocab_size > 22:
        ban[21:23] = True
    if vocab_size > 24:
        ban[24] = True
    if vocab_size > 26:
        ban[26 : min(106, vocab_size)] = True
    for tid, tstr in enumerate(tok.id_to_token):
        if tid < vocab_size and tstr.startswith("##"):
            ban[tid] = True
    ban_dev = ban.to(dev)
    _BAN_MASK_CACHE[key] = ban_dev
    return ban_dev


def resolve_roformer_pretrained_bin(
    arch: str = "small",
    ckpt_path: Optional[str | Path] = None,
) -> Path:
    """Resolve RoFormerV2 pretrained `pytorch_model.bin` (or custom `.pt` ckpt) across macOS & Colab Linux."""
    if ckpt_path is not None:
        p = Path(ckpt_path)
        if p.is_file():
            return p
        if p not in (DEFAULT_PRETRAINED_BIN, DEFAULT_PRETRAINED_BASE_BIN):
            raise FileNotFoundError(f"Explicit checkpoint path not found: {p}")

    default_mac = DEFAULT_PRETRAINED_BASE_BIN if arch == "base" else DEFAULT_PRETRAINED_BIN
    if default_mac.is_file():
        return default_mac

    repo_id = f"junnyu/roformer_v2_chinese_char_{arch}"
    hub_dir = Path.home() / ".cache/huggingface/hub" / f"models--junnyu--roformer_v2_chinese_char_{arch}" / "snapshots"
    if hub_dir.is_dir():
        cands = sorted(hub_dir.glob("*/pytorch_model.bin"))
        if cands:
            return cands[-1]

    from huggingface_hub import hf_hub_download

    downloaded = hf_hub_download(repo_id=repo_id, filename="pytorch_model.bin")
    return Path(downloaded)


@dataclass(frozen=True)
class NovelProofreadConfig:
    vocab_size: int = 12000
    hidden_size: int = 384
    num_hidden_layers: int = 6
    num_attention_heads: int = 6
    intermediate_size: int = 1536
    type_vocab_size: int = 2
    num_clue_types: int = 12
    num_bio_classes: int = len(BIO_TAG_TO_ID)
    num_boundary_classes: int = len(BOUNDARY_EDIT_TO_ID)
    num_struct_classes: int = len(STRUCT_BLOCK_TO_ID)
    head_hidden_size: int = 192
    layer_norm_eps: float = 1e-12
    rope_base: float = 10000.0
    max_pos: int = 2048

    @property
    def head_dim(self) -> int:
        return self.hidden_size // self.num_attention_heads


def build_proofread_config(
    arch: str = "small",
    max_pos: int = 2048,
    rope_base: float = 10000.0,
) -> NovelProofreadConfig:
    if arch == "base":
        return NovelProofreadConfig(
            vocab_size=12000,
            hidden_size=768,
            num_hidden_layers=12,
            num_attention_heads=12,
            intermediate_size=3072,
            head_hidden_size=256,
            rope_base=rope_base,
            max_pos=max_pos,
        )
    if arch != "small":
        raise ValueError(f"Unsupported arch={arch!r}; expected 'small' or 'base'")
    return NovelProofreadConfig(rope_base=rope_base, max_pos=max_pos)


class NovelProofreadNet(nn.Module):
    """Multi-head RoFormerV2 network for NovelProofread-6L and NovelBase Continued Pretraining."""

    def __init__(
        self,
        config: Optional[NovelProofreadConfig] = None,
        pretrained_bin: Optional[str | Path] = None,
        tokenizer: Optional[ProofreadTokenizer] = None,
        warm_init_proofread_slots: bool = True,
    ) -> None:
        super().__init__()
        self.config = config or NovelProofreadConfig()
        c = self.config
        self.eps = c.layer_norm_eps
        self.warm_init_proofread_slots = warm_init_proofread_slots

        self.word_embeddings = nn.Embedding(c.vocab_size, c.hidden_size, padding_idx=PAD_ID)
        self.token_type_embeddings = nn.Embedding(c.type_vocab_size, c.hidden_size)
        self.layers = nn.ModuleList([RoFormerV2Layer(c) for _ in range(c.num_hidden_layers)])  # type: ignore[arg-type]

        self.clue_type_embeddings = nn.Embedding(c.num_clue_types, c.hidden_size, padding_idx=0)
        nn.init.zeros_(self.clue_type_embeddings.weight)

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

        # Zero-init residual MLM adapter: preserves EXACT bias-free RoFormerV2 step-0 logits & PPL (~17.6)!
        self.mlm_adapter_in = nn.Linear(c.hidden_size, c.hidden_size)
        self.mlm_adapter_out = nn.Linear(c.hidden_size, c.hidden_size)
        nn.init.zeros_(self.mlm_adapter_out.weight)
        nn.init.zeros_(self.mlm_adapter_out.bias)
        self.mlm_bias = nn.Parameter(torch.zeros(c.vocab_size))

        hh = c.head_hidden_size
        self.seq_proj = nn.Linear(c.hidden_size, hh)
        self.seq_norm1 = nn.LayerNorm(hh)
        self.seq_conv = nn.Conv1d(hh, hh, kernel_size=3, padding=1)
        self.seq_norm2 = nn.LayerNorm(hh)

        self.bio_head = nn.Linear(hh, c.num_bio_classes)
        self.boundary_head = nn.Sequential(
            nn.Linear(hh * 3, hh),
            nn.GELU(),
            nn.Linear(hh, c.num_boundary_classes),
        )
        self.struct_head = nn.Linear(hh, c.num_struct_classes)
        self.needs_edit_head = nn.Sequential(
            nn.Linear(hh * 2, hh // 2),
            nn.GELU(),
            nn.Linear(hh // 2, 1),
        )

        self.pretrained_load_report: Optional[Dict[str, object]] = None
        if pretrained_bin is not None:
            self.load_pretrained_or_cpt(pretrained_bin, tokenizer=tokenizer)

    def _mlm_head(self, x: torch.Tensor) -> torch.Tensor:
        h_mlm = x + self.mlm_adapter_out(F.gelu(self.mlm_adapter_in(x)))
        return F.linear(h_mlm, self.word_embeddings.weight, self.mlm_bias)

    def _warm_init_proofread_special_slots(self, tok: Optional[ProofreadTokenizer] = None) -> None:
        tokenizer = tok or get_proofread_tokenizer()
        v = tokenizer.vocab
        w = self.word_embeddings.weight

        def _avg_emb(chars: Sequence[str], fallback_id: int = CLS_ID) -> torch.Tensor:
            ids = [v[ch] for ch in chars if ch in v]
            if not ids:
                return w[fallback_id].clone()
            return w[ids].mean(dim=0)

        with torch.no_grad():
            if "[NL]" in v:
                w[v["[NL]"]].copy_(_avg_emb(("。", "！", "？", "”")))
            for struct_tok in (
                "[AD_SPAN]", "[PS_SPAN]", "[SYS_SPAN]",
                "[TONE_1]", "[TONE_2]", "[TONE_3]", "[TONE_4]",
                "[CENSOR_HOLE]", "[VERSE_SPAN]",
            ):
                if struct_tok in v:
                    w[v[struct_tok]].copy_(_avg_emb(("【", "】", "：")))
            for ch, bases in (
                ("·", (".", "、", "-")),
                ("~", ("—", "…", "-")),
                ("～", ("—", "…", "！")),
                ("〇", ("零", "0")),
                ("＊", ("*",)),
                ("￥", ("元", "$")),
                ("`", ("'", "·")),
                ("_", ("-",)),
                ("〖", ("【",)),
                ("〗", ("】",)),
                ("∷", ("：",)),
                ("×", ("*", "x")),
            ):
                if ch in v:
                    w[v[ch]].copy_(_avg_emb(bases))
            for ch in ("□", "█", "■"):
                if ch in v:
                    w[v[ch]].copy_(w[MASK_ID])

            vowel_bases = {
                "a": ("ā", "á", "ǎ", "à"),
                "e": ("ē", "é", "ě", "è"),
                "i": ("ī", "í", "ǐ", "ì"),
                "o": ("ō", "ó", "ǒ", "ò"),
                "u": ("ū", "ú", "ǔ", "ù"),
                "v": ("ü", "ǖ", "ǘ", "ǚ", "ǜ"),
            }
            for base_ch, accented_group in vowel_bases.items():
                base_vec = _avg_emb((base_ch, "u"))
                for acc_ch in accented_group:
                    if acc_ch in v:
                        w[v[acc_ch]].copy_(base_vec)

    def load_pretrained_or_cpt(
        self,
        ckpt_path: Optional[str | Path] = None,
        tokenizer: Optional[ProofreadTokenizer] = None,
    ) -> Dict[str, object]:
        """Load raw HF RoFormerV2 `pytorch_model.bin`, `NovelBase` CPT `.pt`, or full Proofread `.pt` strictly."""
        arch = "base" if self.config.num_hidden_layers >= 12 else "small"
        resolved_path = resolve_roformer_pretrained_bin(arch=arch, ckpt_path=ckpt_path)
        raw_obj = torch.load(str(resolved_path), map_location="cpu", weights_only=True)

        expected_backbone = {"word_embeddings.weight", "token_type_embeddings.weight"}
        for i in range(self.config.num_hidden_layers):
            expected_backbone.update(
                {
                    f"layers.{i}.query.weight",
                    f"layers.{i}.key.weight",
                    f"layers.{i}.value.weight",
                    f"layers.{i}.attn_output_dense.weight",
                    f"layers.{i}.intermediate_dense.weight",
                    f"layers.{i}.output_dense.weight",
                }
            )

        if isinstance(raw_obj, dict) and ("backbone_state_dict" in raw_obj or "model_state_dict" in raw_obj):
            if "model_state_dict" in raw_obj and not raw_obj.get("is_novel_base_cpt", False):
                cfg_meta = raw_obj.get("model_config") or {}
                if cfg_meta and int(cfg_meta.get("num_hidden_layers", self.config.num_hidden_layers)) != self.config.num_hidden_layers:
                    raise RuntimeError(
                        f"Arch mismatch loading {resolved_path}: ckpt layers={cfg_meta.get('num_hidden_layers')} "
                        f"!= model layers={self.config.num_hidden_layers}"
                    )
                self.load_state_dict(raw_obj["model_state_dict"], strict=True)
                report = {
                    "source": "proofread_full_ckpt",
                    "resolved_path": str(resolved_path),
                    "num_loaded": len(raw_obj["model_state_dict"]),
                    "missing_keys": [],
                    "unexpected_keys": [],
                }
                self.pretrained_load_report = report
                return report

            tok_mode = str(raw_obj.get("tokenizer_mode") or "")
            if tok_mode != "proofread":
                raise RuntimeError(
                    f"Refusing to load CPT checkpoint {resolved_path} with tokenizer_mode={tok_mode!r}; "
                    "NovelProofreadNet strictly requires tokenizer_mode='proofread'!"
                )
            cfg_meta = raw_obj.get("model_config") or {}
            if cfg_meta and (
                int(cfg_meta.get("num_hidden_layers", -1)) != self.config.num_hidden_layers
                or int(cfg_meta.get("hidden_size", -1)) != self.config.hidden_size
            ):
                raise RuntimeError(
                    f"CPT arch mismatch: ckpt={cfg_meta} vs model={self.config}"
                )

            bb_sd = raw_obj.get("backbone_state_dict") or raw_obj["model_state_dict"]
            own_sd = self.state_dict()
            loaded_keys: List[str] = []
            with torch.no_grad():
                for k, val in bb_sd.items():
                    if k not in own_sd:
                        continue
                    if own_sd[k].shape != val.shape:
                        raise RuntimeError(
                            f"Shape mismatch on CPT key {k}: ckpt={tuple(val.shape)} vs model={tuple(own_sd[k].shape)}"
                        )
                    own_sd[k].copy_(val)
                    loaded_keys.append(k)
            missing_bb = sorted(expected_backbone - set(loaded_keys))
            if missing_bb:
                raise RuntimeError(f"CPT checkpoint {resolved_path} missing backbone keys: {missing_bb}")
            report = {
                "source": "novel_base_cpt",
                "resolved_path": str(resolved_path),
                "tokenizer_mode": tok_mode,
                "num_loaded": len(loaded_keys),
                "missing_keys": [],
                "unexpected_keys": [],
            }
            self.pretrained_load_report = report
            return report

        raw_sd: Dict[str, torch.Tensor] = raw_obj
        mapped: Dict[str, torch.Tensor] = {}
        ignored: List[str] = []
        for k, v in raw_sd.items():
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

        missing = sorted(expected_backbone - set(mapped.keys()))
        unexpected = sorted(set(mapped.keys()) - expected_backbone)
        if missing or unexpected:
            raise RuntimeError(f"RoFormerV2 load mismatch: missing={missing}, unexpected={unexpected}")

        with torch.no_grad():
            own_sd = self.state_dict()
            for k, v in mapped.items():
                if own_sd[k].shape != v.shape:
                    raise RuntimeError(
                        f"Pretrained shape mismatch on {k}: bin={tuple(v.shape)} vs model={tuple(own_sd[k].shape)}"
                    )
                own_sd[k].copy_(v)
            nn.init.zeros_(self.mlm_adapter_out.weight)
            nn.init.zeros_(self.mlm_adapter_out.bias)
            nn.init.zeros_(self.mlm_bias)
        if self.warm_init_proofread_slots:
            self._warm_init_proofread_special_slots(tok=tokenizer)

        report = {
            "source": "roformer_v2_pretrained_bin",
            "resolved_path": str(resolved_path),
            "num_loaded": len(mapped),
            "missing_keys": missing,
            "unexpected_keys": unexpected,
            "ignored_keys": ignored,
        }
        self.pretrained_load_report = report
        return report

    def export_backbone_state_dict(self) -> Dict[str, torch.Tensor]:
        keep_prefixes = (
            "word_embeddings.",
            "token_type_embeddings.",
            "layers.",
            "mlm_adapter_in.",
            "mlm_adapter_out.",
            "mlm_bias",
        )
        return {
            k: v.detach().cpu().clone()
            for k, v in self.state_dict().items()
            if k.startswith(keep_prefixes) or k == "mlm_bias"
        }

    def encode_tokens(
        self,
        input_ids: torch.Tensor,
        attention_mask: torch.Tensor,
        clue_type_ids: Optional[torch.Tensor] = None,
    ) -> torch.Tensor:
        _, s = input_ids.shape
        if s > self.config.max_pos:
            raise ValueError(f"Sequence length {s} exceeds max_pos={self.config.max_pos}")
        tok_type = torch.zeros_like(input_ids)
        x = self.word_embeddings(input_ids) + self.token_type_embeddings(tok_type)
        if clue_type_ids is not None:
            x = x + self.clue_type_embeddings(clue_type_ids)
        x = rms_norm(x, self.eps)

        attn_bias = (1.0 - attention_mask.to(torch.float32))[:, None, None, :] * -1e9
        cos_pos = self.cos_cache[:, :, :s, :].to(x.dtype)
        sin_pos = self.sin_cache[:, :, :s, :].to(x.dtype)

        for layer in self.layers:
            x, _ = layer(x, cos_pos, sin_pos, attn_bias, para_q_idx=None)
        return x

    def forward_mlm_only(
        self,
        input_ids: torch.Tensor,
        attention_mask: torch.Tensor,
        masked_positions_bool: Optional[torch.Tensor] = None,
    ) -> torch.Tensor:
        x = self.encode_tokens(input_ids=input_ids, attention_mask=attention_mask, clue_type_ids=None)
        if masked_positions_bool is not None:
            return self._mlm_head(x[masked_positions_bool])
        return self._mlm_head(x)

    def forward(
        self,
        input_ids: torch.Tensor,
        attention_mask: torch.Tensor,
        clue_type_ids: Optional[torch.Tensor] = None,
    ) -> Tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor]:
        x = self.encode_tokens(
            input_ids=input_ids,
            attention_mask=attention_mask,
            clue_type_ids=clue_type_ids,
        )
        mask_f = attention_mask.to(x.dtype)
        mlm_logits = self._mlm_head(x)

        h = F.gelu(self.seq_norm1(self.seq_proj(x))) * mask_f[:, :, None]
        c_out = F.gelu(self.seq_conv(h.transpose(1, 2))).transpose(1, 2)
        h = self.seq_norm2(h + c_out) * mask_f[:, :, None]

        bio_logits = self.bio_head(h)

        h_next = torch.cat((h[:, 1:, :], h[:, -1:, :]), dim=1)
        bnd_in = torch.cat((h, h_next, h - h_next), dim=-1)
        boundary_logits = self.boundary_head(bnd_in)

        struct_logits = self.struct_head(h)

        mask_f32 = attention_mask.to(torch.float32)
        denom = mask_f32.sum(dim=1, keepdim=True).clamp(min=1.0)
        h_f32 = h.float()
        h_mean = (h_f32 * mask_f32[:, :, None]).sum(dim=1) / denom
        h_max = (h_f32 + (1.0 - mask_f32[:, :, None]) * -1e4).max(dim=1).values
        win_feat = torch.cat((h_mean, h_max), dim=-1).to(h.dtype)
        needs_edit_logit = self.needs_edit_head(win_feat).squeeze(-1)

        return mlm_logits, bio_logits, boundary_logits, struct_logits, needs_edit_logit


class NovelProofreadOnnxWrapper(nn.Module):
    """ONNX export wrapper emitting candidate-gathered `[B, L, K]` MLM logits (~128 KiB/win vs 23.44 MiB/win)."""

    def __init__(self, core: NovelProofreadNet, tokenizer: Optional[ProofreadTokenizer] = None) -> None:
        super().__init__()
        self.core = core
        ban = build_special_mlm_ban_mask(core.config.vocab_size, tokenizer=tokenizer, device=torch.device("cpu"))
        self.register_buffer("special_ban_mask", ban, persistent=True)

    def forward(
        self,
        input_ids: torch.Tensor,
        attention_mask: torch.Tensor,
        clue_type_ids: torch.Tensor,
        candidate_ids: torch.Tensor,
    ) -> Tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor]:
        mlm_logits, bio_logits, boundary_logits, struct_logits, needs_edit_logit = self.core(
            input_ids, attention_mask, clue_type_ids
        )
        vocab_sz = mlm_logits.shape[-1]
        safe_cands = candidate_ids.clamp(min=0, max=vocab_sz - 1)
        cand_mlm_logits = torch.gather(mlm_logits, dim=-1, index=safe_cands)

        safe_orig = input_ids.clamp(min=0, max=vocab_sz - 1).unsqueeze(-1)
        orig_mlm_logit = torch.gather(mlm_logits, dim=-1, index=safe_orig).squeeze(-1)

        masked_full = mlm_logits.masked_fill(self.special_ban_mask[None, None, :], -1e4)
        full_mask_top1_id = masked_full.argmax(dim=-1)
        return (
            cand_mlm_logits,
            orig_mlm_logit,
            full_mask_top1_id,
            bio_logits,
            boundary_logits,
            struct_logits,
            needs_edit_logit,
        )


@torch.no_grad()
def decode_constrained_predictions(
    input_ids: torch.Tensor,
    attention_mask: torch.Tensor,
    entity_lock_mask: torch.Tensor,
    candidate_ids: torch.Tensor,
    mlm_logits: torch.Tensor,
    bio_logits: torch.Tensor,
    boundary_logits: torch.Tensor,
    struct_logits: torch.Tensor,
    needs_edit_logit: torch.Tensor,
    entity_lock_inner_mask: Optional[torch.Tensor] = None,
    clue_type_ids: Optional[torch.Tensor] = None,
    char_edit_margin: float = 1.35,
    plain_char_extra_margin: float = 0.55,
    bio_edit_prob_thresh: float = 0.52,
    boundary_edit_prob_thresh: float = 0.52,
    window_gate_prob_thresh: float = 0.25,
) -> Dict[str, torch.Tensor]:
    """Decode calibrated, entity-locked, confusion-constrained token predictions (ZERO host syncs!)."""
    _, seq_len = input_ids.shape
    device = input_ids.device
    inner_lock_t = entity_lock_inner_mask if entity_lock_inner_mask is not None else entity_lock_mask

    pred_struct = struct_logits.argmax(dim=-1)
    win_probs = torch.sigmoid(needs_edit_logit.float())
    has_folded_mask = (input_ids == MASK_ID).any(dim=1)
    win_active = ((win_probs >= window_gate_prob_thresh) | has_folded_mask)[:, None]

    pos_idx = torch.arange(seq_len, device=device)[None, :]
    body_valid = (
        win_active
        & (attention_mask > 0)
        & (pos_idx >= 1)
        & (pos_idx < max(1, seq_len - 1))
        & (input_ids != CLS_ID)
        & (input_ids != SEP_ID)
        & (input_ids != PAD_ID)
    )
    unlocked = body_valid & (entity_lock_mask == 0)
    inner_unlocked = body_valid & (inner_lock_t == 0)

    # 1. BIO span folding (`B_AD..I_PS`) — compare MAX non-KEEP class prob, NOT `1 - p[0]`!
    bio_probs = F.softmax(bio_logits.float(), dim=-1)
    best_bio = bio_probs.argmax(dim=-1)
    max_bio_edit = bio_probs[..., 1:].max(dim=-1).values
    bio_fire = unlocked & (best_bio != 0) & (max_bio_edit >= bio_edit_prob_thresh)
    pred_bio = torch.where(bio_fire, best_bio, torch.zeros_like(input_ids))
    not_deleted = body_valid & (~bio_fire)

    # 2. Boundary edits (`MERGE_NL_BREAK` at `[NL]`; `INSERT_*` on non-`[NL]` where `inner_unlocked`)
    bnd_probs = F.softmax(boundary_logits.float(), dim=-1)
    is_nl = input_ids == NL_ID
    nl_merge_fire = (
        not_deleted
        & is_nl
        & unlocked
        & (pred_struct == 0)
        & (bnd_probs[..., 5] >= boundary_edit_prob_thresh)
    )

    sub_probs = bnd_probs.clone()
    sub_probs[..., 5] = 0.0
    non_clean_ban = torch.tensor([False, True, True, True, False, False, True], dtype=torch.bool, device=device)
    sub_probs = torch.where(
        (pred_struct != 0)[..., None] & non_clean_ban[None, None, :],
        torch.zeros_like(sub_probs),
        sub_probs,
    )
    best_bnd = sub_probs.argmax(dim=-1)
    max_bnd_edit = sub_probs[..., 1:].max(dim=-1).values
    ins_fire = (
        not_deleted
        & (~is_nl)
        & inner_unlocked
        & (best_bnd != 0)
        & (max_bnd_edit >= boundary_edit_prob_thresh)
    )
    pred_bnd = torch.where(
        nl_merge_fire,
        torch.full_like(input_ids, 5),
        torch.where(ins_fire, best_bnd, torch.zeros_like(input_ids)),
    )

    # 3. Constrained MLM (`torch.gather` over `candidate_ids`), ZERO CUDA sync!
    mlm_f = mlm_logits.float()
    vocab_sz = mlm_f.shape[-1]
    mlm_elig = not_deleted & (~is_nl) & unlocked

    cand_valid = candidate_ids >= 0
    has_cands = cand_valid.any(dim=-1)
    safe_cands = candidate_ids.clamp(min=0, max=vocab_sz - 1)
    cand_scores = torch.gather(mlm_f, dim=-1, index=safe_cands).masked_fill(~cand_valid, -1e9)
    best_cand_slot = cand_scores.argmax(dim=-1, keepdim=True)
    best_cand_id = torch.gather(safe_cands, dim=-1, index=best_cand_slot).squeeze(-1)
    best_cand_logit = cand_scores.max(dim=-1).values

    safe_orig = input_ids.clamp(min=0, max=vocab_sz - 1)
    orig_logit = torch.gather(mlm_f, dim=-1, index=safe_orig.unsqueeze(-1)).squeeze(-1)

    is_mask = input_ids == MASK_ID
    special_ban = build_special_mlm_ban_mask(vocab_sz, device=device)
    full_best_id = mlm_f.masked_fill(special_ban[None, None, :], -1e9).argmax(dim=-1)

    mask_choice = torch.where(has_cands, best_cand_id, full_best_id)
    if clue_type_ids is not None:
        eff_margin = torch.where(
            clue_type_ids == 0,
            torch.full_like(orig_logit, char_edit_margin + plain_char_extra_margin),
            torch.full_like(orig_logit, char_edit_margin),
        )
    else:
        eff_margin = char_edit_margin
    plain_fire = (
        mlm_elig
        & (~is_mask)
        & has_cands
        & (best_cand_id != input_ids)
        & ((best_cand_logit - orig_logit) >= eff_margin)
    )
    pred_mlm = torch.where(
        mlm_elig & is_mask,
        mask_choice,
        torch.where(plain_fire, best_cand_id, input_ids),
    )

    return {
        "pred_mlm_ids": pred_mlm,
        "pred_bio_ids": pred_bio,
        "pred_boundary_ids": pred_bnd,
        "pred_struct_ids": pred_struct,
        "needs_edit_probs": win_probs,
    }
