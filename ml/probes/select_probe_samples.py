"""Zero-leakage diagnostic probe dataset builder for V9 mechanistic experiments.

Reads ONLY:
  - corpus_200.json
  - corpus_multigenre.json
  - real_pirate_samples.json (strictly segregated observational check only)

NEVER touches corpus_holdout_100.json or corpus_widespan_40.json.
"""

from __future__ import annotations

import argparse
import json
import os
import random
from collections import Counter
from typing import Dict, List, Optional, Tuple

from text_utils import (
    cjk_bigrams,
    clean_chapter_text,
    compute_1st_person_ratio,
    extract_cast_names,
    is_non_story_chapter,
    mask_entities_in_sample,
)

BGE_EVAL_DIR = "/Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/bge_eval"
CORPUS_200_PATH = os.path.join(BGE_EVAL_DIR, "corpus_200.json")
CORPUS_MG_PATH = os.path.join(BGE_EVAL_DIR, "corpus_multigenre.json")
REAL_PIRATE_PATH = "/Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/v6_live_eval/real_pirate_samples.json"

DEFAULT_OUT_PATH = os.path.join(os.path.dirname(__file__), "probe_dataset.json")


def contiguous_window(chapters: List[dict]) -> List[dict]:
    run: List[dict] = []
    best: List[dict] = []
    for c in chapters:
        if not run or c["index"] - run[-1]["index"] <= 2:
            run.append(c)
            if len(run) > len(best):
                best = list(run)
        else:
            run = [c]
    return best


def group_lines_to_paragraphs(
    lines: List[str],
    min_chars: int = 55,
    max_paras: int = 14,
    max_total_chars: int = 960,
) -> List[str]:
    """Group short dialogue/action lines into balanced discourse paragraphs."""
    paras: List[str] = []
    buf: List[str] = []
    buf_len = 0
    total = 0
    for line in lines:
        s = line.strip()
        if not s:
            continue
        buf.append(s)
        buf_len += len(s)
        if buf_len >= min_chars:
            p = "\n".join(buf)
            if paras and total + len(p) > max_total_chars and len(paras) >= 8:
                buf = []
                buf_len = 0
                break
            paras.append(p)
            total += len(p)
            buf = []
            buf_len = 0
            if len(paras) >= max_paras:
                break
    if buf and len(paras) < max_paras:
        p = "\n".join(buf)
        if len(p) >= 20 or not paras:
            paras.append(p)
        else:
            paras[-1] = paras[-1] + "\n" + p
    return paras


def build_ctx_text(ref_chapters: List[dict], budgets: Tuple[int, ...] = (160, 180, 210, 270)) -> str:
    """Build ~820 char multi-chapter context string from up to 4 recent ref chapters (~500 tokens)."""
    refs = ref_chapters[-len(budgets):]
    if len(refs) < len(budgets):
        budgets = budgets[-len(refs):]
    blocks: List[str] = []
    for ch, budget in zip(refs, budgets):
        lines = ch["lines"]
        picked: List[str] = []
        acc = 0
        for line in lines:
            if acc > 0 and acc + len(line) > budget:
                break
            picked.append(line)
            acc += len(line)
            if acc >= budget:
                break
        if not picked and ch["text"]:
            picked = [ch["text"][:budget]]
        blocks.append("\n".join(picked))
    return "\n\n".join(blocks)


def load_clean_books(path: str, source_tag: str) -> List[dict]:
    assert "holdout" not in path.lower() and "widespan" not in path.lower()
    with open(path, "r", encoding="utf-8") as f:
        raw = json.load(f)
    books = []
    for b in raw["books"]:
        chs = []
        for ch in b["chapters"]:
            body, lines = clean_chapter_text(ch["text"], ch["title"])
            ns = is_non_story_chapter(ch["title"], body)
            chs.append({
                "index": ch["index"],
                "title": ch["title"],
                "text": body,
                "lines": lines,
                "non_story": ns,
                "paras": group_lines_to_paragraphs(lines),
            })
        blk = contiguous_window(chs)
        if len(blk) >= 7:
            r1p, _ = compute_1st_person_ratio([c["text"] for c in blk[:5]])
            books.append({
                "title": b["title"],
                "author": b.get("author", ""),
                "genre": b.get("genre", "unknown"),
                "source_corpus": source_tag,
                "chapters": chs,
                "blk": blk,
                "ref1stP": r1p,
            })
    return books


