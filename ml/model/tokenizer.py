"""Pure-Python BERT BasicTokenizer + WordPiece tokenizer and deterministic chapter packer.

Designed for 100% bit-for-bit parity with Kotlin ``V9Tokenizer.kt`` and HuggingFace
``BertTokenizer`` (``junnyu/roformer_v2_chinese_char_small``, 12,000-token vocabulary),
with atomic recognition of custom entity/structural special tokens.
"""

from __future__ import annotations

import json
import os
import re
import unicodedata
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

HF_SNAPSHOT_DIR = Path(
    os.environ.get(
        "ROFORMER_V2_SMALL_DIR",
        str(
            Path.home()
            / ".cache/huggingface/hub/models--junnyu--roformer_v2_chinese_char_small/snapshots/da2234d6aef756525bb9622d2e9be18c1f4b2130"
        ),
    )
)
LOCAL_VOCAB_PATH = Path(__file__).resolve().parent / "vocab.txt"
DEFAULT_VOCAB_PATH = LOCAL_VOCAB_PATH if LOCAL_VOCAB_PATH.exists() else HF_SNAPSHOT_DIR / "vocab.txt"

SPECIAL_TOKENS: Dict[str, int] = {
    "[PAD]": 0,
    "[SINK]": 1,
    "[PARA]": 2,
    "[CTX_PREV]": 3,
    "[CTX_NEXT]": 4,
    "[ENT_PER]": 5,
    "[ENT_LOC]": 6,
    "[ENT_ORG]": 7,
    "[UNK]": 100,
    "[CLS]": 101,
    "[SEP]": 102,
    "[MASK]": 103,
}

PAD_ID = SPECIAL_TOKENS["[PAD]"]
SINK_ID = SPECIAL_TOKENS["[SINK]"]
PARA_ID = SPECIAL_TOKENS["[PARA]"]
CTX_PREV_ID = SPECIAL_TOKENS["[CTX_PREV]"]
CTX_NEXT_ID = SPECIAL_TOKENS["[CTX_NEXT]"]
ENT_PER_ID = SPECIAL_TOKENS["[ENT_PER]"]
ENT_LOC_ID = SPECIAL_TOKENS["[ENT_LOC]"]
ENT_ORG_ID = SPECIAL_TOKENS["[ENT_ORG]"]
UNK_ID = SPECIAL_TOKENS["[UNK]"]
CLS_ID = SPECIAL_TOKENS["[CLS]"]
SEP_ID = SPECIAL_TOKENS["[SEP]"]
MASK_ID = SPECIAL_TOKENS["[MASK]"]

TOKENS_PER_ADAPTIVE_SLOT = 28
TOKENS_PER_ADAPTIVE_SLOT_OMNIBUS = 96
OMNIBUS_RAW_BODY_TOKEN_THRESHOLD = 5500

# Atomic special-token matcher (longest literal match first).
_ATOMIC_SPECIAL_PATTERN = re.compile(
    "|".join(
        re.escape(tok)
        for tok in sorted(SPECIAL_TOKENS.keys(), key=len, reverse=True)
    )
)


def _is_whitespace(ch: str) -> bool:
    if ch in (" ", "\t", "\n", "\r"):
        return True
    return unicodedata.category(ch) == "Zs"


def _is_control(ch: str) -> bool:
    if ch in ("\t", "\n", "\r"):
        return False
    cat = unicodedata.category(ch)
    return cat.startswith("C")


def _is_punctuation(ch: str) -> bool:
    cp = ord(ch)
    if (
        (33 <= cp <= 47)
        or (58 <= cp <= 64)
        or (91 <= cp <= 96)
        or (123 <= cp <= 126)
    ):
        return True
    return unicodedata.category(ch).startswith("P")


def _is_chinese_char(cp: int) -> bool:
    return (
        (0x4E00 <= cp <= 0x9FFF)
        or (0x3400 <= cp <= 0x4DBF)
        or (0x20000 <= cp <= 0x2A6DF)
        or (0x2A700 <= cp <= 0x2B73F)
        or (0x2B740 <= cp <= 0x2B81F)
        or (0x2B820 <= cp <= 0x2CEAF)
        or (0xF900 <= cp <= 0xFAFF)
        or (0x2F800 <= cp <= 0x2FA1F)
    )


