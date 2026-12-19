# V9 Cognitive Wrong-Chapter Detection Engine — Verification & Cutover Report

**Branch:** `dev`  
**Bundle Stamp:** `novel-guard-v9-v3-stage2c-early-l1011`  
**Model Artifact:** `app/src/main/assets/novel-guard-v9-onnx/model_quantized.onnx` (`183,224,187` bytes / `174.74 MiB`) + `config.json` (`8,951` bytes) + `vocab.txt` (`53,514` bytes)  
**Legacy BGE Cutover:** `app/src/main/assets/bge-small-zh-v1.5-onnx/` removed (V8 Kotlin classes & tests retained intact for fallback/reference).

---

## 1. Executive Summary & Architecture

`NovelGuardNet` (`V9-v3 Stage 2c`, `stage2_early.pt` step 100) is a **12-layer / 768-dim** pure-offline ONNX cognitive chapter guard replacing the legacy `bge-small-zh-v1.5-onnx` static retrieval encoder.

Key architectural properties:
- **Selective mixed precision INT8 quantization (`--exclude-last-n-layers 2`)**: layers `0..9` quantized to INT8, layers `10..11` kept in FP32 to eliminate quantization regression (`binary_f1_drop = 0.0` on both Pass-1 and Pass-2 validation).
- **Decoupled cache & local inference pipeline**:
  - **System 1 (`SourceEngineLocalChapterDownloader`)**: network-only downloader persisting `.txt` chapters into the shared reader cache while yielding to foreground reads (`waitForForegroundNetworkIdle`) and honoring toggle-OFF cancellation.
  - **System 2 (`SourceEngineV9LocalInferenceEngine`)**: 100% network-free local cache consumer running `V9CognitiveChapterValidator` sequentially with persistent `V9BookMemoryFileStore` snapshots (`~39–54 KB`, pinned anchor slots + Titans fast-weight memory + HippoRAG entity graph + 3-state branch machine `MAIN / SUSPENDED_BRANCH / CIRCUIT_BROKEN`).
- **Paragraph-level surgical repair & cross-source arbitration**: `V9SurgicalChapterStitcher` and `V9CrossSourceVerifier` align alternate sources and verify grafted seams without blocking foreground pagination.
- **Asset alignment**: `foreign_log_odds_threshold = 5.5` (and `cold_start_foreign_log_odds_threshold = 100.0`) calibrated identically between Python (`ml/train/calibrate.py`) and Kotlin (`V9NovelGuardModel.kt`, `V9CognitiveChapterValidator.kt`).
- **Post-swap unit tests**: `./gradlew :source-engine:test :app:testDebugUnitTest --offline --max-workers=2` passed with `0` failures after removing `bge-small-zh-v1.5-onnx/`.

---

## 2. Gate 5 Calibration & Quantization Parity (`calibrated_early_l1011`)

Calibrated strictly on validation data (`ml/data_cache_v3/val_full_chapter.jsonl`, `3,600` primary + `1,200` adaptive `L=2048` Pass-2 samples; zero test-set tuning, zero manual threshold overrides). Source: `app/src/main/assets/novel-guard-v9-onnx/config.json`.

| Metric | FP32 (`N=400`) | INT8 L10+L11 (`N=3,600`) | Full-Ch Pass-2 INT8 (`N=1,200`) | `prev_tail` Present (`N=2,107`) |
| :--- | :---: | :---: | :---: | :---: |
| `binary_anomaly_f1` | `0.7278` | `0.7176` | `0.6909` | `0.7210` |
| `chapter_macro_f1` | `0.9154` | `0.8999` | `0.8834` | `0.9127` |
| `clean_fpr` | `1.28%` | `1.92%` | `1.50%` | `1.01%` |
| `clean_contiguous_fpr` | `2.08%` | `1.39%` | `1.74%` | `0.41%` (`2/489`) |
| `clean_pov_cutaway_fpr` | `0.00%` | `2.78%` | `1.11%` | `2.45%` (`5/204`) |
| `soup_auc` / `soup_recall` | `0.9928` / `83.33%` | `0.9887` / `84.03%` | `0.9876` / `86.11%` | `0.9878` / `85.66%` |
| `para_contam_auc` | `0.9457` | `0.9475` | `0.9401` | `0.9594` |
| `cut_recall` / `cut_mae` | `84.42%` / `2.64` | `77.68%` / `2.31` | `68.16%` / `1.46` | `77.09%` / `2.46` |

