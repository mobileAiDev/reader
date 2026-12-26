"""NovelDomTranscoderNet-v3: 8-Layer Relational DOM-Tree Transformer (`d_model=384, nhead=8, ffn=1536`,
~15 MiB INT8 ONNX, `MAX_DOM_NODES=1024`, 7 ONNX inputs with 16,384-bucket lexical & URL structure hashes)
+ Calibrated Top-K Probabilistic Candidates & Zero-Network Closed-Loop Self-Adaptive Verifier.

Capabilities (100% bit-for-bit aligned with Kotlin `DomPageFeaturizer.kt` & `NovelDomTranscoderOnnxModel.kt`):
  1. 8-Layer Relational DOM Transformer (`8L / 384d / 1536 FFN / 1024 nodes / 16384 hash buckets`).
  2. 7th Input Tensor `text_hash_ids: int64[B, N, 8]` giving direct lexical vision (leading 24-char CJK
     2-gram head/tail tokens) and URL path/query structural vision (`seg0`, `seg1`, `dir/file:seg_last`, `qkey0`).
  3. Temperature-Calibrated Top-K Candidate Probabilities + In-Page Top-4 Closed-Loop Adaptive Verifier
     (`narrativeCjk` vs `wrapperNoiseRatio` inner-container drill-down for Chapter Prose; `stemHomogeneity` +
     chapter sequence continuity for TOC; Top-3 `viewAllTocCandidates` for 1-2 probe Two-Hop TOC discovery).
  4. Cross-Chapter Differential Invariant Verification (`< 25%` cross-chapter boilerplate overlap) &
     Hijacked/Non-Novel Page Refusal (`verified = False`).
"""

from __future__ import annotations

from collections import Counter
from dataclasses import dataclass
import hashlib
import math
import re
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple

from bs4 import BeautifulSoup, NavigableString, Tag
import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

from ml.dom.stage3a_real_dom_engine import (
    BLOCKED_CHALLENGE_RE,
    BOOK_CARD_HREF_RE,
    BOOK_INTRO_ATTR_RE,
    CHAPTER_TITLE_RE,
    CJK_RE,
    NEXT_ATTR_ID_RE,
    NEXT_CHAPTER_TEXT_RE,
    NON_NOVEL_HIJACK_RE,
    PREV_CHAPTER_TEXT_RE,
    SAME_CHAPTER_NEXT_TEXT_RE,
    SENT_PUNCT_RE,
    STAGE3A_TAG_TO_ID,
    STAGE3A_TAG_VOCAB,
    SUBPAGE_HREF_RE,
    TOC_LAST_PAGE_TEXT_RE,
    TOC_NAV_NOISE_RE,
    TOC_NEXT_PAGE_TEXT_RE,
    VIEW_ALL_TOC_HREF_RE,
    VIEW_ALL_TOC_TEXT_RE,
    WRAPPER_NOISE_LINE_RE,
    build_clean_soup,
    build_element_selector,
    evaluate_container_narrative_metrics,
    extract_book_title_from_anchor,
    extract_clean_paragraphs_from_container,
    extract_subpage_index,
    is_forward_subpage_link,
    normalize_nav_label,
    urljoin,
    urlparse,
)

# 15 Universal Node Roles (indices 0..8 preserve v1 semantics; 9..14 unlock Search, Two-Hop Detail->TOC, and Multi-Page TOC)
DOM_NODE_ROLES: Tuple[str, ...] = (
    "OTHER",                    # 0
    "CONTENT_BODY",             # 1: Main chapter story prose container
    "CHAPTER_TITLE",            # 2: Chapter heading (<h1>/<h2>)
    "SAME_CHAPTER_NEXT_PAGE",   # 3: Forward same-chapter pagination (`_1.html`, `_2.html`..`_30.html`, `/2/`, `?page=2`)
    "NEXT_CHAPTER",             # 4: Next chapter link
    "TOC_MAIN_LIST",            # 5: Main chapter catalog list (`<dl>`, `<ul>`, `<table>`, `<div>`)
    "TOC_LATEST_DECOY",         # 6: Top reversed "最新章节" decoy container
    "SEARCH_CONTROL",           # 7: Search `<form>` / keyword `<input>`
    "INLINE_AD_NOISE",          # 8: Ad/watermark block
    "SEARCH_RESULT_ITEM",       # 9: Search result single-book card/row (`div.bookbox`, `li`, `tr`, `dl`, `p.line`)
    "BOOK_TITLE_LINK",          # 10: Primary book title `<a href>` in search card or `<h1>` on detail page
    "VIEW_ALL_TOC_LINK",        # 11: Detail -> Full TOC two-hop link ("查看完整目录 / 全部章节 / all.html / catalog/")
    "TOC_NEXT_PAGE",            # 12: Multi-page TOC "下一页 / 下页" link
    "TOC_PAGE_SELECT",          # 13: Multi-page TOC `<select>` dropdown containing all TOC page `<option>`s
    "TOC_PAGER_CONTAINER",      # 14: Multi-page TOC `"尾页"` or pagination bar container
)
DOM_ROLE_TO_ID: Dict[str, int] = {r: i for i, r in enumerate(DOM_NODE_ROLES)}

# 6 Universal Page Types
DOM_PAGE_TYPES: Tuple[str, ...] = (
    "HOME_OR_PORTAL",           # 0
    "SEARCH_RESULT_LIST",       # 1
    "BOOK_DETAIL_ONLY",         # 2: Book detail page without full >=18-chapter TOC (often has VIEW_ALL_TOC_LINK)
    "BOOK_TOC_PAGE",            # 3: Full or paginated TOC page
    "CHAPTER_CONTENT",          # 4: Chapter story content page
    "ANTI_BOT_OR_ERROR",        # 5: Cloudflare/CAPTCHA/404/placeholder
)
DOM_PAGE_TO_ID: Dict[str, int] = {p: i for i, p in enumerate(DOM_PAGE_TYPES)}

# NovelDomTranscoder-v3 Expanded Constants (100% aligned with Kotlin `DomPageFeaturizer`)
ATTR_HASH_BUCKETS = 16384
TEXT_HASH_BUCKETS = 16384
NUM_TEXT_HASH_SLOTS = 8
NUM_DENSE_FEATURES = 48
MAX_DOM_NODES = 1024
DEFAULT_DOM_TEMPERATURE = 1.0

DOM_V3_NUM_LAYERS = 8
DOM_V3_D_MODEL = 384
DOM_V3_NHEAD = 8
DOM_V3_FFN_DIM = 1536

ONNX_DOM_INPUT_NAMES: Tuple[str, ...] = (
    "tag_ids",          # [B, N] int64
    "parent_tag_ids",   # [B, N] int64
    "depth_ids",        # [B, N] int64
    "attr_hash_ids",    # [B, N, 6] int64
    "text_hash_ids",    # [B, N, 8] int64  <-- v3 7th tensor: lexical + URL structural hashes!
    "dense_feats",      # [B, N, 48] float32
    "node_mask",        # [B, N] int64
)
ONNX_DOM_OUTPUT_NAMES: Tuple[str, ...] = (
    "node_role_logits",  # [B, N, 15]
    "page_type_logits",  # [B, 6]
)

_LATEST_CUE_RE = re.compile(r"(?:最新章节|最近更新|最新更新|最新.{0,8}章|lastchapter|latest|newlist|top_list)", re.I)
_TOC_CUE_RE = re.compile(r"(?:全部章节|正文卷|正文|章节目录|目录列表|list|chapterlist|catalog|mulu|dir)", re.I)
_CONTENT_ATTR_CUE_RE = re.compile(
    r"(?:content|chaptercontent|booktxt|readcontent|nr1|novelcontent|htmlcontent|textcontent|font_max|txtnav|article|txt)",
    re.I,
)
_AD_CUE_RE = re.compile(
    r"(?:banner|advert|footer|copyright|recommend|hotlist|friendlink|bshare|bdshare|记住本站|笔趣阁|手机阅读)",
    re.I,
)
_SEARCH_ATTR_CUE_RE = re.compile(r"(?:search|keyword|searchkey|q\b|wd\b|key\b|so\b|query)", re.I)
_BOOK_CARD_ATTR_CUE_RE = re.compile(
    r"(?:bookbox|bookitem|book-item|result-item|sone|novelslist|search-list|book_box|item-pic|hot_sale|grid)",
    re.I,
)
_AUTHOR_META_CUE_RE = re.compile(r"(?:作者|著\b|分类|字数|状态|连载|完本|完结|更新[:：])")
_CHAPTER_LEAF_HREF_RE = re.compile(
    r"/(?:\d+[/_-]\d+|(?!(?:book|books|wapbook|novel|info|xs|shu|shuku|xiaoshuo|biquge|txt|du|kan)\b)[a-z0-9_-]+)/\d{4,}(?:[_-]\d+)?\.s?html?$",
    re.I,
)
_TOC_PAGE_HREF_RE = re.compile(
    r"(?:index[_-]\d+|list[_-]\d+|catalog[_-]\d+|/_\d+/|/\d+_\d+/|[?&](?:page|p|pn|pg|pagenum)=\d+|/\d+/[2-9]\d?(?:\.s?html?|/?)$)",
    re.I,
)
_BOOK_DIR_PREFIXES = frozenset({
    "book", "books", "novel", "xs", "shu", "shuku", "info", "xiaoshuo",
    "wapbook", "biquge", "read", "du", "kan", "html", "txt",
})
_PLACEHOLDER_CH_RE = re.compile(r"(?:正在手打中|请稍等片刻.{0,16}刷新|内容更新后，请重新刷新)")
_START_READING_TEXT_RE = re.compile(r"^(?:开始阅读|立即阅读|点击阅读|免费试读|阅读第一章|从头阅读)$", re.I)
_DIGITS_NORM_RE = re.compile(r"[0-9]+")

NON_BODY_TAGS = frozenset({
    "a", "input", "button", "form", "nav", "header", "footer",
    "h1", "h2", "h3", "h4", "ul", "ol", "dl", "dt", "dd", "li", "tr", "table",
    "p", "span", "b", "strong", "em", "i", "font", "select", "option", "meta",
})
TOC_CONTAINER_TAGS = frozenset({"ul", "ol", "dl", "table", "div", "section", "article", "main", "body"})


def hash_token(tok: str, buckets: int = ATTR_HASH_BUCKETS) -> int:
    """Deterministic MD5 LE32 hash in `[1, buckets - 1]` (`0` reserved for empty/padding).
    Bit-for-bit identical to Kotlin `DomPageFeaturizer.hashToken`.
    """
    if not tok:
        return 0
    h = hashlib.md5(tok.lower().encode("utf-8")).digest()
    return 1 + (int.from_bytes(h[:4], "little") % (buckets - 1))


_hash_token = hash_token


def _extract_pure_path(u_str: str) -> str:
    if not u_str:
        return ""
    s = u_str.strip().split("#", 1)[0].split("?", 1)[0]
    pos_scheme = s.find("://")
    if pos_scheme >= 0:
        slash_idx = s.find("/", pos_scheme + 3)
        return s[slash_idx:] if slash_idx >= 0 else "/"
    if s.startswith("//"):
        slash_idx = s.find("/", 2)
        return s[slash_idx:] if slash_idx >= 0 else "/"
    return s


def split_url_path_and_query(page_url: str, raw_u: str) -> Tuple[str, str]:
    """Pure-string URL path & query extractor (zero `java.net.URI` vs `urllib.parse` divergence)."""
    u_no_frag = raw_u.strip().split("#", 1)[0]
    if "?" in u_no_frag:
        u_part, q_str = u_no_frag.split("?", 1)
    else:
        u_part, q_str = u_no_frag, ""

    if "://" in u_part or u_part.startswith("//") or u_part.startswith("/"):
        path = _extract_pure_path(u_part)
    else:
        base_p = _extract_pure_path(page_url)
        last_slash = base_p.rfind("/")
        if last_slash >= 0:
            base_dir = base_p[: last_slash + 1]
            path = (base_dir + u_part) if u_part else base_p
        else:
            path = "/" + u_part
    return path, q_str


def _norm_url_seg(seg: str) -> str:
    return _DIGITS_NORM_RE.sub("#num#", seg.strip().lower())[:24]


