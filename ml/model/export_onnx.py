"""ONNX export, dynamic QUInt8 quantization, parity verification, and latency gate for NovelGuardNet."""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import time
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

import numpy as np
import onnx
import onnxruntime as ort
import torch
from onnxruntime.quantization import QuantType, quantize_dynamic

from ml.model.novel_guard_net import (
    DEFAULT_PRETRAINED_BIN,
    ONNX_INPUT_NAMES,
    ONNX_OUTPUT_NAMES,
    NovelGuardConfig,
    NovelGuardNet,
)
from ml.model.tokenizer import V9Tokenizer

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_FP32_PATH = REPO_ROOT / "ml" / "cache" / "test_novel_guard_fp32.onnx"
DEFAULT_INT8_PATH = REPO_ROOT / "ml" / "cache" / "test_novel_guard_int8.onnx"
DEFAULT_CORPUS_PATH = Path(
    "/Users/macbook/.gemini/antigravity/brain/"
    "47b61b96-5187-4266-86c2-6f153c73a550/scratch/bge_eval/corpus_200.json"
)
DEFAULT_ORT_JAR = Path(
    "/Users/macbook/.gradle/caches/modules-2/files-2.1/com.microsoft.onnxruntime/"
    "onnxruntime/1.26.0/ff6f89053817acdd845dc37032fa4ba3359616d5/onnxruntime-1.26.0.jar"
)


