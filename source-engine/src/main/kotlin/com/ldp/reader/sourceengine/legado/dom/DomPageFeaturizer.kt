package com.ldp.reader.sourceengine.legado.dom

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.ln

internal data class ExtractedDomPageFeatures(
    val document: Document,
    val elements: List<Element>,
    val selectors: List<String>,
    val tagIds: LongArray,
    val parentTagIds: LongArray,
    val depthIds: LongArray,
    val attrHashIds: Array<LongArray>,
    val textHashIds: Array<LongArray>,
    val denseFeats: Array<FloatArray>
)

internal data class ContainerNarrativeMetrics(
    val paragraphs: List<String>,
    val totalCjk: Int,
    val narrativeCjk: Int,
    val punctChars: Int,
    val rawLinkCjk: Int,
    val wrapperNoiseRatio: Float
)

/**
 * Pure-Kotlin + Jsoup port of `featurize_real_html_page`, `tokenize_element_text_and_url`,
 * and `evaluate_container_narrative_metrics` for `NovelDomTranscoder-v3`
 * (`8L / 384d`, 7 ONNX inputs, `ATTR_HASH_BUCKETS = 16384`, `TEXT_HASH_BUCKETS = 16384`,
 * `MAX_DOM_NODES = 1024`, 48 dense features, 15 node roles, 6 page types).
 */
internal object DomPageFeaturizer {

    const val ATTR_HASH_BUCKETS = 16384
    const val TEXT_HASH_BUCKETS = 16384
    const val NUM_TEXT_HASH_SLOTS = 8
    const val NUM_DENSE_FEATURES = 48
    const val MAX_DOM_NODES = 1024

    val STAGE3A_TAG_VOCAB: List<String> = listOf(
        "other", "div", "section", "article", "main", "p", "span", "a", "h1", "h2",
        "h3", "h4", "ul", "ol", "li", "dl", "dt", "dd", "table", "tr", "td",
        "img", "meta", "form", "input", "button", "select", "label", "header", "footer", "nav", "option"
    )
    val STAGE3A_TAG_TO_ID: Map<String, Long> =
        STAGE3A_TAG_VOCAB.mapIndexed { index, tag -> tag to index.toLong() }.toMap()

    val INTERESTING_TAGS: Set<String> = setOf(
        "div", "section", "article", "main", "p", "ul", "ol", "dl", "table", "tr", "td",
        "li", "dd", "dt", "h1", "h2", "h3", "h4", "a", "form", "input", "button",
        "select", "meta", "nav", "header", "footer", "body"
    )

    val CHAPTER_TITLE_RE = Regex(
        "(?:第\\s*[零〇一二两兩三四五六七八九十百千万萬\\d]+\\s*[章节節回话話篇集卷幕]|" +
            "^\\s*【?\\d{1,5}】?(?:[.、:：\\-\\s_]+\\S+|\\s*$)|" +
            "^\\s*[零〇一二两兩三四五六七八九十百千]{1,6}[、.：:\\s]\\s*\\S+|" +
            "^\\s*(?:楔子|序章|序言|引子|尾声|尾聲|终章|終章|大结局|大結局|番外)\\b)"
    )
    private val LOOKALIKE_NEXT_NORM_RE = Regex("[—ー－﹣↓→»›>]+")
    private val LOOKALIKE_XIA_DASH_RE = Regex("^下[—ー－﹣]+(?=[页頁章])")
    private val LOOKALIKE_ARROW_YI_RE = Regex("^[↓→»›>]+\\s*一(?=[页頁])")
    val SAME_CHAPTER_NEXT_TEXT_RE =
        Regex("^(?:下一[页頁]|下[页頁]|下一[页頁]\\s*[(（\\[]?\\d+\\s*/\\s*\\d+[)）\\]]?|第\\s*[1-9]\\d*\\s*[页頁])$")
    val NEXT_CHAPTER_TEXT_RE = Regex("^(?:下一[章节回篇]|后一章|下章)$")
    val PREV_CHAPTER_TEXT_RE = Regex("^(?:上一[章节回篇页頁]|前一章|上章|上[页頁])$")
    val SUBPAGE_HREF_RE = Regex(
        "(?:_(?:[1-9]|[1-3]\\d)\\.s?html?|-(?:[1-9]|[1-3]\\d)\\.s?html?|[?&](?:page|p|pg|pagenum)=(?:[2-9]|[1-3]\\d)\\b|/\\d+/\\d{4,}/(?:[2-9]|1\\d)/?$)",
        RegexOption.IGNORE_CASE
    )
    val VIEW_ALL_TOC_TEXT_RE = Regex(
        "(?:(?:查看|展开|进入|阅读|点击).{0,6}(?:全部|完整|所有|更多)?(?:目录|章节|目錄|章節)|(?:全部|完整|所有|更多)(?:章节|目录|章節|目錄)|作品(?:目录|目錄)|章节目录|章節目錄|目录列表|完整目录|展开全部)",
        RegexOption.IGNORE_CASE
    )
    val VIEW_ALL_TOC_HREF_RE = Regex(
        "(?:/all\\.s?html?$|/catalog(?:/\\w+)?/?(?:\\.s?html?)?$|/chapterlist(?:/\\w+)?/?(?:\\.s?html?)?$|/chapters(?:/\\w+)?/?(?:\\.s?html?)?$|/mulu(?:/\\w+)?/?(?:\\.s?html?)?$|/dir/?$|/more\\.s?html?$|/list(?:[_-]1)?\\.s?html?$|/list/?$)",
        RegexOption.IGNORE_CASE
    )
    val START_READING_TEXT_RE = Regex("^(?:开始阅读|立即阅读|点击阅读|免费试读|阅读第一章|从头阅读)$", RegexOption.IGNORE_CASE)
    val TOC_NEXT_PAGE_TEXT_RE = Regex("^(?:下一[页頁]|下[页頁]|后一[页頁]|下\\d+[页頁章])$")
    val TOC_LAST_PAGE_TEXT_RE = Regex("^(?:尾[页頁]|末[页頁]|最后一[页頁])$")
    val NEXT_ATTR_ID_RE = Regex("(?:^|[\\s_-])(?:pb_next|pt_next|next_url|linknext|a_next|nextpage)(?:$|[\\s_-])", RegexOption.IGNORE_CASE)
    val BOOK_CARD_HREF_RE = Regex(
        "(?!/(?:tag|tags|author|writer|top|rank|fenlei|sort|category)/)" +
            "/(?:book|books|wapbook|shu|shuku|xs|novel|info|html|biquge|du|read|kan|xiaoshuo|txt)(?:[/_-]?\\w*\\d+|/[A-Za-z0-9_-]{3,})|/\\d+_\\d+/?(?:\\.s?html?)?$|^/\\d{2,8}/?$",
        RegexOption.IGNORE_CASE
    )
    val BOOK_INTRO_ATTR_RE = Regex(
        "(?:^|[\\s_-])(?:book[-_]?intro|book[-_]?info|synopsis|intro|hotbook|hotlist|sitembox|tuibook|tuijian|recommend[-_]?box|related[-_]?book)(?:$|[\\s_-])",
        RegexOption.IGNORE_CASE
    )
    val CHAPTER_LEAF_HREF_RE = Regex(
        "/(?:\\d+[/_-]\\d+|(?!(?:book|books|wapbook|novel|info|xs|shu|shuku|xiaoshuo|biquge|txt|du|kan)\\b)[a-z0-9_-]+)/\\d{4,}(?:[_-]\\d+)?\\.s?html?$",
        RegexOption.IGNORE_CASE
    )
    val TOC_PAGE_HREF_RE = Regex(
        "(?:index[_-]\\d+|list[_-]\\d+|catalog[_-]\\d+|/_\\d+/|/\\d+_\\d+/|[?&](?:page|p|pn|pg|pagenum)=\\d+|/\\d+/[2-9]\\d?(?:\\.s?html?|/?)$)",
        RegexOption.IGNORE_CASE
    )
    private val BOOK_DIR_PREFIXES: Set<String> = setOf(
        "book", "books", "novel", "xs", "shu", "shuku", "info", "xiaoshuo",
        "wapbook", "biquge", "read", "du", "kan", "html", "txt"
    )
    val TOC_NAV_NOISE_RE = Regex(
        "^(?:[↓↑\\s]*(?:直达|跳转).{0,8}(?:底部|顶部|末尾)|返回顶部|开始阅读|立即阅读|点击阅读|加入书[架签]|放入书架|推荐本书|点击收藏|投推荐票|章节目录|全部章节|完整目录|查看目录|查看完整目录|阅读记录|下载txt|txt下载|电子书下载|目录|首页|推荐|收藏|写作|我的|书库|排行|排行榜|分类|完本|完结|新书|登录|注册|书架|男频|女频|短剧|电影|电视剧|小说|同人|玄幻|奇幻|武侠|仙侠|都市|历史|科幻|悬疑|军事|网络小说|现实)$",
        RegexOption.IGNORE_CASE
    )
    private val INLINE_COMMENT_WIDGET_ATTR_RE = Regex(
        "(?:cosplay[-_]?preview|passage[-_]?cosplay|review[-_]?count|comment[-_]?count|tsukkomi|para[-_]?comment)",
        RegexOption.IGNORE_CASE
    )
    private val INLINE_BADGE_ATTR_RE = Regex("(?:^|[\\s_-])(?:num|num-active|badge|comment-num)(?:$|[\\s_-])", RegexOption.IGNORE_CASE)
    val WRAPPER_NOISE_LINE_RE = Regex(
        "(?:首页|书库|排行榜|热门推荐|相关推荐|猜你喜欢|最新完结|作品集|版权所有|Copyright|" +
            "加入书架|投推荐票|直达底部|返回目录|上一章|下一章|上一页|下一页|章节目录|最新章节|" +
            "热门小说|新书推荐|友情链接|本站所有小说|ICP备|作者版权投诉快速通道)",
        RegexOption.IGNORE_CASE
    )
    val NON_NOVEL_HIJACK_RE = Regex(
        "(?:砂砾泵|渣浆泵|潜水泵|机械有限公司|全国咨询热线|立即播放|在线观看-全集高清|正在播放|" +
            "努努影院|APK下载|安卓版下载|手游下载|游戏大小[:：]|软件大小[:：]|" +
            "书籍类型[:：]\\s*(?:ZIP|RAR|TXT)|格式[:：]\\s*(?:azw3|epub|mobi|rar|zip)|" +
            "文件大小[:：]\\s*\\d+(?:\\.\\d+)?\\s*(?:MB|KB|GB)|360手机先赔|国家社科基金|博士生导师|" +
            "开云网页版|开云体育|开云online|智能流程工作台|本地部署大模型|排烟防火阀|章节导读与内容索引|" +
            "全国商品可追溯|商品追溯码|股票配资|股指配资|免费配资)",
        RegexOption.IGNORE_CASE
    )
    private val INLINE_NAV_BAR_TEXT_RE = Regex(
        "^(?:上一[章页节回篇]|下一[章页节回篇]|返回目录|章节目录|加入书[架签]|推荐本书|内容报错|更新慢了|书架|[|\\s/·\\-—【】\\[\\]()（）])+$",
        RegexOption.IGNORE_CASE
    )
    private val INLINE_WATERMARK_SPAN_RE = Regex(
        "(?:www\\.|https?://|\\.[a-z]{2,4}\\b|记住本站|最新网址|笔趣阁|小说网|中文网|文学网|读书网|无弹窗|手机阅读|请收藏)",
        RegexOption.IGNORE_CASE
    )
    private val HIDDEN_STYLE_DECL_RE = Regex(
        "(?:display\\s*:\\s*none|visibility\\s*:\\s*hidden|opacity\\s*:\\s*0(?![.0-9])|" +
            "font-size\\s*:\\s*0(?:px|pt|em|rem|%)?(?![0-9])|text-indent\\s*:\\s*-\\d{3,}|" +
            "(?:left|top)\\s*:\\s*-\\d{3,}|max-height\\s*:\\s*0(?![.0-9])|transform\\s*:\\s*scale\\s*\\(\\s*0\\s*\\)|" +
            "color\\s*:\\s*(?:transparent|rgba\\([^)]*,\\s*0(?:\\.0+)?\\s*\\)))",
        RegexOption.IGNORE_CASE
    )
    private val CSS_HIDDEN_RULE_RE = Regex("([.#][A-Za-z_][A-Za-z0-9_-]{1,40})\\s*\\{([^}]{1,260})\\}")
    private val BLOCKED_CHALLENGE_RE = Regex(
        "(?:checking your browser|cf-browser-verification|just a moment|502 bad gateway|" +
            "403 forbidden|404 not found|请完成人机验证|访问过于频繁|enable javascript and cookies to continue)",
        RegexOption.IGNORE_CASE
    )
    private val PLACEHOLDER_CH_RE = Regex("(?:正在手打中|请稍等片刻.{0,16}刷新|内容更新后，请重新刷新)")

