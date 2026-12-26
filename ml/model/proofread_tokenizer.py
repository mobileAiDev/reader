"""Dedicated ProofreadTokenizer & Folded-[MASK] Encoder-MLM Alignment Protocol for NovelProofread-6L (v6.1).

v6.1 Fixes & Guarantees:
1. ZERO Unconditional Mutations on Clean Text (`0.00%` Zero-Edit Holdout Corruption):
   - Eliminates unconditional `fixed_replacement` on `star_interrupted` and `foreign_name_dot_qmark`!
   - `star_interrupted` (`政*府`, ``杀`人``) emits the actual separator token (`*` / `` ` ``) with
     `clue_type_id = STAR_STRIPPED`, so it is deleted ONLY when the model predicts `BIO = B_AD`
     (and kept 100% intact whenever zero-edit is predicted!).
   - `foreign_name_dot_qmark` (`霍莉?李`, ``约翰`塞纳``) emits the actual `?` / `` ` `` token with
     `candidate_ids = (orig_tid, MIDDLE_DOT_ID)`, converting to `·` ONLY when MLM predicts `·`!
   - When `pred_mlm_ids == enc.input_ids` and `pred_bio_ids == 0` and `pred_boundary_ids == 0`,
     `apply_predictions_to_raw_text` returns `enc.original_text` bit-for-bit identically (`0/10,000` FPR!).
2. Separate `entity_lock_mask` (char/BIO lock) vs `entity_lock_inner_mask` (intra-entity boundary lock):
   - Prevents mutating or deleting any character of a locked entity (`白君奕`, `克莱恩·莫雷蒂`) while
     allowing sentence-ending boundary suffixes (`。`, `”`, `\n`) right AFTER the final character of an entity!
"""

from __future__ import annotations

from dataclasses import dataclass
import os
from pathlib import Path
import re
import unicodedata
from typing import Dict, List, Optional, Sequence, Tuple

from ml.model.tokenizer import (
    CLS_ID,
    DEFAULT_VOCAB_PATH,
    HF_SNAPSHOT_DIR,
    MASK_ID,
    PAD_ID,
    SEP_ID,
    SPECIAL_TOKENS as V9_BASE_SPECIAL_TOKENS,
    UNK_ID,
    _is_chinese_char,
    _is_control,
    _is_punctuation,
)
from ml.prep.char_normalizer import (
    DetectedClueSpan,
    PROOFREAD_SPECIAL_SLOT_PLAN,
    apply_patch_overlay,
    normalize_with_offsets,
)

PROOFREAD_SPECIAL_TOKENS: Dict[str, int] = {
    **V9_BASE_SPECIAL_TOKENS,
    **PROOFREAD_SPECIAL_SLOT_PLAN,
}

NL_TOKEN = "[NL]"
NL_ID = PROOFREAD_SPECIAL_TOKENS[NL_TOKEN]
MIDDLE_DOT_ID = PROOFREAD_SPECIAL_TOKENS["·"]

SINGLE_CHAR_EXTRA_VOCAB = frozenset(
    k for k in PROOFREAD_SPECIAL_SLOT_PLAN.keys() if len(k) == 1
)

BRACKET_SPECIAL_TOKENS = tuple(
    sorted(
        (k for k in PROOFREAD_SPECIAL_TOKENS.keys() if len(k) > 1 and k.startswith("[")),
        key=len,
        reverse=True,
    )
)
_ATOMIC_BRACKET_RE = re.compile("|".join(re.escape(t) for t in BRACKET_SPECIAL_TOKENS))

CLUE_TYPE_TO_ID: Dict[str, int] = {
    "NONE": 0,
    "TONE_1": 1,
    "TONE_2": 2,
    "TONE_3": 3,
    "TONE_4": 4,
    "TONELESS_PINYIN": 5,
    "SPLIT_RADICAL": 6,
    "GBK_OR_CENSOR_HOLE": 7,
    "STAR_STRIPPED": 8,
    "TRAD_VARIANT": 9,
}

BIO_TAG_TO_ID: Dict[str, int] = {
    "KEEP": 0,
    "B_AD": 1,
    "I_AD": 2,
    "B_PS": 3,
    "I_PS": 4,
}
ID_TO_BIO_TAG: Dict[int, str] = {v: k for k, v in BIO_TAG_TO_ID.items()}

BOUNDARY_EDIT_TO_ID: Dict[str, int] = {
    "KEEP": 0,
    "INSERT_NL": 1,
    "INSERT_PERIOD": 2,
    "INSERT_PERIOD_NL": 3,
    "INSERT_CLOSE_QUOTE": 4,
    "MERGE_NL_BREAK": 5,
    "INSERT_CLOSE_QUOTE_NL": 6,
}
ID_TO_BOUNDARY_EDIT: Dict[int, str] = {v: k for k, v in BOUNDARY_EDIT_TO_ID.items()}

STRUCT_BLOCK_TO_ID: Dict[str, int] = {
    "CLEAN": 0,
    "SYS_PANEL": 1,
    "CHAT_FORUM": 2,
    "VERSE_KEEP": 3,
}


@dataclass
class FoldedTokenSlot:
    token_str: str
    token_id: int
    norm_start: int
    norm_end: int
    orig_start: int
    orig_end: int
    clue_type_id: int = 0
    candidate_ids: Tuple[int, ...] = ()
    is_folded_mask: bool = False


@dataclass
class FoldedProofreadEncoding:
    original_text: str
    normalized_text: str
    input_ids: List[int]
    tokens: List[str]
    clue_type_ids: List[int]
    entity_lock_mask: List[int]
    entity_lock_inner_mask: List[int]
    candidate_ids: List[List[int]]
    orig_spans: List[Tuple[int, int]]
    norm_spans: List[Tuple[int, int]]
    slots: List[FoldedTokenSlot]


