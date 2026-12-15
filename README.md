# Reader

Reader 是一个聚焦 **端侧语义模型（ONNX Runtime + `BAAI/bge-small-zh-v1.5`）** 与 **离线错章识别** 的 Android 阅读器项目。所有语义向量推理、章节内容诊断、拼接切点识别与尾段坏块边界定位均在本地设备端完成，无需依赖云端大模型推理。

---

## 核心架构总览

```mermaid
flowchart TD
    A["1. 目录标题过滤与质量闸门 (V8ValidationPlanner / V8ChapterQualityGate)"] --> B["2. 不可变参考锚点与留一法自校准 (V8BookCastProfile / V8WorldFingerprint / V8SalientNgramProfile / V8SemanticSpace)"]
    B --> C{"3. Pre-BGE 严格纯净快路径"}
    C -- "高置信本作品特征且无风险" --> G["标记正常并跳过 ONNX 推理"]
    C -- "存在风险或未命中快路径" --> D["4. 端侧 BGE 语义推理 + 多信号协同检测 (V8BgeSemanticModel / V8PsbmtDetector / V8FragmentCoherenceAnalyzer)"]
    D -- "存疑或中段拼接待核验" --> E["5. 跨源独立核验 (V8CrossSourceVerifier)"]
    D -- "结论明确" --> F["6. O(log N) 尾段边界定位与结果稳定化 (V8TailBoundarySearchSession / V8TailBoundarySelector)"]
    G --> F
    E --> F
    F --> H["内容摘要缓存与目录错章展示 (SourceEngineV8MarkCache / SourceEngineCatalogMarkRegistry)"]
```

---

## 端侧语义模型（On-Device Model）

### 1. 模型规格与资产打包

项目内置 **`BAAI/bge-small-zh-v1.5`** 量化模型，以单文件自包含形式打包在 [app/src/main/assets/bge-small-zh-v1.5-onnx/](app/src/main/assets/bge-small-zh-v1.5-onnx/) 下：

| 资产文件 | 大小 | 说明 |
| --- | ---: | --- |
| `model_quantized.onnx` | `24,010,842` 字节（约 23 MB） | 单文件自包含量化 ONNX 权重 |
| `vocab.txt` | `109,540` 字节 | 中文 WordPiece 词表（`vocab_size = 21,128`） |
| `config.json` | `716` 字节 | 4 层 BERT、8 注意力头、`hidden_size = 512`、`intermediate_size = 2048` |

### 2. 端侧推理引擎（`V8BgeSemanticModel` + `SourceEngineV8BgeModelProvider`）

- **跨端 ONNX Runtime 集成**：Android 生产端基于 `onnxruntime-android:1.26.0`（`arm64-v8a`），JVM 单测与评测环境基于 `onnxruntime:1.26.0`；Session 开启 `OptLevel.ALL_OPT`，Android 端推理线程数自适应 `Runtime.getRuntime().availableProcessors().coerceIn(1, 4)`。
- **纯 Kotlin 分词与动态批推理**：内置 `V8BgeTokenizer` 实现 WordPiece 编码（默认 `maxTokens = 224`）；`embedAll` / `prefetch` 支持动态序列长度与动态 Batch（`DEFAULT_ONNX_BATCH_SIZE = 16`），按 token 长度排序分组并限制 `MAX_BATCH_PADDING_SLACK = 16`，大幅降低无效 padding 开销。
- **CLS 池化与紧凑向量表示**：输出张量按 `sentence_embedding` → `last_hidden_state`（CLS 池化）→ `pooler_output` 顺序提取并做 L2 归一化；结果封装为紧凑原生数组对象 `V8DenseBgeVector`（512 维 `DoubleArray`，每条向量约 4 KiB），避免装箱 `Map` 带来的内存开销。
- **可插拔抽象**：通过 `V8SemanticModel` 接口解耦 `V8BgeSemanticModel`（ONNX 推理路径）与 `V8SparseSemanticModel`（轻量字符 n-gram 路径，用于快速 JVM 单元测试）。

### 3. 二级向量缓存与生命周期管理

- **L1 内存 LRU**：Android 端默认缓存 `2048` 条文本窗口向量（通用默认 `512` 条），并配合 `V8ReferenceSemanticCache` 缓存同书参考锚点切片与留一法（LOO）自支持度。
- **L2 磁盘二进制 LRU**：`V8BgeSemanticModel` 支持原始二进制向量持久化，上限 `50,000` 条或 `512 MiB`，Android 端启用单线程后台异步写盘（`asyncDiskWrites = true`）。磁盘缓存键基于命名空间、模型文件指纹、`maxTokens` 与窗口精确文本生成 MD5，仅缓存叶节点向量，不缓存过时的错章裁决。
- **按需解压与空闲自动释放**：`SourceEngineV8BgeModelProvider` 通过 `.asset_stamp` 校验执行原子化资产释放；当端侧模型空闲 **60 秒**（`IDLE_RELEASE_MS = 60_000L`）无活跃任务时，自动关闭 ONNX Session 释放 Native 内存。

