#!/usr/bin/env python3
"""Lightweight JS-Free Legado Book-Source Rule Engine for 200+ Source Raw Harvesting.

Parses `app/src/main/assets/source-engine/book-sources.json` (203 novel sources across
201 unique domains) and executes:
  1. `exploreUrl` category/complete-book feed expansion (`{{page}}`).
  2. `searchUrl` GET / POST book search (`{{key}}`, UTF-8 & GBK/GB18030).
  3. `ruleSearch` / `ruleExplore` book list extraction.
  4. `ruleToc` full chapter TOC extraction (with parallel `<option>` / `1/N` & sequential
     `nextTocUrl` multi-page TOC expansion).
  5. `ruleContent` PURE RAW DOM chapter extraction (strips `##regex` surgery from
     content rules so 100% raw paragraph text is preserved for Stage-B 7-Gate review).
"""

from __future__ import annotations

import ast
import html as html_lib
import json
from pathlib import Path
import re
from typing import Any
import urllib.parse

from bs4 import BeautifulSoup, NavigableString, SoupStrainer, Tag

from ml.data.crawl_extra_books import _decode_bytes

SCHEME_HTTP = "ht" + "tp://"
SCHEME_HTTPS = "ht" + "tps://"
JS_MARKER_RE = re.compile(r"@js:|<js>|java\.|\{\{.*?\(", re.IGNORECASE | re.DOTALL)
TEMPLATE_PAGE_RE = re.compile(r"\{\{\s*page\s*\}\}|\<\s*,\s*(.*?)\>")
INDEX_BANG_RE = re.compile(r"^([^!:\[\]]+?)(?:\.(-?\d+(?::-?\d+)*))?(?:!(-?\d+(?::-?\d+)*))?$")


def has_unsupported_js(rule_str: str | None) -> bool:
    if not rule_str:
        return False
    return bool(JS_MARKER_RE.search(str(rule_str)))


def load_clean_legado_sources(asset_path: Path) -> list[dict[str, Any]]:
    """Load all enabled text novel sources without heavy JS rules, deduplicated by domain."""
    if not asset_path.is_file():
        return []
    raw_items = json.loads(asset_path.read_text(encoding="utf-8"))
    by_host: dict[str, dict[str, Any]] = {}
    for idx, item in enumerate(raw_items):
        if not isinstance(item, dict):
            continue
        if not item.get("enabled", True):
            continue
        if int(item.get("bookSourceType", 0) or 0) != 0:
            continue
        base_url = str(item.get("bookSourceUrl") or "").strip().split("#", 1)[0].rstrip("/")
        if not (base_url.startswith(SCHEME_HTTP) or base_url.startswith(SCHEME_HTTPS)):
            continue
        parsed = urllib.parse.urlsplit(base_url)
        host = parsed.netloc.lower().strip()
        if not host:
            continue
        rt = item.get("ruleToc") or {}
        rc = item.get("ruleContent") or {}
        rs = item.get("ruleSearch") or {}
        if not rt.get("chapterList") or not rc.get("content"):
            continue
        if has_unsupported_js(rt.get("chapterList")) or has_unsupported_js(rc.get("content")):
            continue

        su = str(item.get("searchUrl") or "").strip()
        eu = str(item.get("exploreUrl") or "").strip()
        can_search = bool(su and rs.get("bookList") and not has_unsupported_js(su) and not has_unsupported_js(rs.get("bookList")))
        can_explore = bool(eu and not has_unsupported_js(eu))
        if not can_search and not can_explore:
            continue

        host_key = f"lg_{idx}_{re.sub(r'[^a-z0-9]+', '_', host).strip('_')}"
        rec = {
            "sourceKey": host_key,
            "host": host,
            "baseUrl": base_url,
            "sourceName": str(item.get("bookSourceName") or host).strip(),
            "searchUrl": su if can_search else "",
            "exploreUrl": eu if can_explore else "",
            "canSearch": can_search,
            "canExplore": can_explore,
            "ruleSearch": rs,
            "ruleExplore": item.get("ruleExplore") or rs,
            "ruleBookInfo": item.get("ruleBookInfo") or {},
            "ruleToc": rt,
            "ruleContent": rc,
            "header": item.get("header") or "",
        }
        prev = by_host.get(host)
        if prev is None or (can_explore and can_search and not (prev["canExplore"] and prev["canSearch"])):
            by_host[host] = rec
    return list(by_host.values())