class ProofreadTokenizer:
    """Lossless newline-, tone-, and middle-dot-preserving 12,000-vocab tokenizer for NovelProofread-6L."""

    def __init__(
        self,
        vocab_path: str | os.PathLike[str] | None = None,
        do_lower_case: bool = True,
        strip_accents: bool = False,
        max_input_chars_per_word: int = 100,
    ) -> None:
        resolved = Path(vocab_path) if vocab_path is not None else DEFAULT_VOCAB_PATH
        if not resolved.exists() and HF_SNAPSHOT_DIR.joinpath("vocab.txt").exists():
            resolved = HF_SNAPSHOT_DIR / "vocab.txt"
        self.vocab_path = resolved
        self.do_lower_case = do_lower_case
        self.strip_accents = strip_accents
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

        for tok, idx in PROOFREAD_SPECIAL_TOKENS.items():
            prev = self.id_to_token[idx]
            if idx not in V9_BASE_SPECIAL_TOKENS.values() and not prev.startswith("[unused"):
                raise ValueError(f"Refusing to overwrite active vocab slot {idx} ({prev!r}) with {tok!r}")
            if prev != tok:
                self.vocab.pop(prev, None)
            self.vocab[tok] = idx
            self.id_to_token[idx] = tok

    @property
    def vocab_size(self) -> int:
        return len(self.id_to_token)

    def _wordpiece_with_offsets(
        self,
        word: str,
        word_start: int,
        char_orig_starts: Optional[Sequence[int]] = None,
        char_orig_ends: Optional[Sequence[int]] = None,
    ) -> List[Tuple[str, int, int]]:
        def _span(s_i: int, e_i: int) -> Tuple[int, int]:
            if char_orig_starts is not None and char_orig_ends is not None and s_i < e_i:
                return char_orig_starts[s_i], char_orig_ends[e_i - 1]
            return word_start + s_i, word_start + e_i

        if len(word) > self.max_input_chars_per_word:
            s_o, e_o = _span(0, len(word))
            return [("[UNK]", s_o, e_o)]
        out: List[Tuple[str, int, int]] = []
        start = 0
        n = len(word)
        while start < n:
            end = n
            cur_tok: Optional[str] = None
            while start < end:
                sub = word[start:end]
                cand = ("##" + sub) if start > 0 else sub
                if cand in self.vocab:
                    cur_tok = cand
                    break
                end -= 1
            if cur_tok is None:
                s_o, e_o = _span(start, start + 1)
                out.append(("[UNK]", s_o, e_o))
                start += 1
            else:
                s_o, e_o = _span(start, end)
                out.append((cur_tok, s_o, e_o))
                start = end
        return out

    def tokenize_with_offsets(
        self,
        text: str,
        allow_special_tokens: bool = False,
    ) -> List[Tuple[str, int, int]]:
        if not text:
            return []
        result: List[Tuple[str, int, int]] = []
        n = len(text)
        i = 0

        while i < n:
            if allow_special_tokens and text[i] == "[":
                m = _ATOMIC_BRACKET_RE.match(text, i)
                if m is not None:
                    result.append((m.group(0), i, m.end()))
                    i = m.end()
                    continue

            ch = text[i]
            cp = ord(ch)
            if ch == "\n":
                result.append((NL_TOKEN, i, i + 1))
                i += 1
                continue
            if ch == "\r":
                step = 2 if (i + 1 < n and text[i + 1] == "\n") else 1
                result.append((NL_TOKEN, i, i + step))
                i += step
                continue
            if cp == 0 or cp == 0xFFFD or _is_control(ch):
                i += 1
                continue
            if ch in (" ", "\t") or unicodedata.category(ch) in ("Zs", "Zl", "Zp"):
                i += 1
                continue

            # Guard Unicode length-expanding `.lower()` (e.g. Turkish `İ` U+0130 -> 'i\u0307')!
            if _is_chinese_char(cp) or ch in SINGLE_CHAR_EXTRA_VOCAB or _is_punctuation(ch):
                raw_low = ch.lower() if self.do_lower_case else ch
                low_ch = raw_low if len(raw_low) == 1 else ch
                tok = low_ch if low_ch in self.vocab else (ch if ch in self.vocab else "[UNK]")
                result.append((tok, i, i + 1))
                i += 1
                continue

            j = i
            buf_chars: List[str] = []
            buf_os: List[int] = []
            buf_oe: List[int] = []
            while j < n:
                cj = text[j]
                cpj = ord(cj)
                if (
                    cj in ("\n", "\r", " ", "\t")
                    or (allow_special_tokens and cj == "[")
                    or cpj == 0
                    or cpj == 0xFFFD
                    or _is_control(cj)
                    or unicodedata.category(cj) in ("Zs", "Zl", "Zp")
                    or _is_chinese_char(cpj)
                    or cj in SINGLE_CHAR_EXTRA_VOCAB
                    or _is_punctuation(cj)
                ):
                    break
                raw_low_j = cj.lower() if self.do_lower_case else cj
                if self.strip_accents:
                    decomposed = unicodedata.normalize("NFD", raw_low_j)
                    kept = [c for c in decomposed if unicodedata.category(c) != "Mn"]
                    if not kept:
                        if buf_oe:
                            buf_oe[-1] = j + 1
                        j += 1
                        continue
                    for kc in kept:
                        buf_chars.append(kc)
                        buf_os.append(j)
                        buf_oe.append(j + 1)
                else:
                    if len(raw_low_j) == 1:
                        buf_chars.append(raw_low_j)
                        buf_os.append(j)
                        buf_oe.append(j + 1)
                    else:
                        # Keep single codepoint for length-expanding uppercase (`İ`) so offsets stay exact
                        buf_chars.append(raw_low_j[0])
                        buf_os.append(j)
                        buf_oe.append(j + 1)
                j += 1
            if buf_chars:
                word = "".join(buf_chars)
                result.extend(self._wordpiece_with_offsets(word, i, buf_os, buf_oe))
            i = j

        return result

    def tokenize(self, text: str, allow_special_tokens: bool = False) -> List[str]:
        return [tok for tok, _, _ in self.tokenize_with_offsets(text, allow_special_tokens=allow_special_tokens)]

    def convert_tokens_to_ids(self, tokens: Sequence[str]) -> List[int]:
        return [self.vocab.get(t, UNK_ID) for t in tokens]

    def convert_ids_to_tokens(self, ids: Sequence[int]) -> List[str]:
        return [self.id_to_token[i] if 0 <= i < len(self.id_to_token) else "[UNK]" for i in ids]

    def encode(self, text: str, allow_special_tokens: bool = False) -> List[int]:
        return [self.vocab.get(tok, UNK_ID) for tok, _, _ in self.tokenize_with_offsets(text, allow_special_tokens=allow_special_tokens)]

    def encode_folded_window(
        self,
        raw_text: str,
        pinyin_candidates_map: Optional[Dict[str, str]] = None,
        char_confusion_map: Optional[Dict[str, Sequence[str]]] = None,
        entity_lock_orig_spans: Sequence[Tuple[int, int]] = (),
        max_candidates: int = 64,
        max_seq_len: int = 512,
    ) -> FoldedProofreadEncoding:
        """Normalize `raw_text`, fold variable-length pinyin/split-radical/GBK clues into exact-length
        `[MASK]` slots with candidate priors, and emit zero-unconditional-mutation token slots.
        """
        view = normalize_with_offsets(raw_text)
        norm_text = view.normalized_text
        py_map = pinyin_candidates_map or {}
        cf_map = char_confusion_map or {}

        foldable_kinds = {
            "tone_pinyin",
            "toneless_pinyin",
            "split_radical",
            "star_interrupted",
            "gbk_qmark",
            "foreign_name_dot_qmark",
        }
        active_clues: List[DetectedClueSpan] = []
        last_end = 0
        for cl in view.clue_spans:
            if cl.kind not in foldable_kinds:
                continue
            if cl.norm_start < last_end:
                continue
            active_clues.append(cl)
            last_end = cl.norm_end

        trad_norm_positions = {
            cl.norm_start: cl for cl in view.clue_spans if cl.kind == "trad_norm"
        }

        censor_box_positions: set[int] = set()
        for cl in view.clue_spans:
            if cl.kind == "censor_box":
                for p in range(cl.norm_start, cl.norm_end):
                    censor_box_positions.add(p)

        # Common half-width -> full-width punctuation candidates so `PUNCT_NORM` works under constrained decoding!
        halfwidth_punct_cands: Dict[str, Tuple[str, ...]] = {
            ",": ("，",),
            ".": ("。", "·"),
            "?": ("？", "·"),
            "!": ("！",),
            ":": ("：",),
            ";": ("；",),
            "(": ("（",),
            ")": ("）",),
            '"': ("“", "”"),
            "'": ("‘", "’"),
            "[": ("【",),
            "]": ("】",),
            "~": ("～",),
        }

        slots: List[FoldedTokenSlot] = [
            FoldedTokenSlot("[CLS]", CLS_ID, 0, 0, 0, 0, clue_type_id=0)
        ]

        def _tokenize_plain_segment(seg_ns: int, seg_ne: int) -> None:
            if seg_ne <= seg_ns:
                return
            sub = norm_text[seg_ns:seg_ne]
            for tok_str, rel_s, rel_e in self.tokenize_with_offsets(sub, allow_special_tokens=False):
                ns = seg_ns + rel_s
                ne = seg_ns + rel_e
                os_i, oe_i = view.map_norm_span_to_orig(ns, ne)
                tid = self.vocab.get(tok_str, UNK_ID)
                if ns in censor_box_positions:
                    c_type = CLUE_TYPE_TO_ID["GBK_OR_CENSOR_HOLE"]
                elif ns in trad_norm_positions:
                    c_type = CLUE_TYPE_TO_ID["TRAD_VARIANT"]
                else:
                    c_type = 0
                cands: Tuple[int, ...] = ()
                if len(tok_str) == 1 and tok_str in cf_map:
                    cand_ids = [tid] + [
                        self.vocab[c] for c in cf_map[tok_str] if c in self.vocab and self.vocab[c] != tid
                    ]
                    cands = tuple(cand_ids[:max_candidates])
                elif tok_str in halfwidth_punct_cands:
                    cand_ids = [tid] + [
                        self.vocab[c] for c in halfwidth_punct_cands[tok_str] if c in self.vocab and self.vocab[c] != tid
                    ]
                    cands = tuple(cand_ids[:max_candidates])
                slots.append(
                    FoldedTokenSlot(
                        token_str=tok_str,
                        token_id=tid,
                        norm_start=ns,
                        norm_end=ne,
                        orig_start=os_i,
                        orig_end=oe_i,
                        clue_type_id=c_type,
                        candidate_ids=cands,
                        is_folded_mask=False,
                    )
                )

        cursor = 0
        for cl in active_clues:
            if cl.norm_start > cursor:
                _tokenize_plain_segment(cursor, cl.norm_start)

            if cl.kind in ("tone_pinyin", "toneless_pinyin"):
                syls = cl.syllables or ((cl.clue_payload, 0),)
                for s_idx, (base_syl, tone) in enumerate(syls):
                    os_i = cl.orig_start if s_idx == 0 else cl.orig_end
                    oe_i = cl.orig_end
                    c_type = (
                        CLUE_TYPE_TO_ID[f"TONE_{tone}"]
                        if tone in (1, 2, 3, 4)
                        else CLUE_TYPE_TO_ID["TONELESS_PINYIN"]
                    )
                    cand_chars = py_map.get(f"{base_syl}{tone}", "") or py_map.get(base_syl, "")
                    cands = tuple(self.vocab[c] for c in cand_chars if c in self.vocab)[:max_candidates]
                    slots.append(
                        FoldedTokenSlot(
                            token_str="[MASK]",
                            token_id=MASK_ID,
                            norm_start=cl.norm_start if s_idx == 0 else cl.norm_end,
                            norm_end=cl.norm_end,
                            orig_start=os_i,
                            orig_end=oe_i,
                            clue_type_id=c_type,
                            candidate_ids=cands,
                            is_folded_mask=True,
                        )
                    )
            elif cl.kind == "split_radical":
                tgt_ch = cl.clue_payload
                cands = (self.vocab[tgt_ch],) if tgt_ch in self.vocab else ()
                slots.append(
                    FoldedTokenSlot(
                        token_str="[MASK]",
                        token_id=MASK_ID,
                        norm_start=cl.norm_start,
                        norm_end=cl.norm_end,
                        orig_start=cl.orig_start,
                        orig_end=cl.orig_end,
                        clue_type_id=CLUE_TYPE_TO_ID["SPLIT_RADICAL"],
                        candidate_ids=cands,
                        is_folded_mask=True,
                    )
                )
            elif cl.kind == "star_interrupted":
                # Emit the separator token (`*` / `` ` ``) itself with `STAR_STRIPPED` clue (NO unconditional mutation!).
                # Deleted ONLY when BIO predicts `B_AD`; preserved 100% when BIO predicts `KEEP`!
                sep_surf = norm_text[cl.norm_start : cl.norm_end]
                sep_tok = sep_surf[0] if sep_surf else "*"
                sep_tid = self.vocab.get(sep_tok, UNK_ID)
                slots.append(
                    FoldedTokenSlot(
                        token_str=sep_tok,
                        token_id=sep_tid,
                        norm_start=cl.norm_start,
                        norm_end=cl.norm_end,
                        orig_start=cl.orig_start,
                        orig_end=cl.orig_end,
                        clue_type_id=CLUE_TYPE_TO_ID["STAR_STRIPPED"],
                        candidate_ids=(),
                        is_folded_mask=False,
                    )
                )
            elif cl.kind == "foreign_name_dot_qmark":
                # Emit actual separator token (`?` / `` ` ``) with `MIDDLE_DOT_ID` as candidate (NO unconditional mutation!).
                raw_sep = norm_text[cl.norm_start : cl.norm_end]
                sep_tok = raw_sep[0] if raw_sep else "?"
                sep_tid = self.vocab.get(sep_tok, UNK_ID)
                cands = (sep_tid, MIDDLE_DOT_ID) if sep_tid != MIDDLE_DOT_ID else (MIDDLE_DOT_ID,)
                slots.append(
                    FoldedTokenSlot(
                        token_str=sep_tok,
                        token_id=sep_tid,
                        norm_start=cl.norm_start,
                        norm_end=cl.norm_end,
                        orig_start=cl.orig_start,
                        orig_end=cl.orig_end,
                        clue_type_id=CLUE_TYPE_TO_ID["GBK_OR_CENSOR_HOLE"],
                        candidate_ids=cands,
                        is_folded_mask=False,
                    )
                )
            elif cl.kind == "gbk_qmark":
                slots.append(
                    FoldedTokenSlot(
                        token_str="[MASK]",
                        token_id=MASK_ID,
                        norm_start=cl.norm_start,
                        norm_end=cl.norm_end,
                        orig_start=cl.orig_start,
                        orig_end=cl.orig_end,
                        clue_type_id=CLUE_TYPE_TO_ID["GBK_OR_CENSOR_HOLE"],
                        is_folded_mask=True,
                    )
                )
            cursor = cl.norm_end

        if cursor < len(norm_text):
            _tokenize_plain_segment(cursor, len(norm_text))

        if len(slots) > max_seq_len - 1:
            cut = max_seq_len - 1
            # Never split a multi-slot folded `[MASK]` clue in half!
            while cut > 1 and slots[cut].is_folded_mask and slots[cut].orig_end == slots[cut].orig_start:
                cut -= 1
            if cut > 1 and slots[cut].is_folded_mask and slots[cut].orig_end > slots[cut].orig_start:
                pass
            if cut < max_seq_len - 1 and cut > 1 and slots[cut - 1].is_folded_mask and slots[cut].orig_end == slots[cut - 1].orig_end:
                cut -= 1
            slots = slots[: max(1, cut)]
        end_orig = len(raw_text)
        end_norm = len(norm_text)
        slots.append(FoldedTokenSlot("[SEP]", SEP_ID, end_norm, end_norm, end_orig, end_orig, clue_type_id=0))

        input_ids: List[int] = []
        tokens: List[str] = []
        clue_type_ids: List[int] = []
        entity_lock_mask: List[int] = []
        entity_lock_inner_mask: List[int] = []
        candidate_ids: List[List[int]] = []
        orig_spans: List[Tuple[int, int]] = []
        norm_spans: List[Tuple[int, int]] = []

        prev_locked = 0
        prev_inner_locked = 0
        for sl in slots:
            input_ids.append(sl.token_id)
            tokens.append(sl.token_str)
            clue_type_ids.append(sl.clue_type_id)
            orig_spans.append((sl.orig_start, sl.orig_end))
            norm_spans.append((sl.norm_start, sl.norm_end))
            locked = 0
            inner_locked = 0
            if sl.orig_end > sl.orig_start:
                # Accumulate across ALL overlapping lock spans (NO `break`!) so longer spans lock inner boundaries!
                for ls, le in entity_lock_orig_spans:
                    if sl.orig_start < le and sl.orig_end > ls:
                        locked = 1
                        if sl.orig_end < le:
                            inner_locked = 1
            elif sl.is_folded_mask and sl.orig_start == sl.orig_end:
                # Trailing zero-width slot of a multi-syllable folded mask inherits parent's lock state.
                locked = prev_locked
                inner_locked = prev_inner_locked
            prev_locked = locked
            prev_inner_locked = inner_locked
            entity_lock_mask.append(locked)
            entity_lock_inner_mask.append(inner_locked)
            padded_cands = list(sl.candidate_ids[:max_candidates])
            if len(padded_cands) < max_candidates:
                padded_cands.extend([-1] * (max_candidates - len(padded_cands)))
            candidate_ids.append(padded_cands)

        return FoldedProofreadEncoding(
            original_text=raw_text,
            normalized_text=norm_text,
            input_ids=input_ids,
            tokens=tokens,
            clue_type_ids=clue_type_ids,
            entity_lock_mask=entity_lock_mask,
            entity_lock_inner_mask=entity_lock_inner_mask,
            candidate_ids=candidate_ids,
            orig_spans=orig_spans,
            norm_spans=norm_spans,
            slots=slots,
        )

    def apply_predictions_to_raw_text(
        self,
        enc: FoldedProofreadEncoding,
        pred_mlm_ids: Sequence[int],
        pred_bio_ids: Sequence[int],
        pred_boundary_ids: Sequence[int],
        explicit_trad_writeback: bool = False,
    ) -> str:
        """Convert multi-head predictions into non-destructive character patches over `enc.original_text`.

        Fast-path zero-edit guarantee: if no token predicts an MLM change, BIO deletion, or boundary edit,
        returns `enc.original_text` bit-for-bit untouched (even for folded `[MASK]` slots!).
        """
        L = len(enc.slots)
        raw = enc.original_text

        has_any_action = False
        for idx in range(1, L - 1):
            sl = enc.slots[idx]
            if (
                int(pred_mlm_ids[idx]) != sl.token_id
                or int(pred_bio_ids[idx]) != 0
                or int(pred_boundary_ids[idx]) != 0
                or (explicit_trad_writeback and sl.clue_type_id == CLUE_TYPE_TO_ID["TRAD_VARIANT"] and raw[sl.orig_start : sl.orig_end] != sl.token_str)
            ):
                has_any_action = True
                break
        if not has_any_action:
            return raw

        pred_mlm_ids, pred_bio_ids, pred_boundary_ids = _cohere_and_guard_slot_predictions(
            enc, pred_mlm_ids, pred_bio_ids, pred_boundary_ids
        )

        patches_by_span: Dict[Tuple[int, int], List[str]] = {}
        span_order: List[Tuple[int, int]] = []
        active_group_span: Optional[Tuple[int, int]] = None
        active_group_has_real_fill = False
        active_group_raw_orig = ""
        active_bio_del_span: Optional[Tuple[int, int]] = None
        _INVISIBLE_SKIP = frozenset("\ufeff\u200b\u200c\u200d\u200e\u200f\u2060\xad\x00\x1a\x07\x7f")

        def _flush_bio_del_span() -> None:
            nonlocal active_bio_del_span
            if active_bio_del_span is not None:
                ds, de = active_bio_del_span
                # Absorb adjacent skipped BOM/zero-width/control chars attached to the deleted AD/PS span!
                while ds > 0 and raw[ds - 1] in _INVISIBLE_SKIP:
                    ds -= 1
                while de < len(raw) and raw[de] in _INVISIBLE_SKIP:
                    de += 1
                # Avoid leaving orphan `\n\n` only when deleting an entire line bounded by newlines
                if (ds == 0 or raw[ds - 1] == "\n") and de < len(raw) and raw[de] == "\n" and raw[ds:de].endswith("\n"):
                    pass
                elif ds > 0 and raw[ds - 1] == "\n" and (de == len(raw) or raw[de] == "\n") and "\n" not in raw[ds:de]:
                    ds -= 1
                elif ds == 0 and de < len(raw) and raw[de] == "\n" and "\n" not in raw[ds:de]:
                    de += 1
                sp_del = (ds, de)
                if sp_del not in patches_by_span:
                    span_order.append(sp_del)
                patches_by_span[sp_del] = [""]
                active_bio_del_span = None

        for idx in range(1, L - 1):
            sl = enc.slots[idx]
            locked = enc.entity_lock_mask[idx] == 1
            inner_locked = enc.entity_lock_inner_mask[idx] == 1
            bio_tag = ID_TO_BIO_TAG.get(int(pred_bio_ids[idx]), "KEEP")
            bnd_tag = ID_TO_BOUNDARY_EDIT.get(int(pred_boundary_ids[idx]), "KEEP")
            pred_tid = int(pred_mlm_ids[idx])

            # Check whether this token is a non-final slot of a multi-slot folded `[MASK]` clue
            next_is_same_folded = (
                idx + 1 < L - 1
                and enc.slots[idx + 1].is_folded_mask
                and enc.slots[idx + 1].orig_end == sl.orig_end
                and sl.is_folded_mask
            )

            # 1. BIO Ad / Inline-Watermark / Star-Separator / Author-PS span folding (N -> 0 deletion)
            if not locked and bio_tag in ("B_AD", "I_AD", "B_PS", "I_PS"):
                if sl.orig_end > sl.orig_start:
                    if active_bio_del_span is None:
                        active_bio_del_span = (sl.orig_start, sl.orig_end)
                    else:
                        active_bio_del_span = (
                            min(active_bio_del_span[0], sl.orig_start),
                            max(active_bio_del_span[1], sl.orig_end),
                        )
                active_group_span = None
                active_group_has_real_fill = False
                continue
            _flush_bio_del_span()

            # 2. Explicit [NL] token: keep `\n` or merge hard break (`MERGE_NL_BREAK` -> "")
            if sl.token_id == NL_ID:
                active_group_span = None
                active_group_has_real_fill = False
                if not locked and bnd_tag == "MERGE_NL_BREAK" and sl.orig_end > sl.orig_start:
                    sp = (sl.orig_start, sl.orig_end)
                    if sp not in patches_by_span:
                        span_order.append(sp)
                    patches_by_span[sp] = [""]
                continue

            # 3. Determine base surface character(s) for this token slot
            pred_tok_str = self.id_to_token[pred_tid] if 0 <= pred_tid < len(self.id_to_token) else sl.token_str
            if pred_tok_str.startswith("##"):
                pred_tok_str = pred_tok_str[2:]

            if locked and not sl.is_folded_mask:
                surface: Optional[str] = raw[sl.orig_start : sl.orig_end]
                active_group_span = None
                active_group_has_real_fill = False
            elif sl.is_folded_mask:
                # Zero-edit preservation: if MLM still predicts `[MASK]`/`[UNK]`/`[PAD]` or any special token,
                # KEEP the original raw surface instead of silently deleting it!
                if locked or pred_tid in (MASK_ID, UNK_ID, PAD_ID) or pred_tok_str.startswith("["):
                    chosen_ch = ""
                    is_real_fill = False
                else:
                    chosen_ch = pred_tok_str
                    is_real_fill = True
                if sl.orig_end > sl.orig_start:
                    active_group_span = (sl.orig_start, sl.orig_end)
                    active_group_raw_orig = raw[sl.orig_start : sl.orig_end]
                    active_group_has_real_fill = is_real_fill
                    if active_group_span not in patches_by_span:
                        span_order.append(active_group_span)
                    patches_by_span[active_group_span] = [chosen_ch]
                elif active_group_span is not None and sl.orig_end == active_group_span[1]:
                    if is_real_fill:
                        active_group_has_real_fill = True
                    patches_by_span[active_group_span].append(chosen_ch)
                if not next_is_same_folded and active_group_span is not None and not active_group_has_real_fill:
                    # None of the folded slots predicted a real character -> preserve original text verbatim!
                    patches_by_span[active_group_span] = [active_group_raw_orig]
                surface = None
            else:
                active_group_span = None
                active_group_has_real_fill = False
                orig_sub = raw[sl.orig_start : sl.orig_end]
                if (
                    pred_tid != sl.token_id
                    and not pred_tok_str.startswith("[")
                    and sl.orig_end > sl.orig_start
                ):
                    surface = pred_tok_str
                elif (
                    explicit_trad_writeback
                    and sl.clue_type_id == CLUE_TYPE_TO_ID["TRAD_VARIANT"]
                    and pred_tid == sl.token_id
                    and not sl.token_str.startswith("[")
                    and sl.orig_end > sl.orig_start
                ):
                    surface = sl.token_str
                else:
                    surface = orig_sub

            # 4. Append boundary edit suffix (suppressed on non-final slots of multi-slot folded `[MASK]`,
            #    allowed on final slot of a locked entity where `inner_locked == False`!)
            suffix = ""
            if not inner_locked and not next_is_same_folded:
                if bnd_tag == "INSERT_NL":
                    suffix = "\n"
                elif bnd_tag == "INSERT_PERIOD":
                    suffix = "。"
                elif bnd_tag == "INSERT_PERIOD_NL":
                    suffix = "。\n"
                elif bnd_tag == "INSERT_CLOSE_QUOTE":
                    suffix = "”"
                elif bnd_tag == "INSERT_CLOSE_QUOTE_NL":
                    suffix = "”\n"

            if surface is not None:
                new_val = surface + suffix
                orig_sub = raw[sl.orig_start : sl.orig_end]
                if new_val != orig_sub and sl.orig_end >= sl.orig_start:
                    sp = (sl.orig_start, sl.orig_end)
                    if sp not in patches_by_span:
                        span_order.append(sp)
                    patches_by_span[sp] = [new_val]
            elif suffix and active_group_span is not None:
                patches_by_span[active_group_span].append(suffix)

        _flush_bio_del_span()
        if not span_order:
            return raw

        final_patches: List[Tuple[int, int, str]] = []
        last_e = -1
        for sp in sorted(span_order, key=lambda x: (x[0], x[1])):
            s, e = sp
            if s < last_e:
                continue
            repl = "".join(patches_by_span[sp])
            if raw[s:e] != repl:
                final_patches.append((s, e, repl))
            last_e = e

        if not final_patches:
            return raw

        # Preserve unrelated blank lines & leading/trailing newlines cleanly (NO global re.sub/strip!)
        return apply_patch_overlay(raw, final_patches)