---

## 错章识别体系（Wrong-Chapter Detection）

多信号错章识别引擎（`V8PsbmtDetector` 及其协同模块）专门针对网络文学场景中的常见异常章节进行离线精准识别：
- **整章异书**（跨题材或同题材误抓他书章节：`WHOLE_CHAPTER_FOREIGN_TEXT`）
- **半章拼接 / 预览截断**（前半正版预览 + 后半异书拼接：`PREFIX_SUFFIX_FOREIGN_TEXT`）
- **防盗乱拼 / 碎片拼接**（多书碎句拼凑、高密度陌生命名实体：`V8FragmentCoherenceAnalyzer`）
- **抓取与页面壳异常**（HTML 壳、脚本代码、占位页：`BAD_EXTRACTION`）
- **目录尾段连续污染**（尾部批量错章与坏尾边界定位）
- **非正文精准隔离**（番外、请假条、作者感言识别为 `NON_STORY`，不计入错章角标与坏尾惩罚）

### 六大核心识别机制

#### 1. 章节质量闸门与标题预过滤（`V8ChapterQualityGate`、`V8ValidationPlanner`）
- 清洗 HTML 标签、脚本代码、站点导航与广告噪声。
- 通过 `V8CatalogTitleClassifier` 与 `V8ChapterQualityGate` 将公告、请假条、作者感言等 `NON_STORY` 行排除在参考锚点与错章边界外，避免正常番外或通知误触发“错章”标记。

#### 2. 不可变参考锚点与留一法（LOO）自校准
- **锚点提纯与隔离**：跳过开篇序章从前中段均匀抽取可信参考章，经 `V8BookCastProfile.filterConsistentReferences` 剔除离群章；同轮待检目标章与未来章**不回灌参考记忆**，避免单章误判引发连锁误差传播。
- **留一法（Leave-One-Out）自适应校准**：`V8SemanticSpace`、`V8IdentitySketch`、`V8BigramProfile` 与 `V8SalientNgramProfile` 均在参考章间做严格按章隔离的留一法校准，消除自匹配泄漏，自动适配不同题材与文风的基线相似度阈值。

#### 3. Pre-BGE 严格纯净快路径与多信号协同检测（`V8PsbmtDetector`）
在进入 BGE 语义推理前，先执行轻量级特征预计算与快路径过滤；未直接放行的章节则进入多信号联合判定：
- **Pre-BGE 严格纯净快路径**：当章节明确命中本作品主角/核心角色，且不存在字数断崖、内嵌章节标题、人称翻转或中段拼接迹象时，直接判定正常并跳过 ONNX 推理，兼顾端侧速度与功耗。
- **端侧 BGE 语义归属**：以 `192` 字滑窗计算相对参考锚点的 Top-K 余弦支持度，捕捉整章语义漂移与前半→后半的局部归属跌落（`belongDrop` / `localRupture`）。
- **动态人物档案与人称视角（`V8BookCastProfile`、`V8NarrationStyle`）**：自动构建主角/配角/关联角色（`PROTAGONIST`、`SUPPORTING`、`RELATED`、`ASSOCIATED`），支持干净章共现桥接扩展新登场人物；同时检测外来主导人物侵入与非引号正文中的第一/第三人称翻转。
- **领域无关世界观指纹（`V8WorldFingerprint`）**：抽取 7 类实体设定词（`ORG`、`TECHNIQUE`、`ARTIFACT`、`RANK`、`LOCATION`、`QUOTED_TERM`、`ALNUM`），量化本作品与外来世界观设定碰撞。
- **显著 N-gram 与中段拼接切点扫描（`V8SalientNgramProfile`、`V8BigramProfile`、`V8IdentitySketch`）**：基于 DF 加权中文特征构建区分度词袋，联合规则网格、末次本作品角色结束偏移及内嵌标题偏移精准定位半章拼接切点。
- **碎片连贯性与防盗乱拼检测（`V8FragmentCoherenceAnalyzer`）**：综合硬断裂、2/3-gram 重复度塌陷、相邻段语义跳变、单现外来人名密度、字数断崖与突发截断，精准捕获无明显单一来源的多书碎片拼接防盗章。
- **受限未来章证伪保护**：引入后续章节区分合理的剧情转场与切视角；若未来章自身存在碎片风险或人称翻转，则禁止互相“洗白”救回。

#### 4. 跨源独立核验（`V8CrossSourceVerifier`）
针对存疑或疑似拼接章节，自动剔除同站点镜像域名、主干域名及品牌词干相同的冗余源，在独立备用源上交叉比对整章、前缀与尾段的显著特征余弦与实体重合度，给出 `CONFIRMED_GENUINE`、`CONFIRMED_WRONG` 或 `UNDECIDED` 裁决。

