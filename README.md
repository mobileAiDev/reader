# Reader

Reader 是一款主打 **纯端侧离线认知引擎（`NovelGuardNet` 12 层双向 RoPE Transformer + ONNX Runtime `1.26.0`）** 的 Android 阅读器项目。我们将传统“静态文本相似度分类”重构为 **离线大模型逆向蒸馏 + 单次全章注意力机制探针 + 单书在线记忆 + 段落级跨源基因缝合**，所有推理、诊断、切点定位与坏段修补均在手机本地完成，无需云端大模型推理。

> **核心思路一句话概括**：先用 **`Qwen2.5-7B-Instruct`** 逆向探查真正负责“认全书 / 判连贯 / 抓碎片”的稀疏专职注意力头并分解信息论压缩增益，再将这套机制蒸馏进一颗 **12 层双向 RoPE Transformer**（`NovelGuardNet`）——在单次前向推理中直接抽出 **216 维六区域注意力探针**，配合单书快权重记忆与三态状态机，实现低误报识别与无感跨源段落级自愈。

---

## 端到端系统架构总览

```mermaid
flowchart TD
    A["1. 下载缓存与推理解耦 (P0 前台优先 / P1 探针包 / P2 全本倒序静默缓存)"] --> B["2. V9DynamicProbePlanner 自适应动态探针 (短书全扫 / 长书早停与 A-B-C 扩张)"]
    B --> C["3. NovelGuardNet 12L 双向 RoPE Transformer (单次全章前向 + 216 维注意力探针)"]
    C --> D["4. 单书在线认知层 (Titans 快权重 + HippoRAG 图扩散 + 三态状态机)"]
    D -- "MAIN (确认主线)" --> E["更新 40-54 KB 本地 .nv9m 记忆快照"]
    D -- "SUSPENDED_BRANCH (支线暂挂)" --> F["隔离待定栈，等待后文实体汇合回溯转正"]
    D -- "CIRCUIT_BROKEN (确认异常)" --> G["5. V9SurgicalChapterStitcher 跨源段落级缝合与前台诊断复用"]
    E --> H["目录角标与 0 ms 重启缓存 (SourceEngineV8MarkCache / SourceEngineCatalogMarkRegistry)"]
    F --> H
    G --> H
```

---

## 核心亮点：逆向蒸馏 Transformer 骨干与专职注意力头

### 1. 离线教师逆向探针（`Qwen2.5-7B-Instruct` → 端侧 12L 学生模型）

我们在 `Qwen2.5-7B-Instruct-4bit`（MLX，28 层、3584 维、28 Query 头）第 `14..24` 层共 **`11 × 28 = 308` 个注意力头** 上跑完了机制可解释性探针实验（详见 [docs/V9_MECHANISTIC_PROBE_REPORT.md](docs/V9_MECHANISTIC_PROBE_REPORT.md)），同时将上下文压缩增益正交拆解为两项：

- **全书归属增益**：`G_book = H_noctx - H_book`（剔除章内自压缩后，前文记忆对当前段的净压缩收益，专门抓“整章换书”）；
- **章内连贯增益**：`G_local = H_prior - H_noctx`（段与段之间的局部叙事连贯性，专门抓“VIP 防盗碎片汤”与“半章硬切口”）。

严格 5 折按书分组交叉验证（OOF）表明，大模型内部确实存在 **三组高度正交的稀疏专职注意力头**：

| 专职注意力头类别 | `Qwen2.5-7B` 实测 Top-8 `(层, 头)` | 单头 ROC-AUC | Fisher `d'` | 核心分工与机制行为 |
| :--- | :--- | :---: | :---: | :--- |
| **世界指代检索头**（World Retrieval / `r_book`） | `L19H2`, `L22H6`, `L22H5`, `L22H3`, `L14H21`, `L15H26`, `L18H23`, `L16H12` | `0.961–0.978` | `2.52–3.02` | 从当前章跨长距离回看历史 `ctx` 槽位；即使“零熟人切配角视角”仍显著高于整章外书（`0.880` OOF AUC） |
| **局部叙事连贯头**（Local Coherence / `r_local`） | `L16H27`, `L22H9`, `L19H4`, `L20H24`, `L19H25`, `L18H22`, `L19H16`, `L21H23` | `0.999–1.000` | `4.66–5.08` | 紧盯相邻前 `1..2` 段；一旦遇到多书碎片汤或半章拼接切口，该指标瞬间骤降（`argmin r_local` 切点误差仅 `0.25` 段） |
| **注意力汇聚坍缩头**（Attention Sink / `r_sink`） | `L16H27`, `L17H22`, `L16H4`, `L18H19`, `L18H16`, `L22H9`, `L19H25`, `L20H24` | `0.997–1.000` | `4.44–5.95` | 当句子彼此失去语义关联时，把大量注意力质量“倾倒”给序列首部 `[SINK]`（真实线上盗版集零样本 `AUC = 1.000`） |