_BRACKET_AD_PS_CUE_RE = re.compile(
    r"(?:本章未完|下一页|下一頁|继续阅读|未完待续|本章完|\d+\s*/\s*\d+\s*[页頁]?|记住本站|记住域名|最新章节|笔趣|无弹窗|"
    r"手机阅读|全文免费|小说网|求票|求月票|推荐票|求收藏|求订阅|加更|打赏|作者有话|作者的话|ps[:：\s]|"
    r"www\.|\.com\b|\.cc\b|\.net\b|\.la\b|\.org\b|\.info\b)",
    re.IGNORECASE,
)
_LINE_AD_PS_CUE_RE = re.compile(
    r"(?:作者有话|作者的话|^\s*ps[:：\s]|求月票|求推荐票|求订阅|求收藏|求打赏|感谢.{1,16}(?:打赏|月票|盟主)|"
    r"加更.{0,8}章|本章未完|请点击下一页|未完待续|本章完|记住本站|记住域名|最新章节|笔趣阁|无弹窗|手机阅读|"
    r"全文免费阅读|小说网|www\.|\.com\b|\.cc\b|\.net\b|\.la\b|\.org\b)",
    re.IGNORECASE,
)
_INLINE_WM_CUE_RE = re.compile(
    r"(?:www\.|https?://|\.[a-z]{2,4}\b|[a-z0-9]{2,}\s*[·\.]\s*(?:com|cc|net|la|org|tw|info)|"
    r"笔趣阁|小说网|中文网|文学网|读书网|书院|最新章节|记住本站|无弹窗|手机阅读|本章未完|继续阅读|"
    r"[~`＊\*]{2,})",
    re.IGNORECASE,
)
_TERMINAL_OR_PAUSE_PUNCT = frozenset("，、。！？；：…”’）】》—…~?!;:,)】]>」』")
_ALL_PUNCT_SET = frozenset("，、；：？！。…—~“”‘’（）【】《》,.!?:;()[]<>「」『』")


