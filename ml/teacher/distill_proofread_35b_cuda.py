#!/usr/bin/env python3
"""Qwen4-35B-A3B-FP8 (and Qwen3.5-35B-A3B compatible) Contextual Wild Proofreading
JSON-Diff Distillation, Rejection Sampling & Holdout Cleaner Engine (v6.10).

v6.10 Upgrades:
1. Default teacher upgraded to **`Qwen/Qwen4-35B-A3B-FP8`** (~60.2 GB VRAM, fits single 96 GB G4!)
   with `--dtype auto` (also works seamlessly with `Qwen/Qwen3.5-35B-A3B` BF16/4bit).
2. Reasoning-off + `<think>...</think>` stripping (`enable_thinking=False` + `reasoning_effort="none"`
   when supported), balanced `raw_decode` JSON extraction with trailing-comma fallback.
3. vLLM tuned for single 96 GB G4 (`dtype=args.dtype`, `trust_remote_code=True`, `max_model_len=3072`,
   `enable_prefix_caching=True`, signature-checked `language_model_only=True`).
4. Trims `prev/next` context BEFORE prompt formatting (never right-truncates JSON target!), pre-skips
   `>470` / unbalanced quotes / unrecov `**`/`□□`/`██`/`口口` / slot-`*` / quantity-`*` / MD-`**` /
   de-obf R18/porn-ad/PS.
5. Minimal-diff decomposition (fixes `(身shēn)` -> `身` inside compound spans!) + rejects non-int
   `occurrence`, duplicate `orig` without `occurrence`, impure `INSERT_NEWLINE`, non-empty or
   over-length `STRIP_INLINE_WATERMARK`, `cast` mutation (`<` count check).
6. Atomic `--resume` trailing-line cleanup (`try/except OSError` on `fsync`), `del enc` before OOM
   split, logs `raw_preview` on rejects, and supports **`--task holdout_clean`** for cleaning
   `proofread_zero_edit_holdout` author typos using the 35B teacher!
"""

from __future__ import annotations

import argparse
from collections import Counter
from difflib import SequenceMatcher
import gc
import hashlib
import inspect
import json
import multiprocessing as mp
import os
from pathlib import Path
import re
import sys
import time
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple

os.environ.setdefault("VLLM_WORKER_MULTIPROC_METHOD", "spawn")
os.environ.setdefault("HF_XET_HIGH_PERFORMANCE", "1")
os.environ.setdefault("HF_HUB_DISABLE_IMPLICIT_TOKEN", "1")
try:
    mp.set_start_method("spawn", force=True)
except RuntimeError:
    pass

import torch

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.data.v10_clean_seven_gates import BROAD_EROTICA_TERM_RE, EXPLICIT_R18_TERM_RE  # noqa: E402
from ml.prep.confusion_and_typo_engine import (  # noqa: E402
    classify_window_special_blocks,
    compute_entity_lock_spans,
    replay_ops_to_clean,
)
from ml.prep.mine_and_build_proofread import (  # noqa: E402
    _deobfuscate_for_safety_check,
    is_gold_clean_window,
    is_pure_standalone_author_ps,
    is_pure_standalone_pirate_ad,
)
from ml.prep.zstd_stream import atomic_zst_jsonl_writer, iter_jsonl_zst  # noqa: E402

PRIMARY_HF_MODEL_ID = "Qwen/Qwen4-35B-A3B-FP8"
DEFAULT_WILD_POOL_ZST = REPO_ROOT / "ml/data_cache_prep/noise_banks/wild_compound_dirty_for_35b.jsonl.zst"
DEFAULT_OUT_DISTILLED_ZST = REPO_ROOT / "ml/data_cache_prep/proofread_datasets/proofread_35b_wild_distilled.jsonl.zst"
DEFAULT_REJECT_LOG_JSON = REPO_ROOT / "ml/data_cache_prep/proofread_datasets/proofread_35b_rejection_report.json"

ALLOWED_EDIT_KINDS = frozenset({
    "CENSOR_RESTORE",
    "CHAR_TYPO",
    "WORD_DISAMBIG",
    "PUNCT_NORM",
    "STRIP_INLINE_WATERMARK",
    "INSERT_NEWLINE",
})

THINK_TAG_RE = re.compile(r"<think>.*?</think>", re.IGNORECASE | re.DOTALL)

