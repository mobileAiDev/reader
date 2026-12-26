#!/usr/bin/env python3
"""NovelBase-Small (6L-384d) & NovelBase-Base (12L-768d) Continued Pretraining (CPT) — v6.2.

v6.2 Fixes:
1. Accepts `"quarantined"` split in `book_split_index.json` (excluded from train/val/holdout).
2. Hygiene gate `is_cpt_clean_chapter()` + `normalize_text_fast_for_cpt` applied in BOTH `proofread`
   AND `v9` modes (filtering out pirate ads, HTML, severe mojibake, `□`/`█`/`*` walls).
3. Matching RoPE bases: `10000.0` for `proofread` mode, `100000.0` for `v9` (NovelGuardNet V11).
4. Fixes chapter phase-lock (`phase = (pass_seed + b_idx * 7) % stride`) and removes `picked >= quota`
   cap when scanning strided chapters so **100% of chapters** are reachable across passes.
5. Stratifies `val_blocks` across ALL 237 val books (round-robin 1 block per book).
6. Pre-filters `worker_id`/split lines BEFORE `json.loads()`? Wait: streams `iter_jsonl_zst`
   cleanly skipping raw non-matching lines if fast-title check isn't needed — wait, `b_idx` must match
   `clean_complete_1200.jsonl.zst` row index, so we check `b_idx in allowed_book_idxs` and
   `b_idx % num_workers == worker_id` on the raw line BEFORE `json.loads()`! (Massive speedup!)
7. Mixes 75% priority homophone / 25% uniform CJK masking; gates `val_nl_acc` on `proofread` mode.
8. `GradScaler` (only for `fp16`), AdamW `no_decay` for bias/norm/scalar/embedding? (bias/norm/scalar),
   `--resume`, never overwrites `best_path` at step 0 on `--resume`, removes per-step `.item()` sync,
   and resets `running_loss` per log window!
"""

from __future__ import annotations

import argparse
from dataclasses import asdict
import json
import math
from pathlib import Path
import random
import re
import sys
import time
from typing import Any, Dict, Iterator, List, Optional, Sequence, Set, Tuple

import numpy as np
import torch
import torch.nn.functional as F
from torch.utils.data import DataLoader, IterableDataset, get_worker_info

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.model.novel_guard_net import DEFAULT_PRETRAINED_BASE_BIN, DEFAULT_PRETRAINED_BIN  # noqa: E402
from ml.model.novel_proofread_net import (  # noqa: E402
    NovelProofreadNet,
    build_proofread_config,
    resolve_roformer_pretrained_bin,
)
from ml.model.proofread_tokenizer import (  # noqa: E402
    CLS_ID,
    MASK_ID,
    MIDDLE_DOT_ID,
    NL_ID,
    PAD_ID,
    SEP_ID,
    UNK_ID,
    get_proofread_tokenizer,
)
from ml.model.tokenizer import V9Tokenizer  # noqa: E402
from ml.prep.char_normalizer import normalize_text_fast_for_cpt  # noqa: E402
from ml.prep.zstd_stream import open_zst_text  # noqa: E402

DEFAULT_CLEAN_ZST = REPO_ROOT / "ml/data_cache_corpora/corpora/clean_complete_v10/clean_complete_1200.jsonl.zst"
DEFAULT_SPLIT_INDEX = REPO_ROOT / "ml/data_cache_prep/book_split_index.json"
DEFAULT_CONFUSION_JSON = REPO_ROOT / "ml/data_cache_prep/confusion_tables.json"
DEFAULT_OUT_DIR = REPO_ROOT / "ml/checkpoints/novel_base_cpt"

CPT_DIRTY_CH_RE = re.compile(
    r"(?:天才一秒记住|手机用户请浏览|无弹窗免费阅读|锟斤拷|\ufffd|&nbsp;|&ldquo;|</div>|</p>|<br\s*/?>)",
    re.IGNORECASE,
)


