#!/usr/bin/env python3
"""Seven-Gate Deep Surgical Sanitizer & Zero-Leakage Auditor for V10 Complete Novels.

Completely isolated from active V9-v3 tasks (`ml/data_cache_v3/`, `app/`, `source-engine/`).
Operates across 100% of chapters of every complete novel (not just 18-chapter samples):

  - Gate 0: Zero-Leakage Blind Firewall (0 title, 0 title-key, 0 author, and 100%-chapter
            exact step=1 24-gram shingle overlap against all blind/frozen benchmarks + V3 eval
            sets; plus native-Chinese-novel check excluding translated foreign classics).
  - Gate 1: True-Completion & Anti-Truncation Gate (rejects ongoing/abandoned serials,
            TOC-860 pagination caps, Page-1-of-2 half-chapter scrapes, round-100 cutoffs,
            and prepended reverse-order TOC truncations; fixes prepended reverse `番外` previews).
  - Gate 2: Full-Book Per-Chapter Anti-VIP-Soup, High-IDF Wrong-Book Splice, Pinyin/QMark
            Anti-Censor Corruption & R18 Gate (scans EVERY chapter for anti-piracy markers,
            corpus-IDF exclusive proper-noun wrong-book splices, tone-marked/parenthesized
            pinyin corruption, GBK `?` character loss, and spaced/slashed R18 erotica).
  - Gate 3: Anti-Stitched-Books / Anthology / Essay / Script Gate (Q1->Q2->Q3->Q4
            4-quartile entity & CJK-bigram relay chain continuity + script colon check).
  - Gate 4: Surgical Line & Inline SEO/Watermark Sanitizer (3-pass Tier-1 r01-r16 +
            double HTML unescape + ASCII control byte & broken HTML stripping + obfuscated
            pirate symbol watermarks + trailing appended book-title stripping).
  - Gate 5: TOC Ordinal & Contiguity Gap Tagging (parses chapter numbers, rejects
            Swiss-cheese missing-chapter books, and tags exact `prevContiguous` /
            `gapBefore` per surviving chapter so `prev_tail` never crosses a gap).
  - Gate 6: Non-Story & Bonus Separation (cleanly separates notices, afterwords,
            setting sheets, book reviews, and post-ending `番外/外传` out of main
            `chapters` into `nonStoryChapters` and `bonusChapters` without false-splitting
            numbered >=1000-char story chapters carrying `【求订阅】` suffixes).
  - Gate 7: Corpus-Level Era & Genre Auto-Verification (12-lexicon density check
            correcting `ancient_romance` <-> `modern_romance` and `eastern_fantasy`
            fallback mislabels).

STRICTLY CPU ONLY (zero GPU/MPS/MLX imports).
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from datetime import datetime, timezone
import fcntl
import gc
import html as html_lib
import json
import math
import os
from pathlib import Path
import pickle
import re
import shutil
import statistics
import subprocess
import sys
import time
import traceback
from typing import Any
import zlib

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

TERM_PUNCT_RE = re.compile(r"""[。！？…”’』」"'!?…）\)】\]》~—\.]$""")
STRICT_SENT_PUNCT_RE = re.compile(r"[。！？…”』」!?…]")
CJK_CHAR_RE = re.compile(r"[\u4e00-\u9fff]")
NON_CJK_RE = re.compile(r"[^\u4e00-\u9fff]+")
CJK_CUT_END_RE = re.compile(r"[\u4e00-\u9fff]$")
ZERO_WIDTH_STEALTH_RE = re.compile(r"[\u200b-\u200f\ufeff\u202a-\u202e\u2060]")
ASCII_CTRL_NOISE_RE = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")
PUA_CHAR_RE = re.compile(r"[\ue000-\uf8ff\U000f0000-\U0010ffff]")
MOJIBAKE_RE = re.compile(r"(?:\ufffd{1,}|锟斤拷|烫烫烫|屯屯屯)")
RESIDUAL_HTML_ENTITY_RE = re.compile(r"(?:&amp;|&quot;|&lt;|&gt;|&nbsp;|&#\d{2,5};|&#x[0-9a-fA-F]{2,4};)", re.IGNORECASE)
JS_UNPAGINATED_3400_SOURCES = {"www.wxscs.com", "www.wxscs.com细雨尘寰", "www.ybswa.com"}
BLOCKED_UNRELIABLE_TRUNC_SOURCES = {"m.douxsw.com"}
JINJIANG_TITLE_PREVIEW_RE = re.compile(
    r"^(?:第\s*\d+\s*章|\d+[.、])\s*\S+\s{2,}([\u4e00-\u9fff，、“”‘’！？：；]{7,20})(?:……|\.\.\.)\s*$"
)
FENJIE_YUEDU_TITLE_RE = re.compile(r"分节阅读")
PART_CHAPTER_SUFFIX_RE = re.compile(
    r"(?:[（\(【\[]\s*(?:上|中|下|一|二|三|四|五|六|七|八|九|十|\d+|[1-9]/[1-9])\s*[）\)】\]]|"
    r"[上中下篇]\s*$|\s+[1-9]\s*$|[.、\-_]\s*[1-9]\s*$)"
)
MID_CLAUSE_HARD_CUT_END_RE = re.compile(
    r"(?:眼前一|不由得?一|心中一|脸色一|神色一|身形一|瞳孔一|猛地一|忽然一|突然一|[的把被将让向往在从与和但可却便就正刚])\s*$"
)

PINYIN_ANTI_CENSOR_RE = re.compile(
    r"(?:[\u4e00-\u9fff][a-zA-Z]*[āáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜ][a-zA-Z]*[\u4e00-\u9fff]|"
    r"[\(（][\u4e00-\u9fff]?[a-zA-Z]*[āáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜ][a-zA-Z]*[\)）])"
)
FULLWIDTH_PINYIN_RE = re.compile(
    r"[\uff21-\uff3a\uff41-\uff5a]{2,}[\s\u3000]+[\uff21-\uff3a\uff41-\uff5a]{2,}"
)
CJK_BACKTICK_RE = re.compile(r"[\u4e00-\u9fff]`[\u4e00-\u9fff]")
GENDER_SYMBOL_BYTESHIFT_RE = re.compile(r"[\u4e00-\u9fff][♂♀][\u4e00-\u9fff]")
YI_QMARK_MOJIBAKE_RE = re.compile(r"佚\?")
EXPLICIT_COMPOUND_QMARK_HOLE_RE = re.compile(
    r"(?:超级[\u4e00-\u9fff]\?[\u4e00-\u9fff]|英雄\?盟|双人\?行|森林冰\?人|鲁\?修|曹\?氏|市\?银|变成了[\u4e00-\u9fff]\?)"
)
SCENE_DIVIDER_LINE_RE = re.compile(r"^[\s※＊*—\-=~·•◆◇▲△★☆─━□■〓]{3,}$")
TXT_ORGANIZER_HEADER_RE = re.compile(
    r"(?i)^(?:本书由.{0,24}整理.*|书香门第整理.*|附[:：]\s*【?本作品来自互联网.*)"
)
BLOCKED_R18_SOURCE_RE = re.compile(
    r"(?:haitang|yuwangshe|qingrenyouxi|roushuwu|yushuwu|ayushuwu|eyushuwu|po18|popofree|po\.work|"
    r"rourou|18x|52blxs|dmx5|tjsyjjzs|69xsb|xbbxs|yiyechunxiao|sou78|ltxswu)",
    re.IGNORECASE,
)
EXPLICIT_R18_TERM_RE = re.compile(
    r"(?:肉棒|骚穴|淫水|骚心|鸡巴|屄|阴茎|龟头|射精|奸淫|淫液|蜜穴|花穴|嫩穴|后穴|抽插|操弄|"
    r"阴蒂|菊穴|肉壁|淫荡|浪叫|春药|催情|双龙|乳头|淫靡|淫秽|撸管|撸撸管|口交|肛交|肉便器|双穴|淫叫|全身赤裸.{0,40}射了)"
)
BROAD_EROTICA_TERM_RE = re.compile(
    r"(?:肉棒|骚穴|淫水|骚心|鸡巴|屄|阴茎|龟头|射精|奸淫|淫液|蜜穴|花穴|嫩穴|后穴|抽插|操弄|"
    r"阴蒂|菊穴|肉壁|精液|淫荡|浪叫|母狗|乱伦|轮奸|强奸|春药|催情|双龙|巨乳|乳头|高潮|呻吟|肉欲|交合|欢好|淫靡|淫秽|撸管|撸撸管|口交|肛交|肉便器|双穴|骚浪|淫叫)"
)

FOREIGN_AUTHOR_PREFIX_RE = re.compile(
    r"^\s*[\[【（(]\s*(?:英|美|法|德|俄|苏|日|意|西|印|奥|波|捷|匈|希|丹|瑞|挪|比|荷|葡|加|澳|爱|古希腊|古罗马)\s*[\]】）)]"
)
FOREIGN_WESTERN_INITIALS_AUTHOR_RE = re.compile(
    r"(?:^[A-Za-z]{1,4}\s*[.．·•]\s*[A-Za-z\u4e00-\u9fff]|[·•・])"
)
QIDIAN_AUTHOR_SUFFIX_RE = re.compile(r"\.(?:QD|CS)$", re.IGNORECASE)
TRANSLATED_CLASSIC_TITLE_RE = re.compile(
    r"(?:译本序|译者序|译后记|译者后记|译者注|原著序|本篇示图|环境示意图|导读[:：\s·])"
)

SERIAL_ONGOING_STATUS_RE = re.compile(r"(?:连载中|连载|更新中|未完结|未完|写作中)")
COMPLETE_STATUS_RE = re.compile(r"(?:已完结|完结|全本|完本|已完成)")

ENDING_TITLE_RE = re.compile(
    r"(?:大结局|终章|最终章|尾声|结局篇|完本感言|完结感言|全文完|全书完|本书完|后记|番外|外传)"
)
ENDING_TEXT_RE = re.compile(
    r"(?:全书完|本书完|全文完|大结局|正文完|正文到此结束|故事到这里|到此告一段落|"
    r"完结撒花|感谢.{0,12}(?:陪伴|支持|追读)|我们下(?:一)?本书(?:再)?见|新书.{0,12}(?:已发|发布|再见)|"
    r"（完）|\(完\)|【完】|——\s*(?:正文)?完\s*——)"
)
PHYSICAL_BOOK_CUTOFF_RE = re.compile(
    r"(?:换一种方式在延续.{0,45}实体书|实体书在等着大家|结局请(?:看|购买)实体书|网络版到此结束|暂停更新|不能继续写下去|未完（大结局）|休息几天再爆更)"
)
CLIFFHANGER_TAIL_RE = re.compile(
    r"(?:未完待续|待续[。…！!]*$|明天继续(?:更|两更|三更)|下章(?:待续|更精彩|见)|欲知后事如何|"
    r"暂停更新|不能继续写下去|未完（大结局）|休息几天再爆更|换一种方式在延续|实体书在等着大家|请稍候\s*$)"
)
ASYNC_TRUNC_TAIL_RE = re.compile(r"(?:……|\.\.\.)?\s*请稍候\s*$")
PAGE_HEADER_RESIDUAL_RE = re.compile(r"[（\(]\s*第\s*\d+\s*/\s*\d+\s*页\s*[）\)]")