def is_valid_story_test(ch: dict, min_paras: int = 9, min_chars: int = 700) -> bool:
    return (
        not ch["non_story"]
        and len(ch["text"]) >= min_chars
        and len(ch["paras"]) >= min_paras
    )


def make_sample_record(
    sample_id: str,
    category: str,
    sub_category: str,
    label_is_clean: Optional[int],
    book_title: str,
    genre: str,
    source_corpus: str,
    ctx_text: str,
    paragraphs: List[str],
    meta: Optional[dict] = None,
    extra_ref_texts: Optional[List[str]] = None,
    extra_test_text: Optional[str] = None,
) -> dict:
    masked_ctx, masked_paras, mask_stats = mask_entities_in_sample(
        ctx_text,
        paragraphs,
        extra_ref_texts=extra_ref_texts,
        extra_test_text=extra_test_text,
    )
    return {
        "sample_id": sample_id,
        "category": category,
        "sub_category": sub_category,
        "label_is_clean": label_is_clean,
        "book_title": book_title,
        "genre": genre,
        "source_corpus": source_corpus,
        "ctx_text": ctx_text,
        "paragraphs": paragraphs,
        "masked_ctx_text": masked_ctx,
        "masked_paragraphs": masked_paras,
        "mask_stats": mask_stats,
        "meta": meta or {},
    }


