# V9 NovelGuard Cross-Platform ONNX Runtime & Cognitive Engine Contract

**Status**: Finalized V9 Production Contract  
**Target Platforms**: Android/JVM (`onnxruntime-android:1.26.0` / `onnxruntime:1.26.0` in `reader`), Python Training/Export (`ml/`), and Dart/FFI ONNX Runtime Mobile (`novel` / 墨舟)  
**Source of Truth Verified Against**:
- [novel_guard_net.py](file:///Users/macbook/Documents/project/reader/ml/model/novel_guard_net.py)
- [tokenizer.py](file:///Users/macbook/Documents/project/reader/ml/model/tokenizer.py)
- [export_onnx.py](file:///Users/macbook/Documents/project/reader/ml/model/export_onnx.py)
- [calibrate.py](file:///Users/macbook/Documents/project/reader/ml/train/calibrate.py)
- [V9Tokenizer.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9Tokenizer.kt)
- [V9NovelGuardModel.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9NovelGuardModel.kt)
- [V9BookMemorySnapshot.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9BookMemorySnapshot.kt)
- [V9TitansFastWeightMemory.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9TitansFastWeightMemory.kt)
- [V9HippoRagGraph.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9HippoRagGraph.kt)
- [V9ThreeStateBranchMachine.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9ThreeStateBranchMachine.kt)
- [V9SurgicalChapterStitcher.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9SurgicalChapterStitcher.kt)
- [V9CognitiveChapterValidator.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9CognitiveChapterValidator.kt)
- [V9EntityDesensitizer.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9EntityDesensitizer.kt)
- [V9BookMemoryFileStore.kt](file:///Users/macbook/Documents/project/reader/app/src/main/java/com/ldp/reader/source/V9BookMemoryFileStore.kt)

---

## 1. Bundle Layout, Versioning & `config.json` Schema

### 1.1 Bundle Directory Layout

Any cross-platform client (Android Kotlin or Flutter/Dart FFI ORT Mobile) consumes the exact same self-contained directory **`novel-guard-v9-onnx/`**:

```text
novel-guard-v9-onnx/
├── model_quantized.onnx        # Required: Dynamic QUInt8 per-channel ONNX graph (opset 17)
├── model_quantized.onnx_data   # Optional: External tensor weights if exported >2GB or split
├── vocab.txt                   # Required: 12,000-line UTF-8 RoFormerV2 vocabulary
└── config.json                 # Recommended: Calibrated 14-key thresholds + metadata
```

- **Export pipeline** ([export_onnx.py](file:///Users/macbook/Documents/project/reader/ml/model/export_onnx.py#L123-L171)):
  - PyTorch FP32 export: `opset_version=17`, `do_constant_folding=True`, `dynamo=False` (legacy TorchScript ONNX exporter), `batch = 1`, dynamic `seq_len` and `num_paras`.
  - Quantization: `onnxruntime.quantization.quantize_dynamic(..., per_channel=True, weight_type=QuantType.QUInt8)`.
  - Smoke reference size (current uncalibrated export in [ml/cache/](file:///Users/macbook/Documents/project/reader/ml/cache/)): FP32 = `73,144,278` bytes (~70 MiB), QUInt8 = `20,332,686` bytes (~19.4 MiB).
- **Fallback behavior for `config.json`**: If `config.json` is co-located with `model_quantized.onnx`, the runtime MUST load it automatically; if absent or if individual keys are omitted, missing fields fall back to the `V9ModelThresholds` defaults below ([V9NovelGuardModel.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9NovelGuardModel.kt#L45-L96), [L194-L196](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9NovelGuardModel.kt#L194-L196)).

### 1.2 `config.json` Top-Level Schema

Emitted by [calibrate.py](file:///Users/macbook/Documents/project/reader/ml/train/calibrate.py#L635-L651):

```json
{
  "model_type": "novel_guard_v9",
  "schema_version": 1,
  "thresholds": {
    "soup_prob_threshold": 0.55,
    "para_contam_threshold": 0.55,
    "cut_prob_threshold": 0.45,
    "style_cosine_threshold": 0.45,
    "style_match_prob_threshold": 0.40,
    "foreign_chapter_prob_threshold": 0.55,
    "mid_splice_prob_threshold": 0.50,
    "non_story_prob_threshold": 0.60,
    "local_coherence_probe_min": 0.05,
    "borderline_low": 0.25,
    "borderline_high": 0.75,
    "fast_seq_len": 1280,
    "full_seq_len": 4096,
    "max_paras": 96
  },
  "calibration_metrics": {
    "val_samples": 0,
    "pt_vs_fp32_max_abs": 0.0,
    "fpr_constraint_satisfied": true,
    "quant_f1_drop_satisfied": true,
    "binary_f1_drop": 0.0,
    "macro_f1_drop": 0.0,
    "fp32": {},
    "int8": {}
  }
}
```

- `V9ModelThresholds.fromConfigFile` accepts either a nested `"thresholds"` object or a flat root JSON object, and checks `camelCase` before `snake_case` for each of the 14 keys.

### 1.3 Exact 14-Key `thresholds` Contract

| # | `config.json` Key (`snake_case`) | Kotlin `V9ModelThresholds` Field (`camelCase` alias) | Type | Runtime Default | Constraints / Calibration Rule |
|---:|---|---|---|---|---|
| 1 | `soup_prob_threshold` | `soupProbThreshold` | `float32` | `0.55` | Triggers `VIP_SOUP` when `soupProb >= th` or `chapterProbs[3] >= th`. |
| 2 | `para_contam_threshold` | `paraContamThreshold` | `float32` | `0.55` | Per-paragraph contamination trigger (`paraContamProbs[i] >= th`). |
| 3 | `cut_prob_threshold` | `cutProbThreshold` | `float32` | `0.45` | Minimum `softmax(cut_logits)[bestSlot]` to emit `cutParaIndex` when `bestAllIdx < P`. |
| 4 | `style_cosine_threshold` | `styleCosineThreshold` | `float32` | `0.45` | Minimum cosine similarity `cos(styleVec, runningStyleCentroid)` when baseline exists. |
| 5 | `style_match_prob_threshold` | `styleMatchProbThreshold` | `float32` | `0.40` | Minimum `sigmoid(styleMatch)` when baseline exists. |
| 6 | `foreign_chapter_prob_threshold` | `foreignChapterProbThreshold` | `float32` | `0.55` | Upper bound (exclusive) for `chapterProbs[1]` (`WHOLE_FOREIGN`). |
| 7 | `mid_splice_prob_threshold` | `midSpliceProbThreshold` | `float32` | `0.50` | Mid-chapter splice trigger (`chapterProbs[2] >= th`). |
| 8 | `non_story_prob_threshold` | `nonStoryProbThreshold` | `float32` | `0.60` | Upper bound (exclusive) for `chapterProbs[4]` (`NON_STORY_OR_STUB`). |
| 9 | `local_coherence_probe_min` | `localCoherenceProbeMin` | `float32` | `0.05` | Minimum mean `r_local` (`mean(paraProbeSummary[:, 1])`) for `localCoherenceHealthy`. |
| 10 | `borderline_low` | `borderlineLow` | `float32` | `0.25` | Lower bound (inclusive) of `1280 -> 4096` retry band. Calibrated as `round(max(0.15, min(0.45, min(para_th, soup_th) - 0.20)), 2)`. |
| 11 | `borderline_high` | `borderlineHigh` | `float32` | `0.75` | Upper bound (inclusive) of `1280 -> 4096` retry band. Calibrated as `round(min(0.85, max(0.60, max(para_th, soup_th) + 0.20)), 2)`. |
| 12 | `fast_seq_len` | `fastSeqLen` | `int32` | `1280` | `4 <= fastSeqLen <= fullSeqLen`. First-pass token budget. |
| 13 | `full_seq_len` | `fullSeqLen` | `int32` | `4096` | `4 <= fullSeqLen <= 4096` (`MAX_FULL_SEQ_LEN`). Escalation pass token budget. |
| 14 | `max_paras` | `maxParas` | `int32` | `96` | `maxParas >= 1`. Maximum paragraph slots before greedy merge. |

---

## 2. Model Architecture & ONNX Tensor I/O Contract

### 2.1 Backbone & Internal Architecture Constants (`NovelGuardConfig`)

Verified in [novel_guard_net.py](file:///Users/macbook/Documents/project/reader/ml/model/novel_guard_net.py#L56-L88):
- **Backbone**: 6-layer bias-free RoFormerV2 (`vocab_size = 12000`, `hidden_size = 384`, `num_hidden_layers = 6`, `num_attention_heads = 6`, `head_dim = 64`, `intermediate_size = 1536`, `layer_norm_eps = 1e-12`, parameter-free float32-safe RMSNorm).
- **Positional Encoding**: Pure real-arithmetic NTK-RoPE (`rope_base = 100000.0`, `max_pos = 4096`) applied ONLY to the `S` text tokens (`0 .. S-1`).
- **Unrotated Prefix Memory (`prefix_len = 25`)**: Inside `_encode()`, the model prepends `25` unrotated prefix tokens (`cos=1, sin=0`) before the `S` text tokens (total encoder length `25 + S`):
  - Index `0`: `[SINK]` (`sink_embed`, initialized from RoFormerV2 `[CLS]` + `token_type[0]`, always active key mask `1.0`).
  - Indices `1..8`: `8` style memory slots (`mem_style_in + prefix_slot_embed[:, 0:8, :]`).
  - Indices `9..24`: `16` plot memory slots (`mem_plot_in + prefix_slot_embed[:, 8:24, :]`).
  - **Zero-slot key masking**: Empty memory slots (`sum(|slot|) <= 1e-6`, e.g., chapter 1 cold start) are masked out as keys (`attn_bias = -1e9`) so text stays on the pretrained manifold, while prefix queries still read active text tokens to populate `mem_style_next` / `mem_plot_next`.
- **Mechanistic Probe Extraction (`probe_dim = 108`)**: Probe layers `(3, 4, 5)` × `6` heads × `6` regions (`r_sink`, `r_style`, `r_plot_mem`, `r_local_prev` (`diff in [1,2]`), `r_local_next`, `r_prefix`). Head 2 compresses `[para_hidden(384), attn_probes(108)] -> 192` via `Conv1d(k=3)` + `Conv1d(k=5)` residual blocks.

### 2.2 All 7 ONNX Input Tensors

All ONNX calls use `batch = 1`. In production inference ([V9NovelGuardModel.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9NovelGuardModel.kt#L279-L280)), `pad_to_max_len = false` and `pad_to_max_paras = false`, so `S = actualSeqLen` and `P = actualNumParas` (dynamic shapes save mobile attention compute).

| # | Tensor Name | Dtype | Shape | Dynamic Axis | Value / Semantics / Padding Rule |
|---:|---|---|---|---|---|
| 1 | `input_ids` | `int64` | `[1, S]` | `1: "seq_len"` | Packed token IDs in `[0, 11999]`. Layout: `[CTX_PREV](3) + prev_tail + ([PARA](2) + p_k)+ + [CTX_NEXT](4) + next_head`. Pad value if padded: `0` (`[PAD]`). Require `S >= 3` (tokenizer requires `max_seq_len >= 4`, `S <= 4096`). |
| 2 | `attention_mask` | `int64` | `[1, S]` | `1: "seq_len"` | `1` for every real token; `0` for `[PAD]` positions if padded. |
| 3 | `segment_ids` | `int64` | `[1, S]` | `1: "seq_len"` | `0 = PAD` (indexes zero-initialized `segment_embeddings[0]`), `1 = prev_tail` (`[CTX_PREV]` + prev tokens), `2 = body` (`[PARA]` + paragraph tokens), `3 = next_head` (`[CTX_NEXT]` + next tokens). **Note**: The 25-token `[SINK] + M_style + M_plot` memory prefix is prepended internally by `_encode()` and is **NOT** represented inside `segment_ids`. |
| 4 | `para_positions` | `int64` | `[1, P]` | `1: "num_paras"` | `1 <= P <= max_paras` (`96`). 0-based indices into `input_ids` (`0 .. S-1`) pointing to each `[PARA]` (`2`) token. Model adds `+25` internally. Pad value if padded: `0`. |
| 5 | `para_mask` | `float32` | `[1, P]` | `1: "num_paras"` | `1.0f` for active paragraph slots `0 .. actualNumParas-1`; `0.0f` for padded slots. |
| 6 | `mem_style_in` | `float32` | `[1, 8, 384]` | Fixed | Running `M_style` bank (`3072` floats row-major). Zero-filled on chapter 1 cold start. |
| 7 | `mem_plot_in` | `float32` | `[1, 16, 384]` | Fixed | Running `M_plot` bank (`6144` floats row-major). Zero-filled on chapter 1 cold start. |

### 2.3 All 11 ONNX Output Tensors & Post-Processing Rules

Every output value MUST be checked with `isFinite()` before downstream consumption ([V9NovelGuardModel.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9NovelGuardModel.kt#L489-L491)).

| # | Tensor Name | Dtype | Shape | Dynamic Axis | Raw vs Activated | Exact Runtime Post-Processing & Semantics |
|---:|---|---|---|---|---|---|
| 1 | `style_vec` | `float32` | `[1, 128]` | Fixed | L2-normalized (`eps=1e-6`) | 128-dim chapter style vector (`||style_vec||_2 ≈ 1.0`). Used for `cos(style_vec, styleCentroid)` and as Titans `x` (`tttEmbed` input). |
| 2 | `style_match` | `float32` | `[1]` | Fixed | **Raw logit** | Stored raw in `V9ChapterAnalysis.styleMatch`; `V9CognitiveChapterValidator` converts to probability via `styleMatchProb = sigmoid(style_match[0])`. |
| 3 | `para_contam_logits` | `float32` | `[1, P]` | `1: "num_paras"` | **Raw logits** | For each slot `s in 0..P-1`, compute `p = sigmoid(logit[s])` and broadcast `p` to all original paragraph indices in `mergedParagraphIndices[s]`. |
| 4 | `para_gain_pred` | `float32` | `[1, P]` | `1: "num_paras"` | Linear scalar | Predicted per-slot teacher compression gain `G_total` (bits/token). Broadcast from slot `s` to all original paragraphs in `mergedParagraphIndices[s]`. |
| 5 | `para_probe_summary` | `float32` | `[1, P, 3]` | `1: "num_paras"` | Linear 3-vector | Per-slot mechanistic probe tuple `[r_book, r_local, r_sink]` at offsets `[0, 1, 2]`. Broadcast from slot `s` to `mergedParagraphIndices[s]`. |
| 6 | `chapter_logits` | `float32` | `[1, 5]` | Fixed | **Raw logits** | Apply numerically stable `softmax` (`float64` accumulation): `0 = CLEAN_CONTIGUOUS`, `1 = WHOLE_FOREIGN`, `2 = MID_SPLICE`, `3 = VIP_SOUP`, `4 = NON_STORY_OR_STUB`. |
| 7 | `soup_logit` | `float32` | `[1]` | Fixed | **Raw logit** | Compute `soupProb = sigmoid(soup_logit[0])`. |
| 8 | `cut_logits` | `float32` | `[1, P+1]` | `1: "num_paras_plus_1"` | **Raw logits** | Slots `0..P-1` are per-paragraph-slot cut logits (padded invalid slots already have `-1e4` masked); **index `P` (`P_max`) is the `NO_CUT` logit**. See cut resolution rule below. |
| 9 | `mem_style_next` | `float32` | `[1, 8, 384]` | Fixed | Gated GRU output | `3072` floats row-major from `style_gru(mem_style_in, m_style_out)`. Mean-pooled to `[384]` (`poolSlotsMean(..., 8)`) when writing to `M_style` ring buffer. |
| 10 | `mem_plot_next` | `float32` | `[1, 16, 384]` | Fixed | Gated GRU output | `6144` floats row-major from `plot_gru(mem_plot_in, m_plot_out)`. Mean-pooled to `[384]` (`poolSlotsMean(..., 16)`) when writing to `M_plot` ring buffer. |
| 11 | `ttt_embed` | `float32` | `[1, 128]` | Fixed | L2-normalized (`eps=1e-6`) | 128-dim plot/memory trajectory target (`||ttt_embed||_2 ≈ 1.0`). Passed as `target` (`tttTarget`) to `V9TitansFastWeightMemory`. |

#### `NO_CUT` (`cut_logits[P]`) Resolution & Empty-Paragraph Short-Circuit

1. **`cut_logits` (`[1, P+1]`) resolution** ([V9NovelGuardModel.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9NovelGuardModel.kt#L430-L452)):
   - Compute `cutProbs = softmax(cut_logits)` across all `P + 1` indices (`0 .. P`).
   - `bestAllIdx = argmax_{0 <= i <= P} cutProbs[i]`, `bestAllProb = cutProbs[bestAllIdx]`.
   - `bestParaCutProb = max_{0 <= i < P} cutProbs[i]`.
   - If `bestAllIdx < P` (i.e., `NO_CUT` at index `P` did **not** win) **AND** `bestAllProb >= thresholds.cutProbThreshold`:
     - `cutParaIndex = mergedParagraphIndices[bestAllIdx].first` (first original paragraph index inside that merged slot).
     - `cutProb = bestAllProb`.
   - Otherwise:
     - `cutParaIndex = null`.
     - `cutProb = bestParaCutProb`.
2. **Empty-paragraph guard** ([V9NovelGuardModel.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9NovelGuardModel.kt#L251-L270)):
   - If `paragraphs.isEmpty()`, **do NOT run ORT**; immediately return `chapterProbs = [0, 0, 0, 0, 1]` (`CHAPTER_CLASS_NON_STORY_OR_STUB = 1.0f`), `soupProb = 0f`, `cutParaIndex = null`, `cutProb = 0f`, zeroed `styleVec` / `tttEmbed`, and copies of `memStyleIn` / `memPlotIn`.

---

## 3. ORT Mobile Runtime Constraints

Verified in [V9NovelGuardModel.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9NovelGuardModel.kt#L207-L222) and [SourceEngineV8BgeModelProvider.kt](file:///Users/macbook/Documents/project/reader/app/src/main/java/com/ldp/reader/source/SourceEngineV8BgeModelProvider.kt#L118-L279):

| Setting / Constraint | Kotlin ORT (`1.26.0`) | Dart / FFI ORT Mobile Equivalent | Rationale |
|---|---|---|---|
| Graph Optimization | `OptLevel.ALL_OPT` | `ORT_ENABLE_ALL` | Fuses RMSNorm/MatMul/Conv1d/GELU/ReLU subgraphs on load. |
| Memory Pattern Opt | `setMemoryPatternOptimization(false)` | `DisableMemPattern()` | **Mandatory**: dynamic `S` (`512/1024/1280/4096`) and `P` (`1..96`) change per call; mem-pattern caching causes shape mismatch or stale buffer bloat. |
| CPU Arena Allocator | `setCPUArenaAllocator(false)` | `DisableCpuMemArena()` | **Mandatory**: prevents ORT from permanently retaining peak `L=4096` intermediate attention buffers in mobile PSS RAM after escalation retries. |
| Execution Provider | `CPUExecutionProvider` | `CPUExecutionProvider` | Dynamic QUInt8 `MatMulInteger` + variable-length `Conv1d`/`Gather` ops must run on CPU unless NNAPI/CoreML is explicitly parity-gated (`cos > 0.99`, `F1 drop < 0.005`). |
| `intra_op_num_threads` | `availableProcessors.coerceIn(1, 4)` | `Platform.numberOfProcessors.clamp(1, 4)` | Bounds thread contention on big.LITTLE mobile CPUs. |
| Session Reuse | **Single `OrtSession`** per process | **Single `OrtSession`** per isolate | Reused across `L=512` (anchor warm-start), `L=1024/1280` (fast pass), `L=4096` (borderline escalation), and `L<=9` (seam verification). |
| Idle Release | `60,000 ms` after `activeUses == 0` | `60s` timer after refcount hits `0` | Releases ~20–80 MiB session footprint when user stops scanning/reading. |
| Tensor Lifecycle | `inputs` & `Result` closed in `finally` | Explicitly release every `OrtValue` in `try/finally` | Prevents native C++ heap leaks across 100+ chapter book scans. |

---

## 4. `V9Tokenizer` Packing Specification & Decision 3 Input Boundary

### 4.1 Vocabulary & Special Token IDs

- Vocabulary file `vocab.txt` MUST contain `12,000` UTF-8 lines (`min_vocab_size >= 104` in Kotlin check; exact `12000` in Python).
- Indices `1..7` in the original `roformer_v2_chinese_char_small` `vocab.txt` are `[unused1]..[unused7]`; both [tokenizer.py](file:///Users/macbook/Documents/project/reader/ml/model/tokenizer.py#L25-L38) and [V9Tokenizer.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9Tokenizer.kt#L635-L688) deterministically map the 12 special tokens:

| Token String | Token ID | Slot in `vocab.txt` | Role |
|---|---:|---|---|
| `[PAD]` | `0` | `[PAD]` | Sequence padding token |
| `[SINK]` | `1` | `[unused1]` / `[SINK]` | Reserved attention sink ID (used internally at prefix pos `0`) |
| `[PARA]` | `2` | `[unused2]` / `[PARA]` | Paragraph boundary marker indexed by `para_positions` |
| `[CTX_PREV]` | `3` | `[unused3]` / `[CTX_PREV]` | Opening marker for `prev_tail` (`segment_id = 1`) |
| `[CTX_NEXT]` | `4` | `[unused4]` / `[CTX_NEXT]` | Opening marker for `next_head` (`segment_id = 3`) |
| `[ENT_PER]` | `5` | `[unused5]` / `[ENT_PER]` | Atomic person entity slot marker |
| `[ENT_LOC]` | `6` | `[unused6]` / `[ENT_LOC]` | Atomic location entity slot marker |
| `[ENT_ORG]` | `7` | `[unused7]` / `[ENT_ORG]` | Atomic organization entity slot marker |
| `[UNK]` | `100` | `[UNK]` | Unknown / oversized (`> 100` chars) word token |
| `[CLS]` | `101` | `[CLS]` | Backbone CLS (used to initialize `sink_embed`) |
| `[SEP]` | `102` | `[SEP]` | Standard BERT separator |
| `[MASK]` | `103` | `[MASK]` | Standard BERT mask |

### 4.2 Exact Tokenization Pipeline (Bit-for-Bit Parity Rules)

1. **Atomic Special Token Splitting**:
   - Before running `BasicTokenizer`, scan left-to-right for literal matches of the 12 special token strings sorted descending by string length (`ATOMIC_SPECIAL_STRINGS`). Matched tokens (e.g., `[ENT_PER]`) are emitted verbatim without lowercasing or punctuation splitting.
2. **BasicTokenizer** (on non-special chunks):
   - **Clean**: Drop code points `cp == 0`, `cp == 0xFFFD`, and control/format/private-use/surrogate/unassigned categories (`Cc, Cf, Co, Cs, Cn`), **preserving** `\t`, `\n`, `\r`. Map `\t`, `\n`, `\r`, `' '`, and Unicode `Zs` (`SPACE_SEPARATOR`) to `' '`.
   - **CJK Isolation**: Surround every CJK code point with `' '` (`' ' + ch + ' '`) for ranges: `0x4E00..0x9FFF`, `0x3400..0x4DBF`, `0x20000..0x2A6DF`, `0x2A700..0x2B73F`, `0x2B740..0x2B81F`, `0x2B820..0x2CEAF`, `0xF900..0xFAFF`, `0x2F800..0x2FA1F`.
   - **Whitespace Split**: Split on Python/Java whitespace characters.
   - **Lowercase + Accent Strip** (`do_lower_case = true`): Lowercase (`Locale.ROOT`), normalize to Unicode **NFD**, and remove all Unicode `Mn` (`NON_SPACING_MARK`) code points.
   - **Punctuation Split**: Split tokens into single-character punctuation tokens and contiguous non-punctuation runs for ASCII ranges `33..47`, `58..64`, `91..96`, `123..126` or Unicode General Category `P*` (`Pc, Pd, Ps, Pe, Pi, Pf, Po`).
   - **Dart/Flutter Parity Warning**: Dart's standard library does NOT include Unicode NFD normalization or General Category (`Zs`, `Mn`, `Cc..Cn`, `P*`) tables. The Dart port MUST bundle an exact NFD + Unicode category lookup (or FFI/ICU bridge) validated bit-for-bit on all 100 chapters in `golden_tokenizer_cases.json` (which includes accented characters like `Café naïve`, control chars, fullwidth punctuation, and rare CJK).
3. **Greedy WordPiece** (`max_input_chars_per_word = 100`):
   - If `word.length > 100`, return `["[UNK]"]`.
   - Greedily match longest substring `word[start:end]` (with `"##"` prefix when `start > 0`) present in `vocab`. If any position fails to match, return `["[UNK]"]`.

### 4.3 Deterministic `pack_chapter` Packing Specification

Verified identically across [tokenizer.py](file:///Users/macbook/Documents/project/reader/ml/model/tokenizer.py#L251-L451) and [V9Tokenizer.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9Tokenizer.kt#L167-L401) (`max_seq_len >= 4`, `max_paras >= 1`):

1. **Step 1 — Context Initial Caps (`160`)**:
   - `prev_toks`: `encode(prev_tail)` keeping the **last `<= 160`** tokens (`prev_toks[-160:]`, or `[]` if null/empty).
   - `next_toks`: `encode(next_head)` keeping the **first `<= 160`** tokens (`next_toks[:160]`, or `[]` if null/empty).
   - `slots`: Each paragraph `i` becomes `(origRange = [i, i+1), tokens = encode(paragraphs[i]))`.
2. **Step 2 — Greedy Short-Paragraph Merge up to `max_paras = 96`**:
   - While `slots.size > max_paras`: scan `i in 0 .. slots.size - 2`, pick adjacent pair `(i, i+1)` minimizing the 3-tuple:
     `key(i) = (len[i] + len[i+1], max(len[i], len[i+1]), i)`
     (smallest combined length, tie-break smallest longer neighbor, tie-break leftmost index `i`).
   - Replace `slots[i]` with concatenated `tokens` and merged range `[left.start, right.end)`, remove `slots[i+1]`.
   - Let `num_paras = slots.size` (`P`), `overhead = 2 + num_paras` (`[CTX_PREV]`, `[CTX_NEXT]`, and `P × [PARA]`).
3. **Step 3 — Sequence Budget Enforcement (`max_seq_len`)**:
   - Compute `total_len = overhead + len(prev_toks) + sum(len(slot.tokens)) + len(next_toks)`.
   - If `total_len > max_seq_len`: shrink context caps from `160` to `120`: `prev_toks = prev_toks[-120:]`, `next_toks = next_toks[:120]`. Recompute `total_len`.
   - If STILL `total_len > max_seq_len`:
     - Extreme tiny-budget guard: if `overhead + len(prev_toks) + len(next_toks) > max_seq_len`, let `ctx_budget = max(0, max_seq_len - overhead)`, `prev_cap = min(len(prev_toks), ctx_budget ~/ 2)`, `next_cap = min(len(next_toks), ctx_budget - prev_cap)`, slice `prev_toks[-prev_cap:]` and `next_toks[:next_cap]`.
     - Compute `para_budget = max(0, max_seq_len - overhead - len(prev_toks) - len(next_toks))`.
     - If `num_paras > 0`, run proportional allocation (`min_tokens_per_para = 8`):
       1. If `budget <= 0`, all slots become `[]`. If `sum(lengths) <= para_budget`, keep all.
       2. `base[i] = min(lengths[i], 8)`. If `sum(base) <= para_budget`, `alloc = base` and `rem_budget = para_budget - sum(base)`; else `alloc = [0]*P` and `rem_budget = para_budget`.
       3. `needs[i] = lengths[i] - alloc[i]`. If `rem_budget > 0` and `total_need = sum(needs) > 0`: compute using **64-bit integer arithmetic** `numer = rem_budget * needs[i]`, `extra = numer ~/ total_need`, `rem[i] = numer % total_need`, `alloc[i] += extra`.
       4. Distribute `leftover = rem_budget - sum(extra)` (`+1` each where `alloc[idx] < lengths[idx]`) sorted by `(-rem[idx], idx)` (largest remainder first, smallest index tie-break).
       5. Slice each `pt` with `cap = alloc[i]`: if `len(pt) > cap`, `head_len = (cap * 6 + 9) ~/ 10` (`ceil(0.6 * cap)`), `tail_len = cap - head_len`, emit `pt[:head_len] + pt[len(pt)-tail_len:]` (or `pt[:head_len]` if `tail_len == 0`).
4. **Step 4 — Assembly & Optional Padding**:
   - Emit `[CTX_PREV]` (`seg=1`) + `prev_toks` (`seg=1`), then for each slot record `para_positions[slotIdx] = cursor` and emit `[PARA]` (`seg=2`) + `slot.tokens` (`seg=2`), then emit `[CTX_NEXT]` (`seg=3`) + `next_toks` (`seg=3`).
   - `attention_mask = 1` for all emitted tokens (`actual_seq_len`); `para_mask = 1.0f` for all `actual_num_paras`.
   - If `pad_to_max_len` / `pad_to_max_paras` are `true`, zero-pad tails with `[PAD]=0`, `attention_mask=0`, `segment_ids=0`, `para_positions=0`, `para_mask=0.0f`.

### 4.4 Decision 3: Raw Clean Text to `analyzeChapter` vs `V9EntityDesensitizer` for HippoRAG

- **Model Inference Input (`analyzeChapter`)**: `V9CognitiveChapterValidator.evaluateChapterNeural` ([L166-L186](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9CognitiveChapterValidator.kt#L166-L186)) splits `quality.cleanText` by newline (`trim()`, filter non-empty via `splitCleanParagraphs`) and feeds **raw clean text** (`prevTail` = last `600` chars of previous usable non-duplicate chapter, `paragraphs`, `nextHead` = first `600` chars of next usable chapter) directly into `V9ChapterAnalyzer.analyzeChapter`. **Do NOT desensitize primary text before runtime ONNX inference** (aligned with [train_student.py](file:///Users/macbook/Documents/project/reader/ml/train/train_student.py#L491-L497) and [calibrate.py](file:///Users/macbook/Documents/project/reader/ml/train/calibrate.py#L199), preserving full semantic retrieval signal for `r_book` on POV cutaways; `analyzeParagraphsDesensitized` is an offline diagnostic/dual-view utility only).
- **Entity Extraction for HippoRAG (`V9HippoRagGraph.extractChapterEntities`)**: Runs on raw `quality.cleanText` ([V9HippoRagGraph.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9HippoRagGraph.kt#L374-L400)) and takes the union of:
  1. `V8BookCastProfile.extractStrongEntityNames(text, minRawHits = 1)`
  2. `V8BookCastProfile.extractRecurringFramedEntities(text, minFrameHits = 2)`
  3. `V8WorldFingerprint.extractWorldTerms(text)` filtered to categories `{ORG, LOCATION, TECHNIQUE, ARTIFACT, QUOTED_TERM}`, stripping `"alnum:"` prefix and keeping `length >= 2`
  4. `V9EntityDesensitizer().extractEntities(text).keys` (1:1 port of [entity_desensitizer.py](file:///Users/macbook/Documents/project/reader/ml/data/entity_desensitizer.py) extracting domain-agnostic `PER`/`LOC`/`ORG` via dialogue-speaker/object/vocative frames, honorifics, translit/alnum, and loc/org suffixes + cohesion filters)
  5. `SHORT_ACTION_SUBJ_RE` matches `(?:^|[，。！？；：“”‘’「」『』\s])([\u4e00-\u9fff]{2,3})(?=(?:点头|摇头|起身|转身|皱眉|抱拳|拱手))` not in `V8BookCastProfile.V5_STOP_WORDS`, re-validated via `extractStrongEntityNames("${cand}说道", minRawHits = 1)`.

---

## 5. `V9BookMemorySnapshot` (`NV9M` v1) Binary Persistence Format

Verified byte-for-byte in [V9BookMemorySnapshot.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9BookMemorySnapshot.kt#L94-L614) and [V9BookMemoryFileStore.kt](file:///Users/macbook/Documents/project/reader/app/src/main/java/com/ldp/reader/source/V9BookMemoryFileStore.kt#L18-L169):

### 5.1 Storage Key, File Naming & Eviction Policy

- `bookKey = "${sourceKey.trim()}\n${title.trim()}\n${author.trim()}"` ([V9CognitiveChapterValidator.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9CognitiveChapterValidator.kt#L659-L661)).
- Filename: `${sha256Hex(bookKey)}.nv9m` inside `source_engine_book_memory_v9/`.
- Persistence: Written only when `confirmedChapterCount > 0`. Atomic save via `.tmp` write + `flush` + `fsync` + `ATOMIC_MOVE` (`REPLACE_EXISTING`), self-verified via `fromBytes` prior to write, and quarantined (deleted) on corrupt `load`.
- LRU Pruning: `DEFAULT_MAX_FILES = 128`, `DEFAULT_MAX_TOTAL_BYTES = 8 * 1024 * 1024` (8 MiB), ordered by file `lastModified()`.

### 5.2 Outer Framing Header (Big-Endian)

**Endianness**: **ALL** integers, shorts, IEEE-754 `float16` bits, and IEEE-754 `float32` floats are **`BIG_ENDIAN`**.  
**Checksum Note**: There is **NO explicit CRC32 header or trailer field** in `"NV9M"` v1. Integrity relies on the magic/version/flag header, RFC 1950 zlib framing (which embeds an Adler-32 checksum verified by `Inflater`), exact `expectedUncompressedSize` length check, finite-float validation, graph index bounds, and strict EOF check (`!buf.hasRemaining()` and `inflater.bytesRead == compressedLen`).

| Byte Offset | Size | Type | Field / Constraint |
|---:|---:|---|---|
| `0..3` | 4 B | `byte[4]` | Magic `"NV9M"` (`0x4E, 0x56, 0x39, 0x4D`) |
| `4..5` | 2 B | `uint16` | `FORMAT_VERSION = 1` |
| `6` | 1 B | `uint8` | Compression flag: `0 = FLAG_RAW`, `1 = FLAG_ZLIB` (standard zlib RFC 1950 via `Deflater(BEST_COMPRESSION)`, used iff `compressed.size + 4 < raw.size`) |
| `7..10` *(only if flag == 1)* | 4 B | `int32` | `expectedUncompressedSize` (`52,520 <= size <= 524,288`) |
| `7..end` *(raw)* or `11..end` *(zlib)* | variable | `byte[]` | Uncompressed or RFC-1950 zlib-compressed payload (raw max `524,288` B = `512 KiB`). Typical on-disk compressed size is ~20–38 KiB (~36 KiB typical, `< 60 KiB` worst case). |

### 5.3 Uncompressed Payload Layout (`BASE_FIXED_PAYLOAD_BYTES = 52,520` + `graphBytes`)

| Offset (Uncompressed) | Size (Bytes) | Field | Encoding & Validation |
|---:|---:|---|---|
| `0` | 4 | `confirmedChapterCount` | `int32 >= 0` |
| `4` | 4 | `lastConfirmedChapterIndex` | `int32` (`-1` if none) |
| `8` | 4 | `memStyle.length` | `int32 == 3072` (`8 * 384`) |
| `12` | 6,144 | `memStyle` (`M_style`, 8×384) | `3072 × uint16` IEEE-754 binary16 (finite) |
| `6,156` | 4 | `memPlot.length` | `int32 == 6144` (`16 * 384`) |
| `6,160` | 12,288 | `memPlot` (`M_plot`, 16×384) | `6144 × uint16` IEEE-754 binary16 (finite) |
| `18,448` | 4 | `styleCentroid.length` | `int32 == 128` |
| `18,452` | 512 | `styleCentroid` (`128`) | `128 × float32` (finite) |
| `18,964` | 4 | `tttState.stepCount` | `int32 >= 0` |
| `18,968` | 4 | `tttState.w1.length` | `int32 == 8192` (`128 * 64`) |
| `18,972` | 16,384 | `tttState.w1` (`W1`, 64×128) | `8192 × uint16` IEEE-754 binary16 (finite) |
| `35,356` | 4 | `tttState.b1.length` | `int32 == 64` |
| `35,360` | 256 | `tttState.b1` (`b1`, 64) | `64 × float32` (finite) |
| `35,616` | 4 | `tttState.w2.length` | `int32 == 8192` (`64 * 128`) |
| `35,620` | 16,384 | `tttState.w2` (`W2`, 128×64) | `8192 × uint16` IEEE-754 binary16 (finite) |
| `52,004` | 4 | `tttState.b2.length` | `int32 == 128` |
| `52,008` | 512 | `tttState.b2` (`b2`, 128) | `128 × float32` (finite) |
| `52,520` | `graphBytes` (`>= 8`) | `hippoGraph` | See Section 5.4 below |

**Important Momentum Persistence Note**: Titans gradient momentum buffers `mW1`, `mb1`, `mW2`, `mb2` are **NOT** serialized in `V9TitansState` / `"NV9M"` v1. On `V9TitansFastWeightMemory.fromState`, all 4 momentum buffers start at `0.0f` while `stepCount` is restored from disk (so subsequent updates still execute the `stepCount > 0` EMA formula `beta * 0 + (1 - beta) * clippedGrad`). Also `pendingQueue` (`M_pending`) is **never** persisted to the snapshot.

### 5.4 HippoRAG Compact Graph Binary Encoding (Starts at Byte `52,520`)

1. `nodeCount`: `int32` (`0 <= nodeCount <= 4096`).
2. Repeat `nodeCount` times:
   - `nameLen`: `int32` (`1 <= nameLen <= 1024`)
   - `nameBytes`: `nameLen` UTF-8 bytes (decoded string MUST be non-blank and unique)
   - `stateOrd`: `uint8` (`0 = MAIN`, `1 = PENDING`)
   - `hasBranch`: `uint8` (`0` or `1`; MUST be `0` if `stateOrd == 0`, and `1` if `stateOrd == 1`)
   - *(only if `hasBranch == 1`)* `branchLen`: `int32` (`1 <= branchLen <= 1024`) followed by `branchLen` UTF-8 bytes (non-blank)
   - `lastSeenChapterIndex`: `int32`
   - `hitCount`: `int32 >= 0`
3. `edgeCount`: `int32` (`0 <= edgeCount <= 65536`).
4. Repeat `edgeCount` times (`12` bytes each):
   - `u`: `int32` (`0 <= u < nodeCount`)
   - `v`: `int32` (`0 <= v < nodeCount`, `u != v`)
   - `weight`: `float32` (finite and `> 0.0f`)

### 5.5 IEEE-754 Binary16 (`float16`) Exact Bit Conversion

Dart `dart:typed_data` lacks native `Float16List`, so Dart MUST implement the exact `floatToHalf` / `halfToFloat` bit-manipulation from [V9BookMemorySnapshot.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9BookMemorySnapshot.kt#L466-L526):
- Round-to-nearest-even for normal values (`valBits >= 0x3880_0000`); overflow clamping at `valBits >= 0x477F_F000` -> `0x7C00` (Inf, rejected by `isFinite()` guard on write/read); subnormal shifting for `0x3300_0000 <= valBits < 0x3880_0000`; underflow to signed zero below `0x3300_0000`.

---

## 6. Cognitive Engine Equations & State Machine Rules

### 6.1 Titans Fast-Weight Residual MLP (`V9TitansFastWeightMemory`)

Verified in [V9TitansFastWeightMemory.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9TitansFastWeightMemory.kt#L8-L408):

- **Dimensions & Mapping** (`128 -> 64 -> 128`, `x = analysis.styleVec`, `target = analysis.tttEmbed`):
  $$z_1 = W_1 x + b_1 \in \mathbb{R}^{64}, \quad s = \sigma(\text{clip}(z_1, -60, 60)), \quad h = z_1 \odot s$$
  $$\hat{y} = f_W(x) = x + W_2 h + b_2 \in \mathbb{R}^{128}$$
  where $W_1$ is row-major `[64, 128]` (`j * 128 + i`) and $W_2$ is row-major `[128, 64]` (`o * 64 + j`).
- **Cold-Start Initialization**:
  - $b_1 = \mathbf{0}$, $W_2 = \mathbf{0}$, $b_2 = \mathbf{0}$, `stepCount = 0` (so $f_W(x) = x$ exact identity).
  - $W_1[k] = (\text{nextFloat}() \cdot 2 - 1) \cdot \sqrt{\frac{6}{128 + 64}}$ using `java.util.Random(0x5639_5454L)`!
  - **Dart Cold-Start Parity Warning**: `dart:math.Random` does NOT match `java.util.Random`. For bit-for-bit parity on chapter 1 cold-start, Dart MUST implement Java's 48-bit LCG:
    `seed = (0x56395454 ^ 0x5DEECE66D) & ((1 << 48) - 1)` and per element `seed = (seed * 0x5DEECE66D + 0xB) & ((1 << 48) - 1); nextFloat = (seed >> 24) / 16777216.0`.
- **MSE Loss & Analytic Gradients** (`float64` reductions, `eps = 1e-6f`):
  $$\ell = \frac{1}{128} \sum_{o=0}^{127} (\hat{y}_o - y_o)^2$$
  $$dY_o = g_{b_2, o} = \frac{2}{128}(\hat{y}_o - y_o), \quad g_{W_2}[o, j] = dY_o \cdot h_j$$
  $$dH_j = \sum_{o=0}^{127} W_2[o, j] \cdot dY_o, \quad g_{b_1, j} = dH_j \cdot s_j \bigl(1 + z_{1, j}(1 - s_j)\bigr), \quad g_{W_1}[j, i] = g_{b_1, j} \cdot x_i$$
- **Gradient Clipping (`maxGradNorm = 10.0f`)**:
  - Let $g_{\text{norm}} = \|\nabla \ell\|_2$. If $g_{\text{norm}} > 10.0$, $\tilde{g} = \frac{10.0}{g_{\text{norm}} + 10^{-6}} \nabla \ell$, else $\tilde{g} = \nabla \ell$.
- **Momentum Cosine & Non-Mutating 1-Step Trial Probe** (`learningRate = 16.0f`, `momentumBeta = 0.70f`, `conflictCosThreshold = 0.05f`, `highSurpriseGradNorm = 0.03f`, `minOneStepLossDrop = 0.20f`):
  - **Momentum Cosine** (computed against **unclipped** $\nabla \ell$):
    $$\cos(\nabla \ell, S) = \begin{cases} 0 & \text{if } \text{stepCount} = 0 \text{ or } \|S\|_2 \le 10^{-6} \text{ or } g_{\text{norm}} \le 10^{-6} \\ \text{clip}\!\left(\frac{\langle \nabla \ell, S \rangle}{g_{\text{norm}} \|S\|_2}, -1, 1\right) & \text{otherwise} \end{cases}$$
  - **1-Step Trial Weights** (computed on copies using **clipped** $\tilde{g}$):
    $$S_{\text{trial}} = \begin{cases} \tilde{g} & \text{if } \text{stepCount} = 0 \\ \beta S + (1 - \beta)\tilde{g} & \text{if } \text{stepCount} > 0 \end{cases}, \qquad W_{\text{trial}} = W - \eta \, S_{\text{trial}}$$
  - $\ell_{\text{after}} = \ell(W_{\text{trial}}; x, y)$, $\quad \Delta_{\text{drop}} = \frac{\ell_{\text{before}} - \ell_{\text{after}}}{\ell_{\text{before}} + 10^{-6}}$.
  - **Immune Rejection Rule**:
    $$\text{immuneRejected} = (\text{stepCount} > 0 \land \|S\|_2 > 10^{-6}) \;\land\; (\cos(\nabla \ell, S) < 0.05) \;\land\; (g_{\text{norm}} \ge 0.03) \;\land\; (\Delta_{\text{drop}} < 0.20)$$
- **Commit Update**:
  - `S <- S_trial` (`clippedGrad` if `stepCount == 0`, else `0.70 * S + 0.30 * clippedGrad`), `W <- W - 16.0 * S`, `stepCount += 1`.

### 6.2 HippoRAG Personalized PageRank & Bridge Promotion (`V9HippoRagGraph`)

Verified in [V9HippoRagGraph.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9HippoRagGraph.kt#L20-L439):

- **Graph Maintenance**:
  - `DEFAULT_MAX_NODES = 256`, `DEFAULT_EDGE_DECAY_FACTOR = 0.85f`, `DEFAULT_MIN_EDGE_WEIGHT = 0.05f`.
  - Unique trimmed entities with `length >= 2` from a chapter form pairwise undirected edges (`w(u,v) += 1.0f`).
  - If `isMain == true` and an entity already existed as `PENDING`, it immediately flips to `MAIN` (`branchId = null`).
  - If `nodes.size > 256`: multiply every edge weight by `0.85f`, delete edges `< 0.05f`; if still `> 256`, evict nodes **not** in the current chapter sorted ascending by `(state == MAIN ? 1 : 0, hitCount, lastSeenChapterIndex, name)`.
- **Personalized PageRank (`damping = 0.85`, `iterations = 12`)**:
  - Let $N_{\text{main}}$ be the count of `MAIN` nodes. If $N_{\text{main}} = 0$, return all `0.0` scores and empty `convergedBranchIds`.
  - Teleport vector: $\tau[u] = \frac{1}{N_{\text{main}}}$ if $u \in \text{MAIN}$, else $0$. Initialize $r^{(0)} = \tau$.
  - For $t = 1 \dots 12$:
    - Accumulate dangling mass $D = \sum_{v:\deg(v)\le 0} r^{(t-1)}[v]$.
    - Diffuse non-dangling mass: $r^{(t)}[u] = \sum_{v \in \mathcal{N}(u)} \alpha \cdot r^{(t-1)}[v] \cdot \frac{w(v, u)}{\deg(v)}$.
    - Teleport reset + dangling redistribution onto `MAIN` nodes: $r^{(t)}[u] \mathrel{+}= (1 - \alpha + \alpha D) \cdot \tau[u]$.
  - Branch mass: $M_b = \sum_{i:\text{PENDING}(b)} r^{(12)}[i]$.
  - **Convergence / Bridge Promotion Condition**:
    $$\theta_{\text{PPR}} = \max\!\left(10^{-4},\; \frac{0.01}{N_{\text{main}}}\right), \qquad b \in \text{convergedBranchIds} \iff M_b \ge \theta_{\text{PPR}}$$

### 6.3 `V9ThreeStateBranchMachine` & Dual-Threshold Escalation (`1280 -> 4096`)

#### Step A: Dual-Threshold Borderline Escalation (`1280 -> 4096`)
In `V9NovelGuardModel.analyzeChapter` ([L272-L331](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9NovelGuardModel.kt#L272-L331)):
1. Pack at `maxSeqLen = thresholds.fastSeqLen` (`1280`) and run pass 1 (`usedFullResolution = false`).
2. Evaluate borderline gate:
   $$\text{isBorderline} = \Bigl(\max_i \text{paraContamProbs}[i] \in [\text{borderlineLow}, \text{borderlineHigh}]\Bigr) \;\lor\; \Bigl(\text{soupProb} \in [\text{borderlineLow}, \text{borderlineHigh}]\Bigr)$$
3. If `allowFullResolutionRetry && maxSeqLen < thresholds.fullSeqLen && isBorderline`:
   - Repack at `thresholds.fullSeqLen` (`4096`).
   - If `fullEncoded == fastEncoded` (chapter did not truncate at `1280`), skip pass 2 and return pass 1 (`usedFullResolution = false`).
   - Otherwise execute pass 2 at `4096` and return with `usedFullResolution = true`.

#### Step B: Chapter Observation Booleans (`V9CognitiveChapterValidator.applyObservation`)
Verified in [V9CognitiveChapterValidator.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9CognitiveChapterValidator.kt#L188-L268) (and identically mirrored in [calibrate.py](file:///Users/macbook/Documents/project/reader/ml/train/calibrate.py#L340-L366)):
- `hasStyleBaseline = (runningConfirmedCount > 0) && (||runningStyleCentroid||_2^2 > 1e-12)`
- `styleCos = hasStyleBaseline ? cos(styleVec, runningStyleCentroid) : 1.0f`
- `styleMatchProb = sigmoid(analysis.styleMatch)`
- `stylePasses`:
  - `true` if `forceWarmStartAnchor`
  - else if `!hasStyleBaseline`: `chapterProbs[1] < foreignChapterProbThreshold`
  - else: `styleCos >= styleCosineThreshold && styleMatchProb >= styleMatchProbThreshold && chapterProbs[1] < foreignChapterProbThreshold`
- `soupLow`: `forceWarmStartAnchor || (soupProb < soupProbThreshold && chapterProbs[3] < soupProbThreshold)`
- `contamCount = maxContiguousContamRun(paraContamProbs, paraContamThreshold)` (longest consecutive run `>= paraContamThreshold`)
- `hasMidSplice`: `!forceWarmStartAnchor && (chapterProbs[2] >= midSpliceProbThreshold || cutParaIndex != null || (N > 0 && contamCount >= max(2, N ~/ 4)))`
- `meanLocalProbe = mean(paraProbeSummary[:, 1])` (`0` if empty)
- `localCoherenceHealthy`: `forceWarmStartAnchor || (N > 0 && meanLocalProbe >= localCoherenceProbeMin && chapterProbs[4] < nonStoryProbThreshold)`
- `meanBookProbe = mean(paraProbeSummary[:, 0])` (`0` if empty)
- `plotFamiliar = forceWarmStartAnchor || (runningConfirmedCount == 0) || (entities ∩ hippoGraph.mainEntities() != ∅) || (meanBookProbe >= 0.25f)` (`NEURAL_PLOT_FAMILIAR_THRESHOLD = 0.25f`)

#### Step C: 3-State Transitions (`MAIN` / `SUSPENDED_BRANCH` / `CIRCUIT_BROKEN`)
Verified in [V9ThreeStateBranchMachine.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9ThreeStateBranchMachine.kt#L202-L418) (`creditWindow = 5`, `minTttLossDrop = 0.25f`, `alreadyConvergedLoss = 0.01f`):

1. Probe Titans: `probe = titansMemory.probe(styleVec, tttEmbed)`.
   `tttHealthy = !probe.immuneRejected && (titansMemory.steps == 0 || probe.lossBefore <= 0.01f || probe.oneStepLossDrop >= 0.25f)`.
2. **Hard Failure -> `CIRCUIT_BROKEN`**:
   - Triggered if `!stylePasses || !soupLow || !localCoherenceHealthy || hasMidSplice || probe.immuneRejected`.
   - Reason priority: `"style_mismatch"` -> `"mid_chapter_splice"` -> `"fragment_soup_high"` -> `"local_coherence_low"` -> `"titans_immune_rejected"`.
   - Action: Purge ALL pending branches from `hippoGraph` and `pendingQueue`; emit all `(pending chapters + current chapter)` sorted as `trippedChapterIndexes`; `M_style`, `M_plot`, `styleCentroid`, and Titans weights remain **unpolluted**.
3. **Direct Main (`plotFamiliar && tttHealthy`)**:
   - Collect `directBridgeBranchIds`: any pending branch sharing at least one entity with the current chapter.
   - Commit current chapter: `titansMemory.commitUpdate`, write `poolSlotsMean(memPlotNext, 16)` to `memPlot[memPlotCursor]`, `poolSlotsMean(memStyleNext, 8)` to `memStyle[memStyleCursor]`, advance cursors (`memPlotCursor = (confirmedCount) % 16`, `memStyleCursor = (confirmedCount) % 8`), increment `confirmedChapterCount`, update `lastConfirmedChapterIndex`.
   - Ingest entities to `hippoGraph(isMain = true)`.
   - Age existing pending items (`age += 1`), run HippoRAG PPR, promote `convergedBranchIds ∪ directBridgeBranchIds`, expire remaining branches with `max(age) >= creditWindow` (`5`).
   - Next state: `CIRCUIT_BROKEN` if `tripped` non-empty, else `SUSPENDED_BRANCH` if `pendingQueue` non-empty, else `MAIN`.
4. **Deferred Suspension (`!plotFamiliar || !tttHealthy`, passing all hard gates)**:
   - Assign `branchId = pendingQueue.lastOrNull()?.branchId ?: branchIdHint ?: "branch-${chapterIndex}"`.
   - Increment `age += 1` on existing pending records, append current record (`age = 1`), ingest entities into `hippoGraph(isMain = false, branchId)`. **Do NOT mutate `M_style`, `M_plot`, `styleCentroid`, or Titans weights yet.**
   - Run HippoRAG PPR:
     - If `branchId` converges: `promoteBranch(branchId)`, replay pending records sorted ascending by `chapterIndex` into `commitToMainMemory(..., memStyleCandidate = null)` (updates Titans + `M_plot`, does NOT overwrite `M_style`; `V9CognitiveChapterValidator` updates `runningStyleCentroid` via `updateRunningCentroid` for each promoted chapter).
     - If any remaining branch reaches `max(age) >= 5`: `purgeBranch(branchId)` and transition to `CIRCUIT_BROKEN` (`"credit_window_expired"`), marking all chapters in that branch `WRONG` retroactively.
     - Otherwise remain `SUSPENDED_BRANCH` (`INCONCLUSIVE` / `SUSPECT_RECHECK_REQUIRED`).
5. **Running Style Centroid Update**:
   - `centroid_new = L2_normalize(previousCount * currentCentroid + newStyleVec)` (computed in `float64`, `norm > 1e-12`).

---

## 7. `V9SurgicalChapterStitcher` Seam Verification & `±5` Alignment Protocol

Verified in [V9SurgicalChapterStitcher.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9SurgicalChapterStitcher.kt#L70-L519), [V9CrossSourceVerifier.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/V9CrossSourceVerifier.kt#L31-L462), and [SourceEngineReaderContentProvider.kt](file:///Users/macbook/Documents/project/reader/app/src/main/java/com/ldp/reader/source/SourceEngineReaderContentProvider.kt#L11855-L12192):

### 7.1 `V9StitcherConfig` Exact Constants

| Parameter | Default | Role |
|---|---:|---|
| `minHealthyPrefixParas` | `3` | Minimum clean non-blank prefix paragraphs required for `SUFFIX_GRAFT`. |
| `maxChapterIndexOffset` | `5` | `±5` chapter index/ordinal alignment window. |
| `paraContamThreshold` | `0.55f` | Contamination probability threshold initiating cut search. |
| `cleanPrefixMaxContamProb` | `0.35f` | Backward walk strips any prefix trailing paragraph with `contam >= 0.35f`. |
| `soupTriggerThreshold` | `0.45f` | `soupIndex >= 0.45f` triggers repair planning even without `cutParaIndex`. |
| `minLastAnchorParaSimilarity` | `0.35` | Minimum similarity between `A[k*-1]` and candidate `B[j]`. |
| `minAnchorScore` | `0.40` | Minimum weighted similarity across up to 3 trailing anchor paragraphs `A[k*-3..k*-1]`. |
| `minWholeReplaceTitleSimilarity` | `0.40` | Minimum title similarity when `nonBlankAnchors` is empty (`WHOLE_CHAPTER_REPLACE`). |
| `seamWindowRadiusParas` | `4` | Seam verification slice `[max(0, k* - 4) .. min(N, k* + 4))`. |
| `maxSeamContamProb` | `0.35f` | Maximum `max(paraContamProbs)` allowed in verified seam window. |
| `maxSeamSoupIndex` | `0.35f` | Maximum `soupProb` allowed in verified seam window. |

### 7.2 Protocol Steps for Cross-Platform Clients

1. **Repair Planning (`planRepair`)**:
   - Returns `NONE` if `!broken && soupIndex < 0.45f && cutParaIndex == null && no para >= 0.55f`.
   - `effectiveCut = cutParaIndex ?: indexOfFirst(paraContamProbs >= 0.55f)`.
   - Walk `prefixEnd` backward from `effectiveCut` while `paraContamProbs[prefixEnd - 1] >= 0.35f`.
   - If `prefixEnd >= 3`, non-blank paragraphs in `[0..prefixEnd-1]` `>= 3`, and `prefixEnd < paragraphs.size`: return `SUFFIX_GRAFT(healthyPrefixEndPara = prefixEnd)`. Otherwise return `WHOLE_CHAPTER_REPLACE`.
2. **Non-Mirror Filtering & `±5` Chapter-Index Alignment (`alignAlternateChapter`)**:
   - Reject any candidate that matches the primary source via `V8CrossSourceVerifier.areLikelyMirrorSources` (normalized host stripping `www./m./wap.`, `hostCoreStem` match `len >= 4`, or `sourceBrandStem` match `len >= 2`).
   - Enforce `abs(candidate.chapterIndex - effectivePrimaryOrdinal) <= 5` (`V9_CROSS_SOURCE_WINDOW_RADIUS = 5`). *(Note: When callers fetch across shifted catalogs—e.g., 10-chapter offset—`SourceEngineReaderContentProvider` and `V9CrossSourceVerifier` first gather candidates matching `±5` raw index OR matching normalized subtitle/ordinal and pass `proxyIndex = candOrdinal` so `alignAlternateChapter` rescues shifted genuine chapters without mis-killing.)*
   - Normalize paragraphs to `[a-z0-9\u4e00-\u9fff]` lowercase. Compute `paragraphSimilarity = 0.65 * ngramJaccard(n = min(4, minLen)) + 0.35 * multisetCharDice`.
   - For `SUFFIX_GRAFT`, scan `j in 0 .. B.lastIndex - 1` (requiring non-empty suffix `B[j+1..end]`):
     - Require `sim(A[k*-1], B[j]) >= 0.35`.
     - Weighted score over up to 3 trailing non-blank prefix anchors `(0.60 * s_0 + 0.25 * s_1 + 0.15 * s_2) / weightSum >= 0.40`.
     - Rank candidates by `0.85 * anchorScore + 0.15 * titleSim`.
   - For `WHOLE_CHAPTER_REPLACE`, require `titleSim >= 0.40` and rank by `0.75 * titleSim + 0.25 * ordinalBonus`.
3. **Seam Verification (`stitchAndVerify`)**:
   - `SUFFIX_GRAFT`: Splice `primary[0 .. k*-1] + alternate[j+1 .. end]`. Extract seam window `[max(0, k*-4) .. min(N, k*+4))`.
   - `WHOLE_CHAPTER_REPLACE`: Verify full `alternateParagraphs`.
   - Run `V9ChapterAnalyzer.analyzeChapter(prevTail = null, paragraphs = seamWindow, nextHead = null, memStyleIn, memPlotIn)`:
     - `cutTriggered = (cutParaIndex != null) || (maxContam >= th.paraContamThreshold) || (chapterProbs[1] >= th.foreignChapterProbThreshold) || (chapterProbs[2] >= th.midSpliceProbThreshold)`.
   - Accept (`SUFFIX_GRAFTED` / `REPLACED_WHOLE_CHAPTER`) **ONLY IF** `!cutTriggered && seamContamProb <= 0.35f && soupIndex <= 0.35f`. On failure, return `REJECTED` (`stitchedText = null`) with zero silent fallback.

---

## 8. Cross-Platform Parity Verification Checklist (Dart / Flutter Adoption)

Before enabling `novel-guard-v9-onnx` in Flutter `novel` (墨舟), all 5 verification gates MUST pass:

1. **Tokenizer Bit-for-Bit Gate ([golden_tokenizer_cases.json](file:///Users/macbook/Documents/project/reader/ml/model/golden_tokenizer_cases.json))**:
   - Load `ml/model/vocab.txt` (`12,000` lines; assert special IDs `0..7` & `100..103`).
   - Run all `100` golden cases at BOTH `max_seq_len = 1280` and `max_seq_len = 4096` (`max_paras = 96`, `pad = false`).
   - Assert **100% bit-exact equality** on `actual_seq_len`, `actual_num_paras`, `input_ids`, `attention_mask`, `segment_ids`, `para_positions`, `para_mask`, and `para_spans`.
2. **Entity Desensitizer Bit-for-Bit Gate ([golden_entity_cases.json](file:///Users/macbook/Documents/project/reader/ml/data/golden_entity_cases.json))**:
   - Run all `100` stratified cases with `paragraphs` + `context_texts`.
   - Assert exact `PER` (`595`), `LOC` (`161`), and `ORG` (`61`) entity sets and exact `desensitized_paragraphs` string equality (`0` mismatches).
3. **ORT FP32 / INT8 Numerics & Dynamic Shape Smoke Gate ([export_onnx.py](file:///Users/macbook/Documents/project/reader/ml/model/export_onnx.py#L181-L249), [V9NovelGuardModelTest.kt](file:///Users/macbook/Documents/project/reader/source-engine/src/test/kotlin/com/ldp/reader/sourceengine/content/v9/V9NovelGuardModelTest.kt))**:
   - Verify exact 7 input names and 11 output names on ORT Mobile `OrtSession`.
   - Reuse a single `OrtSession` sequentially across `L=512`, `L=1024`, `L=1280`, `L=4096`, and `P=1..96` (confirming `mem_pattern=false` & `cpu_arena=false` succeed without shape crashes or memory retention).
   - Compare Dart ORT Mobile output tensors against Python/JVM ORT FP32 & INT8 smoke vectors:
     - PyTorch vs ONNX FP32 `max_abs < 1e-4` across all 11 tensors.
     - ONNX FP32 vs INT8 `cosine(style_vec) > 0.99` and `cosine(ttt_embed) > 0.99`; `F1 drop < 0.005`, `clean_fpr <= 0.02`.
     - Verify `> 96` paragraph un-merging maps `paraContamProbs`, `paraGainPreds`, `paraProbeSummary` back to original paragraph count, and `cutParaIndex` resolves `NO_CUT` at index `P`.
     - Verify borderline `1280 -> 4096` retry triggers iff truncated and `maxContam` or `soupProb` lies in `[borderlineLow, borderlineHigh]`, and empty `paragraphs` short-circuits to `NON_STORY_OR_STUB = 1.0f`.
4. **Titans, HippoRAG & Branch FSM Parity Gate**:
   - Verify cold-start Java LCG `W1` produces `f_W(x) == x` (`tol <= 1e-6`) and exact finite-difference gradients (`tol <= 5e-4`), `probe()` is non-mutating, `lossAfter` matches post-`commitUpdate` loss (`tol <= 1e-5`), and opposing foreign vector triggers `immuneRejected = true` while aligned POV switch passes.
   - Verify HippoRAG PPR (`damping=0.85`, `iterations=12`) keeps isolated `PENDING` branch unpromoted until a `MAIN` entity bridge yields `branchScore >= max(1e-4, 0.01 / mainCount)`, and `creditWindow = 5` trips `CIRCUIT_BROKEN` without polluting `M_style`, `M_plot`, or `W1/W2`.
5. **Cross-Language `NV9M` Binary Snapshot Interop Gate**:
   - Deserialize a Kotlin-generated `.nv9m` snapshot (both compressed `flag=1` and raw `flag=0`, including `MAIN` + `PENDING` HippoGraph nodes/edges) in Dart, re-serialize in Dart, and deserialize back in Kotlin: verify exact `confirmedChapterCount`, `lastConfirmedChapterIndex`, `stepCount`, `hippoGraph`, `float32` tolerance `1e-6`, `float16` tolerance `2e-3`, and strict rejection of corrupt magic/version/flag/truncated/trailing-byte payloads.
