#!/usr/bin/env python3
"""Bootstrap external public CSC datasets (via HuggingFace Hub) and real novel HTML pages
from local `book-sources.json` for Stage 3A DOM Rule Induction & Golden Benchmarking.
"""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor, as_completed
import json
import os
from pathlib import Path
import re
import ssl
import time
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import urljoin, urlparse
import urllib.request

import certifi

os.environ["SSL_CERT_FILE"] = certifi.where()
os.environ["REQUESTS_CA_BUNDLE"] = certifi.where()

from bs4 import BeautifulSoup
from huggingface_hub import HfApi, hf_hub_download

REPO_ROOT = Path(__file__).resolve().parents[2]
PREP_DIR = REPO_ROOT / "ml/data_cache_prep"
CSC_DIR = PREP_DIR / "public_csc"
DOM_GOLDEN_DIR = PREP_DIR / "dom_stage3a_golden"
BOOK_SOURCES_JSON = REPO_ROOT / "app/src/main/assets/source-engine/book-sources.json"


def _http_get_bytes(url: str, timeout: float = 10.0) -> Tuple[int, bytes, str]:
    ctx = ssl.create_default_context(cafile=certifi.where())
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": (
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
                "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
            ),
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.5",
        },
    )
    with urllib.request.urlopen(req, timeout=timeout, context=ctx) as resp:
        raw = resp.read(1_500_000)
        final_url = resp.geturl()
        code = getattr(resp, "status", 200)
        return code, raw, final_url


def _decode_html(raw: bytes) -> str:
    for enc in ("utf-8", "gb18030", "gbk", "big5"):
        try:
            txt = raw.decode(enc)
            if sum(1 for c in txt if "\u4e00" <= c <= "\u9fff") >= 10:
                return txt
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", errors="replace")


def fetch_public_csc_datasets() -> Dict[str, Any]:
    CSC_DIR.mkdir(parents=True, exist_ok=True)
    api = HfApi()
    downloaded: List[str] = []

    # 1. SIGHAN 13/14/15 via shibing624/CSC
    try:
        files = api.list_repo_files("shibing624/CSC", repo_type="dataset")
        for fn in files:
            if fn.endswith((".json", ".jsonl", ".txt", ".tsv")) and ("dev" in fn or "test" in fn):
                p = hf_hub_download(
                    "shibing624/CSC",
                    filename=fn,
                    repo_type="dataset",
                    local_dir=str(CSC_DIR / "sighan"),
                )
                downloaded.append(str(Path(p).relative_to(CSC_DIR)))
                print(f"[CSC] Downloaded shibing624/CSC/{fn}", flush=True)
    except Exception as exc:
        print(f"[CSC WARN] shibing624/CSC failed: {exc}", flush=True)

    # 2. ECSpell & SIGHAN via Weaxs/csc
    try:
        files = api.list_repo_files("Weaxs/csc", repo_type="dataset")
        for fn in files:
            if fn.startswith("ECSpell/") and not fn.endswith("/"):
                p = hf_hub_download(
                    "Weaxs/csc",
                    filename=fn,
                    repo_type="dataset",
                    local_dir=str(CSC_DIR / "weaxs"),
                )
                downloaded.append(str(Path(p).relative_to(CSC_DIR)))
                print(f"[CSC] Downloaded Weaxs/csc/{fn}", flush=True)
    except Exception as exc:
        print(f"[CSC WARN] Weaxs/csc failed: {exc}", flush=True)

    # 3. CSCD-NS & evaluation benchmarks via Macropodus / HuggingFace Hub search
    for repo_id, rtype in (
        ("Macropodus/macbert4mdcspell_v1", "model"),
        ("Macropodus/macbert4mdcspell_v2", "model"),
    ):
        try:
            files = api.list_repo_files(repo_id, repo_type=rtype)
            for fn in files:
                low = fn.lower()
                if any(k in low for k in ("cscd", "ecspell", "sighan", "lemon")) and low.endswith((".json", ".jsonl", ".tsv", ".txt")):
                    p = hf_hub_download(
                        repo_id,
                        filename=fn,
                        repo_type=rtype,
                        local_dir=str(CSC_DIR / repo_id.replace("/", "_")),
                    )
                    downloaded.append(str(Path(p).relative_to(CSC_DIR)))
                    print(f"[CSC] Downloaded {repo_id}/{fn}", flush=True)
        except Exception:
            continue

    # Search HF datasets for cscd-ns if not yet matched
    if not any("cscd" in d.lower() for d in downloaded):
        try:
            for ds_info in api.list_datasets(search="cscd", limit=10):
                rid = ds_info.id
                files = api.list_repo_files(rid, repo_type="dataset")
                for fn in files:
                    if fn.endswith((".json", ".jsonl", ".tsv", ".txt", ".parquet")) and "readme" not in fn.lower():
                        p = hf_hub_download(
                            rid,
                            filename=fn,
                            repo_type="dataset",
                            local_dir=str(CSC_DIR / rid.replace("/", "_")),
                        )
                        downloaded.append(str(Path(p).relative_to(CSC_DIR)))
                        print(f"[CSC] Downloaded {rid}/{fn}", flush=True)
                if any("cscd" in d.lower() for d in downloaded):
                    break
        except Exception as exc:
            print(f"[CSC INFO] HF dataset search cscd: {exc}", flush=True)

    return {"downloaded_files": downloaded}


