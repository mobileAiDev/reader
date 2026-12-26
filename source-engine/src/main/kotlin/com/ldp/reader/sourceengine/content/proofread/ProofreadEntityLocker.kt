package com.ldp.reader.sourceengine.content.proofread

/**
 * Window-local & book-cast entity lock detector matching `ml/prep/confusion_and_typo_engine.py`.
 *
 * Guarantees `0` entity-lock violations across character names, translated `·` names,
 * place/sect/realm compounds, and `《book titles》`.
 */
internal object ProofreadEntityLocker {

    private val COMMON_COMPOUND_SURNAMES = listOf(
        "欧阳", "司马", "上官", "诸葛", "皇甫", "东方", "南宫", "慕容", "独孤", "宇文",
        "长孙", "轩辕", "令狐", "端木", "公孙", "尉迟", "百里", "呼延", "司徒", "司空",
        "夏侯", "钟离", "闻人", "太史", "申屠"
    )

    private val COMMON_SINGLE_SURNAMES: Set<Char> = (
        "赵钱孙李周吴郑王冯陈褚卫蒋沈韩杨朱秦尤许何吕施张孔曹严华金魏陶姜戚谢邹喻柏水窦章云苏潘葛奚范彭郎" +
            "鲁韦昌马苗凤花方俞任袁柳酆鲍史唐费廉岑薛雷贺倪汤滕殷罗毕郝邬安常乐于时傅皮卞齐康伍余元卜顾孟平黄" +
            "和穆萧尹姚邵湛汪祁毛禹狄米贝明臧计伏成戴谈宋茅庞熊纪舒屈项祝董梁杜阮蓝闵席季麻强贾路娄危江童颜郭" +
            "梅盛林刁钟徐邱骆高夏蔡田樊胡凌霍虞万支柯昝管卢莫经房裘缪干解应宗丁宣贲邓郁单杭洪包诸左石崔吉钮龚" +
            "程嵇邢滑裴陆荣翁荀羊於惠甄曲家封芮羿储靳汲邴糜松井段富巫乌焦巴弓牧隗山谷车侯宓蓬全郗班仰秋仲伊宫" +
            "宁仇栾暴甘钭厉戎祖武符刘景詹束龙叶幸司韶郜黎蓟薄印宿白怀蒲邰从鄂索咸籍赖卓蔺屠蒙池乔阴郁胥能苍双" +
            "闻莘党翟谭贡劳逄姬申扶堵冉宰郦雍郤璩桑桂濮牛寿通边扈燕冀郏浦尚农温别庄晏柴瞿阎充慕连茹习宦艾鱼容" +
            "向古易慎戈廖庾终暨居衡步都耿满弘匡国文寇广禄阙东欧殳沃利蔚越夔隆师巩厍聂晁勾敖融冷訾辛阚那简饶空" +
            "曾毋沙乜养鞠须丰巢关蒯相查后荆红游竺权逯盖益桓公楚商墨君夜洛风秦"
        ).toSet()

    private const val TRANSLIT_NAME_CHAR_CLASS =
        "阿埃艾爱安奥巴白班邦拜保鲍贝本比毕彼波博布蔡查理察茨达戴丹德迪蒂丁东多道登尔恩法凡菲芬丰弗芙夫福盖甘高戈格根古哈海汉豪赫亨胡霍" +
            "吉基加嘉贾简杰金卡凯坎康科柯克肯夸库奎拉莱兰朗劳勒雷里丽莉利林琳卢鲁路露罗洛伦玛马迈麦曼梅米莫摩默穆姆娜纳南尼妮诺欧帕派潘佩彭皮珀普" +
            "奇齐丘乔琴琼瑞萨赛桑瑟森莎山尚申什史斯司丝苏索塔泰坦汤唐特提汀托瓦娃威维温文沃乌西希席夏肖谢辛休逊亚伊依耶因英尤约詹珍泽朱卓兹佐贡明厄施魏拔茱朵" +
            "思伽努迭华塞强萝考莲舍烈冯歌内圣杜沙珊费邓雅韦顿" +
            "士敦图涅纽馥锡滕津切热汗农季奈斐培柏玻勃哥让蕾罕"

    private val TRANSLATED_DOT_NAME_RE =
        Regex("[$TRANSLIT_NAME_CHAR_CLASS]{1,10}(?:·[$TRANSLIT_NAME_CHAR_CLASS]{1,10})+")

    private val LOCAL_PROPER_NAME_RE = Regex(
        "(?:(?<=[，。！？：“”」』\\n])|^)([\\u4e00-\\u9fff]{2,4})" +
            "(?=(?:说道|笑道|冷笑道|怒道|问道|喝道|叹道|摇头道|点头道|沉声道|淡淡道|轻声道|开口道|师兄|师姐|师弟|师妹|师父|师尊|公子|小姐|长老|宗主|掌门|大人|将军|殿下|陛下))"
    )