SYSTEM_PROMPT_35B = """你是严谨的中文网文古籍与盗版脏语料精校专家。
你的唯一任务是：根据只读的前后文与锁定人名表，对【待精校目标段】输出最小化的局部 JSON-Diff 修复补丁，绝不润色或改写原句风格！

严格规则：
1. 【锁定专名零篡改】：`locked_entities` 中的所有人名、译名（含中点 `·`）、宗门名与口语梗必须 100% 原样保留，严禁修改其中任何一字！
2. 【无把握必跳过】：如果目标段包含毫无上下文线索的盲猜打码（如孤立的 `**`、`□□`、`██`、`口口`、`??` 且前后文无法唯一确定原词），必须直接输出：
   {"status": "SKIP_UNRECOVERABLE", "reason": "ambiguous_censor_hole"}
3. 【仅限局部确定性纠错】：只修复以下明确缺陷：
   - 拼音防河蟹/拆字/括号注音残余还原（如 `méiyou`->`没有`, `shā人`->`杀人`, `手木仓`->`手枪`, ``杀`人``->`杀人`, `(热rè)`->`热`, 零宽字符清理）-> kind="CENSOR_RESTORE"
   - 确定无疑的同音/形近错别字或繁简一多义误转 -> kind="CHAR_TYPO" 或 "WORD_DISAMBIG"
   - 行内盗版网址/站点水印剥离（replacement 必须为空字符串 ""）-> kind="STRIP_INLINE_WATERMARK"
   - 夹杂在汉字间的半角标点、误转问号（如 `但?他`->`但，他`、`霍莉?李`->`霍莉·李`）-> kind="PUNCT_NORM"
   - 300字以上多轮对话粘连成一整段砖头文时，在上一句引号结束 `”` 与下一句新说话人之间插入换行（如 `orig`: `"。”他"`, `replacement`: `"。”\\n他"`）-> kind="INSERT_NEWLINE"
4. 仅输出单行合法 JSON，禁止输出 `<think>` 思考过程、Markdown 代码块或额外解释：
   {"status": "OK", "edits": [{"orig": "原片段", "replacement": "修复片段", "kind": "CENSOR_RESTORE", "occurrence": 1}]}"""

SYSTEM_PROMPT_HOLDOUT_CLEAN = """你是资深中文出版校对编辑。
请检查【待审段落】是否存在**确定无疑**的错别字、残余防河蟹符、半角标点或盗版水印：
- 如果段落完全洁净（允许正常的口语梗、网络流行语、小说人名），输出：{"status": "CLEAN", "edits": []}
- 如果存在明确硬伤，输出最小局部 JSON-Diff：{"status": "HAS_ERROR", "edits": [{"orig": "错处", "replacement": "正字", "kind": "CHAR_TYPO", "occurrence": 1}]}
- 若存在无法恢复的盲猜打码，输出：{"status": "DROP_UNRECOVERABLE", "reason": "ambiguous"}
仅输出单行合法 JSON，严禁输出 `<think>` 或多余解释。"""


def _wild_item_key(item: Dict[str, Any]) -> str:
    raw = f"{item.get('sample_id','')}||{item.get('book_title','')}||{item.get('raw_paragraph', item.get('clean_target',''))}"
    return hashlib.sha1(raw.encode("utf-8")).hexdigest()[:20]


def is_clueless_star_only_wild_item(item: Dict[str, Any]) -> bool:
    tags = list(item.get("tags") or [])
    rp = str(item.get("raw_paragraph") or "")
    if tags == ["wild_censor_box"]:
        if re.search(r"[\*＊]{2,}|□{2,}|█{2,}|口口", rp) and not re.search(r"(?<![\*＊])[\*＊](?![\*＊])", rp):
            return True
    return False


def should_pre_skip_wild_item(item: Dict[str, Any]) -> Optional[str]:
    rp = str(item.get("raw_paragraph") or "")
    if len(rp) > 470:
        return "PRE_SKIP_TOO_LONG"
    if len(rp) < 15:
        return "PRE_SKIP_TOO_SHORT"
    if rp.count("“") != rp.count("”"):
        return "PRE_SKIP_UNBALANCED_QUOTES"
    if is_clueless_star_only_wild_item(item):
        return "PRE_SKIP_CLUELESS_STAR"
    if re.search(r"\d\s*[\*＊]\s*\d|\*\*[^*\n]{1,18}\*\*", rp):
        return "PRE_SKIP_MATH_OR_MD_STAR"
    deob = _deobfuscate_for_safety_check(rp)
    if EXPLICIT_R18_TERM_RE.search(rp) or BROAD_EROTICA_TERM_RE.search(rp) or EXPLICIT_R18_TERM_RE.search(deob):
        return "PRE_SKIP_SAFETY_R18"
    if is_pure_standalone_pirate_ad(rp) or is_pure_standalone_author_ps(rp):
        return "PRE_SKIP_PURE_AD_OR_PS"
    return None


def _trim_context(s: str, max_chars: int = 220, keep_tail: bool = True) -> str:
    txt = str(s or "").strip()
    if len(txt) <= max_chars:
        return txt
    return txt[-max_chars:] if keep_tail else txt[:max_chars]


def build_user_prompt(item: Dict[str, Any], task: str = "wild_distill") -> str:
    if task == "holdout_clean":
        return json.dumps(
            {
                "genre": item.get("genre", ""),
                "locked_entities": list(item.get("book_core_cast") or [])[:20],
                "target_paragraph": item.get("clean_target") or item.get("raw_paragraph") or "",
            },
            ensure_ascii=False,
        )
    # Trim prev/next BEFORE formatting so the target paragraph & JSON contract are NEVER right-truncated!
    payload = {
        "book_title": str(item.get("book_title", ""))[:40],
        "chapter_title": str(item.get("chapter_title", ""))[:40],
        "locked_entities": list(item.get("book_core_cast") or [])[:20],
        "detected_corruption_cues": list(item.get("tags") or []),
        "prev_paragraph_readonly": _trim_context(item.get("prev_paragraph", ""), max_chars=220, keep_tail=True),
        "target_raw_paragraph": item["raw_paragraph"],
        "next_paragraph_readonly": _trim_context(item.get("next_paragraph", ""), max_chars=220, keep_tail=False),
    }
    return json.dumps(payload, ensure_ascii=False, indent=2)


