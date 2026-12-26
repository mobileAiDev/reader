"""High-throughput streaming .zst JSON/JSONL reader and atomic writer using native zstd CLI or zstandard.

Keeps all multi-GB corpora compressed on disk (saving 30+ GiB SSD space) while streaming at >1 GB/s.
"""

from __future__ import annotations

import contextlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from typing import Any, Callable, Dict, Generator, Iterator, TextIO
import uuid

ZSTD_CANDIDATES = (
    "/opt/homebrew/bin/zstd",
    "/usr/local/bin/zstd",
    "zstd",
)


def resolve_zstd_bin() -> str | None:
    for cand in ZSTD_CANDIDATES:
        found = shutil.which(cand)
        if found:
            return found
    return None


def _has_python_zstandard() -> bool:
    try:
        import zstandard  # noqa: F401
        return True
    except ImportError:
        return False


def _require_zstd_backend() -> str:
    zbin = resolve_zstd_bin()
    if zbin:
        return zbin
    if _has_python_zstandard():
        return "__zstandard__"
    raise FileNotFoundError(
        "Neither zstd CLI binary nor Python `zstandard` package is available."
    )


class _TrackingTextStream:
    """Thin wrapper over TextIO that records whether underlying stream reached EOF."""

    def __init__(self, wrapped: TextIO) -> None:
        self._wrapped = wrapped
        self.eof_reached = False

    def __iter__(self) -> Iterator[str]:
        return self

    def __next__(self) -> str:
        line = self._wrapped.readline()
        if line == "":
            self.eof_reached = True
            raise StopIteration
        return line

    def readline(self, size: int = -1) -> str:
        line = self._wrapped.readline(size)
        if line == "" and size in (-1, None):
            self.eof_reached = True
        return line

    def read(self, size: int = -1) -> str:
        data = self._wrapped.read(size)
        if size in (-1, None) or data == "":
            self.eof_reached = True
        return data

    def close(self) -> None:
        self._wrapped.close()

    def __getattr__(self, name: str) -> Any:
        return getattr(self._wrapped, name)


@contextlib.contextmanager
def open_zst_text(path: str | Path, encoding: str = "utf-8") -> Iterator[TextIO]:
    """Stream-decompress a .zst (or plain text) file line-by-line without touching disk.

    Guarantees:
    - Full-stream reads verify zstd exit code (never silently truncate corrupt .zst files).
    - Early breaks (`max_records=N`) cleanly terminate the child without raising SIGPIPE.
    - Caller exceptions are NEVER masked by errors in `finally`.
    """
    p = Path(path)
    if not p.is_file():
        raise FileNotFoundError(f"Corpus file not found: {p}")
    if p.suffix != ".zst":
        with p.open("r", encoding=encoding, errors="replace") as f:
            yield f
        return

    backend = _require_zstd_backend()
    if backend == "__zstandard__":
        import zstandard

        dctx = zstandard.ZstdDecompressor()
        with p.open("rb") as raw_f:
            with dctx.stream_reader(raw_f) as reader:
                text_stream = io.TextIOWrapper(reader, encoding=encoding, errors="replace")
                yield text_stream
        return

    err_file = tempfile.TemporaryFile()
    proc = subprocess.Popen(
        [backend, "-dc", "--", str(p)],
        stdout=subprocess.PIPE,
        stderr=err_file,
        bufsize=1024 * 1024,
    )
    assert proc.stdout is not None
    raw_text_stream = io.TextIOWrapper(proc.stdout, encoding=encoding, errors="replace")
    tracker = _TrackingTextStream(raw_text_stream)
    active_exc = False
    try:
        yield tracker  # type: ignore[misc]
    except BaseException:
        active_exc = True
        raise
    finally:
        try:
            raw_text_stream.close()
        except Exception:
            pass
        if active_exc or not tracker.eof_reached:
            # Early break or caller exception: terminate cleanly, NEVER mask caller exc or fail on SIGPIPE.
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()
            err_file.close()
        else:
            # Reached EOF naturally: wait for child and verify decompression succeeded completely.
            rc = proc.wait(timeout=30)
            err_out = ""
            try:
                err_file.seek(0)
                err_out = err_file.read().decode("utf-8", "replace")
            finally:
                err_file.close()
            if rc != 0:
                raise RuntimeError(f"zstd -dc failed on {p} (rc={rc}): {err_out[-400:]}")