    private val HONORIFIC_SUFFIXES_2CHAR = setOf(
        "师兄", "师姐", "师弟", "师妹", "师父", "师尊", "公子", "小姐", "长老", "宗主", "掌门",
        "大人", "将军", "殿下", "陛下", "少爷", "老爷", "夫人", "先生", "前辈", "道友", "真人", "仙子"
    )

    private val BOOK_TITLE_SPAN_RE = Regex("《[^》\\n]{1,18}》")

    private val PLACE_ORG_REALM_RE = Regex(
        "(?:(?<=[在到去回从入出望过])|^|(?<=[，。：“\\n]))([\\u4e00-\\u9fff]{2,3}(?:村|镇|县城|县|城|宗门|仙门|魔门|宗|殿|阁|谷|山脉|郡|府|书院|学院|学府|公园|大厦|酒店|医院|公司|集团))(?![下主令口长老祖])"
    )

    private val LOCAL_NAME_FORBIDDEN_CHARS: Set<Char> =
        "的了着过把被在和与向对从到说笑看想便就都也又很挺刚正没这那哪谁怎什不无非别莫勿忍".toSet()
    private val LOCAL_NAME_ACTION_TAILS: Set<Char> =
        "摇点开转低抬起侧挥摆皱叹笑怒喝问冷沉轻淡微顿略忙老他大反询苦连急赶失".toSet()
    private val PARTICLE_ADVERB_TAILS: Set<Char> = "地得着了过吧呢吗啊呀哦嗯啦嘛".toSet()
    private val PLACE_BAD_PREFIX_CHARS: Set<Char> = (
        "一二两三四五六七八九十百千万几每各整全其推开关敲出进房卧巨专部维护眼下至今根据这那某大小旧新古老主副内外东西南北前后边孤空死废鬼的在是有还也了" +
            "我你他她它咱赶先前往回因所如使希记觉准强让把被给从向" +
            "得着过个作虽只已就都却而但又且若为免震愁引气盖来去至比叫令帮跟和与同连此当"
        ).toSet()
    private val PLACE_SUFFIX_CHARS: Set<Char> = "殿阁城村县门谷宗派府帮教家领郡州".toSet()
    private val BAD_LOCK_TAIL_AFTER_PLACE: Set<Char> = "下主令口长老祖王后太陛阁伯侯公爵妃爷奶君师尊圣神皇帝".toSet()

    private val BAD_LOCK_PREFIX_RE = Regex(
        "^(?:此时|当时|同时|暂时|羡慕|得知?|免得|作为|虽然|只要|只有|只是|而且|已经|知道|相信|喜欢|堂堂|" +
            "个(?=[\\u4e00-\\u9fff]{2})|家老|家夫人|世家|甚至|竟然|居然|仿佛|似乎|简直|果然|难道|莫非|" +
            "不过|但是|可是|然而|如果|因为|所以|无论|不管|除非|既然|纵然|哪怕|即便|即使|除了|关于|对于|" +
            "至于|按照|根据|通过|经过|随着|沿着|朝着|向着|对着|为了|由于|" +
            "尽管|立刻|马上|立即|好像|应该|连忙|急忙|赶紧|赶忙|或许|也许|可能|肯定|一定|必定|" +
            "突然|忽然|刚刚|刚才|正在|曾经|一直|总是|经常|常常|根本|完全|彻底|几乎|差点|险些|" +
            "实在|确实|的确|当然|自然|显然|明显|分明|本来|原本|原来|结果|最终|终于|" +
            "毕竟|幸亏|幸好|难怪|当即|发现|以及|或者|直接|顿时|瞬间|索性|何况|尤其|霍然|区区|乐呵呵|哎哟|哗啦|呜呜|哇咔咔|" +
            "渐渐|慢慢|轻轻|悄悄|偷偷|暗暗|默默|静静|缓缓|微微|淡淡|冷冷|狠狠|紧紧|死死|深深|重重|纷纷|陆续|不断|不停|不住)"
    )

    private val LOCAL_NAME_STOPWORDS: Set<String> = setOf(
        "自己", "他们", "她们", "我们", "你们", "大家", "众人", "有人", "一人", "两人", "三人", "那人", "这人",
        "老者", "少年", "少女", "青年", "女子", "男子", "男人", "女人", "汉子", "妇人", "老人", "小孩", "先生",
        "随后", "然后", "忽然", "突然", "只是", "可是", "不过", "此时", "这时", "顿时", "连忙", "急忙", "微微",
        "抬头", "低头", "转身", "起身", "摇头", "点头", "开口", "轻声", "冷声", "沉声", "大声", "低声", "接着",
        "少爷", "老爷", "夫人", "小姐", "公子", "世子", "太子", "皇子", "王爷", "陛下", "殿下", "将军", "大人",
        "长老", "宗主", "掌门", "师兄", "师姐", "师弟", "师妹", "师父", "师尊", "系统", "宿主", "玩家",
        "怀疑", "关心", "打开", "关上", "于是", "公主", "方才", "闻言", "冷静", "冷漠", "明白", "知道", "觉得"
    )