def _extract_first_json_object(raw_output: str) -> Optional[Dict[str, Any]]:
    # Strip Qwen reasoning `<think>...</think>` blocks first!
    txt = THINK_TAG_RE.sub("", str(raw_output or "")).strip()
    if txt.startswith("```"):
        txt = re.sub(r"^```(?:json)?\s*|\s*```$", "", txt, flags=re.IGNORECASE | re.DOTALL).strip()
    decoder = json.JSONDecoder()
    idx = txt.find("{")
    while idx >= 0:
        cand = txt[idx:]
        try:
            obj, _ = decoder.raw_decode(cand)
            if isinstance(obj, dict):
                return obj
        except json.JSONDecodeError:
            # Trailing-comma fallback on simple JSON objects
            fixed = re.sub(r",\s*([}\]])", r"\1", cand)
            try:
                obj, _ = decoder.raw_decode(fixed)
                if isinstance(obj, dict):
                    return obj
            except Exception:
                pass
        idx = txt.find("{", idx + 1)
    return None


def _expand_contextual_newline_insertions(
    ns: int,
    orig_sub: str,
    repl_sub: str,
) -> Optional[List[Tuple[int, int, str, str]]]:
    if "\n" not in repl_sub or repl_sub.replace("\n", "") != orig_sub:
        return None
    out: List[Tuple[int, int, str, str]] = []
    orig_cursor = 0
    for ch in repl_sub:
        if ch == "\n":
            ins_at = ns + orig_cursor
            out.append((ins_at, ins_at, "\n", "INSERT_NEWLINE"))
        else:
            orig_cursor += 1
    return out if out else None


def _decompose_minimal_diff(
    ns: int,
    orig_sub: str,
    repl_sub: str,
    kind: str,
) -> List[Tuple[int, int, str, str]]:
    """Decompose verbose anchor edits (e.g. `倾听(身shēn)后的动静` -> `倾听身后的动静`) into minimal spans!"""
    if kind in ("STRIP_INLINE_WATERMARK", "INSERT_NEWLINE"):
        return [(ns, ns + len(orig_sub), repl_sub, kind)]
    if len(orig_sub) <= 3 and len(repl_sub) <= 3:
        return [(ns, ns + len(orig_sub), repl_sub, kind)]
    sm = SequenceMatcher(None, orig_sub, repl_sub, autojunk=False)
    out: List[Tuple[int, int, str, str]] = []
    for tag, i1, i2, j1, j2 in sm.get_opcodes():
        if tag == "equal":
            continue
        out.append((ns + i1, ns + i2, repl_sub[j1:j2], kind))
    return out if out else [(ns, ns + len(orig_sub), repl_sub, kind)]


def _parse_positive_int_occurrence(raw_occ: Any) -> Optional[int]:
    if raw_occ is None:
        return None
    if isinstance(raw_occ, bool):
        return None
    if isinstance(raw_occ, int):
        return raw_occ if raw_occ >= 1 else None
    if isinstance(raw_occ, str) and raw_occ.strip().isdigit():
        val = int(raw_occ.strip())
        return val if val >= 1 else None
    return None