def iter_jsonl_zst(path: str | Path, max_records: int = 0) -> Generator[Dict[str, Any], None, None]:
    """Yield parsed JSON objects from a .jsonl or .jsonl.zst file."""
    count = 0
    with open_zst_text(path) as f:
        for line in f:
            s = line.strip()
            if not s:
                continue
            yield json.loads(s)
            count += 1
            if 0 < max_records <= count:
                return


def load_json_zst(path: str | Path) -> Any:
    """Load a full .json or .json.zst file into memory."""
    p = Path(path)
    if p.suffix != ".zst":
        return json.loads(p.read_text(encoding="utf-8"))
    backend = _require_zstd_backend()
    if backend == "__zstandard__":
        import zstandard

        dctx = zstandard.ZstdDecompressor()
        with p.open("rb") as raw_f:
            with dctx.stream_reader(raw_f) as reader:
                return json.loads(reader.read().decode("utf-8"))
    res = subprocess.run(
        [backend, "-dc", "--", str(p)],
        check=True,
        capture_output=True,
    )
    return json.loads(res.stdout.decode("utf-8"))


@contextlib.contextmanager
def atomic_zst_jsonl_writer(
    target_path: str | Path,
    level: int = 3,
    threads: int = 0,
) -> Iterator[Callable[[Dict[str, Any]], None]]:
    """Atomically stream JSON records into a compressed .jsonl.zst file via temp rename."""
    out_p = Path(target_path)
    out_p.parent.mkdir(parents=True, exist_ok=True)
    tmp_p = out_p.with_name(f"{out_p.name}.tmp.{os.getpid()}.{uuid.uuid4().hex[:8]}")
    backend = _require_zstd_backend()

    if backend == "__zstandard__":
        import zstandard

        cctx = zstandard.ZstdCompressor(level=level, threads=threads if threads > 0 else 0)
        try:
            with tmp_p.open("wb") as raw_out:
                with cctx.stream_writer(raw_out, closefd=False) as writer:
                    text_in = io.TextIOWrapper(writer, encoding="utf-8")

                    def _write_rec_py(obj: Dict[str, Any]) -> None:
                        text_in.write(json.dumps(obj, ensure_ascii=False) + "\n")

                    yield _write_rec_py
                    text_in.flush()
                    text_in.detach()
            os.replace(str(tmp_p), str(out_p))
        except BaseException:
            if tmp_p.exists():
                tmp_p.unlink(missing_ok=True)
            raise
        return

    err_file = tempfile.TemporaryFile()
    proc = subprocess.Popen(
        [backend, f"-{level}", f"-T{threads}", "-f", "-o", str(tmp_p)],
        stdin=subprocess.PIPE,
        stderr=err_file,
        bufsize=1024 * 1024,
    )
    assert proc.stdin is not None
    text_in = io.TextIOWrapper(proc.stdin, encoding="utf-8")

    def _write_rec(obj: Dict[str, Any]) -> None:
        text_in.write(json.dumps(obj, ensure_ascii=False) + "\n")

    try:
        yield _write_rec
        text_in.flush()
        text_in.close()
        proc.stdin = None
        rc = proc.wait()
        err_file.seek(0)
        err_b = err_file.read()
        if rc != 0:
            raise RuntimeError(
                f"zstd compress failed for {out_p} (rc={rc}): "
                f"{err_b.decode('utf-8', 'replace')[-400:]}"
            )
        os.replace(str(tmp_p), str(out_p))
    except BaseException as exc:
        try:
            text_in.close()
        except Exception:
            pass
        if proc.poll() is None:
            proc.kill()
            proc.wait()
        err_msg = ""
        try:
            err_file.seek(0)
            err_msg = err_file.read().decode("utf-8", "replace")[-400:]
        except Exception:
            pass
        if tmp_p.exists():
            tmp_p.unlink(missing_ok=True)
        if err_msg and isinstance(exc, BrokenPipeError):
            raise RuntimeError(f"zstd compress broken pipe on {out_p}: {err_msg}") from exc
        raise
    finally:
        err_file.close()


def write_json_atomic(path: str | Path, payload: Any) -> None:
    p = Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    tmp = p.with_name(f"{p.name}.tmp.{os.getpid()}.{uuid.uuid4().hex[:8]}")
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(str(tmp), str(p))
