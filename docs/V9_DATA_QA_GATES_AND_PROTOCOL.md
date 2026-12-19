# V9 Data QA Gates & Multi-Agent Proof-of-Read Quarantine Protocol

**Status**: Active Production Contract  
**Scope**: Data acquisition (`crawl_extra_books.py`), dataset assembly (`build_dataset.py`), surgical sanitization (`clean_dataset_surgical.py`), automated gate verification (`verify_dataset_gates.py`), student training (`train_student.py`), and ONNX calibration/export (`calibrate.py`, `export_onnx.py`).

---

## 1. Design Philosophy: Zero Silent Fallbacks

Every V9 data failure discovered during corpus audit stemmed from a **silent fallback** masking corrupt inputs:
1. Search adapters matched by title alone and silently overwrote `scrapedAuthor` with `curated_author` when a homonym book was scraped (e.g., `《卿本风流》` scraping 林家成 while labeling 意千重; `《忍冬》` scraping 九月葵 while labeling Twentine; `《超神玩家》` scraping 失落叶 while labeling 齐佩甲).
2. Missing or corrupted authors fell back to `__anon_<title>`, exempting them from Train/Val author-disjoint assertions and allowing cross-split author leakage (e.g., `《何以笙箫默》` by 顾漫).
3. `WHOLE_FOREIGN_SAME_AUTHOR` and `WHOLE_FOREIGN_SAME_GENRE` silently fell back into `tfidf_same_genre` (~14% non-same-author pollution) or `tfidf_cross_genre` when pools were sparse, without persisting donor provenance (`donor_book_id`, `donor_author_id`, `donor_genre_id`).
4. `MID_CHAPTER_SPLICE` (`8–28` paras), `VIP_FRAGMENT_SOUP` (`8–23` paras), and `NON_STORY_AND_STUB` (`chapter_label == 4`, hardcoded `5` paras) had length distributions disjoint from `CLEAN_*` / `WHOLE_FOREIGN_*` (78–82% piled at `34` paras), allowing surface classifiers to bypass semantics.
5. Hard-dropping zero-entity-overlap chapters would destroy genuine multi-POV flashbacks (`《一生一世美人骨》`, `《原来我是妖二代》`).

The **Five-Gate Fail-Loud System + Multi-Agent Proof-of-Read Quarantine Protocol** eliminates all silent fallbacks and gates every pipeline transition.