def validate_and_convert_35b_candidate(
    wild_item: Dict[str, Any],
    teacher_raw_text: str,
    sample_idx: int = 0,
) -> Tuple[Optional[Dict[str, Any]], str]:
    parsed = _extract_first_json_object(teacher_raw_text)
    if parsed is None:
        return None, "REJECT_MALFORMED_JSON"

    status = str(parsed.get("status") or "").upper().strip()
    if status == "SKIP_UNRECOVERABLE":
        return None, "SKIP_UNRECOVERABLE"
    if status != "OK":
        return None, "REJECT_UNKNOWN_STATUS"

    raw_edits = parsed.get("edits")
    if not isinstance(raw_edits, list) or not raw_edits or len(raw_edits) > 20:
        return None, "REJECT_EMPTY_OR_EXCESSIVE_EDITS"

    raw_para: str = wild_item["raw_paragraph"]
    cast: List[str] = list(wild_item.get("book_core_cast") or [])
    locks = compute_entity_lock_spans(raw_para, cast)

    resolved_patches: List[Tuple[int, int, str, str]] = []
    search_cursors: Dict[str, int] = {}

    for ed in raw_edits:
        if not isinstance(ed, dict):
            return None, "REJECT_BAD_EDIT_ITEM"
        orig_sub = str(ed.get("orig") or "")
        repl_sub = str(ed.get("replacement") if ed.get("replacement") is not None else "")
        kind = str(ed.get("kind") or "CENSOR_RESTORE").upper().strip()
        if kind not in ALLOWED_EDIT_KINDS:
            return None, "REJECT_INVALID_EDIT_KIND"
        if not orig_sub or orig_sub == repl_sub:
            return None, "REJECT_NOOP_OR_EMPTY_ORIG"

        if kind == "STRIP_INLINE_WATERMARK":
            if repl_sub != "" or len(orig_sub) > 90:
                return None, "REJECT_BAD_WATERMARK_STRIP"

        raw_occ = ed.get("occurrence", None)
        if raw_occ is not None:
            occ = _parse_positive_int_occurrence(raw_occ)
            if occ is None:
                return None, "REJECT_BAD_OCCURRENCE"
        else:
            # Reject ambiguous duplicate `orig_sub` unless `occurrence` was explicitly provided!
            if raw_para.count(orig_sub) > 1:
                return None, "REJECT_AMBIGUOUS_DUP_ANCHOR"
            occ = 1

        pos = -1
        if occ > 1:
            cur = 0
            for _ in range(occ):
                pos = raw_para.find(orig_sub, cur)
                if pos < 0:
                    break
                cur = pos + 1
        else:
            start_from = search_cursors.get(orig_sub, 0)
            pos = raw_para.find(orig_sub, start_from)
            if pos >= 0:
                search_cursors[orig_sub] = pos + len(orig_sub)

        if pos < 0:
            return None, "REJECT_ANCHOR_NOT_FOUND"
        ns, ne = pos, pos + len(orig_sub)

        if kind == "INSERT_NEWLINE":
            nl_expanded = _expand_contextual_newline_insertions(ns, orig_sub, repl_sub)
            if nl_expanded is None:
                return None, "REJECT_IMPURE_INSERT_NEWLINE"
            for ins_p, _, _, _ in nl_expanded:
                for ls, le in locks:
                    if ls < ins_p < le:
                        return None, "REJECT_ENTITY_LOCK_OVERLAP"
            resolved_patches.extend(nl_expanded)
            continue

        if kind != "STRIP_INLINE_WATERMARK" and abs(len(orig_sub) - len(repl_sub)) > 9:
            return None, "REJECT_LENGTH_DRIFT_PARAPHRASE"

        sub_patches = _decompose_minimal_diff(ns, orig_sub, repl_sub, kind)
        for p_s, p_e, p_r, p_k in sub_patches:
            if p_e > p_s:
                for ls, le in locks:
                    if p_s < le and p_e > ls:
                        return None, "REJECT_ENTITY_LOCK_OVERLAP"
            resolved_patches.append((p_s, p_e, p_r, p_k))

    resolved_patches.sort(key=lambda x: (x[0], x[1]))
    for prev_p, cur_p in zip(resolved_patches, resolved_patches[1:]):
        if cur_p[0] < prev_p[1] or (cur_p[0] == prev_p[0] and cur_p[1] == prev_p[1]):
            return None, "REJECT_OVERLAPPING_EDITS"

    mutated_chars = sum(
        max(ne - ns, len(repl))
        for ns, ne, repl, kind in resolved_patches
        if kind not in ("STRIP_INLINE_WATERMARK", "INSERT_NEWLINE")
    )
    if mutated_chars > max(12, int(len(raw_para) * 0.22)):
        return None, "REJECT_EXCESSIVE_EDIT_RATIO"

    line_starts = [0]
    for ln in raw_para.split("\n")[:-1]:
        line_starts.append(line_starts[-1] + len(ln) + 1)

    ops: List[Dict[str, Any]] = []
    for ns, ne, repl, kind in resolved_patches:
        p_idx = 0
        for li, ls in enumerate(line_starts):
            if ls <= ns:
                p_idx = li
        op_rec: Dict[str, Any] = {
            "op": kind,
            "para_idx": p_idx,
            "pos": ns - line_starts[p_idx],
            "noisy_start": ns,
            "noisy_end": ne,
            "orig": raw_para[ns:ne],
            "target": repl,
            "replacement": repl,
        }
        if kind == "STRIP_INLINE_WATERMARK":
            op_rec["surface"] = raw_para[ns:ne][:140]
        ops.append(op_rec)

    clean_reconstructed = replay_ops_to_clean(raw_para, ops)

    if "clean_paragraph" in parsed and isinstance(parsed["clean_paragraph"], str) and parsed["clean_paragraph"].strip():
        norm_t = re.sub(r"\s+", "\n", parsed["clean_paragraph"].strip())
        norm_r = re.sub(r"\s+", "\n", clean_reconstructed.strip())
        if norm_t != norm_r:
            return None, "REJECT_DIFF_VS_FULLTEXT_MISMATCH"

    for ent in cast:
        if ent and len(ent) >= 2 and raw_para.count(ent) > 0:
            if clean_reconstructed.count(ent) < raw_para.count(ent):
                return None, "REJECT_CAST_COUNT_MUTATED"

    clean_paras = [ln.strip() for ln in clean_reconstructed.split("\n") if ln.strip()]
    if not clean_paras or not is_gold_clean_window(clean_paras, min_chars=15, max_chars=480):
        return None, "REJECT_FAILED_GOLD_CLEAN_GATE"

    clean_joined = "\n".join(clean_paras)
    if replay_ops_to_clean(raw_para, ops) != clean_joined:
        return None, "REJECT_WHITESPACE_REPLAY_DRIFT"

    kinds_set = {op["op"] for op in ops}
    if len(kinds_set) >= 2:
        mode = "compound_mixed"
    elif "STRIP_INLINE_WATERMARK" in kinds_set:
        mode = "ad_and_ps_fold"
    elif "INSERT_NEWLINE" in kinds_set:
        mode = "typesetting_corrupt"
    else:
        mode = "typo_and_censor"

    noisy_lines = raw_para.split("\n")
    para_roles = classify_window_special_blocks(noisy_lines)
    return (
        {
            "sample_id": f"wild35b_prf::{sample_idx}",
            "book_idx": -2,
            "book_title": wild_item.get("book_title", ""),
            "source": wild_item.get("source", ""),
            "genre": "wild_35b_distilled",
            "wild_tags": list(wild_item.get("tags") or []),
            "mode": mode,
            "has_special_block": any(r != "CLEAN" for r in para_roles),
            "para_roles": para_roles,
            "noisy_text": raw_para,
            "clean_target": clean_joined,
            "entity_lock_spans": locks,
            "ops": ops,
        },
        "ACCEPTED",
    )


