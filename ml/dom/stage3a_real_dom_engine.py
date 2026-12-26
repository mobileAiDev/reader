"""Stage 3A Real-Web Deterministic Multi-Page DOM Diff & Lightweight Rule Inducer (`<500KB`).

Replaces synthetic f-string HTML training with real-world HTML structure analysis:
1. Handles real Chinese novel layouts: both `<div id="content">文本<br><br>文本</div>` raw TextNode
   containers AND `<p>`/`<div>`-wrapped paragraphs, plus real 200-2,000+ node DOM trees.
2. Full HTML tag vocabulary including `<form>`, `<input>`, `<button>`, `<select>` for `SEARCH_FORM`
   rule induction (`action`, `method`, query parameter `name`, and submit selector).
3. Multi-Page DOM Diff Boilerplate Subtraction (`induce_site_rules_from_html_chain`):
   - Compares 2-3 chapter pages (including `_2.html` same-chapter pagination subpages) from the
     same site to subtract invariant site boilerplate (navbars, sidebars, fixed ad links) and isolate
     the true `CONTENT_BODY`, `CHAPTER_TITLE`, `SAME_CHAPTER_NEXT_PAGE`, and `NEXT_CHAPTER` selectors!
   - Analyzes real TOC pages to separate ascending main `TOC_CHAPTER_LINK` lists (`>=8` sequential links)
     from top-of-page reverse `TOC_LATEST_DECOY` blocks (`<=12` descending latest links).
4. Zero `data-gt-role` cheating: operates 100% on raw, unmodified HTML.
"""

from __future__ import annotations

from collections import Counter
from dataclasses import asdict, dataclass
import math
import re
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple
from urllib.parse import ParseResult, urljoin as _raw_urljoin, urlparse as _raw_urlparse


def urljoin(base: str, url: str) -> str:
    try:
        return _raw_urljoin(base, url)
    except ValueError:
        return url


def urlparse(url: str) -> ParseResult:
    try:
        return _raw_urlparse(url)
    except ValueError:
        return ParseResult("", "", url.split("?", 1)[0].split("#", 1)[0], "", "", "")

from bs4 import BeautifulSoup, NavigableString, Tag

STAGE3A_TAG_VOCAB: Tuple[str, ...] = (
    "other", "div", "section", "article", "main", "p", "span", "a", "h1", "h2",
    "h3", "h4", "ul", "ol", "li", "dl", "dt", "dd", "table", "tr", "td",
    "img", "meta", "form", "input", "button", "select", "label", "header", "footer", "nav", "option",
)
STAGE3A_TAG_TO_ID: Dict[str, int] = {t: i for i, t in enumerate(STAGE3A_TAG_VOCAB)}