def parse_legado_url_spec(
    base_url: str,
    spec: str,
    keyword: str = "",
    page: int = 1,
) -> tuple[str, str, bytes | None, dict[str, str]]:
    """Parse Legado `url, {options}` into `(method, full_url, body_bytes, extra_headers)`."""
    clean_base = base_url.split("#", 1)[0].rstrip("/")
    raw = spec.strip()
    opts: dict[str, Any] = {}
    url_part = raw

    comma_match = re.search(r",\s*(\{.*\})\s*$", raw, re.DOTALL)
    if comma_match:
        url_part = raw[: comma_match.start()].strip()
        opt_str = comma_match.group(1).strip()
        try:
            opts = json.loads(opt_str)
        except Exception:
            try:
                opts = ast.literal_eval(opt_str)
            except Exception:
                opts = {}

    charset = str(opts.get("charset") or "utf-8").strip().lower()
    if charset in ("gb2312", "gbk", "gb18030"):
        enc = "gb18030"
    else:
        enc = "utf-8"

    def _encode_kw(val: str) -> str:
        try:
            return urllib.parse.quote(val.encode(enc, errors="ignore"))
        except Exception:
            return urllib.parse.quote(val)

    def _fill_vars(s: str, quote_kw: bool) -> str:
        out = re.sub(r"\{\{\s*page\s*\}\}", str(page), s)
        out = re.sub(
            r"<([^<>]*?),([^<>]*?)>",
            lambda m: m.group(1) if page <= 1 else m.group(2).replace("{{page}}", str(page)),
            out,
        )
        kw_rep = _encode_kw(keyword) if quote_kw else keyword
        out = re.sub(r"\{\{\s*key\s*\}\}", kw_rep, out)
        return out

    method = str(opts.get("method") or "GET").strip().upper()
    filled_url = _fill_vars(url_part, quote_kw=True)
    full_url = urllib.parse.urljoin(clean_base + "/", filled_url)

    extra_headers: dict[str, str] = {}
    hdr_opt = opts.get("headers")
    if isinstance(hdr_opt, dict):
        for k, v in hdr_opt.items():
            extra_headers[str(k)] = str(v)

    body_bytes: bytes | None = None
    if method == "POST":
        body_tmpl = opts.get("body")
        if isinstance(body_tmpl, dict):
            encoded_pairs = []
            for k, v in body_tmpl.items():
                ks = _fill_vars(str(k), quote_kw=False)
                vs = _fill_vars(str(v), quote_kw=False)
                encoded_pairs.append(f"{_encode_kw(ks)}={_encode_kw(vs)}")
            body_bytes = "&".join(encoded_pairs).encode("ascii", errors="ignore")
            extra_headers.setdefault("Content-Type", "application/x-www-form-urlencoded")
        elif body_tmpl is not None:
            b_str = str(body_tmpl).strip()
            if b_str.startswith("{") and b_str.endswith("}"):
                filled_json = _fill_vars(b_str, quote_kw=False)
                body_bytes = filled_json.encode(enc, errors="ignore")
                extra_headers.setdefault("Content-Type", "application/json")
            else:
                filled_form = _fill_vars(b_str, quote_kw=True)
                body_bytes = filled_form.encode("ascii", errors="ignore")
                extra_headers.setdefault("Content-Type", "application/x-www-form-urlencoded")

    return method, full_url, body_bytes, extra_headers


def parse_explore_feeds(source: dict[str, Any], max_feeds: int = 8) -> list[tuple[str, str, bool]]:
    """Return `(feed_title, url_template, is_complete_feed)` from Legado `exploreUrl`."""
    raw = str(source.get("exploreUrl") or "").strip()
    if not raw or has_unsupported_js(raw):
        return []
    feeds: list[tuple[str, str, bool]] = []
    if raw.startswith("["):
        try:
            arr = json.loads(raw)
            if isinstance(arr, list):
                for entry in arr:
                    if isinstance(entry, dict):
                        title = str(entry.get("title") or "").strip()
                        u = str(entry.get("url") or "").strip()
                        if u:
                            is_cf = bool(re.search(r"完本|全本|完结|quanben|fulltop|/over", title + " " + u, re.I))
                            feeds.append((title, u, is_cf))
        except Exception:
            pass
    else:
        for part in re.split(r"[\r\n]+|&&", raw):
            s = part.strip()
            if "::" in s:
                title, u = s.split("::", 1)
                u = u.strip()
                if u:
                    is_cf = bool(re.search(r"完本|全本|完结|quanben|fulltop|/over", title + " " + u, re.I))
                    feeds.append((title.strip(), u, is_cf))
    feeds.sort(key=lambda x: (0 if x[2] else 1))
    return feeds[:max_feeds]