*(随后由离线教师蒸馏管线 `ml/teacher/distill_teacher.py` 将 `G_book / G_local` 软标签、切点冲击与段落级污染曲线蒸馏至端侧学生模型。)*

### 2. 端侧学生模型 `NovelGuardNet` 规格

学生模型基于无偏置 **12 层双向 RoFormerV2** 改造（[ml/model/novel_guard_net.py](ml/model/novel_guard_net.py)、[ml/train/train_student.py](ml/train/train_student.py)），以 **选择性混合精度 INT8** 导出为自包含 ONNX：

| 规格项 | 参数值 | 设计说明 |
| :--- | :--- | :--- |
| 骨干架构 | 12 层无偏置双向 `RoFormerV2` | `hidden_size = 768`、`12` 注意力头（`head_dim = 64`）、`intermediate_size = 3072`、无参 FP32 安全 `RMSNorm` |
| 位置编码与长窗口 | 纯实数 **NTK-RoPE**（`base = 100000.0`, `max_pos = 4096`） | 分块 Q-chunked Attention（`chunk_size = 512`），适配 ONNX 与移动端有界显存 |
| 词表与输入打包 | 字符级中文词表（`vocab_size = 12,000`） | 自适应窗口：`fast_seq_len = 1280` / 边界二次重算 `full_seq_len = 2048`（最多 `96` 段） |
| 混合精度量化 | **`layers.0..9` INT8 + `layers.10..11` FP32** | 体积 `174.74 MiB`（`183,224,187 B`）；保住顶层 2 层 FP32 实现 **量化二分类 F1 掉点 `0.00`** |
| 推理运行时 | `onnxruntime-android:1.26.0`（`arm64-v8a`） | `OptLevel.ALL_OPT`，最多 `4` 线程；空闲 **60 秒**（`IDLE_RELEASE_MS = 60_000L`）自动释放 Native 内存 |

### 3. 25 个不旋转前缀记忆槽（Prefix Memory Tokens）

为了彻底打破传统滑窗“跨几百章就失忆”的物理限制，我们在序列最前端拼入 **25 个不施加 RoPE 旋转** 的固定记忆槽（与正文通过 `segment_ids` 严格区分：`1=prev_tail`, `2=current`, `3=next`）：

- **`pos 0`（1 槽）**：`[SINK]` 全局注意力汇聚槽（由预训练 `[CLS]` 向量初始化）；
- **`pos 1..8`（8 槽）**：`M_style` 文风记忆槽（`8 × 384`，独立 `mem_dim = 384`；Kotlin 端采用 **双开书锚点永久钉固 + 6 槽环形轮转**）；
- **`pos 9..24`（16 槽）**：`M_plot` 剧情记忆槽（`16 × 384`，持久化跨章世界观、人物与设定表征）。

---

## 前向内部注意力探针与四大联合任务头

### 1. 零 `L × L` 矩阵导出的 216 维六区域注意力探针

传统做法导出 `L × L` 注意力矩阵会导致内存爆炸。`NovelGuardNet` 直接在 **前向计算内部**（学生顶层 `layers.9, 10, 11`，共 `3 × 12 = 36` 个注意力头），仅以每段的 **`<PARA>` 锚点 Token** 作为 Query，在线汇总投向 **6 个结构化区域** 的注意力质量，输出紧凑的 **`[B, P, 216]`** 机制探针特征（`3 层 × 12 头 × 6 区域 = 216` 维）：