CJK_RE = re.compile(r"[\u4e00-\u9fff]")
SENT_PUNCT_RE = re.compile(r"[，。！？：；“”‘’…—]")
CHAPTER_TITLE_RE = re.compile(
    r"(?:第\s*[零〇一二两兩三四五六七八九十百千万萬\d]+\s*[章节節回话話篇集卷幕]|"
    r"^\s*【?\d{1,5}】?(?:[\.、:：\-\s_]+\S+|\s*$)|"
    r"^\s*[零〇一二两兩三四五六七八九十百千]{1,6}[、\.：:\s]\s*\S+|"
    r"^\s*(?:楔子|序章|序言|引子|尾声|尾聲|终章|終章|大结局|大結局|番外)\b)"
)
LOOKALIKE_NEXT_NORM_RE = re.compile(r"[—ー－﹣↓→»›>]+")
SAME_CHAPTER_NEXT_TEXT_RE = re.compile(
    r"^(?:下一[页頁]|下[页頁]|下一[页頁]\s*[\(（\[]?\d+\s*/\s*\d+[\)）\]]?|第\s*[1-9]\d*\s*[页頁])$"
)
NEXT_CHAPTER_TEXT_RE = re.compile(r"^(?:下一[章节回篇]|后一章|下章)$")
PREV_CHAPTER_TEXT_RE = re.compile(r"^(?:上一[章节回篇页頁]|前一章|上章|上[页頁])$")
SUBPAGE_HREF_RE = re.compile(
    r"(?:_(?:[1-9]|[1-3]\d)\.s?html?|-(?:[1-9]|[1-3]\d)\.s?html?|[?&](?:page|p|pg|pagenum)=(?:[2-9]|[1-3]\d)\b|/\d+/\d{4,}/(?:[2-9]|1\d)/?$)",
    re.IGNORECASE,
)
VIEW_ALL_TOC_TEXT_RE = re.compile(
    r"(?:(?:查看|展开|进入|阅读|点击).{0,6}(?:全部|完整|所有|更多)?(?:目录|章节|目錄|章節)|(?:全部|完整|所有|更多)(?:章节|目录|章節|目錄)|作品(?:目录|目錄)|章节目录|章節目錄|目录列表|完整目录|展开全部)",
    re.IGNORECASE,
)
VIEW_ALL_TOC_HREF_RE = re.compile(
    r"(?:/all\.s?html?$|/catalog(?:/\w+)?/?(?:\.s?html?)?$|/chapterlist(?:/\w+)?/?(?:\.s?html?)?$|/chapters(?:/\w+)?/?(?:\.s?html?)?$|/mulu(?:/\w+)?/?(?:\.s?html?)?$|/dir/?$|/more\.s?html?$|/list(?:[_-]1)?\.s?html?$|/list/?$)",
    re.IGNORECASE,
)
TOC_NEXT_PAGE_TEXT_RE = re.compile(r"^(?:下一[页頁]|下[页頁]|后一[页頁]|下\d+[页頁章])$")
TOC_LAST_PAGE_TEXT_RE = re.compile(r"^(?:尾[页頁]|末[页頁]|最后一[页頁])$")
NEXT_ATTR_ID_RE = re.compile(r"(?:^|[\s_-])(?:pb_next|pt_next|next_url|linknext|a_next|nextpage)(?:$|[\s_-])", re.IGNORECASE)
BOOK_CARD_HREF_RE = re.compile(
    r"(?!/(?:tag|tags|author|writer|top|rank|fenlei|sort|category)/)"
    r"/(?:book|books|wapbook|shu|shuku|xs|novel|info|html|biquge|du|read|kan|xiaoshuo|txt)(?:[/_-]?\w*\d+|/[A-Za-z0-9_-]{3,})|/\d+_\d+/?(?:\.s?html?)?$|^/\d{2,8}/?$",
    re.IGNORECASE,
)
BOOK_INTRO_ATTR_RE = re.compile(
    r"(?:^|[\s_-])(?:book[-_]?intro|book[-_]?info|synopsis|intro|hotbook|hotlist|sitembox|tuibook|tuijian|recommend[-_]?box|related[-_]?book)(?:$|[\s_-])",
    re.IGNORECASE,
)
TOC_NAV_NOISE_RE = re.compile(
    r"^(?:[↓↑\s]*(?:直达|跳转).{0,8}(?:底部|顶部|末尾)|返回顶部|开始阅读|立即阅读|点击阅读|加入书[架签]|放入书架|推荐本书|点击收藏|投推荐票|章节目录|全部章节|完整目录|查看目录|查看完整目录|阅读记录|下载txt|txt下载|电子书下载|目录|首页|推荐|收藏|写作|我的|书库|排行|排行榜|分类|完本|完结|新书|登录|注册|书架|男频|女频|短剧|电影|电视剧|小说|同人|玄幻|奇幻|武侠|仙侠|都市|历史|科幻|悬疑|军事|网络小说|现实)$",
    re.IGNORECASE,
)
INLINE_COMMENT_WIDGET_ATTR_RE = re.compile(
    r"(?:cosplay[-_]?preview|passage[-_]?cosplay|review[-_]?count|comment[-_]?count|tsukkomi|para[-_]?comment)",
    re.IGNORECASE,
)
INLINE_BADGE_ATTR_RE = re.compile(r"(?:^|[\s_-])(?:num|num-active|badge|comment-num)(?:$|[\s_-])", re.IGNORECASE)
INLINE_NAV_BAR_TEXT_RE = re.compile(
    r"^(?:上一[章页节回篇]|下一[章页节回篇]|返回目录|章节目录|加入书[架签]|推荐本书|内容报错|更新慢了|书架|[|\s/·\-—【】\[\]()（）])+$",
    re.IGNORECASE,
)
INLINE_WATERMARK_SPAN_RE = re.compile(
    r"(?:www\.|https?://|\.[a-z]{2,4}\b|记住本站|最新网址|笔趣阁|小说网|中文网|文学网|读书网|无弹窗|手机阅读|请收藏)",
    re.IGNORECASE,
)
WRAPPER_NOISE_LINE_RE = re.compile(
    r"(?:首页|书库|排行榜|热门推荐|相关推荐|猜你喜欢|最新完结|作品集|版权所有|Copyright|"
    r"加入书架|投推荐票|直达底部|返回目录|上一章|下一章|上一页|下一页|章节目录|最新章节|"
    r"热门小说|新书推荐|友情链接|本站所有小说|ICP备|作者版权投诉快速通道)",
    re.IGNORECASE,
)
NON_NOVEL_HIJACK_RE = re.compile(
    r"(?:砂砾泵|渣浆泵|潜水泵|机械有限公司|全国咨询热线|立即播放|在线观看-全集高清|正在播放|"
    r"努努影院|APK下载|安卓版下载|手游下载|游戏大小[:：]|软件大小[:：]|"
    r"书籍类型[:：]\s*(?:ZIP|RAR|TXT)|格式[:：]\s*(?:azw3|epub|mobi|rar|zip)|"
    r"文件大小[:：]\s*\d+(?:\.\d+)?\s*(?:MB|KB|GB)|360手机先赔|国家社科基金|博士生导师|"
    r"开云网页版|开云体育|开云online|智能流程工作台|本地部署大模型|排烟防火阀|章节导读与内容索引|"
    r"全国商品可追溯|商品追溯码|股票配资|股指配资|免费配资)",
    re.IGNORECASE,
)
HIDDEN_STYLE_DECL_RE = re.compile(
    r"(?:display\s*:\s*none|visibility\s*:\s*hidden|opacity\s*:\s*0(?![.0-9])|"
    r"font-size\s*:\s*0(?:px|pt|em|rem|%)?(?![0-9])|text-indent\s*:\s*-\d{3,}|"
    r"(?:left|top)\s*:\s*-\d{3,}|max-height\s*:\s*0(?![.0-9])|transform\s*:\s*scale\s*\(\s*0\s*\)|"
    r"color\s*:\s*(?:transparent|rgba\([^)]*,\s*0(?:\.0+)?\s*\)))",
    re.IGNORECASE,
)
CSS_HIDDEN_RULE_RE = re.compile(r"([.#][A-Za-z_][A-Za-z0-9_-]{1,40})\s*\{([^}]{1,260})\}")