    internal val LATEST_CUE_RE = Regex(
        "(?:最新章节|最近更新|最新更新|最新.{0,8}章|lastchapter|latest|newlist|top_list)",
        RegexOption.IGNORE_CASE
    )
    internal val TOC_CUE_RE = Regex("(?:全部章节|正文卷|正文|章节目录|目录列表|list|chapterlist|catalog|mulu|dir)", RegexOption.IGNORE_CASE)
    private val CONTENT_ATTR_CUE_RE = Regex(
        "(?:content|chaptercontent|booktxt|readcontent|nr1|novelcontent|htmlcontent|textcontent|font_max|txtnav|article|txt)",
        RegexOption.IGNORE_CASE
    )
    private val AD_CUE_RE = Regex(
        "(?:banner|advert|footer|copyright|recommend|hotlist|friendlink|bshare|bdshare|记住本站|笔趣阁|手机阅读)",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_ATTR_CUE_RE = Regex("(?:search|keyword|searchkey|q\\b|wd\\b|key\\b|so\\b|query)", RegexOption.IGNORE_CASE)
    private val BOOK_CARD_ATTR_CUE_RE = Regex(
        "(?:bookbox|bookitem|book-item|result-item|sone|novelslist|search-list|book_box|item-pic|hot_sale|grid)",
        RegexOption.IGNORE_CASE
    )
    private val AUTHOR_META_CUE_RE = Regex("(?:作者|著\\b|分类|字数|状态|连载|完本|完结|更新[:：])")

    private val NON_ALNUM_SPLIT_RE = Regex("[^a-z0-9]+")
    private val DIGITS_RE = Regex("[0-9]+")
    private val FIRST_NUM_RE = Regex("(\\d+)")
    private val ALL_WS_RE = Regex("\\s+")
    private val SUBPAGE_FILE_IDX_RE = Regex("(?:_|-)([1-9]|[1-3]\\d)(?=\\.s?html?$)", RegexOption.IGNORE_CASE)
    private val SUBPAGE_DIR_IDX_RE = Regex("/\\d+/\\d{4,}/([2-9]|1\\d)/?$", RegexOption.IGNORE_CASE)
    private val SUBPAGE_QUERY_IDX_RE = Regex("(?:^|&)(?:page|p|pg|pagenum)=([1-9]\\d?)\\b", RegexOption.IGNORE_CASE)
    private val SUBPAGE_STEM_FILE_STRIP_RE = Regex("(?:_|-)([1-9]|[1-3]\\d)(?=\\.s?html?$)", RegexOption.IGNORE_CASE)
    private val SUBPAGE_STEM_DIR_STRIP_RE = Regex("(/\\d+/\\d{4,})/(?:[2-9]|1\\d)/?$", RegexOption.IGNORE_CASE)
    private val UNDERSCORE_LOW_SUBPAGE_RE = Regex("_[1-6]\\.s?html?$", RegexOption.IGNORE_CASE)
    private val TRAILING_4DIGITS_RE = Regex("\\d{4,}$")
    private val HTML_EXT_STRIP_RE = Regex("(?:/index)?\\.s?html?$", RegexOption.IGNORE_CASE)
    private val STABLE_CSS_HEX_RE = Regex("^[a-z]{1,2}[0-9a-f]{4,}$", RegexOption.IGNORE_CASE)
    private val STABLE_CSS_TOKEN_RE = Regex("^[A-Za-z][A-Za-z0-9_\\-]*$")
    private val WHITESPACE_COLLAPSE_RE = Regex("[ \\t\\u3000]+")
    private val ASCII_CTRL_GARBAGE_RE = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]+")
    private val SENT_PUNCT_CHARS: Set<Char> = "，。！？：；“”‘’…—".toSet()
    private val LEAF_UNDERSCORE_BUCKET_RE = Regex("^([a-z0-9]+)_(\\d+)\\.")
    private val FLAT_UNDERSCORE_BUCKET_RE = Regex("^([a-z]*\\d+)_\\d+")

