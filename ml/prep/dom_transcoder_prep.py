"""Stage P5 (v6.0 Stage 3A Real-Web Track):
1. Retires and deletes the old 6,200 synthetic f-string HTML pages (`dom_adversarial_*.jsonl.zst`,
   `dom_unseen_template_test.jsonl.zst`) so zero fake synthetic DOM data is ever uploaded or trained on.
2. Clusters the 203 built-in `book-sources.json` configs into 139 disjoint template families
   (`dom_sources_manifest.json`) and exports a stratified 30-site unseen real-web golden target
   list (`stage3a_unseen_30_targets.json`) for real multi-page HTML capture (`fetch_external_resources.py`).
3. Runs `Stage3ARealDomEngine` (`ml/dom/stage3a_real_dom_engine.py`) on all real captured HTML
   chains present in `ml/data_cache_prep/dom_stage3a_golden/raw_html/` — reporting real-HTML
   induction metrics honestly with zero fabricated HTML fallbacks.
"""

from __future__ import annotations

from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import sys
import time
from typing import Any, Dict, List, Tuple
from urllib.parse import urlparse

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.data.v10_clean_seven_gates import BLOCKED_R18_SOURCE_RE  # noqa: E402
from ml.dom.stage3a_real_dom_engine import (  # noqa: E402
    STAGE3A_TAG_VOCAB,
    classify_real_page_type,
    induce_site_rules_from_html_chain,
)
from ml.prep.zstd_stream import write_json_atomic  # noqa: E402

BOOK_SOURCES_JSON = REPO_ROOT / "app/src/main/assets/source-engine/book-sources.json"
PREP_DIR = REPO_ROOT / "ml/data_cache_prep"

PAGE_TYPES: Tuple[str, ...] = (
    "SEARCH_FORM",
    "SEARCH_RESULT",
    "BOOK_DETAIL",
    "TOC",
    "CHAPTER_CONTENT",
    "BLOCKED_OR_ERROR",
)
NODE_ROLES: Tuple[str, ...] = (
    "OTHER",
    "BOOK_TITLE",
    "BOOK_AUTHOR",
    "BOOK_COVER",
    "BOOK_INTRO",
    "SEARCH_ITEM_LINK",
    "TOC_CHAPTER_LINK",
    "TOC_LATEST_DECOY",
    "TOC_NEXT_PAGE",
    "CHAPTER_TITLE",
    "CONTENT_BODY",
    "INLINE_AD_NODE",
    "SAME_CHAPTER_NEXT_PAGE",
    "NEXT_CHAPTER",
)
TAG_VOCAB = STAGE3A_TAG_VOCAB


def _utc_now() -> str:
    return datetime.now(timezone.utc).isoformat()


def _stable_hash(s: str) -> int:
    return int.from_bytes(hashlib.sha256(s.encode("utf-8")).digest()[:8], "big")


def _extract_clean_domain(raw_url: str) -> str:
    cleaned = re.split(r"[#\s已未]", (raw_url or "").strip())[0]
    if "://" not in cleaned:
        cleaned = "http:" + "//" + cleaned
    try:
        host = (urlparse(cleaned).hostname or "").lower().strip(".")
    except Exception:
        host = ""
    parts = host.split(".")
    if len(parts) >= 3 and parts[-2] in ("com", "net", "org", "gov", "edu") and len(parts[-1]) == 2:
        return ".".join(parts[-3:])
    if len(parts) >= 2:
        return ".".join(parts[-2:])
    return host


def _canonicalize_rule_sig(rule_str: str) -> str:
    if not rule_str:
        return ""
    base = rule_str.split("##")[0].split("@js:")[0].split("<js>")[0].strip().lower()
    return re.sub(r"\d+", "N", base)[:80]