def normalize_nav_label(text: str) -> str:
    if not text:
        return ""
    s = re.sub(r"\s+", "", text.strip())
    # Defeat Unicode visual spoofing like "下—页", "下ー页", "↓一页"
    s = re.sub(r"^下[—ー－﹣]+(?=[页頁章])", "下一", s)
    s = re.sub(r"^[↓→»›>]+\s*一(?=[页頁])", "下一", s)
    return LOOKALIKE_NEXT_NORM_RE.sub("", s)


def extract_subpage_index(url_or_path: str) -> int:
    """Return 0 for un-suffixed base chapter page (`12345.html`), or `k >= 1` for explicit subpage (`_1.html`, `_2.html`, `/2/`, `?page=2`)."""
    if not url_or_path:
        return 0
    raw = url_or_path.strip()
    q_part = raw.split("?", 1)[1].split("#", 1)[0] if "?" in raw else ""
    p_part = raw.split("?", 1)[0].split("#", 1)[0]
    if q_part:
        m_q = re.search(r"(?:^|&)(?:page|p|pg|pagenum)=([1-9]\d?)\b", q_part, re.IGNORECASE)
        if m_q:
            return int(m_q.group(1))
    m_dir = re.search(r"/\d+/\d{4,}/([2-9]|1\d)/?$", p_part, re.IGNORECASE)
    if m_dir:
        return int(m_dir.group(1))
    m_file = re.search(r"(?:_|-)([1-9]|[1-3]\d)(?=\.s?html?$)", p_part, re.IGNORECASE)
    if m_file:
        return int(m_file.group(1))
    return 0


def strip_subpage_stem(url_path: str) -> str:
    if not url_path:
        return ""
    p = url_path.split("?", 1)[0].split("#", 1)[0]
    p = re.sub(r"(?:_|-)([1-9]|[1-3]\d)(?=\.s?html?$)", "", p, flags=re.IGNORECASE)
    p = re.sub(r"(/\d+/\d{4,})/(?:[2-9]|1\d)/?$", r"\1", p, flags=re.IGNORECASE)
    p = re.sub(r"(?:/index)?\.s?html?$", "", p, flags=re.IGNORECASE)
    return p.rstrip("/")


def is_forward_subpage_link(page_url: str, full_href: str, anchor_text: str = "") -> bool:
    norm_txt = normalize_nav_label(anchor_text)
    if PREV_CHAPTER_TEXT_RE.match(norm_txt) or "上一" in norm_txt or "上页" in norm_txt:
        return False
    if (
        anchor_text
        and CHAPTER_TITLE_RE.search(anchor_text)
        and "页" not in anchor_text
        and "頁" not in anchor_text
        and "小节" not in anchor_text
    ):
        return False
    if not full_href or not SUBPAGE_HREF_RE.search(full_href):
        return False
    cand_idx = extract_subpage_index(full_href)
    if cand_idx < 1:
        return False
    if not page_url:
        return cand_idx >= 2 and not NEXT_CHAPTER_TEXT_RE.match(norm_txt)
    p_path = urlparse(page_url).path
    h_path = urlparse(full_href).path
    cur_idx = extract_subpage_index(page_url)
    if cand_idx <= cur_idx:
        return False
    p_stem = strip_subpage_stem(p_path)
    h_stem = strip_subpage_stem(h_path)
    if not p_stem or not h_stem or p_stem != h_stem:
        return False
    # Strict guard when anchor explicitly says "下一章" (prevents `read_15->read_16`, `4-26197-15->16`, `12_14->12_15` FPs):
    if NEXT_CHAPTER_TEXT_RE.match(norm_txt):
        stem_leaf = p_stem.rsplit("/", 1)[-1]
        if not re.search(r"_[1-6]\.s?html?$", h_path, re.IGNORECASE):
            return False
        has_valid_ch_stem = bool(re.search(r"\d{4,}$", stem_leaf)) or (
            cur_idx == 0 and stem_leaf.isdigit() and len([s for s in p_stem.split("/") if s]) >= 2
        )
        if not has_valid_ch_stem:
            return False
        if cur_idx == 0:
            return cand_idx in (1, 2)
        return cur_idx <= 5 and cand_idx == cur_idx + 1
    if cur_idx == 0:
        # Base page (`12345.html`) -> next subpage must be `_1` (0-based) or `_2` (1-based)!
        return cand_idx in (1, 2)
    # Already on subpage `cur_idx >= 1`: next subpage must step forward by +1 (or +2 max)
    if cand_idx > cur_idx + 2:
        return False
    return True


BLOCKED_CHALLENGE_RE = re.compile(
    r"(?:checking your browser|cf-browser-verification|just a moment|502 bad gateway|"
    r"403 forbidden|404 not found|请完成人机验证|访问过于频繁|enable javascript and cookies to continue)",
    re.IGNORECASE,
)