def _clean_text(text: str) -> str:
    out: List[str] = []
    for ch in text:
        cp = ord(ch)
        if cp == 0 or cp == 0xFFFD or _is_control(ch):
            continue
        if _is_whitespace(ch):
            out.append(" ")
        else:
            out.append(ch)
    return "".join(out)


def _tokenize_chinese_chars(text: str) -> str:
    out: List[str] = []
    for ch in text:
        if _is_chinese_char(ord(ch)):
            out.append(" ")
            out.append(ch)
            out.append(" ")
        else:
            out.append(ch)
    return "".join(out)


def _run_strip_accents(text: str) -> str:
    decomposed = unicodedata.normalize("NFD", text)
    return "".join(ch for ch in decomposed if unicodedata.category(ch) != "Mn")


def _run_split_on_punc(text: str) -> List[str]:
    if not text:
        return []
    tokens: List[List[str]] = []
    start_new_word = True
    for ch in text:
        if _is_punctuation(ch):
            tokens.append([ch])
            start_new_word = True
        else:
            if start_new_word:
                tokens.append([])
                start_new_word = False
            tokens[-1].append(ch)
    return ["".join(chars) for chars in tokens]


def _whitespace_tokenize(text: str) -> List[str]:
    text = text.strip()
    if not text:
        return []
    return text.split()