    fun extractBookTitleFromAnchor(aEl: Element): String {
        for (hTag in aEl.select("h1, h2, h3, h4, strong, b")) {
            val ht = hTag.text().trim()
            if (ht.length in 1..40 && !CHAPTER_TITLE_RE.containsMatchIn(ht)) {
                return ht
            }
        }
        val lines = aEl.wholeText().lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return ""
        val first = WHITESPACE_COLLAPSE_RE.replace(lines.first(), " ").trim()
        if (first.length <= 40) return first
        val parts = first.split(' ')
        if (parts.isNotEmpty() && parts.first().length in 1..32) return parts.first()
        return first.take(36).trim()
    }

    fun normalizeNavLabel(text: String): String {
        if (text.isBlank()) return ""
        var s = ALL_WS_RE.replace(text.trim(), "")
        s = LOOKALIKE_XIA_DASH_RE.replace(s, "下一")
        s = LOOKALIKE_ARROW_YI_RE.replace(s, "下一")
        return LOOKALIKE_NEXT_NORM_RE.replace(s, "")
    }

    fun buildCleanDocument(htmlDoc: String, pageUrl: String = ""): Document {
        val doc = Jsoup.parse(htmlDoc, pageUrl)
        val hiddenClasses = HashSet<String>()
        val hiddenIds = HashSet<String>()
        for (stTag in doc.select("style")) {
            val cssTxt = stTag.data().ifBlank { stTag.text() }
            for (m in CSS_HIDDEN_RULE_RE.findAll(cssTxt)) {
                val selTok = m.groupValues[1]
                val decl = m.groupValues[2]
                if (HIDDEN_STYLE_DECL_RE.containsMatchIn(decl)) {
                    if (selTok.startsWith('.')) hiddenClasses.add(selTok.substring(1).lowercase(Locale.ROOT))
                    else if (selTok.startsWith('#')) hiddenIds.add(selTok.substring(1).lowercase(Locale.ROOT))
                }
            }
        }
        doc.select("script, style, noscript, svg, iframe, canvas, template").remove()
        val toRemove = ArrayList<Element>()
        for (el in doc.allElements) {
            if (el === doc) continue
            if (el.hasAttr("hidden") || (el.normalName() == "input" && el.attr("type").equals("hidden", ignoreCase = true))) {
                toRemove.add(el)
                continue
            }
            val eid = el.id().trim().lowercase(Locale.ROOT)
            if (eid.isNotEmpty() && eid in hiddenIds) {
                toRemove.add(el)
                continue
            }
            if (hiddenClasses.isNotEmpty() && el.classNames().any { it.lowercase(Locale.ROOT) in hiddenClasses }) {
                toRemove.add(el)
                continue
            }
            val st = ALL_WS_RE.replace(el.attr("style").lowercase(Locale.ROOT), "")
            if (st.isNotEmpty() && HIDDEN_STYLE_DECL_RE.containsMatchIn(st)) {
                if (st.contains("font-size:0") && !st.contains("display:none") && el.selectFirst("p, div") != null) {
                    continue
                }
                toRemove.add(el)
            }
        }
        toRemove.forEach { it.remove() }
        return doc
    }

    fun countCjk(text: CharSequence): Int {
        var c = 0
        for (i in 0 until text.length) {
            if (text[i] in '\u4e00'..'\u9fff') c += 1
        }
        return c
    }

    fun countSentPunct(text: CharSequence): Int {
        var c = 0
        for (i in 0 until text.length) {
            if (text[i] in SENT_PUNCT_CHARS) c += 1
        }
        return c
    }

