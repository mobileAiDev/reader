# Reader

Reader 是一款主打 **纯端侧离线认知引擎（`NovelGuardNet` 12 层双向 RoPE Transformer + ONNX Runtime `1.26.0`）** 的 Android **书籍错章识别**与阅读器项目。我们将传统“黑盒文本分类 / 静态向量相似度”彻底反转，采用 **“逆练 Transformer”** 的思路——不丢弃模型内部的注意力矩阵，而是**反向利用注意力断层、汇聚坍缩与跨段回看骤降等物理现象**，结合单书在线记忆与段落级跨源基因缝合，在手机本地实现低误报书籍错章识别与无感自愈。

> **核心思路一句话概括**：常规用法只取 Transformer 最后一层输出做分类，而我们**“逆练”自注意力机制本身**——直接把顶层 `layers.9..11`（`3 × 12 = 36` 个注意力头）的 **六区域注意力分布与一阶差分（`216` 维探针）** 当作错章、拼接与乱序碎片错章的“心电图”：注意力无处安放倒向 `[SINK]` 就是乱序碎片错章，相邻段回看瞬间断崖就是半章拼接切口，文风与剧情双槽失联就是异书入侵，后向注意力重新连通就是合法支线汇合。

---

## 核心亮点：逆练 Transformer——反向利用注意力断层机制

### 1. 为什么叫“逆练”？

传统 NLP 书籍错章识别把 Transformer 当作黑盒编码器：只拿最终池化向量算余弦相似度，却扔掉了模型前向过程中信息密度最高的 **中间注意力拓扑**。这在真实书籍连载场景里极易踩坑——比如同题材外书和正常“切配角视角”在句表相似度上很难区分，而半章拼接或乱序碎片错章又会被整章池化平均掉。

**`NovelGuardNet` 反其道而行之**：直接把 Transformer 的 **“注意力失效与断层行为”** 变成一等判据，在单次前向推理中直接读取顶层 **`layers.9, 10, 11`（`3 × 12 = 36` 个注意力头）** 从每段 **`<PARA>` 锚点 Token** 发出的 **六区域注意力质量分布（`3 × 12 × 6 = 216` 维）**，不导出 `L × L` 大矩阵，零额外显存爆炸即可捕获 **四大逆向注意力信号**：

| 逆练注意力机制 | 观测通道与目标区域 | 反向利用的物理现象 | 专治的真实错章场景 |
| :--- | :--- | :--- | :--- |
| **1. 注意力汇聚坍缩** | `r_sink`（`pos 0` `[SINK]` 槽） | 正常文本总能找到语义锚点；一旦遭遇乱序拼接，注意力“无处安放”，被迫把多余质量倾倒至序列首部 `[SINK]` | **乱序碎片错章、多书片段拼凑** |
| **2. 局部连贯断崖与一阶差分切口** | `r_local_prev`（`p_{t-1..t-2}`）+ `r_prefix`（`p_{<t}`）+ **`probe_t - probe_{t-1}`** | 正常叙事的相邻段回看能量平滑稳定；一旦跨入拼接污染段，局部回看质量瞬间骤断，相邻探针差分直接形成尖锐脉冲 | **半章硬截断拼接、精确到段/字的手术刀切口**（误差仅 `3–9` 字） |
| **3. 全书双轨记忆回看断层** | `r_style`（`pos 1..8 M_style`）+ `r_plot`（`pos 9..24 M_plot` + `prev_tail`） | 将全书文风底色与剧情记忆钉在 25 个不旋转前缀槽；异书入侵会触发文风+剧情双重断层，而正常切视角时 `r_style` 与 `r_local_prev` 依然稳健 | **整章外书入侵 vs 合法切配角视角/新地图** |
| **4. 双向后向汇合反照** | `r_local_next`（当前章 `p_{>t}` 及可选 `next`） | 利用双向 Transformer 的后向注意力通道：即便章节前半段全是陌生角色，只要后文接回主线，后向注意力会反向照亮前文段落 | **防止把合理伏笔铺垫与群像支线误杀成错章** |

### 2. 端侧模型 `NovelGuardNet` 规格