def _normalize_source_base_url(raw_url: str) -> str:
    cleaned = re.split(r"[#\s已未]", (raw_url or "").strip())[0].rstrip("/")
    if not cleaned:
        return ""
    if "://" not in cleaned:
        cleaned = "https:" + "//" + cleaned
    return cleaned


def _crawl_single_novel_site(entry: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    """Fetch a real multi-page chain (home -> book/TOC -> 2-3 chapters) from one live novel site."""
    grp = str(entry.get("bookSourceGroup") or "")
    name = str(entry.get("bookSourceName") or "")
    if "18+" in grp or "🔞" in grp or "🔞" in name:
        return None
    base_url = _normalize_source_base_url(str(entry.get("bookSourceUrl") or ""))
    if not base_url:
        return None

    try:
        code, raw_home, home_url = _http_get_bytes(base_url, timeout=7.5)
        if code != 200 or len(raw_home) < 1500:
            return None
        home_html = _decode_html(raw_home)
        if sum(1 for c in home_html if "\u4e00" <= c <= "\u9fff") < 60:
            return None
        low_h = home_html.lower()
        if "just a moment..." in low_h or ("cf-browser-verification" in low_h and len(home_html) < 8000):
            return None

        soup_home = BeautifulSoup(home_html, "lxml")
        host = urlparse(home_url).hostname or ""
        if not host:
            return None

        book_links: List[str] = []
        for a in soup_home.find_all("a", href=True):
            href = a["href"].strip()
            txt = a.get_text(strip=True)
            if not href or href.startswith(("javascript:", "#", "mailto:")):
                continue
            full_u = urljoin(home_url, href)
            if (urlparse(full_u).hostname or "") != host:
                continue
            path_u = urlparse(full_u).path
            if re.search(r"/(?:book|shu|xs|novel|info|html|biquge|du|read|dir|mu|index)[/_-]?\d+", path_u, re.I) or (
                2 <= len(txt) <= 16 and re.search(r"/\d+/?$", path_u)
            ):
                if not re.search(r"/\d+/\d+(?:_\d+)?\.html?$", path_u):
                    if full_u not in book_links:
                        book_links.append(full_u)
            if len(book_links) >= 5:
                break

        if not book_links:
            return None

        toc_html = ""
        toc_url = ""
        chapter_links: List[Tuple[str, str]] = []

        for b_url in book_links[:3]:
            try:
                c_b, raw_b, final_b = _http_get_bytes(b_url, timeout=7.5)
                if c_b != 200 or len(raw_b) < 1500:
                    continue
                b_html = _decode_html(raw_b)
                soup_b = BeautifulSoup(b_html, "lxml")
                cand_chs: List[Tuple[str, str]] = []
                for a in soup_b.find_all("a", href=True):
                    t_a = a.get_text(strip=True)
                    u_a = urljoin(final_b, a["href"].strip())
                    if (urlparse(u_a).hostname or "") != host:
                        continue
                    if re.search(r"(?:第\s*[零〇一二两三四五六七八九十百千万\d]+\s*[章节回]|^\d{1,4}[\.、\s]\S+)", t_a):
                        if u_a not in [x[1] for x in cand_chs]:
                            cand_chs.append((t_a, u_a))
                if len(cand_chs) >= 8:
                    toc_html = b_html
                    toc_url = final_b
                    start_i = 6 if len(cand_chs) >= 12 else 0
                    chapter_links = cand_chs[start_i : start_i + 4]
                    break
            except Exception:
                continue

        if not toc_html or len(chapter_links) < 2:
            return None

        chapters_fetched: List[Dict[str, Any]] = []
        for ch_title, ch_url in chapter_links[:3]:
            try:
                c_c, raw_c, final_c = _http_get_bytes(ch_url, timeout=7.5)
                if c_c != 200 or len(raw_c) < 1200:
                    continue
                ch_html = _decode_html(raw_c)
                if sum(1 for c in ch_html if "\u4e00" <= c <= "\u9fff") < 200:
                    continue
                chapters_fetched.append({"title_hint": ch_title, "url": final_c, "html": ch_html})
                if len(chapters_fetched) == 1:
                    soup_c = BeautifulSoup(ch_html, "lxml")
                    for a in soup_c.find_all("a", href=True):
                        at = a.get_text(strip=True)
                        if at in ("下一页", "下一頁", "下页", "下一页(1/2)", "第2页") or "下一页" in at:
                            sub_u = urljoin(final_c, a["href"].strip())
                            if sub_u != final_c and re.search(r"(?:_2|-2|/2|\?page=2)", sub_u):
                                c_s, raw_s, final_s = _http_get_bytes(sub_u, timeout=7.5)
                                if c_s == 200 and len(raw_s) > 1000:
                                    chapters_fetched.append(
                                        {
                                            "title_hint": ch_title + " (page 2)",
                                            "url": final_s,
                                            "html": _decode_html(raw_s),
                                            "is_subpage": True,
                                        }
                                    )
                                break
            except Exception:
                continue

        if len(chapters_fetched) < 2:
            return None

        return {
            "domain": host,
            "source_name": name,
            "home_url": home_url,
            "home_html": home_html,
            "toc_url": toc_url,
            "toc_html": toc_html,
            "chapters": chapters_fetched,
        }
    except Exception:
        return None


def crawl_real_golden_dom_sites(target_sites: int = 28) -> Dict[str, Any]:
    raw_dir = DOM_GOLDEN_DIR / "raw_html"
    raw_dir.mkdir(parents=True, exist_ok=True)
    sources = json.loads(BOOK_SOURCES_JSON.read_text(encoding="utf-8"))

    seen_hosts: set[str] = set()
    unique_sources: List[Dict[str, Any]] = []
    for s in sources:
        u = _normalize_source_base_url(str(s.get("bookSourceUrl") or ""))
        if not u:
            continue
        h = (urlparse(u).hostname or "").lower()
        if h and "." in h and h not in seen_hosts:
            seen_hosts.add(h)
            unique_sources.append(s)

    print(f"[DOM-3A] Probing {len(unique_sources)} unique real novel domains (target={target_sites} full chains)...", flush=True)
    collected: List[Dict[str, Any]] = []
    with ThreadPoolExecutor(max_workers=16) as pool:
        futs = [pool.submit(_crawl_single_novel_site, s) for s in unique_sources]
        for fut in as_completed(futs):
            res = fut.result()
            if res is not None and len(collected) < target_sites:
                site_idx = len(collected)
                slug = re.sub(r"[^a-z0-9.\-]", "_", res["domain"])
                site_dir = raw_dir / f"{site_idx:02d}_{slug}"
                site_dir.mkdir(parents=True, exist_ok=True)
                (site_dir / "home.html").write_text(res["home_html"], encoding="utf-8")
                (site_dir / "toc.html").write_text(res["toc_html"], encoding="utf-8")
                ch_meta = []
                for ci, ch in enumerate(res["chapters"]):
                    fn = f"chapter_{ci + 1}{'_sub2' if ch.get('is_subpage') else ''}.html"
                    (site_dir / fn).write_text(ch["html"], encoding="utf-8")
                    ch_meta.append(
                        {
                            "file": fn,
                            "url": ch["url"],
                            "title_hint": ch["title_hint"],
                            "is_subpage": bool(ch.get("is_subpage")),
                            "chars": len(ch["html"]),
                        }
                    )
                collected.append(
                    {
                        "site_id": f"{site_idx:02d}_{slug}",
                        "domain": res["domain"],
                        "source_name": res["source_name"],
                        "home_url": res["home_url"],
                        "toc_url": res["toc_url"],
                        "chapters": ch_meta,
                    }
                )
                print(
                    f"  [DOM-3A {len(collected):02d}] Captured real site {res['domain']} "
                    f"(chapters={len(ch_meta)}, subpage={any(c['is_subpage'] for c in ch_meta)})",
                    flush=True,
                )

    manifest_path = DOM_GOLDEN_DIR / "golden_real_sites_manifest.json"
    manifest_path.write_text(
        json.dumps(
            {
                "generated_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                "sites_captured": len(collected),
                "sites": collected,
            },
            ensure_ascii=False,
            indent=2,
        ),
        encoding="utf-8",
    )
    print(f"[DOM-3A DONE] Captured {len(collected)} real multi-page novel sites -> {manifest_path}", flush=True)
    return {"sites_captured": len(collected), "manifest": str(manifest_path)}


if __name__ == "__main__":
    t0 = time.monotonic()
    csc_res = fetch_public_csc_datasets()
    dom_res = crawl_real_golden_dom_sites(target_sites=28)
    print(
        json.dumps(
            {
                "elapsed_sec": round(time.monotonic() - t0, 2),
                "csc_files": len(csc_res["downloaded_files"]),
                "real_dom_sites": dom_res["sites_captured"],
            },
            ensure_ascii=False,
        ),
        flush=True,
    )