def _load_progress_resume_safe(progress_path: Path) -> Tuple[Set[str], List[Dict[str, Any]], Counter[str]]:
    processed_keys: Set[str] = set()
    accepted: List[Dict[str, Any]] = []
    stats: Counter[str] = Counter()
    if not progress_path.is_file():
        return processed_keys, accepted, stats
    valid_lines: List[str] = []
    saw_corrupt = False
    with progress_path.open("r", encoding="utf-8", errors="replace") as fh:
        for raw_ln in fh:
            ln = raw_ln.strip()
            if not ln:
                continue
            try:
                row = json.loads(ln)
                k = str(row["key"])
                st = str(row["status"])
                processed_keys.add(k)
                stats[st] += 1
                if st in ("ACCEPTED", "CLEAN") and isinstance(row.get("record"), dict):
                    accepted.append(row["record"])
                valid_lines.append(ln)
            except Exception:
                saw_corrupt = True
    if saw_corrupt:
        # Atomically rewrite valid lines so next append NEVER concatenates onto a partial JSON line!
        tmp_p = progress_path.with_suffix(".progress.clean.tmp")
        with tmp_p.open("w", encoding="utf-8") as out_fh:
            for vl in valid_lines:
                out_fh.write(vl + "\n")
        os.replace(str(tmp_p), str(progress_path))
    return processed_keys, accepted, stats


def _safe_fsync(fh: Any) -> None:
    fh.flush()
    try:
        os.fsync(fh.fileno())
    except OSError:
        pass


def run_self_test_rejection_sampler() -> None:
    wm_token = "[记住本站域名：biqu88·" + "cc]"
    sample_wild = {
        "book_title": "诡秘旅人",
        "chapter_title": "第十二章 夜巡",
        "book_core_cast": ["克莱恩·莫雷蒂", "邓恩"],
        "prev_paragraph": "队长邓恩推开铁门。",
        "raw_paragraph": f"克莱恩·莫雷蒂méiyou犹豫，倾听(身shēn)后的动静，立刻拔出手木仓，低声道：“小心！”{wm_token}邓恩点了点头。",
        "next_paragraph": "走廊尽头的煤气灯闪烁了两下。",
        "tags": ["wild_pinyin_censor", "wild_split_radical", "wild_inline_watermark"],
    }
    # Includes `<think>` block + `(身shēn)` minimal-diff decomposition!
    good_resp = "<think>我检查一下补丁</think>\n" + json.dumps(
        {
            "status": "OK",
            "edits": [
                {"orig": "méiyou", "replacement": "没有", "kind": "CENSOR_RESTORE"},
                {"orig": "倾听(身shēn)后的动静", "replacement": "倾听身后的动静", "kind": "CENSOR_RESTORE"},
                {"orig": "木仓", "replacement": "枪", "kind": "CENSOR_RESTORE"},
                {"orig": wm_token, "replacement": "", "kind": "STRIP_INLINE_WATERMARK"},
            ],
        },
        ensure_ascii=False,
    )
    rec, reason = validate_and_convert_35b_candidate(sample_wild, good_resp, sample_idx=1)
    assert reason == "ACCEPTED" and rec is not None, f"Expected ACCEPTED, got {reason}"
    assert "倾听身后的动静" in rec["clean_target"]
    assert replay_ops_to_clean(rec["noisy_text"], rec["ops"]) == rec["clean_target"]
    # Minimal-diff check: `(身shēn)` should NOT replace `倾听` or `后的动静`!
    assert not any("倾听" in op["orig"] for op in rec["ops"]), f"Non-minimal diff emitted: {rec['ops']}"

    # Non-int occurrence MUST reject (never crash!)
    bad_occ = json.dumps(
        {"status": "OK", "edits": [{"orig": "木仓", "replacement": "枪", "kind": "CENSOR_RESTORE", "occurrence": "first"}]},
        ensure_ascii=False,
    )
    assert validate_and_convert_35b_candidate(sample_wild, bad_occ)[1] == "REJECT_BAD_OCCURRENCE"

    # Impure INSERT_NEWLINE MUST reject!
    bad_nl = json.dumps(
        {"status": "OK", "edits": [{"orig": "！”", "replacement": "。”\n", "kind": "INSERT_NEWLINE"}]},
        ensure_ascii=False,
    )
    assert validate_and_convert_35b_candidate(sample_wild, bad_nl)[1] == "REJECT_IMPURE_INSERT_NEWLINE"

    # Non-empty STRIP_INLINE_WATERMARK MUST reject!
    bad_wm = json.dumps(
        {"status": "OK", "edits": [{"orig": wm_token, "replacement": "改写", "kind": "STRIP_INLINE_WATERMARK"}]},
        ensure_ascii=False,
    )
    assert validate_and_convert_35b_candidate(sample_wild, bad_wm)[1] == "REJECT_BAD_WATERMARK_STRIP"

    # Entity lock overlap MUST reject!
    bad_ent = json.dumps(
        {"status": "OK", "edits": [{"orig": "克莱恩·莫雷蒂", "replacement": "克莱恩.莫雷蒂", "kind": "PUNCT_NORM"}]},
        ensure_ascii=False,
    )
    assert validate_and_convert_35b_candidate(sample_wild, bad_ent)[1] == "REJECT_ENTITY_LOCK_OVERLAP"

    # Corrupt trailing JSONL resume recovery test
    import tempfile

    with tempfile.TemporaryDirectory() as td:
        pp = Path(td) / "test.progress.jsonl"
        pp.write_text('{"key":"k1","status":"SKIP_UNRECOVERABLE"}\n{"key":"k2","statu', encoding="utf-8")
        keys, _, st = _load_progress_resume_safe(pp)
        assert keys == {"k1"} and st["SKIP_UNRECOVERABLE"] == 1
        assert pp.read_text(encoding="utf-8").endswith("}\n")

    print("[QWEN4-35B-REJECTION-SAMPLER v6.10 SELF-TEST] ALL GATES PASSED 100%", flush=True)