    fun hashToken(tok: String, buckets: Int = ATTR_HASH_BUCKETS): Long {
        if (tok.isEmpty()) return 0L
        val md = MessageDigest.getInstance("MD5")
        val h = md.digest(tok.lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8))
        val le32 = (h[0].toLong() and 0xFFL) or
            ((h[1].toLong() and 0xFFL) shl 8) or
            ((h[2].toLong() and 0xFFL) shl 16) or
            ((h[3].toLong() and 0xFFL) shl 24)
        return 1L + (le32 % (buckets - 1).toLong())
    }

    internal fun extractPurePath(uStr: String): String {
        if (uStr.isEmpty()) return ""
        val s = uStr.trim().substringBefore('#').substringBefore('?')
        val posScheme = s.indexOf("://")
        if (posScheme >= 0) {
            val slashIdx = s.indexOf('/', posScheme + 3)
            return if (slashIdx >= 0) s.substring(slashIdx) else "/"
        }
        if (s.startsWith("//")) {
            val slashIdx = s.indexOf('/', 2)
            return if (slashIdx >= 0) s.substring(slashIdx) else "/"
        }
        return s
    }

    internal fun splitUrlPathAndQuery(pageUrl: String, rawU: String): Pair<String, String> {
        val uNoFrag = rawU.trim().substringBefore('#')
        val qPos = uNoFrag.indexOf('?')
        val uPart = if (qPos >= 0) uNoFrag.substring(0, qPos) else uNoFrag
        val qStr = if (qPos >= 0) uNoFrag.substring(qPos + 1) else ""

        val path = if (uPart.contains("://") || uPart.startsWith("//") || uPart.startsWith("/")) {
            extractPurePath(uPart)
        } else {
            val baseP = extractPurePath(pageUrl)
            val lastSlash = baseP.lastIndexOf('/')
            if (lastSlash >= 0) {
                val baseDir = baseP.substring(0, lastSlash + 1)
                if (uPart.isNotEmpty()) baseDir + uPart else baseP
            } else {
                "/$uPart"
            }
        }
        return path to qStr
    }

    private fun normUrlSeg(seg: String): String {
        return DIGITS_RE.replace(seg.trim().lowercase(Locale.ROOT), "#num#").take(24)
    }

    internal fun urlBookStemBucket(urlStr: String): String {
        val path = extractPurePath(urlStr).lowercase(Locale.ROOT)
        if (path.isEmpty()) return ""
        val endsSlash = path.endsWith("/")
        val segs = path.split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
        if (segs.isEmpty()) return "/"
        if (endsSlash && (segs.size == 1 || (segs.size == 2 && segs[0] in BOOK_DIR_PREFIXES))) {
            return "/" + segs.joinToString("/")
        }
        if (segs.size >= 3) {
            return "/" + segs.subList(0, segs.size - 1).joinToString("/")
        }
        if (segs.size == 2) {
            val leaf = segs.last()
            val m = LEAF_UNDERSCORE_BUCKET_RE.find(leaf)
            if (m != null) {
                return "/${segs[0]}/${m.groupValues[1]}"
            }
            return "/${segs[0]}"
        }
        val mFlat = FLAT_UNDERSCORE_BUCKET_RE.find(segs[0])
        if (mFlat != null) {
            return "/${mFlat.groupValues[1]}"
        }
        return "/${segs[0]}"
    }

    fun tokenizeElementTextAndUrl(el: Element, pageUrl: String = ""): LongArray {
        val out = LongArray(NUM_TEXT_HASH_SLOTS)

        // Slots 0..3: Leading 24 non-whitespace BMP visible characters (100% bit-for-bit identical to Python)
        val rawTxt = el.text().trim()
        val sb = StringBuilder(24)
        for (i in 0 until rawTxt.length) {
            val ch = rawTxt[i]
            if (!ch.isWhitespace() && ch !in '\uD800'..'\uDFFF') {
                sb.append(ch)
                if (sb.length == 24) break
            }
        }
        val txtClean = sb.toString()
        val len = txtClean.length
        if (len >= 1) {
            out[0] = hashToken("t0:" + txtClean.substring(0, minOf(2, len)), TEXT_HASH_BUCKETS)
        }
        if (len >= 4) {
            out[1] = hashToken("t1:" + txtClean.substring(2, 4), TEXT_HASH_BUCKETS)
        }
        if (len >= 6) {
            out[2] = hashToken("t2:" + txtClean.substring(len - 4, len - 2), TEXT_HASH_BUCKETS)
        }
        if (len >= 3) {
            out[3] = hashToken("t3:" + txtClean.substring(len - 2, len), TEXT_HASH_BUCKETS)
        }

        // Slots 4..7: Own href/action/meta-url or first descendant `<a href>`
        val tname = el.normalName().lowercase(Locale.ROOT)
        var ownU = el.attr("href").trim().ifEmpty { el.attr("action").trim() }
        if (ownU.isEmpty() && tname == "meta") {
            val cVal = el.attr("content").trim()
            val lowC = cVal.lowercase(Locale.ROOT)
            if (lowC.startsWith("http://") || lowC.startsWith("https://") || lowC.startsWith("/")) {
                ownU = cVal
            }
        }
        if (ownU.isEmpty() && tname != "a") {
            for (aSub in el.select("a[href]")) {
                if (aSub === el) continue
                val hSub = aSub.attr("href").trim()
                if (hSub.isNotEmpty()) {
                    ownU = hSub
                    break
                }
            }
        }

        val lowU = ownU.lowercase(Locale.ROOT)
        if (ownU.isNotEmpty() &&
            !lowU.startsWith("javascript:") &&
            !lowU.startsWith("mailto:") &&
            !lowU.startsWith("tel:") &&
            !lowU.startsWith("data:") &&
            !lowU.startsWith("#")
        ) {
            val (path, qStr) = splitUrlPathAndQuery(pageUrl, ownU)
            val segs = path.split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
            if (segs.isNotEmpty()) {
                out[4] = hashToken("u0:" + normUrlSeg(segs[0]), TEXT_HASH_BUCKETS)
            }
            if (segs.size >= 2) {
                out[5] = hashToken("u1:" + normUrlSeg(segs[1]), TEXT_HASH_BUCKETS)
            }
            if (segs.isNotEmpty()) {
                val kind = if (path.endsWith("/")) "dir" else "file"
                out[6] = hashToken("ul:$kind:${normUrlSeg(segs.last())}", TEXT_HASH_BUCKETS)
            }
            if (qStr.isNotEmpty()) {
                for (part in qStr.split('&')) {
                    val k = part.substringBefore('=').trim().lowercase(Locale.ROOT)
                    if (k.isNotEmpty()) {
                        out[7] = hashToken("uq:" + normUrlSeg(k).take(16), TEXT_HASH_BUCKETS)
                        break
                    }
                }
            }
        }

        return out
    }

    fun evaluateContainerNarrativeMetrics(container: Element): ContainerNarrativeMetrics {
        val paras = extractCleanParagraphsFromContainer(container)
        var totalCjk = 0
        var narrativeCjk = 0
        var noiseLineCjk = 0
        var punctChars = 0
        val nLines = paras.size

        for (idx in paras.indices) {
            val ln = paras[idx]
            val cjk = countCjk(ln)
            val punct = countSentPunct(ln)
            totalCjk += cjk
            punctChars += punct
            val isRawNoiseKw = WRAPPER_NOISE_LINE_RE.containsMatchIn(ln)
            val isHardFooterKw = ln.contains("Copyright") || ln.contains("ICP备") ||
                ln.contains("本站所有小说") || ln.contains("作者版权投诉快速通道")
            val isNoiseKw = isRawNoiseKw && (ln.length <= 34 || punct == 0 || isHardFooterKw)
            val hasUrlToken = ln.contains("http://") || ln.contains("https://") || ln.contains("www.")
            val isShortDialogueOrSent = cjk >= 3 && punct >= 1 && !hasUrlToken && (
                ln.contains('“') || ln.contains('”') || ln.contains('？') || ln.contains('！') ||
                    ln.endsWith("。") || ln.endsWith("？") || ln.endsWith("！") || ln.endsWith("”") || ln.endsWith("…")
                )
            val isPureStory = !isNoiseKw && !hasUrlToken && punct >= 1 &&
                ((ln.length >= 14 && cjk >= 8) || isShortDialogueOrSent)
            if (isPureStory) {
                narrativeCjk += cjk
            } else {
                val isEdge = idx < 3 || idx >= nLines - 5
                if (isNoiseKw) {
                    noiseLineCjk += (cjk * (if (isEdge) 1.5f else 1.15f)).toInt() + 6
                } else if (punct == 0 && ln.length >= 4) {
                    if (!(idx == 0 && ln.length <= 45 && CHAPTER_TITLE_RE.containsMatchIn(ln))) {
                        noiseLineCjk += cjk
                    }
                }
            }
        }

        val rawLinkCjk = container.select("a[href]").take(120).sumOf { countCjk(it.text()) }
        val denom = maxOf(1f, (totalCjk + rawLinkCjk).toFloat())
        val wrapperNoiseRatio = minOf(1f, (noiseLineCjk + 0.85f * rawLinkCjk) / denom)
        return ContainerNarrativeMetrics(
            paragraphs = paras,
            totalCjk = totalCjk,
            narrativeCjk = narrativeCjk,
            punctChars = punctChars,
            rawLinkCjk = rawLinkCjk,
            wrapperNoiseRatio = wrapperNoiseRatio
        )
    }

    fun buildElementSelector(el: Element): String {
        val elId = el.id().trim()
        if (isStableCssToken(elId)) return "#$elId"

        val stableCls = el.classNames().firstOrNull { isStableCssToken(it) }
        if (stableCls != null) return "${el.normalName()}.$stableCls"

        val chain = ArrayList<String>(4)
        chain.add(el.normalName())
        var cur = el.parent()
        var steps = 0
        while (cur != null && cur.normalName() !in setOf("#root", "html", "body") && steps < 3) {
            val pid = cur.id().trim()
            if (isStableCssToken(pid)) {
                chain.add("#$pid")
                return chain.asReversed().joinToString(" > ")
            }
            val pCls = cur.classNames().firstOrNull { isStableCssToken(it) }
            if (pCls != null) {
                chain.add("${cur.normalName()}.$pCls")
                return chain.asReversed().joinToString(" > ")
            }
            chain.add(cur.normalName())
            cur = cur.parent()
            steps += 1
        }
        return chain.asReversed().joinToString(" > ")
    }

    fun extractCleanParagraphsFromContainer(container: Element): List<String> {
        val clone = Jsoup.parseBodyFragment(container.outerHtml())
        clone.select("nav, header, footer, select, textarea, form, button").remove()
        val uiGarbage = ArrayList<Element>()
        for (uiEl in clone.allElements) {
            if (uiEl === clone) continue
            val cStr = uiEl.className()
            val attrUi = "${uiEl.id()} $cStr"
            if (INLINE_COMMENT_WIDGET_ATTR_RE.containsMatchIn(attrUi)) {
                uiGarbage.add(uiEl)
            } else if (uiEl.normalName().lowercase(Locale.ROOT) in setOf("i", "sup", "span") &&
                INLINE_BADGE_ATTR_RE.containsMatchIn(cStr)
            ) {
                val bTxt = uiEl.text().trim()
                if (bTxt.length in 1..6 && bTxt.all { it.isDigit() }) {
                    uiGarbage.add(uiEl)
                }
            }
        }
        uiGarbage.forEach { it.remove() }
        val rootEl = clone.body().children().firstOrNull() ?: clone.body()
        val directTxtCjk = rootEl.textNodes().sumOf { countCjk(it.getWholeText()) }
        val hasManyBrs = clone.select("br").size >= 4 && directTxtCjk >= 120

        val garbage = ArrayList<Element>()
        for (sub in clone.select("div, p, ul, span, font, i, em, cite, dfn, b, strong")) {
            if (sub === rootEl) continue
            val subTxt = sub.text().trim()
            if (subTxt.isEmpty() || subTxt.length > 95) continue
            val subLinks = sub.select("a[href]")
            if (INLINE_NAV_BAR_TEXT_RE.matches(subTxt)) {
                garbage.add(sub)
            } else if (subLinks.size >= 2) {
                val linkLen = subLinks.sumOf { it.text().trim().length }
                val compactLen = subTxt.replace(" ", "").length
                if (compactLen > 0 && linkLen >= (compactLen * 0.72f).toInt()) {
                    garbage.add(sub)
                }
            } else if (hasManyBrs && sub.normalName() in setOf("span", "font", "i", "cite", "dfn") &&
                INLINE_WATERMARK_SPAN_RE.containsMatchIn(subTxt)
            ) {
                garbage.add(sub)
            }
        }
        garbage.forEach { it.remove() }
        clone.select("br").forEach { br -> br.replaceWith(TextNode("\n")) }
        clone.select("p, div, li, tr, h1, h2, h3").forEach { blk ->
            blk.before(TextNode("\n"))
            blk.after(TextNode("\n"))
        }
        val rawText = clone.body().wholeText().replace(ASCII_CTRL_GARBAGE_RE, "")
        return rawText.lineSequence()
            .map { ln -> WHITESPACE_COLLAPSE_RE.replace(ln, " ").trim() }
            .filter { it.isNotEmpty() }
            .toList()
    }

    fun extractSubpageIndex(urlOrPath: String): Int {
        if (urlOrPath.isBlank()) return 0
        val raw = urlOrPath.trim()
        val qPart = if ('?' in raw) raw.substringAfter('?').substringBefore('#') else ""
        val pPart = raw.substringBefore('?').substringBefore('#')
        if (qPart.isNotEmpty()) {
            SUBPAGE_QUERY_IDX_RE.find(qPart)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        }
        SUBPAGE_DIR_IDX_RE.find(pPart)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        SUBPAGE_FILE_IDX_RE.find(pPart)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return 0
    }

    fun stripSubpageStem(urlPath: String): String {
        if (urlPath.isBlank()) return ""
        var p = urlPath.substringBefore('?').substringBefore('#')
        p = SUBPAGE_STEM_FILE_STRIP_RE.replace(p, "")
        p = SUBPAGE_STEM_DIR_STRIP_RE.replace(p, "$1")
        p = HTML_EXT_STRIP_RE.replace(p, "")
        return p.trimEnd('/')
    }

    fun isForwardSubpageLink(pageUrl: String, fullHref: String, anchorText: String = ""): Boolean {
        val normTxt = normalizeNavLabel(anchorText)
        if (PREV_CHAPTER_TEXT_RE.matches(normTxt) || normTxt.contains("上一") || normTxt.contains("上页")) return false
        if (anchorText.isNotEmpty() &&
            CHAPTER_TITLE_RE.containsMatchIn(anchorText) &&
            !anchorText.contains('页') &&
            !anchorText.contains('頁') &&
            !anchorText.contains("小节")
        ) {
            return false
        }
        if (fullHref.isBlank() || !SUBPAGE_HREF_RE.containsMatchIn(fullHref)) return false
        val candIdx = extractSubpageIndex(fullHref)
        if (candIdx < 1) return false
        if (pageUrl.isBlank()) return candIdx >= 2 && !NEXT_CHAPTER_TEXT_RE.matches(normTxt)
        val curIdx = extractSubpageIndex(pageUrl)
        if (candIdx <= curIdx) return false
        val hPath = extractPathSafe(fullHref)
        val pStem = stripSubpageStem(extractPathSafe(pageUrl))
        val hStem = stripSubpageStem(hPath)
        if (pStem.isEmpty() || hStem.isEmpty() || pStem != hStem) return false
        if (NEXT_CHAPTER_TEXT_RE.matches(normTxt)) {
            val stemLeaf = pStem.substringAfterLast('/')
            if (!UNDERSCORE_LOW_SUBPAGE_RE.containsMatchIn(hPath)) return false
            val hasValidChStem = TRAILING_4DIGITS_RE.containsMatchIn(stemLeaf) ||
                (curIdx == 0 && stemLeaf.isNotEmpty() && stemLeaf.all { it.isDigit() } && pStem.split('/').count { it.isNotEmpty() } >= 2)
            if (!hasValidChStem) return false
            return if (curIdx == 0) (candIdx == 1 || candIdx == 2) else (curIdx <= 5 && candIdx == curIdx + 1)
        }
        if (curIdx == 0) {
            return candIdx == 1 || candIdx == 2
        }
        if (candIdx > curIdx + 2) return false
        return true
    }

    private fun elementSiblingSignature(el: Element): String {
        val tname = el.normalName().lowercase(Locale.ROOT)
        val cls0 = el.classNames().firstOrNull().orEmpty().lowercase(Locale.ROOT)
        val cls0Norm = DIGITS_RE.replace(cls0, "#").take(16)
        return "$tname.$cls0Norm"
    }

    fun featurizeRealHtmlPage(
        htmlDoc: String,
        pageUrl: String = "",
        maxNodes: Int = MAX_DOM_NODES
    ): ExtractedDomPageFeatures {
        val doc = buildCleanDocument(htmlDoc, pageUrl)
        val rawBody = doc.body()
        val useRawBody = rawBody != null && rawBody.allElements.size >= 6
        val body: Element = if (useRawBody) rawBody else doc
        val headMetas = doc.head()?.select("meta")?.filter { m ->
            val prop = m.attr("property").ifEmpty { m.attr("name") }.lowercase(Locale.ROOT)
            prop.startsWith("og:novel:") || prop == "client"
        }.orEmpty()
        val bodyTags = if (useRawBody) {
            val directBareTocItems = body.children().count { ch ->
                ch.normalName().lowercase(Locale.ROOT) in setOf("li", "dd", "a")
            }
            val rest = body.allElements.filter { it !== body }
            if (directBareTocItems >= 8) listOf(body) + rest else rest
        } else {
            val headSet = doc.head()?.allElements?.toSet().orEmpty()
            doc.allElements.filter { el ->
                el !== doc && el !in headSet && el.normalName().lowercase(Locale.ROOT) !in setOf("html", "head", "body")
            }
        }
        val allTags = ArrayList<Element>(headMetas.size + bodyTags.size).apply {
            addAll(headMetas)
            addAll(bodyTags)
        }
        val totalDom = maxOf(1, allTags.size)

        data class RawCandidate(val priority: Float, val domOrder: Int, val el: Element, val depth: Int)
        val rawCandidates = ArrayList<RawCandidate>()

        allTags.forEachIndexed { domOrder, el ->
            val tname = el.normalName().lowercase(Locale.ROOT)
            if (tname !in INTERESTING_TAGS) return@forEachIndexed

            var depth = 0
            var p = el.parent()
            while (p != null && depth < 31) {
                depth += 1
                p = p.parent()
            }

            val txt = el.text().trim()
            val normTxt = normalizeNavLabel(txt)
            val tLen = txt.length

            val priority: Float = when {
                tname == "meta" -> {
                    val prop = el.attr("property").ifEmpty { el.attr("name") }.lowercase(Locale.ROOT)
                    if (prop.startsWith("og:novel:") || prop == "client") 98f else return@forEachIndexed
                }
                tname == "select" -> {
                    if (el.select("option").size >= 2) 94f else return@forEachIndexed
                }
                tname in setOf("form", "input", "button", "h1", "h2") -> 90f
                tname in setOf("ul", "ol", "dl", "table") -> {
                    val aCnt = el.select("a[href]").size
                    if (aCnt >= 2) 72f + minOf(28f, aCnt * 0.2f) else return@forEachIndexed
                }
                tname == "a" -> {
                    val href = el.attr("href").trim()
                    if (href.isEmpty() || href.startsWith("javascript:", ignoreCase = true) || href.startsWith("#")) {
                        return@forEachIndexed
                    }
                    val attrIdCls = "${el.id()} ${el.className()} ${el.attr("rel")}"
                    when {
                        SAME_CHAPTER_NEXT_TEXT_RE.matches(normTxt) ||
                            NEXT_CHAPTER_TEXT_RE.matches(normTxt) ||
                            PREV_CHAPTER_TEXT_RE.matches(normTxt) ||
                            VIEW_ALL_TOC_TEXT_RE.containsMatchIn(normTxt) ||
                            TOC_NEXT_PAGE_TEXT_RE.matches(normTxt) ||
                            TOC_LAST_PAGE_TEXT_RE.matches(normTxt) ||
                            SUBPAGE_HREF_RE.containsMatchIn(href) ||
                            VIEW_ALL_TOC_HREF_RE.containsMatchIn(href) ||
                            NEXT_ATTR_ID_RE.containsMatchIn(attrIdCls) ||
                            normTxt.contains("下一") ||
                            normTxt.contains("目录") ||
                            normTxt.contains("全部章") -> 96f
                        (tLen in 1..40 || (tLen <= 220 && (el.selectFirst("h1, h2, h3, h4, strong, b") != null || BOOK_CARD_HREF_RE.containsMatchIn(href)))) &&
                            !CHAPTER_TITLE_RE.containsMatchIn(extractBookTitleFromAnchor(el).ifEmpty { txt }) &&
                            !TOC_NAV_NOISE_RE.matches(normTxt) && !CHAPTER_LEAF_HREF_RE.containsMatchIn(href) -> {
                            var inCardCtx = false
                            var anc = el.parent()
                            var hop = 0
                            while (anc != null && hop < 3) {
                                if (anc.normalName().lowercase(Locale.ROOT) in setOf("li", "tr", "dd", "dl", "td", "h1", "h2", "h3", "h4", "p", "div", "span", "article", "section")) {
                                    val aSib = anc.select("a[href]").size
                                    if (aSib in 1..10) {
                                        inCardCtx = true
                                        break
                                    }
                                }
                                anc = anc.parent()
                                hop += 1
                            }
                            if (BOOK_CARD_HREF_RE.containsMatchIn(href) || inCardCtx) {
                                if (BOOK_CARD_HREF_RE.containsMatchIn(href)) 66f else 54f
                            } else {
                                return@forEachIndexed
                            }
                        }
                        CHAPTER_TITLE_RE.containsMatchIn(txt) -> 24f
                        else -> return@forEachIndexed
                    }
                }
                tname == "td" -> {
                    if (tLen >= 120 && countCjk(txt) >= 90) 48f else return@forEachIndexed
                }
                tname in setOf("li", "tr", "dd") -> {
                    if (tLen !in 4..420) return@forEachIndexed
                    val aIn = el.select("a[href]")
                    if (aIn.size !in 1..8) return@forEachIndexed
                    val hasChOnly = aIn.size == 1 && CHAPTER_TITLE_RE.containsMatchIn(aIn[0].text().trim()) && tLen < 45
                    if (hasChOnly) return@forEachIndexed
                    if (tname == "tr" && el.selectFirst("th") != null) return@forEachIndexed
                    56f
                }
                tname in setOf("dt", "h3", "h4") -> {
                    if (tLen in 2..80) 46f else return@forEachIndexed
                }
                tname == "body" -> 88f
                tname in setOf("div", "section", "article", "main") -> {
                    val aAllDiv = el.select("a[href]")
                    val aCntDiv = aAllDiv.size
                    if (tLen < 16 && el.selectFirst("form, input, select") == null) {
                        if (tLen >= 2 && aCntDiv in 1..6 && aAllDiv.any { BOOK_CARD_HREF_RE.containsMatchIn(it.attr("href")) }) {
                            rawCandidates.add(RawCandidate(56f, domOrder, el, depth))
                        }
                        return@forEachIndexed
                    }
                    val directStrCjk = el.textNodes().sumOf { countCjk(it.getWholeText()) }
                    val directPChildren = el.children().count { it.normalName() in setOf("p", "dd", "li") }
                    val brCnt = el.select("br").size
                    val cardBonus = if (BOOK_CARD_ATTR_CUE_RE.containsMatchIn("${el.id()} ${el.className()}")) 18f else 0f
                    val baseDivPrio = 40f + cardBonus + minOf(52f, (directStrCjk + directPChildren * 40 + brCnt * 15) / 30f)
                    val tocDivPrio = if (aCntDiv >= 15) (72f + minOf(24f, aCntDiv * 0.05f)) else 0f
                    maxOf(baseDivPrio, tocDivPrio)
                }
                tname == "p" -> {
                    if (tLen < 10) return@forEachIndexed
                    val aIn = el.select("a[href]")
                    if (aIn.size in 1..4 && tLen <= 160 && aIn.any { BOOK_CARD_HREF_RE.containsMatchIn(it.attr("href")) }) {
                        58f
                    } else if (tLen >= 15) {
                        15f + minOf(15f, tLen / 40f)
                    } else {
                        return@forEachIndexed
                    }
                }
                else -> 10f
            }
            rawCandidates.add(RawCandidate(priority, domOrder, el, depth))
        }

        val selected = if (rawCandidates.size > maxNodes) {
            rawCandidates
                .sortedWith(compareByDescending<RawCandidate> { it.priority }.thenBy { it.domOrder })
                .take(maxNodes)
                .sortedBy { it.domOrder }
        } else {
            rawCandidates.sortedBy { it.domOrder }
        }

        val n = selected.size
        if (n == 0) {
            return ExtractedDomPageFeatures(
                document = doc,
                elements = emptyList(),
                selectors = emptyList(),
                tagIds = LongArray(0),
                parentTagIds = LongArray(0),
                depthIds = LongArray(0),
                attrHashIds = emptyArray(),
                textHashIds = emptyArray(),
                denseFeats = emptyArray()
            )
        }

        val bodyFullTxt = body.text()
        val pageTotalCjk = maxOf(1, countCjk(bodyFullTxt))
        val pageIsAntibot = if (bodyFullTxt.length < 900 && BLOCKED_CHALLENGE_RE.containsMatchIn(bodyFullTxt)) 1f else 0f

        val parentSigCounts = HashMap<Pair<Int, String>, Int>(n * 2)
        for (cand in selected) {
            val parKey = System.identityHashCode(cand.el.parent()) to elementSiblingSignature(cand.el)
            parentSigCounts[parKey] = (parentSigCounts[parKey] ?: 0) + 1
        }

        val elements = ArrayList<Element>(n)
        val selectors = ArrayList<String>(n)
        val tagIds = LongArray(n)
        val parentTagIds = LongArray(n)
        val depthIds = LongArray(n)
        val attrHashIds = Array(n) { LongArray(6) }
        val textHashIds = Array(n) { LongArray(NUM_TEXT_HASH_SLOTS) }
        val dense = Array(n) { FloatArray(NUM_DENSE_FEATURES) }

        selected.forEachIndexed { idx, cand ->
            val el = cand.el
            val domOrd = cand.domOrder
            val depth = cand.depth
            elements.add(el)
            selectors.add(buildElementSelector(el))

            val tname = el.normalName().lowercase(Locale.ROOT)
            val pTname = el.parent()?.normalName()?.lowercase(Locale.ROOT).orEmpty().ifEmpty { "other" }
            tagIds[idx] = STAGE3A_TAG_TO_ID[tname] ?: 0L
            parentTagIds[idx] = STAGE3A_TAG_TO_ID[pTname] ?: 0L
            depthIds[idx] = minOf(31, depth).toLong()
            attrHashIds[idx] = tokenizeElementAttrs(el)
            textHashIds[idx] = tokenizeElementTextAndUrl(el, pageUrl)

            val txt = el.text().trim()
            val normTxt = normalizeNavLabel(txt)
            val cjkCnt = countCjk(txt)
            val punctCnt = countSentPunct(txt)
            val brCnt = el.select("br").size
            val directCjk = el.textNodes().sumOf { countCjk(it.getWholeText()) }
            val pChildren = el.children().count { it.normalName() == "p" }
            val liDdChildren = el.children().count { it.normalName() in setOf("li", "dd", "tr") }

            val links = el.select("a[href]")
            val aCnt = links.size
            val linkTxtCjk = links.take(120).sumOf { countCjk(it.text()) }
            var chLinkCnt = 0
            val chNums = ArrayList<Int>()
            for (a in links.take(80)) {
                val at = a.text().trim()
                if (CHAPTER_TITLE_RE.containsMatchIn(at)) {
                    chLinkCnt += 1
                    val numStr = FIRST_NUM_RE.find(at)?.groupValues?.getOrNull(1)
                    numStr?.toIntOrNull()?.let { chNums.add(it) }
                }
            }

            var ascPairs = 0
            var descPairs = 0
            for (k in 0 until (chNums.size - 1)) {
                if (chNums[k + 1] > chNums[k]) ascPairs += 1
                else if (chNums[k + 1] < chNums[k]) descPairs += 1
            }
            val totPairs = maxOf(1, ascPairs + descPairs)
            val ascRatio = if (chNums.isNotEmpty()) ascPairs.toFloat() / totPairs.toFloat() else 0f
            val descRatio = if (chNums.isNotEmpty()) descPairs.toFloat() / totPairs.toFloat() else 0f

            val propStr = el.attr("property")
            val attrBlob = listOf(
                el.id(),
                el.className(),
                el.attr("name"),
                el.attr("action"),
                propStr,
                el.attr("rel"),
                pTname
            ).joinToString(" ")

            val hrefStr = el.attr("href")
            val fullHref = resolveUrlSafe(pageUrl, hrefStr)
            val isPrevTxt = PREV_CHAPTER_TEXT_RE.matches(normTxt) || normTxt.contains("上一")
            val sameStemSubpage = if (tname == "a" && isForwardSubpageLink(pageUrl, fullHref, normTxt)) 1f else 0f
            val forwardSubpageHref = if (
                tname == "a" &&
                !isPrevTxt &&
                SUBPAGE_HREF_RE.containsMatchIn(hrefStr.ifBlank { fullHref }) &&
                (pageUrl.isBlank() || isForwardSubpageLink(pageUrl, fullHref, normTxt))
            ) {
                1f
            } else {
                0f
            }

            val nonLinkCjk = maxOf(0, cjkCnt - linkTxtCjk)
            val linkDensity = linkTxtCjk.toFloat() / maxOf(1, cjkCnt).toFloat()
            val punctDensity = punctCnt.toFloat() / maxOf(1, cjkCnt).toFloat()

            var prevHdrTxt = ""
            var prevSib = el.previousElementSibling()
            while (prevSib != null) {
                if (prevSib.normalName() in setOf("h1", "h2", "h3", "h4", "div", "dt", "p")) {
                    prevHdrTxt = prevSib.text().trim().take(40)
                    break
                }
                prevSib = prevSib.previousElementSibling()
            }

            val directTextPurity = directCjk.toFloat() / maxOf(1, cjkCnt).toFloat()
            val isViewAllToc = if (
                tname == "a" &&
                txt.length <= 32 && (
                    VIEW_ALL_TOC_TEXT_RE.containsMatchIn(normTxt) ||
                        (VIEW_ALL_TOC_HREF_RE.containsMatchIn(fullHref) &&
                            (normTxt.contains("目录") || normTxt.contains("章节") || normTxt.contains("全部") || normTxt.contains("更多") || normTxt.contains("展开")))
                    )
            ) {
                1f
            } else {
                0f
            }
            val isTocNextLink = if (
                tname == "a" &&
                !isPrevTxt &&
                sameStemSubpage < 0.5f &&
                (TOC_NEXT_PAGE_TEXT_RE.matches(normTxt) || NEXT_ATTR_ID_RE.containsMatchIn(attrBlob)) &&
                TOC_PAGE_HREF_RE.containsMatchIn(fullHref)
            ) {
                1f
            } else {
                0f
            }
            val optCnt = if (tname == "select") el.select("option").size else 0
            val isTocSelect = if (tname == "select" && optCnt >= 2) 1f else 0f
            val isLastPageLink = if (tname == "a" && TOC_LAST_PAGE_TEXT_RE.matches(normTxt)) 1f else 0f
            val isNextAttr = if (tname == "a" && NEXT_ATTR_ID_RE.containsMatchIn(attrBlob)) 1f else 0f

            val hasTh = tname == "tr" && el.selectFirst("th") != null
            val hasBookHrefInside = links.take(8).any { a ->
                val ah = a.attr("href")
                BOOK_CARD_HREF_RE.containsMatchIn(ah) && !CHAPTER_LEAF_HREF_RE.containsMatchIn(ah)
            }
            val hasAuthorMeta = if (AUTHOR_META_CUE_RE.containsMatchIn(txt.take(220)) || attrBlob.lowercase(Locale.ROOT).contains("author")) 1f else 0f
            val hasNonNavLinkInside = links.take(8).any { a ->
                val at = a.text().trim()
                at.length in 1..40 &&
                    !CHAPTER_TITLE_RE.containsMatchIn(at) &&
                    !TOC_NAV_NOISE_RE.matches(normalizeNavLabel(at)) &&
                    !CHAPTER_LEAF_HREF_RE.containsMatchIn(a.attr("href"))
            }
            val isBookCard = if (
                tname in setOf("div", "li", "tr", "dl", "dd", "p", "article", "section") &&
                !hasTh &&
                aCnt in 1..8 &&
                cjkCnt in 2..360 &&
                (hasBookHrefInside || BOOK_CARD_ATTR_CUE_RE.containsMatchIn(attrBlob) || (hasNonNavLinkInside && hasAuthorMeta > 0.5f))
            ) {
                1f
            } else {
                0f
            }
            val hTarget = hrefStr.ifBlank { fullHref }
            val aBookTitle = if (tname == "a") extractBookTitleFromAnchor(el) else ""
            val isBookLinkA = if (
                tname == "a" &&
                aBookTitle.length in 1..40 &&
                txt.length <= 220 &&
                !CHAPTER_TITLE_RE.containsMatchIn(aBookTitle) &&
                !TOC_NAV_NOISE_RE.matches(normalizeNavLabel(aBookTitle)) &&
                !CHAPTER_LEAF_HREF_RE.containsMatchIn(hTarget) &&
                (BOOK_CARD_HREF_RE.containsMatchIn(hTarget) || pTname in setOf("h1", "h2", "h3", "h4", "dt", "td", "li", "dd", "p", "span", "div", "strong", "b", "article"))
            ) {
                1f
            } else {
                0f
            }
            val isOgMeta = if (tname == "meta" && propStr.lowercase(Locale.ROOT).startsWith("og:novel:")) 1f else 0f
            val fullRevToc = if (chLinkCnt >= 15 && descRatio >= 0.78f) 1f else 0f

            var dualHdr = 0f
            if (tname in setOf("dl", "ul", "ol", "div") && chLinkCnt >= 12) {
                val childHdrs = el.children().filter { c ->
                    val ctn = c.normalName().lowercase(Locale.ROOT)
                    ctn in setOf("dt", "h1", "h2", "h3", "h4") || (ctn in setOf("li", "div") && c.selectFirst("a[href]") == null)
                }.map { it.text().trim().take(40) }
                if (childHdrs.size >= 2 && childHdrs.any { LATEST_CUE_RE.containsMatchIn(it) }) {
                    dualHdr = 1f
                }
            }
            val sibRepeats = parentSigCounts[System.identityHashCode(el.parent()) to elementSiblingSignature(el)] ?: 1
            val isPlaceholderOrBot = if (pageIsAntibot > 0.5f || PLACEHOLDER_CH_RE.containsMatchIn(txt.take(200))) 1f else 0f

            val row = dense[idx]
            row[0] = domOrd.toFloat() / totalDom.toFloat()
            row[1] = depth.toFloat() / 20f
            row[2] = (ln(1.0 + txt.length.toDouble()) / 10.0).toFloat()
            row[3] = (ln(1.0 + cjkCnt.toDouble()) / 10.0).toFloat()
            row[4] = (ln(1.0 + nonLinkCjk.toDouble()) / 10.0).toFloat()
            row[5] = cjkCnt.toFloat() / pageTotalCjk.toFloat()
            row[6] = (ln(1.0 + directCjk.toDouble()) / 9.0).toFloat()
            row[7] = (ln(1.0 + pChildren.toDouble()) / 5.0).toFloat()
            row[8] = (ln(1.0 + brCnt.toDouble()) / 5.0).toFloat()
            row[9] = (ln(1.0 + liDdChildren.toDouble()) / 6.0).toFloat()
            row[10] = (ln(1.0 + aCnt.toDouble()) / 6.0).toFloat()
            row[11] = (ln(1.0 + chLinkCnt.toDouble()) / 6.0).toFloat()
            row[12] = minOf(1f, linkDensity)
            row[13] = minOf(1f, punctDensity * 5f)
            row[14] = ascRatio
            row[15] = descRatio
            row[16] = if (chLinkCnt in 3..16 && domOrd.toFloat() / totalDom.toFloat() < 0.45f) 1f else 0f
            row[17] = if (chLinkCnt >= 18) 1f else 0f
            row[18] = if (CONTENT_ATTR_CUE_RE.containsMatchIn(attrBlob)) 1f else 0f
            row[19] = if (LATEST_CUE_RE.containsMatchIn(attrBlob) || LATEST_CUE_RE.containsMatchIn(prevHdrTxt)) 1f else 0f
            row[20] = if (TOC_CUE_RE.containsMatchIn(attrBlob) || TOC_CUE_RE.containsMatchIn(prevHdrTxt)) 1f else 0f
            row[21] = if (AD_CUE_RE.containsMatchIn(attrBlob) || AD_CUE_RE.containsMatchIn(txt.take(80))) 1f else 0f
            row[22] = if (SEARCH_ATTR_CUE_RE.containsMatchIn(attrBlob)) 1f else 0f
            row[23] = if (tname in setOf("h1", "h2", "h3") && CHAPTER_TITLE_RE.containsMatchIn(txt)) 1f else 0f
            row[24] = if (tname == "a" && SAME_CHAPTER_NEXT_TEXT_RE.matches(normTxt)) 1f else 0f
            row[25] = if (tname == "a" && NEXT_CHAPTER_TEXT_RE.matches(normTxt)) 1f else 0f
            row[26] = forwardSubpageHref
            row[27] = sameStemSubpage
            row[28] = if (tname == "form" || el.selectFirst("input") != null) 1f else 0f
            row[29] = if (tname == "input" && el.attr("type").ifEmpty { "text" }.lowercase(Locale.ROOT) in setOf("text", "search", "")) 1f else 0f
            row[30] = el.select("div, section, ul, table").size.toFloat() / 50f
            row[31] = if (nonLinkCjk >= 120 && linkDensity < 0.15f && punctCnt >= 4) 1f else 0f
            row[32] = directTextPurity
            row[33] = isViewAllToc
            row[34] = isTocNextLink
            row[35] = isTocSelect
            row[36] = (ln(1.0 + optCnt.toDouble()) / 5.0).toFloat()
            row[37] = isLastPageLink
            row[38] = isNextAttr
            row[39] = isBookCard
            row[40] = isBookLinkA
            row[41] = hasAuthorMeta
            row[42] = if (hasTh) 1f else 0f
            row[43] = isOgMeta
            row[44] = fullRevToc
            row[45] = dualHdr
            row[46] = (ln(1.0 + sibRepeats.toDouble()) / 4.0).toFloat()
            row[47] = isPlaceholderOrBot
        }

        return ExtractedDomPageFeatures(
            document = doc,
            elements = elements,
            selectors = selectors,
            tagIds = tagIds,
            parentTagIds = parentTagIds,
            depthIds = depthIds,
            attrHashIds = attrHashIds,
            textHashIds = textHashIds,
            denseFeats = dense
        )
    }

    internal fun resolveUrlSafe(baseUrl: String, href: String): String {
        val h = href.trim()
        if (h.isEmpty()) return ""
        if (h.startsWith("http://", ignoreCase = true) || h.startsWith("https://", ignoreCase = true)) return h
        if (baseUrl.isBlank()) return h
        return runCatching { URI.create(baseUrl.trim()).resolve(h).toString() }.getOrElse {
            val bTrim = baseUrl.trim()
            val schemePos = bTrim.indexOf("://")
            if (schemePos >= 0) {
                val hostEnd = bTrim.indexOf('/', schemePos + 3)
                val origin = if (hostEnd >= 0) bTrim.substring(0, hostEnd) else bTrim
                if (h.startsWith("/")) return origin + h
                val (resolvedPath, qStr) = splitUrlPathAndQuery(bTrim, h)
                return if (qStr.isNotEmpty()) "$origin$resolvedPath?$qStr" else "$origin$resolvedPath"
            }
            h
        }
    }

    internal fun extractPathSafe(url: String): String {
        return extractPurePath(url)
    }

    private fun tokenizeElementAttrs(el: Element): LongArray {
        val tokens = ArrayList<String>(8)
        for (k in listOf("id", "name", "type", "method", "property", "rel")) {
            val v = el.attr(k).trim().lowercase(Locale.ROOT)
            if (v.isNotEmpty()) {
                for (part in NON_ALNUM_SPLIT_RE.split(v)) {
                    if (part.isNotEmpty()) {
                        tokens.add("$k:${DIGITS_RE.replace(part, "#").take(20)}")
                    }
                }
            }
        }
        for (c in el.classNames().take(4)) {
            val cClean = DIGITS_RE.replace(c.trim().lowercase(Locale.ROOT), "#")
            if (cClean.isNotEmpty()) {
                tokens.add("c:${cClean.take(20)}")
            }
        }
        val href = (el.attr("href").ifEmpty { el.attr("action") }.ifEmpty { el.attr("content") }).trim().lowercase(Locale.ROOT)
        val elTxt = normalizeNavLabel(el.text().trim())
        if (href.isNotEmpty() && !href.startsWith("javascript")) {
            if (SUBPAGE_HREF_RE.containsMatchIn(href) && !PREV_CHAPTER_TEXT_RE.matches(elTxt) && !elTxt.contains("上一")) {
                tokens.add("href:subpage_2")
            }
            if (VIEW_ALL_TOC_HREF_RE.containsMatchIn(href)) {
                tokens.add("href:all_toc")
            }
            val path = extractPurePath(href)
            path.split('/').filter { it.isNotEmpty() }.take(3).forEach { seg ->
                tokens.add("h:${DIGITS_RE.replace(seg, "#").take(16)}")
            }
        }
        val out = LongArray(6)
        for (i in 0 until minOf(6, tokens.size)) {
            out[i] = hashToken(tokens[i], ATTR_HASH_BUCKETS)
        }
        return out
    }

    private fun isStableCssToken(tok: String): Boolean {
        if (tok.length !in 2..32) return false
        if (tok[0].isDigit()) return false
        if (tok.count { it.isDigit() } >= 4 || STABLE_CSS_HEX_RE.matches(tok)) return false
        return STABLE_CSS_TOKEN_RE.matches(tok)
    }
}
