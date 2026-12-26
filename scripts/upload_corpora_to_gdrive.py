#!/usr/bin/env python3
"""Pack and upload local reader corpora to Google Drive (rclone) & keep a Downloads copy.

Preserves all local source files untouched. Deduplicates hardlinks (e.g.
clean_complete_1200.jsonl <-> clean_complete_books.jsonl), compresses files >= 1 MiB
with lossless zstd (-T0 -3 by default), verifies every output with `zstd -t` and
records source + archive SHA-256 digests in manifest.json / sha256sums.txt.

Default remote layout avoids colliding with existing Colab r1..r5 archives under
MyDrive/reader_v10_cloud/:
  <remote>:<dest-root>/corpora/raw_complete_v10/
  <remote>:<dest-root>/corpora/clean_complete_v10/
  <remote>:<dest-root>/corpora/v10_train_val/
  <remote>:<dest-root>/corpora/legacy_data_cache_v3/
  <remote>:<dest-root>/corpora/legacy_data_cache/
  <remote>:<dest-root>/corpora/local_backup_meta/

Usage examples:
  # 1. Inspect plan without touching disk or network
  python3 scripts/upload_corpora_to_gdrive.py --dry-run

  # 2. Pack into ~/Downloads/reader_v10_corpora (ready for Quark Cloud Drive & Drive)
  python3 scripts/upload_corpora_to_gdrive.py --pack-only

  # 3. Upload packed directory to Google Drive via rclone (resumable, verified)
  python3 scripts/upload_corpora_to_gdrive.py --upload-only

  # 4. Pack + upload in one go (also optionally include final V10 checkpoint)
  python3 scripts/upload_corpora_to_gdrive.py --include-checkpoint
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import time
from dataclasses import dataclass, asdict
from pathlib import Path
from typing import Dict, List, Optional, Tuple

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_STAGE_DIR = Path.home() / "Downloads" / "reader_v10_corpora"
DEFAULT_REMOTE = "gdrive"
DEFAULT_DEST_ROOT = "reader_v10_cloud"
COMPRESS_MIN_BYTES = 1024 * 1024  # 1 MiB; keep smaller manifests/reports plain readable
SKIP_NAMES = {".DS_Store"}
SKIP_SUFFIXES = {".pyc", ".tmp", ".part"}
SKIP_DIRS = {"__pycache__"}
ALL_GROUPS = ("v10_raw", "v10_clean", "v10_train_meta", "v3", "legacy")


@dataclass
class BackupItem:
    group: str
    src_rel: str            # relative to REPO_ROOT
    dest_subpath: str       # relative to <dest-root> AND <stage-dir>
    src_size: int
    src_mtime_ns: int
    compress: bool
    hardlink_aliases: List[str]
    src_sha256: Optional[str] = None
    out_size: Optional[int] = None
    out_sha256: Optional[str] = None
    packed_at: Optional[float] = None


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def human_bytes(n: int) -> str:
    units = ("B", "KiB", "MiB", "GiB", "TiB")
    v = float(n)
    for u in units:
        if v < 1024.0 or u == units[-1]:
            return f"{v:.2f} {u}"
        v /= 1024.0
    return f"{n} B"


def classify_v10_file(rel_name: str) -> Tuple[str, str]:
    if rel_name.startswith("raw_complete_"):
        return "v10_raw", f"corpora/raw_complete_v10/{rel_name}"
    if rel_name.startswith("clean_complete_"):
        return "v10_clean", f"corpora/clean_complete_v10/{rel_name}"
    return "v10_train_meta", f"corpora/v10_train_val/{rel_name}"


def should_skip(path: Path) -> bool:
    if any(part in SKIP_DIRS for part in path.parts):
        return True
    if path.name in SKIP_NAMES:
        return True
    if path.suffix in SKIP_SUFFIXES:
        return True
    return False


def discover_items(
    repo_root: Path,
    groups: Tuple[str, ...],
    skip_compress: bool,
    include_checkpoint: bool,
) -> List[BackupItem]:
    raw_entries: List[Tuple[str, Path, str]] = []

    v10_dir = repo_root / "ml" / "data_cache_v10"
    if v10_dir.is_dir():
        for p in sorted(v10_dir.rglob("*")):
            if not p.is_file() or should_skip(p.relative_to(v10_dir)):
                continue
            rel = p.relative_to(v10_dir).as_posix()
            grp, dest_base = classify_v10_file(rel)
            if grp in groups:
                raw_entries.append((grp, p, dest_base))

    if "v3" in groups:
        v3_dir = repo_root / "ml" / "data_cache_v3"
        if v3_dir.is_dir():
            for p in sorted(v3_dir.rglob("*")):
                if not p.is_file() or should_skip(p.relative_to(v3_dir)):
                    continue
                rel = p.relative_to(v3_dir).as_posix()
                raw_entries.append(("v3", p, f"corpora/legacy_data_cache_v3/{rel}"))

    if "legacy" in groups:
        leg_dir = repo_root / "ml" / "data_cache"
        if leg_dir.is_dir():
            for p in sorted(leg_dir.rglob("*")):
                if not p.is_file() or should_skip(p.relative_to(leg_dir)):
                    continue
                rel = p.relative_to(leg_dir).as_posix()
                raw_entries.append(("legacy", p, f"corpora/legacy_data_cache/{rel}"))

    if include_checkpoint:
        ckpt = repo_root / "ml" / "checkpoints" / "v10_student_stage2c" / "stage2_best.pt"
        if ckpt.is_file():
            raw_entries.append(
                ("checkpoint", ckpt, "checkpoints/v10_student_stage2c/stage2_best.pt")
            )

    # Deduplicate hardlinks deterministically (prefer clean_complete_1200.jsonl over alias).
    def sort_key(entry: Tuple[str, Path, str]) -> Tuple[int, str]:
        _, p, _ = entry
        preferred = 0 if p.name == "clean_complete_1200.jsonl" else 1
        return (preferred, p.relative_to(repo_root).as_posix())

    by_inode: Dict[Tuple[int, int], BackupItem] = {}
    items: List[BackupItem] = []
    for grp, p, dest_base in sorted(raw_entries, key=sort_key):
        st = p.stat()
        key = (st.st_dev, st.st_ino)
        src_rel = p.relative_to(repo_root).as_posix()
        if key in by_inode:
            by_inode[key].hardlink_aliases.append(src_rel)
            continue
        is_binary_ckpt = grp == "checkpoint" or p.suffix in {".pt", ".onnx", ".gz", ".zst", ".zip"}
        do_compress = (not skip_compress) and (not is_binary_ckpt) and (st.st_size >= COMPRESS_MIN_BYTES)
        dest_subpath = f"{dest_base}.zst" if do_compress else dest_base
        item = BackupItem(
            group=grp,
            src_rel=src_rel,
            dest_subpath=dest_subpath,
            src_size=st.st_size,
            src_mtime_ns=st.st_mtime_ns,
            compress=do_compress,
            hardlink_aliases=[],
        )
        by_inode[key] = item
        items.append(item)

    items.sort(key=lambda x: x.dest_subpath)
    return items


def load_manifest(manifest_path: Path) -> Dict[str, dict]:
    if not manifest_path.is_file():
        return {}
    try:
        data = json.loads(manifest_path.read_text(encoding="utf-8"))
        return {row["src_rel"]: row for row in data.get("items", []) if "src_rel" in row}
    except Exception:
        return {}


def write_meta_files(stage_dir: Path, items: List[BackupItem], dest_root: str) -> None:
    meta_dir = stage_dir / "corpora" / "local_backup_meta"
    meta_dir.mkdir(parents=True, exist_ok=True)

    manifest_path = meta_dir / "manifest.json"
    payload = {
        "schema_version": 1,
        "generated_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "repo_root": str(REPO_ROOT),
        "gdrive_dest_root": dest_root,
        "total_items": len(items),
        "total_src_bytes": sum(i.src_size for i in items),
        "total_out_bytes": sum((i.out_size or 0) for i in items),
        "items": [asdict(i) for i in items],
    }
    tmp_manifest = manifest_path.with_suffix(".json.tmp")
    tmp_manifest.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    tmp_manifest.replace(manifest_path)

    sha_path = meta_dir / "sha256sums.txt"
    lines = []
    for i in items:
        if i.out_sha256:
            lines.append(f"{i.out_sha256}  {i.dest_subpath}")
    sha_path.write_text("\n".join(lines) + ("\n" if lines else ""), encoding="utf-8")

    restore_sh = meta_dir / "restore.sh"
    restore_sh.write_text(
        """#!/usr/bin/env bash