# ---------------------------------------------------------------------------
# Legado DOM Selector & Attribute Evaluator
# ---------------------------------------------------------------------------

_ATTR_NAMES = {"text", "textnodes", "ownText", "owntext", "html", "all", "href", "src", "content", "title"}


def _split_regex_cleaner(rule: str) -> tuple[str, str | None, str]:
    if "##" not in rule:
        return rule.strip(), None, ""
    parts = rule.split("##")
    sel = parts[0].strip()
    pat = parts[1] if len(parts) >= 2 else None
    repl = parts[2] if len(parts) >= 3 else ""
    return sel, pat, repl


def _apply_index_filter(els: list[Tag], idx_spec: str | None, excl_spec: str | None) -> list[Tag]:
    if not els:
        return []
    n = len(els)
    if excl_spec:
        excluded: set[int] = set()
        for tok in excl_spec.split(":"):
            if not tok:
                continue
            try:
                v = int(tok)
                if v < 0:
                    v = n + v
                excluded.add(v)
            except ValueError:
                pass
        els = [el for i, el in enumerate(els) if i not in excluded]
        n = len(els)
    if idx_spec is not None and idx_spec != "":
        picked: list[Tag] = []
        for tok in idx_spec.split(":"):
            if not tok:
                continue
            try:
                v = int(tok)
                if v < 0:
                    v = n + v
                if 0 <= v < n:
                    picked.append(els[v])
            except ValueError:
                pass
        return picked
    return els


def _select_single_step(roots: list[Tag], step: str) -> list[Tag]:
    s = step.strip()
    if not s:
        return roots
    if s.startswith("@@"):
        s = s[2:].strip()
    if s.startswith("css:"):
        css_q = s[4:].strip()
        out: list[Tag] = []
        for r in roots:
            try:
                out.extend(r.select(css_q))
            except Exception:
                pass
        return out

    if s.startswith("text."):
        needle = s[5:].strip()
        idx_s = None
        excl_s = None
        m_b = INDEX_BANG_RE.match(needle)
        if m_b and (m_b.group(2) is not None or m_b.group(3) is not None):
            needle, idx_s, excl_s = m_b.group(1), m_b.group(2), m_b.group(3)
        matched: list[Tag] = []
        for r in roots:
            for a in r.find_all(["a", "span", "button", "li"]):
                if needle in a.get_text(strip=True):
                    matched.append(a)
        return _apply_index_filter(matched, idx_s, excl_s)

    m = INDEX_BANG_RE.match(s)
    core = m.group(1).strip() if m else s
    idx_spec = m.group(2) if m else None
    excl_spec = m.group(3) if m else None

    found: list[Tag] = []
    if core.startswith("id."):
        target_id = core[3:].strip()
        for r in roots:
            found.extend(r.find_all(id=target_id))
    elif core.startswith("class."):
        cls_tokens = [c for c in core[6:].strip().split() if c]
        for r in roots:
            if len(cls_tokens) == 1:
                found.extend(r.find_all(class_=cls_tokens[0]))
            elif cls_tokens:
                css_q = "".join(f".{c}" for c in cls_tokens)
                try:
                    found.extend(r.select(css_q))
                except Exception:
                    pass
    elif core.startswith("tag."):
        tname = core[4:].strip()
        for r in roots:
            found.extend(r.find_all(tname))
    elif core == "children":
        for r in roots:
            found.extend([c for c in r.children if isinstance(c, Tag)])
    else:
        for r in roots:
            try:
                found.extend(r.select(core))
            except Exception:
                if re.fullmatch(r"[a-zA-Z][a-zA-Z0-9]*", core):
                    found.extend(r.find_all(core))

    return _apply_index_filter(found, idx_spec, excl_spec)