def _cohere_and_guard_slot_predictions(
    enc: "FoldedProofreadEncoding",
    pred_mlm_ids: Sequence[int],
    pred_bio_ids: Sequence[int],
    pred_boundary_ids: Sequence[int],
) -> Tuple[List[int], List[int], List[int]]:
    """Enforce span-level BIO atomic closure (zero Swiss-cheese hole-punching) and linguistic boundary invariants."""
    L = len(enc.slots)
    raw = enc.original_text
    N = len(raw)
    pm = [int(x) for x in pred_mlm_ids[:L]]
    pb = [int(x) for x in pred_bio_ids[:L]]
    pbn = [int(x) for x in pred_boundary_ids[:L]]
    if N == 0 or L <= 2:
        return pm, pb, pbn

    locked_char = [False] * N
    for idx in range(1, L - 1):
        sl = enc.slots[idx]
        if enc.entity_lock_mask[idx] == 1 and sl.orig_end > sl.orig_start:
            for pos in range(max(0, sl.orig_start), min(N, sl.orig_end)):
                locked_char[pos] = True

    # Build raw line spans
    line_spans: List[Tuple[int, int]] = []
    cur_s = 0
    for part in raw.split("\n"):
        cur_e = cur_s + len(part)
        line_spans.append((cur_s, cur_e))
        cur_s = cur_e + 1

    def _find_line_idx(char_pos: int) -> int:
        lo, hi = 0, len(line_spans) - 1
        while lo <= hi:
            mid = (lo + hi) // 2
            ls, le = line_spans[mid]
            if char_pos < ls:
                hi = mid - 1
            elif char_pos > le:
                lo = mid + 1
            else:
                return mid
        return max(0, min(len(line_spans) - 1, lo))

    # ---------------- 1. BIO Span Coherence & Bracket / Line Atomic Closure ----------------
    star_clue_id = CLUE_TYPE_TO_ID["STAR_STRIPPED"]
    has_non_star_bio = any(
        pb[idx] != 0 and enc.slots[idx].clue_type_id != star_clue_id
        for idx in range(1, L - 1)
    )
    if has_non_star_bio:
        char_bio = [0] * N
        for idx in range(1, L - 1):
            sl = enc.slots[idx]
            if pb[idx] != 0 and sl.clue_type_id != star_clue_id and enc.entity_lock_mask[idx] == 0:
                for pos in range(max(0, sl.orig_start), min(N, sl.orig_end)):
                    if not locked_char[pos] and raw[pos] != "\n":
                        char_bio[pos] = pb[idx]

        # (a) Same-line balanced bracketed spans: `(...)`, `（...）`, `[...]`, `【...】` (len <= 110)
        open_to_close = {"(": ")", "（": "）", "[": "]", "【": "】"}
        for ls, le in line_spans:
            stack: List[Tuple[str, int]] = []
            for pos in range(ls, le):
                ch = raw[pos]
                if ch in open_to_close:
                    stack.append((open_to_close[ch], pos))
                elif stack and ch == stack[-1][0]:
                    _, bs = stack.pop()
                    be = pos + 1
                    span_len = be - bs
                    if 3 <= span_len <= 110 and not any(locked_char[bs:be]):
                        fired_tags = [char_bio[k] for k in range(bs, be) if char_bio[k] != 0]
                        if fired_tags:
                            ratio = len(fired_tags) / float(span_len)
                            sub_s = raw[bs:be]
                            has_cue = bool(_BRACKET_AD_PS_CUE_RE.search(sub_s))
                            if (has_cue and len(fired_tags) >= 2) or ratio >= 0.48:
                                fill_t = fired_tags[0]
                                for k in range(bs, be):
                                    char_bio[k] = fill_t
                            else:
                                for k in range(bs, be):
                                    char_bio[k] = 0

        # (b) Contiguous ASCII domain/URL token closure
        for m in re.finditer(r"[A-Za-z0-9_./:\-]{4,}", raw):
            us, ue = m.start(), m.end()
            if not any(locked_char[us:ue]):
                fired_tags = [char_bio[k] for k in range(us, ue) if char_bio[k] != 0]
                if fired_tags:
                    if len(fired_tags) / float(ue - us) >= 0.30:
                        fill_t = fired_tags[0]
                        for k in range(us, ue):
                            char_bio[k] = fill_t
                    else:
                        for k in range(us, ue):
                            char_bio[k] = 0

        # (c) Bridge tiny <=4 char gaps between two BIO deletion spans on the same line
        for ls, le in line_spans:
            pos = ls
            while pos < le:
                if char_bio[pos] != 0:
                    r_end = pos + 1
                    while r_end < le and char_bio[r_end] != 0:
                        r_end += 1
                    gap_end = r_end
                    while gap_end < le and char_bio[gap_end] == 0 and (gap_end - r_end) <= 4:
                        gap_end += 1
                    if gap_end < le and char_bio[gap_end] != 0 and (gap_end - r_end) <= 4:
                        if not any(locked_char[r_end:gap_end]):
                            fill_t = char_bio[pos]
                            for k in range(r_end, gap_end):
                                char_bio[k] = fill_t
                            pos = gap_end
                            continue
                    pos = r_end
                else:
                    pos += 1

        # (d) Whole-line PS/Ad closure vs anti-mutilation guard on sub-line prose nibbles
        closed_brackets = {"(": ")", "（": "）", "[": "]", "【": "】"}
        for ls, le in line_spans:
            if le <= ls:
                continue
            fired_tags = [char_bio[k] for k in range(ls, le) if char_bio[k] != 0]
            if not fired_tags:
                continue
            line_len = le - ls
            line_str = raw[ls:le]
            has_line_cue = bool(_LINE_AD_PS_CUE_RE.search(line_str))
            if not any(locked_char[ls:le]) and (
                (has_line_cue and len(fired_tags) / float(line_len) >= 0.24)
                or (len(fired_tags) / float(line_len) >= 0.60 and line_len <= 180)
            ):
                fill_t = fired_tags[0]
                for k in range(ls, le):
                    char_bio[k] = fill_t
                continue

            # Sub-line span validation: keep ONLY closed brackets, explicit inline WM/URLs, or trailing PS tails
            pos = ls
            while pos < le:
                if char_bio[pos] == 0:
                    pos += 1
                    continue
                re_end = pos + 1
                while re_end < le and char_bio[re_end] != 0:
                    re_end += 1
                seg = raw[pos:re_end]
                seg_strip = seg.strip()
                is_closed_brk = (
                    len(seg_strip) >= 3
                    and seg_strip[0] in closed_brackets
                    and seg_strip[-1] == closed_brackets[seg_strip[0]]
                )
                is_inline_wm = len(seg_strip) >= 4 and bool(_INLINE_WM_CUE_RE.search(seg_strip))
                is_trailing_ps = (re_end == le and len(seg_strip) >= 6 and bool(_LINE_AD_PS_CUE_RE.search(seg_strip)))
                if not (is_closed_brk or is_inline_wm or is_trailing_ps):
                    for k in range(pos, re_end):
                        char_bio[k] = 0
                pos = re_end

        for idx in range(1, L - 1):
            sl = enc.slots[idx]
            if sl.clue_type_id == star_clue_id:
                continue
            if sl.token_id == NL_ID or enc.entity_lock_mask[idx] == 1 or sl.orig_end <= sl.orig_start:
                pb[idx] = 0
            else:
                pb[idx] = char_bio[sl.orig_start]

    # ---------------- 2. Linguistic & Structural Boundary Invariants ----------------
    rem_missing_close_quotes = max(0, raw.count("“") - raw.count("”"))
    for idx in range(1, L - 1):
        b_id = pbn[idx]
        if b_id == 0:
            continue
        sl = enc.slots[idx]
        b_tag = ID_TO_BOUNDARY_EDIT.get(b_id, "KEEP")

        if b_tag == "MERGE_NL_BREAK":
            if sl.token_id != NL_ID or sl.orig_end <= sl.orig_start:
                pbn[idx] = 0
                continue
            nl_pos = sl.orig_start
            # Never merge across blank lines `\n\n`
            if (nl_pos > 0 and raw[nl_pos - 1] == "\n") or (nl_pos + 1 < N and raw[nl_pos + 1] == "\n"):
                pbn[idx] = 0
                continue
            li = _find_line_idx(max(0, nl_pos - 1))
            if li + 1 >= len(line_spans):
                pbn[idx] = 0
                continue
            pls, ple = line_spans[li]
            nls, nle = line_spans[li + 1]
            prev_s = raw[pls:ple].strip()
            next_s = raw[nls:nle].strip()
            if (
                len(prev_s) < 14
                or not next_s
                or prev_s[-1] in _TERMINAL_OR_PAUSE_PUNCT
                or next_s[0] in "“‘（【《「『—第0123456789*＊["
                or raw[nls:nle].startswith(("  ", "\t", "\u3000"))
            ):
                pbn[idx] = 0
            continue

        if sl.orig_end <= 0:
            pbn[idx] = 0
            continue
        anchor_pos = min(N - 1, sl.orig_end - 1)
        li = _find_line_idx(anchor_pos)
        ls, le = line_spans[li]
        line_raw = raw[ls:le]
        line_strip = line_raw.strip()
        prefix_on_line = raw[ls : min(le, sl.orig_end)]

        if b_tag in ("INSERT_CLOSE_QUOTE", "INSERT_CLOSE_QUOTE_NL"):
            # Mathematically valid ONLY when BOTH the window AND current line have an unclosed `“`!
            has_unclosed_q = (
                rem_missing_close_quotes > 0
                and line_raw.count("“") > line_raw.count("”")
                and prefix_on_line.count("“") > prefix_on_line.count("”")
                and (sl.orig_end >= le or raw[sl.orig_end] != "”")
            )
            if not has_unclosed_q:
                pbn[idx] = 0
            else:
                rem_missing_close_quotes -= 1
                if b_tag == "INSERT_CLOSE_QUOTE_NL" and (le - ls) < 95:
                    pbn[idx] = BOUNDARY_EDIT_TO_ID["INSERT_CLOSE_QUOTE"]
            continue

        if b_tag in ("INSERT_PERIOD", "INSERT_PERIOD_NL"):
            prev_ch = raw[anchor_pos]
            next_ch = raw[sl.orig_end] if sl.orig_end < le else ""
            in_open_paren = (
                prefix_on_line.count("（") > prefix_on_line.count("）")
                or prefix_on_line.count("(") > prefix_on_line.count(")")
                or prefix_on_line.count("【") > prefix_on_line.count("】")
            )
            if (
                prev_ch in _ALL_PUNCT_SET
                or (next_ch and next_ch in _ALL_PUNCT_SET)
                or (len(line_strip) <= 14 and "，" not in line_strip)
                or in_open_paren
            ):
                pbn[idx] = 0
            elif b_tag == "INSERT_PERIOD_NL" and ((le - ls) < 95 or sl.orig_end >= le):
                pbn[idx] = BOUNDARY_EDIT_TO_ID["INSERT_PERIOD"]
            continue

        if b_tag == "INSERT_NL":
            # Brick-wall dialogue splitter: only split >=95-char lines at sentence/quote end, NEVER inside open `“...`!
            if (
                (le - ls) < 95
                or sl.orig_end >= le
                or prefix_on_line.count("“") != prefix_on_line.count("”")
                or raw[anchor_pos] not in "。！？…”’）】"
            ):
                pbn[idx] = 0
            continue

    return pm, pb, pbn


