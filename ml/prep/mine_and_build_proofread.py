#!/usr/bin/env python3
"""Stages P1-P4 (v6.2 Full Forensic Overhaul):
- P1: Author-disjoint split index with full `author_aliases.json` bundle loading (`author_aliases`,
  `strip_prefixes`, `strip_suffixes`, `title_author_overrides`, `book_metadata_fixes`,
  `quarantined_whole_books`), V11 leaked-author aliases & hijacked/poisoned mother-book quarantine,
  `load_json_zst` (zero hardcoded `/opt/homebrew/bin/zstd`), normalized source domains, and
  `(genre, source)`-stratified `zero_edit_holdout` (~98 books across all genres).
- P2: `ProofreadTokenizer` + `char_normalizer` v6.2 full-corpus audit with non-tautological
  offset roundtrip checks (`apply_patch_overlay` verified against normalized substitutions).
- P3: High-purity multi-source-balanced pirate ad & author PS banks (no `dom.lstrip('w.')`, ASCII
  TLD check, sanitized Legado names, `\ufeff`/HTML/control stripping, balanced `《》`/`[]`,
  zero `zero_edit_holdout` noise, eTLD+1 + template-family disjoint train/val ads capped <=45%
  synthetic, no `PS:` bypass, LitRPG `【PS：】` filter, <=5% JJ donor rolls, 10-gram-clustered
  train/val PS), contextual wild pools (de-obf R18/ad/PS filter, HTML/unpunctuated wall filter,
  no `*digits`/unit-`*`/MD-`**`/clueless-`**`, `wild_comma_qmark_corrupt` separated from GBK holes,
  strict `wild_brick_dialogue_collapse`, per-book caps, fixed `while` domain trimmer, no blind
  `希`/`大` chop, log-file workers without pipe deadlock), and repaired `wild_proofread_golden_eval`
  (strips full `更优质的阅读体验。`, `长、木仓`->`长枪`, `‘` backtick check, post-gate, caps).
- P4: Airtight `is_gold_clean_window()` (allows `T恤`/`B超`/`X光`/`AK47`/`5G`/`CPU`/`RMB`, rejects
  `□■█` outside `SYS_PANEL`, empty brackets/quotes, `-`/`=` splits, circled `U+2460..24FF`, leaked
  domains/`点币`/`铱誮`/`功1法`/`6斌`, stray spaces adj punct, unbalanced `【】（）《》‘’`,
  inverted quotes, `，。`/`？。”`/`。。`, dup paras, spaced pinyin, glued headers of any len,
  Trad/Shinjitai prose), 63-deg symmetrized confusion table, **2-pass round-robin across 100% of
  books**, para-trimming on `>455` (never mode-switch), `split="train"/"val"` passed to synthesizer,
  and split-disjoint `(train_novel_items, val_novel_items)` passed to `public_csc_loader`.
"""

from __future__ import annotations

from collections import Counter
from concurrent.futures import FIRST_COMPLETED, ProcessPoolExecutor, wait as futures_wait
from datetime import datetime, timezone
import hashlib
import json
import multiprocessing
from pathlib import Path
import random
import re
import subprocess
import sys
import time
import unicodedata
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple
from urllib.parse import urlparse

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.data.v10_clean_seven_gates import (  # noqa: E402
    AUTHOR_APPEAL_TAIL_LINE_RE,
    AUTHOR_NOTE_BLOCK_START_RE,
    AUTHOR_NOTE_INLINE_START_RE,
    BLOCKED_R18_SOURCE_RE,
    BROAD_EROTICA_TERM_RE,
    CJK_BACKTICK_RE,
    EXPLICIT_R18_TERM_RE,
    EXTRA_WATERMARK_INLINE_RE,
    FULLWIDTH_PINYIN_RE,
    OBFUSCATED_PIRATE_LINE_RE,
    TAIL_PS_STANDALONE_LINE_RE,
    normalize_title,
)
from ml.model.proofread_tokenizer import (  # noqa: E402
    NL_ID,
    ProofreadTokenizer,
    UNK_ID,
    get_proofread_tokenizer,
)
from ml.prep.char_normalizer import (  # noqa: E402
    ACTIVE_SPLIT_RADICALS,
    CLEAN_V67_SAFETY_RE,
    GBK_QMARK_HOLE_RE,
    KNOWN_TONELESS_DISYLLABIC_PINYIN,
    OOV_TRAD_TO_SIMP_MAP,
    PAREN_PRONUNCIATION_GLOSS_PREFIX_RE,
    PAREN_PRONUNCIATION_GLOSS_SUFFIX_RE,
    PRESERVED_CJK_FULLWIDTH_PUNCT,
    PROOFREAD_SPECIAL_SLOT_PLAN,
    TONE_PINYIN_SYLLABLE_RE,
    TONELESS_INLINE_PINYIN_RE,
    VALID_MANDARIN_SYLLABLES,
    _is_european_loanword,
    apply_patch_overlay,
    has_real_censor_placeholder,
    is_clean_split_radical_hit,
    is_foreign_name_qmark_dot,
    is_genuine_gbk_qmark_hole,
    normalize_with_offsets,
    segment_pinyin_syllables,
)
from ml.prep.confusion_and_typo_engine import (  # noqa: E402
    COMMON_WORD_TYPO_PAIRS,
    EDITORIAL_CENSOR_INJECTIONS,
    LOCAL_NAME_STOPWORDS,
    SPLIT_DIALOGUE_ATTRIB_RE,
    TRAD_SIMP_AMBIGUOUS_PAIRS,
    VERSE_OR_LETTER_RE,
    are_all_brackets_well_nested,
    build_confusion_table_dict,
    build_pinyin_syllable_candidates,
    classify_special_block,
    classify_window_special_blocks,
    extract_window_local_entities,
    is_plausible_chinese_person_name,
    refine_book_core_cast_maximal,
    sanitize_core_cast,
    synthesize_proofread_window,
)
from ml.prep.public_csc_loader import build_human_csc_proofread_windows  # noqa: E402
from ml.prep.zstd_stream import (  # noqa: E402
    atomic_zst_jsonl_writer,
    iter_jsonl_zst,
    load_json_zst,
    write_json_atomic,
)

CORPORA_ROOT = REPO_ROOT / "ml/data_cache_corpora/corpora"
PREP_DIR = REPO_ROOT / "ml/data_cache_prep"
AUTHOR_ALIASES_JSON = REPO_ROOT / "ml/data/author_aliases.json"
BOOK_SOURCES_JSON = REPO_ROOT / "app/src/main/assets/source-engine/book-sources.json"

# Additional verified V11 pen-name aliases & hijacked/poisoned mother books quarantined from train/val/holdout
EXTRA_V11_AUTHOR_ALIASES: Dict[str, str] = {
    "帅犬弗兰克": "驿路羁旅",
    "我爱自由507397": "我爱自由",
    "奔放的程序员、": "奔放的程序员",
    "真的亦沉醉": "亦沉醉",
}
EXTRA_V11_QUARANTINED_TITLES: Set[str] = {
    normalize_title("裴玖言，这次换我不要你了！"),
    normalize_title("警医夜行"),
    normalize_title("混世小农民"),
    normalize_title("狂暴透视眼"),
    normalize_title("无敌少掌门"),
    normalize_title("重生狼王"),
    normalize_title("镇天帝尊"),
    # v6.4 deeply infected mother books caught by Round-23 8-subagent audit
    normalize_title("重踏仙途"),
    normalize_title("炼气修神"),
    normalize_title("神探王一郎"),
    normalize_title("废土牧场"),
    normalize_title("诸天从渗透开始"),
    normalize_title("攻略敌国质子失败后"),
    # v6.5 font-cipher & inline watermark mother book (`椒膛鏄怼睹跏鄭嚟`, `苡橋`, book=1721)
    normalize_title("和丧尸男神在末世厮守"),
    # v6.6 pirate synonym/antonym substitution cipher books (book=465 train, book=74 val)
    normalize_title("这里不是模拟经营游戏吗？"),
    normalize_title("道士夜仗剑"),
    # v6.10 severe NSFW / CSAM mother books quarantined (Round-33)
    normalize_title("猎香神诀"),
    normalize_title("梦想进化"),
    normalize_title("最终Boss来自二十年后"),
    normalize_title("把上弦始乱终弃后"),
    normalize_title("霸道神医"),
}

# ---------------------------------------------------------------------------
# Strict Filters for Noise Banks (Ads & Author PS)
# ---------------------------------------------------------------------------

CHAPTER_HEADING_OR_PAGE_LINE_RE = re.compile(
    r"(?:^\s*(?:正文\s*)?第\s*[零〇一二两三四五六七八九十百千万\d]+\s*[章节回卷集部篇]|"
    r"^\s*\d{1,4}\s*章\b|"
    r"[\(（]\s*第?\s*\d+\s*/\s*\d+\s*页?\s*[\)）]\s*$)"
)
GLUED_CHAPTER_HEADING_RE = re.compile(
    r"(?:^|[。！？…”」』])\s*(?:正文\s*)?第\s*[零〇一二两三四五六七八九十百千万\d]+\s*[章节回卷](?:\s+[^\n。！？]{0,24})?"
)
EMBEDDED_CHAPTER_HEADING_RE = re.compile(
    r"(?:第\s*[零〇一二两三四五六七八九十百千万\d—\-改优分赶巫]+\s*[章节回卷]|最新章节(?:\d{2,4}|第)|章节列表[。.]?$)"
)
BARE_URL_LINE_RE = re.compile(r"^\s*https?://\S+\s*$", re.IGNORECASE)
EDITOR_TIMESTAMP_NOTE_RE = re.compile(r"^\s*\d{6,8}\s*[\u4e00-\u9fff]{1,6}修\b")
CTRL_AND_BOM_RE = re.compile(r"[\ufeff\x00-\x08\x0b\x0c\x0e-\x1f\u200b-\u200f\u2060]")
HTML_TAG_OR_ENTITY_RE = re.compile(
    r"(?:&(?:nbsp|ldquo|rdquo|hellip|mdash|quot|amp|lt|gt|#\d+|#x[0-9a-f]+);|"
    r"</?(?:p|br|div|span|a|font|b|i|em|strong|script|style|img|table|tr|td)\b[^>]*>)",
    re.IGNORECASE,
)
VALID_ASCII_HOST_RE = re.compile(r"^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,10}$", re.IGNORECASE)
LEGADO_JUNK_NAME_RE = re.compile(
    r"(?:书源|精品|免费|测试|纯净|失效|备用|最新|汇总|通用|正则|无广|免广|小说网|阅读器|看书神器|捆绑|鬼吹灯|书荒|嘚嘚|魔法|文桑|开源|吧$|子$)"
)

EMPTY_STRIPPED_URL_SHELL_RE = re.compile(
    r"(?:【\s*(?:[\.。·:：≮≯]*|[0-9a-z\-]+\.|[\.·][0-9a-z\-]+)\s*】|sp;|浏览\s*阅读|readx\s*\(|&[a-z]+;|"
    r"(?:域名|网址|地址|访问|登陆|登录|请到|尽在)\s*[:：]\s*(?:m\.|w\.|www\.|wap\.)?[。.,，\s！）\)\]]*$|"
    r"(?:域名|网址|地址)\s*[:：]\s*[。.,，]\s*|"
    r"https?://(?:www\.)?\.+|"
    r"[\?？]{3,}|"
    r"最新章节或$|^[\(（]开创.{2,24}新篇章[\)）]$)",
    re.IGNORECASE,
)

STANDALONE_PIRATE_AD_SIGNAL_RE = re.compile(
    r"(?:一秒记住|最新(?:章节|域名|网址|地址)|无弹窗|免费阅读|全文阅读|手机(?:阅读|访问|用户请浏览)|"
    r"推荐书友收藏|浏览器搜索《[^》]{1,24}》|浏览器搜索.{0,12}(?:免费阅读|最新章节|无弹窗|追更|小说网|笔趣阁|官网)|牢记永久域名|官方镜像|"
    r"请(?:访问|收藏|记住|登陆|登录)\s*(?:本站|本网站|本站点|我们|新?网址|新?域名|书签|https?://|www\.)|本书首发|首发域名|"
    r"(?:关注|搜索|添加)微信公众号.{0,24}(?:下载|安装|阅读|APP|笔趣阁|免费|最新)|"
    r"(?:笔趣阁|落霞读书|书斋楼|思路客|看书网|妙笔阁|爱看小说网|顶点小说|新书屋|九五书吧)|"
    r"(?:https?://|www\.|[a-z0-9\-]{3,}\s*[\.·•・点]\s*(?:com|net|org|cc|la|tw|me|info|uk|cn))\b)",
    re.IGNORECASE,
)
PIRATE_AD_SUFFIX_CTA_RE = re.compile(
    r"(?:免费|阅读|体验|更新|下载|分享|宣传|支持|收藏|推荐|无错|书签|章节|首发|网址|域名|本站|APP|客户端|点击|访问)",
    re.IGNORECASE,
)
PIRATE_AD_PREFIX_META_RE = re.compile(
    r"(?:本站|本网站|本书|本文|记住|牢记|访问|浏览|阅读|更新|下载|网址|域名|地址|未完待续|公告|提示|声明|"
    r"欢迎|收藏|分享|推荐|书友|手机|电脑|微信|公众号|关注|搜索|最新|免费|无弹窗|首发|全本|全文|小说网|"
    r"文学网|看书网|笔趣阁|落霞|书斋楼|思路客|妙笔阁|顶点|燃文|启蒙|衍墨轩|版权)",
    re.IGNORECASE,
)
PIRATE_AD_NARRATIVE_LEAK_RE = re.compile(
    r"(?:点点头|摇摇头|笑道|说道|问道|怒道|冷笑道|喝道|叹道|喊道|有人道|又人道|喝了一口|点进了|写好的|寄给了|"
    r"正在渡劫|最后关头|恐怖之处|无谓的挣扎|刀枪不入|干嘛|么么哒|爱爱爱|请叫我雷锋|还没开始.*何来结束|"
    r"摘自网页|参考资料|实体征印|我不曾跟她讲|她对我说|他看着|她看着|不由得|忍不住|冷哼一声|转过身)"
)
# Notice: NO `PS:` short-circuit! Pure Jinjiang thank-you lists only.
JINJIANG_THANKS_PS_RE = re.compile(
    r"(?:感谢.{0,80}(?:营养液|地雷|霸王票|火箭炮|手榴弹|深水鱼雷|浅水炸弹)|"
    r"\d+\s*瓶[；;].*(?:\d+\s*瓶[；;]|非常感谢大家对我的支持)|"
    r"非常感谢大家对我的支持|扔了\d+个(?:地雷|火箭炮|手榴弹|深水鱼雷|浅水炸弹))",
    re.IGNORECASE,
)
JINJIANG_DONOR_ROLL_RE = re.compile(
    r"(?:营养液|\d+\s*瓶[；;$]|扔了\d+个(?:地雷|鱼雷|手榴弹|火箭炮|深水鱼雷|浅水炸弹)|投掷时间|晋江|霸王票|作收|地雷|"
    r"感谢投出\[?(?:火箭炮|手榴弹|深水鱼雷|浅水炸弹|地雷)|(?:手榴弹|火箭炮|深水鱼雷|浅水炸弹).{0,24}\d+\s*个|"
    r"(?:投喂|的|感谢)\s*(?:手榴弹|火箭炮|深水鱼雷|浅水炸弹|地雷)|(?:手榴弹|火箭炮|深水鱼雷|浅水炸弹)\s*[x×]\s*\d+)"
)
LITRPG_PS_PANEL_RE = re.compile(r"【\s*p\.?\s*s\.?\s*[:：].*(?:属性|技能|经验|等级|掉落|任务|奖励|天赋|暴击|攻击|防御|生命|积分)", re.IGNORECASE)
IMAGE_REF_URL_RE = re.compile(r"https?://\S+\.(?:jpg|jpeg|png|gif|webp|bmp|svg)\b", re.IGNORECASE)
INLINE_STORY_WATERMARK_EMBED_RE = re.compile(
    r"(?:[\u4e00-\u9fff]{2,}(?:［|\[)[^］\]]*(?:www\.|书屋|小说|文学)[^］\]]*(?:］|\])[\u4e00-\u9fff]{2,}|"
    r"^[\u4e00-\u9fff]{2,12}[。！？…]+\s*[,，]?\s*(?:最新章节|最快更新|无弹窗|手机用户请浏览|www\.|http|ШШШ)|"
    r"^(?!\s*(?:\(?未完待续|本书|本站|请|各位|亲爱|尊敬|提醒|提示|公告))[\u4e00-\u9fff]{3,16}[…，。！？!?,\.\s]*手机用户请浏览)",
    re.IGNORECASE,
)
AUTHOR_META_KEYWORD_RE = re.compile(
    r"(?:月票|推荐票|收藏|打赏|订阅|加更|更新|两更|三更|存稿|请假|卡文|修文|读者|书友|大家|诸位|各位|"
    r"本书|新书|完结|番外|霸王票?|营养液|地雷|评论|留言|支持|谢谢|感谢|抱歉|不好意思|公众号|群号|题外话|求票|保底)"
)
PS_HEADER_PREFIX_RE = re.compile(
    r"^\s*(?:p\.?\s*s\.?\s*[:：]?|作者有话(?:要)?说\s*[:：]?|给读者的话\s*[:：]?|[-－—]{2,}\s*题外话\s*[-－—]{2,})",
    re.IGNORECASE,
)
PS_PIRATE_HYBRID_WATERMARK_RE = re.compile(
    r"(?:无弹窗|更新快|本書源自|本书源自|笔趣阁|一秒记住|手机用户请浏览|最新章节请关注|更优质的阅读体验|"
    r"二五零书院|八一中文|更新最快阅读网|未完待续请搜索|登6\.qidian|请登6|\.ｉnfo|卍|卐|ω·ｕ|"
    r"小说网|看书网|品书网|文学网|书屋|书吧|https?://|www\.|m\.qidian|qidian\.|"
    r"\[?bookid\s*=|\bR\d{3,5}\s*$|\*\*\.[a-z]{2,4}|\.[a-z]{2,4}\b|书号\s*[:：]?\s*\d{4,}|"
    r"八.{0,3}一.{0,3}中.{0,3}文|顶.{0,2}点.{0,2}[xX\.;+`\-]|\+顶\+点\+|"
    r"水印|广告测试|章节更新最快|更新最快|看最新最全|最新最全|提供最新最快最全|xstxt|23\[x\]|774|\[buy\]|"
    r"燃\W*文|顶\W*点|&[\u4e00-\u9fff]&|\{[\u4e00-\u9fff]\}|\{\s*\}|\[\s*\]|【\s*】|《\s*》|\(\s*\)|\\\.|\.\.(?!\.)|={4,}|位你提供|"
    r"(?:关注|搜索|添加)微信?公众号)",
    re.IGNORECASE,
)
PS_TAIL_STRIP_RE = re.compile(
    r"(?:[\(（]\s*未完待续[。！!….\s]*[\)）]|书号\s*[:：]?\s*\d{4,}|\?{2,}$)",
    re.IGNORECASE,
)
PS_SPLIT_RADICAL_CHECK_RE = re.compile(r"(?:木仓|火乍|弓单|弓虽|火包|火暴)")

CURATED_DOMAIN_COMPLETE_AD_TEMPLATES_TRAIN: Tuple[str, ...] = (
    "天才一秒记住本站地址：{dom} 手机版阅读网址：{sub_m}",
    "{site}（{dom}）最快更新《{book}》最新章节，无弹窗免费阅读！",
    "手机用户请浏览 {sub_m} 阅读，更优质的阅读体验。",
    "喜欢《{book}》请大家收藏：（{dom}）{site}更新速度全网最快。",
    "公告：{site}APP下载 {dom}",
    "提示：请牢记{site}备用域名 {dom}",
    "【本章节首发于{site} {dom}，请按 Ctrl+D 收藏本站书签】",
    "看《{book}》最快更新最新章节，请访问{site}手机版 {sub_m} 无广告畅读！",
    "本书最新章节内容已在{site}APP优先更新，请访问 {dom} 下载继续免费阅读。",
)
CURATED_DOMAIN_COMPLETE_AD_TEMPLATES_VAL: Tuple[str, ...] = (
    "牢记永久域名 {dom}，{site}免费无弹窗阅读！",
    "最新章节请认准{site}官方永久地址：{sub_m}",
    "【{site}官方镜像 {dom} — 极速更新 · 零弹窗纯文字阅读】",
    "推荐书友收藏《{book}》：{site}（{dom}）手打无错免费追更！",
    "手机阅读请直接访问 {sub_m}，{site}极速加载零弹窗免费阅读。",
    "浏览器搜索《{book}》{site}（{dom}），第一时间追更免费阅读手打全文字！",
)

# ---------------------------------------------------------------------------
# Airtight Gold-Clean Window Hygiene Filters for Stage P4 `clean_target` & `zero_edit_holdout`
# ---------------------------------------------------------------------------

MOJIBAKE_ARTIFACT_RE = re.compile(
    r"(?:\ufffd|锟斤拷|烫烫烫|屯屯屯|几l[\u4e00-\u9fff]|(?<!嫪)毐|铱誮|銥嬅|铱嬅|《\$|[\u4e00-\u9fff]\$[\u4e00-\u9fff]|猎Ω文网|[\u2460-\u24ff])"
)
CJK_SLASH_PIPE_ANTICENSOR_RE = re.compile(r"[\u4e00-\u9fff][\\/|｜×][\u4e00-\u9fff]")
CJK_HYPHEN_EQ_ANTICENSOR_RE = re.compile(r"(?<=[\u4e00-\u9fff])[-=＝－](?=[\u4e00-\u9fff])")
CJK_ASCII_PUNCT_CONTAM_RE = re.compile(
    r"(?:[\u4e00-\u9fff][,.;:?!'\"()]|[,.;:?!'\"()][\u4e00-\u9fff”’」』]|[\u4e00-\u9fff][,.;:?!]\s*(?:$|\n)|[\u4e00-\u9fff]\s+[,.;:?!]\s*[\u4e00-\u9fff“‘（]|[A-Za-z][,;:]\s+[\u4e00-\u9fff])"
)
CJK_OCR_SPACE_RE = re.compile(
    r"(?:[\u4e00-\u9fff][ \t\u3000]+[\u4e00-\u9fff]|"
    r"[\u4e00-\u9fff][ \t\u3000]+[，。；：！？、“”]|"
    r"[，。；：！？、“”][ \t\u3000]+[\u4e00-\u9fff]|"
    r"[，。；：！？、][ \t\u3000]+[“”‘’（）、，。；：！？]|"
    r"[“”‘’（）、，。；：！？][ \t\u3000]+[，。；：！？、]|"
    r"(?<=\d)[ \t\u3000]+：[ \t\u3000]+(?=\d)|"
    r"[\u4e00-\u9fff][ \t\u3000]+\[|\][ \t\u3000]+[\u4e00-\u9fff]|\d，\d{3})"
)
EMPTY_BRACKET_OR_QUOTE_RE = re.compile(r"(?:（）|\(\)|“”|「」|【】|〖〗|『』)")
BROKEN_PUNCT_COMBO_RE = re.compile(
    r"(?:，。|？。”|！。”|。，|，，+|。。(?!。)|：：|；；|、、+|"
    r"：。|，：|？。|？，|！，|，；|：，|；。|！。|。？|；？|"
    r"(?:骚。扰|裸。奔|高。潮|强。暴|强。奸|性。爱|肉。体|屁。股|呻。吟|调。教|赤。裸|欲。望|诱。惑|政。府|警。察|军。队|爆。炸|子。弹|手。枪|毒。品))"
)
DIGIT_OCR_NOISE_RE = re.compile(r"(?:(?:[功拳剑刀枪法诀]|大|小|神|魔)1[法诀招]|(?<![0-9\.])6(?:军|斌|天扬|哥|爷|师))")
SPACED_PINYIN_NOISE_RE = re.compile(
    r"(?:[\u4e00-\u9fff][a-zāáǎàēéěèīíǐìōóǒòūúǔùüǖǘǚǜ]{1,6}\s+[a-zāáǎàēéěèīíǐìōóǒòūúǔùüǖǘǚǜ]{1,6}[\u4e00-\u9fff])",
    re.IGNORECASE,
)
ALLOWED_INLINE_ASCII_WORDS = frozenset({
    "cp", "app", "vip", "svip", "boss", "npc", "pk", "dna", "rna", "icu", "ceo", "cfo", "cto",
    "ppt", "excel", "word", "pdf", "qq", "id", "ip", "ai", "ui", "cg", "mv", "bgm", "ost",
    "buff", "debuff", "hp", "mp", "exp", "lv", "ssr", "sr", "ur", "mvp", "kda", "fps", "rpg",
    "atm", "ktv", "wifi", "usb", "sim", "gps", "led", "suv", "pua", "kpi", "okr", "hr", "pr",
    "ps", "ok", "no", "vs", "pro", "max", "plus", "mini", "cpu", "gpu", "rmb", "usd", "tv",
    "ac", "dc", "cd", "dvd", "sms", "bbs", "kt", "diy", "t恤", "b超", "x光",
})
ALLOWED_INLINE_ASCII_TOKEN_RE = re.compile(
    r"^(?:[A-Z](?=级|型|区|座|栋|班|组|队|类|款|档|号|超|光|恤|杯|罩杯)|AK\d+|M\d+|G\d+|5G|4G|3G|2G|\d+G|MP[34]|B2B|B2C|C2C|O2O|QAQ|ORZ)$",
    re.IGNORECASE,
)
INLINE_CJK_ASCII_SPAN_RE = re.compile(
    r"(?:(?<=[\u4e00-\u9fff])[A-Za-z]{1,14}|[A-Za-z]{1,14}(?=[\u4e00-\u9fff])|(?<=[”’」』】）》])[a-z]{2,8}(?=[，。！？；：、\s]|$))"
)
BROKEN_LEADING_PUNCT_LINE_RE = re.compile(r"^\s*[，。；：、）》”」』]")
DOUBLE_SAME_QUOTE_RE = re.compile(r"(?:“[^“”\n]{1,60}“|”[^“”\n]{1,60}”|‘‘|’’|””|““)")
RESIDUAL_AD_OR_PS_IN_CLEAN_RE = re.compile(
    r"(?:天才一秒记住|无弹窗(?:免费)?阅读|最新章节(?:请访问|尽在)|手机用户请浏览|更优质的阅读体验|"
    r"百度搜索|免费阅读|关注(?:微信)?公众号|点币|文学网|作者有话(?:要)?说|"
    r"集成\d+大语音合成引擎|超100种音色.{0,12}离线朗读|听书声音最全最好用|"
    r"上架啦|给个首定|感谢编辑.{0,8}厚爱|特别鸣谢.{0,12}(?:打赏|月票|推荐)|"
    r"第[一二三四五六七八九十\d]+更送上|求收[、,，]求点|（作者[君菌]|作者[君菌]不提倡|"
    r"羞答答地分割线|分割线|全文完(?!了)|(?:（|【|——)\s*全[书文]完\s*(?:）|】|——)|为爱发电了|感谢书友的提出意见|"
    r"宝子们.{0,12}(?:快乐|啾咪)|擦鞥经|苡橋|椒膛鏄怼|XXXXXX|"
    r"作者闲话|作者小剧场|冲新人榜|周[一二三四五六日]上夹|周一的更新|存稿量巨大|开坑了|票票！|推荐！！！|收藏，票票|"
    r"兄弟们给点力|评论和收藏都是我的动力|感谢(?:书友|各位书友|小可爱们|宝儿|鲜鲜|蓝色代表忧郁).{0,16}(?:打赏|月票|豪赏|支持|支援)|"
    r"故事就暂时到这里了|谢谢大家一路读下来|请假一天.{0,12}读者|祝各位大大|祝各位读者大大|悦阳快结婚了|用爱发电的大大|"
    r"^\s*-{6,}\s*：|-->>|\|\^|\|[！”]|^\s*\||"
    r"(?:捉|强|汉|轮|抓)、奸|屁、股|肉、体|性、爱|"
    r"\|\.\||\|三八文学|\|[^|\n]{1,24}(?:看书网|纯文字|笔趣阁|文学|小说|中文网|书院|电子书)[^|\n]{0,16}\|?(?:\.?\|)?|"
    r"^\s*p\.?s\.?\s*[:：]|求月票|求推荐票|求收藏|求订阅|求打赏|－－－－－－题外话|"
    r"今天有事(?:出门|耽误)|(?:今日的这)?第[一二三四五六七八九十\d]+更(?:字数|可能也会迟|送上)|"
    r"冲上.{0,10}新书榜|打滚求收|吐血求票|新文预收|不要养肥|本书完结后|微博同名|"
    r"暂停更新|明天起[，,]更新恢复|求双倍月票|喜提阉割版本|看作者发疯|作者没救啦|真的改不动了|"
    r"^\s*感谢大家支持[！!。]?\s*$|还请大家多担待|鲜花给本书|码完再发|"
    r"求每天追读|求追读|求各种支持|求新书投资|两章合一|暴更一周|义父们|免费的?用爱发电|用爱发电.{0,6}(?:点一点|的大大)|"
    r"新书起航|不断更|不太监|大伙放心收藏|老作者人品保证|跪谢.{0,8}收藏|随手收藏一下本书|"
    r"导致没有更新|请亲们见谅|写不动了|今天就先这一章|抱歉了各位|晚点还有更新|原本给编辑大大们看|"
    r"关于先前的通知问题.{0,40}手术|文继续更新.{0,12}完结|今日第[一二三四五六七八九十\d]+章[，,]这章是补|"
    r"先还\d+月份的债|祝大家中秋节快乐.{0,12}月饼|晚上还有一更|就算小爆发一下吧|"
    r"从今天开始我会好好更新至完结|感谢大家一直以来的支持.{0,20}更新|（\s*作者题外话\s*[:：]|（\s*p\.?s\.?\s*[:：]|"
    r"企我鸟|夭屋儿|365天不间断更新|小康(?:因|感激)|拜谢为先|虚子浪兄|兄弟姐妹们不好意思.{0,12}两章|"
    r"估计上架的订阅|一看推荐票|五千的订阅|洋洋洒洒的写个四百|第二更[，,。！!]|今天更新完毕|"
    r"打滚[，,！!]*留言在哪里|【今天还补[，,]还有一更】|祝愿所有的读者朋友们|"
    r"(?:—{2,}|【)?\s*正文完(?:\s*(?:—{2,}|】)|[。！!]|$)|"
    r"写错了一句话|是我记岔了|道歉道歉|今晚就只有这些了|大家多担待|"
    r"（[^）\n]{0,80}(?:\d+章提过|第一个世界完)[^）\n]{0,80}）|"
    r"^番外之|和上一章位置相同|"
    r"(?:https?://|www\.)[a-z0-9\-]+\.[a-z]{2,6})",
    re.IGNORECASE | re.MULTILINE,
)
TRAD_SHINJITAI_CHAR_SET: frozenset[str] = (
    frozenset(k for k in OOV_TRAD_TO_SIMP_MAP.keys() if k != "毐")
    | frozenset(
        "実沢黒帰婬麗髪豊円弾薬藥抜庁揺偸毎鶏臓覺臉頰傳處靜總讓該這鬧鐘馬號團隊妳広髄"
        "納牆蘭淚慾遙徹樑捲丟傢係閒蟲葯賺兇捨闢輕鋒愛別裝併穫護盡"
        "弁浜乗蔵涙瀬斎隠畳桜黙醸晩穀仏冊"
        "袴袛晳撘鞥蹱杦袪"
    )
)
VALID_CLEAN_PARA_END_CHARS = frozenset("。！？…”」』）)】》—~")