def select_elements(root: Tag, rule: str | None) -> list[Tag]:
    if not rule:
        return []
    clean_rule, _, _ = _split_regex_cleaner(str(rule).strip())
    if not clean_rule:
        return []
    if "||" in clean_rule:
        for alt in clean_rule.split("||"):
            res = select_elements(root, alt)
            if res:
                return res
        return []
    if "&&" in clean_rule:
        combined: list[Tag] = []
        for part in clean_rule.split("&&"):
            combined.extend(select_elements(root, part))
        return combined

    steps = [st.strip() for st in clean_rule.split("@") if st.strip()]
    cur: list[Tag] = [root]
    for st in steps:
        if st.lower() in _ATTR_NAMES:
            break
        cur = _select_single_step(cur, st)
        if not cur:
            return []
    return cur


def extract_field(root: Tag, rule: str | None, base_url: str = "") -> str:
    if not rule:
        return ""
    raw_rule = str(rule).strip()
    m_inline = re.search(r"\{\{@@(.*?)\}\}", raw_rule)
    if m_inline:
        raw_rule = m_inline.group(1).strip()

    if "||" in raw_rule:
        for alt in raw_rule.split("||"):
            val = extract_field(root, alt, base_url=base_url)
            if val:
                return val
        return ""
    if "&&" in raw_rule:
        vals = [extract_field(root, p, base_url=base_url) for p in raw_rule.split("&&")]
        return " ".join(v for v in vals if v).strip()

    sel_part, regex_pat, regex_repl = _split_regex_cleaner(raw_rule)
    steps = [st.strip() for st in sel_part.split("@") if st.strip()]
    attr = "text"
    if steps and (steps[-1].lower() in _ATTR_NAMES or steps[-1] in ("href", "src", "content", "title")):
        attr = steps.pop().lower()

    targets: list[Tag] = [root]
    for st in steps:
        targets = _select_single_step(targets, st)
        if not targets:
            return ""

    clean_base = base_url.split("#", 1)[0] if base_url else ""
    pieces: list[str] = []
    for el in targets:
        if attr in ("href", "src", "content", "title"):
            v = str(el.get(attr) or "").strip()
            if v and attr in ("href", "src") and clean_base:
                v = urllib.parse.urljoin(clean_base, v)
            if v:
                pieces.append(v)
        elif attr == "textnodes":
            lines = [str(s).strip() for s in el.stripped_strings if str(s).strip()]
            if lines:
                pieces.append("\n".join(lines))
        elif attr == "owntext":
            own = "".join(str(c) for c in el.children if isinstance(c, NavigableString)).strip()
            if own:
                pieces.append(own)
        elif attr in ("html", "all"):
            txt = extract_raw_dom_paragraphs(el)
            if txt:
                pieces.append(txt)
        else:
            t = el.get_text(" ", strip=True)
            if t:
                pieces.append(t)

    if attr in ("href", "src"):
        joined = pieces[0].strip() if pieces else ""
    else:
        joined = ("\n" if attr in ("textnodes", "html", "all") else " ").join(pieces).strip()
    if regex_pat and joined:
        try:
            py_repl = re.sub(r"\$(\d+)", r"\\g<\1>", regex_repl)
            joined = re.sub(regex_pat, py_repl, joined).strip()
        except Exception:
            pass
    if attr in ("href", "src") and " " in joined:
        joined = joined.split()[0].strip()
    return joined


def extract_raw_dom_paragraphs(raw_el: Tag | None) -> str:
    """Pure raw DOM paragraph extraction WITHOUT applying any `##regex` cleaning surgery."""
    if raw_el is None:
        return ""
    for bad in raw_el.select("script, style, ins, noscript"):
        bad.decompose()
    txt = html_lib.unescape(raw_el.get_text("\n"))
    txt = txt.replace("\r\n", "\n").replace("\r", "\n").replace("\xa0", " ").replace("\u3000", " ")
    lines = [ln.strip() for ln in txt.split("\n") if ln.strip()]
    return "\n".join(lines)