- **PyTorch vs ONNX FP32 max abs diff:** `6.68e-06` (`< 1e-4` gate).
- **Quantization drop:** Pass-1 `binary_f1_drop = 0.0`, `macro_f1_drop = 0.00483 < 0.005`; Pass-2 `binary_f1_drop = 0.0`, `macro_f1_drop = 0.00157 < 0.005`.
- **Per-archetype trigger rates (Pass-1 INT8, `N=3,600`):** `NON_STORY_AND_STUB = 100.0%` (`216/216`), `MID_CHAPTER_SPLICE = 87.42%` (`535/612`), `VIP_FRAGMENT_SOUP = 86.11%` (`372/432`), `WHOLE_FOREIGN_CROSS_GENRE = 28.57%` (`72/252`), `WHOLE_FOREIGN_SAME_GENRE = 25.51%` (`101/396`), `WHOLE_FOREIGN_SAME_AUTHOR = 14.93%` (`43/288`).
- **Zero-context separability (`wf_noctx_val`, `N=500`):** `anom_prob_auc = 0.9285`, `style_match_auc = 0.9320`, `clean_fpr = 2.40%`.
- **Cold-start validation (`cold_start_val`, `200` clean + `200` foreign):** `clean_fpr = 2.00%`, `binary_anomaly_f1 = 0.2857`.
- **Adaptive length caps:** `fast_seq_len = 1280`, `full_seq_len = 2048`, `max_paras = 96`.

---

## 3. Dual 80+8 Blind Probes (Stage 2c `calibrated_early_l1011`)

| Probe | Books (Span + Full) | Total Chs | Overall Acc | Overall F1 | Overall FPR | Complete Clean FPR (Q1–Q4) | Complete Late Anom | Blind Splice `within±1` / MAE | CPU Latency p50 / p90 / mean |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **Probe A** (Frozen `Blind-1000` + `Complete-150`) | `80 + 8` | `2,425` | `89.86%` | `0.6144` | `8.24%` | `7.85%` (`1.41/4.30/12.83/12.95%`) | `45.83%` (`11/24`) | `100.0%` (`55/55`) / `0.09p` | `1060.8 / 1079.4 / 1175.7 ms` |
| **Probe B** (Clean `Blind-v2` + `Complete-v2`) | `80 + 8` | `2,044` | `94.28%` | `0.7636` | `2.36%` | `1.23%` (`2.11/0.62/1.53/0.62%`) | `70.83%` (`17/24`) | `98.31%` (`58/59`) / `0.17p` | `1061.5 / 1085.8 / 1215.5 ms` |

- Note on Probe A: raw frozen corpora include known fragment-soup chapters and truncated `wxscs.com` chapters; stratified Probe A Tier 2 clean-novel Complete-150 (`8b / 1,565 chs`) reached `0.96%` clean FPR, and live wrong-chapter soup recall was `100.0%` (Complete `116/116`, Blind `24/24`).
- Probe B first-80 slice contained `0` `wxscs.com` chapters; full-scale coverage of all `628` `wxscs.com` books was run in Wave C below.

---

## 4. Wave C Full-Scale Blind Benchmark (`Blind-1000 v2` + `Complete-v2`)

Run: `1,007` eligible `Blind-v2` span books + `24` `Complete-v2` full books (`15,604` scored chapters, `22,725` ONNX inferences, `elapsedMs = 9,551,512` = `2h 39m 16s`, `BUILD SUCCESSFUL`).

### 4.1 Overall Summary