def build_clean_soup(html_doc: str) -> BeautifulSoup:
    soup = BeautifulSoup(html_doc, "lxml")
    # 1. Before removing `<style>`, harvest any CSS class/id selectors declared hidden by anti-theft stylesheets!
    hidden_classes: Set[str] = set()
    hidden_ids: Set[str] = set()
    for st_tag in soup.find_all("style"):
        css_txt = st_tag.get_text(" ", strip=True)
        for m in CSS_HIDDEN_RULE_RE.finditer(css_txt):
            sel_tok, decl = m.group(1), m.group(2)
            if HIDDEN_STYLE_DECL_RE.search(decl):
                if sel_tok.startswith("."):
                    hidden_classes.add(sel_tok[1:].lower())
                elif sel_tok.startswith("#"):
                    hidden_ids.add(sel_tok[1:].lower())

    for bad in soup.find_all(["script", "style", "noscript", "svg", "iframe", "canvas", "template"]):
        bad.decompose()
    for el in list(soup.find_all(True)):
        if not isinstance(el, Tag) or el.attrs is None:
            continue
        if "hidden" in el.attrs or (
            (el.name or "").lower() == "input" and str(el.attrs.get("type") or "").lower() == "hidden"
        ):
            el.decompose()
            continue
        eid = str(el.attrs.get("id") or "").strip().lower()
        if eid and eid in hidden_ids:
            el.decompose()
            continue
        raw_cls = el.attrs.get("class") or []
        cls_list = raw_cls if isinstance(raw_cls, list) else str(raw_cls).split()
        if hidden_classes and any(str(c).lower() in hidden_classes for c in cls_list):
            el.decompose()
            continue
        st = re.sub(r"\s+", "", str(el.attrs.get("style") or "").lower())
        if st and HIDDEN_STYLE_DECL_RE.search(st):
            # Protect outer body wrapper that sets `font-size:0` only to remove inline-block gaps while child `<p>` restores font-size
            if "font-size:0" in st and "display:none" not in st and el.find(["p", "div"]):
                continue
            el.decompose()
    return soup


def _is_stable_css_token(tok: str) -> bool:
    if not tok or len(tok) < 2 or len(tok) > 32:
        return False
    if tok[0].isdigit():
        return False
    digits = sum(1 for c in tok if c.isdigit())
    if digits >= 4 or re.match(r"^[a-z]{1,2}[0-9a-f]{4,}$", tok, re.IGNORECASE):
        return False
    return bool(re.match(r"^[A-Za-z][A-Za-z0-9_\-]*$", tok))


def build_element_selector(el: Tag) -> str:
    """Build a stable CSS selector (or structural path fallback) for a real DOM element."""
    el_id = str(el.attrs.get("id") or "").strip()
    if _is_stable_css_token(el_id):
        return f"#{el_id}"

    raw_cls = el.attrs.get("class") or []
    cls_list = raw_cls if isinstance(raw_cls, list) else str(raw_cls).split()
    stable_cls = [c for c in cls_list if _is_stable_css_token(c)]
    if stable_cls:
        return f"{el.name}.{stable_cls[0]}"

    chain: List[str] = [el.name]
    cur: Optional[Tag] = el.parent if isinstance(el.parent, Tag) else None
    steps = 0
    while cur is not None and cur.name not in ("[document]", "html", "body") and steps < 3:
        pid = str(cur.attrs.get("id") or "").strip()
        if _is_stable_css_token(pid):
            chain.append(f"#{pid}")
            return " > ".join(reversed(chain))
        p_raw_cls = cur.attrs.get("class") or []
        p_cls = [c for c in (p_raw_cls if isinstance(p_raw_cls, list) else str(p_raw_cls).split()) if _is_stable_css_token(c)]
        if p_cls:
            chain.append(f"{cur.name}.{p_cls[0]}")
            return " > ".join(reversed(chain))
        chain.append(cur.name)
        cur = cur.parent if isinstance(cur.parent, Tag) else None
        steps += 1
    return " > ".join(reversed(chain))


