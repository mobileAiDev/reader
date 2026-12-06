# Reader V3 架构优化、BGE 错章体系升级与全链路实测验收报告

- **目标分支**：`feat/search-waterfall-v2`（本地已提交，**未 push，未合并至 `master`**）
- **核心提交链**：
  1. `54810e9f` — `perf(search): 治理 completed 校验、封面回退与尾章探测请求风暴`
  2. `af055b54` — `fix(source-engine): 修复标题反向包含、作者校验、目录分页与持久化冻结`
  3. `a11dd4b0` — `fix(v8): 修复 BGE 分词与检测器缺陷并关闭错章快路径死循环`
  4. `85140a9a` — `feat(ux): 补齐书架源引擎追更检查与阅读器尾章目录联动`
  5. `e550e8ac` — `fix(search): 收口查询别名校验并修复换源轮换排序竞态`
  6. `a46e1e4e` — `feat(v8): 升级真 BGE v1.5 权重并重构错章校准与整章检测`
- **验收时间**：2026-12-06（macOS + Android API 34 arm64 `emulator-5554`）

---

## 一、核心架构与体验问题根因及改造总览

| 问题维度 | 改造前核心症结 | V3 落地改造 |
|---|---|---|
| **1. 搜索请求风暴** | `COMPLETED` 校验批数与分组并发无硬上限；列表封面缺省触发无节制 `searchCoverRefresh`；尾章探测走全量回退与无界等待；OkHttp 弱网并发拥塞。 | `SourceNetworkPriorityGate` 严格分级（`USER > SEARCH > BACKGROUND`），收紧 `COMPLETED` 批次/组数；封面补全下沉至 `BACKGROUND` + Top-8 门控 + `missingCoverCache`；关闭 `enableLegacyTailProbeOnly`；OkHttp 回退断路器 + 并发上限 `12`（`54810e9f`）。 |
| **2. 搜索精度与规则引擎** | 查询侧 `catalogAliasTitleMayNeedValidation` 允许 2 字反向包含（搜 `蛇天帝` 放行 `天帝`，搜 `林长笙修仙记` 放行 `修仙记`，搜 `夜无疆` 混入 `无疆`）；作者校验松散；Legado 目录未跟进 `nextTocUrl` 多页分页；章节规范化与目录持久化冻结。 | 拆分查询侧 `queryAliasTitleMayNeedValidation`（严格标题组匹配，截断 2 字反向包含）与同书详情侧 `catalogAliasTitleMayNeedValidation`；修补作者校验与 `LegadoSourceEngine` `nextTocUrl` 分页；按 `sourceIndex > 0` 确定性去重消除轮换排序竞态（`af055b54`、`e550e8ac`）。 |
| **3. BGE 与 V8 错章体系** | 内置权重实际为 `BAAI_bge-small-zh` v1.0（需额外 `.onnx_data`）；ONNX 优先读 `pooler_output`；参考校准未做留一分章隔离导致自匹配泄漏；原始 BGE 高余弦被 `futureRescue` / `identity` 权重稀释；整章异文写死 `SUSPECT`、无后缀证实的 `fragmentTail` 误报、尾章孤立错章无区别降级。 | 升级真 `BAAI/bge-small-zh-v1.5` 单文件量化 ONNX（`24,010,842` 字节）并优先 `last_hidden_state` CLS 池化；重构留一分章参考校准（`V8SemanticSpace` + `V8IdentitySketch.supportExcludingChapter`）；独立校准语义/实体阈值；扩展默认参考章至 `5`；实现双强证实 `WHOLE_CHAPTER_FOREIGN_TEXT` 与 `PREFIX_SUFFIX_FOREIGN_TEXT` 直判、后段证实防 `fragmentTail` 误报及 `V8TailBoundarySelector` 联动（`a11dd4b0`、`a46e1e4e`）。 |
| **4. 书架与阅读器体验** | 错章刷新被阅读内容快路径拦截形成死循环；换源后目录状态未同步、`BookShelfViewModel` 误用覆盖型保存破坏未读状态/复活已删书籍、后台更新抢占前景网络优先级。 | `sourceIndex` 与状态门控旁路错章快路径；`BookShelfViewModel` 改用 `saveCollBooksWithAsync`、中间二次校验未删库并降级至 `BACKGROUND`；打通尾章坏块标记与阅读器目录/换源联动（`a11dd4b0`、`85140a9a`、`e550e8ac`）。 |

---

## 二、搜索瀑布流与查询精度实测（`emulator-5554`）

### 2.1 冷启动 6 本 P0 书 HTTP 请求对比（V2 R2 → V3，`85140a9a` APK）

