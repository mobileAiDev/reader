#!/usr/bin/env python3
"""Master idempotent, lock-protected, DAG-aware Phase 0 Pre-Training Preparation Orchestrator (v6.10).

Fixes in v6.10:
- Explicit DAG dependencies (`P3: [P1]`, `P4: [P1, P2, P3]`, `P6: [P1..P5]`) with upstream-newer
  staleness invalidation so P4/P6 can NEVER silently certify stale artifacts.
- Rejects invalid `--stages` tokens and supports both comma-separated (`P1,P2,P3,P4,P6`) and
  space-separated (`P1 P2 P3 P4 P6`) stage lists.
- Exits with status code `2` when `.prep_runner.lock` is busy.
- Atomic writes for `prep_status.json`, `colab_g4_upload_manifest.json`, and `PREP_READINESS_REPORT.md`.
- Records exact `bytes`, `sha256`, `mtime_utc`, and `row_count` for EVERY upload artifact plus
  `ml/model/vocab.txt` and `ml/data/author_aliases.json`.
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import fcntl
import hashlib
import json
import os
from pathlib import Path
import sys
import time
import uuid
from typing import Any, Dict, List, Set, Tuple

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.prep.deep_corpus_audit import run_deep_corpus_audit  # noqa: E402
from ml.prep.dom_transcoder_prep import run_stage_p5_dom_transcoder_prep  # noqa: E402
from ml.prep.mine_and_build_proofread import (  # noqa: E402
    CORPORA_ROOT,
    PREP_DIR,
    run_stage_p1_book_split_index,
    run_stage_p2_vocab_and_normalizer_audit,
    run_stage_p3_mine_raw_pirate_noise,
    run_stage_p4_build_proofread_datasets,
)
from ml.prep.zstd_stream import iter_jsonl_zst, write_json_atomic  # noqa: E402

ALL_STAGES: Tuple[str, ...] = ("P1", "P2", "P3", "P4", "P5", "P6")
STAGE_DONE_FILES: Dict[str, str] = {
    "P1": "p1_book_split_index.done.json",
    "P2": "p2_vocab_normalizer.done.json",
    "P3": "p3_raw_noise_mining.done.json",
    "P4": "p4_proofread_datasets.done.json",
    "P5": "p5_dom_transcoder.done.json",
    "P6": "p6_final_readiness_audit.done.json",
}
STAGE_DEPS: Dict[str, Tuple[str, ...]] = {
    "P1": (),
    "P2": (),
    "P3": ("P1",),
    "P4": ("P1", "P2", "P3"),
    "P5": (),
    "P6": ("P1", "P2", "P3", "P4", "P5"),
}


def _utc_now() -> str:
    return datetime.now(timezone.utc).isoformat()


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def _write_text_atomic(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f"{path.name}.tmp.{os.getpid()}.{uuid.uuid4().hex[:8]}")
    tmp.write_text(text, encoding="utf-8")
    os.replace(str(tmp), str(path))


def _update_live_status(
    prep_dir: Path,
    current_stage: str,
    stage_results: Dict[str, Any],
    all_complete: bool = False,
    error: str = "",
) -> Path:
    status_path = prep_dir / "prep_status.json"
    payload = {
        "updated_at": _utc_now(),
        "pid": os.getpid(),
        "current_stage": current_stage,
        "all_preparations_complete": all_complete,
        "completed_stages": sorted(
            k for k, v in stage_results.items() if isinstance(v, dict) and v.get("status") == "PASS"
        ),
        "error": error,
        "stages": stage_results,
    }
    write_json_atomic(status_path, payload)
    return status_path


def _parse_completed_ts(done_obj: Dict[str, Any]) -> float:
    raw = str(done_obj.get("completed_at") or "")
    if not raw:
        return 0.0
    try:
        return datetime.fromisoformat(raw.replace("Z", "+00:00")).timestamp()
    except Exception:
        return 0.0


def _is_stage_stale(stage_code: str, stage_results: Dict[str, Any]) -> bool:
    cur = stage_results.get(stage_code)
    if not isinstance(cur, dict) or cur.get("status") != "PASS":
        return True
    cur_ts = _parse_completed_ts(cur)
    for dep in STAGE_DEPS[stage_code]:
        dep_obj = stage_results.get(dep)
        if not isinstance(dep_obj, dict) or dep_obj.get("status") != "PASS":
            return True
        if _parse_completed_ts(dep_obj) > cur_ts:
            return True
    return False


def run_stage_p6_final_readiness_audit(
    corpora_root: Path = CORPORA_ROOT,
    prep_dir: Path = PREP_DIR,
) -> Dict[str, Any]:
    """Verify all generated datasets + JSON metadata, run independent forensic audit, and build G4 manifest."""
    t0 = time.monotonic()
    done_stamp = prep_dir / STAGE_DONE_FILES["P6"]
    report_md = prep_dir / "PREP_READINESS_REPORT.md"
    g4_manifest_path = prep_dir / "colab_g4_upload_manifest.json"

    new_prep_upload_artifacts = {
        # Essential JSON metadata, vocab, alias rules & phonetic tables
        "book_split_index_json": prep_dir / "book_split_index.json",
        "vocab_oov_report_json": prep_dir / "vocab_oov_report.json",
        "confusion_tables_json": prep_dir / "confusion_tables.json",
        "vocab_pinyin_freq_json": REPO_ROOT / "ml/prep/vocab_pinyin_freq.json",
        "proofread_vocab_txt": REPO_ROOT / "ml/model/vocab.txt",
        "author_aliases_json": REPO_ROOT / "ml/data/author_aliases.json",
        "dom_sources_manifest_json": prep_dir / "dom_transcoder/dom_sources_manifest.json",
        "dom_stage3a_targets_json": prep_dir / "dom_stage3a_golden/stage3a_unseen_30_targets.json",
        # Phase 0 compressed datasets
        "real_pirate_ads": prep_dir / "noise_banks/real_pirate_ads.jsonl.zst",
        "real_author_ps": prep_dir / "noise_banks/real_author_ps.jsonl.zst",
        "wild_35b_distill_pool": prep_dir / "noise_banks/wild_compound_dirty_for_35b.jsonl.zst",
        "wild_proofread_eval_2000": prep_dir / "noise_banks/wild_proofread_eval_2000.jsonl.zst",
        "wild_proofread_golden_eval": prep_dir / "noise_banks/wild_proofread_golden_eval.jsonl.zst",
        "proofread_train": prep_dir / "proofread_datasets/proofread_train.jsonl.zst",
        "proofread_val": prep_dir / "proofread_datasets/proofread_val.jsonl.zst",
        "proofread_zero_edit_holdout": prep_dir / "proofread_datasets/proofread_zero_edit_holdout.jsonl.zst",
    }

    existing_corpora_reference_artifacts = {
        "clean_mother_corpus": corpora_root / "clean_complete_v10/clean_complete_1200.jsonl.zst",
        "v10_val": corpora_root / "v10_train_val/val.jsonl.zst",
        "v10_val_full_chapter": corpora_root / "v10_train_val/val_full_chapter.jsonl.zst",
        "blind_1000_v2": corpora_root / "legacy_data_cache/blind_1000_v2/corpus_blind_1000_v2_clean.json.zst",
        "complete_202_blind": corpora_root / "legacy_data_cache/blind_1000_v2/corpus_complete_v2_all_clean.jsonl.zst",
        "complete_150_blind": corpora_root / "legacy_data_cache/corpus_complete_150.jsonl.zst",
        "blind_1000_spans": corpora_root / "legacy_data_cache/corpus_blind_1000_spans_dedup.json.zst",
    }

    verified_new_prep: List[Dict[str, Any]] = []
    new_prep_bytes = 0
    for key, path in new_prep_upload_artifacts.items():
        if not path.is_file() or path.stat().st_size == 0:
            raise FileNotFoundError(
                f"Readiness gate failed — missing or empty required prep artifact [{key}]: {path}"
            )
        st = path.stat()
        sz = st.st_size
        new_prep_bytes += sz
        mtime_utc = datetime.fromtimestamp(st.st_mtime, tz=timezone.utc).isoformat()
        digest = _sha256_file(path)
        sample_keys: List[str] = []
        row_count: int | None = None
        nested_entry_count: int | None = None
        if path.name.endswith(".jsonl.zst"):
            cnt = 0
            for rec in iter_jsonl_zst(path):
                if cnt == 0:
                    sample_keys = sorted(list(rec.keys()))[:12]
                cnt += 1
            if cnt == 0:
                raise AssertionError(f"Empty JSONL stream in {path}")
            row_count = cnt
        elif path.name.endswith(".json"):
            obj = json.loads(path.read_text(encoding="utf-8"))
            if isinstance(obj, dict):
                sample_keys = sorted(list(obj.keys()))[:12]
                row_count = len(obj)
                if key == "book_split_index_json" and isinstance(obj.get("books"), list):
                    nested_entry_count = len(obj["books"])
                elif key == "vocab_pinyin_freq_json" and isinstance(obj.get("chars"), dict):
                    nested_entry_count = len(obj["chars"])
                elif key == "confusion_tables_json" and isinstance(obj.get("char_confusion_map"), dict):
                    nested_entry_count = len(obj["char_confusion_map"])
            elif isinstance(obj, list):
                row_count = len(obj)
        elif path.suffix == ".txt":
            row_count = sum(1 for _ in path.open("r", encoding="utf-8"))
        art_entry: Dict[str, Any] = {
            "key": key,
            "path": str(path.relative_to(REPO_ROOT)),
            "bytes": sz,
            "size_mb": round(sz / (1024 * 1024), 2),
            "sha256": digest,
            "mtime_utc": mtime_utc,
            "row_count": row_count,
            "category": "new_prep_upload",
            "sample_keys": sample_keys,
        }
        if nested_entry_count is not None:
            art_entry["nested_entry_count"] = nested_entry_count
        verified_new_prep.append(art_entry)

    verified_existing: List[Dict[str, Any]] = []
    existing_bytes = 0
    for key, path in existing_corpora_reference_artifacts.items():
        if not path.is_file() or path.stat().st_size == 0:
            raise FileNotFoundError(f"Missing existing reference corpus [{key}]: {path}")
        st = path.stat()
        existing_bytes += st.st_size
        verified_existing.append(
            {
                "key": key,
                "path": str(path.relative_to(REPO_ROOT)),
                "bytes": st.st_size,
                "size_mb": round(st.st_size / (1024 * 1024), 2),
                "mtime_utc": datetime.fromtimestamp(st.st_mtime, tz=timezone.utc).isoformat(),
                "category": "existing_readonly_corpora",
            }
        )

    deep_audit = run_deep_corpus_audit(corpora_root=corpora_root, prep_dir=prep_dir)
    if deep_audit["overall_status"] != "PASS":
        raise AssertionError(
            f"Independent forensic corpus audit FAILED: {json.dumps(deep_audit, ensure_ascii=False)[:2000]}"
        )

    p1 = json.loads((prep_dir / STAGE_DONE_FILES["P1"]).read_text(encoding="utf-8"))
    p2 = json.loads((prep_dir / STAGE_DONE_FILES["P2"]).read_text(encoding="utf-8"))
    p3 = json.loads((prep_dir / STAGE_DONE_FILES["P3"]).read_text(encoding="utf-8"))
    p4 = json.loads((prep_dir / STAGE_DONE_FILES["P4"]).read_text(encoding="utf-8"))
    p5 = json.loads((prep_dir / STAGE_DONE_FILES["P5"]).read_text(encoding="utf-8"))

    g4_manifest = {
        "generated_at": _utc_now(),
        "schema_version": 7,
        "drive_existing_corpora_root": "MyDrive/reader_v10_cloud/corpora/",
        "new_prep_only_upload_mb": round(new_prep_bytes / (1024 * 1024), 2),
        "existing_readonly_corpora_mb": round(existing_bytes / (1024 * 1024), 2),
        "novel_base_cpt_source_note": (
            "Train NovelBase CPT strictly on `clean_complete_1200.jsonl.zst` filtered by `book_split_index.json` "
            "`split == 'train'`. Do NOT use legacy `v10_train.jsonl.zst` (which leaks all 98 holdout books)."
        ),
        "dom_track_note": (
            "Synthetic DOM `.jsonl.zst` retired. Use Stage 3A (`ml/dom/stage3a_real_dom_engine.py`) on real HTML first."
        ),
        "wild_golden_eval_subset_note": str(
            p3.get("wild_golden_eval_subset_note")
            or (
                "wild_proofread_golden_eval is extracted from the same held-out eval_group_set as "
                "wild_proofread_eval_2000 (strictly disjoint from wild_compound_dirty_for_35b); do not tune "
                "on wild_proofread_eval_2000 and report generalization on wild_proofread_golden_eval."
            )
        ),
        "deep_audit_status": deep_audit["overall_status"],
        "deep_audit_round": deep_audit["round_id"],
        "new_prep_upload_artifacts": verified_new_prep,
        "existing_corpora_references": verified_existing,
    }
    write_json_atomic(g4_manifest_path, g4_manifest)

    md_lines = [
        "# 新模型体系（NovelBase + Qwen4-35B 蒸馏 + NovelProofread-6L + Stage 3A DOM）就绪总报告（v6.10）",
        "",
        f"- 审计完成时间：`{_utc_now()}`",
        f"- 总体状态：**`ALL_GATES_PASSED`（独立全量对抗审计 `{deep_audit['overall_status']}`）**",
        f"- 纯新增上传包体积（含 JSON/词表/别名表）：**`{g4_manifest['new_prep_only_upload_mb']} MiB`**（云端已有只读母语料/盲测包 `{g4_manifest['existing_readonly_corpora_mb']} MiB`）",
        "",
        "## 一、核心整改指标",
        f"1. **P1 作者/笔名/污染书隔离 (`book_split_index.json`)**：总 `{p1['total_books']}` 本（`train={p1['split_book_counts'].get('train')}` / `val={p1['split_book_counts'].get('val')}` / `zero_edit_holdout={p1['split_book_counts'].get('zero_edit_holdout')}` / `quarantined={p1['split_book_counts'].get('quarantined', 0)}`）。",
        f"2. **P2 独立 `ProofreadTokenizer` + 无损归一化 (`vocab_oov_report.json`)**：显式 `[NL]` / 声调 / `·` 完整保留，极限脏样 `[UNK]=0`。",
        f"3. **P3 多源均衡纯净噪声库与带上下文野生池 (`noise_banks/*.jsonl.zst`)**：广告 `{p3['mined_unique_ads']}` 条（Val `{p3.get('val_ads_count', 'N/A')}` 条）；PS `{p3['mined_unique_author_ps']}` 条；35B 池 `{p3['wild_35b_distill_pool_count']}` 条；野生盲测 `{p3['wild_eval_holdout_count']}` 条（单源最高 `{p3['wild_eval_max_single_source_share']}`，金测集 `{p3['wild_golden_eval_with_ground_truth_count']}` 条）。",
        f"4. **P4 63-度对称混淆表 + 全书轮询 + 洁净目标 (`proofread_datasets/*.jsonl.zst`)**：`{p4['confusion_head_chars']}` 字 / 拼音键 `{p4['pinyin_syllable_keys_count']}` 个；Train `{p4['train_samples']:,}` 窗、Val `{p4['val_samples']:,}` 窗、Holdout `{p4['zero_edit_holdout_samples']:,}` 窗。",
        f"5. **P5 Stage 3A 真实网页轨道**：导出 `{p5['stage3a_golden_targets_exported']}` 个目标站，0 假 HTML 包。",
        "",
        "## 二、新增上传资产清单（含 SHA-256 与行数）",
        "",
        "| 资产标识 | 相对路径 | 大小 (MiB) | 行/键数 | SHA-256 前12位 |",
        "| :--- | :--- | ---: | ---: | :--- |",
    ]
    for vf in verified_new_prep:
        rc_s = str(vf["row_count"]) if vf["row_count"] is not None else "-"
        md_lines.append(
            f"| `{vf['key']}` | `{vf['path']}` | {vf['size_mb']:.2f} | {rc_s} | `{vf['sha256'][:12]}` |"
        )
    _write_text_atomic(report_md, "\n".join(md_lines) + "\n")

    summary = {
        "stage": "P6_FINAL_READINESS_AUDIT",
        "status": "PASS",
        "completed_at": _utc_now(),
        "elapsed_sec": round(time.monotonic() - t0, 2),
        "verified_new_prep_artifacts_count": len(verified_new_prep),
        "new_prep_only_upload_mb": g4_manifest["new_prep_only_upload_mb"],
        "existing_readonly_corpora_mb": g4_manifest["existing_readonly_corpora_mb"],
        "deep_audit_status": deep_audit["overall_status"],
        "deep_audit_round": deep_audit["round_id"],
        "report_md": str(report_md),
        "g4_manifest": str(g4_manifest_path),
    }
    write_json_atomic(done_stamp, summary)
    print(f"[P6 DONE] {json.dumps(summary, ensure_ascii=False)}", flush=True)
    return summary


def _parse_stage_tokens(raw_stages: List[str]) -> Set[str]:
    tokens: List[str] = []
    for entry in raw_stages:
        for part in entry.split(","):
            p = part.strip().upper()
            if p:
                tokens.append(p)
    if not tokens:
        raise ValueError("Empty --stages argument.")
    invalid = [t for t in tokens if t not in ALL_STAGES]
    if invalid:
        raise ValueError(f"Invalid stage(s): {invalid}; valid stages are {list(ALL_STAGES)}")
    return set(tokens)


def main(argv: List[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description="Run v6.10 DAG-aware Phase 0 pre-training data preparation pipeline (P1-P6).")
    parser.add_argument("--stages", nargs="+", default=list(ALL_STAGES))
    parser.add_argument("--force", action="store_true", help="Re-run requested stages and invalidate downstream stages.")
    args = parser.parse_args(argv)

    wanted = _parse_stage_tokens(args.stages)

    PREP_DIR.mkdir(parents=True, exist_ok=True)
    lock_path = PREP_DIR / ".prep_runner.lock"
    lock_fh = lock_path.open("a+", encoding="utf-8")
    try:
        fcntl.flock(lock_fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        print("[PREP] Another prep runner instance currently holds .prep_runner.lock; exiting with code 2.", flush=True)
        sys.exit(2)

    stage_results: Dict[str, Any] = {}
    for st_code, fname in STAGE_DONE_FILES.items():
        if args.force and st_code in wanted:
            continue
        sp = PREP_DIR / fname
        if sp.is_file():
            stage_results[st_code] = json.loads(sp.read_text(encoding="utf-8"))

    try:
        for st_code in ALL_STAGES:
            if st_code not in wanted:
                continue
            need_run = args.force or _is_stage_stale(st_code, stage_results)
            if not need_run:
                print(f"[PREP SKIP] {st_code} up-to-date.", flush=True)
                continue
            # Also ensure upstream dependency exists (run if stale/missing)
            for dep in STAGE_DEPS[st_code]:
                if _is_stage_stale(dep, stage_results):
                    raise RuntimeError(
                        f"Cannot run {st_code}: upstream dependency {dep} is missing or stale. Include {dep} in --stages."
                    )
            _update_live_status(PREP_DIR, f"{st_code}_RUNNING", stage_results)
            if st_code == "P1":
                stage_results["P1"] = run_stage_p1_book_split_index(force=need_run)
            elif st_code == "P2":
                stage_results["P2"] = run_stage_p2_vocab_and_normalizer_audit(force=need_run)
            elif st_code == "P3":
                stage_results["P3"] = run_stage_p3_mine_raw_pirate_noise(force=need_run)
            elif st_code == "P4":
                stage_results["P4"] = run_stage_p4_build_proofread_datasets(force=need_run)
            elif st_code == "P5":
                stage_results["P5"] = run_stage_p5_dom_transcoder_prep(force=need_run)
            elif st_code == "P6":
                stage_results["P6"] = run_stage_p6_final_readiness_audit()

        all_done = all(not _is_stage_stale(k, stage_results) for k in ALL_STAGES)
        _update_live_status(
            PREP_DIR,
            "ALL_COMPLETE" if all_done else "PARTIAL_COMPLETE",
            stage_results,
            all_complete=all_done,
        )
    except BaseException as exc:
        _update_live_status(PREP_DIR, "FAILED", stage_results, all_complete=False, error=repr(exc))
        raise
    finally:
        lock_fh.close()


if __name__ == "__main__":
    main()