def is_cpt_clean_chapter(raw_txt: str) -> bool:
    s = raw_txt.strip()
    if len(s) < 120:
        return False
    if CPT_DIRTY_CH_RE.search(s[:600]) or CPT_DIRTY_CH_RE.search(s[-600:]):
        return False
    censor_cnt = s.count("*") + s.count("＊") + s.count("□") + s.count("█")
    if censor_cnt > max(12, len(s) // 80):
        return False
    return True


def _split_adamw_decay_groups(
    model: torch.nn.Module,
    lr: float,
    weight_decay: float,
) -> List[Dict[str, Any]]:
    decay: List[torch.nn.Parameter] = []
    no_decay: List[torch.nn.Parameter] = []
    for name, p in model.named_parameters():
        if not p.requires_grad:
            continue
        if p.ndim <= 1 or name.endswith(".bias") or "norm" in name.lower():
            no_decay.append(p)
        else:
            decay.append(p)
    groups: List[Dict[str, Any]] = []
    if decay:
        groups.append({"params": decay, "lr": lr, "weight_decay": weight_decay})
    if no_decay:
        groups.append({"params": no_decay, "lr": lr, "weight_decay": 0.0})
    return groups


def resolve_device(device_arg: str) -> torch.device:
    if device_arg == "auto":
        if torch.cuda.is_available():
            return torch.device("cuda")
        if torch.backends.mps.is_available():
            return torch.device("mps")
        return torch.device("cpu")
    if device_arg == "cuda":
        if not torch.cuda.is_available():
            raise RuntimeError("--device cuda requested, but CUDA is unavailable")
        return torch.device("cuda")
    if device_arg == "mps":
        if not torch.backends.mps.is_available():
            raise RuntimeError("--device mps requested, but MPS is unavailable")
        return torch.device("mps")
    return torch.device("cpu")


def load_verified_book_splits(split_index_path: Path) -> Tuple[Set[int], Set[int], Set[int], Dict[str, Any]]:
    if not split_index_path.is_file():
        raise FileNotFoundError(f"Missing {split_index_path}; run `ml/prep/run_all_prep.py --stages P1` first.")
    payload = json.loads(split_index_path.read_text(encoding="utf-8"))
    books = payload["books"]

    train_idxs: Set[int] = set()
    val_idxs: Set[int] = set()
    hold_idxs: Set[int] = set()
    train_authors: Set[str] = set()
    val_authors: Set[str] = set()
    hold_authors: Set[str] = set()

    for b in books:
        b_idx = int(b["book_idx"])
        sp = str(b["split"])
        ak = str(b.get("author_key") or "")
        if sp == "train":
            train_idxs.add(b_idx)
            if ak:
                train_authors.add(ak)
        elif sp == "val":
            val_idxs.add(b_idx)
            if ak:
                val_authors.add(ak)
        elif sp == "zero_edit_holdout":
            hold_idxs.add(b_idx)
            if ak:
                hold_authors.add(ak)
        elif sp == "quarantined":
            continue
        else:
            raise ValueError(f"Unknown split {sp!r} for book_idx={b_idx}")

    assert not (train_idxs & val_idxs), "Book index overlap between train and val!"
    assert not (train_idxs & hold_idxs), "Book index overlap between train and zero_edit_holdout!"
    assert not (train_authors & val_authors), "Author overlap between train and val!"
    assert not (train_authors & hold_authors), "Author overlap between train and zero_edit_holdout!"
    return train_idxs, val_idxs, hold_idxs, payload


def _encode_fast_chapter(raw_txt: str, tokenizer: Any, tokenizer_mode: str) -> List[int]:
    norm_txt = normalize_text_fast_for_cpt(raw_txt)
    if tokenizer_mode == "v9":
        return tokenizer.encode(norm_txt)
    return tokenizer.encode(norm_txt)


def iter_sqrt_weighted_packed_blocks(
    clean_zst_path: Path,
    allowed_book_idxs: Set[int],
    tokenizer: Any,
    tokenizer_mode: str = "proofread",
    seq_len: int = 1024,
    pass_seed: int = 0,
    worker_id: int = 0,
    num_workers: int = 1,
    max_blocks: int = 0,
    one_block_per_book: bool = False,
) -> Iterator[List[int]]:
    """Stream sqrt-length-weighted chapters per book (pre-filtering BEFORE `json.loads()`!)."""
    body_cap = seq_len - 2
    sep_between_chapters = NL_ID if tokenizer_mode == "proofread" else SEP_ID
    emitted = 0

    with open_zst_text(clean_zst_path) as fh:
        b_idx = -1
        for raw_line in fh:
            if not raw_line.strip():
                continue
            b_idx += 1
            if b_idx not in allowed_book_idxs:
                continue
            if num_workers > 1 and (b_idx % num_workers) != worker_id:
                continue
            book = json.loads(raw_line)
            chapters = book.get("chapters") or []
            n_ch = len(chapters)
            if n_ch == 0:
                continue

            quota = min(n_ch, max(3, int(round(math.sqrt(n_ch)))))
            stride = max(1, n_ch // quota)
            # Coprime/pass-stepped phase covers 100% of chapters across passes (NO `picked >= quota` cap!)
            phase = (pass_seed + b_idx * 7) % stride

            book_buf: List[int] = []
            emitted_book = 0
            for c_idx in range(phase, n_ch, stride):
                raw_txt = str(chapters[c_idx].get("text") or "")
                if not is_cpt_clean_chapter(raw_txt):
                    continue
                ids = _encode_fast_chapter(raw_txt, tokenizer=tokenizer, tokenizer_mode=tokenizer_mode)
                if not ids:
                    continue
                book_buf.extend(ids)
                book_buf.append(sep_between_chapters)

                while len(book_buf) >= body_cap:
                    chunk = [CLS_ID] + book_buf[:body_cap] + [SEP_ID]
                    del book_buf[:body_cap]
                    yield chunk
                    emitted += 1
                    emitted_book += 1
                    if max_blocks > 0 and emitted >= max_blocks:
                        return
                    if one_block_per_book and emitted_book >= 1:
                        break
                if one_block_per_book and emitted_book >= 1:
                    break


def apply_novel_span_and_nl_masking(
    batch_ids: torch.Tensor,
    priority_cjk_ids: Set[int],
    punct_and_nl_ids: Set[int],
    cjk_vocab_ids: Sequence[int],
    rng: random.Random,
    mlm_prob: float = 0.15,
) -> Tuple[torch.Tensor, torch.Tensor]:
    """Apply 75% priority homophone / 25% uniform CJK span + `[NL]`/punct MLM masking."""
    bsz, seq_len = batch_ids.shape
    masked_inputs = batch_ids.clone()
    labels = torch.full_like(batch_ids, -100)
    protected_special = {PAD_ID, CLS_ID, SEP_ID, MASK_ID, UNK_ID}

    for b in range(bsz):
        row = batch_ids[b].tolist()
        valid_positions = [i for i in range(1, seq_len - 1) if row[i] not in protected_special]
        if not valid_positions:
            continue
        target_budget = max(1, int(round(len(valid_positions) * mlm_prob)))
        masked_pos_set: Set[int] = set()

        struct_cands = [i for i in valid_positions if row[i] in punct_and_nl_ids]
        rng.shuffle(struct_cands)
        struct_quota = min(len(struct_cands), max(1, int(round(target_budget * 0.20))))
        for pos in struct_cands[:struct_quota]:
            masked_pos_set.add(pos)

        lex_starts = [i for i in valid_positions if i not in masked_pos_set]
        prio_starts = [i for i in lex_starts if row[i] in priority_cjk_ids]
        other_starts = [i for i in lex_starts if row[i] not in priority_cjk_ids]
        rng.shuffle(prio_starts)
        rng.shuffle(other_starts)

        # Mix 75% priority homophone starts + 25% uniform other starts
        prio_quota = int(round(len(lex_starts) * 0.75))
        ordered_starts = prio_starts[:prio_quota] + other_starts
        if len(prio_starts) > prio_quota:
            ordered_starts.extend(prio_starts[prio_quota:])

        for st in ordered_starts:
            if len(masked_pos_set) >= target_budget:
                break
            if st in masked_pos_set:
                continue
            span_len = rng.choices((1, 2, 3), weights=(0.38, 0.44, 0.18), k=1)[0]
            for off in range(span_len):
                p = st + off
                if p >= seq_len - 1 or row[p] in protected_special or p in masked_pos_set:
                    break
                if off > 0 and row[p] in punct_and_nl_ids:
                    break
                masked_pos_set.add(p)
                if len(masked_pos_set) >= target_budget:
                    break

        for pos in masked_pos_set:
            orig_tid = row[pos]
            labels[b, pos] = orig_tid
            u = rng.random()
            if u < 0.80:
                masked_inputs[b, pos] = MASK_ID
            elif u < 0.90:
                masked_inputs[b, pos] = rng.choice(cjk_vocab_ids)

    return masked_inputs, labels


class InterleavedNovelCPTStream(IterableDataset):
    def __init__(
        self,
        clean_zst_path: Path,
        allowed_book_idxs: Set[int],
        tokenizer_mode: str,
        seq_len: int,
        batch_size: int,
        reservoir_blocks: int,
        priority_cjk_ids: Set[int],
        punct_and_nl_ids: Set[int],
        cjk_vocab_ids: Sequence[int],
        mlm_prob: float,
        seed: int,
    ) -> None:
        super().__init__()
        self.clean_zst_path = clean_zst_path
        self.allowed_book_idxs = allowed_book_idxs
        self.tokenizer_mode = tokenizer_mode
        self.seq_len = seq_len
        self.batch_size = batch_size
        self.reservoir_blocks = max(batch_size * 8, reservoir_blocks)
        self.priority_cjk_ids = priority_cjk_ids
        self.punct_and_nl_ids = punct_and_nl_ids
        self.cjk_vocab_ids = list(cjk_vocab_ids)
        self.mlm_prob = mlm_prob
        self.seed = seed

    def __iter__(self) -> Iterator[Tuple[torch.Tensor, torch.Tensor]]:
        winfo = get_worker_info()
        worker_id = winfo.id if winfo is not None else 0
        num_workers = winfo.num_workers if winfo is not None else 1
        rng = random.Random(self.seed + worker_id * 10007)
        tok = V9Tokenizer() if self.tokenizer_mode == "v9" else get_proofread_tokenizer()

        reservoir: List[List[int]] = []
        pass_id = 0

        while True:
            block_iter = iter_sqrt_weighted_packed_blocks(
                self.clean_zst_path,
                allowed_book_idxs=self.allowed_book_idxs,
                tokenizer=tok,
                tokenizer_mode=self.tokenizer_mode,
                seq_len=self.seq_len,
                pass_seed=pass_id,
                worker_id=worker_id,
                num_workers=num_workers,
            )
            pass_id += 1
            for blk in block_iter:
                reservoir.append(blk)
                if len(reservoir) >= self.reservoir_blocks:
                    batch_rows: List[List[int]] = []
                    for _ in range(self.batch_size):
                        pick_i = rng.randrange(len(reservoir))
                        reservoir[pick_i], reservoir[-1] = reservoir[-1], reservoir[pick_i]
                        batch_rows.append(reservoir.pop())
                    raw_t = torch.tensor(batch_rows, dtype=torch.long)
                    yield apply_novel_span_and_nl_masking(
                        raw_t,
                        priority_cjk_ids=self.priority_cjk_ids,
                        punct_and_nl_ids=self.punct_and_nl_ids,
                        cjk_vocab_ids=self.cjk_vocab_ids,
                        rng=rng,
                        mlm_prob=self.mlm_prob,
                    )


@torch.no_grad()
def evaluate_cpt_validation(
    model: NovelProofreadNet,
    val_blocks: Sequence[List[int]],
    priority_cjk_ids: Set[int],
    punct_and_nl_ids: Set[int],
    cjk_vocab_ids: Sequence[int],
    device: torch.device,
    tokenizer_mode: str = "proofread",
    batch_size: int = 8,
    use_amp: bool = False,
    amp_dtype: torch.dtype = torch.float32,
) -> Dict[str, float]:
    model.eval()
    eval_rng = random.Random(20261224)
    total_loss = 0.0
    total_masked = 0
    total_correct = 0
    nl_masked = 0
    nl_correct = 0

    for lo in range(0, len(val_blocks), batch_size):
        chunk = val_blocks[lo : lo + batch_size]
        raw_t = torch.tensor(chunk, dtype=torch.long)
        m_inp, m_lbl = apply_novel_span_and_nl_masking(
            raw_t,
            priority_cjk_ids=priority_cjk_ids,
            punct_and_nl_ids=punct_and_nl_ids,
            cjk_vocab_ids=cjk_vocab_ids,
            rng=eval_rng,
            mlm_prob=0.15,
        )
        m_inp = m_inp.to(device, non_blocking=True)
        m_lbl = m_lbl.to(device, non_blocking=True)
        attn_mask = (m_inp != PAD_ID).long()
        active_bool = m_lbl != -100
        if not bool(active_bool.any().item()):
            continue

        with torch.amp.autocast(device_type=device.type, dtype=amp_dtype, enabled=use_amp):
            logits_sel = model.forward_mlm_only(m_inp, attn_mask, masked_positions_bool=active_bool)
        gold_sel = m_lbl[active_bool]
        loss_sum = F.cross_entropy(logits_sel.float(), gold_sel, reduction="sum")
        preds = logits_sel.argmax(dim=-1)

        total_loss += float(loss_sum.item())
        total_masked += int(gold_sel.numel())
        total_correct += int((preds == gold_sel).sum().item())

        if tokenizer_mode == "proofread":
            is_nl = gold_sel == NL_ID
            if bool(is_nl.any().item()):
                nl_masked += int(is_nl.sum().item())
                nl_correct += int((preds[is_nl] == NL_ID).sum().item())

    mean_nll = total_loss / max(1, total_masked)
    ppl = math.exp(min(20.0, mean_nll))
    out: Dict[str, float] = {
        "val_mlm_loss": round(mean_nll, 4),
        "val_mlm_ppl": round(ppl, 4),
        "val_mlm_acc": round(total_correct / max(1, total_masked), 4),
        "val_masked_tokens": total_masked,
    }
    if tokenizer_mode == "proofread":
        out["val_nl_acc"] = round(nl_correct / max(1, nl_masked), 4)
    return out


def save_cpt_checkpoint(
    path: Path,
    model: NovelProofreadNet,
    arch: str,
    tokenizer_mode: str,
    step: int,
    metrics: Dict[str, float],
    split_meta: Dict[str, Any],
    optimizer: Optional[torch.optim.Optimizer] = None,
    scheduler: Optional[torch.optim.lr_scheduler.LRScheduler] = None,
    best_val_loss: Optional[float] = None,
) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".pt.tmp")
    payload: Dict[str, Any] = {
        "is_novel_base_cpt": True,
        "arch": arch,
        "tokenizer_mode": tokenizer_mode,
        "global_step": step,
        "model_config": asdict(model.config),
        "backbone_state_dict": model.export_backbone_state_dict(),
        "val_metrics": metrics,
        "best_val_loss": best_val_loss if best_val_loss is not None else float(metrics.get("val_mlm_loss", 1e9)),
        "cpt_train_books_count": split_meta["split_book_counts"]["train"],
        "zero_holdout_leakage_verified": True,
    }
    if optimizer is not None:
        payload["optimizer_state_dict"] = optimizer.state_dict()
    if scheduler is not None:
        payload["scheduler_state_dict"] = scheduler.state_dict()
    torch.save(payload, str(tmp))
    tmp.replace(path)


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    default_workers = 2 if sys.platform.startswith("linux") else 0
    parser = argparse.ArgumentParser(description="Run zero-leakage NovelBase RoFormerV2 CPT (v6.2).")
    parser.add_argument("--arch", choices=("small", "base"), default="small")
    parser.add_argument("--tokenizer-mode", choices=("proofread", "v9"), default="proofread")
    parser.add_argument("--device", choices=("auto", "cpu", "cuda", "mps"), default="auto")
    parser.add_argument("--amp", action="store_true")
    parser.add_argument("--clean-zst", type=Path, default=DEFAULT_CLEAN_ZST)
    parser.add_argument("--split-index", type=Path, default=DEFAULT_SPLIT_INDEX)
    parser.add_argument("--confusion-json", type=Path, default=DEFAULT_CONFUSION_JSON)
    parser.add_argument("--pretrained-bin", type=Path, default=None)
    parser.add_argument("--resume", type=Path, default=None)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--seq-len", type=int, default=1024)
    parser.add_argument("--batch-size", type=int, default=16)
    parser.add_argument("--reservoir-blocks", type=int, default=2048)
    parser.add_argument("--num-workers", type=int, default=default_workers)
    parser.add_argument("--grad-accum-steps", type=int, default=2)
    parser.add_argument("--max-steps", type=int, default=10000)
    parser.add_argument("--val-blocks", type=int, default=237)
    parser.add_argument("--eval-every", type=int, default=500)
    parser.add_argument("--log-every", type=int, default=25)
    parser.add_argument("--lr", type=float, default=1.5e-4)
    parser.add_argument("--weight-decay", type=float, default=0.01)
    parser.add_argument("--warmup-ratio", type=float, default=0.06)
    parser.add_argument("--mlm-prob", type=float, default=0.15)
    parser.add_argument("--seed", type=int, default=20261224)
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> None:
    args = parse_args(argv)
    random.seed(args.seed)
    np.random.seed(args.seed)
    torch.manual_seed(args.seed)

    device = resolve_device(args.device)
    use_amp = bool(args.amp and device.type in ("cuda", "mps"))
    amp_dtype = (
        (torch.bfloat16 if (device.type == "cuda" and torch.cuda.is_bf16_supported()) else torch.float16)
        if use_amp
        else torch.float32
    )
    use_scaler = bool(use_amp and device.type == "cuda" and amp_dtype == torch.float16)
    scaler = torch.amp.GradScaler("cuda", enabled=use_scaler)

    train_book_idxs, val_book_idxs, hold_book_idxs, split_meta = load_verified_book_splits(args.split_index)
    print(
        f"[CPT-SPLIT-GUARD] train={len(train_book_idxs)} books | val={len(val_book_idxs)} books | "
        f"zero_edit_holdout={len(hold_book_idxs)} books (0 overlap!)",
        flush=True,
    )

    tokenizer = V9Tokenizer() if args.tokenizer_mode == "v9" else get_proofread_tokenizer()
    vocab_dict = tokenizer.vocab
    cjk_vocab_ids = [idx for tok, idx in vocab_dict.items() if len(tok) == 1 and ("\u4e00" <= tok <= "\u9fff")]
    priority_cjk_ids: Set[int] = set()
    if args.confusion_json.is_file():
        conf_obj = json.loads(args.confusion_json.read_text(encoding="utf-8"))
        for ch in (conf_obj.get("char_confusion_map") or {}).keys():
            if ch in vocab_dict:
                priority_cjk_ids.add(vocab_dict[ch])
    punct_and_nl_ids: Set[int] = set()
    if args.tokenizer_mode == "proofread":
        punct_and_nl_ids.update({NL_ID, MIDDLE_DOT_ID})
    for p_ch in ("“", "”", "。", "，", "！", "？", "：", "；", "…", "—", "~", "～", "《", "》"):
        if p_ch in vocab_dict:
            punct_and_nl_ids.add(vocab_dict[p_ch])

    rope_base = 100000.0 if args.tokenizer_mode == "v9" else 10000.0
    cfg = build_proofread_config(arch=args.arch, max_pos=max(2048, args.seq_len), rope_base=rope_base)

    pretrained_bin = resolve_roformer_pretrained_bin(
        arch=args.arch,
        ckpt_path=(
            args.pretrained_bin
            if args.pretrained_bin is not None
            else (DEFAULT_PRETRAINED_BASE_BIN if args.arch == "base" else DEFAULT_PRETRAINED_BIN)
        ),
    )
    model = NovelProofreadNet(
        config=cfg,
        pretrained_bin=(None if args.resume is not None else pretrained_bin),
        tokenizer=(tokenizer if args.tokenizer_mode == "proofread" else None),  # type: ignore[arg-type]
        warm_init_proofread_slots=(args.tokenizer_mode == "proofread"),
    ).to(device)

    optimizer = torch.optim.AdamW(_split_adamw_decay_groups(model, lr=args.lr, weight_decay=args.weight_decay))
    warmup_steps = max(1, int(round(args.max_steps * args.warmup_ratio)))

    def _lr_lambda(step: int) -> float:
        if step < warmup_steps:
            return float(step + 1) / float(warmup_steps)
        prog = float(step - warmup_steps) / float(max(1, args.max_steps - warmup_steps))
        return 0.08 + 0.92 * 0.5 * (1.0 + math.cos(math.pi * min(1.0, max(0.0, prog))))

    scheduler = torch.optim.lr_scheduler.LambdaLR(optimizer, _lr_lambda)

    suffix_tag = "" if args.tokenizer_mode == "proofread" else f"_{args.tokenizer_mode}"
    best_path = args.out_dir / f"novel_base_{args.arch}{suffix_tag}_best.pt"
    last_path = args.out_dir / f"novel_base_{args.arch}{suffix_tag}_last.pt"

    # Stratified val blocks: 1 block per val book across ALL 237 val books!
    val_blocks = list(
        iter_sqrt_weighted_packed_blocks(
            args.clean_zst,
            allowed_book_idxs=val_book_idxs,
            tokenizer=tokenizer,
            tokenizer_mode=args.tokenizer_mode,
            seq_len=args.seq_len,
            pass_seed=0,
            max_blocks=args.val_blocks,
            one_block_per_book=True,
        )
    )
    if not val_blocks:
        raise RuntimeError("Failed to materialize validation blocks from clean_zst")

    opt_step = 0
    best_val_loss = float("inf")
    latest_val: Dict[str, float] = {}

    if args.resume is not None and args.resume.is_file():
        blob = torch.load(str(args.resume), map_location="cpu", weights_only=True)
        own_sd = model.state_dict()
        with torch.no_grad():
            for k, v in blob["backbone_state_dict"].items():
                if k in own_sd and own_sd[k].shape == v.shape:
                    own_sd[k].copy_(v)
        if "optimizer_state_dict" in blob:
            optimizer.load_state_dict(blob["optimizer_state_dict"])
        if "scheduler_state_dict" in blob:
            scheduler.load_state_dict(blob["scheduler_state_dict"])
        opt_step = int(blob.get("global_step", 0))
        latest_val = dict(blob.get("val_metrics") or {})
        best_val_loss = float(blob.get("best_val_loss", latest_val.get("val_mlm_loss", float("inf"))))
        print(f"[CPT-RESUME] Resumed {args.resume} at step={opt_step} best_val_loss={best_val_loss:.4f}", flush=True)
    else:
        init_val = evaluate_cpt_validation(
            model=model,
            val_blocks=val_blocks,
            priority_cjk_ids=priority_cjk_ids,
            punct_and_nl_ids=punct_and_nl_ids,
            cjk_vocab_ids=cjk_vocab_ids,
            device=device,
            tokenizer_mode=args.tokenizer_mode,
            batch_size=min(args.batch_size, 16),
            use_amp=use_amp,
            amp_dtype=amp_dtype,
        )
        print(f"[CPT-INIT-VAL] {init_val} | val_blocks={len(val_blocks)}", flush=True)
        best_val_loss = float(init_val["val_mlm_loss"])
        latest_val = init_val
        if not best_path.is_file():
            save_cpt_checkpoint(
                best_path, model, args.arch, args.tokenizer_mode, step=0, metrics=init_val,
                split_meta=split_meta, best_val_loss=best_val_loss,
            )

    stream_ds = InterleavedNovelCPTStream(
        clean_zst_path=args.clean_zst,
        allowed_book_idxs=train_book_idxs,
        tokenizer_mode=args.tokenizer_mode,
        seq_len=args.seq_len,
        batch_size=args.batch_size,
        reservoir_blocks=args.reservoir_blocks,
        priority_cjk_ids=priority_cjk_ids,
        punct_and_nl_ids=punct_and_nl_ids,
        cjk_vocab_ids=cjk_vocab_ids,
        mlm_prob=args.mlm_prob,
        seed=args.seed + opt_step,
    )
    pin_mem = device.type == "cuda"
    try:
        loader = DataLoader(stream_ds, batch_size=None, num_workers=max(0, args.num_workers), pin_memory=pin_mem)
        batch_iter = iter(loader)
    except PermissionError:
        loader = DataLoader(stream_ds, batch_size=None, num_workers=0, pin_memory=pin_mem)
        batch_iter = iter(loader)

    model.train()
    optimizer.zero_grad(set_to_none=True)
    running_loss_t = torch.zeros((), dtype=torch.float32, device=device)
    win_micros = 0
    micro_step = 0
    accum = max(1, args.grad_accum_steps)
    t0 = time.perf_counter()

    while opt_step < args.max_steps:
        m_inp, m_lbl = next(batch_iter)
        m_inp = m_inp.to(device, non_blocking=pin_mem)
        m_lbl = m_lbl.to(device, non_blocking=pin_mem)
        attn_mask = (m_inp != PAD_ID).long()
        active_bool = m_lbl != -100
        if not bool(active_bool.any()):
            continue

        with torch.amp.autocast(device_type=device.type, dtype=amp_dtype, enabled=use_amp):
            logits_sel = model.forward_mlm_only(m_inp, attn_mask, masked_positions_bool=active_bool)
            loss = F.cross_entropy(logits_sel.float(), m_lbl[active_bool])

        scaler.scale(loss / accum).backward()
        running_loss_t += loss.detach().float()
        win_micros += 1
        micro_step += 1

        if micro_step % accum == 0:
            scaler.unscale_(optimizer)
            gn = torch.nn.utils.clip_grad_norm_(model.parameters(), max_norm=1.5)
            scaler.step(optimizer)
            scaler.update()
            optimizer.zero_grad(set_to_none=True)
            scheduler.step()
            opt_step += 1

            if opt_step == 1 or opt_step % args.log_every == 0 or opt_step == args.max_steps:
                last_l = float(loss.detach().item())
                if not math.isfinite(last_l):
                    raise FloatingPointError(f"Non-finite CPT loss at opt_step={opt_step}")
                avg_l = float((running_loss_t / max(1, win_micros)).item())
                running_loss_t.zero_()
                win_micros = 0
                print(
                    f"  [CPT {args.arch}/{args.tokenizer_mode} step={opt_step}/{args.max_steps}] "
                    f"({time.perf_counter()-t0:.1f}s) lr={scheduler.get_last_lr()[0]:.2e} "
                    f"loss={last_l:.4f} win_avg={avg_l:.4f} gnorm={float(gn):.3f}",
                    flush=True,
                )

            if opt_step % args.eval_every == 0 or opt_step == args.max_steps:
                latest_val = evaluate_cpt_validation(
                    model=model,
                    val_blocks=val_blocks,
                    priority_cjk_ids=priority_cjk_ids,
                    punct_and_nl_ids=punct_and_nl_ids,
                    cjk_vocab_ids=cjk_vocab_ids,
                    device=device,
                    tokenizer_mode=args.tokenizer_mode,
                    batch_size=min(args.batch_size, 16),
                    use_amp=use_amp,
                    amp_dtype=amp_dtype,
                )
                print(f"[CPT-VAL step={opt_step}] {latest_val}", flush=True)
                if latest_val["val_mlm_loss"] < best_val_loss:
                    best_val_loss = latest_val["val_mlm_loss"]
                    save_cpt_checkpoint(
                        best_path, model, args.arch, args.tokenizer_mode, step=opt_step,
                        metrics=latest_val, split_meta=split_meta, optimizer=optimizer,
                        scheduler=scheduler, best_val_loss=best_val_loss,
                    )
                    print(f"[CPT-CKPT] Updated best -> {best_path} (val_mlm_loss={best_val_loss:.4f})", flush=True)
                save_cpt_checkpoint(
                    last_path, model, args.arch, args.tokenizer_mode, step=opt_step,
                    metrics=latest_val, split_meta=split_meta, optimizer=optimizer,
                    scheduler=scheduler, best_val_loss=best_val_loss,
                )
                model.train()

    save_cpt_checkpoint(
        last_path, model, args.arch, args.tokenizer_mode, step=opt_step,
        metrics=latest_val, split_meta=split_meta, optimizer=optimizer,
        scheduler=scheduler, best_val_loss=best_val_loss,
    )
    print(f"[CPT-DONE] best={best_path} last={last_path} best_val_mlm_loss={best_val_loss:.4f}", flush=True)


if __name__ == "__main__":
    main()