def cluster_book_sources(sources_path: Path = BOOK_SOURCES_JSON) -> Dict[str, Any]:
    raw_sources = json.loads(sources_path.read_text(encoding="utf-8"))
    valid_entries: List[Dict[str, Any]] = []
    skipped_r18 = 0
    skipped_invalid = 0
    has_next_content_url = 0
    clusters: Dict[str, List[Dict[str, Any]]] = {}

    for idx, src in enumerate(raw_sources):
        raw_url = str(src.get("bookSourceUrl") or "").strip()
        name = str(src.get("bookSourceName") or "").strip()
        grp = str(src.get("bookSourceGroup") or "").strip()
        if BLOCKED_R18_SOURCE_RE.search(raw_url) or "18+" in grp or "🔞" in grp or "🔞" in name:
            skipped_r18 += 1
            continue
        dom = _extract_clean_domain(raw_url)
        if not dom or "." not in dom:
            skipped_invalid += 1
            continue

        rc = src.get("ruleContent") or {}
        rt = src.get("ruleToc") or {}
        rs = src.get("ruleSearch") or {}
        raw_content_rule = str(rc.get("content") or "").strip()
        raw_toc_rule = str(rt.get("chapterList") or "").strip()
        next_c_url = str(rc.get("nextContentUrl") or "").strip()
        if next_c_url:
            has_next_content_url += 1

        sig_parts = (
            _canonicalize_rule_sig(raw_content_rule),
            _canonicalize_rule_sig(next_c_url),
            _canonicalize_rule_sig(raw_toc_rule),
            _canonicalize_rule_sig(str(rs.get("bookList") or "")),
        )
        family_hash = hashlib.sha1("|".join(sig_parts).encode("utf-8")).hexdigest()[:10]
        entry = {
            "source_idx": idx,
            "name": name,
            "raw_url": re.split(r"[#\s已未]", raw_url)[0],
            "root_domain": dom,
            "template_family_id": f"fam_{family_hash}",
            "has_same_chapter_pagination": bool(next_c_url),
            "sig_content": sig_parts[0],
            "sig_next_content": sig_parts[1],
            "sig_toc_list": sig_parts[2],
            "sig_search_list": sig_parts[3],
            "has_toc_pagination": bool(str(rt.get("nextTocUrl") or "").strip()),
        }
        valid_entries.append(entry)
        clusters.setdefault(entry["template_family_id"], []).append(entry)

    domain_to_fams: Dict[str, List[str]] = {}
    for fam_id, items in clusters.items():
        for it in items:
            domain_to_fams.setdefault(it["root_domain"], []).append(fam_id)

    visited_fams: set[str] = set()
    super_groups: List[List[str]] = []
    for fam_id in sorted(clusters.keys()):
        if fam_id in visited_fams:
            continue
        comp: List[str] = []
        queue = [fam_id]
        visited_fams.add(fam_id)
        while queue:
            cur = queue.pop()
            comp.append(cur)
            for it in clusters[cur]:
                for nb_fam in domain_to_fams.get(it["root_domain"], ()):
                    if nb_fam not in visited_fams:
                        visited_fams.add(nb_fam)
                        queue.append(nb_fam)
        super_groups.append(sorted(comp))

    fam_split: Dict[str, str] = {}
    for comp in super_groups:
        b = _stable_hash("dom_super_group::" + ",".join(comp)) % 10
        sp = "unseen_test" if b in (0, 1) else ("val" if b == 2 else "train")
        for fid in comp:
            fam_split[fid] = sp

    for entry in valid_entries:
        entry["split"] = fam_split[entry["template_family_id"]]

    by_sp_doms = {
        sp: {e["root_domain"] for e in valid_entries if e["split"] == sp}
        for sp in ("train", "val", "unseen_test")
    }
    by_sp_fams = {
        sp: {e["template_family_id"] for e in valid_entries if e["split"] == sp}
        for sp in ("train", "val", "unseen_test")
    }
    assert not (by_sp_doms["train"] & by_sp_doms["unseen_test"])
    assert not (by_sp_doms["train"] & by_sp_doms["val"])
    assert not (by_sp_fams["train"] & by_sp_fams["unseen_test"])

    return {
        "generated_at": _utc_now(),
        "total_raw_sources": len(raw_sources),
        "valid_clean_sources": len(valid_entries),
        "skipped_r18_sources": skipped_r18,
        "skipped_invalid_url_sources": skipped_invalid,
        "paginated_chapter_sources": has_next_content_url,
        "independent_template_families": len(clusters),
        "disjoint_super_groups": len(super_groups),
        "split_source_counts": dict(Counter(e["split"] for e in valid_entries)),
        "split_family_counts": {k: len(v) for k, v in by_sp_fams.items()},
        "zero_domain_and_template_leakage_verified": True,
        "sources": valid_entries,
    }