class V9Tokenizer:
    """Pure-Python BERT BasicTokenizer + WordPiece with atomic entity tokens and chapter packing."""

    def __init__(
        self,
        vocab_path: str | os.PathLike[str] | None = None,
        do_lower_case: bool = True,
        max_input_chars_per_word: int = 100,
    ) -> None:
        resolved = Path(vocab_path) if vocab_path is not None else DEFAULT_VOCAB_PATH
        if not resolved.exists() and HF_SNAPSHOT_DIR.joinpath("vocab.txt").exists():
            resolved = HF_SNAPSHOT_DIR / "vocab.txt"
        self.vocab_path = resolved
        self.do_lower_case = do_lower_case
        self.max_input_chars_per_word = max_input_chars_per_word

        self.id_to_token: List[str] = []
        self.vocab: Dict[str, int] = {}
        with open(resolved, "r", encoding="utf-8") as f:
            for idx, line in enumerate(f):
                tok = line.rstrip("\r\n")
                self.id_to_token.append(tok)
                self.vocab[tok] = idx

        if len(self.id_to_token) != 12000:
            raise ValueError(f"Expected 12000 tokens in vocab.txt, got {len(self.id_to_token)}")

        # Register custom special token slots deterministically.
        for tok, idx in SPECIAL_TOKENS.items():
            prev = self.id_to_token[idx]
            if idx not in (PAD_ID, UNK_ID, CLS_ID, SEP_ID, MASK_ID) and not prev.startswith("[unused"):
                raise ValueError(f"Refusing to overwrite active vocab slot {idx} ({prev!r}) with {tok!r}")
            if prev != tok:
                self.vocab.pop(prev, None)
            self.vocab[tok] = idx
            self.id_to_token[idx] = tok

    @property
    def vocab_size(self) -> int:
        return len(self.id_to_token)

    def _basic_tokenize(self, text: str) -> List[str]:
        text = _clean_text(text)
        text = _tokenize_chinese_chars(text)
        orig_tokens = _whitespace_tokenize(text)
        split_tokens: List[str] = []
        for token in orig_tokens:
            if self.do_lower_case:
                token = token.lower()
                token = _run_strip_accents(token)
            split_tokens.extend(_run_split_on_punc(token))
        return _whitespace_tokenize(" ".join(split_tokens))

    def _wordpiece_tokenize(self, word: str) -> List[str]:
        if len(word) > self.max_input_chars_per_word:
            return ["[UNK]"]
        sub_tokens: List[str] = []
        start = 0
        n = len(word)
        while start < n:
            end = n
            cur_substr: Optional[str] = None
            while start < end:
                substr = word[start:end]
                if start > 0:
                    substr = "##" + substr
                if substr in self.vocab:
                    cur_substr = substr
                    break
                end -= 1
            if cur_substr is None:
                return ["[UNK]"]
            sub_tokens.append(cur_substr)
            start = end
        return sub_tokens

    def tokenize(self, text: str, allow_special_tokens: bool = False) -> List[str]:
        """Tokenize text into WordPiece tokens, preserving atomic special tokens only when enabled."""
        if not text:
            return []
        tokens: List[str] = []
        if not allow_special_tokens:
            for basic_tok in self._basic_tokenize(text):
                tokens.extend(self._wordpiece_tokenize(basic_tok))
            return tokens
        pos = 0
        for m in _ATOMIC_SPECIAL_PATTERN.finditer(text):
            if m.start() > pos:
                chunk = text[pos : m.start()]
                for basic_tok in self._basic_tokenize(chunk):
                    tokens.extend(self._wordpiece_tokenize(basic_tok))
            tokens.append(m.group(0))
            pos = m.end()
        if pos < len(text):
            chunk = text[pos:]
            for basic_tok in self._basic_tokenize(chunk):
                tokens.extend(self._wordpiece_tokenize(basic_tok))
        return tokens

    def convert_tokens_to_ids(self, tokens: Sequence[str]) -> List[int]:
        return [self.vocab.get(tok, UNK_ID) for tok in tokens]

    def encode(self, text: str, allow_special_tokens: bool = False) -> List[int]:
        """Encode plain text (without CLS/SEP) into token IDs."""
        return self.convert_tokens_to_ids(self.tokenize(text, allow_special_tokens=allow_special_tokens))

    def pack_chapter(
        self,
        prev_tail: Optional[str],
        paragraphs: Sequence[str],
        next_head: Optional[str],
        max_seq_len: int = 1280,
        max_paras: int = 96,
        pad_to_max_len: bool = False,
        pad_to_max_paras: bool = False,
    ) -> Dict[str, object]:
        """Pack previous tail, chapter paragraphs, and next head into model inputs.

        Deterministic packing algorithm shared with Kotlin ``V9Tokenizer.kt``:
        1. Tokenize ``prev_tail`` (keep last <=160 tokens), ``next_head`` (keep first <=160 tokens),
           and each paragraph in ``paragraphs``.
        2. Check whether the sequence fits in ``max_seq_len`` at ``min(len(paragraphs), max_paras)``.
           When overflowing ``max_seq_len``, shrink context tokens to <=120 first and compute an
           adaptive paragraph slot cap ``min(max_paras, max(12, est_body_budget // 28))`` so long
           chapters merge into coherent multi-sentence slots instead of 8-token stubs.
        3. While ``len(paragraphs) > effective_max_paras``, greedily merge consecutive pair ``(i, i+1)``
           minimizing ``(len[i] + len[i+1], max(len[i], len[i+1]), i)``.
        4. If still over ``max_seq_len``, allocate paragraph body budgets proportionally (reserving
           >=16 tokens per slot when budget permits) and slice oversized slots as a pure contiguous
           prefix ``pt[:cap]``.
        """
        if max_seq_len < 4:
            raise ValueError(f"max_seq_len must be >= 4, got {max_seq_len}")
        if max_paras < 1:
            raise ValueError(f"max_paras must be >= 1, got {max_paras}")

        prev_toks = self.encode(prev_tail) if prev_tail else []
        if len(prev_toks) > 160:
            prev_toks = prev_toks[-160:]

        next_toks = self.encode(next_head) if next_head else []
        if len(next_toks) > 160:
            next_toks = next_toks[:160]

        para_toks_list: List[List[int]] = [self.encode(p) for p in paragraphs]
        para_spans: List[List[int]] = [[i, i + 1] for i in range(len(para_toks_list))]
        raw_para_count = len(para_toks_list)

        raw_body_tokens = sum(len(pt) for pt in para_toks_list)
        initial_num_slots = min(raw_para_count, max_paras)
        fits_without_truncation = (
            2 + initial_num_slots + len(prev_toks) + raw_body_tokens + len(next_toks)
        ) <= max_seq_len

        if fits_without_truncation:
            effective_max_paras = max_paras
        else:
            if len(prev_toks) > 120:
                prev_toks = prev_toks[-120:]
            if len(next_toks) > 120:
                next_toks = next_toks[:120]
            est_body_budget = max(0, max_seq_len - 2 - len(prev_toks) - len(next_toks))
            is_omnibus = (
                raw_body_tokens > OMNIBUS_RAW_BODY_TOKEN_THRESHOLD
                and raw_body_tokens > 2 * max(1, est_body_budget)
            )
            tokens_per_slot = TOKENS_PER_ADAPTIVE_SLOT_OMNIBUS if is_omnibus else TOKENS_PER_ADAPTIVE_SLOT
            effective_max_paras = min(max_paras, max(1, max_seq_len - 2), max(12, est_body_budget // tokens_per_slot))

        # Step 2: Merge shortest consecutive short paragraphs iteratively until P <= effective_max_paras.
        while len(para_toks_list) > effective_max_paras:
            best_i = 0
            best_key = (
                len(para_toks_list[0]) + len(para_toks_list[1]),
                max(len(para_toks_list[0]), len(para_toks_list[1])),
                0,
            )
            for i in range(1, len(para_toks_list) - 1):
                key = (
                    len(para_toks_list[i]) + len(para_toks_list[i + 1]),
                    max(len(para_toks_list[i]), len(para_toks_list[i + 1])),
                    i,
                )
                if key < best_key:
                    best_key = key
                    best_i = i
            para_toks_list[best_i] = para_toks_list[best_i] + para_toks_list[best_i + 1]
            del para_toks_list[best_i + 1]
            para_spans[best_i] = [para_spans[best_i][0], para_spans[best_i + 1][1]]
            del para_spans[best_i + 1]

        num_paras = len(para_toks_list)
        overhead = 2 + num_paras  # [CTX_PREV], [CTX_NEXT], and P x [PARA]
        total_len = overhead + len(prev_toks) + sum(len(pt) for pt in para_toks_list) + len(next_toks)

        # Step 3: Budget management when exceeding max_seq_len.
        if total_len > max_seq_len:
            if len(prev_toks) > 120:
                prev_toks = prev_toks[-120:]
            if len(next_toks) > 120:
                next_toks = next_toks[:120]
            total_len = overhead + len(prev_toks) + sum(len(pt) for pt in para_toks_list) + len(next_toks)

        was_truncated = (total_len > max_seq_len) or (
            raw_para_count > effective_max_paras and effective_max_paras < max_paras
        )

        if total_len > max_seq_len:
            # Guard extreme tiny max_seq_len cases where even 120+120+overhead > max_seq_len.
            if overhead + len(prev_toks) + len(next_toks) > max_seq_len:
                ctx_budget = max(0, max_seq_len - overhead)
                prev_cap = min(len(prev_toks), ctx_budget // 2)
                next_cap = min(len(next_toks), ctx_budget - prev_cap)
                prev_toks = prev_toks[-prev_cap:] if prev_cap > 0 else []
                next_toks = next_toks[:next_cap] if next_cap > 0 else []

            para_budget = max(0, max_seq_len - overhead - len(prev_toks) - len(next_toks))
            if num_paras > 0:
                para_toks_list = _allocate_and_slice_paragraphs(para_toks_list, para_budget)

        # Assemble final packed sequence.
        input_ids: List[int] = [CTX_PREV_ID]
        segment_ids: List[int] = [1]
        for tid in prev_toks:
            input_ids.append(tid)
            segment_ids.append(1)

        para_positions: List[int] = []
        for pt in para_toks_list:
            para_positions.append(len(input_ids))
            input_ids.append(PARA_ID)
            segment_ids.append(2)
            for tid in pt:
                input_ids.append(tid)
                segment_ids.append(2)

        input_ids.append(CTX_NEXT_ID)
        segment_ids.append(3)
        for tid in next_toks:
            input_ids.append(tid)
            segment_ids.append(3)

        actual_seq_len = len(input_ids)
        attention_mask: List[int] = [1] * actual_seq_len
        para_mask: List[float] = [1.0] * num_paras

        if pad_to_max_len and actual_seq_len < max_seq_len:
            pad_n = max_seq_len - actual_seq_len
            input_ids.extend([PAD_ID] * pad_n)
            attention_mask.extend([0] * pad_n)
            segment_ids.extend([0] * pad_n)

        if pad_to_max_paras and num_paras < max_paras:
            pad_p = max_paras - num_paras
            para_positions.extend([0] * pad_p)
            para_mask.extend([0.0] * pad_p)

        return {
            "input_ids": input_ids,
            "attention_mask": attention_mask,
            "segment_ids": segment_ids,
            "para_positions": para_positions,
            "para_mask": para_mask,
            "para_spans": para_spans,
            "actual_seq_len": actual_seq_len,
            "actual_num_paras": num_paras,
            "was_truncated": bool(was_truncated),
        }


def _allocate_and_slice_paragraphs(
    para_toks_list: List[List[int]],
    budget: int,
    min_tokens_per_para: int = 16,
) -> List[List[int]]:
    """Allocate integer token budgets proportionally with pure contiguous prefix slicing."""
    num_paras = len(para_toks_list)
    lengths = [len(pt) for pt in para_toks_list]
    total_tokens = sum(lengths)
    if total_tokens <= budget:
        return para_toks_list
    if budget <= 0 or num_paras == 0:
        return [[] for _ in para_toks_list]

    base = [min(length, min_tokens_per_para) for length in lengths]
    sum_base = sum(base)
    if sum_base <= budget:
        alloc = list(base)
        rem_budget = budget - sum_base
    else:
        alloc = [0] * num_paras
        rem_budget = budget

    if rem_budget > 0:
        needs = [lengths[i] - alloc[i] for i in range(num_paras)]
        total_need = sum(needs)
        if total_need > 0:
            remainders: List[Tuple[int, int]] = []
            used = 0
            for i in range(num_paras):
                need = needs[i]
                if need <= 0:
                    remainders.append((0, i))
                    continue
                numer = rem_budget * need
                extra = numer // total_need
                rem = numer % total_need
                alloc[i] += extra
                used += extra
                remainders.append((rem, i))

            leftover = rem_budget - used
            if leftover > 0:
                # Deterministic tie-breaking: larger remainder first, then smaller index.
                remainders.sort(key=lambda item: (-item[0], item[1]))
                for _, idx in remainders:
                    if leftover <= 0:
                        break
                    if alloc[idx] < lengths[idx]:
                        alloc[idx] += 1
                        leftover -= 1

    sliced: List[List[int]] = []
    for pt, cap in zip(para_toks_list, alloc):
        if cap <= 0:
            sliced.append([])
        elif len(pt) <= cap:
            sliced.append(pt)
        else:
            sliced.append(pt[:cap])
    return sliced


_DEFAULT_TOKENIZER: Optional[V9Tokenizer] = None


def get_default_tokenizer() -> V9Tokenizer:
    global _DEFAULT_TOKENIZER
    if _DEFAULT_TOKENIZER is None:
        _DEFAULT_TOKENIZER = V9Tokenizer()
    return _DEFAULT_TOKENIZER


def pack_chapter(
    prev_tail: Optional[str],
    paragraphs: Sequence[str],
    next_head: Optional[str],
    max_seq_len: int = 1280,
    max_paras: int = 96,
    pad_to_max_len: bool = False,
    pad_to_max_paras: bool = False,
) -> Dict[str, object]:
    """Module-level convenience wrapper for :meth:`V9Tokenizer.pack_chapter`."""
    return get_default_tokenizer().pack_chapter(
        prev_tail=prev_tail,
        paragraphs=paragraphs,
        next_head=next_head,
        max_seq_len=max_seq_len,
        max_paras=max_paras,
        pad_to_max_len=pad_to_max_len,
        pad_to_max_paras=pad_to_max_paras,
    )


def export_golden_cases(
    corpus_path: str | os.PathLike[str] = os.environ.get("GOLDEN_CORPUS_JSON", ""),
    out_path: str | os.PathLike[str] = Path(__file__).resolve().parent / "golden_tokenizer_cases.json",
    num_cases: int = 100,
) -> Path:
    """Export 100 diverse real chapters packed at 1280 and 4096 for Kotlin parity testing."""
    if not corpus_path:
        raise ValueError("Provide corpus_path or set GOLDEN_CORPUS_JSON env var")
    tok = get_default_tokenizer()
    with open(corpus_path, "r", encoding="utf-8") as f:
        books = json.load(f)["books"]

    # Pick 100 chapters spread deterministically across books and lengths (including >96 para and long chapters).
    candidates = []
    for b_idx, book in enumerate(books):
        chapters = book.get("chapters", [])
        for c_idx, ch in enumerate(chapters):
            prev_text = chapters[c_idx - 1]["text"] if c_idx > 0 else ""
            next_text = chapters[c_idx + 1]["text"] if c_idx + 1 < len(chapters) else ""
            paras = [p.strip() for p in ch["text"].splitlines() if p.strip()]
            if not paras:
                continue
            candidates.append(
                {
                    "book_idx": b_idx,
                    "book_title": book.get("title", ""),
                    "genre": book.get("genre", ""),
                    "chapter_index": ch.get("index", c_idx),
                    "chapter_title": ch.get("title", ""),
                    "prev_tail": prev_text[-800:] if prev_text else "",
                    "paragraphs": paras,
                    "next_head": next_text[:800] if next_text else "",
                    "para_count": len(paras),
                    "char_len": len(ch["text"]),
                }
            )

    # Select deterministically: ensure first/last chapters (empty prev/next), >96 para chapters,
    # >4096 token chapters, and evenly spaced chapters across the 200 books.
    selected_indices: List[int] = []
    seen = set()

    def add_idx(idx: int) -> None:
        if idx not in seen and len(selected_indices) < num_cases:
            seen.add(idx)
            selected_indices.append(idx)

    # 1. Include boundary chapters with empty prev_tail / empty next_head
    for i, c in enumerate(candidates):
        if c["prev_tail"] == "" and len(selected_indices) < 5:
            add_idx(i)
    for i, c in enumerate(candidates):
        if c["next_head"] == "" and len(selected_indices) < 10:
            add_idx(i)
    # 2. Include short chapters (< 1100 chars) so golden cases also verify non-truncated <1280 packing
    short_ch = [i for i, c in enumerate(candidates) if c["char_len"] < 1100]
    for k in range(min(10, len(short_ch))):
        add_idx(short_ch[(k * len(short_ch)) // min(10, len(short_ch))])
    # 3. Include high-paragraph-count chapters (> 96 paras) to test merging parity
    over_96 = [i for i, c in enumerate(candidates) if c["para_count"] > 96]
    if over_96:
        n_o96 = min(20, len(over_96))
        for k in range(n_o96):
            add_idx(over_96[(k * len(over_96)) // n_o96])
    # 4. Include very long chapters (> 5000 chars) to test truncation parity at 4096 as well as 1280
    long_ch = [i for i, c in enumerate(candidates) if c["char_len"] > 5000]
    if long_ch:
        n_lng = min(15, len(long_ch))
        for k in range(n_lng):
            add_idx(long_ch[(k * len(long_ch)) // n_lng])
    # 5. Fill remaining slots evenly across the full candidate list
    step = max(1, len(candidates) // num_cases)
    pos = 0
    while len(selected_indices) < num_cases and pos < len(candidates):
        add_idx(pos)
        pos += step
    for i in range(len(candidates)):
        if len(selected_indices) >= num_cases:
            break
        add_idx(i)

    cases = []
    for case_id, idx in enumerate(selected_indices):
        c = candidates[idx]
        packed_1280 = tok.pack_chapter(
            prev_tail=c["prev_tail"],
            paragraphs=c["paragraphs"],
            next_head=c["next_head"],
            max_seq_len=1280,
            max_paras=96,
            pad_to_max_len=False,
            pad_to_max_paras=False,
        )
        packed_4096 = tok.pack_chapter(
            prev_tail=c["prev_tail"],
            paragraphs=c["paragraphs"],
            next_head=c["next_head"],
            max_seq_len=4096,
            max_paras=96,
            pad_to_max_len=False,
            pad_to_max_paras=False,
        )
        cases.append(
            {
                "case_id": case_id,
                "book_title": c["book_title"],
                "genre": c["genre"],
                "chapter_index": c["chapter_index"],
                "chapter_title": c["chapter_title"],
                "prev_tail": c["prev_tail"],
                "paragraphs": c["paragraphs"],
                "next_head": c["next_head"],
                "packed_1280": packed_1280,
                "packed_4096": packed_4096,
            }
        )

    payload = {
        "schema_version": 1,
        "vocab_size": tok.vocab_size,
        "special_tokens": SPECIAL_TOKENS,
        "num_cases": len(cases),
        "cases": cases,
    }
    out_file = Path(out_path)
    out_file.parent.mkdir(parents=True, exist_ok=True)
    with open(out_file, "w", encoding="utf-8") as f:
        json.dump(payload, f, ensure_ascii=False)
    return out_file
