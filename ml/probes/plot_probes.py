"""Generate 4 publication-grade matplotlib figures from V9 mechanistic probe results."""

from __future__ import annotations

import argparse
import json
import os
from typing import Dict, List, Optional

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np

DEFAULT_RESULTS_7B = os.path.join(os.path.dirname(__file__), "probe_results_7b.json")
DEFAULT_RESULTS_3B = os.path.join(os.path.dirname(__file__), "probe_results_3b.json")
DEFAULT_PLOT_DIR = "/Users/macbook/.gemini/antigravity/brain/a6163180-dc0c-4e67-b041-a054beef8d8d/v9_probes"

plt.rcParams.update({
    "figure.dpi": 180,
    "savefig.dpi": 220,
    "font.size": 9.5,
    "axes.titlesize": 11,
    "axes.titleweight": "bold",
    "axes.labelsize": 9.5,
    "axes.spines.top": False,
    "axes.spines.right": False,
    "legend.frameon": True,
    "legend.framealpha": 0.9,
})

CAT_COLORS = {
    "CLEAN_CONTIGUOUS": "#1b7837",
    "CLEAN_POV_CUTAWAY": "#2166ac",
    "CLEAN_FIRST_PERSON": "#4393c3",
    "WHOLE_FOREIGN": "#d6604d",
    "HALF_SPLICE": "#e08214",
    "VIP_SOUP": "#762a83",
    "REAL_VIP_SOUP": "#9970ab",
    "REAL_CLEAN_CONTROL": "#5aae61",
}

CAT_SHORT = {
    "CLEAN_CONTIGUOUS": "Clean Contig.",
    "CLEAN_POV_CUTAWAY": "POV Cutaway",
    "CLEAN_FIRST_PERSON": "1st-Person",
    "WHOLE_FOREIGN": "Whole Foreign",
    "HALF_SPLICE": "Half Splice",
    "VIP_SOUP": "VIP Soup (Synth)",
    "REAL_VIP_SOUP": "Real VIP Soup*",
    "REAL_CLEAN_CONTROL": "Real Clean*",
}


def _by_cat(results: List[dict]) -> Dict[str, List[dict]]:
    d: Dict[str, List[dict]] = {}
    for r in results:
        d.setdefault(r["category"], []).append(r)
    return d