| 探针区域 | 对应 Token 范围 | 捕获的注意力现象 |
| :--- | :--- | :--- |
| `r_sink` | `pos 0`（`[SINK]`） | 叙事失焦、防盗乱码与碎片汤引发的汇聚坍缩率 |
| `r_style` | `pos 1..8`（`M_style`） | 当前段向本书恒定笔触记忆槽的回看强度 |
| `r_plot` | `pos 9..24`（`M_plot`）+ `prev_tail`（`seg=1`） | 跨长程剧情与前章尾衔接的检索回看率（世界指代头） |
| `r_local_prev` | 当前章 `p_{t-1}, p_{t-2}` | 相邻上文的局部叙事连贯率，对碎片汤与切口断崖最敏感 |
| `r_local_next` | 当前章 `p_{>t}`（及可选 `next`） | 双向 Transformer 的**后向汇合注意力**——后文接回主线可提前照亮前文新视角 |
| `r_prefix` | 当前章 `p_{<t}` 全部上文 | 跨象限前缀注意力回看总质量，用于识别中段换书导致的上下文断层 |

### 2. 四大任务头（单次 ONNX 前向输出 11 个张量）

1. **文风一致性头（`style_vec`, `style_match`）**：输出 128 维 L2 归一化文风向量与匹配 logit（训练期挂载梯度反转层 GRL 书本/题材对抗头 `book_adv_head` / `genre_adv_head` 剥离显式噪声，推理期零开销剔除）。
2. **段落级与整章多任务检测头（`para_contam_logits`, `para_gain_pred`, `para_probe_summary`, `chapter_logits`, `soup_logit`）**：将每段隐藏态 `768` 维 + 注意力探针 `216` 维 + 记忆余弦统计 `6` 维拼接后送入 **双层 1D-CNN（`kernel = 3, 5`）**，同步预测逐段污染概率、蒸馏压缩增益曲线、3 维探针摘要、整章 5 分类（正常连续 / 整章外书 / 半章拼接 / VIP 碎片汤 / 非正文占位）以及碎片汤指数。
3. **切点指针头（`cut_logits`，含索引 `P` 的 `NO_CUT` 槽）**：将 `h_t`、隐状态一阶差分 **`h_t - h_{t-1}`** 与 **216 维注意力探针一阶差分 `probe_t - probe_{t-1}`** 拼接输入 MLP，精准捕捉半章缝合那一刻的注意力跃变切口。
4. **门控记忆更新与快权重嵌入头（`mem_style_next`, `mem_plot_next`, `ttt_embed`）**：使用双路 GRU 门控残差网络在固定 `384` 维空间内生成下一章 `M_style` / `M_plot` 候选记忆，并输出供端侧 Titans 在线测试时更新使用的 `128` 维 `ttt_embed`。

---

## 单书在线认知记忆、动态探针与跨源缝合

1. **三层认知记忆与防误杀状态机**（`source-engine/.../content/v9/`）：
   - **Titans 快权重记忆**（`V9TitansFastWeightMemory`）：每本书维护一个 `128 → 64 → 128` 残差 MLP，通过惊奇度梯度与权重衰减在线验证句法/世界观兼容性，触发异常免疫排斥。
   - **HippoRAG 实体关联图**（`V9HippoRagGraph`）：新视角人物先进入待定子图，后续章节一旦与主线实体同框，通过 **Personalized PageRank（个性化图扩散）** 能量回流实现回溯转正。
   - **三态分支状态机**（`V9ThreeStateBranchMachine`）：在 `MAIN`（放行更新）、`SUSPENDED_BRANCH`（支线挂起保护）、`CIRCUIT_BROKEN`（确认异常熔断）之间流转，并持久化为紧凑的二进制 `.nv9m` 快照（约 **`40–54 KB`/书**，`V9BookMemoryFileStore`）。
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
| **真实线上盗版集（`LivePirate`）** | 线上实采样本 | **F1 = `98.74%`，误报仅 `0.88%`** |
| **半章拼接切点定位** | 千本 `1,007` 次 + 全书 `24` 次 | **`±1` 段命中率 `95.06% ~ 100.0%`**，平均误差 **`0.18–0.34` 段（`3–9` 字）** |
| **验证集分项检出（INT8, `L=1280`）** | 未见作者 `3,600` 章 | 非正文 **`100%`**、半章拼接 **`87.4%`**、VIP 碎片汤 **`86.1%`**（孤立单章外书 `14.9%–28.6%` 保守防误杀） |
| **千本跳窗压力盲测总盘（Wave C）** | `1,007 + 24` 本 / `15,604` 章 | 总准确率 **`90.82%`**（P `84.05%` / R `66.28%` / F1 `0.7411` / FPR `3.11%`；注：仅 5 章记忆跨 500 章跳考） |
| **真机延迟与内存（`PKR110` / `SM8750`）** | ARM64 `threads=4` | `L=1024 p50 = 766 ms`、`L=1280 p50 = 1,108 ms`、`L=2048` 峰值 PSS **`742.0 MB`** |
| **2,477 章动态探针实机 E2E（《凡人修仙传》）** | `2,451` 正文章 | 总耗时 **`76.88 s`**，仅评估 `48+8` 章（省约 **`97.3%`** 算力），`TOTAL PSS = 605.3 MiB`，**`0` 崩溃** |