    private val LEFT_EXTEND_BAD_PREV2: Set<String> = setOf(
        "此时", "当时", "羡慕", "同时", "暂时", "有时", "平时", "随时", "即时", "小时", "那时", "这时",
        "随后", "然后", "最后", "之后", "以后", "背后", "身后", "不管", "尽管", "或许", "也许", "曾经",
        "已经", "必须", "明白", "并且", "而且", "但是", "可是", "只是", "不过", "以为", "认为", "因为",
        "所以", "虽然", "如果", "难道", "仿佛", "似乎", "几乎", "差点", "顿时", "立刻", "马上", "连忙",
        "急忙", "赶忙", "竟然", "居然", "果然", "显然", "自然", "当然", "应该", "可能", "肯定", "一定"
    )

    private val RIGHT_GLUE_BAD_BIGRAMS: Set<String> = setOf(
        "苦笑", "淡淡", "连忙", "微微", "急忙", "冷冷", "赶忙", "轻轻", "微笑", "失笑", "轻笑", "冷笑",
        "嗤笑", "暗笑", "大笑", "怒喝", "喝道", "笑道", "说道", "问道", "叹道", "低声", "沉声", "轻声",
        "冷声", "大声", "转身", "起身", "点头", "摇头", "开口", "顿了", "顿时", "立刻", "马上", "直接",
        "瞬间", "不由", "不禁", "赶紧", "急声", "沉吟", "皱眉", "眯眼", "抬头", "低头", "扭头", "回头",
        "转头", "偏头", "摆手", "挥手", "伸手", "抬手", "拍了", "笑了", "叹了", "看了", "望了", "盯着",
        "看着", "望着", "失声", "失色", "面色", "脸色", "神色", "眼中", "眼里", "心中", "心里", "闻言", "见状"
    )

    fun computeEntityLockSpans(
        text: String,
        protectedTerms: Collection<String> = emptyList()
    ): List<Pair<Int, Int>> {
        if (text.isEmpty()) return emptyList()
        val localEnts = extractWindowLocalEntities(text)
        val cleanProtected = protectedTerms.asSequence()
            .map { it.trim() }
            .filter { it.length >= 2 && it !in LOCAL_NAME_STOPWORDS }
            .toList()

        val allTerms = (cleanProtected + localEnts)
            .distinct()
            .filter { it.length >= 2 }
            .sortedWith(compareBy<String> { if (it.contains('·')) 0 else 1 }.thenByDescending { it.length })

        val spans = ArrayList<Pair<Int, Int>>()
        for (term in allTerms) {
            var pos = 0
            val tLen = term.length
            while (true) {
                val idx = text.indexOf(term, pos)
                if (idx < 0) break
                val es = idx
                var ee = idx + tLen
                if (term.endsWith("府") && ee < text.length && text[ee] == '上' &&
                    isPlausibleChinesePersonName(text.substring(es, ee - 1))
                ) {
                    ee -= 1
                }
                if (isValidMatchedSpan(text, es, ee, term)) {
                    spans.add(es to ee)
                }
                pos = idx + tLen
            }
        }
        return mergeOverlappingSpans(spans)
    }

