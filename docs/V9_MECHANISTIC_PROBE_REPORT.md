# V9 Wave 1 Mechanistic Probe Report (`Qwen2.5-7B-Instruct-4bit` MLX)

**Date**: 2026-12-15  
**Scope & Zero-Leakage Guarantee**: All probe development, entity masking, and evaluations ran strictly offline on [probe_dataset.json](file:///Users/macbook/Documents/project/reader/ml/probes/probe_dataset.json) built exclusively from DEV corpora [corpus_200.json](file:///Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/bge_eval/corpus_200.json) and [corpus_multigenre.json](file:///Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/bge_eval/corpus_multigenre.json). Zero holdout or widespan files (`corpus_holdout_100.json`, `corpus_widespan_40.json`) were accessed or tuned on. A strictly segregated observational zero-shot check on [real_pirate_samples.json](file:///Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/v6_live_eval/real_pirate_samples.json) (`15` live pirate soup + `10` live clean control chapters) is reported separately in Section 7.

---

## 1. Executive Summary & Wave 1 Go/No-Go Gate Assessment

**VERDICT: GO (`PASS` — Exceeds `ROC-AUC >= 0.80` Wave 1 Gate across all core detection tasks)**

Using `mlx-lm` on `Qwen2.5-7B-Instruct-4bit` (`28` layers, `d = 3584`, `28` query heads / `4` KV heads, Apple M1 Pro 32 GB), decomposed LLM compression gains (`G_book`, `G_local`) and 5-fold out-of-fold (OOF) mechanistic attention head probes (`r_book`, `r_local`, `r_sink`) decisively clear the `0.80` ROC-AUC threshold on every target failure mode—including zero-cast POV cutaways (`0.880–0.958`), 1st-person chapters (`1.000`), mid-chapter splices (`1.000` AUC, `0.00` paragraph cut-point MAE), and VIP multi-book paragraph soup (`0.999–1.000` synthetic, `1.000` zero-shot live pirate).

| Target Discrimination / Localization Task | Paradigm 1 (Titans/TTT) | Paradigm 2 (Attn Heads OOF) | Paradigm 3 (Compression + CP) | Paradigm 4 (Masked Style) | Gate (`>= 0.80`) |
|---|---:|---:|---:|---:|---|
| **`CLEAN_POV_CUTAWAY` (20) vs `WHOLE_FOREIGN` (20)** | `0.713` (`surprise`) | **`0.880`** (`r_book`) | **`0.910`** (`G_book`) / **`0.958`** (`head3_G_book`) | `0.698` (`G_style_book`) | **PASS** (P2, P3) |
| **`CLEAN_FIRST_PERSON` (10) vs `WHOLE_FOREIGN` (20)** | — | — | **`1.000`** (`G_book`) / **`0.995`** (`p0_G_tot`) | **`0.915`** (`G_style_book`) | **PASS** (P3, P4) |
| **`ALL_CLEAN` (50) vs `WHOLE_FOREIGN` (20)** | **`0.829`** (`surprise`) | **`0.948`** (`r_book`) | **`0.964`** (`G_book`) | **`0.851`** (`G_style_book`) | **PASS** (All 4) |
| **`VIP_SOUP` (15) vs Coherent Chapters (70)** | — | **`0.999`** (`r_local` / `r_local-r_sink`) | **`1.000`** (`G_local` / `G_local_tail`) | — | **PASS** (P2, P3) |
| **`HALF_SPLICE` (20) Detection vs Clean (50)** | — | `0.708` (`cross_quad`), **`0.974`** (`max_r_sink`) | **`0.950`** (`CUSUM G_total`), **`1.000`** (`min_G_total`) | — | **PASS** (P2, P3) |
| **`HALF_SPLICE` (20) Cut-Point Localization (MAE)** | — | `0.25` para (`min_r_local`, `95%` ≤1) | **`0.00` para** (`min_G_total`, `100%` exact) | — | **EXACT** |
| *Obs. Zero-Shot*: Live `REAL_VIP_SOUP` (15) vs Clean (10) | — | **`1.000`** (`r_local`, `r_sink`) | **`0.987`** (`G_local`), **`1.000`** (`G_local_tail`) | — | *Segregated Check* |

### Key Mechanistic Insights for Wave 2 Architecture
1. **Orthogonal Compression Decomposition Resolves Whole-Foreign Confounding**: Naive whole-chapter `mean(G_total) = mean(H_prior - H_book)` fails on `WHOLE_FOREIGN` (`0.583` AUC vs POV cutaways) because paragraphs `p_1..p_{T-1}` inside a coherent foreign chapter still compress each other (`G_local = 1.122` bits/token). Separating **`G_book = H_noctx - H_book`** (pure book-context compression gain) from **`G_local = H_prior - H_noctx`** (intra-chapter discourse coherence) cleanly decouples **wrong-book chapters** (`G_book < 0`, `0.910–1.000` AUC) from **VIP paragraph soup** (`G_local -> 0`, `1.000` AUC).
2. **Sparse Specialist Heads Exist in Qwen2.5-7B Layers 14–24**: Across `11 × 28 = 308` probed heads, a distinct subset of **World Retrieval Heads** (led by `L19H2`, `L22H6`, `L22H5`, `L22H3`) attend from the test chapter back to `ctx` (`d' = 2.52–3.02`), whereas **Local Coherence / Sink Heads** (led by `L16H27`, `L22H9`, `L19H4`, `L20H24`) shift mass sharply from `p_{t-1..t-2}` onto the opening attention sink `[0..4)` whenever discourse breaks (`d' = 4.66–5.95`, `r_local = 0.074` vs `0.212`, `r_sink = 0.405` vs `0.238`).
3. **Boundary Impulse Localizes Splices Better Than Cumulative Mean-Shift**: In `HALF_SPLICE`, Book B paragraphs immediately start compressing each other after `k*`, causing step-mean CUSUM on `G_book` to drift (`MAE = 3.20` paras). In contrast, the transition boundary itself creates a sharp negative impulse in `G_total(p_{k*})` and `r_local(p_{k*})`, yielding **`MAE = 0.00` paragraphs (`20/20` exact)** via `argmin G_total` and **`MAE = 0.25` (`19/20` within ±1)** via `argmin r_local`.
4. **Style Alone (`[人物]/[地点]` Masked) Is Helpful But Insufficient on Same-Genre POV Cutaways**: Masking character and location names preserves `0.851` AUC overall and `0.915` on 1st-person chapters, but drops `POV_CUTAWAY vs WHOLE_FOREIGN` from `0.910` to `0.698` (`0.620` same-genre vs `0.775` cross-genre). Thus Wave 2 student distillation must preserve full semantic/retrieval signals rather than relying purely on delexicalized syntax.

---

## 2. Diagnostic Probe Suite & Experimental Protocol

### 2.1 Scripts & Artifacts
- Sample Builder & Entity Masking: [select_probe_samples.py](file:///Users/macbook/Documents/project/reader/ml/probes/select_probe_samples.py), [text_utils.py](file:///Users/macbook/Documents/project/reader/ml/probes/text_utils.py)
- MLX Mechanistic Prober: [mechanistic_probe.py](file:///Users/macbook/Documents/project/reader/ml/probes/mechanistic_probe.py)
- Plot Generator: [plot_probes.py](file:///Users/macbook/Documents/project/reader/ml/probes/plot_probes.py)
- Dataset & Saved Results: [probe_dataset.json](file:///Users/macbook/Documents/project/reader/ml/probes/probe_dataset.json), [probe_results_7b.json](file:///Users/macbook/Documents/project/reader/ml/probes/probe_results_7b.json), [probe_results_3b.json](file:///Users/macbook/Documents/project/reader/ml/probes/probe_results_3b.json)
- Figures: [v9_probes/](file:///Users/macbook/.gemini/antigravity/brain/a6163180-dc0c-4e67-b041-a054beef8d8d/v9_probes/)

### 2.2 Diagnostic Sample Suite (`n = 105` Main + `25` Observational)
Each sample pairs a multi-chapter context `ctx` (`~820` chars across the 4 preceding chapters, `~500` tokens) with `9–20` paragraphs from the test chapter (`mean_tokens_book = 1173.6` tokens across `105` main samples). Paragraphs are grouped into discourse blocks (`>= 55` chars) for contiguous/spliced prose and kept unmerged at raw snippet boundaries for `VIP_SOUP`.

| Category | Count | Construction & Sub-Buckets |
|---|---:|---|
| `CLEAN_CONTIGUOUS` | 20 | Same-book contiguous chapters (`pos >= 5`) sampled across genres (`corpus_200` + `corpus_multigenre`). |
| `CLEAN_POV_CUTAWAY` | 20 | Same-book story chapters from `corpus_200` selected for **`cast_hits = 0`** and lowest CJK bigram Jaccard (`0.0361–0.0702`, 20 distinct books). |
| `CLEAN_FIRST_PERSON` | 10 | Same-book chapters dominated by `"我"` narration (`ref1stP >= 0.42`, chapter `"我"` ratio `>= 0.45`). |
| `WHOLE_FOREIGN` | 20 | `10` same-genre + `10` cross-genre clean chapters from different books/authors. |
| `HALF_SPLICE` | 20 | `10` same-genre + `10` cross-genre splices at exact ground-truth paragraph index `k* in [3..9]` (`T in [12..13]`). |
| `VIP_SOUP` | 15 | `10` prefix-hooked (`3–5` native opening lines + `10–12` single-line foreign snippets) + `5` pure multi-book soup (`15` distinct donor books). |
| *Segregated Observational* | 25 | `15 REAL_VIP_SOUP` (`我在修仙界万古长青` ch 544–550, `成尊` ch 156–162 & 164) + `10 REAL_CLEAN_CONTROL` (`叩问仙道` + 5 control titles) from `real_pirate_samples.json`. |

---

## 3. Paradigm 1: Titans / TTT Prototype (`W_book: d -> 64 -> d`)

We attach a lightweight online 2-layer residual MLP (`W_book(x) = x + W_2(GeLU(W_1(x)))`, `d = 3584 -> 64 -> 3584`) trained with Titans momentum updates (`β = 0.7`, `lr = 0.55`, `weight_decay = 0.005`, `2` epochs over `8` context chunks) to map L2-normalized mid-layer representations `h^(14)` to upper-layer representations `h^(24)` across `ctx` (collected causally from the `book` pass) and evaluate on isolated `noctx` test representations `h^(14)_test -> h^(24)_test`.

![Titans TTT Surprise and Momentum](file:///Users/macbook/.gemini/antigravity/brain/a6163180-dc0c-4e67-b041-a054beef8d8d/v9_probes/fig3_ttt_surprise_momentum.png)

| Category | `n` | Surprise `\|\|∇ℓ\|\|_2` | `cos(∇ℓ, S_ctx)` | Ctx Transfer Drop (`ℓ_0 - ℓ_ctx`) | 1-Step Next Drop | 1-Step Self Drop |
|---|---:|---:|---:|---:|---:|---:|
| `CLEAN_CONTIGUOUS` | 20 | **0.5110** | -0.3455 | **+0.2351** | +0.0408 | +0.0544 |
| `CLEAN_FIRST_PERSON` | 10 | 0.5554 | -0.4072 | +0.2173 | +0.0490 | +0.0640 |
| `CLEAN_POV_CUTAWAY` | 20 | 0.5925 | -0.3880 | +0.2064 | +0.0589 | +0.0731 |
| `HALF_SPLICE` | 20 | 0.5844 | -0.3185 | +0.1989 | +0.0564 | +0.0719 |
| `VIP_SOUP` | 15 | 0.6042 | -0.4017 | +0.1908 | +0.0656 | +0.0771 |
| `WHOLE_FOREIGN` | 20 | **0.6404** | -0.3600 | **+0.1907** | +0.0724 | +0.0862 |

- **Separation AUCs**:
  - `ALL_CLEAN (50)` vs `WHOLE_FOREIGN (20)`: Surprise AUC = **`0.829`**, Context Transfer Drop AUC = **`0.826`**, Momentum Cosine AUC = `0.461`.
  - `CLEAN_POV_CUTAWAY (20)` vs `WHOLE_FOREIGN (20)`: Surprise AUC = **`0.713`**, Context Transfer Drop AUC = **`0.710`**, 1-Step Self Drop AUC = **`0.715`**, Momentum Cosine AUC = `0.435`, 1-Step Next Drop AUC = `0.295`.
- **Splice Dynamics & Diagnosis**: On `HALF_SPLICE`, per-paragraph mini-batch surprise steps cleanly upward across the cut boundary from `0.712–0.750` (`t < k*`, near the `CLEAN_POV_CUTAWAY` paragraph mean of `0.740`) to `0.781–0.808` (`t >= k*`, matching the `WHOLE_FOREIGN` paragraph mean of `0.784`; Fig. 3C). Notably, `cos(∇ℓ_test, S_ctx)` stays negative (`-0.32` to `-0.41`) and 1-step gradient drops scale monotonically with surprise magnitude rather than book identity, indicating that a frozen-feature residual adapter captures coarse domain/style transfer (`0.829` overall) but underperforms Qwen's native attention and compression signals on hard POV cutaways (`0.713` vs `0.958`).

---

## 4. Paradigm 2: Mechanistic Attention Head Probing (Layers 14–24)

During the single `book` prefill pass, explicit causal attention weights for test queries over `[sink, ctx, p_0..p_{T-1}]` are pooled in-memory on probe layers `14..24` (`308` heads total) into compact `(n_heads, T, 2+T)` paragraph-region summaries without storing `L × L` matrices. Top-8 heads are evaluated strictly **5-fold book-grouped out-of-fold (OOF)**.

![Mechanistic Attention Head Heatmaps](file:///Users/macbook/.gemini/antigravity/brain/a6163180-dc0c-4e67-b041-a054beef8d8d/v9_probes/fig2_attention_probe_heatmaps.png)

### 4.1 Discovered Specialist Heads (Global Top-8 Rankings)

| Head Role | Top-8 `(Layer, Head)` IDs | Single-Head AUC Range | Fisher `d'` Range |
|---|---|---:|---:|
| **World Retrieval (`r_book`)** | `L19H2`, `L22H6`, `L22H5`, `L22H3`, `L14H21`, `L15H26`, `L18H23`, `L16H12` | `0.961 – 0.978` | `2.52 – 3.02` |
| **Local Coherence (`r_local`)** | `L16H27`, `L22H9`, `L19H4`, `L20H24`, `L19H25`, `L18H22`, `L19H16`, `L21H23` | `0.999 – 1.000` | `4.66 – 5.08` |
| **Attention Sink (`r_sink`)** | `L16H27`, `L17H22`, `L16H4`, `L18H19`, `L18H16`, `L22H9`, `L19H25`, `L20H24` | `0.997 – 1.000` | `4.44 – 5.95` |

### 4.2 OOF Separation & `r_book` vs `r_local` Orthogonality

| Category | Mean OOF `r_book` | Mean OOF `r_local` (`p_{t-1..t-2}`) | Mean OOF `r_sink` (`[0..4)`) |
|---|---:|---:|---:|
| `CLEAN_CONTIGUOUS` (20) | **0.2704** | 0.1865 | 0.2288 |
| `CLEAN_POV_CUTAWAY` (20) | **0.1958** | **0.2124** | 0.2376 |
| `CLEAN_FIRST_PERSON` (10) | **0.256** | 0.196 | 0.231 |
| `WHOLE_FOREIGN` (20) | **0.1186** | **0.2122** | 0.2601 |
| `VIP_SOUP` (15) | 0.1407 | **0.0736** | **0.4048** |

- **VIP Soup Detection (OOF)**: `r_local` AUC = **`0.9990`** (`r_sink` AUC = **`0.9971`**, `r_local - r_sink` AUC = **`0.9990`** vs Coherent; `0.9987` vs Clean only). Even prefix-hooked synthetic soup (`n_prefix = 3..5`) drops to `r_local = 0.088`, `r_sink = 0.384`.
- **POV Cutaway vs Foreign (OOF)**: Top-8 World Retrieval `r_book` achieves **`0.880`** AUC on `CLEAN_POV_CUTAWAY vs WHOLE_FOREIGN` (`0.880` against both same-genre and cross-genre foreign subsets!) and **`0.948`** across `ALL_CLEAN vs WHOLE_FOREIGN`. Meanwhile `r_local` gives `0.448` AUC between POV Cutaway (`0.2124`) and Whole Foreign (`0.2122`), confirming mechanistic orthogonality: `r_book` tracks long-range book identity while `r_local / r_sink` tracks inter-paragraph continuity.
- **Half-Splice Attention Localization**: Global cross-quadrant drop on the `T × T` matrix reaches `0.708` AUC (`MAE = 3.70` paras) because local heads naturally decay beyond `t - 2`. Measuring the **minimum paragraph local attention `argmin r_local[t]`** raises `HALF_SPLICE` localization to **`MAE = 0.25` paragraphs (`95%` within ±1, `AUC = 0.897`)**, while `max r_sink[t]` detects splices at **`AUC = 0.974`**.

---

## 5. Paradigm 3: LLM-as-Compressor + CUSUM / BOCPD

Using exact token-aligned forward passes (`book`, `noctx`, and RoPE-packed `prior` verified within `0.0018` bits/token of unpacked), we decompose total compression gain into:
$$G_{\text{total}}(p_t) = H_{\text{prior}}(p_t) - H_{\text{book}}(p_t \mid \text{ctx}, p_{<t}) = \underbrace{\bigl(H_{\text{prior}}(p_t) - H_{\text{noctx}}(p_t \mid p_{<t})\bigr)}_{G_{\text{local}}(p_t)} + \underbrace{\bigl(H_{\text{noctx}}(p_t \mid p_{<t}) - H_{\text{book}}(p_t \mid \text{ctx}, p_{<t})\bigr)}_{G_{\text{book}}(p_t)}$$

![Compression Gain and Changepoint Localization](file:///Users/macbook/.gemini/antigravity/brain/a6163180-dc0c-4e67-b041-a054beef8d8d/v9_probes/fig1_compression_gain_and_cusum.png)

### 5.1 Whole-Chapter & Soup Compression Profiles (bits/token)

| Category | `n` | `mean G_total` | `mean G_book` | `mean G_local` | `p_0 G_total` |
|---|---:|---:|---:|---:|---:|
| `CLEAN_CONTIGUOUS` | 20 | +1.271 | **+0.156** | +1.115 | +0.684 |
| `CLEAN_FIRST_PERSON` | 10 | +1.109 | **+0.126** | +0.983 | +0.364 |
| `CLEAN_POV_CUTAWAY` | 20 | +1.109 | **+0.025** | +1.084 | +0.156 |
| `WHOLE_FOREIGN` (All / Same / Cross) | 20 | +1.062 | **-0.059** (-0.048 / -0.071) | +1.122 | **-0.270** |
| `HALF_SPLICE` | 20 | +1.002 | +0.066 | +0.936 | +0.476 |
| `VIP_SOUP` (All / Prefix / Pure) | 15 | +0.235 | +0.034 | **+0.201** (+0.254 / +0.096) | +0.232 |

- **`CLEAN_POV_CUTAWAY` vs `WHOLE_FOREIGN`**: `mean G_book` = **`0.910`** AUC (`0.870` vs same-genre foreign, `0.950` vs cross-genre foreign); `head3_G_book` = **`0.958`**; `p_0 G_total` = **`0.948`** (`0.945` same-genre, `0.950` cross-genre).
- **`CLEAN_FIRST_PERSON` vs `WHOLE_FOREIGN`**: `mean G_book` = **`1.000`** AUC; `p_0 G_total` = **`0.995`**.
- **`CLEAN_CONTIGUOUS` vs `WHOLE_FOREIGN`**: `mean G_book` = **`1.000`** AUC. **`ALL_CLEAN` vs `WHOLE_FOREIGN`**: `mean G_book` = **`0.964`** AUC.
- **`VIP_SOUP` vs Coherent**: `mean G_local` = **`1.000`** AUC; `tail_half G_local` = **`1.000`** AUC; `mean G_total` vs Clean = **`0.997`**.

### 5.2 `HALF_SPLICE` Detection & Cut-Point Localization (`n = 20`, `k* in [3..9]`)

| Detector | Binary Detect AUC (vs 50 Clean) | Cut-Point MAE (`\|k_pred - k*\|`) | `±1` Para Accuracy | Exact Match |
|---|---:|---:|---:|---:|
| **Boundary `min_t G_total(p_t)` (`t >= 2`)** | **`1.000`** | **`0.00` paras** | **`100%`** (`20/20`) | **`100%`** (`20/20`) |
| **Boundary `min_t G_local(p_t)` (`t >= 2`)** | **`1.000`** | **`0.00` paras** | **`100%`** (`20/20`) | **`100%`** (`20/20`) |
| **Attn `min_t r_local(p_t)` (`t >= 2`)** | **`0.897`** | **`0.25` paras** | **`95%`** (`19/20`) | `85%` (`17/20`) |
| **CUSUM (`G_total`, Offline / Online)** | **`0.950`** (`online_max`) | `1.15` paras (`offline`) | — | — |
| **CUSUM Joint (`G_book + 0.35 G_total`, Off)** | `0.695` | `1.45` paras | `65%` | — |
| **BOCPD (`G_total` / `G_book`)** | `0.441` (`G_book`) | `1.65` (`G_total`) / `2.45` (`G_book`) | `40%` (`G_book`) | — |
| **CUSUM (`G_book`, Offline / Online)** | `0.567` | `3.20` (`offline`) / `3.85` (`online`) | `25%` | — |

As shown in Fig. 1B–C, `G_book` decays smoothly toward zero within the first 2–3 paragraphs even before `k*`, making cumulative step-mean detectors on `G_book` trigger early (`MAE = 3.20`). By contrast, the sudden transition across books at `t = k*` causes `G_total(p_{k*})` to drop sharply to `-0.25` bits/token on average before rebounding on `p_{k*+1..T-1}`, giving `Boundary Min-G_total` **100% exact paragraph localization (`MAE = 0.00`)**.

---

## 6. Paradigm 4: Entity-Desensitized Style Gain (`[人物]` / `[地点]`)

Sample-scoped regex/frame entity masking replaced character names (`[人物]`) and named locations/sects (`[地点]`) with zero unmasked failures across `CLEAN_CONTIGUOUS` (`40.0` mean replacements/sample), `CLEAN_POV_CUTAWAY` (`18.1`), `WHOLE_FOREIGN` (`26.5`), and `VIP_SOUP` (`8.0`), plus `7.9` on `CLEAN_FIRST_PERSON` (`1` zero-replacement chapter dominated by `"我"`).

| Category | `n` | Unmasked `G_book` | Masked `G_style` (`H_prior - H_book`) | Masked `G_style_book` (`H_noctx - H_book`) |
|---|---:|---:|---:|---:|
| `CLEAN_CONTIGUOUS` | 20 | +0.1559 | +1.3328 | **+0.1572** |
| `CLEAN_FIRST_PERSON` | 10 | +0.1257 | +1.1554 | **+0.1389** |
| `CLEAN_POV_CUTAWAY` | 20 | +0.0254 | +1.1887 | **+0.0520** |
| `WHOLE_FOREIGN` | 20 | -0.0593 | +1.1576 | **+0.0043** |

- **Entity-Desensitized AUCs (`G_style_book`)**:
  - `ALL_CLEAN (50)` vs `WHOLE_FOREIGN (20)`: **`0.851`** (`G_style` = `0.638`) — passes the `0.80` gate purely on delexicalized prose/style!
  - `CLEAN_FIRST_PERSON (10)` vs `WHOLE_FOREIGN (20)`: **`0.915`** — strong authorial voice retention even when characters are masked!
  - `CLEAN_POV_CUTAWAY (20)` vs `WHOLE_FOREIGN (20)`: drops from `0.910` (unmasked `G_book`) to **`0.698`** (`0.620` vs same-genre foreign, `0.775` vs cross-genre foreign; `G_style` = `0.558`). Masking foreign character names neutralizes the OOV character-name penalty in `WHOLE_FOREIGN` (raising foreign `G_book` from `-0.059` to `+0.004`), isolating true residual style signal (`~0.70` AUC) while demonstrating that world/entity context contributes `+21.2pp` (`0.698 -> 0.910`) on zero-cast POV cutaways.

---

## 7. Segregated Zero-Shot Observational Check (`real_pirate_samples.json`)

Strictly held apart from the `105`-sample benchmark above, we ran the exact same `Qwen2.5-7B-Instruct-4bit` compression and Top-8 attention head probes zero-shot on **`15 REAL_VIP_SOUP`** chapters (`我在修仙界万古长青` ch 544–550, `成尊` ch 156–162 & 164) vs **`10 REAL_CLEAN_CONTROL`** chapters (`叩问仙道` ch 146/148/150/153/156 + `盗墓笔记` ch 544, `难哄` ch 4, `杉杉来吃` ch 17, `我的徒弟都是大反派` ch 18, `香蜜沉沉烬如霜` ch 8):

- **Attention Probes (Zero-Shot Transfer of DEV Top-8 Heads)**:
  - `r_local`: **`AUC = 1.000`** (`0.0847` soup mean `[0.052..0.113]` vs `0.1822` clean control `[0.144..0.205]`, zero overlap!).
  - `r_sink`: **`AUC = 1.000`** (`0.4122` soup mean `[0.386..0.475]` vs `0.2519` clean control `[0.218..0.285]`, zero overlap!).
  - `r_local - r_sink`: **`AUC = 1.000`** (Fig. 2C). `r_book`: `AUC = 0.693` (`0.172` vs `0.213`, expected since pirate soup starts with 3–8 genuine prefix lines of the target book!).
- **Compression Gain**:
  - `G_local`: **`AUC = 0.9867`** (`0.488` soup vs `1.105` clean).
  - `tail_half G_local`: **`AUC = 1.000`** (`[-0.012..+0.334]` soup vs `[+0.668..+1.694]` clean, zero overlap!).
  - Every one of the `成尊` soup chapters (`156–162, 164`)—6 of which were flagged `INCONCLUSIVE` and 1 (`163`) missed as `NORMAL` by earlier heuristic pipelines—exhibits severe tail coherence collapse (`tail_half G_local <= +0.247`, `r_local <= 0.113`, `r_sink >= 0.386`).

---

## 8. Cross-Paradigm Summary & Wave 2 Teacher Timing Calibration

![Wave 1 ROC-AUC Summary and Timing Benchmark](file:///Users/macbook/.gemini/antigravity/brain/a6163180-dc0c-4e67-b041-a054beef8d8d/v9_probes/fig4_roc_auc_summary.png)

### Timing Benchmark (`Apple M1 Pro`, 32 GB)

| Model | Scope | Mean Raw Time (3-Pass: `book+noctx+prior`) | Full Time (incl. Masked P4) | Mean Tokens (`book`) | Throughput (Raw 3-Pass) |
|---|---|---:|---:|---:|---:|
| **`Qwen2.5-7B-Instruct-4bit`** | `n = 105` | **`13.40 s/sample`** (`median = 13.21s`) | `21.77 s/sample` | `1173.6` | **`269 samples/hr`** |
| **`Qwen2.5-7B-Instruct-4bit`** | Matched `n = 20` | `13.11 s/sample` | — | — | `275 samples/hr` |
| **`Qwen2.5-3B-Instruct-4bit`** | Matched `n = 20` | **`6.09 s/sample`** (`median = 5.95s`) | `10.15 s/sample` | `1162.6` | **`591 samples/hr`** (`2.20x` faster) |

On the matched `n = 20` stratified subset (`timing-only` calibration check, not a full-corpus substitute), `Qwen2.5-3B-Instruct-4bit` achieved `Clean vs Foreign G_book AUC = 1.000`, `Coherent vs Soup G_local AUC = 1.000`, and `HALF_SPLICE min_G_total MAE = 0.00` matching `7B` on those 20 samples at **`2.15x–2.20x` faster speed**.

### Concrete Recommendations for Wave 2 Teacher Distillation
1. **Teacher Pipeline Budget**: Using `Qwen2.5-7B-Instruct-4bit` with the full 3-pass raw probe (`book` + `noctx` + packed `prior`, omitting Paradigm 4 masked passes during distillation) runs at **`~13.4 s/sample` (`~269 samples/hr`, ~1,075 samples in 4 hours)**. If distilling ONLY `book` + `noctx` (`G_book` + Top-8 heads, skipping `prior` when `G_local` isn't needed—or keeping `prior` only on soup/splice subsets), throughput rises to `~400 samples/hr`; using `3B` as a fast filter or secondary teacher runs at `~591 samples/hr`.
2. **Distillation Feature Targets**: Extract and distill `Qwen2.5-7B`'s compact mechanistic vector per chapter/paragraph: `[G_book, head3_G_book, p0_G_total, G_local, tail_half_G_local, min_G_total, r_book(top8), r_local(top8), r_sink(top8), min_r_local]`—this minimal set already achieves `0.958–1.000` AUC across all 5 failure modes on DEV.