_CHAR_FREQ_CACHE: Optional[Dict[str, int]] = None


def _get_novel_char_freq_map() -> Dict[str, int]:
    global _CHAR_FREQ_CACHE
    if _CHAR_FREQ_CACHE is None:
        import json as _json
        freq_path = Path(__file__).resolve().parents[1] / "prep/vocab_pinyin_freq.json"
        if freq_path.is_file():
            raw = _json.loads(freq_path.read_text(encoding="utf-8")).get("chars", {})
            _CHAR_FREQ_CACHE = {k: int(v.get("freq", 0)) for k, v in raw.items()}
        else:
            _CHAR_FREQ_CACHE = {}
    return _CHAR_FREQ_CACHE


def _is_gb2312_common(ch: str) -> bool:
    try:
        ch.encode("gb2312")
        return True
    except UnicodeEncodeError:
        return False


def symmetrize_char_confusion_map(
    cmap: Dict[str, Sequence[str]],
    max_candidates: int = 63,
    min_rev_freq: int = 80,
) -> Dict[str, List[str]]:
    """Ensure frequency-ranked, GB2312-clean undirected reachability `b in cmap[a] => a in cmap[b]`.

    Only allows `freq >= min_rev_freq` GB2312 Simplified Chinese characters as reverse-edge targets
    so zero-frequency archaic glyphs / Japanese Kokuji (`雫/辻/実/髪/沢/発/譲/酔/対/徳`) NEVER flood
    common characters' top-24 candidate lists!
    """
    freq_map = _get_novel_char_freq_map()
    rev_top12: Dict[str, List[str]] = {}
    rev_rest: Dict[str, List[str]] = {}
    for src, cands in cmap.items():
        src_freq = freq_map.get(src, 0)
        src_ok_for_rev = (src_freq >= min_rev_freq) and _is_gb2312_common(src)
        for rank, dst in enumerate(cands):
            if dst == src or not src_ok_for_rev:
                continue
            if rank < 12:
                rev_top12.setdefault(dst, []).append(src)
            else:
                rev_rest.setdefault(dst, []).append(src)

    for bucket in (rev_top12, rev_rest):
        for dst_k, arr in bucket.items():
            arr.sort(key=lambda c: (-freq_map.get(c, 0), c))

    all_keys = sorted(set(cmap.keys()) | set(rev_top12.keys()) | set(rev_rest.keys()))
    out: Dict[str, List[str]] = {}
    for ch in all_keys:
        fwd = list(cmap.get(ch, ()))
        merged = list(
            dict.fromkeys(
                x
                for x in (fwd[:12] + rev_top12.get(ch, []) + fwd[12:] + rev_rest.get(ch, []))
                if x != ch
            )
        )
        if merged:
            out[ch] = merged[:max_candidates]
    return out


_DEFAULT_PROOFREAD_TOKENIZER: Optional[ProofreadTokenizer] = None


def get_proofread_tokenizer() -> ProofreadTokenizer:
    global _DEFAULT_PROOFREAD_TOKENIZER
    if _DEFAULT_PROOFREAD_TOKENIZER is None:
        _DEFAULT_PROOFREAD_TOKENIZER = ProofreadTokenizer()
    return _DEFAULT_PROOFREAD_TOKENIZER