def make_synthetic_inputs(
    seq_len: int,
    num_paras: int,
    with_memory: bool = True,
    seed: int = 7,
) -> Tuple[torch.Tensor, ...]:
    """Build deterministic valid packed inputs of shape (1, seq_len) and (1, num_paras)."""
    rng = np.random.default_rng(seed)
    input_ids = rng.integers(106, 8000, size=(1, seq_len), dtype=np.int64)
    segment_ids = np.full((1, seq_len), 2, dtype=np.int64)

    prev_len = min(40, max(1, seq_len // 10))
    next_len = min(40, max(1, seq_len // 10))
    input_ids[0, 0] = 3  # [CTX_PREV]
    segment_ids[0, :prev_len] = 1

    next_start = seq_len - next_len
    input_ids[0, next_start] = 4  # [CTX_NEXT]
    segment_ids[0, next_start:] = 3

    para_positions = np.linspace(prev_len, next_start - 4, num_paras, dtype=np.int64)[None, :]
    input_ids[0, para_positions[0]] = 2  # [PARA]

    attention_mask = np.ones((1, seq_len), dtype=np.int64)
    para_mask = np.ones((1, num_paras), dtype=np.float32)

    if with_memory:
        mem_style = rng.normal(0.0, 0.25, size=(1, 8, 384)).astype(np.float32)
        mem_plot = rng.normal(0.0, 0.25, size=(1, 16, 384)).astype(np.float32)
    else:
        mem_style = np.zeros((1, 8, 384), dtype=np.float32)
        mem_plot = np.zeros((1, 16, 384), dtype=np.float32)

    return (
        torch.from_numpy(input_ids),
        torch.from_numpy(attention_mask),
        torch.from_numpy(segment_ids),
        torch.from_numpy(para_positions),
        torch.from_numpy(para_mask),
        torch.from_numpy(mem_style),
        torch.from_numpy(mem_plot),
    )


def make_real_chapter_inputs(
    max_seq_len: int = 1280,
    max_paras: int = 96,
    with_memory: bool = True,
    seed: int = 13,
) -> Tuple[torch.Tensor, ...]:
    """Pack a real chapter from corpus_200.json if available, else synthetic fallback."""
    if not DEFAULT_CORPUS_PATH.exists():
        return make_synthetic_inputs(max_seq_len, min(32, max_paras), with_memory=with_memory, seed=seed)
    with open(DEFAULT_CORPUS_PATH, "r", encoding="utf-8") as f:
        b0 = json.load(f)["books"][0]
    tok = V9Tokenizer()
    packed = tok.pack_chapter(
        prev_tail=b0["chapters"][0]["text"][-600:],
        paragraphs=[p.strip() for p in b0["chapters"][1]["text"].splitlines() if p.strip()],
        next_head=b0["chapters"][2]["text"][:600],
        max_seq_len=max_seq_len,
        max_paras=max_paras,
    )
    rng = np.random.default_rng(seed)
    if with_memory:
        mem_style = rng.normal(0.0, 0.25, size=(1, 8, 384)).astype(np.float32)
        mem_plot = rng.normal(0.0, 0.25, size=(1, 16, 384)).astype(np.float32)
    else:
        mem_style = np.zeros((1, 8, 384), dtype=np.float32)
        mem_plot = np.zeros((1, 16, 384), dtype=np.float32)

    return (
        torch.tensor([packed["input_ids"]], dtype=torch.long),
        torch.tensor([packed["attention_mask"]], dtype=torch.long),
        torch.tensor([packed["segment_ids"]], dtype=torch.long),
        torch.tensor([packed["para_positions"]], dtype=torch.long),
        torch.tensor([packed["para_mask"]], dtype=torch.float32),
        torch.from_numpy(mem_style),
        torch.from_numpy(mem_plot),
    )


def export_fp32_onnx(
    model: NovelGuardNet,
    fp32_path: Path,
    opset_version: int = 17,
) -> Path:
    """Export NovelGuardNet to FP32 ONNX with batch=1 and dynamic seq_len/num_paras."""
    model.eval()
    fp32_path.parent.mkdir(parents=True, exist_ok=True)
    dummy_inputs = make_synthetic_inputs(seq_len=256, num_paras=12, with_memory=True, seed=42)
    dynamic_axes = {
        "input_ids": {1: "seq_len"},
        "attention_mask": {1: "seq_len"},
        "segment_ids": {1: "seq_len"},
        "para_positions": {1: "num_paras"},
        "para_mask": {1: "num_paras"},
        "para_contam_logits": {1: "num_paras"},
        "para_gain_pred": {1: "num_paras"},
        "para_probe_summary": {1: "num_paras"},
        "cut_logits": {1: "num_paras_plus_1"},
    }
    torch.onnx.export(
        model,
        dummy_inputs,
        str(fp32_path),
        input_names=list(ONNX_INPUT_NAMES),
        output_names=list(ONNX_OUTPUT_NAMES),
        dynamic_axes=dynamic_axes,
        opset_version=opset_version,
        do_constant_folding=True,
        dynamo=False,
    )
    onnx.checker.check_model(str(fp32_path))
    return fp32_path


def quantize_int8_onnx(
    fp32_path: Path,
    int8_path: Path,
    per_channel: bool = True,
    exclude_layer_prefixes: Sequence[str] = (),
) -> Path:
    """Apply selective ORT dynamic QUInt8 quantization to Transformer backbone MatMuls only."""
    int8_path.parent.mkdir(parents=True, exist_ok=True)
    fp32_model = onnx.load(str(fp32_path), load_external_data=False)
    nodes_to_exclude = [
        n.name
        for n in fp32_model.graph.node
        if n.name and (
            not n.name.startswith("/layers.")
            or any(n.name.startswith(pref) for pref in exclude_layer_prefixes)
        )
    ]
    quantize_dynamic(
        model_input=str(fp32_path),
        model_output=str(int8_path),
        per_channel=per_channel,
        weight_type=QuantType.QUInt8,
        op_types_to_quantize=["MatMul"],
        nodes_to_exclude=nodes_to_exclude,
    )
    return int8_path


def _cosine(a: np.ndarray, b: np.ndarray) -> float:
    denom = float(np.linalg.norm(a) * np.linalg.norm(b))
    if denom < 1e-12:
        return 1.0
    return float(np.sum(a * b) / denom)


def verify_parity(
    model: NovelGuardNet,
    fp32_path: Path,
    int8_path: Path,
    max_fp32_diff: float = 1e-4,
    min_embed_cosine: float = 0.99,
) -> Dict[str, object]:
    """Verify PyTorch FP32 vs ONNX FP32 (<1e-4) and ONNX FP32 vs INT8 (cos>0.99)."""
    model.eval()
    sess_fp32 = ort.InferenceSession(str(fp32_path), providers=["CPUExecutionProvider"])
    sess_int8 = ort.InferenceSession(str(int8_path), providers=["CPUExecutionProvider"])

    test_cases = [
        ("real_1280_with_mem", make_real_chapter_inputs(1280, 96, with_memory=True, seed=13)),
        ("real_1280_zero_mem", make_real_chapter_inputs(1280, 96, with_memory=False, seed=17)),
        ("synth_512_with_mem", make_synthetic_inputs(512, 17, with_memory=True, seed=19)),
    ]

    report: Dict[str, object] = {"cases": {}}
    worst_fp32_diff = 0.0
    worst_style_cos = 1.0
    worst_ttt_cos = 1.0

    for label, pt_in in test_cases:
        with torch.no_grad():
            pt_out = [t.cpu().numpy() for t in model(*pt_in)]
        ort_in = {k: v.cpu().numpy() for k, v in zip(ONNX_INPUT_NAMES, pt_in)}
        fp32_out = sess_fp32.run(list(ONNX_OUTPUT_NAMES), ort_in)
        int8_out = sess_int8.run(list(ONNX_OUTPUT_NAMES), ort_in)

        fp32_diffs: Dict[str, float] = {}
        int8_diffs: Dict[str, Dict[str, float]] = {}
        for name, a_pt, a_fp, a_i8 in zip(ONNX_OUTPUT_NAMES, pt_out, fp32_out, int8_out):
            d_fp = float(np.max(np.abs(a_pt - a_fp)))
            fp32_diffs[name] = d_fp
            worst_fp32_diff = max(worst_fp32_diff, d_fp)
            if d_fp >= max_fp32_diff:
                raise AssertionError(
                    f"PyTorch vs ONNX FP32 parity failed on {label}.{name}: {d_fp} >= {max_fp32_diff}"
                )

            entry: Dict[str, float] = {
                "max_abs": float(np.max(np.abs(a_fp - a_i8))),
                "mean_abs": float(np.mean(np.abs(a_fp - a_i8))),
            }
            if name in ("style_vec", "ttt_embed"):
                cos = _cosine(a_fp, a_i8)
                entry["cosine"] = cos
                if name == "style_vec":
                    worst_style_cos = min(worst_style_cos, cos)
                else:
                    worst_ttt_cos = min(worst_ttt_cos, cos)
                if cos <= min_embed_cosine:
                    raise AssertionError(
                        f"FP32 vs INT8 cosine failed on {label}.{name}: {cos} <= {min_embed_cosine}"
                    )
            int8_diffs[name] = entry

        report["cases"][label] = {
            "seq_len": int(pt_in[0].shape[1]),
            "num_paras": int(pt_in[3].shape[1]),
            "pytorch_vs_onnx_fp32_max_abs": fp32_diffs,
            "onnx_fp32_vs_int8": int8_diffs,
        }

    report["worst_pytorch_vs_fp32_diff"] = worst_fp32_diff
    report["worst_style_vec_cosine"] = worst_style_cos
    report["worst_ttt_embed_cosine"] = worst_ttt_cos
    return report


def benchmark_ort_cpu(
    onnx_path: Path,
    lengths: Sequence[int] = (512, 1024, 1280, 2048, 4096),
    warmup: int = 2,
    runs: int = 10,
    intra_threads: Optional[int] = None,
) -> List[Dict[str, float]]:
    """Benchmark ORT CPU inference latency across sequence lengths."""
    opts = ort.SessionOptions()
    if intra_threads is not None:
        opts.intra_op_num_threads = intra_threads
    sess = ort.InferenceSession(str(onnx_path), sess_options=opts, providers=["CPUExecutionProvider"])

    results: List[Dict[str, float]] = []
    for seq_len in lengths:
        num_paras = min(96, max(8, seq_len // 30))
        pt_in = make_synthetic_inputs(seq_len=seq_len, num_paras=num_paras, with_memory=True, seed=seq_len)
        ort_in = {k: v.numpy() for k, v in zip(ONNX_INPUT_NAMES, pt_in)}

        for _ in range(warmup):
            sess.run(list(ONNX_OUTPUT_NAMES), ort_in)

        latencies_ms: List[float] = []
        for _ in range(runs):
            t0 = time.perf_counter()
            sess.run(list(ONNX_OUTPUT_NAMES), ort_in)
            latencies_ms.append((time.perf_counter() - t0) * 1000.0)

        arr = np.array(latencies_ms, dtype=np.float64)
        results.append(
            {
                "seq_len": int(seq_len),
                "num_paras": int(num_paras),
                "median_ms": float(np.median(arr)),
                "mean_ms": float(np.mean(arr)),
                "min_ms": float(np.min(arr)),
                "max_ms": float(np.max(arr)),
            }
        )
    return results


def run_jvm_ort_check(
    onnx_path: Path,
    ort_jar: Path = DEFAULT_ORT_JAR,
    work_dir: Optional[Path] = None,
) -> str:
    """Compile and execute a standalone Java ORT 1.26.0 check across 512..4096."""
    if not ort_jar.exists():
        raise FileNotFoundError(f"ORT jar not found at {ort_jar}")
    out_dir = work_dir or onnx_path.parent
    out_dir.mkdir(parents=True, exist_ok=True)
    java_file = out_dir / "NovelGuardJvmCheck.java"
    java_src = """import ai.onnxruntime.*;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.util.*;

public class NovelGuardJvmCheck {
    public static void main(String[] args) throws Exception {
        String modelPath = args[0];
        try (OrtEnvironment env = OrtEnvironment.getEnvironment();
             OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
             OrtSession session = env.createSession(modelPath, opts)) {
            System.out.println("JVM_INPUTS=" + session.getInputNames());
            System.out.println("JVM_OUTPUTS=" + session.getOutputNames());
            int[] lengths = {512, 1024, 1280, 2048, 4096};
            for (int L : lengths) {
                int P = Math.min(96, Math.max(8, L / 30));
                long[] ids = new long[L];
                Arrays.fill(ids, 1000L);
                ids[0] = 3L;
                long[] mask = new long[L];
                Arrays.fill(mask, 1L);
                long[] seg = new long[L];
                Arrays.fill(seg, 2L);
                for (int i = 0; i < 40; i++) seg[i] = 1L;
                for (int i = L - 40; i < L; i++) seg[i] = 3L;
                ids[L - 40] = 4L;
                long[] ppos = new long[P];
                float[] pmask = new float[P];
                for (int k = 0; k < P; k++) {
                    long pos = 40L + (long) k * (L - 100) / Math.max(1, P - 1);
                    ppos[k] = pos;
                    ids[(int) pos] = 2L;
                    pmask[k] = 1.0f;
                }
                float[] memStyle = new float[8 * 384];
                float[] memPlot = new float[16 * 384];

                Map<String, OnnxTensor> inputs = new LinkedHashMap<>();
                inputs.put("input_ids", OnnxTensor.createTensor(env, LongBuffer.wrap(ids), new long[]{1, L}));
                inputs.put("attention_mask", OnnxTensor.createTensor(env, LongBuffer.wrap(mask), new long[]{1, L}));
                inputs.put("segment_ids", OnnxTensor.createTensor(env, LongBuffer.wrap(seg), new long[]{1, L}));
                inputs.put("para_positions", OnnxTensor.createTensor(env, LongBuffer.wrap(ppos), new long[]{1, P}));
                inputs.put("para_mask", OnnxTensor.createTensor(env, FloatBuffer.wrap(pmask), new long[]{1, P}));
                inputs.put("mem_style_in", OnnxTensor.createTensor(env, FloatBuffer.wrap(memStyle), new long[]{1, 8, 384}));
                inputs.put("mem_plot_in", OnnxTensor.createTensor(env, FloatBuffer.wrap(memPlot), new long[]{1, 16, 384}));

                for (int w = 0; w < 2; w++) {
                    try (OrtSession.Result res = session.run(inputs)) {}
                }
                double[] times = new double[10];
                for (int r = 0; r < 10; r++) {
                    long t0 = System.nanoTime();
                    try (OrtSession.Result res = session.run(inputs)) {
                        if (r == 0 && L == 1280) {
                            float[][] sv = (float[][]) res.get("style_vec").get().getValue();
                            float[][] cl = (float[][]) res.get("cut_logits").get().getValue();
                            System.out.println("JVM_CHECK_1280 style_vec=" + sv[0].length + " cut_logits=" + cl[0].length);
                        }
                    }
                    times[r] = (System.nanoTime() - t0) / 1e6;
                }
                for (OnnxTensor t : inputs.values()) t.close();
                Arrays.sort(times);
                double median = (times[4] + times[5]) / 2.0;
                double mean = Arrays.stream(times).average().orElse(0.0);
                System.out.printf("JVM_LATENCY L=%4d P=%2d median=%.1f ms mean=%.1f ms min=%.1f ms max=%.1f ms%n",
                    L, P, median, mean, times[0], times[9]);
            }
        }
    }
}
"""
    java_file.write_text(java_src, encoding="utf-8")
    subprocess.run(["javac", "-cp", str(ort_jar), str(java_file)], check=True)
    proc = subprocess.run(
        ["java", "-cp", f"{ort_jar}:{out_dir}", "NovelGuardJvmCheck", str(onnx_path)],
        check=True,
        capture_output=True,
        text=True,
    )
    return proc.stdout


def _resolve_config_and_load(args: argparse.Namespace) -> NovelGuardNet:
    if args.checkpoint is not None:
        payload = torch.load(str(args.checkpoint), map_location="cpu", weights_only=True)
        if isinstance(payload, dict) and "model_state_dict" in payload:
            sd = payload["model_state_dict"]
            raw_cfg = payload.get("model_config")
            if raw_cfg is not None:
                cfg_dict = dict(raw_cfg)
                if isinstance(cfg_dict.get("probe_layers"), list):
                    cfg_dict["probe_layers"] = tuple(cfg_dict["probe_layers"])
                cfg = NovelGuardConfig(**cfg_dict)
            else:
                cfg = NovelGuardConfig()
        else:
            sd = payload
            cfg = NovelGuardConfig()
        model = NovelGuardNet(config=cfg, pretrained_bin=None)
        model.load_state_dict(sd, strict=True)
        return model
    return NovelGuardNet(config=NovelGuardConfig(), pretrained_bin=args.pretrained_bin)


def main() -> None:
    parser = argparse.ArgumentParser(description="Export NovelGuardNet to FP32 & QUInt8 ONNX and benchmark.")
    parser.add_argument("--checkpoint", type=Path, default=None, help="Optional full NovelGuardNet state_dict.")
    parser.add_argument("--pretrained-bin", type=Path, default=DEFAULT_PRETRAINED_BIN)
    parser.add_argument("--fp32-out", type=Path, default=DEFAULT_FP32_PATH)
    parser.add_argument("--int8-out", type=Path, default=DEFAULT_INT8_PATH)
    parser.add_argument("--opset", type=int, default=17)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--skip-bench", action="store_true")
    parser.add_argument("--check-jvm", action="store_true")
    args = parser.parse_args()

    torch.manual_seed(args.seed)
    model = _resolve_config_and_load(args)
    model.eval()

    total_params = sum(p.numel() for p in model.parameters())
    adv_params = sum(p.numel() for n, p in model.named_parameters() if "adv_head" in n)
    inf_params = total_params - adv_params

    fp32_path = export_fp32_onnx(model, args.fp32_out, opset_version=args.opset)
    int8_path = quantize_int8_onnx(fp32_path, args.int8_out, per_channel=True)

    fp32_mb = os.path.getsize(fp32_path) / (1024 * 1024)
    int8_mb = os.path.getsize(int8_path) / (1024 * 1024)

    parity = verify_parity(model, fp32_path, int8_path)
    summary = {
        "total_params": total_params,
        "inference_params": inf_params,
        "adv_only_params": adv_params,
        "pretrained_load_report": model.pretrained_load_report,
        "fp32_path": str(fp32_path),
        "fp32_size_mb": round(fp32_mb, 3),
        "int8_path": str(int8_path),
        "int8_size_mb": round(int8_mb, 3),
        "parity": parity,
    }
    if not args.skip_bench:
        summary["cpu_ort_benchmarks"] = benchmark_ort_cpu(int8_path)
    if args.check_jvm:
        summary["jvm_ort_output"] = run_jvm_ort_check(int8_path)

    print(json.dumps(summary, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