def tokenize_element_text_and_url(el: Tag, page_url: str = "") -> List[int]:
    """Extract 8 deterministic lexical + URL structural hash slots (`TEXT_HASH_BUCKETS = 16384`),
    100% bit-for-bit identical with Kotlin `DomPageFeaturizer.tokenizeElementTextAndUrl`:
      - Slots 0..3: Leading 24 non-whitespace BMP visible characters -> 4 head/tail 2-gram tokens.
      - Slots 4..7: Element `href`/`action`/`meta[content]` or first descendant `<a href>` ->
        `u0:{seg0}`, `u1:{seg1}`, `ul:{dir|file}:{seg_last}`, `uq:{qkey0}`.
    """
    out = [0, 0, 0, 0, 0, 0, 0, 0]

    # Slots 0..3: Leading 24 non-whitespace BMP chars
    raw_txt = el.get_text(" ", strip=True)
    buf_chars: List[str] = []
    for ch in raw_txt:
        cp = ord(ch)
        if not ch.isspace() and cp <= 0xFFFF and not (0xD800 <= cp <= 0xDFFF):
            buf_chars.append(ch)
            if len(buf_chars) == 24:
                break
    txt_clean = "".join(buf_chars)
    L = len(txt_clean)
    if L >= 1:
        out[0] = hash_token("t0:" + txt_clean[0 : min(2, L)], TEXT_HASH_BUCKETS)
    if L >= 4:
        out[1] = hash_token("t1:" + txt_clean[2:4], TEXT_HASH_BUCKETS)
    if L >= 6:
        out[2] = hash_token("t2:" + txt_clean[L - 4 : L - 2], TEXT_HASH_BUCKETS)
    if L >= 3:
        out[3] = hash_token("t3:" + txt_clean[L - 2 : L], TEXT_HASH_BUCKETS)

    # Slots 4..7: Own href/action/meta-url or first descendant `<a href>`
    tname = (el.name or "").lower()
    own_u = str(el.attrs.get("href") or el.attrs.get("action") or "").strip()
    if not own_u and tname == "meta":
        c_val = str(el.attrs.get("content") or "").strip()
        if c_val.lower().startswith(("http://", "https://", "/")):
            own_u = c_val
    if not own_u and tname != "a":
        for a_sub in el.find_all("a", href=True):
            h_sub = str(a_sub.attrs.get("href") or "").strip()
            if h_sub:
                own_u = h_sub
                break

    low_u = own_u.lower()
    if own_u and not low_u.startswith(("javascript:", "mailto:", "tel:", "data:", "#")):
        path, q_str = split_url_path_and_query(page_url, own_u)
        segs = [s for s in path.split("/") if s and s != "." and s != ".."]
        if len(segs) >= 1:
            out[4] = hash_token("u0:" + _norm_url_seg(segs[0]), TEXT_HASH_BUCKETS)
        if len(segs) >= 2:
            out[5] = hash_token("u1:" + _norm_url_seg(segs[1]), TEXT_HASH_BUCKETS)
        if len(segs) >= 1:
            kind = "dir" if path.endswith("/") else "file"
            out[6] = hash_token(f"ul:{kind}:{_norm_url_seg(segs[-1])}", TEXT_HASH_BUCKETS)
        if q_str:
            for part in q_str.split("&"):
                k = part.split("=", 1)[0].strip().lower()
                if k:
                    out[7] = hash_token("uq:" + _norm_url_seg(k)[:16], TEXT_HASH_BUCKETS)
                    break

    return out


def _tokenize_element_attrs(el: Tag) -> List[int]:
    tokens: List[str] = []
    for k in ("id", "name", "type", "method", "property", "rel"):
        raw_v = el.attrs.get(k)
        v = (" ".join(raw_v) if isinstance(raw_v, list) else str(raw_v or "")).strip().lower()
        if v:
            for part in re.split(r"[^a-z0-9]+", v):
                if part:
                    tokens.append(f"{k}:{re.sub(r'[0-9]+', '#', part)[:20]}")
    raw_cls = el.attrs.get("class") or []
    cls_list = raw_cls if isinstance(raw_cls, list) else str(raw_cls).split()
    for c in cls_list[:4]:
        c_clean = re.sub(r"[0-9]+", "#", str(c).strip().lower())
        if c_clean:
            tokens.append(f"c:{c_clean[:20]}")
    href = str(el.attrs.get("href") or el.attrs.get("action") or el.attrs.get("content") or "").strip().lower()
    el_txt = normalize_nav_label(el.get_text(" ", strip=True))
    if href and not href.startswith("javascript"):
        if SUBPAGE_HREF_RE.search(href) and not PREV_CHAPTER_TEXT_RE.match(el_txt) and "上一" not in el_txt:
            tokens.append("href:subpage_2")
        if VIEW_ALL_TOC_HREF_RE.search(href):
            tokens.append("href:all_toc")
        path = _extract_pure_path(href)
        for seg in [s for s in path.split("/") if s][:3]:
            tokens.append(f"h:{re.sub(r'[0-9]+', '#', seg)[:16]}")

    hashed = [hash_token(t, ATTR_HASH_BUCKETS) for t in tokens[:6]]
    while len(hashed) < 6:
        hashed.append(0)
    return hashed[:6]


def has_author_meta_early(txt: str, attr_blob: str) -> bool:
    return bool(_AUTHOR_META_CUE_RE.search(txt[:220]) or "author" in attr_blob.lower())


def _direct_text_len(el: Tag) -> Tuple[int, int, int]:
    brs = len(el.find_all("br"))
    txt = el.get_text(" ", strip=True)
    cjk = len(CJK_RE.findall(txt))
    punct = len(SENT_PUNCT_RE.findall(txt))
    return cjk, punct, brs


@dataclass
class ExtractedDomPageFeatures:
    elements: List[Tag]
    selectors: List[str]
    tag_ids: np.ndarray         # [N] int64
    parent_tag_ids: np.ndarray  # [N] int64
    depth_ids: np.ndarray       # [N] int64
    attr_hash_ids: np.ndarray   # [N, 6] int64
    text_hash_ids: np.ndarray   # [N, 8] int64
    dense_feats: np.ndarray     # [N, 48] float32


@dataclass
class ScoredDomCandidatePy:
    selector: str
    probability: float
    quality_score: int
    preview_info: str = ""

    def to_dict(self) -> Dict[str, Any]:
        return {
            "selector": self.selector,
            "probability": round(float(self.probability), 4),
            "quality_score": int(self.quality_score),
            "preview_info": self.preview_info,
        }


INTERESTING_TAGS = frozenset({
    "div", "section", "article", "main", "p", "ul", "ol", "dl", "table", "tr", "td",
    "li", "dd", "dt", "h1", "h2", "h3", "h4", "a", "form", "input", "button",
    "select", "meta", "nav", "header", "footer", "body",
})


def _element_sibling_signature(el: Tag) -> str:
    tname = (el.name or "other").lower()
    raw_cls = el.attrs.get("class") or []
    cls0 = (raw_cls[0] if isinstance(raw_cls, list) and raw_cls else (str(raw_cls).split()[0] if str(raw_cls).strip() else ""))
    cls0_norm = re.sub(r"\d+", "#", str(cls0).lower())[:16]
    return f"{tname}.{cls0_norm}"