模型基于无偏置 **12 层双向 RoFormerV2** 改造（[ml/model/novel_guard_net.py](ml/model/novel_guard_net.py)、[ml/train/train_student.py](ml/train/train_student.py)），以 **选择性混合精度 INT8** 导出为自包含 ONNX：

| 规格项 | 参数值 | 设计说明 |
| :--- | :--- | :--- |
| 骨干架构 | 12 层无偏置双向 `RoFormerV2` | `hidden_size = 768`、`12` 注意力头（`head_dim = 64`）、`intermediate_size = 3072`、无参 FP32 安全 `RMSNorm` |
| 位置编码与长窗口 | 纯实数 **NTK-RoPE**（`base = 100000.0`, `max_pos = 4096`） | 分块 Q-chunked Attention（`chunk_size = 512`），适配 ONNX 与移动端有界显存 |
| 词表与输入打包 | 字符级中文词表（`vocab_size = 12,000`） | 自适应窗口：`fast_seq_len = 1280` / 边界二次重算 `full_seq_len = 2048`（最多 `96` 段） |
| 混合精度量化 | **`layers.0..9` INT8 + `layers.10..11` FP32** | 体积 `174.74 MiB`（`183,224,221 B`）；保住顶层 2 层探针层 FP32，`real_int8` 二分类 F1 掉点仅 **`0.0014`**（`L=2048` 决策一致率 **`99.75%`**） |
| 推理运行时 | `onnxruntime-android:1.26.0`（`arm64-v8a`） | `OptLevel.ALL_OPT`，最多 `4` 线程；空闲 **60 秒**（`IDLE_RELEASE_MS = 60_000L`）自动释放 Native 内存 |

### 3. 25 个不旋转前缀记忆槽（Prefix Memory Tokens）

为了彻底打破传统滑窗“跨几百章就失忆”的物理限制，我们在序列最前端拼入 **25 个不施加 RoPE 旋转** 的固定记忆槽（与正文通过 `segment_ids` 严格区分：`1=prev_tail`, `2=current`, `3=next`）：

- **`pos 0`（1 槽）**：`[SINK]` 全局注意力汇聚槽（由预训练 `[CLS]` 向量初始化，专门承接失焦/碎片坍缩质量）；
- **`pos 1..8`（8 槽）**：`M_style` 文风记忆槽（`8 × 384`，独立 `mem_dim = 384`；Kotlin 端采用 **双开书锚点永久钉固 + 6 槽环形轮转**）；
- **`pos 9..24`（16 槽）**：`M_plot` 剧情记忆槽（`16 × 384`，持久化跨章世界观、人物与设定表征）。

---

## 端到端系统架构总览

```mermaid
flowchart TD
    A["1. 下载缓存与推理解耦 (P0 前台优先 / P1 探针包 / P2 全本倒序静默缓存)"] --> B["2. V9DynamicProbePlanner 自适应动态探针 (短书全扫 / 长书早停与 A-B-C 扩张)"]
    B --> C["3. 逆练 NovelGuardNet 12L Transformer (单次全章前向 + 216 维注意力断层探针)"]
    C --> D["4. 轻量记忆与三态判定 (V9CoreCastExtractor Top-32 锚点 + 三态分支)"]
    D -- "MAIN (确认主线)" --> E["更新约 12-18 KB 本地 .nv9m 记忆快照"]
    D -- "SUSPENDED_BRANCH (边界挂起)" --> F["保守保护（不标错章、不触发异常熔断）"]
    D -- "CIRCUIT_BROKEN (确认异常)" --> G["5. V9SurgicalChapterStitcher 跨源段落级缝合与前台诊断复用"]
    E --> H["目录角标与 0 ms 重启缓存 (SourceEngineV8MarkCache / SourceEngineCatalogMarkRegistry)"]
    F --> H
    G --> H
```

---

## 前向内部六区域探针与四大联合任务头

### 1. 零 `L × L` 矩阵导出的 216 维探针明细

在前向计算内部，顶层 `layers.9, 10, 11`（`3 × 12 = 36` 个注意力头）仅对每段 `<PARA>` 锚点 Token 实时汇总投向以下 **6 个结构化区域** 的注意力权重之和，输出紧凑张量 **`[B, P, 216]`**：