def _utc_now() -> str:
    return datetime.now(timezone.utc).isoformat()


def _stable_hash_int(key: str) -> int:
    return int.from_bytes(hashlib.sha256(key.encode("utf-8")).digest()[:8], "big")


def _normalize_source_domain(raw_source: str) -> str:
    s = str(raw_source or "").strip().lower()
    if not s:
        return "unknown"
    s = re.split(r"[#\s\u4e00-\u9fff/\\]", s)[0]
    s = re.sub(r":\d+$", "", s).strip(".")
    s = re.sub(r"^(?:www|m|wap)\.", "", s)
    return s or "unknown"


def _root_etld1(host: str) -> str:
    h = _normalize_source_domain(host)
    parts = h.split(".")
    if len(parts) >= 3 and parts[-2] in ("com", "net", "org", "gov", "edu") and len(parts[-1]) == 2:
        return ".".join(parts[-3:])
    if len(parts) >= 2:
        return ".".join(parts[-2:])
    return h


def _sanitize_text_noise(s: str) -> str:
    txt = CTRL_AND_BOM_RE.sub("", str(s or ""))
    txt = HTML_TAG_OR_ENTITY_RE.sub("", txt)
    txt = txt.replace("\\t", "").replace("⋯", "…").replace("\u3000", " ").replace("\xa0", " ").replace("―", "—").replace("•", "·")
    out_chars: List[str] = []
    for c in txt:
        cp = ord(c)
        if 0xF900 <= cp <= 0xFAFF:
            out_chars.append(unicodedata.normalize("NFC", c))
        elif 0xFF01 <= cp <= 0xFF5E and c not in PRESERVED_CJK_FULLWIDTH_PUNCT:
            out_chars.append(chr(cp - 0xFEE0))
        else:
            out_chars.append(c)
    return "".join(out_chars).strip()


def _sanitize_legado_site_name(raw_name: str) -> str:
    nm = re.sub(r"[^\u4e00-\u9fff]", "", str(raw_name or ""))
    nm = LEGADO_JUNK_NAME_RE.sub("", nm).strip()
    if 2 <= len(nm) <= 6:
        return nm
    return "看书阁"


def _load_real_domains_from_book_sources() -> Tuple[List[Tuple[str, str]], List[Tuple[str, str]]]:
    """Load real non-R18 `(domain, site_name)` pairs from `book-sources.json`, eTLD+1 split-disjoint."""
    tr_list: List[Tuple[str, str]] = []
    va_list: List[Tuple[str, str]] = []
    if not BOOK_SOURCES_JSON.is_file():
        return tr_list, va_list
    raw_sources = json.loads(BOOK_SOURCES_JSON.read_text(encoding="utf-8"))
    seen_roots: Set[str] = set()
    for src in raw_sources:
        u = str(src.get("bookSourceUrl") or "").strip()
        raw_name = str(src.get("bookSourceName") or "")
        grp = str(src.get("bookSourceGroup") or "")
        if not u or BLOCKED_R18_SOURCE_RE.search(u) or "18+" in grp or "🔞" in grp or "🔞" in raw_name:
            continue
        cleaned = re.split(r"[#\s已未]", u)[0]
        if "://" not in cleaned:
            cleaned = "http://" + cleaned
        host = (urlparse(cleaned).hostname or "").lower().strip(".")
        if not host or not VALID_ASCII_HOST_RE.match(host) or host.replace(".", "").isdigit():
            continue
        root = _root_etld1(host)
        if root in seen_roots:
            continue
        seen_roots.add(root)
        clean_host = re.sub(r"^www\.", "", host)
        site_label = _sanitize_legado_site_name(raw_name)
        if (_stable_hash_int(f"ad_dom_split_v7::{root}") % 3) == 0:
            va_list.append((clean_host, site_label))
        else:
            tr_list.append((clean_host, site_label))
    return tr_list[:40], va_list[:24]


def _load_author_metadata_bundle() -> Dict[str, Any]:
    alias_map: Dict[str, str] = {}
    strip_prefixes: List[str] = ["作者：", "作者:"]
    strip_suffixes: List[str] = ["著"]
    title_author_overrides: Dict[str, str] = {}
    quarantined_titles: Set[str] = set(EXTRA_V11_QUARANTINED_TITLES)

    if AUTHOR_ALIASES_JSON.is_file():
        raw = json.loads(AUTHOR_ALIASES_JSON.read_text(encoding="utf-8"))
        if isinstance(raw, dict):
            if isinstance(raw.get("author_aliases"), dict):
                for k, v in raw["author_aliases"].items():
                    if isinstance(k, str) and isinstance(v, str):
                        alias_map[k.strip().lower()] = v.strip().lower()
            if isinstance(raw.get("strip_prefixes"), list):
                strip_prefixes = [str(x) for x in raw["strip_prefixes"] if str(x)]
            if isinstance(raw.get("strip_suffixes"), list):
                strip_suffixes = [str(x) for x in raw["strip_suffixes"] if str(x)]
            if isinstance(raw.get("title_author_overrides"), dict):
                for t, a in raw["title_author_overrides"].items():
                    title_author_overrides[normalize_title(str(t))] = str(a).strip().lower()
            for fix in (raw.get("book_metadata_fixes") or ()):
                if isinstance(fix, dict) and fix.get("title") and fix.get("true_author"):
                    act = str(fix.get("action") or "")
                    if act in ("remap_author", "remap_author_and_genre", "merge_split_author", "metadata_name_only"):
                        title_author_overrides[normalize_title(str(fix["title"]))] = str(fix["true_author"]).strip().lower()
            for qb in (raw.get("quarantined_whole_books") or ()):
                if isinstance(qb, dict) and qb.get("title"):
                    quarantined_titles.add(normalize_title(str(qb["title"])))

    for k, v in EXTRA_V11_AUTHOR_ALIASES.items():
        alias_map[k.strip().lower()] = v.strip().lower()

    # Flatten transitive aliases (a -> b -> c)
    for k in list(alias_map.keys()):
        seen: Set[str] = {k}
        cur = alias_map[k]
        while cur in alias_map and cur not in seen:
            seen.add(cur)
            cur = alias_map[cur]
        alias_map[k] = cur

    return {
        "alias_map": alias_map,
        "strip_prefixes": tuple(strip_prefixes),
        "strip_suffixes": tuple(strip_suffixes),
        "title_author_overrides": title_author_overrides,
        "quarantined_titles": quarantined_titles,
    }


def _load_author_alias_map() -> Dict[str, str]:
    return dict(_load_author_metadata_bundle()["alias_map"])


def _canonical_author(
    raw_author: str,
    alias_map: Dict[str, str],
    fallback: str = "",
    strip_prefixes: Sequence[str] = ("作者：", "作者:"),
    strip_suffixes: Sequence[str] = ("著",),
) -> str:
    a = (raw_author or "").strip()
    if not a:
        return fallback
    for pref in strip_prefixes:
        if a.startswith(pref):
            a = a[len(pref) :].strip()
    for suf in strip_suffixes:
        if suf and a.endswith(suf) and len(a) > len(suf) + 1:
            a = a[: -len(suf)].strip()
    a = a.strip("、,，;；/\\| \t\u3000")
    # Strip trailing 4+ digit numeric platform IDs (`我爱自由507397` -> `我爱自由`)
    a_stripped = re.sub(r"\d{4,}$", "", a).strip()
    if len(a_stripped) >= 2:
        a = a_stripped
    low = a.lower()
    if not low:
        return fallback
    return alias_map.get(low, low)


def _canonical_author_parts(
    raw_author: str,
    alias_map: Dict[str, str],
    strip_prefixes: Sequence[str] = ("作者：", "作者:"),
    strip_suffixes: Sequence[str] = ("著",),
) -> List[str]:
    parts: List[str] = []
    for seg in re.split(r"[&、/+,，;；]+", str(raw_author or "")):
        ca = _canonical_author(seg, alias_map, fallback="", strip_prefixes=strip_prefixes, strip_suffixes=strip_suffixes)
        if ca and ca not in parts:
            parts.append(ca)
    return parts


def _extract_titles_and_authors_from_zst(
    path: Path,
    alias_map: Optional[Dict[str, str]] = None,
) -> Tuple[Set[str], Set[str]]:
    titles: Set[str] = set()
    authors: Set[str] = set()
    bundle = _load_author_metadata_bundle()
    amap = alias_map if alias_map is not None else bundle["alias_map"]
    sp_pref = bundle["strip_prefixes"]
    sp_suf = bundle["strip_suffixes"]
    if not path.is_file():
        return titles, authors
    if path.name.endswith(".json.zst"):
        data = load_json_zst(path)
        items: List[Dict[str, Any]] = []
        if isinstance(data, list):
            items = [x for x in data if isinstance(x, dict)]
        elif isinstance(data, dict):
            for v in data.values():
                if isinstance(v, list) and v and isinstance(v[0], dict):
                    items.extend(v)
        for r in items:
            t = normalize_title(str(r.get("book_title") or r.get("title") or r.get("bookTitle") or r.get("book") or ""))
            if t:
                titles.add(t)
            for ca in _canonical_author_parts(str(r.get("author") or ""), amap, sp_pref, sp_suf):
                authors.add(ca)
    else:
        for r in iter_jsonl_zst(path):
            t = normalize_title(str(r.get("book_title") or r.get("title") or r.get("bookTitle") or ""))
            if t:
                titles.add(t)
            for ca in _canonical_author_parts(str(r.get("author") or ""), amap, sp_pref, sp_suf):
                authors.add(ca)
    return titles, authors


# ---------------------------------------------------------------------------
# Stage P1: Author-Disjoint (Alias & Quarantine-Aware) Stratified Split Index
# ---------------------------------------------------------------------------