def featurize_real_html_page(
    html_doc: str,
    page_url: str = "",
    max_nodes: int = MAX_DOM_NODES,
) -> Tuple[BeautifulSoup, ExtractedDomPageFeatures]:
    """Extract top `max_nodes` (1024) candidate DOM elements, 6 attr hashes, 8 text/URL hashes, and 48 dense features."""
    soup = build_clean_soup(html_doc)
    raw_body = soup.body
    if raw_body is not None and len(raw_body.find_all(True)) >= 5:
        body = raw_body
        direct_bare_toc_items = sum(
            1 for ch in raw_body.children
            if isinstance(ch, Tag) and (ch.name or "").lower() in ("li", "dd", "a")
        )
        body_tags = ([raw_body] if direct_bare_toc_items >= 8 else []) + list(body.find_all(True))
    else:
        body = soup
        head_els = (
            set(soup.head.find_all(True)) | {soup.head}
            if soup.head is not None
            else set()
        )
        body_tags = [
            el for el in soup.find_all(True)
            if el not in head_els and (el.name or "").lower() not in ("html", "head", "body")
        ]

    raw_candidates: List[Tuple[float, int, Tag, int]] = []
    head_metas = [
        m for m in (soup.head.find_all("meta") if soup.head is not None else [])
        if isinstance(m, Tag) and (
            str(m.attrs.get("property") or "").lower().startswith("og:novel:")
            or str(m.attrs.get("name") or "").lower() == "client"
        )
    ]
    all_tags = head_metas + body_tags
    total_dom = max(1, len(all_tags))

    for dom_order, el in enumerate(all_tags):
        if not isinstance(el, Tag) or el.attrs is None:
            continue
        tname = (el.name or "other").lower()
        if tname not in INTERESTING_TAGS:
            continue

        depth = 0
        p = el.parent
        while isinstance(p, Tag) and depth < 31:
            depth += 1
            p = p.parent

        txt = el.get_text(" ", strip=True)
        norm_txt = normalize_nav_label(txt)
        t_len = len(txt)

        priority = 0.0
        if tname == "meta":
            prop = str(el.attrs.get("property") or el.attrs.get("name") or "").lower()
            if prop.startswith("og:novel:") or prop == "client":
                priority = 98.0
            else:
                continue
        elif tname == "select":
            opt_cnt = len(el.find_all("option"))
            if opt_cnt >= 2:
                priority = 94.0
            else:
                continue
        elif tname in ("form", "input", "button", "h1", "h2"):
            priority = 90.0
        elif tname in ("ul", "ol", "dl", "table"):
            a_cnt = len(el.find_all("a", href=True))
            if a_cnt >= 2:
                priority = 72.0 + min(28.0, float(a_cnt) * 0.2)
            else:
                continue
        elif tname == "a":
            href = str(el.attrs.get("href") or "").strip()
            if not href or href.lower().startswith("javascript:") or href.startswith("#"):
                continue
            attr_id_cls = " ".join([
                str(el.attrs.get("id") or ""),
                " ".join(el.attrs.get("class") or []) if isinstance(el.attrs.get("class"), list) else str(el.attrs.get("class") or ""),
                " ".join(el.attrs.get("rel") or []) if isinstance(el.attrs.get("rel"), list) else str(el.attrs.get("rel") or ""),
            ])
            if (
                SAME_CHAPTER_NEXT_TEXT_RE.match(norm_txt)
                or NEXT_CHAPTER_TEXT_RE.match(norm_txt)
                or PREV_CHAPTER_TEXT_RE.match(norm_txt)
                or VIEW_ALL_TOC_TEXT_RE.search(norm_txt)
                or TOC_NEXT_PAGE_TEXT_RE.match(norm_txt)
                or TOC_LAST_PAGE_TEXT_RE.match(norm_txt)
                or SUBPAGE_HREF_RE.search(href)
                or VIEW_ALL_TOC_HREF_RE.search(href)
                or NEXT_ATTR_ID_RE.search(attr_id_cls)
                or "下一" in norm_txt
                or "目录" in norm_txt
                or "全部章" in norm_txt
            ):
                priority = 96.0
            elif (
                (1 <= t_len <= 40 or (t_len <= 220 and (el.find(["h1", "h2", "h3", "h4", "strong", "b"]) is not None or BOOK_CARD_HREF_RE.search(href))))
                and not CHAPTER_TITLE_RE.search(extract_book_title_from_anchor(el) or txt)
                and not TOC_NAV_NOISE_RE.match(norm_txt)
                and not _CHAPTER_LEAF_HREF_RE.search(href)
            ):
                in_card_ctx = False
                anc = el.parent
                for _ in range(3):
                    if not isinstance(anc, Tag):
                        break
                    if (anc.name or "").lower() in ("li", "tr", "dd", "dl", "td", "h1", "h2", "h3", "h4", "p", "div", "span", "article", "section"):
                        a_sib = len(anc.find_all("a", href=True))
                        if 1 <= a_sib <= 10:
                            in_card_ctx = True
                            break
                    anc = anc.parent
                if BOOK_CARD_HREF_RE.search(href) or in_card_ctx:
                    priority = 66.0 if BOOK_CARD_HREF_RE.search(href) else 54.0
                else:
                    continue
            elif CHAPTER_TITLE_RE.search(txt):
                priority = 24.0
            else:
                continue
        elif tname == "td":
            if t_len >= 120 and len(CJK_RE.findall(txt)) >= 90:
                priority = 48.0
            else:
                continue
        elif tname in ("li", "tr", "dd"):
            if t_len < 4 or t_len > 420:
                continue
            a_in = el.find_all("a", href=True)
            if not (1 <= len(a_in) <= 8):
                continue
            has_ch_only = len(a_in) == 1 and bool(CHAPTER_TITLE_RE.search(a_in[0].get_text(" ", strip=True))) and t_len < 45
            if has_ch_only:
                continue
            if tname == "tr" and el.find("th") is not None:
                continue
            priority = 56.0
        elif tname in ("dt", "h3", "h4"):
            if 2 <= t_len <= 80:
                priority = 46.0
            else:
                continue
        elif tname == "body":
            priority = 88.0
        elif tname in ("div", "section", "article", "main"):
            a_all_div = el.find_all("a", href=True)
            a_cnt_div = len(a_all_div)
            if t_len < 16 and not el.find(["form", "input", "select"]):
                if t_len >= 2 and 1 <= a_cnt_div <= 6 and any(BOOK_CARD_HREF_RE.search(str(a.attrs.get("href") or "")) for a in a_all_div):
                    priority = 56.0
                    raw_candidates.append((priority, dom_order, el, depth))
                continue
            direct_str_cjk = sum(len(CJK_RE.findall(str(ch))) for ch in el.children if isinstance(ch, NavigableString))
            direct_p_children = sum(1 for ch in el.children if isinstance(ch, Tag) and ch.name in ("p", "dd", "li"))
            br_cnt = len(el.find_all("br"))
            attr_b = f"{el.attrs.get('id', '')} {' '.join(el.attrs.get('class', [])) if isinstance(el.attrs.get('class'), list) else el.attrs.get('class', '')}"
            card_bonus = 18.0 if _BOOK_CARD_ATTR_CUE_RE.search(str(attr_b)) else 0.0
            base_div_prio = 40.0 + card_bonus + min(52.0, (direct_str_cjk + direct_p_children * 40 + br_cnt * 15) / 30.0)
            toc_div_prio = (72.0 + min(24.0, float(a_cnt_div) * 0.05)) if a_cnt_div >= 15 else 0.0
            priority = max(base_div_prio, toc_div_prio)
        elif tname == "p":
            if t_len < 10:
                continue
            a_in = el.find_all("a", href=True)
            if 1 <= len(a_in) <= 4 and t_len <= 160 and any(BOOK_CARD_HREF_RE.search(str(a.attrs.get("href") or "")) for a in a_in):
                priority = 58.0
            elif t_len >= 15:
                priority = 15.0 + min(15.0, t_len / 40.0)
            else:
                continue
        else:
            priority = 10.0

        raw_candidates.append((priority, dom_order, el, depth))

    if len(raw_candidates) > max_nodes:
        raw_candidates.sort(key=lambda x: (-x[0], x[1]))
        raw_candidates = raw_candidates[:max_nodes]
    raw_candidates.sort(key=lambda x: x[1])

    n = len(raw_candidates)
    if n == 0:
        return soup, ExtractedDomPageFeatures(
            elements=[],
            selectors=[],
            tag_ids=np.zeros((0,), dtype=np.int64),
            parent_tag_ids=np.zeros((0,), dtype=np.int64),
            depth_ids=np.zeros((0,), dtype=np.int64),
            attr_hash_ids=np.zeros((0, 6), dtype=np.int64),
            text_hash_ids=np.zeros((0, NUM_TEXT_HASH_SLOTS), dtype=np.int64),
            dense_feats=np.zeros((0, NUM_DENSE_FEATURES), dtype=np.float32),
        )

    body_full_txt = body.get_text(" ", strip=True)
    page_total_cjk = max(1, len(CJK_RE.findall(body_full_txt)))
    page_is_antibot = 1.0 if (len(body_full_txt) < 900 and BLOCKED_CHALLENGE_RE.search(body_full_txt)) else 0.0

    parent_sig_counts: Dict[Tuple[int, str], int] = Counter()
    for _, _, el, _ in raw_candidates:
        par_id = id(el.parent) if isinstance(el.parent, Tag) else 0
        parent_sig_counts[(par_id, _element_sibling_signature(el))] += 1

    elements: List[Tag] = []
    selectors: List[str] = []
    tag_ids = np.zeros((n,), dtype=np.int64)
    parent_tag_ids = np.zeros((n,), dtype=np.int64)
    depth_ids = np.zeros((n,), dtype=np.int64)
    attr_hash_ids = np.zeros((n, 6), dtype=np.int64)
    text_hash_ids = np.zeros((n, NUM_TEXT_HASH_SLOTS), dtype=np.int64)
    dense = np.zeros((n, NUM_DENSE_FEATURES), dtype=np.float32)

    for idx, (_, dom_ord, el, depth) in enumerate(raw_candidates):
        elements.append(el)
        sel = build_element_selector(el)
        selectors.append(sel)

        tname = (el.name or "other").lower()
        p_tname = (el.parent.name.lower() if isinstance(el.parent, Tag) and el.parent.name else "other")
        tag_ids[idx] = STAGE3A_TAG_TO_ID.get(tname, 0)
        parent_tag_ids[idx] = STAGE3A_TAG_TO_ID.get(p_tname, 0)
        depth_ids[idx] = min(31, depth)
        attr_hash_ids[idx] = np.asarray(_tokenize_element_attrs(el), dtype=np.int64)
        text_hash_ids[idx] = np.asarray(tokenize_element_text_and_url(el, page_url), dtype=np.int64)

        txt = el.get_text(" ", strip=True)
        norm_txt = normalize_nav_label(txt)
        cjk_cnt, punct_cnt, br_cnt = _direct_text_len(el)
        direct_cjk = sum(len(CJK_RE.findall(str(c))) for c in el.children if isinstance(c, NavigableString))
        p_children = sum(1 for c in el.children if isinstance(c, Tag) and c.name == "p")
        li_dd_children = sum(1 for c in el.children if isinstance(c, Tag) and c.name in ("li", "dd", "tr"))

        links = el.find_all("a", href=True)
        a_cnt = len(links)
        link_txt_cjk = sum(len(CJK_RE.findall(a.get_text(" ", strip=True))) for a in links[:120])
        ch_link_cnt = 0
        ch_nums: List[int] = []
        for a in links[:80]:
            at = a.get_text(" ", strip=True)
            if CHAPTER_TITLE_RE.search(at):
                ch_link_cnt += 1
                m_num = re.search(r"(\d+)", at)
                if m_num:
                    ch_nums.append(int(m_num.group(1)))

        asc_pairs = sum(1 for x, y in zip(ch_nums, ch_nums[1:]) if y > x)
        desc_pairs = sum(1 for x, y in zip(ch_nums, ch_nums[1:]) if y < x)
        tot_pairs = max(1, asc_pairs + desc_pairs)
        asc_ratio = float(asc_pairs) / float(tot_pairs) if ch_nums else 0.0
        desc_ratio = float(desc_pairs) / float(tot_pairs) if ch_nums else 0.0

        raw_cls = el.attrs.get("class") or []
        cls_str = " ".join(raw_cls) if isinstance(raw_cls, list) else str(raw_cls)
        raw_rel = el.attrs.get("rel") or []
        rel_str = " ".join(raw_rel) if isinstance(raw_rel, list) else str(raw_rel)
        prop_str = str(el.attrs.get("property") or "")
        attr_blob = " ".join([
            str(el.attrs.get("id") or ""),
            cls_str,
            str(el.attrs.get("name") or ""),
            str(el.attrs.get("action") or ""),
            prop_str,
            rel_str,
            p_tname,
        ])
        href_str = str(el.attrs.get("href") or "")
        full_href = urljoin(page_url, href_str) if (page_url and href_str) else href_str

        is_prev_txt = bool(PREV_CHAPTER_TEXT_RE.match(norm_txt) or "上一" in norm_txt)
        same_stem_subpage = 1.0 if (tname == "a" and is_forward_subpage_link(page_url, full_href, norm_txt)) else 0.0
        forward_subpage_href = (
            1.0
            if (
                tname == "a"
                and not is_prev_txt
                and SUBPAGE_HREF_RE.search(href_str or full_href)
                and (not page_url or is_forward_subpage_link(page_url, full_href, norm_txt))
            )
            else 0.0
        )

        non_link_cjk = max(0, cjk_cnt - link_txt_cjk)
        link_density = float(link_txt_cjk) / float(max(1, cjk_cnt))
        punct_density = float(punct_cnt) / float(max(1, cjk_cnt))

        prev_hdr_txt = ""
        prev_sib = el.find_previous_sibling(["h1", "h2", "h3", "h4", "div", "dt", "p"])
        if isinstance(prev_sib, Tag):
            prev_hdr_txt = prev_sib.get_text(" ", strip=True)[:40]

        direct_text_purity = float(direct_cjk) / float(max(1, cjk_cnt))
        is_view_all_toc = (
            1.0
            if (
                tname == "a"
                and len(txt) <= 32
                and (
                    VIEW_ALL_TOC_TEXT_RE.search(norm_txt) is not None
                    or (VIEW_ALL_TOC_HREF_RE.search(full_href) is not None and ("目录" in norm_txt or "章节" in norm_txt or "全部" in norm_txt or "更多" in norm_txt or "展开" in norm_txt))
                )
            )
            else 0.0
        )
        is_toc_next_link = (
            1.0
            if (
                tname == "a"
                and not is_prev_txt
                and same_stem_subpage < 0.5
                and (TOC_NEXT_PAGE_TEXT_RE.match(norm_txt) or NEXT_ATTR_ID_RE.search(attr_blob))
                and bool(_TOC_PAGE_HREF_RE.search(full_href))
            )
            else 0.0
        )
        opt_tags = el.find_all("option") if tname == "select" else []
        opt_cnt = len(opt_tags)
        is_toc_select = 1.0 if (tname == "select" and opt_cnt >= 2) else 0.0
        is_last_page_link = 1.0 if (tname == "a" and TOC_LAST_PAGE_TEXT_RE.match(norm_txt)) else 0.0
        is_next_attr = 1.0 if (tname == "a" and NEXT_ATTR_ID_RE.search(attr_blob)) else 0.0

        has_th = (tname == "tr" and el.find("th") is not None)
        has_book_href_inside = any(
            BOOK_CARD_HREF_RE.search(str(a.attrs.get("href") or "")) and not _CHAPTER_LEAF_HREF_RE.search(str(a.attrs.get("href") or ""))
            for a in links[:8]
        )
        has_non_nav_link_inside = any(
            1 <= len(a.get_text(" ", strip=True)) <= 40
            and not CHAPTER_TITLE_RE.search(a.get_text(" ", strip=True))
            and not TOC_NAV_NOISE_RE.match(normalize_nav_label(a.get_text(" ", strip=True)))
            and not _CHAPTER_LEAF_HREF_RE.search(str(a.attrs.get("href") or ""))
            for a in links[:8]
        )
        is_book_card = (
            1.0
            if (
                tname in ("div", "li", "tr", "dl", "dd", "p", "article", "section")
                and not has_th
                and 1 <= a_cnt <= 8
                and 2 <= cjk_cnt <= 360
                and (has_book_href_inside or _BOOK_CARD_ATTR_CUE_RE.search(attr_blob) or (has_non_nav_link_inside and has_author_meta_early(txt, attr_blob)))
            )
            else 0.0
        )
        a_book_title = extract_book_title_from_anchor(el) if tname == "a" else ""
        is_book_link_a = (
            1.0
            if (
                tname == "a"
                and 1 <= len(a_book_title) <= 40
                and len(txt) <= 220
                and not CHAPTER_TITLE_RE.search(a_book_title)
                and not TOC_NAV_NOISE_RE.match(normalize_nav_label(a_book_title))
                and not bool(_CHAPTER_LEAF_HREF_RE.search(href_str or full_href))
                and (bool(BOOK_CARD_HREF_RE.search(href_str or full_href)) or p_tname in ("h1", "h2", "h3", "h4", "dt", "td", "li", "dd", "p", "span", "div", "strong", "b", "article"))
            )
            else 0.0
        )
        has_author_meta = 1.0 if (_AUTHOR_META_CUE_RE.search(txt[:220]) or "author" in attr_blob.lower()) else 0.0
        is_og_meta = 1.0 if (tname == "meta" and prop_str.lower().startswith("og:novel:")) else 0.0
        full_rev_toc = 1.0 if (ch_link_cnt >= 15 and desc_ratio >= 0.78) else 0.0

        dual_hdr = 0.0
        if tname in ("dl", "ul", "ol", "div") and ch_link_cnt >= 12:
            child_hdrs = [
                c.get_text(" ", strip=True)[:40]
                for c in el.children
                if isinstance(c, Tag) and (
                    (c.name or "").lower() in ("dt", "h1", "h2", "h3", "h4")
                    or ((c.name or "").lower() in ("li", "div") and not c.find("a", href=True))
                )
            ]
            if any(_LATEST_CUE_RE.search(h) for h in child_hdrs) and len(child_hdrs) >= 2:
                dual_hdr = 1.0

        par_id = id(el.parent) if isinstance(el.parent, Tag) else 0
        sib_repeats = parent_sig_counts.get((par_id, _element_sibling_signature(el)), 1)
        is_placeholder_or_bot = 1.0 if (page_is_antibot > 0.5 or _PLACEHOLDER_CH_RE.search(txt[:200])) else 0.0

        dense[idx] = np.array([
            float(dom_ord) / float(total_dom),                          # 0: normalized vertical page position
            float(depth) / 20.0,                                        # 1: normalized depth
            math.log1p(len(txt)) / 10.0,                                # 2: log total text length
            math.log1p(cjk_cnt) / 10.0,                                 # 3: log CJK count
            math.log1p(non_link_cjk) / 10.0,                            # 4: log non-link CJK story chars
            float(cjk_cnt) / float(page_total_cjk),                     # 5: share of whole-page CJK
            math.log1p(direct_cjk) / 9.0,                               # 6: log direct NavigableString CJK
            math.log1p(p_children) / 5.0,                               # 7: log direct `<p>` children
            math.log1p(br_cnt) / 5.0,                                   # 8: log `<br>` count
            math.log1p(li_dd_children) / 6.0,                           # 9: log `<li>/<dd>/<tr>` children
            math.log1p(a_cnt) / 6.0,                                    # 10: log `<a>` count
            math.log1p(ch_link_cnt) / 6.0,                              # 11: log chapter-like link count
            min(1.0, link_density),                                     # 12: link density
            min(1.0, punct_density * 5.0),                              # 13: sentence punctuation density
            asc_ratio,                                                  # 14: ascending chapter number ratio
            desc_ratio,                                                 # 15: descending chapter number ratio
            1.0 if (3 <= ch_link_cnt <= 16 and float(dom_ord) / total_dom < 0.45) else 0.0,  # 16: top short-list decoy indicator
            1.0 if ch_link_cnt >= 18 else 0.0,                          # 17: full TOC indicator
            1.0 if _CONTENT_ATTR_CUE_RE.search(attr_blob) else 0.0,     # 18: content id/class lexical cue
            1.0 if (_LATEST_CUE_RE.search(attr_blob) or _LATEST_CUE_RE.search(prev_hdr_txt)) else 0.0,  # 19: latest decoy cue
            1.0 if (_TOC_CUE_RE.search(attr_blob) or _TOC_CUE_RE.search(prev_hdr_txt)) else 0.0,        # 20: main TOC cue
            1.0 if (_AD_CUE_RE.search(attr_blob) or _AD_CUE_RE.search(txt[:80])) else 0.0,              # 21: ad/noise cue
            1.0 if _SEARCH_ATTR_CUE_RE.search(attr_blob) else 0.0,      # 22: search form/input cue
            1.0 if (tname in ("h1", "h2", "h3") and CHAPTER_TITLE_RE.search(txt)) else 0.0,             # 23: chapter heading cue
            1.0 if (tname == "a" and SAME_CHAPTER_NEXT_TEXT_RE.match(norm_txt)) else 0.0,               # 24: normalized "下一页" anchor text
            1.0 if (tname == "a" and NEXT_CHAPTER_TEXT_RE.match(norm_txt)) else 0.0,                    # 25: normalized "下一章" anchor text
            forward_subpage_href,                                       # 26: forward `_1/_2..` / `/2/` href pattern
            same_stem_subpage,                                          # 27: exact same-chapter forward subpage match
            1.0 if (tname == "form" or el.find("input") is not None) else 0.0,                          # 28: has input control
            1.0 if (tname == "input" and str(el.attrs.get("type") or "text").lower() in ("text", "search", "")) else 0.0,  # 29: text input
            float(len(el.find_all(["div", "section", "ul", "table"]))) / 50.0,                          # 30: wrapper bloat score
            1.0 if (non_link_cjk >= 120 and link_density < 0.15 and punct_cnt >= 4) else 0.0,           # 31: clean prose block flag
            direct_text_purity,                                         # 32: `@textNodes` direct text purity
            is_view_all_toc,                                            # 33: Detail -> Full TOC two-hop link cue
            is_toc_next_link,                                           # 34: Multi-page TOC "下一页" cue
            is_toc_select,                                              # 35: Multi-page TOC `<select>` dropdown cue
            math.log1p(opt_cnt) / 5.0,                                  # 36: `<select>` option count log
            is_last_page_link,                                          # 37: TOC "尾页/末页" link cue
            is_next_attr,                                               # 38: `#pb_next/#pt_next/[rel=next]` attribute cue
            is_book_card,                                               # 39: Search result book card candidate cue
            is_book_link_a,                                             # 40: Search result / detail book title anchor cue
            has_author_meta,                                            # 41: Author / category / status metadata cue
            1.0 if has_th else 0.0,                                     # 42: Table header `<th>` row flag (`tr!0` exclusion)
            is_og_meta,                                                 # 43: `<meta property="og:novel:*">` cue
            full_rev_toc,                                               # 44: Full reverse-order TOC indicator
            dual_hdr,                                                   # 45: Shared container `<dt>/<h1>` dual header indicator
            math.log1p(sib_repeats) / 4.0,                              # 46: Repeating sibling card count log
            is_placeholder_or_bot,                                      # 47: Anti-bot challenge / placeholder chapter cue
        ], dtype=np.float32)

    return soup, ExtractedDomPageFeatures(
        elements=elements,
        selectors=selectors,
        tag_ids=tag_ids,
        parent_tag_ids=parent_tag_ids,
        depth_ids=depth_ids,
        attr_hash_ids=attr_hash_ids,
        text_hash_ids=text_hash_ids,
        dense_feats=dense,
    )