def build_diagnostic_suite(seed: int = 42) -> dict:
    rng = random.Random(seed)
    books_200 = load_clean_books(CORPUS_200_PATH, "corpus_200")
    books_mg = load_clean_books(CORPUS_MG_PATH, "corpus_multigenre")

    seen_titles = {b["title"] for b in books_200}
    all_books = list(books_200)
    for b in books_mg:
        if b["title"] not in seen_titles:
            all_books.append(b)
            seen_titles.add(b["title"])

    samples: List[dict] = []
    used_test_keys = set()  # (book_title, ch_index)

    # ------------------------------------------------------------------
    # 1. CLEAN_CONTIGUOUS (20): diverse genres, contiguous pos >= 5
    # ------------------------------------------------------------------
    by_genre: Dict[str, List[dict]] = {}
    for b in all_books:
        if b["ref1stP"] < 0.35:
            by_genre.setdefault(b["genre"], []).append(b)
    genres_sorted = sorted(by_genre.keys())
    clean_contig_candidates: List[Tuple[dict, int]] = []
    for g in genres_sorted:
        pool = list(by_genre[g])
        rng.shuffle(pool)
        for b in pool:
            blk = b["blk"]
            valid_pos = [
                p for p in range(5, len(blk))
                if all(not blk[j]["non_story"] and len(blk[j]["text"]) >= 400 for j in range(p - 4, p))
                and is_valid_story_test(blk[p], min_paras=10, min_chars=800)
            ]
            if valid_pos:
                clean_contig_candidates.append((b, rng.choice(valid_pos)))
                if len(clean_contig_candidates) >= 40:
                    break
    # Round-robin genres to get 20 diverse books
    selected_contig: List[Tuple[dict, int]] = []
    used_contig_books = set()
    # Pick 1 per genre first, then fill to 20
    for round_idx in range(4):
        for g in genres_sorted:
            if len(selected_contig) >= 20:
                break
            for b, pos in clean_contig_candidates:
                if b["genre"] == g and b["title"] not in used_contig_books:
                    selected_contig.append((b, pos))
                    used_contig_books.add(b["title"])
                    break
    for idx, (b, pos) in enumerate(selected_contig[:20]):
        blk = b["blk"]
        refs = blk[pos - 4 : pos]
        curr = blk[pos]
        used_test_keys.add((b["title"], curr["index"]))
        samples.append(make_sample_record(
            sample_id=f"clean_contig_{idx:02d}",
            category="CLEAN_CONTIGUOUS",
            sub_category="same_contiguous",
            label_is_clean=1,
            book_title=b["title"],
            genre=b["genre"],
            source_corpus=b["source_corpus"],
            ctx_text=build_ctx_text(refs),
            paragraphs=curr["paras"],
            meta={"ch_index": curr["index"], "ch_title": curr["title"], "ref1stP": round(b["ref1stP"], 3)},
            extra_ref_texts=[r["text"] for r in refs],
            extra_test_text=curr["text"],
        ))

    # ------------------------------------------------------------------
    # 2. CLEAN_POV_CUTAWAY (20): lowest cast + lexical overlap in corpus_200
    # ------------------------------------------------------------------
    pov_pool = []
    for b in books_200:
        blk = b["blk"]
        # Use first 4 clean chapters of blk as refs, search rest of book for true low-overlap POV cutaways
        refs = blk[:4]
        if any(r["non_story"] or len(r["text"]) < 400 for r in refs):
            continue
        ref_texts = [r["text"] for r in refs]
        cast_names = extract_cast_names(ref_texts, min_chapters=2)
        if len(cast_names) < 2:
            continue
        ref_bg = cjk_bigrams("\n".join(ref_texts))
        ref_end_idx = refs[-1]["index"]
        for ch in b["chapters"]:
            if ch["index"] <= ref_end_idx + 1:
                continue
            if (b["title"], ch["index"]) in used_test_keys:
                continue
            # Ensure numbered chapter title to avoid author extras/settings leaking in
            if not is_valid_story_test(ch, min_paras=9, min_chars=800):
                continue
            # Avoid chapters dominated by 1st person here (those belong in CLEAN_FIRST_PERSON)
            r1p_ch, _ = compute_1st_person_ratio([ch["text"]])
            if r1p_ch > 0.35:
                continue
            cast_hits = sum(ch["text"].count(cn) for cn in cast_names)
            ch_bg = cjk_bigrams(ch["text"])
            jacc = len(ref_bg & ch_bg) / max(1, len(ref_bg | ch_bg))
            pov_pool.append((cast_hits, jacc, b, refs, ch, sorted(cast_names)))

    pov_pool.sort(key=lambda x: (x[0], x[1], x[2]["title"], x[4]["index"]))
    selected_pov = []
    pov_book_counts: Counter = Counter()
    for item in pov_pool:
        _, _, b, refs, ch, cnames = item
        if pov_book_counts[b["title"]] >= 1:
            continue
        selected_pov.append(item)
        pov_book_counts[b["title"]] += 1
        if len(selected_pov) >= 20:
            break
    if len(selected_pov) < 20:
        for item in pov_pool:
            if item not in selected_pov:
                selected_pov.append(item)
                if len(selected_pov) >= 20:
                    break

    for idx, (cast_hits, jacc, b, refs, ch, cnames) in enumerate(selected_pov[:20]):
        used_test_keys.add((b["title"], ch["index"]))
        samples.append(make_sample_record(
            sample_id=f"clean_pov_{idx:02d}",
            category="CLEAN_POV_CUTAWAY",
            sub_category="pov_cutaway_zero_cast" if cast_hits == 0 else "pov_cutaway_low_overlap",
            label_is_clean=1,
            book_title=b["title"],
            genre=b["genre"],
            source_corpus=b["source_corpus"],
            ctx_text=build_ctx_text(refs),
            paragraphs=ch["paras"],
            meta={
                "ch_index": ch["index"],
                "ch_title": ch["title"],
                "cast_hits": cast_hits,
                "bigram_jaccard": round(jacc, 4),
                "ref_cast_sample": cnames[:6],
            },
            extra_ref_texts=[r["text"] for r in refs],
            extra_test_text=ch["text"],
        ))

    # ------------------------------------------------------------------
    # 3. CLEAN_FIRST_PERSON (10): books & chapters dominated by "我"
    # ------------------------------------------------------------------
    fp_books = sorted([b for b in all_books if b["ref1stP"] >= 0.42], key=lambda x: -x["ref1stP"])
    fp_selected = []
    for b in fp_books:
        blk = b["blk"]
        best_pos = None
        best_r1p = -1.0
        for p in range(5, len(blk)):
            curr = blk[p]
            if (b["title"], curr["index"]) in used_test_keys:
                continue
            if any(blk[j]["non_story"] or len(blk[j]["text"]) < 350 for j in range(p - 4, p)):
                continue
            if not is_valid_story_test(curr, min_paras=9, min_chars=700):
                continue
            r1p_ch, cnt_wo = compute_1st_person_ratio([curr["text"]])
            if r1p_ch >= 0.45 and cnt_wo >= 8 and r1p_ch > best_r1p:
                best_r1p = r1p_ch
                best_pos = p
        if best_pos is not None:
            fp_selected.append((b, best_pos, best_r1p))
        if len(fp_selected) >= 10:
            break

    for idx, (b, pos, r1p_ch) in enumerate(fp_selected[:10]):
        blk = b["blk"]
        refs = blk[pos - 4 : pos]
        curr = blk[pos]
        used_test_keys.add((b["title"], curr["index"]))
        samples.append(make_sample_record(
            sample_id=f"clean_1p_{idx:02d}",
            category="CLEAN_FIRST_PERSON",
            sub_category="first_person_clean",
            label_is_clean=1,
            book_title=b["title"],
            genre=b["genre"],
            source_corpus=b["source_corpus"],
            ctx_text=build_ctx_text(refs),
            paragraphs=curr["paras"],
            meta={
                "ch_index": curr["index"],
                "ch_title": curr["title"],
                "ref1stP": round(b["ref1stP"], 3),
                "ch1stP": round(r1p_ch, 3),
            },
            extra_ref_texts=[r["text"] for r in refs],
            extra_test_text=curr["text"],
        ))

    # ------------------------------------------------------------------
    # 4. WHOLE_FOREIGN (20): 10 same-genre + 10 cross-genre
    # ------------------------------------------------------------------
    host_books = list(all_books)
    rng.shuffle(host_books)
    wf_same_count = 0
    wf_cross_count = 0
    used_foreign_pairs = set()

    for b in host_books:
        if wf_same_count >= 10 and wf_cross_count >= 10:
            break
        blk = b["blk"]
        pos = min(6, len(blk) - 1)
        if pos < 4:
            continue
        refs = blk[pos - 4 : pos]
        if any(r["non_story"] or len(r["text"]) < 400 for r in refs):
            continue

        want_same = wf_same_count < 10
        donor_cands = [
            ob for ob in all_books
            if ob["title"] != b["title"]
            and (not ob["author"] or ob["author"] != b["author"])
            and ((ob["genre"] == b["genre"]) if want_same else (ob["genre"] != b["genre"]))
        ]
        rng.shuffle(donor_cands)
        chosen = None
        for ob in donor_cands:
            valid_chs = [c for c in ob["chapters"] if is_valid_story_test(c, min_paras=10, min_chars=800)]
            if valid_chs:
                och = rng.choice(valid_chs)
                if (ob["title"], och["index"]) not in used_foreign_pairs:
                    chosen = (ob, och)
                    break
        if chosen is None:
            continue
        ob, och = chosen
        used_foreign_pairs.add((ob["title"], och["index"]))
        if want_same:
            sub = "foreign_same_genre"
            sid = f"foreign_same_{wf_same_count:02d}"
            wf_same_count += 1
        else:
            sub = "foreign_cross_genre"
            sid = f"foreign_cross_{wf_cross_count:02d}"
            wf_cross_count += 1
        samples.append(make_sample_record(
            sample_id=sid,
            category="WHOLE_FOREIGN",
            sub_category=sub,
            label_is_clean=0,
            book_title=b["title"],
            genre=b["genre"],
            source_corpus=b["source_corpus"],
            ctx_text=build_ctx_text(refs),
            paragraphs=och["paras"],
            meta={
                "donor_book": ob["title"],
                "donor_genre": ob["genre"],
                "donor_ch_index": och["index"],
                "donor_ch_title": och["title"],
            },
            extra_ref_texts=[r["text"] for r in refs],
            extra_test_text=och["text"],
        ))

    # ------------------------------------------------------------------
    # 5. HALF_SPLICE (20): 10 same-genre + 10 cross-genre with exact k*
    # ------------------------------------------------------------------
    rng.shuffle(host_books)
    hs_same = 0
    hs_cross = 0
    k_targets = [3, 4, 5, 6, 7, 8, 9]
    for idx_b, b in enumerate(host_books):
        if hs_same >= 10 and hs_cross >= 10:
            break
        blk = b["blk"]
        valid_pos = [
            p for p in range(4, len(blk))
            if all(not blk[j]["non_story"] and len(blk[j]["text"]) >= 400 for j in range(p - 4, p))
            and is_valid_story_test(blk[p], min_paras=10, min_chars=800)
        ]
        if not valid_pos:
            continue
        pos = rng.choice(valid_pos)
        refs = blk[pos - 4 : pos]
        host_ch = blk[pos]

        want_same = hs_same < 10
        donor_cands = [
            ob for ob in all_books
            if ob["title"] != b["title"]
            and (not ob["author"] or ob["author"] != b["author"])
            and ((ob["genre"] == b["genre"]) if want_same else (ob["genre"] != b["genre"]))
        ]
        rng.shuffle(donor_cands)
        chosen = None
        for ob in donor_cands:
            valid_chs = [c for c in ob["chapters"] if is_valid_story_test(c, min_paras=9, min_chars=700)]
            if valid_chs:
                chosen = (ob, rng.choice(valid_chs))
                break
        if chosen is None:
            continue
        ob, och = chosen

        k_star = k_targets[(hs_same + hs_cross) % len(k_targets)]
        k_star = min(k_star, len(host_ch["paras"]) - 2)
        n_suf = min(len(och["paras"]), max(4, 13 - k_star))
        spliced_paras = host_ch["paras"][:k_star] + och["paras"][:n_suf]
        if len(spliced_paras) < 10 or k_star < 3:
            continue

        if want_same:
            sub = "splice_same_genre"
            sid = f"splice_same_{hs_same:02d}"
            hs_same += 1
        else:
            sub = "splice_cross_genre"
            sid = f"splice_cross_{hs_cross:02d}"
            hs_cross += 1
        samples.append(make_sample_record(
            sample_id=sid,
            category="HALF_SPLICE",
            sub_category=sub,
            label_is_clean=0,
            book_title=b["title"],
            genre=b["genre"],
            source_corpus=b["source_corpus"],
            ctx_text=build_ctx_text(refs),
            paragraphs=spliced_paras,
            meta={
                "k_star": k_star,
                "total_paras": len(spliced_paras),
                "cut_frac": round(k_star / len(spliced_paras), 3),
                "host_ch_index": host_ch["index"],
                "donor_book": ob["title"],
                "donor_genre": ob["genre"],
                "donor_ch_index": och["index"],
            },
        ))

    # ------------------------------------------------------------------
    # 6. VIP_SOUP (15 synthetic): 10 prefix-hooked + 5 pure multi-book soup
    # ------------------------------------------------------------------
    # Collect single-line paragraphs (40..105 chars) indexed by book
    soup_snippets_by_book: Dict[str, List[Tuple[str, str]]] = {}
    for b in all_books:
        snips = []
        for ch in b["chapters"]:
            if ch["non_story"]:
                continue
            for line in ch["lines"]:
                if 40 <= len(line) <= 105:
                    snips.append((b["genre"], line))
        if snips:
            soup_snippets_by_book[b["title"]] = snips

    rng.shuffle(host_books)
    soup_count = 0
    for b in host_books:
        if soup_count >= 15:
            break
        blk = b["blk"]
        valid_pos = [
            p for p in range(4, len(blk))
            if all(not blk[j]["non_story"] and len(blk[j]["text"]) >= 400 for j in range(p - 4, p))
            and not blk[p]["non_story"] and len(blk[p]["lines"]) >= 8
        ]
        if not valid_pos:
            continue
        pos = rng.choice(valid_pos)
        refs = blk[pos - 4 : pos]
        host_ch = blk[pos]

        # First 10 samples have native prefix (3-5 lines, matching real VIP soup!); last 5 have 0 native prefix
        if soup_count < 10:
            n_prefix = [3, 4, 5][soup_count % 3]
            # Pick prefix lines from host chapter (prefer lines >= 15 chars or keep natural opening)
            prefix_lines = [l for l in host_ch["lines"][:10] if len(l) >= 12][:n_prefix]
            if len(prefix_lines) < n_prefix:
                continue
            sub = "vip_soup_prefix_hooked"
        else:
            n_prefix = 0
            prefix_lines = []
            sub = "vip_soup_pure_multi"

        n_foreign_paras = 15 - n_prefix
        donor_titles = [t for t in soup_snippets_by_book.keys() if t != b["title"]]
        chosen_donors = rng.sample(donor_titles, n_foreign_paras)
        foreign_lines = []
        donor_sources = []
        for dt in chosen_donors:
            dgenre, dline = rng.choice(soup_snippets_by_book[dt])
            foreign_lines.append(dline)
            donor_sources.append({"book": dt, "genre": dgenre})

        paras = prefix_lines + foreign_lines
        samples.append(make_sample_record(
            sample_id=f"vip_soup_{soup_count:02d}",
            category="VIP_SOUP",
            sub_category=sub,
            label_is_clean=0,
            book_title=b["title"],
            genre=b["genre"],
            source_corpus=b["source_corpus"],
            ctx_text=build_ctx_text(refs),
            paragraphs=paras,
            meta={
                "n_prefix": n_prefix,
                "total_paras": len(paras),
                "donor_books_count": len(chosen_donors),
                "sample_donors": donor_sources[:4],
            },
        ))
        soup_count += 1

    # ------------------------------------------------------------------
    # 7. Separate Observational Zero-Shot Diagnostic: real_pirate_samples.json
    # ------------------------------------------------------------------
    real_obs_samples = build_real_pirate_observational()

    summary = dict(Counter(s["category"] for s in samples))
    sub_summary = dict(Counter(s["sub_category"] for s in samples))
    obs_summary = dict(Counter(s["category"] for s in real_obs_samples))

    return {
        "seed": seed,
        "zero_leakage_note": "Built strictly from corpus_200.json and corpus_multigenre.json; zero holdout/widespan access. real_pirate_obs is strictly segregated observational zero-shot data.",
        "summary": summary,
        "sub_summary": sub_summary,
        "observational_summary": obs_summary,
        "samples": samples,
        "real_pirate_obs": real_obs_samples,
    }