| 探针区域 | 对应 Token 范围 | 捕获的注意力现象 |
| :--- | :--- | :--- |
| `r_sink` | `pos 0`（`[SINK]`） | 叙事失焦、乱码与乱序碎片错章引发的汇聚坍缩率 |
| `r_style` | `pos 1..8`（`M_style`） | 当前段向本书恒定笔触记忆槽的回看强度 |
| `r_plot` | `pos 9..24`（`M_plot`）+ `prev_tail`（`seg=1`） | 跨长程剧情与前章尾衔接的检索回看率 |
| `r_local_prev` | 当前章 `p_{t-1}, p_{t-2}` | 相邻上文的局部叙事连贯率，对碎片汤与切口断崖最敏感 |
| `r_local_next` | 当前章 `p_{>t}`（及可选 `next`） | 双向 Transformer 的**后向汇合注意力**——后文接回主线可提前照亮前文新视角 |
| `r_prefix` | 当前章 `p_{<t}` 全部上文 | 跨象限前缀注意力回看总质量，用于识别中段换书导致的上下文断层 |

### 2. 四大任务头（单次 ONNX 前向输出 11 个张量）

1. **文风一致性头（`style_vec`, `style_match`）**：输出 128 维 L2 归一化文风向量与匹配 logit（训练期挂载梯度反转层 GRL 对抗分支剥离显式噪声，推理期零开销剔除）。
2. **段落级与整章多任务检测头（`para_contam_logits`, `para_gain_pred`, `para_probe_summary`, `chapter_logits`, `soup_logit`）**：将每段隐藏态 `768` 维 + 注意力探针 `216` 维 + 记忆余弦统计 `6` 维拼接后送入 **双层 1D-CNN（`kernel = 3, 5`）**，同步预测逐段污染概率、信息连续性预测曲线、3 维探针摘要、整章 5 分类（正常连续 / 整章外书 / 半章拼接 / 乱序碎片错章 / 非正文占位）以及碎片化异常指数。
3. **切点指针头（`cut_logits`，含索引 `P` 的 `NO_CUT` 槽）**：将 `h_t`、隐状态一阶差分 **`h_t - h_{t-1}`** 与 **216 维注意力探针一阶差分 `probe_t - probe_{t-1}`** 拼接输入 MLP，精准捕捉半章缝合那一刻的注意力跃变切口。
4. **门控记忆更新头（`mem_style_next`, `mem_plot_next`, `ttt_embed`）**：使用双路 GRU 门控残差网络在固定 `384` 维空间内生成下一章 `M_style` / `M_plot` 候选记忆；ONNX 接口仍保留 `128` 维 `ttt_embed` 输出张量以兼容契约（当前端侧已精简掉在线 MLP 更新，直接使用门控记忆槽与文风质心）。

---

## 单书在线认知记忆、动态探针与跨源缝合

1. **轻量单书神经记忆与三态判定**（`source-engine/.../content/v9/`）：
   - **紧凑 `.nv9m` 神经记忆快照**（`V9BookMemorySnapshot`，`"NV10"` v2）：已移除旧版 `33 KB` Titans 在线 MLP 与 HippoRAG 图扩散块，仅保留模型实际消费的 `memStyle`（`8 × 384` float16）、`memPlot`（`16 × 384` float16）、`styleCentroid`（`128` float32）与 `coreCast`；固定未压缩载荷 **`18.9 KB`**（旧版 `"NV9M"` v1 为 `52.5 KB`），真机压缩落盘实测约 **`12–18 KB`/书**（`V9BookMemoryFileStore`，兼容读取旧 v1 文件）。
   - **核心角色锚点提取**（`V9CoreCastExtractor`）：单遍提取高频确认核心角色名（`O(1)` 哈希查找，上限 **`32`** 个/书），用于保护合法切视角并辅助识别同作者异书。
   - **三态分支判定**（`V9CognitiveChapterValidator` 内 `V9BranchState`）：直接依据模型校准输出与 `coreCast` 锚点命中，在 `MAIN`（放行更新记忆）、`SUSPENDED_BRANCH`（边界挂起保护，避免误报）、`CIRCUIT_BROKEN`（确认异常）之间判定。