class DomTransformerLayer(nn.Module):
    """ONNX-dynamic-length-safe Pre-Norm Transformer Layer (uses `-1` reshape, zero baked seq_len)."""

    def __init__(self, d_model: int, nhead: int, ffn_dim: int, dropout: float = 0.1) -> None:
        super().__init__()
        assert d_model % nhead == 0
        self.d_model = d_model
        self.nhead = nhead
        self.head_dim = d_model // nhead
        self.scale = float(self.head_dim) ** -0.5

        self.norm1 = nn.LayerNorm(d_model)
        self.qkv_proj = nn.Linear(d_model, 3 * d_model)
        self.out_proj = nn.Linear(d_model, d_model)
        self.attn_drop = nn.Dropout(dropout)
        self.resid_drop1 = nn.Dropout(dropout)

        self.norm2 = nn.LayerNorm(d_model)
        self.fc1 = nn.Linear(d_model, ffn_dim)
        self.fc2 = nn.Linear(ffn_dim, d_model)
        self.ffn_drop = nn.Dropout(dropout)
        self.resid_drop2 = nn.Dropout(dropout)

    def forward(self, x: torch.Tensor, attn_bias: torch.Tensor) -> torch.Tensor:
        bsz = x.shape[0]
        u = self.norm1(x)
        qkv = self.qkv_proj(u).reshape(bsz, -1, 3, self.nhead, self.head_dim)
        q = qkv[:, :, 0, :, :].permute(0, 2, 1, 3)  # [B, H, N, D]
        k = qkv[:, :, 1, :, :].permute(0, 2, 3, 1)  # [B, H, D, N]
        v = qkv[:, :, 2, :, :].permute(0, 2, 1, 3)  # [B, H, N, D]

        scores = torch.matmul(q, k) * self.scale + attn_bias
        probs = self.attn_drop(torch.softmax(scores, dim=-1))
        ctx = torch.matmul(probs, v).permute(0, 2, 1, 3).reshape(bsz, -1, self.d_model)
        x = x + self.resid_drop1(self.out_proj(ctx))

        v2 = self.fc2(self.ffn_drop(F.gelu(self.fc1(self.norm2(x)))))
        return x + self.resid_drop2(v2)


class NovelDomTranscoderNet(nn.Module):
    """8-Layer Universal Relational DOM-Node Transformer (`d_model=384, nhead=8, ffn=1536`, ~15 MiB INT8 ONNX)."""

    def __init__(
        self,
        num_tags: int = len(STAGE3A_TAG_VOCAB) + 2,
        max_depth: int = 32,
        attr_buckets: int = ATTR_HASH_BUCKETS,
        text_buckets: int = TEXT_HASH_BUCKETS,
        dense_dim: int = NUM_DENSE_FEATURES,
        d_model: int = DOM_V3_D_MODEL,
        nhead: int = DOM_V3_NHEAD,
        num_layers: int = DOM_V3_NUM_LAYERS,
        ffn_dim: int = DOM_V3_FFN_DIM,
        num_roles: int = len(DOM_NODE_ROLES),
        num_page_types: int = len(DOM_PAGE_TYPES),
        dropout: float = 0.1,
    ) -> None:
        super().__init__()
        self.d_model = d_model
        self.num_layers = num_layers
        self.nhead = nhead
        self.ffn_dim = ffn_dim

        self.tag_emb = nn.Embedding(num_tags, 32)
        self.parent_tag_emb = nn.Embedding(num_tags, 16)
        self.depth_emb = nn.Embedding(max_depth, 16)
        self.attr_emb = nn.Embedding(attr_buckets, 48, padding_idx=0)
        self.text_emb = nn.Embedding(text_buckets, 48, padding_idx=0)
        self.dense_proj = nn.Sequential(
            nn.Linear(dense_dim, 144),
            nn.GELU(),
            nn.LayerNorm(144),
        )
        # 32 (tag) + 16 (parent_tag) + 16 (depth) + 48 (attr) + 48 (lexical text) + 48 (URL path/query) + 144 (dense) = 352
        self.in_proj = nn.Sequential(
            nn.Linear(32 + 16 + 16 + 48 + 96 + 144, d_model),
            nn.LayerNorm(d_model),
        )
        self.pos_emb = nn.Embedding(MAX_DOM_NODES + 4, d_model)

        self.layers = nn.ModuleList([
            DomTransformerLayer(d_model=d_model, nhead=nhead, ffn_dim=ffn_dim, dropout=dropout)
            for _ in range(num_layers)
        ])
        self.out_norm = nn.LayerNorm(d_model)
        self.node_role_head = nn.Sequential(
            nn.Linear(d_model, d_model),
            nn.GELU(),
            nn.Linear(d_model, num_roles),
        )
        self.page_type_head = nn.Sequential(
            nn.Linear(d_model * 2, d_model),
            nn.GELU(),
            nn.Linear(d_model, num_page_types),
        )

    def forward(
        self,
        tag_ids: torch.Tensor,
        parent_tag_ids: torch.Tensor,
        depth_ids: torch.Tensor,
        attr_hash_ids: torch.Tensor,
        text_hash_ids: torch.Tensor,
        dense_feats: torch.Tensor,
        node_mask: torch.Tensor,
    ) -> Tuple[torch.Tensor, torch.Tensor]:
        n_nodes = tag_ids.shape[1]
        t_e = self.tag_emb(tag_ids.clamp(0, self.tag_emb.num_embeddings - 1))
        pt_e = self.parent_tag_emb(parent_tag_ids.clamp(0, self.parent_tag_emb.num_embeddings - 1))
        d_e = self.depth_emb(depth_ids.clamp(0, self.depth_emb.num_embeddings - 1))
        a_e = self.attr_emb(attr_hash_ids.clamp(0, self.attr_emb.num_embeddings - 1)).mean(dim=2)

        tx_all = self.text_emb(text_hash_ids.clamp(0, self.text_emb.num_embeddings - 1))
        tx_lex = tx_all[:, :, :4, :].mean(dim=2)
        tx_url = tx_all[:, :, 4:, :].mean(dim=2)
        dn_e = self.dense_proj(dense_feats)

        pos_idx = torch.arange(n_nodes, device=tag_ids.device)[None, :].clamp(max=MAX_DOM_NODES)
        h = self.in_proj(torch.cat([t_e, pt_e, d_e, a_e, tx_lex, tx_url, dn_e], dim=-1)) + self.pos_emb(pos_idx)

        valid_f = node_mask.to(h.dtype).clone()
        valid_f[:, 0] = 1.0
        attn_bias = (1.0 - valid_f)[:, None, None, :] * -1e4

        for layer in self.layers:
            h = layer(h, attn_bias)
        h = self.out_norm(h)

        node_logits = self.node_role_head(h)

        mask_f = node_mask.to(h.dtype)[:, :, None]
        denom = mask_f.sum(dim=1).clamp(min=1.0)
        h_mean = (h * mask_f).sum(dim=1) / denom
        h_max = (h + (1.0 - mask_f) * -1e4).max(dim=1).values
        page_logits = self.page_type_head(torch.cat([h_mean, h_max], dim=-1))
        return node_logits, page_logits


