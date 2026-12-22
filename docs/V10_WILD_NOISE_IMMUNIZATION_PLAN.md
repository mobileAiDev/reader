# V10 Wild-Noise Immunization & Real-World Robustness Training Plan

**Status**: Approved V10 Training Roadmap Addition (Recorded 2026-12-19)  
**Scope**: Stage C Dataset Construction (`ml/data/v10_build_dataset.py`), Stage D Dual-Teacher Distillation (`ml/teacher/v10_distill_dual_teachers.py`), Stage E Student Training (`ml/train/train_student.py`), Stage F Blind Stress Evaluation, and Stage G Kotlin Edge Pre-Gate (`V8ChapterQualityGate.kt`).

---

## 1. Core Principle: Pure Ground-Truth Mother Corpus + Symmetric Wild-Noise Immunization

1. **Why Stage B (`clean_complete_1200.jsonl`) Must Remain 100% Sanitized**:
   - Raw pirate-site noise is **strongly correlated with specific source domains** (e.g., Site A appends `**` censor masks and `.icu` bare domains; Site B has page-split mid-sentence line breaks; Site C is spotless).
   - Leaving raw site noise inside the base corpus creates **source-fingerprint shortcuts** when synthesizing cross-book negative pairs (`WHOLE_FOREIGN_*`, `MID_CHAPTER_SPLICE`) and risks **ground-truth label inversion** if real pirate splices leak into `label=0`.
2. **Why Stage C–E Must Re-Inject Real-World Noise Symmetrically ("Noise Vaccine")**:
   - At runtime on Android (`ContentCleaner.kt` -> `V8ChapterQualityGate.kt` -> `V9Tokenizer.kt` -> `V9CognitiveChapterValidator.kt`), novel variations of pirate noise inevitably penetrate regex pre-filters.
   - A "greenhouse-only" model trained exclusively on spotless paragraphs can over-react to benign surface anomalies, elevating `paraContamProbs` or false-triggering `hasMidSplice` / `soupTriggered`.
   - **Mathematical Invariance Rule**: Every benign wild-noise perturbation $N$ is injected with **identical probability $p$ across both positive (`label=0`) and negative (`label=1/2/3`) chapters** ($I(N; Y) = 0$), while keeping `para_labels = 0.0` and `cut_para_idx = -1` on perturbed clean paragraphs. This forces both teachers and the `12L-768d` student to marginalize out surface formatting/watermark noise and judge strictly by character/plot/world coherence.

---

## 2. Eight-Category Wild-Noise Taxonomy & Stage C Injection Spec (`v10_build_dataset.py`)

Overall perturbation budget: **~18%–22% of training & validation samples** receive 1–2 sampled perturbations from the 8 families below (applied **symmetrically** across `CLEAN_CONTIGUOUS`, `CLEAN_POV_CUTAWAY`, `WHOLE_FOREIGN_*`, and `MID_CHAPTER_SPLICE`):