def extract_clean_paragraphs_from_container(container: Tag) -> List[str]:
    """Extract clean paragraphs from BOTH `<p>`-wrapped AND `@textNodes` (`<div>text<br><span>watermark</span>text</div>`) containers."""
    clone = BeautifulSoup(str(container), "lxml")
    for nav_el in list(clone.find_all(["nav", "header", "footer", "select", "textarea", "form", "button"])):
        nav_el.decompose()
    for ui_el in list(clone.find_all(True)):
        if not isinstance(ui_el, Tag) or getattr(ui_el, "attrs", None) is None:
            continue
        raw_c = ui_el.attrs.get("class") or []
        c_str = " ".join(raw_c) if isinstance(raw_c, list) else str(raw_c)
        attr_ui = f"{ui_el.attrs.get('id', '')} {c_str}"
        if INLINE_COMMENT_WIDGET_ATTR_RE.search(attr_ui):
            ui_el.decompose()
            continue
        if (ui_el.name or "").lower() in ("i", "sup", "span") and INLINE_BADGE_ATTR_RE.search(c_str):
            b_txt = ui_el.get_text(strip=True)
            if b_txt.isdigit() and len(b_txt) <= 6:
                ui_el.decompose()
    # Check if container is primarily a `@textNodes` (`<br>`-separated direct text) block where short inline `<span>/<font>/<i>` inject watermarks!
    root_el = clone.find(True) or clone
    direct_txt_cjk = sum(
        len(CJK_RE.findall(str(ch)))
        for ch in getattr(root_el, "children", ())
        if isinstance(ch, NavigableString)
    )
    has_many_brs = len(clone.find_all("br")) >= 4 and direct_txt_cjk >= 120
    for sub in list(clone.find_all(["div", "p", "ul", "span", "font", "i", "em", "cite", "dfn", "b", "strong"])):
        if sub is clone or sub is root_el or getattr(sub, "attrs", None) is None:
            continue
        sub_txt = sub.get_text(" ", strip=True)
        if not sub_txt or len(sub_txt) > 95:
            continue
        sub_links = sub.find_all("a", href=True)
        if INLINE_NAV_BAR_TEXT_RE.match(sub_txt):
            sub.decompose()
        elif len(sub_links) >= 2:
            link_len = sum(len(a.get_text(" ", strip=True)) for a in sub_links)
            if link_len >= len(sub_txt.replace(" ", "")) * 0.72:
                sub.decompose()
        elif has_many_brs and (sub.name or "").lower() in ("span", "font", "i", "cite", "dfn") and INLINE_WATERMARK_SPAN_RE.search(sub_txt):
            sub.decompose()
        elif len(sub_links) >= 2:
            link_len = sum(len(a.get_text(" ", strip=True)) for a in sub_links)
            if link_len >= len(sub_txt.replace(" ", "")) * 0.72:
                sub.decompose()
    for br in clone.find_all("br"):
        br.replace_with("\n")
    for blk in clone.find_all(["p", "div", "li", "tr", "h1", "h2", "h3"]):
        blk.insert_before("\n")
        blk.insert_after("\n")
    raw_text = re.sub(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]+", "", clone.get_text())
    lines = [re.sub(r"[ \t\u3000]+", " ", ln).strip() for ln in raw_text.splitlines()]
    return [ln for ln in lines if ln]


def extract_book_title_from_anchor(a_el: Tag) -> str:
    """Extract clean book title from `<a>`, including mobile card-wrapping `<a><h3>Title</h3><p>Intro...</p></a>`."""
    for h_tag in a_el.find_all(["h1", "h2", "h3", "h4", "strong", "b"]):
        ht = h_tag.get_text(" ", strip=True)
        if 1 <= len(ht) <= 40 and not CHAPTER_TITLE_RE.search(ht):
            return ht
    lines = [ln.strip() for ln in a_el.get_text("\n", strip=True).splitlines() if ln.strip()]
    if not lines:
        return ""
    first = lines[0]
    if len(first) <= 40:
        return first
    parts = first.split()
    if parts and 1 <= len(parts[0]) <= 32:
        return parts[0]
    return first[:36].strip()


def evaluate_container_narrative_metrics(container: Tag) -> Dict[str, Any]:
    """Compute pure story `narrative_cjk` and `wrapper_noise_ratio` on an extracted DOM container.

    100% isomorphic with Kotlin `DomPageFeaturizer.evaluateContainerNarrativeMetrics`:
    - `narrative_cjk`: sum of CJK chars in lines with `len >= 14`, `cjk >= 8`, `>= 1` Chinese sentence
      punctuation (`，。！？：；“”‘’…—`), and zero `WRAPPER_NOISE_LINE_RE` nav/recommendation keywords.
    - `wrapper_noise_ratio`: share of non-story / menu / recommended-book / link-heavy CJK inside the container.
    """
    paras = extract_clean_paragraphs_from_container(container)
    total_cjk = 0
    narrative_cjk = 0
    noise_line_cjk = 0
    punct_chars = 0
    n_lines = len(paras)

    for idx, ln in enumerate(paras):
        cjk = len(CJK_RE.findall(ln))
        punct = len(SENT_PUNCT_RE.findall(ln))
        total_cjk += cjk
        punct_chars += punct
        is_raw_noise_kw = WRAPPER_NOISE_LINE_RE.search(ln) is not None
        is_hard_footer_kw = (
            "Copyright" in ln or "ICP备" in ln or "本站所有小说" in ln or "作者版权投诉快速通道" in ln
        )
        is_noise_kw = is_raw_noise_kw and (len(ln) <= 34 or punct == 0 or is_hard_footer_kw)
        has_url_token = "http://" in ln or "https://" in ln or "www." in ln
        is_short_dialogue_or_sent = (
            cjk >= 3
            and punct >= 1
            and not has_url_token
            and ("“" in ln or "”" in ln or "？" in ln or "！" in ln or ln.endswith(("。", "？", "！", "”", "…")))
        )
        is_pure_story = (
            not is_noise_kw
            and not has_url_token
            and punct >= 1
            and ((len(ln) >= 14 and cjk >= 8) or is_short_dialogue_or_sent)
        )
        if is_pure_story:
            narrative_cjk += cjk
        else:
            is_edge = idx < 3 or idx >= n_lines - 5
            if is_noise_kw:
                noise_line_cjk += int(cjk * (1.5 if is_edge else 1.15)) + 6
            elif punct == 0 and len(ln) >= 4:
                if not (idx == 0 and len(ln) <= 45 and CHAPTER_TITLE_RE.search(ln) is not None):
                    noise_line_cjk += cjk

    links = container.find_all("a", href=True)
    raw_link_cjk = sum(len(CJK_RE.findall(a.get_text(" ", strip=True))) for a in links[:120])
    denom = max(1.0, float(total_cjk + raw_link_cjk))
    wrapper_noise_ratio = min(1.0, float(noise_line_cjk + 0.85 * raw_link_cjk) / denom)
    return {
        "paragraphs": paras,
        "total_cjk": total_cjk,
        "narrative_cjk": narrative_cjk,
        "punct_chars": punct_chars,
        "raw_link_cjk": raw_link_cjk,
        "wrapper_noise_ratio": wrapper_noise_ratio,
    }


