#!/usr/bin/env python3
"""Build V10 Full-Book Trajectory Dataset, N1-N8 Symmetric Wild-Noise Vaccine & Dual-Teacher Core.

Consumes zero-defect verified complete novels from `ml/data_cache_v10/clean_complete_1200.jsonl`
and produces:
  - `ml/data_cache_v10/train.jsonl` (56,000 samples with symmetric N1-N8 wild-noise immunization)
  - `ml/data_cache_v10/val.jsonl` (4,800 samples)
  - `ml/data_cache_v10/val_full_chapter.jsonl` (4,800 full-chapter samples)
  - `ml/data_cache_v10/teacher_core.jsonl` (7,200 stratified hard samples sorted for LCP cache reuse,
     including >=15% wild-noise immunized samples for teacher noise-invariance distillation)
  - `ml/data_cache_v10/audit_manifest.jsonl` (100% PASS admission lock for `train_student.py`)
  - `ml/data_cache_v10/v10_dataset_summary.json`

Implements `docs/V10_WILD_NOISE_IMMUNIZATION_PLAN.md`:
  - N1 (4%): Wild bare domains (`.icu`, `.cx`, `.top`, `.tw`), dot-split URLs, full-width URLs, WeChat homophones
  - N2 (4%): Anti-censor `**`, `口口`,星号分隔 (`政*府`), pinyin (`shā人`), radical split (`木仓`), `【血】`
  - N3 (5%): Benign 1-2 line author PS / thank-you / `(本章完)` tail (`para_label=0.0` on clean chapters!)
  - N4 (4%): Multi-page scrape mid-sentence split (+ optional `(2/3)`) or dense multi-paragraph wall merge
  - N5 (3%): Residual volume/chapter/word-count/timestamp header at paragraph 0
  - N6 (3%): Half-width ASCII punctuation mix + minor OCR/TTF lookalike character swaps
  - N7 (>=5% floor): Native web-novel structured blocks (`【宿主：...】` system panels / `1L/2L` forum threads)
  - N8 (built-in): 65% empty `prev_tail` on `sparse_probe` jumps
  - Shortcut Gate: Verifies wild-noise surface classifier (`TF-IDF + char/punct/noise stats`) ROC-AUC <= 0.52.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import copy
import hashlib
import json
import math
import os
from pathlib import Path
import random
import shutil
import subprocess
import re
import sys
import time
from typing import Any, Sequence

import numpy as np
from sklearn.feature_extraction.text import TfidfVectorizer
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import roc_auc_score
from sklearn.model_selection import StratifiedKFold
from scipy.sparse import csr_matrix, hstack

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.data.build_dataset import (  # noqa: E402
    GENRE_LIST,
    CleanBook,
    CleanChapter,
    SplitDonorIndex,
    _build_author_note_paragraphs,
    _build_stub_paragraphs,
    _split_sentences,
    extract_sentences,
)
from ml.data.clean_dataset_surgical import (  # noqa: E402
    SCHEMA_KEYS,
    _sync_desensitized_subset,
    _write_jsonl_atomic,
    clean_line_tier1,
    clean_multiline_text,
    normalize_title,
)
from ml.data.entity_desensitizer import extract_entities  # noqa: E402

DEFAULT_V10_DIR = REPO_ROOT / "ml/data_cache_v10"

V10_SCHEMA_KEYS = tuple(list(SCHEMA_KEYS) + ["wild_noise_tags"])

V10_ARCHETYPE_RATIOS: list[tuple[str, float]] = [
    ("CLEAN_CONTIGUOUS", 0.23),
    ("CLEAN_POV_CUTAWAY", 0.16),
    ("WHOLE_FOREIGN_CROSS_GENRE", 0.06),
    ("WHOLE_FOREIGN_SAME_GENRE", 0.11),
    ("WHOLE_FOREIGN_SAME_AUTHOR", 0.12),
    ("MID_CHAPTER_SPLICE", 0.16),
    ("VIP_FRAGMENT_SOUP", 0.10),
    ("NON_STORY_AND_STUB", 0.06),
]

V10_TEACHER_CORE_WEIGHTS: list[tuple[str, float]] = [
    ("CLEAN_POV_CUTAWAY", 0.23),
    ("WHOLE_FOREIGN_SAME_AUTHOR", 0.21),
    ("WHOLE_FOREIGN_SAME_GENRE", 0.13),
    ("MID_CHAPTER_SPLICE", 0.20),
    ("VIP_FRAGMENT_SOUP", 0.11),
    ("CLEAN_CONTIGUOUS", 0.08),
    ("NON_STORY_AND_STUB", 0.04),
]

CH_HEAD_RE = re.compile(
    r"^(?:第[零〇一二三四五六七八九十百千万\d]+[章节回卷集部篇]|楔子|序章|引子|尾声|番外)"
)
BENIGN_DIVIDERS = ["* * *", "——————", "…………", "——"]
NATIVE_STRUCTURED_LINE_RE = re.compile(
    r"(?:【[^】\n]{2,40}[：:][^】\n]{1,60}】|^\s*\d{1,3}\s*[楼L]\s*[：:]|^\s*\[[^\]]{2,30}[：:][^\]]{1,40}\])"
)

# ---------------------------------------------------------------------------
# N1-N6 Wild-Noise Templates (100% disjoint from Stage B clean mother corpus)
# ---------------------------------------------------------------------------

N1_WILD_DOMAIN_SNIPPETS: tuple[str, ...] = (
    "biquge99.icu",
    "69shuba.cx",
    "shuhaige88.top",
    "x23us.tw",
    "kanunu9.xyz",
    "w·w·w·b·q·g·9·点com",
    "ｂｉｑｕｇｅ．ｃｏｍ",
    "６９ｓｈｕｂａ．ｃｘ",
    "（搜薇~信~号看最新更）",
    "【备用站：kanshu77·la】",
)

N2_CENSOR_LEXICON: tuple[tuple[str, tuple[str, ...]], ...] = (
    ("政府", ("政*府", "zhèng府")),
    ("杀人", ("shā人", "杀*人", "**")),
    ("死亡", ("sǐ亡", "死*亡")),
    ("警察", ("警*察", "jǐng察")),
    ("尸体", ("尸*体", "口口")),
    ("鲜血", ("鲜【血】", "鲜*血")),
    ("手枪", ("手木仓", "手*枪")),
    ("开枪", ("开木仓", "开*枪")),
    ("暴力", ("暴*力", "口口")),
    ("脖子", ("脖*子", "口口")),
    ("胸口", ("胸*口", "口口")),
    ("疯狂", ("疯*狂", "**")),
)

N3_BENIGN_PS_TAILS: tuple[tuple[str, ...], ...] = (
    ("PS：感谢书友们的月票与打赏支持，今晚还有一更！",),
    ("（本章完）",),
    ("PS：今天状态不错，明天中午十二点继续万字更新，求张推荐票~",),
    ("感谢各位书友一路追读支持！", "（本章完，求月票~）"),
    ("PS：前面有个小bug已经顺手修啦，大家晚安~",),
    ("求波月票和推荐票，你们的支持就是码字最大的动力！",),
)

N5_HEADER_TEMPLATES: tuple[str, ...] = (
    "第一卷 潜龙在渊 第{ch_no}章 风起（4000字大章）",
    "更新时间：2026-09-{day:02d} 字数：{words}",
    "第二卷 纵横天下 第{ch_no}章 破局（二合一章节）",
    "本章字数：{words} 更新时间：2026-10-{day:02d} 20:00",
    "正文卷 第{ch_no}章 变数（求订阅）",
)

N6_PUNCT_MAP: dict[str, str] = {
    "，": ",",
    "。": ".",
    "！": "!",
    "？": "?",
    "“": '"',
    "”": '"',
    "：": ":",
}

N6_LOOKALIKE_SWAPS: tuple[tuple[str, str], ...] = (
    ("的", "白勺"),
    ("已经", "己经"),
    ("自己", "自已"),
    ("时候", "时侯"),
)

CJK_PAIR_RE = re.compile(r"[\u4e00-\u9fff]{2}")


class V10BookMeta:
    """Sidecar per-book metadata preserving Gate-5 `prevContiguous`, Gate-6 `nonStoryChapters` & N7 chapters."""

    __slots__ = ("prev_contiguous", "non_story_paras", "is_epic", "structured_positions")

    def __init__(
        self,
        prev_contiguous: list[bool],
        non_story_paras: list[list[str]],
        is_epic: bool,
        structured_positions: list[int],
    ) -> None:
        self.prev_contiguous = prev_contiguous
        self.non_story_paras = non_story_paras
        self.is_epic = is_epic
        self.structured_positions = structured_positions


def _is_native_structured_chapter(paras: Sequence[str]) -> bool:
    hits = 0
    for p in paras:
        if NATIVE_STRUCTURED_LINE_RE.search(p):
            hits += 1
            if hits >= 4:
                return True
    return False


def _genre_to_id(genre: str) -> int:
    if genre in GENRE_LIST:
        return GENRE_LIST.index(genre)
    fallback_map = {
        "wuxia": "eastern_fantasy",
        "ancient_romance": "romance",
        "modern_romance": "romance",
        "game_esports": "game",
        "military_spy": "military",
    }
    mapped = fallback_map.get(genre, "urban")
    return GENRE_LIST.index(mapped) if mapped in GENRE_LIST else 0


def _partition_authors_train_val(
    raw_books: list[dict[str, Any]],
    val_ratio: float = 0.12,
    seed: int = 20261219,
) -> tuple[set[str], set[str]]:
    """Partition canonical authors into disjoint train vs val sets, stratifying multi-book & epic authors."""
    rng = random.Random(seed)
    by_author: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for b in raw_books:
        akey = str(b["author"]).strip().lower()
        by_author[akey].append(b)

    multi_authors = sorted(a for a, bs in by_author.items() if len(bs) >= 2)
    single_epic_authors = sorted(
        a
        for a, bs in by_author.items()
        if len(bs) == 1 and int(bs[0].get("storyChapterCount", len(bs[0]["chapters"]))) >= 350
    )
    single_reg_authors = sorted(
        a
        for a, bs in by_author.items()
        if len(bs) == 1 and int(bs[0].get("storyChapterCount", len(bs[0]["chapters"]))) < 350
    )

    rng.shuffle(multi_authors)
    rng.shuffle(single_epic_authors)
    rng.shuffle(single_reg_authors)

    val_authors: set[str] = set()
    if len(multi_authors) >= 4:
        n_val_multi = max(1, int(round(len(multi_authors) * val_ratio)))
        val_authors.update(multi_authors[:n_val_multi])
    elif len(multi_authors) >= 2 and len(raw_books) >= 12:
        val_authors.add(multi_authors[0])

    if len(single_epic_authors) >= 4:
        n_val_epic = max(1, int(round(len(single_epic_authors) * val_ratio)))
        val_authors.update(single_epic_authors[:n_val_epic])

    target_val_books = max(2, int(round(len(raw_books) * val_ratio)))
    cur_val_books = sum(len(by_author[a]) for a in val_authors)

    for a in single_reg_authors + single_epic_authors + multi_authors:
        if cur_val_books >= target_val_books:
            break
        if a in val_authors:
            continue
        if len(by_author[a]) >= 2 and sum(1 for ma in multi_authors if ma not in val_authors) <= 1:
            continue
        val_authors.add(a)
        cur_val_books += len(by_author[a])

    train_authors = set(by_author.keys()) - val_authors
    if not train_authors and val_authors:
        moved = next(iter(val_authors))
        val_authors.remove(moved)
        train_authors.add(moved)
    assert not (train_authors & val_authors), "Author leakage between train and val!"
    return train_authors, val_authors


def _score_book_pov_item(item: dict[str, Any]) -> tuple[int, list[str], list[list[float]]]:
    bid = int(item["bid"])
    early_refs = item["early_refs"]
    stride_slices = item["stride_slices"]  # list of [pos, slice_txt]
    n_chs = int(item["n_chs"])
    anchor_cast = set(extract_entities(early_refs).persons)
    pov_scored: list[tuple[int, int, int, float]] = []
    for pos, sample_slice in stride_slices:
        own_hits = sum(sample_slice.count(p) for p in anchor_cast)
        ch_pers = set(extract_entities([sample_slice]).persons)
        foreign_pers = len(ch_pers - anchor_cast)
        hardness = (
            1.0 / (1.0 + own_hits)
            + 0.15 * min(5, foreign_pers)
            + 0.15 * (pos >= n_chs // 2)
        )
        pov_scored.append((own_hits, -foreign_pers, int(pos), float(hardness)))
    pov_scored.sort(key=lambda t: (t[0], t[1], -t[2]))
    top_k = max(4, min(16, len(pov_scored) // 4))
    pov_candidates = [[int(pos), round(float(hardness), 4)] for _, _, pos, hardness in pov_scored[:top_k]]
    if not pov_candidates:
        pov_candidates = [[n_chs - 1, 0.5]]
    return bid, sorted(anchor_cast), pov_candidates


def _run_pov_worker_cli(in_path: Path, out_path: Path) -> None:
    with in_path.open("r", encoding="utf-8") as fin, out_path.open("w", encoding="utf-8") as fout:
        for ln in fin:
            s = ln.strip()
            if not s:
                continue
            bid, cast_list, pov_cands = _score_book_pov_item(json.loads(s))
            fout.write(json.dumps([bid, cast_list, pov_cands], ensure_ascii=False) + "\n")


def _run_desens_worker_cli(in_path: Path, out_path: Path) -> None:
    from ml.data.entity_desensitizer import desensitize_chapter
    with in_path.open("r", encoding="utf-8") as fin, out_path.open("w", encoding="utf-8") as fout:
        for ln in fin:
            s = ln.strip()
            if not s:
                continue
            idx, paras, ctx = json.loads(s)
            des, _ = desensitize_chapter(paras, context_texts=ctx)
            fout.write(json.dumps([int(idx), des], ensure_ascii=False) + "\n")


def _parallel_pov_extract(pov_tasks: list[dict[str, Any]], workers: int) -> dict[int, tuple[set[str], list[tuple[int, float]]]]:
    eff_w = max(1, min(int(workers), len(pov_tasks) // 8 or 1))
    if eff_w <= 1:
        out_map: dict[int, tuple[set[str], list[tuple[int, float]]]] = {}
        for item in pov_tasks:
            bid, cast_l, cands = _score_book_pov_item(item)
            out_map[bid] = (set(cast_l), [(int(x[0]), float(x[1])) for x in cands])
        return out_map

    tmp_dir = Path(f"/tmp/v10_pov_{os.getpid()}_{int(time.time() * 1000)}")
    tmp_dir.mkdir(parents=True, exist_ok=True)
    try:
        shards: list[list[dict[str, Any]]] = [[] for _ in range(eff_w)]
        for i, t in enumerate(pov_tasks):
            shards[i % eff_w].append(t)
        procs: list[subprocess.Popen[bytes]] = []
        out_files: list[Path] = []
        for wi, shard in enumerate(shards):
            if not shard:
                continue
            s_in = tmp_dir / f"pov_in_{wi}.jsonl"
            s_out = tmp_dir / f"pov_out_{wi}.jsonl"
            out_files.append(s_out)
            with s_in.open("w", encoding="utf-8") as f:
                for item in shard:
                    f.write(json.dumps(item, ensure_ascii=False) + "\n")
            procs.append(
                subprocess.Popen(
                    [sys.executable, str(Path(__file__).resolve()), "--pov-worker-in", str(s_in), "--pov-worker-out", str(s_out)],
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                )
            )
        for wi, proc in enumerate(procs):
            _, err_b = proc.communicate()
            if proc.returncode != 0:
                raise RuntimeError(f"POV worker {wi} failed: {err_b.decode('utf-8', 'replace')[-600:]}")
        out_map = {}
        for s_out in out_files:
            with s_out.open("r", encoding="utf-8") as f:
                for ln in f:
                    if ln.strip():
                        bid, cast_l, cands = json.loads(ln)
                        out_map[int(bid)] = (set(cast_l), [(int(x[0]), float(x[1])) for x in cands])
        return out_map
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)


def _desensitize_records_subprocess(records: list[dict[str, Any]], workers: int) -> None:
    if not records:
        return
    eff_w = max(1, min(int(workers), len(records) // 64 or 1))
    if eff_w <= 1:
        from ml.data.entity_desensitizer import desensitize_chapter
        for rec in records:
            ctx = list(rec["anchor_texts"])
            if rec.get("prev_tail"):
                ctx.append(rec["prev_tail"])
            if rec.get("next_head"):
                ctx.append(rec["next_head"])
            des, _ = desensitize_chapter(rec["paragraphs"], context_texts=ctx)
            rec["desensitized_paragraphs"] = des
        return

    tmp_dir = Path(f"/tmp/v10_desens_{os.getpid()}_{int(time.time() * 1000)}")
    tmp_dir.mkdir(parents=True, exist_ok=True)
    try:
        shards: list[list[tuple[int, list[str], list[str]]]] = [[] for _ in range(eff_w)]
        for idx, rec in enumerate(records):
            ctx = list(rec["anchor_texts"])
            if rec.get("prev_tail"):
                ctx.append(rec["prev_tail"])
            if rec.get("next_head"):
                ctx.append(rec["next_head"])
            shards[idx % eff_w].append((idx, rec["paragraphs"], ctx))

        procs: list[subprocess.Popen[bytes]] = []
        out_files: list[Path] = []
        for wi, shard in enumerate(shards):
            if not shard:
                continue
            s_in = tmp_dir / f"des_in_{wi}.jsonl"
            s_out = tmp_dir / f"des_out_{wi}.jsonl"
            out_files.append(s_out)
            with s_in.open("w", encoding="utf-8") as f:
                for item in shard:
                    f.write(json.dumps(item, ensure_ascii=False) + "\n")
            procs.append(
                subprocess.Popen(
                    [sys.executable, str(Path(__file__).resolve()), "--desens-worker-in", str(s_in), "--desens-worker-out", str(s_out)],
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                )
            )
        for wi, proc in enumerate(procs):
            _, err_b = proc.communicate()
            if proc.returncode != 0:
                raise RuntimeError(f"Desens worker {wi} failed: {err_b.decode('utf-8', 'replace')[-600:]}")
        for s_out in out_files:
            with s_out.open("r", encoding="utf-8") as f:
                for ln in f:
                    if ln.strip():
                        idx, des = json.loads(ln)
                        records[int(idx)]["desensitized_paragraphs"] = des
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)


def load_v10_clean_books(
    corpus_path: Path,
    min_books: int = 1200,
    max_adv_books: int = 2400,
    val_ratio: float = 0.12,
    seed: int = 20261219,
    workers: int = 8,
) -> tuple[list[CleanBook], list[CleanBook], dict[int, V10BookMeta], list[dict[str, Any]]]:
    """Load verified complete books into CleanBook objects + V10BookMeta + audit_manifest rows."""
    if not corpus_path.is_file():
        raise FileNotFoundError(f"Missing V10 clean complete corpus: {corpus_path}")

    raw_books: list[dict[str, Any]] = []
    seen_titles: set[str] = set()
    with corpus_path.open("r", encoding="utf-8") as f:
        for line_no, raw in enumerate(f, start=1):
            s = raw.strip()
            if not s:
                continue
            b = json.loads(s)
            if not b.get("sevenGateVerified", False):
                raise ValueError(f"{corpus_path}:{line_no} book {b.get('title')!r} missing sevenGateVerified=True")
            nt = normalize_title(str(b.get("title", "")))
            if not nt or nt in seen_titles:
                continue
            if len(b.get("chapters", [])) < 40:
                continue
            seen_titles.add(nt)
            raw_books.append(b)
            if len(raw_books) >= max_adv_books:
                break

    if len(raw_books) < min_books:
        raise ValueError(
            f"V10 corpus at {corpus_path} has {len(raw_books)} books, below required --min-books={min_books}"
        )

    train_authors, val_authors = _partition_authors_train_val(raw_books, val_ratio=val_ratio, seed=seed)
    all_authors_sorted = sorted({str(b["author"]).strip().lower() for b in raw_books})
    author_to_id = {a: idx for idx, a in enumerate(all_authors_sorted)}

    train_books: list[CleanBook] = []
    val_books: list[CleanBook] = []
    meta_by_bid: dict[int, V10BookMeta] = {}
    manifest_rows: list[dict[str, Any]] = []
    pending_books: list[dict[str, Any]] = []
    pov_tasks: list[dict[str, Any]] = []

    for bid, b in enumerate(raw_books):
        title = normalize_title(str(b["title"]))
        author = str(b["author"]).strip()
        akey = author.lower()
        aid = author_to_id[akey]
        raw_genre = str(b.get("genre", "urban"))
        gid = _genre_to_id(raw_genre)
        canon_genre = GENRE_LIST[gid]
        split_name = "val" if akey in val_authors else "train"

        clean_chs: list[CleanChapter] = []
        prev_contig_flags: list[bool] = []
        structured_positions: list[int] = []

        for pos, ch in enumerate(b["chapters"]):
            txt = str(ch.get("text", "")).strip()
            paras = [ln.strip() for ln in txt.splitlines() if ln.strip()]
            if len(paras) < 4 or len(txt) < 400:
                continue
            is_prev_contig = bool(ch.get("prevContiguous", False)) and len(clean_chs) > 0 and (
                int(ch.get("storyPos", pos)) == pos
            )
            cur_idx = len(clean_chs)
            if cur_idx >= 3 and _is_native_structured_chapter(paras):
                structured_positions.append(cur_idx)
            clean_chs.append(
                CleanChapter(
                    index=int(ch.get("index", pos)),
                    title=str(ch.get("title", "")).strip(),
                    text="\n".join(paras),
                    paragraphs=paras,
                    sentences=(),
                )
            )
            prev_contig_flags.append(is_prev_contig if len(clean_chs) > 1 else False)

        if len(clean_chs) < 30:
            continue

        n_chs = len(clean_chs)
        cast_positions = sorted({0, 1, 2, min(5, n_chs - 1), n_chs // 6, n_chs // 3})
        early_refs = [clean_chs[i].text[:1800] for i in cast_positions]
        stride = max(1, n_chs // 48)
        stride_slices = [[pos, clean_chs[pos].text[:2000]] for pos in range(4, n_chs, stride)]
        pov_tasks.append({"bid": bid, "n_chs": n_chs, "early_refs": early_refs, "stride_slices": stride_slices})
        pending_books.append(
            {
                "bid": bid,
                "b": b,
                "title": title,
                "author": author,
                "akey": akey,
                "aid": aid,
                "raw_genre": raw_genre,
                "gid": gid,
                "canon_genre": canon_genre,
                "split_name": split_name,
                "clean_chs": clean_chs,
                "prev_contig_flags": prev_contig_flags,
                "structured_positions": structured_positions,
            }
        )

    del raw_books
    print(f"[V10-BOOKS-PARSED] Parsed {len(pending_books)} books; scoring POV cast across {workers} subprocess workers...", flush=True)
    pov_map = _parallel_pov_extract(pov_tasks, workers=workers)
    del pov_tasks

    for item in pending_books:
        bid = item["bid"]
        b = item["b"]
        title = item["title"]
        author = item["author"]
        akey = item["akey"]
        aid = item["aid"]
        raw_genre = item["raw_genre"]
        gid = item["gid"]
        canon_genre = item["canon_genre"]
        split_name = item["split_name"]
        clean_chs = item["clean_chs"]
        prev_contig_flags = item["prev_contig_flags"]
        structured_positions = item["structured_positions"]
        n_chs = len(clean_chs)
        anchor_cast, pov_candidates = pov_map[bid]

        wide_pos = [pos for pos in range(max(10, n_chs // 4), n_chs)]

        non_story_paras: list[list[str]] = []
        for nch in b.get("nonStoryChapters", []):
            ntxt = str(nch.get("text", "")).strip()
            nps = [ln.strip() for ln in ntxt.splitlines() if ln.strip()]
            if 1 <= len(nps) <= 40 and 20 <= len(ntxt) <= 2500:
                non_story_paras.append(nps)

        cb = CleanBook(
            book_id=bid,
            title=title,
            norm_title=title,
            author=author,
            author_key=akey,
            author_id=aid,
            genre=canon_genre,
            genre_id=gid,
            source=str(b.get("source", "")),
            chapters=clean_chs,
            anchor_cast=anchor_cast,
            pov_candidates=pov_candidates,
            wide_span_positions=wide_pos,
        )
        meta_by_bid[bid] = V10BookMeta(
            prev_contiguous=prev_contig_flags,
            non_story_paras=non_story_paras,
            is_epic=(n_chs >= 350),
            structured_positions=structured_positions,
        )
        if split_name == "val":
            val_books.append(cb)
        else:
            train_books.append(cb)

        manifest_rows.append(
            {
                "record_type": "book",
                "book_id": bid,
                "verdict": "PASS",
                "split": split_name,
                "title": title,
                "true_author": author,
                "author_id": aid,
                "genre": canon_genre,
                "raw_genre": raw_genre,
                "genre_id": gid,
                "source": cb.source,
                "story_chapters": n_chs,
                "is_epic": n_chs >= 350,
            }
        )

    return train_books, val_books, meta_by_bid, manifest_rows


def _pick_v10_trajectory_anchors(
    book: CleanBook,
    target_pos: int,
    rng: random.Random,
    n_anchors: int = 5,
    mode: str = "trajectory",
) -> list[str]:
    """Select causal complete-book memory anchors up to 1,600 chars each (supporting 4,096-token teacher budget)."""
    chs = book.chapters
    n_chs = len(chs)
    front_cap = min(10, max(3, n_chs // 10), n_chs)
    front_pool = [i for i in range(front_cap) if i != target_pos]
    if not front_pool:
        front_pool = [i for i in range(min(6, n_chs)) if i != target_pos] or [0]

    chosen_idxs: list[int] = []
    if mode == "front_safe" or target_pos <= front_cap + 2:
        k_take = min(n_anchors, len(front_pool))
        det_front = front_pool[: min(len(front_pool), max(k_take, 4))]
        chosen_idxs = sorted(rng.sample(det_front, min(k_take, len(det_front))))
    elif mode == "sparse_probe":
        k_front = min(2, len(front_pool))
        chosen_idxs.extend(front_pool[:k_front])
        mid_hi = max(front_cap, target_pos - 5)
        if mid_hi > front_cap:
            grid = sorted(
                {
                    min(mid_hi - 1, max(front_cap, int(n_chs * q)))
                    for q in (0.20, 0.35, 0.50, 0.65, 0.80)
                    if int(n_chs * q) < mid_hi and int(n_chs * q) != target_pos
                }
            )
            if grid:
                k_mid = min(n_anchors - len(chosen_idxs), len(grid))
                chosen_idxs.extend(sorted(rng.sample(grid, k_mid)))
    else:
        k_front = min(2, len(front_pool))
        chosen_idxs.extend(front_pool[:k_front])
        causal_hi = max(front_cap, target_pos)
        if causal_hi > front_cap + 1:
            rem = n_anchors - len(chosen_idxs)
            span = causal_hi - front_cap
            for b_i in range(rem):
                lo = front_cap + int(span * b_i / max(1, rem))
                hi = front_cap + int(span * (b_i + 1) / max(1, rem)) - 1
                hi = max(lo, min(causal_hi - 1, hi))
                cand = min(hi, max(lo, (((lo + hi) // 2) // 4) * 4))
                if cand != target_pos and cand not in chosen_idxs:
                    chosen_idxs.append(cand)

    chosen_idxs = sorted(set(chosen_idxs))[:n_anchors]
    if not chosen_idxs:
        chosen_idxs = [0 if target_pos != 0 else min(1, n_chs - 1)]

    anchors_out: list[str] = []
    for idx in chosen_idxs:
        raw_slice = chs[idx].text[:1650]
        cl = clean_multiline_text(raw_slice, is_b256=False)
        anchors_out.append(cl if cl else raw_slice)
    return anchors_out


def _sample_target_pos_tail_weighted(n_chs: int, rng: random.Random) -> tuple[int, str]:
    min_p = min(3, n_chs - 1)
    r = rng.random()
    if n_chs >= 80 and r < 0.42:
        tail_span = min(80, max(25, n_chs // 4))
        pos = rng.randint(max(min_p, n_chs - tail_span), n_chs - 1)
        anc_mode = "sparse_probe" if rng.random() < 0.55 else "trajectory"
        return pos, anc_mode
    if r < 0.78:
        lo = max(min_p, n_chs // 4)
        pos = rng.randint(lo, n_chs - 1)
        anc_mode = "trajectory" if rng.random() < 0.70 else "front_safe"
        return pos, anc_mode
    pos = rng.randint(min_p, n_chs - 1)
    return pos, "trajectory"


def _sample_target_len(avail: int, rng: random.Random, force_full: bool = False) -> int:
    if force_full:
        return min(avail, 160)
    r = rng.random()
    if r < 0.20:
        tgt = rng.randint(14, 26)
    elif r < 0.60:
        tgt = rng.randint(27, 58)
    else:
        tgt = avail if avail <= 160 else rng.randint(59, min(160, avail))
    return min(avail, max(min(avail, 10), tgt))


def _adj_prev_tail_v10(
    book: CleanBook,
    meta: V10BookMeta,
    pos: int,
    rng: random.Random,
    drop_prob: float,
) -> str:
    if pos <= 0 or rng.random() < drop_prob:
        return ""
    if pos >= len(meta.prev_contiguous) or not meta.prev_contiguous[pos]:
        return ""
    prev_ch = book.chapters[pos - 1]
    return clean_multiline_text(prev_ch.text[-520:], is_b256=False)


def _extract_v10_window(
    book: CleanBook,
    meta: V10BookMeta,
    pos: int,
    rng: random.Random,
    prev_drop_prob: float,
    prefer_start: bool = False,
    force_full: bool = False,
    prepend_title_prob: float = 0.18,
) -> tuple[list[str], str]:
    ch = book.chapters[pos]
    orig_paras = list(ch.paragraphs)
    orig_len = len(orig_paras)
    tp = _sample_target_len(orig_len, rng, force_full=force_full)

    if tp >= orig_len:
        start, end = 0, orig_len
    elif prefer_start or rng.random() < 0.72:
        start, end = 0, tp
    else:
        start = rng.randint(0, orig_len - tp)
        end = start + tp

    paras = list(orig_paras[start:end])
    base_prev = _adj_prev_tail_v10(book, meta, pos, rng, drop_prob=prev_drop_prob)

    if start > 0:
        prefix_ctx = "\n".join(orig_paras[:start])
        if base_prev:
            prev_tail = (base_prev + "\n" + prefix_ctx)[-520:]
        elif rng.random() >= prev_drop_prob:
            prev_tail = prefix_ctx[-520:]
        else:
            prev_tail = ""
    else:
        prev_tail = base_prev

    if start == 0 and paras and not CH_HEAD_RE.match(paras[0].strip()) and rng.random() < prepend_title_prob:
        if ch.title and 2 <= len(ch.title) <= 32:
            paras = [ch.title] + paras

    clean_prev = clean_multiline_text(prev_tail, is_b256=False) if prev_tail else ""
    return paras, clean_prev


def _gather_multi_chapter_paras(
    book: CleanBook,
    meta: V10BookMeta,
    start_pos: int,
    min_paras: int,
) -> list[str]:
    paras = list(book.chapters[start_pos].paragraphs)
    pos = start_pos + 1
    while len(paras) < min_paras and pos < len(book.chapters):
        if not meta.prev_contiguous[pos]:
            break
        paras.extend(book.chapters[pos].paragraphs)
        pos += 1
    return paras


def _collect_book_sentences(book: CleanBook, ch_positions: Sequence[int], min_len: int = 4) -> list[str]:
    out: list[str] = []
    for p_idx in ch_positions:
        ch = book.chapters[p_idx]
        srcs = ch.sentences if ch.sentences else _split_sentences(ch.text)
        for s in srcs:
            st = s.strip()
            if len(st) >= min_len and st.count("“") == st.count("”"):
                out.append(st)
    return out


def _collect_book_paras(book: CleanBook, ch_positions: Sequence[int], max_len: int = 160) -> list[str]:
    out: list[str] = []
    for p_idx in ch_positions:
        for p in book.chapters[p_idx].paragraphs:
            pt = p.strip()
            if 4 <= len(pt) <= max_len:
                out.append(pt)
    return out


def _strip_terminal_punct(s: str) -> str:
    return re.sub(r"[。！？…]+$", "", s).strip() or s


def _build_v10_soup_paragraphs(
    host_book: CleanBook,
    host_ch: CleanChapter,
    donor_pool: list[CleanBook],
    rng: random.Random,
    target_paras: int,
    mode: str,
) -> list[str]:
    def _assemble(sents: list[str], raw_ps: list[str], n_tgt: int) -> list[str]:
        res: list[str] = []
        attempts = 0
        while len(res) < n_tgt and attempts < n_tgt * 8:
            attempts += 1
            roll = rng.random()
            if roll < 0.35 and raw_ps:
                res.append(rng.choice(raw_ps))
            elif roll < 0.58 and len(sents) >= 2:
                k_join = 2 if rng.random() < 0.75 else 3
                joined_s = "".join(rng.choice(sents) for _ in range(k_join))
                res.append(joined_s if len(joined_s) <= 180 else rng.choice(sents))
            elif sents:
                res.append(rng.choice(sents))
            elif raw_ps:
                res.append(rng.choice(raw_ps))
        while len(res) < n_tgt:
            pool = sents or raw_ps
            if not pool:
                break
            res.append(rng.choice(pool))
        rng.shuffle(res)
        return res[:n_tgt]

    if mode == "mode_b_two_donor_own":
        n_donors = rng.choice([2, 3])
        chosen_books = rng.sample(donor_pool, min(n_donors, len(donor_pool)))
        strip_punct = rng.random() < 0.18
        own_sents = [
            s.strip()
            for s in (host_ch.sentences or _split_sentences(host_ch.text))
            if len(s.strip()) >= 4 and s.count("“") == s.count("”")
        ]
        own_raw = [p.strip() for p in host_ch.paragraphs if 4 <= len(p.strip()) <= 160]
        donor_sents: list[str] = []
        donor_raw: list[str] = []
        for db in chosen_books:
            d_idxs = rng.sample(range(len(db.chapters)), min(len(db.chapters), 3))
            donor_sents.extend(_collect_book_sentences(db, d_idxs, min_len=4))
            donor_raw.extend(_collect_book_paras(db, d_idxs))

        own_quota = min(int(round(target_paras * rng.uniform(0.15, 0.28))), max(0, target_paras // 3))
        fragments: list[str] = []
        if own_quota > 0 and (own_sents or own_raw):
            fragments.extend(_assemble(own_sents, own_raw, own_quota))
        need_donor = target_paras - len(fragments)
        if need_donor > 0:
            fragments.extend(_assemble(donor_sents, donor_raw, need_donor))
        rng.shuffle(fragments)
        out = fragments[:target_paras]
        if strip_punct:
            out = [_strip_terminal_punct(s) if rng.random() < 0.40 else s for s in out]
        return out

    n_donors = min(len(donor_pool), rng.randint(3, 6))
    chosen_books = rng.sample(donor_pool, max(1, n_donors))
    a_sents: list[str] = []
    a_raw: list[str] = []
    for db in chosen_books:
        d_idxs = rng.sample(range(len(db.chapters)), min(len(db.chapters), 3))
        a_sents.extend(_collect_book_sentences(db, d_idxs, min_len=4))
        a_raw.extend(_collect_book_paras(db, d_idxs))
    out = _assemble(a_sents, a_raw, target_paras)
    if rng.random() < 0.15:
        out = [_strip_terminal_punct(s) if rng.random() < 0.35 else s for s in out]
    return out


# ---------------------------------------------------------------------------
# Symmetric N1-N8 Wild-Noise Immunization (`I(N; Y) = 0`)
# ---------------------------------------------------------------------------


def apply_symmetric_wild_noise_immunization(
    rec: dict[str, Any],
    rng: random.Random,
    wild_noise_prob: float = 0.20,
) -> list[str]:
    """Symmetrically inject N1-N6 real-world noise across positive & negative story records.

    Maintains `I(N; Y) = 0`: every story record (`chapter_label in {0, 1, 2, 3}`) receives
    perturbations from the exact same probability distribution, while preserving ground-truth
    `para_labels = 0.0` and `cut_para_idx = -1` on all clean chapters (`chapter_label == 0`).
    """
    tags: list[str] = list(rec.get("wild_noise_tags") or [])
    ch_lbl = int(rec["chapter_label"])
    if ch_lbl == 4 or wild_noise_prob <= 0.0:
        rec["wild_noise_tags"] = tags
        return tags

    paras = list(rec["paragraphs"])
    plabels = [float(x) for x in rec["para_labels"]]
    cut_idx = int(rec["cut_para_idx"])
    if len(paras) < 4:
        rec["wild_noise_tags"] = tags
        return tags

    # Scale per-family Bernoulli rates proportionally around the 20% reference budget
    # Base sum: 0.04 + 0.04 + 0.05 + 0.04 + 0.03 + 0.03 -> union ~20.9%
    scale = max(0.0, min(2.5, wild_noise_prob / 0.20))

    # N1 (4%): Bare domain / dot-split URL / full-width domain / WeChat homophone inside random paragraph
    if rng.random() < 0.04 * scale:
        k = rng.randrange(len(paras))
        dom = rng.choice(N1_WILD_DOMAIN_SNIPPETS)
        if rng.random() < 0.65:
            paras[k] = f"{paras[k]} {dom}"
        else:
            paras[k] = f"{dom} {paras[k]}"
        tags.append("N1_wild_bare_domain")

    # N2 (4%): Anti-censor ** / 口口 / pinyin / split-char replacement (genre-invariant fallback ensures exact 4% rate)
    if rng.random() < 0.04 * scale:
        cand_idxs = [idx for idx, p in enumerate(paras) if len(p) >= 12] or list(range(len(paras)))
        picked_ps = rng.sample(cand_idxs, min(rng.randint(1, 2), len(cand_idxs)))
        applied_n2 = False
        for k in picked_ps:
            txt_k = paras[k]
            matched_lex = [(src_w, reps) for src_w, reps in N2_CENSOR_LEXICON if src_w in txt_k]
            if matched_lex:
                src_w, reps = rng.choice(matched_lex)
                paras[k] = txt_k.replace(src_w, rng.choice(reps), 1)
                applied_n2 = True
            else:
                pairs = list(CJK_PAIR_RE.finditer(txt_k))
                if pairs:
                    m_pair = rng.choice(pairs)
                    w2 = m_pair.group(0)
                    r_mode = rng.random()
                    if r_mode < 0.40:
                        rep_w = "**"
                    elif r_mode < 0.70:
                        rep_w = f"{w2[0]}*{w2[1]}"
                    elif r_mode < 0.88:
                        rep_w = "口口"
                    else:
                        rep_w = f"【{w2[0]}】{w2[1]}"
                    paras[k] = txt_k[: m_pair.start()] + rep_w + txt_k[m_pair.end() :]
                    applied_n2 = True
        if applied_n2:
            tags.append("N2_anticensor_mask_pinyin")

    # N4 (4%): Multi-page scrape mid-sentence hard split (+ optional `(2/3)`) OR multi-paragraph dense block merge
    if rng.random() < 0.04 * scale and len(paras) >= 6:
        if rng.random() < 0.52:
            long_idxs = [idx for idx, p in enumerate(paras) if len(p) >= 26]
            if long_idxs:
                k = rng.choice(long_idxs)
                p_txt = paras[k]
                sp = rng.randint(max(8, len(p_txt) // 3), min(len(p_txt) - 8, (2 * len(p_txt)) // 3))
                left_half = p_txt[:sp].rstrip("，。！？、；： ")
                if rng.random() < 0.45:
                    left_half = f"{left_half}(2/3)"
                right_half = p_txt[sp:].lstrip()
                if left_half and right_half:
                    lbl_k = plabels[k]
                    paras = paras[:k] + [left_half, right_half] + paras[k + 1 :]
                    plabels = plabels[:k] + [lbl_k, lbl_k] + plabels[k + 1 :]
                    if cut_idx > k:
                        cut_idx += 1
                    tags.append("N4_page_split_or_wall_merge")
        else:
            # Merge 3-5 consecutive paragraphs that strictly share the same para_label and do NOT cross cut_idx
            valid_starts: list[int] = []
            span_w = min(4, max(3, len(paras) // 5))
            for st in range(0, len(paras) - span_w + 1):
                en = st + span_w
                if cut_idx != -1 and (st < cut_idx < en):
                    continue
                if len(set(plabels[st:en])) == 1:
                    valid_starts.append(st)
            if valid_starts:
                st = rng.choice(valid_starts)
                en = st + span_w
                merged_p = "".join(paras[st:en])
                paras = paras[:st] + [merged_p] + paras[en:]
                plabels = plabels[:st] + [plabels[st]] + plabels[en:]
                if cut_idx >= en:
                    cut_idx -= (span_w - 1)
                tags.append("N4_page_split_or_wall_merge")

    # N5 (3%): Residual volume/chapter/timestamp header at paragraph 0
    if rng.random() < 0.03 * scale and len(paras) < 158:
        hdr_tpl = rng.choice(N5_HEADER_TEMPLATES)
        hdr = hdr_tpl.format(
            ch_no=rng.randint(45, 980),
            day=rng.randint(1, 28),
            words=rng.randrange(2200, 5400, 10),
        )
        paras = [hdr] + paras
        plabels = [plabels[0]] + plabels
        if cut_idx > 0:
            cut_idx += 1
        tags.append("N5_residual_chapter_meta_header")

    # N6 (3%): Half-width ASCII punctuation mix + minor OCR/TTF lookalike swaps
    if rng.random() < 0.03 * scale:
        swap_frac = rng.uniform(0.35, 0.80)
        for k in range(len(paras)):
            if rng.random() < swap_frac:
                s_k = paras[k]
                for c_zh, c_en in N6_PUNCT_MAP.items():
                    if c_zh in s_k and rng.random() < 0.70:
                        s_k = s_k.replace(c_zh, c_en)
                paras[k] = s_k
        src_lk, dst_lk = rng.choice(N6_LOOKALIKE_SWAPS)
        for k in rng.sample(range(len(paras)), min(2, len(paras))):
            if src_lk in paras[k]:
                paras[k] = paras[k].replace(src_lk, dst_lk, 1)
                break
        tags.append("N6_ascii_punct_lookalike_mix")

    # N3 (5%): Benign 1-2 line author PS / thank-you / `(本章完)` tail
    # CRITICAL INVARIANT: On clean chapters (`ch_lbl == 0`), appended PS tail gets `para_label = 0.0` & `cut_para_idx = -1`!
    if rng.random() < 0.05 * scale and len(paras) <= 156:
        ps_lines = list(rng.choice(N3_BENIGN_PS_TAILS))
        tail_lbl = 0.0 if ch_lbl == 0 else float(plabels[-1])
        paras.extend(ps_lines)
        plabels.extend([tail_lbl] * len(ps_lines))
        tags.append("N3_benign_author_ps_tail")

    if ch_lbl == 0:
        plabels = [0.0] * len(paras)
        cut_idx = -1
    elif cut_idx > 0:
        assert 0 < cut_idx < len(paras), f"Invalid cut_idx={cut_idx} after wild-noise on len={len(paras)}"

    rec["paragraphs"] = paras
    rec["para_labels"] = plabels
    rec["cut_para_idx"] = cut_idx
    rec["wild_noise_tags"] = sorted(set(tags))
    return rec["wild_noise_tags"]


def verify_wild_noise_shortcut_gate(
    records: Sequence[dict[str, Any]],
    max_eval: int = 16000,
    max_allowed_auc: float = 0.52,
    seed: int = 20261220,
) -> dict[str, float]:
    """Verify surface classifier predicting `chapter_label` from `wild_noise_tags` & noise surface patterns <= 0.52 AUC."""
    rng = random.Random(seed)
    story_recs = [r for r in records if int(r["chapter_label"]) in (0, 1, 2, 3)]
    if len(story_recs) > max_eval:
        story_recs = rng.sample(story_recs, max_eval)

    y = np.array([0 if int(r["chapter_label"]) == 0 else 1 for r in story_recs], dtype=np.int32)
    all_tag_names = (
        "N1_wild_bare_domain",
        "N2_anticensor_mask_pinyin",
        "N3_benign_author_ps_tail",
        "N4_page_split_or_wall_merge",
        "N5_residual_chapter_meta_header",
        "N6_ascii_punct_lookalike_mix",
        "N7_native_structured_block",
        "N8_sparse_empty_prev",
    )

    n1_re = re.compile(r"(?i)(?:\.(?:icu|cx|top|tw|xyz|la)\b|点com|．ｃｏｍ|．ｃｘ|搜薇~信)")
    n2_re = re.compile(r"(?:\*\*|口口|木仓|【血】|[\u4e00-\u9fff]\*[\u4e00-\u9fff]|[a-z][āáǎàēéěèīíǐìōóǒòūúǔù])")
    n3_re = re.compile(r"(?:^PS[:：]|本章完|求波月票|感谢各位书友)")
    n4_re = re.compile(r"\(\d/\d\)")
    n5_re = re.compile(r"(?:更新时间[:：]|本章字数[:：]|字大章）|二合一章节）)")

    dense_rows: list[list[float]] = []
    noise_token_docs: list[str] = []

    for r in story_recs:
        tset = set(r.get("wild_noise_tags") or [])
        paras = r["paragraphs"]
        joined = "\n".join(paras)
        n_chars = max(1, len(joined))
        ascii_p = sum(joined.count(ch) for ch in ',.!?"') / n_chars
        row = [1.0 if tn in tset else 0.0 for tn in all_tag_names]
        row.extend(
            [
                float(len(n1_re.findall(joined))),
                float(len(n2_re.findall(joined))),
                1.0 if n3_re.search("\n".join(paras[-2:])) else 0.0,
                float(len(n4_re.findall(joined))),
                1.0 if n5_re.search(paras[0]) else 0.0,
                float(ascii_p * 100.0),
                1.0 if not r.get("prev_tail") else 0.0,
            ]
        )
        dense_rows.append(row)

        # Extract all matched wild-noise surface tokens for TF-IDF n-gram probe
        matched_spans = (
            n1_re.findall(joined)
            + n2_re.findall(joined)
            + n3_re.findall("\n".join(paras[-2:]))
            + n4_re.findall(joined)
            + n5_re.findall(paras[0])
            + list(tset)
        )
        noise_token_docs.append(" ".join(matched_spans) if matched_spans else "NONE")

    X_dense = csr_matrix(np.asarray(dense_rows, dtype=np.float32))
    vec = TfidfVectorizer(analyzer="char", ngram_range=(1, 3), max_features=512)
    X_tfidf = vec.fit_transform(noise_token_docs)
    X = hstack([X_dense, X_tfidf]).tocsr()

    skf = StratifiedKFold(n_splits=5, shuffle=True, random_state=seed)
    oof_preds = np.zeros(len(story_recs), dtype=np.float64)
    for tr_i, va_i in skf.split(X, y):
        clf = LogisticRegression(max_iter=300)
        clf.fit(X[tr_i], y[tr_i])
        oof_preds[va_i] = clf.predict_proba(X[va_i])[:, 1]

    auc_all = float(roc_auc_score(y, oof_preds))
    tag_only_preds = np.zeros(len(story_recs), dtype=np.float64)
    for tr_i, va_i in skf.split(X_dense, y):
        clf2 = LogisticRegression(max_iter=300)
        clf2.fit(X_dense[tr_i], y[tr_i])
        tag_only_preds[va_i] = clf2.predict_proba(X_dense[va_i])[:, 1]
    auc_dense = float(roc_auc_score(y, tag_only_preds))

    # Ensure undirected separability max(auc, 1-auc) <= max_allowed_auc
    eff_auc = max(auc_all, 1.0 - auc_all)
    if eff_auc > max_allowed_auc:
        raise RuntimeError(
            f"Wild-noise shortcut leakage detected! ROC-AUC={auc_all:.4f} (eff={eff_auc:.4f} > {max_allowed_auc})"
        )
    return {
        "wildNoiseShortcutRocAuc": round(auc_all, 4),
        "wildNoiseSurfaceStatsRocAuc": round(auc_dense, 4),
        "shortcutGateMaxAllowed": max_allowed_auc,
        "shortcutGatePassed": True,
    }


def generate_v10_split_samples(
    split_name: str,
    split_books: list[CleanBook],
    meta_by_bid: dict[int, V10BookMeta],
    total_samples: int,
    seed: int,
    force_full_chapters: bool = False,
    wild_noise_prob: float = 0.20,
) -> list[dict[str, Any]]:
    """Generate V10 full-book trajectory dataset records with zero `next_head` & symmetric N1-N8 vaccine."""
    rng = random.Random(seed)
    donor_idx = SplitDonorIndex(split_books)
    epic_books = [b for b in split_books if meta_by_bid[b.book_id].is_epic]
    book_pool_weighted = split_books + epic_books
    structured_books = [b for b in split_books if meta_by_bid[b.book_id].structured_positions]

    counts: dict[str, int] = {}
    assigned = 0
    for idx, (arch, ratio) in enumerate(V10_ARCHETYPE_RATIOS):
        if idx == len(V10_ARCHETYPE_RATIOS) - 1:
            counts[arch] = total_samples - assigned
        else:
            c = int(round(total_samples * ratio))
            counts[arch] = c
            assigned += c

    if not donor_idx.books_with_author_pair and counts["WHOLE_FOREIGN_SAME_AUTHOR"] > 0:
        counts["WHOLE_FOREIGN_SAME_GENRE"] += counts["WHOLE_FOREIGN_SAME_AUTHOR"]
        counts["WHOLE_FOREIGN_SAME_AUTHOR"] = 0
    if not donor_idx.books_with_same_genre and counts["WHOLE_FOREIGN_SAME_GENRE"] > 0:
        counts["WHOLE_FOREIGN_CROSS_GENRE"] += counts["WHOLE_FOREIGN_SAME_GENRE"]
        counts["WHOLE_FOREIGN_SAME_GENRE"] = 0

    records: list[dict[str, Any]] = []
    sample_counter = 0

    def next_id(arch: str) -> str:
        nonlocal sample_counter
        sid = f"{split_name}_v10_{sample_counter:06d}_{arch.lower()}"
        sample_counter += 1
        return sid

    def _base_tags(paras: Sequence[str], prev_tail: str) -> list[str]:
        tgs: list[str] = []
        if _is_native_structured_chapter(paras):
            tgs.append("N7_native_structured_block")
        if not prev_tail:
            tgs.append("N8_sparse_empty_prev")
        return tgs

    # 1. CLEAN_CONTIGUOUS (with >=6% guaranteed N7 native structured blocks + sparse tail probe jumps)
    for i in range(counts["CLEAN_CONTIGUOUS"]):
        force_n7 = bool(structured_books and (i % 16 == 0))
        book = structured_books[(i // 16) % len(structured_books)] if force_n7 else book_pool_weighted[i % len(book_pool_weighted)]
        meta = meta_by_bid[book.book_id]
        if force_n7 and meta.structured_positions:
            pos = rng.choice(meta.structured_positions)
            anc_mode = "sparse_probe" if rng.random() < 0.35 else "trajectory"
        else:
            pos, anc_mode = _sample_target_pos_tail_weighted(len(book.chapters), rng)
        is_sparse_probe = anc_mode == "sparse_probe"
        n_anc = rng.randint(4, 6) if meta.is_epic else rng.randint(3, 5)
        anchors = _pick_v10_trajectory_anchors(book, pos, rng, n_anchors=n_anc, mode=anc_mode)
        prev_drop = 0.65 if is_sparse_probe else 0.28
        paras, prev_tail = _extract_v10_window(
            book, meta, pos, rng, prev_drop_prob=prev_drop, force_full=force_full_chapters
        )
        if not force_full_chapters and len(paras) >= 14 and rng.random() < 0.05:
            div_pos = rng.randint(len(paras) // 4, max(len(paras) // 4, (3 * len(paras)) // 4))
            paras = paras[:div_pos] + [rng.choice(BENIGN_DIVIDERS)] + paras[div_pos:]

        rec = {
            "sample_id": next_id("CLEAN_CONTIGUOUS"),
            "book_id": book.book_id,
            "book_title": book.title,
            "author_id": book.author_id,
            "genre_id": book.genre_id,
            "archetype": "CLEAN_CONTIGUOUS",
            "anchor_texts": anchors,
            "prev_tail": prev_tail,
            "paragraphs": paras,
            "next_head": "",
            "para_labels": [0.0] * len(paras),
            "cut_para_idx": -1,
            "chapter_label": 0,
            "is_soup": 0.0,
            "wild_noise_tags": _base_tags(paras, prev_tail),
        }
        records.append(rec)

    # 2. CLEAN_POV_CUTAWAY
    for i in range(counts["CLEAN_POV_CUTAWAY"]):
        book = book_pool_weighted[i % len(book_pool_weighted)]
        meta = meta_by_bid[book.book_id]
        pos, _ = book.pov_candidates[i % len(book.pov_candidates)]
        anc_mode = "front_safe" if rng.random() < 0.45 else ("sparse_probe" if rng.random() < 0.5 else "trajectory")
        anchors = _pick_v10_trajectory_anchors(book, pos, rng, n_anchors=rng.randint(4, 6), mode=anc_mode)
        paras, prev_tail = _extract_v10_window(
            book, meta, pos, rng, prev_drop_prob=0.45, force_full=force_full_chapters
        )
        records.append(
            {
                "sample_id": next_id("CLEAN_POV_CUTAWAY"),
                "book_id": book.book_id,
                "book_title": book.title,
                "author_id": book.author_id,
                "genre_id": book.genre_id,
                "archetype": "CLEAN_POV_CUTAWAY",
                "anchor_texts": anchors,
                "prev_tail": prev_tail,
                "paragraphs": paras,
                "next_head": "",
                "para_labels": [0.0] * len(paras),
                "cut_para_idx": -1,
                "chapter_label": 0,
                "is_soup": 0.0,
                "wild_noise_tags": _base_tags(paras, prev_tail),
            }
        )

    # 3. WHOLE_FOREIGN_CROSS_GENRE / SAME_GENRE / SAME_AUTHOR
    def _emit_whole_foreign(arch: str, n_need: int, pool: list[CleanBook]) -> None:
        if n_need <= 0 or not pool:
            return
        for i in range(n_need):
            book = pool[i % len(pool)]
            meta = meta_by_bid[book.book_id]
            force_n7_wf = bool(structured_books and (i % 20 == 0))
            if arch == "WHOLE_FOREIGN_SAME_AUTHOR":
                sa_pool = donor_idx.same_author_partners[book.book_id]
                sa_struct = [d for d in sa_pool if meta_by_bid[d.book_id].structured_positions] if force_n7_wf else []
                donor = rng.choice(sa_struct) if sa_struct else rng.choice(sa_pool)
            elif arch == "WHOLE_FOREIGN_SAME_GENRE":
                same_pool = donor_idx.tfidf_same_genre[book.book_id]
                sg_struct = [d for d, _ in same_pool if meta_by_bid[d.book_id].structured_positions] if force_n7_wf else []
                if sg_struct:
                    donor = rng.choice(sg_struct)
                else:
                    donor, _ = rng.choice(same_pool[:5]) if rng.random() < 0.72 else rng.choice(same_pool)
            else:
                cg_struct = [
                    d for d in structured_books if d.book_id != book.book_id and d.author_key != book.author_key
                ] if force_n7_wf else []
                cross_pool = donor_idx.tfidf_cross_genre[book.book_id]
                if cg_struct:
                    donor = rng.choice(cg_struct)
                elif cross_pool and rng.random() < 0.65:
                    donor, _ = rng.choice(cross_pool[:5])
                else:
                    cands = [o for o in split_books if o.book_id != book.book_id and o.author_key != book.author_key]
                    donor = rng.choice(cands) if cands else rng.choice([o for o in split_books if o.book_id != book.book_id])

            donor_meta = meta_by_bid[donor.book_id]
            if force_n7_wf and donor_meta.structured_positions:
                dpos = rng.choice(donor_meta.structured_positions)
            else:
                dpos = rng.randrange(len(donor.chapters))
            pos, anc_mode = _sample_target_pos_tail_weighted(len(book.chapters), rng)
            anchors = _pick_v10_trajectory_anchors(book, pos, rng, n_anchors=rng.randint(4, 6), mode=anc_mode)

            tail_roll = rng.random()
            if tail_roll < 0.34:
                prev_tail = ""
            elif tail_roll < 0.70:
                prev_tail = _adj_prev_tail_v10(book, meta, pos, rng, drop_prob=0.0)
            else:
                prev_tail = _adj_prev_tail_v10(donor, donor_meta, dpos, rng, drop_prob=0.0)

            paras, _ = _extract_v10_window(
                donor, donor_meta, dpos, rng, prev_drop_prob=1.0, force_full=force_full_chapters
            )
            records.append(
                {
                    "sample_id": next_id(arch),
                    "book_id": book.book_id,
                    "book_title": book.title,
                    "author_id": book.author_id,
                    "genre_id": book.genre_id,
                    "archetype": arch,
                    "anchor_texts": anchors,
                    "prev_tail": prev_tail,
                    "paragraphs": paras,
                    "next_head": "",
                    "para_labels": [1.0] * len(paras),
                    "cut_para_idx": -1,
                    "chapter_label": 1,
                    "is_soup": 0.0,
                    "wild_noise_tags": _base_tags(paras, prev_tail),
                }
            )

    _emit_whole_foreign("WHOLE_FOREIGN_CROSS_GENRE", counts["WHOLE_FOREIGN_CROSS_GENRE"], book_pool_weighted)
    _emit_whole_foreign("WHOLE_FOREIGN_SAME_GENRE", counts["WHOLE_FOREIGN_SAME_GENRE"], donor_idx.books_with_same_genre)
    _emit_whole_foreign("WHOLE_FOREIGN_SAME_AUTHOR", counts["WHOLE_FOREIGN_SAME_AUTHOR"], donor_idx.books_with_author_pair)

    # 4. MID_CHAPTER_SPLICE
    for i in range(counts["MID_CHAPTER_SPLICE"]):
        book = book_pool_weighted[i % len(book_pool_weighted)]
        meta = meta_by_bid[book.book_id]
        pos, anc_mode = _sample_target_pos_tail_weighted(len(book.chapters), rng)

        partners = donor_idx.same_author_partners[book.book_id]
        same_pool = donor_idx.tfidf_same_genre[book.book_id]
        cross_pool = donor_idx.tfidf_cross_genre[book.book_id]
        force_n7_sp = bool(structured_books and (i % 22 == 0))
        struct_donors = [d for d in structured_books if d.book_id != book.book_id] if force_n7_sp else []
        mode_roll = rng.random()
        if struct_donors:
            donor = rng.choice(struct_donors)
        elif mode_roll < 0.35 and partners:
            donor = rng.choice(partners)
        elif mode_roll < 0.75 and same_pool:
            donor, _ = rng.choice(same_pool[:5])
        elif cross_pool:
            donor, _ = rng.choice(cross_pool[:6])
        else:
            donor = rng.choice([o for o in split_books if o.book_id != book.book_id])
        donor_meta = meta_by_bid[donor.book_id]

        if force_n7_sp and donor_meta.structured_positions:
            dpos = rng.choice(donor_meta.structured_positions)
        else:
            dpos = rng.randrange(len(donor.chapters))
        dch = donor.chapters[dpos]

        target_pool_p = _sample_target_len(100, rng, force_full=force_full_chapters)
        target_p = max(12, min(100, rng.randint(30, 80) if force_full_chapters else target_pool_p))

        own_avail = _gather_multi_chapter_paras(book, meta, pos, min_paras=max(12, target_p // 2))
        for_avail = _gather_multi_chapter_paras(donor, donor_meta, dpos, min_paras=max(12, target_p // 2))

        max_total = min(100, len(own_avail) + len(for_avail), max(12, target_p))
        total_p = max(min(12, max_total), min(target_p, max_total))
        min_k = max(2, math.ceil(0.15 * total_p))
        max_k = min(len(own_avail), total_p - 2, math.floor(0.85 * total_p))
        k_star = max(2, min(len(own_avail), total_p - 2)) if max_k < min_k else rng.randint(min_k, max_k)
        suf_len = max(2, min(len(for_avail), total_p - k_star))

        f_start = 0 if (force_n7_sp or len(for_avail) <= suf_len) else rng.randint(0, len(for_avail) - suf_len)
        prefix_paras = list(own_avail[:k_star])
        suffix_paras = list(for_avail[f_start : f_start + suf_len])

        if rng.random() < 0.16 and len(prefix_paras[-1]) > 14:
            cut_ch = rng.randint(max(6, len(prefix_paras[-1]) // 3), len(prefix_paras[-1]) - 3)
            prefix_paras[-1] = prefix_paras[-1][:cut_ch].rstrip("，。！？、；： ") or prefix_paras[-1]

        if rng.random() < 0.12 and dch.title:
            fake_heading = re.sub(r"\s+", "", dch.title)
            if fake_heading:
                suffix_paras = [fake_heading] + (suffix_paras[:-1] if len(suffix_paras) >= 3 else suffix_paras)

        paras = prefix_paras + suffix_paras
        labels = [0.0] * len(prefix_paras) + [1.0] * len(suffix_paras)
        cut_idx = len(prefix_paras)
        anchors = _pick_v10_trajectory_anchors(book, pos, rng, n_anchors=rng.randint(4, 6), mode=anc_mode)
        prev_tail = _adj_prev_tail_v10(book, meta, pos, rng, drop_prob=0.34)

        records.append(
            {
                "sample_id": next_id("MID_CHAPTER_SPLICE"),
                "book_id": book.book_id,
                "book_title": book.title,
                "author_id": book.author_id,
                "genre_id": book.genre_id,
                "archetype": "MID_CHAPTER_SPLICE",
                "anchor_texts": anchors,
                "prev_tail": prev_tail,
                "paragraphs": paras,
                "next_head": "",
                "para_labels": labels,
                "cut_para_idx": cut_idx,
                "chapter_label": 2,
                "is_soup": 0.0,
                "wild_noise_tags": _base_tags(paras, prev_tail),
            }
        )

    # 5. VIP_FRAGMENT_SOUP
    fake_notice_headings = ["请假一天", "修改进度", "第328章 修改进度说明", "关于本书更新的说明", "单章请假条"]
    for i in range(counts["VIP_FRAGMENT_SOUP"]):
        book = book_pool_weighted[i % len(book_pool_weighted)]
        meta = meta_by_bid[book.book_id]
        pos, anc_mode = _sample_target_pos_tail_weighted(len(book.chapters), rng)
        ch = book.chapters[pos]
        all_donors = [o for o in split_books if o.book_id != book.book_id]
        same_genre_donors = [o for o in all_donors if o.genre_id == book.genre_id]
        donor_pool = same_genre_donors if (len(same_genre_donors) >= 3 and rng.random() < 0.55) else all_donors

        mode_r = rng.random()
        target_p = _sample_target_len(max(14, min(90, len(ch.paragraphs))), rng, force_full=force_full_chapters)

        if mode_r < 0.40:
            paras = _build_v10_soup_paragraphs(book, ch, donor_pool, rng, target_p, mode="mode_a_multi_donor")
            labels = [1.0] * len(paras)
            cut_idx = -1
        elif mode_r < 0.78:
            paras = _build_v10_soup_paragraphs(book, ch, donor_pool, rng, target_p, mode="mode_b_two_donor_own")
            labels = [1.0] * len(paras)
            cut_idx = -1
        else:
            if rng.random() < 0.15:
                sub_mode = rng.choice(["mode_a_multi_donor", "mode_b_two_donor_own"])
                soup_ps = _build_v10_soup_paragraphs(book, ch, donor_pool, rng, max(10, target_p - 1), mode=sub_mode)
                paras = [rng.choice(fake_notice_headings)] + soup_ps
                labels = [1.0] * len(paras)
                cut_idx = -1
            else:
                total_p = max(12, target_p)
                own_avail = _gather_multi_chapter_paras(book, meta, pos, min_paras=total_p // 2)
                max_k = min(len(own_avail), max(3, total_p - 8), total_p // 2)
                k_star = rng.randint(2, max(2, max_k))
                prefix_paras = list(own_avail[:k_star])
                suf_target = max(6, total_p - len(prefix_paras))
                sub_mode = rng.choice(["mode_a_multi_donor", "mode_b_two_donor_own"])
                suffix_paras = _build_v10_soup_paragraphs(book, ch, donor_pool, rng, suf_target, mode=sub_mode)
                paras = prefix_paras + suffix_paras
                labels = [0.0] * len(prefix_paras) + [1.0] * len(suffix_paras)
                cut_idx = len(prefix_paras)

        anchors = _pick_v10_trajectory_anchors(book, pos, rng, n_anchors=rng.randint(4, 6), mode=anc_mode)
        prev_tail = _adj_prev_tail_v10(book, meta, pos, rng, drop_prob=0.40)
        records.append(
            {
                "sample_id": next_id("VIP_FRAGMENT_SOUP"),
                "book_id": book.book_id,
                "book_title": book.title,
                "author_id": book.author_id,
                "genre_id": book.genre_id,
                "archetype": "VIP_FRAGMENT_SOUP",
                "anchor_texts": anchors,
                "prev_tail": prev_tail,
                "paragraphs": paras,
                "next_head": "",
                "para_labels": labels,
                "cut_para_idx": cut_idx,
                "chapter_label": 3,
                "is_soup": 1.0,
                "wild_noise_tags": _base_tags(paras, prev_tail),
            }
        )

    # 6. NON_STORY_AND_STUB
    books_with_real_meta = [b for b in split_books if meta_by_bid[b.book_id].non_story_paras]
    for i in range(counts["NON_STORY_AND_STUB"]):
        book = book_pool_weighted[i % len(book_pool_weighted)]
        meta = meta_by_bid[book.book_id]
        pos, anc_mode = _sample_target_pos_tail_weighted(len(book.chapters), rng)
        anchors = _pick_v10_trajectory_anchors(book, pos, rng, n_anchors=rng.randint(3, 5), mode=anc_mode)
        prev_tail = _adj_prev_tail_v10(book, meta, pos, rng, drop_prob=0.40)

        if rng.random() < 0.58:
            if meta.non_story_paras and rng.random() < 0.70:
                paras = list(rng.choice(meta.non_story_paras))
            elif books_with_real_meta and rng.random() < 0.45:
                donor_m = rng.choice(books_with_real_meta)
                paras = list(rng.choice(meta_by_bid[donor_m.book_id].non_story_paras))
            else:
                paras = _build_author_note_paragraphs(book, rng)
                paras = [clean_line_tier1(p, is_leading_pos=False, allow_appeal_strip=False) for p in paras]
                paras = [p for p in paras if p] or ["请假一天，明日恢复正常更新。"]
            labels = [0.0] * len(paras)
        else:
            paras = _build_stub_paragraphs(book, pos, rng)
            paras = [clean_line_tier1(p, is_leading_pos=False, allow_appeal_strip=True) for p in paras]
            paras = [p for p in paras if p] or ["章节内容正在手打中，请稍等片刻，内容更新后请刷新页面。"]
            labels = [1.0] * len(paras)

        records.append(
            {
                "sample_id": next_id("NON_STORY_AND_STUB"),
                "book_id": book.book_id,
                "book_title": book.title,
                "author_id": book.author_id,
                "genre_id": book.genre_id,
                "archetype": "NON_STORY_AND_STUB",
                "anchor_texts": anchors,
                "prev_tail": prev_tail,
                "paragraphs": paras,
                "next_head": "",
                "para_labels": labels,
                "cut_para_idx": -1,
                "chapter_label": 4,
                "is_soup": 0.0,
                "wild_noise_tags": [],
            }
        )

    # Equalize N8 sparse empty prev_tail rate across clean vs corrupt story records so I(N8; Y) == 0
    clean_story = [r for r in records if int(r["chapter_label"]) == 0]
    corrupt_story = [r for r in records if int(r["chapter_label"]) in (1, 2, 3)]
    if clean_story and corrupt_story:
        r_clean_empty = sum(1 for r in clean_story if not r.get("prev_tail")) / len(clean_story)
        r_corr_empty = sum(1 for r in corrupt_story if not r.get("prev_tail")) / len(corrupt_story)
        if r_clean_empty < r_corr_empty:
            need_drop = int(round((r_corr_empty - r_clean_empty) * len(clean_story)))
            cands_drop = [r for r in clean_story if r.get("prev_tail")]
            for r in rng.sample(cands_drop, min(need_drop, len(cands_drop))):
                r["prev_tail"] = ""
                if "N8_sparse_empty_prev" not in r["wild_noise_tags"]:
                    r["wild_noise_tags"].append("N8_sparse_empty_prev")
        elif r_corr_empty < r_clean_empty:
            need_drop = int(round((r_clean_empty - r_corr_empty) * len(corrupt_story)))
            cands_drop = [r for r in corrupt_story if r.get("prev_tail")]
            for r in rng.sample(cands_drop, min(need_drop, len(cands_drop))):
                r["prev_tail"] = ""
                if "N8_sparse_empty_prev" not in r["wild_noise_tags"]:
                    r["wild_noise_tags"].append("N8_sparse_empty_prev")

    rng.shuffle(records)

    # Apply symmetric N1-N6 wild-noise immunization across all story records in random order
    noise_rng = random.Random(seed + 77777)
    for rec in records:
        apply_symmetric_wild_noise_immunization(rec, noise_rng, wild_noise_prob=wild_noise_prob)

    return records


def _has_active_vaccine_tag(rec: dict[str, Any]) -> bool:
    return any(t.startswith(("N1_", "N2_", "N3_", "N4_", "N5_", "N6_")) for t in (rec.get("wild_noise_tags") or []))


def select_v10_teacher_core(
    train_records: Sequence[dict[str, Any]],
    target_total: int = 7200,
    seed: int = 20261219,
) -> tuple[list[dict[str, Any]], dict[str, int]]:
    """Select stratified V10 teacher_core subset sorted by (book_id, anchor_hashes) for LCP cache reuse."""
    rng = random.Random(seed)
    effective_target = min(target_total, len(train_records))
    by_arch: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for r in train_records:
        by_arch[str(r["archetype"])].append(r)

    selected: list[dict[str, Any]] = []
    selected_ids: set[str] = set()
    bucket_counts: dict[str, int] = {}
    shortfall = 0

    assigned = 0
    quotas: list[tuple[str, int]] = []
    for idx, (arch, w) in enumerate(V10_TEACHER_CORE_WEIGHTS):
        if idx == len(V10_TEACHER_CORE_WEIGHTS) - 1:
            q = max(0, effective_target - assigned)
        else:
            q = int(round(effective_target * w))
            assigned += q
        quotas.append((arch, q))

    for arch, quota in quotas:
        pool = list(by_arch.get(arch, []))
        if arch == "CLEAN_CONTIGUOUS":
            # Ensure >=15% wild-noise immunized + >=8% N7 structured + sparse tail-probe clean samples
            n7_or_vac = [
                r for r in pool
                if _has_active_vaccine_tag(r) or "N7_native_structured_block" in (r.get("wild_noise_tags") or [])
            ]
            no_prev = [r for r in pool if not r.get("prev_tail") and r not in n7_or_vac]
            rest = [r for r in pool if r.get("prev_tail") and r not in n7_or_vac]
            rng.shuffle(n7_or_vac)
            rng.shuffle(no_prev)
            rng.shuffle(rest)
            take_special = min(len(n7_or_vac), max(1, int(round(quota * 0.30))))
            ordered = n7_or_vac[:take_special] + no_prev + n7_or_vac[take_special:] + rest
        else:
            rng.shuffle(pool)
            ordered = pool

        chosen = ordered[: min(quota, len(ordered))]
        selected.extend(chosen)
        selected_ids.update(r["sample_id"] for r in chosen)
        bucket_counts[arch] = len(chosen)
        if len(chosen) < quota:
            shortfall += quota - len(chosen)

    if shortfall > 0:
        backfill_archs = [
            "WHOLE_FOREIGN_SAME_AUTHOR",
            "CLEAN_POV_CUTAWAY",
            "MID_CHAPTER_SPLICE",
            "WHOLE_FOREIGN_SAME_GENRE",
            "VIP_FRAGMENT_SOUP",
            "CLEAN_CONTIGUOUS",
            "WHOLE_FOREIGN_CROSS_GENRE",
        ]
        for arch in backfill_archs:
            if shortfall <= 0:
                break
            rem = [r for r in by_arch.get(arch, []) if r["sample_id"] not in selected_ids]
            rng.shuffle(rem)
            take = min(shortfall, len(rem))
            if take > 0:
                selected.extend(rem[:take])
                selected_ids.update(r["sample_id"] for r in rem[:take])
                bucket_counts[arch] = bucket_counts.get(arch, 0) + take
                shortfall -= take

    def _sort_key(rec: dict[str, Any]) -> tuple[int, tuple[str, ...], str]:
        ancs = rec.get("anchor_texts") or []
        ah = tuple(hashlib.md5(a.encode("utf-8")).hexdigest()[:12] for a in ancs)
        return (int(rec["book_id"]), ah, str(rec["sample_id"]))

    selected.sort(key=_sort_key)
    return selected, bucket_counts


def _write_v10_jsonl_atomic(path: Path, records: Sequence[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    with tmp.open("w", encoding="utf-8") as f:
        for rec in records:
            out = {k: rec[k] for k in V10_SCHEMA_KEYS}
            f.write(json.dumps(out, ensure_ascii=False) + "\n")
    os.replace(str(tmp), str(path))


def main() -> None:
    parser = argparse.ArgumentParser(description="Build V10 Full-Book Trajectory Dataset & Dual-Teacher Core.")
    parser.add_argument(
        "--corpus-path",
        type=Path,
        default=DEFAULT_V10_DIR / "clean_complete_1200.jsonl",
        help="Path to zero-defect verified complete-book JSONL.",
    )
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_V10_DIR)
    parser.add_argument("--min-books", type=int, default=1200)
    parser.add_argument("--max-adv-books", type=int, default=2400)
    parser.add_argument("--val-ratio", type=float, default=0.12)
    parser.add_argument("--train-size", type=int, default=56000)
    parser.add_argument("--val-size", type=int, default=4800)
    parser.add_argument("--teacher-core-size", type=int, default=7200)
    parser.add_argument("--wild-noise-prob", type=float, default=0.20)
    parser.add_argument("--workers", type=int, default=min(8, os.cpu_count() or 4))
    parser.add_argument("--seed", type=int, default=20261219)
    parser.add_argument(
        "--allow-partial",
        action="store_true",
        help="Allow building a structural self-test dataset from clean_complete_stream.jsonl (<1200 books).",
    )
    parser.add_argument("--pov-worker-in", type=Path, default=None, help=argparse.SUPPRESS)
    parser.add_argument("--pov-worker-out", type=Path, default=None, help=argparse.SUPPRESS)
    parser.add_argument("--desens-worker-in", type=Path, default=None, help=argparse.SUPPRESS)
    parser.add_argument("--desens-worker-out", type=Path, default=None, help=argparse.SUPPRESS)
    args = parser.parse_args()

    if args.pov_worker_in is not None and args.pov_worker_out is not None:
        _run_pov_worker_cli(args.pov_worker_in, args.pov_worker_out)
        return
    if args.desens_worker_in is not None and args.desens_worker_out is not None:
        _run_desens_worker_cli(args.desens_worker_in, args.desens_worker_out)
        return

    t0 = time.perf_counter()
    corpus_path = args.corpus_path
    if not corpus_path.is_file() and args.allow_partial:
        stream_fallback = DEFAULT_V10_DIR / "clean_complete_stream.jsonl"
        if stream_fallback.is_file():
            corpus_path = stream_fallback

    eff_min_books = 4 if args.allow_partial else args.min_books
    train_books, val_books, meta_by_bid, manifest_rows = load_v10_clean_books(
        corpus_path=corpus_path,
        min_books=eff_min_books,
        max_adv_books=args.max_adv_books,
        val_ratio=args.val_ratio,
        seed=args.seed,
        workers=args.workers,
    )
    print(
        f"[V10-BOOKS] Loaded total={len(train_books)+len(val_books)} "
        f"(train_books={len(train_books)}, val_books={len(val_books)}, "
        f"epic_train={sum(1 for b in train_books if meta_by_bid[b.book_id].is_epic)}, "
        f"epic_val={sum(1 for b in val_books if meta_by_bid[b.book_id].is_epic)}) in {time.perf_counter()-t0:.1f}s",
        flush=True,
    )

    train_recs = generate_v10_split_samples(
        split_name="train",
        split_books=train_books,
        meta_by_bid=meta_by_bid,
        total_samples=args.train_size,
        seed=args.seed + 1,
        force_full_chapters=False,
        wild_noise_prob=args.wild_noise_prob,
    )
    val_recs = generate_v10_split_samples(
        split_name="val",
        split_books=val_books,
        meta_by_bid=meta_by_bid,
        total_samples=args.val_size,
        seed=args.seed + 2,
        force_full_chapters=False,
        wild_noise_prob=args.wild_noise_prob,
    )
    val_full_raw = generate_v10_split_samples(
        split_name="val_full",
        split_books=val_books,
        meta_by_bid=meta_by_bid,
        total_samples=args.val_size,
        seed=args.seed + 3,
        force_full_chapters=True,
        wild_noise_prob=args.wild_noise_prob,
    )

    val_by_arch: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for vf in val_full_raw:
        val_by_arch[vf["archetype"]].append(vf)
    val_full_ordered: list[dict[str, Any]] = []
    for va in val_recs:
        vf = copy.deepcopy(val_by_arch[va["archetype"]].pop())
        vf["sample_id"] = va["sample_id"]
        val_full_ordered.append(vf)

    shortcut_gate = (
        verify_wild_noise_shortcut_gate(train_recs, seed=args.seed + 99)
        if args.wild_noise_prob > 0.0 and len(train_recs) >= 200
        else {"shortcutGateSkipped": True}
    )
    print(f"[V10-WILD-NOISE-SHORTCUT-GATE] {json.dumps(shortcut_gate, ensure_ascii=False)}", flush=True)

    print(
        f"[V10-GENERATED] train={len(train_recs)} val={len(val_recs)} val_full={len(val_full_ordered)} | desensitizing...",
        flush=True,
    )
    t_des0 = time.perf_counter()
    _desensitize_records_subprocess(train_recs, args.workers)
    _desensitize_records_subprocess(val_recs, args.workers)
    _desensitize_records_subprocess(val_full_ordered, args.workers)
    print(f"[V10-DESENSITIZED] finished in {time.perf_counter()-t_des0:.1f}s", flush=True)

    assert all(r["next_head"] == "" for r in train_recs), "Non-empty next_head in train!"
    assert all(r["next_head"] == "" for r in val_recs), "Non-empty next_head in val!"
    assert all(r["next_head"] == "" for r in val_full_ordered), "Non-empty next_head in val_full!"

    teacher_core, core_buckets = select_v10_teacher_core(
        train_recs, target_total=args.teacher_core_size, seed=args.seed + 10
    )

    args.out_dir.mkdir(parents=True, exist_ok=True)
    _write_v10_jsonl_atomic(args.out_dir / "train.jsonl", train_recs)
    _write_v10_jsonl_atomic(args.out_dir / "val.jsonl", val_recs)
    _write_v10_jsonl_atomic(args.out_dir / "val_full_chapter.jsonl", val_full_ordered)
    _write_v10_jsonl_atomic(args.out_dir / "teacher_core.jsonl", teacher_core)
    _write_jsonl_atomic(args.out_dir / "audit_manifest.jsonl", manifest_rows, validate_keys=False)

    train_authors = {b.author_key for b in train_books}
    val_authors = {b.author_key for b in val_books}
    assert not (train_authors & val_authors), "Train/val author overlap!"

    train_story = [r for r in train_recs if int(r["chapter_label"]) != 4]
    val_story = [r for r in val_recs if int(r["chapter_label"]) != 4]
    train_vac_rate = sum(1 for r in train_story if _has_active_vaccine_tag(r)) / max(1, len(train_story))
    val_vac_rate = sum(1 for r in val_story if _has_active_vaccine_tag(r)) / max(1, len(val_story))
    core_vac_rate = sum(1 for r in teacher_core if _has_active_vaccine_tag(r)) / max(1, len(teacher_core))
    tag_dist_train = Counter(t for r in train_recs for t in (r.get("wild_noise_tags") or []))

    summary = {
        "corpusPath": str(corpus_path),
        "totalBooks": len(train_books) + len(val_books),
        "maxAdvBooksCap": args.max_adv_books,
        "trainBooks": len(train_books),
        "valBooks": len(val_books),
        "trainUniqueAuthors": len(train_authors),
        "valUniqueAuthors": len(val_authors),
        "authorDisjointVerified": True,
        "zeroNextHeadVerified": True,
        "trainSamples": len(train_recs),
        "valSamples": len(val_recs),
        "teacherCoreSamples": len(teacher_core),
        "wildNoiseProbSetting": args.wild_noise_prob,
        "trainStoryWildNoiseVaccineRate": round(train_vac_rate, 4),
        "valStoryWildNoiseVaccineRate": round(val_vac_rate, 4),
        "teacherCoreWildNoiseVaccineRate": round(core_vac_rate, 4),
        "trainWildNoiseTagCounts": dict(sorted(tag_dist_train.items())),
        "wildNoiseShortcutGate": shortcut_gate,
        "trainArchetypes": dict(sorted(Counter(r["archetype"] for r in train_recs).items())),
        "valArchetypes": dict(sorted(Counter(r["archetype"] for r in val_recs).items())),
        "teacherCoreBuckets": core_buckets,
        "elapsedSeconds": round(time.perf_counter() - t0, 2),
    }
    (args.out_dir / "v10_dataset_summary.json").write_text(
        json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    print("[V10-DATASET-COMPLETE]", json.dumps(summary, ensure_ascii=False, indent=2), flush=True)


if __name__ == "__main__":
    main()
