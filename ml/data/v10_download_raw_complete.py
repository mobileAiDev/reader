#!/usr/bin/env python3
"""Stage A Turbo v2/A2 (200+ Source Dynamic Work-Stealing Raw Complete-Book Harvester) for V10.

Engineered for high throughput with <2 GB total memory footprint while staying strictly
decoupled from Stage B (`v10_clean_seven_gates.py` offline 7-gate script cleaning + manual review):
  1. ZERO inline 7-Gate cleaning, ZERO `extract_entities`, ZERO regex text surgery.
     Preserves 100% raw TOC chapters and raw DOM paragraph lines in the target raw shard
     (`raw_complete_books.jsonl` or incremental `raw_complete_topup_non_mr.jsonl`).
  2. Coordinator-Only Single-Copy Blind Firewall (< 2 GB Total RAM vs. 30 GB):
     - Only the Coordinator process loads `v10_blind_firewall.pkl` (31.22M 24-gram shingles)
       and runs `count_shingle_hits` right before appending accepted books.
     - Worker subprocesses load only `<80 KB` `v10_firewall_lite.json` (~35 MB RSS/worker).
  3. Unbuffered `sys.stdin.readline()` Dynamic Work-Stealing Pipe + Auto-Respawn.
  4. Multi-Page TOC Expansion + Multi-Page Chapter (`var totalpage = N;` `_2.html.._N.html`)
     Verified Harvesting (`jsMultiPageVerified: True`).
  5. Stage A2 Non-`modern_romance` 12-Genre Balanced Top-Up Mode (`--exclude-modern-romance`,
     `--balanced-non-mr-quotas`, `--expand-non-mr-catalog`):
     - Hard-excludes `modern_romance` & female-romance/danmei disguises at URL, title, and
       8-chapter read-only probe stages (0 text modification).
     - Fast-rejects mid-sentence unpunctuated broken hosts on the 8 probe chapters.
     - Enforces balanced 12-genre soft targets & hard caps so `eastern_fantasy`, `xianxia`,
       `urban`, `urban_supernatural`, `historical`, `scifi`, `mystery_horror`,
       `western_fantasy`, `game_esports`, `wuxia`, and `military_spy` all receive rich
       raw complete-book supply.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict, deque
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, as_completed, wait
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import random
import re
import resource
import selectors
import statistics
import subprocess
import sys
import threading
import time
from typing import Any
import urllib.parse
import zlib

from bs4 import BeautifulSoup, SoupStrainer
import requests
from requests.adapters import HTTPAdapter
import urllib3

urllib3.disable_warnings(urllib3.exceptions.InsecureRequestWarning)

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

import ml.data.crawl_blind_1000 as cb1  # noqa: E402
import ml.data.crawl_blind_1000_v2 as cb2  # noqa: E402
from ml.data.crawl_blind_1000 import (  # noqa: E402
    HEADERS,
    INVALID_AUTHORS,
    SOURCE_LABELS,
    TARGET_GENRES,
    ExclusionIndex,
    _clean_scraped_author,
    _parse_listing_page,
    infer_genre,
    make_title_key,
)
from ml.data.crawl_blind_1000_v2 import (  # noqa: E402
    WXSCS_TOTALPAGE_RE,
    _build_listing_tasks_v2,
)
from ml.data.crawl_complete_books import (  # noqa: E402
    _write_json_atomic,
    is_hard_scrape_error,
)
from ml.data.crawl_extra_books import (  # noqa: E402
    _decode_bytes,
    canonicalize_author,
    load_author_aliases,
    normalize_title,
)
from ml.data.v10_clean_seven_gates import (  # noqa: E402
    ANC_ROMANCE_SIGNAL_RE,
    BLOCKED_R18_SOURCE_RE,
    COMPLETE_STATUS_RE,
    DEFAULT_V2_DIR,
    DEFAULT_V10_DIR,
    ENDING_TEXT_RE,
    ENDING_TITLE_RE,
    ERA_ANCIENT_RE,
    ERA_MODERN_RE,
    EXPLICIT_R18_TERM_RE,
    FOREIGN_AUTHOR_PREFIX_RE,
    HISTORICAL_SIGNAL_RE,
    LEX_GAME_RE,
    LEX_MILITARY_RE,
    LEX_MYSTERY_RE,
    LEX_SCIFI_RE,
    LEX_WESTERN_RE,
    LEX_WUXIA_RE,
    LEX_XIANXIA_RE,
    MOD_ROMANCE_SIGNAL_RE,
    NON_CJK_RE,
    SERIAL_ONGOING_STATUS_RE,
    TERM_PUNCT_RE,
    TRANSLATED_CLASSIC_TITLE_RE,
    build_or_load_v10_blind_firewall,
)
from ml.data.v10_legado_rule_engine import (  # noqa: E402
    SCHEME_HTTP,
    SCHEME_HTTPS,
    extract_book_list_by_rule,
    extract_next_toc_urls,
    extract_raw_chapter_by_rule,
    extract_raw_dom_paragraphs,
    extract_toc_by_rule,
    extract_toc_items_only,
    load_clean_legado_sources,
    parse_explore_feeds,
    parse_legado_url_spec,
)

BOOK_SOURCES_ASSET = REPO_ROOT / "app/src/main/assets/source-engine/book-sources.json"

BESPOKE_SOURCES: tuple[str, ...] = (
    "wxscs",
    "sangshixs",
    "kk169",
    "duwanjuan",
    "luoxiadushu",
    "xbotaodz",
)

# Confirmed 0.0% clean-yield broken/truncated/paywalled hosts from Stage A1 & A2 empirical audits
ZERO_YIELD_BROKEN_HOSTS: frozenset[str] = frozenset(
    {
        "lg_143_m_douxsw_com",
        "lg_109_www_dingdianxiaoshuo_com",
        "lg_123_www_7kbook_com",
        "lg_175_www_52shuku_net",
        "lg_33_www_tycqxs_com",
        "lg_112_www_23zw_org",
        "lg_69_www_miaobige_cc",
        "lg_107_www_1616ys_com",
        "lg_106_www_samsbook_com",
        "lg_133_www_ygzww_com",
        "lg_59_www_kxwx_org",
        "lg_151_m_shufahouse_com",
        "lg_113_www_dtxsw_com",
        "lg_173_m_ymxshuwu_com",
        "lg_162_m_shuhaige_net",
        "lg_82_www_ailewx_com",
        "lg_68_www_xianqihaotianmi_org",
        "lg_80_www_xs177_com",
        "lg_159_wap_biqige_info",
        "lg_188_wap_faloo_com",
        "lg_163_yunqi_qq_com",
        "lg_34_m_2kk_la",
        "lg_73_m_biquge_tv",
        "lg_118_www_kushuge_com",
        "lg_31_www_kk169_net",
        "lg_7_www_duwanjuan_com",
        "lg_20_www_xbotaodz_com",
        # Verified 0.00% chapters >4500 chars across 157k chapters (JS _2.html half-chapter truncation)
        "lg_90_www_wxscs_com",
        "lg_91_www_wxscs_com",
        "lg_74_www_ybswa_com",
        # Female romance / GL / angst site leaking disguised romance into male genres
        "lg_199_z_303wx_com",
    }
)

# Proven high-yield clean full-chapter hosts (zero JS truncation)
PROVEN_HIGH_YIELD_HOSTS: frozenset[str] = frozenset(
    {
        "wxscs",
        "lg_96_www_shenhuazhihou_com",
        "lg_146_23_225_143_232",
        "lg_35_www_aixiashu_info",
        "lg_110_m_yuzhaiwude_com",
        "kk169",
        "sangshixs",
        "lg_87_www_sangshixs_com",
        "luoxiadushu",
        "xbotaodz",
    }
)

ANCIENT_ROMANCE_TITLE_ALLOW_RE = re.compile(
    r"(?:侯府|王妃|世子|嫡女|庶女|皇后|太子|将军|首辅|权臣|宫斗|宅斗|农女|农门|流放|逃荒|"
    r"锦衣卫|摄政王|王爷|太后|贵妃|郡主|公主|东宫|长安|汴京|娘子|夫君|相公|仵作|大理寺|国公府|世家女)"
)

SEARCH_FANOUT_KEYWORDS: tuple[tuple[str, str], ...] = (
    ("诡异", "mystery_horror"),
    ("刑侦", "mystery_horror"),
    ("法医", "mystery_horror"),
    ("破案", "mystery_horror"),
    ("盗墓", "mystery_horror"),
    ("怪谈", "mystery_horror"),
    ("民俗", "mystery_horror"),
    ("悬疑", "mystery_horror"),
    ("灵异", "mystery_horror"),
    ("推理", "mystery_horror"),
    ("侦探", "mystery_horror"),
    ("凶宅", "mystery_horror"),
    ("风水", "mystery_horror"),
    ("惊悚", "mystery_horror"),
    ("无限", "mystery_horror"),
    ("诡秘", "mystery_horror"),
    ("探案", "mystery_horror"),
    ("克苏鲁", "mystery_horror"),
    ("驱魔", "mystery_horror"),
    ("阴阳", "mystery_horror"),
    ("捉鬼", "mystery_horror"),
    ("密室", "mystery_horror"),
    ("罪案", "mystery_horror"),
    ("神探", "mystery_horror"),
    ("奇案", "mystery_horror"),
    ("恐怖", "mystery_horror"),
    ("巫师", "western_fantasy"),
    ("魔法", "western_fantasy"),
    ("骑士", "western_fantasy"),
    ("领主", "western_fantasy"),
    ("巨龙", "western_fantasy"),
    ("奥术", "western_fantasy"),
    ("魔药", "western_fantasy"),
    ("霍格沃茨", "western_fantasy"),
    ("精灵", "western_fantasy"),
    ("魔兽", "western_fantasy"),
    ("亡灵", "western_fantasy"),
    ("法师", "western_fantasy"),
    ("血族", "western_fantasy"),
    ("神座", "western_fantasy"),
    ("恶魔", "western_fantasy"),
    ("修仙", "xianxia"),
    ("修真", "xianxia"),
    ("仙尊", "xianxia"),
    ("长生", "xianxia"),
    ("飞升", "xianxia"),
    ("剑修", "xianxia"),
    ("仙途", "xianxia"),
    ("洪荒", "xianxia"),
    ("仙界", "xianxia"),
    ("金丹", "xianxia"),
    ("元婴", "xianxia"),
    ("炼气", "xianxia"),
    ("灵根", "xianxia"),
    ("宗门", "xianxia"),
    ("蜀山", "xianxia"),
    ("问道", "xianxia"),
    ("封神", "xianxia"),
    ("渡劫", "xianxia"),
    ("修道", "xianxia"),
    ("丹师", "xianxia"),
    ("灵气复苏", "urban_supernatural"),
    ("高武", "urban_supernatural"),
    ("异能", "urban_supernatural"),
    ("御兽", "urban_supernatural"),
    ("觉醒", "urban_supernatural"),
    ("超凡", "urban_supernatural"),
    ("武道", "urban_supernatural"),
    ("凶兽", "urban_supernatural"),
    ("气血", "urban_supernatural"),
    ("神豪", "urban_supernatural"),
    ("鉴宝", "urban_supernatural"),
    ("网游", "game_esports"),
    ("电竞", "game_esports"),
    ("副本", "game_esports"),
    ("玩家", "game_esports"),
    ("全息", "game_esports"),
    ("地下城", "game_esports"),
    ("联盟", "game_esports"),
    ("领民", "game_esports"),
    ("攻略", "game_esports"),
    ("职业选手", "game_esports"),
    ("末世", "scifi"),
    ("星际", "scifi"),
    ("机甲", "scifi"),
    ("废土", "scifi"),
    ("赛博", "scifi"),
    ("科技", "scifi"),
    ("太空", "scifi"),
    ("丧尸", "scifi"),
    ("星舰", "scifi"),
    ("文明", "scifi"),
    ("进化", "scifi"),
    ("完本", "eastern_fantasy"),
    ("玄幻", "eastern_fantasy"),
    ("天帝", "eastern_fantasy"),
    ("至尊", "eastern_fantasy"),
    ("圣体", "eastern_fantasy"),
    ("武魂", "eastern_fantasy"),
    ("神王", "eastern_fantasy"),
    ("大帝", "eastern_fantasy"),
    ("大明", "historical"),
    ("大唐", "historical"),
    ("三国", "historical"),
    ("大宋", "historical"),
    ("大秦", "historical"),
    ("科举", "historical"),
    ("贞观", "historical"),
    ("崇祯", "historical"),
    ("大汉", "historical"),
    ("晚清", "historical"),
    ("嫡女", "ancient_romance"),
    ("侯府", "ancient_romance"),
    ("王妃", "ancient_romance"),
    ("世子", "ancient_romance"),
    ("庶女", "ancient_romance"),
    ("宫斗", "ancient_romance"),
    ("首辅", "ancient_romance"),
    ("权臣", "ancient_romance"),
    ("武侠", "wuxia"),
    ("剑仙", "wuxia"),
    ("江湖", "wuxia"),
    ("武林", "wuxia"),
    ("少林", "wuxia"),
    ("武当", "wuxia"),
    ("剑客", "wuxia"),
    ("刀客", "wuxia"),
    ("综武", "wuxia"),
    ("锦衣卫", "wuxia"),
    ("镖局", "wuxia"),
    ("神捕", "wuxia"),
    ("大侠", "wuxia"),
    ("侠客", "wuxia"),
    ("笑傲", "wuxia"),
    ("射雕", "wuxia"),
    ("倚天", "wuxia"),
    ("天龙", "wuxia"),
    ("六扇门", "wuxia"),
    ("明教", "wuxia"),
    ("唐门", "wuxia"),
    ("特种", "military_spy"),
    ("谍战", "military_spy"),
    ("抗战", "military_spy"),
    ("抗日", "military_spy"),
    ("八路", "military_spy"),
    ("远征军", "military_spy"),
    ("特工", "military_spy"),
    ("亮剑", "military_spy"),
    ("军工", "military_spy"),
    ("潜伏", "military_spy"),
    ("军统", "military_spy"),
    ("狙击", "military_spy"),
    ("兵王", "military_spy"),
    ("军旅", "military_spy"),
    ("铁血", "military_spy"),
    ("战场", "military_spy"),
    ("佣兵", "military_spy"),
    ("团长", "military_spy"),
    ("旅长", "military_spy"),
    ("谍影", "military_spy"),
    ("海战", "military_spy"),
    ("舰队", "military_spy"),
    ("全民觉醒", "urban_supernatural"),
    ("全球高武", "urban_supernatural"),
    ("异兽", "urban_supernatural"),
    ("古武", "urban_supernatural"),
    ("天师", "urban_supernatural"),
    ("赛区", "game_esports"),
    ("夺冠", "game_esports"),
    ("领主游戏", "game_esports"),
)

# Balanced 12-genre non-`modern_romance` soft targets & hard caps for Stage A2 (target 2,200 raw books -> >=2.2x-25x clean per genre)
NON_MR_SOFT_TARGETS: dict[str, int] = {
    "eastern_fantasy": 355,
    "xianxia": 340,
    "urban": 220,
    "ancient_romance": 165,
    "mystery_horror": 195,
    "scifi": 180,
    "historical": 175,
    "western_fantasy": 155,
    "game_esports": 135,
    "urban_supernatural": 115,
    "wuxia": 95,
    "military_spy": 85,
    "modern_romance": 0,
}

NON_MR_HARD_CAPS: dict[str, int] = {
    "eastern_fantasy": 395,
    "xianxia": 420,
    "urban": 280,
    "ancient_romance": 200,
    "mystery_horror": 245,
    "scifi": 230,
    "historical": 195,
    "western_fantasy": 210,
    "game_esports": 185,
    "urban_supernatural": 170,
    "wuxia": 115,
    "military_spy": 105,
    "modern_romance": 0,
}

ROMANCE_URL_REJECT_RE = re.compile(
    r"(?:/yanqing|/chunai|/danmei|/dan/|kk169\.la/fulltop/allvisit)",
    re.IGNORECASE,
)
FEMALE_MR_DANMEI_TITLE_REJECT_RE = re.compile(
    r"(?:现代言情|豪门总裁|青春校园|婚恋|纯爱|耽美|百合|甜宠|军婚|娇妻|甜妻|萌宝|崽崽|恋综|"
    r"快穿|穿书|带球跑|追妻火葬场|相亲相爱|白月光.*替身|替嫁|闪婚|隐婚|离婚后.*总裁|前妻|前夫|"
    r"老公.*(?:宠|坏)|(?:总裁|首长|影帝|顶流|大佬|竹马|校草|学神).*(?:宠|恋|吻|撩|撒娇|怀里)|"
    r"\[(?:娱乐圈|恋综|快穿|穿书|ABO|电竞甜宠|校园|豪门|甜文)\]|女A|男O|信息素|Omega|Alpha)",
    re.IGNORECASE,
)
LEX_URBAN_SUPERNATURAL_RE = re.compile(
    r"(?:灵气复苏|异能|觉醒者|高武|气血值|气血|武者|武馆|凶兽|异兽|御兽|超凡|精神力|基因锁|空间系|雷系|火系|古武|神豪|签到系统)"
)
DANMEI_MODERN_PROBE_RE = re.compile(
    r"(?:信息素|发情期|腺体|标记了|Omega|Alpha|男朋友|前男友|未婚夫|老公|老婆|甜宠|豪门|恋综|热搜.*CP)"
)

BOOK_INTRINSIC_REJECTS: frozenset[str] = frozenset(
    {
        "toc_status_ongoing",
        "invalid_or_foreign_author",
        "firewall_excluded_author",
        "toc_translated_classic",
        "firewall_shingle_hit",
        "modern_romance_filtered",
        "ancient_romance_filtered",
        "probe_genre_not_in_whitelist",
        "probe_r18_erotica",
    }
)

STATUS_META_SELECTORS = (
    'meta[property="og:novel:status"]',
    'meta[name="og:novel:status"]',
)
STATUS_TEXT_RE = re.compile(
    r"(?:状态|连载状态|小说状态|写作进程)\s*[:：]?\s*(已完结|完结|全本|完本|连载中|连载|未完)"
)
ASCII_FOREIGN_INITIALS_RE = re.compile(r"[A-Za-z]\.\s*[A-Za-z]|[·•・]")
WAF_CHALLENGE_RE = re.compile(
    r"Just a moment\.\.\.|cf-browser-verification|Attention Required! \| Cloudflare|安全狗|阿里云盾|访问过于频繁",
    re.IGNORECASE,
)

_STRAINER_CONTENT = SoupStrainer(id="content")
_STRAINER_ACONTENT_ID = SoupStrainer(id="acontent")
_STRAINER_ACONTENT_CLS = SoupStrainer(class_="acontent")
_STRAINER_NR1 = SoupStrainer(id="nr1")
_STRAINER_CHCONTENT = SoupStrainer(id="chaptercontent")
_STRAINER_CONTBODY = SoupStrainer(id="cont-body")


def _load_dynamic_extra_bases() -> dict[str, str]:
    bases: dict[str, str] = {}
    if not BOOK_SOURCES_ASSET.is_file():
        return bases
    try:
        items = json.loads(BOOK_SOURCES_ASSET.read_text(encoding="utf-8"))
    except Exception:
        return bases
    for item in items:
        name = str(item.get("bookSourceName") or "")
        base_u = str(item.get("bookSourceUrl") or "").strip().split("#", 1)[0].rstrip("/")
        explore_u = str(item.get("exploreUrl") or "").strip()
        if not base_u:
            continue
        if "读万卷" in name and explore_u and "duwanjuan" not in bases:
            bases["duwanjuan"] = base_u
        elif "笔趣中文" in name and "quanben" in explore_u and "biquzw" not in bases:
            bases["biquzw"] = base_u
        elif "快眼看书" in name and explore_u and "xbotaodz_live" not in bases:
            bases["xbotaodz_live"] = base_u
    return bases


def _is_blocked_r18_or_broken_source(text: str, source_key: str = "") -> bool:
    if source_key and source_key in ZERO_YIELD_BROKEN_HOSTS:
        return True
    return bool(text and BLOCKED_R18_SOURCE_RE.search(text))


DYNAMIC_BASES: dict[str, str] = _load_dynamic_extra_bases()
LEGADO_SOURCES_LIST: list[dict[str, Any]] = [
    s
    for s in load_clean_legado_sources(BOOK_SOURCES_ASSET)
    if not _is_blocked_r18_or_broken_source(
        f"{s.get('sourceKey','')} {s.get('host','')} {s.get('baseUrl','')} {s.get('name','')}",
        str(s.get("sourceKey") or ""),
    )
]
LEGADO_BY_KEY: dict[str, dict[str, Any]] = {s["sourceKey"]: s for s in LEGADO_SOURCES_LIST}


def _source_display_label(src_key: str) -> str:
    if src_key in SOURCE_LABELS:
        return SOURCE_LABELS[src_key]
    if src_key in LEGADO_BY_KEY:
        return LEGADO_BY_KEY[src_key]["host"]
    base_u = DYNAMIC_BASES.get(src_key, "")
    if base_u:
        parsed = urllib.parse.urlsplit(base_u)
        if parsed.netloc:
            return parsed.netloc
    return src_key


def _is_foreign_or_invalid_author(raw_author: str, canon_author: str, norm_book_title: str) -> bool:
    if (
        not canon_author
        or "$" in raw_author
        or "$" in canon_author
        or "@" in raw_author
        or canon_author.lower() in INVALID_AUTHORS
        or raw_author.lower() in INVALID_AUTHORS
        or "__anon_" in canon_author
        or canon_author.lower() == norm_book_title.lower()
        or FOREIGN_AUTHOR_PREFIX_RE.search(raw_author)
        or FOREIGN_AUTHOR_PREFIX_RE.search(canon_author)
        or ASCII_FOREIGN_INITIALS_RE.search(raw_author)
        or ASCII_FOREIGN_INITIALS_RE.search(canon_author)
    ):
        return True
    return False


def _classify_probe_13_genres(title: str, hint_genre: str, sample_text: str) -> str:
    """Read-only 13-genre classifier on title + 8 probe chapters (zero text mutation)."""
    g = hint_genre if hint_genre in TARGET_GENRES else infer_genre("eastern_fantasy", title)
    if FEMALE_MR_DANMEI_TITLE_REJECT_RE.search(title):
        return "modern_romance"

    n_kchars = max(1.0, len(sample_text) / 1000.0)
    anc = len(ERA_ANCIENT_RE.findall(sample_text)) / n_kchars
    anc_rom = len(ANC_ROMANCE_SIGNAL_RE.findall(sample_text)) / n_kchars
    hist_sig = len(HISTORICAL_SIGNAL_RE.findall(sample_text)) / n_kchars
    mod = len(ERA_MODERN_RE.findall(sample_text)) / n_kchars
    mod_rom = len(MOD_ROMANCE_SIGNAL_RE.findall(sample_text)) / n_kchars
    dm_mod = len(DANMEI_MODERN_PROBE_RE.findall(sample_text)) / n_kchars
    myst = len(LEX_MYSTERY_RE.findall(sample_text)) / n_kchars
    xian = len(LEX_XIANXIA_RE.findall(sample_text)) / n_kchars
    wux = len(LEX_WUXIA_RE.findall(sample_text)) / n_kchars
    west = len(LEX_WESTERN_RE.findall(sample_text)) / n_kchars
    sci = len(LEX_SCIFI_RE.findall(sample_text)) / n_kchars
    game = len(LEX_GAME_RE.findall(sample_text)) / n_kchars
    mil = len(LEX_MILITARY_RE.findall(sample_text)) / n_kchars
    urb_sup = len(LEX_URBAN_SUPERNATURAL_RE.findall(sample_text)) / n_kchars

    # Strong modern romance / modern danmei detection
    if (
        mod >= 1.5
        and (mod_rom >= 1.05 or dm_mod >= 1.05)
        and max(xian, wux, west, mil, hist_sig) < 1.0
        and max(sci, game, myst, urb_sup) < 1.8
    ):
        return "modern_romance"

    # Strong domain lexicons + title signals
    if mil >= 3.0 or (re.search(r"(?:抗战|抗日|八路|远征军|谍战|特工|军统|特种|亮剑|潜伏|兵王|军工|战场|铁血|军旅|狙击|佣兵|团长|旅长|谍影|红警|海战|舰队)", title) and mil >= 0.85):
        return "military_spy"
    if (
        wux >= 2.8
        and xian < 1.5
        and west < 1.0
    ) or (
        re.search(r"(?:武侠|江湖|武林|少林|武当|剑客|刀客|锦衣卫|镖局|大侠|侠客|综武|神捕|六扇门|笑傲|射雕|倚天|天龙|神雕|明教|唐门)", title)
        and wux >= 0.95
        and xian < 1.9
    ):
        return "wuxia"
    if game >= 3.2 or (re.search(r"(?:网游|电竞|玩家|副本|联盟|王者|全息|地下城|游戏|赛区|夺冠|领主游戏)", title) and game >= 0.9):
        return "game_esports"
    if sci >= 3.4 or (re.search(r"(?:星际|末世|丧尸|废土|机甲|赛博|科幻|太空|星舰)", title) and sci >= 1.0):
        return "scifi"
    if west >= 3.4 or (re.search(r"(?:巫师|魔法|骑士|领主|巨龙|奥术|霍格沃茨|魔药|精灵|血族|亡灵)", title) and west >= 1.0):
        return "western_fantasy"
    if myst >= 2.8 or (re.search(r"(?:诡异|刑侦|法医|破案|怪谈|凶宅|盗墓|探案|推理|民俗|克苏鲁)", title) and myst >= 0.9):
        return "mystery_horror"
    if (
        mod >= 0.8
        and (urb_sup >= 1.65 or (xian >= 1.6 and mod >= 1.6))
    ) or (
        re.search(r"(?:灵气复苏|高武|异能|御兽|觉醒|超凡|全球武道|都市修仙|武道|气血|天师|风水|鉴宝|古武)", title)
        and (urb_sup >= 0.75 or xian >= 0.75)
    ):
        return "urban_supernatural"
    if xian >= 3.2 and xian >= west * 1.8 and mod < 0.9:
        return "xianxia"
    if re.search(r"(?:大明|大唐|大宋|大秦|三国|科举|魏晋|晚清|崇祯|贞观|大汉|朕|皇朝)", title) and xian < 1.2 and anc_rom < 1.5:
        return "historical"
    if anc >= 2.2 and mod < 0.6 and xian < 1.0 and west < 0.9:
        if anc_rom >= 1.1 and anc_rom >= hist_sig * 0.8:
            return "ancient_romance"
        if hist_sig >= 0.9 or g == "historical":
            return "historical"
        if wux >= 1.4:
            return "wuxia"
        return "ancient_romance" if g in ("ancient_romance", "modern_romance") else "historical"
    if mod >= 1.6 and anc < 1.0 and xian < 0.9 and west < 0.9:
        if mod_rom >= 0.85 or dm_mod >= 0.85:
            return "modern_romance"
        return "urban_supernatural" if urb_sup >= 1.2 else "urban"

    return g


# ---------------------------------------------------------------------------
# High-Throughput Keep-Alive HTTP Pool + Adaptive Circuit Breaker
# ---------------------------------------------------------------------------

_PROC_TLS = threading.local()
_PROC_HOST_SEMS: dict[str, threading.Semaphore] = {}
_PROC_SEM_LOCK = threading.Lock()
_PROC_MAX_PER_HOST = 36
_PROC_HOST_CONSEC_FAILS: Counter[str] = Counter()
_PROC_HOST_SUCCESSES: Counter[str] = Counter()
_PROC_HOST_COOLDOWN_UNTIL: dict[str, float] = {}


def _get_proc_session() -> requests.Session:
    sess = getattr(_PROC_TLS, "session", None)
    if sess is None:
        sess = requests.Session()
        sess.verify = False
        sess.headers.update(HEADERS)
        adapter = HTTPAdapter(pool_connections=32, pool_maxsize=32, max_retries=0)
        sess.mount(SCHEME_HTTP, adapter)
        sess.mount(SCHEME_HTTPS, adapter)
        _PROC_TLS.session = sess
    return sess


def _get_proc_host_sem(source_key: str) -> threading.Semaphore:
    sem = _PROC_HOST_SEMS.get(source_key)
    if sem is not None:
        return sem
    with _PROC_SEM_LOCK:
        if source_key not in _PROC_HOST_SEMS:
            _PROC_HOST_SEMS[source_key] = threading.Semaphore(_PROC_MAX_PER_HOST)
        return _PROC_HOST_SEMS[source_key]


def _raw_fast_http_request(
    source_key: str,
    url: str,
    method: str = "GET",
    body_bytes: bytes | None = None,
    extra_headers: dict[str, str] | None = None,
    timeout: float | tuple[float, float] = (2.0, 5.5),
    retries: int = 2,
) -> tuple[str, str]:
    cd_until = _PROC_HOST_COOLDOWN_UNTIL.get(source_key, 0.0)
    if cd_until and time.monotonic() < cd_until:
        raise RuntimeError(f"host_cooldown:{source_key}")
    clean_url = url.split("#", 1)[0]
    sem = _get_proc_host_sem(source_key)
    eff_timeout = (2.0, float(timeout)) if isinstance(timeout, (int, float)) else timeout
    last_exc: Exception | None = None
    for attempt in range(retries):
        with sem:
            sess = _get_proc_session()
            try:
                if method.upper() == "POST":
                    r = sess.post(clean_url, data=body_bytes, headers=extra_headers, timeout=eff_timeout)
                else:
                    r = sess.get(clean_url, headers=extra_headers, timeout=eff_timeout)
                if r.status_code in (429, 500, 502, 503, 504):
                    raise requests.HTTPError(f"HTTP {r.status_code}", response=r)
                r.raise_for_status()
                text = _decode_bytes(r.content)
                if len(text) < 900 and WAF_CHALLENGE_RE.search(text):
                    raise RuntimeError("waf_challenge")
                _PROC_HOST_CONSEC_FAILS[source_key] = 0
                _PROC_HOST_SUCCESSES[source_key] += 1
                return r.url, text
            except Exception as exc:
                last_exc = exc
                status_code = getattr(getattr(exc, "response", None), "status_code", 0)
                if status_code in (403, 404):
                    break
        if attempt + 1 < retries:
            time.sleep(0.08 * (attempt + 1) + random.uniform(0.0, 0.05))
    _PROC_HOST_CONSEC_FAILS[source_key] += 1
    trip_limit = 28 if _PROC_HOST_SUCCESSES[source_key] == 0 else 90
    if _PROC_HOST_CONSEC_FAILS[source_key] >= trip_limit:
        _PROC_HOST_CONSEC_FAILS[source_key] = 0
        _PROC_HOST_COOLDOWN_UNTIL[source_key] = time.monotonic() + 12.0
    assert last_exc is not None
    raise last_exc


def _raw_fast_http_fetch(
    source_key: str,
    url: str,
    timeout: float | tuple[float, float] = (2.0, 5.5),
    retries: int = 2,
) -> tuple[str, str]:
    return _raw_fast_http_request(source_key, url, method="GET", timeout=timeout, retries=retries)


def _install_proc_fast_http(max_per_host: int = 36) -> None:
    global _PROC_MAX_PER_HOST
    _PROC_MAX_PER_HOST = max(8, int(max_per_host))
    cb1._DEAD_SOURCES.clear()
    cb1._SOURCE_FAILS.clear()
    cb1._http_fetch = _raw_fast_http_fetch
    cb2._http_fetch = _raw_fast_http_fetch


# ---------------------------------------------------------------------------
# Fast Single-Pass Raw DOM Extraction (Multi-Page TOC + SoupStrainer Content)
# ---------------------------------------------------------------------------


def _extract_status_from_soup(soup: BeautifulSoup) -> str:
    for sel in STATUS_META_SELECTORS:
        el = soup.select_one(sel)
        if el and el.get("content"):
            return str(el["content"]).strip()
    head_txt = soup.get_text(" ", strip=True)[:2200]
    m = STATUS_TEXT_RE.search(head_txt)
    return m.group(1).strip() if m else ""


def _rewrite_xbotaodz_url_if_needed(url: str) -> str:
    live_base = DYNAMIC_BASES.get("xbotaodz_live", "")
    if not live_base:
        return url
    parsed = urllib.parse.urlsplit(url)
    live_parsed = urllib.parse.urlsplit(live_base)
    if parsed.netloc and live_parsed.netloc and parsed.netloc != live_parsed.netloc:
        return urllib.parse.urlunsplit(
            (live_parsed.scheme or parsed.scheme, live_parsed.netloc, parsed.path, parsed.query, parsed.fragment)
        )
    return url


def _search_legado_book_url(
    source_key: str,
    target_title: str,
    expected_author: str,
    aliases_cfg: dict[str, Any],
) -> tuple[str, str, str] | None:
    src_cfg = LEGADO_BY_KEY.get(source_key)
    if not src_cfg or not src_cfg.get("canSearch"):
        return None
    method, full_u, body_b, extra_h = parse_legado_url_spec(
        src_cfg["baseUrl"],
        src_cfg["searchUrl"],
        keyword=target_title,
    )
    final_u, html_text = _raw_fast_http_request(
        source_key,
        full_u,
        method=method,
        body_bytes=body_b,
        extra_headers=extra_h,
        timeout=(2.0, 4.8),
        retries=1,
    )
    norm_target = normalize_title(target_title)
    tkey_target = make_title_key(norm_target)
    rows = extract_book_list_by_rule(html_text, final_u, src_cfg["ruleSearch"])
    if not rows:
        soup = BeautifulSoup(html_text[:12000], "lxml")
        m_title = soup.select_one('meta[property="og:novel:book_name"]') or soup.select_one('meta[property="og:title"]')
        if m_title and m_title.get("content"):
            cand_nt = normalize_title(str(m_title["content"]))
            if cand_nt == norm_target or make_title_key(cand_nt) == tkey_target:
                m_auth = soup.select_one('meta[property="og:novel:author"]')
                ra = _clean_scraped_author(str(m_auth["content"])) if (m_auth and m_auth.get("content")) else ""
                st = _extract_status_from_soup(soup)
                return final_u, ra, st
        return None

    for row in rows[:12]:
        cand_nt = normalize_title(row.get("title", ""))
        if not cand_nt:
            continue
        if cand_nt != norm_target and make_title_key(cand_nt) != tkey_target:
            continue
        ra = _clean_scraped_author(row.get("author", ""))
        if expected_author and ra:
            ca_r = canonicalize_author(ra, aliases_cfg)
            if ca_r and ca_r != expected_author:
                continue
        return row["url"], ra, row.get("kind", "")
    return None


def _dedup_toc_in_order(items: list[tuple[str, str]]) -> list[tuple[str, str]]:
    seen_u: set[str] = set()
    out: list[tuple[str, str]] = []
    for t, u in items:
        if u not in seen_u:
            seen_u.add(u)
            out.append((t, u))
    return out


def _fetch_raw_toc_and_status(
    source_key: str,
    book_url: str,
) -> tuple[str, str, list[tuple[str, str]]]:
    if source_key in LEGADO_BY_KEY:
        src_cfg = LEGADO_BY_KEY[source_key]
        rt = src_cfg["ruleToc"]
        final_u, html_text = _raw_fast_http_fetch(source_key, book_url, timeout=(2.0, 5.5), retries=1)
        author, status, redirect_toc_u, toc, batch_pages, single_next = extract_toc_by_rule(
            html_text,
            final_u,
            rt,
            src_cfg.get("ruleBookInfo"),
        )
        if len(toc) < 60 and redirect_toc_u and redirect_toc_u != final_u:
            final_u2, html_toc = _raw_fast_http_fetch(source_key, redirect_toc_u, timeout=(2.0, 5.5), retries=1)
            a2, st2, _, toc2, bp2, sn2 = extract_toc_by_rule(html_toc, final_u2, rt, None)
            if len(toc2) >= len(toc) or bp2 or sn2:
                toc = toc2
                batch_pages = bp2
                single_next = sn2
                final_u = final_u2
                author = author or a2
                status = status or st2

        if batch_pages and len(toc) < 1650:
            def _fetch_toc_subpage(p_url: str) -> list[tuple[str, str]]:
                fu_p, h_p = _raw_fast_http_fetch(source_key, p_url, timeout=(2.0, 5.0), retries=1)
                sp = BeautifulSoup(h_p, "lxml")
                return extract_toc_items_only(sp, fu_p, rt)

            sub_results: dict[int, list[tuple[str, str]]] = {}
            with ThreadPoolExecutor(max_workers=min(14, len(batch_pages))) as t_pool:
                futs = {t_pool.submit(_fetch_toc_subpage, pu): idx for idx, pu in enumerate(batch_pages[:85])}
                for fut in as_completed(futs):
                    idx = futs[fut]
                    try:
                        sub_results[idx] = fut.result()
                    except Exception:
                        sub_results[idx] = []
            combined = list(toc)
            for idx in sorted(sub_results):
                combined.extend(sub_results[idx])
            toc = _dedup_toc_in_order(combined)
        elif single_next and len(toc) < 120:
            visited_toc: set[str] = {book_url, final_u}
            cur_next = single_next
            combined = list(toc)
            seen_ch_u: set[str] = {u for _, u in combined}
            for _ in range(85):
                if not cur_next or cur_next in visited_toc or len(combined) > 1680:
                    break
                visited_toc.add(cur_next)
                try:
                    fu_n, h_n = _raw_fast_http_fetch(source_key, cur_next, timeout=(2.0, 4.8), retries=1)
                except Exception:
                    break
                sp_n = BeautifulSoup(h_n, "lxml")
                page_items = extract_toc_items_only(sp_n, fu_n, rt)
                added = 0
                for t_i, u_i in page_items:
                    if u_i not in seen_ch_u:
                        seen_ch_u.add(u_i)
                        combined.append((t_i, u_i))
                        added += 1
                if added == 0:
                    break
                bp_n, sn_n = extract_next_toc_urls(sp_n, h_n, fu_n, rt)
                if bp_n:
                    for extra_u in bp_n:
                        if extra_u not in visited_toc:
                            cur_next = extra_u
                            break
                    else:
                        break
                else:
                    cur_next = sn_n
            toc = combined

        return _clean_scraped_author(author), status, toc

    target_url = _rewrite_xbotaodz_url_if_needed(book_url) if source_key == "xbotaodz" else book_url
    final_u, html_text = _raw_fast_http_fetch(source_key, target_url, timeout=(2.0, 5.5), retries=1)
    soup = BeautifulSoup(html_text, "lxml")
    status = _extract_status_from_soup(soup)
    author = ""

    for sel in (
        'meta[property="og:novel:author"]',
        'meta[property="og:author"]',
        'meta[property$="author"]',
    ):
        meta_a = soup.select_one(sel)
        if meta_a and meta_a.get("content"):
            author = str(meta_a["content"]).strip()
            break

    if source_key == "wxscs":
        links = soup.select("#all-chapter a")
    elif source_key == "sangshixs":
        links = soup.select("#booklist li a")
    elif source_key in ("kk169", "duwanjuan"):
        toc_a = soup.select_one("a.b_hot") or soup.find("a", string=re.compile(r"点击阅读|章节目录|查看目录"))
        if toc_a and toc_a.get("href"):
            toc_href = urllib.parse.urljoin(final_u, toc_a["href"])
            if toc_href != final_u:
                final_u, html_toc = _raw_fast_http_fetch(source_key, toc_href, timeout=(2.0, 5.5), retries=1)
                soup = BeautifulSoup(html_toc, "lxml")
        links = soup.select(".chapter a") or soup.select(".index li a")
    elif source_key == "xbotaodz":
        if not author:
            li0 = soup.select_one(".novelinfo-l li")
            if li0:
                author = re.sub(r"^作者[:：]\s*", "", li0.get_text(strip=True))
        links = soup.select(".fulldir ul li a")
    elif source_key == "luoxiadushu":
        if not author:
            for p_el in soup.select(".book-describe > p"):
                t_txt = p_el.get_text(strip=True)
                if "作者" in t_txt:
                    author = re.sub(r"^.*?作者[:：]\s*", "", t_txt)
                    break
        links = soup.select("#content-list ul li a")
    else:
        links = []

    toc = [
        (a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"]))
        for a in links
        if a.get("href") and not str(a["href"]).startswith("javascript:")
    ]
    return _clean_scraped_author(author), status, toc


def _fetch_raw_chapter(source_key: str, ch_url: str) -> str:
    if source_key in LEGADO_BY_KEY:
        src_cfg = LEGADO_BY_KEY[source_key]
        rc = src_cfg["ruleContent"]
        pages: list[str] = []
        cur_url = ch_url
        base_stem = ch_url.rsplit(".", 1)[0]
        visited: set[str] = set()
        for page_step in range(12):
            if cur_url in visited:
                break
            visited.add(cur_url)
            final_u, html_text = _raw_fast_http_fetch(source_key, cur_url)
            txt, nxt_u = extract_raw_chapter_by_rule(html_text, final_u, rc)
            if txt:
                pages.append(txt)
            if nxt_u and nxt_u != cur_url and nxt_u not in visited and (base_stem in nxt_u or "_" in nxt_u):
                cur_url = nxt_u
                continue
            if page_step == 0:
                m_tot = WXSCS_TOTALPAGE_RE.search(html_text)
                expected_total = max(1, min(12, int(m_tot.group(1)))) if m_tot else 1
                if expected_total > 1:
                    for p_idx in range(2, expected_total + 1):
                        sub_u = f"{base_stem}_{p_idx}.html"
                        if sub_u in visited:
                            continue
                        visited.add(sub_u)
                        fu_sub, h_sub = _raw_fast_http_fetch(source_key, sub_u)
                        t_sub, _ = extract_raw_chapter_by_rule(h_sub, fu_sub, rc)
                        if not t_sub:
                            return ""
                        pages.append(t_sub)
            break
        return "\n".join(pages).strip()

    if source_key == "sangshixs":
        _, html = _raw_fast_http_fetch("sangshixs", ch_url)
        soup = BeautifulSoup(html, "lxml", parse_only=_STRAINER_CONTENT)
        return extract_raw_dom_paragraphs(soup.select_one("#content"))

    if source_key in ("kk169", "duwanjuan"):
        _, html = _raw_fast_http_fetch(source_key, ch_url)
        soup = BeautifulSoup(html, "lxml", parse_only=_STRAINER_ACONTENT_ID)
        el = soup.select_one("#acontent")
        if el is None:
            soup2 = BeautifulSoup(html, "lxml", parse_only=_STRAINER_ACONTENT_CLS)
            el = soup2.select_one("div.acontent")
        return extract_raw_dom_paragraphs(el)

    if source_key == "luoxiadushu":
        _, html = _raw_fast_http_fetch("luoxiadushu", ch_url)
        soup = BeautifulSoup(html, "lxml", parse_only=_STRAINER_NR1)
        return extract_raw_dom_paragraphs(soup.select_one("#nr1"))

    if source_key == "xbotaodz":
        target_u = _rewrite_xbotaodz_url_if_needed(ch_url)
        _, html = _raw_fast_http_fetch("xbotaodz", target_u)
        soup = BeautifulSoup(html, "lxml", parse_only=_STRAINER_CHCONTENT)
        return extract_raw_dom_paragraphs(soup.select_one("#chaptercontent"))

    if source_key == "wxscs":
        final_u, html1 = _raw_fast_http_fetch("wxscs", ch_url)
        m_tot = WXSCS_TOTALPAGE_RE.search(html1)
        soup1 = BeautifulSoup(html1, "lxml", parse_only=_STRAINER_CONTBODY)
        txt1 = extract_raw_dom_paragraphs(soup1.select_one("#cont-body"))
        expected_total = max(1, min(12, int(m_tot.group(1)))) if m_tot else 1
        if expected_total <= 1:
            if "下一页" not in html1:
                return txt1
            soup_full = BeautifulSoup(html1, "lxml")
            base_stem = ch_url.rsplit(".", 1)[0]
            pages = [txt1] if txt1 else []
            cur_u = final_u
            visited = {ch_url, final_u}
            for _ in range(8):
                next_u = ""
                for a in soup_full.find_all("a"):
                    if "下一页" in a.get_text():
                        href = urllib.parse.urljoin(cur_u, a.get("href", ""))
                        if href not in visited and base_stem in href and "_" in href:
                            next_u = href
                            break
                if not next_u:
                    break
                visited.add(next_u)
                cur_u, h_nxt = _raw_fast_http_fetch("wxscs", next_u)
                soup_full = BeautifulSoup(h_nxt, "lxml")
                t_nxt = extract_raw_dom_paragraphs(soup_full.select_one("#cont-body"))
                if t_nxt:
                    pages.append(t_nxt)
            return "\n".join(pages).strip()

        base_stem = ch_url.rsplit(".", 1)[0]
        pages = [txt1] if txt1 else []
        for p_idx in range(2, expected_total + 1):
            sub_u = f"{base_stem}_{p_idx}.html"
            _, h_sub = _raw_fast_http_fetch("wxscs", sub_u)
            s_sub = BeautifulSoup(h_sub, "lxml", parse_only=_STRAINER_CONTBODY)
            t_sub = extract_raw_dom_paragraphs(s_sub.select_one("#cont-body"))
            if not t_sub:
                return ""
            pages.append(t_sub)
        return "\n".join(pages).strip()

    return ""


# ---------------------------------------------------------------------------
# Deep 200-Domain Parallel Health Probe + Non-MR Deep Catalog Expansion
# ---------------------------------------------------------------------------


def probe_and_deep_expand_200_sources(
    cache_dir: Path,
    force_reprobe: bool = False,
) -> tuple[list[str], list[dict[str, Any]]]:
    """Unlock all healthy domains out of 200 built-in sources & harvest 45k+ direct book URLs."""
    turbo_cache = cache_dir / "v10_turbo_200_pool.json"
    legacy_probe = cache_dir / "v10_live_200_hosts.json"

    if turbo_cache.is_file() and not force_reprobe:
        try:
            cached = json.loads(turbo_cache.read_text(encoding="utf-8"))
            h_keys = [k for k in cached.get("healthy_source_keys", []) if k in LEGADO_BY_KEY]
            e_rows = [
                r
                for r in cached.get("entries", [])
                if not _is_blocked_r18_or_broken_source(
                    f"{r.get('source','')} {r.get('url','')}", str(r.get("source") or "")
                )
            ]
            if len(h_keys) >= 20 and len(e_rows) >= 12000:
                print(
                    f"[v10-turbo-pool] loaded cached healthy_legado_domains={len(h_keys)} "
                    f"clean_direct_entries={len(e_rows)}",
                    flush=True,
                )
                return h_keys, e_rows
        except Exception:
            pass

    t0 = time.monotonic()
    print(
        f"[v10-turbo-probe] Step 1/2: probing all {len(LEGADO_SOURCES_LIST)} clean built-in domains "
        f"with 2-char keywords & explore feeds (160 threads)...",
        flush=True,
    )

    def _quick_probe_host(src: dict[str, Any]) -> tuple[str, bool, bool, float, list[dict[str, Any]]]:
        skey = src["sourceKey"]
        t_h0 = time.monotonic()
        seed_rows: list[dict[str, Any]] = []
        explore_ok = False
        search_ok = False

        if src.get("canExplore"):
            feeds = parse_explore_feeds(src, max_feeds=8)
            for feed_title, u_tmpl, is_cf in feeds[:2]:
                try:
                    m, full_u, body_b, extra_h = parse_legado_url_spec(src["baseUrl"], u_tmpl, page=1)
                    final_u, html_txt = _raw_fast_http_request(
                        skey, full_u, method=m, body_bytes=body_b, extra_headers=extra_h, timeout=(2.0, 3.8), retries=1
                    )
                    books = extract_book_list_by_rule(html_txt, final_u, src["ruleExplore"])
                    if not books and src["ruleSearch"] != src["ruleExplore"]:
                        books = extract_book_list_by_rule(html_txt, final_u, src["ruleSearch"])
                    if books:
                        explore_ok = True
                        fg = infer_genre("eastern_fantasy", feed_title)
                        for b in books:
                            seed_rows.append(
                                {
                                    "source": skey,
                                    "title": b["title"],
                                    "author": b.get("author", ""),
                                    "url": b["url"],
                                    "genre": infer_genre(fg, b["title"] + " " + b.get("kind", "")),
                                    "fromCompleteFeed": bool(is_cf or COMPLETE_STATUS_RE.search(b.get("kind", ""))),
                                }
                            )
                        break
                except Exception:
                    pass

        if src.get("canSearch"):
            for kw in ("修仙", "星际"):
                try:
                    m, full_u, body_b, extra_h = parse_legado_url_spec(
                        src["baseUrl"], src["searchUrl"], keyword=kw
                    )
                    final_u, html_txt = _raw_fast_http_request(
                        skey, full_u, method=m, body_bytes=body_b, extra_headers=extra_h, timeout=(2.0, 3.8), retries=1
                    )
                    rows = extract_book_list_by_rule(html_txt, final_u, src["ruleSearch"])
                    if rows and any(r.get("url") and r.get("title") for r in rows):
                        search_ok = True
                        for b in rows:
                            seed_rows.append(
                                {
                                    "source": skey,
                                    "title": b["title"],
                                    "author": b.get("author", ""),
                                    "url": b["url"],
                                    "genre": infer_genre("eastern_fantasy", b["title"] + " " + b.get("kind", "")),
                                    "fromCompleteFeed": bool(COMPLETE_STATUS_RE.search(b.get("kind", ""))),
                                }
                            )
                        break
                except Exception:
                    pass

        return skey, search_ok, explore_ok, round(time.monotonic() - t_h0, 2), seed_rows

    healthy_search_keys: list[tuple[float, str]] = []
    healthy_explore_keys: list[str] = []
    all_entries: list[dict[str, Any]] = []

    if legacy_probe.is_file():
        try:
            old_p = json.loads(legacy_probe.read_text(encoding="utf-8"))
            all_entries.extend(old_p.get("explore_entries", []))
        except Exception:
            pass

    probe_pool = ThreadPoolExecutor(max_workers=160)
    try:
        pending = {probe_pool.submit(_quick_probe_host, src): src["sourceKey"] for src in LEGADO_SOURCES_LIST}
        deadline_p1 = time.monotonic() + 18.0
        while pending and time.monotonic() < deadline_p1:
            done, _ = wait(pending.keys(), timeout=1.5, return_when=FIRST_COMPLETED)
            for fut in done:
                pending.pop(fut, None)
                try:
                    skey, s_ok, e_ok, rtt, srows = fut.result()
                    if srows:
                        all_entries.extend(srows)
                    if e_ok:
                        healthy_explore_keys.append(skey)
                    if s_ok:
                        healthy_search_keys.append((rtt, skey))
                except Exception:
                    pass
    finally:
        probe_pool.shutdown(wait=False, cancel_futures=True)

    healthy_search_keys.sort(key=lambda x: x[0])
    search_set = {k for _, k in healthy_search_keys}
    ordered_healthy: list[str] = [k for _, k in healthy_search_keys] + [
        k for k in healthy_explore_keys if k not in search_set
    ]
    print(
        f"[v10-turbo-probe] Step 1 done in {time.monotonic()-t0:.1f}s: "
        f"healthy_legado_domains={len(ordered_healthy)} (search_ok={len(healthy_search_keys)}, "
        f"explore_ok={len(healthy_explore_keys)}). Launching Step 2 deep expansion...",
        flush=True,
    )

    t_s2 = time.monotonic()

    def _deep_harvest_explore_feed(skey: str, feed_title: str, u_tmpl: str, is_cf: bool) -> list[dict[str, Any]]:
        src = LEGADO_BY_KEY[skey]
        max_pages = 60 if is_cf else 16
        fg = infer_genre("eastern_fantasy", feed_title)
        out: list[dict[str, Any]] = []
        seen_u: set[str] = set()
        t_f0 = time.monotonic()
        for p_no in range(1, max_pages + 1):
            if time.monotonic() < _PROC_HOST_COOLDOWN_UNTIL.get(skey, 0.0) or (time.monotonic() - t_f0) > 28.0:
                break
            try:
                m, full_u, body_b, extra_h = parse_legado_url_spec(src["baseUrl"], u_tmpl, page=p_no)
                final_u, html_txt = _raw_fast_http_request(
                    skey, full_u, method=m, body_bytes=body_b, extra_headers=extra_h, timeout=(2.0, 4.0), retries=1
                )
                books = extract_book_list_by_rule(html_txt, final_u, src["ruleExplore"])
                if not books and src["ruleSearch"] != src["ruleExplore"]:
                    books = extract_book_list_by_rule(html_txt, final_u, src["ruleSearch"])
                if not books:
                    break
                added_page = 0
                for b in books:
                    bu = b.get("url", "")
                    if not bu or bu in seen_u:
                        continue
                    seen_u.add(bu)
                    added_page += 1
                    out.append(
                        {
                            "source": skey,
                            "title": b["title"],
                            "author": b.get("author", ""),
                            "url": bu,
                            "genre": infer_genre(fg, b["title"] + " " + b.get("kind", "")),
                            "fromCompleteFeed": bool(is_cf or COMPLETE_STATUS_RE.search(b.get("kind", ""))),
                        }
                    )
                if added_page == 0:
                    break
            except Exception:
                break
        return out

    def _fanout_search_kw(skey: str, kw: str, default_g: str) -> list[dict[str, Any]]:
        if time.monotonic() < _PROC_HOST_COOLDOWN_UNTIL.get(skey, 0.0):
            return []
        src = LEGADO_BY_KEY[skey]
        try:
            m, full_u, body_b, extra_h = parse_legado_url_spec(src["baseUrl"], src["searchUrl"], keyword=kw)
            final_u, html_txt = _raw_fast_http_request(
                skey, full_u, method=m, body_bytes=body_b, extra_headers=extra_h, timeout=(2.0, 4.2), retries=1
            )
            rows = extract_book_list_by_rule(html_txt, final_u, src["ruleSearch"])
            is_cf_kw = kw in ("完本", "全本")
            return [
                {
                    "source": skey,
                    "title": b["title"],
                    "author": b.get("author", ""),
                    "url": b["url"],
                    "genre": infer_genre(default_g, b["title"] + " " + b.get("kind", "")),
                    "fromCompleteFeed": bool(is_cf_kw or COMPLETE_STATUS_RE.search(b.get("kind", ""))),
                }
                for b in rows
                if b.get("url") and b.get("title")
            ]
        except Exception:
            return []

    def _bespoke_listing_fetch(src_k: str, def_g: str, l_url: str) -> list[dict[str, Any]]:
        try:
            use_u = _rewrite_xbotaodz_url_if_needed(l_url) if src_k == "xbotaodz" else l_url
            rows = _parse_listing_page(src_k, def_g, use_u)
            is_cf = any(tok in use_u for tok in ("fulltop", "quanben", "/over"))
            for r in rows:
                if is_cf:
                    r["fromCompleteFeed"] = True
            return rows
        except Exception:
            return []

    exp_pool = ThreadPoolExecutor(max_workers=120)
    try:
        futs: list[Any] = []
        for skey in healthy_explore_keys:
            src = LEGADO_BY_KEY[skey]
            for f_title, u_tmpl, is_cf in parse_explore_feeds(src, max_feeds=22):
                futs.append(exp_pool.submit(_deep_harvest_explore_feed, skey, f_title, u_tmpl, is_cf))

        for _rtt, skey in healthy_search_keys:
            for kw, def_g in SEARCH_FANOUT_KEYWORDS:
                futs.append(exp_pool.submit(_fanout_search_kw, skey, kw, def_g))

        for src_k, def_g, l_url in _build_listing_tasks_v2(pages_per_cat=95):
            if src_k != "2kk":
                futs.append(exp_pool.submit(_bespoke_listing_fetch, src_k, def_g, l_url))

        deadline_p2 = time.monotonic() + 45.0
        rem_set = set(futs)
        while rem_set and time.monotonic() < deadline_p2:
            done_s, rem_set = wait(rem_set, timeout=2.0, return_when=FIRST_COMPLETED)
            for fut in done_s:
                try:
                    rows = fut.result()
                    if rows:
                        all_entries.extend(rows)
                except Exception:
                    pass
    finally:
        exp_pool.shutdown(wait=False, cancel_futures=True)

    deduped_entries: list[dict[str, Any]] = []
    seen_su: set[tuple[str, str]] = set()
    for row in all_entries:
        src = str(row.get("source") or "")
        url = str(row.get("url") or "").split("#", 1)[0]
        if not src or not url or src == "2kk":
            continue
        if _is_blocked_r18_or_broken_source(f"{src} {url}", src):
            continue
        if (src, url) in seen_su:
            continue
        seen_su.add((src, url))
        rc = dict(row)
        rc["url"] = url
        deduped_entries.append(rc)

    _write_json_atomic(
        turbo_cache,
        {
            "built_at": datetime.now(timezone.utc).isoformat(),
            "healthy_source_keys": ordered_healthy,
            "entry_count": len(deduped_entries),
            "entries": deduped_entries,
        },
    )
    print(
        f"[v10-turbo-pool] Step 2 deep expansion finished in {time.monotonic()-t_s2:.1f}s: "
        f"unique_direct_entries={len(deduped_entries)} across {len(ordered_healthy) + len(BESPOKE_SOURCES)} domains!",
        flush=True,
    )
    return ordered_healthy, deduped_entries


def expand_non_mr_deep_catalog(
    cache_dir: Path,
    healthy_legado_keys: list[str],
    force_refresh: bool = False,
) -> list[dict[str, Any]]:
    """v6 Deep 12-genre non-MR catalog across verified clean high-yield domains + bespoke wxscs search fanout."""
    exp_cache = cache_dir / "v10_non_mr_deep_expansion.json"
    seed_prev: list[dict[str, Any]] = []
    has_rich_seed = False
    if exp_cache.is_file() and not force_refresh:
        try:
            data = json.loads(exp_cache.read_text(encoding="utf-8"))
            entries = data.get("entries", [])
            if data.get("schema_version") == 10 and len(entries) >= 99500:
                print(
                    f"[v10-non-mr-catalog] loaded v10 cached non-MR deep expansion entries={len(entries)}",
                    flush=True,
                )
                return entries
            seed_prev = list(entries)
            has_rich_seed = data.get("schema_version") in (3, 4, 5, 6, 7, 8, 9) and len(seed_prev) >= 50000
        except Exception:
            pass

    t0 = time.monotonic()
    listing_tasks: list[tuple[str, str, str, bool]] = []

    # 1. Fixed wxscs.com pagination (`/nav/{slug}_{p}.html`, NOT `_p{p}.html`!): unlocks 18,000+ 100%-complete books!
    wx_deep_cats = [
        ("lishi", "historical", 2, 650, False),
        ("dushi", "urban", 2, 750, False),
        ("xianxia", "xianxia", 2, 850, False),
        ("xuanhuan", "eastern_fantasy", 2, 950, False),
        ("kehuan", "scifi", 2, 650, False),
        ("kongbu", "mystery_horror", 2, 500, False),
        ("erciyuan", "western_fantasy", 2, 500, False),
    ]

    def _walk_wxscs_category(slug: str, def_g: str, start_p: int, end_p: int) -> list[dict[str, Any]]:
        out_cat: list[dict[str, Any]] = []
        consec_empty = 0
        t_c0 = time.monotonic()
        for p_no in range(start_p, end_p + 1):
            if (time.monotonic() - t_c0) > 85.0 or consec_empty >= 3:
                break
            u = f"https://www.wxscs.com/nav/{slug}.html" if p_no == 1 else f"https://www.wxscs.com/nav/{slug}_{p_no}.html"
            try:
                rows = _parse_listing_page("wxscs", def_g, u)
            except Exception:
                consec_empty += 1
                continue
            if not rows:
                consec_empty += 1
                continue
            consec_empty = 0
            for r in rows:
                r["fromCompleteFeed"] = True
            out_cat.extend(rows)
        return out_cat

    if not has_rich_seed:
        # 2. sangshixs.com deep non-MR pages
        ss_deep_cats = [
            ("lingyi", "mystery_horror", 80),
            ("wangyou", "game_esports", 60),
            ("xuanhuan", "eastern_fantasy", 80),
            ("chuanyue", "ancient_romance", 40),
            ("lishi", "historical", 40),
        ]
        for slug, genre, max_p in ss_deep_cats:
            for p in range(1, max_p + 1):
                u = f"https://www.sangshixs.com/{slug}/" if p == 1 else f"https://www.sangshixs.com/{slug}/index_{p}.html"
                listing_tasks.append(("sangshixs", genre, u, False))

        # 3. kk169.la deep non-MR categories
        kk_sorts = [
            (5, "mystery_horror"),
            (6, "game_esports"),
            (10, "urban_supernatural"),
            (2, "xianxia"),
            (7, "scifi"),
            (1, "eastern_fantasy"),
        ]
        for sid, genre in kk_sorts:
            for p in range(1, 75):
                listing_tasks.append(("kk169", genre, f"http://www.kk169.la/book/sort{sid}/0/{p}.html", False))
            for p in range(1, 25):
                listing_tasks.append(("kk169", genre, f"http://www.kk169.la/book/topallvisit/{sid}/{p}.html", False))

    def _fetch_bespoke_page(src_k: str, def_g: str, l_url: str, anc_only: bool) -> list[dict[str, Any]]:
        try:
            use_u = _rewrite_xbotaodz_url_if_needed(l_url) if src_k == "xbotaodz" else l_url
            rows = _parse_listing_page(src_k, def_g, use_u)
            if src_k == "wxscs":
                for r in rows:
                    r["fromCompleteFeed"] = True
            if anc_only:
                out_anc: list[dict[str, Any]] = []
                for r in rows:
                    t = str(r.get("title") or "")
                    if ANCIENT_ROMANCE_TITLE_ALLOW_RE.search(t) and not FEMALE_MR_DANMEI_TITLE_REJECT_RE.search(t):
                        rc = dict(r)
                        rc["genre"] = "ancient_romance"
                        out_anc.append(rc)
                return out_anc
            return rows
        except Exception:
            return []

    def _fanout_kw(skey: str, kw: str, def_g: str) -> list[dict[str, Any]]:
        src = LEGADO_BY_KEY.get(skey)
        if not src or not src.get("canSearch"):
            return []
        if time.monotonic() < _PROC_HOST_COOLDOWN_UNTIL.get(skey, 0.0):
            return []
        try:
            m, full_u, body_b, extra_h = parse_legado_url_spec(src["baseUrl"], src["searchUrl"], keyword=kw)
            final_u, html_txt = _raw_fast_http_request(
                skey, full_u, method=m, body_bytes=body_b, extra_headers=extra_h, timeout=(2.0, 4.5), retries=1
            )
            rows = extract_book_list_by_rule(html_txt, final_u, src["ruleSearch"])
            out_src = "wxscs" if skey in ("lg_90_www_wxscs_com", "lg_91_www_wxscs_com") else skey
            return [
                {
                    "source": out_src,
                    "title": b["title"],
                    "author": b.get("author", ""),
                    "url": b["url"],
                    "genre": def_g if def_g in ("military_spy", "wuxia", "ancient_romance", "mystery_horror", "xianxia", "scifi", "western_fantasy", "game_esports", "urban_supernatural", "historical") else infer_genre(def_g, b["title"] + " " + b.get("kind", "")),
                    "fromCompleteFeed": bool(COMPLETE_STATUS_RE.search(b.get("kind", ""))),
                }
                for b in rows
                if b.get("url") and b.get("title")
            ]
        except Exception:
            return []

    def _harvest_legado_non_mr_explore(skey: str, feed_title: str, u_tmpl: str, is_cf: bool) -> list[dict[str, Any]]:
        if FEMALE_MR_DANMEI_TITLE_REJECT_RE.search(feed_title) or "言情" in feed_title or "纯爱" in feed_title or "外国" in feed_title:
            return []
        src = LEGADO_BY_KEY[skey]
        fg = infer_genre("eastern_fantasy", feed_title)
        out: list[dict[str, Any]] = []
        seen_u: set[str] = set()
        t_f0 = time.monotonic()
        max_p = 260 if skey in ("lg_96_www_shenhuazhihou_com", "lg_35_www_aixiashu_info", "lg_74_www_ybswa_com") else 110
        for p_no in range(1, max_p + 1):
            if time.monotonic() - t_f0 > 65.0:
                break
            try:
                m, full_u, body_b, extra_h = parse_legado_url_spec(src["baseUrl"], u_tmpl, page=p_no)
                final_u, html_txt = _raw_fast_http_request(
                    skey, full_u, method=m, body_bytes=body_b, extra_headers=extra_h, timeout=(2.0, 4.2), retries=1
                )
                books = extract_book_list_by_rule(html_txt, final_u, src["ruleExplore"])
                if not books and src["ruleSearch"] != src["ruleExplore"]:
                    books = extract_book_list_by_rule(html_txt, final_u, src["ruleSearch"])
                if not books:
                    break
                added = 0
                for b in books:
                    bu = b.get("url", "")
                    if not bu or bu in seen_u:
                        continue
                    seen_u.add(bu)
                    added += 1
                    out.append(
                        {
                            "source": skey,
                            "title": b["title"],
                            "author": b.get("author", ""),
                            "url": bu,
                            "genre": infer_genre(fg, b["title"] + " " + b.get("kind", "")),
                            "fromCompleteFeed": bool(is_cf or COMPLETE_STATUS_RE.search(b.get("kind", ""))),
                        }
                    )
                if added == 0:
                    break
            except Exception:
                break
        return out

    # Strictly focus search & explore on proven fast clean domains (0 dead-host threadpool starvation!)
    prio_search_hosts = [
        k for k in (
            "lg_96_www_shenhuazhihou_com",
            "lg_90_www_wxscs_com",
            "lg_74_www_ybswa_com",
            "lg_146_23_225_143_232",
            "lg_35_www_aixiashu_info",
            "lg_87_www_sangshixs_com",
            "lg_3_www_cxzz958_com",
            "lg_2_www_cxzz_com",
            "lg_54_www_cxbz958_info",
            "lg_83_www_4xiaoshuo_info",
            "lg_63_www_booksky_cc",
        )
        if k in LEGADO_BY_KEY and LEGADO_BY_KEY[k].get("canSearch")
    ]
    prio_explore_hosts = [
        k for k in PROVEN_HIGH_YIELD_HOSTS
        if k in LEGADO_BY_KEY and LEGADO_BY_KEY[k].get("canExplore") and k != "lg_91_www_wxscs_com"
    ]

    print(
        f"[v10-non-mr-catalog] v6 expanding targeted military/wuxia/supernatural search fanout across wxscs & clean hosts (has_rich_seed={has_rich_seed})...",
        flush=True,
    )
    harvested: list[dict[str, Any]] = list(seed_prev)

    extra_shortfall_kws: list[tuple[str, str]] = [
        ("特种兵", "military_spy"), ("特战", "military_spy"), ("兵魂", "military_spy"),
        ("抗联", "military_spy"), ("志愿军", "military_spy"), ("谍海", "military_spy"),
        ("锄奸", "military_spy"), ("狙神", "military_spy"), ("炮神", "military_spy"),
        ("军阀", "military_spy"), ("大帅", "military_spy"), ("特遣", "military_spy"),
        ("侦察兵", "military_spy"), ("游击", "military_spy"), ("战区", "military_spy"),
        ("雇佣兵", "military_spy"), ("谍网", "military_spy"), ("远征", "military_spy"),
        ("神雕", "wuxia"), ("华山", "wuxia"), ("丐帮", "wuxia"),
        ("刀皇", "wuxia"), ("剑神", "wuxia"), ("镖师", "wuxia"),
        ("捕快", "wuxia"), ("宗师", "wuxia"), ("古龙", "wuxia"),
        ("金庸", "wuxia"), ("峨眉", "wuxia"), ("昆仑", "wuxia"),
        ("魔教", "wuxia"), ("剑道", "wuxia"), ("刀法", "wuxia"),
        ("掌门", "wuxia"), ("侠影", "wuxia"), ("武圣", "wuxia"), ("刀神", "wuxia"), ("陆小凤", "wuxia"), ("楚留香", "wuxia"), ("大唐双龙", "wuxia"),
        ("军队", "military_spy"), ("将星", "military_spy"), ("铁军", "military_spy"), ("老兵", "military_spy"), ("军长", "military_spy"),
        ("师长", "military_spy"), ("营长", "military_spy"), ("连长", "military_spy"), ("特务", "military_spy"), ("地下党", "military_spy"),
        ("情报", "military_spy"), ("淞沪", "military_spy"), ("虎贲", "military_spy"), ("血战", "military_spy"), ("战列舰", "military_spy"),
        ("航母", "military_spy"), ("潜艇", "military_spy"), ("空战", "military_spy"), ("装甲", "military_spy"), ("北洋", "military_spy"),
        ("武馆", "urban_supernatural"), ("气血值", "urban_supernatural"), ("武考", "urban_supernatural"),
        ("兽潮", "urban_supernatural"), ("觉醒者", "urban_supernatural"), ("镇魔", "urban_supernatural"),
        ("星空武道", "urban_supernatural"), ("武科大学", "urban_supernatural"), ("全球觉醒", "urban_supernatural"), ("超能", "urban_supernatural"),
        # Stage A5 deep military_spy / wuxia / urban_supernatural keyword fanout
        ("二战", "military_spy"), ("抗美", "military_spy"), ("民国", "military_spy"), ("中统", "military_spy"),
        ("暗杀", "military_spy"), ("特战队", "military_spy"), ("兵团", "military_spy"), ("战狼", "military_spy"),
        ("红军", "military_spy"), ("新四军", "military_spy"), ("国军", "military_spy"), ("鬼子", "military_spy"),
        ("雪豹", "military_spy"), ("军魂", "military_spy"), ("飞行员", "military_spy"), ("海军", "military_spy"),
        ("陆军", "military_spy"), ("炮兵", "military_spy"), ("装甲师", "military_spy"), ("战舰", "military_spy"),
        ("军校", "military_spy"), ("兵工厂", "military_spy"), ("卧底", "military_spy"), ("密谍", "military_spy"),
        ("突击队", "military_spy"), ("利剑", "military_spy"), ("特种部队", "military_spy"), ("军医", "military_spy"),
        ("剑气", "wuxia"), ("刀意", "wuxia"), ("青衫", "wuxia"), ("少林寺", "wuxia"), ("武当山", "wuxia"),
        ("全真", "wuxia"), ("古墓", "wuxia"), ("移花宫", "wuxia"), ("东厂", "wuxia"), ("锦衣", "wuxia"),
        ("内功", "wuxia"), ("轻功", "wuxia"), ("秘籍", "wuxia"), ("绝学", "wuxia"), ("侠客行", "wuxia"),
        ("天涯明月", "wuxia"), ("碧血剑", "wuxia"), ("连城诀", "wuxia"), ("鹿鼎记", "wuxia"), ("武林盟主", "wuxia"),
        ("灵气", "urban_supernatural"), ("异能者", "urban_supernatural"), ("超能力", "urban_supernatural"),
        ("高武世界", "urban_supernatural"), ("武道宗师", "urban_supernatural"), ("武者", "urban_supernatural"),
        ("异界入侵", "urban_supernatural"), ("万族", "urban_supernatural"), ("序列", "urban_supernatural"),
        ("都市修真", "urban_supernatural"), ("都市异能", "urban_supernatural"), ("神医", "urban_supernatural"),
        ("透视", "urban_supernatural"), ("赌石", "urban_supernatural"), ("战神归来", "urban_supernatural"),
    ]
    stage_a6_fresh_kws: list[tuple[str, str]] = [
        ("烽火", "military_spy"), ("司令", "military_spy"), ("将军", "military_spy"), ("元帅", "military_spy"),
        ("少帅", "military_spy"), ("政委", "military_spy"), ("参谋", "military_spy"), ("军需", "military_spy"),
        ("炊事班", "military_spy"), ("边防", "military_spy"), ("伞兵", "military_spy"), ("王牌", "military_spy"),
        ("狙击手", "military_spy"), ("特种作战", "military_spy"), ("狼牙", "military_spy"), ("士兵", "military_spy"),
        ("军营", "military_spy"), ("新兵", "military_spy"), ("连队", "military_spy"),
        ("排长", "military_spy"), ("班长", "military_spy"), ("大兵", "military_spy"), ("卫国", "military_spy"),
        ("太平洋", "military_spy"), ("诺曼底", "military_spy"), ("铁十字", "military_spy"),
        ("苏联", "military_spy"), ("红警", "military_spy"), ("黄埔", "military_spy"),
        ("北伐", "military_spy"), ("川军", "military_spy"), ("桂军", "military_spy"), ("西北军", "military_spy"),
        ("东北军", "military_spy"), ("缅甸", "military_spy"), ("谍报", "military_spy"),
        ("特科", "military_spy"), ("行动处", "military_spy"), ("76号", "military_spy"), ("暗战", "military_spy"),
        ("伪装", "military_spy"), ("风声", "military_spy"), ("潜龙", "military_spy"), ("孤鹰", "military_spy"),
        ("苍狼", "military_spy"), ("猎鹰", "military_spy"), ("战神", "military_spy"), ("狂兵", "military_spy"),
        ("特卫", "military_spy"), ("保镖", "military_spy"), ("刑警", "military_spy"), ("重案", "military_spy"),
        ("剑圣", "wuxia"), ("剑魔", "wuxia"), ("剑宗", "wuxia"), ("气宗", "wuxia"),
        ("令狐", "wuxia"), ("东方不败", "wuxia"), ("风清扬", "wuxia"), ("张三丰", "wuxia"), ("郭靖", "wuxia"),
        ("杨过", "wuxia"), ("乔峰", "wuxia"), ("张无忌", "wuxia"), ("小李飞刀", "wuxia"), ("李寻欢", "wuxia"),
        ("西门吹雪", "wuxia"), ("叶孤城", "wuxia"), ("傅红雪", "wuxia"), ("绝代双骄", "wuxia"), ("天下第一", "wuxia"),
        ("护龙山庄", "wuxia"), ("西厂", "wuxia"), ("绣春刀", "wuxia"),
        ("飞刀", "wuxia"), ("暗器", "wuxia"), ("客栈", "wuxia"), ("山庄", "wuxia"), ("镖行", "wuxia"),
        ("游侠", "wuxia"), ("盲侠", "wuxia"), ("女侠", "wuxia"), ("少侠", "wuxia"), ("掌门人", "wuxia"),
        ("武道馆", "wuxia"), ("国术", "wuxia"), ("太极", "wuxia"), ("八极", "wuxia"), ("咏春", "wuxia"),
        ("形意", "wuxia"), ("洪拳", "wuxia"), ("武林外传", "wuxia"), ("风云", "wuxia"), ("大宋武侠", "wuxia"),
        ("修真高手", "urban_supernatural"), ("都市仙尊", "urban_supernatural"), ("仙帝归来", "urban_supernatural"),
        ("古仙医", "urban_supernatural"), ("绝品神医", "urban_supernatural"), ("妙手", "urban_supernatural"),
        ("风水师", "urban_supernatural"), ("相师", "urban_supernatural"), ("算命", "urban_supernatural"),
        ("茅山", "urban_supernatural"), ("龙虎山", "urban_supernatural"), ("天眼", "urban_supernatural"),
        ("黄金瞳", "urban_supernatural"), ("捡漏", "urban_supernatural"), ("古玩", "urban_supernatural"),
        ("御兽师", "urban_supernatural"), ("宠兽", "urban_supernatural"),
        ("高武纪元", "urban_supernatural"), ("星空武者", "urban_supernatural"),
        ("神级选择", "urban_supernatural"), ("签到", "urban_supernatural"), ("超凡都市", "urban_supernatural"),
    ]
    extra_shortfall_kws.extend(stage_a6_fresh_kws)

    stage_a7_fresh_kws: list[tuple[str, str]] = [
        ("步兵", "military_spy"), ("骑兵", "military_spy"), ("空军", "military_spy"), ("军区", "military_spy"),
        ("警卫", "military_spy"), ("戍边", "military_spy"), ("铁道", "military_spy"), ("长津湖", "military_spy"),
        ("上甘岭", "military_spy"), ("铁血军魂", "military_spy"), ("军统局", "military_spy"), ("保密局", "military_spy"),
        ("特派员", "military_spy"), ("交通员", "military_spy"), ("电台", "military_spy"), ("密码", "military_spy"),
        ("潜伏者", "military_spy"), ("谍战之", "military_spy"), ("抗战之", "military_spy"), ("抗日之", "military_spy"),
        ("特种兵之", "military_spy"), ("亮剑之", "military_spy"), ("从亮剑", "military_spy"), ("从士兵", "military_spy"),
        ("我是特种兵", "military_spy"), ("火蓝刀锋", "military_spy"), ("士兵突击", "military_spy"), ("我的团长", "military_spy"),
        ("伪装者", "military_spy"), ("军工帝国", "military_spy"), ("大国军工", "military_spy"), ("最强兵王", "military_spy"),
        ("护国战神", "military_spy"), ("龙魂兵王", "military_spy"), ("铁血抗战", "military_spy"), ("抗日悍将", "military_spy"),
        ("独立团", "military_spy"), ("新一团", "military_spy"), ("晋西北", "military_spy"), ("太行山", "military_spy"),
        ("敌后", "military_spy"), ("锄奸队", "military_spy"), ("武工队", "military_spy"), ("远征缅甸", "military_spy"),
        ("铁血兵魂", "military_spy"), ("军门", "military_spy"), ("将门", "military_spy"), ("统帅", "military_spy"),
        ("总司令", "military_spy"), ("参谋长", "military_spy"), ("特种教官", "military_spy"), ("王牌特工", "military_spy"),
        ("华山派", "wuxia"), ("捕头", "wuxia"), ("六扇门之", "wuxia"), ("综武之", "wuxia"),
        ("武侠之", "wuxia"), ("人在江湖", "wuxia"), ("剑出华山", "wuxia"), ("笑傲江湖", "wuxia"),
        ("神雕侠侣", "wuxia"), ("倚天屠龙", "wuxia"), ("天龙八部", "wuxia"), ("射雕英雄", "wuxia"),
        ("陆小凤传奇", "wuxia"), ("楚留香传奇", "wuxia"), ("大明锦衣卫", "wuxia"), ("天下第一镖", "wuxia"),
        ("刀剑笑", "wuxia"), ("江湖客", "wuxia"), ("少年游", "wuxia"), ("武林神话", "wuxia"),
    ]

    def _search_wxscs_bespoke(kw: str, def_g: str) -> list[dict[str, Any]]:
        out_w: list[dict[str, Any]] = []
        seen_local: set[str] = set()
        for pno in range(1, 9):
            u = f"https://www.wxscs.com/plus/search.php?q={urllib.parse.quote(kw)}" + (f"&PageNo={pno}" if pno > 1 else "")
            try:
                final_u, html_txt = _raw_fast_http_fetch("wxscs", u, timeout=(2.0, 5.0), retries=1)
                sp = BeautifulSoup(html_txt, "lxml")
                added_p = 0
                for tr in sp.select("tbody tr"):
                    tds = tr.find_all("td")
                    if len(tds) < 2:
                        continue
                    a = tds[0].find("a")
                    if not a or not a.get("href"):
                        continue
                    t_raw = re.sub(r"[《》]", "", a.get_text(strip=True)).strip()
                    bu = urllib.parse.urljoin(final_u, a["href"])
                    if not t_raw or bu in seen_local:
                        continue
                    seen_local.add(bu)
                    added_p += 1
                    out_w.append(
                        {
                            "source": "wxscs",
                            "title": t_raw,
                            "author": tds[1].get_text(strip=True),
                            "url": bu,
                            "genre": def_g,
                            "fromCompleteFeed": True,
                        }
                    )
                if added_p == 0:
                    break
            except Exception:
                break
        return out_w

    sf_pool = ThreadPoolExecutor(max_workers=72)
    try:
        sf_futs: list[Any] = []
        for p_start in range(2, 427, 25):
            sf_futs.append(sf_pool.submit(_walk_wxscs_category, "lishi", "historical", p_start, min(426, p_start + 24)))
        for p_start in range(2, 302, 25):
            sf_futs.append(sf_pool.submit(_walk_wxscs_category, "xianxia", "xianxia", p_start, min(301, p_start + 24)))
        for kw, def_g in [x for x in SEARCH_FANOUT_KEYWORDS if x[1] in ("military_spy", "wuxia")] + [x for x in extra_shortfall_kws if x[1] in ("military_spy", "wuxia") and x not in stage_a6_fresh_kws] + stage_a7_fresh_kws:
            sf_futs.append(sf_pool.submit(_search_wxscs_bespoke, kw, def_g))
        for kw, def_g in stage_a7_fresh_kws:
            for skey in (
                "lg_96_www_shenhuazhihou_com",
                "lg_146_23_225_143_232",
                "lg_35_www_aixiashu_info",
                "lg_110_m_yuzhaiwude_com",
                "lg_87_www_sangshixs_com",
            ):
                if skey in LEGADO_BY_KEY:
                    sf_futs.append(sf_pool.submit(_fanout_kw, skey, kw, def_g))
        deadline_sf = time.monotonic() + 75.0
        rem_sf = set(sf_futs)
        while rem_sf and time.monotonic() < deadline_sf:
            done_sf, rem_sf = wait(rem_sf, timeout=2.0, return_when=FIRST_COMPLETED)
            for fut in done_sf:
                try:
                    rows = fut.result()
                    if rows:
                        harvested.extend(rows)
                except Exception:
                    pass
    finally:
        sf_pool.shutdown(wait=False, cancel_futures=True)

    if not has_rich_seed:
        pool = ThreadPoolExecutor(max_workers=140)
        try:
            futs: list[Any] = []
            for kw, def_g in SEARCH_FANOUT_KEYWORDS:
                if def_g != "modern_romance":
                    for skey in prio_search_hosts:
                        futs.append(pool.submit(_fanout_kw, skey, kw, def_g))
            for skey in prio_explore_hosts:
                src = LEGADO_BY_KEY[skey]
                for f_title, u_tmpl, is_cf in parse_explore_feeds(src, max_feeds=18):
                    futs.append(pool.submit(_harvest_legado_non_mr_explore, skey, f_title, u_tmpl, is_cf))
            for src_k, def_g, l_url, anc_only in listing_tasks:
                futs.append(pool.submit(_fetch_bespoke_page, src_k, def_g, l_url, anc_only))

            deadline_exp = time.monotonic() + 120.0
            rem = set(futs)
            while rem and time.monotonic() < deadline_exp:
                done_s, rem = wait(rem, timeout=2.0, return_when=FIRST_COMPLETED)
                for fut in done_s:
                    try:
                        rows = fut.result()
                        if rows:
                            harvested.extend(rows)
                    except Exception:
                        pass
        finally:
            pool.shutdown(wait=False, cancel_futures=True)

    deduped: list[dict[str, Any]] = []
    seen_su: set[tuple[str, str]] = set()
    for row in harvested:
        src = str(row.get("source") or "")
        url = str(row.get("url") or "").split("#", 1)[0]
        if not src or not url or src == "2kk":
            continue
        if _is_blocked_r18_or_broken_source(f"{src} {url}", src):
            continue
        if ROMANCE_URL_REJECT_RE.search(url):
            continue
        title = str(row.get("title") or "")
        if FEMALE_MR_DANMEI_TITLE_REJECT_RE.search(title):
            continue
        if (src, url) in seen_su:
            continue
        seen_su.add((src, url))
        rc = dict(row)
        rc["url"] = url
        if src == "wxscs":
            rc["fromCompleteFeed"] = True
        rc["genre"] = infer_genre(str(rc.get("genre") or "eastern_fantasy"), title)
        deduped.append(rc)

    _write_json_atomic(
        exp_cache,
        {
            "schema_version": 10,
            "built_at": datetime.now(timezone.utc).isoformat(),
            "entry_count": len(deduped),
            "entries": deduped,
        },
    )
    print(
        f"[v10-non-mr-catalog] v10 finished in {time.monotonic()-t0:.1f}s: "
        f"new_non_mr_entries={len(deduped)} wxscs_entries={sum(1 for r in deduped if r.get('source')=='wxscs')} "
        f"by_genre={dict(Counter(r.get('genre') for r in deduped))}",
        flush=True,
    )
    return deduped


def load_cached_discovery_entries(cache_dir: Path) -> list[dict[str, Any]]:
    raw_entries: list[dict[str, Any]] = []
    seen_keys: set[tuple[str, str]] = set()
    for p in (
        cache_dir / "v10_raw_discovery_pool.json",
        cache_dir / "v10_discovery_pool.json",
        DEFAULT_V2_DIR / "cache/discovery_pool.json",
    ):
        if not p.is_file():
            continue
        try:
            data = json.loads(p.read_text(encoding="utf-8"))
        except Exception:
            continue
        for row in data.get("raw_entries", []):
            src = str(row.get("source") or "")
            if src == "2kk":
                continue
            url = str(row.get("url") or "").split("#", 1)[0]
            if not src or not url:
                continue
            if _is_blocked_r18_or_broken_source(f"{src} {url}", src):
                continue
            if src == "xbotaodz":
                url = _rewrite_xbotaodz_url_if_needed(url)
            if (src, url) in seen_keys:
                continue
            seen_keys.add((src, url))
            rc = dict(row)
            rc["url"] = url
            if any(tok in url for tok in ("fulltop", "quanben", "/over/")):
                rc["fromCompleteFeed"] = True
            raw_entries.append(rc)
    return raw_entries


# ---------------------------------------------------------------------------
# Lightweight Worker (~35 MB RSS) + Zero-Copy Binary Stream Appender
# ---------------------------------------------------------------------------

_WORKER_KNOWN_AUTHORS: set[str] = set()
_WORKER_ALIASES: dict[str, Any] | None = None
_WORKER_CHAPTER_THREADS: int = 28
_WORKER_EXCLUDE_MODERN_ROMANCE: bool = False
_WORKER_EXCLUDE_ANCIENT_ROMANCE: bool = False
_WORKER_ONLY_GENRES: set[str] = set()


def _write_firewall_lite_for_workers(cache_dir: Path, firewall: ExclusionIndex) -> Path:
    lite_path = cache_dir / "v10_firewall_lite.json"
    _write_json_atomic(
        lite_path,
        {
            "known_authors": sorted(firewall.known_authors),
        },
    )
    return lite_path


def _init_download_worker(
    cache_dir_str: str,
    max_per_host: int,
    chapter_threads: int,
    exclude_modern_romance: bool,
    exclude_ancient_romance: bool = False,
    only_genres_csv: str = "",
) -> None:
    """Lightweight worker init: loads <80 KB `v10_firewall_lite.json` instead of 328 MB pickle!"""
    global _WORKER_KNOWN_AUTHORS, _WORKER_ALIASES, _WORKER_CHAPTER_THREADS, _WORKER_EXCLUDE_MODERN_ROMANCE, _WORKER_EXCLUDE_ANCIENT_ROMANCE, _WORKER_ONLY_GENRES
    _install_proc_fast_http(max_per_host=max_per_host)
    _WORKER_ALIASES = load_author_aliases()
    lite_path = Path(cache_dir_str) / "v10_firewall_lite.json"
    if lite_path.is_file():
        data = json.loads(lite_path.read_text(encoding="utf-8"))
        _WORKER_KNOWN_AUTHORS = {str(a).lower() for a in data.get("known_authors", [])}
    else:
        fw = build_or_load_v10_blind_firewall(Path(cache_dir_str))
        _WORKER_KNOWN_AUTHORS = set(fw.known_authors)
    _WORKER_CHAPTER_THREADS = max(8, int(chapter_threads))
    _WORKER_EXCLUDE_MODERN_ROMANCE = bool(exclude_modern_romance)
    _WORKER_EXCLUDE_ANCIENT_ROMANCE = bool(exclude_ancient_romance)
    _WORKER_ONLY_GENRES = {g.strip() for g in (only_genres_csv or "").split(",") if g.strip()}


def _download_one_raw_complete_book(
    task_item: dict[str, Any],
    min_toc: int,
    max_toc: int,
    min_coverage: float,
) -> tuple[str, dict[str, Any] | None, str]:
    assert _WORKER_ALIASES is not None
    aliases_cfg = _WORKER_ALIASES

    src_key = str(task_item["assigned_host"])
    nt = normalize_title(task_item["title"])
    if _WORKER_EXCLUDE_MODERN_ROMANCE and FEMALE_MR_DANMEI_TITLE_REJECT_RE.search(nt):
        return nt, None, "modern_romance_filtered"
    if time.monotonic() < _PROC_HOST_COOLDOWN_UNTIL.get(src_key, 0.0):
        return nt, None, f"{src_key}:circuit_open"

    book_url = str(task_item.get("direct_url") or "").split("#", 1)[0]
    if _WORKER_EXCLUDE_MODERN_ROMANCE and book_url and ROMANCE_URL_REJECT_RE.search(book_url):
        return nt, None, "modern_romance_filtered"
    list_author = _clean_scraped_author(str(task_item.get("listing_author") or ""))
    known_author = str(task_item.get("known_author") or "")
    search_status = ""

    if not book_url:
        try:
            hit = _search_legado_book_url(src_key, nt, known_author, aliases_cfg)
        except Exception:
            return nt, None, f"{src_key}:search_err"
        if hit is None:
            return nt, None, f"{src_key}:search_miss"
        book_url, s_auth, search_status = hit
        if s_auth and not list_author:
            list_author = s_auth
        if _WORKER_EXCLUDE_MODERN_ROMANCE and search_status and FEMALE_MR_DANMEI_TITLE_REJECT_RE.search(search_status):
            return nt, None, "modern_romance_filtered"

    try:
        toc_author, site_status, toc = _fetch_raw_toc_and_status(src_key, book_url)
    except Exception:
        return nt, None, f"{src_key}:toc_err"

    eff_status = site_status or search_status
    if eff_status and SERIAL_ONGOING_STATUS_RE.search(eff_status) and not COMPLETE_STATUS_RE.search(eff_status):
        return nt, None, "toc_status_ongoing"

    total_toc = len(toc)
    if total_toc < min_toc or total_toc > max_toc:
        return nt, None, "toc_len_out_of_range"

    unique_urls = len({u for _t, u in toc})
    if unique_urls < int(0.88 * total_toc):
        return nt, None, "toc_duplicate_urls"

    if toc_author and list_author and "$" not in toc_author and "$" not in list_author:
        ca_t = canonicalize_author(toc_author, aliases_cfg)
        ca_l = canonicalize_author(list_author, aliases_cfg)
        if ca_t and ca_l and ca_t != ca_l:
            return nt, None, "author_conflict"

    raw_author = toc_author if (toc_author and "$" not in toc_author) else (list_author or known_author)
    if not raw_author:
        return nt, None, "empty_author"
    canon_author = canonicalize_author(raw_author, aliases_cfg)
    if _is_foreign_or_invalid_author(raw_author, canon_author, nt):
        return nt, None, "invalid_or_foreign_author"
    if canon_author.lower() in _WORKER_KNOWN_AUTHORS:
        return nt, None, "firewall_excluded_author"

    toc_titles = [t for t, _u in toc]
    if any(TRANSLATED_CLASSIC_TITLE_RE.search(t or "") for t in toc_titles):
        return nt, None, "toc_translated_classic"

    untrusted_status_hosts = {
        "www.shenhuazhihou.com", "www.sangshixs.com", "23.225.143.232", "www.aixiashu.info", "z.303wx.com", "wap.biqige.info"
    }
    src_disp_probe = _source_display_label(src_key)
    has_site_complete = bool(
        src_disp_probe not in untrusted_status_hosts
        and (
            (eff_status and COMPLETE_STATUS_RE.search(eff_status))
            or task_item.get("from_complete_feed")
        )
    )
    has_toc_ending_title = any(ENDING_TITLE_RE.search(t or "") for t in toc_titles[-14:])

    t_b0 = time.monotonic()
    early_probe = [i for i in range(min(6, total_toc))][:4]
    tail_probe = list(range(max(0, total_toc - 4), total_toc))
    probe_indices = sorted(set(early_probe + tail_probe))
    probe_set = set(probe_indices)

    chapters_map: dict[int, dict[str, Any]] = {}
    with ThreadPoolExecutor(max_workers=min(_WORKER_CHAPTER_THREADS, len(probe_indices))) as p_pool:
        p_futs = {p_pool.submit(_fetch_raw_chapter, src_key, toc[idx][1]): idx for idx in probe_indices}
        for fut in as_completed(p_futs):
            idx = p_futs[fut]
            try:
                txt = fut.result()
            except Exception:
                txt = ""
            if txt and not is_hard_scrape_error(txt):
                chapters_map[idx] = {"index": idx, "title": toc[idx][0].strip(), "text": txt}

    if len(chapters_map) < max(5, len(probe_indices) - 2):
        return nt, None, f"{src_key}:probe_low_fetch"

    tail_fetched = [chapters_map[i] for i in tail_probe if i in chapters_map]
    has_tail_ending_txt = any(ENDING_TEXT_RE.search(c["text"][-900:]) for c in tail_fetched)
    has_closure_narrative = any(
        re.search(
            r"(?:余生|一辈子|一生一世|婚礼|大婚|白头偕老|四世同堂|儿孙满堂|多年以?后|数年后|十年后|百年后|千年后|"
            r"新的时代|新的开始|新的征程|完美落幕|尘埃落定|幸福地?生活|永远流传|皆只为彼此而存|全书终|全本完|后传完)",
            c["text"][-550:],
        )
        for c in tail_fetched[-2:]
    )
    if not (has_site_complete or has_toc_ending_title or has_tail_ending_txt or has_closure_narrative):
        return nt, None, f"{src_key}:no_true_completion_marker"

    probe_list = [chapters_map[i] for i in sorted(chapters_map)]
    probe_med = statistics.median(len(c["text"]) for c in probe_list)
    if probe_med < (1250 if _WORKER_EXCLUDE_MODERN_ROMANCE else 950):
        return nt, None, "probe_stub_length"

    # Read-only structural fast-fail on the 8 probe chapters (zero text mutation!):
    # 1) Block R18 erotica early
    probe_joined = "\n".join(c["text"][:2200] for c in probe_list)
    probe_cjk = NON_CJK_RE.sub("", probe_joined)
    if len(EXPLICIT_R18_TERM_RE.findall(probe_cjk)) >= 3:
        return nt, None, "probe_r18_erotica"

    # 2) Block mid-sentence unpunctuated truncated hosts before wasting 400-chapter downloads
    unpunct_probes = sum(1 for c in probe_list if not TERM_PUNCT_RE.search(c["text"].rstrip()))
    if unpunct_probes >= 3 or (tail_fetched and not TERM_PUNCT_RE.search(tail_fetched[-1]["text"].rstrip())):
        return nt, None, f"{src_key}:probe_unpunctuated_truncation"

    # 3) Accurate 13-genre classification + hard modern_romance / whitelist exclusion on 8 probe chapters
    inferred_probe_genre = _classify_probe_13_genres(
        nt,
        str(task_item.get("hint_genre") or task_item.get("genre") or "eastern_fantasy"),
        probe_joined,
    )
    if _WORKER_EXCLUDE_MODERN_ROMANCE and inferred_probe_genre == "modern_romance":
        return nt, None, "modern_romance_filtered"
    if _WORKER_EXCLUDE_ANCIENT_ROMANCE and inferred_probe_genre == "ancient_romance":
        return nt, None, "ancient_romance_filtered"
    if _WORKER_ONLY_GENRES and inferred_probe_genre not in _WORKER_ONLY_GENRES:
        return nt, None, "probe_genre_not_in_whitelist"

    rem_indices = [i for i in range(total_toc) if i not in probe_set]
    max_misses = max(6, int((1.0 - min_coverage) * total_toc))
    misses = len(probe_indices) - len(chapters_map)

    idx_iter = iter(rem_indices)
    in_flight_cap = max(_WORKER_CHAPTER_THREADS * 3, 72)
    pending: dict[Any, int] = {}

    ch_pool = ThreadPoolExecutor(max_workers=_WORKER_CHAPTER_THREADS)
    try:
        for _ in range(min(in_flight_cap, len(rem_indices))):
            nxt = next(idx_iter, None)
            if nxt is None:
                break
            pending[ch_pool.submit(_fetch_raw_chapter, src_key, toc[nxt][1])] = nxt

        stall_strikes = 0
        while pending:
            done, _ = wait(pending.keys(), timeout=10.0, return_when=FIRST_COMPLETED)
            if not done:
                stall_strikes += 1
                if stall_strikes >= 2:
                    break
                continue
            stall_strikes = 0
            for fut in done:
                idx = pending.pop(fut)
                try:
                    txt = fut.result()
                except Exception:
                    txt = ""
                if not txt or is_hard_scrape_error(txt):
                    misses += 1
                else:
                    chapters_map[idx] = {
                        "index": idx,
                        "title": toc[idx][0].strip(),
                        "text": txt,
                    }
                if misses > max_misses:
                    break
                nxt = next(idx_iter, None)
                if nxt is not None:
                    pending[ch_pool.submit(_fetch_raw_chapter, src_key, toc[nxt][1])] = nxt

            if misses > max_misses:
                break
    finally:
        ch_pool.shutdown(wait=False, cancel_futures=True)

    if misses > max_misses or len(chapters_map) < int(min_coverage * total_toc):
        return nt, None, f"{src_key}:coverage_below_threshold"

    ordered_chs = [chapters_map[i] for i in sorted(chapters_map)]
    med_raw_chars = int(statistics.median(len(c["text"]) for c in ordered_chs))
    if med_raw_chars < (1350 if _WORKER_EXCLUDE_MODERN_ROMANCE else 1100):
        return nt, None, "raw_median_chars_lt_threshold"

    raw_book = {
        "title": nt,
        "author": canon_author,
        "scrapedAuthor": raw_author,
        "genre": inferred_probe_genre,
        "listingGenre": str(task_item.get("genre") or "eastern_fantasy"),
        "source": _source_display_label(src_key),
        "sourceKey": src_key,
        "url": book_url,
        "siteStatus": eff_status,
        "fromCompleteFeed": bool(task_item.get("from_complete_feed")),
        "jsMultiPageVerified": True,
        "totalToc": total_toc,
        "downloadedChapters": len(ordered_chs),
        "rawCoverage": round(len(ordered_chs) / max(1, total_toc), 4),
        "rawMedianChapterChars": med_raw_chars,
        "rawTotalChars": sum(len(c["text"]) for c in ordered_chs),
        "fetchSeconds": round(time.monotonic() - t_b0, 2),
        "rawStage": "UNFILTERED_RAW_COMPLETE",
        "sevenGateVerified": False,
        "chapters": ordered_chs,
    }
    return nt, raw_book, "OK"


def run_dynamic_pipe_worker(args: argparse.Namespace) -> None:
    """Persistent lightweight OS worker consuming tasks via `sys.stdin.readline()` without 8KB buffering."""
    out_dir = Path(args.out_dir)
    cache_dir = out_dir / "cache"
    _init_download_worker(
        str(cache_dir),
        args.max_per_host,
        args.chapter_threads,
        args.exclude_modern_romance,
        args.exclude_ancient_romance,
        getattr(args, "only_genres", ""),
    )

    blob_path = Path(args.worker_blob)
    blob_path.parent.mkdir(parents=True, exist_ok=True)
    blob_fd = os.open(str(blob_path), os.O_CREAT | os.O_WRONLY | os.O_TRUNC, 0o644)
    blob_lock = threading.Lock()
    blob_offset = 0

    stdout_lock = threading.Lock()
    stop_path = Path(args.stop_flag)
    pool = ThreadPoolExecutor(max_workers=max(4, args.books_per_process))

    def _exec_and_ack(task_obj: dict[str, Any]) -> None:
        nonlocal blob_offset
        cid = int(task_obj["cid"])
        host = str(task_obj["assigned_host"])
        if stop_path.exists():
            return
        try:
            _nt, raw_book, reason = _download_one_raw_complete_book(
                task_obj, args.min_toc, args.max_toc, args.min_coverage
            )
        except Exception as exc:
            raw_book = None
            reason = f"worker_exc:{type(exc).__name__}"

        if raw_book is not None:
            raw_bytes = (json.dumps(raw_book, ensure_ascii=False) + "\n").encode("utf-8")
            with blob_lock:
                off = blob_offset
                os.write(blob_fd, raw_bytes)
                blob_offset += len(raw_bytes)
            index_meta = {k: v for k, v in raw_book.items() if k != "chapters"}
            ack = {
                "ok": True,
                "wid": args.shard_id,
                "cid": cid,
                "host": host,
                "offset": off,
                "length": len(raw_bytes),
                "meta": index_meta,
            }
        else:
            ack = {
                "ok": False,
                "wid": args.shard_id,
                "cid": cid,
                "host": host,
                "reason": reason,
            }
        line_out = json.dumps(ack, ensure_ascii=False) + "\n"
        with stdout_lock:
            sys.stdout.write(line_out)
            sys.stdout.flush()

    while not stop_path.exists():
        raw_in = sys.stdin.readline()
        if not raw_in:
            break
        s = raw_in.strip()
        if not s:
            continue
        if s == "STOP":
            break
        try:
            task_obj = json.loads(s)
        except Exception:
            continue
        pool.submit(_exec_and_ack, task_obj)

    pool.shutdown(wait=False, cancel_futures=True)
    try:
        os.close(blob_fd)
    except OSError:
        pass
    os._exit(0)


# ---------------------------------------------------------------------------
# Resume Loader & Dynamic Multi-Mirror Work-Stealing Coordinator
# ---------------------------------------------------------------------------


def _load_seed_seen_index(
    seed_index_path: Path | None,
    quarantine_manifest_path: Path | None,
    seen_titles: set[str],
    seen_tkeys: set[str],
    author_counts: Counter[str],
) -> tuple[int, list[dict[str, Any]]]:
    """Load already-processed Stage A1 titles from `raw_complete_index.jsonl` (fast <0.1s),
    while unlocking the 279 non-MR `js_totalpage2_unfetched` male-channel books for full `_2.html` re-download!
    """
    if seed_index_path is None or not seed_index_path.is_file():
        return 0, []

    js_reharvest_titles: set[str] = set()
    if quarantine_manifest_path is not None and quarantine_manifest_path.is_file():
        with quarantine_manifest_path.open("r", encoding="utf-8") as fq:
            for ln in fq:
                if not ln.strip():
                    continue
                try:
                    q = json.loads(ln)
                except Exception:
                    continue
                rsn = str(q.get("reasons") or q.get("reason") or "")
                if "js_totalpage2_unfetched" in rsn:
                    nt_q = normalize_title(str(q.get("title") or ""))
                    if nt_q and not FEMALE_MR_DANMEI_TITLE_REJECT_RE.search(nt_q):
                        js_reharvest_titles.add(nt_q)

    seeded = 0
    recovered_entries: list[dict[str, Any]] = []
    with seed_index_path.open("r", encoding="utf-8") as fi:
        for ln in fi:
            if not ln.strip():
                continue
            try:
                rec = json.loads(ln)
            except Exception:
                continue
            nt = normalize_title(str(rec.get("title") or ""))
            if not nt:
                continue
            if nt in js_reharvest_titles and rec.get("genre") != "modern_romance":
                u = str(rec.get("url") or "").split("#", 1)[0]
                sk = str(rec.get("sourceKey") or "")
                if not sk:
                    src_disp = str(rec.get("source") or "")
                    if "细雨尘寰" in src_disp:
                        sk = "lg_90_www_wxscs_com"
                    elif src_disp == "www.wxscs.com":
                        sk = "lg_91_www_wxscs_com"
                    elif src_disp == "www.ybswa.com":
                        sk = "lg_74_www_ybswa_com"
                if sk and u:
                    recovered_entries.append(
                        {
                            "source": sk,
                            "title": nt,
                            "author": str(rec.get("scrapedAuthor") or rec.get("author") or ""),
                            "url": u,
                            "genre": infer_genre(str(rec.get("genre") or "eastern_fantasy"), nt),
                            "fromCompleteFeed": True,
                            "jsRecoveredPriority": True,
                        }
                    )
                continue
            seen_titles.add(nt)
            seen_tkeys.add(make_title_key(nt))
            auth = str(rec.get("author") or "").strip()
            if auth:
                author_counts[auth] += 1
            seeded += 1

    print(
        f"[v10-seed-index] seeded_skip_titles={seeded} "
        f"unlocked_js_multipage_reharvest_books={len(recovered_entries)}",
        flush=True,
    )
    return seeded, recovered_entries


def _load_raw_resume_state(
    raw_stream_path: Path,
    raw_index_path: Path,
    firewall: ExclusionIndex,
) -> tuple[int, int, set[str], set[str], Counter[str], Counter[str], Counter[str], int]:
    raw_cnt = 0
    epic_cnt = 0
    seen_titles: set[str] = set()
    seen_tkeys: set[str] = set()
    author_counts: Counter[str] = Counter()
    genre_counts: Counter[str] = Counter()
    source_counts: Counter[str] = Counter()
    total_chs = 0

    read_path = raw_index_path if (raw_index_path.is_file() and raw_index_path.stat().st_size > 0 and raw_stream_path.is_file()) else raw_stream_path
    if read_path.is_file():
        with read_path.open("r", encoding="utf-8") as f:
            for ln in f:
                s = ln.strip()
                if not s:
                    continue
                try:
                    b = json.loads(s)
                except json.JSONDecodeError:
                    continue
                nt = normalize_title(b.get("title", ""))
                tk = make_title_key(nt)
                if not nt or nt in seen_titles or tk in seen_tkeys or firewall.is_title_excluded(nt):
                    continue
                seen_titles.add(nt)
                seen_tkeys.add(tk)
                auth = str(b.get("author", "")).strip()
                if auth:
                    author_counts[auth] += 1
                genre_counts[str(b.get("genre", ""))] += 1
                source_counts[str(b.get("source", ""))] += 1
                n_c = int(b.get("downloadedChapters", len(b.get("chapters", []))))
                total_chs += n_c
                raw_cnt += 1
                if n_c >= 350:
                    epic_cnt += 1

    print(
        f"[v10-raw-resume] preserved raw_books={raw_cnt} (epic={epic_cnt}, "
        f"chapters={total_chs}, genres={dict(genre_counts)})",
        flush=True,
    )
    return raw_cnt, epic_cnt, seen_titles, seen_tkeys, author_counts, genre_counts, source_counts, total_chs


def build_candidate_pool_and_host_queues(
    all_entries: list[dict[str, Any]],
    healthy_legado_keys: list[str],
    firewall: ExclusionIndex,
    aliases_cfg: dict[str, Any],
    already_done_titles: set[str],
    already_done_tkeys: set[str],
    active_author_counts: Counter[str],
    max_per_author: int,
    exclude_modern_romance: bool = False,
    exclude_ancient_romance: bool = False,
    active_genre_counts: Counter[str] | None = None,
    only_genres: set[str] | None = None,
    only_hosts: set[str] | None = None,
    soft_targets: dict[str, int] | None = None,
    hard_caps: dict[str, int] | None = None,
) -> tuple[list[str], dict[int, dict[str, Any]], dict[str, deque[tuple[int, str]]], deque[int]]:
    """Build multi-mirror candidate records, per-host direct queues, and a global search fallback queue."""
    all_live_domains: list[str] = [
        d
        for d in (list(BESPOKE_SOURCES) + [k for k in healthy_legado_keys if k not in BESPOKE_SOURCES])
        if not _is_blocked_r18_or_broken_source(d, d) and (not only_hosts or d in only_hosts)
    ]
    live_set = set(all_live_domains)

    grouped: dict[str, dict[str, Any]] = {}
    for row in all_entries:
        src = str(row.get("source") or "")
        url = str(row.get("url") or "").split("#", 1)[0]
        if _is_blocked_r18_or_broken_source(f"{src} {url}", src):
            continue
        if exclude_modern_romance and ROMANCE_URL_REJECT_RE.search(url):
            continue
        nt = normalize_title(str(row.get("title") or ""))
        tk = make_title_key(nt)
        if not nt or len(nt) < 2:
            continue
        if exclude_modern_romance and FEMALE_MR_DANMEI_TITLE_REJECT_RE.search(nt):
            continue
        if nt in already_done_titles or tk in already_done_tkeys:
            continue
        if firewall.is_title_excluded(nt) or tk in firewall.excluded_title_keys:
            continue

        raw_la = _clean_scraped_author(str(row.get("author") or ""))
        canon_la = canonicalize_author(raw_la, aliases_cfg) if (raw_la and "$" not in raw_la) else ""
        if canon_la:
            if canon_la.lower() in firewall.known_authors:
                continue
            if _is_foreign_or_invalid_author(raw_la, canon_la, nt):
                continue
            if active_author_counts[canon_la] >= max_per_author:
                continue

        row_genre = infer_genre(str(row.get("genre") or "eastern_fantasy"), nt)
        if exclude_modern_romance and row_genre == "modern_romance":
            continue
        if exclude_ancient_romance and row_genre == "ancient_romance":
            continue
        is_parent_probe = False
        hint_genre = row_genre
        if only_genres and row_genre not in only_genres:
            if src in ("wxscs", "lg_35_www_aixiashu_info"):
                if row_genre == "historical" and "military_spy" in only_genres:
                    row_genre = "military_spy"
                    is_parent_probe = True
                elif row_genre == "xianxia" and "wuxia" in only_genres:
                    row_genre = "wuxia"
                    is_parent_probe = True
                elif row_genre == "urban" and "urban_supernatural" in only_genres:
                    row_genre = "urban_supernatural"
                    is_parent_probe = True
                else:
                    continue
            else:
                continue
        is_cf = bool(row.get("fromCompleteFeed") or any(t in url for t in ("fulltop", "quanben", "/over")))
        is_js_rec = bool(row.get("jsRecoveredPriority"))

        rec = grouped.get(nt)
        if rec is None:
            rec = {
                "title": nt,
                "tkey": tk,
                "genre": row_genre,
                "hint_genre": hint_genre,
                "is_parent_probe": is_parent_probe,
                "known_author": canon_la,
                "listing_author": raw_la if "$" not in raw_la else "",
                "from_complete_feed": is_cf,
                "js_recovered": is_js_rec,
                "direct_by_host": {},
            }
            grouped[nt] = rec
        else:
            if rec.get("is_parent_probe") and not is_parent_probe:
                rec["genre"] = row_genre
                rec["hint_genre"] = hint_genre
                rec["is_parent_probe"] = False
            elif rec["genre"] == "eastern_fantasy" and row_genre != "eastern_fantasy":
                rec["genre"] = row_genre
                rec["hint_genre"] = hint_genre
        if canon_la and not rec["known_author"]:
            rec["known_author"] = canon_la
            rec["listing_author"] = raw_la
        if is_cf:
            rec["from_complete_feed"] = True
        if is_js_rec:
            rec["js_recovered"] = True
        if src in live_set and url and src not in rec["direct_by_host"]:
            rec["direct_by_host"][src] = url

    author_cand_counts: Counter[str] = Counter(active_author_counts)
    for rec in grouped.values():
        ka = rec["known_author"]
        if ka and ka.lower() not in INVALID_AUTHORS and "__anon_" not in ka:
            author_cand_counts[ka] += 1

    by_genre: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for nt, rec in grouped.items():
        ka = rec["known_author"]
        rec["is_multi"] = bool(ka and author_cand_counts[ka] >= 2)
        rec["has_high_yield_mirror"] = any(h in PROVEN_HIGH_YIELD_HOSTS for h in rec["direct_by_host"])
        rec["_tie"] = zlib.crc32(nt.encode("utf-8"))
        by_genre[rec["genre"]].append(rec)

    for g in by_genre:
        by_genre[g].sort(
            key=lambda x: (
                1 if x.get("is_parent_probe") else 0,
                0 if x["js_recovered"] else 1,
                0 if x["has_high_yield_mirror"] else 1,
                0 if x["from_complete_feed"] else 1,
                0 if x["is_multi"] else 1,
                x["_tie"],
            )
        )

    print(
        f"[v10-candidate-genres] unique_candidates_by_genre="
        f"{dict(sorted((g, len(lst)) for g, lst in by_genre.items()))}",
        flush=True,
    )

    interleaved: list[dict[str, Any]] = []
    # Interleave across all 12 non-MR genres, giving 3x slot weight to high-deficit genres (e.g. mystery_horror, xianxia, western_fantasy)
    eff_soft = soft_targets or NON_MR_SOFT_TARGETS
    eff_caps = hard_caps or NON_MR_HARD_CAPS
    active_genres = [
        g for g in (list(TARGET_GENRES) + sorted(k for k in by_genre if k not in TARGET_GENRES))
        if not (exclude_modern_romance and g == "modern_romance")
        and not (exclude_ancient_romance and g == "ancient_romance")
    ]
    cur_gc = active_genre_counts or Counter()
    active_genres.sort(
        key=lambda g: (
            cur_gc[g] >= eff_caps.get(g, 220),
            -(eff_soft.get(g, 120) - cur_gc[g]) / max(1.0, float(eff_soft.get(g, 120))),
        )
    )
    weighted_schedule: list[str] = []
    for g in active_genres:
        if cur_gc[g] >= eff_caps.get(g, 220):
            continue
        soft_t = max(1, eff_soft.get(g, 120))
        deficit_ratio = (soft_t - cur_gc[g]) / float(soft_t)
        reps = 4 if deficit_ratio >= 0.65 else (3 if deficit_ratio >= 0.40 else (2 if deficit_ratio >= 0.15 else 1))
        weighted_schedule.extend([g] * reps)
    if not weighted_schedule:
        weighted_schedule = active_genres
    g_cursors: Counter[str] = Counter()
    while True:
        added = False
        for g in weighted_schedule:
            lst = by_genre.get(g)
            c_idx = g_cursors[g]
            if lst and c_idx < len(lst):
                interleaved.append(lst[c_idx])
                g_cursors[g] += 1
                added = True
        if not added:
            break

    candidates_by_id: dict[int, dict[str, Any]] = {}
    host_direct_queues: dict[str, deque[tuple[int, str]]] = {h: deque() for h in all_live_domains}
    search_fallback_queue: deque[int] = deque()

    for cid, rec in enumerate(interleaved, start=1):
        mirrors = list(rec["direct_by_host"].items())
        if mirrors:
            mirrors.sort(
                key=lambda kv: (
                    0 if kv[0] == "wxscs" else (1 if kv[0] in PROVEN_HIGH_YIELD_HOSTS else 2),
                    len(host_direct_queues[kv[0]]),
                )
            )
            primary_h, primary_u = mirrors[0]
            rem_mirrors = mirrors[1:]
            candidates_by_id[cid] = {
                "cid": cid,
                "title": rec["title"],
                "tkey": rec["tkey"],
                "genre": rec["genre"],
                "hint_genre": rec.get("hint_genre", rec["genre"]),
                "known_author": rec["known_author"],
                "listing_author": rec["listing_author"],
                "from_complete_feed": rec["from_complete_feed"],
                "remaining_mirrors": deque(rem_mirrors),
                "tried_hosts": {primary_h},
                "search_attempts": 0,
                "done": False,
            }
            host_direct_queues[primary_h].append((cid, primary_u))
        else:
            candidates_by_id[cid] = {
                "cid": cid,
                "title": rec["title"],
                "tkey": rec["tkey"],
                "genre": rec["genre"],
                "hint_genre": rec.get("hint_genre", rec["genre"]),
                "known_author": rec["known_author"],
                "listing_author": rec["listing_author"],
                "from_complete_feed": rec["from_complete_feed"],
                "remaining_mirrors": deque(),
                "tried_hosts": set(),
                "search_attempts": 0,
                "done": False,
            }
            search_fallback_queue.append(cid)

    active_direct_hosts = sum(1 for h in all_live_domains if host_direct_queues[h])
    print(
        f"[v10-turbo-plan] total_unique_candidates={len(candidates_by_id)} "
        f"direct_hosts_with_urls={active_direct_hosts}/{len(all_live_domains)} "
        f"direct_queued={sum(len(q) for q in host_direct_queues.values())}",
        flush=True,
    )
    return all_live_domains, candidates_by_id, host_direct_queues, search_fallback_queue


def _coordinator_verify_zero_shingle_leakage(raw_bytes: bytes, firewall: ExclusionIndex) -> bool:
    """Run 24-gram shingle firewall verification solely in Coordinator so workers use <35 MB RAM."""
    try:
        book_obj = json.loads(raw_bytes.decode("utf-8"))
    except Exception:
        return False
    chs = book_obj.get("chapters") or []
    if not chs:
        return False
    n = len(chs)
    if n <= 10:
        sample = chs
    else:
        mid = n // 2
        sample = chs[:4] + chs[max(4, mid - 1) : min(n - 4, mid + 1)] + chs[-4:]
    return firewall.count_shingle_hits(sample) < 4


def run_raw_harvest(args: argparse.Namespace) -> None:
    out_dir = Path(args.out_dir)
    cache_dir = out_dir / "cache"
    out_dir.mkdir(parents=True, exist_ok=True)
    cache_dir.mkdir(parents=True, exist_ok=True)

    _install_proc_fast_http(max_per_host=args.max_per_host)
    aliases_cfg = load_author_aliases()
    firewall = build_or_load_v10_blind_firewall(cache_dir)
    _write_firewall_lite_for_workers(cache_dir, firewall)

    raw_stream_path = Path(args.raw_out_file) if args.raw_out_file else (out_dir / "raw_complete_books.jsonl")
    raw_index_path = Path(args.raw_index_file) if args.raw_index_file else (out_dir / "raw_complete_index.jsonl")
    progress_path = Path(args.progress_file) if args.progress_file else (out_dir / "live_progress.json")
    mirror_progress_path = (out_dir / "live_progress_topup.json") if (args.exclude_modern_romance and not args.progress_file) else None

    if args.exclude_modern_romance and raw_stream_path.name == "raw_complete_books.jsonl":
        raise ValueError(
            "Refusing to modify read-only Stage A1 raw_complete_books.jsonl in --exclude-modern-romance top-up mode!"
        )

    if not args.resume:
        for p in (raw_stream_path, raw_index_path):
            if p.exists():
                p.unlink()

    (
        initial_cnt,
        epic_cnt,
        seen_titles,
        seen_tkeys,
        author_counts,
        genre_counts,
        source_counts,
        total_chapters,
    ) = _load_raw_resume_state(raw_stream_path, raw_index_path, firewall)

    seed_author_counts: Counter[str] = Counter(author_counts)
    only_genres_set: set[str] | None = (
        {g.strip() for g in args.only_genres.split(",") if g.strip()}
        if getattr(args, "only_genres", "")
        else None
    )
    only_hosts_set: set[str] | None = (
        {h.strip() for h in args.only_hosts.split(",") if h.strip()}
        if getattr(args, "only_hosts", "")
        else None
    )
    quar_manifest_p = Path(args.quarantine_manifest) if args.quarantine_manifest else None
    seeded_skip_cnt = 0
    js_recovered_entries: list[dict[str, Any]] = []
    for idx_part in [p.strip() for p in (args.seed_seen_index or "").split(",") if p.strip()]:
        sc_i, js_i = _load_seed_seen_index(
            Path(idx_part),
            quar_manifest_p,
            seen_titles,
            seen_tkeys,
            seed_author_counts,
        )
        seeded_skip_cnt += sc_i
        js_recovered_entries.extend(js_i)
        quar_manifest_p = None

    raw_cnt = initial_cnt
    reject_counts: Counter[str] = Counter()
    active_domain_count = 0

    eff_soft_targets = dict(NON_MR_SOFT_TARGETS)
    eff_hard_caps = dict(NON_MR_HARD_CAPS)
    if args.exclude_ancient_romance:
        eff_soft_targets["ancient_romance"] = 0
        eff_hard_caps["ancient_romance"] = 0
    if getattr(args, "quotas_json", ""):
        q_raw = json.loads(Path(args.quotas_json).read_text(encoding="utf-8")) if Path(args.quotas_json).is_file() else json.loads(args.quotas_json)
        for gk, pair in q_raw.items():
            eff_soft_targets[gk] = int(pair[0])
            eff_hard_caps[gk] = int(pair[1])

    t0 = time.monotonic()
    deadline = t0 + args.max_minutes * 60.0

    def _genre_cap_reached(g: str) -> bool:
        if args.exclude_modern_romance and g == "modern_romance":
            return True
        if args.exclude_ancient_romance and g == "ancient_romance":
            return True
        if only_genres_set:
            if g not in only_genres_set:
                return True
            if len(only_genres_set) >= 2 and args.target_raw_books <= 300 and not getattr(args, "quotas_json", ""):
                share = 0.58 if len(only_genres_set) == 2 else 0.36
                per_g_cap = max(28, int(args.target_raw_books * share))
                if genre_counts[g] >= per_g_cap:
                    return True
        if not (args.balanced_non_mr_quotas or getattr(args, "quotas_json", "")):
            return False
        cap = eff_hard_caps.get(g, 220)
        return genre_counts[g] >= cap

    def _genre_wants_priority(g: str) -> bool:
        if not (args.balanced_non_mr_quotas or getattr(args, "quotas_json", "")):
            return True
        soft = eff_soft_targets.get(g, 120)
        return genre_counts[g] < soft

    def _is_done() -> bool:
        return raw_cnt >= args.target_raw_books and epic_cnt >= args.min_epic_books

    def _write_progress(status_str: str, in_flight_total: int = 0) -> None:
        elapsed = max(0.1, time.monotonic() - t0)
        delta_books = max(0, raw_cnt - initial_cnt)
        bpm = (delta_books / elapsed) * 60.0
        rem = max(0, args.target_raw_books - raw_cnt)
        eta_min = round(rem / bpm, 1) if bpm > 0.05 else None
        multi_a = sum(1 for _a, c in author_counts.items() if c >= 2)
        multi_b = sum(c for _a, c in author_counts.items() if c >= 2)
        payload = {
            "phase": (
                "STAGE_A2_NON_MODERN_ROMANCE_12GENRE_BALANCED_RAW_TOPUP"
                if args.exclude_modern_romance
                else "STAGE_A_TURBO_V2_SINGLE_FIREWALL_RAW_DOWNLOAD_ONLY"
            ),
            "cleaningDecoupled": True,
            "cleaningStarted": False,
            "excludeModernRomance": bool(args.exclude_modern_romance),
            "balancedNonMrQuotas": bool(args.balanced_non_mr_quotas),
            "stageA1ReadOnlyBaseRawBooks": 3000 if seeded_skip_cnt > 0 else 0,
            "stageB1VerifiedBaseCleanBooks": 835 if seeded_skip_cnt > 0 else 0,
            "status": status_str,
            "updatedAt": datetime.now(timezone.utc).isoformat(),
            "rawCompleteBooks": raw_cnt,
            "targetRawBooks": args.target_raw_books,
            "totalCombinedRawBooks": (3000 + raw_cnt) if seeded_skip_cnt > 0 else raw_cnt,
            "passCompleteBooks": raw_cnt,
            "targetBooks": args.target_raw_books,
            "epicBooksGe350Ch": epic_cnt,
            "minEpicTarget": args.min_epic_books,
            "totalDownloadedChapters": total_chapters,
            "uniqueAuthors": len(author_counts),
            "multiBookAuthors": multi_a,
            "multiBookAuthorBooks": multi_b,
            "activeParallelDomains": active_domain_count,
            "distinctSourcesContributed": len(source_counts),
            "concurrentBooksInFlight": in_flight_total,
            "booksPerMinute": round(bpm, 2),
            "etaMinutes": eta_min,
            "elapsedSeconds": round(elapsed, 1),
            "workerProcesses": args.processes,
            "booksPerProcess": args.books_per_process,
            "chapterThreadsPerBook": args.chapter_threads,
            "maxSocketsPerHost": args.max_per_host,
            "genreSoftTargets": eff_soft_targets if (args.balanced_non_mr_quotas or getattr(args, "quotas_json", "")) else {},
            "genreHardCaps": eff_hard_caps if (args.balanced_non_mr_quotas or getattr(args, "quotas_json", "")) else {},
            "genreCounts": dict(sorted(genre_counts.items())),
            "sourceCounts": dict(source_counts.most_common(50)),
            "topFastRejects": dict(reject_counts.most_common(15)),
            "rawCorpusPath": str(raw_stream_path),
            "rawIndexPath": str(raw_index_path),
        }
        _write_json_atomic(progress_path, payload)
        if mirror_progress_path is not None and mirror_progress_path != progress_path:
            _write_json_atomic(mirror_progress_path, payload)

    if _is_done():
        _write_progress("RAW_DOWNLOAD_COMPLETED")
        return

    _write_progress("DEEP_PROBING_AND_EXPANDING_12GENRE_NON_MR_CATALOG")
    healthy_legado_keys, turbo_entries = probe_and_deep_expand_200_sources(
        cache_dir=cache_dir,
        force_reprobe=args.reprobe_sources,
    )
    deep_non_mr_entries = (
        expand_non_mr_deep_catalog(
            cache_dir=cache_dir,
            healthy_legado_keys=healthy_legado_keys,
            force_refresh=args.reprobe_sources,
        )
        if args.expand_non_mr_catalog
        else []
    )
    cached_entries = load_cached_discovery_entries(cache_dir)
    t0 = time.monotonic()

    all_live_domains, candidates_by_id, host_direct_queues, search_fallback_queue = (
        build_candidate_pool_and_host_queues(
            all_entries=js_recovered_entries + deep_non_mr_entries + turbo_entries + cached_entries,
            healthy_legado_keys=healthy_legado_keys,
            firewall=firewall,
            aliases_cfg=aliases_cfg,
            already_done_titles=seen_titles,
            already_done_tkeys=seen_tkeys,
            active_author_counts=seed_author_counts,
            max_per_author=args.max_per_author,
            exclude_modern_romance=args.exclude_modern_romance,
            exclude_ancient_romance=args.exclude_ancient_romance,
            active_genre_counts=genre_counts,
            only_genres=only_genres_set,
            only_hosts=only_hosts_set,
            soft_targets=eff_soft_targets,
            hard_caps=eff_hard_caps,
        )
    )
    search_capable_hosts = [
        h for h in all_live_domains if h in LEGADO_BY_KEY and LEGADO_BY_KEY[h].get("canSearch")
    ]
    active_domain_count = sum(
        1 for h in all_live_domains if host_direct_queues[h] or h in search_capable_hosts
    )

    n_procs = max(1, int(args.processes))
    shards_dir = cache_dir / ("turbo_workers_topup" if args.exclude_modern_romance else "turbo_workers")
    shards_dir.mkdir(parents=True, exist_ok=True)
    stop_flag = shards_dir / "stop.flag"
    if stop_flag.exists():
        stop_flag.unlink()

    worker_procs: list[subprocess.Popen[bytes]] = [None] * n_procs  # type: ignore[list-item]
    worker_blobs: list[Path] = [shards_dir / f"worker_{wid}_books.bin" for wid in range(n_procs)]
    blob_read_fds: list[int] = [-1] * n_procs
    worker_rx_bufs: list[bytes] = [b"" for _ in range(n_procs)]
    worker_in_flight: Counter[int] = Counter()
    worker_active_tasks: dict[int, dict[int, tuple[str, str]]] = {wid: {} for wid in range(n_procs)}
    worker_gen = Counter[int]()
    script_path = str(Path(__file__).resolve())

    sel = selectors.DefaultSelector()

    def _spawn_worker(wid: int) -> None:
        worker_gen[wid] += 1
        b_path = shards_dir / f"worker_{wid}_g{worker_gen[wid]}_books.bin"
        if b_path.exists():
            b_path.unlink()
        b_path.touch()
        if blob_read_fds[wid] >= 0:
            try:
                os.close(blob_read_fds[wid])
            except OSError:
                pass
        old_bp = worker_blobs[wid]
        if old_bp != b_path and old_bp.exists():
            try:
                old_bp.unlink()
            except OSError:
                pass
        worker_blobs[wid] = b_path
        cmd = [
            sys.executable,
            "-u",
            script_path,
            "--worker-mode",
            "--out-dir",
            str(out_dir),
            "--shard-id",
            str(wid),
            "--worker-blob",
            str(b_path),
            "--stop-flag",
            str(stop_flag),
            "--books-per-process",
            str(args.books_per_process),
            "--chapter-threads",
            str(args.chapter_threads),
            "--max-per-host",
            str(args.max_per_host),
            "--min-toc",
            str(args.min_toc),
            "--max-toc",
            str(args.max_toc),
            "--min-coverage",
            str(args.min_coverage),
        ]
        if args.exclude_modern_romance:
            cmd.append("--exclude-modern-romance")
        if args.exclude_ancient_romance:
            cmd.append("--exclude-ancient-romance")
        if getattr(args, "only_genres", ""):
            cmd.extend(["--only-genres", str(args.only_genres)])
        proc = subprocess.Popen(
            cmd,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=False,
            bufsize=0,
        )
        worker_procs[wid] = proc
        blob_read_fds[wid] = os.open(str(b_path), os.O_RDONLY)
        worker_rx_bufs[wid] = b""
        worker_in_flight[wid] = 0
        worker_active_tasks[wid].clear()
        assert proc.stdout is not None
        os.set_blocking(proc.stdout.fileno(), False)
        sel.register(proc.stdout.fileno(), selectors.EVENT_READ, wid)

    for wid in range(n_procs):
        _spawn_worker(wid)

    host_in_flight: Counter[str] = Counter()
    host_ok_cnt: Counter[str] = Counter()
    host_net_err_streak: Counter[str] = Counter()
    host_ewma_sec: dict[str, float] = {h: 22.0 for h in all_live_domains}
    host_cooldown_until: dict[str, float] = {}
    tripped_hosts: set[str] = set()
    host_rr_cursor = 0

    def _host_concurrency_cap(h: str) -> int:
        if h in tripped_hosts:
            return 0
        if time.monotonic() < host_cooldown_until.get(h, 0.0):
            return 0
        ok = host_ok_cnt[h]
        ewma = host_ewma_sec[h]
        if h == "wxscs":
            return 10 if ok >= 2 else 7
        if h in PROVEN_HIGH_YIELD_HOSTS:
            return 14 if (ok >= 2 and ewma <= 40.0) else 9
        if ok >= 4 and ewma <= 28.0:
            return 8
        if ok >= 1 and ewma <= 45.0:
            return 6
        if h in BESPOKE_SOURCES or len(host_direct_queues[h]) >= 100:
            return 5
        return 3

    def _host_priority_score(h: str) -> float:
        ok = host_ok_cnt[h]
        streak = host_net_err_streak[h]
        ewma = max(4.0, host_ewma_sec[h])
        has_direct = 2.0 if host_direct_queues[h] else 0.35
        yield_boost = 2.4 if h in PROVEN_HIGH_YIELD_HOSTS else 1.0
        return yield_boost * has_direct * ((ok + 2.0) / (streak + 2.0)) * (30.0 / ewma)

    def _recover_dead_worker(wid: int) -> None:
        for cid_lost, (h_lost, d_url_lost) in list(worker_active_tasks[wid].items()):
            host_in_flight[h_lost] = max(0, host_in_flight[h_lost] - 1)
            cand = candidates_by_id.get(cid_lost)
            if cand and not cand["done"]:
                if d_url_lost:
                    host_direct_queues[h_lost].appendleft((cid_lost, d_url_lost))
                else:
                    search_fallback_queue.appendleft(cid_lost)
        worker_active_tasks[wid].clear()
        worker_in_flight[wid] = 0
        if not _is_done() and not stop_flag.exists():
            _spawn_worker(wid)

    def _pop_next_ready_task() -> dict[str, Any] | None:
        nonlocal host_rr_cursor
        if not all_live_domains:
            return None
        avail_hosts = [
            h
            for h in all_live_domains
            if h not in tripped_hosts
            and host_in_flight[h] < _host_concurrency_cap(h)
            and (host_direct_queues[h] or (search_fallback_queue and h in search_capable_hosts))
        ]
        if not avail_hosts:
            return None
        avail_hosts.sort(key=_host_priority_score, reverse=True)
        top_k = min(24, len(avail_hosts))
        chosen_hosts = avail_hosts[:top_k]
        start_off = host_rr_cursor % top_k
        host_rr_cursor += 1
        ordered_try = chosen_hosts[start_off:] + chosen_hosts[:start_off] + avail_hosts[top_k:]

        for h in ordered_try:
            q_h = host_direct_queues[h]
            if q_h:
                deferred_soft: list[tuple[int, str]] = []
                selected_pair: tuple[dict[str, Any], str] | None = None
                while q_h:
                    cid, d_url = q_h.popleft()
                    cand = candidates_by_id.get(cid)
                    if not cand or cand["done"]:
                        continue
                    if cand["title"] in seen_titles or cand["tkey"] in seen_tkeys:
                        cand["done"] = True
                        continue
                    ka = cand["known_author"]
                    if ka and seed_author_counts[ka] >= args.max_per_author:
                        cand["done"] = True
                        continue
                    cg = str(cand["genre"])
                    if _genre_cap_reached(cg):
                        cand["done"] = True
                        continue
                    if not _genre_wants_priority(cg):
                        deferred_soft.append((cid, d_url))
                        if len(deferred_soft) >= 120:
                            break
                        continue
                    selected_pair = (cand, d_url)
                    break

                if selected_pair is None and deferred_soft:
                    cid_f, d_url_f = deferred_soft.pop(0)
                    cand_f = candidates_by_id.get(cid_f)
                    if cand_f and not cand_f["done"]:
                        selected_pair = (cand_f, d_url_f)

                for item_def in deferred_soft:
                    q_h.append(item_def)

                if selected_pair is not None:
                    cand_s, d_url_s = selected_pair
                    return {
                        "cid": int(cand_s["cid"]),
                        "assigned_host": h,
                        "title": cand_s["title"],
                        "genre": cand_s["genre"],
                        "hint_genre": cand_s.get("hint_genre", cand_s["genre"]),
                        "known_author": cand_s["known_author"],
                        "listing_author": cand_s["listing_author"],
                        "from_complete_feed": cand_s["from_complete_feed"],
                        "direct_url": d_url_s,
                    }

            if h in search_capable_hosts and search_fallback_queue:
                requeued_tried = 0
                max_requeue = min(64, len(search_fallback_queue))
                while search_fallback_queue and requeued_tried < max_requeue:
                    cid = search_fallback_queue.popleft()
                    cand = candidates_by_id.get(cid)
                    if not cand or cand["done"]:
                        continue
                    if cand["title"] in seen_titles or cand["tkey"] in seen_tkeys:
                        cand["done"] = True
                        continue
                    if _genre_cap_reached(str(cand["genre"])):
                        cand["done"] = True
                        continue
                    if h in cand["tried_hosts"]:
                        search_fallback_queue.append(cid)
                        requeued_tried += 1
                        continue
                    cand["tried_hosts"].add(h)
                    cand["search_attempts"] += 1
                    return {
                        "cid": cid,
                        "assigned_host": h,
                        "title": cand["title"],
                        "genre": cand["genre"],
                        "hint_genre": cand.get("hint_genre", cand["genre"]),
                        "known_author": cand["known_author"],
                        "listing_author": cand["listing_author"],
                        "from_complete_feed": cand["from_complete_feed"],
                        "direct_url": "",
                    }
        return None

    def _fill_idle_worker_slots() -> int:
        dispatched = 0
        while not _is_done():
            for w_chk in range(n_procs):
                if worker_procs[w_chk].poll() is not None:
                    if worker_procs[w_chk].stdout is not None:
                        try:
                            sel.unregister(worker_procs[w_chk].stdout.fileno())
                        except Exception:
                            pass
                    _recover_dead_worker(w_chk)
            avail_wids = [
                w
                for w in range(n_procs)
                if worker_procs[w].poll() is None and worker_in_flight[w] < args.books_per_process
            ]
            if not avail_wids:
                break
            wid = min(avail_wids, key=lambda w: worker_in_flight[w])
            task_obj = _pop_next_ready_task()
            if task_obj is None:
                break
            proc_in = worker_procs[wid].stdin
            if proc_in is None:
                break
            try:
                proc_in.write((json.dumps(task_obj, ensure_ascii=False) + "\n").encode("utf-8"))
                proc_in.flush()
                cid_d = int(task_obj["cid"])
                h_d = str(task_obj["assigned_host"])
                worker_in_flight[wid] += 1
                worker_active_tasks[wid][cid_d] = (h_d, str(task_obj.get("direct_url") or ""))
                host_in_flight[h_d] += 1
                dispatched += 1
            except BrokenPipeError:
                if worker_procs[wid].stdout is not None:
                    try:
                        sel.unregister(worker_procs[wid].stdout.fileno())
                    except Exception:
                        pass
                _recover_dead_worker(wid)
        return dispatched

    print(
        f"[v10-turbo-launch] single-copy firewall active (<2GB total RAM)! "
        f"exclude_mr={args.exclude_modern_romance} balanced_quotas={args.balanced_non_mr_quotas} "
        f"spawning {n_procs} lightweight workers x {args.books_per_process} books/worker "
        f"(up to {n_procs * args.books_per_process} concurrent books, {args.chapter_threads} ch_threads/book)...",
        flush=True,
    )

    f_raw_fd = os.open(str(raw_stream_path), os.O_CREAT | os.O_WRONLY | os.O_APPEND, 0o644)
    f_idx = raw_index_path.open("a", encoding="utf-8")
    last_fsync = time.monotonic()

    _fill_idle_worker_slots()
    _write_progress("TURBO_DOWNLOADING_NON_MR_12GENRE_ACROSS_CLEAN_DOMAINS", sum(worker_in_flight.values()))

    try:
        while not _is_done() and time.monotonic() < deadline:
            total_inflight = sum(worker_in_flight.values())
            if total_inflight == 0:
                if _fill_idle_worker_slots() == 0:
                    now_chk = time.monotonic()
                    has_cooled_work = any(
                        h not in tripped_hosts
                        and now_chk < host_cooldown_until.get(h, 0.0)
                        and (host_direct_queues[h] or (search_fallback_queue and h in search_capable_hosts))
                        for h in all_live_domains
                    )
                    if has_cooled_work:
                        time.sleep(1.0)
                        continue
                    break
            events = sel.select(timeout=0.8)
            wrote_step = 0
            ready_lines: list[tuple[int, str]] = []
            for key, _ in events:
                wid = int(key.data)
                fd_r = int(key.fileobj)  # type: ignore[arg-type]
                eof_hit = False
                while True:
                    try:
                        chunk = os.read(fd_r, 65536)
                        if not chunk:
                            eof_hit = True
                            break
                        worker_rx_bufs[wid] += chunk
                    except BlockingIOError:
                        break
                    except OSError:
                        eof_hit = True
                        break
                while b"\n" in worker_rx_bufs[wid]:
                    raw_ln, worker_rx_bufs[wid] = worker_rx_bufs[wid].split(b"\n", 1)
                    s_dec = raw_ln.decode("utf-8", errors="replace").strip()
                    if s_dec:
                        ready_lines.append((wid, s_dec))
                if eof_hit:
                    try:
                        sel.unregister(fd_r)
                    except Exception:
                        pass
                    _recover_dead_worker(wid)

            for wid, s in ready_lines:
                try:
                    ack = json.loads(s)
                except json.JSONDecodeError:
                    continue

                cid = int(ack.get("cid", 0))
                worker_active_tasks[wid].pop(cid, None)
                worker_in_flight[wid] = max(0, worker_in_flight[wid] - 1)
                h_done = str(ack.get("host") or "")
                if h_done:
                    host_in_flight[h_done] = max(0, host_in_flight[h_done] - 1)
                cand = candidates_by_id.get(cid)

                if not ack.get("ok"):
                    reason = str(ack.get("reason", "unknown"))
                    reject_counts[reason] += 1
                    is_net_or_host_err = any(
                        tok in reason
                        for tok in (
                            ":toc_err",
                            ":search_err",
                            ":host_cooldown",
                            ":circuit_open",
                        )
                    )
                    if h_done and is_net_or_host_err:
                        host_net_err_streak[h_done] += 1
                        is_proven = (h_done in PROVEN_HIGH_YIELD_HOSTS) or (h_done in BESPOKE_SOURCES)
                        if (
                            not is_proven
                            and host_ok_cnt[h_done] == 0
                            and host_in_flight[h_done] == 0
                            and host_net_err_streak[h_done] >= 36
                        ):
                            tripped_hosts.add(h_done)
                            while host_direct_queues[h_done]:
                                cid_s, _u_s = host_direct_queues[h_done].popleft()
                                c_s = candidates_by_id.get(cid_s)
                                if c_s and not c_s["done"]:
                                    if c_s["remaining_mirrors"]:
                                        nh_s, nu_s = c_s["remaining_mirrors"].popleft()
                                        c_s["tried_hosts"].add(nh_s)
                                        host_direct_queues[nh_s].appendleft((cid_s, nu_s))
                                    elif c_s["from_complete_feed"] and c_s["search_attempts"] < 2:
                                        search_fallback_queue.append(cid_s)
                                    else:
                                        c_s["done"] = True
                        elif host_net_err_streak[h_done] >= (60 if is_proven else 25):
                            host_net_err_streak[h_done] = 0
                            host_cooldown_until[h_done] = time.monotonic() + (8.0 if is_proven else 15.0)

                    base_reason = reason.split(":")[-1]
                    if cand and not cand["done"]:
                        if reason in BOOK_INTRINSIC_REJECTS or base_reason in BOOK_INTRINSIC_REJECTS:
                            cand["done"] = True
                        elif cand["remaining_mirrors"]:
                            nxt_h, nxt_u = cand["remaining_mirrors"].popleft()
                            cand["tried_hosts"].add(nxt_h)
                            host_direct_queues[nxt_h].appendleft((cid, nxt_u))
                        elif cand["from_complete_feed"] and cand["search_attempts"] < 2:
                            search_fallback_queue.append(cid)
                        else:
                            cand["done"] = True
                    continue

                meta = ack["meta"]
                nt = str(meta["title"])
                tk = make_title_key(nt)
                auth = str(meta["author"])
                book_genre = str(meta["genre"])
                fetch_s = float(meta.get("fetchSeconds", 20.0))

                if h_done:
                    host_net_err_streak[h_done] = 0
                    host_ok_cnt[h_done] += 1
                    host_ewma_sec[h_done] = 0.75 * host_ewma_sec.get(h_done, 22.0) + 0.25 * fetch_s
                if cand:
                    cand["done"] = True

                if args.exclude_modern_romance and book_genre == "modern_romance":
                    reject_counts["modern_romance_filtered"] += 1
                    continue
                if args.exclude_ancient_romance and book_genre == "ancient_romance":
                    reject_counts["ancient_romance_filtered"] += 1
                    continue
                if _genre_cap_reached(book_genre):
                    reject_counts[f"genre_cap_reached:{book_genre}"] += 1
                    continue
                if nt in seen_titles or tk in seen_tkeys:
                    reject_counts["dup_title_post_fetch"] += 1
                    continue
                if seed_author_counts[auth] >= args.max_per_author:
                    reject_counts["max_per_author_cap"] += 1
                    continue
                n_chs = int(meta["downloadedChapters"])
                is_ep = n_chs >= 350
                if raw_cnt >= args.target_raw_books and not is_ep and epic_cnt < args.min_epic_books:
                    reject_counts["epic_fill_skip_non_epic"] += 1
                    continue

                raw_bytes = os.pread(blob_read_fds[wid], int(ack["length"]), int(ack["offset"]))
                if len(raw_bytes) != int(ack["length"]):
                    reject_counts["short_blob_read"] += 1
                    continue

                if not _coordinator_verify_zero_shingle_leakage(raw_bytes, firewall):
                    reject_counts["firewall_shingle_hit"] += 1
                    continue

                os.write(f_raw_fd, raw_bytes)
                f_idx.write(json.dumps(meta, ensure_ascii=False) + "\n")

                seen_titles.add(nt)
                seen_tkeys.add(tk)
                author_counts[auth] += 1
                seed_author_counts[auth] += 1
                genre_counts[book_genre] += 1
                source_counts[str(meta["source"])] += 1
                raw_cnt += 1
                if is_ep:
                    epic_cnt += 1
                total_chapters += n_chs
                wrote_step += 1

                elapsed = max(0.1, time.monotonic() - t0)
                bpm = ((raw_cnt - initial_cnt) / elapsed) * 60.0
                print(
                    f"  [v10-stage-a2] {raw_cnt}/{args.target_raw_books} "
                    f"(epic={epic_cnt}/{args.min_epic_books}, srcs={len(source_counts)}, chs={total_chapters}, "
                    f"inflight={sum(worker_in_flight.values())}, rate={bpm:.1f}b/min) "
                    f"fetch_s={fetch_s:.1f}s "
                    f"last={nt}({auth})[{book_genre}={genre_counts[book_genre]},{meta['source']},chs={n_chs},med={meta['rawMedianChapterChars']}]",
                    flush=True,
                )
                if _is_done():
                    break

            _fill_idle_worker_slots()

            if wrote_step > 0 or (time.monotonic() - last_fsync) >= 4.0:
                f_idx.flush()
                os.fsync(f_raw_fd)
                _write_progress("TURBO_DOWNLOADING_NON_MR_12GENRE_ACROSS_CLEAN_DOMAINS", sum(worker_in_flight.values()))
                last_fsync = time.monotonic()
    finally:
        stop_flag.touch()
        for p in worker_procs:
            if p is None:
                continue
            try:
                if p.stdin:
                    p.stdin.write(b"STOP\n")
                    p.stdin.flush()
            except Exception:
                pass
        for p in worker_procs:
            if p is not None and p.poll() is None:
                p.terminate()
        t_term = time.monotonic() + 2.5
        for p in worker_procs:
            if p is None:
                continue
            try:
                p.wait(timeout=max(0.05, t_term - time.monotonic()))
            except subprocess.TimeoutExpired:
                p.kill()
        sel.close()
        f_idx.flush()
        os.fsync(f_raw_fd)
        os.close(f_raw_fd)
        f_idx.close()
        for rfd in blob_read_fds:
            if rfd >= 0:
                try:
                    os.close(rfd)
                except OSError:
                    pass
        for bp in worker_blobs:
            try:
                if bp.exists():
                    bp.unlink()
            except OSError:
                pass

    final_status = "RAW_DOWNLOAD_COMPLETED" if _is_done() else "RAW_DOWNLOAD_CHECKPOINT"
    _write_progress(final_status, 0)
    print(
        f"[v10-raw-done] status={final_status} raw_books={raw_cnt}/{args.target_raw_books} "
        f"epic={epic_cnt}/{args.min_epic_books} distinct_sources={len(source_counts)} total_chapters={total_chapters} "
        f"genres={dict(sorted(genre_counts.items()))} "
        f"ready_for_stage_b_offline_cleaning_and_manual_review=True",
        flush=True,
    )


def _raise_nofile_soft_limit() -> None:
    try:
        soft, hard = resource.getrlimit(resource.RLIMIT_NOFILE)
        target = min(hard, 8192) if hard > 0 else 8192
        if soft < target:
            resource.setrlimit(resource.RLIMIT_NOFILE, (target, hard))
    except Exception:
        pass


def main() -> None:
    _raise_nofile_soft_limit()
    parser = argparse.ArgumentParser(
        description="Stage A Turbo v2/A2: 200+ Source Dynamic Work-Stealing Raw Complete-Book Harvester."
    )
    parser.add_argument("--out-dir", default=str(DEFAULT_V10_DIR))
    parser.add_argument("--raw-out-file", default="", help="Optional dedicated raw JSONL output file path")
    parser.add_argument("--raw-index-file", default="", help="Optional dedicated raw index JSONL output path")
    parser.add_argument("--progress-file", default="", help="Optional dedicated progress JSON output path")
    parser.add_argument("--seed-seen-index", default="", help="Existing raw_complete_index.jsonl (comma-separated) to skip seen books")
    parser.add_argument("--only-genres", default="", help="Optional comma-separated genre whitelist")
    parser.add_argument("--only-hosts", default="", help="Optional comma-separated host whitelist (e.g. wxscs)")
    parser.add_argument("--quarantine-manifest", default="", help="Optional quarantine_manifest.jsonl to unlock JS-truncated books")
    parser.add_argument("--exclude-modern-romance", action="store_true", help="Hard-exclude modern_romance & female romance/danmei")
    parser.add_argument("--exclude-ancient-romance", action="store_true", help="Hard-exclude ancient_romance as well during non-romance buffer top-ups")
    parser.add_argument("--quotas-json", default="", help="Optional JSON string or path mapping genre -> [soft_target, hard_cap]")
    parser.add_argument("--balanced-non-mr-quotas", action="store_true", help="Enforce 12-genre soft targets & hard caps")
    parser.add_argument("--expand-non-mr-catalog", action="store_true", help="Deeply expand male-channel & 12-genre catalogs")
    parser.add_argument("--target-raw-books", type=int, default=3000)
    parser.add_argument("--min-epic-books", type=int, default=900)
    parser.add_argument("--min-toc", type=int, default=80)
    parser.add_argument("--max-toc", type=int, default=1650)
    parser.add_argument("--min-coverage", type=float, default=0.92)
    parser.add_argument("--max-per-author", type=int, default=5)
    parser.add_argument("--processes", type=int, default=8)
    parser.add_argument("--books-per-process", type=int, default=10)
    parser.add_argument("--chapter-threads", type=int, default=14)
    parser.add_argument("--max-per-host", type=int, default=16)
    parser.add_argument("--max-minutes", type=float, default=240.0)
    parser.add_argument("--reprobe-sources", action="store_true")
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--worker-mode", action="store_true")
    parser.add_argument("--shard-id", type=int, default=0)
    parser.add_argument("--worker-blob", default="")
    parser.add_argument("--stop-flag", default="")
    args = parser.parse_args()
    if args.worker_mode:
        run_dynamic_pipe_worker(args)
    else:
        run_raw_harvest(args)


if __name__ == "__main__":
    main()