def score_chapter_body_candidates(soup: BeautifulSoup) -> List[Tuple[float, Tag, Dict[str, Any]]]:
    """Score real DOM containers for chapter prose while rejecting outer wrappers (`div.main` / `#skrollr-body`)
    that wrap header menus or bottom recommendation lists around a cleaner inner story container.
    """
    prelim: List[Tuple[Tag, Dict[str, Any]]] = []
    for el in soup.find_all(["div", "article", "section", "main", "td", "pre"]):
        attr_id_cls = f"{el.attrs.get('id', '')} {' '.join(el.attrs.get('class', [])) if isinstance(el.attrs.get('class'), list) else el.attrs.get('class', '')}"
        if BOOK_INTRO_ATTR_RE.search(str(attr_id_cls)):
            continue
        full_txt = el.get_text(" ", strip=True)
        t_len = len(full_txt)
        if t_len < 140:
            continue
        cjk_n = len(CJK_RE.findall(full_txt))
        if cjk_n < 100:
            continue
        punct_n = len(SENT_PUNCT_RE.findall(full_txt))
        links = el.find_all("a")
        link_txt_len = sum(len(a.get_text(strip=True)) for a in links)
        link_density = link_txt_len / float(max(1, t_len))
        if link_density > 0.35:
            continue

        direct_text_len = sum(
            len(str(node).strip())
            for node in el.children
            if isinstance(node, NavigableString) and str(node).strip()
        )
        all_p_text_len = sum(len(p.get_text(strip=True)) for p in el.find_all("p"))
        br_count = len(el.find_all("br"))
        local_ownership = min(1.0, (direct_text_len + all_p_text_len) / float(max(1, t_len)))
        if local_ownership < 0.12 and br_count == 0 and punct_n < 6:
            continue

        m = evaluate_container_narrative_metrics(el)
        if m["narrative_cjk"] < 60 and cjk_n < 140:
            continue
        prelim.append(
            (
                el,
                {
                    "selector": build_element_selector(el),
                    "cjk_chars": m["total_cjk"],
                    "raw_cjk_chars": cjk_n,
                    "narrative_cjk": m["narrative_cjk"],
                    "punct_count": m["punct_chars"],
                    "link_density": round(link_density, 4),
                    "wrapper_noise_ratio": round(m["wrapper_noise_ratio"], 4),
                    "raw_link_cjk": m["raw_link_cjk"],
                    "local_ownership": round(local_ownership, 4),
                    "direct_text_len": direct_text_len,
                    "br_count": br_count,
                },
            )
        )

    ranked: List[Tuple[float, Tag, Dict[str, Any]]] = []
    for el, info in prelim:
        nar_cjk = info["narrative_cjk"]
        noise_r = info["wrapper_noise_ratio"]
        # Check if `el` wraps ANY strict descendant container that preserves >= 75% of `narrative_cjk`
        # with lower wrapper noise or zero pure-wrapper direct text!
        wraps_cleaner_inner = False
        for inner_el, inner_info in prelim:
            if inner_el is el:
                continue
            if el in inner_el.parents:
                preserves_story = inner_info["narrative_cjk"] >= max(80, int(nar_cjk * 0.75)) or (
                    nar_cjk < 80 and inner_info["cjk_chars"] >= int(info["cjk_chars"] * 0.82)
                )
                cleaner_inner = (
                    inner_info["wrapper_noise_ratio"] + 0.012 < noise_r
                    or inner_info["raw_link_cjk"] + 4 < info["raw_link_cjk"]
                    or info["direct_text_len"] < 40
                )
                if preserves_story and cleaner_inner:
                    wraps_cleaner_inner = True
                    break
        if wraps_cleaner_inner:
            continue

        eff_cjk = nar_cjk if nar_cjk >= 80 else info["cjk_chars"]
        score = (
            math.log1p(eff_cjk) * 3.4
            + min(0.25, info["punct_count"] / float(max(1, info["cjk_chars"]))) * 18.0
            + info["local_ownership"] * 6.0
            - noise_r * 24.0
            - info["link_density"] * 16.0
        )
        ranked.append((score, el, info))

    ranked.sort(key=lambda x: -x[0])
    return ranked