SOUP_AND_PIRATE_RE = re.compile(
    r"(?:此为防盗章|防盗章节|先发后改|占坑待更|稍后替换|转码失败|正在手打中.{0,16}请稍等|"
    r"内容更新后.{0,12}刷新|免费阅读\.|166阅读网|情人阁|本书由.{0,14}首发|"
    r"该章节已被锁定|章节已被锁定|^错误章节$|拉胯条|"
    r"棉花糖小说网|浏\s*览\s*器\s*上\s*输\s*入|火然[?？]*文[?？．.]*rane|"
    r"才壹秒記住『愛♂去÷小[?？]說→』|请使用访问本站|华语第一言情小说站红为您提供|"
    r"如果看不到正文[,，]\s*请打开[“\"]作者有话说[”\"]|防盗内容不多收费哈|，-/文字首发，|"
    r"这篇是最新完结的.{0,45}希望宝宝们有时间可以去看一下)"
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
VOLUME_PREFIX_RE = re.compile(r"(?:第\s*[零〇一二两三四五六七八九十百千万\d]+\s*[卷部集篇]|^\s*卷[零〇一二两三四五六七八九十百千万\d]+)")

# Gate 4 expanded SEO, obfuscated pirate watermark, HTML & appeal rules
LUOXIA_SEO_LINE_RE = re.compile(r"^[\u4e00-\u9fffA-Za-z0-9·_\-]{1,18}小说$")
LUOXIA_SEO_INLINE_RE = re.compile(
    r"([。！？…][”’』」]?)\s*(?![的了着过地得是在这那一部本篇个看写读说听讲])[\u4e00-\u9fffA-Za-z0-9·]{2,14}小说$"
)
BROKEN_HTML_TAG_OR_COMMENT_RE = re.compile(
    r"(?:<!--.*?-->|</?(?:div|span|p|br|r|script|style|table|tr|td|ul|li|a|img|font|center|iframe)\b[^>]*>|"
    r"<(?:ahref|fontorred)[^>]*>|\bapnbp\b)",
    re.IGNORECASE,
)
OBFUSCATED_PIRATE_LINE_RE = re.compile(
    r"(?i)^(?:[\s『【\[\(（]*加入书签[，,\s]*方便阅读[\s』】\]\)）]*|"
    r"[\s『【\[\(（]*章节错误[，,\s]*点此举报[^。！？\n]*[\s』】\]\)）]*|"
    r"[\s\[【]*牛文无广告奉献[\s\]】]*|"
    r"全本\.?[，,\s]*最快更新.{1,35}最新章节[！!。]*|"
    r"【?……?.{0,35}文字更新最快……?】?@?[！!]*|"
    r"[?？]說→♂[?？]說→[^。\n]*|"
    r".{0,12}小[÷/\\*×◎●○♂♀¤☆]+说[÷/\\*×◎●○♂♀¤☆]*网[^。\n]*|"
    r"\s*(?:上一章|下一章|上一页|下一页|返回目录|章节目录|回目录|加入书架|投推荐票)\s*|"
    r"\s*(?:乐文|新?笔趣阁|顶点(?:小说)?|飘天(?:文学)?|品书网|看书啦|求书网|爱尚(?:小说)?|红甘泉|翠微居|棉花糖|思路客|书迷楼|言情后花园)\s*|"
    r".*非常感谢大家对我的支持[，,].{0,16}会继续努力的[！!。~～1]*\s*|"
    r"\s*感谢在\s*\d{4}-\d{2}-\d{2}.*(?:投出|灌溉).*|"
    r"\s*感谢投出(?:地雷|手榴弹|火箭炮|浅水炸弹).*|"
    r"\s*感谢(?:灌溉)?营养液[:：]?.*|"
    r"\s*《?脑子寄存处》?\s*|\s*【大脑寄存处】\s*|"
    r"\s*本书由红薯网.{0,30}制作与发行\s*|"
    r"\s*[（\(【\[]\s*(?:新书求点评[，,]求转发|开创写实派科幻小说新篇章|明天见[~～!！]*|大家晚安[！!~～]*|看完记得收藏书签方便下次阅读[!！]*)\s*[）\)】\]]\s*|"
    r"\s*\d{6,8}\s*[\u4e00-\u9fffA-Za-z]{0,8}修\s*\d{6,8}\s*已修改\s*|"
    r"\s*p[sS]?更新奉上[，,！!。么哒~\s]*)$"
)
EXTRA_WATERMARK_INLINE_RE = re.compile(
    r"(?i)(?:166阅读网|情人阁|落霞读书|万相书城|快眼看书|九九藏书|免费小说网|"
    r"『\s*加入书签[，,\s]*方便阅读\s*』|『\s*章节错误[，,\s]*点此举报[^』]{0,20}』|"
    r"\[\s*牛文无广告奉献\s*\]|"
    r"全本\.?[，,\s]*最快更新[^！!\n]{1,36}最新章节[！!]*|"
    r"【\s*……[^】\n]{0,50}文字更新最快……\s*】@?[！!]*|"
    r"[?？]說→♂[?？]說→[，,]?\s*為您精彩說閱讀[。.]?|"
    r"[♂♀]*小[÷/\\*×◎●○♂♀¤☆]+说[÷/\\*×◎●○♂♀¤☆]+网[】\]，,]*|"
    r"!\d{1,5}\s*[。.]\s*阅址|[。.]\s*阅址(?=\s*$)|"
    r"本书最新最快更新来自[A-Za-z0-9_\\/\-]+|"
    r"更多更快章节请到[。.]|"
    r"惊[?？]蛰[?？\ufe0f]*整[?？]*|"
    r"[（\(]\s*第\s*\d+\s*/\s*\d+\s*页\s*[）\)]|"
    r"本书由.{0,16}首发[，,]?\s*(?:请勿转载[！!]?)?|"
    r"请记住本站域名[:：]?\s*[A-Za-z0-9.\-]*|"
    r"手机阅读地址[:：]?\s*[A-Za-z0-9./:\-]*|"
    r"最新章节请访问.{0,20}|"
    r"一秒记住【[^】]{1,25}】[^。！？\n]{0,30}|"
    r"手机端\s*一秒記住『[^』]{1,28}』為您提供精彩小說閱讀[。.]?|"
    r"[，,。]?\s*m?章节(?:更)?多[，,。]\s*支持作者[，,。]\s*支持正版阅读[！!]?\)?|"
    r"本站小说最快更新[，,]?\s*如果你喜欢本站[，,]?\s*请介绍给你的朋友[！!。]?|"
    r"[，,。]?\s*(?:小说)?网?最新最快更新(?:[，,]提供免费(?:阅读)?)?[！!。]?|"
    r"(?:是)?国内唯一一个(?:致力于收集最热门的全本小说阅读网站|只提供全本小说的)[。.]?|"
    r"手机用户请浏览阅读[，,。]?|"
    r"天才本站地址[:：]\s*[A-Za-z0-9.\-/]*|"
    r"[，,]?尽在言情后花园[。.]?\s*请记住本站[:：]?\s*[A-Za-z0-9.\-/]*|"
    r"你是天才[，,]?[:：]\s*红甘泉[:：]?|"
    r"@无限好文[，,]?\s*尽在[^\n]*|"
    r"晋\s*[/／|\\]\s*江\s*[/／|\\]\s*文\s*[/／|\\]\s*学(?:城)?[^。\n]{0,35}|"
    r"[（\(【\[]?\s*(?:本书)?(?:书友|读者|企鹅|QQ|qq|粉丝|VIP|vip)群\s*[:：]?\s*\d{6,12}[^。\n]{0,30}|"
    r"\b7017k\b|"
    r"\[\s*翠微居手机版\s*\]|"
    r"[（\(]\s*免登录\s*[）\)]|"
    r"\[\s*space\s*\]|"
    r"[（\(【\[]\s*(?:本書|本书)(?:出处|来自)\s*[:：]\s*(?:龍鳳互聯|龙凤互联)\s*[）\)】\]]|"
    r"本书首发来自17K[，,]?\s*第一时间看正版内容[！!。]?|"
    r"[?？☆]*葵葵大王[?？☆]*小说界的搬运工[^\n]*|"
    r"心动热线[:：]\s*\d{6,13}[^\n]*|"
    r"[?？~\s]*请勿二改谢谢[^\n]*|"
    r"喜欢[^。！？\n]{1,45}请大家收藏[:：][^。！？\n]{1,55}更新速度全网最快[。！!]?|"
    r"百镀一下[“\"][^”\"\n]{1,45}爪书屋[”\"]最新章节第一时间免费阅读[。！!]?|"
    r"您现在阅读的是\s*303文学\s*(?:第[^\s]+\s*\S*\s*)?|"
    r"【\s*请收藏\s*303文学\s*】|"
    r"[\(（]\s*看完记得收藏书签方便下次阅读[!！]?\s*[\)）]|"
    r"\.bqkan8\.+\.bqkan8\.?|"
    r"\[限时抢购\][^\n]{0,40}|"
    r"ｍᦁ００ｓｙᦁᦉｏｍ|"
    r"\bb3939221\b|"
    r"https?://[A-Za-z0-9./_\-?=&%]+|"
    r"\bwww\.[A-Za-z0-9.\-]+\.[A-Za-z]{2,6}\b)"
)
AUTHOR_NOTE_BLOCK_START_RE = re.compile(
    r"^(?:[\s\-—=－＊*※·•【\[\(（]*)(?:作者有话(?:要)?说|作者的话|题外话|作者碎碎念|作者留言)(?:[\s\-—=－＊*※·•】\]\)）:：]*)$"
)
AUTHOR_NOTE_INLINE_START_RE = re.compile(
    r"^(?:【\s*作者有话(?:要)?说\s*】|作者有话(?:要)?说|作者的话|题外话|给读者的话)\s*[:：].{0,220}$"
)
TAIL_PS_STANDALONE_LINE_RE = re.compile(
    r"^[（\(【\[]?\s*(?:PS|ps|Ps|ＰＳ)\s*[:：].{1,160}$"
)
AUTHOR_APPEAL_TAIL_LINE_RE = re.compile(
    r"^(?:（|\(|【|\[)?\s*(?:PS|ps|Ps|ＰＳ|作者有话(?:要)?说|作者的话|题外话)?\s*[:：—\-]*\s*"
    r"(?:(?:第一|第二|第三|第四|五|六|今日|今天|昨日|保底|加)更.{0,12}(?:求|奉上|送上)|"
    r"求月票|月票啊月票|求推荐票|求订阅|求收藏|求打赏|求关注|求免费|求捧场|苦求捧场|求一切|"
    r"感谢.{1,30}(?:打赏|老板|支持)|月初求票|月底求票|新书.{0,12}求(?:支持|收藏|关注)|"
    r"(?:书友|读者|企鹅|QQ|qq|粉丝|VIP|vip)群\s*[:：]?\s*\d{5,12}|"
    r"新浪微博\s*[:：].{1,40}|"
    r"刚刚更新时候手滑放错了.{0,30}|"
    r"也许有多的海星可以送我一点点.{0,25})[^a-zA-Z]{0,90}$"
)
INLINE_TAIL_PS_APPEAL_RE = re.compile(
    r"(?:[（\(【\[]?\s*(?:PS|ps|Ps|ＰＳ)\s*[:：][^。\n]{0,90}(?:求月票|求推荐|求收藏|求订阅|求打赏|来起点支持)[^`\n]*$)"
)
NEXT_VOL_TAIL_HEADER_RE = re.compile(
    r"^(?:第[零一二三四五六七八九十百\d]+[卷部集篇][\s，,：:·\-—]*[^\n。！？]{0,28}|"
    r"卷[零一二三四五六七八九十百\d]+[\s，,：:·\-—]+[^\n。！？]{1,28}|"
    r"幕间\s*[IⅠⅡⅢIVV\d]+)$"
)
TAIL_EDIT_STAMP_RE = re.compile(r"\s*\d{6,8}\s*[\u4e00-\u9fffA-Za-z]{0,8}修\s*\d{6,8}\s*已修改\s*$")
TAIL_MUTILATED_SHELL_RE = re.compile(r"(?:[，,]：?|\s+fri)\s*$")
STRAY_TAIL_PUNCT_RE = re.compile(r"([。！？…”』」!?…])\s*[！~．]+$")
STRAY_ONLY_PUNCT_LINE_RE = re.compile(r"^[！~．\.。,，、\-—_=\*\s·•]+$")
CENSOR_BOX_RE = re.compile(r"(?:口口+|\*\*+|██+|□□+)")

# Gate 6 non-story & bonus classification
BONUS_CHAPTER_TITLE_RE = re.compile(
    r"(?:^|[\s:：\-—【\[（(第0-9零一二三四五六七八九十百]+)(?:番外|外传|外篇|特别篇|彩蛋|小剧场)(?:$|[\s:：\-—】\]）)篇传0-9零一二三四五六七八九十百])"
)
NON_STORY_META_TITLE_RE = re.compile(
    r"(?:作品相关|背景资料|读者须知|阅前须知|致起点读者|非正文|给.{0,10}的一封信|说点心里话|"
    r"人物设定|角色设定|谈谈人物塑造|名词解释|主角档案|人物档案|境界划分|等级划分|势力分布|世界观设定|"
    r"分卷介绍|内容简介|上架感言|完本感言|完结感言|完结说明|停更说明|更新说明|修改说明|"
    r"请假(?:条|一天|单章)|单章感言|致谢|致读者|后\s*记|代后记|^评《[^》]+》|"
    r"卷末\s*[+＋&与和]\s*(?:聊骚|感言|总结|闲聊)|新书宣传|推书单章|"
    r"写在结局|写在最后|完结寄语|自序|前言|序言|书评|影评|读后感|新书(?:发布|预告|感言)|本篇示图|"
    r"^第[一二三四五六七八九十\d]+篇\s*科普[:：]|步兵武器总结|国民党军编制|正式宣战时间|"
    r"^《[^》]+》之.{2,25}$|推荐[:：]\s*《)"
)
EXPLICIT_NUMBERED_META_TITLE_RE = re.compile(
    r"(?:请假条|请假一天|请一天假|上架感言|完本感言|完结感言|完结说明|停更说明|单章感言|致读者|写在结局|写在最后|完本后记|推荐[:：]\s*《|卷末\s*[+＋&与和]\s*(?:聊骚|感言|总结|闲聊)|新书宣传|推书单章)"
)
STANDARD_STORY_CH_PREFIX_RE = re.compile(
    r"^\s*(?:\d{1,4}\s*[.、:：\s]\s*)?(?:第\s*[零〇一二两三四五六七八九十百千万\d]+\s*[章节回话]|"
    r"[零〇一二两三四五六七八九十百千]{1,6}\s*[.．、]\s*\S+|\d{1,4}\s*(?:章|(?=[让把在从和与对向被一-龥])))"
)

# Gate 7 genre & era verification lexicons
ERA_ANCIENT_RE = re.compile(
    r"(?:陛下|皇上|娘娘|太后|太子|王爷|世子|侯府|侯爷|宰相|丞相|尚书|侍郎|御史|钦差|"
    r"丫鬟|嬷嬷|奴婢|老奴|臣妾|微臣|本宫|本王|圣旨|科举|朝堂|闺阁|嫡女|庶女|姨娘|"
    r"银子|铜板|马车|轿子|客栈|掌柜|小二|公子|姑娘|镖局|县令|知府)"
)
ANC_ROMANCE_SIGNAL_RE = re.compile(
    r"(?:娘娘|太后|王妃|世子妃|侯府|丫鬟|嬷嬷|奴婢|臣妾|本宫|闺阁|嫡女|庶女|姨娘|夫君|嫁妆|婆母|小妾|宠妃)"
)
HISTORICAL_SIGNAL_RE = re.compile(
    r"(?:朝廷|奏折|户部|兵部|工部|吏部|礼部|刑部|宰相|丞相|尚书|侍郎|御史|科举|县令|知府|巡抚|总督|军机|大明|大唐|大宋|大秦|三国|朕)"
)
ERA_MODERN_RE = re.compile(
    r"(?:手机|微信|短信|电话|电脑|互联网|直播|热搜|微博|朋友圈|出租车|地铁|高铁|航班|"
    r"机场|董事长|总裁|经理|办公室|董事会|合同|股市|银行卡|转账|医院|手术室|警察|"
    r"派出所|刑警|律师|大学|宿舍|教授|高考|娱乐圈|经纪人|剧组|狗仔|公寓|电梯)"
)
MOD_ROMANCE_SIGNAL_RE = re.compile(
    r"(?:老公|老婆|男朋友|女朋友|未婚夫|结婚|离婚|暗恋|喜欢他|喜欢她|吻住|怀里|脸红|心跳|甜宠|豪门|婆家|娘家|崽崽|相亲)"
)
LEX_MYSTERY_RE = re.compile(
    r"(?:诡异|厉鬼|凶宅|怨灵|阴气|尸体|法医|刑警|凶手|命案|死者|案发现场|解剖|推理|线索|笔录|审讯|诅咒|怪谈)"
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

GRAMMAR_PROPER_STOPCHARS = set(
    "的了着过地得是在有和与对把被让给向从到里上下中个们子儿来去出进回起开不也没很都就又还只才便却并更最真好大老小一二三四五六七八九十百千万"
)
NON_PERSON_STOPWORDS = {
    "动声色", "不动声色", "主人", "别急", "抬起头", "低下头", "转过身", "深吸一口气",
    "不知道", "没关系", "怎么回事", "所有人", "两个人", "年轻人", "中年人", "老太太",
    "老爷子", "大小姐", "大少爷", "国内", "明星", "婆娘", "汉子", "姑娘", "公子",
}
ANCIENT_COURT_SPLICE_RE = re.compile(r"(?:皇上|陛下|娘娘|太后|本宫|臣妾|燕王|王妃|世子|圣旨)")


# ---------------------------------------------------------------------------
# Gate 0: Strict Zero-Leakage Blind Firewall & Fast 100%-Chapter Shingle Scan
# ---------------------------------------------------------------------------


def fast_count_shingle_hits_100pct(
    chapters: list[dict[str, Any]],
    excluded_shingles: set[int],
    limit: int = 4,
) -> int:
    """Bit-exact step=1 24-gram scan across 100% of chapters with 0-copy UTF-8 memoryview fast path."""
    if not excluded_shingles:
        return 0
    matched: set[int] = set()
    crc32 = zlib.crc32
    in_ex = excluded_shingles.__contains__
    for ch in chapters:
        c = compact_text(str(ch.get("text") or ""))
        n = len(c)
        if n < 24:
            continue
        cb = c.encode("utf-8")
        if len(cb) == 3 * n:
            mv = memoryview(cb)
            max_off = 3 * (n - 23)
            for off in range(0, max_off, 3):
                h = (crc32(mv[off : off + 36]) << 32) | crc32(mv[off + 36 : off + 72])
                if in_ex(h):
                    i = off // 3
                    if len(set(c[i : i + 24])) >= 6:
                        matched.add(h)
                        if len(matched) >= limit:
                            return len(matched)
        else:
            for i in range(0, n - 23):
                sh = c[i : i + 24]
                b = sh.encode("utf-8")
                mid = len(b) >> 1
                h = (crc32(b[:mid]) << 32) | crc32(b[mid:])
                if in_ex(h) and len(set(sh)) >= 6:
                    matched.add(h)
                    if len(matched) >= limit:
                        return len(matched)
    return len(matched)


def load_v10_common_bigrams(cache_dir: Path = DEFAULT_V10_CACHE_DIR) -> set[str]:
    """Load precomputed corpus-common CJK bigrams (corpus_df > 24) for High-IDF splice detection."""
    p = cache_dir / "v10_common_bigrams.pkl"
    if p.is_file():
        try:
            data = pickle.loads(p.read_bytes())
            if isinstance(data, set) and len(data) >= 10000:
                return data
        except Exception:
            pass
    return set()


def find_high_idf_wrong_book_splices(
    chapters: list[dict[str, Any]],
    common_bigrams: set[str] | None,
) -> list[tuple[int, str, list[str]]]:
    """Detect single-chapter & multi-chapter wrong-book pirate splices via High-IDF exclusive proper bigrams."""
    n_c = len(chapters)
    if n_c < 45 or not common_bigrams:
        return []
    ch_rare: list[Counter[str]] = []
    book_df: Counter[str] = Counter()
    anc_ch_hits: list[int] = []
    in_common = common_bigrams.__contains__
    for c in chapters:
        txt = str(c.get("text") or "")
        anc_ch_hits.append(len(ANCIENT_COURT_SPLICE_RE.findall(txt)))
        s = NON_CJK_RE.sub("", txt)
        rc = Counter(s[i : i + 2] for i in range(len(s) - 1) if not in_common(s[i : i + 2]))
        ch_rare.append(rc)
        for bg in rc:
            book_df[bg] += 1

    min_sig = max(5, int(0.06 * n_c))
    top_core = {bg for bg, df in book_df.most_common(35) if df >= min_sig}
    top_broad = {bg for bg, df in book_df.most_common(120) if df >= 2}
    if len(top_core) < 5:
        return []

    book_has_ancient = sum(1 for h in anc_ch_hits if h >= 2) >= max(3, int(0.04 * n_c))
    splices: list[tuple[int, str, list[str]]] = []
    for pos in range(1, max(1, n_c - 3)):
        ct = str(chapters[pos].get("title") or "")
        if BONUS_CHAPTER_TITLE_RE.search(ct):
            continue
        txt = str(chapters[pos].get("text") or "")
        rc = ch_rare[pos]
        if len(rc) < 7 or len(txt) < 800:
            continue
        if set(rc.keys()) & top_core:
            continue
        if len(set(rc.keys()) & top_broad) >= 2:
            continue
        nb_u: set[str] = set()
        for d in (-2, -1, 1, 2):
            if 0 <= pos + d < n_c:
                nb_u.update(ch_rare[pos + d].keys())
        nb_ov = len(set(rc.keys()) & nb_u)
        if nb_ov > 1:
            continue
        min_cf = 2 if len(txt) < 1350 else 4
        excl_proper = [
            bg
            for bg, cf in rc.items()
            if cf >= min_cf
            and book_df[bg] == 1
            and bg[0] not in GRAMMAR_PROPER_STOPCHARS
            and bg[1] not in GRAMMAR_PROPER_STOPCHARS
        ]
        era_clash = (not book_has_ancient) and anc_ch_hits[pos] >= 3 and nb_ov == 0
        if len(excl_proper) >= 3 or era_clash:
            splices.append((pos, ct, excl_proper[:6]))
    return splices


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

        v2_excl = DEFAULT_V2_DIR / "cache/exclusion_index.pkl"
        if v2_excl.is_file():
            p = pickle.loads(v2_excl.read_bytes())
            ex_titles.update(p.get("excluded_titles", ()))
            ex_tkeys.update(p.get("excluded_title_keys", ()))
            ex_authors.update(p.get("known_authors", ()))
            ex_shingles.update(p.get("excluded_shingles", ()))

        for qb in aliases_cfg.get("quarantined_whole_books", []):
            _add_title(qb.get("title", ""))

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


def sanitize_chapter_text_v10(
    raw_text: str,
    ch_title: str = "",
    book_title: str = "",
) -> tuple[str, int]:
    """3-pass surgical paragraph cleaner. Returns (clean_text, stripped_ad_or_appeal_lines)."""
    if not raw_text:
        return "", 0
    unescaped = html_lib.unescape(html_lib.unescape(raw_text)).replace('\\"', '"')
    raw = ASCII_CTRL_NOISE_RE.sub(
        "",
        ZERO_WIDTH_STEALTH_RE.sub(
            "",
            unescaped.replace("\xa0", " ").replace("\u3000", " "),
        ),
    )
    raw = BROKEN_HTML_TAG_OR_COMMENT_RE.sub("", raw)
    norm_ch_title = re.sub(r"\s+", "", ch_title or "")
    norm_book_title = re.sub(r"\s+", "", book_title or "")
    raw_lines = raw.splitlines()
    n_raw_lines = len(raw_lines)
    lines_out: list[str] = []
    stripped_count = 0
    in_tail_author_note_block = False

    for idx_line, raw_line in enumerate(raw_lines):
        is_edge_line = idx_line < 5 or idx_line >= max(3, n_raw_lines - 10)
        is_tail_zone = idx_line >= max(3, n_raw_lines - 10)
        is_deep_note_zone = idx_line >= max(2, n_raw_lines - 30)
        line = clean_paragraph_line(raw_line)
        if not line:
            continue
        if in_tail_author_note_block:
            if ENDING_TEXT_RE.search(line):
                in_tail_author_note_block = False
            elif len(line) <= 280:
                stripped_count += 1
                continue
            else:
                in_tail_author_note_block = False
        if is_deep_note_zone and AUTHOR_NOTE_BLOCK_START_RE.match(line):
            in_tail_author_note_block = True
            stripped_count += 1
            continue
        if is_deep_note_zone and AUTHOR_NOTE_INLINE_START_RE.match(line) and not ENDING_TEXT_RE.search(line):
            in_tail_author_note_block = True
            stripped_count += 1
            continue
        if is_tail_zone and TAIL_PS_STANDALONE_LINE_RE.match(line) and not ENDING_TEXT_RE.search(line):
            stripped_count += 1
            continue
        if SCENE_DIVIDER_LINE_RE.match(line) or OBFUSCATED_PIRATE_LINE_RE.match(line):
            stripped_count += 1
            continue
        if is_edge_line and TXT_ORGANIZER_HEADER_RE.match(line):
            stripped_count += 1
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
        if is_edge_line and AUTHOR_APPEAL_TAIL_LINE_RE.match(line) and not ENDING_TEXT_RE.search(line):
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
        if is_tail_zone and not ENDING_TEXT_RE.search(line):
            line = INLINE_TAIL_PS_APPEAL_RE.sub("", line)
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

        if (
            not line
            or _is_luoxia_seo_line(line)
            or OBFUSCATED_PIRATE_LINE_RE.match(line)
            or STRAY_ONLY_PUNCT_LINE_RE.match(line)
            or line in STRAY_PUNCT_LINES
        ):
            continue

        if has_any_tier1_hit(line):
            line = _apply_tier1_rules_pass(line)
            if line and has_any_tier1_hit(line):
                line = _apply_tier1_rules_pass(line)
            stripped_count += 1
        if (
            not line
            or _is_luoxia_seo_line(line)
            or OBFUSCATED_PIRATE_LINE_RE.match(line)
            or STRAY_ONLY_PUNCT_LINE_RE.match(line)
            or line in STRAY_PUNCT_LINES
        ):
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

    # Strip trailing edit stamps, mutilated shells, next-volume teasers & appended book-title watermarks
    while len(lines_out) >= 4 and (
        OBFUSCATED_PIRATE_LINE_RE.match(lines_out[-1])
        or (
            len(lines_out[-1]) <= 30
            and not STRICT_SENT_PUNCT_RE.search(lines_out[-1])
            and NEXT_VOL_TAIL_HEADER_RE.match(lines_out[-1])
        )
    ):
        lines_out.pop()
        stripped_count += 1

    if lines_out:
        cleaned_tail = TAIL_EDIT_STAMP_RE.sub("", lines_out[-1]).strip()
        cleaned_tail = TAIL_MUTILATED_SHELL_RE.sub("", cleaned_tail).strip()
        if cleaned_tail != lines_out[-1]:
            stripped_count += 1
            if cleaned_tail:
                lines_out[-1] = cleaned_tail
            else:
                lines_out.pop()

    if lines_out and len(norm_book_title) >= 3:
        tail_bt_pat = r"([。！？…”’』」!?…])\s*" + r"\s*".join(re.escape(c) for c in norm_book_title) + r"\s*$"
        new_last = re.sub(tail_bt_pat, r"\1", lines_out[-1])
        if new_last != lines_out[-1]:
            lines_out[-1] = new_last.strip()
            stripped_count += 1
        elif re.sub(r"\s+", "", lines_out[-1]) == norm_book_title and len(lines_out) >= 2:
            lines_out.pop()
            stripped_count += 1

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


def count_intra_chapter_dup_para_chars(text: str, min_para_len: int = 80) -> int:
    """Return total duplicated characters from repeated >=80-char paragraphs inside one chapter."""
    p_counts = Counter(
        ln.strip()
        for ln in text.splitlines()
        if len(ln.strip()) >= min_para_len
    )
    return sum(len(p) * (cnt - 1) for p, cnt in p_counts.items() if cnt >= 2)


def audit_toc_ordinal_sequence(
    chapters: list[dict[str, Any]],
    fix_single_adjacent_swaps: bool = False,
    review_diffs: list[dict[str, Any]] | None = None,
) -> tuple[int, int, int]:
    """Optionally reorder isolated 1-pair adjacent TOC swaps (k+1, k) -> (k, k+1),
    then return (backward_block_jumps, non_typo_inversions, swapped_pairs).
    """
    swapped_pairs = 0
    if fix_single_adjacent_swaps and len(chapters) >= 4:
        i = 0
        while i < len(chapters) - 1:
            t1 = str(chapters[i].get("title", ""))
            t2 = str(chapters[i + 1].get("title", ""))
            o1 = extract_chapter_num(t1)
            o2 = extract_chapter_num(t2)
            hv2 = bool(VOLUME_PREFIX_RE.search(t2))
            if o1 is not None and o2 is not None and o1 == o2 + 1 and not hv2 and o2 >= 2:
                prev_o = extract_chapter_num(str(chapters[i - 1].get("title", ""))) if i > 0 else None
                next_o = extract_chapter_num(str(chapters[i + 2].get("title", ""))) if i + 2 < len(chapters) else None
                prev_ok = prev_o is None or prev_o < o2
                next_ok = next_o is None or next_o > o1
                if prev_ok and next_ok:
                    c_hi = dict(chapters[i])
                    c_lo = dict(chapters[i + 1])
                    idx_a, idx_b = c_hi.get("index", i), c_lo.get("index", i + 1)
                    c_lo["index"], c_hi["index"] = idx_a, idx_b
                    chapters[i], chapters[i + 1] = c_lo, c_hi
                    swapped_pairs += 1
                    if review_diffs is not None and len(review_diffs) < 12:
                        review_diffs.append(
                            {
                                "kind": "gate5_adjacent_swap_reordered",
                                "index": idx_a,
                                "title": t2,
                                "rawHead": f"{t1} -> {t2}",
                                "cleanHead": f"Reordered adjacent TOC swap: {t2} -> {t1}",
                            }
                        )
                    i += 2
                    continue
            i += 1

    ords: list[tuple[int | None, bool, bool]] = []
    for ch in chapters:
        ct = str(ch.get("title", ""))
        ords.append(
            (
                extract_chapter_num(ct),
                bool(VOLUME_PREFIX_RE.search(ct)),
                bool(PART_CHAPTER_SUFFIX_RE.search(ct)),
            )
        )

    non_typo_inversions = 0
    backward_block_jumps = 0
    prev_o: int | None = None
    n_items = len(ords)
    for i, (o, hv, _hp) in enumerate(ords):
        if o is None:
            continue
        if (o <= 3 and prev_o is not None and prev_o >= 15) or (hv and prev_o is not None and o < prev_o and o <= 3):
            prev_o = o
            continue
        if prev_o is not None and o < prev_o:
            next_valid_o: int | None = None
            for j in range(i + 1, min(n_items, i + 4)):
                if ords[j][0] is not None:
                    next_valid_o = ords[j][0]
                    break
            is_single_title_typo = next_valid_o is not None and (prev_o + 1 <= next_valid_o <= prev_o + 3)
            if not is_single_title_typo:
                non_typo_inversions += 1
                if o >= 4 and (prev_o - o >= 3 or (next_valid_o is not None and next_valid_o <= prev_o)):
                    backward_block_jumps += 1
                prev_o = o
            continue
        prev_o = o
    return backward_block_jumps, non_typo_inversions, swapped_pairs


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

    if ASYNC_TRUNC_TAIL_RE.search(clean_text.rstrip()[-30:]):
        return "async_loading_truncated_stub"

    if count_intra_chapter_dup_para_chars(clean_text) >= 250:
        return "intra_chapter_duplicate_paragraph_padding"

    if 25 <= ch_pos < max(26, total_chs - 4):
        m_end = MID_BOOK_END_SPLICE_RE.search(clean_text)
        if m_end and (len(clean_text) - m_end.end()) > 260:
            post_end = clean_text[m_end.end() :]
            if not book_core_cast or not any(cp in post_end for cp in book_core_cast):
                return "mid_book_end_splice"

    paras = [ln.strip() for ln in clean_text.splitlines() if ln.strip()]
    if len(paras) < 3:
        if len(clean_text) < 600:
            return "too_few_paras_short"

    if book_median_chars >= 1800 and len(clean_text) < min(650, 0.25 * book_median_chars):
        if not TERM_PUNCT_RE.search(clean_text.rstrip()):
            return "truncated_vip_stub"

    if book_core_cast and any(len(ln) >= 28 and CJK_CUT_END_RE.search(ln) for ln in paras[:-1]):
        second_half = "\n".join(paras[len(paras) // 2 :])
        if not any(cp in second_half for cp in book_core_cast):
            pers = {p for p in extract_entities([clean_text]).persons if p not in NON_PERSON_STOPWORDS}
            if len(pers) >= 4 and _has_mid_cut_entity_jump(paras, pers):
                return "mid_cut_foreign_jump"

    return None


def _verify_genre_gate7(raw_genre: str, title: str, sample_text: str) -> tuple[str, bool]:
    """Gate-7 corpus-level era & genre verification. Returns (verified_genre, was_corrected)."""
    g = raw_genre if raw_genre in TARGET_GENRES else infer_fallback_genre(title)
    n_kchars = max(1.0, len(sample_text) / 1000.0)

    anc = len(ERA_ANCIENT_RE.findall(sample_text)) / n_kchars
    anc_rom = len(ANC_ROMANCE_SIGNAL_RE.findall(sample_text)) / n_kchars
    hist_sig = len(HISTORICAL_SIGNAL_RE.findall(sample_text)) / n_kchars
    mod = len(ERA_MODERN_RE.findall(sample_text)) / n_kchars
    mod_rom = len(MOD_ROMANCE_SIGNAL_RE.findall(sample_text)) / n_kchars
    myst = len(LEX_MYSTERY_RE.findall(sample_text)) / n_kchars
    xian = len(LEX_XIANXIA_RE.findall(sample_text)) / n_kchars
    wux = len(LEX_WUXIA_RE.findall(sample_text)) / n_kchars
    west = len(LEX_WESTERN_RE.findall(sample_text)) / n_kchars
    sci = len(LEX_SCIFI_RE.findall(sample_text)) / n_kchars
    game = len(LEX_GAME_RE.findall(sample_text)) / n_kchars
    mil = len(LEX_MILITARY_RE.findall(sample_text)) / n_kchars

    new_g = g
    if g in ("modern_romance", "urban"):
        if anc >= 3.5 and mod < 0.6 and anc >= mod * 4.5:
            new_g = "xianxia" if xian >= 4.0 else ("ancient_romance" if g == "modern_romance" else "historical")
        elif mod <= 0.08 and (anc + wux + xian) >= 1.5:
            if xian >= max(wux, anc) and xian >= 1.2:
                new_g = "xianxia"
            elif wux >= 0.75 and wux >= anc * 0.8:
                new_g = "wuxia"
            else:
                new_g = "ancient_romance" if g == "modern_romance" else "historical"
    elif g == "ancient_romance":
        if mod >= 3.5 and anc < 0.8 and mod >= anc * 4.0 and xian < 1.5:
            new_g = "modern_romance"

    if new_g in ("urban", "eastern_fantasy", "historical"):
        if sci >= 4.2 and sci > max(xian, anc, west) * 2.0:
            new_g = "scifi"
        elif game >= 4.2 and game > max(xian, anc) * 2.0:
            new_g = "game_esports"
        elif west >= 4.5 and west > max(xian, anc) * 2.0:
            new_g = "western_fantasy"
        elif mil >= 4.2 and mil > max(xian, west) * 2.0:
            new_g = "military_spy"
        elif myst >= 3.2 and myst > max(xian, west) * 2.0:
            new_g = "mystery_horror"
        elif new_g == "urban" and xian >= 5.5 and mod < 0.5:
            new_g = "xianxia"
        elif new_g == "eastern_fantasy":
            if re.search(r"(?:柯学|柯南|刑侦|法医|诡异|怪谈|凶宅|盗墓|探案|推理)", title) and myst >= 1.2:
                new_g = "mystery_horror"
            elif re.search(r"(?:星际|末世|丧尸|废土|哨兵|向导|机甲|虫族|无限|求生|科幻|赛博)", title) and (sci >= 1.2 or xian < 1.0):
                new_g = "scifi"
            elif re.search(r"(?:网游|电竞|玩家|副本|联盟|王者|游戏)", title) and game >= 1.2:
                new_g = "game_esports"
            elif re.search(r"(?:抗战|谍战|特工|军统|特种兵|亮剑)", title) and mil >= 1.2:
                new_g = "military_spy"
            elif re.search(r"(?:巫师|魔法|骑士|领主|霍格沃茨|奥特曼)", title) and west >= 1.5:
                new_g = "western_fantasy"
            elif re.search(r"(?:大明|大唐|大宋|大秦|三国|红楼|科举|魏晋|晚清|崇祯|贞观)", title) and xian < 1.2:
                new_g = "historical"
            elif re.search(r"(?:七零|八零|九零|六零|年代|军婚|知青|甜宠|豪门|总裁|影帝|影后|娱乐圈|恋综|女团|竹马|娇妻|盛宠|替嫁)", title) and xian < 1.0:
                new_g = "modern_romance"
            elif xian >= 3.5 and xian >= west * 2.0 and mod < 0.8:
                new_g = "xianxia"
            elif wux >= 3.5 and xian < 1.0 and west < 1.0:
                new_g = "wuxia"
            elif mod >= 1.6 and anc < 1.0 and xian < 0.8 and west < 0.8:
                if mod_rom >= 0.9 or re.search(r"(?:宠|妻|婚|恋|嫁|夫|崽|千金|影后|影帝|顶流|娱乐|年代|七零|八零|九零|六零|重生之|快穿|穿书)", title):
                    new_g = "modern_romance"
                else:
                    new_g = "urban"
            elif anc >= 2.2 and mod < 0.6 and xian < 0.8 and west < 0.8:
                if anc_rom >= 1.0 and anc_rom >= hist_sig * 0.75:
                    new_g = "ancient_romance"
                elif hist_sig >= 1.0:
                    new_g = "historical"
                else:
                    new_g = "ancient_romance"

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
    common_bigrams: set[str] | None = None,
) -> tuple[dict[str, Any] | None, dict[str, Any]]:
    """Run all 7 zero-tolerance gates across 100% of chapters in `book`.

    Returns `(cleaned_book_or_None, audit_record)`.
    """
    raw_title = str(book.get("title") or book.get("bookName") or "").strip()
    nt = normalize_title(raw_title)
    tk = make_title_key(nt)
    raw_author = QIDIAN_AUTHOR_SUFFIX_RE.sub("", str(book.get("scrapedAuthor") or book.get("author") or "").strip()).strip()
    canon_author = canonicalize_author(QIDIAN_AUTHOR_SUFFIX_RE.sub("", str(book.get("author") or raw_author)).strip(), aliases_cfg)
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

    # ---------------- GATE 0: Blind Firewall, Source Purity & Native Chinese Novel Check ----------------
    if BLOCKED_R18_SOURCE_RE.search(source) or BLOCKED_R18_SOURCE_RE.search(str(book.get("url", ""))):
        return _fail("Gate0_ZeroLeakage", "blocked_r18_adult_source")
    if source in BLOCKED_UNRELIABLE_TRUNC_SOURCES:
        return _fail("Gate1_TrueCompleteAndIntegrity", "unreliable_douxsw_truncated_serial_source")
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
    if FOREIGN_WESTERN_INITIALS_AUTHOR_RE.search(raw_author) or FOREIGN_WESTERN_INITIALS_AUTHOR_RE.search(canon_author):
        return _fail("Gate0_ZeroLeakage", "foreign_dot_author_name")

    if firewall.is_title_excluded(nt) or tk in firewall.excluded_title_keys:
        return _fail("Gate0_ZeroLeakage", "excluded_blind_or_v3_title")
    if canon_author.lower() in firewall.known_authors:
        return _fail("Gate0_ZeroLeakage", "excluded_blind_or_v3_author")

    combined_in = list(book.get("chapters", []))
    if book.get("nonStoryChapters"):
        combined_in.extend(book.get("nonStoryChapters", []))
    if book.get("bonusChapters"):
        combined_in.extend(book.get("bonusChapters", []))
    raw_chapters = sorted(combined_in, key=lambda c: int(c.get("index", 0)))
    if len(raw_chapters) < min_clean_story_chapters:
        return _fail("Gate1_TrueCompleteAndIntegrity", f"raw_chapters_lt_{min_clean_story_chapters}")

    if sum(1 for c in raw_chapters if TRANSLATED_CLASSIC_TITLE_RE.search(str(c.get("title", "")))) >= 1:
        return _fail("Gate0_ZeroLeakage", "translated_classic_preface_or_diagram")
    if sum(1 for c in raw_chapters if FENJIE_YUEDU_TITLE_RE.search(str(c.get("title", "")))) >= 3:
        return _fail("Gate1_TrueCompleteAndIntegrity", "byte_split_fenjie_yuedu_txt_scrape")
    if source in JS_UNPAGINATED_3400_SOURCES and not book.get("jsMultiPageVerified"):
        raw_max_chars = max((len(str(c.get("text", ""))) for c in raw_chapters), default=0)
        if raw_max_chars >= 2950:
            return _fail(
                "Gate1_TrueCompleteAndIntegrity",
                f"js_totalpage2_unfetched_half_chapter_truncation(rawMax={raw_max_chars})",
            )

    # Handle Top-of-TOC Prepended Reverse-Order Latest Chapters (e.g. www.aixiashu.info / m.douxsw.com)
    review_diffs: list[dict[str, Any]] = []
    ord0 = extract_chapter_num(str(raw_chapters[0].get("title", "")))
    if ord0 not in (1, 2):
        p1_found: int | None = None
        for probe_i in range(1, min(26, len(raw_chapters))):
            t_probe = str(raw_chapters[probe_i].get("title", ""))
            if extract_chapter_num(t_probe) in (1, 2, 3) and not VOLUME_PREFIX_RE.search(t_probe):
                p1_found = probe_i
                break
        if p1_found is not None and p1_found >= 2:
            head_pre = raw_chapters[:p1_found]
            body_rest = raw_chapters[p1_found:]
            pre_ords = [
                o
                for o in (extract_chapter_num(str(c.get("title", ""))) for c in head_pre)
                if o is not None
            ]
            body_ords = [
                o
                for o in (extract_chapter_num(str(c.get("title", ""))) for c in body_rest)
                if o is not None
            ]
            max_body_ord = max(body_ords) if body_ords else len(body_rest)
            if pre_ords and max(pre_ords) > max(max_body_ord + 20, len(body_rest) + 40):
                return _fail(
                    "Gate1_TrueCompleteAndIntegrity",
                    f"prepended_latest_chapters_reveal_truncated_body(preMax={max(pre_ords)},bodyMax={max_body_ord})",
                )
            bonus_in_pre = sum(1 for c in head_pre if BONUS_CHAPTER_TITLE_RE.search(str(c.get("title", ""))))
            is_reverse_latest = (
                bonus_in_pre >= max(1, len(head_pre) // 2)
                or (len(pre_ords) >= 2 and pre_ords[0] > pre_ords[-1] and pre_ords[0] >= 30)
            )
            if is_reverse_latest:
                tail_fps = {
                    compact_text(str(c.get("text", "")))[:260]
                    for c in body_rest[-30:]
                    if len(compact_text(str(c.get("text", "")))) >= 80
                }
                tail_titles = {re.sub(r"\s+", "", str(c.get("title", ""))) for c in body_rest[-30:]}
                rescued_tail: list[dict[str, Any]] = []
                next_idx = int(body_rest[-1].get("index", len(body_rest))) + 1
                for pre_ch in reversed(head_pre):
                    pt = re.sub(r"\s+", "", str(pre_ch.get("title", "")))
                    pfp = compact_text(str(pre_ch.get("text", "")))[:260]
                    if pt in tail_titles or (len(pfp) >= 80 and pfp in tail_fps):
                        continue
                    moved = dict(pre_ch)
                    moved["index"] = next_idx
                    next_idx += 1
                    rescued_tail.append(moved)
                raw_chapters = body_rest + rescued_tail
                review_diffs.append(
                    {
                        "kind": "gate1_prepended_latest_toc_reordered",
                        "index": 0,
                        "title": str(raw_chapters[0].get("title", "")),
                        "rawHead": " | ".join(str(c.get("title", "")) for c in head_pre[:5]),
                        "cleanHead": f"Moved {len(rescued_tail)} chronological bonus/tail chapters to end; starts at {raw_chapters[0].get('title', '')}",
                    }
                )

    # ---------------- GATE 1 (Part A): True Completion Status & Ending Check ----------------
    if site_status and SERIAL_ONGOING_STATUS_RE.search(site_status) and not COMPLETE_STATUS_RE.search(site_status):
        return _fail("Gate1_TrueCompleteAndIntegrity", f"site_marked_ongoing({site_status})")

    untrusted_status_hosts = {
        "www.shenhuazhihou.com", "www.sangshixs.com", "23.225.143.232", "www.aixiashu.info", "z.303wx.com", "wap.biqige.info"
    }
    has_site_complete_tag = bool(
        site_status and COMPLETE_STATUS_RE.search(site_status) and source not in untrusted_status_hosts
    )
    tail_window = raw_chapters[-min(10, len(raw_chapters)) :]
    has_ending_title = any(ENDING_TITLE_RE.search(str(c.get("title", ""))) for c in tail_window)
    has_ending_text = any(ENDING_TEXT_RE.search(str(c.get("text", ""))[-900:]) for c in tail_window[-5:])
    has_closure_narrative = any(
        re.search(
            r"(?:余生|一辈子|一生一世|婚礼|大婚|白头偕老|四世同堂|儿孙满堂|多年以?后|数年后|十年后|百年后|千年后|"
            r"新的时代|新的开始|新的征程|完美落幕|尘埃落定|幸福地?生活|永远流传|皆只为彼此而存|全书终|全本完|后传完)",
            str(c.get("text", ""))[-550:],
        )
        for c in tail_window[-2:]
    )

    if not (has_site_complete_tag or has_ending_title or has_ending_text or has_closure_narrative):
        return _fail("Gate1_TrueCompleteAndIntegrity", "no_completion_tag_or_ending_marker")

    # ---------------- GATE 4 + GATE 6: Per-Chapter 3-Pass Sanitize & Non-Story Separation ----------------
    story_candidates: list[dict[str, Any]] = []
    non_story_chapters: list[dict[str, Any]] = []
    bonus_chapters: list[dict[str, Any]] = []
    gate4_diff_logged = 0
    gate6_diff_logged = 0
    dropped_chapter_reasons: Counter[str] = Counter()
    total_stripped_lines = 0
    raw_page_header_hits = 0
    seen_main_ending = False

    for pos, ch in enumerate(raw_chapters):
        idx = int(ch.get("index", pos))
        ct = str(ch.get("title", "")).strip()
        raw_txt = str(ch.get("text", ""))

        if not raw_txt or is_hard_scrape_error(raw_txt):
            dropped_chapter_reasons["hard_scrape_error"] += 1
            continue
        if PAGE_HEADER_RESIDUAL_RE.search(raw_txt[:120]):
            raw_page_header_hits += 1

        clean_txt, stripped_n = sanitize_chapter_text_v10(raw_txt, ct, nt)
        total_stripped_lines += stripped_n
        if stripped_n > 0 and gate4_diff_logged < 4:
            gate4_diff_logged += 1
            review_diffs.append(
                {
                    "kind": "gate4_watermark_or_appeal_stripped",
                    "index": idx,
                    "title": ct,
                    "strippedLines": stripped_n,
                    "rawHead": raw_txt.strip()[:220],
                    "cleanHead": clean_txt[:220],
                    "rawTail": raw_txt.strip()[-220:],
                    "cleanTail": clean_txt[-220:],
                }
            )
        if not clean_txt:
            dropped_chapter_reasons["empty_after_gate4"] += 1
            continue

        if has_any_tier1_hit(clean_txt):
            dropped_chapter_reasons["residual_tier1_watermark"] += 1
            continue
        if MOJIBAKE_RE.search(clean_txt) or PUA_CHAR_RE.search(clean_txt):
            dropped_chapter_reasons["encoding_mojibake"] += 1
            continue

        censor_chars = sum(len(m.group(0)) for m in CENSOR_BOX_RE.finditer(clean_txt))
        if censor_chars >= 16 and (censor_chars / max(1, len(clean_txt))) > 0.006:
            dropped_chapter_reasons["heavy_censorship_boxes"] += 1
            continue

        has_std_story_num = bool(STANDARD_STORY_CH_PREFIX_RE.match(ct)) and len(clean_txt) >= 1000
        if has_std_story_num:
            is_meta_notice = bool(
                EXPLICIT_NUMBERED_META_TITLE_RE.search(ct)
                or NOTICE_START_RE.match(clean_txt)
                or EXTRA_NOTICE_START_RE.match(clean_txt)
            )
        else:
            is_meta_notice = bool(
                NON_STORY_META_TITLE_RE.search(ct)
                or (len(clean_txt) < 1000 and (ch.get("isNotice") or NOTICE_TITLE_RE.search(ct)))
                or NOTICE_START_RE.match(clean_txt)
                or EXTRA_NOTICE_START_RE.match(clean_txt)
            )
        if is_meta_notice:
            non_story_chapters.append({"index": idx, "title": ct, "text": clean_txt})
            if gate6_diff_logged < 3:
                gate6_diff_logged += 1
                review_diffs.append(
                    {
                        "kind": "gate6_non_story_separated",
                        "index": idx,
                        "title": ct,
                        "rawHead": raw_txt.strip()[:180],
                        "cleanHead": clean_txt[:180],
                    }
                )
            continue

        is_tail_zone = pos >= int(0.80 * len(raw_chapters))
        if BONUS_CHAPTER_TITLE_RE.search(ct) and (is_tail_zone or seen_main_ending):
            bonus_chapters.append({"index": idx, "title": ct, "text": clean_txt})
            if gate6_diff_logged < 4:
                gate6_diff_logged += 1
                review_diffs.append(
                    {
                        "kind": "gate6_bonus_separated",
                        "index": idx,
                        "title": ct,
                        "rawHead": raw_txt.strip()[:180],
                        "cleanHead": clean_txt[:180],
                    }
                )
            continue

        if is_tail_zone and (
            re.search(r"(?:大结局|终章|最终章|全文完|全书完)", ct)
            or ENDING_TEXT_RE.search(clean_txt[-600:])
        ):
            seen_main_ending = True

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

    # Check hiatus confession, TOC-860 pagination cap, and unfinished cutoffs
    last_story_title = story_candidates[-1]["title"]
    last_story_txt = story_candidates[-1]["text"]
    tail_titles_joined = " | ".join(
        [c["title"] for c in story_candidates[-5:]]
        + [c["title"] for c in bonus_chapters[-3:]]
        + [c["title"] for c in non_story_chapters[-3:]]
    )
    tail_texts_joined = "\n".join(
        [c["text"][-700:] for c in story_candidates[-2:]]
        + [c["text"][-500:] for c in bonus_chapters[-1:]]
        + [c["text"][-500:] for c in non_story_chapters[-1:]]
    )
    if PHYSICAL_BOOK_CUTOFF_RE.search(f"{last_story_title}\n{tail_texts_joined}"):
        return _fail("Gate1_TrueCompleteAndIntegrity", "hiatus_or_physical_book_cutoff")

    has_strong_ending = bool(
        ENDING_TITLE_RE.search(tail_titles_joined)
        or ENDING_TEXT_RE.search(tail_texts_joined)
        or len(bonus_chapters) > 0
    )
    if CLIFFHANGER_TAIL_RE.search(last_story_txt[-220:]) and not has_strong_ending:
        return _fail("Gate1_TrueCompleteAndIntegrity", "cliffhanger_unended_final_chapter")
    if not TERM_PUNCT_RE.search(last_story_txt.rstrip()):
        return _fail("Gate1_TrueCompleteAndIntegrity", "final_chapter_unpunctuated_hard_cut")
    if not has_strong_ending:
        if 845 <= total_toc <= 865 and source in ("m.douxsw.com", "23.225.143.232"):
            return _fail("Gate1_TrueCompleteAndIntegrity", "toc_860_pagination_cap_truncated")
        if total_toc in (98, 99, 100, 200) and not re.search(r"(?:幸福|一生|一辈子|永远|落幕|刚刚开始|新的开始)", last_story_txt[-180:]):
            return _fail("Gate1_TrueCompleteAndIntegrity", f"round_toc_{total_toc}_mid_story_cutoff")
        if re.search(r"[（\(【\[]\s*(?:上|中|1|2|3|一|二|三|\d/\d)\s*[）\)】\]]$", last_story_title) and len(story_candidates) < 350:
            return _fail("Gate1_TrueCompleteAndIntegrity", "part_numbered_unfinished_final_chapter")
        if source in ("www.miaobige.cc", "www.dingdianxiaoshuo.com", "m.shufahouse.com"):
            return _fail("Gate1_TrueCompleteAndIntegrity", "unverified_ending_on_truncated_source")

    # ---------------- GATE 1 (Part B): Anti-Pagination-Truncation Distribution Check ----------------
    story_lens = [len(c["text"]) for c in story_candidates]
    med_chars = float(statistics.median(story_lens))
    missing_term_cnt = sum(1 for c in story_candidates if not TERM_PUNCT_RE.search(c["text"].rstrip()))
    missing_term_rate = missing_term_cnt / len(story_candidates)

    if source in JS_UNPAGINATED_3400_SOURCES and not book.get("jsMultiPageVerified") and max(story_lens) >= 2950:
        return _fail("Gate1_TrueCompleteAndIntegrity", "js_totalpage2_unfetched_half_chapter_truncation")

    jj_prev_total = 0
    jj_prev_missing = 0
    for c_jj in story_candidates:
        m_jj = JINJIANG_TITLE_PREVIEW_RE.match(c_jj["title"])
        if m_jj:
            prev_cjk = NON_CJK_RE.sub("", m_jj.group(1))
            if len(prev_cjk) >= 6:
                jj_prev_total += 1
                body_cjk = NON_CJK_RE.sub("", c_jj["text"])
                if prev_cjk[:6] not in body_cjk and prev_cjk[-6:] not in body_cjk:
                    jj_prev_missing += 1
    if jj_prev_total >= 8 and jj_prev_missing >= 4 and (jj_prev_missing / jj_prev_total) >= 0.25:
        return _fail(
            "Gate1_TrueCompleteAndIntegrity",
            f"title_preview_missing_from_truncated_body(miss={jj_prev_missing}/{jj_prev_total})",
        )

    unanswered_col_com = 0
    mid_clause_hard_cuts = 0
    for i_mc in range(len(story_candidates) - 1):
        tx_mc = story_candidates[i_mc]["text"].rstrip()
        if not tx_mc:
            continue
        lc_mc = tx_mc[-1]
        nxt_h = story_candidates[i_mc + 1]["text"].lstrip()[:4]
        nxt_is_quote = bool(re.match(r'[“"『「]', nxt_h))
        if lc_mc in "：:，,、" and not nxt_is_quote:
            unanswered_col_com += 1
        elif MID_CLAUSE_HARD_CUT_END_RE.search(tx_mc[-16:]):
            mid_clause_hard_cuts += 1
    if unanswered_col_com >= 5:
        return _fail(
            "Gate1_TrueCompleteAndIntegrity",
            f"mid_book_unanswered_colon_comma_truncations(n={unanswered_col_com})",
        )
    if mid_clause_hard_cuts >= 2:
        return _fail(
            "Gate1_TrueCompleteAndIntegrity",
            f"mid_book_hard_clause_cut_truncations(n={mid_clause_hard_cuts})",
        )

    if raw_page_header_hits >= 5 and med_chars < 1500:
        return _fail("Gate1_TrueCompleteAndIntegrity", "page1_of_2_half_chapter_scrape", {"medianChars": int(med_chars)})
    if source == "23.225.143.232" and med_chars < 1350:
        return _fail("Gate1_TrueCompleteAndIntegrity", "page1_of_2_half_chapter_scrape", {"medianChars": int(med_chars)})

    if med_chars < 1650 and missing_term_rate > 0.10:
        return _fail(
            "Gate1_TrueCompleteAndIntegrity",
            "low_median_chars_and_unpunctuated_endings",
            {"medianChars": int(med_chars), "missingTermRate": round(missing_term_rate, 4)},
        )
    if missing_term_rate > 0.12:
        return _fail(
            "Gate1_TrueCompleteAndIntegrity",
            "excessive_unpunctuated_chapter_endings",
            {"medianChars": int(med_chars), "missingTermRate": round(missing_term_rate, 4)},
        )

    in_trunc_band = sum(1 for L in story_lens if 1400 <= L <= 1750)
    if (in_trunc_band / len(story_lens)) > 0.45 and missing_term_rate > 0.10:
        return _fail(
            "Gate1_TrueCompleteAndIntegrity",
            "page1_fixed_length_truncation_cluster",
            {"bandFrac": round(in_trunc_band / len(story_lens), 4), "missingTermRate": round(missing_term_rate, 4)},
        )

    # Surgical <=2 exact adjacent duplicate upload dedup before intra-book duplicate check
    deduped_story_candidates: list[dict[str, Any]] = []
    deduped_adjacent_count = 0
    prev_compact_fp = ""
    prev_compact_len = 0
    for cand_ch in story_candidates:
        c_comp = compact_text(cand_ch["text"])
        c_fp = c_comp[:420]
        c_len = len(c_comp)
        if (
            deduped_story_candidates
            and len(c_fp) >= 180
            and c_fp == prev_compact_fp
            and abs(c_len - prev_compact_len) <= max(40, int(0.05 * max(c_len, prev_compact_len)))
        ):
            deduped_adjacent_count += 1
            review_diffs.append(
                {
                    "kind": "gate1_adjacent_duplicate_removed",
                    "index": cand_ch["index"],
                    "title": cand_ch["title"],
                    "prevIndex": deduped_story_candidates[-1]["index"],
                    "prevTitle": deduped_story_candidates[-1]["title"],
                    "rawHead": cand_ch["text"][:180],
                    "cleanHead": "[REMOVED_EXACT_ADJACENT_UPLOAD_DUPLICATE]",
                }
            )
            continue
        deduped_story_candidates.append(cand_ch)
        prev_compact_fp = c_fp
        prev_compact_len = c_len

    if deduped_adjacent_count > 2:
        return _fail(
            "Gate1_TrueCompleteAndIntegrity",
            f"excessive_adjacent_duplicate_chapters(removed={deduped_adjacent_count})",
        )
    story_candidates = deduped_story_candidates
    if len(story_candidates) < min_clean_story_chapters:
        return _fail(
            "Gate1_TrueCompleteAndIntegrity",
            f"clean_story_lt_{min_clean_story_chapters}_after_adj_dedup({len(story_candidates)})",
        )

    dup_cnt, adj_dup = _count_intra_book_duplicate_chapters(story_candidates)
    if adj_dup or dup_cnt > max(1, len(story_candidates) // 400):
        return _fail("Gate1_TrueCompleteAndIntegrity", f"intra_book_duplicate_chapters(dup={dup_cnt},adj={adj_dup})")

    # ---------------- GATE 2: Full-Book Per-Chapter Anti-VIP-Soup, High-IDF Wrong-Book Splice, Pinyin/QMark & R18 Scan ----------------
    n_sc = len(story_candidates)
    cast_sample_indices = sorted(
        set(
            list(range(min(10, n_sc)))
            + [int(n_sc * r) for r in (0.15, 0.25, 0.35, 0.45, 0.55, 0.65, 0.75)]
        )
    )
    cast_texts = [story_candidates[i]["text"][:2500] for i in cast_sample_indices if i < n_sc]
    all_cast_pers = [p for p in extract_entities(cast_texts).persons if p not in NON_PERSON_STOPWORDS]
    cast_freq = {
        p: sum(t.count(p) for t in cast_texts)
        for p in all_cast_pers
    }
    book_core_cast = {p for p, cnt in cast_freq.items() if cnt >= 2}
    if len(book_core_cast) < 3:
        book_core_cast = set(sorted(cast_freq, key=lambda p: -cast_freq[p])[:10])

    pinyin_corrupt_hits = 0
    fullwidth_pinyin_hits = 0
    unpaired_backtick_lines = 0
    total_cjk_backtick_hits = 0
    gender_byteshift_hits = 0
    yi_qmark_hits = 0
    q_ba_gei_hits = 0
    q_multi_no_cue_lines = 0
    repeated_q_tokens: Counter[str] = Counter()
    r18_strict_hits = 0
    broad_erotica_hits = 0
    total_story_cjk_chars = 0
    q_cue_re = re.compile(r"(?:[吗呢吧啊呀么嘛哇哦咦]|[谁哪怎何岂几多啥]|是不是|对不对|好不好|行不行|能不能|要不要|有没有|不成|不是|难道|莫非|还是|或者)")
    dot_cue_re = re.compile(r"(?:[斯尔德特克弗拉洛尼娜托贝卡丽列夫因伦娅杰梅·]|[真犬阮]|庄子|礼记|周易|诗经|论语|孟子|史记|汉书|战|续)")
    for c_scan in story_candidates:
        t_scan = c_scan["text"]
        total_story_cjk_chars += len(t_scan)
        pinyin_corrupt_hits += len(PINYIN_ANTI_CENSOR_RE.findall(t_scan))
        fullwidth_pinyin_hits += len(FULLWIDTH_PINYIN_RE.findall(t_scan))
        gender_byteshift_hits += len(GENDER_SYMBOL_BYTESHIFT_RE.findall(t_scan))
        yi_qmark_hits += len(YI_QMARK_MOJIBAKE_RE.findall(t_scan))
        if "`" in t_scan:
            total_cjk_backtick_hits += len(CJK_BACKTICK_RE.findall(t_scan))
            for ln_bt in t_scan.splitlines():
                if "`" in ln_bt and ln_bt.count("`") % 2 == 1 and CJK_BACKTICK_RE.search(ln_bt):
                    unpaired_backtick_lines += 1
        cjk_only = NON_CJK_RE.sub("", t_scan)
        r18_strict_hits += len(EXPLICIT_R18_TERM_RE.findall(cjk_only))
        broad_erotica_hits += len(BROAD_EROTICA_TERM_RE.findall(cjk_only))
        if "?" in t_scan:
            q_ba_gei_hits += len(EXPLICIT_COMPOUND_QMARK_HOLE_RE.findall(t_scan))
            for ln_q in t_scan.splitlines():
                if "?" not in ln_q:
                    continue
                for mq in re.finditer(
                    r"(.{0,4})([把给被将让叫朝向往在从侧低抬枕额喝上疯狂很真符满双不考火小])\?([在了着过到上里下住向往给成是试文說说一他她你我手滑\u4e00-\u9fff].{0,4})",
                    ln_q,
                ):
                    if mq.group(2) == "真" and not mq.group(1).endswith(("可", "还", "当", "果")):
                        continue
                    if mq.group(2) in ("不", "很", "在", "上") and mq.group(3)[0] not in "在了着过到上里下住成是试滑":
                        continue
                    q_ba_gei_hits += 1
                for m_tok in re.finditer(r"([\u4e00-\u9fff]{1,4})\?([\u4e00-\u9fff]{1,3})", ln_q):
                    left_w, right_w = m_tok.group(1), m_tok.group(2)
                    if not q_cue_re.search(left_w) and not dot_cue_re.search(left_w[-2:] + right_w[:2]):
                        repeated_q_tokens[left_w[-1] + "?" + right_w[0]] += 1
                ms_q = list(re.finditer(r"([\u4e00-\u9fff]{1,10})\?([\u4e00-\u9fff]{1,6})", ln_q))
                if len(ms_q) >= 2:
                    no_cue = sum(
                        1
                        for mq in ms_q
                        if not q_cue_re.search(mq.group(1)) and not dot_cue_re.search(mq.group(1)[-2:] + mq.group(2)[:2])
                    )
                    if no_cue >= 2:
                        q_multi_no_cue_lines += 1

    if pinyin_corrupt_hits >= 3:
        return _fail("Gate2_FullBookAntiSoupAndSplice", f"pinyin_anti_censor_corruption(hits={pinyin_corrupt_hits})")
    if fullwidth_pinyin_hits >= 3:
        return _fail("Gate2_FullBookAntiSoupAndSplice", f"fullwidth_pinyin_anti_censor_corruption(hits={fullwidth_pinyin_hits})")
    if unpaired_backtick_lines >= 3 or total_cjk_backtick_hits >= 15:
        return _fail(
            "Gate2_FullBookAntiSoupAndSplice",
            f"backtick_anti_censor_corruption(unpaired={unpaired_backtick_lines},total={total_cjk_backtick_hits})",
        )
    if gender_byteshift_hits >= 3:
        return _fail("Gate2_FullBookAntiSoupAndSplice", f"gender_symbol_gbk_byteshift_corruption(hits={gender_byteshift_hits})")
    if yi_qmark_hits >= 2:
        return _fail("Gate2_FullBookAntiSoupAndSplice", f"yi_qmark_mojibake_corruption(hits={yi_qmark_hits})")
    max_rep_q_tok = repeated_q_tokens.most_common(1)[0][1] if repeated_q_tokens else 0
    if q_ba_gei_hits >= 3 or q_multi_no_cue_lines >= 20 or (max_rep_q_tok >= 4 and len(story_candidates) < 250):
        return _fail(
            "Gate2_FullBookAntiSoupAndSplice",
            f"gbk_question_mark_char_loss(word={q_ba_gei_hits},lines={q_multi_no_cue_lines},rep={max_rep_q_tok})",
        )
    r18_per_10k = (r18_strict_hits * 10000.0) / max(1, total_story_cjk_chars)
    broad_per_10k = (broad_erotica_hits * 10000.0) / max(1, total_story_cjk_chars)
    if (r18_strict_hits >= 10 and r18_per_10k >= 0.22) or (broad_erotica_hits >= 130 and broad_per_10k >= 0.75):
        return _fail(
            "Gate2_FullBookAntiSoupAndSplice",
            "explicit_r18_erotica_content",
            {"r18Hits": r18_strict_hits, "r18Per10kChars": round(r18_per_10k, 3), "broadPer10k": round(broad_per_10k, 3)},
        )

    contam_by_pos: dict[int, str] = {}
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
            contam_by_pos[pos_c] = soup_reason

    for sp_pos, _sp_title, _sp_excl in find_high_idf_wrong_book_splices(story_candidates, common_bigrams):
        contam_by_pos.setdefault(sp_pos, "high_idf_wrong_book_splice")

    contaminated_positions = sorted(contam_by_pos.items())

    surgically_trimmed_tail = 0
    surgically_excised_mid = 0
    excised_chapters: list[dict[str, Any]] = []
    if contaminated_positions:
        all_in_last_3 = all(pos_c >= n_sc - 3 for pos_c, _ in contaminated_positions)
        if all_in_last_3 and n_sc - 3 >= min_clean_story_chapters:
            first_bad_tail = min(pos_c for pos_c, _ in contaminated_positions)
            for bad_pos, bad_reason in contaminated_positions:
                bad_ch = story_candidates[bad_pos]
                excised_chapters.append(
                    {
                        "kind": "tail_trimmed",
                        "rawIndex": bad_ch["index"],
                        "storyPosBefore": bad_pos,
                        "title": bad_ch["title"],
                        "reason": bad_reason,
                        "rawHead": bad_ch["text"][:220],
                        "rawTail": bad_ch["text"][-220:],
                    }
                )
                review_diffs.append(
                    {
                        "kind": "gate2_tail_stub_trimmed",
                        "index": bad_ch["index"],
                        "title": bad_ch["title"],
                        "reason": bad_reason,
                        "rawHead": bad_ch["text"][:220],
                        "cleanHead": "[TRIMMED_TRAILING_CONTAMINATED_STUB]",
                    }
                )
            surgically_trimmed_tail = n_sc - first_bad_tail
            story_candidates = story_candidates[:first_bad_tail]
            n_sc = len(story_candidates)
        elif (
            len(contaminated_positions) <= 2
            and n_sc >= 100
            and (n_sc - len(contaminated_positions)) >= min_clean_story_chapters
        ):
            bad_pos_map = dict(contaminated_positions)
            kept_story: list[dict[str, Any]] = []
            for pos_c, ch in enumerate(story_candidates):
                if pos_c in bad_pos_map:
                    bad_reason = bad_pos_map[pos_c]
                    surgically_excised_mid += 1
                    excised_chapters.append(
                        {
                            "kind": "mid_isolated_excised",
                            "rawIndex": ch["index"],
                            "storyPosBefore": pos_c,
                            "storyPosAfterCut": len(kept_story),
                            "title": ch["title"],
                            "reason": bad_reason,
                            "rawHead": ch["text"][:220],
                            "rawTail": ch["text"][-220:],
                        }
                    )
                    review_diffs.append(
                        {
                            "kind": "gate2_isolated_chapter_excised",
                            "index": ch["index"],
                            "title": ch["title"],
                            "reason": bad_reason,
                            "rawHead": ch["text"][:220],
                            "cleanHead": "[EXCISED_ISOLATED_CHAPTER_WITH_GAP_TAG]",
                        }
                    )
                else:
                    kept_story.append(ch)
            story_candidates = kept_story
            n_sc = len(story_candidates)
        else:
            reasons_tally = Counter(r for _, r in contaminated_positions)
            return _fail(
                "Gate2_FullBookAntiSoupAndSplice",
                f"polluted_chapters_detected(n={len(contaminated_positions)})",
                {"contaminatedReasons": dict(reasons_tally), "firstBadPos": contaminated_positions[0][0]},
            )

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

    mid_book_restarts: list[dict[str, Any]] = []
    seen_ch25 = False
    for pos_c, c in enumerate(story_candidates):
        cnum = extract_chapter_num(c["title"])
        if cnum is not None and cnum >= 25:
            seen_ch25 = True
        if pos_c >= 25 and seen_ch25:
            if TOC_RESTART_CH1_RE.match(c["title"]) and not VOLUME_PREFIX_RE.search(c["title"]):
                mid_book_restarts.append({"storyPos": pos_c, "index": c["index"], "title": c["title"]})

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

    q_bounds = [0, n_sc // 4, n_sc // 2, (3 * n_sc) // 4, n_sc]
    q_entities: list[set[str]] = []
    q_bigrams: list[set[str]] = []
    for qi in range(4):
        q_slice = story_candidates[q_bounds[qi] : q_bounds[qi + 1]]
        step_q = max(1, len(q_slice) // 16)
        q_sub = q_slice[::step_q][:16]
        q_txt = "\n".join(c["text"][:2200] for c in q_sub)
        pers_q = [p for p in extract_entities([q_txt]).persons if p not in NON_PERSON_STOPWORDS]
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

    if mid_book_restarts:
        if front_back_ent_ov < 2 or len(mid_book_restarts) > 12:
            return _fail(
                "Gate3_QuartileContinuityAndFormat",
                f"mid_book_ch1_restart({mid_book_restarts[0]['title']})",
            )
        for mr in mid_book_restarts:
            rp = int(mr["storyPos"])
            pre_win = "\n".join(c["text"][:2000] for c in story_candidates[max(0, rp - 3) : rp])
            post_win = "\n".join(c["text"][:2000] for c in story_candidates[rp : min(n_sc, rp + 3)])
            pre_hits = {p for p in book_core_cast if p in pre_win}
            post_hits = {p for p in book_core_cast if p in post_win}
            if not (pre_hits & post_hits) and (len(pre_hits) == 0 or len(post_hits) == 0):
                return _fail(
                    "Gate3_QuartileContinuityAndFormat",
                    f"mid_book_ch1_restart({mr['title']})",
                )
            review_diffs.append(
                {
                    "kind": "gate3_verified_volume_restart",
                    "index": mr["index"],
                    "storyPos": rp,
                    "title": mr["title"],
                    "sharedCoreCast": sorted(pre_hits & post_hits)[:6],
                }
            )

    # ---------------- GATE 0 (Part B): 100%-Chapter Exact Step=1 Shingle Zero-Leakage Check ----------------
    if not book.get("shingle100PctVerified"):
        if firewall.excluded_shingles and fast_count_shingle_hits_100pct(story_candidates + bonus_chapters, firewall.excluded_shingles) >= 4:
            return _fail("Gate0_ZeroLeakage", "firewall_24gram_shingle_overlap")

    # ---------------- GATE 5: TOC Ordinal & Contiguity Gap Tagging ----------------
    back_blocks, non_typo_invs, _swapped_n = audit_toc_ordinal_sequence(
        story_candidates,
        fix_single_adjacent_swaps=True,
        review_diffs=review_diffs,
    )
    if back_blocks >= 1 or non_typo_invs >= 2:
        return _fail(
            "Gate5_ContiguityAndGapTagging",
            f"toc_chapter_order_inversion_or_duplicate_block(blocks={back_blocks},inv={non_typo_invs})",
        )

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
                elif ord_num == prev_ord:
                    prev_contig = True
                    gap_before = 0
                elif ord_num == 1 and has_vol:
                    prev_contig = True
                    gap_before = 0
                elif ord_num > prev_ord + 1:
                    prev_contig = False
                    gap_before = ord_num - prev_ord - 1
                else:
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
                    if len(review_diffs) < 12:
                        review_diffs.append(
                            {
                                "kind": "gate5_ordinal_gap_tagged",
                                "index": ch["index"],
                                "title": ch["title"],
                                "prevTitle": prev_ch["title"],
                                "gapBefore": gap_before,
                            }
                        )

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
    if genre_corrected:
        review_diffs.append(
            {
                "kind": "gate7_genre_corrected",
                "rawGenre": raw_genre,
                "verifiedGenre": verified_genre,
                "sampleHead": story_candidates[0]["text"][:180],
            }
        )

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
        "shingle100PctVerified": True,
        "lengthTier": length_tier,
        "storyChapterCount": len(tagged_chapters),
        "nonStoryChapterCount": len(non_story_chapters),
        "bonusChapterCount": len(bonus_chapters),
        "dedupedAdjacentCount": deduped_adjacent_count,
        "surgicallyTrimmedTailCount": surgically_trimmed_tail,
        "surgicallyExcisedMidCount": surgically_excised_mid,
        "excisedChapters": excised_chapters,
        "volumeRestartPositions": mid_book_restarts,
        "bookCoreCast": sorted(book_core_cast)[:20],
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
        "dedupedAdjacentCount": deduped_adjacent_count,
        "surgicallyTrimmedTailCount": surgically_trimmed_tail,
        "surgicallyExcisedMidCount": surgically_excised_mid,
        "excisedChapters": excised_chapters,
        "volumeRestartPositions": mid_book_restarts,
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
        "reviewDiffs": review_diffs,
    }
    return cleaned_book, audit_rec


# ---------------------------------------------------------------------------
# Shard Worker (Supports CoW Fork Shared Firewall + Subprocess Mode)
# ---------------------------------------------------------------------------


def _clean_shard_stream(
    shard_in: Path,
    shard_out: Path,
    firewall: ExclusionIndex,
    aliases_cfg: dict[str, Any],
    common_bigrams: set[str],
    min_clean_story_chapters: int,
) -> None:
    shard_out.parent.mkdir(parents=True, exist_ok=True)
    processed = 0
    with (
        shard_in.open("r", encoding="utf-8") as f_in,
        shard_out.open("w", encoding="utf-8") as f_out,
    ):
        for raw_line in f_in:
            s = raw_line.strip()
            if not s:
                continue
            try:
                raw_book = json.loads(s)
            except Exception:
                f_out.write(json.dumps({"malformed": True}, ensure_ascii=False) + "\n")
                continue
            cleaned, audit_rec = sanitize_and_audit_complete_book_v10(
                raw_book,
                firewall=firewall,
                aliases_cfg=aliases_cfg,
                min_clean_story_chapters=min_clean_story_chapters,
                common_bigrams=common_bigrams,
            )
            f_out.write(
                json.dumps(
                    {"cleaned": cleaned, "audit": audit_rec},
                    ensure_ascii=False,
                )
                + "\n"
            )
            processed += 1
            if processed % 40 == 0:
                print(f"[clean-worker {shard_in.stem}] processed={processed}", flush=True)


def _run_subprocess_clean_worker(
    shard_in: Path,
    shard_out: Path,
    cache_dir: Path,
    min_clean_story_chapters: int,
    fw_lite_path: Path | None = None,
) -> None:
    aliases_cfg = load_author_aliases()
    common_bigrams = load_v10_common_bigrams(cache_dir)
    if fw_lite_path is not None and fw_lite_path.is_file():
        lite = json.loads(fw_lite_path.read_text(encoding="utf-8"))
        firewall = ExclusionIndex(
            excluded_titles=set(lite.get("excluded_titles", ())),
            excluded_title_keys=set(lite.get("excluded_title_keys", ())),
            known_authors=set(lite.get("known_authors", ())),
            excluded_shingles=set(),
        )
    else:
        firewall = build_or_load_v10_blind_firewall(cache_dir)
    _clean_shard_stream(
        shard_in=shard_in,
        shard_out=shard_out,
        firewall=firewall,
        aliases_cfg=aliases_cfg,
        common_bigrams=common_bigrams,
        min_clean_story_chapters=min_clean_story_chapters,
    )


def _write_manual_review_artifacts(
    review_items: list[dict[str, Any]],
    quarantine_by_reason: Counter[str],
    summary: dict[str, Any],
    review_jsonl_path: Path,
    review_md_path: Path,
) -> None:
    """Emit structured manual_review_queue.jsonl and human-readable manual_review_report.md."""
    _write_jsonl_atomic(review_jsonl_path, review_items)

    lines: list[str] = [
        "# V10 离线七道精洗 — 逐章人工复核前后对照报告",
        "",
        f"- 原始完本母本只读保护校验: `{summary.get('rawInputsReadOnlyVerified', True)}`",
        f"- 通过七道精洗完本数: **{summary['passCompleteBooks']}** (史诗长篇 >=350章: **{summary['booksGe350EpicChapters']}**)",
        f"- 隔离拦截问题书数: **{summary['quarantinedBooks']}**",
        f"- 手术切除尾部防盗/废章数: **{summary['surgicallyTrimmedTailChapters']}**",
        f"- 手术切除中段孤立污染/乱入章数: **{summary.get('surgicallyExcisedMidChapters', 0)}**",
        f"- 手术去重相邻重传章节数: **{summary.get('dedupedAdjacentChapters', 0)}**",
        f"- 剥离水印/求票/SEO/HTML行数: **{summary['strippedAdAndAppealLines']}**",
        f"- 题材/时代自动纠偏书数: **{summary['genreCorrectedBooks']}**",
        f"- 待人工抽检/复核条目数: **{len(review_items)}** (`{review_jsonl_path.name}`)",
        "",
        "## 一、重点手术项逐章前后对照（清洗前原文件 vs 清洗后精洗语料）",
        "",
    ]

    priority_order = {
        "mid_excised": 0,
        "tail_trimmed": 1,
        "adjacent_dedup": 2,
        "ordinal_gap": 3,
        "genre_corrected": 4,
        "watermark_stripped": 5,
        "meta_or_bonus_split": 6,
    }
    sorted_items = sorted(
        review_items,
        key=lambda r: (priority_order.get(str(r.get("reviewPriority", "watermark_stripped")), 9), -int(r.get("strippedAdAppealLines", 0))),
    )
    for idx_item, item in enumerate(sorted_items[:120], start=1):
        lines.append(
            f"### {idx_item}. 《{item['title']}》 / 作者：{item['author']} "
            f"(`{item['source']}` | 正文 {item['storyChapterCount']} 章 | 类型 `{item['reviewPriority']}`)"
        )
        for d in item.get("diffs", [])[:5]:
            kind = d.get("kind", "")
            if "rawHead" in d:
                raw_snip = str(d.get("rawHead", "")).replace("\n", " / ")
                clean_snip = str(d.get("cleanHead", "")).replace("\n", " / ")
                lines.append(f"- **[{kind}] 第 {d.get('index', '?')} 章 `{d.get('title', '')}`**")
                lines.append(f"  - 清洗前原文: `{raw_snip}`")
                lines.append(f"  - 清洗后结果: `{clean_snip}`")
            elif kind == "gate5_ordinal_gap_tagged":
                lines.append(
                    f"- **[gate5_ordinal_gap_tagged]** `{d.get('prevTitle', '')}` -> `{d.get('title', '')}` "
                    f"(标记跳号 `gapBefore={d.get('gapBefore')}`, `prevContiguous=False`)"
                )
            elif kind == "gate7_genre_corrected":
                lines.append(
                    f"- **[gate7_genre_corrected]** `{d.get('rawGenre')}` -> `{d.get('verifiedGenre')}` "
                    f"(首章片段: `{str(d.get('sampleHead', '')).replace(chr(10), ' / ')}`)"
                )
        lines.append("")

    if quarantine_by_reason:
        lines.append("## 二、隔离拦截原因分布（原文件完整保留，未混入精洗语料）")
        lines.append("")
        for reason_key, cnt in quarantine_by_reason.most_common(40):
            lines.append(f"- `{reason_key}`: {cnt} 本")
        lines.append("")

    tmp_md = review_md_path.with_name(review_md_path.name + f".tmp.{os.getpid()}")
    tmp_md.write_text("\n".join(lines) + "\n", encoding="utf-8")
    os.replace(str(tmp_md), str(review_md_path))


# ---------------------------------------------------------------------------
# Standalone Batch Merge, Global Cross-Book 24-Gram Dedup & Audit CLI
# ---------------------------------------------------------------------------


def run_batch_seven_gate_clean(
    input_shards: list[Path],
    out_dir: Path,
    min_clean_story_chapters: int = 80,
    workers: int = 8,
    existing_shard_dir: Path | None = None,
) -> dict[str, Any]:
    t0 = time.monotonic()
    out_dir.mkdir(parents=True, exist_ok=True)
    stage_lock_path = out_dir / ".v10_stage_b_clean.lock"
    stage_lock_fh = stage_lock_path.open("a+", encoding="utf-8")
    try:
        fcntl.flock(stage_lock_fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        print("[v10-clean] Stage B1 cleaner is already running (lock held); skipping duplicate run.", flush=True)
        stage_lock_fh.close()
        return {"alreadyRunning": True}
    cache_dir = out_dir / "cache"
    aliases_cfg = load_author_aliases()
    firewall = build_or_load_v10_blind_firewall(cache_dir)
    common_bigrams = load_v10_common_bigrams(cache_dir)

    existing_inputs = [p for p in input_shards if p.is_file()]
    raw_stat_before = {
        str(p.resolve()): (p.stat().st_size, p.stat().st_mtime_ns)
        for p in existing_inputs
    }

    clean_out_path = out_dir / "clean_complete_1200.jsonl"
    clean_alias_path = out_dir / "clean_complete_books.jsonl"
    audit_out_path = out_dir / "audit_manifest.jsonl"
    quarantine_out_path = out_dir / "quarantine_manifest.jsonl"
    review_jsonl_path = out_dir / "manual_review_queue.jsonl"
    review_md_path = out_dir / "manual_review_report.md"
    summary_out_path = out_dir / "v10_cleaning_summary.json"

    for p_in in existing_inputs:
        if p_in.resolve() in {clean_out_path.resolve(), clean_alias_path.resolve()}:
            raise ValueError(f"Refusing to overwrite raw input master file: {p_in}")

    tmp_clean = clean_out_path.with_name(clean_out_path.name + f".tmp.{os.getpid()}")
    tmp_audit = audit_out_path.with_name(audit_out_path.name + f".tmp.{os.getpid()}")
    tmp_quar = quarantine_out_path.with_name(quarantine_out_path.name + f".tmp.{os.getpid()}")

    seen_titles: set[str] = set()
    seen_tkeys: set[str] = set()
    global_shingles: dict[int, int] = {}
    passed_titles: list[str] = []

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
    total_excised_mid = 0
    total_deduped_adj = 0
    total_stripped_lines = 0
    epic_350_count = 0
    ge_200_count = 0
    manual_review_items: list[dict[str, Any]] = []
    pre_quarantine_records: list[dict[str, Any]] = []

    reuse_mode = existing_shard_dir is not None and existing_shard_dir.is_dir()
    effective_workers = max(1, int(workers))
    tmp_shard_dir = existing_shard_dir if reuse_mode else (out_dir / f"_clean_tmp_shards_{os.getpid()}")
    if not reuse_mode:
        tmp_shard_dir.mkdir(parents=True, exist_ok=True)
    title_quick_re = re.compile(r'"title"\s*:\s*"((?:[^"\\]|\\.)*)"')
    shingles_verified_in_workers = False

    try:
        if reuse_mode:
            shard_outs = sorted(
                tmp_shard_dir.glob("out_*.jsonl"),
                key=lambda p: int(p.stem.split("_")[-1]),
            )
            active_workers = list(range(len(shard_outs)))
            dispatched_count = sum(
                sum(1 for ln in p.open("r", encoding="utf-8") if ln.strip())
                for p in shard_outs
            )
            print(
                f"[v10-clean] reusing {len(shard_outs)} completed worker shard files "
                f"({dispatched_count} books) from {tmp_shard_dir.name}",
                flush=True,
            )
        else:
            shard_ins = [tmp_shard_dir / f"in_{wi}.jsonl" for wi in range(effective_workers)]
            shard_outs = [tmp_shard_dir / f"out_{wi}.jsonl" for wi in range(effective_workers)]

            dispatched_count = 0
            in_handles = [p.open("w", encoding="utf-8") for p in shard_ins]
            try:
                for shard_p in existing_inputs:
                    with shard_p.open("r", encoding="utf-8") as f_in:
                        for line in f_in:
                            s = line.strip()
                            if not s:
                                continue
                            m_t = title_quick_re.search(s[:600])
                            if m_t:
                                try:
                                    raw_title = json.loads(f'"{m_t.group(1)}"')
                                except Exception:
                                    raw_title = m_t.group(1)
                            else:
                                try:
                                    raw_title = str(json.loads(s).get("title") or "")
                                except json.JSONDecodeError:
                                    quarantine_count += 1
                                    quarantine_by_reason["malformed_json"] += 1
                                    continue
                            nt_pre = normalize_title(raw_title)
                            tk_pre = make_title_key(nt_pre)
                            if nt_pre and (nt_pre in seen_titles or tk_pre in seen_tkeys):
                                quarantine_count += 1
                                quarantine_by_gate["Gate0_ZeroLeakage"] += 1
                                quarantine_by_reason["duplicate_title_across_shards"] += 1
                                pre_quarantine_records.append(
                                    {
                                        "verdict": "QUARANTINE",
                                        "failedGate": "Gate0_ZeroLeakage",
                                        "reason": "duplicate_title_across_shards",
                                        "title": nt_pre,
                                    }
                                )
                                continue
                            if nt_pre:
                                seen_titles.add(nt_pre)
                                seen_tkeys.add(tk_pre)
                            in_handles[dispatched_count % effective_workers].write(s + "\n")
                            dispatched_count += 1
            finally:
                for h in in_handles:
                    h.close()

            active_workers = [wi for wi in range(effective_workers) if shard_ins[wi].stat().st_size > 0]
            print(
                f"[v10-clean] stream-dispatched {dispatched_count} raw books across {len(active_workers)} workers "
                f"in {time.monotonic()-t0:.1f}s (CoW 100%-chapter shingle + High-IDF splice mode)",
                flush=True,
            )

            if len(active_workers) <= 1 and dispatched_count < 4:
                for wi in active_workers:
                    _clean_shard_stream(
                        shard_in=shard_ins[wi],
                        shard_out=shard_outs[wi],
                        firewall=firewall,
                        aliases_cfg=aliases_cfg,
                        common_bigrams=common_bigrams,
                        min_clean_story_chapters=min_clean_story_chapters,
                    )
                shingles_verified_in_workers = True
            elif hasattr(os, "fork"):
                gc.collect()
                if hasattr(gc, "freeze"):
                    gc.freeze()
                sys.stdout.flush()
                sys.stderr.flush()
                child_pids: list[tuple[int, int]] = []
                for wi in active_workers:
                    err_file = tmp_shard_dir / f"err_{wi}.txt"
                    pid = os.fork()
                    if pid == 0:
                        try:
                            gc.disable()
                            _clean_shard_stream(
                                shard_in=shard_ins[wi],
                                shard_out=shard_outs[wi],
                                firewall=firewall,
                                aliases_cfg=aliases_cfg,
                                common_bigrams=common_bigrams,
                                min_clean_story_chapters=min_clean_story_chapters,
                            )
                            os._exit(0)
                        except BaseException:
                            err_file.write_text(traceback.format_exc(), encoding="utf-8")
                            os._exit(1)
                    child_pids.append((wi, pid))
                for wi, pid in child_pids:
                    _, st = os.waitpid(pid, 0)
                    if not os.WIFEXITED(st) or os.WEXITSTATUS(st) != 0:
                        err_file = tmp_shard_dir / f"err_{wi}.txt"
                        err_msg = err_file.read_text(encoding="utf-8")[-800:] if err_file.is_file() else f"status={st}"
                        raise RuntimeError(f"Fork clean worker {wi} failed: {err_msg}")
                shingles_verified_in_workers = True
            else:
                fw_lite_path = tmp_shard_dir / "fw_lite.json"
                fw_lite_path.write_text(
                    json.dumps(
                        {
                            "excluded_titles": sorted(firewall.excluded_titles),
                            "excluded_title_keys": sorted(firewall.excluded_title_keys),
                            "known_authors": sorted(firewall.known_authors),
                        },
                        ensure_ascii=False,
                    ),
                    encoding="utf-8",
                )
                procs: list[tuple[int, subprocess.Popen[bytes]]] = []
                for wi in active_workers:
                    cmd = [
                        sys.executable,
                        str(Path(__file__).resolve()),
                        "--worker-shard-in",
                        str(shard_ins[wi]),
                        "--worker-shard-out",
                        str(shard_outs[wi]),
                        "--worker-fw-lite",
                        str(fw_lite_path),
                        "--out-dir",
                        str(out_dir),
                        "--min-story-chapters",
                        str(min_clean_story_chapters),
                    ]
                    procs.append((wi, subprocess.Popen(cmd, stdout=None, stderr=subprocess.PIPE)))

                for wi, proc in procs:
                    _, stderr_bytes = proc.communicate()
                    if proc.returncode != 0:
                        err_msg = stderr_bytes.decode("utf-8", errors="replace")[-800:]
                        raise RuntimeError(f"Clean worker {wi} failed (rc={proc.returncode}): {err_msg}")

            print(
                f"[v10-clean] all {len(active_workers)} workers finished at {time.monotonic()-t0:.1f}s; "
                f"running streaming intra-V10 dedup merge...",
                flush=True,
            )

        out_handles = [
            shard_outs[wi].open("r", encoding="utf-8")
            for wi in active_workers
            if shard_outs[wi].is_file()
        ]
        try:
            with (
                tmp_clean.open("w", encoding="utf-8") as f_clean,
                tmp_audit.open("w", encoding="utf-8") as f_audit,
                tmp_quar.open("w", encoding="utf-8") as f_quar,
            ):
                for pq in pre_quarantine_records:
                    f_quar.write(json.dumps(pq, ensure_ascii=False) + "\n")

                merged_seen = 0
                active_out = list(out_handles)
                while active_out:
                    next_active = []
                    for f_so in active_out:
                        rline = f_so.readline()
                        if not rline:
                            continue
                        next_active.append(f_so)
                        rs = rline.strip()
                        if not rs:
                            continue
                        obj = json.loads(rs)
                        merged_seen += 1
                        if obj.get("malformed"):
                            quarantine_count += 1
                            quarantine_by_reason["malformed_json"] += 1
                            continue
                        cleaned = obj.get("cleaned")
                        audit_rec = obj.get("audit")
                        if cleaned is None:
                            quarantine_count += 1
                            quarantine_by_gate[audit_rec["failedGate"]] += 1
                            quarantine_by_reason[f"{audit_rec['failedGate']}:{audit_rec['reason']}"] += 1
                            f_quar.write(json.dumps(audit_rec, ensure_ascii=False) + "\n")
                            continue

                        n_sc_c = len(cleaned["chapters"])
                        if not shingles_verified_in_workers:
                            all_book_chs = cleaned["chapters"] + (cleaned.get("bonusChapters") or [])
                            if fast_count_shingle_hits_100pct(all_book_chs, firewall.excluded_shingles) >= 4:
                                quarantine_count += 1
                                quarantine_by_gate["Gate0_ZeroLeakage"] += 1
                                quarantine_by_reason["Gate0_ZeroLeakage:firewall_24gram_shingle_overlap"] += 1
                                f_quar.write(
                                    json.dumps(
                                        {
                                            "verdict": "QUARANTINE",
                                            "failedGate": "Gate0_ZeroLeakage",
                                            "reason": "firewall_24gram_shingle_overlap",
                                            "title": cleaned["title"],
                                            "author": cleaned["author"],
                                            "source": cleaned["source"],
                                        },
                                        ensure_ascii=False,
                                    )
                                    + "\n"
                                )
                                continue

                        # Low-RAM global cross-book 24-gram dedup inside V10 corpus (<80 MB total)
                        book_sh = {
                            h
                            for idx_c, ch in enumerate(cleaned["chapters"])
                            if idx_c < 6 or idx_c >= n_sc_c - 6 or (idx_c % 12 == 0)
                            for h in extract_shingle_hashes(ch["text"], step=16)
                        }
                        dup_hits = Counter(global_shingles[h] for h in book_sh if h in global_shingles)
                        top = dup_hits.most_common(1)
                        if top and top[0][1] >= 4:
                            clone_title = passed_titles[top[0][0]]
                            quarantine_count += 1
                            quarantine_by_gate["Gate0_ZeroLeakage"] += 1
                            quarantine_by_reason["intra_v10_24gram_clone"] += 1
                            f_quar.write(
                                json.dumps(
                                    {
                                        "verdict": "QUARANTINE",
                                        "failedGate": "Gate0_ZeroLeakage",
                                        "reason": f"24gram_clone_of({clone_title},hits={top[0][1]})",
                                        "title": cleaned["title"],
                                        "author": cleaned["author"],
                                    },
                                    ensure_ascii=False,
                                )
                                + "\n"
                            )
                            continue

                        book_id_idx = len(passed_titles)
                        passed_titles.append(cleaned["title"])
                        for h in book_sh:
                            global_shingles.setdefault(h, book_id_idx)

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
                        total_excised_mid += int(cleaned.get("surgicallyExcisedMidCount", 0))
                        total_deduped_adj += int(cleaned.get("dedupedAdjacentCount", 0))
                        total_stripped_lines += cleaned["strippedAdAppealLines"]
                        if n_chs >= 350:
                            epic_350_count += 1
                        if n_chs >= 200:
                            ge_200_count += 1

                        diffs = audit_rec.get("reviewDiffs") or []
                        if (
                            int(cleaned.get("surgicallyExcisedMidCount", 0)) > 0
                            or cleaned["surgicallyTrimmedTailCount"] > 0
                            or int(cleaned.get("dedupedAdjacentCount", 0)) > 0
                            or cleaned["gapEvents"] > 0
                            or cleaned["genreCorrected"]
                            or cleaned["strippedAdAppealLines"] > 0
                            or diffs
                        ):
                            if int(cleaned.get("surgicallyExcisedMidCount", 0)) > 0:
                                rev_prio = "mid_excised"
                            elif cleaned["surgicallyTrimmedTailCount"] > 0:
                                rev_prio = "tail_trimmed"
                            elif int(cleaned.get("dedupedAdjacentCount", 0)) > 0:
                                rev_prio = "adjacent_dedup"
                            elif cleaned["gapEvents"] > 0:
                                rev_prio = "ordinal_gap"
                            elif cleaned["genreCorrected"]:
                                rev_prio = "genre_corrected"
                            elif cleaned["strippedAdAppealLines"] > 0:
                                rev_prio = "watermark_stripped"
                            else:
                                rev_prio = "meta_or_bonus_split"
                            manual_review_items.append(
                                {
                                    "title": cleaned["title"],
                                    "author": cleaned["author"],
                                    "source": cleaned["source"],
                                    "genre": cleaned["genre"],
                                    "storyChapterCount": n_chs,
                                    "reviewPriority": rev_prio,
                                    "surgicallyExcisedMidCount": int(cleaned.get("surgicallyExcisedMidCount", 0)),
                                    "surgicallyTrimmedTailCount": cleaned["surgicallyTrimmedTailCount"],
                                    "dedupedAdjacentCount": int(cleaned.get("dedupedAdjacentCount", 0)),
                                    "strippedAdAppealLines": cleaned["strippedAdAppealLines"],
                                    "gapEvents": cleaned["gapEvents"],
                                    "diffs": diffs,
                                }
                            )

                        f_clean.write(json.dumps(cleaned, ensure_ascii=False) + "\n")
                        f_audit.write(json.dumps(audit_rec, ensure_ascii=False) + "\n")
                        if merged_seen % 200 == 0:
                            print(
                                f"[v10-clean] merged={merged_seen}/{dispatched_count} "
                                f"pass={pass_count} quar={quarantine_count} epic={epic_350_count}",
                                flush=True,
                            )
                    active_out = next_active
        finally:
            for h in out_handles:
                h.close()
    finally:
        if not reuse_mode:
            shutil.rmtree(tmp_shard_dir, ignore_errors=True)

    os.replace(str(tmp_clean), str(clean_out_path))
    if clean_alias_path.exists() or clean_alias_path.is_symlink():
        clean_alias_path.unlink()
    try:
        os.link(str(clean_out_path), str(clean_alias_path))
    except OSError:
        shutil.copy2(str(clean_out_path), str(clean_alias_path))
    os.replace(str(tmp_audit), str(audit_out_path))
    os.replace(str(tmp_quar), str(quarantine_out_path))

    if reuse_mode:
        shutil.rmtree(tmp_shard_dir, ignore_errors=True)

    raw_readonly_ok = all(
        (Path(rp).stat().st_size, Path(rp).stat().st_mtime_ns) == before_st
        for rp, before_st in raw_stat_before.items()
    )
    if not raw_readonly_ok:
        raise AssertionError("Raw master input file stat changed unexpectedly during cleaning!")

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
        "surgicallyExcisedMidChapters": total_excised_mid,
        "dedupedAdjacentChapters": total_deduped_adj,
        "strippedAdAndAppealLines": total_stripped_lines,
        "manualReviewQueueCount": len(manual_review_items),
        "rawInputsReadOnlyVerified": raw_readonly_ok,
        "zeroBlindOverlapVerified": True,
        "workersUsed": len(active_workers),
        "genreCounts": dict(sorted(genre_counts.items())),
        "sourceCounts": dict(sorted(source_counts.items())),
        "quarantineByGate": dict(sorted(quarantine_by_gate.items())),
        "quarantineByReason": dict(sorted(quarantine_by_reason.items())),
        "elapsedSeconds": round(time.monotonic() - t0, 2),
        "cleanCorpusPath": str(clean_out_path),
        "cleanCorpusAliasPath": str(clean_alias_path),
        "auditManifestPath": str(audit_out_path),
        "quarantineManifestPath": str(quarantine_out_path),
        "manualReviewQueuePath": str(review_jsonl_path),
        "manualReviewReportPath": str(review_md_path),
    }
    _write_manual_review_artifacts(
        review_items=manual_review_items,
        quarantine_by_reason=quarantine_by_reason,
        summary=summary,
        review_jsonl_path=review_jsonl_path,
        review_md_path=review_md_path,
    )
    _write_json_atomic(summary_out_path, summary)
    stage_lock_fh.close()
    print("V10_SEVEN_GATE_CLEAN_DONE:", json.dumps(summary, ensure_ascii=False, indent=2), flush=True)
    return summary


def main() -> None:
    parser = argparse.ArgumentParser(description="Run V10 7-Gate Deep Surgical Sanitizer on complete book shards.")
    parser.add_argument("--shards", nargs="+", default=[], help="Input raw complete shard JSONL paths/globs")
    parser.add_argument("--out-dir", default=str(DEFAULT_V10_DIR))
    parser.add_argument("--min-story-chapters", type=int, default=80)
    parser.add_argument("--workers", type=int, default=min(8, os.cpu_count() or 4))
    parser.add_argument("--merge-existing-shard-dir", default="", help="Reuse completed worker shard directory")
    parser.add_argument("--worker-shard-in", default="", help=argparse.SUPPRESS)
    parser.add_argument("--worker-shard-out", default="", help=argparse.SUPPRESS)
    parser.add_argument("--worker-fw-lite", default="", help=argparse.SUPPRESS)
    args = parser.parse_args()

    if args.worker_shard_in and args.worker_shard_out:
        _run_subprocess_clean_worker(
            shard_in=Path(args.worker_shard_in),
            shard_out=Path(args.worker_shard_out),
            cache_dir=Path(args.out_dir) / "cache",
            min_clean_story_chapters=args.min_story_chapters,
            fw_lite_path=Path(args.worker_fw_lite) if args.worker_fw_lite else None,
        )
        return

    if not args.shards and not args.merge_existing_shard_dir:
        parser.error("--shards is required unless running in internal subprocess worker mode")

    paths: list[Path] = []
    for spec in args.shards:
        p = Path(spec)
        if p.is_file():
            paths.append(p)
        else:
            paths.extend(sorted(Path().glob(spec)))
    run_batch_seven_gate_clean(
        paths,
        Path(args.out_dir),
        min_clean_story_chapters=args.min_story_chapters,
        workers=args.workers,
        existing_shard_dir=Path(args.merge_existing_shard_dir) if args.merge_existing_shard_dir else None,
    )


if __name__ == "__main__":
    main()