2. **下载缓存与纯本地推理解耦**（`SourceEngineLocalChapterDownloader` + `SourceEngineV9LocalInferenceEngine`）：
   - `System 1` 仅负责按优先级下载 `.txt` 缓存并避让前台翻页（`waitForForegroundNetworkIdle`），完全不碰 ONNX；
   - `System 2` 纯消费本地磁盘缓存（`usedNetwork = false`），开关关闭时零下载、零推理、零前台 ONNX 调用。
3. **自适应动态探针调度**（`V9DynamicProbePlanner`）：
   - `< 80` 章短书保留完整正序扫描；
   - `≥ 80` 章长书执行 **`P0 前台优先 → P1 首轮探针包（Phase 0 基线 ≤ 8 锚点 + 标题异常/焦点/中段/尾哨兵/尾部 24 章密集块）→ P2 倒序全本静默缓存`**；
   - 探测窗口统一复用只读冻结的 **`CleanBaselineSnapshot`**（`deepCopy()` + `persistSnapshotOverride = false`），杜绝跳转/二分探测污染全书记忆；健康长书 Round 2 即可早停（`≤ 75` 章），检出异常自动触发 **策略 A（尾内垫验 8 章）/ 策略 B（指数回跳 + 二分 + 局部顺推）/ 策略 C（中段双向扩张遇连续 4 净章即停）**；终态写入 `targetChapterIndexes = orderedTargetIndexes` 支持重启 `0 ms` `CACHE_HIT`。
4. **段落级跨源基因缝合与前台诊断复用**（`V9SurgicalChapterStitcher` + `V9CrossSourceVerifier`）：
   - 后台扫描缓存每章 `V9ParagraphDiagnostic`，前台打开异常章时直接复用切点与逐段污染分（零重复 `analyzeChapter`），保住健康前半章、去镜像跨源对齐备用源并验证拼接缝合处连贯度。

---

## 实测准确率与端侧性能

完整实验细节与分层口径见 [docs/V9_COGNITIVE_ENGINE_REPORT.md](docs/V9_COGNITIVE_ENGINE_REPORT.md)。

| 评测维度 | 样本规模 | 核心实测结果 |
| :--- | :--- | :--- |
| **真实完整全书顺读（`Complete-v2`）** | `24` 本全书 / `6,514` 正常章 | 正常章准确率 **`98.42%`**（误报率 **`1.58%`**，千章长篇仅 **`0.50%`**；Q4−Q1 漂移仅 `+0.21%`） |
| **书尾异常检出（`Complete-v2`）** | `72` 尾章异常 | **Precision `100%` / Recall `79.17%` / F1 `0.8837`** |
| **真实线上错章实采集** | 线上实采样本 | **F1 = `98.74%`，误报仅 `0.88%`** |
| **半章拼接切点定位** | 千本 `1,007` 次 + 全书 `24` 次 | **`±1` 段命中率 `95.06% ~ 100.0%`**，平均误差 **`0.18–0.34` 段（`3–9` 字）** |
| **当前模型验证集校准（INT8, `L=1280`）** | `4,800` 章（`config.json`） | 正常 FPR **`1.92%`**（连续 **`1.18%`** / 切视角 **`2.99%`**）；碎片化异常 **`99.17%`**（AUC `0.9995`）、非正文/占位 **`99.31%`**、半章拼接 **`89.19%`**（`L=2048` 切点 MAE `0.54` 段）；整章异书（同作者/同题材/跨题材） **`38.37% / 57.01% / 61.11%`** 保守防误杀 |
| **千本跳窗压力盲测总盘（Wave C）** | `1,007 + 24` 本 / `15,604` 章 | 总准确率 **`90.82%`**（P `84.05%` / R `66.28%` / F1 `0.7411` / FPR `3.11%`；注：仅 5 章记忆跨 500 章跳考） |
| **真机延迟与内存（`PKR110` / `SM8750`）** | ARM64 `threads=4` | `L=1024 p50 = 766 ms`、`L=1280 p50 = 1,108 ms`、`L=2048` 峰值 PSS **`742.0 MB`** |
| **2,477 章动态探针实机 E2E（《凡人修仙传》）** | `2,451` 正文章 | 总耗时 **`76.88 s`**，仅评估 `48+8` 章（省约 **`97.3%`** 算力），`TOTAL PSS = 605.3 MiB`，**`0` 崩溃** |