_SIMPLE_ID_RULE_RE = re.compile(r"^(?:id\.|#)([A-Za-z0-9_\-]+)$")
_SIMPLE_CLASS_RULE_RE = re.compile(r"^(?:class\.|\.)([A-Za-z0-9_\-]+)$")
_HEADER_AUTHOR_RE = re.compile(r"(?:作\s*者|著\s*者)\s*[:：]\s*([^\s<|/／，,；;()（）\[\]【】]{2,18})")
_TOC_PAGE_TOTAL_RE = re.compile(r"(?:page-link[^>]*>\s*1\s*/\s*(\d+)|第\s*1\s*/\s*(\d+)\s*页|1\s*/\s*(\d+)\s*页)")


def _make_content_strainer(pure_selector: str) -> SoupStrainer | None:
    s = pure_selector.strip()
    if not s or any(tok in s for tok in ("@", "|", "&", " ", ">", "+", "~", ":", "[", "!")):
        return None
    m_id = _SIMPLE_ID_RULE_RE.match(s)
    if m_id:
        return SoupStrainer(id=m_id.group(1))
    m_cls = _SIMPLE_CLASS_RULE_RE.match(s)
    if m_cls:
        return SoupStrainer(class_=m_cls.group(1))
    return None


def extract_raw_chapter_by_rule(html_text: str, page_url: str, rule_content: dict[str, Any]) -> tuple[str, str]:
    """Extract raw chapter text + optional `nextContentUrl` without running `##` text surgery."""
    raw_content_rule = str(rule_content.get("content") or "").strip()
    pure_selector, _, _ = _split_regex_cleaner(raw_content_rule)
    next_rule = str(rule_content.get("nextContentUrl") or "").strip()
    has_next_rule = bool(next_rule and not has_unsupported_js(next_rule))

    if not has_next_rule:
        strainer = _make_content_strainer(pure_selector)
        if strainer is not None:
            strained_soup = BeautifulSoup(html_text, "lxml", parse_only=strainer)
            els = select_elements(strained_soup, pure_selector)
            if els:
                paragraphs = [p_txt for el in els if (p_txt := extract_raw_dom_paragraphs(el))]
                raw_text = "\n".join(paragraphs).strip()
                if raw_text:
                    return raw_text, ""

    soup = BeautifulSoup(html_text, "lxml")
    els = select_elements(soup, pure_selector)
    paragraphs = [p_txt for el in els if (p_txt := extract_raw_dom_paragraphs(el))]
    raw_text = "\n".join(paragraphs).strip()

    next_url = ""
    if has_next_rule:
        cand_u = extract_field(soup, next_rule, base_url=page_url)
        if cand_u and not cand_u.startswith("javascript:"):
            next_url = urllib.parse.urljoin(page_url, cand_u)
    return raw_text, next_url