def _format_chat_prompt(tokenizer: Any, item: Dict[str, Any], task: str = "wild_distill") -> str:
    sys_p = SYSTEM_PROMPT_HOLDOUT_CLEAN if task == "holdout_clean" else SYSTEM_PROMPT_35B
    msgs = [
        {"role": "system", "content": sys_p},
        {"role": "user", "content": build_user_prompt(item, task=task)},
    ]
    for extra in (
        {"enable_thinking": False, "reasoning_effort": "off"},
        {"enable_thinking": False},
        {"reasoning_effort": "off"},
        {"enable_thinking": False, "reasoning_effort": "none"},
        {},
    ):
        try:
            return tokenizer.apply_chat_template(
                msgs, tokenize=False, add_generation_prompt=True, **extra
            )
        except (TypeError, ValueError):
            continue
    return tokenizer.apply_chat_template(msgs, tokenize=False, add_generation_prompt=True)


def _hf_generate_chunk_safe(model: Any, tokenizer: Any, prompts: Sequence[str], max_new_tokens: int) -> List[str]:
    tokenizer.padding_side = "left"
    if tokenizer.pad_token_id is None:
        tokenizer.pad_token_id = tokenizer.eos_token_id
    enc = None
    try:
        enc = tokenizer(prompts, return_tensors="pt", padding=True, truncation=True, max_length=2048).to("cuda")
        in_len = enc["input_ids"].shape[1]
        with torch.inference_mode():
            gen_ids = model.generate(
                **enc,
                max_new_tokens=max_new_tokens,
                do_sample=False,
                pad_token_id=tokenizer.pad_token_id,
            )
        return [tokenizer.decode(gen_ids[i, in_len:], skip_special_tokens=True) for i in range(len(prompts))]
    except torch.cuda.OutOfMemoryError:
        if enc is not None:
            del enc
        torch.cuda.empty_cache()
        if len(prompts) <= 1:
            return ['{"status": "SKIP_UNRECOVERABLE", "reason": "cuda_oom_single_item"}']
        mid = len(prompts) // 2
        return _hf_generate_chunk_safe(model, tokenizer, prompts[:mid], max_new_tokens) + _hf_generate_chunk_safe(
            model, tokenizer, prompts[mid:], max_new_tokens
        )