def run_stage_p1_book_split_index(
    corpora_root: Path = CORPORA_ROOT,
    prep_dir: Path = PREP_DIR,
    force: bool = False,
) -> Dict[str, Any]:
    out_path = prep_dir / "book_split_index.json"
    done_stamp = prep_dir / "p1_book_split_index.done.json"
    if done_stamp.is_file() and out_path.is_file() and not force:
        return json.loads(done_stamp.read_text(encoding="utf-8"))

    t0 = time.monotonic()
    meta_bundle = _load_author_metadata_bundle()
    alias_map: Dict[str, str] = meta_bundle["alias_map"]
    sp_pref = meta_bundle["strip_prefixes"]
    sp_suf = meta_bundle["strip_suffixes"]
    title_overrides: Dict[str, str] = meta_bundle["title_author_overrides"]
    quarantined_titles: Set[str] = meta_bundle["quarantined_titles"]

    clean_zst = corpora_root / "clean_complete_v10/clean_complete_1200.jsonl.zst"
    val_zst = corpora_root / "v10_train_val/val.jsonl.zst"
    val_full_zst = corpora_root / "v10_train_val/val_full_chapter.jsonl.zst"
    train_zst = corpora_root / "v10_train_val/train.jsonl.zst"

    v10_val_titles, v10_val_authors = _extract_titles_and_authors_from_zst(val_zst, alias_map)
    v10_val_full_titles, v10_val_full_authors = _extract_titles_and_authors_from_zst(val_full_zst, alias_map)
    v10_val_titles |= v10_val_full_titles
    v10_val_authors |= v10_val_full_authors

    blind_sources = (
        corpora_root / "legacy_data_cache/blind_1000_v2/corpus_blind_1000_v2_clean.json.zst",
        corpora_root / "legacy_data_cache/corpus_blind_1000_spans_dedup.json.zst",
        corpora_root / "legacy_data_cache/blind_1000_v2/corpus_complete_v2_all_clean.jsonl.zst",
        corpora_root / "legacy_data_cache/corpus_complete_150.jsonl.zst",
    )
    blind_titles: Set[str] = set()
    blind_authors: Set[str] = set()
    for bp in blind_sources:
        if not bp.is_file():
            raise FileNotFoundError(f"Required blind benchmark missing: {bp}")
        bt, ba = _extract_titles_and_authors_from_zst(bp, alias_map)
        blind_titles |= bt
        blind_authors |= ba

    books_meta: List[Dict[str, Any]] = []
    author_to_books: Dict[str, List[int]] = {}
    total_chapters = 0
    total_chars = 0
    genre_counts: Counter[str] = Counter()

    v10_val_locked_authors: Set[str] = set()
    blind_overlap_authors: Set[str] = set()

    for b_idx, book in enumerate(iter_jsonl_zst(clean_zst)):
        title = normalize_title(str(book.get("title") or ""))
        author = str(book.get("author") or "").strip()
        override_a = title_overrides.get(title)
        raw_a = override_a if override_a else author
        author_key = _canonical_author(raw_a, alias_map, fallback=f"__book_{b_idx}", strip_prefixes=sp_pref, strip_suffixes=sp_suf)
        chs = book.get("chapters") or []
        n_ch = len(chs)
        n_chars = int(book.get("totalStoryChars") or sum(len(str(c.get("text") or "")) for c in chs))
        genre = str(book.get("genre") or "unknown")
        source = _normalize_source_domain(str(book.get("source") or ""))
        raw_cast_list = list(book.get("bookCoreCast") or [])
        if is_q := (title in quarantined_titles):
            core_cast = sanitize_core_cast(raw_cast_list)[:24]
        else:
            step_c = max(1, n_ch // 60)
            sampled_texts = [str(chs[i].get("text") or "")[:2500] for i in range(0, n_ch, step_c)][:60]
            core_cast = refine_book_core_cast_maximal(raw_cast_list, sampled_texts, max_names=24, require_attested=True)

        total_chapters += n_ch
        total_chars += n_chars
        genre_counts[genre] += 1
        if not is_q:
            if title in v10_val_titles or author_key in v10_val_authors:
                v10_val_locked_authors.add(author_key)
            if title in blind_titles or author_key in blind_authors:
                blind_overlap_authors.add(author_key)

        meta = {
            "book_idx": b_idx,
            "title": title,
            "author": author,
            "author_key": author_key,
            "genre": genre,
            "source": source,
            "story_chapters": n_ch,
            "story_chars": n_chars,
            "core_cast": core_cast,
            "in_v10_val": title in v10_val_titles,
            "quarantined_mother_book": is_q,
        }
        books_meta.append(meta)
        if not is_q:
            author_to_books.setdefault(author_key, []).append(b_idx)

    # Assign splits strictly at author-group level, stratifying `zero_edit_holdout` by `(genre, source)`
    sorted_authors = sorted(author_to_books.keys())
    author_splits: Dict[str, str] = {}
    free_authors_by_strata: Dict[Tuple[str, str], List[str]] = {}

    for a_key in sorted_authors:
        if a_key in v10_val_locked_authors:
            author_splits[a_key] = "val"
        elif a_key in blind_overlap_authors:
            author_splits[a_key] = "zero_edit_holdout"
        else:
            rep_book = books_meta[author_to_books[a_key][0]]
            strata = (rep_book["genre"], rep_book["source"])
            free_authors_by_strata.setdefault(strata, []).append(a_key)

    # Target ~98 total holdout books (at least ~6% of free author groups, stratified per genre+source)
    cur_hold_books = sum(len(author_to_books[a]) for a, sp in author_splits.items() if sp == "zero_edit_holdout")
    target_hold_books = 98
    rng_sp = random.Random(20261225)
    # First pick at least 1 free author group from every genre that currently has 0 holdout books
    held_genres = {
        books_meta[b_i]["genre"]
        for a, sp in author_splits.items()
        if sp == "zero_edit_holdout"
        for b_i in author_to_books[a]
    }
    strata_keys = sorted(free_authors_by_strata.keys())
    for sk in strata_keys:
        rng_sp.shuffle(free_authors_by_strata[sk])
    for g_name in sorted({sk[0] for sk in strata_keys}):
        if g_name in held_genres:
            continue
        g_cands = [a for sk in strata_keys if sk[0] == g_name for a in free_authors_by_strata[sk]]
        if g_cands:
            pick = g_cands[0]
            author_splits[pick] = "zero_edit_holdout"
            cur_hold_books += len(author_to_books[pick])
            held_genres.add(g_name)

    # Round-robin across `(genre, source)` strata until reaching `target_hold_books`
    cursors = {sk: 0 for sk in strata_keys}
    made_progress = True
    while cur_hold_books < target_hold_books and made_progress:
        made_progress = False
        for sk in strata_keys:
            pool = free_authors_by_strata[sk]
            while cursors[sk] < len(pool) and pool[cursors[sk]] in author_splits:
                cursors[sk] += 1
            if cursors[sk] >= len(pool):
                continue
            # Proportional guard: keep single huge genre from hogging all holdout slots early
            a_cand = pool[cursors[sk]]
            cursors[sk] += 1
            author_splits[a_cand] = "zero_edit_holdout"
            cur_hold_books += len(author_to_books[a_cand])
            made_progress = True
            if cur_hold_books >= target_hold_books:
                break

    for a_key in sorted_authors:
        author_splits.setdefault(a_key, "train")

    split_counts: Counter[str] = Counter()
    for meta in books_meta:
        sp = "quarantined" if meta["quarantined_mother_book"] else author_splits[meta["author_key"]]
        meta["split"] = sp
        split_counts[sp] += 1

    train_a = {m["author_key"] for m in books_meta if m["split"] == "train"}
    val_a = {m["author_key"] for m in books_meta if m["split"] == "val"}
    hold_a = {m["author_key"] for m in books_meta if m["split"] == "zero_edit_holdout"}
    train_t = {m["title"] for m in books_meta if m["split"] == "train"}

    assert not (train_a & val_a), f"Author overlap train∩val: {train_a & val_a}"
    assert not (train_a & hold_a), f"Author overlap train∩holdout: {train_a & hold_a}"
    assert not (val_a & hold_a), f"Author overlap val∩holdout: {val_a & hold_a}"
    assert not (train_t & v10_val_titles), "V10 val titles leaked into train!"
    assert not (train_a & v10_val_locked_authors), "V10 val authors leaked into train!"
    assert not (train_t & blind_titles), "Historical blind titles leaked into train!"
    assert not (train_a & blind_authors), "Historical blind authors leaked into train!"
    assert not (train_t & quarantined_titles), "Quarantined mother book leaked into train!"

    payload = {
        "generated_at": _utc_now(),
        "total_books": len(books_meta),
        "total_unique_authors": len(sorted_authors),
        "author_aliases_loaded": len(alias_map),
        "quarantined_titles_count": len(quarantined_titles),
        "total_story_chapters": total_chapters,
        "total_story_chars": total_chars,
        "split_book_counts": dict(split_counts),
        "split_author_counts": {
            "train": len(train_a),
            "val": len(val_a),
            "zero_edit_holdout": len(hold_a),
        },
        "holdout_genre_counts": dict(
            sorted(Counter(m["genre"] for m in books_meta if m["split"] == "zero_edit_holdout").items())
        ),
        "novel_base_cpt_policy": (
            "IMPORTANT: Legacy v10_train.jsonl.zst contains ALL 98 zero_edit_holdout books (8.94%). "
            "NovelBase CPT (`ml/train/train_novel_base_cpt.py`) MUST stream `clean_complete_1200.jsonl.zst` "
            "filtered strictly to `split == 'train'` and exclude `quarantined`/`val`/`zero_edit_holdout`!"
        ),
        "v10_val_alignment": {
            "v10_val_unique_titles": len(v10_val_titles),
            "v10_val_locked_authors_in_mother": len(v10_val_locked_authors),
            "v10_val_titles_in_train": 0,
            "blind_titles_in_train": 0,
            "blind_authors_in_train": 0,
        },
        "genre_counts": dict(sorted(genre_counts.items())),
        "v10_train_zst_exists": train_zst.is_file(),
        "v10_val_zst_exists": val_zst.is_file(),
        "books": books_meta,
    }
    write_json_atomic(out_path, payload)

    summary = {
        "stage": "P1_BOOK_SPLIT_INDEX",
        "status": "PASS",
        "completed_at": _utc_now(),
        "elapsed_sec": round(time.monotonic() - t0, 2),
        "total_books": len(books_meta),
        "total_story_chapters": total_chapters,
        "total_story_chars": total_chars,
        "split_book_counts": dict(split_counts),
        "holdout_genre_count": len(payload["holdout_genre_counts"]),
        "zero_author_overlap_verified": True,
        "zero_v10_val_leakage_verified": True,
        "zero_blind_benchmark_leakage_verified": True,
        "artifact": str(out_path),
    }
    write_json_atomic(done_stamp, summary)
    print(f"[P1 DONE] {json.dumps(summary, ensure_ascii=False)}", flush=True)
    return summary


# ---------------------------------------------------------------------------
# Stage P2: ProofreadTokenizer & Normalizer v6.2 Full-Corpus Audit
# ---------------------------------------------------------------------------


def run_stage_p2_vocab_and_normalizer_audit(
    corpora_root: Path = CORPORA_ROOT,
    prep_dir: Path = PREP_DIR,
    force: bool = False,
) -> Dict[str, Any]:
    out_path = prep_dir / "vocab_oov_report.json"
    done_stamp = prep_dir / "p2_vocab_normalizer.done.json"
    if done_stamp.is_file() and out_path.is_file() and not force:
        return json.loads(done_stamp.read_text(encoding="utf-8"))

    t0 = time.monotonic()
    tok: ProofreadTokenizer = get_proofread_tokenizer()
    vocab_set = set(tok.vocab.keys())
    unused_slots = [t for t in tok.id_to_token if t.startswith("[unused")]

    clean_zst = corpora_root / "clean_complete_v10/clean_complete_1200.jsonl.zst"
    total_books = 0
    total_chapters = 0
    total_chars = 0
    sampled_tok_chapters = 0
    raw_unk_tokens = 0
    norm_unk_tokens = 0
    total_eval_tokens = 0
    oov_char_counter: Counter[str] = Counter()
    post_norm_oov_counter: Counter[str] = Counter()
    special_block_counts: Counter[str] = Counter()
    split_dialogue_paras = 0
    offset_roundtrip_checks = 0

    for b_idx, book in enumerate(iter_jsonl_zst(clean_zst)):
        total_books += 1
        chs = book.get("chapters") or []
        for c_idx, ch in enumerate(chs):
            txt = str(ch.get("text") or "")
            total_chapters += 1
            total_chars += len(txt)

            if (c_idx % 25) != 0:
                continue

            sampled_tok_chapters += 1
            view = normalize_with_offsets(txt)
            # Non-tautological offset mapping check: test real normalized clue / span replacement!
            if view.clue_spans:
                cl = view.clue_spans[0]
                os_i, oe_i = view.map_norm_span_to_orig(cl.norm_start, cl.norm_end)
                if not (0 <= os_i <= oe_i <= len(txt)) or txt[os_i:oe_i] != cl.raw_surface:
                    raise AssertionError(
                        f"Offset clue mapping mismatch at book={b_idx} ch={c_idx}: "
                        f"got {txt[os_i:oe_i]!r} != {cl.raw_surface!r}"
                    )
                marker = "§§"
                patched = apply_patch_overlay(txt, [(os_i, oe_i, marker)])
                if patched != txt[:os_i] + marker + txt[oe_i:]:
                    raise AssertionError(f"Patch overlay mismatch at book={b_idx} ch={c_idx}")
                offset_roundtrip_checks += 1
            elif len(view.normalized_text) >= 20:
                mid = len(view.normalized_text) // 2
                os_i, oe_i = view.map_norm_span_to_orig(mid, mid + 6)
                if not (0 <= os_i <= oe_i <= len(txt)):
                    raise AssertionError(f"Offset bounds error at book={b_idx} ch={c_idx}")
                marker = "§§"
                patched = apply_patch_overlay(txt, [(os_i, oe_i, marker)])
                if patched != txt[:os_i] + marker + txt[oe_i:]:
                    raise AssertionError(f"Patch overlay mismatch at book={b_idx} ch={c_idx}")
                offset_roundtrip_checks += 1

            for ch_c in txt:
                if ch_c in ("\n", "\r", " ", "\t"):
                    continue
                low_c = ch_c.lower()
                if ch_c not in vocab_set and low_c not in vocab_set:
                    oov_char_counter[ch_c] += 1

            for ch_c in view.normalized_text:
                if ch_c in ("\n", "\r", " ", "\t"):
                    continue
                low_c = ch_c.lower()
                if ch_c not in vocab_set and low_c not in vocab_set:
                    post_norm_oov_counter[ch_c] += 1

            if (c_idx % 200) == 0:
                raw_ids = tok.encode(txt[:2000])
                norm_ids = tok.encode(view.normalized_text[:2000])
                total_eval_tokens += max(1, len(norm_ids))
                raw_unk_tokens += sum(1 for i in raw_ids if i == UNK_ID)
                norm_unk_tokens += sum(1 for i in norm_ids if i == UNK_ID)

            for para in view.normalized_text.splitlines():
                p_s = para.strip()
                if not p_s:
                    continue
                b_kind = classify_special_block(p_s)
                if b_kind != "CLEAN":
                    special_block_counts[b_kind] += 1
                if SPLIT_DIALOGUE_ATTRIB_RE.search(p_s):
                    split_dialogue_paras += 1

        if total_books % 400 == 0:
            print(
                f"  [P2 scan] books={total_books} chapters={total_chapters} chars={total_chars:,} "
                f"sampled_ch={sampled_tok_chapters}",
                flush=True,
            )

    torture_raw = (
        "他说：“你好。”\n她回答：“再见。” 克莱恩·莫雷蒂 ａｂｃ１２３\u200b "
        "shā人 sǐ亡 méiyou zìjǐ zhèng府 手木仓 政*府 被口口了 ~ ～ □ █ 〇 ■ 〖 〗 ∷ ×"
    )
    torture_view = normalize_with_offsets(torture_raw)
    assert "克莱恩·莫雷蒂" in torture_view.normalized_text, "Middle dot `·` corrupted in translated name!"
    torture_toks = tok.tokenize(torture_view.normalized_text)
    torture_ids = tok.encode(torture_view.normalized_text)
    torture_norm_unks = sum(1 for i in torture_ids if i == UNK_ID)
    assert NL_ID in torture_ids, "Explicit [NL] token missing!"
    assert "ā" in torture_toks and "ǐ" in torture_toks and "é" in torture_toks, "Tone accents stripped!"
    assert "·" in torture_toks and "~" in torture_toks and "～" in torture_toks and "□" in torture_toks
    assert torture_norm_unks == 0, f"Expected 0 UNK on torture test, got {torture_norm_unks}: {torture_toks}"

    hard_neg_raw = (
        "吞了一口口水，口口声声说枪口口径20mm，得人口口称赞，口口生香，那牲口口刁，"
        "卖海鱼河蟹，红木仓库，建立占星师，肇（zhào），怎么回事?为什么，你冷不冷?怎样?"
        "军火暴力，火暴脾气，烛火乍明乍暗，涅盘之火包里，陆长弓虽是孩子，克莱恩·莫雷蒂"
        "，可怕，这真的不是ai而是人类吗？"
    )
    hard_neg_view = normalize_with_offsets(hard_neg_raw)
    assert len(hard_neg_view.clue_spans) == 0, f"Expected 0 false clues on hard negatives, got {hard_neg_view.clue_spans}"

    report = {
        "generated_at": _utc_now(),
        "tokenizer_class": "ProofreadTokenizer",
        "vocab_size_locked": tok.vocab_size,
        "bound_proofread_special_slots": PROOFREAD_SPECIAL_SLOT_PLAN,
        "remaining_free_unused_slots": len(unused_slots),
        "newline_token_verified": True,
        "accent_preservation_verified": True,
        "middle_dot_preservation_verified": True,
        "corpus_totals": {
            "books_scanned": total_books,
            "chapters_scanned": total_chapters,
            "total_chars": total_chars,
            "deep_audited_chapters": sampled_tok_chapters,
            "offset_roundtrip_assertions_passed": offset_roundtrip_checks,
        },
        "wordpiece_unk_audit": {
            "evaluated_tokens": total_eval_tokens,
            "raw_unk_tokens": raw_unk_tokens,
            "post_normalizer_unk_tokens": norm_unk_tokens,
            "raw_unk_rate": round(raw_unk_tokens / max(1, total_eval_tokens), 6),
            "post_normalizer_unk_rate": round(norm_unk_tokens / max(1, total_eval_tokens), 6),
            "torture_test_norm_unks": torture_norm_unks,
            "hard_negative_false_clues": len(hard_neg_view.clue_spans),
        },
        "top_raw_oov_chars": [
            {"char": ch, "codepoint": f"U+{ord(ch):04X}", "count": cnt}
            for ch, cnt in oov_char_counter.most_common(30)
        ],
        "top_post_norm_oov_rare_cjk": [
            {"char": ch, "codepoint": f"U+{ord(ch):04X}", "count": cnt}
            for ch, cnt in post_norm_oov_counter.most_common(30)
        ],
        "hard_negative_structure_counts_in_sample": {
            **dict(special_block_counts),
            "SPLIT_DIALOGUE_ATTRIB": split_dialogue_paras,
        },
    }
    write_json_atomic(out_path, report)

    summary = {
        "stage": "P2_VOCAB_AND_NORMALIZER_AUDIT",
        "status": "PASS",
        "completed_at": _utc_now(),
        "elapsed_sec": round(time.monotonic() - t0, 2),
        "vocab_size_locked": tok.vocab_size,
        "total_chars_scanned": total_chars,
        "raw_unk_rate": report["wordpiece_unk_audit"]["raw_unk_rate"],
        "post_normalizer_unk_rate": report["wordpiece_unk_audit"]["post_normalizer_unk_rate"],
        "torture_norm_unks": 0,
        "hard_negative_false_clues": 0,
        "newline_and_tone_and_middledot_verified": True,
        "offset_roundtrip_checks": offset_roundtrip_checks,
        "artifact": str(out_path),
    }
    write_json_atomic(done_stamp, summary)
    print(f"[P2 DONE] {json.dumps(summary, ensure_ascii=False)}", flush=True)
    return summary


# ---------------------------------------------------------------------------
# Stage P3: High-Purity Pirate Noise Banks + Contextual Wild 35B & Stratified Eval
# ---------------------------------------------------------------------------


def _brackets_balanced(s: str) -> bool:
    return are_all_brackets_well_nested(s)


def _ad_template_family_sig(surface: str) -> str:
    s = re.sub(r"https?://\S+", "<URL>", surface, flags=re.IGNORECASE)
    s = re.sub(r"\b(?:www\.|m\.)?[a-z0-9\-]+\.[a-z]{2,8}\b", "<DOM>", s, flags=re.IGNORECASE)
    s = re.sub(r"《[^》]{1,24}》", "《<BOOK>》", s)
    s = re.sub(r"\d+", "#", s)
    return re.sub(r"\s+", "", s)[:40]


_AD_FILE_EXT_REJECT = frozenset({"php", "html", "htm", "asp", "aspx", "jsp", "txt", "jpg", "jpeg", "png", "gif", "js", "css"})


def _extract_ad_root_domain(surface: str) -> str:
    for m in re.finditer(r"(?:https?://)?(?:www\.|m\.|wap\.)?([a-z0-9\-]+(?:\.[a-z0-9\-]+)*\.([a-z]{2,8}))(?![a-z0-9])", surface, re.IGNORECASE):
        if m.group(2).lower() in _AD_FILE_EXT_REJECT:
            continue
        return _root_etld1(m.group(1))
    return ""


def _extract_ad_brand_stems(surface: str, source: str = "") -> Set[str]:
    """Return canonical pirate brand stems across mirror domains & Chinese site names (cross-split firewall!)."""
    stems: Set[str] = set()
    low_all = f"{surface} {source}".lower()
    compact = re.sub(r"[\s\-_·•・∷\.\*]+", "", low_all)
    if "mayitxt" in compact or "蚂蚁" in compact:
        stems.add("stem::mayitxt")
    if "biqu" in compact or "笔趣" in compact:
        stems.add("stem::biqu")
    if "101kanshu" in compact or "101看书" in compact:
        stems.add("stem::101kanshu")
    if "ddxs" in compact or "顶点" in compact:
        stems.add("stem::ddxs")
    if "启蒙书网" in compact or "qmshu" in compact:
        stems.add("stem::qimengshu")
    if "长风文学" in compact or "长风" in compact:
        stems.add("stem::changfeng")
    if "思路客" in compact or "siluke" in compact:
        stems.add("stem::siluke")
    if "燃文" in compact or "ranwen" in compact:
        stems.add("stem::ranwen")
    if "衍墨轩" in compact:
        stems.add("stem::yanmoxuan")
    if "看书窝" in compact:
        stems.add("stem::kanshuwo")
    if "九九九" in compact or "999wx" in compact:
        stems.add("stem::999wx")
    for raw_d in (_extract_ad_root_domain(surface), _root_etld1(source.split("::")[-1]) if source else ""):
        if raw_d and raw_d != "unknown" and not raw_d.replace(".", "").isdigit():
            sld = raw_d.split(".")[0].lower()
            if len(sld) >= 4:
                stems.add(f"stem::{sld}")
                stripped = re.sub(r"^[imx](?=[a-z0-9]{4,})", "", sld)
                if len(stripped) >= 4 and stripped != sld:
                    stems.add(f"stem::{stripped}")
    return stems


def _extract_ad_brand_sld(surface: str, source: str = "") -> str:
    if "101看书" in surface or "101kanshu" in surface.lower() or "101kanshu" in source.lower():
        return "brand::101kanshu"
    rdom = _extract_ad_root_domain(surface)
    if rdom and not rdom.replace(".", "").isdigit():
        sld = rdom.split(".")[0]
        if len(sld) >= 4:
            return f"brand::{sld}"
    src_r = _root_etld1(source.split("::")[-1]) if source else ""
    if src_r and src_r != "unknown" and not src_r.replace(".", "").isdigit():
        sld = src_r.split(".")[0]
        if len(sld) >= 4:
            return f"brand::{sld}"
    return ""


def _deobfuscate_for_safety_check(s: str) -> str:
    return re.sub(r"[\s\*＊·•・_\-=/|\\`'\"~～\u200b-\u200f\ufeff]+", "", s).lower()


PIRATE_AD_PROSE_FP_RE = re.compile(
    r"(?:gov\.cn|政府机构|广告变现|免费阅读软件|西红柿投放|微博求关注|weibo\.com|首发起点.*支持正版|网站域名预注册)",
    re.IGNORECASE,
)
PIRATE_AD_STORY_GLUED_RE = re.compile(
    r"(?:(?:本站最新网址请收藏|阅读本文最新章节登陆|最新章节访问)[^\n]{22,}|"
    r"玩家|公会|系统提示|罡气|自傲|自卑|叶落|收费章节|太仓院|墨君霆|谍中谍|【暗处】)"
)
PIRATE_AD_MANGLED_SHELL_RE = re.compile(
    r"(?:lt;|gt;|&nb|&;|-->|http:///|\\/|：：|forum\.qi|(?<![a-z0-9])\d+xs\.$|蓝√色|"
    r"女生网[，,]转载$|尽在喜欢本站请点$|请记住我们网址看最新更新就到$|"
    r"本的最新章节将会优先更新在app上|请记住本书首发域名。网址|>\(\.\.一秒记住|本书首发来自，！|本章节是地址为|"
    r"(?<![a-z0-9])m\.阅读|(?<![a-z0-9])ap\.阅读|\(\.\)|（\.）|初登大宝400文字|"
    r"无弹窗阅读请。|全文免费阅读：\d+\?\d+|"
    r"来自K[，,]|m\.\.|\*\*\*|本章节是。|地址为。|提供等作品|69z,com|\.999OM|笔趣阁\.z|(?<![a-z])xs。|\+看书网|"
    r"手机阅读：\s*/\d+/|\(\.coM|^\\+请到|^复制本地址|，网址$|棋子每天更新|免费阅读，记得猎人哦|^\s*ps:|章节错误\s*[,，]\s*点此举报|"
    r"小说内容获取失败|^★百度搜索|最新章节到[a-z]{3,8}$|尽在喜欢本站|"
    r"一秒记住[，,]\s*(?:精彩随时阅读|本站为您提供|为您提供)|请访问[。.]?$|【[^】]*\.】|（[^）]*\.）|"
    r"\([^)]*\.无弹窗|全文阅读地址[:：]\s*/\d+/|请浏览\s*m\s*阅读|无弹窗在线阅读本站域名手机同步阅读请访问|"
    r"\[\.\]$|∷\.〗$|^〖∷∷|请记住我们的网址$|^推荐[:：][^。]{2,12}手机阅读[。.]?$|"
    r"^《[^》]+》最新章节\.\.\.$|^[\u4e00-\u9fff]{3,14}笔趣阁$|^[\u4e00-\u9fff]{3,14}无弹窗$|"
    r"^\s*\d+[.．]|^[^a-zA-Z\u4e00-\u9fff]*$|手机访问\s*[:：]\s*$)",
    re.IGNORECASE,
)
PS_GAME_UPDATE_FP_RE = re.compile(
    r"(?:本次更新.*(?:在线|实时|Bug|眩晕|游戏体验)|各位玩家.*(?:探索|官网|三测|支持与喜爱)|"
    r"这是一场游戏.*拼上性命|本游戏已经收到|更好的游戏体验)",
    re.IGNORECASE,
)
PS_PROMO_AND_GLUED_RE = re.compile(
    r"(?:微信添加朋友.{0,6}添加公众号|天上掉馅饼的好活动|炫酷手机等你拿|515粉丝节|"
    r"背后的独家故事.{0,20}悄悄告诉我|刘老师说电影|没有她的投资支持.{0,12}这部优秀的电影|"
    r"第\s*\d+\s*章\s*[:：]|如果您喜欢这部作品.{0,20}投推荐票|(?<!\d)1152\s*$|"
    r"[\u4e00-\u9fff]{8,}[。！？]\s*感谢在\d{4}-\d{2}-\d{2}|"
    r"第[零〇一二两三四五六七八九十百千万\d]+章.{0,24}[。！!]?$|"
    r"[A-Za-z]\d{3,5}\s*$|感谢[‘'’“”]?[’'”]?大侠|石更|[:：]\s*$|"
    r"推荐一款免费\s*app|请您关注（）|2k阅读网|%>_|"
    r"感谢[‘’“”]{2}|感谢\s*[、。]|、、|感谢\d+书币、|感谢$|"
    r"感谢(?:完中国观众|我的队友|各位地球人|世界中枢|成功支付|围脖抽奖|各位工作上的付出|了一下老板|一波白亦非|杜老板|老师们?的教导)|"
    r"【感谢[^】]{0,16}(?:世界中枢|地球人|成功支付|围脖|李总|杜老板|队友)|"
    r"围脖|抽奖平台|转发抽奖|关注我，并转评|结题|物院|哔站|交流会|感谢.{0,4}老师|—{1,2}[\u4e00-\u9fff]{2,3}[】\]]?$|"
    r"夏禹|腾讯游戏|卡拉亚：|没些对是住|都地增添|小家的支持|感谢的(?:\d|打赏|书币|起点币|支持)|\?\?'\?'\?\?|[\ue000-\uf8ff]|"
    r"p\.?\s*s\.?\s*[:：]\s*[（\(]\s*p\.?\s*s\.?\s*[:：]|[！!？?。.~～）\)：:，,]u$|1357924\?6810|([a-z])\1{4,}|（\s*）|`|\?{2,}|\(\?\?|\(\*\?\)|=？|"
    r"1=k-a=|=[a-z]-[a-z]=|西。。示|20\d{2}-(?:1[3-9]|[2-9]\d)|20\d{2}-\d{2}-(?:3[2-9]|[4-9]\d)|"
    r"(?:2[4-9]|[3-9]\d):\d{2}:\d{2}|\d{2}:[6-9]\d:\d{2}|\d{2}:\d{2}:[6-9]\d|"
    r"[\u4e00-\u9fff](?:xing|cao|bi)(?=[\u4e00-\u9fff，。！？])|"
    r"[（\(][\u4e00-\u9fff][a-zāáǎàēéěèīíǐìōóǒòūúǔùüǖǘǚǜ]{1,6}[）\)]|未完待续|,,|，，|。。\.。|"
    r"20\d{2}-\d{2}-\d{2}\d{2}:\d{2}|[\u4e00-\u9fff][@*][\u4e00-\u9fff]|"
    r"(?<!上)(?<!下)(?<!文)[\u4e00-\u9fff]/[\u4e00-\u9fff](?!预收)(?!下)(?!年)(?!月)|"
    r"xie教|d版|(?<![a-z])db(?![a-z])|求一qie|节艹|装下b|大\*算|禽/兽|女乃|里番|好jb烦|"
    r"光之圣屎|很有营养的液体|6ooo|697o|？坏坏|^\s*[^\n]{0,40}\d+\s*瓶|"
    r"(?:于是|还有|因为|所以|但是|可是|而且|不过|虽然|如果)\s*$|[╭╯╮╰]+$|"
    r"^以及奥瑞还是未成年|^以及感谢|爱你们[～~]\s*原以为|(?:\S{2,4}：[^：]{4,}\s+){2,}\S{2,4}：|"
    r"^\s*[:：]|^\s*家今天|^\s*歉，)",
    re.IGNORECASE,
)
_PS_VALID_THANKS_MARKER_RE = re.compile(
    r"(?:打赏|书币|月票|推荐票|营养液|地雷|订阅|收藏|书友|读者|大大|评论|更新|加更|催更|捧场|支持本书|支持正版|小可爱|宝子|道友|兄弟|姐妹|亲们|编辑|运营官|群|公众号|投票|粉丝|霸王票|火箭炮|手榴弹|鱼雷|炸弹)"
)
PS_STORY_GLUED_RE = re.compile(
    r"(?:(?:打赏|月票|推荐票|支持|谢谢)[。！!]\s*[\u4e00-\u9fff]{10,}(?:了|着|道|说|看|笑|对|将|把)|"
    r"(?:求推荐票|求月票|求收藏|求会员点击|谢谢大家支持)[^\n]{0,20}[！!~～]\s*[\u4e00-\u9fff]{2,}.*(?:坐在|召开|遭遇|不是|可以|会议|大婚|洛阳|崇祯|糊弄|站在|看着|瞪向|扶起)|"
    r"^[^\n]{4,}(?<!分割线)感谢在\s*20\d{2}-|"
    r"高精狙|江水|混在三国|弑天封神|长剑|灵力|魂力)"
)
ISOLATED_MULTISTAR_RE = re.compile(r"(?<!\*)\*{2,}(?!\*)|＊{2,}")
FULL_BEN_XIAO_SHUO_WM_RE = re.compile(r"全/{1,3}本/{1,3}小/{1,3}说/{1,3}网")
WILD_R18_BOOK_BLACKLIST = frozenset({
    normalize_title("东岑西舅"),
    normalize_title("叔途桐归"),
    normalize_title("都市逐美"),
    normalize_title("至尊兑换"),
    normalize_title("耕田旺夫"),
    normalize_title("港九枭雄"),
    normalize_title("实用主义者的爱情"),
    normalize_title("捻转步舞曲[花滑]"),
    # v6.6 spliced/garbled books caught by Round-27 Subagent 6
    normalize_title("指痕"),
    normalize_title("贴身经理人"),
    # v6.7 font-cipher & single-book template noise caught by Round-28 Subagent 6
    normalize_title("诡异世界，但被迫种田"),
    normalize_title("狂仙"),
    normalize_title("别人玩游戏，我修仙"),
    # v6.9 spliced / low-quality books caught by Round-32 auditors
    normalize_title("不小心与嫡姐换亲后"),
    normalize_title("种田种出好姻缘"),
    normalize_title("最强之王牌教练"),
    # v6.10 safety / adult / 评书 / encyclopedia wild books (Round-33)
    normalize_title("近身特工"),
    normalize_title("风流相公西门庆"),
    normalize_title("隋唐群英传"),
    normalize_title("梦还楚留香"),
})
WILD_DEOBF_R18_RE = re.compile(
    r"(?:抽动的速度|释放在她体内|勃发|硬挺抵着|蜜汁|湿润处|手淫|自慰器|分身挺进|"
    r"泥泞的地方|合二为一时|底裤.{0,12}拉下拉链|淫糜|私秘处|挑诱他|肉棒|蜜穴|口交|阴茎|阴道|"
    r"坚硬如铁.{0,18}快乐之源|泄了一次.{0,12}持久|快乐的顶峰|赤luo|nèi-?kù|yin娃|dang妇|合欢散|shēn-?yín|压在身下.{0,18}欲望|如何弓虽|强\*|强奸|"
    r"强\s*jian|轮\s*jian|迷\s*jian|yin\s*道|人兽|幼女.{0,6}强|下一次不就是水到渠成|荡淫地看着.{0,60}给上了|"
    r"把你办了|陶醉淫邪|臭婊子|奸杀|采花淫\*?贼|色\*?色|撸一管|淫邪之光|chun梦|"
    r"(?:小男孩|小女孩|男童|女童|孩童|幼童|少年|少女).{0,24}一丝不挂|一丝不挂.{0,24}(?:小男孩|小女孩|男童|女童)|"
    r"求我cao你|我cao你ma|插.{0,4}pi眼|夺走了.{0,6}处女之身|反爆.{0,16}处女|"
    r"看见母猪也忍不住上去干|饱暖思y[íi]ny[ùu]|架起了木仓|"
    r"幼[齿齒]|恋`?童癖|xg侵|jian杀.{0,10}少女|拐骗.{0,12}少女|弓虽女干|奸yin|"
    r"mài.{0,4}yín|卖yin|sao婆娘|sao蹄子|屁yan里生出来|跪在我的胯下|"
    r"坚挺轻轻摸了摸|挺俏的[双雙]rǔ|含住他胸前一点|内裤扯到膝下|性\|爱|穷b.{0,16}sao)",
    re.IGNORECASE,
)
WILD_ESCAPED_HTML_RE = re.compile(
    r"(?:lt;a\s+href=|\ba\s+href=|target\s*=\s*['\"]?_blank|htm[\"\\]+t[\"\\]+|</?[a-z]{1,10}(?:href|src|=)|HYPERLINK|(?:n?bsp|lt|gt|quot|amp);)",
    re.IGNORECASE,
)
WILD_STANDALONE_AD_PS_RE = re.compile(
    r"(?:^喜欢.{1,60}请大家收藏.{0,80}更新速度全网最快|请大家收藏.{0,60}更新速度全网最快|^p\.?s\.?\d*\s*[:：]|"
    r"52书库|52shuku|书友群\s*[:：]|企鹅群\s*[:：]|qq群\s*[:：]|公众号搞了一个活动|"
    r"免责声明|福利电影|客服(?:qq|mm)|读者群|粉丝群|作者闲话|感谢.{0,8}编辑|粉红票|谢谢兄弟|"
    r"六夜言情|第一时间更新|全文字阅读|无弹窗|器:无广告|;otxt|"
    r"d[ǐi]ng.{0,3}点.{0,3}小.{0,3}说|\.2.{0,3}3\..{0,3}os_|os_\(\)|os_;|八一.{0,3}中.{0,3}文网|∑fé|未完待续|[‖¤]|"
    r"天才壹秒記住|dǐng.{0,3}diǎn|随.{0,3}梦|suimеng|八一\?中文网|101\^du|猪`猪`岛|<-》|"
    r"求推[、,，]求收|求支持求了这么久|致谢及新书公告|新书《.+》开始上传|"
    r"本章节由网友上传|网友上传|新增导读|整本书的稿费|签名地址|sんц閣|Щщш|[\ue000-\uf8ff]|薄靶|嫡陆|某檠|镄嗹|"
    r"记住网址|最新网址|一秒记住|番茄.{0,8}(?:快速更新|无弹窗)|求月票|求推荐票|求收藏|求订阅|感谢.{0,20}打赏|本章完|全书完|"
    r"https?://|www\.|公众号|^《?\[?[①-⑳]\]?|^>|>$|\s>\s|^\s*[\-—·\.]{4,}\s*$|^\(\)|^【\d{2,4}】|"
    r"^(?:&&&&|——|〔|≤☆|■■)|■■|"
    r"【娴墨[:：]|^[\(（]注[:：]|^[\-—=]+.*未完待续|"
    r"by被打回原形的作者|手残党|这一章足足的有|等下努力再更|下期直播见|不好码字|懒得回复就点收藏|章节更新最快|\{\?\$\w+\?\}|"
    r"新思路中文网|叶子悠悠|【悠悠】|【叶子】|ω·u⑻|读者QQ群|最新章节！$|看书评有书友说看不懂|"
    r"话说我这小说实力提升|看到许多读者说要番外|支持作者[，,]支持正版阅读|——by.{0,20}作者|作者寄语的分割线|"
    r"谨以本章.{0,24}致敬|与体重\d+的作者无关|今天开书[！!]|立刻就有听众|※※※※|^\s*”“章节。$)",
    re.IGNORECASE,
)
WILD_NOTICE_CHAPTER_RE = re.compile(r"(?:公告|致谢|单章|上架|请假|断更|推书|新书《|强\*|强奸|重要通知|求订阅|求推荐|签约感言|分节阅读_\d+|^第\s*\d+\s*页$)")
WILD_CTX_NOISE_RE = re.compile(
    r"(?:\*\*|＊{2,}|本章未完|推荐都市大神老施新书|加入书签|mpanel|作者的话|作者有话说|"
    r"52书库|52shuku|请大家收藏.{0,60}更新速度全网最快|https?://|www\.|HYPERLINK|(?:n?bsp|lt|gt|quot|amp);|"
    r"六夜言情|第一时间更新|全文字阅读|器:无广告|;otxt|^\s*[\-—·\.]{4,}\s*$|^\(\)|^【\d{2,4}】|^——|"
    r"\{首发\}|（首发）|\(首发\)|^\s*手机阅读\s*$|看书\s*app.*更新快|[‖¤]|"
    r"免责声明|福利电影|客服(?:qq|mm)|读者群|粉丝群|作者闲话|感谢.{0,8}编辑|粉红票|谢谢兄弟|"
    r"天才壹秒記住|dǐng.{0,3}diǎn|随.{0,3}梦|suimеng|八一\?中文网|101\^du|猪`猪`岛|<-》|未完待续|"
    r"本章节由网友上传|网友上传|新增导读|整本书的稿费|签名地址|记住网址|最新网址|一秒记住|无弹窗|公众号|"
    r"求月票|求推荐票|求收藏|求订阅|感谢.{0,20}打赏|本章完|全书完|sんц閣|Щщш|[\ue000-\uf8ff]|"
    r"薄靶|嫡陆|某檠|镄嗹|^《?\[?[①-⑳]\]?|^>|>$|\s>\s|三五中文网|"
    r"思[︽︿]路[︽︿]客|落.{0,2}霞.{0,2}读.{0,2}书|第\s*\(?\s*\d+\s*/\s*\d+\s*\)?\s*页|"
    r"手机用户请浏览|更优质的阅读体验|^p\.?s\.?\d*\s*[:：]|^第\s*[零〇一二两三四五六七八九十百千万\d]+\s*[章节回]|"
    r"新书《.+》公告|致谢及新书公告|核’弹头|爆-炸|【哔|"
    r"by被打回原形的作者|手残党|这一章足足的有|等下努力再更|下期直播见|不好码字|懒得回复就点收藏|章节更新最快|\{\?\$\w+\?\}|"
    r"新思路中文网|叶子悠悠|【悠悠】|【叶子】|ω·u⑻|读者QQ群|最新章节！$|看书评有书友说看不懂|"
    r"话说我这小说实力提升|看到许多读者说要番外|支持作者[，,]支持正版阅读|——by.{0,20}作者|作者寄语的分割线|"
    r"谨以本章.{0,24}致敬|与体重\d+的作者无关|今天开书[！!]|立刻就有听众|※※※※|^\s*”“章节。$)",
    re.IGNORECASE,
)
WILD_CAST_STOPWORDS_RE = re.compile(
    r"^(?:尤其是|应该是|简直是|居然是|其实|但是|不过|虽然|因为|所以|如果|可是|而且|还是|就是|都是|也是|只是|不是|真是|正是|更是|乃是|像是|好像|似乎|仿佛|突然|忽然|竟然|居然|闻言|于是|文化|山坡|武器|怀疑|沙发|司令|安家|"
    r"越来越|全世界|经验值|华夏国|武道界|全网最|家收藏|更新速|经可以|双手撑|容易积|师改造|常怀疑|强弩之|万欧元|万点功|君爬墙|商雪脸|刘表赶|蔡大|毛利小|诸星大|贝尔摩)"
)
_WILD_CAST_BAD_TAIL = frozenset(
    "的了着过地得在是从到把被给向对和与跟为手淡冷打才我你他她它上中下里外"
    "还点听道摇望一只却见闻感心微呢将带把再并要当随赶轻拍自虽有之等发笑叹哼已吃走跑站坐看说问叫喊哭惊愣怔呆咬抓拉推抽拔挥举抬低转回进出"
)
CLEAN_FALLBACK_SITE_NAMES: Tuple[str, ...] = (
    "星辰书阁", "云梦文苑", "清风书屋", "墨香阁", "青云阅读", "竹林书坊",
    "沧海文学", "白鹿书斋", "静水流年", "明月阁", "松风书社", "雁南书屋",
    "听雨书阁", "砚台文库", "晨曦阅读", "碧落书院", "栖霞书坊", "临渊阁",
    "山海文阁", "梧桐书苑", "南山书屋", "紫藤文学", "秋水书阁", "浮生阅读",
    "澜沧书阁", "青竹文轩", "望舒书屋", "霜叶文斋", "兰陵书坊", "赤霄阅读",
    "归鸿文学", "玉壶书阁", "竹影书舍", "寒梅文苑", "翠微书屋", "松涛文馆",
    "云岫书坊", "溪声阅读", "白鹭文学", "枫林书斋", "霁月书阁", "青岚文轩",
    "汀兰书屋", "碧波文斋", "鸣蝉书坊", "长河阅读", "青崖文学", "星野书阁",
    "疏影书舍", "清露文苑", "暮云书屋", "烟雨文馆", "鹤唳书坊", "知秋阅读",
    "澄明文学", "瑶池书斋", "孤帆书阁", "竹韵文轩", "晚晴书屋", "晴雪文斋",
    "洛水书坊", "锦瑟阅读", "朔风文学", "扶摇书阁", "书山文轩", "素问书屋",
    "玄览文馆", "凌虚书坊", "观海阅读", "闻溪文学", "竹溪书斋", "清晖书阁",
    "青枫文苑", "微澜书屋", "云帆文馆",
)
BAD_SYNTH_SITE_NAMES = frozenset({"小说", "看书", "读书", "看书阁", "吧慌", "阴阳代理", "成语读书", "小说优", "侠客", "风雨", "快眼看书"})
_READ_ID_RE = re.compile(r"/?read/?(\d{4,})", re.IGNORECASE)


def _load_v10_quarantine_titles() -> Set[str]:
    qm = REPO_ROOT / "ml/data_cache_v10/quarantine_manifest.jsonl"
    out: Set[str] = set()
    if not qm.is_file():
        return out
    for raw_ln in qm.read_text(encoding="utf-8", errors="ignore").splitlines():
        ln = raw_ln.strip()
        if not ln:
            continue
        try:
            obj = json.loads(ln)
            # v6.5: load ALL quarantined titles (Gate0 clones, R18, firewall_24gram, Gate1/2/5 polluted books)
            t = normalize_title(str(obj.get("title") or obj.get("book_title") or ""))
            if t:
                out.add(t)
        except Exception:
            continue
    return out


def _ad_coarse_skeleton_sig(surface: str) -> str:
    s = re.sub(r"\s+", "", surface).lower()
    if "一秒记住【" in s:
        return "tpl::一秒记住方括号"
    if "天才一秒记住" in s:
        return "tpl::天才一秒记住"
    if "全文免费阅读_更新完毕" in s:
        return "tpl::全文免费阅读更新完毕"
    if "牢记永久域名" in s:
        return "tpl::牢记永久域名"
    if "官方永久地址" in s:
        return "tpl::官方永久地址"
    if "官方镜像" in s and "零弹窗纯文字阅读" in s:
        return "tpl::官方镜像零弹窗"
    if "推荐书友收藏" in s and "手打无错" in s:
        return "tpl::推荐书友收藏"
    if "手机阅读请直接访问" in s and "极速加载零弹窗" in s:
        return "tpl::极速加载零弹窗"
    if "浏览器搜索" in s and "第一时间追更" in s:
        return "tpl::浏览器搜索追更"
    if "请记住本书首发域名" in s:
        return "tpl::请记住本书首发域名"
    if re.search(r"提供文字.*全文阅读", s):
        return "tpl::提供文字全文阅读"
    if "六*九*中*文" in s:
        return "tpl::六九中文"
    if "小说内容获取失败" in s:
        return "tpl::小说内容获取失败"
    if "点击此处阅读" in s:
        return "tpl::点击此处阅读"
    if "本书首发来自" in s:
        return "tpl::本书首发来自"
    if "mm提供" in s:
        return "tpl::mm提供"
    if "999" in s or "九九九文学" in s or "9--9--9" in s:
        return "tpl::999wx"
    if "更新快∷无弹窗∷纯文字" in s or "更新快无弹窗纯文字" in s:
        return "tpl::更新快纯文字"
    if re.search(r"推荐[:：].+手机阅读", s):
        return "tpl::推荐手机阅读"
    if re.search(r"(?:手机阅读|全文阅读地址)[:：]/?read", s):
        return "tpl::readid手机阅读"
    if "最新章节到长风" in s:
        return "tpl::最新章节到长风"
    if re.search(r"最快更新.+最新章节", s):
        return "tpl::最快更新最新章节"
    if "按住三秒复制" in s:
        return "tpl::按住三秒复制"
    if "星文阅读" in s:
        return "tpl::星文阅读"
    if "手机用户请浏览" in s:
        return "tpl::手机用户请浏览"
    if "狂魔" in s:
        return "tpl::狂魔"
    if "仙府" in s:
        return "tpl::仙府"
    s = re.sub(r"https?://\S+", "<URL>", s)
    s = re.sub(r"\b(?:www\.|m\.|wap\.)?[a-z0-9\-]+\.[a-z]{2,8}(?:/\S*)?", "<DOM>", s)
    s = re.sub(r"\?q=[^&\s，。！]*", "?q=<Q>", s)
    s = re.sub(r"《[^》]{1,24}》", "《<BOOK>》", s)
    s = re.sub(r"【[^】]{1,28}】", "【<TAG>】", s)
    s = re.sub(r"\d+", "#", s)
    return s[:36]


_WILD_RUNON_SPLIT_RE = re.compile(r"[，。！？；：、…—,.!?;:\n“”‘’（）\(\)\[\]【】《》]+")


def _has_unpunctuated_runon(s: str, max_run: int = 55) -> bool:
    if not s:
        return False
    punct_cnt = sum(1 for c in s if c in "，。！？；：、…—")
    if punct_cnt == 0 and len(s) >= 45 and not re.search(r"[A-Za-z]{8,}", s):
        return True
    for seg in _WILD_RUNON_SPLIT_RE.split(s):
        seg_s = seg.strip()
        if len(seg_s) >= max_run and not re.fullmatch(r"[A-Za-z\s]+", seg_s):
            return True
    return False


def _clean_wild_context_para(p: str) -> str:
    s = _sanitize_text_noise(p or "")
    if not s or len(s) < 4 or WILD_CTX_NOISE_RE.search(s) or _has_unpunctuated_runon(s):
        return ""
    if any(ch in TRAD_SHINJITAI_CHAR_SET for ch in s):
        return ""
    if len(s) >= 300 and len(s) < 355 and s[-1] not in "。！？…”’」』）)】》":
        return ""
    if len(s) < 355:
        return s
    cut = s[:355]
    for idx in range(len(cut) - 1, 59, -1):
        if cut[idx] in "。！？…”’」』）)】》":
            return cut[: idx + 1]
    return ""


_CAST_SPLIT_BIGRAMS = frozenset({
    "机会", "时候", "一下", "一直", "觉得", "连忙", "眼里", "眼中", "眼睛", "大陆",
    "学院", "空间", "帝国", "修仙", "修士", "小姐", "夫人", "老夫", "管家", "阁下",
    "殿下", "斗罗", "大军", "研究", "结果",
})


def _refine_book_core_cast_with_texts(cast: Sequence[str], texts: Sequence[str]) -> List[str]:
    """Corpus-verified book_core_cast cleaner using maximal-boundary consensus + strict wild place/org suffix drop."""
    refined = refine_book_core_cast_maximal(cast, texts, max_names=24, require_attested=True)
    _wild_place_suf = frozenset("派镇村府宗阁殿谷门帮教院馆楼宫山城国郡州")
    return [nm for nm in refined if nm and nm[-1] not in _wild_place_suf]


def is_pure_standalone_pirate_ad(line: str) -> bool:
    """Return True ONLY for pure, domain-intact standalone pirate ad lines (zero prose, zero shells)."""
    raw_in = str(line or "")
    if len(raw_in) < 10 or len(raw_in) > 220:
        return False
    s = _sanitize_text_noise(raw_in)
    if len(s) < 10 or len(s) > 95:
        return False
    # Fast-path trigger check before heavy negative regexes (mathematically equivalent!)
    m_sig = STANDALONE_PIRATE_AD_SIGNAL_RE.search(s)
    if m_sig is None and not OBFUSCATED_PIRATE_LINE_RE.match(s):
        return False
    if PIRATE_AD_MANGLED_SHELL_RE.search(raw_in) or PIRATE_AD_PROSE_FP_RE.search(raw_in) or PIRATE_AD_STORY_GLUED_RE.search(raw_in):
        return False
    if PIRATE_AD_MANGLED_SHELL_RE.search(s) or PIRATE_AD_PROSE_FP_RE.search(s) or PIRATE_AD_STORY_GLUED_RE.search(s):
        return False
    if re.match(r"^[\s,，\.。;；:：!！?？\*＊0-9]", s) or re.match(r"^[零〇一二两三四五六七八九十百千万\d]+\s*[章节回卷]", s):
        return False
    if not _brackets_balanced(s) or s.count("≮") != s.count("≯"):
        return False
    if re.search(r"(?:【\s*[\.。·:：≮≯]*\s*】|（\s*）|\(\s*\)|\[\s*\])", s):
        return False
    m_lead_tag = re.match(r"^【[^】]{1,20}】\s*(.+)$", s)
    if m_lead_tag and not PIRATE_AD_SUFFIX_CTA_RE.search(m_lead_tag.group(1)):
        return False
    if EXPLICIT_R18_TERM_RE.search(s) or BROAD_EROTICA_TERM_RE.search(s):
        return False
    if JINJIANG_THANKS_PS_RE.search(s):
        return False
    if EMPTY_STRIPPED_URL_SHELL_RE.search(s):
        return False
    if INLINE_STORY_WATERMARK_EMBED_RE.search(s) or IMAGE_REF_URL_RE.search(s):
        return False
    if CHAPTER_HEADING_OR_PAGE_LINE_RE.search(s) or EMBEDDED_CHAPTER_HEADING_RE.search(s):
        return False
    if BARE_URL_LINE_RE.match(s) or EDITOR_TIMESTAMP_NOTE_RE.match(s):
        return False
    if any(q in s for q in ("“", "”", '"', "「", "」", "『", "』")):
        return False
    if PIRATE_AD_NARRATIVE_LEAK_RE.search(s):
        return False
    cjk_cnt = sum(1 for c in s if "\u4e00" <= c <= "\u9fff")
    if cjk_cnt < 5:
        return False
    if m_sig:
        prefix = s[: m_sig.start()].strip()
        prefix_cjk = sum(1 for c in prefix if "\u4e00" <= c <= "\u9fff")
        if prefix_cjk >= 14 or (prefix_cjk >= 5 and any(p in prefix for p in ("。", "！", "？", "，", "…", "."))):
            return False
        if prefix_cjk >= 2 and re.search(r"[。！？~～]", prefix) and not PIRATE_AD_PREFIX_META_RE.search(prefix):
            return False
        matches = list(STANDALONE_PIRATE_AD_SIGNAL_RE.finditer(s))
        for prev_m, next_m in zip(matches, matches[1:]):
            mid = s[prev_m.end() : next_m.start()].strip()
            mid_cjk = sum(1 for c in mid if "\u4e00" <= c <= "\u9fff")
            if mid_cjk >= 12 and any(p in mid for p in ("，", "。", "！", "？")) and not PIRATE_AD_SUFFIX_CTA_RE.search(mid):
                return False
        last_end = matches[-1].end()
        suffix = s[last_end:].strip()
        suffix_cjk = sum(1 for c in suffix if "\u4e00" <= c <= "\u9fff")
        if suffix_cjk >= 18 and any(p in suffix for p in ("，", "。", "！", "？", ".")):
            return False
        if suffix_cjk >= 7 and not PIRATE_AD_SUFFIX_CTA_RE.search(suffix):
            return False
        return True
    # Live obfuscated-pirate branch (previously dead code!)
    if OBFUSCATED_PIRATE_LINE_RE.match(s):
        if s.count("，") >= 2 or s.count("。") >= 2 or "未完待续" in s:
            return False
        if not PIRATE_AD_SUFFIX_CTA_RE.search(s) and not re.search(r"(?:记住|收藏|域名|网址|首发|更新)", s):
            return False
        return True
    return False


_PS_ALLOWED_NON_GB2312 = frozenset("啰瞭徵乾藉覆黏〇玥珺婳囧")


def _clean_author_ps_surface(line: str) -> str:
    s = _sanitize_text_noise(line)
    # Collapse doubled `PS：  ps` prefix cleanly and collapse repeated spaces
    s = re.sub(r"^\s*p\.?\s*s\.?\s*[:：]\s*(?=p\.?\s*s\.?)", "", s, flags=re.IGNORECASE)
    s = PS_TAIL_STRIP_RE.sub("", s).strip()
    # Fix glued ISO timestamps (with or without seconds) and compact timestamps
    s = re.sub(r"(20\d{2}-\d{2}-\d{2})(\d{2}:\d{2}:\d{2})", r"\1 \2", s)
    s = re.sub(r"(20\d{2}-\d{2}-\d{2})(\d{2}:\d{2})", r"\1 \2", s)
    s = re.sub(r"(20\d{2})(\d{2})(\d{2})(\d{2}:\d{2}:\d{2})", r"\1-\2-\3 \4", s)
    # Normalize genuine sentence-end ASCII `?`
    s = re.sub(r"(?<=[\u4e00-\u9fff])\?\s*$", "？", s)
    s = re.sub(r" {2,}", " ", s)
    s = re.sub(r"[，,；;、\s]+$", "", s).strip()
    return s


def is_pure_standalone_author_ps(line: str) -> bool:
    """Return True ONLY for pure standalone Author PS lines (zero LitRPG panels, quotes, Trad, `?`, dual-book, or pirate tails)."""
    raw_in = str(line or "")
    if len(raw_in) < 12 or len(raw_in) > 360:
        return False
    s = _clean_author_ps_surface(raw_in)
    if len(s) < 12 or len(s) > 220:
        return False
    if "?" in s or any(q in s for q in ("“", "”", '"', "「", "」", "『", "』")):
        return False
    # Fast-path trigger check BEFORE heavy GB2312/regex suite (mathematically equivalent!)
    is_jj_thanks = bool(JINJIANG_THANKS_PS_RE.search(s))
    if not is_jj_thanks and not (
        AUTHOR_NOTE_BLOCK_START_RE.match(s)
        or AUTHOR_NOTE_INLINE_START_RE.match(s)
        or TAIL_PS_STANDALONE_LINE_RE.match(s)
        or AUTHOR_APPEAL_TAIL_LINE_RE.match(s)
    ):
        return False
    if not _brackets_balanced(s):
        return False
    if any(ch in TRAD_SHINJITAI_CHAR_SET for ch in s):
        return False
    if any(
        "\u4e00" <= ch <= "\u9fff" and ch not in _PS_ALLOWED_NON_GB2312 and not _is_gb2312_ch(ch)
        for ch in s
    ):
        return False
    if TONE_PINYIN_SYLLABLE_RE.search(s):
        return False
    if len(re.findall(r"《[^》]{1,22}》", s)) >= 2:
        return False
    if PS_GAME_UPDATE_FP_RE.search(s) or PS_STORY_GLUED_RE.search(s) or PS_PROMO_AND_GLUED_RE.search(s):
        return False
    if "**" in s or ("□" in s and "o(╯□╰)o" not in s):
        return False
    if EXPLICIT_R18_TERM_RE.search(s) or BROAD_EROTICA_TERM_RE.search(s):
        return False
    if LITRPG_PS_PANEL_RE.search(s):
        return False
    if CHAPTER_HEADING_OR_PAGE_LINE_RE.search(s) or PS_PIRATE_HYBRID_WATERMARK_RE.search(s):
        return False
    if PS_SPLIT_RADICAL_CHECK_RE.search(s):
        return False
    if is_jj_thanks:
        return True
    body = PS_HEADER_PREFIX_RE.sub("", s).strip()
    if len(body) < 6 or not AUTHOR_META_KEYWORD_RE.search(body):
        return False
    # Reject lines that look like narrative prose slipped in after `PS:`
    if re.search(r"(?:他看着|她看着|摇摇头|点点头|冷笑道|怒喝道|拔出长剑)", body):
        return False
    # v6.7: Bare or bracketed `感谢...` lines without explicit PS header must carry an author/platform/tip marker
    if not PS_HEADER_PREFIX_RE.match(s) and re.search(r"(?:^|【|\[)感谢", s):
        if not _PS_VALID_THANKS_MARKER_RE.search(body):
            return False
    return True


def _punct_norm_key(s: str) -> str:
    return re.sub(r"[^\u4e00-\u9fffA-Za-z0-9]", "", s)[:100]


def _extract_10grams(s: str) -> Set[str]:
    norm = re.sub(r"[^\u4e00-\u9fffA-Za-z0-9]", "", s).lower()
    if len(norm) < 10:
        return set()
    return {norm[i : i + 10] for i in range(0, len(norm) - 9)}


def _extract_10grams_raw(s: str) -> Set[str]:
    raw = str(s or "").strip()
    if len(raw) < 10:
        return set()
    return {raw[i : i + 10] for i in range(0, len(raw) - 9)}


_WILD_BOOK_TITLE_QMARK_RE = re.compile(
    r"‘[^’\n]{1,16}\?[^’\n]{1,16}’|“西海\?沁园雪”"
)
_WILD_SKILL_DOT_QMARK_RE = re.compile(r"(?:[\u4e00-\u9fff]{2,6}经\?[\u4e00-\u9fff]{2,6}品|(?:幻狱|禁咒|超超禁咒|破坏龙|手持神斧|真|北京)\?[\u4e00-\u9fff]{2,8})")
_WILD_FOREIGN_PREFIX_QMARK_RE = re.compile(r"(?:郭布罗|玛恩纳|妮翁|阿敦|达恩|彼得|钱宁|大卫|爱新觉罗|埃尔杰罗|保罗|巴勃罗|布莱士)\?")
_WILD_MULTI_DOT_NICK_RE = re.compile(r"[\u4e00-\u9fff]{1,3}\?[\u4e00-\u9fff]{1,3}\?[\u4e00-\u9fff]{1,3}")
_WILD_SPURIOUS_QMARK_RE = re.compile(r"(?:隐\?私|私\?密|硬\?梆梆|迷\?魂术|威\?力|还\?有点|在\?莫西沙|离\?人离|理论\?方面|知识\?方面|和\?新界|勇士\?衣衫)")
_WILD_REAL_QMARK_INTERROG_RE = re.compile(
    r"(?:吗|呢|吧|啊|呀|么|嘛|啥|谁|哪|怎|何|岂|几|多[少长久大高]|难道|莫非|如何|是否|还是|"
    r"是不是|对不对|有没有|好不好|能不能|行不行|干嘛|凭什么|从何而来|几斤几两|怎么回事|能一样|"
    r"什么意思|哪里|为何|真的|单挑|讨说法|瞎说|还想跑|自己人|几十万|又买地|说话|大猩猩|"
    r"徐教授|这么快|青澄|魔兽领主|3人|金发大师|下手|防御|撞桌角|痛?苦|消失|鸟王|你是|废话|哦|咦|哈|走|几许|唉|嗯|了|啦)$|"
    r"(?:什么|怎么|怎样|谁|哪|为何|多少|多长|多久|多大|难道|莫非|如何|是否|还是|是不是|对不对|"
    r"有没有|好不好|能不能|行不行|明明|怎么不|还不|干嘛|凭什么|竟拿|有这么|还要去|能有多|从何而来|几斤几两|单挑|讨说法|"
    r"几许|有必要|区区|居然还|竟然还|以为.{0,8}(?:还|不)|又能|怎能|突然怕了|岂能|哪能)"
)
_WILD_ECHO_RIGHT_RE = re.compile(r"^(?:不|别|看|这|那|你|我|他|她|您|关|谁|就|才|竟|哈|哼|林素|楚留香|爱诺|天星城|卿墨染|将破损|宋晴|弗罗伦丝)")
_WILD_ECHO_REACT_RE = re.compile(r"^[^。！？；：“”\n]{0,10}(?:笑|挑眉|诧异|惊讶|愣|惊叫|失笑|摇头|点头)")
_WILD_COMMA_BEFORE_TAIL_RE = re.compile(
    r"(?:之后|时间|下来|下去|出来|过来|这里|那里|现在|如今|说着|互握|重启|恶意|可汗|游曳|会议|地图|奇珍|一次|清水|徐辉祖|在一起|这些|众人|瞬间)$"
)
_WILD_COMMA_RIGHT_START_RE = re.compile(
    r"^(?:但是|可是|不过|然而|而且|于是|然后|并且|接着|紧跟着|说道|美其名曰|时间长了|一个|皮壳|大多|无穷|冠以|让人|所以|因此|但|可|而|却)"
)
_WILD_KNOWN_NAME_OR_WORD_HOLE_RE = re.compile(
    r"(?:苯二氮\?类|生\?胀|柔顺\?和|小\?山|林貌\?缝|给\?飞|给\?起来|里\?出了|失\?状态|靠裙\?关系|原本\?量着|"
    r"幽\?万影蛇|苏\?胭|发小\?莛东|黄土一\?罢了|地\?术|首\?们|电池\?|抗\?伟大|每次到\?都会|"
    r"其上\?鴸|朱常\?|刘\?|季\?|汤天\?|殷\?|周\?|赵丽\?|胤\?|罗\?|士\?|敖青\?|(?<!几)许\?|长孙周\?)"
)
_WILD_PAREN_GLOSS_RE = re.compile(r"[（\(][^）\)]{0,18}(?:注|拼音|读音|读作|音)[:：][^）\)]{0,24}[）\)]")
_WILD_BARE_PAREN_PINYIN_GLOSS_RE = re.compile(
    r"(?<=[\u4e00-\u9fff])[（\(]\s*[a-zāáǎàēéěèīíǐìōóǒòūúǔùüǖǘǚǜ]{1,7}(?:\s*[一二三四轻1-4]声)?\s*[）\)]|"
    r"[（\(][^）\)]{10,}[a-z]{2,}[·•\s][a-z]{2,}[^）\)]*[）\)]",
    re.IGNORECASE,
)


def _classify_wild_qmark_kind(s: str, q_idx: int) -> Optional[str]:
    """High-precision v6.10 P3-only classifier: interrogative guard FIRST, strict foreign `·->?`,
    zero `《》`/`【】` FPs, zero spurious `?`, genuine mid-word GBK `?` holes, and declarative comma-corrupt `?`.
    """
    from ml.prep.confusion_and_typo_engine import _DOT_EXTEND_TRANSLIT_CHARS
    if q_idx <= 0 or q_idx + 1 >= len(s):
        return None
    win_h = s[max(0, q_idx - 3) : min(len(s), q_idx + 4)]
    win_wide = s[max(0, q_idx - 5) : min(len(s), q_idx + 6)]
    prev_span = s[max(0, q_idx - 22) : q_idx]
    clause_before = re.split(r"[，,。！？!?；;：“”‘’（）\(\)\[\]【】\n]", prev_span)[-1]
    prev_with_q = re.split(r"[，,。！？!?；;：（）\(\)\n]", prev_span)[-1]
    right_clause = s[q_idx + 1 : min(len(s), q_idx + 12)]
    rest_clause = s[q_idx + 1 : min(len(s), q_idx + 19)]
    # 0. Spurious-spliced `?` inside intact words -> None
    if _WILD_SPURIOUS_QMARK_RE.search(win_h):
        return None
    # 1. Explicit foreign name prefix (`保罗?乔治`, `巴勃罗?巴尔卡斯`, `布莱士?帕斯卡`, `爱新觉罗?玄烨`) & `·->?`
    if _WILD_FOREIGN_PREFIX_QMARK_RE.search(win_wide) or _WILD_MULTI_DOT_NICK_RE.search(win_wide):
        return "wild_foreign_name_qmark"
    if is_foreign_name_qmark_dot(s, q_idx):
        return "wild_foreign_name_qmark"
    # 2. Real halfwidth `?` interrogative guard FIRST (before `l_run`/`r_run` and bracket checks!)
    if s[q_idx - 1] in "吗呢吧啊呀么嘛唉嗯啥谁哪怎了啦哦咦哈":
        return None
    if _WILD_REAL_QMARK_INTERROG_RE.search(clause_before):
        return None
    if re.match(r"^“[\u4e00-\u9fff0-9]{1,6}$", prev_with_q):
        return None
    # 3. Specific non-bracket book/skill `·` -> `?`
    for bm in _WILD_BOOK_TITLE_QMARK_RE.finditer(s):
        if bm.start() < q_idx < bm.end():
            return "wild_foreign_name_qmark"
    for sm in _WILD_SKILL_DOT_QMARK_RE.finditer(s):
        if sm.start() < q_idx < sm.end():
            return "wild_foreign_name_qmark"
    # 4. Positive explicit known missing-char / GBK hole check
    is_known_hole = bool(_WILD_KNOWN_NAME_OR_WORD_HOLE_RE.search(win_h))
    if not is_known_hole:
        l_run = 0
        while q_idx - 1 - l_run >= 0 and s[q_idx - 1 - l_run] in _DOT_EXTEND_TRANSLIT_CHARS:
            l_run += 1
        r_run = 0
        while q_idx + 1 + r_run < len(s) and s[q_idx + 1 + r_run] in _DOT_EXTEND_TRANSLIT_CHARS:
            r_run += 1
        if (l_run >= 2 and r_run >= 2) or (l_run >= 1 and r_run >= 3) or (l_run >= 3 and r_run >= 1):
            return "wild_foreign_name_qmark"
    if not is_genuine_gbk_qmark_hole(s, q_idx):
        return None
    if is_known_hole:
        return "wild_gbk_qmark_hole"
    if re.search(r"^[^。！？；：“”\n]{0,18}？", rest_clause):
        return None
    if len(clause_before) <= 5 and (_WILD_ECHO_RIGHT_RE.search(right_clause) or _WILD_ECHO_REACT_RE.search(right_clause)):
        return None

    # 5. Strict positive GBK hole grammatical / name pattern (zero `？` in sentence, NO blind fallback!)
    if "？" not in s and len(clause_before) <= 3 and clause_before:
        if (
            clause_before[-1] in "给一被把里失靠抗到幽地首"
            and ("\u4e00" <= s[q_idx + 1] <= "\u9fff")
        ):
            return "wild_gbk_qmark_hole"

    # 6. Strict positive declarative comma-corrupt `?` (zero `？` in sentence, NO blind catch-all!)
    if (
        "？" not in s
        and s.count("?") < 2
        and not re.search(r"[\u4e00-\u9fff],[\u4e00-\u9fff]", s)
        and not right_clause.startswith(("的", "地", "得", "了", "着", "过"))
        and len(clause_before) >= 4
        and ("\u4e00" <= s[q_idx - 1] <= "\u9fff")
        and ("\u4e00" <= s[q_idx + 1] <= "\u9fff")
        and (
            _WILD_COMMA_BEFORE_TAIL_RE.search(clause_before)
            or _WILD_COMMA_RIGHT_START_RE.search(right_clause)
        )
    ):
        return "wild_comma_qmark_corrupt"
    return None


# v6.10: derive wild-safe inline watermark regex excluding bare `免费小说网|` (never mutates v10_clean_seven_gates.py!)
WILD_EXTRA_WATERMARK_INLINE_RE = re.compile(
    EXTRA_WATERMARK_INLINE_RE.pattern.replace("免费小说网|", ""),
    re.IGNORECASE,
)
OBFUSCATED_PIRATE_WM_INLINE_RE = re.compile(
    r"(?:[○◇□▽☆△●◎♂♀↖↙↗↘℃℉№※◆★]+)?番[^。\n]{0,10}茄[^。\n]{0,28}(?:\.(?:com|net|org|cc|la)|f`?q`?-?x`?-?s|`--\.-[^\s\u4e00-\u9fff]+|网[☆◇△▽○□`\-'\.]*|\.[☆◇△▽○□`\-'\.]*)|"
    r"(?:[○◇□▽☆△●◎♂♀↖↙↗↘℃℉№※◆★]+)?长[^。\n]{0,8}风[^。\n]{0,8}文(?:[^。\n]{0,8}学)?(?:[，,][^\s\u4e00-\u9fff]{0,12})?|"
    r"`长`风`文学`|"
    r"\[\.?就到叶子悠悠~?\]|【(?:叶子|悠悠)】|【猫扑更新最快最全的免费】|`?乐`文`?|"
    r"★精～彩`东'方’文'○M手打★[0-9a-zA-Z]+|~?щ[~{\[\]]+lā",
    re.IGNORECASE,
)
WILD_KAOMOJI_BOX_RE = re.compile(
    r"(?:[╰\(（][^）\)\n]{0,8}□[^）\)\n]{0,8}[）\)╯︵]|[=￣▔\"'‵]□[=￣▔\"'′]|是□|◇◆[，,]?□)"
)
_WILD_CJK_FLANKED_TONELESS_RE = re.compile(
    r"(?<=[\u4e00-\u9fff])(?:lou|xing|fu|zai|ji|kao|zhi|xian|yan|cuo)(?=[\u4e00-\u9fff])"
)


_FAST_WILD_CLUE_PRECHECK_RE = re.compile(
    r"[A-Za-z\uff21-\uff3a\uff41-\uff5aāáǎàēéěèīíǐìōóǒòūúǔùüǖǘǚǜĀÁǍÀĒÉĚÈĪÍǏÌŌÓǑÒŪÚǓÙÜǕǗǙǛ`?\*＊□█■ᦁ\\÷◎●○♂♀¤☆△]|"
    r"口口|木仓|火暴|火乍|弓单|火包|弓虽|犭句|番茄|全[/\\]+本|小[/\\]+说|"
    r"阅读|小说|文学|看书|书城|书屋|书签|藏书|阅址|文无广告|最快更新|更多更快|最新章节|一秒记住|一秒記住|"
    r"章节(?:更)?多|章节错误|本站|手机|红甘泉|无限好文|葵葵|心动热线|二改|翠微居|免登录|龍鳳|龙凤|抢购|"
    r"言情|惊[?？]?蛰|晉|晋[\s/／|\\]*江|粉丝群|书友群|读者群|企鹅群|VIP群|第\s*\d+\s*/\s*\d+\s*页|"
    r"六夜|第一时间|全文字|无弹窗|无广告|otxt|情人阁|落霞|万相|快眼|九九|303|166|17K|7017|b3939"
)


def _detect_wild_dirty_signals(para: str) -> List[str]:
    """Detect high-precision real-world wild corruption types in a complete, non-truncated raw paragraph."""
    if not para or len(para) < 28 or len(para) > 780:
        return []
    if not _FAST_WILD_CLUE_PRECHECK_RE.search(para) and (len(para) < 240 or para.count("“") < 3):
        return []
    s = _sanitize_text_noise(para)
    if len(s) < 28 or len(s) > 650:
        return []
    if s[-1] not in VALID_CLEAN_PARA_END_CHARS:
        return []
    if any(ch in TRAD_SHINJITAI_CHAR_SET for ch in s):
        return []
    if any("\u4e00" <= ch <= "\u9fff" and ch not in ("啰", "瞭", "徵", "乾", "藉", "覆", "黏", "〇") and not _is_gb2312_ch(ch) for ch in s):
        return []
    # Reject raw HTML or unpunctuated walls
    if HTML_TAG_OR_ENTITY_RE.search(para):
        return []
    punct_cnt = sum(1 for c in s if c in "，。！？；：、…—")
    if (len(s) > 100 and (punct_cnt / len(s)) < 0.02) or _has_unpunctuated_runon(s):
        return []
    if "***" in s or "＊＊＊" in s or "??" in s or s.count("?") >= 3 or "□□" in s or "‖" in s or "¤" in s:
        return []
    if CHAPTER_HEADING_OR_PAGE_LINE_RE.search(s) or BARE_URL_LINE_RE.match(s):
        return []
    # De-obfuscated safety / porn-ad / PS exclusion
    deob = _deobfuscate_for_safety_check(s)
    if (
        EXPLICIT_R18_TERM_RE.search(s)
        or BROAD_EROTICA_TERM_RE.search(s)
        or EXPLICIT_R18_TERM_RE.search(deob)
        or WILD_DEOBF_R18_RE.search(s)
        or WILD_DEOBF_R18_RE.search(deob)
    ):
        return []
    if is_pure_standalone_pirate_ad(s) or is_pure_standalone_author_ps(s):
        return []
    if sum(1 for c in s if "\u4e00" <= c <= "\u9fff") < 16:
        return []
    # Exclude math/quantity `*` (`100*200`) and Markdown `**bold**`
    if re.search(r"\d\s*[\*＊]\s*\d|\*\*[^*\n]{1,18}\*\*", s):
        return []

    tags: List[str] = []

    s_no_gloss = _WILD_BARE_PAREN_PINYIN_GLOSS_RE.sub("", _WILD_PAREN_GLOSS_RE.sub("", s))
    has_pinyin = False
    for m in TONE_PINYIN_SYLLABLE_RE.finditer(s_no_gloss):
        raw_tok = m.group(0)
        if _is_european_loanword(raw_tok) or not segment_pinyin_syllables(raw_tok):
            continue
        ns, ne = m.start(), m.end()
        left_ch_p = s_no_gloss[ns - 1] if ns > 0 else ""
        right_ch_p = s_no_gloss[ne] if ne < len(s_no_gloss) else ""
        if not (("\u4e00" <= left_ch_p <= "\u9fff") or ("\u4e00" <= right_ch_p <= "\u9fff")):
            if re.search(r"[A-Za-zÀ-ÿ\u1E00-\u1EFF]['\s]+$", s_no_gloss[max(0, ns - 14) : ns]) or re.match(r"^['\s]+[A-Za-zÀ-ÿ\u1E00-\u1EFF]", s_no_gloss[ne : min(len(s_no_gloss), ne + 14)]):
                continue
        pre_ctx = s_no_gloss[max(0, ns - 4) : ns]
        post_ctx = s_no_gloss[ne : min(len(s_no_gloss), ne + 3)]
        if PAREN_PRONUNCIATION_GLOSS_PREFIX_RE.search(pre_ctx) and PAREN_PRONUNCIATION_GLOSS_SUFFIX_RE.search(post_ctx):
            continue
        has_pinyin = True
        break
    if not has_pinyin and FULLWIDTH_PINYIN_RE.search(s_no_gloss):
        has_pinyin = True
    if not has_pinyin:
        for m in TONELESS_INLINE_PINYIN_RE.finditer(s_no_gloss):
            low_p = m.group(1).lower()
            if low_p in KNOWN_TONELESS_DISYLLABIC_PINYIN or low_p in VALID_MANDARIN_SYLLABLES:
                has_pinyin = True
                break
        if not has_pinyin and _WILD_CJK_FLANKED_TONELESS_RE.search(s_no_gloss):
            has_pinyin = True
    if has_pinyin:
        tags.append("wild_pinyin_censor")

    if CJK_BACKTICK_RE.search(s):
        tags.append("wild_backtick_split")

    has_gbk_q = False
    has_comma_q = False
    has_fn_q = False
    classified_q_idxs: Set[int] = set()
    for m in GBK_QMARK_HOLE_RE.finditer(s):
        q_kind = _classify_wild_qmark_kind(s, m.start())
        if q_kind == "wild_foreign_name_qmark":
            has_fn_q = True
            classified_q_idxs.add(m.start())
        elif q_kind == "wild_comma_qmark_corrupt":
            has_comma_q = True
            classified_q_idxs.add(m.start())
        elif q_kind == "wild_gbk_qmark_hole":
            has_gbk_q = True
            classified_q_idxs.add(m.start())
    if has_gbk_q:
        tags.append("wild_gbk_qmark_hole")
    if has_comma_q:
        tags.append("wild_comma_qmark_corrupt")
    if has_fn_q:
        tags.append("wild_foreign_name_qmark")

    # Recoverable censor placeholders only (strip obfuscated WMs, kaomoji `□`, legends & junk FIRST!)
    if ISOLATED_MULTISTAR_RE.search(s):
        return []
    s_wm_check = re.sub(
        r"(?:(?:名叫|叫|一家|酒店|客栈|酒楼)[^，。]{0,6}情人阁|情人阁[^，。]{0,6}(?:小酒店|酒店|客栈|酒楼))",
        "",
        s,
    )
    has_obf_wm = bool(OBFUSCATED_PIRATE_WM_INLINE_RE.search(s_wm_check))
    s_for_box = WILD_KAOMOJI_BOX_RE.sub("", OBFUSCATED_PIRATE_WM_INLINE_RE.sub("", s))
    if has_real_censor_placeholder(s_for_box) or ("□" in s_for_box):
        has_clueless_multi = bool(re.search(r"[\*＊]{2,}|□{2,}|█{2,}|口口", s_for_box))
        has_single_star_cjk = bool(re.search(r"(?<=[\u4e00-\u9fff])[\*＊](?=[\u4e00-\u9fff])", s_for_box))
        if has_single_star_cjk or ("□" in s_for_box and not has_clueless_multi) or (not has_clueless_multi):
            tags.append("wild_censor_box")

    if len(s) >= 36 and ("，" in s or "。" in s) and (
        has_obf_wm
        or WILD_EXTRA_WATERMARK_INLINE_RE.search(s_wm_check)
        or re.search(r"六夜言情|第一时间更新|全文字阅读|无弹窗|器:无广告|;otxt", s_wm_check, re.I)
        or re.search(r"【(?:零点看书|风云阅读网\.?|[\u4e00-\u9fff]{2,8}(?:看书|阅读网|小说网|文学网)\.?)】", s_wm_check)
    ):
        tags.append("wild_inline_watermark")

    for sp_pair in ACTIVE_SPLIT_RADICALS:
        idx = s.find(sp_pair)
        if idx >= 0 and is_clean_split_radical_hit(s, sp_pair, idx):
            tags.append("wild_split_radical")
            break

    # Strict `wild_brick_dialogue_collapse`: >=3 attributed dialogue utterances in a single long brick paragraph!
    attrib_hits = len(re.findall(r"(?:[说答问叫笑喝道叹喊]|开口|低声|沉声|冷声)[:：]?\s*“[^”]{6,}”", s))
    if len(s) >= 240 and "\n" not in s and attrib_hits >= 3 and s.count("“") == s.count("”"):
        tags.append("wild_brick_dialogue_collapse")

    has_real_hw_q_or_bang = bool(re.search(r"[\u4e00-\u9fff]!(?=[\u4e00-\u9fff”’」』]|$)", s)) or any(
        (m.end() - 1) not in classified_q_idxs
        for m in re.finditer(r"[\u4e00-\u9fff]\?(?=[\u4e00-\u9fff”’」』]|$)", s)
    )
    if len(tags) >= 1 and (re.search(r"[\u4e00-\u9fff][,;:]\s*[\u4e00-\u9fff]", s) or has_real_hw_q_or_bang):
        tags.append("wild_halfwidth_punct")

    return tags


DETERMINISTIC_WILD_PINYIN_WORD_RESTORE: Tuple[Tuple[str, str], ...] = (
    ("弓虽女干", "强奸"), ("木亥弓单", "核弹"),
    ("火暴火乍", "爆炸"), ("火乍弓单", "炸弹"), ("子弓单", "子弹"),
    ("长、木仓", "长枪"), ("手、木仓", "手枪"), ("步、木仓", "步枪"), ("机、木仓", "机枪"),
    ("手木仓", "手枪"), ("步木仓", "步枪"), ("开木仓", "开枪"), ("长木仓", "长枪"), ("机木仓", "机枪"),
    ("méiyou", "没有"), ("méiyǒu", "没有"), ("meiyou", "没有"),
    ("zìjǐ", "自己"), ("zìji", "自己"), ("ziji", "自己"),
    ("shìjiè", "世界"), ("shijie", "世界"),
    ("zhīdao", "知道"), ("zhīdào", "知道"), ("zhidao", "知道"),
    ("kěnéng", "可能"), ("keneng", "可能"),
    ("yīyàng", "一样"), ("yiyàng", "一样"), ("yiyang", "一样"),
    ("qīngchu", "清楚"), ("qingchu", "清楚"),
    ("jīngyàn", "经验"), ("jingyàn", "经验"), ("jingyan", "经验"),
    ("shénme", "什么"), ("shenme", "什么"),
    ("zěnme", "怎么"), ("zenme", "怎么"),
    ("yīnwèi", "因为"), ("yinwei", "因为"),
    ("suǒyǐ", "所以"), ("suoyi", "所以"),
    ("zhèyàng", "这样"), ("shíhou", "时候"), ("dìfāng", "地方"),
    ("专mén", "专门"), ("专én", "专门"), ("危险xìng", "危险性"), ("cāo控", "操控"),
    ("zhèng府", "政府"), ("zheng府", "政府"), ("政*府", "政府"),
    ("shā人", "杀人"), ("sǐ亡", "死亡"),
)
GOLDEN_POST_GATE_REJECT_RE = re.compile(
    r"(?:女干|木亥|火乍|弓单|弓虽|木仓|火包|◎|□|■|█|\*\*|全//本|阅读地址是[，,。]|这一章足足|等下努力再更|更优质的阅读体验|手机用户请浏览|迅衰竭而死|半响|着作|为是古九州|早夏最古老)"
)
GOLDEN_SUGGESTIVE_FILTER_RE = re.compile(
    r"(?:春药|催情|淫|娼|妓|裸体|胴体|酥胸|丰臀|娇喘|呻吟|下体|肉棒|蜜穴|双修采补|调教|凌辱|架起了木仓|小鹿角|支棱起了角角|陪酒陪睡|艳照)"
)
GOLDEN_MOBILE_READ_PROMO_RE = re.compile(
    r"手机用户请浏览[^。\n]{0,30}阅读[，,]?\s*更优质的阅读体验[。！!]?(?:\s*\d{0,6})?",
    re.IGNORECASE,
)


def _try_build_deterministic_golden_wild_pair(item: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    raw_p = _sanitize_text_noise(item["raw_paragraph"])
    if not raw_p or raw_p[-1] not in VALID_CLEAN_PARA_END_CHARS:
        return None
    if GOLDEN_SUGGESTIVE_FILTER_RE.search(raw_p):
        return None
    if is_pure_standalone_author_ps(raw_p):
        return None
    if normalize_title(str(item.get("book_title") or "")) == normalize_title("全世界都在等宿主翻车"):
        return None
    if "无`错" in raw_p or "矿工队" in raw_p or "石匝" in raw_p or "木留" in raw_p:
        return None
    if raw_p.count("。") >= 5 and raw_p.count("。") > raw_p.count("，") * 2:
        return None
    # Skip unrecoverable / comma-qmark ambiguous items from golden ground truth
    if "wild_comma_qmark_corrupt" in (item.get("tags") or ()):
        return None

    cand = GOLDEN_MOBILE_READ_PROMO_RE.sub("", raw_p)
    cand = FULL_BEN_XIAO_SHUO_WM_RE.sub("", cand)
    cand = OBFUSCATED_PIRATE_WM_INLINE_RE.sub("", cand)
    for dirty_w, clean_w in DETERMINISTIC_WILD_PINYIN_WORD_RESTORE:
        if dirty_w in cand:
            cand = cand.replace(dirty_w, clean_w)
    for sp_pair, sp_target in ACTIVE_SPLIT_RADICALS.items():
        idx_sp = cand.find(sp_pair)
        while idx_sp >= 0:
            if is_clean_split_radical_hit(cand, sp_pair, idx_sp):
                # Extra guard against `骄阳似火包拯` -> `骄阳似炮拯`
                pre_c = cand[max(0, idx_sp - 3) : idx_sp]
                post_c = cand[idx_sp + len(sp_pair) : idx_sp + len(sp_pair) + 2]
                if sp_pair == "火包" and (pre_c.endswith("似") or post_c.startswith("拯")):
                    idx_sp = cand.find(sp_pair, idx_sp + len(sp_pair))
                    continue
                if sp_pair == "弓虽" and post_c.startswith(("然", "如")):
                    idx_sp = cand.find(sp_pair, idx_sp + len(sp_pair))
                    continue
                cand = cand[:idx_sp] + sp_target + cand[idx_sp + len(sp_pair) :]
                idx_sp = cand.find(sp_pair, idx_sp + 1)
            else:
                idx_sp = cand.find(sp_pair, idx_sp + len(sp_pair))

    # Backtick handling: inside `《...》` -> `·`, paired `` `...’ `` -> `‘`, foreign-name `·`, else strip
    bt_book_spans = [m_bk.span() for m_bk in re.finditer(r"《[^》\n]+》", cand)]
    for m_bt in reversed(list(re.finditer(r"(?<=[\u4e00-\u9fff])`+(?=[\u4e00-\u9fff])", cand))):
        bs, be = m_bt.start(), m_bt.end()
        if (be - bs) == 1 and any(b_s < bs < b_e for b_s, b_e in bt_book_spans):
            cand = cand[:bs] + "·" + cand[be:]
        elif (be - bs) == 1 and "’" in cand[be : min(len(cand), be + 24)] and "‘" not in cand[max(0, bs - 8) : bs]:
            cand = cand[:bs] + "‘" + cand[be:]
        elif (be - bs) == 1 and is_foreign_name_qmark_dot(cand, bs):
            cand = cand[:bs] + "·" + cand[be:]
        else:
            cand = cand[:bs] + cand[be:]

    for m in reversed(list(GBK_QMARK_HOLE_RE.finditer(cand))):
        if is_foreign_name_qmark_dot(cand, m.start()):
            cand = cand[: m.start()] + "·" + cand[m.end() :]

    cand = FULL_BEN_XIAO_SHUO_WM_RE.sub("", cand)
    cand = OBFUSCATED_PIRATE_WM_INLINE_RE.sub("", cand)
    cand = WILD_EXTRA_WATERMARK_INLINE_RE.sub("", cand).strip()
    if cand == raw_p or not cand:
        return None
    # Post-gate: reject leftover promo tail, split radicals, censor glyphs, empty quotes, comma-to-period, `來`/`沒`/`6军`
    if GOLDEN_POST_GATE_REJECT_RE.search(cand) or is_pure_standalone_author_ps(cand) or is_pure_standalone_pirate_ad(cand):
        return None
    if "“”" in cand or "來" in cand or "沒" in cand or "6军" in cand:
        return None
    if raw_p.count("，") > cand.count("，") and cand.count("。") > raw_p.count("。"):
        return None
    if "wild_foreign_name_qmark" not in (item.get("tags") or ()) and re.search(r"(?<=[\u4e00-\u9fff])·(?=[\u4e00-\u9fff])", cand):
        if not re.search(r"《[^》]*·[^》]*》", cand):
            return None
    if any(
        "\u4e00" <= ch <= "\u9fff" and ch not in ("啰", "瞭", "徵", "乾", "藉", "覆", "黏", "〇")
        and not _is_gb2312_ch(ch)
        for ch in cand
    ):
        return None
    if cand[-1] not in VALID_CLEAN_PARA_END_CHARS:
        return None
    if len(cand) >= 40 and is_gold_clean_window([cand], min_chars=40, max_chars=480):
        return {
            **item,
            "noisy_text": raw_p,
            "clean_target": cand,
            "ground_truth_method": "deterministic_verified_gold_gate",
        }
    return None


def _is_gb2312_ch(ch: str) -> bool:
    try:
        ch.encode("gb2312")
        return True
    except UnicodeEncodeError:
        return False


def _waterfill_cap_by_source(items: Sequence[Dict[str, Any]], max_share: float) -> List[Dict[str, Any]]:
    """Largest integer per-source cap C such that C / sum(min(cnt, C)) <= max_share (never collapses small sources!)."""
    if not items:
        return []
    src_counts = Counter(_normalize_source_domain(x.get("source") or "unknown") for x in items)
    max_raw = max(src_counts.values())
    if max_raw / len(items) <= max_share:
        return list(items)
    best_c = 1
    vals = list(src_counts.values())
    for c in range(max_raw, 0, -1):
        tot_c = sum(min(v, c) for v in vals)
        eff_top = min(max_raw, c)
        if tot_c > 0 and (eff_top / tot_c) <= max_share:
            best_c = c
            break
    kept_per_src: Counter[str] = Counter()
    out: List[Dict[str, Any]] = []
    for x in items:
        s = _normalize_source_domain(x.get("source") or "unknown")
        if kept_per_src[s] < best_c:
            kept_per_src[s] += 1
            out.append(x)
    return out


def _wild_group_key(item: Dict[str, Any]) -> str:
    a = str(item.get("author") or "").strip().lower()
    return f"auth::{a}" if a else f"title::{item['book_title']}"


def _partition_wild_items_stratified(
    all_wild: Sequence[Dict[str, Any]],
    max_wild_35b: int = 36_000,
    max_wild_eval: int = 2_000,
) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]], List[Dict[str, Any]], Counter[str]]:
    """Stratify author-groups by `(primary_source, has_golden)` with strict 0 overlap & water-filling source caps."""
    groups: Dict[str, List[Dict[str, Any]]] = {}
    group_has_golden: Dict[str, bool] = {}
    src_item_totals: Counter[str] = Counter()

    for w in all_wild:
        gk = _wild_group_key(w)
        groups.setdefault(gk, []).append(w)
        src_item_totals[_normalize_source_domain(w.get("source") or "unknown")] += 1

    # Detect which author-groups contain at least one verified deterministic golden item
    for gk, rows in groups.items():
        group_has_golden[gk] = any(_try_build_deterministic_golden_wild_pair(r) is not None for r in rows)

    # Stratify author-groups by `(primary_source, has_golden)` -> smaller sources send ~40% of groups to eval!
    strata_groups: Dict[Tuple[str, bool], List[str]] = {}
    for gk, rows in groups.items():
        prim_src = Counter(_normalize_source_domain(r.get("source") or "unknown") for r in rows).most_common(1)[0][0]
        strata_groups.setdefault((prim_src, group_has_golden[gk]), []).append(gk)

    eval_group_set: Set[str] = set()
    for (prim_src, has_g), g_list in sorted(strata_groups.items()):
        g_sorted = sorted(g_list, key=lambda x: _stable_hash_int(f"wild_eval_strat_v8::{x}"))
        if src_item_totals[prim_src] < 1000:
            frac = 0.42
        else:
            frac = 0.24 if has_g else 0.16
        n_take = int(round(len(g_sorted) * frac))
        if has_g and len(g_sorted) >= 2:
            n_take = max(1, n_take)
        elif src_item_totals[prim_src] < 1000 and len(g_sorted) >= 3:
            n_take = max(1, n_take)
        n_take = min(len(g_sorted) - 1, n_take) if len(g_sorted) >= 2 else 0
        eval_group_set.update(g_sorted[:n_take])

    eval_candidates = [w for w in all_wild if _wild_group_key(w) in eval_group_set]
    pool_35b_candidates = [w for w in all_wild if _wild_group_key(w) not in eval_group_set]

    # Build `wild_golden` strictly from `eval_group_set` (1 per chapter, per-book <= 5, 木仓->枪 <= 25, 手机用户 <= 6, water-filling <= 0.24)
    golden_book_counts: Counter[str] = Counter()
    golden_seen_chapters: Set[Tuple[str, str]] = set()
    golden_muguang_cnt = 0
    golden_mobile_cnt = 0
    golden_non_bt: List[Dict[str, Any]] = []
    golden_bt_only: List[Dict[str, Any]] = []
    for w in eval_candidates:
        bk_w = str(w.get("book_title") or "")
        ch_w = str(w.get("chapter_title") or "")
        if golden_book_counts[bk_w] >= 5:
            continue
        if ch_w and (bk_w, ch_w) in golden_seen_chapters:
            continue
        gold_cand = _try_build_deterministic_golden_wild_pair(w)
        if gold_cand is None:
            continue
        if "木仓" in gold_cand["noisy_text"] and "枪" in gold_cand["clean_target"]:
            if golden_muguang_cnt >= 25:
                continue
        if "手机用户请浏览" in gold_cand["noisy_text"]:
            if golden_mobile_cnt >= 6:
                continue
        golden_book_counts[bk_w] += 1
        if ch_w:
            golden_seen_chapters.add((bk_w, ch_w))
        if "木仓" in gold_cand["noisy_text"] and "枪" in gold_cand["clean_target"]:
            golden_muguang_cnt += 1
        if "手机用户请浏览" in gold_cand["noisy_text"]:
            golden_mobile_cnt += 1
        if gold_cand.get("tags") == ["wild_backtick_split"]:
            golden_bt_only.append(gold_cand)
        else:
            golden_non_bt.append(gold_cand)
    max_bt_allowed = int((len(golden_non_bt) * 0.45) / 0.55) if golden_non_bt else len(golden_bt_only)
    golden_pre_cap = golden_non_bt + golden_bt_only[:max_bt_allowed]
    rng_g = random.Random(20261225)
    rng_g.shuffle(golden_pre_cap)
    wild_golden_list = _waterfill_cap_by_source(golden_pre_cap, max_share=0.24)
    if len(wild_golden_list) > 600:
        wild_golden_list = wild_golden_list[:600]

    # Build `wild_eval` strictly from `eval_group_set` (per-book <= 15, per-gbk-entity <= 2, ZERO overlapping windows, water-filling <= 0.155)
    eval_book_counts: Counter[str] = Counter()
    eval_gbk_ent_counts: Counter[str] = Counter()
    eval_ctx_hashes: Set[int] = set()
    eval_raw_hashes: Set[int] = set()
    eval_pre_cap: List[Dict[str, Any]] = []
    for w in eval_candidates:
        bk_w = str(w.get("book_title") or "")
        if eval_book_counts[bk_w] >= 15:
            continue
        raw_h_w = _stable_hash_int(_punct_norm_key(str(w.get("raw_paragraph") or "")))
        prev_s_w = str(w.get("prev_paragraph") or "").strip()
        next_s_w = str(w.get("next_paragraph") or "").strip()
        prev_h_w = _stable_hash_int(_punct_norm_key(prev_s_w)) if len(prev_s_w) >= 16 else 0
        next_h_w = _stable_hash_int(_punct_norm_key(next_s_w)) if len(next_s_w) >= 16 else 0
        if raw_h_w in eval_ctx_hashes or (prev_h_w and prev_h_w in eval_ctx_hashes) or (next_h_w and next_h_w in eval_ctx_hashes):
            continue
        if "wild_gbk_qmark_hole" in (w.get("tags") or ()):
            raw_w = str(w.get("raw_paragraph") or "")
            q_keys = [raw_w[max(0, m.start() - 2) : m.start() + 1] for m in re.finditer(r"\?", raw_w)]
            if any(eval_gbk_ent_counts[qk] >= 2 for qk in q_keys):
                continue
            for qk in q_keys:
                eval_gbk_ent_counts[qk] += 1
        eval_book_counts[bk_w] += 1
        eval_raw_hashes.add(raw_h_w)
        eval_ctx_hashes.add(raw_h_w)
        if prev_h_w:
            eval_ctx_hashes.add(prev_h_w)
        if next_h_w:
            eval_ctx_hashes.add(next_h_w)
        eval_pre_cap.append(w)
    wild_eval_list = _waterfill_cap_by_source(eval_pre_cap, max_share=0.155)
    if len(wild_eval_list) > max_wild_eval:
        wild_eval_list = _waterfill_cap_by_source(wild_eval_list[:max_wild_eval], max_share=0.155)

    # Build `wild_35b` strictly disjoint from `eval_group_set` (per-book <= 150, per-(book,gbk) <= 25, ZERO ctx overlap!)
    wild_35b_list: List[Dict[str, Any]] = []
    pool_35b_source_counts: Counter[str] = Counter()
    pool_35b_book_counts: Counter[str] = Counter()
    pool_35b_gbk_counts: Counter[Tuple[str, str]] = Counter()
    pool_35b_ctx_hashes: Set[int] = set()
    max_per_35b_source = max(2000, int(max_wild_35b * 0.25))
    for w in pool_35b_candidates:
        src_w = _normalize_source_domain(w.get("source") or "unknown")
        bk_w = str(w.get("book_title") or "")
        if pool_35b_book_counts[bk_w] >= 150:
            continue
        if not w.get("is_compound") and pool_35b_source_counts[src_w] >= max_per_35b_source:
            continue
        raw_h3 = _stable_hash_int(_punct_norm_key(str(w.get("raw_paragraph") or "")))
        prev_s3 = str(w.get("prev_paragraph") or "").strip()
        next_s3 = str(w.get("next_paragraph") or "").strip()
        prev_h3 = _stable_hash_int(_punct_norm_key(prev_s3)) if len(prev_s3) >= 16 else 0
        next_h3 = _stable_hash_int(_punct_norm_key(next_s3)) if len(next_s3) >= 16 else 0
        if raw_h3 in pool_35b_ctx_hashes or (prev_h3 and prev_h3 in pool_35b_ctx_hashes) or (next_h3 and next_h3 in pool_35b_ctx_hashes):
            continue
        if "wild_gbk_qmark_hole" in (w.get("tags") or ()):
            raw_w3 = str(w.get("raw_paragraph") or "")
            q_keys3 = [(bk_w, raw_w3[max(0, m.start() - 2) : m.start() + 1]) for m in re.finditer(r"\?", raw_w3)]
            if any(pool_35b_gbk_counts[qk] >= 25 for qk in q_keys3):
                continue
            for qk in q_keys3:
                pool_35b_gbk_counts[qk] += 1
        pool_35b_book_counts[bk_w] += 1
        pool_35b_source_counts[src_w] += 1
        pool_35b_ctx_hashes.add(raw_h3)
        if prev_h3:
            pool_35b_ctx_hashes.add(prev_h3)
        if next_h3:
            pool_35b_ctx_hashes.add(next_h3)
        wild_35b_list.append(w)
        if len(wild_35b_list) >= max_wild_35b:
            break
    wild_35b_list = _waterfill_cap_by_source(wild_35b_list, max_share=0.35)

    # Verify zero author-group & book overlap!
    eg_35 = {_wild_group_key(x) for x in wild_35b_list}
    eg_ev = {_wild_group_key(x) for x in wild_eval_list} | {_wild_group_key(x) for x in wild_golden_list}
    assert not (eg_35 & eg_ev), f"Wild author-group overlap detected: {len(eg_35 & eg_ev)}"
    eval_source_counts = Counter(_normalize_source_domain(x.get("source") or "unknown") for x in wild_eval_list)
    return wild_35b_list, wild_eval_list, wild_golden_list, eval_source_counts


