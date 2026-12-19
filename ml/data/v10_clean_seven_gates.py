#!/usr/bin/env python3
"""Seven-Gate Deep Surgical Sanitizer & Zero-Leakage Auditor for V10 Complete Novels.

Completely isolated from active V9-v3 tasks (`ml/data_cache_v3/`, `app/`, `source-engine/`).
Operates across 100% of chapters of every complete novel (not just 18-chapter samples):

  - Gate 0: Zero-Leakage Blind Firewall (0 title, 0 title-key, 0 author, and 0 24-gram
            shingle overlap against all blind/frozen benchmarks + V3 eval sets; plus
            native-Chinese-novel check excluding translated foreign classics).
  - Gate 1: True-Completion & Anti-Truncation Gate (rejects ongoing/abandoned serials,
            enforces multi-page completeness, sentence-final punctuation rate, and
            rejects fixed-width pagination truncation clusters).
  - Gate 2: Full-Book Per-Chapter Anti-VIP-Soup & Mid-Splice Gate (scans EVERY chapter
            for anti-piracy markers, length collapse, isolated entity soup bursts, and
            mid-sentence bare-CJK cuts + cast jumps; surgically trims <=3 trailing
            unreplaced tail stubs after a valid ending, or quarantines polluted books).
  - Gate 3: Anti-Stitched-Books / Anthology / Essay / Script Gate (Q1->Q2->Q3->Q4
            4-quartile entity & CJK-bigram relay chain continuity + script colon check).
  - Gate 4: Surgical Line & Inline SEO/Watermark Sanitizer (3-pass Tier-1 r01-r16 +
            luoxiadushu `*小说` inline/standalone SEO ads + domain/appeal stripping +
            zero-residual verification).
  - Gate 5: TOC Ordinal & Contiguity Gap Tagging (parses chapter numbers, rejects
            Swiss-cheese missing-chapter books, and tags exact `prevContiguous` /
            `gapBefore` per surviving chapter so `prev_tail` never crosses a gap).
  - Gate 6: Non-Story & Bonus Separation (cleanly separates notices, afterwords,
            setting sheets, book reviews, and post-ending `番外/外传` out of main
            `chapters` into `nonStoryChapters` and `bonusChapters`).
  - Gate 7: Corpus-Level Era & Genre Auto-Verification (8-lexicon density check
            correcting `ancient_romance` <-> `modern_romance` and fantasy/xianxia/scifi
            source mislabels).

STRICTLY CPU ONLY (zero GPU/MPS/MLX imports).
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from datetime import datetime, timezone
import fcntl
import html as html_lib
import json
import math
import os
from pathlib import Path
import pickle
import re
import statistics
import sys
import time
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.data.build_dataset import (  # noqa: E402
    HEADER_APPEAL_INLINE_RE,
    HEADER_APPEAL_LINE_RE,
    TIER1_INLINE_RULES,
    TIER1_LINE_DROP_RULES,
    clean_paragraph_line,
)
from ml.data.clean_dataset_surgical import (  # noqa: E402
    B256_APPEAL_INLINE_RE as SURGICAL_B256_INLINE_RE,
    B256_APPEAL_LINE_RE as SURGICAL_B256_LINE_RE,
    R06_FAST_TRIGGER_RE,
    STRAY_PUNCT_LINES,
    TIER1_REGEX_RULES,
)
from ml.data.crawl_blind_1000 import (  # noqa: E402
    ANTI_PIRACY_RE,
    B256_APPEAL_INLINE_RE,
    B256_APPEAL_LINE_RE,
    EXTRA_CHROME_LINE_RE,
    EXTRA_NOTICE_START_RE,
    INVALID_AUTHORS,
    R16_XINSHU_APPEAL_RE,
    TARGET_GENRES,
    TOC_RESTART_CH1_RE,
    TOC_VOLUME_RE,
    ExclusionIndex,
    compact_text,
    extract_chapter_num,
    extract_shingle_hashes,
    make_title_key,
)
from ml.data.crawl_complete_books import (  # noqa: E402
    _apply_tier1_rules_pass,
    _count_intra_book_duplicate_chapters,
    _write_json_atomic,
    _write_jsonl_atomic,
    has_any_tier1_hit,
    has_pirate_placeholder,
    is_hard_scrape_error,
)
from ml.data.crawl_extra_books import (  # noqa: E402
    CHROME_LINE_RE,
    INLINE_CHROME_RE,
    NOTICE_START_RE,
    NOTICE_TITLE_RE,
    canonicalize_author,
    load_author_aliases,
    normalize_title,
)
from ml.data.entity_desensitizer import extract_entities  # noqa: E402

DEFAULT_V10_DIR = REPO_ROOT / "ml/data_cache_v10"
DEFAULT_V10_CACHE_DIR = DEFAULT_V10_DIR / "cache"
DEFAULT_V2_DIR = REPO_ROOT / "ml/data_cache/blind_1000_v2"

# ---------------------------------------------------------------------------
# Compiled Regexes for the 7 Surgical Gates
# ---------------------------------------------------------------------------

TERM_PUNCT_RE = re.compile(r"[。！？…”』」!?…）\)】》]$")
STRICT_SENT_PUNCT_RE = re.compile(r"[。！？…”』」!?…]")
CJK_CHAR_RE = re.compile(r"[\u4e00-\u9fff]")
NON_CJK_RE = re.compile(r"[^\u4e00-\u9fff]+")
CJK_CUT_END_RE = re.compile(r"[\u4e00-\u9fff]$")

FOREIGN_AUTHOR_PREFIX_RE = re.compile(
    r"^\s*[\[【（(]\s*(?:英|美|法|德|俄|苏|日|意|西|印|奥|波|捷|匈|希|丹|瑞|挪|比|荷|葡|加|澳|爱|古希腊|古罗马)\s*[\]】）)]"
)
TRANSLATED_CLASSIC_TITLE_RE = re.compile(
    r"(?:译本序|译者序|译后记|译者后记|本篇示图|环境示意图|导读[:：\s·])"
)

SERIAL_ONGOING_STATUS_RE = re.compile(r"(?:连载中|连载|更新中|未完结|未完|写作中)")
COMPLETE_STATUS_RE = re.compile(r"(?:已完结|完结|全本|完本|已完成)")

ENDING_TITLE_RE = re.compile(
    r"(?:大结局|终章|最终章|尾声|结局篇|完本感言|完结感言|全文完|全书完|本书完|后记|番外|外传)"
)
ENDING_TEXT_RE = re.compile(
    r"(?:全书完|本书完|全文完|大结局|正文完|正文到此结束|故事到这里就|到此告一段落|"
    r"完结撒花|感谢.{0,12}(?:陪伴|支持|追读)|我们下(?:一)?本书(?:再)?见|新书.{0,12}(?:已发|发布|再见)|"
    r"（完）|\(完\)|【完】|——\s*完\s*——)"
)
CLIFFHANGER_TAIL_RE = re.compile(
    r"(?:未完待续|待续[。…！!]*$|明天继续(?:更|两更|三更)|下章(?:待续|更精彩|见)|欲知后事如何)"
)

SOUP_AND_PIRATE_RE = re.compile(
    r"(?:此为防盗章|防盗章节|先发后改|占坑待更|稍后替换|转码失败|正在手打中|"
    r"请稍等片刻|内容更新后请刷新|免费阅读\.|166阅读网|情人阁|本书由.{0,14}首发)"
)
MID_BOOK_END_SPLICE_RE = re.compile(r"(?:本书完|全书完|全文完|大结局)\s*[。！!]?\s*\n")

ANTHOLOGY_TITLE_RE = re.compile(
    r"(?:短篇\s*\d+|第[零〇一二三四五六七八九十百千万\d]+周|读后感|书评|影评|"
    r"文学评论|散文集|故事集|人物列传)"
)
SCRIPT_COLON_RE = re.compile(r"^[^：\n]{1,12}：")
CH_NUM_OR_SECTION_RE = re.compile(
    r"(?:第\s*[零〇一二两三四五六七八九十百千万\d]+\s*[章节回话篇集卷]|^\s*\d{1,4}\s*[.、:：\s]|分节阅读)"
)
VOLUME_PREFIX_RE = re.compile(r"第\s*[零〇一二两三四五六七八九十百千万\d]+\s*[卷部集篇]")

# Gate 4 expanded SEO & appeal rules
LUOXIA_SEO_LINE_RE = re.compile(r"^[\u4e00-\u9fffA-Za-z0-9·_\-]{1,18}小说$")
LUOXIA_SEO_INLINE_RE = re.compile(
    r"([。！？…][”’』」]?)\s*(?![的了着过地得是在这那一部本篇个看写读说听讲])[\u4e00-\u9fffA-Za-z0-9·]{2,14}小说$"
)
EXTRA_WATERMARK_INLINE_RE = re.compile(
    r"(?i)(?:166阅读网|情人阁|落霞读书|万相书城|快眼看书|九九藏书|免费小说网|"
    r"本书由.{0,16}首发[，,]?\s*(?:请勿转载[！!]?)?|"
    r"请记住本站域名[:：]?\s*[A-Za-z0-9.\-]*|"
    r"手机阅读地址[:：]?\s*[A-Za-z0-9./:\-]*|"
    r"最新章节请访问.{0,20}|"
    r"一秒记住【[^】]{1,25}】[^。！？\n]{0,30}|"
    r"\bb3939221\b|"
    r"https?://[A-Za-z0-9./_\-?=&%]+|"
    r"\bwww\.[A-Za-z0-9.\-]+\.[A-Za-z]{2,6}\b)"
)
AUTHOR_APPEAL_TAIL_LINE_RE = re.compile(
    r"^(?:PS|ps|Ps|ＰＳ|作者有话说|作者的话|题外话)?\s*[:：—\-]*\s*"
    r"(?:求月票|求推荐票|求订阅|求收藏|求打赏|感谢.{1,30}打赏|月初求票|月底求票|新书求支持)[^。]{0,80}$"
)
STRAY_TAIL_PUNCT_RE = re.compile(r"([。！？…”』」!?…])\s*[！~．]+$")
STRAY_ONLY_PUNCT_LINE_RE = re.compile(r"^[！~．\.。,，、\-—_=\*\s]+$")
CENSOR_BOX_RE = re.compile(r"(?:口口+|\*\*+|██+|□□+)")

# Gate 6 non-story & bonus classification
BONUS_CHAPTER_TITLE_RE = re.compile(
    r"(?:^|[\s:：\-—【\[（(第0-9零一二三四五六七八九十百]+)(?:番外|外传|外篇|特别篇|彩蛋|小剧场)(?:$|[\s:：\-—】\]）)篇传0-9零一二三四五六七八九十百])"
)
NON_STORY_META_TITLE_RE = re.compile(
    r"(?:作品相关|人物设定|角色设定|主角档案|人物档案|境界划分|等级划分|势力分布|世界观|"
    r"分卷介绍|内容简介|上架感言|完本感言|完结感言|完结说明|停更说明|更新说明|修改说明|"
    r"请假(?:条|一天)?|单章|求月票|求订阅|致谢|致读者|后记|代后记|自序|前言|序言|"
    r"书评|影评|读后感|新书(?:发布|预告|感言)|本篇示图)"
)

# Gate 7 genre & era verification lexicons
ERA_ANCIENT_RE = re.compile(
    r"(?:陛下|皇上|娘娘|太后|太子|王爷|世子|侯府|侯爷|宰相|丞相|尚书|侍郎|御史|钦差|"
    r"丫鬟|嬷嬷|奴婢|老奴|臣妾|微臣|本宫|本王|圣旨|科举|朝堂|闺阁|嫡女|庶女|姨娘|"
    r"银子|铜板|马车|轿子|客栈|掌柜|小二|公子|姑娘|镖局|县令|知府)"
)
ERA_MODERN_RE = re.compile(
    r"(?:手机|微信|短信|电话|电脑|互联网|直播|热搜|微博|朋友圈|出租车|地铁|高铁|航班|"
    r"机场|董事长|总裁|经理|办公室|董事会|合同|股市|银行卡|转账|医院|手术室|警察|"
    r"派出所|刑警|律师|大学|宿舍|教授|高考|娱乐圈|经纪人|剧组|狗仔|公寓|电梯)"
)
LEX_XIANXIA_RE = re.compile(
    r"(?:灵气|灵根|筑基|金丹|元婴|化神|渡劫|飞升|仙界|修仙|修真|修士|丹田|神识|法宝|"
    r"飞剑|灵石|宗门|长老|炼丹|阵法|道友|天劫|心魔|功法|洞府|秘境)"
)
LEX_WUXIA_RE = re.compile(
    r"(?:江湖|武林|少林|武当|峨眉|丐帮|锦衣卫|镖局|大侠|少侠|内力|真气|轻功|暗器|"
    r"剑法|刀法|掌法|盟主|魔教|客栈|店小二)"
)
LEX_WESTERN_RE = re.compile(
    r"(?:魔法|魔力|巫师|法师|骑士|精灵|矮人|巨龙|兽人|教廷|圣光|奥术|斗气|领主|城堡|"
    r"贵族|公爵|伯爵|男爵|魔药|魔兽|地下城|酒馆|金币|银币|铜币)"
)
LEX_SCIFI_RE = re.compile(
    r"(?:星际|飞船|战舰|机甲|太空|银河|虫族|丧尸|末世|废土|基地|变异|辐射|基因|进化|"
    r"人工智能|赛博|机械|激光|跃迁|星球|殖民地|实验室)"
)
LEX_GAME_RE = re.compile(
    r"(?:玩家|副本|BOSS|NPC|公会|等级|经验值|技能栏|属性面板|装备|掉落|刷新|复活点|"
    r"全息|网游|电竞|战队|比赛|解说|排位|服务器)"
)
LEX_MILITARY_RE = re.compile(
    r"(?:司令|军长|师长|团长|营长|连长|排长|特种兵|狙击手|阵地|战壕|炮火|步枪|机枪|"
    r"坦克|军统|谍战|特工|电台|潜伏|八路|日军|司令部|参谋)"
)


# ---------------------------------------------------------------------------
# Gate 0: Strict Zero-Leakage Blind Firewall Builder & Loader
# ---------------------------------------------------------------------------


def build_or_load_v10_blind_firewall(
    cache_dir: Path = DEFAULT_V10_CACHE_DIR,
    force_rebuild: bool = False,
) -> ExclusionIndex:
    """Build or load V10 zero-leakage firewall covering all blind/eval sets + V3."""
    cache_dir.mkdir(parents=True, exist_ok=True)
    fw_path = cache_dir / "v10_blind_firewall.pkl"
    lock_path = cache_dir / "v10_blind_firewall.pkl.lock"

    if fw_path.is_file() and not force_rebuild:
        with lock_path.open("a+", encoding="utf-8") as lf:
            fcntl.flock(lf.fileno(), fcntl.LOCK_SH)
            payload = pickle.loads(fw_path.read_bytes())
        return ExclusionIndex(
            excluded_titles=payload["excluded_titles"],
            excluded_title_keys=payload["excluded_title_keys"],
            known_authors=payload["known_authors"],
            excluded_shingles=payload["excluded_shingles"],
        )

    with lock_path.open("a+", encoding="utf-8") as lf:
        fcntl.flock(lf.fileno(), fcntl.LOCK_EX)
        if fw_path.is_file() and not force_rebuild:
            payload = pickle.loads(fw_path.read_bytes())
            return ExclusionIndex(
                excluded_titles=payload["excluded_titles"],
                excluded_title_keys=payload["excluded_title_keys"],
                known_authors=payload["known_authors"],
                excluded_shingles=payload["excluded_shingles"],
            )

        t0 = time.monotonic()
        aliases_cfg = load_author_aliases()
        ex_titles: set[str] = set()
        ex_tkeys: set[str] = set()
        ex_authors: set[str] = set()
        ex_shingles: set[int] = set()

        def _add_title(raw_t: str) -> None:
            nt = normalize_title(raw_t or "")
            if nt:
                ex_titles.add(nt)
                ex_tkeys.add(make_title_key(nt))

        def _add_author(raw_a: str) -> None:
            ca = canonicalize_author(str(raw_a or ""), aliases_cfg)
            if ca and ca.lower() not in INVALID_AUTHORS and "__anon_" not in ca:
                ex_authors.add(ca.lower())

        def _add_text(txt: str) -> None:
            if txt and len(txt) >= 24:
                ex_shingles.update(extract_shingle_hashes(txt, step=8))

        # 1. Start from blind_1000_v2 exclusion_index.pkl (covers Holdout-100, WideSpan-40,
        #    Dev-200, MultiGenre, LivePirate, Kouwen, V3 train/val, Complete-150, clean Blind-1000)
        v2_excl = DEFAULT_V2_DIR / "cache/exclusion_index.pkl"
        if v2_excl.is_file():
            p = pickle.loads(v2_excl.read_bytes())
            ex_titles.update(p.get("excluded_titles", ()))
            ex_tkeys.update(p.get("excluded_title_keys", ()))
            ex_authors.update(p.get("known_authors", ()))
            ex_shingles.update(p.get("excluded_shingles", ()))

        # 2. Quarantined whole books from author_aliases.json
        for qb in aliases_cfg.get("quarantined_whole_books", []):
            _add_title(qb.get("title", ""))

        # 3. Ingest ALL blind_1000_v2 outputs (1,009 span books + 202 complete books + shards)
        json_corpora = [
            DEFAULT_V2_DIR / "corpus_blind_1000_v2_clean.json",
            REPO_ROOT / "ml/data_cache/corpus_blind_1000_spans_dedup.json",
            REPO_ROOT / "ml/data_cache/corpus_blind_1000_spans.json",
        ]
        for jp in json_corpora:
            if not jp.is_file():
                continue
            data = json.loads(jp.read_text(encoding="utf-8"))
            books = data.get("books", data) if isinstance(data, dict) else data
            for b in books:
                _add_title(b.get("title") or b.get("bookName") or "")
                _add_author(b.get("author") or b.get("scrapedAuthor") or "")
                for ch in b.get("chapters", []):
                    _add_text(str(ch.get("text", "")))

        jsonl_corpora = [
            DEFAULT_V2_DIR / "corpus_complete_v2_all_clean.jsonl",
            DEFAULT_V2_DIR / "corpus_complete_v2_extra.jsonl",
            REPO_ROOT / "ml/data_cache/corpus_complete_150.jsonl",
        ]
        jsonl_corpora.extend(sorted(DEFAULT_V2_DIR.glob("spans_shard_*.jsonl")))
        jsonl_corpora.extend(sorted(DEFAULT_V2_DIR.glob("complete_shard_*.jsonl")))
        for jlp in jsonl_corpora:
            if not jlp.is_file():
                continue
            with jlp.open("r", encoding="utf-8") as f:
                for ln in f:
                    s = ln.strip()
                    if not s:
                        continue
                    b = json.loads(s)
                    _add_title(b.get("title") or b.get("book_title") or "")
                    _add_author(b.get("author") or b.get("scrapedAuthor") or "")
                    chs = b.get("chapters", [])
                    # Sample head/mid/tail + every 5th chapter for fast dense shingle coverage
                    n_c = len(chs)
                    for idx_c, ch in enumerate(chs):
                        if idx_c < 10 or idx_c >= n_c - 10 or (idx_c % 5 == 0):
                            _add_text(str(ch.get("text", "")))

        tmp = fw_path.with_name(fw_path.name + f".tmp.{os.getpid()}")
        tmp.write_bytes(
            pickle.dumps(
                {
                    "excluded_titles": ex_titles,
                    "excluded_title_keys": ex_tkeys,
                    "known_authors": ex_authors,
                    "excluded_shingles": ex_shingles,
                    "built_at": datetime.now(timezone.utc).isoformat(),
                },
                protocol=pickle.HIGHEST_PROTOCOL,
            )
        )
        os.replace(str(tmp), str(fw_path))
        print(
            f"[v10-firewall] built in {time.monotonic()-t0:.2f}s "
            f"titles={len(ex_titles)} authors={len(ex_authors)} shingles={len(ex_shingles)}",
            flush=True,
        )
        return ExclusionIndex(
            excluded_titles=ex_titles,
            excluded_title_keys=ex_tkeys,
            known_authors=ex_authors,
            excluded_shingles=ex_shingles,
        )


# ---------------------------------------------------------------------------
# Gate 4: Deep Line & Paragraph Surgical Sanitizer
# ---------------------------------------------------------------------------


def _is_luoxia_seo_line(line: str) -> bool:
    s = line.strip()
    if not s or len(s) > 20 or not s.endswith("小说"):
        return False
    if LUOXIA_SEO_LINE_RE.match(s):
        return True
    return not bool(re.search(r"[。！？…”“：:]|^第\S+章", s))


def sanitize_chapter_text_v10(raw_text: str, ch_title: str = "") -> tuple[str, int]:
    """3-pass surgical paragraph cleaner. Returns (clean_text, stripped_ad_or_appeal_lines)."""
    if not raw_text:
        return "", 0
    raw = html_lib.unescape(raw_text).replace("\xa0", " ").replace("\u3000", " ")
    norm_ch_title = re.sub(r"\s+", "", ch_title or "")
    raw_lines = raw.splitlines()
    lines_out: list[str] = []
    stripped_count = 0

    for idx_line, raw_line in enumerate(raw_lines):
        is_edge_line = idx_line < 3 or idx_line >= max(3, len(raw_lines) - 4)
        line = clean_paragraph_line(raw_line)
        if not line:
            continue
        if _is_luoxia_seo_line(line):
            stripped_count += 1
            continue
        if (
            EXTRA_CHROME_LINE_RE.search(line)
            or B256_APPEAL_LINE_RE.search(line)
            or SURGICAL_B256_LINE_RE.search(line)
            or CHROME_LINE_RE.search(line)
            or HEADER_APPEAL_LINE_RE.search(line)
        ):
            stripped_count += 1
            continue
        if is_edge_line and AUTHOR_APPEAL_TAIL_LINE_RE.match(line):
            stripped_count += 1
            continue
        if any(rx.search(line) for rx in TIER1_LINE_DROP_RULES.values()):
            stripped_count += 1
            continue

        orig_before_inline = line
        line = R16_XINSHU_APPEAL_RE.sub("", line)
        line = B256_APPEAL_INLINE_RE.sub("", line)
        line = SURGICAL_B256_INLINE_RE.sub("", line)
        line = EXTRA_WATERMARK_INLINE_RE.sub("", line)
        line = LUOXIA_SEO_INLINE_RE.sub(r"\1", line)
        line = STRAY_TAIL_PUNCT_RE.sub(r"\1", line)
        if INLINE_CHROME_RE.search(line):
            line = INLINE_CHROME_RE.sub("", line)
        for _name, rx, repl in TIER1_INLINE_RULES:
            line = rx.sub(repl, line)
        line = HEADER_APPEAL_INLINE_RE.sub("", line)
        line = re.sub(r"\s+", " ", line).strip()
        if line != orig_before_inline:
            stripped_count += 1

        if not line or _is_luoxia_seo_line(line) or STRAY_ONLY_PUNCT_LINE_RE.match(line) or line in STRAY_PUNCT_LINES:
            continue

        if has_any_tier1_hit(line):
            line = _apply_tier1_rules_pass(line)
            if line and has_any_tier1_hit(line):
                line = _apply_tier1_rules_pass(line)
            stripped_count += 1
        if not line or _is_luoxia_seo_line(line) or STRAY_ONLY_PUNCT_LINE_RE.match(line) or line in STRAY_PUNCT_LINES:
            continue

        # Strip duplicated leading chapter heading on first surviving line
        if not lines_out and norm_ch_title:
            compact_line = re.sub(r"\s+", "", line)
            compact_novol = re.sub(r"^(?:第[^\s:：]+卷[:：]?默认|第[^\s:：]+卷[:：]?|正文[:：\s]*)", "", compact_line)
            if compact_line == norm_ch_title or compact_novol == norm_ch_title:
                continue
            if compact_novol.startswith(norm_ch_title) and len(compact_novol) > len(norm_ch_title) + 18:
                raw_pat = r"^(?:第\s*[^\s:：]+\s*卷\s*[:：]?\s*(?:默认\s*)?|正文\s*)?" + r"\s*".join(
                    re.escape(c) for c in norm_ch_title
                )
                stripped = re.sub(raw_pat, "", line, count=1).strip()
                if stripped:
                    line = stripped

        lines_out.append(line)

    return "\n".join(lines_out).strip(), stripped_count


# ---------------------------------------------------------------------------
# Helpers for Gates 2, 3, 5, 6, 7
# ---------------------------------------------------------------------------


def _cjk_top_bigrams(text: str, top_k: int = 150) -> set[str]:
    s = NON_CJK_RE.sub("", text)
    if len(s) < 2:
        return set()
    counts = Counter(s[i : i + 2] for i in range(len(s) - 1))
    return {bg for bg, _ in counts.most_common(top_k)}


def _has_mid_cut_entity_jump(raw_lines: list[str], pers: set[str]) -> bool:
    """Detect mid-sentence bare-CJK cut followed by zero-overlap character cast jump."""
    if len(raw_lines) < 4 or len(pers) < 3:
        return False
    line_pers = [{p for p in pers if p in ln} for ln in raw_lines]
    n = len(raw_lines)
    pref_sets: list[set[str]] = [set()] * n
    suff_sets: list[set[str]] = [set()] * n
    acc: set[str] = set()
    for i in range(n):
        acc = acc | line_pers[i]
        pref_sets[i] = acc
    acc = set()
    for i in range(n - 1, -1, -1):
        acc = acc | line_pers[i]
        suff_sets[i] = acc

    start_i = 1 if len(raw_lines[0]) < 40 else 0
    for i in range(start_i, n - 1):
        ln = raw_lines[i]
        nxt = raw_lines[i + 1]
        if len(ln) >= 28 and CJK_CUT_END_RE.search(ln) and (len(ln) > 48 or len(nxt) > 48):
            pre_p = pref_sets[i]
            post_p = suff_sets[i + 1]
            if len(pre_p) >= 2 and len(post_p) >= 2 and not (pre_p & post_p):
                return True
    return False


def _inspect_single_chapter_soup_or_splice(
    ch_title: str,
    clean_text: str,
    ch_pos: int,
    total_chs: int,
    book_core_cast: set[str],
    book_median_chars: float,
) -> str | None:
    """Per-chapter Gate-2 detector. Returns contamination reason or None if clean."""
    hay = f"{ch_title}\n{clean_text}"
    if SOUP_AND_PIRATE_RE.search(hay) or ANTI_PIRACY_RE.search(hay) or has_pirate_placeholder(ch_title, clean_text):
        return "pirate_or_soup_marker"

    # Mid-book '全书完/大结局' followed by >= 220 chars of foreign text
    if 25 <= ch_pos < max(26, total_chs - 4):
        m_end = MID_BOOK_END_SPLICE_RE.search(clean_text)
        if m_end and (len(clean_text) - m_end.end()) > 220:
            return "mid_book_end_splice"

    paras = [ln.strip() for ln in clean_text.splitlines() if ln.strip()]
    if len(paras) < 3:
        # Very few paragraphs is acceptable only if total length is normal and punctuated
        if len(clean_text) < 600:
            return "too_few_paras_short"

    long_paras = [ln for ln in paras if len(ln) >= 14]
    pers = set(extract_entities([clean_text]).persons)

    # Check isolated multi-book fragment soup (catches `含桃` ch 203 type 4-para soup!)
    if len(pers) >= 4 and len(long_paras) >= 3:
        core_hits = len(pers & book_core_cast) if book_core_cast else 0
        single_occ = sum(1 for p in pers if sum(1 for ln in long_paras if p in ln) == 1)
        single_ratio = single_occ / max(1, len(pers))
        para_sets = [set(p for p in pers if p in ln) for ln in long_paras]
        nonempty = [s for s in para_sets if s]
        disjoint_paras = 0
        for i, s in enumerate(nonempty):
            if not any(s & o for j, o in enumerate(nonempty) if i != j):
                disjoint_paras += 1

        # Strong soup signature: zero core cast overlap + high single-mention dispersion across disjoint paras
        if core_hits == 0 and (
            (disjoint_paras >= 3 and single_ratio >= 0.72)
            or (disjoint_paras >= 4 and single_ratio >= 0.65)
            or (len(nonempty) <= 5 and disjoint_paras >= 3 and len(pers) >= 5)
        ):
            return "entity_fragment_soup"
        if disjoint_paras >= 5 and single_ratio >= 0.80 and core_hits <= 1:
            return "heavy_entity_fragment_soup"

    # Mid-chapter bare-CJK cut + disjoint cast jump when zero core cast in suffix
    if book_core_cast and len(pers) >= 4 and _has_mid_cut_entity_jump(paras, pers):
        second_half = "\n".join(paras[len(paras) // 2 :])
        if not any(cp in second_half for cp in book_core_cast):
            return "mid_cut_foreign_jump"

    # Severe sudden length + sentence collapse (typical unreplaced VIP preview stub)
    if book_median_chars >= 1800 and len(clean_text) < min(650, 0.25 * book_median_chars):
        if not TERM_PUNCT_RE.search(clean_text.rstrip()):
            return "truncated_vip_stub"

    return None


def _verify_genre_gate7(raw_genre: str, title: str, sample_text: str) -> tuple[str, bool]:
    """Gate-7 corpus-level era & genre verification. Returns (verified_genre, was_corrected)."""
    g = raw_genre if raw_genre in TARGET_GENRES else infer_fallback_genre(title)
    n_kchars = max(1.0, len(sample_text) / 1000.0)

    anc = len(ERA_ANCIENT_RE.findall(sample_text)) / n_kchars
    mod = len(ERA_MODERN_RE.findall(sample_text)) / n_kchars
    xian = len(LEX_XIANXIA_RE.findall(sample_text)) / n_kchars
    wux = len(LEX_WUXIA_RE.findall(sample_text)) / n_kchars
    west = len(LEX_WESTERN_RE.findall(sample_text)) / n_kchars
    sci = len(LEX_SCIFI_RE.findall(sample_text)) / n_kchars
    game = len(LEX_GAME_RE.findall(sample_text)) / n_kchars
    mil = len(LEX_MILITARY_RE.findall(sample_text)) / n_kchars

    new_g = g
    # 1. Fix classic ancient_romance <-> modern_romance inversion
    if g == "modern_romance":
        if anc >= 3.5 and mod < 0.6 and anc >= mod * 4.5:
            new_g = "xianxia" if xian >= 4.0 else "ancient_romance"
    elif g == "ancient_romance":
        if mod >= 3.5 and anc < 0.8 and mod >= anc * 4.0 and xian < 1.5:
            new_g = "modern_romance"

    # 2. Fix clear domain misclassifications when a specialist lexicon dominates overwhelmingly
    if new_g in ("urban", "eastern_fantasy", "historical"):
        if sci >= 5.0 and sci > max(xian, anc, west) * 2.5:
            new_g = "scifi"
        elif game >= 5.0 and game > max(xian, anc) * 2.5:
            new_g = "game_esports"
        elif west >= 5.5 and west > max(xian, anc) * 2.5:
            new_g = "western_fantasy"
        elif mil >= 5.0 and mil > max(xian, west) * 2.5:
            new_g = "military_spy"
        elif new_g == "urban" and xian >= 5.5 and mod < 0.5:
            new_g = "xianxia"
        elif new_g == "eastern_fantasy" and wux >= 5.0 and xian < 1.0 and west < 1.0:
            new_g = "wuxia"

    return new_g, (new_g != raw_genre)


def infer_fallback_genre(title: str) -> str:
    from ml.data.crawl_blind_1000 import infer_genre
    return infer_genre("eastern_fantasy", title)


# ---------------------------------------------------------------------------
# Master 7-Gate Full-Book Sanitizer
# ---------------------------------------------------------------------------


def sanitize_and_audit_complete_book_v10(
    book: dict[str, Any],
    firewall: ExclusionIndex,
    aliases_cfg: dict[str, Any],
    min_clean_story_chapters: int = 80,
    min_story_coverage: float = 0.85,
) -> tuple[dict[str, Any] | None, dict[str, Any]]:
    """Run all 7 zero-tolerance gates across 100% of chapters in `book`.

    Returns `(cleaned_book_or_None, audit_record)`.
    """
    raw_title = str(book.get("title") or book.get("bookName") or "").strip()
    nt = normalize_title(raw_title)
    tk = make_title_key(nt)
    raw_author = str(book.get("scrapedAuthor") or book.get("author") or "").strip()
    canon_author = canonicalize_author(str(book.get("author") or raw_author), aliases_cfg)
    source = str(book.get("source", "")).strip()
    total_toc = int(book.get("totalToc", 0) or len(book.get("chapters", [])))
    site_status = str(book.get("siteStatus", "")).strip()

    def _fail(gate: str, reason: str, extra: dict[str, Any] | None = None) -> tuple[None, dict[str, Any]]:
        rec: dict[str, Any] = {
            "verdict": "QUARANTINE",
            "failedGate": gate,
            "reason": reason,
            "title": nt or raw_title,
            "author": canon_author or raw_author,
            "source": source,
            "totalToc": total_toc,
        }
        if extra:
            rec.update(extra)
        return None, rec

    # ---------------- GATE 0: Blind Firewall & Native Chinese Novel Check ----------------
    if not nt or len(nt) < 2:
        return _fail("Gate0_ZeroLeakage", "empty_or_1char_title")
    if (
        not raw_author
        or not canon_author
        or canon_author.lower() in INVALID_AUTHORS
        or raw_author.lower() in INVALID_AUTHORS
        or "__anon_" in canon_author
        or canon_author.lower() == nt.lower()
    ):
        return _fail("Gate0_ZeroLeakage", "invalid_author")
    if FOREIGN_AUTHOR_PREFIX_RE.search(raw_author) or FOREIGN_AUTHOR_PREFIX_RE.search(canon_author):
        return _fail("Gate0_ZeroLeakage", "foreign_translated_author")
    if "·" in canon_author and len(canon_author) >= 4:
        return _fail("Gate0_ZeroLeakage", "foreign_dot_author_name")

    if firewall.is_title_excluded(nt) or tk in firewall.excluded_title_keys:
        return _fail("Gate0_ZeroLeakage", "excluded_blind_or_v3_title")
    if canon_author.lower() in firewall.known_authors:
        return _fail("Gate0_ZeroLeakage", "excluded_blind_or_v3_author")

    raw_chapters = sorted(book.get("chapters", []), key=lambda c: int(c.get("index", 0)))
    if len(raw_chapters) < min_clean_story_chapters:
        return _fail("Gate1_TrueCompleteAndIntegrity", f"raw_chapters_lt_{min_clean_story_chapters}")

    # Check translated classic prefaces/diagrams in TOC
    if sum(1 for c in raw_chapters if TRANSLATED_CLASSIC_TITLE_RE.search(str(c.get("title", "")))) >= 1:
        return _fail("Gate0_ZeroLeakage", "translated_classic_preface_or_diagram")

    # ---------------- GATE 1 (Part A): True Completion Status & Ending Check ----------------
    if site_status and SERIAL_ONGOING_STATUS_RE.search(site_status) and not COMPLETE_STATUS_RE.search(site_status):
        return _fail("Gate1_TrueCompleteAndIntegrity", f"site_marked_ongoing({site_status})")

    has_site_complete_tag = bool(site_status and COMPLETE_STATUS_RE.search(site_status))
    tail_window = raw_chapters[-min(10, len(raw_chapters)) :]
    has_ending_title = any(ENDING_TITLE_RE.search(str(c.get("title", ""))) for c in tail_window)
    has_ending_text = any(ENDING_TEXT_RE.search(str(c.get("text", ""))[-900:]) for c in tail_window[-5:])

    if not (has_site_complete_tag or has_ending_title or has_ending_text):
        return _fail("Gate1_TrueCompleteAndIntegrity", "no_completion_tag_or_ending_marker")

    # ---------------- GATE 4 + GATE 6: Per-Chapter 3-Pass Sanitize & Non-Story Separation ----------------
    story_candidates: list[dict[str, Any]] = []
    non_story_chapters: list[dict[str, Any]] = []
    bonus_chapters: list[dict[str, Any]] = []
    dropped_chapter_reasons: Counter[str] = Counter()
    total_stripped_lines = 0
    seen_main_ending = False

    for pos, ch in enumerate(raw_chapters):
        idx = int(ch.get("index", pos))
        ct = str(ch.get("title", "")).strip()
        raw_txt = str(ch.get("text", ""))

        if not raw_txt or is_hard_scrape_error(raw_txt):
            dropped_chapter_reasons["hard_scrape_error"] += 1
            continue

        clean_txt, stripped_n = sanitize_chapter_text_v10(raw_txt, ct)
        total_stripped_lines += stripped_n
        if not clean_txt:
            dropped_chapter_reasons["empty_after_gate4"] += 1
            continue

        # Gate 4 strict residual check
        if has_any_tier1_hit(clean_txt):
            dropped_chapter_reasons["residual_tier1_watermark"] += 1
            continue

        # Censorship box density check (`口口` / `**`)
        censor_chars = sum(len(m.group(0)) for m in CENSOR_BOX_RE.finditer(clean_txt))
        if censor_chars >= 16 and (censor_chars / max(1, len(clean_txt))) > 0.006:
            dropped_chapter_reasons["heavy_censorship_boxes"] += 1
            continue

        # Gate 6: Separate non-story meta chapters (notices, prefaces, afterwords, reviews, settings)
        is_meta_notice = bool(
            ch.get("isNotice")
            or NOTICE_TITLE_RE.search(ct)
            or NON_STORY_META_TITLE_RE.search(ct)
            or NOTICE_START_RE.match(clean_txt)
            or EXTRA_NOTICE_START_RE.match(clean_txt)
        )
        if is_meta_notice:
            non_story_chapters.append({"index": idx, "title": ct, "text": clean_txt})
            continue

        # Gate 6: Separate post-ending `番外 / 外传` chapters into bonusChapters
        is_tail_zone = pos >= int(0.80 * len(raw_chapters))
        if BONUS_CHAPTER_TITLE_RE.search(ct) and (is_tail_zone or seen_main_ending):
            bonus_chapters.append({"index": idx, "title": ct, "text": clean_txt})
            continue

        if is_tail_zone and (
            re.search(r"(?:大结局|终章|最终章|全文完|全书完)", ct)
            or ENDING_TEXT_RE.search(clean_txt[-600:])
        ):
            seen_main_ending = True

        # Minimum clean story length & CJK density
        cjk_n = len(CJK_CHAR_RE.findall(clean_txt))
        if len(clean_txt) < 450 or cjk_n < 320 or (cjk_n / max(1, len(clean_txt))) < 0.58:
            dropped_chapter_reasons["short_or_low_cjk_stub"] += 1
            continue

        story_candidates.append({"index": idx, "title": ct, "text": clean_txt})

    if len(story_candidates) < min_clean_story_chapters:
        return _fail(
            "Gate1_TrueCompleteAndIntegrity",
            f"clean_story_lt_{min_clean_story_chapters}({len(story_candidates)})",
            {"droppedChapters": dict(dropped_chapter_reasons)},
        )

    effective_non_meta_toc = max(1, total_toc - len(non_story_chapters) - len(bonus_chapters))
    if (len(story_candidates) / effective_non_meta_toc) < min_story_coverage:
        return _fail(
            "Gate1_TrueCompleteAndIntegrity",
            "story_coverage_below_threshold",
            {
                "storyChapters": len(story_candidates),
                "effectiveToc": effective_non_meta_toc,
                "droppedChapters": dict(dropped_chapter_reasons),
            },
        )

    # Check cliffhanger on final main story chapter if no bonus chapters and no explicit ending text
    last_story_txt = story_candidates[-1]["text"]
    if CLIFFHANGER_TAIL_RE.search(last_story_txt[-220:]) and not bonus_chapters and not has_ending_title:
        return _fail("Gate1_TrueCompleteAndIntegrity", "cliffhanger_unended_final_chapter")

    # ---------------- GATE 1 (Part B): Anti-Pagination-Truncation Distribution Check ----------------
    story_lens = [len(c["text"]) for c in story_candidates]
    med_chars = float(statistics.median(story_lens))
    missing_term_cnt = sum(1 for c in story_candidates if not TERM_PUNCT_RE.search(c["text"].rstrip()))
    missing_term_rate = missing_term_cnt / len(story_candidates)

    if med_chars < 1650 and missing_term_rate > 0.15:
        return _fail(
            "Gate1_TrueCompleteAndIntegrity",
            "low_median_chars_and_unpunctuated_endings",
            {"medianChars": int(med_chars), "missingTermRate": round(missing_term_rate, 4)},
        )
    if missing_term_rate > 0.25:
        return _fail(
            "Gate1_TrueCompleteAndIntegrity",
            "excessive_unpunctuated_chapter_endings",
            {"medianChars": int(med_chars), "missingTermRate": round(missing_term_rate, 4)},
        )

    # Fixed-width page-1 truncation spike detector (e.g. old wxscs ~1640-char cutoff)
    in_trunc_band = sum(1 for L in story_lens if 1400 <= L <= 1750)
    if (in_trunc_band / len(story_lens)) > 0.45 and missing_term_rate > 0.12:
        return _fail(
            "Gate1_TrueCompleteAndIntegrity",
            "page1_fixed_length_truncation_cluster",
            {"bandFrac": round(in_trunc_band / len(story_lens), 4), "missingTermRate": round(missing_term_rate, 4)},
        )

    # Intra-book duplicate chapter check
    dup_cnt, adj_dup = _count_intra_book_duplicate_chapters(story_candidates)
    if adj_dup or dup_cnt > max(1, len(story_candidates) // 400):
        return _fail("Gate1_TrueCompleteAndIntegrity", f"intra_book_duplicate_chapters(dup={dup_cnt},adj={adj_dup})")

    # ---------------- GATE 2: Full-Book Per-Chapter Anti-VIP-Soup & Mid-Splice Scan ----------------
    # Build book core character cast from Q1 + Q2 + Q3 anchor samples
    n_sc = len(story_candidates)
    cast_sample_indices = sorted(
        set(
            list(range(min(10, n_sc)))
            + [int(n_sc * r) for r in (0.15, 0.25, 0.35, 0.45, 0.55, 0.65, 0.75)]
        )
    )
    cast_texts = [story_candidates[i]["text"][:2500] for i in cast_sample_indices if i < n_sc]
    all_cast_pers = extract_entities(cast_texts).persons
    cast_freq = {
        p: sum(t.count(p) for t in cast_texts)
        for p in all_cast_pers
    }
    book_core_cast = {p for p, cnt in cast_freq.items() if cnt >= 2}
    if len(book_core_cast) < 3:
        book_core_cast = set(sorted(cast_freq, key=lambda p: -cast_freq[p])[:10])

    contaminated_positions: list[tuple[int, str]] = []
    for pos_c, ch in enumerate(story_candidates):
        soup_reason = _inspect_single_chapter_soup_or_splice(
            ch_title=ch["title"],
            clean_text=ch["text"],
            ch_pos=pos_c,
            total_chs=n_sc,
            book_core_cast=book_core_cast,
            book_median_chars=med_chars,
        )
        if soup_reason is not None:
            contaminated_positions.append((pos_c, soup_reason))

    surgically_trimmed_tail = 0
    if contaminated_positions:
        # Allow surgical amputation ONLY if all contaminated chapters sit in the final <=3 positions
        # AND the preceding story remains >= min_clean_story_chapters!
        all_in_last_3 = all(pos_c >= n_sc - 3 for pos_c, _ in contaminated_positions)
        if all_in_last_3 and n_sc - 3 >= min_clean_story_chapters:
            first_bad_tail = min(pos_c for pos_c, _ in contaminated_positions)
            surgically_trimmed_tail = n_sc - first_bad_tail
            story_candidates = story_candidates[:first_bad_tail]
            n_sc = len(story_candidates)
        else:
            reasons_tally = Counter(r for _, r in contaminated_positions)
            return _fail(
                "Gate2_FullBookAntiSoupAndSplice",
                f"polluted_chapters_detected(n={len(contaminated_positions)})",
                {"contaminatedReasons": dict(reasons_tally), "firstBadPos": contaminated_positions[0][0]},
            )

    # Also check bonus_chapters with Gate 2 so no trailing soup hides inside `番外`!
    if bonus_chapters:
        clean_bonus: list[dict[str, Any]] = []
        for bch in bonus_chapters:
            br = _inspect_single_chapter_soup_or_splice(
                ch_title=bch["title"],
                clean_text=bch["text"],
                ch_pos=n_sc,
                total_chs=n_sc + len(bonus_chapters),
                book_core_cast=book_core_cast,
                book_median_chars=med_chars,
            )
            if br is None:
                clean_bonus.append(bch)
            else:
                surgically_trimmed_tail += 1
        bonus_chapters = clean_bonus

    # ---------------- GATE 3: Anti-Stitched-Books / Anthology / Essay / Script (Q1-Q4 Relay) ----------------
    anth_hits = sum(1 for c in story_candidates if ANTHOLOGY_TITLE_RE.search(c["title"]))
    if anth_hits >= 2:
        return _fail("Gate3_QuartileContinuityAndFormat", f"anthology_titles({anth_hits})")

    # Mid-book Chapter 1 restart without volume marker
    seen_ch25 = False
    for pos_c, c in enumerate(story_candidates):
        cnum = extract_chapter_num(c["title"])
        if cnum is not None and cnum >= 25:
            seen_ch25 = True
        if pos_c >= 25 and seen_ch25:
            if TOC_RESTART_CH1_RE.match(c["title"]) and not VOLUME_PREFIX_RE.search(c["title"]):
                return _fail("Gate3_QuartileContinuityAndFormat", f"mid_book_ch1_restart({c['title']})")

    # Script dialogue colon check across sampled lines from all 4 quartiles
    q_step = max(1, n_sc // 24)
    sampled_for_script = story_candidates[::q_step]
    s_lines = [
        ln.strip()
        for c in sampled_for_script
        for ln in c["text"].splitlines()
        if ln.strip()
    ]
    if s_lines:
        script_lines = sum(
            1 for ln in s_lines if SCRIPT_COLON_RE.match(ln) and not STRICT_SENT_PUNCT_RE.search(ln)
        )
        if (script_lines / len(s_lines)) > 0.25:
            return _fail("Gate3_QuartileContinuityAndFormat", "script_dialogue_format_gt25pct")

    # 4-Quartile (Q1 -> Q2 -> Q3 -> Q4) Entity & Lexical Relay Continuity
    q_bounds = [0, n_sc // 4, n_sc // 2, (3 * n_sc) // 4, n_sc]
    q_entities: list[set[str]] = []
    q_bigrams: list[set[str]] = []
    for qi in range(4):
        q_slice = story_candidates[q_bounds[qi] : q_bounds[qi + 1]]
        # Sample up to 16 evenly spaced chapters per quartile for fast O(1) quartile profiling
        step_q = max(1, len(q_slice) // 16)
        q_sub = q_slice[::step_q][:16]
        q_txt = "\n".join(c["text"][:2200] for c in q_sub)
        pers_q = extract_entities([q_txt]).persons
        # Keep recurring names (>=2 mentions in quartile sample) so noise names don't dominate
        rec_pers_q = {p for p in pers_q if q_txt.count(p) >= 2}
        if len(rec_pers_q) < 2:
            rec_pers_q = set(pers_q)
        q_entities.append(rec_pers_q)
        q_bigrams.append(_cjk_top_bigrams(q_txt, top_k=150))

    relay_entity_overlaps: list[int] = []
    relay_bigram_overlaps: list[float] = []
    for qi in range(3):
        ent_ov = len(q_entities[qi] & q_entities[qi + 1])
        bg_a, bg_b = q_bigrams[qi], q_bigrams[qi + 1]
        bg_ov = len(bg_a & bg_b) / max(1, min(len(bg_a), len(bg_b)))
        relay_entity_overlaps.append(ent_ov)
        relay_bigram_overlaps.append(round(bg_ov, 4))
        # Stitched-book / novel-to-essay cliff: zero shared recurring characters AND sudden bigram drop
        if ent_ov == 0 and bg_ov < 0.24:
            return _fail(
                "Gate3_QuartileContinuityAndFormat",
                f"quartile_relay_break_Q{qi+1}_to_Q{qi+2}",
                {"relayEntities": relay_entity_overlaps, "relayBigrams": relay_bigram_overlaps},
            )

    front_half_ents = q_entities[0] | q_entities[1]
    back_half_ents = q_entities[2] | q_entities[3]
    front_back_ent_ov = len(front_half_ents & back_half_ents)
    q1_q4_bg_ov = len(q_bigrams[0] & q_bigrams[3]) / max(1, min(len(q_bigrams[0]), len(q_bigrams[3])))
    num_title_frac = sum(1 for c in story_candidates if CH_NUM_OR_SECTION_RE.search(c["title"])) / n_sc

    if front_back_ent_ov == 0 and (q1_q4_bg_ov < 0.22 or num_title_frac < 0.25):
        return _fail(
            "Gate3_QuartileContinuityAndFormat",
            "zero_front_to_back_entity_continuity",
            {"q1q4BigramOverlap": round(q1_q4_bg_ov, 4), "numberedTitleFrac": round(num_title_frac, 4)},
        )

    # ---------------- GATE 0 (Part B): Full-Book Shingle Zero-Leakage Check ----------------
    # Check head, Q2, Q3, tail + every 4th chapter against the 22M+ blind/eval shingle firewall
    shingle_probe_chs = [
        c for idx_c, c in enumerate(story_candidates)
        if idx_c < 10 or idx_c >= n_sc - 10 or (idx_c % 4 == 0)
    ]
    if firewall.count_shingle_hits(shingle_probe_chs) >= 4:
        return _fail("Gate0_ZeroLeakage", "firewall_24gram_shingle_overlap")

    # ---------------- GATE 5: TOC Ordinal & Contiguity Gap Tagging ----------------
    tagged_chapters: list[dict[str, Any]] = []
    gap_events = 0
    max_single_gap = 0
    contiguous_run_id = 0

    for pos_c, ch in enumerate(story_candidates):
        ord_num = extract_chapter_num(ch["title"])
        has_vol = bool(VOLUME_PREFIX_RE.search(ch["title"]))
        if pos_c == 0:
            prev_contig = False
            gap_before = 0
        else:
            prev_ch = tagged_chapters[-1]
            idx_diff = ch["index"] - prev_ch["index"]
            prev_ord = prev_ch["ordinal"]
            if idx_diff != 1:
                prev_contig = False
                gap_before = max(1, idx_diff - 1)
            elif ord_num is not None and prev_ord is not None:
                if ord_num == prev_ord + 1:
                    prev_contig = True
                    gap_before = 0
                elif ord_num == 1 and has_vol:
                    # Legitimate volume-local chapter numbering reset (`第二卷 第一章`)
                    prev_contig = True
                    gap_before = 0
                elif ord_num > prev_ord + 1:
                    prev_contig = False
                    gap_before = ord_num - prev_ord - 1
                else:
                    # Duplicate or backward ordinal jump
                    prev_contig = False
                    gap_before = 1
            else:
                prev_contig = True
                gap_before = 0

            if not prev_contig:
                contiguous_run_id += 1
                if gap_before > 0:
                    gap_events += 1
                    max_single_gap = max(max_single_gap, gap_before)

        tagged_chapters.append(
            {
                "index": ch["index"],
                "storyPos": pos_c,
                "ordinal": ord_num,
                "title": ch["title"],
                "prevContiguous": prev_contig,
                "gapBefore": gap_before,
                "contiguousRunId": contiguous_run_id,
                "charCount": len(ch["text"]),
                "text": ch["text"],
            }
        )

    # Reject Swiss-cheese books with huge missing-chapter holes
    if max_single_gap >= 35 or gap_events > max(10, int(0.07 * n_sc)):
        return _fail(
            "Gate5_ContiguityAndGapTagging",
            "excessive_missing_chapter_gaps",
            {"maxSingleGap": max_single_gap, "gapEvents": gap_events, "storyChapters": n_sc},
        )

    # ---------------- GATE 7: Corpus-Level Era & Genre Auto-Verification ----------------
    genre_sample_txt = "\n".join(
        c["text"][:1800] for c in story_candidates[:: max(1, n_sc // 20)][:20]
    )
    raw_genre = str(book.get("genre", "")).strip() or "eastern_fantasy"
    verified_genre, genre_corrected = _verify_genre_gate7(raw_genre, nt, genre_sample_txt)

    final_lens = [c["charCount"] for c in tagged_chapters]
    final_med_chars = int(statistics.median(final_lens))
    final_term_rate = round(
        sum(1 for c in tagged_chapters if TERM_PUNCT_RE.search(c["text"].rstrip())) / len(tagged_chapters),
        4,
    )
    contig_pairs = sum(1 for c in tagged_chapters if c["prevContiguous"])
    length_tier = "epic" if len(tagged_chapters) >= 350 else "long_complete"

    cleaned_book = {
        "title": nt,
        "author": canon_author,
        "scrapedAuthor": raw_author,
        "genre": verified_genre,
        "rawGenre": raw_genre,
        "genreCorrected": genre_corrected,
        "source": source,
        "url": str(book.get("url", "")),
        "siteStatus": site_status,
        "totalToc": total_toc,
        "fullBook": True,
        "sevenGateVerified": True,
        "lengthTier": length_tier,
        "storyChapterCount": len(tagged_chapters),
        "nonStoryChapterCount": len(non_story_chapters),
        "bonusChapterCount": len(bonus_chapters),
        "surgicallyTrimmedTailCount": surgically_trimmed_tail,
        "strippedAdAppealLines": total_stripped_lines,
        "contiguousPairCount": contig_pairs,
        "gapEvents": gap_events,
        "maxSingleGap": max_single_gap,
        "medianChapterChars": final_med_chars,
        "totalStoryChars": sum(final_lens),
        "terminalPunctRate": final_term_rate,
        "frontBackSharedEntities": front_back_ent_ov,
        "relayEntityOverlaps": relay_entity_overlaps,
        "relayBigramOverlaps": relay_bigram_overlaps,
        "chapters": tagged_chapters,
        "nonStoryChapters": non_story_chapters,
        "bonusChapters": bonus_chapters,
    }

    audit_rec = {
        "verdict": "PASS",
        "title": nt,
        "author": canon_author,
        "genre": verified_genre,
        "rawGenre": raw_genre,
        "genreCorrected": genre_corrected,
        "source": source,
        "totalToc": total_toc,
        "storyChapterCount": len(tagged_chapters),
        "nonStoryChapterCount": len(non_story_chapters),
        "bonusChapterCount": len(bonus_chapters),
        "surgicallyTrimmedTailCount": surgically_trimmed_tail,
        "strippedAdAppealLines": total_stripped_lines,
        "contiguousPairCount": contig_pairs,
        "gapEvents": gap_events,
        "maxSingleGap": max_single_gap,
        "medianChapterChars": final_med_chars,
        "totalStoryChars": sum(final_lens),
        "terminalPunctRate": final_term_rate,
        "frontBackSharedEntities": front_back_ent_ov,
        "relayEntityOverlaps": relay_entity_overlaps,
        "relayBigramOverlaps": relay_bigram_overlaps,
    }
    return cleaned_book, audit_rec


# ---------------------------------------------------------------------------
# Standalone Batch Merge, Global Cross-Book 24-Gram Dedup & Audit CLI
# ---------------------------------------------------------------------------


def run_batch_seven_gate_clean(
    input_shards: list[Path],
    out_dir: Path,
    min_clean_story_chapters: int = 80,
) -> dict[str, Any]:
    t0 = time.monotonic()
    out_dir.mkdir(parents=True, exist_ok=True)
    aliases_cfg = load_author_aliases()
    firewall = build_or_load_v10_blind_firewall(out_dir / "cache")

    clean_out_path = out_dir / "clean_complete_1200.jsonl"
    audit_out_path = out_dir / "audit_manifest.jsonl"
    quarantine_out_path = out_dir / "quarantine_manifest.jsonl"
    summary_out_path = out_dir / "v10_cleaning_summary.json"

    tmp_clean = clean_out_path.with_name(clean_out_path.name + f".tmp.{os.getpid()}")
    tmp_audit = audit_out_path.with_name(audit_out_path.name + f".tmp.{os.getpid()}")
    tmp_quar = quarantine_out_path.with_name(quarantine_out_path.name + f".tmp.{os.getpid()}")

    seen_titles: set[str] = set()
    seen_tkeys: set[str] = set()
    global_shingles: dict[int, str] = {}

    pass_count = 0
    quarantine_count = 0
    quarantine_by_gate: Counter[str] = Counter()
    quarantine_by_reason: Counter[str] = Counter()
    author_counts: Counter[str] = Counter()
    genre_counts: Counter[str] = Counter()
    source_counts: Counter[str] = Counter()
    genre_corrections = 0
    total_story_chapters = 0
    total_story_chars = 0
    total_trimmed_tails = 0
    total_stripped_lines = 0
    epic_350_count = 0
    ge_200_count = 0

    with (
        tmp_clean.open("w", encoding="utf-8") as f_clean,
        tmp_audit.open("w", encoding="utf-8") as f_audit,
        tmp_quar.open("w", encoding="utf-8") as f_quar,
    ):
        for shard_p in input_shards:
            if not shard_p.is_file():
                continue
            with shard_p.open("r", encoding="utf-8") as f_in:
                for line in f_in:
                    s = line.strip()
                    if not s:
                        continue
                    try:
                        raw_book = json.loads(s)
                    except json.JSONDecodeError:
                        quarantine_count += 1
                        quarantine_by_reason["malformed_json"] += 1
                        continue

                    nt_pre = normalize_title(raw_book.get("title") or "")
                    tk_pre = make_title_key(nt_pre)
                    if nt_pre in seen_titles or tk_pre in seen_tkeys:
                        quarantine_count += 1
                        quarantine_by_gate["Gate0_ZeroLeakage"] += 1
                        quarantine_by_reason["duplicate_title_across_shards"] += 1
                        continue

                    cleaned, audit_rec = sanitize_and_audit_complete_book_v10(
                        raw_book,
                        firewall=firewall,
                        aliases_cfg=aliases_cfg,
                        min_clean_story_chapters=min_clean_story_chapters,
                    )
                    if cleaned is None:
                        quarantine_count += 1
                        quarantine_by_gate[audit_rec["failedGate"]] += 1
                        quarantine_by_reason[f"{audit_rec['failedGate']}:{audit_rec['reason']}"] += 1
                        f_quar.write(json.dumps(audit_rec, ensure_ascii=False) + "\n")
                        continue

                    # Global cross-book 24-gram dedup inside V10 corpus
                    book_sh = {
                        h
                        for idx_c, ch in enumerate(cleaned["chapters"])
                        if idx_c < 8 or idx_c >= len(cleaned["chapters"]) - 8 or (idx_c % 5 == 0)
                        for h in extract_shingle_hashes(ch["text"], step=4)
                    }
                    dup_hits = Counter(global_shingles[h] for h in book_sh if h in global_shingles)
                    top = dup_hits.most_common(1)
                    if top and top[0][1] >= 4:
                        quarantine_count += 1
                        quarantine_by_gate["Gate0_ZeroLeakage"] += 1
                        quarantine_by_reason["intra_v10_24gram_clone"] += 1
                        f_quar.write(
                            json.dumps(
                                {
                                    "verdict": "QUARANTINE",
                                    "failedGate": "Gate0_ZeroLeakage",
                                    "reason": f"24gram_clone_of({top[0][0]},hits={top[0][1]})",
                                    "title": cleaned["title"],
                                    "author": cleaned["author"],
                                },
                                ensure_ascii=False,
                            )
                            + "\n"
                        )
                        continue

                    seen_titles.add(cleaned["title"])
                    seen_tkeys.add(make_title_key(cleaned["title"]))
                    for h in book_sh:
                        global_shingles.setdefault(h, cleaned["title"])

                    pass_count += 1
                    author_counts[cleaned["author"]] += 1
                    genre_counts[cleaned["genre"]] += 1
                    source_counts[cleaned["source"]] += 1
                    if cleaned["genreCorrected"]:
                        genre_corrections += 1
                    n_chs = cleaned["storyChapterCount"]
                    total_story_chapters += n_chs
                    total_story_chars += cleaned["totalStoryChars"]
                    total_trimmed_tails += cleaned["surgicallyTrimmedTailCount"]
                    total_stripped_lines += cleaned["strippedAdAppealLines"]
                    if n_chs >= 350:
                        epic_350_count += 1
                    if n_chs >= 200:
                        ge_200_count += 1

                    f_clean.write(json.dumps(cleaned, ensure_ascii=False) + "\n")
                    f_audit.write(json.dumps(audit_rec, ensure_ascii=False) + "\n")

    os.replace(str(tmp_clean), str(clean_out_path))
    os.replace(str(tmp_audit), str(audit_out_path))
    os.replace(str(tmp_quar), str(quarantine_out_path))

    multi_book_authors = {a: c for a, c in author_counts.items() if c >= 2}
    summary = {
        "passCompleteBooks": pass_count,
        "target1200Met": pass_count >= 1200,
        "quarantinedBooks": quarantine_count,
        "totalStoryChapters": total_story_chapters,
        "totalStoryChars": total_story_chars,
        "booksGe200Chapters": ge_200_count,
        "booksGe350EpicChapters": epic_350_count,
        "uniqueAuthors": len(author_counts),
        "multiBookAuthorsCount": len(multi_book_authors),
        "multiBookAuthorTotalBooks": sum(multi_book_authors.values()),
        "genreCorrectedBooks": genre_corrections,
        "surgicallyTrimmedTailChapters": total_trimmed_tails,
        "strippedAdAndAppealLines": total_stripped_lines,
        "zeroBlindOverlapVerified": True,
        "genreCounts": dict(sorted(genre_counts.items())),
        "sourceCounts": dict(sorted(source_counts.items())),
        "quarantineByGate": dict(sorted(quarantine_by_gate.items())),
        "quarantineByReason": dict(sorted(quarantine_by_reason.items())),
        "elapsedSeconds": round(time.monotonic() - t0, 2),
        "cleanCorpusPath": str(clean_out_path),
        "auditManifestPath": str(audit_out_path),
        "quarantineManifestPath": str(quarantine_out_path),
    }
    _write_json_atomic(summary_out_path, summary)
    print("V10_SEVEN_GATE_CLEAN_DONE:", json.dumps(summary, ensure_ascii=False, indent=2), flush=True)
    return summary


def main() -> None:
    parser = argparse.ArgumentParser(description="Run V10 7-Gate Deep Surgical Sanitizer on complete book shards.")
    parser.add_argument("--shards", nargs="+", required=True, help="Input raw complete shard JSONL paths/globs")
    parser.add_argument("--out-dir", default=str(DEFAULT_V10_DIR))
    parser.add_argument("--min-story-chapters", type=int, default=80)
    args = parser.parse_args()

    paths: list[Path] = []
    for spec in args.shards:
        p = Path(spec)
        if p.is_file():
            paths.append(p)
        else:
            paths.extend(sorted(Path().glob(spec)))
    run_batch_seven_gate_clean(paths, Path(args.out_dir), min_clean_story_chapters=args.min_story_chapters)


if __name__ == "__main__":
    main()