def run_cuda_distillation(args: argparse.Namespace) -> None:
    if not torch.cuda.is_available():
        raise RuntimeError("CUDA GPU required for 35B teacher inference (or run --self-test-rejection-sampler).")

    wild_items = list(iter_jsonl_zst(args.input_zst, max_records=(args.max_samples if args.max_samples > 0 else 0)))
    if args.task == "wild_distill":
        wild_items.sort(key=lambda r: (0 if r.get("is_compound") else 1))

    progress_path = args.out_zst.with_suffix(".progress.jsonl")
    progress_path.parent.mkdir(parents=True, exist_ok=True)
    if args.resume:
        processed_keys, accepted_records, stats = _load_progress_resume_safe(progress_path)
        print(f"[35B-RESUME] Resumed {len(processed_keys)} processed ({len(accepted_records)} accepted)", flush=True)
    else:
        if progress_path.is_file():
            progress_path.unlink()
        processed_keys, accepted_records, stats = set(), [], Counter()

    pending_items: List[Tuple[str, Dict[str, Any]]] = []
    with progress_path.open("a", encoding="utf-8") as prog_fh:
        for it in wild_items:
            k = _wild_item_key(it)
            if k in processed_keys:
                continue
            skip_reason = should_pre_skip_wild_item(it) if args.task == "wild_distill" else None
            if skip_reason is not None:
                stats[skip_reason] += 1
                prog_fh.write(json.dumps({"key": k, "status": skip_reason}, ensure_ascii=False) + "\n")
                processed_keys.add(k)
            else:
                pending_items.append((k, it))
        _safe_fsync(prog_fh)

    print(
        f"[QWEN4-35B task={args.task}] Model={args.model_id} Total={len(wild_items)} | "
        f"Pending GPU={len(pending_items)} | Pre-skipped/resumed={len(processed_keys)}",
        flush=True,
    )

    use_vllm = False
    if args.backend in ("auto", "vllm"):
        try:
            import vllm  # noqa: F401
            use_vllm = True
        except ImportError:
            if args.backend == "vllm":
                raise RuntimeError("--backend vllm requested, but `vllm` is not installed.")

    t0 = time.perf_counter()
    if pending_items:
        if use_vllm and args.dtype == "4bit":
            print("[WARN] vLLM backend does not accept --dtype 4bit; falling back to HF generate.", flush=True)
            use_vllm = False
        if use_vllm:
            import dataclasses
            from transformers import AutoTokenizer
            from vllm import LLM, SamplingParams
            from vllm.engine.arg_utils import EngineArgs

            hf_tok = AutoTokenizer.from_pretrained(args.model_id, trust_remote_code=True)
            # Fail-fast chat template check (<0.1s) before 35B weight load
            _ = _format_chat_prompt(hf_tok, pending_items[0][1], task=args.task)

            engine_fields = {f.name for f in dataclasses.fields(EngineArgs)}
            vllm_dtype = "bfloat16" if args.dtype == "bf16" else args.dtype
            llm_kwargs: Dict[str, Any] = {
                "model": args.model_id,
                "dtype": vllm_dtype,
                "trust_remote_code": True,
                "max_model_len": 3072,
                "enable_prefix_caching": True,
                "gpu_memory_utilization": 0.90,
            }
            if "language_model_only" in engine_fields:
                llm_kwargs["language_model_only"] = True
            elif "limit_mm_per_prompt" in engine_fields:
                llm_kwargs["limit_mm_per_prompt"] = {"image": 0, "video": 0}

            llm = None
            last_vllm_err: Optional[Exception] = None
            for attn_be in (None, "FLASHINFER", "TRITON_ATTN"):
                try_kw = dict(llm_kwargs)
                if attn_be is not None and "attention_backend" in engine_fields:
                    try_kw["attention_backend"] = attn_be
                try:
                    llm = LLM(**try_kw)
                    break
                except Exception as exc:
                    last_vllm_err = exc
                    print(f"[WARN] vLLM init failed with attention_backend={attn_be}: {exc}", flush=True)
                    gc.collect()
                    torch.cuda.empty_cache()
            if llm is None:
                assert last_vllm_err is not None
                raise last_vllm_err
            sp = SamplingParams(temperature=0.0, max_tokens=args.max_new_tokens)
            vllm_chunk = max(args.flush_every, args.batch_size * 8)
            try:
                with progress_path.open("a", encoding="utf-8") as prog_fh:
                    for lo in range(0, len(pending_items), vllm_chunk):
                        sub = pending_items[lo : lo + vllm_chunk]
                        prompts = [_format_chat_prompt(hf_tok, it, task=args.task) for _, it in sub]
                        outs = llm.generate(prompts, sp, use_tqdm=False)
                        for (k, it), o in zip(sub, outs):
                            txt_out = o.outputs[0].text if o.outputs else ""
                            if args.task == "holdout_clean":
                                parsed = _extract_first_json_object(txt_out) or {"status": "PARSE_ERROR"}
                                st = str(parsed.get("status") or "UNKNOWN").upper()
                                stats[st] += 1
                                entry: Dict[str, Any] = {"key": k, "status": st}
                                if st == "CLEAN":
                                    accepted_records.append(it)
                                    entry["record"] = it
                                else:
                                    entry["raw_preview"] = txt_out[:180]
                            else:
                                rec, st = validate_and_convert_35b_candidate(it, txt_out, sample_idx=len(accepted_records))
                                stats[st] += 1
                                entry = {"key": k, "status": st}
                                if rec is not None:
                                    accepted_records.append(rec)
                                    entry["record"] = rec
                                elif st.startswith("REJECT_"):
                                    entry["raw_preview"] = txt_out[:180]
                            prog_fh.write(json.dumps(entry, ensure_ascii=False) + "\n")
                        _safe_fsync(prog_fh)
                        done_n = min(len(pending_items), lo + vllm_chunk)
                        print(
                            f"  [35B-VLLM {done_n}/{len(pending_items)}] ({time.perf_counter()-t0:.1f}s) "
                            f"accepted={len(accepted_records)} stats={dict(stats)}",
                            flush=True,
                        )
            finally:
                del llm
                gc.collect()
                torch.cuda.empty_cache()
        else:
            from ml.teacher.v10_distill_dual_teachers_cuda import load_hf_bf16_teacher

            model, tokenizer, _, _ = load_hf_bf16_teacher(
                args.model_id, attn_impl=args.attn_impl, dtype_mode=args.dtype
            )
            unflushed = 0
            try:
                with progress_path.open("a", encoding="utf-8") as prog_fh:
                    for lo in range(0, len(pending_items), args.batch_size):
                        sub = pending_items[lo : lo + args.batch_size]
                        prompts = [_format_chat_prompt(tokenizer, it, task=args.task) for _, it in sub]
                        decoded_list = _hf_generate_chunk_safe(model, tokenizer, prompts, args.max_new_tokens)

                        for (k, it), out_txt in zip(sub, decoded_list):
                            if args.task == "holdout_clean":
                                parsed = _extract_first_json_object(out_txt) or {"status": "PARSE_ERROR"}
                                st = str(parsed.get("status") or "UNKNOWN").upper()
                                stats[st] += 1
                                entry = {"key": k, "status": st}
                                if st == "CLEAN":
                                    accepted_records.append(it)
                                    entry["record"] = it
                                else:
                                    entry["raw_preview"] = out_txt[:180]
                            else:
                                rec, st = validate_and_convert_35b_candidate(it, out_txt, sample_idx=len(accepted_records))
                                stats[st] += 1
                                entry = {"key": k, "status": st}
                                if rec is not None:
                                    accepted_records.append(rec)
                                    entry["record"] = rec
                                elif st.startswith("REJECT_"):
                                    entry["raw_preview"] = out_txt[:180]
                            prog_fh.write(json.dumps(entry, ensure_ascii=False) + "\n")
                            unflushed += 1

                        done_n = min(len(pending_items), lo + args.batch_size)
                        if unflushed >= args.flush_every or done_n == len(pending_items):
                            _safe_fsync(prog_fh)
                            unflushed = 0
                            print(
                                f"  [35B-HF {done_n}/{len(pending_items)}] ({time.perf_counter()-t0:.1f}s) "
                                f"accepted={len(accepted_records)} stats={dict(stats)}",
                                flush=True,
                            )
            finally:
                del model
                gc.collect()
                torch.cuda.empty_cache()

    with atomic_zst_jsonl_writer(args.out_zst) as writer:
        for r in accepted_records:
            writer(r)

    report = {
        "task": args.task,
        "model_id": args.model_id,
        "backend_used": "vllm" if use_vllm else "hf_generate",
        "dtype": args.dtype,
        "total_input_pool": len(wild_items),
        "accepted_count": len(accepted_records),
        "acceptance_rate_over_total": round(len(accepted_records) / max(1, len(wild_items)), 4),
        "rejection_breakdown": dict(stats),
        "progress_checkpoint": str(progress_path),
        "out_zst": str(args.out_zst),
    }
    args.report_json.parent.mkdir(parents=True, exist_ok=True)
    args.report_json.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[35B-DISTILL DONE] {json.dumps(report, ensure_ascii=False)}", flush=True)


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Qwen4-35B-A3B-FP8 Wild Proofreading & Holdout Cleaner (v6.10).")
    parser.add_argument("--task", choices=("wild_distill", "holdout_clean"), default="wild_distill")
    parser.add_argument("--input-zst", type=Path, default=DEFAULT_WILD_POOL_ZST)
    parser.add_argument("--out-zst", type=Path, default=DEFAULT_OUT_DISTILLED_ZST)
    parser.add_argument("--report-json", type=Path, default=DEFAULT_REJECT_LOG_JSON)
    parser.add_argument("--model-id", default=PRIMARY_HF_MODEL_ID)
    parser.add_argument("--backend", choices=("auto", "vllm", "hf"), default="auto")
    parser.add_argument("--dtype", choices=("auto", "bf16", "4bit"), default="auto")
    parser.add_argument("--attn-impl", default="sdpa")
    parser.add_argument("--batch-size", type=int, default=8)
    parser.add_argument("--flush-every", type=int, default=50)
    parser.add_argument("--resume", action="store_true", default=True)
    parser.add_argument("--no-resume", dest="resume", action="store_false")
    parser.add_argument("--max-new-tokens", type=int, default=320)
    parser.add_argument("--max-samples", type=int, default=0)
    parser.add_argument("--self-test-rejection-sampler", action="store_true")
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> None:
    args = parse_args(argv)
    if args.self_test_rejection_sampler:
        run_self_test_rejection_sampler()
        return
    run_cuda_distillation(args)


if __name__ == "__main__":
    main()