---

## 模型获取与构建（外部 Release 托管）

为保持 Git 仓库轻量，**`model_quantized.onnx`（`174.74 MiB`）不提交至 Git 历史**，而是托管于 GitHub Release，并通过清单与脚本做 SHA-256 校验：

- **Release 标签**：[`v10-model-dual-teacher-stage2c-l1011`](https://github.com/mobileAiDev/reader/releases/tag/v10-model-dual-teacher-stage2c-l1011)
- **模型清单**：[app/src/main/assets/novel-guard-v9-onnx/model_manifest.json](app/src/main/assets/novel-guard-v9-onnx/model_manifest.json)（随仓保留 `config.json` 与 `vocab.txt`）
- **拉取模型到本地**：
  ```bash
  ./scripts/fetch_v9_model.sh
  ```
- **构建与校验**：在线执行 `./gradlew :app:assembleRelease` 时，`:app:verifyV9ModelAsset` 会自动校验（或在缺失时调用 `fetch_v9_model.sh` 下载）`model_quantized.onnx`。

---

## 核心代码目录

- **模型资产与拉取脚本**：
  - [app/src/main/assets/novel-guard-v9-onnx/](app/src/main/assets/novel-guard-v9-onnx/)（`config.json`, `vocab.txt`, `model_manifest.json`）
  - [scripts/fetch_v9_model.sh](scripts/fetch_v9_model.sh)
- **模型结构、训练与量化导出**：[ml/](ml/)
  - `ml/model/`：`NovelGuardNet` 12L 骨干、6 区域注意力断层探针、ONNX 混合精度量化导出（`novel_guard_net.py`, `export_onnx.py`）
  - `ml/train/`：两阶段训练与 Gate 5 阈值校准（`train_student.py`, `calibrate.py`）
- **Kotlin 核心引擎（`source-engine`）**：[source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/](source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/)
  - `V9NovelGuardModel.kt` / `V9Tokenizer.kt`：纯 Kotlin 分词与 ONNX 推理封装
  - `V9CognitiveChapterValidator.kt` / `V9BookMemorySnapshot.kt`：模型直出校验、`Top-32` `coreCast` 锚点提取、三态判定与 `.nv9m`（`"NV10"` v2）二进制快照
  - `V9DynamicProbePlanner.kt`：自适应长书动态探针与 A/B/C 扩张规划器
  - `V9SurgicalChapterStitcher.kt` / `V9CrossSourceVerifier.kt`：跨源错位对齐与段落级基因缝合
- **App 端侧解耦调度**：[app/src/main/java/com/ldp/reader/source/](app/src/main/java/com/ldp/reader/source/)
  - `SourceEngineV8BgeModelProvider.kt`（V9 ONNX 会话与 60s 空闲回收）
  - `SourceEngineLocalChapterDownloader.kt`（P1 探针包 / 紧急插队 / P2 全本倒序静默缓存）
  - `SourceEngineV9LocalInferenceEngine.kt`（100% 纯本地推理、动态探针与诊断产出）
  - `SourceEngineReaderContentProvider.kt`（独立 `p2RequestScope` 生命周期与前台诊断复用）
- **技术报告文档**：
  - [docs/V9_COGNITIVE_ENGINE_REPORT.md](docs/V9_COGNITIVE_ENGINE_REPORT.md)（完整验证、量化、Wave C 盲测、真机与 Commit 2 报告）
  - [docs/V9_CROSS_PLATFORM_ONNX_CONTRACT.md](docs/V9_CROSS_PLATFORM_ONNX_CONTRACT.md)（跨平台 ONNX 输入输出张量契约）

---

## 测试与构建

```bash
# 1. 下载并校验 V9 ONNX 模型（本地已有匹配文件时自动秒过）
./scripts/fetch_v9_model.sh

# 2. 运行核心引擎与 App 全部单元测试 + 构建 Debug / Release APK
./gradlew :source-engine:test :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

---

## License

This project is licensed under the MIT License. See [LICENSE](LICENSE).