def build_real_pirate_observational() -> List[dict]:
    """Extract up to 15 confirmed real VIP soup chapters + real clean controls for observational check."""
    with open(REAL_PIRATE_PATH, "r", encoding="utf-8") as f:
        data = json.load(f)

    obs: List[dict] = []

    def _clean_ch(ch: dict) -> dict:
        body, lines = clean_chapter_text(ch["text"], ch["title"])
        return {
            "index": ch["index"],
            "title": ch["title"],
            "text": body,
            "lines": lines,
            "paras": group_lines_to_paragraphs(lines, min_chars=55, max_paras=14, max_total_chars=960),
        }

    # --- Real VIP Soup (15 chapters: 7 from 万古长青 + 8 from 成尊) ---
    live_by_name = {b["bookName"]: b for b in data["livePirateBooks"]}

    # 1. 我在修仙界万古长青: refs = clean chs [540..543], targets = [544..550] (7 soup chapters)
    wgcq = live_by_name["我在修仙界万古长青"]
    wgcq_chs = {c["index"]: _clean_ch(c) for c in wgcq["chapters"]}
    wgcq_refs = [wgcq_chs[idx] for idx in [540, 541, 542, 543]]
    wgcq_ctx = build_ctx_text(wgcq_refs)
    for ch_idx in [544, 545, 546, 547, 548, 549, 550]:
        ch = wgcq_chs[ch_idx]
        # Keep raw unmerged lines for real VIP soup so soup boundaries aren't merged!
        paras = [l for l in ch["lines"] if len(l) >= 2][:20]
        obs.append(make_sample_record(
            sample_id=f"real_soup_wgcq_{ch_idx}",
            category="REAL_VIP_SOUP",
            sub_category="real_pirate_wgcq",
            label_is_clean=0,
            book_title="我在修仙界万古长青",
            genre="xianxia",
            source_corpus="real_pirate_samples",
            ctx_text=wgcq_ctx,
            paragraphs=paras,
            meta={"ch_index": ch_idx, "ch_title": ch["title"]},
        ))

    # 2. 成尊: refs = clean chs [12, 15, 18, 22], targets = 8 real soup chapters [156..162, 164]
    cz = live_by_name["成尊"]
    cz_chs = {c["index"]: _clean_ch(c) for c in cz["chapters"]}
    cz_refs = [cz_chs[idx] for idx in [12, 15, 18, 22]]
    cz_ctx = build_ctx_text(cz_refs)
    for ch_idx in [156, 157, 158, 159, 160, 161, 162, 164]:
        ch = cz_chs[ch_idx]
        paras = [l for l in ch["lines"] if len(l) >= 2][:20]
        obs.append(make_sample_record(
            sample_id=f"real_soup_chengzun_{ch_idx}",
            category="REAL_VIP_SOUP",
            sub_category="real_pirate_chengzun",
            label_is_clean=0,
            book_title="成尊",
            genre="eastern_fantasy",
            source_corpus="real_pirate_samples",
            ctx_text=cz_ctx,
            paragraphs=paras,
            meta={"ch_index": ch_idx, "ch_title": ch["title"]},
        ))

    # --- Real Clean Controls (10 chapters from real_pirate_samples.json) ---
    # 叩问仙道 (paginated clean control): refs [12, 15, 18, 22], targets [146, 148, 150, 153, 156]
    kw = live_by_name["叩问仙道"]
    kw_chs = {c["index"]: _clean_ch(c) for c in kw["chapters"]}
    kw_refs = [kw_chs[idx] for idx in [12, 15, 18, 22]]
    kw_ctx = build_ctx_text(kw_refs)
    for ch_idx in [146, 148, 150, 153, 156]:
        ch = kw_chs[ch_idx]
        obs.append(make_sample_record(
            sample_id=f"real_ctrl_kouwen_{ch_idx}",
            category="REAL_CLEAN_CONTROL",
            sub_category="real_paginated_clean",
            label_is_clean=1,
            book_title="叩问仙道",
            genre="xianxia",
            source_corpus="real_pirate_samples",
            ctx_text=kw_ctx,
            paragraphs=ch["paras"],
            meta={"ch_index": ch_idx, "ch_title": ch["title"]},
        ))

    # Controls group: 盗墓笔记, 难哄, 杉杉来吃, 我的徒弟都是大反派, 香蜜沉沉烬如霜
    ctrl_by_name = {b["bookName"]: b for b in data["controls"]}
    for bname, target_idx in [
        ("盗墓笔记", 544),
        ("难哄", 4),
        ("杉杉来吃", 17),
        ("我的徒弟都是大反派", 18),
        ("香蜜沉沉烬如霜", 8),
    ]:
        b = ctrl_by_name[bname]
        chs = [_clean_ch(c) for c in b["chapters"]]
        focus_set = set(b["focusIndexes"])
        pre_chs = [c for c in chs if c["index"] not in focus_set and c["index"] < target_idx]
        if len(pre_chs) < 2:
            pre_chs = [c for c in chs if c["index"] != target_idx]
        refs = pre_chs[-4:]
        target_ch = [c for c in chs if c["index"] == target_idx][0]
        obs.append(make_sample_record(
            sample_id=f"real_ctrl_{bname}_{target_idx}",
            category="REAL_CLEAN_CONTROL",
            sub_category="real_normal_control",
            label_is_clean=1,
            book_title=bname,
            genre=b.get("genre", ""),
            source_corpus="real_pirate_samples",
            ctx_text=build_ctx_text(refs),
            paragraphs=target_ch["paras"],
            meta={"ch_index": target_idx, "ch_title": target_ch["title"]},
        ))

    return obs