def plot_fig1_compression_and_cusum(data7b: dict, out_dir: str):
    main = data7b["main_results"]
    by_cat = _by_cat(main)
    summary = data7b["summary"]["paradigm3_compression"]

    fig, axes = plt.subplots(1, 3, figsize=(16.5, 4.8))

    # Panel A: Per-paragraph G_book(p_t) trajectories for first 12 paragraphs
    ax = axes[0]
    for cat in ["CLEAN_CONTIGUOUS", "CLEAN_POV_CUTAWAY", "CLEAN_FIRST_PERSON", "WHOLE_FOREIGN", "VIP_SOUP"]:
        recs = by_cat[cat]
        max_t = min(13, min(len(r["compression"]["G_book"]) for r in recs))
        mat = np.array([r["compression"]["G_book"][:max_t] for r in recs])
        mean = np.mean(mat, axis=0)
        sem = np.std(mat, axis=0) / np.sqrt(len(recs))
        xs = np.arange(max_t)
        ax.plot(xs, mean, marker="o", ms=3.5, lw=2.0, color=CAT_COLORS[cat], label=CAT_SHORT[cat])
        ax.fill_between(xs, mean - sem, mean + sem, color=CAT_COLORS[cat], alpha=0.14)
    ax.axhline(0.0, color="#444444", ls="--", lw=1.0, alpha=0.7)
    ax.set_title("A. Context Compression Gain $G_{book}(p_t)$")
    ax.set_xlabel("Paragraph Index $t$")
    ax.set_ylabel("Compression Gain (bits/token)")
    ax.legend(fontsize=8, loc="best")
    ax.grid(alpha=0.25)

    # Panel B: HALF_SPLICE aligned around t - k*
    ax = axes[1]
    offsets = list(range(-5, 7))
    aligned_g_book = {off: [] for off in offsets}
    aligned_g_tot = {off: [] for off in offsets}
    aligned_cusum = {off: [] for off in offsets}
    aligned_bocpd = {off: [] for off in offsets}
    for r in by_cat["HALF_SPLICE"]:
        k_star = r["meta"]["k_star"]
        gb = r["compression"]["G_book"]
        gt = r["compression"]["G_total"]
        cu = r["changepoints"]["cusum_total"]["cusum_curve"]
        bo = r["changepoints"]["bocpd_total"]["erl_drops"]
        for t in range(len(gb)):
            off = t - k_star
            if off in aligned_g_book:
                aligned_g_book[off].append(gb[t])
                aligned_g_tot[off].append(gt[t])
                aligned_cusum[off].append(cu[t])
                aligned_bocpd[off].append(bo[t])

    ax.plot(offsets, [np.mean(aligned_g_book[o]) for o in offsets], "o-", color="#2166ac", lw=2.2, label="$G_{book}(p_t)$")
    ax.plot(offsets, [np.mean(aligned_g_tot[o]) for o in offsets], "s-", color="#1b7837", lw=2.2, label="$G_{total}(p_t)$")
    ax2 = ax.twinx()
    ax2.spines["top"].set_visible(False)
    ax2.plot(offsets, [np.mean(aligned_cusum[o]) for o in offsets], "^--", color="#e08214", lw=2.0, label="CUSUM ($G_{total}$)")
    ax2.plot(offsets, [np.mean(aligned_bocpd[o]) for o in offsets], "d:", color="#b2182b", lw=1.8, label="BOCPD ERL Drop")
    ax.axvline(0.0, color="#111111", ls="--", lw=1.4, label="Ground-Truth Cut $k^*$")
    ax.set_ylim(-0.35, 1.58)
    ax.set_title("B. HALF_SPLICE Aligned at Cut-Point ($t - k^*$)")
    ax.set_xlabel("Relative Paragraph Position ($t - k^*$)")
    ax.set_ylabel("Compression Gain (bits/token)")
    ax2.set_ylabel("Changepoint Statistic")
    h1, l1 = ax.get_legend_handles_labels()
    h2, l2 = ax2.get_legend_handles_labels()
    ax.legend(h1 + h2, l1 + l2, fontsize=6.9, loc="upper right", ncol=2)
    ax.grid(alpha=0.25)

    # Panel C: Predicted cut-point vs k* scatter + MAE annotations
    ax = axes[2]
    k_stars = np.array([r["meta"]["k_star"] for r in by_cat["HALF_SPLICE"]], dtype=float)
    k_min_gt = np.array([r["changepoints"]["min_g_total_k"] for r in by_cat["HALF_SPLICE"]], dtype=float)
    k_min_rl = np.array([2 + int(np.argmin(r["attn_para_curves"]["r_local_t"][2:-1])) for r in by_cat["HALF_SPLICE"]], dtype=float)
    k_cusum_tot = np.array([r["changepoints"]["cusum_total"]["k_offline"] for r in by_cat["HALF_SPLICE"]], dtype=float)
    k_bocpd_tot = np.array([r["changepoints"]["bocpd_total"]["k_bocpd"] for r in by_cat["HALF_SPLICE"]], dtype=float)

    mae_min_rl = float(np.mean(np.abs(k_min_rl - k_stars)))
    rng = np.random.default_rng(7)
    ax.scatter(k_stars - 0.16, k_min_gt,
               c="#1b7837", marker="*", s=105, alpha=0.95, zorder=5,
               label=f"Boundary Min-$G_{{total}}$ (MAE={summary['half_splice_min_g_total_mae']:.2f})")
    ax.scatter(k_stars - 0.05, k_min_rl + rng.uniform(-0.08, 0.08, len(k_stars)),
               c="#2166ac", marker="o", s=42, alpha=0.85,
               label=f"Attn Min-$r_{{local}}$ (MAE={mae_min_rl:.2f})")
    ax.scatter(k_stars + 0.06, k_cusum_tot + rng.uniform(-0.10, 0.10, len(k_stars)),
               c="#e08214", marker="s", s=38, alpha=0.82,
               label=f"CUSUM-Total-Off (MAE={summary['half_splice_cusum_total_offline_mae']:.2f})")
    ax.scatter(k_stars + 0.17, k_bocpd_tot + rng.uniform(-0.10, 0.10, len(k_stars)),
               c="#b2182b", marker="^", s=40, alpha=0.82,
               label=f"BOCPD-Total (MAE={summary['half_splice_bocpd_total_mae']:.2f})")
    lims = [2, 11.5]
    ax.plot(lims, lims, "k--", lw=1.2, label="Exact ($k_{pred}=k^*$)")
    ax.fill_between(lims, [l - 1 for l in lims], [l + 1 for l in lims], color="gray", alpha=0.12, label="±1 Para Band")
    ax.set_xlim(2.5, 9.8)
    ax.set_ylim(1.5, 13.2)
    ax.set_title("C. Splice Cut-Point Localization ($n=20$)")
    ax.set_xlabel("Ground-Truth Cut-Point $k^*$")
    ax.set_ylabel("Predicted Cut-Point $k_{pred}$")
    ax.legend(fontsize=7.0, loc="upper left", ncol=2)
    ax.grid(alpha=0.25)

    fig.suptitle("Paradigm 3: LLM Compression Gain $G(p_t)$ & Changepoint Localization (Qwen2.5-7B-Instruct-4bit)", fontsize=12.5, fontweight="bold", y=1.02)
    fig.tight_layout()
    out_path = os.path.join(out_dir, "fig1_compression_gain_and_cusum.png")
    fig.savefig(out_path, bbox_inches="tight")
    plt.close(fig)
    print("Wrote", out_path)