def classify_real_page_type(html_doc: str) -> str:
    """Lightweight `<50KB` deterministic 6-class page classifier on real wild HTML."""
    soup = build_clean_soup(html_doc)
    body_txt = soup.get_text(" ", strip=True)
    if len(body_txt) < 500 and BLOCKED_CHALLENGE_RE.search(body_txt):
        return "BLOCKED_OR_ERROR"

    body_cands = score_chapter_body_candidates(soup)
    has_next_nav = any(
        NEXT_CHAPTER_TEXT_RE.match(a.get_text(strip=True)) or SAME_CHAPTER_NEXT_TEXT_RE.match(a.get_text(strip=True))
        for a in soup.find_all("a")
    )
    if (
        body_cands
        and (
            (has_next_nav and body_cands[0][2]["cjk_chars"] >= 140)
            or (body_cands[0][2]["cjk_chars"] >= 280 and body_cands[0][2]["punct_count"] >= 12)
        )
    ):
        return "CHAPTER_CONTENT"

    ch_links = [
        a for a in soup.find_all("a", href=True)
        if CHAPTER_TITLE_RE.search(a.get_text(strip=True))
    ]
    if len(ch_links) >= 12:
        return "TOC"

    forms = soup.find_all("form")
    text_inputs = [
        inp for inp in soup.find_all("input")
        if str(inp.attrs.get("type") or "text").lower() in ("text", "search", "")
    ]
    if len(ch_links) >= 4:
        return "BOOK_DETAIL"
    if forms and text_inputs and len(body_txt) < 1800 and not body_cands:
        return "SEARCH_FORM"
    if len(soup.find_all("a", href=True)) >= 8:
        return "SEARCH_RESULT"
    return "BOOK_DETAIL"


@dataclass
class ExtractedChapterResult:
    title: str
    paragraphs: List[str]
    container_selector: Optional[str]
    boilerplate_removed: List[str]


@dataclass
class InducedSiteRulePack:
    domain: str
    content_body_selector: Optional[str]
    inline_noise_exclude_selectors: List[str]
    chapter_title_selector: Optional[str]
    next_chapter_selector_or_text: Optional[str]
    same_chapter_next_page_cue: Optional[str]
    toc_chapter_list_selector: Optional[str]
    toc_latest_decoy_selector: Optional[str]
    search_form_spec: Optional[Dict[str, str]]
    verified_multi_page_diff: bool
    extracted_sample_chars: List[int]

    def to_dict(self) -> Dict[str, Any]:
        return asdict(self)


def induce_search_form_spec(soup: BeautifulSoup, base_url: str = "") -> Optional[Dict[str, str]]:
    for form in soup.find_all("form"):
        for inp in form.find_all("input"):
            itype = str(inp.attrs.get("type") or "text").lower()
            iname = str(inp.attrs.get("name") or "").strip()
            if itype in ("text", "search", "") and iname:
                action = str(form.attrs.get("action") or "").strip()
                full_action = urljoin(base_url, action) if base_url and action else action
                method = str(form.attrs.get("method") or "GET").upper()
                return {
                    "form_selector": build_element_selector(form),
                    "action": full_action,
                    "method": method,
                    "query_param": iname,
                }
    return None


def induce_toc_selectors(toc_html: str) -> Tuple[Optional[str], Optional[str]]:
    """Separate main ascending TOC chapter list from top-of-page reverse latest-chapter decoy block."""
    soup = build_clean_soup(toc_html)
    container_groups: List[Tuple[Tag, List[Tag]]] = []
    seen_containers: Set[int] = set()

    for container in soup.find_all(["dl", "ul", "ol", "table", "div", "section"]):
        if id(container) in seen_containers:
            continue
        links = [
            a for a in container.find_all("a", href=True)
            if CHAPTER_TITLE_RE.search(a.get_text(strip=True))
            and (
                a.find_parent(["dl", "ul", "ol", "table", "div", "section"]) == container
                or (a.parent is not None and a.parent.parent == container)
            )
        ]
        if len(links) >= 3:
            seen_containers.add(id(container))
            container_groups.append((container, links))

    if not container_groups:
        return None, None

    main_cont, main_links = max(container_groups, key=lambda pair: len(pair[1]))
    main_sel = f"{build_element_selector(main_cont)} a"

    decoy_sel: Optional[str] = None
    for cont, links in container_groups:
        if cont is main_cont:
            break
        if 2 <= len(links) <= 12 and len(main_links) >= len(links) * 2:
            cand_s = f"{build_element_selector(cont)} a"
            if cand_s != main_sel:
                decoy_sel = cand_s
                break

    return main_sel, decoy_sel