| ID | Real-World Noise Family | Concrete Wild Examples Penetrating Edge Regex | Injection Rate & Label Rule | Failure Prevented |
|---|---|---|---|---|
| **N1** | **漏网裸域名与防正则变形网址 / 导流暗桩** | 段内裸域名 (`biquge99.icu`, `69shuba.cx`)、点号/斜杠拆分 (`w·w·w·x·x·x·点com`)、全角字母 (`ｂｉｑｕｇｅ．ｃｏｍ`)、谐音导流 (`搜薇~信~号`) | `4%` 对称注入随机段落首/尾；好章该段 `para_label=0.0` | 防止某段末尾带残余域名被误判成半章串书切点 (`cut_para_idx`) |
| **N2** | **防屏蔽和谐词：星号 / 方框 / 拼音 / 拆字** | `政*府`、`shā人`、`sǐ亡`、`**`、`口口`、`木仓`、单字括号 `【血】` | `4%` 对称对段内 1–4 个词做 `**`/`口口`/拼音/星号分隔替换 | 防止刑侦/战斗/都市章因密集 `**` 或拼音防和谐被误判为乱码或碎片汤 |
| **N3** | **正文末尾良性作者 PS / 感谢名单 / 完结小尾巴** | 3,000 字正常正文最后挂 1–2 行：`PS：感谢xxx打赏盟主，今晚还有一更！`、`（本章完）`、`求张月票~` | `5%` 对称追加在好章与整章异书末尾（**好章末尾 PS 段 `para_label` 严格标 `0.0`**） | **最关键防误报**：防止把正常正文结尾的 2 行作者碎碎念误判成“尾部半章拼接串书” (`MID_CHAPTER_SPLICE`) |
| **N4** | **多页抓取拼接裂缝与极端断行畸变** | (a) 翻页处一句话在汉字中间被硬劈成两段（无句号断行）+ 残余 `(2/3)`；(b) 连续 8–15 段粘连成不换行大坨长段；(c) 对话碎行 | `4%` 对称对随机段落执行“句中硬劈两段”或“多段粘连合并” | 防止多页目录/正文翻页拼接处的无标点断行被误判成盗版硬切口 |
| **N5** | **漏网重复章首标题 / 分卷头 / 更新时间头** | 首段残留 `第一卷 潜龙 第320章 破境（4000字大章）`、`更新时间：2026-xx-xx 字数：3210` | `3%` 对称注入章首第 0 段（在现有 `18%` 标准标题基础上扩展带卷名/字数变体） | 防止章首元信息头触发首段异常高污染分 |
| **N6** | **全半角英文标点混排 / 简繁混入 / 字体反爬形近错字** | 英文直引号/逗号 `, . ! "?"` 混替中文标点、局部段落转繁体、偶发 OCR/TTF 形近字替换 (`的->白勺`, 偶发错字) | `3%` 对称对局部或整章做半角标点替换 / 少量形近错字扰动 | 防止港台繁体源、TXT 转换源或字体反爬还原源因标点风格差异导致 `styleCos` 暴跌误报 |
| **N7** | **网文原生非叙事结构块（系统面板 / 聊天盖楼 / 诗词）** | 从真实母本保留并强化采样含 `【宿主：...】【属性：...】`、`1L/2L 论坛体` 的正常章节进入 `CLEAN_*` 与 `teacher_core` | 在 `CLEAN_CONTIGUOUS` 与 `teacher_core` 中保底采样 ≥ `5%` 高冒号/括号密度原生章节 | 防止游戏/玄幻系统面板或现代文微信群聊段落被当成异物切开 |
| **N8** | **端侧在线跳读与缺章上下文残缺（空 `prev_tail` + 远距稀疏锚点）** | 用户直接跳读最新章或前章缺章导致 `prev_tail=""`，仅靠前 2 章安全锚 + 1–2 个中段动态探针锚判别第 1000+ 章 | 已内置并锁定：`sparse_probe` 模式下 `65%` 置空 `prev_tail` | 保证真机跳读与动态探针冷启动时不依赖相邻上一章尾巴也能稳健判别 |

---

## 3. Integration Across Training Stages (Stage C -> Stage G)

### 3.1 Stage C — Dataset Builder (`ml/data/v10_build_dataset.py`)
- Add deterministic module `apply_symmetric_wild_noise_immunization(record, rng)` controlled by `--wild-noise-prob 0.20` (enabled by default for V10 production build) **after** base window assembly and **before** tokenization/teacher packing.
- Persist `"wild_noise_tags": [...]` in sidecar audit metadata so validation can measure **Clean-FPR on Clean-Standard vs. Clean-With-Wild-Noise** separately!
- Gate check: Surface classifier (`TF-IDF + char/punct stats`) trying to predict `chapter_label` from `wild_noise_tags` patterns must have **ROC-AUC `<= 0.52`** (confirming zero shortcut leakage).

### 3.2 Stage D — Dual-Teacher Distillation (`ml/teacher/v10_distill_dual_teachers.py`)
- Include perturbed clean & negative samples inside the `7,200` `teacher_core.jsonl` subset (~15% share) so both `Qwen3.5-35B-A3B-4bit` and `Qwen3.8-27B-4bit` explicitly emit calibrated soft labels demonstrating **noise invariance** to the student.

### 3.3 Stage E — Student Training (`ml/train/train_student.py`)
- Add ringan online token/punctuation jitter (2% random half-width punctuation swap / minor whitespace-newline merge during DataLoader collation on non-teacher epochs) + track a dedicated validation watchdog metric:
  - **`val_wild_noise_clean_fpr <= 2.0%`** (must match clean-standard FPR without degradation)
  - **`val_benign_ps_tail_false_splice_rate <= 1.0%`** (clean chapters ending with 1–2 lines of benign author PS must NOT trigger `MID_CHAPTER_SPLICE`).

### 3.4 Stage F — 6th Blind Benchmark Suite: `WildNoise-Stress`
- Alongside the 5 existing frozen blind benchmarks (`Holdout-100`, `WideSpan-40`, `LivePirate`, `Kouwen`, `MultiGenre`), run a dedicated **Zero-Tuning Wild-Noise Stress Test** injecting N1–N6 perturbations into frozen blind clean chapters to verify **`FPR increase <= +0.4%`** and **`F1 drop <= 0.3%`** on INT8 (`L10+L11 FP32`) ONNX runtime.

### 3.5 Stage G — Kotlin Edge Pre-Gate Hardening (`V8ChapterQualityGate.kt`)
- Expand `inlineShellPatterns` in `V8ChapterQualityGate.kt` to strip mid-paragraph bare domains (`.icu`, `.cx`, `.tw`, `.xyz`, `.top`, `.la`, `.cc`), full-width/dot-separated URL variants, and residual `(第x/y页)` markers before tokenization — establishing defense-in-depth (**98% stripped at edge gate + 100% neural immunity on the remaining 2% novel variants**).
