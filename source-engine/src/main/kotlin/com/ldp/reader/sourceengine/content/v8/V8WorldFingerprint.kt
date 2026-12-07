package com.ldp.reader.sourceengine.content.v8

import java.security.MessageDigest
import kotlin.math.ln

enum class V8WorldCategory(val weight: Double) {
    ORG(1.4),
    TECHNIQUE(1.5),
    ARTIFACT(1.4),
    RANK(1.3),
    LOCATION(1.3),
    QUOTED_TERM(1.6),
    ALNUM(1.5)
}

data class V8WorldTerm(
    val key: String,
    val category: V8WorldCategory,
    val weight: Double,
    val chapterHits: Int,
    val totalHits: Int
)

data class V8WorldMatch(
    val ownWorldScore: Double,
    val ownWorldHits: Int,
    val own34Hits: Int,
    val foreignWorldAllScore: Double,
    val foreignWorldAllHits: Int
)

class V8WorldFingerprint private constructor(
    val terms: Map<String, V8WorldTerm>,
    private val cjkTerms: List<String>,
    private val refTextNorm: String,
    private val refTextLow: String,
    private val refAlnumTokens: Set<String>,
    val referenceCount: Int,
    val cacheSignature: String
) {
    val usable: Boolean
        get() = referenceCount >= 2 && terms.isNotEmpty()

    fun match(text: String): V8WorldMatch {
        if (text.isBlank()) {
            return V8WorldMatch(0.0, 0, 0, 0.0, 0)
        }
        val candTerms = extractWorldTerms(text)

        var ownScore = 0.0
        var ownHits = 0
        var own34Hits = 0
        terms.forEach { (termKey, info) ->
            val cnt = if (termKey.startsWith(ALNUM_PREFIX)) {
                candTerms[termKey]?.count ?: 0
            } else {
                countOccurrences(text, termKey)
            }
            if (cnt > 0) {
                ownScore += ln(1.0 + cnt.toDouble()) * info.weight
                ownHits += 1
                if (termKey.length >= 3 && !termKey.startsWith(ALNUM_PREFIX)) {
                    own34Hits += 1
                } else if (termKey.startsWith(ALNUM_PREFIX) && termKey.length - ALNUM_PREFIX.length >= 3) {
                    own34Hits += 1
                }
            }
        }

        var foreignAllScore = 0.0
        var foreignAllHits = 0
        candTerms.forEach { (termKey, entry) ->
            val cnt = entry.count
            if (cnt < 2) return@forEach
            if (termKey in terms) return@forEach

            val isAlnum = termKey.startsWith(ALNUM_PREFIX)
            val rawTerm = if (isAlnum) termKey.substring(ALNUM_PREFIX.length) else termKey
            if (isAlnum) {
                if ('-' !in rawTerm) {
                    if (rawTerm in refAlnumTokens) return@forEach
                } else {
                    if (containsBoundaryToken(refTextLow, rawTerm)) return@forEach
                }
            } else {
                if (refTextNorm.contains(rawTerm)) return@forEach
            }
            if (!isAlnum && cjkTerms.any { own -> rawTerm.contains(own) || own.contains(rawTerm) }) {
                return@forEach
            }

            foreignAllScore += ln(1.0 + cnt.toDouble()) * entry.category.weight
            foreignAllHits += 1
        }

        return V8WorldMatch(
            ownWorldScore = ownScore,
            ownWorldHits = ownHits,
            own34Hits = own34Hits,
            foreignWorldAllScore = foreignAllScore,
            foreignWorldAllHits = foreignAllHits
        )
    }

    fun tailSliceScore(text: String, offset: Int): V8WorldMatch {
        if (text.isBlank()) return V8WorldMatch(0.0, 0, 0, 0.0, 0)
        val safeOffset = offset.coerceIn(0, text.length)
        if (safeOffset >= text.length) return V8WorldMatch(0.0, 0, 0, 0.0, 0)
        return match(text.substring(safeOffset))
    }

    companion object {
        fun build(
            referenceTexts: List<String>,
            knownCastNames: Set<String> = emptySet(),
            minChapterHits: Int = 1
        ): V8WorldFingerprint {
            val cleanedRefs = referenceTexts.filter { it.isNotBlank() }
            if (cleanedRefs.isEmpty()) {
                return V8WorldFingerprint(emptyMap(), emptyList(), "", "", emptySet(), 0, "empty")
            }

            val knownLower = knownCastNames.mapTo(HashSet(knownCastNames.size * 2)) { it.lowercase() }
            val chHits = LinkedHashMap<String, Int>()
            val totHits = LinkedHashMap<String, Int>()
            val catMap = LinkedHashMap<String, V8WorldCategory>()

            cleanedRefs.forEach { refText ->
                val tdict = extractWorldTerms(refText)
                tdict.forEach { (termKey, entry) ->
                    val rawTerm = if (termKey.startsWith(ALNUM_PREFIX)) {
                        termKey.substring(ALNUM_PREFIX.length)
                    } else {
                        termKey
                    }
                    if (rawTerm in knownCastNames || rawTerm.lowercase() in knownLower) {
                        return@forEach
                    }
                    chHits[termKey] = (chHits[termKey] ?: 0) + 1
                    totHits[termKey] = (totHits[termKey] ?: 0) + entry.count
                    catMap.putIfAbsent(termKey, entry.category)
                }
            }

            val kept = LinkedHashMap<String, V8WorldTerm>()
            chHits.forEach { (termKey, chCount) ->
                val totalCount = totHits[termKey] ?: 0
                if (chCount >= minChapterHits || (minChapterHits == 1 && totalCount >= 2)) {
                    if (totalCount < 2) return@forEach
                    val category = catMap.getValue(termKey)
                    val rawLen = if (termKey.startsWith(ALNUM_PREFIX)) {
                        termKey.length - ALNUM_PREFIX.length
                    } else {
                        termKey.length
                    }
                    val nRefs = cleanedRefs.size
                    val effectiveChHitsMinus1 = if (nRefs > 5 && nRefs > 1) {
                        ((chCount - 1) * 4.0 / (nRefs - 1)).coerceAtMost(4.0)
                    } else {
                        (chCount - 1).coerceAtMost(4).toDouble()
                    }
                    val lenBonus = if (rawLen >= 3) 1.25 else 0.85
                    val weight = category.weight *
                        lenBonus *
                        (1.0 + 0.5 * effectiveChHitsMinus1) *
                        (1.0 + 0.25 * ln(1.0 + totalCount.toDouble()))
                    kept[termKey] = V8WorldTerm(
                        key = termKey,
                        category = category,
                        weight = weight,
                        chapterHits = chCount,
                        totalHits = totalCount
                    )
                }
            }

            val refJoined = cleanedRefs.joinToString("\n")
            val refLow = refJoined.lowercase()
            val refAlnumTokens = ALNUM_SCAN_REGEX.findAll(refLow).mapTo(HashSet()) { it.value }
            val cjkTerms = kept.keys.filter { !it.startsWith(ALNUM_PREFIX) }
            val signature = signatureFor(kept, cleanedRefs.size)
            return V8WorldFingerprint(
                terms = kept,
                cjkTerms = cjkTerms,
                refTextNorm = refJoined,
                refTextLow = refLow,
                refAlnumTokens = refAlnumTokens,
                referenceCount = cleanedRefs.size,
                cacheSignature = signature
            )
        }

        internal fun extractWorldTerms(text: String): Map<String, ExtractedTermCount> {
            val counts = LinkedHashMap<String, Int>()
            val cats = LinkedHashMap<String, V8WorldCategory>()

            fun add(termKey: String, category: V8WorldCategory) {
                counts[termKey] = (counts[termKey] ?: 0) + 1
                cats.putIfAbsent(termKey, category)
            }

            for ((regex, category) in CJK_CATEGORY_PATTERNS) {
                regex.findAll(text).forEach { match ->
                    val cleaned = cleanExtractedCjk(match.groupValues[1]) ?: return@forEach
                    if (cleaned.length >= 2) {
                        add(cleaned, category)
                    }
                }
            }

            QUOTED_RE.findAll(text).forEach { match ->
                val inner = match.groupValues[1].trim()
                if (inner.length !in 2..8) return@forEach
                if (inner.any { ch -> ch in QUOTED_REJECT_PUNCT }) return@forEach
                if (inner[0] in QUOTED_LEAD_STOP) return@forEach
                if (inner in GENERIC_WORLD_TERMS || inner in V8BookCastProfile.V5_STOP_WORDS) return@forEach
                add(inner, V8WorldCategory.QUOTED_TERM)
            }

            if (containsAsciiLetter(text)) {
                text.lineSequence().forEach { line ->
                    val low = line.lowercase()
                    if (low.contains("http://") ||
                        low.contains("https://") ||
                        low.contains("www.") ||
                        low.contains("function(") ||
                        low.contains("();") ||
                        low.contains("script")
                    ) {
                        return@forEach
                    }
                    ALNUM_RE.findAll(line).forEach { match ->
                        val tl = match.groupValues[0].lowercase()
                        if (tl.length < 2 || tl in V8BookCastProfile.ALNUM_STOP_WORDS || tl in ROMAN_NUMERALS) {
                            return@forEach
                        }
                        add(ALNUM_PREFIX + tl, V8WorldCategory.ALNUM)
                    }
                }
            }

            val out = LinkedHashMap<String, ExtractedTermCount>(counts.size)
            counts.forEach { (termKey, cnt) ->
                out[termKey] = ExtractedTermCount(cats.getValue(termKey), cnt)
            }
            return out
        }

        private fun cleanExtractedCjk(raw: String): String? {
            var s = raw.trim()
            while (s.length > 2 && s[0] in WORLD_LEAD_STOP) {
                s = s.substring(1)
            }
            if (s.length !in 2..6) return null
            if (s.any { ch -> ch in WORLD_STOP_CHARS }) return null
            if (s in GENERIC_WORLD_TERMS || s in V8BookCastProfile.V5_STOP_WORDS) return null
            if (s.last() in TRAILING_VERB_PARTICLES) return null
            return s
        }

        private fun containsAsciiLetter(text: String): Boolean {
            for (i in text.indices) {
                val c = text[i]
                if (c in 'A'..'Z' || c in 'a'..'z') return true
            }
            return false
        }

        private fun isAlnumOrUnderscore(c: Char): Boolean {
            return c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_'
        }

        private fun containsBoundaryToken(text: String, needle: String): Boolean {
            if (needle.isEmpty() || text.length < needle.length) return false
            var fromIndex = 0
            while (true) {
                val found = text.indexOf(needle, fromIndex)
                if (found < 0) return false
                val end = found + needle.length
                val leftOk = found == 0 || !isAlnumOrUnderscore(text[found - 1])
                val rightOk = end == text.length || !isAlnumOrUnderscore(text[end])
                if (leftOk && rightOk) return true
                fromIndex = found + 1
            }
        }

        private fun countOccurrences(text: String, needle: String): Int {
            if (needle.isEmpty() || text.length < needle.length) return 0
            var count = 0
            var fromIndex = 0
            while (true) {
                val found = text.indexOf(needle, fromIndex)
                if (found < 0) break
                count += 1
                fromIndex = found + needle.length
            }
            return count
        }

        private fun signatureFor(terms: Map<String, V8WorldTerm>, refCount: Int): String {
            val payload = buildString {
                append(refCount).append('|')
                terms.keys.sorted().take(64).forEach { key ->
                    val t = terms.getValue(key)
                    append(key).append(':').append(t.chapterHits).append(':').append(t.totalHits).append(',')
                }
            }
            val bytes = MessageDigest.getInstance("MD5").digest(payload.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { byte -> "%02x".format(byte) }
        }

        internal data class ExtractedTermCount(
            val category: V8WorldCategory,
            val count: Int
        )

        private const val ALNUM_PREFIX = "alnum:"

        private val ORG_RE = Regex(
            """([\u4e00-\u9fff]{1,4}(?:宗门|道宗|剑宗|魔宗|仙宗|圣宗|神宗|宗|派|教|阁|殿|宫|院|堂|帮|盟|会|社|团|军|卫|司|局|署|族|氏|帝国|王国|王朝|朝廷|学院|研究院|协会|公会|俱乐部|战队|公司|集团|银行|医院|警局|派出所|舰队|基地))"""
        )
        private val TECH_SUF_RE = Regex(
            """([\u4e00-\u9fff]{1,4}(?:神功|心法|剑法|刀法|枪法|拳法|掌法|指法|步法|身法|秘术|禁术|战技|斗技|魂技|武技|武魂|神通|阵法|魔法|奥术|异能|绝学|宝典|秘籍|宝术|诀|咒|印))"""
        )
        private val TECH_CTX_RE = Regex(
            """(?:修炼|运转|施展|催动|使出|悟出|练成)([\u4e00-\u9fff]{2,5})(?=[，。！？、；：“”\s的了着])"""
        )
        private val ART_SUF_RE = Regex(
            """([\u4e00-\u9fff]{1,4}(?:飞剑|长剑|灵剑|神剑|宝剑|战刀|长刀|神兵|法宝|灵宝|至宝|法器|灵器|仙器|神器|圣器|古宝|阵盘|玉简|储物袋|储物戒|丹药|灵丹|仙丹|神丹|药丸|灵药|灵草|灵石|晶核|魂环|魂骨|光甲|机甲|战甲|飞船|战舰|星舰|芯片|号))"""
        )
        private val ART_CTX_RE = Regex(
            """(?:祭出|吞服|服下|炼制|佩戴|手持|驾驭)([\u4e00-\u9fff]{2,5})(?=[，。！？、；：“”\s的了着])"""
        )
        private val RANK_RE = Regex(
            """([\u4e00-\u9fff]{1,3}(?:初期|中期|后期|巅峰|圆满)|(?:炼气|筑基|结丹|金丹|元婴|化神|炼虚|合体|大乘|渡劫|先天|后天|灵胎|神桥|斗者|斗师|斗王|斗皇|斗宗|斗尊|斗圣|斗帝|魂士|魂师|魂尊|魂宗|魂王|魂帝|魂圣|序列)[一二三四五六七八九十\d层重阶品级]{0,2}|[\u4e00-\u9fff]{1,2}(?:境|阶|重|品|转)(?:初期|中期|后期|巅峰|圆满)?)"""
        )
        private val LOC_RE = Regex(
            """([\u4e00-\u9fff]{1,4}(?:城|镇|村|郡|州|府|省|域|界|洲|国|岛|港|湾|山|峰|岭|谷|崖|渊|海|湖|江|河|关|星系|星域|星球|大陆|位面|秘境|遗迹|大道|广场))"""
        )
        private val QUOTED_RE = Regex("""[《【「『‘]([^》】」』’\n]{2,10})[》】」』’]""")
        private val ALNUM_RE = Regex("""(?<![A-Za-z0-9_./:-])[A-Za-z][A-Za-z0-9_-]{1,15}(?![A-Za-z0-9_./:-])""")
        private val ALNUM_SCAN_REGEX = Regex("""[a-z0-9_]+""")

        private val CJK_CATEGORY_PATTERNS = listOf(
            ORG_RE to V8WorldCategory.ORG,
            TECH_SUF_RE to V8WorldCategory.TECHNIQUE,
            TECH_CTX_RE to V8WorldCategory.TECHNIQUE,
            ART_SUF_RE to V8WorldCategory.ARTIFACT,
            ART_CTX_RE to V8WorldCategory.ARTIFACT,
            RANK_RE to V8WorldCategory.RANK,
            LOC_RE to V8WorldCategory.LOCATION
        )

        private val WORLD_LEAD_STOP = setOf(
            '这', '那', '某', '本', '该', '其', '去', '来', '在', '到', '回', '进', '出', '上', '下', '前', '后',
            '左', '右', '大', '小', '老', '新', '正', '副', '总', '满', '全', '半', '数', '几', '每', '各', '一',
            '二', '三', '四', '五', '六', '七', '八', '九', '十', '个', '座', '片', '条', '处', '间', '声', '阵',
            '种', '件', '把', '张'
        )
        private val WORLD_STOP_CHARS = setOf(
            '的', '了', '着', '过', '是', '在', '有', '和', '与', '及', '或', '也', '都', '很', '更', '最', '这',
            '那', '哪', '个', '些', '么', '吗', '呢', '啊', '吧', '把', '被', '从', '对', '为', '以', '而', '但',
            '所', '其', '谁', '不', '我', '你', '他', '她', '它', '怎', '何'
        )
        private val TRAILING_VERB_PARTICLES = setOf('的', '了', '着', '过', '说', '问', '道', '看', '听', '笑', '走', '来', '去')
        private val QUOTED_REJECT_PUNCT = setOf('，', '。', '！', '？', '；', '：', '、', '\n', '\r', '\t')
        private val QUOTED_LEAD_STOP = setOf('我', '你', '他', '她', '它', '这', '那', '怎', '为', '什')
        private val ROMAN_NUMERALS = setOf("ii", "iii", "iv", "vi", "vii", "viii", "ix", "xi", "xii", "xx")

        private val GENERIC_WORLD_TERMS: Set<String> = setOf(
            "宗门", "山门", "仙门", "魔门", "道门", "大门", "房门", "后门", "前门", "城门", "石门", "木门", "铁门",
            "出门", "进门", "开门", "关门", "上门", "山谷", "山峰", "山村", "小镇", "村庄", "城市", "城镇", "大殿",
            "偏殿", "宫殿", "正殿", "主殿", "书院", "学院", "医院", "法院", "院子", "前院", "后院", "庭院", "房间",
            "府邸", "洞府", "官府", "王府", "政府", "基地", "协会", "社会", "公司", "部门", "小山", "大山", "高山",
            "荒山", "深山", "青山", "后山", "前山", "半山", "悬崖", "山崖", "深渊", "海岛", "小岛", "国家", "全国",
            "王国", "帝国", "王朝", "皇朝", "朝廷", "中国", "美国", "英国", "日本", "家族", "宗族", "氏族", "人族",
            "妖族", "魔族", "鬼族", "龙族", "族群", "民族", "大家", "人家", "家里", "家中", "家人", "回家", "离开",
            "世界", "天下", "人间", "天地", "地方", "空间", "时间", "时候", "境界", "环境", "情况", "问题", "事情",
            "东西", "方法", "办法", "机会", "实力", "力量", "修为", "等级", "阶段", "台阶", "门槛", "品质", "品级",
            "上品", "中品", "下品", "极品", "一品", "二品", "三品", "四品", "五品", "初期", "中期", "后期", "巅峰",
            "圆满", "高级", "中级", "初级", "顶级", "低级", "功法", "武技", "法术", "神通", "秘术", "禁术", "阵法",
            "魔法", "异能", "天赋", "技能", "绝学", "秘籍", "心法", "法宝", "灵宝", "法器", "灵器", "神器", "丹药",
            "灵药", "灵石", "武器", "装备", "机甲", "光甲", "飞船", "战舰", "星舰", "芯片", "系统", "长剑", "飞剑",
            "宝剑", "长刀", "战刀", "不过", "但是", "虽然", "因为", "所以", "如果", "只要", "只有", "没有", "不是",
            "第一", "第二", "第三", "一声", "一道", "一片", "一座", "一个", "一次", "一种", "一切", "所有", "全部",
            "整个", "完全", "基本", "正常", "县城", "省城", "京城", "皇城", "王城", "都城", "古城", "大城", "小城",
            "内城", "外城", "进城", "出城", "回城", "攻城", "守城", "大海", "湖水", "河水", "江水", "海岸", "海面",
            "湖面", "河面", "海底", "山顶", "山腰", "山脚", "山下", "山上", "山林", "森林", "树林", "大道", "街道",
            "小道", "道路", "广场", "市场", "商场", "集团", "银行", "学校", "校园", "教室", "班级", "部队", "军队",
            "士兵", "将军", "皇帝", "国王", "大臣", "官员", "警察", "警官", "医生", "护士", "老师", "教授", "学生",
            "同学", "老板", "经理", "总裁", "朋友", "兄弟", "公子", "小姐", "姑娘", "夫人", "老爷", "少爷", "大师",
            "长老", "掌门", "宗主", "弟子", "徒弟", "师父", "师兄", "师弟", "师姐", "师妹", "大陆", "星球", "星系",
            "星域", "宇宙", "太阳", "地球", "人类", "文明", "历史", "科学", "研究", "实验", "数据", "信息", "信号",
            "网络", "大会", "误会", "体会", "聚会", "约会", "宴会", "商会", "公会", "工会", "教会", "帮会", "盟会",
            "委员会", "研究院", "科学院", "公安局", "派出所", "过程", "程度", "范围", "条件", "气氛", "方向", "位置",
            "距离", "速度", "动作", "表情", "声音", "眼神", "目光", "眉头", "嘴角", "主要", "重要", "严重", "明显",
            "特殊", "普通", "简单", "复杂", "奇怪", "神秘", "可怕", "恐怖", "强大", "安全", "危险", "自由", "命运",
            "什么", "怎么", "为什么", "怎么样", "自己", "他们", "她们", "我们", "你们", "别人", "其他人", "所有人",
            "每个人", "那些人", "这些人", "一天", "两天", "三天", "一年", "两年", "三年", "几年", "几天", "此时",
            "此刻", "当时", "如今", "现在", "以前", "以后", "之前", "之后", "微笑", "冷笑", "苦笑", "大笑", "笑声",
            "哭声", "喊声", "叫声", "脚步声", "风声", "雨声", "雷声", "枪声", "炮声", "多少", "无数", "众多", "各种",
            "很多", "许多", "一些", "一点", "一丝", "一阵", "一番", "一顿", "一口", "一步", "一眼", "一瞬", "手印",
            "脚印", "血印", "掌印", "指印", "符号", "暗号", "记号", "编号", "口号", "外号", "称号", "名号", "世界观",
            "精神病", "精神病院", "老夫人", "大夫人", "二夫人", "大少爷", "大小姐", "二小姐", "二少爷", "老太爷", "老太太"
        )
    }
}