def induce_site_rules_from_html_chain(
    domain: str,
    chapter_htmls: Sequence[Tuple[str, str]],
    toc_html: Optional[str] = None,
    home_html: Optional[str] = None,
) -> InducedSiteRulePack:
    """Induce & cross-verify extraction rules across 2-3 real chapter pages of the same site via Multi-Page Diff."""
    per_page_best_sel: List[str] = []
    per_page_paras: List[List[str]] = []
    title_sel: Optional[str] = None
    next_ch_cue: Optional[str] = None
    same_ch_subpage_cue: Optional[str] = None

    for ch_url, html_doc in chapter_htmls:
        soup = build_clean_soup(html_doc)
        ranked = score_chapter_body_candidates(soup)
        if ranked:
            best_el = ranked[0][1]
            per_page_best_sel.append(ranked[0][2]["selector"])
            per_page_paras.append(extract_clean_paragraphs_from_container(best_el))

        if title_sel is None:
            for h in soup.find_all(["h1", "h2"]):
                ht = h.get_text(strip=True)
                if 2 <= len(ht) <= 60:
                    title_sel = build_element_selector(h)
                    break

        for a in soup.find_all("a", href=True):
            at = a.get_text(strip=True)
            href = str(a.attrs.get("href") or "").strip()
            full_href = urljoin(ch_url, href) if ch_url else href
            if NEXT_CHAPTER_TEXT_RE.match(at):
                next_ch_cue = f"a:text({at})"
            elif SAME_CHAPTER_NEXT_TEXT_RE.match(at) and SUBPAGE_HREF_RE.search(full_href):
                same_ch_subpage_cue = f"a:text({at})+url_subpage"
            elif SAME_CHAPTER_NEXT_TEXT_RE.match(at) and next_ch_cue is None:
                next_ch_cue = f"a:text({at})"

    line_doc_freq: Counter[str] = Counter()
    for paras in per_page_paras:
        for ln in set(paras):
            if len(ln) >= 6:
                line_doc_freq[ln] += 1

    boilerplate_lines = {ln for ln, df in line_doc_freq.items() if df >= 2 and len(per_page_paras) >= 2}
    cleaned_lengths: List[int] = []
    for paras in per_page_paras:
        kept = [ln for ln in paras if ln not in boilerplate_lines]
        cleaned_lengths.append(sum(len(x) for x in kept))

    chosen_body_sel = Counter(per_page_best_sel).most_common(1)[0][0] if per_page_best_sel else None
    verified = (
        chosen_body_sel is not None
        and len(per_page_best_sel) >= 2
        and len(set(per_page_best_sel)) == 1
        and all(c_len >= 150 for c_len in cleaned_lengths)
    )

    toc_main_sel, toc_decoy_sel = induce_toc_selectors(toc_html) if toc_html else (None, None)
    search_spec = None
    for cand_html in (home_html, toc_html):
        if cand_html:
            search_spec = induce_search_form_spec(build_clean_soup(cand_html))
            if search_spec:
                break

    return InducedSiteRulePack(
        domain=domain,
        content_body_selector=chosen_body_sel,
        inline_noise_exclude_selectors=sorted(list(boilerplate_lines))[:5],
        chapter_title_selector=title_sel,
        next_chapter_selector_or_text=next_ch_cue,
        same_chapter_next_page_cue=same_ch_subpage_cue,
        toc_chapter_list_selector=toc_main_sel,
        toc_latest_decoy_selector=toc_decoy_sel,
        search_form_spec=search_spec,
        verified_multi_page_diff=verified,
        extracted_sample_chars=cleaned_lengths,
    )


class Stage3ARealDomEngine:
    """High-level OOP facade for Stage 3A real-HTML extraction, search-form discovery, and multi-page Diff."""

    def classify_page(self, html_doc: str) -> str:
        return classify_real_page_type(html_doc)

    def extract_search_forms(self, html_doc: str, base_url: str = "") -> List[Dict[str, str]]:
        spec = induce_search_form_spec(build_clean_soup(html_doc), base_url=base_url)
        return [spec] if spec is not None else []

    def extract_chapter(
        self,
        html_doc: str,
        companion_htmls: Sequence[str] = (),
    ) -> ExtractedChapterResult:
        soup = build_clean_soup(html_doc)
        title = ""
        for h in soup.find_all(["h1", "h2"]):
            ht = h.get_text(strip=True)
            if 2 <= len(ht) <= 60:
                title = ht
                break
        ranked = score_chapter_body_candidates(soup)
        if not ranked:
            return ExtractedChapterResult(title=title, paragraphs=[], container_selector=None, boilerplate_removed=[])

        best_el = ranked[0][1]
        sel = ranked[0][2]["selector"]
        paras = extract_clean_paragraphs_from_container(best_el)

        boilerplate: Set[str] = set()
        if companion_htmls:
            line_df: Counter[str] = Counter(ln for ln in set(paras) if len(ln) >= 6)
            for comp_doc in companion_htmls:
                comp_ranked = score_chapter_body_candidates(build_clean_soup(comp_doc))
                if comp_ranked:
                    for ln in set(extract_clean_paragraphs_from_container(comp_ranked[0][1])):
                        if len(ln) >= 6:
                            line_df[ln] += 1
            boilerplate = {ln for ln, df in line_df.items() if df >= 2}

        clean_paras = [ln for ln in paras if ln not in boilerplate]
        return ExtractedChapterResult(
            title=title,
            paragraphs=clean_paras,
            container_selector=sel,
            boilerplate_removed=sorted(boilerplate),
        )

    def induce_rules(
        self,
        domain: str,
        chapter_htmls: Sequence[Tuple[str, str]],
        toc_html: Optional[str] = None,
        home_html: Optional[str] = None,
    ) -> InducedSiteRulePack:
        return induce_site_rules_from_html_chain(
            domain=domain,
            chapter_htmls=chapter_htmls,
            toc_html=toc_html,
            home_html=home_html,
        )
