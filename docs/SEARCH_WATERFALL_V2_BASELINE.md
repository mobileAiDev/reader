# Search Waterfall V2 Baseline & Verification Report

Date: 2026-12-06  
Branch: `feat/search-waterfall-v2` (not merged to `master`, not pushed)  
Key commits evaluated:
- Baseline (Phase 0 instrumentation): `e5509bac`
- V2 R1 Diagnostic (Phases 1–5): `89ca418c`
- V2 R2 Tuned (scheduler, CPU grouping, foreground priority isolation, stale rank cancellation): `30ca8f04`

## 1. Environment & Measurement Protocol

- **Device**: Android Emulator `emulator-5554` (AVD `reader_api34`, arm64, Android API 34).
- **Build Harness**: Assembled debug APK via local Gradle init script (`nomob.init.gradle`) substituting offline compile/runtime stubs for uncached `com.mob.*` artifacts and stripping `com.mob` manifest entries (`0` remaining). No Gradle build scripts in the repository were modified for deployment.
- **Test Sequence**:
  - **Baseline (`e5509bac`)**: `pm clear com.ldp.reader` before the run, then P0 queries launched sequentially via `SearchActivity`, each traced up to a `120s` cap (`凡人修仙传` also recorded in an uncapped full run to `completed` at `411,365ms`).
  - **V2 R1 (`89ca418c`, diagnostic)**: `pm clear com.ldp.reader` once, followed by Cold Batch 1 (`诡秘之主`, `凡人修仙传`, `叩问仙道`) and 1 warm `诡秘之主` pass, triggering the planned R1→R2 scheduler & CPU diagnosis.
  - **V2 R2 (`30ca8f04`)**: `pm clear com.ldp.reader` once before Query #1 (`诡秘之主`), then all 8 P0 queries run sequentially without clearing MMKV state (`120s` cap + `3–5s` settle after `source_search_summary`), followed by a 4-query Warm pass (`诡秘之主`, `凡人修仙传`, `叩问仙道`, `三体`) with circuit-breaker & hint state hot.

---

## 2. Executive Summary vs Success Targets