> 统计口径：`ReaderTrace` 中 `source_search_net_summary` 统计的累计 HTTP `requests` 与 UI `ui_publish` / `summary`。

| 书名 | V2 R2 HTTP 请求 | V3 HTTP 请求 | 降幅 | V2 R2 TTFR (ms) | V3 TTFR (ms) | V2 R2 Dur (ms) | V3 Dur (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|
| 诡秘之主 | 500 | 401 | -19.8% | 11,800 | 15,802 | 78,245 | 82,183 |
| 凡人修仙传 | 678 | 345 | -49.1% | 9,411 | 27,513 | 78,292 | 72,370 |
| 叩问仙道 | 360 | 242 | -32.8% | 3,699 | 3,735 | 73,343 | 59,761 |
| 三体 | 397 | 174 | -56.2% | 11,828 | 5,308 | 41,377 | 31,693 |
| 青山 | 644 | 354 | -45.0% | 8,866 | 5,959 | 43,641 | 44,558 |
| 夜无疆 | 436 | 190 | -56.4% | 3,808 | 3,940 | 43,503 | 35,653 |
| **冷启动合计** | **3,015** | **1,706** | **-43.4%** | — | — | — | — |

### 2.2 热启动 4 本 P0 书 HTTP 请求与封面风暴对比（V2 R2 Warm → V3 Warm）

| 书名 | V2 R2 Warm 请求 | V3 Warm 请求 | 降幅 | V2 R2 TTFR (ms) | V3 TTFR (ms) | V2 R2 Dur (ms) | V3 Dur (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|
| 诡秘之主 | 416 | 224 | -46.2% | 7,703 | 7,745 | 44,212 | 40,460 |
| 凡人修仙传 | 524 | 439 | -16.2% | 10,862 | 72,017\* | 45,679 | 72,020 |
| 叩问仙道 | 221 | 132 | -40.3% | 5,130 | 4,540 | 40,433 | 28,964 |
| 三体 | 539 (`336` 主搜索 + `203` 封面) | 174 (`174` 主搜索 + `0` 封面) | -67.7% | 5,334 | 6,058 | 93,362 | 39,383 |
| **热启动合计** | **1,700** | **969** | **-43.0%** | — | — | — | — |

- **汇总（10 次冷+热检索）**：总 HTTP 请求由 **4,715 → 2,675**（**-43.3%**）；热启动《三体》`searchCoverRefresh` 请求由 **203 → 0**、封面慢日志行由 **23 → 0**，全程 `0` `FATAL EXCEPTION` / `ANR` / `NoClassDefFoundError`。
- **\*已知非阻塞发现记录（`v3_warm_凡人修仙传` `TTFR = 72,017ms`）**：已定位根因——首轮 `stage_progress_exact` 仅以 **46ms**（`rankMs_8046_coverMs_4_elapsedMs_10951`，`timeoutMs=8000`）超时，恰巧在下载完成 `m.2kk.la` 的 `2,476` 章目录之后丢弃了已验证结果，导致顺延至后续阶段完成才首发。按本轮计划仅记录原因，留待后续迭代针对超长目录优化 `stage_progress_exact` 预算或保留超时前已验证结果。

### 2.3 查询别名反向包含回归实测（`v3_acc` → `v3_acc2`，最终版 APK `a46e1e4e`）

| 查询词 | Part A 修复前 (`v3_acc` / `v3_cold`) | Part A 修复后 (`v3_acc2`，最终版 APK) | 结果校验 |
|---|---|---|---|
| `蛇天帝` | `rawCandidates=511`，`output=1`（放行误匹配 `天帝_执笔不笑`） | `rawCandidates=487`，**`output=0`**，`started=203, completed=203, success=75, timeouts=71, dur=58,207ms` | `"天帝"` 完全拦截，0 误报，0 崩溃 |
| `林长笙修仙记` | `rawCandidates=396`，`output=1`（放行误匹配 `修仙记_李少`） | `rawCandidates=396`，**`output=0`**，`started=86, completed=86, success=72, timeouts=10, dur=20,207ms` | `"修仙记"` 完全拦截，0 误报，0 崩溃 |
| `夜无疆` | `v3_cold` top 含 `夜无疆_辰东`、`无疆_蓝家三少`、`无疆_小刀锋利` | `rawCandidates=494`，**`output=1`**（仅 `夜无疆_辰东`），`TTFR=4,299ms`, `TTFRR=8,019ms`, `dur=25,010ms`, `started=85, netReqMax=151` | `"无疆"` 反向包含完全剔除，首屏精确唯一命中 |

---

## 三、真实多书语料 BGE 与 V8 错章检测三阶段实测对比

- **评测语料**：真实抓取清洗后的 8 本多题材长小说（共 **174 章**，每本书均包含 `>= 15` 连续章及后段远章，已剔除 `开心文学网🎃` `index < 9` 头部最新章错行与修正《青山》题材标签为 `modern_romance`）：
  `叩问仙道` (xianxia, 26)、`凡人修仙传` (xianxia, 21)、`诛仙` (xianxia, 26)、`诡秘之主` (western_fantasy, 21)、`三体` (scifi, 15)、`我在精神病院学斩神` (urban_supernatural, 21)、`青山` (modern_romance, 19)、`夜无疆` (eastern_fantasy, 25)。
- **三阶段消融对比**（均在 JVM Real ONNX Runtime 上执行 `V8BgeCorpusEvalTest.evaluatesBgeAndDetectorOnRealMultiBookCorpus`）：

| 评测维度 | Stage 1：旧内置 `bge-small-zh` v1.0 (`pooler_output`) + V3-3 检测器 | Stage 2：真 `BAAI/bge-small-zh-v1.5` (`last_hidden_state` CLS) + V3-3 检测器 | Stage 3：真 `BAAI/bge-small-zh-v1.5` (CLS) + V3-6 校准与检测重构 | Stage 1 → Stage 3 变化 |
|---|---:|---:|---:|---|
| **两两章节 Cosine ROC-AUC (Overall / 同题材 / 跨题材)** | `0.6818` / `0.6519` / `0.6853` | `0.6887` / `0.6598` / `0.6922` | `0.6887` / `0.6598` / `0.6922` | 全切片一致提升 |
| **同书连续章 vs 跨题材异书均值** | `0.8962` vs `0.8723` | `0.9010` vs `0.8781` | `0.9010` vs `0.8781` | CLS 表征更稳 |
| **单章严格判定 (`WRONG_CONFIRMED`, n=255)** | `TP=8 FP=2 FN=112 TN=133` | `TP=8 FP=2 FN=112 TN=133` | **`TP=87 FP=4 FN=33 TN=131`** | TP +79，FN -79 |
| **单章严格 Precision / Recall / F1 / FPR** | `0.8000` / `0.0667` / `0.1231` / `0.0148` | `0.8000` / `0.0667` / `0.1231` / `0.0148` | **`0.9560` / `0.7250` / `0.8246` / `0.0296`** | **R +65.83pp，F1 6.7x** |
| **单章软判定 (`WRONG\|SUSPECT`)** | `P=0.8571 R=0.1000 F1=0.1791 FPR=0.0148` | `P=0.8333 R=0.0833 F1=0.1515 FPR=0.0148` | **`P=0.9271 R=0.7417 F1=0.8241 FPR=0.0519`** | R +64.17pp |
| **全链路序列评测 (`SEQUENCE_OVERALL`)**\* | `TP=0 FP=0 FN=30 TN=132` (`F1=0.0000`) | `TP=0 FP=0 FN=30 TN=132` (`F1=0.0000`) | **`TP=23 FP=5 FN=7 TN=145`** | TP `0 → 23` |
| **序列 Precision / Recall / F1 / FPR** | `0.0000` / `0.0000` / `0.0000` / `0.0000` | `0.0000` / `0.0000` / `0.0000` / `0.0000` | **`0.8214` / `0.7667` / `0.7931` / `0.0333`** | **F1 0 → 0.7931** |
| **尾章坏块边界精确命中 (`tailBoundaryExact`)** | `0/6` | `0/6` | **`4/6`** | **0/6 → 4/6** |

> \* **说明**：Stage 3 序列评测夹具将每书截取长度由 `14` 章对齐至 `15` 个连续章（第 `5..10` 章提供 6 个 clean guard 标记，与 `V8TailBoundarySelector.MIN_CLEAN_GUARD_MARKS = 6` 一致，第 `11..14` 章为坏尾，`expectedBoundaryOrdinal = 12`）。Stage 1/2 无论是否扩展均仅检测到 `0` 个错章（`TP = 0`）。
>
> Stage 3 各细分类严格 `WRONG_CONFIRMED` 表现：`NORMAL_CONSECUTIVE` `86/91 NORMAL`（仅 2 误报）、`NORMAL_SCENE_JUMP` `42/44 NORMAL`（仅 2 误报）、`WRONG_WHOLE_CROSS_GENRE` `26/40 WRONG`（基线 `0/40`）、`WRONG_WHOLE_SAME_GENRE` `18/27 WRONG`（基线 `2/27`）、`WRONG_SPLICED_CROSS_GENRE` **`26/32 WRONG (81.25%)`**、`WRONG_SPLICED_SAME_GENRE` **`17/21 WRONG (80.95%)`**。

### `V8BgeRealModelBenchmarkTest` 对比（V3-3 → V3-6）

- **V3-3 优化缓存后**：`onnxRuns` 由 `53 → 22`（`-58.5%`），`elapsedMs` 由 `541ms → 247ms`（`-54.3%`）。
- **V3-6 真 `v1.5`（`224` tokens）实测**：
  - `V8_BGE_COSINES`：`self=1.0000 consecutive=0.9108 sameGenre=0.8906 crossGenre=0.8849 spliced=0.9033 sceneSwitch=0.8814 onnxRuns=6`
  - `V8_DETECTOR_PASS`：`elapsedMs=262ms onnxRuns=22 memHits=7 normal=NORMAL sceneSwitch=NORMAL cross=WRONG_CONFIRMED spliced=WRONG_CONFIRMED`（此前 `cross` 仅停留在 `SUSPECT_RECHECK_REQUIRED`，现已正确升级为 `WRONG_CONFIRMED`）。

---

## 四、全量 JVM 单测、最终 APK 与真机 arm64 E2E 验证

### 4.1 全量 JVM 单测（基于提交 `a46e1e4e`，`--rerun-tasks`）

- `:source-engine:test`：**`23` 个测试套件、`222` 项测试、`0` 失败、`0` 错误**、`3` 项按需环境变量 opt-in 跳过（`V8BgeCorpusEvalTest.fetchRealNovelCorpusWhenRequested`、`V8BgeCorpusEvalTest.evaluatesBgeAndDetectorOnRealMultiBookCorpus`、`V8PsbmtDetectorTest.reportsBgeTargetBooksValidationWhenEnabled`）。
- `:app:testDebugUnitTest`：**`239` 个测试套件、`1,623` 项测试、`0` 失败、`0` 错误**、`1` 项默认模板跳过（`ExampleUnitTest.addition_isCorrect`）。

### 4.2 最终产物校验（`:app:assembleDebug`）

- **APK 路径与大小**：`app/build/outputs/apk/debug/app-debug.apk`，精确大小 **`66,101,379` 字节**。
- **NoMob 校验**：`packaged_manifests/debug/processDebugManifestForPackage/AndroidManifest.xml` 与 `merged_manifest/debug/processDebugMainManifest/AndroidManifest.xml` 中 `com.mob` 计数均为 **`0`**。
- **内置模型校验**：仅打包单文件自包含 `assets/bge-small-zh-v1.5-onnx/model_quantized.onnx`（`24,010,842` 字节）、`vocab.txt`（`109,540` 字节）与 `config.json`（`716` 字节），已彻底移除旧 `.onnx_data`。

### 4.3 Live arm64 模拟器全链路 E2E 验证（`emulator-5554`，AI App Bridge）

- **设备侧模型解压核验**：`files/source_engine_bge_small_zh_v1_5_v3` 包含 `.asset_stamp = "bge-v3-real-v1.5-maxTokens224"`、`model_quantized.onnx`（`24,010,842` 字节）、`vocab.txt`（`109,540` 字节）与 `config.json`（`716` 字节），无旧 `.onnx_data`。
- **全流程实操链路**（搜索《叩问仙道》 → 详情加入书架 → 进入阅读器 `第一章 又一世少年` → 点击 `tv_change_source` 刷新/换源 → 返回书架确认展示）：
  - `source_v8_bge_model_created`（`idleReleaseMs_60000`）成功初始化真 `v1.5` arm64 ONNX Session；
  - `v8.mark.finish` 执行 `16` 次（首轮尾章检验批 `onnxRuns=82, memHits=6, diskWrites=82, memoryValueKiB=328, detectorMs=2641, ms=2856`，`normal=2, wrong=0, latestObserved=2967, latestNormal=2967`）；
  - 点击 `tv_change_source` 成功触发 `source_content_fast_path_bypassed`（`sourceIndex_1_reason_source_index`）；
  - 全程日志核查：`FATAL EXCEPTION = 0`、`ANR in = 0`、`NoClassDefFoundError = 0`、`OrtException = 0`、`UnsatisfiedLinkError = 0`。
- **端到端 UI 截图证据**（位于本次会话 scratch 目录）：
  - `v3_e2e_search.png`（搜索《叩问仙道》首屏结果与封面）
  - `v3_e2e_reader.png`（阅读器正文渲染《第一章 又一世少年》）
  - `v3_e2e_change_source.png`（阅读菜单叠加层与切换后渲染 `第1/3页`）
  - `v3_e2e_shelf.png`（书架顶部最近阅读与书籍列表完整展示《叩问仙道》）