def plot_fig2_attention_heatmaps(data7b: dict, out_dir: str):
    p2 = data7b["summary"]["paradigm2_attention"]
    layers = p2["probe_layers"]
    rb_auc = np.array(p2["rb_auc_heatmap"])
    rl_auc = np.array(p2["rl_auc_heatmap"])

    fig, axes = plt.subplots(1, 3, figsize=(17.0, 4.9), gridspec_kw={"width_ratios": [1.1, 1.1, 1.15]})

    # Panel A: World Retrieval Head AUC heatmap
    ax = axes[0]
    im0 = ax.imshow(rb_auc, aspect="auto", cmap="RdBu_r", vmin=0.35, vmax=0.98)
    for item in p2["top8_world_heads"]:
        li = layers.index(item["layer"])
        hi = item["head"]
        ax.scatter([hi], [li], marker="*", s=85, c="gold", edgecolors="black", linewidths=0.7)
    ax.set_yticks(range(len(layers)))
    ax.set_yticklabels([f"L{l}" for l in layers])
    ax.set_xticks(range(0, rb_auc.shape[1], 4))
    ax.set_xlabel("Attention Head Index")
    ax.set_ylabel("Transformer Layer")
    ax.set_title("A. World Retrieval ($r_{book}$) Clean vs Foreign AUC")
    fig.colorbar(im0, ax=ax, fraction=0.046, pad=0.04, label="ROC-AUC")

    # Panel B: Local Coherence Head AUC heatmap
    ax = axes[1]
    im1 = ax.imshow(rl_auc, aspect="auto", cmap="YlGnBu", vmin=0.40, vmax=1.00)
    for item in p2["top8_local_heads"]:
        li = layers.index(item["layer"])
        hi = item["head"]
        ax.scatter([hi], [li], marker="*", s=85, c="#ff3333", edgecolors="white", linewidths=0.7)
    ax.set_yticks(range(len(layers)))
    ax.set_yticklabels([f"L{l}" for l in layers])
    ax.set_xticks(range(0, rl_auc.shape[1], 4))
    ax.set_xlabel("Attention Head Index")
    ax.set_ylabel("Transformer Layer")
    ax.set_title("B. Local Coherence ($r_{local}$) Coherent vs VIP Soup AUC")
    fig.colorbar(im1, ax=ax, fraction=0.046, pad=0.04, label="ROC-AUC")

    # Panel C: 2D scatter of OOF (r_book, r_local - r_sink) across categories + observational real pirate
    ax = axes[2]
    all_recs = data7b["main_results"] + data7b.get("obs_results", [])
    by_cat = _by_cat(all_recs)
    order = [
        "CLEAN_CONTIGUOUS", "CLEAN_POV_CUTAWAY", "CLEAN_FIRST_PERSON",
        "WHOLE_FOREIGN", "HALF_SPLICE", "VIP_SOUP",
        "REAL_CLEAN_CONTROL", "REAL_VIP_SOUP",
    ]
    for cat in order:
        recs = by_cat.get(cat, [])
        if not recs:
            continue
        xs = [r["attn_oof"]["r_book"] for r in recs]
        ys = [r["attn_oof"]["r_local_minus_sink"] for r in recs]
        is_obs = cat.startswith("REAL_")
        marker = "D" if is_obs else ("X" if cat in ("VIP_SOUP", "WHOLE_FOREIGN") else "o")
        ax.scatter(
            xs, ys,
            c=CAT_COLORS[cat], marker=marker, s=55 if is_obs else 42,
            alpha=0.85, edgecolors="black" if is_obs else "white", linewidths=0.6,
            label=CAT_SHORT[cat],
        )
    ax.set_title(
        f"C. OOF Top-8 Heads Separation\n(VIP Soup $r_{{local}}$ AUC={p2['oof_vip_soup_r_local_auc']:.3f}, "
        f"POV $r_{{book}}$ AUC={p2['oof_pov_vs_foreign_r_book_auc']:.3f})"
    )
    ax.set_xlabel("Top-8 World Retrieval Head Mean $r_{book}$")
    ax.set_ylabel("Top-8 Local Coherence Minus Sink ($r_{local} - r_{sink}$)")
    ax.legend(fontsize=7.2, loc="best", ncol=2)
    ax.grid(alpha=0.25)

    fig.suptitle("Paradigm 2: Mechanistic Attention Head Probing (Layers 14–24, Top-8 ★ Heads)", fontsize=12.5, fontweight="bold", y=1.02)
    fig.tight_layout()
    out_path = os.path.join(out_dir, "fig2_attention_probe_heatmaps.png")
    fig.savefig(out_path, bbox_inches="tight")
    plt.close(fig)
    print("Wrote", out_path)