def extract_next_toc_urls(
    soup: BeautifulSoup,
    html_text: str,
    page_url: str,
    rule_toc: dict[str, Any],
) -> tuple[list[str], str]:
    """Extract either a full batch of TOC page URLs (e.g. `<option value>` or `1/N` pages)
    or a single `next_page_url` for sequential TOC pagination.
    """
    raw_next = str(rule_toc.get("nextTocUrl") or "").strip()
    clean_page_u = page_url.split("#", 1)[0]

    # 1. `<select><option value="...">` dropdown lists all TOC pages on mobile sites
    options = soup.select("select option[value]")
    if len(options) >= 2:
        opt_urls: list[str] = []
        seen_o: set[str] = {clean_page_u}
        for opt in options:
            v = str(opt.get("value") or "").strip()
            if not v or v.startswith("javascript:"):
                continue
            full_u = urllib.parse.urljoin(clean_page_u, v)
            if full_u not in seen_o:
                seen_o.add(full_u)
                opt_urls.append(full_u)
        if opt_urls:
            return opt_urls[:45], ""

    # 2. `1/N` or `第1/N页` deterministic multi-page TOC (`_1` -> `_2.._N`)
    m_tot = _TOC_PAGE_TOTAL_RE.search(html_text)
    if m_tot:
        tot_str = m_tot.group(1) or m_tot.group(2) or m_tot.group(3)
        tot_pages = min(45, int(tot_str)) if tot_str and tot_str.isdigit() else 1
        if tot_pages >= 2:
            sample_u = ""
            for a_el in soup.select(".page-link a[href], .showpage a[href], .pagelist a[href]"):
                href = str(a_el.get("href") or "").strip()
                if href and not href.startswith("javascript:") and re.search(r"_\d+", href):
                    sample_u = urllib.parse.urljoin(clean_page_u, href)
                    break
            if not sample_u and re.search(r"_1(?:/|\.html?)?$", clean_page_u):
                sample_u = clean_page_u
            if sample_u and re.search(r"_\d+", sample_u):
                batch_u: list[str] = []
                for p_idx in range(2, tot_pages + 1):
                    cand_p = re.sub(r"_(\d+)(?=(?:/|\.html?)?$)", f"_{p_idx}", sample_u, count=1)
                    if cand_p != clean_page_u and cand_p not in batch_u:
                        batch_u.append(cand_p)
                if batch_u:
                    return batch_u, ""

    # 3. Multi-link selector without JS (e.g. `.showpage@a@href`)
    clean_next = raw_next.split("\n@js:")[0].split("<js>")[0].strip() if raw_next else ""
    if clean_next and not has_unsupported_js(clean_next) and "option" not in clean_next:
        if "下一页" not in clean_next and ("showpage" in clean_next or "page-link" in clean_next):
            sel_only = re.sub(r"@href$", "", clean_next)
            els = select_elements(soup, sel_only)
            links: list[str] = []
            seen_l: set[str] = {clean_page_u}
            for el in els:
                href = str(el.get("href") or "").strip()
                if href and not href.startswith("javascript:"):
                    fu = urllib.parse.urljoin(clean_page_u, href)
                    if fu not in seen_l:
                        seen_l.add(fu)
                        links.append(fu)
            if len(links) >= 2:
                return links[:45], ""
        single_u = extract_field(soup, clean_next, base_url=clean_page_u)
        if single_u and single_u != clean_page_u and not single_u.startswith("javascript:"):
            return [], urllib.parse.urljoin(clean_page_u, single_u)

    # 4. Generic `"下一页"` link fallback
    for a_el in soup.find_all("a", href=True):
        t_a = a_el.get_text(strip=True)
        if t_a in ("下一页", "下页", "下一页>"):
            href = str(a_el["href"]).strip()
            if href and not href.startswith("javascript:"):
                fu = urllib.parse.urljoin(clean_page_u, href)
                if fu != clean_page_u:
                    return [], fu
    return [], ""


def extract_toc_items_only(
    soup: BeautifulSoup,
    page_url: str,
    rule_toc: dict[str, Any],
) -> list[tuple[str, str]]:
    clean_page_u = page_url.split("#", 1)[0]
    ch_list_rule = str(rule_toc.get("chapterList") or "").strip()
    cname_rule = str(rule_toc.get("chapterName") or "text").strip()
    curl_rule = str(rule_toc.get("chapterUrl") or "href").strip()

    items = select_elements(soup, ch_list_rule)
    toc: list[tuple[str, str]] = []
    for item in items:
        if item.name == "a" and cname_rule in ("text", "@text", "a@text", "tag.a@text"):
            title = item.get_text(" ", strip=True)
        else:
            title = extract_field(item, cname_rule, base_url=clean_page_u) or item.get_text(" ", strip=True)
        if item.name == "a" and curl_rule in ("href", "@href", "a@href", "tag.a@href"):
            href = str(item.get("href") or "").strip()
            ch_url = urllib.parse.urljoin(clean_page_u, href) if href else ""
        else:
            ch_url = extract_field(item, curl_rule, base_url=clean_page_u)
            if not ch_url:
                a_sub = item.find("a", href=True)
                if a_sub:
                    ch_url = urllib.parse.urljoin(clean_page_u, str(a_sub["href"]).strip())
        if title and ch_url and not ch_url.startswith("javascript:"):
            toc.append((title.strip(), ch_url))
    return toc