| Subset | N | Accuracy | F1 | Precision | Recall | FPR | TP / FP / FN / TN |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **Combined Overall** | `15,604` | **`90.82%`** | `0.7411` | `0.8405` | `0.6628` | **`3.11%`** | `2050 / 389 / 1043 / 12122` |
| **Blind-v2 Spans (`1,007` books)** | `9,018` | `85.43%` | `0.7521` | `0.8745` | `0.6597` | `4.77%` | `1993 / 286 / 1028 / 5711` |
| **Complete-v2 Clean Seq (`24` books)** | `6,514` | `98.42%` | — | — | — | **`1.58%`** | `0 / 103 / 0 / 6411` |
| **Complete-v2 Late-Book Anomaly (`24` books)** | `72` | `79.17%` | **`0.8837`** | `1.0000` | `0.7917` | `0.00%` | `57 / 0 / 15 / 0` |

- **JVM CPU latency (`22,725` inferences, 4 workers × 2 threads):** `p50 = 1181.5 ms`, `p90 = 3363.1 ms`, `mean = 1444.2 ms`, `max = 4824.0 ms`.
- **Snapshot stats (`Complete-v2`):** `141` saves, `117` reloads, `mean = 53,294` bytes, `max = 53,859` bytes; `skippedMetaNoticeOrStubChapters = 21`, `skippedQualityGateChapters = 15`.

### 4.2 Complete-v2 Q1–Q4 Stability, Length Buckets & Splice Localization

- **Quartile clean FPR:** `Q1 = 1.89%` (`31/1640`), `Q2 = 1.05%` (`17/1625`), `Q3 = 1.29%` (`21/1631`), `Q4 = 2.10%` (`34/1618`) — drift `Q4 - Q1 = +0.21%` (flat, no late-book memory collapse).
- **Length buckets:** `epic` (`4` books, `2,808` clean chs): **`0.50%` FPR** (`14/2808`); `medium` (`20` books, `3,706` clean chs): `2.40%` FPR (`89/3706`).
- **Late-book splice localization (`24` attempts):** `19` detected wrong, `17` cut predicted, **`exact = 82.35%` (`14/17`)**, **`within±1 = 100.0%` (`17/17`)**, `endToEndWithin1 = 70.83%`, `MAE = 0.18 paras / 3.06 chars`.

### 4.3 Blind-v2 By Archetype & Cold-Start Ch.800

| Archetype | N | Recall / Trigger Rate | FPR |
| :--- | :---: | :---: | :---: |
| `span_mid_clean` | `3,993` | — | `4.43%` (`177/3993`) |
| `span_tail_clean` | `1,000` | — | `5.30%` (`53/1000`) |
| `span_mid_author_note` | `1,004` | — | `5.58%` (`56/1004`) |
| `span_mid_splice` | `1,007` | `74.98%` (`755/1007`) | — |
| `span_vip_soup` | `1,007` | `64.35%` (`648/1007`) | — |
| `span_whole_foreign_cross_genre` | `504` | `64.29%` (`324/504`) | — |
| `span_whole_foreign_same_genre` | `503` | `52.88%` (`266/503`) | — |

- **Blind-v2 splice localization (`1,007` attempts):** `755` detected wrong, `688` cut predicted, `exact = 82.70%` (`569/688`), **`within±1 = 95.06%` (`654/688`)**, `within±2 = 671/688`, `MAE = 0.34 paras / 8.93 chars`.
- **Cold-Start Ch.800 (`999` books, zero prior memory):** `clean FPR = 3.20%` (`32/999`), `foreign recall = 17.82%` (`178/999`, `F1 = 0.3025`).
- **Branch suspension (`4,997` clean chs):** `174` ever suspended (`59` promoted to `MAIN`, `45` tripped, `70` unresolved).

### 4.4 Blind-v2 Per-Source Breakdown (`1,007` Books, All 6 Sources)