---

## 模型获取与构建（外部 Release 托管）

为保持 Git 仓库轻量，**`model_quantized.onnx`（`174.74 MiB`）不提交至 Git 历史**，而是托管于 GitHub Release，并通过清单与脚本做 SHA-256 校验：

- **Release 标签**：[`v9-model-v3-stage2c-early-l1011`](https://github.com/mobileAiDev/reader/releases/tag/v9-model-v3-stage2c-early-l1011)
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
- **离线教师探针、蒸馏与训练管线**：[ml/](ml/)
  - `ml/probes/`：`Qwen2.5-7B` 机制探针与热力图脚本（`mechanistic_probe.py`, `plot_probes.py`）
  - `ml/teacher/`：教师压缩增益与软标签蒸馏（`distill_teacher.py`）
  - `ml/model/`：`NovelGuardNet` 12L 骨干、6 区域注意力探针、ONNX 混合精度量化导出（`novel_guard_net.py`, `export_onnx.py`）
  - `ml/train/`：两阶段训练与 Gate 5 阈值校准（`train_student.py`, `calibrate.py`）
- **Kotlin 核心引擎（`source-engine`）**：[source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/](source-engine/src/main/kotlin/com/ldp/reader/sourceengine/content/v9/)
  - `V9NovelGuardModel.kt` / `V9Tokenizer.kt`：纯 Kotlin 分词与 ONNX 推理封装
  - `V9CognitiveChapterValidator.kt` / `V9BookMemorySnapshot.kt`：认知编排、`.nv9m` 二进制快照与只读隔离
  - `V9TitansFastWeightMemory.kt` / `V9HippoRagGraph.kt` / `V9ThreeStateBranchMachine.kt`：快权重记忆、图扩散与三态状态机
  - `V9DynamicProbePlanner.kt`：自适应长书动态探针与 A/B/C 扩张规划器
  - `V9SurgicalChapterStitcher.kt` / `V9CrossSourceVerifier.kt`：跨源错位对齐与段落级基因缝合
- **App 端侧解耦调度**：[app/src/main/java/com/ldp/reader/source/](app/src/main/java/com/ldp/reader/source/)
  - `SourceEngineV8BgeModelProvider.kt`（V9 ONNX 会话与 60s 空闲回收）
  - `SourceEngineLocalChapterDownloader.kt`（P1 探针包 / 紧急插队 / P2 全本倒序静默缓存）
  - `SourceEngineV9LocalInferenceEngine.kt`（100% 纯本地推理、动态探针与诊断产出）
  - `SourceEngineReaderContentProvider.kt`（独立 `p2RequestScope` 生命周期与前台诊断复用）
- **技术报告文档**：
  - [docs/V9_COGNITIVE_ENGINE_REPORT.md](docs/V9_COGNITIVE_ENGINE_REPORT.md)（完整验证、量化、Wave C 盲测、真机与 Commit 2 报告）
  - [docs/V9_MECHANISTIC_PROBE_REPORT.md](docs/V9_MECHANISTIC_PROBE_REPORT.md)（`Qwen2.5-7B` 机制可解释性注意力头探针报告）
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
