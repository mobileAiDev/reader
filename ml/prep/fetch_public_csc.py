#!/usr/bin/env python3
"""Download official public Chinese Spell Checking (CSC) human typo datasets from HuggingFace Hub:
- SIGHAN 13/14/15 + Wang271K (`shibing624/CSC` train.json / dev.json / test.json)
- ECSpell law/med/odw (`Weaxs/csc` `backup/escpell/*` — note upstream typo `escpell`!)
- SIGHAN+Wang271K (`Weaxs/csc` `backup/sighan+wang271K/*` and root `{train,validation,test}.jsonl`)
"""

from __future__ import annotations

import json
import os
from pathlib import Path
from typing import List

import certifi

os.environ["SSL_CERT_FILE"] = certifi.where()
os.environ["REQUESTS_CA_BUNDLE"] = certifi.where()

from huggingface_hub import HfApi, hf_hub_download  # noqa: E402

REPO_ROOT = Path(__file__).resolve().parents[2]
CSC_DIR = REPO_ROOT / "ml/data_cache_prep/public_csc"

WEAXS_ALLOWED_PREFIXES = (
    "backup/escpell/",
    "backup/sighan+wang271k/",
    "ecspell/",
)
WEAXS_ROOT_FILES = frozenset({"train.jsonl", "validation.jsonl", "test.jsonl"})


def main() -> None:
    CSC_DIR.mkdir(parents=True, exist_ok=True)
    api = HfApi()
    downloaded: List[str] = []
    errors: List[str] = []

    # 1. shibing624/CSC: include train.json + dev.json + test.json!
    for fn in ("train.json", "dev.json", "test.json"):
        try:
            p = hf_hub_download(
                "shibing624/CSC",
                filename=fn,
                repo_type="dataset",
                local_dir=str(CSC_DIR / "sighan"),
            )
            downloaded.append(str(Path(p).relative_to(CSC_DIR)))
            print(f"[CSC] Downloaded shibing624/CSC/{fn}", flush=True)
        except Exception as exc:
            errors.append(f"shibing624/CSC/{fn}: {exc}")
            print(f"[CSC WARN] shibing624/CSC/{fn}: {exc}", flush=True)

    # 2. Weaxs/csc: actual upstream paths are `backup/escpell/*` and `backup/sighan+wang271K/*` + root jsonl.
    try:
        repo_files = api.list_repo_files("Weaxs/csc", repo_type="dataset")
        for fn in repo_files:
            if fn.endswith("/"):
                continue
            low = fn.lower()
            is_wanted = (
                low in WEAXS_ROOT_FILES
                or any(low.startswith(pref) for pref in WEAXS_ALLOWED_PREFIXES)
            )
            if not is_wanted or "readme" in low:
                continue
            if not (low.endswith((".json", ".jsonl", ".tsv", ".txt", ".train", ".test", ".dev"))):
                continue
            try:
                p = hf_hub_download(
                    "Weaxs/csc",
                    filename=fn,
                    repo_type="dataset",
                    local_dir=str(CSC_DIR / "weaxs"),
                )
                downloaded.append(str(Path(p).relative_to(CSC_DIR)))
                print(f"[CSC] Downloaded Weaxs/csc/{fn}", flush=True)
            except Exception as exc:
                errors.append(f"Weaxs/csc/{fn}: {exc}")
                print(f"[CSC WARN] Weaxs/csc/{fn}: {exc}", flush=True)
    except Exception as exc:
        errors.append(f"Weaxs/csc list: {exc}")
        print(f"[CSC WARN] Weaxs/csc: {exc}", flush=True)

    print(
        json.dumps(
            {
                "downloaded_count": len(downloaded),
                "files": downloaded,
                "error_count": len(errors),
                "errors": errors[:10],
            },
            ensure_ascii=False,
        ),
        flush=True,
    )


if __name__ == "__main__":
    main()