| Source | Books | Accuracy | F1 | Precision | Recall | FPR | `sp` | `soup` | `wfS` | `wfC` | Cold FPR / foR |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| `wxscs.com` | `628` | `85.66%` | `0.7569` | `0.8709` | `0.6693` | `4.97%` | `0.742` | `0.661` | `0.566` | `0.645` | `2.7%` / `18.7%` |
| `sangshixs.com` | `202` | `85.26%` | `0.7498` | `0.8764` | `0.6551` | `4.70%` | `0.757` | `0.629` | `0.444` | `0.709` | `4.1%` / `18.9%` |
| `kk169.la` | `126` | `84.86%` | `0.7385` | `0.8824` | `0.6349` | `4.30%` | `0.786` | `0.587` | `0.508` | `0.552` | `4.0%` / `11.9%` |
| `xbotaodz.info` | `41` | `85.40%` | `0.7440` | `0.9167` | `0.6260` | `2.92%` | `0.707` | `0.634` | `0.474` | `0.591` | `4.9%` / `17.1%` |
| `luoxiadushu.com` | `7` | `85.25%` | `0.7273` | `1.0000` | `0.5714` | `0.00%` | `0.714` | `0.571` | `0.333` | `1.000` | `0.0%` / `33.3%` |
| `m.2kk.la` | `3` | `72.00%` | `0.6316` | `0.6000` | `0.6667` | `25.00%` | `1.000` | `0.667` | `0.500` | `0.000` | `0.0%` / `0.0%` |

*(Note: in the frozen harness sequence `502 splice -> 503 soup -> 504 foreign`, consecutive steps share the same donor book, so an earlier miss lowers subsequent recall via cascading `prevTail` masking.)*

---

## 5. On-Device ARM64 Verification (`b46093e6` / `PKR110`)

- **Device:** `PKR110` (`SM8750`, Snapdragon 8 Elite, `MemTotal = 15,107.8 MiB`, rooted). All ADB/UI calls ran via MCP `ai-app-bridge`.
- **Background kill diagnosis:** Initial headless `am instrument` runs had no visible Activity (`cur=FGS`, `importance=125`), triggering ColorOS `osense.compress` (90% zram shrink) and `o-kill(502)`. Adding optional test arg `-e v9KeepForeground true` (launching `MainActivity` with `FLAG_KEEP_SCREEN_ON`) eliminated zram thrashing and completed cleanly (`OK (1 test)` in `118.705s`, empty crash log).

### 5.1 ARM64 Latency & PSS (`model_quantized.onnx` `174.74 MiB`, `threads=4`)

`beforePssMb = 206.9 MB`, `afterLoadPssMb = 541.2 MB` (with `MainActivity` live in foreground).

| `maxSeqLen` | Runs | `meanSeqLen` | `p50Ms` | `p90Ms` | `maxMs` | `meanMs` | `peakPssMb` | `totalPssMb` | `nativePssMb` | `vmHwmMb` |
| :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| `1024` | `20` | `1024.0` | **`765.71`** | `782.84` | `825.45` | `770.09` | `684.5` | `599.2` | `338.2` | `832.9` |
| `1280` | `20` | `1280.0` | **`1108.40`** | `1234.02` | `1280.61` | `1127.86` | `641.4` | `628.7` | `372.8` | `832.9` |
| `2048` | `10` | `2048.0` | **`2808.54`** | `2926.55` | `2928.84` | `2826.89` | **`742.0`** | `741.7` | `476.4` | `888.0` |

All tiers stay well below the `1,200 MB` 8 GB-phone safety ceiling (peak PSS `742.0 MB` at `L=2048`).

### 5.2 Memory-Store Persistence Parity & Live Reader UI E2E

- **Persistence canary (`verifiesBookMemoryFileStorePersistenceAndBlackRockParityOnArm64`):**
  - Pre-swap: `OK (1 test)` in `3.547s` (`fileBytes=39735`, `confirmed=4`, `styleCos=0.9819`, `branchState=MAIN`).
  - Post-swap (BGE removed): `OK (1 test)` in `3.662s` (`fileBytes=39735`, `confirmed=4`, `styleCos=0.9819`, `branchState=MAIN`).