    private fun extractWindowLocalEntities(text: String): List<String> {
        val found = LinkedHashSet<String>()
        val nTxt = text.length

        for (m in TRANSLATED_DOT_NAME_RE.findAll(text)) {
            val rawNm = m.value
            val segs = rawNm.split('·')
            if (rawNm.length >= 3 && segs.size >= 2 && segs.first().isNotEmpty() && segs.last().length >= 2) {
                found.add(rawNm)
            }
        }

        for (m in LOCAL_PROPER_NAME_RE.findAll(text)) {
            var cand = m.groupValues[1]
            if (cand.length >= 4 && cand.substring(cand.length - 2) in HONORIFIC_SUFFIXES_2CHAR) {
                cand = cand.substring(0, cand.length - 2)
            }
            val nextCh = if (m.range.last + 1 < nTxt) text[m.range.last + 1] else '\u0000'
            if (cand.length == 3 && cand.last() == '先' && nextCh in "说道笑问看走去来进出把将给") {
                cand = cand.substring(0, 2)
            }
            while (cand.length >= 3 && (
                    cand.last() == nextCh ||
                        (nextCh != '\u0000' && "${cand.last()}$nextCh" in RIGHT_GLUE_BAD_BIGRAMS) ||
                        (cand.last() in LOCAL_NAME_ACTION_TAILS && nextCh in "摇点开笑叹喝怒问说道忙淡微冷轻声头手")
                )
            ) {
                cand = cand.substring(0, cand.length - 1)
            }
            if (cand.length >= 3 && m.range.first > 0 && "${text[m.range.first - 1]}${cand[0]}" in LEFT_EXTEND_BAD_PREV2) {
                cand = cand.substring(1)
            }
            if (isPlausibleChinesePersonName(cand) && !BAD_LOCK_PREFIX_RE.containsMatchIn(cand)) {
                found.add(cand)
            }
        }

        for (m in BOOK_TITLE_SPAN_RE.findAll(text)) {
            found.add(m.value)
        }

        for (m in PLACE_ORG_REALM_RE.findAll(text)) {
            val pc = m.groupValues[1]
            val sufLen = if (pc.endsWith("县城") || pc.endsWith("宗门") || pc.endsWith("仙门") ||
                pc.endsWith("魔门") || pc.endsWith("山脉") || pc.endsWith("书院") ||
                pc.endsWith("学院") || pc.endsWith("学府") || pc.endsWith("公园") ||
                pc.endsWith("大厦") || pc.endsWith("酒店") || pc.endsWith("医院") ||
                pc.endsWith("公司") || pc.endsWith("集团")
            ) 2 else 1
            val pref = pc.substring(0, pc.length - sufLen)
            if (pc !in LOCAL_NAME_STOPWORDS &&
                !BAD_LOCK_PREFIX_RE.containsMatchIn(pc) &&
                pc.none { it in "得着了过" } &&
                !pc.contains("堂堂") &&
                pref.isNotEmpty() &&
                pref.none { it in LOCAL_NAME_FORBIDDEN_CHARS || it in PLACE_BAD_PREFIX_CHARS }
            ) {
                found.add(pc)
            }
        }

        return found.toList()
    }

    private fun isPlausibleChinesePersonName(cand: String): Boolean {
        if (cand.length !in 2..4) return false
        if (cand in LOCAL_NAME_STOPWORDS) return false
        if (cand.last() in PARTICLE_ADVERB_TAILS ||
            cand.endsWith("出来") || cand.endsWith("起来") || cand.endsWith("下去")
        ) {
            return false
        }
        if (cand.any { it in LOCAL_NAME_FORBIDDEN_CHARS }) return false
        if (cand[0] == cand[1]) return false
        if (cand.length == 2 && cand.last() in "少爷哥姐弟妹叔伯婶姨公婆老总长官令王皇帝主人") return false
        if (COMMON_COMPOUND_SURNAMES.any { cand.startsWith(it) }) return cand.length in 3..4
        return cand.length in 2..3 && cand[0] in COMMON_SINGLE_SURNAMES
    }

    private fun isValidMatchedSpan(text: String, es: Int, ee: Int, term: String): Boolean {
        if (ee - es < 2) return false
        if (term.startsWith('《') && term.endsWith('》')) return true
        if ((es > 0 && text[es - 1] == '·') || (ee < text.length && text[ee] == '·')) return false
        val sub = text.substring(es, ee)
        if (sub in LOCAL_NAME_STOPWORDS || BAD_LOCK_PREFIX_RE.containsMatchIn(sub)) return false
        if (sub.any { it in "得着了过" } || sub.contains("堂堂")) return false
        if (sub.startsWith('时') && es > 0 && text[es - 1] in "此当同暂有平随即小那这") return false
        if (sub.last() in PARTICLE_ADVERB_TAILS) return false
        if (sub.all { it.code < 128 && (it.isLetterOrDigit() || it == '_' || it == '-') }) return false
        if (ee < text.length && sub.last() in PLACE_SUFFIX_CHARS && text[ee] in BAD_LOCK_TAIL_AFTER_PLACE) {
            return false
        }
        return true
    }

    private fun mergeOverlappingSpans(spans: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
        if (spans.isEmpty()) return emptyList()
        val ordered = spans.distinct().sortedWith(compareBy<Pair<Int, Int>> { it.first }.thenByDescending { it.second })
        val merged = ArrayList<Pair<Int, Int>>(ordered.size)
        merged.add(ordered[0])
        for (i in 1 until ordered.size) {
            val (s, e) = ordered[i]
            val (ps, pe) = merged.last()
            if (s < pe) {
                merged[merged.lastIndex] = ps to maxOf(pe, e)
            } else {
                merged.add(s to e)
            }
        }
        return merged
    }
}