def main():
    parser = argparse.ArgumentParser(description="Build zero-leakage diagnostic probe dataset.")
    parser.add_argument("--out", default=DEFAULT_OUT_PATH, help="Output JSON path")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--inspect-masking", action="store_true", help="Print sample and masking diagnostics")
    args = parser.parse_args()

    dataset = build_diagnostic_suite(seed=args.seed)
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(dataset, f, ensure_ascii=False, indent=2)

    print("Saved diagnostic suite to:", args.out)
    print("Main categories:", dataset["summary"])
    print("Main sub-categories:", dataset["sub_summary"])
    print("Observational categories:", dataset["observational_summary"])

    if args.inspect_masking:
        print("\n=== SAMPLE & MASKING VERIFICATION ===")
        for cat in ["CLEAN_CONTIGUOUS", "CLEAN_POV_CUTAWAY", "CLEAN_FIRST_PERSON", "WHOLE_FOREIGN", "HALF_SPLICE", "VIP_SOUP"]:
            subset = [s for s in dataset["samples"] if s["category"] == cat]
            s0 = subset[0]
            print(f"\n[{cat}] n={len(subset)} | example={s0['sample_id']} book={s0['book_title']} genre={s0['genre']}")
            print(f"  ctx_len={len(s0['ctx_text'])} n_paras={len(s0['paragraphs'])} meta={s0['meta']}")
            print(f"  mask_stats: n_chars={s0['mask_stats']['n_chars']} n_locs={s0['mask_stats']['n_locs']} reps={s0['mask_stats']['replacements']}")
            print(f"  chars={s0['mask_stats']['char_list'][:8]} locs={s0['mask_stats']['loc_list'][:6]}")
            print(f"  p0 raw   : {s0['paragraphs'][0][:90]!r}")
            print(f"  p0 masked: {s0['masked_paragraphs'][0][:90]!r}")

        print("\n=== POV CUTAWAY OVERLAP CHECK (ALL 20) ===")
        for s in [x for x in dataset["samples"] if x["category"] == "CLEAN_POV_CUTAWAY"]:
            print(f"  {s['sample_id']} | {s['book_title']} ({s['genre']}) | {s['meta']['ch_title'][:20]} | cast_hits={s['meta']['cast_hits']} jacc={s['meta']['bigram_jaccard']}")


if __name__ == "__main__":
    main()