- **Live Reader UI E2E** (evidence under conversation artifacts `v9_device_evidence_stage2c/`):
  - `01_bookshelf.png`: clean launch, searched and added `凡人修仙传` (忘语).
  - `02_reader_toggle_off.png`: `settings_smart_wrong_chapter_switch` confirmed `checked: false`; smooth page-curl turn; empty crash log; zero V9 model load/inference log lines.
  - `03_settings_toggle_on.png` / `04_reader_toggle_on.png` / `05_catalog_marks.png`: enabled `自动检查异常章节` (`checked: true`); smooth reading pagination with zero UI stall; catalog drawer displayed live progress `正在检查异常章节（2%）`; `BookContentProvider` logged continuous V9 local checks on chapters `12–89` (`~1.09s/chapter`, `branch=MAIN`, `soup=0.002–0.009`, `confirmed=44`, `memBytes=53188`, `normal=44 wrong=0`, zero crashes/ANRs).
  - Runtime memory during active live scanning: `TOTAL PSS = 876,721 KB` (`856.2 MB`, `Native Heap = 524,435 KB`, `SWAP PSS = 41 KB`).
  - Post-swap smoke (`06_post_swap_smoke.png`): clean launch and populated bookshelf on BGE-free APK, empty crash log.
  - Minor unrelated UI finding noted: on the bookshelf hero card, tapping the `开始` button did not open the reader while tapping the book cover opened it cleanly.

---

## 6. BGE Asset Cutover & APK Size Delta

| APK | Pre-Swap (with BGE + V9) | Post-Swap (V9 only) | Delta |
| :--- | :---: | :---: | :---: |
| `app-release.apk` | `232,559,733` B (`221.79 MiB`) | `216,229,205` B (`206.21 MiB`) | **`-16,330,528` B (`-15.57 MiB`)** |
| `app-debug.apk` | `367,320,006` B (`350.30 MiB`) | `367,319,738` B (`350.30 MiB`) | `-268` B (`unzip -l` confirmed zero BGE entries) |

`unzip -l` verified both `app-debug.apk` and `app-release.apk` contain zero `bge-small-zh-v1.5-onnx` files and only `assets/novel-guard-v9-onnx/{model_quantized.onnx, config.json, vocab.txt}`.

> **Externalized Model Hosting (Plan A)**: To keep the Git history lightweight and under GitHub's 100 MiB file limit, `app/src/main/assets/novel-guard-v9-onnx/model_quantized.onnx` (`183,224,187` bytes / `174.74 MiB`, SHA-256 `9d485921622334637d95f5c1b808740015674b51dfded249b51631c44515302c`) is `.gitignore`d and hosted on GitHub Release tag `v9-model-v3-stage2c-early-l1011` (`mobileAiDev/reader`). Metadata lives in `model_manifest.json`; run `./scripts/fetch_v9_model.sh` to download and verify locally (Gradle `:app:verifyV9ModelAsset` checks SHA-256 before `mergeDebugAssets` / `mergeReleaseAssets` and auto-fetches when online).

---

## 7. Known Limitations & Next Phase (Commit 2)

1. **Isolated single-chapter same-author/same-genre foreign swaps** remain conservative (`14.9%–28.6%` recall in validation; `17.8%` single-source cold-start Ch.800 recall) to protect legitimate POV cutaways (`0.41%` contiguous clean FPR). Real noisy book sources fail in contiguous tail clusters or soup/splice bursts where V9 is strongest (`79.2%–100%`).
2. **Sequential full-book scanning latency**: scanning a `1,500`-chapter book sequentially at `~1.1s/ch` takes ~27 minutes. **Commit 2** will refactor scheduling around V9's actual strengths via `V9DynamicProbePlanner`:
   - `P0` foreground read priority → `P1` probe bundle (anchors + focus window + mid/tail micro-windows + dense tail) → `P2` silent full-book cache from back to front.
   - Read-only `CleanBaselineSnapshot` isolation (`initialSnapshotOverride` + `persistSnapshot`) so jump/binary/expand probes never pollute book memory.
   - Reuse cached `V9ParagraphDiagnostic` cut/contam metadata in foreground repair and eliminate redundant inference on healthy books via Round-2 early stop (`~55–65` chapters for clean `1,000+` chapter books).