# ==============================================================================
# Calibrated Top-K Probabilistic Candidates & Self-Adaptive Closed-Loop Verifier
# (100% Isomorphic with Kotlin `NovelDomTranscoderOnnxModel` & `LegadoSourceEngine`)
# ==============================================================================

def softmax_1d(logits: Sequence[float], temperature: float = DEFAULT_DOM_TEMPERATURE) -> np.ndarray:
    arr = np.asarray(logits, dtype=np.float64)
    if arr.size == 0:
        return np.zeros((0,), dtype=np.float32)
    t = max(0.05, float(temperature))
    scaled = arr / t
    m = np.max(scaled)
    if not np.isfinite(m):
        return np.zeros_like(arr, dtype=np.float32)
    exps = np.exp(np.clip(scaled - m, -60.0, 0.0))
    s = float(np.sum(exps))
    if s <= 0.0:
        return np.zeros_like(arr, dtype=np.float32)
    return (exps / s).astype(np.float32)


def url_book_stem_bucket(url_str: str) -> str:
    """Group chapter URLs by book-specific path prefix to separate genuine single-book catalogs
    (`stemHomogeneity >= 0.85`, e.g. `/book/88/1.html..50.html` -> `/book/88`) from cross-book
    sidebar recommendation lists (`/book/11/`, `/book/22/`, `/book/33/` -> `stemHomogeneity ~ 0.1`).
    """
    path = _extract_pure_path(url_str).lower()
    if not path:
        return ""
    ends_slash = path.endswith("/")
    segs = [s for s in path.split("/") if s and s not in (".", "..")]
    if not segs:
        return "/"
    if ends_slash and (len(segs) == 1 or (len(segs) == 2 and segs[0] in _BOOK_DIR_PREFIXES)):
        # Directory homepage links like `/book/11/` vs `/book/22/` -> distinct per-book buckets!
        return "/" + "/".join(segs)
    if len(segs) >= 3:
        return "/" + "/".join(segs[:-1])
    if len(segs) == 2:
        leaf = segs[-1]
        m_underscore = re.match(r"^([a-z0-9]+)_(\d+)\.", leaf)
        if m_underscore:
            return f"/{segs[0]}/{m_underscore.group(1)}"
        return f"/{segs[0]}"
    m_flat = re.match(r"^([a-z]*\d+)_\d+", segs[0])
    if m_flat:
        return "/" + m_flat.group(1)
    return "/" + segs[0]


def _collect_main_toc_anchors_shared(chosen: Tag) -> Tuple[List[Tag], bool]:
    list_root = chosen
    all_a = chosen.find_all("a", href=True)
    if len(all_a) >= 8:
        for ch in chosen.children:
            if isinstance(ch, Tag) and (ch.name or "").lower() in ("dl", "ul", "ol"):
                if len(ch.find_all("a", href=True)) >= int(len(all_a) * 0.85):
                    list_root = ch
                    break
    children = [c for c in list_root.children if isinstance(c, Tag)]
    saw_latest = False
    start_idx = -1
    for idx, ch in enumerate(children):
        tn = (ch.name or "").lower()
        is_hdr = tn in ("dt", "h1", "h2", "h3", "h4") or (
            tn in ("li", "div", "p") and not ch.find("a", href=True) and 2 <= len(ch.get_text(strip=True)) <= 80
        )
        if not is_hdr:
            continue
        htxt = ch.get_text(" ", strip=True)
        if _LATEST_CUE_RE.search(htxt):
            saw_latest = True
        elif saw_latest or (idx > 0 and _TOC_CUE_RE.search(htxt)):
            after_cnt = sum(len(c.find_all("a", href=True)) for c in children[idx + 1 :])
            if after_cnt >= 8:
                start_idx = idx + 1
                break
    if 1 <= start_idx < len(children):
        out: List[Tag] = []
        for c in children[start_idx:]:
            if (c.name or "").lower() == "a" and c.attrs.get("href"):
                out.append(c)
            else:
                out.extend(c.find_all("a", href=True))
        if len(out) >= 8:
            return out, True
    return list_root.find_all("a", href=True), False


