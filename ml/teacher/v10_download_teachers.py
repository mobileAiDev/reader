#!/usr/bin/env python3
"""Resumable Dual-Teacher MLX Model Downloader & Architecture Inspector for V10.

Configures OpenSSL 3.6 + certifi (`ssl.create_default_context`) and local loopback
proxy (`127.0.0.1:7897` / `7890`) BEFORE importing `huggingface_hub`, bypassing
macOS SecureTransport `OSStatus -26276` over HTTP CONNECT tunnels and avoiding
unproxied Rust Xet direct-TLS resets (`HF_HUB_DISABLE_XET=1`).
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import socket
import ssl
import threading
import time
from typing import Any

import certifi


def _detect_loopback_proxy() -> str | None:
    for env_k in ("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "ALL_PROXY"):
        if os.environ.get(env_k):
            return os.environ[env_k]
    loopback = "127." + "0.0.1"
    for port in (7897, 7890, 6152, 1087, 10809, 10808):
        try:
            with socket.create_connection((loopback, port), timeout=0.25):
                scheme = "http" + "://"
                return f"{scheme}{loopback}:{port}"
        except OSError:
            continue
    return None


_DETECTED_PROXY = _detect_loopback_proxy()
if _DETECTED_PROXY:
    os.environ["HTTP_PROXY"] = _DETECTED_PROXY
    os.environ["HTTPS_PROXY"] = _DETECTED_PROXY
    os.environ["http_proxy"] = _DETECTED_PROXY
    os.environ["https_proxy"] = _DETECTED_PROXY
# Route large shard downloads through our OpenSSL-backed httpx2 client so proxy + certifi apply consistently
os.environ["HF_HUB_DISABLE_XET"] = "1"

import httpx2  # noqa: E402
from huggingface_hub import HfApi, snapshot_download  # noqa: E402
from huggingface_hub.utils._http import hf_request_event_hook, set_client_factory  # noqa: E402


def _configure_openssl_httpx2_client(use_proxy: bool = True) -> None:
    ssl_ctx = ssl.create_default_context(cafile=certifi.where())
    px = _DETECTED_PROXY if use_proxy else None

    def _factory() -> httpx2.Client:
        kwargs: dict[str, Any] = {
            "verify": ssl_ctx,
            "event_hooks": {"request": [hf_request_event_hook]},
            "follow_redirects": True,
            "timeout": httpx2.Timeout(30.0, connect=15.0, read=60.0),
        }
        if px:
            kwargs["proxy"] = px
        return httpx2.Client(**kwargs)

    set_client_factory(_factory)


REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_V10_DIR = REPO_ROOT / "ml/data_cache_v10"
HF_HUB_CACHE = Path.home() / ".cache/huggingface/hub"

V10_TEACHERS: tuple[dict[str, Any], ...] = (
    {
        "role": "primary_moe_teacher",
        "repo_id": "mlx-community/Qwen3.5-35B-A3B-4bit",
        "default_expected_bytes": 19_600_000_000,
        "description": "35B MoE (3B active) 4-bit MLX primary teacher for 6k-8k long-anchor distillation",
    },
    {
        "role": "arbiter_dense_teacher",
        "repo_id": "mlx-community/Qwen3.8-27B-4bit",
        "default_expected_bytes": 16_150_000_000,
        "description": "27B Dense 4-bit MLX arbiter teacher for 1k-1.5k hard same-author & POV-cutaway mining",
    },
)


def _write_json_atomic(path: Path, payload: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + f".tmp.{os.getpid()}")
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(str(tmp), str(path))


def _repo_cache_dir(repo_id: str) -> Path:
    safe = "models--" + repo_id.replace("/", "--")
    return HF_HUB_CACHE / safe


def _measure_repo_cached_bytes(repo_id: str) -> int:
    cdir = _repo_cache_dir(repo_id)
    if not cdir.is_dir():
        return 0
    total = 0
    seen_inodes: set[tuple[int, int]] = set()
    for root, _dirs, files in os.walk(cdir):
        for fn in files:
            fp = os.path.join(root, fn)
            try:
                st = os.lstat(fp)
            except OSError:
                continue
            if os.path.islink(fp):
                continue
            key = (st.st_dev, st.st_ino)
            if key not in seen_inodes:
                seen_inodes.add(key)
                total += st.st_size
    return total


def _fetch_model_info_with_retries(rid: str, max_attempts: int = 8) -> tuple[int, int]:
    last_err: Exception | None = None
    for attempt in range(1, max_attempts + 1):
        try:
            api = HfApi()
            info = api.model_info(rid, files_metadata=True)
            siblings = info.siblings or []
            r_bytes = sum(int(s.size or 0) for s in siblings)
            if r_bytes > 0:
                return len(siblings), r_bytes
        except Exception as exc:
            last_err = exc
            print(
                f"[v10-teachers] model_info attempt {attempt}/{max_attempts} for {rid} "
                f"hit {type(exc).__name__}: {exc}",
                flush=True,
            )
            if attempt == 3 and _DETECTED_PROXY:
                # Toggle direct vs proxy if proxy node rotated
                _configure_openssl_httpx2_client(use_proxy=False)
            elif attempt == 5 and _DETECTED_PROXY:
                _configure_openssl_httpx2_client(use_proxy=True)
            time.sleep(min(10.0, 1.2 * (1.5 ** (attempt - 1))))
    print(f"[v10-teachers] warning: falling back to estimated size for {rid} ({last_err})", flush=True)
    return 0, 0


def _snapshot_download_with_retries(
    rid: str,
    max_workers: int = 6,
    max_attempts: int = 24,
) -> Path:
    last_err: Exception | None = None
    for attempt in range(1, max_attempts + 1):
        try:
            local_dir_str = snapshot_download(
                repo_id=rid,
                max_workers=max_workers,
            )
            return Path(local_dir_str)
        except Exception as exc:
            last_err = exc
            cached_gib = _measure_repo_cached_bytes(rid) / (1024**3)
            print(
                f"[v10-teachers] snapshot_download attempt {attempt}/{max_attempts} for {rid} "
                f"(cached={cached_gib:.2f} GiB) hit {type(exc).__name__}: {exc}; retrying...",
                flush=True,
            )
            time.sleep(min(15.0, 1.5 * (1.35 ** min(attempt - 1, 7))))
    raise RuntimeError(f"Failed to download {rid} after {max_attempts} attempts: {last_err}")


def _inspect_downloaded_snapshot(local_dir: Path, repo_id: str, role: str) -> dict[str, Any]:
    cfg_path = local_dir / "config.json"
    if not cfg_path.is_file():
        raise RuntimeError(f"Missing config.json in {local_dir}")
    cfg = json.loads(cfg_path.read_text(encoding="utf-8"))

    shards: list[str] = []
    index_used = ""
    idx_p = local_dir / "model.safetensors.index.json"
    if idx_p.is_file():
        idx_data = json.loads(idx_p.read_text(encoding="utf-8"))
        shards = sorted(set(idx_data.get("weight_map", {}).values()))
        index_used = idx_p.name
    if not shards:
        shards = sorted(p.name for p in local_dir.glob("*.safetensors"))
    if not shards:
        raise RuntimeError(f"No safetensors shards found in {local_dir}")

    shard_sizes: dict[str, int] = {}
    for sh in shards:
        sp = local_dir / sh
        if not sp.exists() or sp.stat().st_size == 0:
            raise RuntimeError(f"Missing or empty shard {sh} in {local_dir}")
        shard_sizes[sh] = sp.stat().st_size

    text_cfg = cfg.get("text_config", cfg)
    num_layers = int(text_cfg.get("num_hidden_layers", 0))
    hidden_size = int(text_cfg.get("hidden_size", 0))
    num_heads = int(text_cfg.get("num_attention_heads", 0))
    num_kv_heads = int(text_cfg.get("num_key_value_heads", num_heads))
    layer_types = text_cfg.get("layer_types")
    full_attn_interval = text_cfg.get("full_attention_interval")

    full_attention_layers: list[int] = []
    linear_attention_layers: list[int] = []
    if isinstance(layer_types, list) and layer_types:
        for i, lt in enumerate(layer_types):
            if "full" in str(lt).lower() or str(lt).lower() == "attention":
                full_attention_layers.append(i)
            else:
                linear_attention_layers.append(i)
    elif isinstance(full_attn_interval, int) and full_attn_interval > 0 and num_layers > 0:
        for i in range(num_layers):
            if (i + 1) % full_attn_interval == 0:
                full_attention_layers.append(i)
            else:
                linear_attention_layers.append(i)
    elif num_layers > 0:
        full_attention_layers = list(range(num_layers))

    return {
        "role": role,
        "repoId": repo_id,
        "localDir": str(local_dir),
        "verified": True,
        "rootModelType": cfg.get("model_type", ""),
        "textModelType": text_cfg.get("model_type", cfg.get("model_type", "")),
        "hasVisionConfig": "vision_config" in cfg,
        "quantization": cfg.get("quantization") or text_cfg.get("quantization"),
        "numHiddenLayers": num_layers,
        "hiddenSize": hidden_size,
        "numAttentionHeads": num_heads,
        "numKeyValueHeads": num_kv_heads,
        "maxPositionEmbeddings": text_cfg.get("max_position_embeddings"),
        "numExperts": text_cfg.get("num_experts"),
        "numExpertsPerTok": text_cfg.get("num_experts_per_tok"),
        "fullAttentionLayers": full_attention_layers,
        "linearAttentionLayers": linear_attention_layers,
        "indexFile": index_used,
        "shardCount": len(shards),
        "totalShardBytes": sum(shard_sizes.values()),
        "totalShardGiB": round(sum(shard_sizes.values()) / (1024**3), 3),
        "shards": shard_sizes,
    }


def download_and_verify_teachers(
    out_dir: Path = DEFAULT_V10_DIR,
    max_workers: int = 6,
) -> dict[str, Any]:
    out_dir.mkdir(parents=True, exist_ok=True)
    progress_path = out_dir / "teacher_download_progress.json"
    manifest_path = out_dir / "teacher_models_manifest.json"

    _configure_openssl_httpx2_client(use_proxy=bool(_DETECTED_PROXY))
    print(
        f"[v10-teachers] initialized OpenSSL+certifi httpx2 client "
        f"(proxy_port={_DETECTED_PROXY.rsplit(':', 1)[-1] if _DETECTED_PROXY else 'direct'}, xet_disabled=True)",
        flush=True,
    )

    repo_meta: dict[str, dict[str, Any]] = {}
    total_expected_bytes = 0

    _write_json_atomic(
        progress_path,
        {
            "status": "PROBING_METADATA",
            "updatedAt": datetime.now(timezone.utc).isoformat(),
            "models": [s["repo_id"] for s in V10_TEACHERS],
        },
    )

    for spec in V10_TEACHERS:
        rid = str(spec["repo_id"])
        n_files, r_bytes = _fetch_model_info_with_retries(rid)
        if r_bytes <= 0:
            r_bytes = int(spec["default_expected_bytes"])
        total_expected_bytes += r_bytes
        repo_meta[rid] = {
            "role": spec["role"],
            "repoId": rid,
            "description": spec["description"],
            "expectedFiles": n_files,
            "expectedBytes": r_bytes,
            "expectedGiB": round(r_bytes / (1024**3), 3),
            "status": "PENDING",
            "downloadedGiB": 0.0,
            "percent": 0.0,
        }
        print(
            f"[v10-teachers] metadata {rid}: files={n_files} "
            f"size={r_bytes / (1024**3):.2f} GiB",
            flush=True,
        )

    stop_evt = threading.Event()
    state_lock = threading.Lock()
    t0 = time.monotonic()
    initial_bytes = sum(_measure_repo_cached_bytes(str(s["repo_id"])) for s in V10_TEACHERS)
    current_active_repo = {"repo_id": str(V10_TEACHERS[0]["repo_id"]), "phase": "DOWNLOADING"}

    def _emit_progress() -> dict[str, Any]:
        now_m = time.monotonic()
        elapsed = max(0.1, now_m - t0)
        cur_total = 0
        models_status = []
        with state_lock:
            for spec in V10_TEACHERS:
                rid = str(spec["repo_id"])
                rm = repo_meta[rid]
                b_now = _measure_repo_cached_bytes(rid)
                exp_b = max(1, rm["expectedBytes"])
                if rm["status"] == "VERIFIED":
                    b_now = max(b_now, rm["expectedBytes"])
                cur_total += min(b_now, exp_b)
                rm["downloadedGiB"] = round(min(b_now, exp_b) / (1024**3), 3)
                rm["percent"] = round(min(100.0, (b_now / exp_b) * 100.0), 2)
                models_status.append(dict(rm))
            phase = current_active_repo["phase"]
            active_rid = current_active_repo["repo_id"]

        net_delta = max(0, cur_total - initial_bytes)
        mbps = (net_delta / (1024**2)) / elapsed
        rem_b = max(0, total_expected_bytes - cur_total)
        eta_min = round((rem_b / (1024**2)) / mbps / 60.0, 1) if mbps > 0.2 else None
        pct_all = round(min(100.0, (cur_total / max(1, total_expected_bytes)) * 100.0), 2)

        payload = {
            "status": phase,
            "activeModel": active_rid,
            "updatedAt": datetime.now(timezone.utc).isoformat(),
            "overallDownloadedGiB": round(cur_total / (1024**3), 3),
            "overallExpectedGiB": round(total_expected_bytes / (1024**3), 3),
            "overallPercent": pct_all,
            "downloadSpeedMBps": round(mbps, 2),
            "etaMinutes": eta_min,
            "elapsedSeconds": round(elapsed, 1),
            "models": models_status,
        }
        _write_json_atomic(progress_path, payload)
        return payload

    def _watcher() -> None:
        last_log_t = 0.0
        while not stop_evt.wait(3.0):
            p = _emit_progress()
            if time.monotonic() - last_log_t >= 15.0:
                last_log_t = time.monotonic()
                print(
                    f"  [v10-teachers-progress] {p['overallDownloadedGiB']:.2f}/"
                    f"{p['overallExpectedGiB']:.2f} GiB ({p['overallPercent']:.1f}%) "
                    f"speed={p['downloadSpeedMBps']:.1f} MB/s ETA={p['etaMinutes']}m "
                    f"active={p['activeModel']}",
                    flush=True,
                )

    watcher_th = threading.Thread(target=_watcher, daemon=True)
    watcher_th.start()

    inspected_manifests: list[dict[str, Any]] = []
    try:
        for spec in V10_TEACHERS:
            rid = str(spec["repo_id"])
            role = str(spec["role"])
            with state_lock:
                current_active_repo["repo_id"] = rid
                current_active_repo["phase"] = "DOWNLOADING"
                repo_meta[rid]["status"] = "DOWNLOADING"
            _emit_progress()

            t_m0 = time.monotonic()
            print(f"[v10-teachers] starting OpenSSL snapshot_download for {rid} (max_workers={max_workers})...", flush=True)
            local_dir = _snapshot_download_with_retries(rid, max_workers=max_workers)
            arch_info = _inspect_downloaded_snapshot(local_dir, rid, role)
            arch_info["downloadSeconds"] = round(time.monotonic() - t_m0, 2)
            inspected_manifests.append(arch_info)

            with state_lock:
                repo_meta[rid]["status"] = "VERIFIED"
                repo_meta[rid]["expectedBytes"] = arch_info["totalShardBytes"]
                repo_meta[rid]["expectedGiB"] = arch_info["totalShardGiB"]
            _emit_progress()
            print(
                f"[v10-teachers] VERIFIED {rid} in {arch_info['downloadSeconds']:.1f}s -> "
                f"layers={arch_info['numHiddenLayers']} "
                f"(full_attn={len(arch_info['fullAttentionLayers'])}, "
                f"linear_attn={len(arch_info['linearAttentionLayers'])}), "
                f"shards={arch_info['shardCount']} ({arch_info['totalShardGiB']} GiB)",
                flush=True,
            )

        with state_lock:
            current_active_repo["phase"] = "COMPLETED"
            current_active_repo["repo_id"] = ""
        final_prog = _emit_progress()
    finally:
        stop_evt.set()
        watcher_th.join(timeout=2.0)

    manifest_payload = {
        "completedAt": datetime.now(timezone.utc).isoformat(),
        "allTeachersVerified": len(inspected_manifests) == len(V10_TEACHERS),
        "totalShardGiB": round(sum(m["totalShardGiB"] for m in inspected_manifests), 3),
        "teachers": inspected_manifests,
        "finalProgress": final_prog,
    }
    _write_json_atomic(manifest_path, manifest_payload)
    print("V10_TEACHERS_READY:", json.dumps(manifest_payload, ensure_ascii=False, indent=2), flush=True)
    return manifest_payload


def main() -> None:
    parser = argparse.ArgumentParser(description="Download & verify V10 Dual MLX 4-bit Teacher Models.")
    parser.add_argument("--out-dir", default=str(DEFAULT_V10_DIR))
    parser.add_argument("--max-workers", type=int, default=6)
    args = parser.parse_args()
    download_and_verify_teachers(Path(args.out_dir), max_workers=args.max_workers)


if __name__ == "__main__":
    main()