---

## 8. Commit 2: Dynamic Probe Planner, P1/P2 Full-Book Silent Cache & Foreground Diagnostic Reuse

### 8.1 Architecture Changes

1. **Read-only baseline snapshot isolation**:
   - `V9BookMemorySnapshot.deepCopy()`: isolated tensor/graph copy safe across repeated jump/binary/expand probes.
   - `V9CognitiveChapterValidator.validateCognitive(request, initialSnapshotOverride, persistSnapshotOverride)`: allows probe windows to evaluate against a frozen `CleanBaselineSnapshot` without mutating caller memory or overwriting disk snapshots.
   - `SourceEngineV8BgeModelProvider.useCognitiveValidatorRun(...)`: exposes the override-aware validator entry point.
2. **Adaptive long-book planner (`V9DynamicProbePlanner.kt`)**:
   - Short-book bypass (`< 80` chapters) keeps full sequential scanning unchanged.
   - Phase 0 safe-zone baseline (`<= 8` anchors, skipping leading prologue/notice titles) builds and persists the clean baseline snapshot.
   - Round 1 schedules up to 2 catalog title anomaly windows, active reading focus window, mid sentinel (`55%N`), mid-tail outposts (`N-180, N-110, N-65`), and dense tail block (`N-24..N-1`).
   - Round 2 extends dense tail backwards (`N-48..N-25`) when Round 1 is clean and early-stops healthy within `<= 75` evaluated chapters.
   - Three expansion strategies on `HARD_BAD` (`WRONG`/`BAD_EXTRACTION`) or `>= 2` consecutive `SUSPENDED_BRANCH`/`INCONCLUSIVE` chapters:
     - **A (`INTERIOR_TAIL_ROT`)**: `+8` chapter cushion before dense tail (escalates to B if cushion alarms).
     - **B (`THROUGH_TAIL_ROT`)**: exponential back-jump (`80 → 160 → 320 → 640`) → binary search to `<= 16` → local sequential sweep. Bracket extrapolation marks gaps `<= 120` only when zero verified `NORMAL` exists inside.
     - **C (`INTERIOR_SANDWICH`)**: bidirectional expansion (`8 → 16`, max `32`/side) stopping on `>= 4` consecutive verified `NORMAL` chapters.
3. **P1/P2 decoupled full-book silent cache (`SourceEngineLocalChapterDownloader.kt`)**:
   - Preserves exact legacy order (`0..4 → focus → ascending`) when `p1ProbePositions` and `urgentPositions` are empty.
   - For long books (`>= 80`), downloads `urgentPositions → p1ProbePositions → focus window → P2 full-book back-to-front (lastIndex downTo 0)`, with `onPositionsFailed` waking inference immediately on permanently failed fetches.
4. **Dynamic probe engine, detached P2 job, and foreground diagnostic reuse**:
   - `SourceEngineV9LocalInferenceEngine.kt`: waits for P1 pack on disk, freezes Phase 0 baseline snapshot, executes windows with `persistSnapshotOverride = false`, synthesizes bracket-extrapolated tail-rot `WRONG` marks, and saves `targetChapterIndexes = orderedTargetIndexes` on final dynamic-probe completion so subsequent app restarts hit `CACHE_HIT` in `0 ms`.
   - `SourceEngineReaderContentProvider.kt`: launches detached P2 silent download on `v8BackgroundScope` using `CoroutineStart.LAZY`, dedicated `p2RequestScope`, and `invokeOnCompletion` cleanup; cancels cleanly on superseded epoch, `cancelV8ValidationForBook`, `CACHE_HIT`, or `CANCELLED`. Caches `v9ParagraphDiagnostics` per `(sourceBookKey, chapterIndex)` and reuses them in `runV9ChapterSurgicalRepair` (`MAIN` skips with 0 ONNX calls; `CIRCUIT_BROKEN` builds `V9RepairPlan` without re-analyzing primary polluted text).