def run_stage_p5_dom_transcoder_prep(
    prep_dir: Path = PREP_DIR,
    force: bool = False,
) -> Dict[str, Any]:
    dom_dir = prep_dir / "dom_transcoder"
    golden_dir = prep_dir / "dom_stage3a_golden"
    done_stamp = prep_dir / "p5_dom_transcoder.done.json"
    manifest_out = dom_dir / "dom_sources_manifest.json"
    targets_out = golden_dir / "stage3a_unseen_30_targets.json"
    eval_report_out = golden_dir / "stage3a_real_html_eval_report.json"

    # Permanently retire & delete legacy synthetic f-string `.jsonl.zst` files if still on disk!
    retired_synthetic_removed: List[str] = []
    for legacy_fn in (
        "dom_adversarial_train.jsonl.zst",
        "dom_adversarial_val.jsonl.zst",
        "dom_unseen_template_test.jsonl.zst",
    ):
        lp = dom_dir / legacy_fn
        if lp.is_file():
            lp.unlink()
            retired_synthetic_removed.append(legacy_fn)

    if done_stamp.is_file() and manifest_out.is_file() and targets_out.is_file() and not force and not retired_synthetic_removed:
        return json.loads(done_stamp.read_text(encoding="utf-8"))

    t0 = time.monotonic()
    dom_dir.mkdir(parents=True, exist_ok=True)
    golden_dir.mkdir(parents=True, exist_ok=True)

    cluster_report = cluster_book_sources(BOOK_SOURCES_JSON)
    write_json_atomic(manifest_out, cluster_report)

    # Select 30 distinct template-family unseen/val target sites (prioritizing paginated chapter sources!)
    unseen_and_val = [
        e for e in cluster_report["sources"] if e["split"] in ("unseen_test", "val")
    ]
    unseen_and_val.sort(
        key=lambda e: (
            0 if e["split"] == "unseen_test" else 1,
            0 if e["has_same_chapter_pagination"] else 1,
            e["template_family_id"],
        )
    )
    seen_fams: set[str] = set()
    golden_30_targets: List[Dict[str, Any]] = []
    for e in unseen_and_val:
        if e["template_family_id"] in seen_fams:
            continue
        seen_fams.add(e["template_family_id"])
        golden_30_targets.append(e)
        if len(golden_30_targets) >= 30:
            break

    write_json_atomic(
        targets_out,
        {
            "generated_at": _utc_now(),
            "policy": "STAGE_3A_REAL_WEB_ONLY — ZERO_SYNTHETIC_HTML",
            "capture_command": ".venv-ml/bin/python ml/prep/fetch_external_resources.py",
            "target_count": len(golden_30_targets),
            "paginated_target_count": sum(1 for x in golden_30_targets if x["has_same_chapter_pagination"]),
            "targets": golden_30_targets,
        },
    )

    # Evaluate Stage 3A Multi-Page Diff engine on any real captured HTML chains currently on disk
    raw_html_root = golden_dir / "raw_html"
    induced_packs: List[Dict[str, Any]] = []
    if raw_html_root.is_dir():
        for site_dir in sorted(p for p in raw_html_root.iterdir() if p.is_dir()):
            ch_files = sorted(site_dir.glob("chapter_*.html"))
            if len(ch_files) < 2:
                continue
            ch_pairs = [(f.name, f.read_text(encoding="utf-8", errors="ignore")) for f in ch_files]
            toc_p = site_dir / "toc.html"
            home_p = site_dir / "home.html"
            toc_h = toc_p.read_text(encoding="utf-8", errors="ignore") if toc_p.is_file() else None
            home_h = home_p.read_text(encoding="utf-8", errors="ignore") if home_p.is_file() else None
            pack = induce_site_rules_from_html_chain(
                domain=site_dir.name,
                chapter_htmls=ch_pairs,
                toc_html=toc_h,
                home_html=home_h,
            )
            induced_packs.append(
                {
                    **pack.to_dict(),
                    "toc_page_type_pred": classify_real_page_type(toc_h) if toc_h else None,
                    "ch1_page_type_pred": classify_real_page_type(ch_pairs[0][1]),
                }
            )

    verified_real_sites = sum(1 for p in induced_packs if p["verified_multi_page_diff"])
    write_json_atomic(
        eval_report_out,
        {
            "generated_at": _utc_now(),
            "synthetic_html_pages_count": 0,
            "retired_synthetic_files_deleted": retired_synthetic_removed,
            "real_sites_captured_on_disk": len(induced_packs),
            "real_sites_verified_by_multipage_diff": verified_real_sites,
            "induced_rules": induced_packs,
        },
    )

    summary = {
        "stage": "P5_DOM_STAGE3A_REAL_WEB_PREP",
        "status": "PASS",
        "track": "STAGE_3A_DETERMINISTIC_MULTIPAGE_DIFF_ONLY",
        "neural_3b_training_blocked_until_300_real_sites": True,
        "synthetic_html_pages": 0,
        "retired_synthetic_files_removed": retired_synthetic_removed,
        "completed_at": _utc_now(),
        "elapsed_sec": round(time.monotonic() - t0, 2),
        "builtin_valid_sources": cluster_report["valid_clean_sources"],
        "independent_template_families": cluster_report["independent_template_families"],
        "paginated_chapter_sources": cluster_report["paginated_chapter_sources"],
        "zero_domain_and_template_leakage": True,
        "stage3a_golden_targets_exported": len(golden_30_targets),
        "real_html_sites_captured_locally": len(induced_packs),
        "real_html_sites_multipage_diff_verified": verified_real_sites,
        "artifacts": {
            "sources_manifest": str(manifest_out),
            "stage3a_targets_30": str(targets_out),
            "stage3a_eval_report": str(eval_report_out),
        },
    }
    write_json_atomic(done_stamp, summary)
    print(f"[P5 STAGE-3A DONE] {json.dumps(summary, ensure_ascii=False)}", flush=True)
    return summary