def extract_toc_chapters_from_container(chosen: Tag, page_url: str) -> Dict[str, Any]:
    """Trial-extract normalized chapter list + structural quality metrics from a candidate TOC container."""
    anchors, trimmed_shared = _collect_main_toc_anchors_shared(chosen)
    raw_links: List[Tuple[str, str]] = []
    for a in anchors:
        t = a.get_text(" ", strip=True)
        norm_t = normalize_nav_label(t)
        if not t or TOC_NAV_NOISE_RE.match(norm_t):
            continue
        rh = str(a.attrs.get("href") or "").strip()
        if not rh or rh.lower().startswith("javascript:") or "#" in rh:
            continue
        fh = urljoin(page_url, rh)
        if CHAPTER_TITLE_RE.search(t) or len(t) >= 2:
            raw_links.append((t, fh))

    ch_matches = sum(1 for t, _ in raw_links if CHAPTER_TITLE_RE.search(t))
    start_off = 0
    if ch_matches >= 10:
        while start_off < min(5, len(raw_links)) and not CHAPTER_TITLE_RE.search(raw_links[start_off][0]) and len(raw_links[start_off][0]) <= 10:
            start_off += 1
    dup_trimmed = False
    if len(raw_links) - start_off >= 24:
        for k in range(min(20, (len(raw_links) - start_off) // 3), 0, -1):
            tail_u = {u for _, u in raw_links[start_off + k :]}
            if all(raw_links[idx][1] in tail_u for idx in range(start_off, start_off + k)):
                start_off += k
                dup_trimmed = True
                break

    chapters: List[Tuple[str, str]] = []
    seen_u: Set[str] = set()
    for t, u in raw_links[start_off:]:
        if u not in seen_u:
            seen_u.add(u)
            chapters.append((t, u))

    nums_before: List[int] = []
    for t, _ in chapters[:80]:
        m = re.search(r"(\d+)", t)
        if m:
            nums_before.append(int(m.group(1)))
    was_reversed = False
    if len(chapters) >= 15 and len(nums_before) >= 10:
        desc_p = sum(1 for x, y in zip(nums_before, nums_before[1:]) if y < x)
        asc_p = sum(1 for x, y in zip(nums_before, nums_before[1:]) if y > x)
        if desc_p / float(max(1, desc_p + asc_p)) >= 0.70:
            chapters.reverse()
            was_reversed = True

    n_ch = len(chapters)
    if n_ch == 0:
        return {
            "chapters": [],
            "trimmed_decoy": trimmed_shared or dup_trimmed,
            "was_reversed": False,
            "stem_homogeneity": 0.0,
            "ch_title_rate": 0.0,
            "seq_continuity": 0.0,
        }

    sample_chs = chapters[:120]
    buckets = Counter(url_book_stem_bucket(u) for _, u in sample_chs if u)
    stem_homogeneity = (buckets.most_common(1)[0][1] / float(len(sample_chs))) if buckets else 0.0
    ch_title_rate = sum(1 for t, _ in sample_chs if CHAPTER_TITLE_RE.search(t)) / float(len(sample_chs))

    nums_after: List[int] = []
    for t, _ in sample_chs[:80]:
        m = re.search(r"(\d+)", t)
        if m:
            nums_after.append(int(m.group(1)))
    if len(nums_after) >= 2:
        asc_after = sum(1 for x, y in zip(nums_after, nums_after[1:]) if y > x)
        desc_after = sum(1 for x, y in zip(nums_after, nums_after[1:]) if y < x)
        seq_continuity = asc_after / float(max(1, asc_after + desc_after))
        if nums_after[0] <= 5:
            seq_continuity = min(1.0, seq_continuity + 0.15)
    else:
        seq_continuity = 0.5 if ch_title_rate >= 0.5 else 0.2

    return {
        "chapters": chapters,
        "trimmed_decoy": trimmed_shared or dup_trimmed,
        "was_reversed": was_reversed,
        "stem_homogeneity": stem_homogeneity,
        "ch_title_rate": ch_title_rate,
        "seq_continuity": seq_continuity,
    }


def adaptive_extract_chapter_from_logits(
    feats: ExtractedDomPageFeatures,
    nl: np.ndarray,
    pl: np.ndarray,
    page_url: str = "",
    temperature: float = DEFAULT_DOM_TEMPERATURE,
) -> Dict[str, Any]:
    """In-page Top-4 Closed-Loop Self-Adaptive Chapter Verifier (zero network overhead, `<0.5 ms`)."""
    n = len(feats.elements)
    if n == 0:
        return {
            "title": "", "selector": "", "paragraphs": [], "text": "", "cjk_chars": 0, "punct_chars": 0,
            "narrative_cjk": 0, "wrapper_noise_ratio": 1.0, "confidence": 0.0, "verified": False,
            "top_candidates": [], "next_page_candidates": [],
            "same_chapter_next_url": None, "next_chapter_url": None, "pred_page_type": "ANTI_BOT_OR_ERROR",
            "top1_raw_selector": "", "top1_raw_cjk": 0, "top1_raw_punct": 0, "top1_raw_noise_ratio": 1.0,
        }

    t = max(0.1, float(temperature))
    page_probs = softmax_1d(pl, t)
    pred_pt_idx = int(np.argmax(page_probs))
    pred_page_type = DOM_PAGE_TYPES[pred_pt_idx]

    raw_body_indices: List[int] = []
    low_link_body_indices: List[int] = []
    body_logits = np.full((n,), -1e9, dtype=np.float64)
    for i, el in enumerate(feats.elements):
        tname = (el.name or "").lower()
        attr_ic = f"{el.attrs.get('id', '')} {' '.join(el.attrs.get('class', [])) if isinstance(el.attrs.get('class'), list) else el.attrs.get('class', '')}"
        if tname not in NON_BODY_TAGS and not BOOK_INTRO_ATTR_RE.search(str(attr_ic)):
            raw_body_indices.append(i)
            body_logits[i] = float(nl[i, DOM_ROLE_TO_ID["CONTENT_BODY"]])
            if float(feats.dense_feats[i, 12]) <= 0.38:
                low_link_body_indices.append(i)
    valid_body_indices: List[int] = low_link_body_indices if low_link_body_indices else raw_body_indices

    if not valid_body_indices:
        return {
            "title": "", "selector": "", "paragraphs": [], "text": "", "cjk_chars": 0, "punct_chars": 0,
            "narrative_cjk": 0, "wrapper_noise_ratio": 1.0, "confidence": 0.0, "verified": False,
            "top_candidates": [], "next_page_candidates": [],
            "same_chapter_next_url": None, "next_chapter_url": None, "pred_page_type": pred_page_type,
            "top1_raw_selector": "", "top1_raw_cjk": 0, "top1_raw_punct": 0, "top1_raw_noise_ratio": 1.0,
        }

    prior_probs_valid = softmax_1d([body_logits[i] for i in valid_body_indices], t)
    prior_map: Dict[int, float] = {idx: float(p) for idx, p in zip(valid_body_indices, prior_probs_valid)}

    ranked_by_logit = sorted(valid_body_indices, key=lambda idx: -body_logits[idx])
    top1_raw_idx = ranked_by_logit[0]
    top1_raw_metrics = evaluate_container_narrative_metrics(feats.elements[top1_raw_idx])

    # Build probe pool: Top-4 neural candidates + cleanest inner prose descendants of Top-4 (up to 6 total)
    probe_indices: List[int] = list(ranked_by_logit[:4])
    for outer_idx in list(probe_indices):
        outer_el = feats.elements[outer_idx]
        best_desc = -1
        best_desc_sc = -1e9
        for j in valid_body_indices:
            if j in probe_indices:
                continue
            cand_el = feats.elements[j]
            if outer_el in cand_el.parents and (feats.dense_feats[j, 31] > 0.5 or feats.dense_feats[j, 4] > 0.45):
                sc = body_logits[j] + 2.0 * float(feats.dense_feats[j, 31]) + float(feats.dense_feats[j, 18])
                if sc > best_desc_sc:
                    best_desc_sc = sc
                    best_desc = j
        if best_desc >= 0 and len(probe_indices) < 6:
            probe_indices.append(best_desc)

    # Also ensure best clean-prose container on page (`dense[31] > 0.5`) is included if Top-4 all had <100 CJK
    if all(evaluate_container_narrative_metrics(feats.elements[idx])["total_cjk"] < 100 for idx in probe_indices):
        best_alt = -1
        best_alt_sc = -1e9
        for j in valid_body_indices:
            if j not in probe_indices and (feats.dense_feats[j, 31] > 0.5 or feats.dense_feats[j, 4] > 0.48):
                sc = body_logits[j] + float(feats.dense_feats[j, 4]) * 2.0 + float(feats.dense_feats[j, 31])
                if sc > best_alt_sc:
                    best_alt_sc = sc
                    best_alt = j
        if best_alt >= 0:
            probe_indices.append(best_alt)

    probed_info: Dict[int, Dict[str, Any]] = {}
    for idx in probe_indices:
        probed_info[idx] = evaluate_container_narrative_metrics(feats.elements[idx])

    max_nar_cjk = max(1, max(m["narrative_cjk"] for m in probed_info.values()))
    max_tot_cjk = max(1, max(m["total_cjk"] for m in probed_info.values()))

    utilities: Dict[int, float] = {}
    quality_scores: Dict[int, int] = {}

    for idx in probe_indices:
        el_k = feats.elements[idx]
        m_k = probed_info[idx]
        nar_k = m_k["narrative_cjk"]
        tot_k = m_k["total_cjk"]
        noise_k = m_k["wrapper_noise_ratio"]
        p_eff = prior_map.get(idx, 1e-4)

        retention = (float(nar_k) / float(max_nar_cjk)) if max_nar_cjk >= 60 else (float(tot_k) / float(max_tot_cjk))
        eff_cjk_for_vol = nar_k if nar_k >= 60 else int(tot_k * 0.75)
        vol_factor = min(1.0, math.log1p(max(0, eff_cjk_for_vol)) / math.log1p(400.0))
        narrative_quality = 0.55 * retention + 0.45 * vol_factor

        # Check if `el_k` wraps a cleaner inner candidate `C_inner` in `probe_indices`
        wraps_cleaner_inner = False
        for inner_idx in probe_indices:
            if inner_idx == idx:
                continue
            el_in = feats.elements[inner_idx]
            if el_k in el_in.parents:
                m_in = probed_info[inner_idx]
                preserves_75 = (
                    m_in["narrative_cjk"] >= max(80, int(nar_k * 0.75))
                    if nar_k >= 80
                    else (m_in["total_cjk"] >= max(100, int(tot_k * 0.80)))
                )
                cleaner_in = (
                    m_in["wrapper_noise_ratio"] + 0.015 < noise_k
                    or m_in["raw_link_cjk"] + 4 < m_k["raw_link_cjk"]
                    or (feats.dense_feats[inner_idx, 18] > 0.5 and feats.dense_feats[inner_idx, 30] + 0.015 < feats.dense_feats[idx, 30])
                )
                if preserves_75 and cleaner_in:
                    wraps_cleaner_inner = True
                    break

        # Check if `el_k` IS the cleaner inner container inside an outer wrapper with higher raw prior!
        drill_bonus = 0.0
        for outer_idx in probe_indices:
            if outer_idx == idx:
                continue
            el_out = feats.elements[outer_idx]
            if el_out in el_k.parents:
                m_out = probed_info[outer_idx]
                preserves_75 = (
                    nar_k >= max(80, int(m_out["narrative_cjk"] * 0.75))
                    if m_out["narrative_cjk"] >= 80
                    else (tot_k >= max(100, int(m_out["total_cjk"] * 0.80)))
                )
                cleaner_than_out = (
                    noise_k + 0.015 < m_out["wrapper_noise_ratio"]
                    or m_k["raw_link_cjk"] + 4 < m_out["raw_link_cjk"]
                    or (feats.dense_feats[idx, 18] > 0.5 and feats.dense_feats[idx, 30] + 0.015 < feats.dense_feats[outer_idx, 30])
                )
                if preserves_75 and cleaner_than_out:
                    p_eff = max(p_eff, 0.85 * prior_map.get(outer_idx, 0.0))
                    drill_bonus = 1.0

        drill_adj = -2.5 if wraps_cleaner_inner else drill_bonus
        link_dens_pen = 3.0 * float(feats.dense_feats[idx, 12])
        tiny_bubble_pen = 5.0 if (tot_k < 80 and max_tot_cjk >= 140) else 0.0
        u_k = (
            1.0 * math.log(p_eff + 1e-4)
            + 3.2 * narrative_quality
            - 4.5 * noise_k
            - link_dens_pen
            - tiny_bubble_pen
            + drill_adj
        )
        utilities[idx] = u_k
        q_raw = round(100.0 * (0.65 * narrative_quality + 0.35 * (1.0 - noise_k)) - (22.0 if wraps_cleaner_inner else 0.0))
        quality_scores[idx] = max(0, min(100, int(q_raw)))

    sorted_probe = sorted(probe_indices, key=lambda idx: -utilities[idx])
    best_idx = sorted_probe[0]
    best_m = probed_info[best_idx]
    best_paras: List[str] = best_m["paragraphs"]
    clean_text = "\n".join(best_paras)

    # Posterior candidate probabilities (monotonically ordered & normalized with residual mass <= 1.0)
    post_raw = softmax_1d([utilities[idx] for idx in sorted_probe], 1.0)
    node_role_probs = softmax_1d(nl[best_idx], t)
    role_gate = float(min(1.0, max(0.25, float(node_role_probs[DOM_ROLE_TO_ID["CONTENT_BODY"]]) + 0.55 * (1.0 if best_m["narrative_cjk"] >= 120 else 0.0))))

    is_hijacked_spam = bool(NON_NOVEL_HIJACK_RE.search(clean_text[:500] + "\n" + clean_text[-300:]))
    verified = (
        not is_hijacked_spam
        and best_m["total_cjk"] >= 80
        and (best_m["narrative_cjk"] >= 45 or (best_m["total_cjk"] >= 120 and best_m["punct_chars"] >= 4))
        and best_m["punct_chars"] >= 3
        and best_m["wrapper_noise_ratio"] <= 0.58
        and (pred_page_type != "ANTI_BOT_OR_ERROR" or (best_m["narrative_cjk"] >= 180 and best_m["wrapper_noise_ratio"] < 0.25))
    )
    if not verified:
        role_gate = min(role_gate, 0.18)

    # Deduplicate by CSS selector while preserving highest-utility entry for `top_candidates` (Top-3)
    top_candidates: List[ScoredDomCandidatePy] = []
    seen_sels: Set[str] = set()
    for rank_pos, idx in enumerate(sorted_probe):
        sel_k = feats.selectors[idx]
        if sel_k in seen_sels:
            continue
        seen_sels.add(sel_k)
        prob_k = float(post_raw[rank_pos]) * role_gate
        m_k = probed_info[idx]
        preview = f"narCjk={m_k['narrative_cjk']},noise={m_k['wrapper_noise_ratio']:.2f}"
        top_candidates.append(
            ScoredDomCandidatePy(
                selector=sel_k,
                probability=prob_k,
                quality_score=quality_scores[idx],
                preview_info=preview,
            )
        )
        if len(top_candidates) >= 3:
            break

    confidence = top_candidates[0].probability if top_candidates else 0.0

    # CHAPTER_TITLE
    title_scores = nl[:, DOM_ROLE_TO_ID["CHAPTER_TITLE"]]
    best_t_idx = int(np.argmax(title_scores))
    title = feats.elements[best_t_idx].get_text(" ", strip=True)[:80] if title_scores[best_t_idx] > nl[best_t_idx, 0] else ""

    # Forward-Only SAME_CHAPTER_NEXT_PAGE vs NEXT_CHAPTER + Top-3 `next_page_candidates`
    cur_sub_idx = extract_subpage_index(page_url)
    sub_cands_raw: List[Tuple[float, str, str]] = []
    best_nxt_url: Optional[str] = None
    best_nxt_sc = -1e9

    for i, el in enumerate(feats.elements):
        if (el.name or "").lower() != "a":
            continue
        norm_txt = normalize_nav_label(el.get_text(" ", strip=True))
        if PREV_CHAPTER_TEXT_RE.match(norm_txt) or "上一" in norm_txt:
            continue
        raw_h = str(el.attrs.get("href") or "").strip()
        if not raw_h or raw_h.lower().startswith("javascript:") or raw_h.startswith("#"):
            continue
        full_h = urljoin(page_url, raw_h) if page_url else raw_h
        cand_sub_idx = extract_subpage_index(full_h)
        can_forward_sub = (not page_url and SUBPAGE_HREF_RE.search(full_h) is not None) or (
            cand_sub_idx >= 1 and cand_sub_idx > cur_sub_idx and is_forward_subpage_link(page_url, full_h, norm_txt)
        )
        other_sc = float(nl[i, 0])
        sub_sc = float(nl[i, DOM_ROLE_TO_ID["SAME_CHAPTER_NEXT_PAGE"]])
        nxt_sc = float(nl[i, DOM_ROLE_TO_ID["NEXT_CHAPTER"]])
        pred_r = int(np.argmax(nl[i]))

        is_sub = can_forward_sub and (
            pred_r == DOM_ROLE_TO_ID["SAME_CHAPTER_NEXT_PAGE"]
            or (sub_sc > other_sc and sub_sc > nxt_sc)
            or (feats.dense_feats[i, 27] > 0.5 and max(sub_sc, nxt_sc) > other_sc)
        )
        is_nxt = (not is_sub) and (pred_r == DOM_ROLE_TO_ID["NEXT_CHAPTER"] or nxt_sc > other_sc)
        if is_sub:
            a_probs = softmax_1d(nl[i], t)
            sub_cands_raw.append((sub_sc, full_h, norm_txt or "subpage", float(a_probs[DOM_ROLE_TO_ID["SAME_CHAPTER_NEXT_PAGE"]])))  # type: ignore[arg-type]
        elif is_nxt and nxt_sc > best_nxt_sc:
            best_nxt_sc = nxt_sc
            best_nxt_url = full_h

    sub_cands_raw.sort(key=lambda x: -x[0])
    next_page_candidates: List[ScoredDomCandidatePy] = []
    seen_sub_u: Set[str] = set()
    for item in sub_cands_raw:
        sc_val, u_val, lbl_val, p_role = item[0], item[1], item[2], item[3]  # type: ignore[misc]
        if u_val not in seen_sub_u:
            seen_sub_u.add(u_val)
            next_page_candidates.append(
                ScoredDomCandidatePy(
                    selector=u_val,
                    probability=max(0.01, min(0.999, float(p_role))),
                    quality_score=min(100, max(50, int(round(float(p_role) * 100)))),
                    preview_info=lbl_val,
                )
            )
            if len(next_page_candidates) >= 3:
                break

    best_sub_url = next_page_candidates[0].selector if next_page_candidates else None

    return {
        "title": title,
        "selector": feats.selectors[best_idx],
        "paragraphs": best_paras,
        "text": clean_text,
        "cjk_chars": best_m["total_cjk"],
        "punct_chars": best_m["punct_chars"],
        "narrative_cjk": best_m["narrative_cjk"],
        "wrapper_noise_ratio": round(best_m["wrapper_noise_ratio"], 4),
        "confidence": round(float(confidence), 4),
        "verified": verified,
        "top_candidates": top_candidates,
        "next_page_candidates": next_page_candidates,
        "same_chapter_next_url": best_sub_url,
        "next_chapter_url": best_nxt_url,
        "pred_page_type": pred_page_type,
        "top1_raw_selector": feats.selectors[top1_raw_idx],
        "top1_raw_cjk": top1_raw_metrics["total_cjk"],
        "top1_raw_punct": top1_raw_metrics["punct_chars"],
        "top1_raw_noise_ratio": round(top1_raw_metrics["wrapper_noise_ratio"], 4),
    }


def adaptive_extract_toc_from_logits(
    feats: ExtractedDomPageFeatures,
    nl: np.ndarray,
    pl: np.ndarray,
    page_url: str = "",
    temperature: float = DEFAULT_DOM_TEMPERATURE,
) -> Dict[str, Any]:
    """In-page Top-4 Closed-Loop TOC Verifier (`stemHomogeneity` + sequence continuity) + Top-3 `viewAllTocCandidates`."""
    n = len(feats.elements)
    if n == 0:
        return {
            "chapters": [], "selector": "", "view_all_toc_url": None, "view_all_toc_candidates": [],
            "top_toc_candidates": [], "next_toc_page_url": None, "select_urls": [], "decoy_rejected": 0,
            "confidence": 0.0, "verified": False, "pred_page_type": "ANTI_BOT_OR_ERROR", "top1_raw_chapters_count": 0,
        }

    t = max(0.1, float(temperature))
    pred_pt = DOM_PAGE_TYPES[int(np.argmax(softmax_1d(pl, t)))]
    has_full_toc = any(float(feats.dense_feats[i, 17]) > 0.5 for i in range(n))

    # 1. Top-3 `VIEW_ALL_TOC_LINK` Probabilistic Candidates (allows 1-2 probes in LegadoSourceEngine!)
    hop_raw_list: List[Tuple[float, str, str]] = []
    for i, el in enumerate(feats.elements):
        tn = (el.name or "").lower()
        hop_sc = float(nl[i, DOM_ROLE_TO_ID["VIEW_ALL_TOC_LINK"]])
        other_sc = float(nl[i, 0])
        pred_r = int(np.argmax(nl[i]))
        if tn == "a":
            raw_h = str(el.attrs.get("href") or "").strip()
            if not raw_h or raw_h.lower().startswith("javascript:") or raw_h.startswith("#"):
                continue
            full_h = urljoin(page_url, raw_h)
            if full_h.rstrip("/") == page_url.rstrip("/"):
                continue
            norm_txt = normalize_nav_label(el.get_text(" ", strip=True))
            has_href_cue = VIEW_ALL_TOC_HREF_RE.search(full_h) is not None
            has_txt_cue = VIEW_ALL_TOC_TEXT_RE.search(norm_txt) is not None
            if (
                pred_r == DOM_ROLE_TO_ID["VIEW_ALL_TOC_LINK"]
                or hop_sc > other_sc - 0.6
                or feats.dense_feats[i, 33] > 0.5
                or has_href_cue
                or has_txt_cue
            ):
                is_start_read_leaf = bool(_START_READING_TEXT_RE.match(norm_txt) or _CHAPTER_LEAF_HREF_RE.search(full_h))
                cand_u = (
                    (hop_sc - other_sc) / t
                    + 3.0 * float(feats.dense_feats[i, 33])
                    + (1.2 if has_href_cue else 0.0)
                    - (1.8 if is_start_read_leaf and not has_href_cue else 0.0)
                )
                hop_raw_list.append((cand_u, full_h, el.get_text(" ", strip=True)[:32]))
        elif tn == "meta" and "read_url" in str(el.attrs.get("property") or "").lower():
            c_u = str(el.attrs.get("content") or "").strip()
            if c_u:
                full_h = urljoin(page_url, c_u)
                if full_h.rstrip("/") != page_url.rstrip("/"):
                    hop_raw_list.append((2.5, full_h, "meta:og:novel:read_url"))

    hop_raw_list.sort(key=lambda x: -x[0])
    dedup_hops: List[Tuple[float, str, str]] = []
    seen_hop_u: Set[str] = set()
    for sc_h, u_h, lbl_h in hop_raw_list:
        if u_h not in seen_hop_u:
            seen_hop_u.add(u_h)
            dedup_hops.append((sc_h, u_h, lbl_h))
            if len(dedup_hops) >= 4:
                break

    view_all_toc_candidates: List[ScoredDomCandidatePy] = []
    if dedup_hops:
        hop_probs = softmax_1d([x[0] for x in dedup_hops], 1.0)
        top_gate = 1.0 / (1.0 + math.exp(-max(-6.0, min(6.0, dedup_hops[0][0]))))
        for idx_h, (sc_h, u_h, lbl_h) in enumerate(dedup_hops[:3]):
            p_h = float(hop_probs[idx_h]) * float(max(0.35, top_gate))
            q_h = max(10, min(100, int(round(50.0 + 12.0 * sc_h))))
            view_all_toc_candidates.append(
                ScoredDomCandidatePy(selector=u_h, probability=p_h, quality_score=q_h, preview_info=lbl_h)
            )
    best_hop_url = view_all_toc_candidates[0].selector if view_all_toc_candidates else None

    # 2. Multi-Page TOC (`TOC_NEXT_PAGE` & `<select>` `TOC_PAGE_SELECT`)
    best_next_toc_url: Optional[str] = None
    best_next_toc_sc = -1e9
    select_urls: List[str] = []
    for i, el in enumerate(feats.elements):
        tn = (el.name or "").lower()
        pred_r = int(np.argmax(nl[i]))
        if tn == "select" and (
            pred_r == DOM_ROLE_TO_ID["TOC_PAGE_SELECT"]
            or float(nl[i, DOM_ROLE_TO_ID["TOC_PAGE_SELECT"]]) > float(nl[i, 0])
            or feats.dense_feats[i, 35] > 0.5
        ):
            for opt in el.find_all("option"):
                val = str(opt.attrs.get("value") or "").strip()
                if val and ("/" in val or ".htm" in val.lower() or "page=" in val.lower()):
                    u_opt = urljoin(page_url, val)
                    if u_opt not in select_urls:
                        select_urls.append(u_opt)
        elif tn == "a":
            nt_sc = float(nl[i, DOM_ROLE_TO_ID["TOC_NEXT_PAGE"]])
            norm_a_txt = normalize_nav_label(el.get_text(" ", strip=True))
            is_explicit_toc_next = (
                feats.dense_feats[i, 34] > 0.5
                and TOC_NEXT_PAGE_TEXT_RE.match(norm_a_txt) is not None
            )
            if (
                pred_r == DOM_ROLE_TO_ID["TOC_NEXT_PAGE"]
                or (nt_sc > float(nl[i, 0]) and feats.dense_feats[i, 34] > 0.5)
                or is_explicit_toc_next
            ):
                raw_h = str(el.attrs.get("href") or "").strip()
                cand_sc = max(nt_sc, 0.5 if is_explicit_toc_next else nt_sc)
                if raw_h and not raw_h.lower().startswith("javascript:") and not raw_h.startswith("#") and cand_sc > best_next_toc_sc:
                    best_next_toc_sc = cand_sc
                    best_next_toc_url = urljoin(page_url, raw_h)

    # 3. Top-4 TOC Container Closed-Loop Adaptive Verifier
    decoy_rej = 0
    rejected_toc_cands: List[Tuple[float, int]] = []
    valid_toc_indices: List[int] = []
    toc_logits: Dict[int, float] = {}
    min_rescue_a_log = math.log1p(8.0) / 6.0 - 1e-4

    for i, el in enumerate(feats.elements):
        if (el.name or "").lower() not in TOC_CONTAINER_TAGS:
            continue
        main_sc = float(nl[i, DOM_ROLE_TO_ID["TOC_MAIN_LIST"]])
        decoy_sc = float(nl[i, DOM_ROLE_TO_ID["TOC_LATEST_DECOY"]])
        pred_r = int(np.argmax(nl[i]))
        is_short_desc = has_full_toc and feats.dense_feats[i, 16] > 0.5 and (feats.dense_feats[i, 15] > 0.55 or feats.dense_feats[i, 19] > 0.5)
        if pred_r == DOM_ROLE_TO_ID["TOC_LATEST_DECOY"] or decoy_sc > main_sc or is_short_desc:
            decoy_rej += 1
            if not is_short_desc and float(feats.dense_feats[i, 10]) >= min_rescue_a_log:
                rejected_toc_cands.append((main_sc, i))
            continue
        valid_toc_indices.append(i)
        toc_logits[i] = main_sc

    # Rescue false-positive decoy rejections on 15-35 chapter mobile paginated TOCs (e.g. `9itan.com`)
    # ONLY when `valid_toc_indices` is empty or yields < 6 chapters!
    valid_top_max_ch = 0
    if valid_toc_indices:
        for idx_chk in sorted(valid_toc_indices, key=lambda idx: -toc_logits[idx])[:4]:
            valid_top_max_ch = max(
                valid_top_max_ch,
                len(extract_toc_chapters_from_container(feats.elements[idx_chk], page_url)["chapters"]),
            )
    if valid_top_max_ch < 6 and rejected_toc_cands:
        rejected_toc_cands.sort(key=lambda x: -x[0])
        for sc_r, idx_r in rejected_toc_cands[:4]:
            tr_r = extract_toc_chapters_from_container(feats.elements[idx_r], page_url)
            if len(tr_r["chapters"]) >= 8:
                valid_toc_indices.append(idx_r)
                toc_logits[idx_r] = sc_r
                decoy_rej = max(0, decoy_rej - 1)

    if not valid_toc_indices:
        return {
            "chapters": [], "selector": "", "view_all_toc_url": best_hop_url,
            "view_all_toc_candidates": view_all_toc_candidates, "top_toc_candidates": [],
            "next_toc_page_url": best_next_toc_url, "select_urls": select_urls,
            "decoy_rejected": decoy_rej, "confidence": view_all_toc_candidates[0].probability if view_all_toc_candidates else 0.0,
            "verified": len(view_all_toc_candidates) > 0, "pred_page_type": pred_pt, "top1_raw_chapters_count": 0,
        }

    ranked_toc = sorted(valid_toc_indices, key=lambda idx: -toc_logits[idx])
    prior_toc_probs = softmax_1d([toc_logits[idx] for idx in ranked_toc], t)
    prior_toc_map = {idx: float(p) for idx, p in zip(ranked_toc, prior_toc_probs)}

    top1_raw_trial = extract_toc_chapters_from_container(feats.elements[ranked_toc[0]], page_url)

    probe_toc: List[int] = list(ranked_toc[:4])
    for outer_idx in list(probe_toc):
        outer_el = feats.elements[outer_idx]
        for j in ranked_toc:
            if j in probe_toc:
                continue
            if outer_el in feats.elements[j].parents and feats.dense_feats[j, 11] > 0.35:
                probe_toc.append(j)
                if len(probe_toc) >= 6:
                    break

    trials: Dict[int, Dict[str, Any]] = {
        idx: extract_toc_chapters_from_container(feats.elements[idx], page_url)
        for idx in probe_toc
    }
    max_probe_chapters = max((len(tr["chapters"]) for tr in trials.values()), default=0)

    toc_utilities: Dict[int, float] = {}
    toc_qscores: Dict[int, int] = {}
    for idx in probe_toc:
        tr = trials[idx]
        chs_k = tr["chapters"]
        cnt_k = len(chs_k)
        p_eff = prior_toc_map.get(idx, 1e-4)
        count_sc = min(1.0, math.log1p(cnt_k) / math.log1p(30.0))
        stem_h = tr["stem_homogeneity"]
        title_r = tr["ch_title_rate"]
        seq_c = tr["seq_continuity"]

        # Prefer tighter inner `<dl>/<ul>` container if `idx` is an outer wrapper around an inner container keeping >=80% chapters!
        wraps_inner_toc = False
        el_k = feats.elements[idx]
        for inner_idx in probe_toc:
            if inner_idx == idx:
                continue
            if el_k in feats.elements[inner_idx].parents:
                cnt_in = len(trials[inner_idx]["chapters"])
                if cnt_in >= 8 and cnt_in >= int(cnt_k * 0.80):
                    wraps_inner_toc = True
                    break

        for outer_idx in probe_toc:
            if outer_idx != idx and feats.elements[outer_idx] in el_k.parents:
                cnt_out = len(trials[outer_idx]["chapters"])
                if cnt_k >= 8 and cnt_k >= int(cnt_out * 0.80):
                    p_eff = max(p_eff, 0.90 * prior_toc_map.get(outer_idx, 0.0))

        tiny_widget_pen = 8.0 if (cnt_k < 6 and max_probe_chapters >= 8) else 0.0
        empty_pen = 4.0 if cnt_k < 3 else (1.5 if (stem_h < 0.45 and title_r < 0.35 and cnt_k < 18) else 0.0)
        wrap_pen = 0.75 if wraps_inner_toc else 0.0
        u_t = (
            1.0 * math.log(p_eff + 1e-4)
            + 2.6 * stem_h
            + 2.2 * count_sc
            + 1.8 * title_r
            + 1.2 * seq_c
            - empty_pen
            - tiny_widget_pen
            - wrap_pen
        )
        toc_utilities[idx] = u_t
        q_t = round(100.0 * (0.35 * stem_h + 0.30 * count_sc + 0.20 * title_r + 0.15 * seq_c) - (12.0 if wraps_inner_toc else 0.0) - (35.0 if tiny_widget_pen > 0 else 0.0))
        toc_qscores[idx] = max(0, min(100, int(q_t)))

    sorted_toc = sorted(probe_toc, key=lambda idx: -toc_utilities[idx])
    best_idx = sorted_toc[0]
    best_tr = trials[best_idx]
    if best_tr["trimmed_decoy"]:
        decoy_rej += 1

    toc_post = softmax_1d([toc_utilities[idx] for idx in sorted_toc], 1.0)
    best_cnt = len(best_tr["chapters"])
    verified = (
        (best_cnt >= 3 and (best_tr["stem_homogeneity"] >= 0.45 or best_tr["ch_title_rate"] >= 0.30))
        or (best_cnt >= 18 and (best_tr["stem_homogeneity"] >= 0.25 or best_tr["ch_title_rate"] >= 0.12 or best_tr["seq_continuity"] >= 0.55))
        or len(view_all_toc_candidates) > 0
    )
    toc_gate = 0.96 if (len(best_tr["chapters"]) >= 6 and verified) else (0.65 if verified else 0.15)

    top_toc_candidates: List[ScoredDomCandidatePy] = []
    seen_toc_sels: Set[str] = set()
    for rank_pos, idx in enumerate(sorted_toc):
        sel_t = feats.selectors[idx]
        if sel_t in seen_toc_sels:
            continue
        seen_toc_sels.add(sel_t)
        tr_k = trials[idx]
        top_toc_candidates.append(
            ScoredDomCandidatePy(
                selector=sel_t,
                probability=float(toc_post[rank_pos]) * toc_gate,
                quality_score=toc_qscores[idx],
                preview_info=f"chapters={len(tr_k['chapters'])},stem={tr_k['stem_homogeneity']:.2f}",
            )
        )
        if len(top_toc_candidates) >= 3:
            break

    confidence = top_toc_candidates[0].probability if top_toc_candidates else 0.0
    return {
        "chapters": best_tr["chapters"],
        "selector": feats.selectors[best_idx],
        "view_all_toc_url": best_hop_url,
        "view_all_toc_candidates": view_all_toc_candidates,
        "top_toc_candidates": top_toc_candidates,
        "next_toc_page_url": best_next_toc_url,
        "select_urls": select_urls,
        "decoy_rejected": decoy_rej,
        "confidence": round(float(confidence), 4),
        "verified": verified,
        "pred_page_type": pred_pt,
        "top1_raw_chapters_count": len(top1_raw_trial["chapters"]),
    }


def adaptive_extract_search_from_logits(
    feats: ExtractedDomPageFeatures,
    nl: np.ndarray,
    pl: np.ndarray,
    page_url: str = "",
    temperature: float = DEFAULT_DOM_TEMPERATURE,
) -> Dict[str, Any]:
    """Extract search result book cards with calibrated item probabilities."""
    n = len(feats.elements)
    if n == 0:
        return {"books": [], "top1_strict_books_count": 0, "pred_page_type": "ANTI_BOT_OR_ERROR"}

    t = max(0.1, float(temperature))
    pred_pt = DOM_PAGE_TYPES[int(np.argmax(softmax_1d(pl, t)))]

    strict_cards = [
        i for i in range(n)
        if feats.dense_feats[i, 42] < 0.5 and int(np.argmax(nl[i])) == DOM_ROLE_TO_ID["SEARCH_RESULT_ITEM"]
    ]
    card_indices = [
        i for i in range(n)
        if feats.dense_feats[i, 42] < 0.5
        and (
            int(np.argmax(nl[i])) == DOM_ROLE_TO_ID["SEARCH_RESULT_ITEM"]
            or float(nl[i, DOM_ROLE_TO_ID["SEARCH_RESULT_ITEM"]]) > float(nl[i, 0]) - 0.35
        )
    ]
    inner_cards = [
        i for i in card_indices
        if sum(1 for j in card_indices if j != i and feats.elements[i] in feats.elements[j].parents) < 2
    ]

    books: List[Dict[str, Any]] = []
    seen_urls: Set[str] = set()
    strict_hit_count = 0

    for ci in inner_cards:
        card_el = feats.elements[ci]
        card_probs = softmax_1d(nl[ci], t)
        card_prob = float(card_probs[DOM_ROLE_TO_ID["SEARCH_RESULT_ITEM"]])
        best_a: Optional[Tag] = None
        best_a_prob = card_prob
        best_sc = -1e9
        for j, el in enumerate(feats.elements):
            if (el.name or "").lower() == "a" and card_el in el.parents:
                title_t = extract_book_title_from_anchor(el)
                if not title_t or len(title_t) > 40 or CHAPTER_TITLE_RE.search(title_t) or TOC_NAV_NOISE_RE.match(normalize_nav_label(title_t)):
                    continue
                sc = float(nl[j, DOM_ROLE_TO_ID["BOOK_TITLE_LINK"]]) - float(nl[j, 0]) + 1.5 * float(feats.dense_feats[j, 40])
                if sc > best_sc:
                    best_sc = sc
                    best_a = el
                    a_probs = softmax_1d(nl[j], t)
                    best_a_prob = max(card_prob, float(a_probs[DOM_ROLE_TO_ID["BOOK_TITLE_LINK"]]))
        if best_a is None:
            for a in card_el.find_all("a", href=True)[:6]:
                title_t = extract_book_title_from_anchor(a)
                rh = str(a.attrs.get("href") or "").strip()
                if (
                    1 <= len(title_t) <= 40
                    and rh
                    and not rh.lower().startswith("javascript:")
                    and not rh.startswith("#")
                    and not CHAPTER_TITLE_RE.search(title_t)
                    and not TOC_NAV_NOISE_RE.match(normalize_nav_label(title_t))
                ):
                    best_a = a
                    break
        if best_a is not None:
            b_url = urljoin(page_url, str(best_a.attrs.get("href") or "").strip())
            b_name = extract_book_title_from_anchor(best_a)
            if b_url and b_name and b_url not in seen_urls:
                seen_urls.add(b_url)
                if ci in strict_cards:
                    strict_hit_count += 1
                books.append({
                    "name": b_name,
                    "url": b_url,
                    "probability": round(max(0.05, min(0.999, best_a_prob)), 4),
                })

    if not books:
        cand_links: List[Tuple[float, str, str, float]] = []
        for i, el in enumerate(feats.elements):
            if (el.name or "").lower() == "a":
                sc = float(nl[i, DOM_ROLE_TO_ID["BOOK_TITLE_LINK"]])
                other_sc = float(nl[i, 0])
                raw_href = str(el.attrs.get("href") or "").strip()
                is_strong_book_a = feats.dense_feats[i, 40] > 0.5 and bool(BOOK_CARD_HREF_RE.search(raw_href))
                if (
                    int(np.argmax(nl[i])) == DOM_ROLE_TO_ID["BOOK_TITLE_LINK"]
                    or sc > other_sc - 0.55
                    or is_strong_book_a
                ):
                    title_t = extract_book_title_from_anchor(el)
                    b_url = urljoin(page_url, raw_href)
                    if 1 <= len(title_t) <= 40 and b_url and not CHAPTER_TITLE_RE.search(title_t) and not TOC_NAV_NOISE_RE.match(normalize_nav_label(title_t)):
                        a_probs = softmax_1d(nl[i], t)
                        p_a = float(a_probs[DOM_ROLE_TO_ID["BOOK_TITLE_LINK"]])
                        if int(np.argmax(nl[i])) == DOM_ROLE_TO_ID["BOOK_TITLE_LINK"]:
                            strict_hit_count += 1
                        cand_links.append(((sc - other_sc) + 2.5 * float(feats.dense_feats[i, 40]), title_t, b_url, max(0.25 if is_strong_book_a else 0.05, p_a)))
        cand_links.sort(key=lambda x: -x[0])
        for _, title_t, b_url, p_a in cand_links[:20]:
            if b_url not in seen_urls:
                seen_urls.add(b_url)
                books.append({"name": title_t, "url": b_url, "probability": round(min(0.999, p_a), 4)})

    return {
        "books": books,
        "top1_strict_books_count": strict_hit_count,
        "pred_page_type": pred_pt,
    }


def verify_cross_chapter_differential_py(
    soup1: BeautifulSoup,
    soup2: BeautifulSoup,
    candidate_selectors: Sequence[str],
) -> Dict[str, Any]:
    """Two-Chapter Differential Invariant Verifier (solves outer wrapper `#skrollr-body` vs `#page-content`).

    True chapter prose selectors produce abundant story CJK on BOTH Chapter 1 and Chapter 2 while exhibiting
    low cross-chapter invariant line/edge overlap (`< 25%`). Outer wrappers that include header menus or
    sidebar recommended-book lists exhibit repeating fixed lines across chapters and are automatically stripped
    or drilled down to the pure inner selector!
    """
    evals: List[Dict[str, Any]] = []
    seen: Set[str] = set()
    for sel in candidate_selectors:
        if not sel or sel in seen:
            continue
        seen.add(sel)
        try:
            m1_els = soup1.select(sel)
            m2_els = soup2.select(sel)
        except Exception:
            continue
        if not m1_els or not m2_els:
            continue
        el1, el2 = m1_els[0], m2_els[0]
        if not isinstance(el1, Tag) or not isinstance(el2, Tag):
            continue
        m1 = evaluate_container_narrative_metrics(el1)
        m2 = evaluate_container_narrative_metrics(el2)
        if m1["total_cjk"] < 80 or m2["total_cjk"] < 80:
            continue

        p1: List[str] = m1["paragraphs"]
        p2: List[str] = m2["paragraphs"]
        set1 = {ln for ln in p1 if len(ln) >= 5}
        shared_lines = {ln for ln in p2 if len(ln) >= 5 and ln in set1}
        shared_cjk_2 = sum(len(CJK_RE.findall(ln)) for ln in p2 if ln in shared_lines)
        char_overlap = float(shared_cjk_2) / float(max(1, m2["total_cjk"]))

        edge1 = {ln for ln in (p1[:3] + p1[-3:]) if len(ln) >= 4}
        edge2 = [ln for ln in (p2[:3] + p2[-3:]) if len(ln) >= 4]
        edge_overlap = (sum(1 for ln in edge2 if ln in edge1) / float(max(1, len(edge2)))) if edge2 else 0.0

        unique_cjk_1 = max(0, m1["total_cjk"] - sum(len(CJK_RE.findall(ln)) for ln in p1 if ln in shared_lines))
        unique_cjk_2 = max(0, m2["total_cjk"] - shared_cjk_2)
        if unique_cjk_1 < 70 or unique_cjk_2 < 70:
            continue

        evals.append({
            "selector": sel,
            "el1": el1,
            "el2": el2,
            "unique_cjk_1": unique_cjk_1,
            "unique_cjk_2": unique_cjk_2,
            "nar_cjk_2": m2["narrative_cjk"],
            "char_overlap": char_overlap,
            "edge_overlap": edge_overlap,
            "noise_avg": 0.5 * (m1["wrapper_noise_ratio"] + m2["wrapper_noise_ratio"]),
            "shared_lines": shared_lines,
        })

    if not evals:
        return {"verified": False, "best_selector": None, "shared_boilerplate_lines": set()}

    max_unique_2 = max(1, max(e["unique_cjk_2"] for e in evals))
    best_e: Optional[Dict[str, Any]] = None
    best_sc = -1e9
    for rank_idx, e in enumerate(evals):
        # Check if `e.el2` wraps a cleaner inner selector in `evals` with lower cross-chapter overlap or lower noise
        wraps_cleaner = False
        for other in evals:
            if other is e:
                continue
            if e["el2"] in other["el2"].parents and other["unique_cjk_2"] >= int(e["unique_cjk_2"] * 0.75):
                if (
                    other["char_overlap"] + 0.01 < e["char_overlap"]
                    or other["edge_overlap"] + 0.05 < e["edge_overlap"]
                    or other["noise_avg"] + 0.015 < e["noise_avg"]
                ):
                    wraps_cleaner = True
                    break

        over_25_pen = 5.0 if e["char_overlap"] >= 0.25 else 0.0
        wrap_pen = 3.0 if wraps_cleaner else 0.0
        ret = float(e["unique_cjk_2"]) / float(max_unique_2)
        sc = (
            2.8 * ret
            - 5.5 * e["char_overlap"]
            - 2.2 * e["edge_overlap"]
            - 3.5 * e["noise_avg"]
            - 0.12 * float(rank_idx)
            - over_25_pen
            - wrap_pen
        )
        if sc > best_sc:
            best_sc = sc
            best_e = e

    if best_e is None or best_e["char_overlap"] >= 0.45:
        return {"verified": False, "best_selector": None, "shared_boilerplate_lines": set()}

    return {
        "verified": best_e["char_overlap"] < 0.25,
        "best_selector": best_e["selector"],
        "char_overlap": round(best_e["char_overlap"], 4),
        "edge_overlap": round(best_e["edge_overlap"], 4),
        "shared_boilerplate_lines": best_e["shared_lines"],
    }