### 8.2 Unit Test & Release Build Verification

Command: `./gradlew :source-engine:test :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease --offline --max-workers=2` → **`BUILD SUCCESSFUL` in `2m 13s`**.

| Suite / Artifact | Verified Result |
| :--- | :--- |
| `:source-engine:test` | **`438` tests, `0` failed, `16` skipped** (incl. 8 new `V9DynamicProbePlannerTest` cases + `cleanBaselineSnapshotOverrideStaysReadOnlyAndUnpersisted`) |
| `:app:testDebugUnitTest` | **`1,674` tests, `0` failed, `1` skipped** (incl. 160-ch healthy early stop + P2 back-to-front full cache, 160-ch tail-rot `firstBad=110`, foreground `V9ParagraphDiagnostic` reuse with 0 duplicate `analyzeChapter` calls) |
| `app-debug.apk` | `367,319,738` B (`350.30 MiB`), `0` BGE entries |
| `app-release.apk` | `216,261,973` B (`206.24 MiB`, `+32,768` B vs Commit 1), `0` BGE entries |

### 8.3 Live `2,477`-Chapter Dynamic Probe E2E on `b46093e6` (`PKR110`, `SM8750`)

- **Setup**: installed updated `app-debug.apk` via `ai-app-bridge` (`Success` in `10s`), cleared only stale `source_engine_v8_marks` (bookshelf/settings/model cache preserved), launched `MainActivity` cold (`729 ms`).
- **Book**: `《凡人修仙传》` (`忘语`, `文桑小说（优）@http://www.wensang.net`), `2,477` raw catalog chapters (`2,451` filtered story chapters).
- **Execution Timeline (`10:24:41.163` → `10:25:58.040`, total `76.88 s`)**:
  - **Phase 0 Baseline**: `8` anchors (`markable=0`), `confirmed=8`, `47,315 B`, `10,182 ms`.
  - **Round 1 Radar**: `6` micro-windows (`1278..1279`, `1408..1409`, `1424..1425`, `2380..2381`, `2451..2452`, `2496..2497`) all `NORMAL / MAIN`; dense tail (`2537..2560`, `24` markable + `1` ctx) caught `2537` (`第十一卷 真仙降临 第两千四百二十三章 群强之陨`, `WRONG`, `style_mismatch`, `conf=0.9117`, `soup=0.0053`), `2538..2560` all `NORMAL / MAIN`.
  - **Strategy B Binary Search + Local Sweep** (triggered because `2537` sat at the left edge of `tailDense`): `2517..2518` (`NORMAL`, `4,543 ms`), `2527..2528` (`NORMAL`, `4,610 ms`), `2529..2536` (`NORMAL`, `10,235 ms`).
- **Verified Evidence**:
  - **Total markable chapters evaluated**: **`48`** (`47 NORMAL`, `1 WRONG` at `2537`; `+8` baseline anchors = `56` scored out of `2,451` story chapters, **`~97.3%` compute reduction** vs full sequential scan).
  - **Read-only baseline isolation confirmed on device**: persisted `.nv9m` snapshot stayed at exact Phase 0 baseline size **`47,315 B`** (`files/source_engine_book_memory_v9/293743258b7f...nv9m`), while individual probe windows transiently reported `48,418–53,018 B` without overwriting disk.
  - **Mark cache persistence**: `source_engine_v8_marks/0cdf07a8996296ede8c35cd68bf0cce3.json` (`232,114 B`, `schemaVersion=43`, `targetChapterIndexes.size = 2,451` for `0 ms` restart `CACHE_HIT`).
  - **P2 local disk cache**: `28,352 KB` (`~27.7 MiB`) present under `source_engine_shelf_d1dc341a7123651a`.
  - **Stability & memory**: `TOTAL PSS = 619,817 KB` (`605.3 MiB`), `SWAP PSS = 43 KB`, `logcat -d -b crash` **empty** (`0` crashes).