#### 5. `O(log N)` 尾段边界定位与结果稳定化（`V8TailBoundarySearchSession`、`V8TailBoundarySelector`）
- **有状态边界搜索状态机**：针对长篇目录，依次经由 `TAIL_PROBE` → `ISOLATED_CHECK` → `EXPONENTIAL_BACKTRACK` → `BINARY_SEARCH` → `BOUNDARY_REFINE` → `GAP_VERIFY` / `PATCHY_EXPAND`（短篇目录自动回退 `SHORT_BOOK_SCAN`），以 `O(log N)` 级别探测锁定尾部连续错章起点。
- **边界稳定化与漏检补全**：`V8TailBoundarySelector` 要求坏尾边界前具备连续干净护栏（Clean Guard）且边界后维持足够坏章密度，主动将孤立单章低置信误报降级为 `INCONCLUSIVE`，同时支持中段错章簇识别并结合多信号一致性补全坏尾中的漏检章节。

#### 6. 内容摘要缓存与阅读端闭环
- `SourceEngineV8MarkCache` 通过版本化 schema 与内容 MD5 摘要联合校验缓存有效性（覆盖源身份、书身份、目录形态以及目标章正文与质量信号）；源站静默修文或质量警告变化时自动失效重算。
- 与阅读端 `SourceEngineCatalogMarkRegistry`、`SourceEngineV8ValidationTracker`、`SourceQualityRouter` 联动：支持设置开关与百分比扫描进度展示，仅对 `WRONG` / `BAD_EXTRACTION` 展示“错章”角标，并将检出结果反馈至书源质量路由评分。

---

## 核心代码目录

- **端侧模型资产**：[app/src/main/assets/bge-small-zh-v1.5-onnx/](app/src/main/assets/bge-small-zh-v1.5-onnx/)
- **端侧模型与错章识别核心引擎**：[source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v8/](source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v8/)
  - `V8SemanticModel.kt`：`V8SemanticModel` 接口、`V8BgeSemanticModel`（ONNX 推理、WordPiece 分词、批推理、`V8DenseBgeVector`、L1/L2 缓存）、`V8ReferenceSemanticCache`、`V8IdentitySketch`
  - `V8PsbmtDetector.kt`：Pre-BGE 严格纯净快路径与多信号错章主检测器
  - `V8ChapterQualityGate.kt`：正文清洗与质量/非正文闸门
  - `V8BookCastProfile.kt`：动态人物角色档案与叙事人称分析
  - `V8WorldFingerprint.kt`：7 类通用世界观设定指纹
  - `V8SalientNgramProfile.kt` / `V8BigramProfile.kt`：DF 加权显著词袋与中段拼接切点扫描
  - `V8FragmentCoherenceAnalyzer.kt`：多书碎片拼接防盗分析
  - `V8CrossSourceVerifier.kt`：去镜像跨源独立核验
  - `V8ValidationPlanner.kt` / `V8TailBoundarySearchSession.kt` / `V8TailBoundarySelector.kt`：锚点规划、`O(log N)` 边界搜索与结果稳定化
  - `V8SourceChapterValidator.kt`：单轮全量编排、BGE 窗口预取与性能可观测埋点
- **App 端侧调度与持久化集成**：[app/src/main/java/com/ldp/reader/source/](app/src/main/java/com/ldp/reader/source/)
  - `SourceEngineV8BgeModelProvider.kt`（资产原子释放与 60s 空闲 Session 回收）
  - `SourceEngineV8MarkCache.kt` / `SourceEngineIntegrityMarkSchema.kt`（版本化 schema 与内容摘要缓存）
  - `SourceEngineCatalogMarkRegistry.kt` / `SourceEngineV8ValidationTracker.kt` / `SourceEngineFullCatalogScanSession.kt`（目录标记联动与扫描进度追踪）

---

## 测试与评测

- **运行核心引擎单测与 ONNX 模型基准**：
  ```bash
  ./gradlew :source-engine:test
  ```
- **运行多书语料 / Holdout-100 评测**（`V8BgeCorpusEvalTest`）：
  ```bash
  V8_BGE_CORPUS=/path/to/corpus.json ./gradlew :source-engine:test --tests "*V8BgeCorpusEvalTest*"
  # Blind Holdout-100 评测
  V8_BGE_RUN_HOLDOUT=1 V8_BGE_CORPUS=/path/to/holdout_100.json ./gradlew :source-engine:test --tests "*V8BgeCorpusEvalTest*"
  ```
- **端侧 arm64 设备 / 模拟器全链路评测**：
  参见 [V8MultiGenreEmulatorInstrumentedTest.kt](app/src/androidTest/java/com/ldp/reader/source/V8MultiGenreEmulatorInstrumentedTest.kt)，在设备端通过 `onnxruntime-android` 验证多题材、200 本及 Holdout-100 语料。

---

## License

This project is licensed under the MIT License. See [LICENSE](LICENSE).