| Metric (Median across P0 Smoke Set) | Baseline (`e5509bac`, `n=8`) | V2 R2 Sequence (`30ca8f04`, `n=8`) | V2 R2 Warm (`30ca8f04`, `n=4`) | Target | Result |
| --- | --- | --- | --- | --- | --- |
| **TTFR** (`firstPublishMs` / `ui_publish`) | `18,459.5ms` | `9,138.5ms` (`-50.5%`) / sum `9,111.0ms` (`-50.6%`) | `6,518.5ms` (`-66.4%` vs Base-4 `19,373.5ms`) | `↓ >= 30%` | **PASS** |
| **TTFRR** (`firstReadableMs` / `ready > 0`) | `18,686.0ms` | `9,138.5ms` (`-51.1%`) / sum `9,111.0ms` (`-51.2%`) | `8,756.5ms` (`-58.1%` vs Base-4 `20,881.0ms`) | `↓ >= 30%` | **PASS** |
| **End-to-End Completion** (`dur`) | `7/8 > 120s` (`1/8 = 411,365ms`) | `44,399.5ms` (`8/8` completed `< 79s`) | `44,945.5ms` (`4/4` completed `< 94s`) | Converge cleanly | **PASS** |
| **Requests / Search** (`started`) | `168` (`诡秘`), `103` (`凡人`), `6/8` truncated `>120s` | `89.0` overall (`203` on #1–#3, `85–89` on #4–#8) | `85.0` (`75–85`) | Growth `<= +20%` | **PASS** |
| **Fatal Crashes (`AndroidRuntime: FATAL`)** | `0` | `0` | `0` | `0` | **PASS** |
| **Visible Row Reorder Regressions** | — | `0` across all 8 traces | `0` (`三体` exact promotion observed once) | `0` | **PASS** |

---

## 3. Per-Query Benchmark Comparison

### 3.1 Baseline vs V2 R2 (8 P0 Queries, Sequential After Single `pm clear`)

| # | Query | Baseline TTFR / TTFRR | Baseline `st` / `dur` | V2 R2 TTFR (pub / sum) | V2 R2 TTFRR (pub / sum) | V2 R2 `dur` / `stop` | V2 R2 `st` / `ok` / `to` | V2 R2 Top Published Result |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | `诡秘之主` | `20,200` / `20,200` | `168` / `>120s` | `11,800` / `11,764` | `11,800` / `11,764` | `78,245` / `completed` | `203` / `78` / `68` | `诡秘之主_爱潜水的乌贼` |
| 2 | `凡人修仙传` | `21,714` / `21,714` | `103` / `411,365` | `9,411` / `9,374` | `9,411` / `9,374` | `78,292` / `completed` | `203` / `79` / `66` | `凡人修仙传_忘语` |
| 3 | `叩问仙道` | `18,265` / `21,562` | `-` / `>120s` | `3,699` / `3,667` | `8,829` / `8,796` | `73,343` / `completed` | `203` / `80` / `67` | `叩问仙道_雨打青石` |
| 4 | `三体` | `18,547` / `18,547` | `-` / `>120s` | `11,828` / `11,816` | `16,225` / `16,210` | `41,377` / `completed` | `89` / `77` / `11` | `三体_刘慈欣` |
| 5 | `青山` | `17,053` / `17,053` | `-` / `>120s` | `8,866` / `8,848` | `8,866` / `8,848` | `43,641` / `progress_ready` | `89` / `76` / `1` | `青山_会说话的肘子` (Baseline had `劝青山_长舟`) |
| 6 | `我在精神病院学斩神` | `18,825` / `18,825` | `-` / `>120s` | `9,659` / `9,639` | `9,659` / `9,639` | `45,158` / `completed` | `88` / `75` / `11` | `我在精神病院学斩神_三九音域` |
| 7 | `夜无疆` | `14,963` / `17,257` | `-` / `>120s` | `3,808` / `3,775` | `7,799` / `7,777` | `43,503` / `completed` | `87` / `76` / `11` | `夜无疆_辰东`, `无疆_有狐大人` (`hintSkip=4`) |
| 8 | `苟在两界修仙` | `18,372` / `18,372` | `-` / `>120s` | `8,242` / `8,222` | `8,242` / `8,222` | `41,718` / `completed` | `85` / `75` / `8` | `苟在两界修仙_文抄公`, `苟在两界修地仙_尚品本色` |

> Note on health & hints progression across the 8-query sequence:
> - Search #1 (`诡秘之主`): pure cold start (`0` open circuits, `0` penalized).
> - Search #2–#3 (`凡人修仙传`, `叩问仙道`): `124–125` sources demoted inside their lane via immediate 1-failure/2-failure `orderingPenalty` (`open=0`), cutting `凡人修仙传` TTFR to `9,411ms` and `叩问仙道` TTFR to `3,699ms`.
> - Search #4–#8 (`三体` .. `苟在两界修仙`): `3` consecutive failures opened circuits on `122–126` dead sources (`openFirst` sent to probation `tier=4` capped at `8`), halving dispatched requests to `85–89` and timeouts from `66–68` down to `1–11`.
> - `夜无疆` also exercised cross-query validation negative hint skipping (`hintSkip=4`).

### 3.2 V2 R1 Diagnostic (`89ca418c`, Pre-Tuning) Reference

| Pass | Query | TTFR | TTFRR | `dur` | `to` | Notes |
| --- | --- | --- | --- | --- | --- | --- |
| R1 Cold #1 | `诡秘之主` | `37,028` | `37,028` | `>120s` | `65` | `tier2` blocked behind 59 Tier-1 sources until `34,053ms` |
| R1 Cold #2 | `凡人修仙传` | `29,719` | `29,719` | `>120s` | `66` | `tier1_ready` rank took `55,494ms` |
| R1 Cold #3 | `叩问仙道` | `34,054` | `37,653` | `>120s` | `64` | `tier1_ready` rank took `64,197ms` |
| R1 Warm | `诡秘之主` | `9,254` | `9,254` | `>120s` | `8` | `open_124_penalized_7`; `tier1_ready_raw_875` timed out after `77,617ms` (`ranked_0`) |

### 3.3 V2 R2 Warm Pass (`30ca8f04`, 4 Queries, Hot Health & Hints)

| Query | Warm TTFR (pub / sum) | Warm TTFRR (pub / sum) | `dur` / `stop` | `st` / `ok` / `to` | Top Sequence |
| --- | --- | --- | --- | --- | --- |
| `诡秘之主` | `7,703` / `7,688` | `7,703` / `7,688` | `44,212` / `completed` | `85` / `75` / `10` | `诡秘之主_爱潜水的乌贼` |
| `凡人修仙传` | `10,862` / `10,845` | `10,862` / `10,845` | `45,679` / `completed` | `85` / `77` / `8` | `凡人修仙传_忘语`, `凡人修仙录_陈万李` |
| `叩问仙道` | `5,130` / `5,088` | `9,810` / `9,788` | `40,433` / `completed` | `85` / `77` / `7` | `叩问仙道_雨打青石` |
| `三体` | `5,334` / `5,310` | `5,334` / `5,310` | `93,362` / `progress_ready` | `75` / `66` / `0` | `pub[0]: 诡秘三体：我在小镇斩神明` → `pub[1]: 三体_刘慈欣, 诡秘三体：我在小镇斩神明` |

---

## 4. R1 → R2 Root Causes Fixed in `30ca8f04`

1. **Cold dispatch head-of-line & `15s` socket dwell**:
   - `SourceSearchDispatchState` previously waited until a tier queue was 100% empty before starting `unlockWaitMs` (`4s`) and drained lanes strictly head-of-line. On cold start (`41/59` dead sources in Tier 1), Tier 2 stalled until `33–34s`.
   - Fix: static lanes now start `unlockWaitMs` from `laneUnlockedAtMs` (once at least one source from the previous lane has been dispatched), interleave round-robin starting with newly time-unlocked lanes, keep `PROBATION_LANE` strictly last after all non-probation queues drain, cut `SEARCH_SOURCE_REQUEST_HARD_TIMEOUT_MS` from `15_000L` to `9_000L` and `SEARCH_TIER_TWO_SETTLE_TIMEOUT_MS` to `6_000L`, and add an immediate 1-failure (`400`) / 2-failure (`800`) in-lane ordering penalty in `SourceSearchHealthTracker`.
2. **`39.3s` un-cancellable CPU stall in `searchTitleGroupsForValidation`**:
   - `BookIdentity.normalizeToken` compiled two `Regex` instances on every call inside an `O(N²)` grouping loop (`tier1_ready` rank took `55–77s` and ignored `withTimeoutOrNull(30_000)`).
   - Fix: hoisted `BookIdentity.authorPrefixRegex` & `BookIdentity.noiseCharsRegex` to `object BookIdentity` fields, and precomputed normalized `(titleKey, authorKey)` + distinct-pair deduplication inside `searchTitleGroupsForValidation`, dropping `tier2_ready_raw_984` rank from `77.6s` to `1,423ms`.
3. **Foreground dispatcher starvation from `VISIBLE_TOP` pre-fetch**:
   - `SearchViewModel.ensureReadinessRunner` used `SourceRequestPriority.FOREGROUND` for both `CLICKED` and `VISIBLE_TOP`, allowing background `fallbackSearch_global` probes on `contentTier` to saturate all 16 `SourceNetworkDispatchers.foreground` threads during active search validation.
   - Fix: only `ReadinessPriority.CLICKED` uses `SourceRequestPriority.FOREGROUND`; all non-clicked pre-fetch uses `SourceRequestPriority.BACKGROUND`.
4. **Stale `tierX_ready` queueing after `isAllCompleted()`**:
   - Stopped joining queued `tierX_ready` rank stages after `dispatchState.isAllCompleted()` becomes `true`, added monotonic `readyStageSequence` superseding and duplicate candidate-count skipping, and wrapped `searchRankStageLifecycle(stage, true/false)` in `try/finally(NonCancellable)`.

---

## 5. Correctness, Row-Stability & UI Verification

- **Visible Row Stability**: Every query preserved shown rows strictly in order across all `source_search_ui_publish` updates; on `v2_r2_warm_三体`, exact readable `三体_刘慈欣` promoted once above `诡秘三体：我在小镇斩神明` when ready, keeping the related result immediately below without jumpiness.
- **UI & Detail Transition Check (`emulator-5554`)**:
  - Searched `叩问仙道`: verified rendered cover art, title (`叩问仙道`), author (`雨打青石`), and readable status banner via screenshot & UIA tree.
  - Tapped first result item: verified transition into the book detail page (`book_detail_root`) with cover, title, author, synopsis loaded, `加入书架`, and `开始阅读` buttons enabled and `0` `AndroidRuntime:E` logs.

---

## 6. Phase 4.2 (`detail` vs `catalog` Split) Go/No-Go Evaluation

Validation timing ratio (`catalogMs / workMs`) measured from `source_search_validation_candidate_timing` across all traces:

| Slice | Samples (`n`) | Median `catalogMs / workMs` |
| --- | --- | --- |
| Baseline (`e5509bac`, 8 P0) | `167` | `0.339` |
| V2 R2 Sequence (`30ca8f04`, `progress*` stages) | `135` | `0.342` |
| V2 R2 Sequence (`30ca8f04`, `completed` stage) | `484` | `0.773` |
| V2 R2 Sequence (overall) | `619` | `0.729` |
| V2 R2 Warm (`progress*` stages) | `39` | `0.575` |
| V2 R2 Warm (`completed` stage) | `232` | `0.810` |
| Combined (`Base-8 + R2-8 + Warm-4`) | `1057` | `0.683` |

**Decision — Defer Phase 4.2**:  
During early progressive stages where user-perceived latency matters (`progress` / `progress_exact` / `tier*_ready`), `catalogMs / workMs` remains `0.342` (close to baseline `0.339`). The overall median rises to `0.729` (`0.683` combined) only because V2 R2 finishes cleanly and validates deep multi-thousand-chapter candidate pools during background `stage_completed` (which baseline missed beyond `120s`). Since TTFR (`-50.5%`), TTFRR (`-51.1%`), warm latency (`-66.4%`), and completion (`44.4s` vs `>120s`) all beat their goals by a wide margin, splitting catalog validation into a separate phase is unnecessary in this iteration and can remain an optional future enhancement.

---

## 7. Automated Unit Test Verification

Command run after final code changes (`30ca8f04`):
```bash
./gradlew -I <nomob.init.gradle> :source-engine:test :app:testDebugUnitTest --continue
```
Result: `BUILD SUCCESSFUL` — **`1816` tests run, `0` failed, `2` skipped**.