def plot_fig3_ttt_surprise_momentum(data7b: dict, out_dir: str):
    main = data7b["main_results"]
    by_cat = _by_cat(main)
    p1 = data7b["summary"]["paradigm1_ttt"]

    fig, axes = plt.subplots(1, 3, figsize=(16.5, 4.8))

    # Panel A: Surprise vs Gradient-Momentum Cosine (POV Cutaway vs Whole Foreign vs Clean Contig)
    ax = axes[0]
    for cat, mk in [("CLEAN_CONTIGUOUS", "o"), ("CLEAN_POV_CUTAWAY", "^"), ("WHOLE_FOREIGN", "X")]:
        recs = by_cat[cat]
        xs = [r["ttt"]["surprise"] for r in recs]
        ys = [r["ttt"]["grad_momentum_cos"] for r in recs]
        ax.scatter(xs, ys, c=CAT_COLORS[cat], marker=mk, s=55, alpha=0.85, edgecolors="white", lw=0.5, label=CAT_SHORT[cat])
    ax.set_title(
        f"A. Surprise vs Gradient-Momentum Cosine\n(POV vs Foreign: Surp AUC={p1['pov_vs_foreign_surprise_auc']:.3f}, Cos AUC={p1['pov_vs_foreign_cos_auc']:.3f})"
    )
    ax.set_xlabel(r"TTT Surprise $\|\nabla_W \ell(W_{ctx}; \mathrm{test})\|_2$")
    ax.set_ylabel(r"Momentum Alignment $\cos(\nabla\ell_{\mathrm{test}}, S_{\mathrm{ctx}})$")
    ax.legend(fontsize=8.2, loc="best")
    ax.grid(alpha=0.25)

    # Panel B: Context Transfer Drop & 1-Step Loss Drop across categories
    ax = axes[1]
    cats = ["CLEAN_CONTIGUOUS", "CLEAN_POV_CUTAWAY", "CLEAN_FIRST_PERSON", "WHOLE_FOREIGN", "HALF_SPLICE", "VIP_SOUP"]
    x_pos = np.arange(len(cats))
    w = 0.36
    ctx_drops = [np.mean([r["ttt"]["ctx_transfer_drop"] for r in by_cat[c]]) for c in cats]
    ctx_errs = [np.std([r["ttt"]["ctx_transfer_drop"] for r in by_cat[c]]) / np.sqrt(len(by_cat[c])) for c in cats]
    step_drops = [np.mean([r["ttt"]["one_step_drop_next"] for r in by_cat[c]]) for c in cats]
    step_errs = [np.std([r["ttt"]["one_step_drop_next"] for r in by_cat[c]]) / np.sqrt(len(by_cat[c])) for c in cats]

    ax.bar(x_pos - w / 2, ctx_drops, w, yerr=ctx_errs, capsize=3, color="#2166ac", alpha=0.88, label=r"Ctx Transfer Drop ($\ell_0 - \ell_{ctx}$)")
    ax.bar(x_pos + w / 2, step_drops, w, yerr=step_errs, capsize=3, color="#4dac26", alpha=0.88, label=r"1-Step Next Drop ($\Delta \ell_{1\text{-step}}$)")
    ax.axhline(0.0, color="#444444", ls="--", lw=1.0)
    ax.set_xticks(x_pos)
    ax.set_xticklabels([CAT_SHORT[c] for c in cats], rotation=22, ha="right", fontsize=8.5)
    ax.set_ylabel("Mean Loss Reduction")
    ax.set_title("B. Titans Memory Loss Drops by Category")
    ax.legend(fontsize=7.8, loc="best")
    ax.grid(axis="y", alpha=0.25)

    # Panel C: Per-paragraph surprise aligned on HALF_SPLICE vs CLEAN_POV_CUTAWAY
    ax = axes[2]
    offsets = list(range(-4, 7))
    aligned_surp = {o: [] for o in offsets}
    for r in by_cat["HALF_SPLICE"]:
        k_star = r["meta"]["k_star"]
        ps = r["ttt"]["para_surprises"]
        for t, v in enumerate(ps):
            off = t - k_star
            if off in aligned_surp and not np.isnan(v):
                aligned_surp[off].append(v)
    means = [np.mean(aligned_surp[o]) if aligned_surp[o] else np.nan for o in offsets]
    sems = [np.std(aligned_surp[o]) / np.sqrt(len(aligned_surp[o])) if aligned_surp[o] else 0.0 for o in offsets]
    ax.plot(offsets, means, "o-", color="#e08214", lw=2.2, label="HALF_SPLICE Surprise")
    ax.fill_between(offsets, np.array(means) - np.array(sems), np.array(means) + np.array(sems), color="#e08214", alpha=0.18)

    # Reference mean bands using exact paragraph-level surprise (same mini-batch scale!)
    pov_para_vals = [v for r in by_cat["CLEAN_POV_CUTAWAY"] for v in r["ttt"]["para_surprises"] if not np.isnan(v)]
    for_para_vals = [v for r in by_cat["WHOLE_FOREIGN"] for v in r["ttt"]["para_surprises"] if not np.isnan(v)]
    pov_mean = float(np.mean(pov_para_vals))
    for_mean = float(np.mean(for_para_vals))
    ax.axhline(pov_mean, color="#2166ac", ls="--", lw=1.6, label=f"POV Cutaway Para Mean ({pov_mean:.3f})")
    ax.axhline(for_mean, color="#d6604d", ls=":", lw=1.8, label=f"Whole Foreign Para Mean ({for_mean:.3f})")
    ax.axvline(0.0, color="#111111", ls="--", lw=1.2, label="Cut $k^*$")
    ax.set_title("C. Per-Paragraph Surprise Profile")
    ax.set_xlabel("Relative Paragraph Position ($t - k^*$)")
    ax.set_ylabel(r"Paragraph Surprise $\|\nabla_W \ell(p_t)\|_2$")
    ax.legend(fontsize=7.8, loc="best")
    ax.grid(alpha=0.25)

    fig.suptitle("Paradigm 1: Titans / TTT Residual MLP ($d \\to 64 \\to d$) on Frozen Qwen-7B Hidden States", fontsize=12.5, fontweight="bold", y=1.02)
    fig.tight_layout()
    out_path = os.path.join(out_dir, "fig3_ttt_surprise_momentum.png")
    fig.savefig(out_path, bbox_inches="tight")
    plt.close(fig)
    print("Wrote", out_path)