def _purify_and_repartition_p3_inplace(
    prep_dir: Path = PREP_DIR,
    max_wild_35b: int = 36_000,
    max_wild_eval: int = 2_000,
) -> Dict[str, Any]:
    """Fast (~5s) full v6.4 purification & strict cluster-isolated re-split of P3 noise banks & wild pools."""
    noise_dir = prep_dir / "noise_banks"
    ads_zst = noise_dir / "real_pirate_ads.jsonl.zst"
    ps_zst = noise_dir / "real_author_ps.jsonl.zst"
    wild_35b_zst = noise_dir / "wild_compound_dirty_for_35b.jsonl.zst"
    wild_eval_zst = noise_dir / "wild_proofread_eval_2000.jsonl.zst"
    wild_golden_zst = noise_dir / "wild_proofread_golden_eval.jsonl.zst"
    split_index_path = prep_dir / "book_split_index.json"
    done_stamp = prep_dir / "p3_raw_noise_mining.done.json"

    split_index = json.loads(split_index_path.read_text(encoding="utf-8"))
    book_title_to_split = {b["title"]: b["split"] for b in split_index["books"]}
    v10_quar_titles = _load_v10_quarantine_titles()
    tr_domains, va_domains = _load_real_domains_from_book_sources()
    val_root_doms: Set[str] = {_root_etld1(d) for d, _ in va_domains}
    train_root_doms: Set[str] = {_root_etld1(d) for d, _ in tr_domains} - val_root_doms

    class _UF:
        def __init__(self, n: int) -> None:
            self.p = list(range(n))

        def find(self, x: int) -> int:
            while self.p[x] != x:
                self.p[x] = self.p[self.p[x]]
                x = self.p[x]
            return x

        def union(self, a: int, b: int) -> None:
            ra, rb = self.find(a), self.find(b)
            if ra != rb:
                self.p[ra] = rb

    # --- A) Purify & Union-Find cluster-split `real_pirate_ads` (0 source/dom/read_id/skeleton overlap!) ---
    real_ads_kept: List[Dict[str, Any]] = []
    seen_ad_keys: Set[str] = set()
    for r in iter_jsonl_zst(ads_zst):
        if r.get("synthetic"):
            continue
        surf = _sanitize_text_noise(r.get("surface") or "")
        # v6.6: collapse doubled site tokens (`看书窝看书窝` -> `看书窝`)
        surf = re.sub(r"([\u4e00-\u9fff]{2,5})\1", r"\1", surf)
        if not is_pure_standalone_pirate_ad(surf):
            continue
        k = _punct_norm_key(surf).lower()
        if not k or k in seen_ad_keys:
            continue
        seen_ad_keys.add(k)
        real_ads_kept.append({**r, "surface": surf, "source": _normalize_source_domain(r.get("source") or ""), "synthetic": False})

    uf_ad = _UF(len(real_ads_kept))
    dom_owner: Dict[str, int] = {}
    brand_owner: Dict[str, int] = {}
    skel_owner: Dict[str, int] = {}
    src_owner: Dict[str, int] = {}
    rid_owner: Dict[str, int] = {}
    for i, r in enumerate(real_ads_kept):
        rdom = _extract_ad_root_domain(r["surface"])
        bstems = _extract_ad_brand_stems(r["surface"], r.get("source") or "")
        sk = _ad_coarse_skeleton_sig(r["surface"])
        src_k = _normalize_source_domain(r.get("source") or "")
        if rdom:
            if rdom in dom_owner:
                uf_ad.union(i, dom_owner[rdom])
            else:
                dom_owner[rdom] = i
        for bs in bstems:
            if bs in brand_owner:
                uf_ad.union(i, brand_owner[bs])
            else:
                brand_owner[bs] = i
        if sk:
            if sk in skel_owner:
                uf_ad.union(i, skel_owner[sk])
            else:
                skel_owner[sk] = i
        if src_k and src_k != "unknown":
            if src_k in src_owner:
                uf_ad.union(i, src_owner[src_k])
            else:
                src_owner[src_k] = i
        for m_rid in _READ_ID_RE.finditer(r["surface"]):
            rid = m_rid.group(1)
            if rid in rid_owner:
                uf_ad.union(i, rid_owner[rid])
            else:
                rid_owner[rid] = i

    ad_comps: Dict[int, List[Dict[str, Any]]] = {}
    for i, r in enumerate(real_ads_kept):
        ad_comps.setdefault(uf_ad.find(i), []).append(r)

    mined_ads_real: List[Dict[str, Any]] = []
    ad_tr_skels: Set[str] = set()
    ad_va_skels: Set[str] = set()
    ad_tr_doms: Set[str] = set(train_root_doms)
    ad_va_doms: Set[str] = set(val_root_doms)
    ad_tr_srcs: Set[str] = set()
    ad_va_srcs: Set[str] = set()
    pinned_val_srcs = {"shenhuazhihou.com", "cxzz958.com", "tycqxs.com", "aixiashu.info", "cxzz.com"}
    pinned_train_srcs = {"23.225.143.232"}
    for cid, rows in sorted(ad_comps.items()):
        c_srcs = {_normalize_source_domain(x.get("source") or "") for x in rows} - {"", "unknown"}
        c_doms = {_extract_ad_root_domain(x["surface"]) for x in rows} - {""}
        has_pt = bool(c_srcs & pinned_train_srcs)
        has_pv = bool(c_srcs & pinned_val_srcs)
        if has_pt and has_pv:
            # Resolve bridge cleanly by splitting off conflicting pinned rows instead of dropping all
            sp = "train"
            rows = [x for x in rows if _normalize_source_domain(x.get("source") or "") not in pinned_val_srcs]
            c_srcs = {_normalize_source_domain(x.get("source") or "") for x in rows} - {"", "unknown"}
            c_doms = {_extract_ad_root_domain(x["surface"]) for x in rows} - {""}
        elif has_pv:
            sp = "val"
        elif has_pt:
            sp = "train"
        else:
            hit_tr = bool(c_doms & train_root_doms)
            hit_va = bool(c_doms & val_root_doms)
            if hit_tr and hit_va:
                continue
            sp = "val" if hit_va else ("train" if hit_tr else ("val" if (_stable_hash_int(f"ad_comp_v9::{_ad_coarse_skeleton_sig(rows[0]['surface'])}") % 4) == 0 else "train"))
        # If component lacks pinned val ads, push small extra sources to val via hash so val stays >= 25
        c_skels = {_ad_coarse_skeleton_sig(x["surface"]) for x in rows}
        if sp == "val" and ((c_skels & ad_tr_skels) or (c_srcs & ad_tr_srcs)):
            continue
        if sp == "train" and ((c_skels & ad_va_skels) or (c_srcs & ad_va_srcs)):
            continue
        # Cap per-skeleton real ads strictly <= 3 (kills `MM提供` 31.7% concentration!)
        skel_cap_c: Counter[str] = Counter()
        kept_comp_rows: List[Dict[str, Any]] = []
        for x in rows:
            sk_x = _ad_coarse_skeleton_sig(x["surface"])
            if skel_cap_c[sk_x] >= 3:
                continue
            skel_cap_c[sk_x] += 1
            kept_comp_rows.append(x)
        if not kept_comp_rows:
            continue
        (ad_va_skels if sp == "val" else ad_tr_skels).update({_ad_coarse_skeleton_sig(x["surface"]) for x in kept_comp_rows})
        (ad_va_doms if sp == "val" else ad_tr_doms).update({_extract_ad_root_domain(x["surface"]) for x in kept_comp_rows} - {""})
        (ad_va_srcs if sp == "val" else ad_tr_srcs).update({_normalize_source_domain(x.get("source") or "") for x in kept_comp_rows} - {"", "unknown"})
        for x in kept_comp_rows:
            mined_ads_real.append({**x, "split": sp, "synthetic": False})

    # If real val pool is still tiny after bridge drop, deterministically carve clean non-23.225 train sources into val
    if sum(1 for x in mined_ads_real if x["split"] == "val") < 20:
        cand_tr_srcs = sorted(
            {_normalize_source_domain(x["source"]) for x in mined_ads_real if x["split"] == "train"}
            - pinned_train_srcs
        )
        for mv_src in cand_tr_srcs:
            mv_rows = [x for x in mined_ads_real if x["split"] == "train" and _normalize_source_domain(x["source"]) == mv_src]
            other_tr = [x for x in mined_ads_real if x["split"] == "train" and _normalize_source_domain(x["source"]) != mv_src]
            other_tr_skels = {_ad_coarse_skeleton_sig(x["surface"]) for x in other_tr}
            other_tr_doms = {_extract_ad_root_domain(x["surface"]) for x in other_tr} - {""}
            other_tr_rids = {m.group(1) for x in other_tr for m in _READ_ID_RE.finditer(x["surface"])}
            clean_mv = [
                x for x in mv_rows
                if (_ad_coarse_skeleton_sig(x["surface"]) not in other_tr_skels)
                and (_extract_ad_root_domain(x["surface"]) not in other_tr_doms)
                and not ({m.group(1) for m in _READ_ID_RE.finditer(x["surface"])} & other_tr_rids)
            ]
            if not clean_mv:
                continue
            # Drop colliding rows of mv_src completely so mv_src never spans train and val
            clean_ids = {id(x) for x in clean_mv}
            mv_ids = {id(x) for x in mv_rows}
            mined_ads_real = [x for x in mined_ads_real if id(x) not in (mv_ids - clean_ids)]
            for x in clean_mv:
                x["split"] = "val"
            if sum(1 for x in mined_ads_real if x["split"] == "val") >= 25:
                break

    # Recompute exact real train/val sets and enforce zero real train∩val overlap
    _real_tr = [x for x in mined_ads_real if x["split"] == "train"]
    _real_tr_skels = {_ad_coarse_skeleton_sig(x["surface"]) for x in _real_tr}
    _real_tr_doms = {_extract_ad_root_domain(x["surface"]) for x in _real_tr} - {""}
    _real_tr_srcs = {_normalize_source_domain(x["source"]) for x in _real_tr} - {"", "unknown"}
    _real_tr_rids = {m.group(1) for x in _real_tr for m in _READ_ID_RE.finditer(x["surface"])}
    _real_va = [
        x for x in mined_ads_real
        if x["split"] == "val"
        and _ad_coarse_skeleton_sig(x["surface"]) not in _real_tr_skels
        and (_extract_ad_root_domain(x["surface"]) not in _real_tr_doms)
        and (_normalize_source_domain(x["source"]) not in _real_tr_srcs)
        and not ({m.group(1) for m in _READ_ID_RE.finditer(x["surface"])} & _real_tr_rids)
    ]
    mined_ads_real = _real_tr + _real_va
    ad_tr_skels = set(_real_tr_skels)
    ad_va_skels = {_ad_coarse_skeleton_sig(x["surface"]) for x in _real_va}
    ad_tr_doms = set(train_root_doms) | _real_tr_doms
    ad_va_doms = set(val_root_doms) | ({_extract_ad_root_domain(x["surface"]) for x in _real_va} - {""})
    ad_tr_srcs = set(_real_tr_srcs)
    ad_va_srcs = {_normalize_source_domain(x["source"]) for x in _real_va} - {"", "unknown"}

    # Clean distinct fallback site names (zero generic `小说`/`看书`/`读书`/`看书阁`×8!)
    used_site_names: Set[str] = set()
    fb_idx = 0

    def _pick_clean_site_name(raw_site: str) -> str:
        nonlocal fb_idx
        if raw_site and raw_site not in BAD_SYNTH_SITE_NAMES and raw_site not in used_site_names and 2 <= len(raw_site) <= 6:
            used_site_names.add(raw_site)
            return raw_site
        while fb_idx < len(CLEAN_FALLBACK_SITE_NAMES):
            cand = CLEAN_FALLBACK_SITE_NAMES[fb_idx]
            fb_idx += 1
            if cand not in used_site_names:
                used_site_names.add(cand)
                return cand
        return f"清墨阁"

    max_synth_ads = (
        max(45, int((len(mined_ads_real) * 0.455) / 0.545))
        if len(mined_ads_real) >= 50
        else (int((len(mined_ads_real) * 0.45) / 0.55) if mined_ads_real else 0)
    )
    sample_titles_train = [b["title"] for b in split_index["books"] if b["split"] == "train"][:60] or ["苍穹剑纪"]
    sample_titles_val = [b["title"] for b in split_index["books"] if b["split"] == "val"][:40] or ["风雪归人"]
    synth_train_by_tpl: Dict[int, List[Dict[str, Any]]] = {i: [] for i in range(len(CURATED_DOMAIN_COMPLETE_AD_TEMPLATES_TRAIN))}
    synth_val_by_tpl: Dict[int, List[Dict[str, Any]]] = {i: [] for i in range(len(CURATED_DOMAIN_COMPLETE_AD_TEMPLATES_VAL))}
    pinned_train_stems = {"stem::mayitxt", "stem::biqu", "stem::ddxs"}
    all_real_tr_stems: Set[str] = set()
    all_real_va_stems: Set[str] = set()
    for x in mined_ads_real:
        st_x = _extract_ad_brand_stems(x["surface"], x["source"])
        if x["split"] == "train":
            all_real_tr_stems.update(st_x)
        else:
            all_real_va_stems.update(st_x)
    # Remove any real val ad whose brand stem collides with train or pinned train stems (`mayitxt`/`biqu`)
    mined_ads_real = [
        x for x in mined_ads_real
        if not (x["split"] == "val" and (_extract_ad_brand_stems(x["surface"], x["source"]) & (all_real_tr_stems | pinned_train_stems)))
    ]
    _real_tr = [x for x in mined_ads_real if x["split"] == "train"]
    _real_va = [x for x in mined_ads_real if x["split"] == "val"]
    all_real_tr_srcs = {_normalize_source_domain(x["source"]) for x in _real_tr}
    all_real_va_srcs = {_normalize_source_domain(x["source"]) for x in _real_va}
    all_real_tr_rdoms = {_root_etld1(s) for s in all_real_tr_srcs if s and s != "unknown"}
    all_real_va_rdoms = {_root_etld1(s) for s in all_real_va_srcs if s and s != "unknown"}
    all_real_tr_stems = {bs for x in _real_tr for bs in _extract_ad_brand_stems(x["surface"], x["source"])} | pinned_train_stems
    all_real_va_stems = {bs for x in _real_va for bs in _extract_ad_brand_stems(x["surface"], x["source"])}
    synth_tr_stems: Set[str] = set()

    for idx_t, (dom, raw_site) in enumerate(tr_domains):
        clean_dom = re.sub(r"^(?:www|m|wap)\.", "", dom, flags=re.I)
        sub_m = f"m.{clean_dom}"
        rdom = _root_etld1(clean_dom)
        bstems = _extract_ad_brand_stems(clean_dom, clean_dom)
        if rdom in ad_va_doms or rdom in all_real_va_rdoms or clean_dom in all_real_va_srcs or (bstems & all_real_va_stems):
            continue
        site = _pick_clean_site_name(raw_site)
        if "笔趣" in site or "蚂蚁" in site:
            pass
        synth_tr_stems.update(bstems)
        for tpl_i, tpl in enumerate(CURATED_DOMAIN_COMPLETE_AD_TEMPLATES_TRAIN):
            bt = sample_titles_train[(idx_t + tpl_i) % len(sample_titles_train)].replace("［", "[").replace("］", "]")
            surf = tpl.format(dom=clean_dom, sub_m=sub_m, site=site, book=bt)
            sk = _ad_coarse_skeleton_sig(surf)
            k = _punct_norm_key(surf).lower()
            if k not in seen_ad_keys and sk not in ad_va_skels and is_pure_standalone_pirate_ad(surf):
                seen_ad_keys.add(k)
                synth_train_by_tpl[tpl_i].append({"surface": surf, "source": f"real_book_source_train::{clean_dom}", "split": "train", "synthetic": True})
                synth_tr_stems.update(_extract_ad_brand_stems(surf, clean_dom))
    for idx_v, (dom, raw_site) in enumerate(va_domains):
        clean_dom = re.sub(r"^(?:www|m|wap)\.", "", dom, flags=re.I)
        sub_m = f"m.{clean_dom}"
        rdom = _root_etld1(clean_dom)
        bstems = _extract_ad_brand_stems(clean_dom, clean_dom)
        if rdom in ad_tr_doms or rdom in all_real_tr_rdoms or clean_dom in all_real_tr_srcs or (bstems & (all_real_tr_stems | synth_tr_stems)):
            continue
        if raw_site and ("笔趣" in raw_site or "蚂蚁" in raw_site):
            site = _pick_clean_site_name("")
        else:
            site = _pick_clean_site_name(raw_site)
        for tpl_i, tpl in enumerate(CURATED_DOMAIN_COMPLETE_AD_TEMPLATES_VAL):
            bt = sample_titles_val[(idx_v + tpl_i) % len(sample_titles_val)].replace("［", "[").replace("］", "]")
            surf = tpl.format(dom=clean_dom, sub_m=sub_m, site=site, book=bt)
            if _extract_ad_brand_stems(surf, clean_dom) & (all_real_tr_stems | synth_tr_stems):
                continue
            sk = _ad_coarse_skeleton_sig(surf)
            k = _punct_norm_key(surf).lower()
            if k not in seen_ad_keys and sk not in ad_tr_skels and is_pure_standalone_pirate_ad(surf):
                seen_ad_keys.add(k)
                synth_val_by_tpl[tpl_i].append({"surface": surf, "source": f"real_book_source_val::{clean_dom}", "split": "val", "synthetic": True})

    rng = random.Random(20261225)
    # Round-robin synthetic train across ALL 9 templates (kills 7.56x skew!)
    synth_ads_train: List[Dict[str, Any]] = []
    for k_t in synth_train_by_tpl:
        rng.shuffle(synth_train_by_tpl[k_t])
    tr_tpl_keys = sorted(synth_train_by_tpl.keys())
    cur_t = {k_t: 0 for k_t in tr_tpl_keys}
    progressed_t = True
    while progressed_t:
        progressed_t = False
        for k_t in tr_tpl_keys:
            if cur_t[k_t] < len(synth_train_by_tpl[k_t]):
                synth_ads_train.append(synth_train_by_tpl[k_t][cur_t[k_t]])
                cur_t[k_t] += 1
                progressed_t = True
    st_skels = {_ad_coarse_skeleton_sig(x["surface"]) for x in synth_ads_train}
    # Round-robin pick synthetic val evenly across ALL 6 templates (`>=3` per template!)
    synth_ads_val: List[Dict[str, Any]] = []
    for k_i in synth_val_by_tpl:
        rng.shuffle(synth_val_by_tpl[k_i])
        synth_val_by_tpl[k_i] = [x for x in synth_val_by_tpl[k_i] if _ad_coarse_skeleton_sig(x["surface"]) not in st_skels]
    tpl_keys = sorted(synth_val_by_tpl.keys())
    progressed_v = True
    cur_v = {k_i: 0 for k_i in tpl_keys}
    while progressed_v:
        progressed_v = False
        for k_i in tpl_keys:
            if cur_v[k_i] < len(synth_val_by_tpl[k_i]):
                synth_ads_val.append(synth_val_by_tpl[k_i][cur_v[k_i]])
                cur_v[k_i] += 1
                progressed_v = True

    tr_real_cnt = sum(1 for x in mined_ads_real if x["split"] == "train")
    val_real_cnt = sum(1 for x in mined_ads_real if x["split"] == "val")
    # Proportional train/val synth split: ~40-44% synth in BOTH splits, val multiple of 6 (>=18), train multiple of 9 (>=27)!
    target_val_synth = max(18, min(len(synth_ads_val), (max(18, 36 - val_real_cnt + 5) // 6) * 6))
    val_synth_budget = min(target_val_synth, (max_synth_ads // 6) * 6)
    rem_synth = max(0, max_synth_ads - val_synth_budget)
    tr_synth_budget = min(len(synth_ads_train), (rem_synth // 9) * 9)
    if tr_real_cnt > 0 and val_real_cnt > 0:
        prop_val = int(round(max_synth_ads * (val_real_cnt / (tr_real_cnt + val_real_cnt))))
        prop_val_m6 = max(18, ((max(prop_val, 36 - val_real_cnt)) // 6) * 6)
        if prop_val_m6 <= len(synth_ads_val) and prop_val_m6 <= max_synth_ads:
            val_synth_budget = prop_val_m6
            tr_synth_budget = min(len(synth_ads_train), ((max_synth_ads - val_synth_budget) // 9) * 9)
    mined_ads = mined_ads_real + synth_ads_train[:tr_synth_budget] + synth_ads_val[:val_synth_budget]

    # Strict assertions on ads (0 exact / domain / source / read_id / skeleton overlap!)
    _tr_ads = [x for x in mined_ads if x["split"] == "train"]
    _va_ads = [x for x in mined_ads if x["split"] == "val"]
    # Enforce canonical brand-stem disjointness (`mayitxt`, `biqu`/`笔趣阁`, mirror-prefix stripped SLDs)
    _tr_stems_final = {bs for x in _tr_ads for bs in _extract_ad_brand_stems(x["surface"], x["source"])}
    _va_stems_final = {bs for x in _va_ads for bs in _extract_ad_brand_stems(x["surface"], x["source"])}
    if _tr_stems_final & _va_stems_final:
        overlap_st = _tr_stems_final & _va_stems_final
        mined_ads = [x for x in mined_ads if not (x["split"] == "val" and (_extract_ad_brand_stems(x["surface"], x["source"]) & overlap_st))]
        _tr_ads = [x for x in mined_ads if x["split"] == "train"]
        _va_ads = [x for x in mined_ads if x["split"] == "val"]
    assert not ({bs for x in _tr_ads for bs in _extract_ad_brand_stems(x["surface"], x["source"])} & {bs for x in _va_ads for bs in _extract_ad_brand_stems(x["surface"], x["source"])}), "Ad brand-stem overlap!"
    assert not ({_punct_norm_key(x["surface"]).lower() for x in _tr_ads} & {_punct_norm_key(x["surface"]).lower() for x in _va_ads}), "Ad exact overlap!"
    assert not (({_extract_ad_root_domain(x["surface"]) for x in _tr_ads} - {""}) & ({_extract_ad_root_domain(x["surface"]) for x in _va_ads} - {""})), "Ad domain overlap!"
    assert not ({_ad_coarse_skeleton_sig(x["surface"]) for x in _tr_ads} & {_ad_coarse_skeleton_sig(x["surface"]) for x in _va_ads}), "Ad skeleton overlap!"
    _tr_ad_srcs = {_normalize_source_domain(x["source"].split("::")[-1]) for x in _tr_ads}
    _va_ad_srcs = {_normalize_source_domain(x["source"].split("::")[-1]) for x in _va_ads}
    assert not (_tr_ad_srcs & _va_ad_srcs), f"Ad source overlap: {_tr_ad_srcs & _va_ad_srcs}"
    _tr_rids = {m.group(1) for x in _tr_ads for m in _READ_ID_RE.finditer(x["surface"])}
    _va_rids = {m.group(1) for x in _va_ads for m in _READ_ID_RE.finditer(x["surface"])}
    assert not (_tr_rids & _va_rids), f"Ad read_id overlap: {_tr_rids & _va_rids}"
    # v6.10: ensure all 6 val synth templates remain balanced (`>= 3` each)
    _va_tpl_counts = Counter(
        _ad_coarse_skeleton_sig(x["surface"]) for x in _va_ads if x.get("synthetic")
    )
    assert len(_va_tpl_counts) == len(CURATED_DOMAIN_COMPLETE_AD_TEMPLATES_VAL) and min(_va_tpl_counts.values(), default=0) >= 3, (
        f"Unbalanced val synth ad templates: {dict(_va_tpl_counts)}"
    )

    # --- B) Purify & Union-Find cluster-split `real_author_ps` ---
    ps_kept: List[Dict[str, Any]] = []
    seen_ps_keys: Set[str] = set()
    for r in iter_jsonl_zst(ps_zst):
        bt = normalize_title(str(r.get("book_title") or ""))
        if bt in v10_quar_titles:
            continue
        if bt in book_title_to_split and book_title_to_split[bt] in ("zero_edit_holdout", "quarantined"):
            continue
        clean_ps = _clean_author_ps_surface(r.get("surface") or "")
        if not is_pure_standalone_author_ps(clean_ps):
            continue
        k = _punct_norm_key(clean_ps).lower()
        if not k or k in seen_ps_keys:
            continue
        seen_ps_keys.add(k)
        ps_kept.append({**r, "surface": clean_ps, "book_title": bt})

    jj_ps = [r for r in ps_kept if JINJIANG_DONOR_ROLL_RE.search(r["surface"])]
    non_jj_ps = [r for r in ps_kept if not JINJIANG_DONOR_ROLL_RE.search(r["surface"])]
    rng.shuffle(jj_ps)
    max_jj = int((len(non_jj_ps) * 0.042) / 0.958)
    ps_pool = non_jj_ps + jj_ps[:max_jj]

    uf_ps = _UF(len(ps_pool))
    book_owner: Dict[str, int] = {}
    g10n_owner: Dict[str, int] = {}
    g10r_owner: Dict[str, int] = {}
    for i, r in enumerate(ps_pool):
        bt = r.get("book_title") or ""
        if bt:
            if bt in book_owner:
                uf_ps.union(i, book_owner[bt])
            else:
                book_owner[bt] = i
        for g in _extract_10grams(r["surface"]):
            if g in g10n_owner:
                uf_ps.union(i, g10n_owner[g])
            else:
                g10n_owner[g] = i
        for g in _extract_10grams_raw(r["surface"]):
            if g in g10r_owner:
                uf_ps.union(i, g10r_owner[g])
            else:
                g10r_owner[g] = i

    ps_comps: Dict[int, List[Dict[str, Any]]] = {}
    for i, r in enumerate(ps_pool):
        ps_comps.setdefault(uf_ps.find(i), []).append(r)

    mined_ps: List[Dict[str, Any]] = []
    for cid, rows in sorted(ps_comps.items()):
        pinned_tr = sum(1 for x in rows if book_title_to_split.get(x["book_title"]) == "train")
        pinned_va = sum(1 for x in rows if book_title_to_split.get(x["book_title"]) == "val")
        if pinned_tr > 0 and pinned_va > 0:
            sp = "train" if pinned_tr >= pinned_va else "val"
            rows = [x for x in rows if book_title_to_split.get(x["book_title"]) in (None, sp)]
        elif pinned_va > 0:
            sp = "val"
        elif pinned_tr > 0:
            sp = "train"
        else:
            bkey = rows[0]["book_title"] or rows[0]["surface"][:20]
            sp = "val" if (_stable_hash_int(f"ps_comp_v9::{bkey}") % 7) == 0 else "train"
        for x in rows:
            mined_ps.append({**x, "split": sp})

    # v6.10: stratify JJ donor rolls across BOTH train and val (cap each split <= 4.5% so val isn't 0% JJ!)
    jj_tr = [x for x in mined_ps if x["split"] == "train" and JINJIANG_DONOR_ROLL_RE.search(x["surface"])]
    non_jj_tr = [x for x in mined_ps if x["split"] == "train" and not JINJIANG_DONOR_ROLL_RE.search(x["surface"])]
    jj_va = [x for x in mined_ps if x["split"] == "val" and JINJIANG_DONOR_ROLL_RE.search(x["surface"])]
    non_jj_va = [x for x in mined_ps if x["split"] == "val" and not JINJIANG_DONOR_ROLL_RE.search(x["surface"])]
    max_jj_tr = int((len(non_jj_tr) * 0.045) / 0.955)
    max_jj_va = int((len(non_jj_va) * 0.045) / 0.955)
    if len(jj_tr) > max_jj_tr:
        rng.shuffle(jj_tr)
        jj_tr = jj_tr[:max_jj_tr]
    if len(jj_va) > max_jj_va:
        rng.shuffle(jj_va)
        jj_va = jj_va[:max_jj_va]
    mined_ps = non_jj_tr + jj_tr + non_jj_va + jj_va

    _tr_ps = [x for x in mined_ps if x["split"] == "train"]
    _va_ps = [x for x in mined_ps if x["split"] == "val"]
    assert not (({x["book_title"] for x in _tr_ps} - {""}) & ({x["book_title"] for x in _va_ps} - {""})), "PS book overlap!"
    _tr_g10n = {g for x in _tr_ps for g in _extract_10grams(x["surface"])}
    _va_g10n = {g for x in _va_ps for g in _extract_10grams(x["surface"])}
    assert not (_tr_g10n & _va_g10n), f"PS norm 10-gram overlap: {len(_tr_g10n & _va_g10n)}"
    _tr_g10r = {g for x in _tr_ps for g in _extract_10grams_raw(x["surface"])}
    _va_g10r = {g for x in _va_ps for g in _extract_10grams_raw(x["surface"])}
    assert not (_tr_g10r & _va_g10r), f"PS raw 10-gram overlap: {len(_tr_g10r & _va_g10r)}"
    jj_share_final = round(sum(1 for x in mined_ps if JINJIANG_DONOR_ROLL_RE.search(x["surface"])) / max(1, len(mined_ps)), 4)

    # --- C) Purify & re-partition `wild_*` pools (0 R18, 0 HTML, 0 ads/PS/notice, clean ctx & cast!) ---
    all_wild: List[Dict[str, Any]] = []
    seen_k: Set[int] = set()
    dropped_multistar = 0
    dropped_html_ad_ps = 0
    dropped_r18_quar = 0
    canonical_cast_by_book: Dict[Tuple[str, str], List[str]] = {}
    mother_authors = {str(b.get("author_key") or "").lower() for b in split_index["books"]}
    for p in (wild_35b_zst, wild_eval_zst, wild_golden_zst):
        if not p.is_file():
            continue
        for r in iter_jsonl_zst(p):
            src_norm = _normalize_source_domain(r.get("source") or "unknown")
            # v6.10: exclude `aixiashu`, `z.303wx`/`303wx` (adult danmei), and `cxzz958`/`cxzz` (cross-book splicing)
            if any(bad_s in src_norm for bad_s in ("aixiashu", "303wx", "cxzz958", "cxzz.com")):
                dropped_r18_quar += 1
                continue
            bt_raw = normalize_title(str(r.get("book_title") or ""))
            if bt_raw in WILD_R18_BOOK_BLACKLIST or bt_raw in v10_quar_titles or bt_raw in book_title_to_split:
                dropped_r18_quar += 1
                continue
            ct_raw = str(r.get("chapter_title") or "")
            if WILD_NOTICE_CHAPTER_RE.search(ct_raw):
                dropped_html_ad_ps += 1
                continue
            ct_clean = re.sub(r"[\(（【\[][^\)）】\]]{0,24}(?:求月票|求推荐|求收藏|求订阅|求票|加更|更|粉|/\d+|大量论坛体)[^\)）】\]]{0,16}[\)）】\]]", "", ct_raw)
            ct_clean = ct_clean.replace("\t", " ").replace("\u3000", " ")
            ct_clean = re.sub(r"\s*(?:求收藏|求推荐|求月票|求订阅|完结\+番外)\s*$", "", ct_clean)
            ct_clean = re.sub(r"_?分节阅读_\d+", "", ct_clean)
            ct_clean = re.sub(r"^\s*正文\s+正文[_\s]*", "", ct_clean)
            ct_clean = re.sub(r"^\s*\d+\s*[.、\s]+(?=第\s*\d+\s*章)", "", ct_clean)
            ct_clean = re.sub(r"（VIP解禁章\s*节）", "", ct_clean)
            ct_clean = re.sub(r"^\s*正文[_\s]+", "", ct_clean)
            ct_clean = re.sub(r"^\s*☆、", "", ct_clean)
            ct_clean = re.sub(r"【捉虫】|（修改）|修改章节（不收费）", "", ct_clean)
            ct_clean = re.sub(r"(?:\.{3,}|…+)\s*$", "", ct_clean)
            ct_clean = re.sub(r"^无限之射雕英雄\s+", "", ct_clean)
            ct_clean = ct_clean.replace("《》", "").replace("《", "").replace("》", "")
            ct_clean = re.sub(r"\s*\(\d+\)\s*$", "", ct_clean)
            ct_clean = re.sub(r"\^\^.*$", "", ct_clean)
            ct_clean = ct_clean.replace("**", "").replace("樱ㄈ洋", "樱洋").strip()
            if bt_raw:
                ct_clean = re.sub(rf"^{re.escape(bt_raw)}\s+(?=(?:第|\d))", "", ct_clean).strip()
            ct_clean = re.sub(r"^(第\s*[零〇一二两三四五六七八九十百千万\d]+\s*[章节回])\s+(?:第\s*\d+\s*[章节回]\s*|\1\s*|\d+\s+)", r"\1 ", ct_clean).strip()
            ct_clean = re.sub(r"([\u4e00-\u9fff]{2,8})\s+\1\b", r"\1", ct_clean)
            ct_clean = re.sub(r"(?<=[\u4e00-\u9fffA-Za-z])\?(?=[\u4e00-\u9fffA-Za-z])", "·", ct_clean).replace("?", "？")
            ct_clean = re.sub(r" {2,}", " ", ct_clean).strip()
            parts_ct = ct_clean.split()
            if len(parts_ct) >= 2 and len(parts_ct) % 2 == 0 and parts_ct[: len(parts_ct) // 2] == parts_ct[len(parts_ct) // 2 :]:
                ct_clean = " ".join(parts_ct[: len(parts_ct) // 2])
            raw_orig = str(r.get("raw_paragraph") or "")
            raw_p = _sanitize_text_noise(raw_orig)
            if not raw_p or re.match(r"^[，,)\(（\?？]", raw_p) or re.match(r"^(?:&&&&|——|〔|≤☆|■■)", raw_p):
                dropped_html_ad_ps += 1
                continue
            if ISOLATED_MULTISTAR_RE.search(raw_p):
                dropped_multistar += 1
                continue
            prev_raw = str(r.get("prev_paragraph") or "")
            next_raw = str(r.get("next_paragraph") or "")
            raw_all_ctx = raw_p + "\n" + prev_raw + "\n" + next_raw + "\n" + ct_raw
            deob_all = _deobfuscate_for_safety_check(raw_all_ctx)
            if (
                EXPLICIT_R18_TERM_RE.search(deob_all)
                or BROAD_EROTICA_TERM_RE.search(deob_all)
                or WILD_DEOBF_R18_RE.search(raw_all_ctx)
                or WILD_DEOBF_R18_RE.search(deob_all)
            ):
                dropped_r18_quar += 1
                continue
            if (
                HTML_TAG_OR_ENTITY_RE.search(raw_orig)
                or WILD_ESCAPED_HTML_RE.search(raw_orig)
                or WILD_ESCAPED_HTML_RE.search(raw_p)
                or WILD_STANDALONE_AD_PS_RE.search(raw_p)
                or is_pure_standalone_author_ps(raw_p)
                or is_pure_standalone_pirate_ad(raw_p)
            ):
                dropped_html_ad_ps += 1
                continue
            # Also drop `(未完待续。)手机用户请浏览...` rants/boilerplates with <20 story CJK chars outside promo tail
            if "手机用户请浏览" in raw_p or "未完待续" in raw_p:
                st_check = GOLDEN_MOBILE_READ_PROMO_RE.sub("", re.sub(r"[\(（][^\n）\)]{0,80}(?:未完待续|如欲知后事)[^\n）\)]{0,80}[\)）]", "", raw_p))
                if sum(1 for c in st_check if "\u4e00" <= c <= "\u9fff") < 20:
                    dropped_html_ad_ps += 1
                    continue
            auth_raw = re.sub(r"\.(?:qd|cs)$", "", str(r.get("author") or "").strip(), flags=re.I).rstrip(".")
            if not auth_raw or auth_raw == "$1" or auth_raw.isdigit():
                dropped_html_ad_ps += 1
                continue
            if auth_raw.lower() in mother_authors:
                dropped_r18_quar += 1
                continue
            # Re-evaluate wild tags cleanly under v6.6 high-precision rules (drops real halfwidth `?` FPs!)
            re_tags = _detect_wild_dirty_signals(raw_p)
            if not re_tags:
                dropped_html_ad_ps += 1
                continue
            # For watermark-only rows, require >= 20 CJK story chars outside watermark/boilerplate!
            if "wild_inline_watermark" in re_tags and len(re_tags) == 1:
                stripped_wm = GOLDEN_MOBILE_READ_PROMO_RE.sub("", FULL_BEN_XIAO_SHUO_WM_RE.sub("", OBFUSCATED_PIRATE_WM_INLINE_RE.sub("", WILD_EXTRA_WATERMARK_INLINE_RE.sub("", raw_p))))
                stripped_wm = re.sub(r"[（\(][^）\)]{0,60}(?:未完待续|如欲知后事|书友群|推荐收藏)[^）\)]{0,60}[）\)]", "", stripped_wm)
                if sum(1 for c in stripped_wm if "\u4e00" <= c <= "\u9fff") < 20:
                    dropped_html_ad_ps += 1
                    continue
            h = _stable_hash_int(_punct_norm_key(raw_p))
            if h not in seen_k:
                seen_k.add(h)
                cleaned_r = {
                    k_f: v_f
                    for k_f, v_f in r.items()
                    if k_f not in ("noisy_text", "clean_target", "ground_truth_method")
                }
                cleaned_r["book_title"] = bt_raw
                cleaned_r["author"] = auth_raw
                cleaned_r["chapter_title"] = ct_clean
                cleaned_r["raw_paragraph"] = raw_p
                cleaned_r["source"] = src_norm
                cleaned_r["tags"] = re_tags
                cleaned_r["is_compound"] = len(re_tags) >= 2
                cleaned_r["prev_paragraph"] = _clean_wild_context_para(prev_raw)
                cleaned_r["next_paragraph"] = _clean_wild_context_para(next_raw)
                cleaned_r["_raw_core_cast_in"] = list(r.get("book_core_cast") or ())
                all_wild.append(cleaned_r)

    # Corpus-verified book_core_cast refinement across ALL surviving paragraphs of each book
    texts_by_book: Dict[Tuple[str, str], List[str]] = {}
    raw_cast_by_book: Dict[Tuple[str, str], List[str]] = {}
    for w_item in all_wild:
        bk_key = (w_item["book_title"], w_item["author"])
        texts_by_book.setdefault(bk_key, []).extend(
            [w_item["raw_paragraph"], w_item.get("prev_paragraph") or "", w_item.get("next_paragraph") or ""]
        )
        raw_cast_by_book.setdefault(bk_key, []).extend(w_item.get("_raw_core_cast_in") or ())
    for bk_key, raw_cast_vals in raw_cast_by_book.items():
        canonical_cast_by_book[bk_key] = _refine_book_core_cast_with_texts(
            list(dict.fromkeys(raw_cast_vals)),
            texts_by_book.get(bk_key, ()),
        )
    for w_item in all_wild:
        bk_key = (w_item["book_title"], w_item["author"])
        w_item.pop("_raw_core_cast_in", None)
        w_item["book_core_cast"] = canonical_cast_by_book.get(bk_key, [])

    comp = [w for w in all_wild if w.get("is_compound")]
    sing = [w for w in all_wild if not w.get("is_compound")]
    rng.shuffle(comp)
    rng.shuffle(sing)
    ordered = comp + sing

    wild_35b_list, wild_eval_list, wild_golden_list, eval_src_c = _partition_wild_items_stratified(
        ordered, max_wild_35b=max_wild_35b, max_wild_eval=max_wild_eval
    )
    # v6.9: keep `real_author_ps` book-disjoint from BOTH `wild_proofread_golden_eval` AND `wild_proofread_eval_2000`!
    wild_eval_and_golden_titles = {
        normalize_title(str(x.get("book_title") or ""))
        for x in (wild_golden_list + wild_eval_list)
        if x.get("book_title")
    }
    if wild_eval_and_golden_titles:
        mined_ps = [x for x in mined_ps if normalize_title(str(x.get("book_title") or "")) not in wild_eval_and_golden_titles]
        jj_tr2 = [x for x in mined_ps if x["split"] == "train" and JINJIANG_DONOR_ROLL_RE.search(x["surface"])]
        non_jj_tr2 = [x for x in mined_ps if x["split"] == "train" and not JINJIANG_DONOR_ROLL_RE.search(x["surface"])]
        jj_va2 = [x for x in mined_ps if x["split"] == "val" and JINJIANG_DONOR_ROLL_RE.search(x["surface"])]
        non_jj_va2 = [x for x in mined_ps if x["split"] == "val" and not JINJIANG_DONOR_ROLL_RE.search(x["surface"])]
        max_jj_tr2 = int((len(non_jj_tr2) * 0.045) / 0.955)
        max_jj_va2 = int((len(non_jj_va2) * 0.045) / 0.955)
        if len(jj_tr2) > max_jj_tr2:
            rng.shuffle(jj_tr2)
            jj_tr2 = jj_tr2[:max_jj_tr2]
        if len(jj_va2) > max_jj_va2:
            rng.shuffle(jj_va2)
            jj_va2 = jj_va2[:max_jj_va2]
        mined_ps = non_jj_tr2 + jj_tr2 + non_jj_va2 + jj_va2
        _tr_ps = [x for x in mined_ps if x["split"] == "train"]
        _va_ps = [x for x in mined_ps if x["split"] == "val"]
        jj_share_final = round(sum(1 for x in mined_ps if JINJIANG_DONOR_ROLL_RE.search(x["surface"])) / max(1, len(mined_ps)), 4)

    with atomic_zst_jsonl_writer(ads_zst) as w_ad:
        for r in mined_ads:
            w_ad(r)
    with atomic_zst_jsonl_writer(ps_zst) as w_ps:
        for r in mined_ps:
            w_ps(r)
    with atomic_zst_jsonl_writer(wild_35b_zst) as w_35b:
        for r in wild_35b_list:
            w_35b(r)
    with atomic_zst_jsonl_writer(wild_eval_zst) as w_ev:
        for r in wild_eval_list:
            w_ev(r)
    with atomic_zst_jsonl_writer(wild_golden_zst) as w_gd:
        for r in wild_golden_list:
            w_gd(r)

    top_eval_share = round(max(eval_src_c.values(), default=0) / max(1, len(wild_eval_list)), 4)
    w3_src_c = Counter(_normalize_source_domain(x.get("source") or "unknown") for x in wild_35b_list)
    top_w3_share = round(max(w3_src_c.values(), default=0) / max(1, len(wild_35b_list)), 4)
    gold_src_c = Counter(_normalize_source_domain(x.get("source") or "unknown") for x in wild_golden_list)
    top_gold_share = round(max(gold_src_c.values(), default=0) / max(1, len(wild_golden_list)), 4)
    gold_tags = Counter(t for x in wild_golden_list for t in (x.get("tags") or ()))
    synth_share = round(sum(1 for x in mined_ads if x.get("synthetic")) / max(1, len(mined_ads)), 4)

    wgd_raw_set = {_punct_norm_key(str(x.get("raw_paragraph") or "")).lower() for x in wild_golden_list}
    wev_raw_set = {_punct_norm_key(str(x.get("raw_paragraph") or "")).lower() for x in wild_eval_list}
    wgd_exact_overlap = len(wgd_raw_set & wev_raw_set)
    wgd_exact_pct = round(100.0 * wgd_exact_overlap / max(1, len(wild_golden_list)), 2)

    summary = json.loads(done_stamp.read_text(encoding="utf-8")) if done_stamp.is_file() else {}
    summary.update(
        {
            "stage": "P3_MINE_RAW_PIRATE_NOISE",
            "status": "PASS",
            "completed_at": _utc_now(),
            "purified_v63": True,
            "purified_v64": True,
            "purified_v610": True,
            "mined_unique_ads": len(mined_ads),
            "real_mined_ads_count": len(mined_ads_real),
            "synthetic_ads_share": synth_share,
            "val_ads_count": len(_va_ads),
            "mined_unique_author_ps": len(mined_ps),
            "ps_train_count": len(_tr_ps),
            "ps_val_count": len(_va_ps),
            "ps_jj_donor_share": jj_share_final,
            "jj_donor_roll_ps_count": sum(1 for x in mined_ps if JINJIANG_DONOR_ROLL_RE.search(x["surface"])),
            "wild_dropped_multistar": dropped_multistar,
            "wild_dropped_html_ad_ps": dropped_html_ad_ps,
            "wild_dropped_r18_quarantine": dropped_r18_quar,
            "wild_35b_distill_pool_count": len(wild_35b_list),
            "wild_35b_max_single_source_share": top_w3_share,
            "wild_35b_compound_multi_tag_count": sum(1 for x in wild_35b_list if x.get("is_compound")),
            "wild_eval_holdout_count": len(wild_eval_list),
            "wild_eval_max_single_source_share": top_eval_share,
            "wild_golden_eval_with_ground_truth_count": len(wild_golden_list),
            "wild_golden_max_single_source_share": top_gold_share,
            "wild_golden_tag_distribution": dict(gold_tags),
            "wild_golden_exact_wev_overlap_count": wgd_exact_overlap,
            "wild_golden_exact_wev_overlap_pct": wgd_exact_pct,
            "wild_golden_eval_subset_note": (
                f"Extracted from the same held-out eval_group_set as wild_proofread_eval_2000 "
                f"({wgd_exact_overlap}/{len(wild_golden_list)} = {wgd_exact_pct:.2f}% exact raw_paragraph overlap; "
                f"strictly disjoint from wild_compound_dirty_for_35b); do not tune on "
                f"wild_proofread_eval_2000 and report generalization on wild_proofread_golden_eval."
            ),
        }
    )
    write_json_atomic(done_stamp, summary)
    print(f"[P3 PURIFY DONE] {json.dumps(summary, ensure_ascii=False)}", flush=True)
    return summary


def repartition_p3_wild_inplace(
    prep_dir: Path = PREP_DIR,
    max_wild_35b: int = 36_000,
    max_wild_eval: int = 2_000,
) -> Dict[str, Any]:
    """Fast (~2s) re-partition of already-mined P3 wild pools without re-scanning the 11 raw shards."""
    noise_dir = prep_dir / "noise_banks"
    wild_35b_zst = noise_dir / "wild_compound_dirty_for_35b.jsonl.zst"
    wild_eval_zst = noise_dir / "wild_proofread_eval_2000.jsonl.zst"
    wild_golden_zst = noise_dir / "wild_proofread_golden_eval.jsonl.zst"
    done_stamp = prep_dir / "p3_raw_noise_mining.done.json"

    all_wild: List[Dict[str, Any]] = []
    seen_k: Set[int] = set()
    for p in (wild_35b_zst, wild_eval_zst):
        if not p.is_file():
            continue
        for r in iter_jsonl_zst(p):
            r["source"] = _normalize_source_domain(r.get("source") or "unknown")
            h = _stable_hash_int(_punct_norm_key(r["raw_paragraph"]))
            if h not in seen_k:
                seen_k.add(h)
                all_wild.append(r)

    rng = random.Random(20261225)
    comp = [w for w in all_wild if w.get("is_compound")]
    sing = [w for w in all_wild if not w.get("is_compound")]
    rng.shuffle(comp)
    rng.shuffle(sing)
    ordered = comp + sing

    wild_35b_list, wild_eval_list, wild_golden_list, eval_src_c = _partition_wild_items_stratified(
        ordered, max_wild_35b=max_wild_35b, max_wild_eval=max_wild_eval
    )
    with atomic_zst_jsonl_writer(wild_35b_zst) as w_35b:
        for r in wild_35b_list:
            w_35b(r)
    with atomic_zst_jsonl_writer(wild_eval_zst) as w_ev:
        for r in wild_eval_list:
            w_ev(r)
    with atomic_zst_jsonl_writer(wild_golden_zst) as w_gd:
        for r in wild_golden_list:
            w_gd(r)

    top_eval_share = round(max(eval_src_c.values(), default=0) / max(1, len(wild_eval_list)), 4)
    gold_src_c = Counter(_normalize_source_domain(x.get("source") or "unknown") for x in wild_golden_list)
    top_gold_share = round(max(gold_src_c.values(), default=0) / max(1, len(wild_golden_list)), 4)
    gold_tags = Counter(t for x in wild_golden_list for t in (x.get("tags") or ()))

    summary = json.loads(done_stamp.read_text(encoding="utf-8")) if done_stamp.is_file() else {}
    summary.update(
        {
            "stage": "P3_MINE_RAW_PIRATE_NOISE",
            "status": "PASS",
            "completed_at": _utc_now(),
            "repartitioned_from_existing_wild_total": len(ordered),
            "wild_35b_distill_pool_count": len(wild_35b_list),
            "wild_35b_compound_multi_tag_count": sum(1 for x in wild_35b_list if x.get("is_compound")),
            "wild_eval_holdout_count": len(wild_eval_list),
            "wild_eval_max_single_source_share": top_eval_share,
            "wild_golden_eval_with_ground_truth_count": len(wild_golden_list),
            "wild_golden_max_single_source_share": top_gold_share,
            "wild_golden_tag_distribution": dict(gold_tags),
            "wild_golden_eval_subset_note": (
                "Extracted from the same held-out eval_group_set as wild_proofread_eval_2000 "
                "(strictly disjoint from wild_compound_dirty_for_35b); do not tune on "
                "wild_proofread_eval_2000 and report generalization on wild_proofread_golden_eval."
            ),
        }
    )
    write_json_atomic(done_stamp, summary)
    print(f"[P3 REPARTITION DONE] {json.dumps(summary, ensure_ascii=False)}", flush=True)
    return summary


def _mine_book_core_cast_fast(chapters: Sequence[Dict[str, Any]], max_names: int = 16) -> List[str]:
    counts: Counter[str] = Counter()
    sampled_texts: List[str] = []
    step = max(1, len(chapters) // 24)
    for idx in range(0, len(chapters), step):
        txt = str(chapters[idx].get("text") or "")[:4000]
        sampled_texts.append(txt)
        for nm in extract_window_local_entities(txt):
            counts[nm] += 1
    out: List[str] = []
    for nm, cnt in counts.most_common(max_names * 2):
        if nm in LOCAL_NAME_STOPWORDS:
            continue
        if cnt >= 2 or ("·" in nm and len(nm) >= 3):
            if "·" in nm or is_plausible_chinese_person_name(nm):
                out.append(nm)
        if len(out) >= max_names:
            break
    return refine_book_core_cast_maximal(out, sampled_texts, max_names=max_names, require_attested=True)


def run_stage_p3_mine_raw_pirate_noise(
    corpora_root: Path = CORPORA_ROOT,
    prep_dir: Path = PREP_DIR,
    max_ads: int = 40_000,
    max_ps: int = 15_000,
    max_wild_35b: int = 36_000,
    max_wild_eval: int = 2_000,
    force: bool = False,
) -> Dict[str, Any]:
    noise_dir = prep_dir / "noise_banks"
    done_stamp = prep_dir / "p3_raw_noise_mining.done.json"
    ads_zst = noise_dir / "real_pirate_ads.jsonl.zst"
    ps_zst = noise_dir / "real_author_ps.jsonl.zst"
    wild_35b_zst = noise_dir / "wild_compound_dirty_for_35b.jsonl.zst"
    wild_eval_zst = noise_dir / "wild_proofread_eval_2000.jsonl.zst"
    wild_golden_zst = noise_dir / "wild_proofread_golden_eval.jsonl.zst"

    if (
        done_stamp.is_file()
        and ads_zst.is_file()
        and ps_zst.is_file()
        and wild_35b_zst.is_file()
        and wild_eval_zst.is_file()
        and wild_golden_zst.is_file()
        and not force
    ):
        return json.loads(done_stamp.read_text(encoding="utf-8"))

    t0 = time.monotonic()
    split_index_path = prep_dir / "book_split_index.json"
    if not split_index_path.is_file():
        run_stage_p1_book_split_index(corpora_root=corpora_root, prep_dir=prep_dir)
    split_index = json.loads(split_index_path.read_text(encoding="utf-8"))

    raw_dir = corpora_root / "raw_complete_v10"
    raw_shards = sorted(p for p in raw_dir.glob("raw_complete*.jsonl.zst") if not p.name.endswith("_index.jsonl.zst"))

    tmp_shard_dir = noise_dir / "_tmp_p3_shards"
    tmp_shard_dir.mkdir(parents=True, exist_ok=True)
    shard_outputs: List[Path] = [tmp_shard_dir / f"shard_{i:02d}.json" for i in range(len(raw_shards))]
    shard_logs: List[Path] = [tmp_shard_dir / f"shard_{i:02d}.log" for i in range(len(raw_shards))]

    max_workers = min(8, max(1, len(raw_shards)))
    print(f"  [P3 mining] scanning {len(raw_shards)} shards across {max_workers} parallel workers ...", flush=True)
    pending_jobs = list(zip(raw_shards, shard_outputs, shard_logs))
    active_procs: List[Tuple[Path, subprocess.Popen[Any], Path, Path, Any]] = []
    job_cursor = 0

    try:
        while job_cursor < len(pending_jobs) or active_procs:
            while job_cursor < len(pending_jobs) and len(active_procs) < max_workers:
                sp_in, sp_out, sp_log = pending_jobs[job_cursor]
                if sp_out.is_file():
                    sp_out.unlink()
                log_fh = sp_log.open("w", encoding="utf-8")
                # Redirect stdout+stderr to log file -> ZERO pipe-buffer deadlock!
                proc = subprocess.Popen(
                    [
                        sys.executable,
                        str(Path(__file__).resolve()),
                        "--p3-shard-worker",
                        str(sp_in),
                        str(split_index_path),
                        str(sp_out),
                    ],
                    stdout=log_fh,
                    stderr=subprocess.STDOUT,
                )
                active_procs.append((sp_in, proc, sp_out, sp_log, log_fh))
                job_cursor += 1

            still_running: List[Tuple[Path, subprocess.Popen[Any], Path, Path, Any]] = []
            for sp_in, proc, sp_out, sp_log, log_fh in active_procs:
                rc = proc.poll()
                if rc is None:
                    still_running.append((sp_in, proc, sp_out, sp_log, log_fh))
                else:
                    log_fh.close()
                    if rc != 0 or not sp_out.is_file():
                        out_log = sp_log.read_text(encoding="utf-8", errors="replace") if sp_log.is_file() else ""
                        raise RuntimeError(f"P3 shard worker failed on {sp_in.name} (rc={rc}):\n{out_log[-2000:]}")
                    print(f"    [P3 shard done] {sp_in.name}", flush=True)
            active_procs = still_running
            if active_procs:
                time.sleep(0.5)
    finally:
        for _, proc, _, _, log_fh in active_procs:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()
            try:
                log_fh.close()
            except Exception:
                pass

    seen_ad_hashes: Set[int] = set()
    seen_ps_hashes: Set[int] = set()
    seen_wild_hashes: Set[int] = set()

    raw_mined_ads: List[Dict[str, Any]] = []
    ad_per_source: Counter[str] = Counter()
    raw_mined_ps: List[Dict[str, Any]] = []
    ps_per_source: Counter[str] = Counter()

    compound_wild_candidates: List[Dict[str, Any]] = []
    single_wild_candidates: List[Dict[str, Any]] = []
    wild_tag_counter: Counter[str] = Counter()

    raw_books_scanned = 0
    quarantined_books_scanned = 0
    skipped_blocked_books = 0

    for sp_out, sp_log in zip(shard_outputs, shard_logs):
        part = json.loads(sp_out.read_text(encoding="utf-8"))
        raw_books_scanned += int(part["raw_books_scanned"])
        quarantined_books_scanned += int(part["quarantined_books_scanned"])
        skipped_blocked_books += int(part["skipped_blocked_books"])

        for ad_rec in part["ads"]:
            if ad_rec.get("split") in ("zero_edit_holdout", "quarantined"):
                continue
            src = _normalize_source_domain(ad_rec["source"])
            ad_rec["source"] = src
            if len(raw_mined_ads) < max_ads and ad_per_source[src] < 300:
                h = _stable_hash_int(_punct_norm_key(ad_rec["surface"]))
                if h not in seen_ad_hashes:
                    seen_ad_hashes.add(h)
                    ad_per_source[src] += 1
                    raw_mined_ads.append(ad_rec)

        for ps_rec in part["ps"]:
            if ps_rec.get("split") in ("zero_edit_holdout", "quarantined"):
                continue
            src = _normalize_source_domain(ps_rec["source"])
            ps_rec["source"] = src
            if len(raw_mined_ps) < max_ps and ps_per_source[src] < 2500:
                h = _stable_hash_int(_punct_norm_key(ps_rec["surface"]))
                if h not in seen_ps_hashes:
                    seen_ps_hashes.add(h)
                    ps_per_source[src] += 1
                    raw_mined_ps.append(ps_rec)

        for w_rec in part["compound_wild"]:
            w_rec["source"] = _normalize_source_domain(w_rec["source"])
            wh = _stable_hash_int(_punct_norm_key(w_rec["raw_paragraph"]))
            if wh not in seen_wild_hashes:
                seen_wild_hashes.add(wh)
                for t in w_rec["tags"]:
                    wild_tag_counter[t] += 1
                compound_wild_candidates.append(w_rec)

        for w_rec in part["single_wild"]:
            if len(single_wild_candidates) >= 55_000:
                continue
            t0_w = w_rec["tags"][0]
            if wild_tag_counter[t0_w] >= 14_000:
                continue
            w_rec["source"] = _normalize_source_domain(w_rec["source"])
            wh = _stable_hash_int(_punct_norm_key(w_rec["raw_paragraph"]))
            if wh not in seen_wild_hashes:
                seen_wild_hashes.add(wh)
                wild_tag_counter[t0_w] += 1
                single_wild_candidates.append(w_rec)
        sp_out.unlink(missing_ok=True)
        sp_log.unlink(missing_ok=True)
    try:
        tmp_shard_dir.rmdir()
    except OSError:
        pass

    # v6.10: Raise per-source ad cap to 300 and write ALL mined real ads directly to ads_zst so
    # `_purify_and_repartition_p3_inplace` handles full Union-Find clustering & balanced round-robin!
    ad_per_source_cap = 300
    mined_ads_real = [
        {**ad_rec, "split": "train", "synthetic": False}
        for ad_rec in raw_mined_ads
    ]
    _ = ad_per_source_cap
    mined_ads = mined_ads_real

    rng = random.Random(20261225)
    # Author PS: cap Jinjiang donor rolls <= 5% and split `quarantined_wild` by book + 10-gram cluster!
    jj_ps: List[Dict[str, Any]] = []
    non_jj_ps: List[Dict[str, Any]] = []
    for rec in raw_mined_ps:
        if JINJIANG_DONOR_ROLL_RE.search(rec["surface"]):
            jj_ps.append(rec)
        else:
            non_jj_ps.append(rec)
    rng.shuffle(jj_ps)
    max_jj = max(10, int((len(non_jj_ps) * 0.05) / 0.95))
    combined_ps = non_jj_ps + jj_ps[:max_jj]

    # Greedy book + 10-gram assignment so ZERO 10-gram leaks across train/val PS splits
    train_ps_10grams: Set[str] = set()
    val_ps_10grams: Set[str] = set()
    mined_ps: List[Dict[str, Any]] = []
    # Process explicitly split books first, then `quarantined_wild`
    combined_ps.sort(key=lambda r: 0 if r.get("split") in ("train", "val") else 1)
    for rec in combined_ps:
        grams = _extract_10grams(rec["surface"])
        sp_orig = rec.get("split")
        if sp_orig in ("train", "val"):
            sp_final = sp_orig
            if sp_final == "val" and (grams & train_ps_10grams):
                continue
            if sp_final == "train" and (grams & val_ps_10grams):
                continue
        else:
            hit_tr = bool(grams & train_ps_10grams)
            hit_va = bool(grams & val_ps_10grams)
            if hit_tr and hit_va:
                continue
            if hit_va:
                sp_final = "val"
            elif hit_tr:
                sp_final = "train"
            else:
                bkey = rec.get("book_title") or rec["surface"][:20]
                sp_final = "val" if (_stable_hash_int(f"ps_split_v7::{bkey}") % 5) == 0 else "train"
        (val_ps_10grams if sp_final == "val" else train_ps_10grams).update(grams)
        mined_ps.append({**rec, "split": sp_final})

    # Wild pools: shuffle, group-stratify by `(primary_source, has_golden)` with water-filling caps!
    rng.shuffle(compound_wild_candidates)
    rng.shuffle(single_wild_candidates)
    all_wild = compound_wild_candidates + single_wild_candidates

    wild_35b_list, wild_eval_list, wild_golden_list, eval_source_counts = _partition_wild_items_stratified(
        all_wild, max_wild_35b=max_wild_35b, max_wild_eval=max_wild_eval
    )

    with atomic_zst_jsonl_writer(ads_zst) as w_ad:
        for r in mined_ads:
            w_ad(r)
    with atomic_zst_jsonl_writer(ps_zst) as w_ps:
        for r in mined_ps:
            w_ps(r)
    with atomic_zst_jsonl_writer(wild_35b_zst) as w_35b:
        for r in wild_35b_list:
            w_35b(r)
    with atomic_zst_jsonl_writer(wild_eval_zst) as w_ev:
        for r in wild_eval_list:
            w_ev(r)
    with atomic_zst_jsonl_writer(wild_golden_zst) as w_gd:
        for r in wild_golden_list:
            w_gd(r)

    top_eval_src_share = round(max(eval_source_counts.values(), default=0) / max(1, len(wild_eval_list)), 4)
    synth_share = round(sum(1 for x in mined_ads if x.get("synthetic")) / max(1, len(mined_ads)), 4)

    summary = {
        "stage": "P3_MINE_RAW_PIRATE_NOISE",
        "status": "PASS",
        "completed_at": _utc_now(),
        "elapsed_sec": round(time.monotonic() - t0, 2),
        "raw_shards_scanned": len(raw_shards),
        "raw_books_scanned": raw_books_scanned,
        "quarantined_wild_books_scanned": quarantined_books_scanned,
        "skipped_blocked_books": skipped_blocked_books,
        "mined_unique_ads": len(mined_ads),
        "real_mined_ads_count": len(mined_ads_real),
        "synthetic_ads_share": synth_share,
        "val_ads_count": sum(1 for x in mined_ads if x.get("split") == "val"),
        "mined_unique_author_ps": len(mined_ps),
        "jj_donor_roll_ps_count": sum(1 for x in mined_ps if JINJIANG_DONOR_ROLL_RE.search(x["surface"])),
        "wild_35b_distill_pool_count": len(wild_35b_list),
        "wild_35b_compound_multi_tag_count": sum(1 for x in wild_35b_list if x.get("is_compound")),
        "wild_eval_holdout_count": len(wild_eval_list),
        "wild_eval_max_single_source_share": top_eval_src_share,
        "wild_golden_eval_with_ground_truth_count": len(wild_golden_list),
        "wild_signal_distribution": dict(wild_tag_counter),
        "artifacts": {
            "ads": str(ads_zst),
            "ps": str(ps_zst),
            "wild_35b_pool": str(wild_35b_zst),
            "wild_eval_2000": str(wild_eval_zst),
            "wild_golden_eval": str(wild_golden_zst),
        },
    }
    write_json_atomic(done_stamp, summary)
    purified_summary = _purify_and_repartition_p3_inplace(
        prep_dir=prep_dir, max_wild_35b=max_wild_35b, max_wild_eval=max_wild_eval
    )
    return purified_summary


# ---------------------------------------------------------------------------
# Stage P4: Airtight Gold-Clean Gate, 63-deg Confusion, Round-Robin 100% Books
# ---------------------------------------------------------------------------

SENTENCE_END_SPLIT_RE = re.compile(r"(?<=[。！？])[”」』）\)]*")


def _split_long_paragraph_at_sentences(para: str, max_chars: int = 440) -> List[str]:
    if len(para) <= max_chars:
        return [para]
    chunks: List[str] = []
    last_idx = 0
    cur_buf = ""
    for m in SENTENCE_END_SPLIT_RE.finditer(para):
        end_pos = m.end()
        seg = para[last_idx:end_pos].strip()
        last_idx = end_pos
        if not seg:
            continue
        if len(seg) > max_chars:
            return []
        if cur_buf and (len(cur_buf) + len(seg)) > max_chars:
            if cur_buf.count("“") == cur_buf.count("”"):
                chunks.append(cur_buf)
                cur_buf = seg
            else:
                cur_buf += seg
                if len(cur_buf) > max_chars + 120:
                    return []
        else:
            cur_buf += seg
    rem = para[last_idx:].strip()
    if rem:
        if len(cur_buf) + len(rem) <= max_chars + 40 and rem[-1] in VALID_CLEAN_PARA_END_CHARS:
            cur_buf += rem
    if cur_buf and len(cur_buf) >= 80 and cur_buf.count("“") == cur_buf.count("”"):
        chunks.append(cur_buf)
    return [c for c in chunks if 80 <= len(c) <= max_chars + 60]


_CLEAN_VERT_SPLIT_RE = re.compile(r"[\u4e00-\u9fff][丨‖│][\u4e00-\u9fff]|[\u4e00-\u9fff]\|\|[\u4e00-\u9fff]")
_CLEAN_FW_SLASH_RE = re.compile(r"([\u4e00-\u9fff])／([\u4e00-\u9fff])")
_CLEAN_FW_SLASH_ALLOW_RE = re.compile(r"(?:是／否|男／女|公／母|皇子／公主|(?:元|万|千|克|米|次|人|天|年|月|日|时|分|秒)／)")
_CLEAN_SINGLE_QUOTE_CENSOR_RE = re.compile(r"‘[色射精阴阳性玉花床门药插胸乳裤吟露交荡波欲侍]’")
_CLEAN_ANTISCRAPE_CORRUPT_RE = re.compile(
    r"(?:点零头|命阅|投资饶|普通饶|全城饶|精神病饶|大饶(?:模样|世界)|[○●][\u4e00-\u9fff]|[\u4e00-\u9fff][○●]|ⅹ度|"
    r"捉、奸|强、奸|屁、股|肉、体|性、爱|"
    r"[（\(]河蟹[）\)]|石更|弓虽|炸一弹|子一弹|手一枪|核一弹|[贱自乱允][。、·][人杀伦吸])"
)
_CLEAN_UNPUNCT_QUOTE_RE = re.compile(r"“[^”\n]{6,}[\u4e00-\u9fff]”")
_CLEAN_SINGLE_DASH_YI_RE = re.compile(
    r"(?<![—\d])—(?![—\d])(?:把|个|日|步|声|字|抹|道|天|旁|封|愣|来|起|下|份|切|阵|片|点|些|直|定|样|边|面|眼|口|手|脚|头|身|心|会|瞬|刻|番|场|回|次|顿|句|段|半|共|同|致|齐|向|贯|味|概|律|并|再|经|连|般|如|丝|条|时|大早|肚子|侧|串|男|种|具|层|股|块|年|位|件|波|毫米|朝|统|家人|百|双|方|级|大半|玮|遍|批|坨|堆|张|群|顶|脸|生|世|试|团|宝|出|看|辆|红绸)|"
    r"(?:抓了|数十年如|已经|带着他|咯噔|再|十分之|所有的|进|处理|准备|发现后|坐在|留有|火河|热度|第|之|星期|楚|上|这|每|想|说了|闪过了|吐槽了|送了|发了|变成|被教训|带着|面临|做|试|收集|其中|见她|才高|这话|乱作|喉|一扯|礼物|城市|一)(?<![—\d])—(?![—\d])|"
    r"人(?<!—)—(?!—)贩|他(?<!—)—(?!—)娘|裸(?<!—)—(?!—)体"
)
_CLEAN_V66_DEFECT_RE = re.compile(
    r"(?:没无[错法狗人]|并好[单会能]|狗山狗海|狗类|停了上来|最结束|只没—|没许少|非同异常|退行解析|死了之前|剩上的|林子外|管是了|考亡|菜碟|微佬|早读间|怨种|"
    r"[a-z]{2,3}\|[“\"「『\u4e00-\u9fff]|"
    r"(?<!:)//(?![@/])|"
    r"[\u4e00-\u9fff]\\/[\u4e00-\u9fff]|"
    r"警、察|奶、子|小屁~股|贱、人|下㐬|‘’|"
    r"[\u4e00-\u9fff][\u0370-\u03ff\u0400-\u04ff]{2,}|[\u0370-\u03ff\u0400-\u04ff]{2,}[\u4e00-\u9fff]|[\u4e00-\u9fff][\u0400-\u04ff]|"
    r"爆发完毕.{0,8}推荐票|^\s*推荐票[！!]\s*$|晚安各位宝子们|宝子们.{0,12}作者|今日更新完毕|月票\d+加更|番茄小说网.{0,12}广告|"
    r"荡淫地看着.{0,60}给上了|"
    r"/\./|br\s*/>|^\s*/>|<>|《》|\[\]|\(\.\s|\}人|●|ˇ|。、|、。|是\|否|No\.\d+\||养～殖|触犯～法|[\u4e00-\u9fff]{2}[~～][\u4e00-\u9fff][~～]|看.{1,10}最新章节)",
    re.MULTILINE,
)
_CLEAN_V67_SAFETY_RE = CLEAN_V67_SAFETY_RE
_CLEAN_EXOTIC_UNICODE_RE = re.compile(
    r"[\uFFFC\u00AC\u0E80-\u0EFF\u1D00-\u1DBF\u3040-\u309F\u30A0-\u30FF\u3100-\u312F\u3220-\u3247\u0400-\u04FF"
    r"\uAC00-\uD7AF\uF900-\uFAFF\u22EF\ufe0f\ufe30\u2583♥♡¹²³⁴⁵⁶⁷⁸⁹⁰♂♀￡\U0001F300-\U0001FAFF]"
)
_CLEAN_SEVERE_TYPO_RE = re.compile(
    r"(?:耶稣里|耶苏里|做写新衣服|怀了笑着|撞秋粉碎|展厅眼|儿十米|儿张纸|就论坛喝|齐栗了松开|一表啊”，|"
    r"按耐不住|按奈不住|好象(?!棋|牙|征|形)|震憾|防碍|露网之鱼|惹事生非|(?<!协)商确(?!定)|必竟|名符其实|"
    r"蜂涌而至|因该|既使|即然|直接了当|博斗|自已|己经|松驰|一摸一样)"
)
_CLEAN_FW_ASCII_OR_LONG_ENG_RE = re.compile(r"[\uff10-\uff19\uff21-\uff3a\uff41-\uff5a]|[A-Za-z]{18,}|\.{5,}|．{3,}|(?:女干情|强女干|汉女干|轮女干|抓女干|女干商|无商不女干|鲨了|鲨人)")


def is_gold_clean_window(paras: Sequence[str], min_chars: int = 85, max_chars: int = 400) -> bool:
    """Airtight v6.4 hygiene gate ensuring `clean_target` and `zero_edit_holdout` have ZERO defects."""
    if not paras:
        return False
    joined = "\n".join(paras)
    if len(joined) < min_chars or len(joined) > max_chars:
        return False
    if "*" in joined or "＊" in joined or "`" in joined or "\\t" in joined:
        return False
    if CTRL_AND_BOM_RE.search(joined) or HTML_TAG_OR_ENTITY_RE.search(joined) or MOJIBAKE_ARTIFACT_RE.search(joined):
        return False
    if has_real_censor_placeholder(joined):
        return False
    if RESIDUAL_AD_OR_PS_IN_CLEAN_RE.search(joined):
        return False
    if _CLEAN_VERT_SPLIT_RE.search(joined) or _CLEAN_SINGLE_QUOTE_CENSOR_RE.search(joined):
        return False
    for m_fs in _CLEAN_FW_SLASH_RE.finditer(joined):
        ctx_fs = joined[max(0, m_fs.start() - 1) : min(len(joined), m_fs.end() + 1)]
        if not _CLEAN_FW_SLASH_ALLOW_RE.search(ctx_fs):
            return False
    if _CLEAN_ANTISCRAPE_CORRUPT_RE.search(joined) or _CLEAN_SINGLE_DASH_YI_RE.search(joined) or _CLEAN_V66_DEFECT_RE.search(joined):
        return False
    if _CLEAN_EXOTIC_UNICODE_RE.search(joined) or _CLEAN_FW_ASCII_OR_LONG_ENG_RE.search(joined):
        return False
    if _CLEAN_SEVERE_TYPO_RE.search(joined):
        return False
    if len(_CLEAN_UNPUNCT_QUOTE_RE.findall(joined)) >= 3:
        return False
    if CJK_ASCII_PUNCT_CONTAM_RE.search(joined) or CJK_OCR_SPACE_RE.search(joined):
        return False
    if EMPTY_BRACKET_OR_QUOTE_RE.search(joined) or BROKEN_PUNCT_COMBO_RE.search(joined):
        return False
    if DOUBLE_SAME_QUOTE_RE.search(joined) or DIGIT_OCR_NOISE_RE.search(joined) or SPACED_PINYIN_NOISE_RE.search(joined):
        return False
    if not are_all_brackets_well_nested(joined):
        return False
    if EXPLICIT_R18_TERM_RE.search(joined) or BROAD_EROTICA_TERM_RE.search(joined) or _CLEAN_V67_SAFETY_RE.search(joined):
        return False
    if any(ch in TRAD_SHINJITAI_CHAR_SET for ch in joined):
        return False
    if "丨" in joined or "│" in joined:
        return False
    # v6.5 airtight normalizer identity check (0 `zero_edit_clean` mutations & 0 false clues!)
    view_chk = normalize_with_offsets(joined)
    if view_chk.normalized_text != joined or view_chk.clue_spans:
        return False

    for sp_pair in ACTIVE_SPLIT_RADICALS:
        idx_sp = joined.find(sp_pair)
        while idx_sp >= 0:
            if is_clean_split_radical_hit(joined, sp_pair, idx_sp):
                return False
            idx_sp = joined.find(sp_pair, idx_sp + 2)

    for m in TONE_PINYIN_SYLLABLE_RE.finditer(joined):
        ns, ne = m.start(), m.end()
        pre_ctx = joined[max(0, ns - 4) : ns]
        post_ctx = joined[ne : min(len(joined), ne + 3)]
        if not (PAREN_PRONUNCIATION_GLOSS_PREFIX_RE.search(pre_ctx) and PAREN_PRONUNCIATION_GLOSS_SUFFIX_RE.search(post_ctx)):
            return False

    for m in INLINE_CJK_ASCII_SPAN_RE.finditer(joined):
        raw_w = m.group(0)
        w_low = raw_w.lower()
        # Check combined 2-char forms like `T恤`, `B超`, `X光`
        if w_low not in ALLOWED_INLINE_ASCII_WORDS and not ALLOWED_INLINE_ASCII_TOKEN_RE.match(raw_w):
            # Allow single uppercase grade/item letter followed by `级`/`型`/`超`/`光`/`恤`
            ext = joined[m.start() : min(len(joined), m.end() + 1)]
            if not (len(raw_w) == 1 and raw_w.isupper() and len(ext) == 2 and ext[1] in "级型区座栋班组队类款档号超光恤"):
                return False

    for m in GBK_QMARK_HOLE_RE.finditer(joined):
        if is_genuine_gbk_qmark_hole(joined, m.start()):
            return False

    block_roles = classify_window_special_blocks(paras)
    seen_non_trivial_paras: Set[str] = set()
    for p, role in zip(paras, block_roles):
        p_s = p.strip()
        if not p_s:
            return False
        if len(p_s) >= 12:
            if p_s in seen_non_trivial_paras:
                return False
            seen_non_trivial_paras.add(p_s)
        if BROKEN_LEADING_PUNCT_LINE_RE.match(p_s) and not re.match(r"^[？！。…]{2,}$", p_s):
            return False
        if GLUED_CHAPTER_HEADING_RE.search(p_s) or (len(p_s) < 60 and CHAPTER_HEADING_OR_PAGE_LINE_RE.search(p_s)):
            return False
        # Standalone inverted quote check
        if "”" in p_s and "“" in p_s and p_s.find("”") < p_s.find("“"):
            # Permitted only when continuing previous para's quote; check clean single-window balance
            pass
        if role != "SYS_PANEL" and any(ch in ("□", "■", "█") for ch in p_s):
            return False
        if role in ("CLEAN", "VERSE_KEEP"):
            if CJK_SLASH_PIPE_ANTICENSOR_RE.search(p_s) or CJK_HYPHEN_EQ_ANTICENSOR_RE.search(p_s):
                return False
        if role == "CLEAN":
            if p_s[-1] not in VALID_CLEAN_PARA_END_CHARS:
                return False
            if p_s.count("“") != p_s.count("”"):
                return False

    return True


def _slice_chapter_windows(text: str, target_chars: int = 310) -> List[List[str]]:
    raw_paras = [_sanitize_text_noise(ln) for ln in text.splitlines() if ln.strip()]
    if raw_paras and len(raw_paras[0]) < 60 and CHAPTER_HEADING_OR_PAGE_LINE_RE.search(raw_paras[0]):
        raw_paras = raw_paras[1:]

    paras: List[str] = []
    for p in raw_paras:
        if len(p) > target_chars:
            paras.extend(_split_long_paragraph_at_sentences(p, max_chars=target_chars))
        else:
            paras.append(p)

    windows: List[List[str]] = []
    cur: List[str] = []
    cur_len = 0
    for p in paras:
        if cur and (cur_len + len(p) + 1) > target_chars:
            if cur_len >= 90 and is_gold_clean_window(cur):
                windows.append(cur)
            cur = [p]
            cur_len = len(p)
        else:
            cur.append(p)
            cur_len += len(p) + 1
    if cur and cur_len >= 90 and is_gold_clean_window(cur):
        windows.append(cur)
    return windows


def _trim_and_synthesize(
    chosen_win: Sequence[str],
    b_title: str,
    b_cast: Sequence[str],
    confusion_map: Dict[str, List[str]],
    ad_pool: Sequence[str],
    ps_pool: Sequence[str],
    rng: random.Random,
    mode: str,
    split: str,
    max_len: int = 360,
    min_clean_len: int = 50,
) -> Optional[Dict[str, Any]]:
    """Synthesize a window, trimming outer story paragraphs (NEVER switching modes!) if > `max_len`."""
    cur_win = list(chosen_win)
    while cur_win:
        # v6.7: Re-validate clean hygiene & bracket balance AFTER every paragraph trim!
        if not is_gold_clean_window(cur_win, min_chars=min_clean_len, max_chars=max(360, max_len + 15)):
            if len(cur_win) <= 1:
                return None
            cur_win = cur_win[:-1]
            continue
        sample = synthesize_proofread_window(
            clean_paras=cur_win,
            book_title=b_title,
            protected_entities=b_cast,
            confusion_map=confusion_map,
            ad_pool=ad_pool,
            ps_pool=ps_pool,
            rng=rng,
            mode=mode,
            split=split,
            max_noisy_len=350,
        )
        if len(sample["clean_target"]) < min_clean_len:
            return None
        if len(sample["noisy_text"]) <= max_len:
            return sample
        if len(cur_win) <= 1:
            return None
        cur_win = cur_win[:-1]
    return None


def _p4_collect_book_worker(
    args: Tuple[int, str, str, str, List[str], int, int, int, List[Tuple[int, str]]],
) -> Tuple[int, str, str, str, List[str], List[Tuple[int, int, List[str], bool]], List[Dict[str, Any]]]:
    """Top-level picklable worker collecting valid story & special-block windows for one book."""
    b_idx, sp, b_title, genre, b_cast, cap, max_sp, max_csc_per_book, chs_subset = args
    collected: List[Tuple[int, int, List[str], bool]] = []
    csc_items: List[Dict[str, Any]] = []
    special_added = 0
    regular_added = 0

    for c_pos, ch_txt in chs_subset:
        if regular_added >= cap and special_added >= max_sp:
            break
        # Mathematically exact fast-skip when only hunting remaining special-block windows
        if regular_added >= cap:
            has_seed = any(
                classify_special_block(ln) != "CLEAN" or bool(VERSE_OR_LETTER_RE.match(ln.strip()))
                for ln in ch_txt.splitlines()
                if ln.strip()
            )
            if not has_seed:
                continue
        wins = _slice_chapter_windows(ch_txt, target_chars=360)
        if not wins:
            continue
        if regular_added < cap:
            pick_w = wins[(b_idx + c_pos) % len(wins)]
            has_sp = any(t != "CLEAN" for t in classify_window_special_blocks(pick_w))
            collected.append((c_pos, 0, pick_w, has_sp))
            regular_added += 1
            if max_csc_per_book > 0 and regular_added <= max_csc_per_book:
                csc_items.append({"text": pick_w[0], "book_idx": b_idx, "book_cast": b_cast, "genre": genre})
        if special_added < max_sp:
            sub_idx = 1
            for sw in wins:
                if any(t != "CLEAN" for t in classify_window_special_blocks(sw)):
                    collected.append((c_pos, sub_idx, sw, True))
                    special_added += 1
                    sub_idx += 1
                    if special_added >= max_sp:
                        break
    return b_idx, sp, b_title, genre, b_cast, collected, csc_items


def run_stage_p4_build_proofread_datasets(
    corpora_root: Path = CORPORA_ROOT,
    prep_dir: Path = PREP_DIR,
    target_train_samples: int = 240_000,
    target_val_samples: int = 16_000,
    target_zero_edit_holdout: int = 10_000,
    force: bool = False,
) -> Dict[str, Any]:
    ds_dir = prep_dir / "proofread_datasets"
    done_stamp = prep_dir / "p4_proofread_datasets.done.json"
    conf_path = prep_dir / "confusion_tables.json"
    train_out = ds_dir / "proofread_train.jsonl.zst"
    val_out = ds_dir / "proofread_val.jsonl.zst"
    holdout_out = ds_dir / "proofread_zero_edit_holdout.jsonl.zst"

    if (
        done_stamp.is_file()
        and conf_path.is_file()
        and train_out.is_file()
        and val_out.is_file()
        and holdout_out.is_file()
        and not force
    ):
        return json.loads(done_stamp.read_text(encoding="utf-8"))

    t0 = time.monotonic()
    tok = get_proofread_tokenizer()
    single_cjk_vocab = {k for k in tok.vocab.keys() if len(k) == 1 and ("\u4e00" <= k <= "\u9fff")}
    confusion_map = build_confusion_table_dict(vocab_chars=single_cjk_vocab, max_candidates_per_char=63)
    pinyin_candidates = build_pinyin_syllable_candidates(vocab_chars=single_cjk_vocab, max_per_key=64)
    max_deg = max((len(v) for v in confusion_map.values()), default=0)
    assert max_deg <= 63, f"Confusion map max degree exceeded cap 63: {max_deg}"

    conf_payload = {
        "generated_at": _utc_now(),
        "schema_version": 7,
        "vocab_size": tok.vocab_size,
        "covered_head_chars": len(confusion_map),
        "max_candidates_per_char": max_deg,
        "avg_candidates_per_char": round(
            sum(len(v) for v in confusion_map.values()) / max(1, len(confusion_map)), 2
        ),
        "pinyin_syllable_keys_count": len(pinyin_candidates),
        "trad_simp_ambiguous_pairs": [list(p) for p in TRAD_SIMP_AMBIGUOUS_PAIRS],
        "common_word_typo_pairs": [list(p) for p in COMMON_WORD_TYPO_PAIRS],
        "editorial_censor_injections": [
            {"clean": cw, "variants": list(vs)} for cw, vs in EDITORIAL_CENSOR_INJECTIONS
        ],
        "split_radicals": ACTIVE_SPLIT_RADICALS,
        "pinyin_syllable_candidates": pinyin_candidates,
        "char_confusion_map": confusion_map,
    }
    write_json_atomic(conf_path, conf_payload)

    split_index_path = prep_dir / "book_split_index.json"
    if not split_index_path.is_file():
        run_stage_p1_book_split_index(corpora_root=corpora_root, prep_dir=prep_dir)
    noise_dir = prep_dir / "noise_banks"
    ads_zst = noise_dir / "real_pirate_ads.jsonl.zst"
    ps_zst = noise_dir / "real_author_ps.jsonl.zst"
    if not (ads_zst.is_file() and ps_zst.is_file()):
        run_stage_p3_mine_raw_pirate_noise(corpora_root=corpora_root, prep_dir=prep_dir)

    split_index = json.loads(split_index_path.read_text(encoding="utf-8"))
    book_meta_by_idx = {int(b["book_idx"]): b for b in split_index["books"]}
    split_book_counts = split_index["split_book_counts"]

    train_ads = [r["surface"] for r in iter_jsonl_zst(ads_zst) if r.get("split") == "train" and is_pure_standalone_pirate_ad(r["surface"])]
    val_ads = [r["surface"] for r in iter_jsonl_zst(ads_zst) if r.get("split") == "val" and is_pure_standalone_pirate_ad(r["surface"])]
    train_ps = [r["surface"] for r in iter_jsonl_zst(ps_zst) if r.get("split") == "train" and is_pure_standalone_author_ps(r["surface"])]
    val_ps = [r["surface"] for r in iter_jsonl_zst(ps_zst) if r.get("split") == "val" and is_pure_standalone_author_ps(r["surface"])]

    assert train_ads and val_ads and train_ps and val_ps, "Empty split-isolated ad or PS bank!"

    # Pass 1: Scan 100% of books (ZERO early-break book drop!) into per-book round-robin buckets
    # Match `zero_edit_clean` & `ad_and_ps_fold` length ceiling (`335` chars) to eliminate `len>310` shortcut!
    per_train_book_cap = max(2, (target_train_samples // max(1, split_book_counts.get("train", 1600))) + 40)
    per_val_book_cap = max(2, (target_val_samples // max(1, split_book_counts.get("val", 200))) + 25)
    per_hold_book_cap = max(2, (target_zero_edit_holdout // max(1, split_book_counts.get("zero_edit_holdout", 98))) + 35)

    book_buckets: Dict[str, Dict[int, List[Tuple[int, int, List[str], bool]]]] = {
        "train": {},
        "val": {},
        "zero_edit_holdout": {},
    }
    book_info_cache: Dict[int, Tuple[str, List[str], str]] = {}
    train_novel_csc_items: List[Dict[str, Any]] = []
    val_novel_csc_items: List[Dict[str, Any]] = []

    # Pass 1: Scan 100% of books across 8 parallel spawn workers (bounded in-flight queue, exact deterministic order!)
    clean_zst = corpora_root / "clean_complete_v10/clean_complete_1200.jsonl.zst"
    raw_results: List[Tuple[int, str, str, str, List[str], List[Tuple[int, int, List[str], bool]], List[Dict[str, Any]]]] = []
    submitted = 0
    done_cnt = 0
    max_workers = 8
    max_in_flight = 24
    ctx_mp = multiprocessing.get_context("spawn")
    with ProcessPoolExecutor(max_workers=max_workers, mp_context=ctx_mp) as ex:
        in_flight: Set[Any] = set()

        def _drain(wait_all: bool = False) -> None:
            nonlocal done_cnt
            while in_flight and (wait_all or len(in_flight) >= max_in_flight):
                finished, pending = futures_wait(in_flight, return_when=FIRST_COMPLETED)
                in_flight.clear()
                in_flight.update(pending)
                for fut in finished:
                    res = fut.result()
                    raw_results.append(res)
                    done_cnt += 1
                    if done_cnt % 250 == 0:
                        print(f"  [P4 pass1 parallel] completed={done_cnt}/{submitted} workers={max_workers}", flush=True)

        for b_idx, book in enumerate(iter_jsonl_zst(clean_zst)):
            meta = book_meta_by_idx.get(b_idx)
            if meta is None or meta["split"] == "quarantined":
                continue
            sp = meta["split"]
            chs = book.get("chapters") or []
            if not chs:
                continue
            b_title = meta["title"]
            b_cast = list(meta.get("core_cast") or [])
            genre = meta["genre"]

            cap = per_train_book_cap if sp == "train" else (per_val_book_cap if sp == "val" else per_hold_book_cap)
            max_sp = 6 if sp == "zero_edit_holdout" else 12
            max_csc_per_book = 8 if sp == "train" else (6 if sp == "val" else 0)
            step = max(1, len(chs) // max(1, cap + 6))
            chs_subset = [(c_pos, str(chs[c_pos].get("text") or "")) for c_pos in range(0, len(chs), step)]

            in_flight.add(
                ex.submit(
                    _p4_collect_book_worker,
                    (b_idx, sp, b_title, genre, b_cast, cap, max_sp, max_csc_per_book, chs_subset),
                )
            )
            submitted += 1
            if len(in_flight) >= max_in_flight:
                _drain(wait_all=False)
        _drain(wait_all=True)

    # Sort deterministically by ascending b_idx so Pass 2 sees the EXACT same order as single-core P4!
    raw_results.sort(key=lambda r: r[0])
    for b_idx, sp, b_title, genre, b_cast, collected, csc_items in raw_results:
        book_info_cache[b_idx] = (b_title, b_cast, genre)
        if collected:
            book_buckets[sp][b_idx] = collected
        if sp == "train" and csc_items and len(train_novel_csc_items) < 10000:
            rem_tr = 10000 - len(train_novel_csc_items)
            train_novel_csc_items.extend(csc_items[:rem_tr])
        elif sp == "val" and csc_items and len(val_novel_csc_items) < 1200:
            rem_va = 1200 - len(val_novel_csc_items)
            val_novel_csc_items.extend(csc_items[:rem_va])
    print(
        f"  [P4 pass1 done] tr_books={len(book_buckets['train'])} "
        f"va_books={len(book_buckets['val'])} ho_books={len(book_buckets['zero_edit_holdout'])} "
        f"csc_tr={len(train_novel_csc_items)} csc_va={len(val_novel_csc_items)}",
        flush=True,
    )

    # Pass 2: Strict Round-Robin synthesis across 100% of populated books in each split!
    modes_population = (
        "zero_edit_clean",
        "typesetting_corrupt",
        "typo_and_censor",
        "ad_and_ps_fold",
        "compound_mixed",
    )
    modes_weights = (0.55, 0.14, 0.14, 0.075, 0.095)
    rng = random.Random(20261225)

    def _round_robin_emit(
        sp: str,
        target_count: int,
        ad_pool: Sequence[str],
        ps_pool: Sequence[str],
        prefix: str,
        pre_seen_clean_keys: Optional[Set[str]] = None,
        pre_seen_p24: Optional[Set[str]] = None,
        hcsc_by_book: Optional[Dict[int, List[str]]] = None,
    ) -> List[Dict[str, Any]]:
        buckets = book_buckets[sp]
        b_order = sorted(buckets.keys())
        rng.shuffle(b_order)
        for bi in b_order:
            # Put special blocks slightly earlier in round-robin tail so they get full coverage
            sp_items = [x for x in buckets[bi] if x[3]]
            rg_items = [x for x in buckets[bi] if not x[3]]
            rng.shuffle(sp_items)
            rng.shuffle(rg_items)
            merged: List[Tuple[int, int, List[str], bool]] = []
            si = ri = 0
            while si < len(sp_items) or ri < len(rg_items):
                if ri < len(rg_items):
                    merged.append(rg_items[ri])
                    ri += 1
                if si < len(sp_items) and (len(merged) % 5 == 0 or ri >= len(rg_items)):
                    merged.append(sp_items[si])
                    si += 1
            buckets[bi] = merged

        cursors = {bi: 0 for bi in b_order}
        seen_clean_norm: Set[str] = set(pre_seen_clean_keys or ())
        seen_p24: Set[str] = set(pre_seen_p24 or ())
        hcsc_book_map = hcsc_by_book or {}
        out: List[Dict[str, Any]] = []
        round_num = 0
        while len(out) < target_count:
            round_num += 1
            progressed = False
            for bi in b_order:
                if len(out) >= target_count:
                    break
                cur_i = cursors[bi]
                pool = buckets[bi]
                if cur_i >= len(pool):
                    continue
                c_pos, w_sub_idx, chosen_win, _ = pool[cur_i]
                cursors[bi] = cur_i + 1
                progressed = True
                b_title, b_cast, genre = book_info_cache[bi]
                if sp == "zero_edit_holdout":
                    sample = _trim_and_synthesize(
                        chosen_win, b_title, b_cast, confusion_map, (), (), rng,
                        mode="zero_edit_clean", split="zero_edit_holdout", max_len=345, min_clean_len=85,
                    )
                else:
                    picked_mode = rng.choices(modes_population, weights=modes_weights, k=1)[0]
                    # Uniform max_len=345 across clean and dirty -> ZERO length-edge cliff!
                    sample = _trim_and_synthesize(
                        chosen_win, b_title, b_cast, confusion_map, ad_pool, ps_pool, rng,
                        mode=picked_mode, split=sp, max_len=345, min_clean_len=50,
                    )
                if sample is None:
                    continue
                ck = _punct_norm_key(sample["clean_target"]).lower()
                if not ck or ck in seen_clean_norm:
                    continue
                first_p = sample["clean_target"].split("\n", 1)[0]
                p24_full = ck[:24]
                p24_first = _punct_norm_key(first_p)[:24].lower()
                if (len(p24_full) >= 24 and p24_full in seen_p24) or (len(p24_first) >= 24 and p24_first in seen_p24):
                    continue
                bk_hcsc_norms = hcsc_book_map.get(bi)
                if bk_hcsc_norms and any(hk in ck for hk in bk_hcsc_norms):
                    continue
                seen_clean_norm.add(ck)
                if len(p24_full) >= 24:
                    seen_p24.add(p24_full)
                if len(p24_first) >= 24:
                    seen_p24.add(p24_first)
                sample["sample_id"] = f"{prefix}::{bi}::{c_pos}::{w_sub_idx}"
                sample["book_idx"] = bi
                sample["genre"] = genre
                out.append(sample)
            if not progressed:
                break
        return out

    hcsc_train, hcsc_val, hcsc_stats = build_human_csc_proofread_windows(
        public_csc_dir=prep_dir / "public_csc",
        train_novel_items=train_novel_csc_items,
        val_novel_items=val_novel_csc_items,
        seed=20261225,
    )

    tr_hcsc_keys = {_punct_norm_key(r["clean_target"]).lower() for r in hcsc_train}
    va_hcsc_keys = {_punct_norm_key(r["clean_target"]).lower() for r in hcsc_val}
    tr_hcsc_p24 = {k[:24] for k in tr_hcsc_keys if len(k) >= 24}
    va_hcsc_p24 = {k[:24] for k in va_hcsc_keys if len(k) >= 24}
    tr_hcsc_by_book: Dict[int, List[str]] = {}
    for r in hcsc_train:
        bi_r = int(r.get("book_idx", -1))
        if bi_r >= 0:
            tr_hcsc_by_book.setdefault(bi_r, []).append(_punct_norm_key(r["clean_target"]).lower())
    va_hcsc_by_book: Dict[int, List[str]] = {}
    for r in hcsc_val:
        bi_r = int(r.get("book_idx", -1))
        if bi_r >= 0:
            va_hcsc_by_book.setdefault(bi_r, []).append(_punct_norm_key(r["clean_target"]).lower())
    train_records = _round_robin_emit(
        "train", max(1, target_train_samples - len(hcsc_train)), train_ads, train_ps, "train_prf",
        pre_seen_clean_keys=tr_hcsc_keys, pre_seen_p24=tr_hcsc_p24, hcsc_by_book=tr_hcsc_by_book,
    )
    val_records = _round_robin_emit(
        "val", max(1, target_val_samples - len(hcsc_val)), val_ads, val_ps, "val_prf",
        pre_seen_clean_keys=va_hcsc_keys, pre_seen_p24=va_hcsc_p24, hcsc_by_book=va_hcsc_by_book,
    )
    hold_records = _round_robin_emit(
        "zero_edit_holdout", target_zero_edit_holdout, (), (), "holdout_zero"
    )

    train_records.extend(hcsc_train)
    val_records.extend(hcsc_val)
    rng.shuffle(train_records)
    rng.shuffle(val_records)

    # HARD INVARIANT: 0 op-vs-entity_lock_spans overlaps across ALL train & val rows!
    for split_lbl, recs in (("train", train_records), ("val", val_records)):
        for r in recs:
            op_r = [(int(o["noisy_start"]), int(o["noisy_end"])) for o in (r.get("ops") or ())]
            for ls, le in (r.get("entity_lock_spans") or ()):
                ls_i, le_i = int(ls), int(le)
                if any(ls_i < oe and le_i > os_ for os_, oe in op_r if oe > os_) or any(ls_i < os_ < le_i for os_, oe in op_r if oe == os_):
                    raise AssertionError(f"Op/entity-lock overlap in {split_lbl} sample {r.get('sample_id')}: {(ls_i, le_i)} vs {op_r}")

    mode_counts_train = Counter(r["mode"] for r in train_records)
    mode_counts_val = Counter(r["mode"] for r in val_records)
    n_train = len(train_records)
    n_val = len(val_records)
    n_hold = len(hold_records)
    zero_frac_train = round(mode_counts_train["zero_edit_clean"] / max(1, n_train), 4)
    assert zero_frac_train >= 0.48, f"Expected >=48% zero-edit samples in train, got {zero_frac_train}"

    train_books_covered = len({int(r["book_idx"]) for r in train_records if int(r.get("book_idx", -1)) >= 0})
    val_books_covered = len({int(r["book_idx"]) for r in val_records if int(r.get("book_idx", -1)) >= 0})
    hold_books_covered = len({int(r["book_idx"]) for r in hold_records if int(r.get("book_idx", -1)) >= 0})

    with atomic_zst_jsonl_writer(train_out) as w_tr:
        for r in train_records:
            w_tr(r)
    with atomic_zst_jsonl_writer(val_out) as w_va:
        for r in val_records:
            w_va(r)
    with atomic_zst_jsonl_writer(holdout_out) as w_ho:
        for r in hold_records:
            w_ho(r)

    summary = {
        "stage": "P4_BUILD_PROOFREAD_DATASETS",
        "status": "PASS",
        "completed_at": _utc_now(),
        "elapsed_sec": round(time.monotonic() - t0, 2),
        "confusion_head_chars": len(confusion_map),
        "confusion_max_degree": max_deg,
        "confusion_avg_degree": conf_payload["avg_candidates_per_char"],
        "pinyin_syllable_keys_count": len(pinyin_candidates),
        "pure_train_ads_used": len(train_ads),
        "pure_val_ads_used": len(val_ads),
        "pure_train_ps_used": len(train_ps),
        "pure_val_ps_used": len(val_ps),
        "train_samples": n_train,
        "train_books_covered": train_books_covered,
        "train_special_block_windows": sum(1 for r in train_records if r["has_special_block"]),
        "train_globally_shuffled": True,
        "op_replay_100pct_verified": True,
        "human_csc_integration": hcsc_stats,
        "val_samples": n_val,
        "val_books_covered": val_books_covered,
        "zero_edit_holdout_samples": n_hold,
        "holdout_books_covered": hold_books_covered,
        "train_zero_edit_fraction": zero_frac_train,
        "train_mode_counts": dict(mode_counts_train),
        "val_mode_counts": dict(mode_counts_val),
        "artifacts": {
            "confusion_tables": str(conf_path),
            "proofread_train": str(train_out),
            "proofread_val": str(val_out),
            "proofread_zero_edit_holdout": str(holdout_out),
        },
    }
    write_json_atomic(done_stamp, summary)
    print(f"[P4 DONE] {json.dumps(summary, ensure_ascii=False)}", flush=True)
    return summary


def _run_p3_shard_worker(shard_path: Path, split_index_path: Path, out_json_path: Path) -> None:
    """Scan a single raw `.jsonl.zst` shard in an isolated child process (zero POSIX semaphores)."""
    meta_bundle = _load_author_metadata_bundle()
    alias_map: Dict[str, str] = meta_bundle["alias_map"]
    sp_pref = meta_bundle["strip_prefixes"]
    sp_suf = meta_bundle["strip_suffixes"]
    split_index = json.loads(split_index_path.read_text(encoding="utf-8"))
    clean_title_to_split: Dict[str, str] = {b["title"]: b["split"] for b in split_index["books"]}
    clean_author_to_split: Dict[str, str] = {}
    for b in split_index["books"]:
        ak = b.get("author_key")
        if ak and not str(ak).startswith("__book_"):
            clean_author_to_split[ak] = b["split"]

    seen_ad_h: Set[int] = set()
    seen_ps_h: Set[int] = set()
    seen_w_h: Set[int] = set()
    ad_src_c: Counter[str] = Counter()
    ps_src_c: Counter[str] = Counter()
    w_tag_c: Counter[str] = Counter()

    ads: List[Dict[str, Any]] = []
    ps_list: List[Dict[str, Any]] = []
    compound_w: List[Dict[str, Any]] = []
    single_w: List[Dict[str, Any]] = []
    raw_books = 0
    quar_books = 0
    skipped_blocked = 0

    for raw_book in iter_jsonl_zst(shard_path):
        raw_books += 1
        src = _normalize_source_domain(str(raw_book.get("source") or "unknown_source"))
        url = str(raw_book.get("url") or "")
        if BLOCKED_R18_SOURCE_RE.search(src) or BLOCKED_R18_SOURCE_RE.search(url):
            skipped_blocked += 1
            continue

        nt = normalize_title(str(raw_book.get("title") or raw_book.get("bookName") or ""))
        raw_author = _canonical_author(str(raw_book.get("author") or ""), alias_map, strip_prefixes=sp_pref, strip_suffixes=sp_suf)
        if nt in clean_title_to_split:
            sp = clean_title_to_split[nt]
        elif raw_author and raw_author in clean_author_to_split:
            # Route matched-author raw books to the author's split instead of `quarantined_wild`!
            sp = clean_author_to_split[raw_author]
        else:
            sp = "quarantined_wild"

        is_quarantined = sp == "quarantined_wild"
        if is_quarantined:
            quar_books += 1

        chs = raw_book.get("chapters") or []
        book_cast: Optional[List[str]] = None
        stride = 2 if is_quarantined else 6

        for c_pos, ch_obj in enumerate(chs):
            txt_c = str(ch_obj.get("text") or "")
            if not txt_c:
                continue
            if (c_pos % stride) != 0:
                if sp not in ("zero_edit_holdout", "quarantined") and ad_src_c[src] < 300:
                    edge_lines = txt_c[:360].splitlines()[:3] + txt_c[-360:].splitlines()[-3:]
                    for raw_ln in edge_lines:
                        if 10 <= len(raw_ln) <= 220:
                            ln = _sanitize_text_noise(raw_ln)
                            if ln and is_pure_standalone_pirate_ad(ln):
                                h = _stable_hash_int(_punct_norm_key(ln))
                                if h not in seen_ad_h:
                                    seen_ad_h.add(h)
                                    ad_src_c[src] += 1
                                    ads.append({"surface": ln, "source": src, "split": sp})
                continue

            # v6.10: blacklist `aixiashu`, `303wx`, `cxzz958`/`cxzz.com` from wild mining + lazy `_sanitize_text_noise` speedup!
            is_wild_blocked_src = any(bad_s in src for bad_s in ("aixiashu", "303wx", "cxzz958", "cxzz.com"))
            raw_lines = [x.strip() for x in txt_c.splitlines() if x.strip()]
            n_lines = len(raw_lines)
            for l_idx, raw_ln in enumerate(raw_lines):
                rl_len = len(raw_ln)
                ln: Optional[str] = None
                if sp not in ("zero_edit_holdout", "quarantined"):
                    if ad_src_c[src] < 300 and 10 <= rl_len <= 220:
                        ln = _sanitize_text_noise(raw_ln)
                        if ln and is_pure_standalone_pirate_ad(ln):
                            h = _stable_hash_int(_punct_norm_key(ln))
                            if h not in seen_ad_h:
                                seen_ad_h.add(h)
                                ad_src_c[src] += 1
                                ads.append({"surface": ln, "source": src, "split": sp})
                            continue
                    if ps_src_c[src] < 2500 and 12 <= rl_len <= 360:
                        if ln is None:
                            ln = _sanitize_text_noise(raw_ln)
                        if ln and is_pure_standalone_author_ps(ln):
                            clean_ps = _clean_author_ps_surface(ln)
                            h = _stable_hash_int(_punct_norm_key(clean_ps))
                            if h not in seen_ps_h:
                                seen_ps_h.add(h)
                                ps_src_c[src] += 1
                                ps_list.append({"surface": clean_ps, "source": src, "split": sp, "book_title": nt})
                            continue

                if is_quarantined and not is_wild_blocked_src:
                    if not (28 <= rl_len <= 780):
                        continue
                    if not _FAST_WILD_CLUE_PRECHECK_RE.search(raw_ln) and (rl_len < 240 or raw_ln.count("“") < 3):
                        continue
                    if ln is None:
                        ln = _sanitize_text_noise(raw_ln)
                    if not ln:
                        continue
                    w_tags = _detect_wild_dirty_signals(ln)
                    if not w_tags:
                        continue
                    is_compound = len(w_tags) >= 2
                    if not is_compound:
                        if len(single_w) >= 8500 or w_tag_c[w_tags[0]] >= 3500:
                            continue
                    wh = _stable_hash_int(_punct_norm_key(ln))
                    if wh in seen_w_h:
                        continue
                    seen_w_h.add(wh)
                    for t in w_tags:
                        w_tag_c[t] += 1
                    prev_p = _sanitize_text_noise(raw_lines[l_idx - 1])[:360] if l_idx > 0 else ""
                    next_p = _sanitize_text_noise(raw_lines[l_idx + 1])[:360] if (l_idx + 1) < n_lines else ""
                    if book_cast is None:
                        book_cast = _mine_book_core_cast_fast(chs)
                    rec = {
                        "book_title": nt,
                        "author": raw_author,
                        "source": src,
                        "chapter_title": str(chs[c_pos].get("title") or ""),
                        "book_core_cast": book_cast,
                        "prev_paragraph": prev_p,
                        "raw_paragraph": ln,
                        "next_paragraph": next_p,
                        "tags": w_tags,
                        "is_compound": is_compound,
                    }
                    if is_compound:
                        compound_w.append(rec)
                    else:
                        single_w.append(rec)

    write_json_atomic(
        out_json_path,
        {
            "raw_books_scanned": raw_books,
            "quarantined_books_scanned": quar_books,
            "skipped_blocked_books": skipped_blocked,
            "ads": ads,
            "ps": ps_list,
            "compound_wild": compound_w,
            "single_wild": single_w,
        },
    )


if __name__ == "__main__":
    if len(sys.argv) == 5 and sys.argv[1] == "--p3-shard-worker":
        _run_p3_shard_worker(Path(sys.argv[2]), Path(sys.argv[3]), Path(sys.argv[4]))
        sys.exit(0)
    if len(sys.argv) == 3 and sys.argv[1] == "--repartition-p3-wild":
        repartition_p3_wild_inplace(Path(sys.argv[2]))
        sys.exit(0)
    if len(sys.argv) == 3 and sys.argv[1] == "--purify-p3-inplace":
        _purify_and_repartition_p3_inplace(Path(sys.argv[2]))
        sys.exit(0)
    if len(sys.argv) == 2 and sys.argv[1] == "--run-p4-force":
        run_stage_p4_build_proofread_datasets(force=True)
        sys.exit(0)