| Gate | Stage | Owner / Artifact | Enforcement Mode |
|---|---|---|---|
| **Gate 1** | Acquisition, Alias & Donor Purity | [crawl_extra_books.py](file:///Users/macbook/Documents/project/reader/ml/data/crawl_extra_books.py), [build_dataset.py](file:///Users/macbook/Documents/project/reader/ml/data/build_dataset.py), [author_aliases.json](file:///Users/macbook/Documents/project/reader/ml/data/author_aliases.json) | Hard fail (`ValueError` / reject with `[audit-reject]`); ambiguous tails routed to `quarantine_review.jsonl` |
| **Gate 2** | Tier-1 Watermark Cleaning & Surface Debiasing | [build_dataset.py](file:///Users/macbook/Documents/project/reader/ml/data/build_dataset.py), `verify_dataset_gates.py` | Zero Tier-1 regex hits + bounded Train→Val / BookGroupCV surface AUC |
| **Gate 3** | 7B Teacher Reverse Check & Triage | `Qwen2.5-7B-Instruct-4bit` (`distill_teacher.py`) | Diagnostic triage (`VIP_SOUP`, `HALF_SPLICE`, spoof extras) + Quarantine handoff |
| **Gate 4** | Training Dynamic Circuit Breaker & Watchdogs | [train_student.py](file:///Users/macbook/Documents/project/reader/ml/train/train_student.py) | Dynamic loss masking on `chapter_label == 0 & has_teacher` + per-archetype FPR gates |
| **Gate 5** | Export, Validation Calibration & Blind Release | [calibrate.py](file:///Users/macbook/Documents/project/reader/ml/train/calibrate.py), [export_onnx.py](file:///Users/macbook/Documents/project/reader/ml/model/export_onnx.py) | Strict parity, `clean_fpr <= 2.0%`, `F1 drop < 0.5%`, zero blind-set tuning |

---

## 2. Gate 1 — Acquisition, Metadata Purity & Donor Invariants

### 2.1 Author Alias Truth Table (`author_aliases.json`)
All author normalization across crawling, dataset building, and surgical sanitization must go through `load_author_aliases()` and `canonicalize_author(name, aliases_cfg)` backed by [author_aliases.json](file:///Users/macbook/Documents/project/reader/ml/data/author_aliases.json):
- **`strip_prefixes`**: `["作者：", "作者:"]` (stripped iteratively, tolerating optional whitespace before `:`/`：`).
- **`strip_suffixes`**: `["著"]` (stripped only when remaining stem length is `>= 2` for 1-char suffixes).
- **`author_aliases`**: explicit verified pen-name / casing / typo canonicalizations:
  - `"本物天下霸唱" -> "天下霸唱"`
  - `"九当家" -> "飞天鱼"`
  - `"Priest" -> "priest"`
  - `"twentine" -> "Twentine"`
  - `"儿东水寿" -> "耳东水寿"`
- **`title_author_overrides`**: explicit fixes for raw corpora missing/corrupt author metadata (`何以笙箫默`, `书剑恩仇录`, `神雕侠侣`, `偷偷藏不住`, `民调局异闻录`, `亏成首富从游戏开始`, `杉杉来吃`, `知否知否应是绿肥红瘦`, `盗墓笔记`).
- **`do_not_merge_pairs`** (hard non-merge invariant validated on config load, canonicalization, and `author_id` assignment):
  - `["江南", "烟雨江南"]`
  - `["狐尾的笔", "熊狼狗"]`
  - `["Twentine", "池侨"]`
  - Any configuration or normalization rule collapsing a forbidden pair case-insensitively raises `ValueError`.

### 2.2 Fail-Loud Crawler Contract (`crawl_extra_books.py`)
1. **Search Adapter Compatibility**: `_search_wxscs`, `_search_sangshixs`, `_search_xbotaodz`, `_search_2kk`, `_search_kk169`, and `_search_luoxiadushu` accept `expected_author` and verify `_authors_compatible(cand_author, expected_author)` whenever candidate author text is available on search cards, skipping homonym wrong-author results rather than returning the first title match.
2. **TOC & Final Verification**: `fetch_one_book` runs `resolve_and_verify_author(...)` both right after `toc_fn` (fast-fail before fetching chapters) and before emitting the record:
   - Requires non-empty `scrapedAuthor` (`raw_author`).
   - Rejects `canonicalize_author(raw_author) == normalize_title(title)` (`author_equals_title`).
   - Enforces `canonicalize_author(raw_author) == canonicalize_author(curated_author)` whenever `curated_author` is provided and `!= "未知"`.
   - Rejects internal contradictions (`toc_author` vs `search_author` canonical mismatch).
   - Mismatches emit explicit `[audit-reject]` logs and reject the source/book (`return None`), **never** overwriting `scrapedAuthor` with `curated_author`.

### 2.3 Dataset Merge, Split & Shingle Deduplication (`build_dataset.py`)
- **Zero `__anon_*` Exemption**: `__anon_*` fallback keys are completely removed. `load_and_merge_books` raises `ValueError` if any book still has an empty canonical author or `canonical_author == norm_title`.
- **100% Author-Disjoint Train/Val Split**: `split_train_val_books` groups all books by `author_key = canonical_author.lower()` with no `__anon_` bypasses and asserts `train_authors & val_authors == ∅` and `train_titles & val_titles == ∅`.
- **Frozen Test Set Exclusion**: Zero title overlap against `corpus_holdout_100.json`, `corpus_widespan_40.json`, `kouwen_real_full_tail.json`, and `real_wrong_chapter_samples`.
- **Zero Same-Book / Cross-Book Duplicate Shingles**:
  - Inside-book deduplication combines punctuation-stripped prefix hashing (`re.sub(r"[^\u4e00-\u9fffa-zA-Z0-9]", "", joined)[:220]`) with shift-invariant winnowing (`k=24, w=32`, rejecting chapters with `>= 6` shared shingles and `>= 0.45` min-overlap ratio) — eliminating comma-stripped duplicates (`《连城诀》` pos 12–17), repeated-chapter artifacts (`《四嫁》` pos 12–14, `《忍冬》` pos 11), and duplicate chapters (`《我真没想重生啊》` pos 22–23, `《骄阳似我》` pos 2–3).
  - Cross-book winnowing (`>= 8` shared shingles across first 8 chapters) catches alternate-title or chapter-shifted duplicate books (`《隋乱》` vs `《家园》`, `《三生道诀》` vs `《最强弃少》`, `《民国谍影》` vs `《谍影风云》`).

### 2.4 Pure-Blood Donor Invariants
`SCHEMA_KEYS` persists `donor_book_id`, `donor_author_id`, and `donor_genre_id` (`-1` when not single-donor), enforced by `strip_and_validate_record`:
- `WHOLE_FOREIGN_SAME_AUTHOR`: `donor_book_id >= 0`, `donor_book_id != book_id`, `donor_author_id == author_id`. Raises `ValueError` if `books_with_author_pair` or `same_author_partners` is empty (no `tfidf_same_genre` fallback).
- `WHOLE_FOREIGN_SAME_GENRE`: `donor_book_id >= 0`, `donor_book_id != book_id`, `donor_genre_id == genre_id`, `donor_author_id != author_id`. Raises `ValueError` if `books_with_same_genre` is empty (no cross-genre fallback).
- `WHOLE_FOREIGN_CROSS_GENRE`: `donor_book_id >= 0`, `donor_book_id != book_id`, `donor_genre_id != genre_id`, `donor_author_id != author_id`. Raises `ValueError` if cross-genre pool is empty.
- `MID_CHAPTER_SPLICE`: `donor_book_id >= 0`, `donor_book_id != book_id`.
- `CLEAN_CONTIGUOUS`, `CLEAN_POV_CUTAWAY`, `VIP_FRAGMENT_SOUP`, `NON_STORY_AND_STUB`: `donor_book_id == -1`, `donor_author_id == -1`, `donor_genre_id == -1`.

### 2.5 Why "Tail-vs-Head Entity Overlap == 0" Routes to `quarantine_review.jsonl` Instead of Hard-Drop
A naive rule that hard-drops any chapter where `tail_entities ∩ head_anchor_entities == ∅` is **catastrophically wrong** for literary narrative modeling:
- **Genuine Hard Positives Are Indistinguishable by Overlap Alone**: Multi-POV cutaways, past-life arcs, and villain/sub-plot chapters intentionally introduce a separate cast with zero overlap against early-chapter anchors. Empirical Proof-of-Read audits documented in `author_aliases.json["exonerated_hard_positives"]` confirmed real clean chapters in:
  - `《一生一世美人骨》` (canonical 清河崔氏 / 周生辰 past-life POV switch)
  - `《原来我是妖二代》` (canonical late-Qing 端王载漪 / 李姌 flashback; `5` clean POV cutaway samples)
  - `《乌云遇皎月》` (canonical 陈宝珠 / 谭皎 / 邬遇 dual-POV hostage arc)
  - `《天骄无双》` (canonical 古乐 / 迪克森 / 胡克船长 POV cutaway)
  - `《怨气撞铃》` (canonical 岳峰 / 石嘉信 male-lead POV switch)
  Hard-dropping zero-overlap chapters would strip away the hardest genuine `CLEAN_POV_CUTAWAY` training signal and cause catastrophic false positives on multi-POV novels in production.
- **Confirmed Corruptions Caught via Quarantine**: Conversely, several zero-overlap anomalies proved upon full-text inspection to be real scraper corruption (`quarantined_whole_books` / `quarantined_chapters`), including `《大漠苍狼》` (fake sequel), `《逆龙道》` (`cs_gunner` prefix contaminating anchors), `《忍冬》` (wrong book + soup), `《四嫁》` pos 12–17 (wrong female-emperor book 木挽心 / 凤驰云 + repeats), `《大江大河》` pos 15–17 (bundled sequel `艰难的制造`), and `《一念永恒》` pos 0–2 (`我欲封天` prequel sidestories).
- **Mandatory Routing Rule**: Chapters/samples with `tail_vs_head_entity_overlap == 0` MUST be written to `quarantine_review.jsonl` for **multi-agent full-text Proof-of-Read** before either whitelisting into `exonerated_hard_positives` or quarantining into `quarantined_*`.

---

## 3. Gate 2 — Zero Tier-1 Watermarks & Surface Indistinguishability

### 3.1 Tier-1 Watermark Regexes (`r01–r15`) & Header-Appeal Cleaning
All paragraph cleaning runs `clean_paragraph_line()` in [build_dataset.py](file:///Users/macbook/Documents/project/reader/ml/data/build_dataset.py), applying all **15 verified zero-FP Tier-1 regexes (`r01–r15`)** plus header-appeal cleaning while strictly avoiding unanchored generic terms (`书屋`, `猫扑`, `起点`, `纵横`, `红袖`):

| ID | Target Pattern | Mode | Anchoring / Zero-FP Guard |
|---|---|---|---|
| `r01` | `kk169` / `CTRL+D` bookmark prompt (`如果您中途有事离开，请按` / `CTRL+D` / `键保存当前页面至收藏夹...`, `kk169.(net\|la\|com)`) | Line drop + inline | Exact multi-phrase prompt or `CTRL+D` / `kk169` domain |
| `r02` | `zj_bktj();` / `readx();` JS injections | Inline strip | Explicit `zj_bktj` / `readx` call syntax (`readx();` prefix removed without dropping story text) |
| `r03` | `猫扑中文` / `(猫扑中文 ) ( )` / `百度搜索阅读最新最全的 猫扑中文` | Inline strip | Anchored to `猫扑中文` — never matches prose like `妖猫扑去` |
| `r04` | `高速文字首发` / `本站域名..._` / `// 看最新章节 //` | Inline strip | Preserves narrative prose following `_` |
| `r05` | `子午书屋` + obfuscated domain tail (`we ilishi_org`, `ziwu shuwu#com`, `ｗｅｉlishi．ｏｒｇ`) | Inline strip | Anchored to `子午书屋` — never matches `徐乐书屋`, `深夜书屋` |
| `r06` | Obfuscated URLs (`w/w/w.⑵⑸⑻zw.com`, `.81ZW.`, `we ilishi_org`, `ziwu shuwu#com`, etc.) | Inline strip | Requires known domain token, `w/w/w.`, or `(token + sep){1,3} + TLD` — preserves `（zèng）`, initials |
| `r07` | Inline anti-censor tokens (`更］新。`, `全]文字ｏ`) | Inline strip | Exact split-char + bracket + optional `ｏ` signature |
| `r08` | HTML tags (`</br>`, `<br/>`, `<hr>`, `<p>`, `<div>`, `<span>`, `?BR>`) | Inline strip | Explicit HTML tag name whitelist — preserves emoticons like `>_<` and `>o<` |
| `r09` | `（未完待续）` / `（本章完）` (half/full-width parens, optional `。`/`!`) | Inline strip | Exact end-marker tokens |
| `r10` | `【选1最多...】` interactive reader polls | Inline strip | Anchored `【选\d+最多...】` |
| `r11` | BOM & zero-width chars (`\ufeff`, `\u200b-\u200d`, `\ufffe`) | Inline strip | Invisible formatting codepoints only |
| `r12` | Unicode Private Use Area (`[\ue000-\uf8ff]+`) | Inline strip | PUA mojibake range only |
| `r13` | `∵∴` anti-crawl symbols (`[∵∴]+`) | Inline strip | Exact symbols only |
| `r14` | Single-CJK anti-censor wrappers (`『色』` → `色`, `〖乱〗` → `乱`) | Inline unwrap (`\1`) | Strictly single CJK character inside `『』`/`〖〗` — preserves multi-char `『世界』` |
| `r15` | Cross-book site tails & begging lines (`更新最快的\S+`, `求收藏求点击求推荐\S*`, `（新的一天，求推荐，求收藏）`) | Line drop | Anchored full-line patterns only |
| **Header Appeal** | `推荐收藏支持老鱼，谢谢各位！`, `，需要大家的推荐和收藏！老鱼拜谢！`, `――――――――正文如下：`, `【求推荐，求收藏...】` | Line drop + inline | Anchored appeal/divider forms — preserves character/noun phrases like `老鱼叔`, `老鱼人` |

**Gate 2 Watermark Assertion**: `0` matches across `r01–r15` in serialized `train.jsonl`, `val.jsonl`, and `teacher_core.jsonl`.

### 3.2 Length & Fragment Debiasing Contract
To destroy surface length/punctuation shortcuts in `build_dataset.py`:
- **`CLEAN_*` and `WHOLE_FOREIGN_*`**: `window_paragraphs(..., min_paras=12, max_paras=34)` samples target paragraph count across `12..34` instead of saturating at `34`.
- **`MID_CHAPTER_SPLICE`**: draws `total_p` across `10..34` (with `own_pool` & `for_pool` up to `28` paras), directly overlapping `CLEAN_*`/`WHOLE_FOREIGN_*`.
- **`VIP_FRAGMENT_SOUP`**: draws total paragraph counts across `10..34` in all 3 modes (whole soup `10..34`, prefix+soup `10..34`, fake-heading+soup `9..33` + `1`), and `extract_sentences` lowers the fragment threshold to `len >= 6` so short sentence/dialogue fragments mirror natural prose length and punctuation distributions.
- **`NON_STORY_AND_STUB` (`chapter_label == 4`)**: `_build_author_note_paragraphs` diversifies benign note lengths across `2..12` paragraphs instead of hardcoded `5`.

### 3.3 Calibrated Split Surface Classifier Thresholds
Using character n-gram TF-IDF + length/punctuation surface features evaluated under **BookGroupCV** and **Train → Val**:
- **`CLEAN` vs `WHOLE_FOREIGN` ROC-AUC `<= 0.58`**
- **`CLEAN` vs `MID_CHAPTER_SPLICE` ROC-AUC `<= 0.72`**
- **`CLEAN` vs `VIP_FRAGMENT_SOUP` ROC-AUC `<= 0.78`**

---

## 4. Gate 3 — 7B Teacher Reverse Check & Empirical Limits

`Qwen2.5-7B-Instruct-4bit` (`distill_teacher.py`) computes token-aligned orthogonal compression gains (`G_book = H_noctx - H_book`, `G_local = H_prior - H_noctx`, `G_total = G_local + G_book`) and layer `14–24` specialist attention probe summaries (`r_book`, `r_local`, `r_sink`, boundary `min_G_total`) over `teacher_core.jsonl`:
- **Where Gate 3 Excels**:
  - Multi-book `VIP_SOUP`: `0.999` OOF attention (`r_local` / `r_local - r_sink`) and `1.000` `G_local` AUC on synthetic soup; `1.000` zero-shot AUC on segregated live fragment-soup (`real_wrong_chapter_samples`), catching **99.9%+** of fragment-soup and fourth-wall/spoof anomalies (`《佳期如梦》` spoof stories, `《光明纪元》` pos 17 ticket note + soup, `《我的征途是星辰大海》` pos 13 leave note + song lyrics).
  - `HALF_SPLICE`: `1.000` AUC and `0.00` paragraph MAE via boundary `argmin G_total`.
- **Empirical Limits (Why Gate 1 + Quarantine Remain Mandatory)**:
  - **Coherent same-genre / same-domain book swaps and bundled sequels** (e.g., `《四嫁》` wrong female-emperor chapters `木挽心/凤驰云`, `《大漠苍狼》` coherent fake sequel, `《大江大河》` bundled sequel `艰难的制造`) retain intact intra-chapter narrative cohesion (`G_local ~ +1.12` bits/token, normal `r_local` and `r_sink`). When early anchors are weak or stylistically similar, Gate 3 alone can miss coherent swaps.
  - Therefore, Gate 3 acts as an **orthogonal teacher verifier and anomaly detector**, working in concert with Gate 1 provenance/shingle checks and multi-agent Proof-of-Read quarantine rather than replacing them.

---

## 5. Gate 4 — Training Dynamic Circuit Breaker & Watchdog Metrics

Implemented directly in `compute_student_losses` and `evaluate_validation` of [train_student.py](file:///Users/macbook/Documents/project/reader/ml/train/train_student.py):

### 5.1 Dynamic Teacher Circuit Breaker
- **Strict Scope**: Fires **ONLY** when `(chapter_labels == 0) & (has_teacher > 0.5)` and valid teacher paragraphs exist (`t_mask_para.sum(dim=-1) > 0.5`). It **NEVER** fires on `chapter_labels == 4` (`NON_STORY_AND_STUB` benign author notes), yielding **100% precision / 0% NON_STORY collision**.
- **Anomaly Score**:
  - `p_book_anom = sigmoid(-12.0 * teacher_g_book - 10.0 * (r_book_t - 0.155))`
  - `p_local_anom = sigmoid(-1.2 * (teacher_g_total - 1.15) - 16.0 * (r_local_t - 0.130) + 10.0 * (r_sink_t - 0.320))`
  - `z_teacher = max(p_book_anom, p_local_anom)`
- **Trigger Condition**: `disagree_clean` trips if **`z_teacher >= 0.88` on `>= 43%` of valid teacher paragraphs** (`frac_high_anom >= 0.43`).
- **Circuit Action (`keep_gt = (~disagree_clean).float()`)**:
  - Zeroes conflicting hard ground-truth supervision (`loss_para_gt`, `loss_chapter`, `style_match_mask`, `des_ch_loss`, `loss_ttt_pos`) on the flagged sample.
  - Retains soft teacher supervision (`loss_para_soft`, `loss_probe`, `loss_gain`) so residual noisy clean labels cannot poison the student.

### 5.2 Per-Archetype Validation Watchdog Thresholds
Tracked every validation checkpoint on `val.jsonl`:
- **`clean_contiguous_fpr <= 1.0%`** (`0.010`)
- **`clean_pov_cutaway_fpr <= 3.5%`** (`0.035`)
- **Overall `clean_fpr <= 2.0%`** (`0.020`)

---

## 6. Gate 5 — Export, Calibration & Blind Release Thresholds

1. **ONNX FP32 & Dynamic QUInt8 Parity** ([export_onnx.py](file:///Users/macbook/Documents/project/reader/ml/model/export_onnx.py)):
   - `max_abs(PyTorch FP32 - ONNX FP32) < 1e-4` across all 11 output tensors on real (`L=1280`, `P=96`, with/without memory) and synthetic (`L=512`, `P=17`) inputs.
   - `cosine(FP32, INT8) > 0.99` for both `style_vec` and `ttt_embed`.
   - Single `OrtSession` sequential dynamic-shape execution verified across `L in {512, 1024, 1280, 2048, 4096}` and `P in 1..96`.
2. **Validation-Only Threshold Sweep** ([calibrate.py](file:///Users/macbook/Documents/project/reader/ml/train/calibrate.py)):
   - Sweeps all `V9ModelThresholds` keys **strictly on `val.jsonl`** (never tuning on frozen holdout/widespan/live sets).
   - Enforces **`clean_fpr <= 0.02`** (`max_clean_fpr = 0.02`) under exact `V9CognitiveChapterValidator` decision rules.
   - Enforces **`quant_f1_drop < 0.005`** (`< 0.5%` drop from FP32 to INT8 on both `binary_anomaly_f1` and `chapter_macro_f1`).
3. **Blind Release & Cross-Platform Parity**:
   - After final threshold freeze, run once on strictly segregated blind test sets (`corpus_holdout_100.json`, `corpus_widespan_40.json`, `kouwen_real_full_tail.json`, `real_wrong_chapter_samples`) and verify all 5 cross-platform ONNX/Tokenizer/Desensitizer/`NV9M` parity gates in [V9_CROSS_PLATFORM_ONNX_CONTRACT.md](file:///Users/macbook/Documents/project/reader/docs/V9_CROSS_PLATFORM_ONNX_CONTRACT.md#L489-L512).

---

## 7. Multi-Agent Proof-of-Read (`audit_manifest.jsonl`) Protocol for Corpus Expansions

Every future expansion of `extra_train_books.json` or raw training corpora MUST pass this auditable workflow before training:

1. **Automated Pre-Screen (Gates 1–3)**:
   - Crawl with fail-loud author enforcement (`crawl_extra_books.py`).
   - Run `build_dataset.py` + `verify_dataset_gates.py`; emit any flagged records (`tail_vs_head_entity_overlap == 0`, suspicious near-duplicate books/chapters, metadata boundary warnings, or Gate 3 teacher anomalies) to `quarantine_review.jsonl`.
2. **Independent Multi-Agent Full-Text Proof-of-Read**:
   - Partition `quarantine_review.jsonl` shards across independent reviewer subagents.
   - Each reviewer MUST read the **full anchor chapters**, **surrounding contiguous chapters**, and **full flagged chapter text** (verifying character lineage, plot continuity, style/tone, and scrape artifacts — never deciding from summary heuristics or overlap counts alone).
3. **Structured `audit_manifest.jsonl` Sign-Off**:
   Each reviewed entry appends a JSON object to `audit_manifest.jsonl` containing:
   ```json
   {
     "book_id": 148,
     "title": "一生一世美人骨",
     "split": "train",
     "sample_ids": ["..."],
     "positions": [12, 13],
     "triage_trigger": "tail_vs_head_entity_overlap == 0",
     "verdict": "EXONERATE_HARD_POSITIVE",
     "evidence_quotes": ["清河崔氏...", "周生辰..."],
     "cast_trace": "Canonical past-life POV arc matching core protagonist lineage",
     "reviewer_agent": "subagent-proof-of-read-01",
     "timestamp_utc": "2026-12-16T02:30:00Z"
   }
   ```
   Allowed `verdict` values:
   - `EXONERATE_HARD_POSITIVE` -> append to `author_aliases.json["exonerated_hard_positives"]`
   - `QUARANTINE_CHAPTER` -> append to `author_aliases.json["quarantined_chapters"]`
   - `QUARANTINE_BOOK` -> append to `author_aliases.json["quarantined_whole_books"]`
   - `FIX_METADATA` -> append to `author_aliases.json["book_metadata_fixes"]` / `title_author_overrides`
4. **Sanitize & Re-Verify**:
   - Apply `clean_dataset_surgical.py` (for incremental cache patches) or `build_dataset.py` (for clean rebuilds), then re-run `verify_dataset_gates.py` until **100% of Gate 1 & Gate 2 checks pass with zero warnings** before launching Stage 1/2 training.