set -euo pipefail
BACKUP_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TARGET_REPO="${1:-$(pwd)}"
MANIFEST="${BACKUP_ROOT}/corpora/local_backup_meta/manifest.json"

if [[ ! -f "${MANIFEST}" ]]; then
  echo "ERROR: manifest not found: ${MANIFEST}" >&2
  exit 1
fi
command -v zstd >/dev/null 2>&1 || { echo "ERROR: zstd is required (brew install zstd)" >&2; exit 1; }

python3 - "${BACKUP_ROOT}" "${TARGET_REPO}" "${MANIFEST}" <<'PYEOF'
import hashlib, json, os, shutil, subprocess, sys
from pathlib import Path

backup_root = Path(sys.argv[1])
target_repo = Path(sys.argv[2])
manifest = json.loads(Path(sys.argv[3]).read_text(encoding="utf-8"))

def sha256(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()

for row in manifest["items"]:
    packed = backup_root / row["dest_subpath"]
    dest = target_repo / row["src_rel"]
    dest.parent.mkdir(parents=True, exist_ok=True)
    if not packed.is_file():
        print(f"MISSING: {packed}", file=sys.stderr)
        sys.exit(1)
    if row["compress"]:
        tmp = dest.with_suffix(dest.suffix + ".tmp")
        subprocess.run(["zstd", "-d", "-f", "-T0", str(packed), "-o", str(tmp)], check=True)
        actual = sha256(tmp)
        if row.get("src_sha256") and actual != row["src_sha256"]:
            tmp.unlink(missing_ok=True)
            raise SystemExit(f"SHA256 mismatch after decompress: {dest}")
        tmp.replace(dest)
    else:
        shutil.copy2(packed, dest)
        actual = sha256(dest)
        if row.get("src_sha256") and actual != row["src_sha256"]:
            raise SystemExit(f"SHA256 mismatch after copy: {dest}")
    for alias in row.get("hardlink_aliases", []):
        alias_path = target_repo / alias
        alias_path.parent.mkdir(parents=True, exist_ok=True)
        if alias_path.exists() or alias_path.is_symlink():
            alias_path.unlink()
        os.link(dest, alias_path)
    print(f"RESTORED: {row['src_rel']}")
print("DONE: All corpora restored and SHA-256 verified.")
PYEOF
""",
        encoding="utf-8",
    )
    restore_sh.chmod(0o755)

    readme = meta_dir / "RESTORE.md"
    readme.write_text(
        f"""# reader_v10_corpora 备份说明

- 生成时间：{payload['generated_at']}
- 对应 Google Drive 路径：`MyDrive/{dest_root}/corpora/`
- 文件数：{payload['total_items']}
- 原始总大小：{human_bytes(payload['total_src_bytes'])}
- 备份总大小：{human_bytes(payload['total_out_bytes'])}

## 校验备份完整性

```bash
cd <备份根目录>
shasum -a 256 -c corpora/local_backup_meta/sha256sums.txt
```

## 一键还原到项目目录

```bash
bash corpora/local_backup_meta/restore.sh /path/to/reader
```

- 自动用 `zstd -d -T0` 解压全部 `.zst` 文件，校验原始 `src_sha256`
- 自动恢复 `clean_complete_1200.jsonl` 与 `clean_complete_books.jsonl` 硬链接
""",
        encoding="utf-8",
    )


def pack_items(
    repo_root: Path,
    stage_dir: Path,
    items: List[BackupItem],
    zstd_level: int,
    dest_root: str,
) -> None:
    if any(i.compress for i in items) and shutil.which("zstd") is None:
        raise SystemExit("ERROR: 未找到 zstd，请先运行 `brew install zstd` 或加 `--skip-compress`。")

    meta_dir = stage_dir / "corpora" / "local_backup_meta"
    prev_map = load_manifest(meta_dir / "manifest.json")
    stage_dir.mkdir(parents=True, exist_ok=True)

    total_src = sum(i.src_size for i in items)
    done_src = 0
    t_all = time.time()

    for idx, item in enumerate(items, 1):
        src = repo_root / item.src_rel
        dst = stage_dir / item.dest_subpath
        dst.parent.mkdir(parents=True, exist_ok=True)

        prev = prev_map.get(item.src_rel)
        if (
            prev
            and prev.get("dest_subpath") == item.dest_subpath
            and prev.get("src_size") == item.src_size
            and prev.get("src_mtime_ns") == item.src_mtime_ns
            and prev.get("out_sha256")
            and dst.is_file()
            and dst.stat().st_size == prev.get("out_size")
        ):
            item.src_sha256 = prev.get("src_sha256")
            item.out_size = prev.get("out_size")
            item.out_sha256 = prev.get("out_sha256")
            item.packed_at = prev.get("packed_at")
            done_src += item.src_size
            print(f"[{idx}/{len(items)}] SKIP (already packed): {item.dest_subpath} ({human_bytes(item.out_size or 0)})", flush=True)
            continue

        t0 = time.time()
        print(f"[{idx}/{len(items)}] PACK: {item.src_rel} ({human_bytes(item.src_size)}) -> {item.dest_subpath}", flush=True)
        src_sha = sha256_file(src)
        tmp = dst.with_name(dst.name + ".tmp")
        if tmp.exists():
            tmp.unlink()

        if item.compress:
            subprocess.run(
                ["zstd", f"-{zstd_level}", "-T0", "-q", "-f", str(src), "-o", str(tmp)],
                check=True,
            )
            subprocess.run(["zstd", "-t", "-q", str(tmp)], check=True)
        else:
            shutil.copy2(src, tmp)

        out_size = tmp.stat().st_size
        out_sha = sha256_file(tmp)
        tmp.replace(dst)

        item.src_sha256 = src_sha
        item.out_size = out_size
        item.out_sha256 = out_sha
        item.packed_at = time.time()
        done_src += item.src_size
        ratio = (out_size / item.src_size * 100.0) if item.src_size > 0 else 100.0
        print(
            f"    OK in {time.time()-t0:.1f}s | {human_bytes(out_size)} ({ratio:.1f}%) | "
            f"progress {done_src/max(1,total_src)*100:.1f}%",
            flush=True,
        )
        # Checkpoint manifest after each file so interruptions resume cleanly.
        write_meta_files(stage_dir, items, dest_root)

    write_meta_files(stage_dir, items, dest_root)
    print(
        f"\nPACK DONE in {time.time()-t_all:.1f}s: {stage_dir}\n"
        f"  Source total: {human_bytes(total_src)}\n"
        f"  Packed total: {human_bytes(sum((i.out_size or 0) for i in items))}",
        flush=True,
    )


def ensure_rclone_ready(remote: str) -> None:
    if shutil.which("rclone") is None:
        print(
            "ERROR: 本机尚未安装 rclone，无法直接上传到 Google Drive。\n"
            "先完成一次安装与授权（只需做一次）：\n"
            "  1) brew install rclone\n"
            "  2) rclone config   # 新建 remote，名称填 `" + remote + "`，类型选 `drive`\n"
            "  3) rclone lsd " + remote + ":reader_v10_cloud   # 确认看到已有目录\n"
            "然后再执行：\n"
            "  python3 scripts/upload_corpora_to_gdrive.py --upload-only\n"
            "（如果只需本地副本给夸克网盘，直接用 `--pack-only` 即可。）",
            file=sys.stderr,
        )
        raise SystemExit(2)

    proc = subprocess.run(
        ["rclone", "listremotes"],
        check=True,
        capture_output=True,
        text=True,
    )
    remotes = {line.strip().rstrip(":") for line in proc.stdout.splitlines() if line.strip()}
    if remote not in remotes:
        print(
            f"ERROR: rclone 中未找到名为 `{remote}` 的 remote（当前仅有: {sorted(remotes)}）。\n"
            f"请运行 `rclone config` 添加 Google Drive remote，或通过 `--remote <名称>` 指定。",
            file=sys.stderr,
        )
        raise SystemExit(2)


def upload_to_gdrive(
    stage_dir: Path,
    remote: str,
    dest_root: str,
    bwlimit: Optional[str],
    transfers: int,
    max_retries: int,
    dry_run: bool,
) -> None:
    if not stage_dir.is_dir():
        raise SystemExit(f"ERROR: 打包目录不存在：{stage_dir}（先运行 `--pack-only` 或去掉 `--upload-only`）")
    ensure_rclone_ready(remote)

    target = f"{remote}:{dest_root.strip('/')}/corpora"
    local_corpora = stage_dir / "corpora"
    local_ckpt = stage_dir / "checkpoints"

    def run_rclone_copy(src_dir: Path, dst_remote: str) -> None:
        cmd = [
            "rclone",
            "copy",
            str(src_dir),
            dst_remote,
            "--drive-chunk-size", "64M",
            "--transfers", str(transfers),
            "--checkers", "4",
            "--retries", str(max_retries),
            "--retries-sleep", "5s",
            "--low-level-retries", "10",
            "--progress",
            "--stats", "15s",
        ]
        if bwlimit:
            cmd += ["--bwlimit", bwlimit]
        if dry_run:
            cmd += ["--dry-run"]
        print(f"Running: {' '.join(cmd)}", flush=True)
        subprocess.run(cmd, check=True)

    if local_corpora.is_dir():
        run_rclone_copy(local_corpora, target)
    if local_ckpt.is_dir():
        run_rclone_copy(local_ckpt, f"{remote}:{dest_root.strip('/')}/checkpoints")

    if not dry_run:
        print("\nVerifying remote files (rclone check --one-way --size-only)...", flush=True)
        if local_corpora.is_dir():
            subprocess.run(
                ["rclone", "check", "--one-way", "--size-only", str(local_corpora), target],
                check=True,
            )
        if local_ckpt.is_dir():
            subprocess.run(
                ["rclone", "check", "--one-way", "--size-only", str(local_ckpt), f"{remote}:{dest_root.strip('/')}/checkpoints"],
                check=True,
            )
        print(f"\nUPLOAD VERIFIED: {target}", flush=True)


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser(description="Pack & upload reader corpora to Google Drive and ~/Downloads.")
    p.add_argument("--repo-root", type=Path, default=REPO_ROOT)
    p.add_argument("--stage-dir", type=Path, default=DEFAULT_STAGE_DIR, help="Local copy dir (for Quark Cloud Drive & staging).")
    p.add_argument("--remote", default=DEFAULT_REMOTE, help="rclone remote name for Google Drive.")
    p.add_argument("--dest-root", default=DEFAULT_DEST_ROOT, help="Folder under Google Drive root.")
    p.add_argument("--groups", default=",".join(ALL_GROUPS), help=f"Comma-separated groups from: {','.join(ALL_GROUPS)}")
    p.add_argument("--zstd-level", type=int, default=3, help="zstd compression level (1-19, default 3).")
    p.add_argument("--skip-compress", action="store_true", help="Copy raw files instead of .zst.")
    p.add_argument("--include-checkpoint", action="store_true", help="Also include final V10 stage2c stage2_best.pt (376 MiB).")
    p.add_argument("--pack-only", action="store_true", help="Only pack/copy into --stage-dir without uploading.")
    p.add_argument("--upload-only", action="store_true", help="Only upload existing --stage-dir to Google Drive.")
    p.add_argument("--dry-run", action="store_true", help="Print plan without modifying disk or uploading.")
    p.add_argument("--bwlimit", default=None, help="Optional rclone --bwlimit, e.g. 20M.")
    p.add_argument("--transfers", type=int, default=2, help="rclone parallel uploads (default 2).")
    p.add_argument("--max-retries", type=int, default=5, help="rclone retries per file.")
    return p.parse_args()


def main() -> None:
    args = parse_args()
    if args.pack_only and args.upload_only:
        raise SystemExit("ERROR: --pack-only and --upload-only are mutually exclusive.")

    groups = tuple(g.strip() for g in args.groups.split(",") if g.strip())
    unknown = [g for g in groups if g not in ALL_GROUPS]
    if unknown:
        raise SystemExit(f"ERROR: unknown groups {unknown}; valid: {ALL_GROUPS}")

    if args.upload_only:
        upload_to_gdrive(
            args.stage_dir, args.remote, args.dest_root,
            args.bwlimit, args.transfers, args.max_retries, args.dry_run,
        )
        return

    items = discover_items(
        args.repo_root.resolve(),
        groups,
        skip_compress=args.skip_compress,
        include_checkpoint=args.include_checkpoint,
    )
    total_src = sum(i.src_size for i in items)
    by_grp: Dict[str, Tuple[int, int]] = {}
    for i in items:
        c, b = by_grp.get(i.group, (0, 0))
        by_grp[i.group] = (c + 1, b + i.src_size)

    print(f"Repo:      {args.repo_root.resolve()}")
    print(f"Stage dir: {args.stage_dir}")
    print(f"Drive:     {args.remote}:{args.dest_root}/corpora/")
    print(f"Files:     {len(items)} (deduplicated hardlinks), total source {human_bytes(total_src)}")
    for g, (c, b) in sorted(by_grp.items()):
        print(f"  - {g:16s} {c:3d} files  {human_bytes(b)}")
    aliases = [(i.src_rel, i.hardlink_aliases) for i in items if i.hardlink_aliases]
    if aliases:
        print("Hardlinks deduplicated:")
        for src_rel, al in aliases:
            print(f"  - {src_rel} == {al}")

    if args.dry_run:
        print("\n[DRY RUN] Sample destination paths:")
        for i in items[:12]:
            print(f"  {i.dest_subpath}  ({'zstd' if i.compress else 'copy'}, {human_bytes(i.src_size)})")
        if len(items) > 12:
            print(f"  ... ({len(items) - 12} more)")
        return

    pack_items(args.repo_root.resolve(), args.stage_dir, items, args.zstd_level, args.dest_root)
    if args.pack_only:
        return

    upload_to_gdrive(
        args.stage_dir, args.remote, args.dest_root,
        args.bwlimit, args.transfers, args.max_retries, dry_run=False,
    )


if __name__ == "__main__":
    main()