def plot_fig4_roc_auc_summary(data7b: dict, data3b: Optional[dict], out_dir: str):
    s = data7b["summary"]
    p1 = s["paradigm1_ttt"]
    p2 = s["paradigm2_attention"]
    p3 = s["paradigm3_compression"]
    p4 = s["paradigm4_style_masked"]

    main = data7b["main_results"]
    clean_recs = [r for r in main if r["category"].startswith("CLEAN_")]
    hs_recs = [r for r in main if r["category"] == "HALF_SPLICE"]
    from sklearn.metrics import roc_auc_score
    y_hs = [1] * len(hs_recs) + [0] * len(clean_recs)
    hs_min_gt_auc = float(roc_auc_score(y_hs, [-min(r["compression"]["G_total"][2:]) for r in hs_recs] + [-min(r["compression"]["G_total"][2:]) for r in clean_recs]))
    hs_max_sink_auc = float(roc_auc_score(y_hs, [max(r["attn_para_curves"]["r_sink_t"][2:]) for r in hs_recs] + [max(r["attn_para_curves"]["r_sink_t"][2:]) for r in clean_recs]))

    tasks = [
        ("POV Cutaway\nvs Foreign", [
            ("P1: TTT (Surp)", p1["pov_vs_foreign_surprise_auc"]),
            ("P2: Attn (r_book)", p2["oof_pov_vs_foreign_r_book_auc"]),
            ("P3: Comp (G_book)", p3["pov_vs_foreign_G_book_mean_auc"]),
            ("P3: Comp (p0 G_tot)", p3["pov_vs_foreign_G_total_p0_auc"]),
            ("P4: Masked (G_style_book)", p4["pov_vs_foreign_G_style_book_mean_auc"]),
        ]),
        ("1st-Person\nvs Foreign", [
            ("P3: Comp (G_book)", p3["first_person_vs_foreign_G_book_mean_auc"]),
            ("P3: Comp (p0 G_tot)", p3["first_person_vs_foreign_G_total_p0_auc"]),
            ("P4: Masked (G_style_book)", p4["first_person_vs_foreign_G_style_book_auc"]),
        ]),
        ("All Clean\nvs Foreign", [
            ("P1: TTT (Surp)", p1["clean_all_vs_foreign_surprise_auc"]),
            ("P2: Attn (r_book)", p2["oof_clean_all_vs_foreign_r_book_auc"]),
            ("P3: Comp (G_book)", p3["clean_all_vs_foreign_G_book_mean_auc"]),
            ("P4: Masked (G_style_book)", p4["clean_all_vs_foreign_G_style_book_auc"]),
        ]),
        ("VIP Soup\nvs Coherent", [
            ("P2: Attn (r_local)", p2["oof_vip_soup_r_local_auc"]),
            ("P2: Attn (r_sink)", p2["oof_vip_soup_r_sink_auc"]),
            ("P3: Comp (G_local)", p3["vip_soup_vs_coherent_G_local_auc"]),
            ("P3: Comp (G_local_tail)", p3.get("vip_soup_vs_coherent_G_local_tail_auc", p3["vip_soup_vs_coherent_G_local_auc"])),
        ]),
        ("Half-Splice\nvs Clean", [
            ("P2: Attn Cross-Quad", p2["oof_half_splice_cross_quad_auc"]),
            ("P2: Attn Max-r_sink", hs_max_sink_auc),
            ("P3: CUSUM (G_total)", p3["half_splice_cusum_total_detect_auc"]),
            ("P3: Min-G_total", hs_min_gt_auc),
        ]),
    ]

    fig, (ax, ax_t) = plt.subplots(1, 2, figsize=(16.8, 5.4), gridspec_kw={"width_ratios": [2.6, 1.0]})

    # Left: Grouped ROC-AUC chart across all tasks & paradigms
    palette = {
        "P1:": "#8c510a",
        "P2:": "#2166ac",
        "P3:": "#1b7837",
        "P4:": "#762a83",
    }

    x_cursor = 0.0
    group_centers = []
    group_labels = []
    seen_labels = set()

    for g_name, items in tasks:
        start_x = x_cursor
        for lbl, val in items:
            prefix = lbl[:3]
            color = palette[prefix]
            hatch = "//" if ("G_total" in lbl or "Cos" in lbl or "BOCPD" in lbl or "r_local-r_sink" in lbl) else None
            leg_lbl = lbl if lbl not in seen_labels else None
            seen_labels.add(lbl)
            bar = ax.bar(x_cursor, val, width=0.72, color=color, alpha=0.88, edgecolor="black", linewidth=0.5, hatch=hatch)
            ax.text(x_cursor, val + 0.012, f"{val:.2f}", ha="center", va="bottom", fontsize=7.5, fontweight="bold", rotation=45)
            # Short inline tag below bar inside plot
            short_tag = lbl.split(": ")[1].replace("Attn ", "").replace("Comp ", "").replace("Masked ", "").replace("TTT ", "").strip("()")
            ax.text(x_cursor, 0.42, short_tag, ha="center", va="bottom", fontsize=6.8, color="white", rotation=90, fontweight="bold")
            x_cursor += 0.85
        end_x = x_cursor - 0.85
        group_centers.append(0.5 * (start_x + end_x))
        group_labels.append(g_name)
        x_cursor += 0.75

    ax.axhline(0.80, color="#b2182b", ls="--", lw=1.8, label="Wave 1 Go/No-Go Gate (AUC = 0.80)")
    ax.axhline(0.90, color="#1b7837", ls=":", lw=1.3, label="Strong Signal Reference (AUC = 0.90)")
    ax.set_ylim(0.40, 1.16)
    ax.set_xticks(group_centers)
    ax.set_xticklabels(group_labels, fontsize=9.2, fontweight="bold")
    ax.set_ylabel("ROC-AUC (Out-of-Fold / Zero-Leakage DEV)")
    ax.set_title("A. Cross-Paradigm ROC-AUC Against Wave 1 Gate (0.80)")
    from matplotlib.patches import Patch
    legend_handles = [
        Patch(facecolor="#8c510a", edgecolor="black", label="P1: Titans/TTT MLP"),
        Patch(facecolor="#2166ac", edgecolor="black", label="P2: Attention Heads (OOF)"),
        Patch(facecolor="#1b7837", edgecolor="black", label="P3: Compression Gain"),
        Patch(facecolor="#762a83", edgecolor="black", label="P4: Masked Style Gain"),
        plt.Line2D([0], [0], color="#b2182b", lw=1.8, ls="--", label="Wave 1 Gate (0.80)"),
    ]
    ax.legend(handles=legend_handles, fontsize=7.8, loc="upper center", ncol=5, frameon=True, bbox_to_anchor=(0.5, 1.00))
    ax.grid(axis="y", alpha=0.25)

    # Right: Timing benchmark & Observational real_pirate_samples check
    t7 = s["timing"]
    t7_raw = t7.get("mean_raw_sec_per_sample", t7["mean_sec_per_sample"])
    bars_x = [0]
    bars_h = [t7_raw]
    bars_lbl = [f"Qwen2.5-7B-4bit\n(n={t7['n_samples']}, raw)"]
    bars_c = ["#2166ac"]
    if data3b is not None:
        t3 = data3b["summary"]["timing"]
        t3_raw = t3.get("mean_raw_sec_per_sample", t3["mean_sec_per_sample"])
        bars_x.append(1)
        bars_h.append(t3_raw)
        bars_lbl.append(f"Qwen2.5-3B-4bit\n(n={t3['n_samples']}, raw)")
        bars_c.append("#4393c3")

    ax_t.bar(bars_x, bars_h, width=0.52, color=bars_c, edgecolor="black", lw=0.6)
    for bx, bh in zip(bars_x, bars_h):
        ax_t.text(bx, bh + 0.05, f"{bh:.2f}s/sample\n({3600/bh:.0f} samp/hr)", ha="center", va="bottom", fontsize=8.5, fontweight="bold")

    ax_t.set_xticks(bars_x)
    ax_t.set_xticklabels(bars_lbl, fontsize=9)
    ax_t.set_ylim(0, max(bars_h) * 1.35)
    ax_t.set_ylabel("Raw Probe Wall Time (sec / sample)")
    obs_note = ""
    if "real_pirate_observational" in s:
        obs = s["real_pirate_observational"]
        obs_note = (
            f"\nZero-Shot Real Pirate Obs (n={obs['n_soup']}+{obs['n_ctrl']}):\n"
            f"G_local AUC={obs['obs_G_local_auc']:.3f} | r_local AUC={obs['obs_r_local_auc']:.3f}"
        )
    ax_t.set_title("B. Teacher Timing Benchmark" + obs_note, fontsize=9.8)
    ax_t.grid(axis="y", alpha=0.25)

    fig.suptitle("V9 Wave 1 Mechanistic Probe Summary & Go/No-Go Evaluation", fontsize=12.5, fontweight="bold", y=1.02)
    fig.tight_layout()
    out_path = os.path.join(out_dir, "fig4_roc_auc_summary.png")
    fig.savefig(out_path, bbox_inches="tight")
    plt.close(fig)
    print("Wrote", out_path)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--results-7b", default=DEFAULT_RESULTS_7B)
    parser.add_argument("--results-3b", default=DEFAULT_RESULTS_3B)
    parser.add_argument("--out-dir", default=DEFAULT_PLOT_DIR)
    args = parser.parse_args()

    os.makedirs(args.out_dir, exist_ok=True)
    with open(args.results_7b, "r", encoding="utf-8") as f:
        data7b = json.load(f)
    data3b = None
    if args.results_3b and os.path.exists(args.results_3b):
        with open(args.results_3b, "r", encoding="utf-8") as f:
            data3b = json.load(f)

    plot_fig1_compression_and_cusum(data7b, args.out_dir)
    plot_fig2_attention_heatmaps(data7b, args.out_dir)
    plot_fig3_ttt_surprise_momentum(data7b, args.out_dir)
    plot_fig4_roc_auc_summary(data7b, data3b, args.out_dir)


if __name__ == "__main__":
    main()