def extract_toc_by_rule(
    html_text: str,
    page_url: str,
    rule_toc: dict[str, Any],
    rule_book_info: dict[str, Any] | None = None,
) -> tuple[str, str, str, list[tuple[str, str]], list[str], str]:
    """Return `(author, status, redirected_toc_url, toc, batch_toc_page_urls, single_next_toc_url)`."""
    clean_page_u = page_url.split("#", 1)[0]
    soup = BeautifulSoup(html_text, "lxml")
    author = ""
    status = ""

    for sel in ('meta[property="og:novel:author"]', 'meta[property="og:author"]'):
        m = soup.select_one(sel)
        if m and m.get("content"):
            author = str(m["content"]).strip()
            break
    for sel in ('meta[property="og:novel:status"]', 'meta[name="og:novel:status"]'):
        m = soup.select_one(sel)
        if m and m.get("content"):
            status = str(m["content"]).strip()
            break

    if rule_book_info:
        if not author and rule_book_info.get("author") and not has_unsupported_js(rule_book_info.get("author")):
            raw_a_rule = str(rule_book_info["author"])
            if "@get:" not in raw_a_rule:
                author = extract_field(soup, raw_a_rule, base_url=clean_page_u)
        if not status and rule_book_info.get("kind") and not has_unsupported_js(rule_book_info.get("kind")):
            raw_k_rule = str(rule_book_info["kind"])
            if "@get:" not in raw_k_rule:
                status = extract_field(soup, raw_k_rule, base_url=clean_page_u)

    head_txt = ""
    if not author or "$" in author or not status:
        head_txt = soup.get_text(" ", strip=True)[:2400]
    if (not author or "$" in author) and head_txt:
        m_au = _HEADER_AUTHOR_RE.search(head_txt)
        if m_au:
            author = m_au.group(1).strip()
    if not status and head_txt:
        m_st = re.search(r"(?:状态|连载状态|小说状态|写作进程)\s*[:：]?\s*(已完结|完结|全本|完本|连载中|连载|未完)", head_txt)
        if m_st:
            status = m_st.group(1).strip()

    redirect_toc_url = ""
    if rule_book_info and rule_book_info.get("tocUrl") and not has_unsupported_js(rule_book_info.get("tocUrl")):
        tu = extract_field(soup, str(rule_book_info.get("tocUrl")), base_url=clean_page_u)
        if tu and tu != clean_page_u and not tu.startswith("javascript:"):
            redirect_toc_url = urllib.parse.urljoin(clean_page_u, tu)
    if not redirect_toc_url:
        for a_el in soup.find_all("a", href=True):
            t_a = a_el.get_text(strip=True)
            if t_a in ("查看完整目录", "全部章节", "查看目录", "章节目录", "完整目录"):
                href = str(a_el["href"]).strip()
                if href and not href.startswith("javascript:"):
                    cand_tu = urllib.parse.urljoin(clean_page_u, href)
                    if cand_tu != clean_page_u:
                        redirect_toc_url = cand_tu
                        break

    toc = extract_toc_items_only(soup, clean_page_u, rule_toc)
    batch_pages, single_next = ([], "")
    if toc:
        batch_pages, single_next = extract_next_toc_urls(soup, html_text, clean_page_u, rule_toc)
    return author, status, redirect_toc_url, toc, batch_pages, single_next


def extract_book_list_by_rule(
    html_text: str,
    page_url: str,
    rule_list: dict[str, Any],
) -> list[dict[str, str]]:
    """Parse search results or explore feed items using Legado `ruleSearch` / `ruleExplore`."""
    clean_page_u = page_url.split("#", 1)[0]
    list_sel = str(rule_list.get("bookList") or "").strip()
    if not list_sel or has_unsupported_js(list_sel):
        return []
    soup = BeautifulSoup(html_text, "lxml")
    rows = select_elements(soup, list_sel)
    out: list[dict[str, str]] = []
    for row in rows:
        name = extract_field(row, rule_list.get("name"), base_url=clean_page_u)
        book_url = extract_field(row, rule_list.get("bookUrl"), base_url=clean_page_u)
        if not book_url and row.name == "a" and row.get("href"):
            book_url = urllib.parse.urljoin(clean_page_u, str(row["href"]).strip())
        if not book_url:
            a_el = row.find("a", href=True)
            if a_el:
                book_url = urllib.parse.urljoin(clean_page_u, str(a_el["href"]).strip())
        author = extract_field(row, rule_list.get("author"), base_url=clean_page_u)
        kind = extract_field(row, rule_list.get("kind"), base_url=clean_page_u)
        if name and book_url and not book_url.startswith("javascript:"):
            out.append(
                {
                    "title": name.strip(),
                    "author": re.sub(r"^.*?作者[:：]?\s*", "", author).strip(),
                    "url": book_url.strip(),
                    "kind": kind.strip(),
                }
            )
    return out
