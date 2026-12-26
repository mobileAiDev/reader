package com.ldp.reader.sourceengine.content.proofread

import java.text.Normalizer
import java.util.Locale

internal data class DetectedClueSpan(
    val kind: String,
    val normStart: Int,
    val normEnd: Int,
    val origStart: Int,
    val origEnd: Int,
    val rawSurface: String,
    val cluePayload: String,
    val targetLen: Int = 1,
    val syllables: List<Pair<String, Int>> = emptyList()
)

internal data class NormalizedTextView(
    val originalText: String,
    val normalizedText: String,
    val normToOrigStart: IntArray,
    val normToOrigEnd: IntArray,
    val clueSpans: List<DetectedClueSpan>
) {
    fun mapNormSpanToOrig(normStart: Int, normEnd: Int): Pair<Int, Int> {
        require(normStart <= normEnd) { "Reversed norm span: ($normStart, $normEnd)" }
        val n = normalizedText.length
        if (n == 0) return 0 to 0
        if (normStart == normEnd) {
            if (normStart <= 0) return 0 to 0
            if (normStart >= n) {
                val endPos = normToOrigEnd[n - 1]
                return endPos to endPos
            }
            val pos = normToOrigStart[normStart]
            return pos to pos
        }
        val s = normStart.coerceIn(0, n - 1)
        val e = normEnd.coerceIn(s + 1, n)
        return normToOrigStart[s] to normToOrigEnd[e - 1]
    }
}

internal object ProofreadCharNormalizer {

    val PROOFREAD_SPECIAL_SLOT_PLAN: Map<String, Int> = linkedMapOf(
        "[NL]" to 8,
        "[AD_SPAN]" to 9,
        "[PS_SPAN]" to 10,
        "[SYS_SPAN]" to 11,
        "[TONE_1]" to 12,
        "[TONE_2]" to 13,
        "[TONE_3]" to 14,
        "[TONE_4]" to 15,
        "[CENSOR_HOLE]" to 16,
        "[VERSE_SPAN]" to 17,
        "·" to 18,
        "~" to 19,
        "～" to 20,
        "□" to 21,
        "█" to 22,
        "〇" to 23,
        "＊" to 24,
        "￥" to 25,
        "ā" to 26, "á" to 27, "ǎ" to 28, "à" to 29,
        "ē" to 30, "é" to 31, "ě" to 32, "è" to 33,
        "ī" to 34, "í" to 35, "ǐ" to 36, "ì" to 37,
        "ō" to 38, "ó" to 39, "ǒ" to 40, "ò" to 41,
        "ū" to 42, "ú" to 43, "ǔ" to 44, "ù" to 45,
        "ǖ" to 46, "ǘ" to 47, "ǚ" to 48, "ǜ" to 49,
        "ü" to 50,
        "`" to 51,
        "_" to 52,
        "■" to 53,
        "〖" to 54,
        "〗" to 55,
        "∷" to 56,
        "×" to 57
    )

    private val PRESERVED_CJK_FULLWIDTH_PUNCT: Set<Char> =
        "，。！？：；“”‘’（）【】《》〈〉『』「」—…、·～￥＊〇□█■〖〗∷×".toSet()

    private val ZERO_WIDTH_CHARS: Set<Char> =
        "\u200b\u200c\u200d\u200e\u200f\ufeff\u202a\u202b\u202c\u202d\u202e\u2060\u00ad".toSet()

    private val OBFUSCATED_DOT_CHARS: Set<Char> = "·•・∙⋅‧ᦁ".toSet()

    // Strictly excludes '毐' so historical name '嫪毐' is never corrupted.
    val OOV_TRAD_TO_SIMP_MAP: Map<Char, Char> = mapOf(
        '發' to '发', '髮' to '发', '後' to '后', '裏' to '里', '麵' to '面',
        '鬆' to '松', '鬱' to '郁', '曆' to '历', '歷' to '历', '餘' to '余',
        '幹' to '干', '現' to '现', '臺' to '台', '鍾' to '钟', '繫' to '系',
        '範' to '范', '濛' to '蒙', '矇' to '蒙', '來' to '来', '沒' to '没',
        '雲' to '云', '崢' to '峥', '昇' to '升', '眀' to '明', '隻' to '只',
        '纔' to '才', '夥' to '伙', '準' to '准', '闆' to '板', '醜' to '丑',
        '臟' to '脏', '彆' to '别', '鬥' to '斗', '製' to '制', '複' to '复',
        '這' to '这', '個' to '个', '們' to '们', '說' to '说', '時' to '时',
        '間' to '间', '國' to '国', '長' to '长', '開' to '开', '門' to '门',
        '問' to '问', '進' to '进', '過' to '过', '還' to '还', '見' to '见',
        '點' to '点', '頭' to '头', '邊' to '边', '與' to '与', '為' to '为',
        '從' to '从', '對' to '对', '將' to '将', '會' to '会', '經' to '经',
        '實' to '实', '學' to '学', '動' to '动', '氣' to '气', '無' to '无',
        '當' to '当', '體' to '体', '機' to '机', '業' to '业', '樣' to '样',
        '應' to '应', '話' to '话', '種' to '种', '關' to '关', '聽' to '听',
        '書' to '书', '電' to '电', '網' to '网', '紅' to '红', '綠' to '绿',
        '藍' to '蓝', '黃' to '黄', '龍' to '龙', '鳳' to '凤', '劍' to '剑',
        '師' to '师', '殺' to '杀', '槍' to '枪', '彈' to '弹', '裡' to '里',
        '陰' to '阴', '陽' to '阳', '淨' to '净', '衝' to '冲', '讚' to '赞',
        '東' to '东', '萬' to '万', '執' to '执', '嚇' to '吓', '內' to '内',
        '給' to '给', '變' to '变', '遠' to '远', '極' to '极', '豐' to '丰',
        '対' to '对', '痩' to '瘦', '虜' to '虏', '薬' to '药', '緑' to '绿',
        '発' to '发', '転' to '转', '専' to '专', '児' to '儿', '譲' to '让',
        '酔' to '醉', '徳' to '德', '楽' to '乐', '帯' to '带',
        '於' to '于', '鵬' to '鹏', '餅' to '饼', '迴' to '回', '風' to '风', '龐' to '庞', '祼' to '裸',
        '鯨' to '鲸', '環' to '环', '橫' to '横', '搖' to '摇', '義' to '义', '嘩' to '哗', '簾' to '帘',
        '題' to '题', '絶' to '绝', '凜' to '凛', '紀' to '纪', '僕' to '仆', '採' to '采', '萊' to '莱',
        '聰' to '聪', '龜' to '龟', '湧' to '涌', '優' to '优', '報' to '报', '漢' to '汉', '掲' to '揭',
        '妝' to '妆', '陸' to '陆', '戻' to '戾', '掛' to '挂', '劉' to '刘', '騷' to '骚',
        '腸' to '肠',
        '揷' to '插', '爲' to '为', '甦' to '苏', '脣' to '唇', '羣' to '群', '誌' to '志', '蟄' to '蛰',
        '劵' to '券', '歩' to '步', '竜' to '龙', '剎' to '刹', '廄' to '厩', '説' to '说', '賽' to '赛',
        '銭' to '钱', '闇' to '暗', '媼' to '媪', '順' to '顺', '記' to '记', '齒' to '齿', '雙' to '双'
    )

    val TONE_VOWEL_MAP: Map<Char, Pair<Char, Int>> = mapOf(
        'ā' to ('a' to 1), 'á' to ('a' to 2), 'ǎ' to ('a' to 3), 'à' to ('a' to 4),
        'ē' to ('e' to 1), 'é' to ('e' to 2), 'ě' to ('e' to 3), 'è' to ('e' to 4), 'ê' to ('e' to 0),
        'ī' to ('i' to 1), 'í' to ('i' to 2), 'ǐ' to ('i' to 3), 'ì' to ('i' to 4),
        'ō' to ('o' to 1), 'ó' to ('o' to 2), 'ǒ' to ('o' to 3), 'ò' to ('o' to 4),
        'ū' to ('u' to 1), 'ú' to ('u' to 2), 'ǔ' to ('u' to 3), 'ù' to ('u' to 4),
        'ǖ' to ('v' to 1), 'ǘ' to ('v' to 2), 'ǚ' to ('v' to 3), 'ǜ' to ('v' to 4),
        'ü' to ('v' to 0),
        'Ā' to ('a' to 1), 'Á' to ('a' to 2), 'Ǎ' to ('a' to 3), 'À' to ('a' to 4),
        'Ē' to ('e' to 1), 'É' to ('e' to 2), 'Ě' to ('e' to 3), 'È' to ('e' to 4), 'Ê' to ('e' to 0),
        'Ī' to ('i' to 1), 'Í' to ('i' to 2), 'Ǐ' to ('i' to 3), 'Ì' to ('i' to 4),
        'Ō' to ('o' to 1), 'Ó' to ('o' to 2), 'Ǒ' to ('o' to 3), 'Ò' to ('o' to 4),
        'Ū' to ('u' to 1), 'Ú' to ('u' to 2), 'Ǔ' to ('u' to 3), 'Ù' to ('u' to 4),
        'Ǖ' to ('v' to 1), 'Ǘ' to ('v' to 2), 'Ǚ' to ('v' to 3), 'Ǜ' to ('v' to 4),
        'Ü' to ('v' to 0)
    )

    private val ALL_MANDARIN_SYLLABLES: Set<String> = setOf(
        "a", "ai", "an", "ang", "ao",
        "ba", "bai", "ban", "bang", "bao", "bei", "ben", "beng", "bi", "bian", "biao", "bie", "bin", "bing", "bo", "bu",
        "ca", "cai", "can", "cang", "cao", "ce", "cen", "ceng", "cha", "chai", "chan", "chang", "chao", "che", "chen", "cheng", "chi", "chong", "chou", "chu", "chua", "chuai", "chuan", "chuang", "chui", "chun", "chuo", "ci", "cong", "cou", "cu", "cuan", "cui", "cun", "cuo",
        "da", "dai", "dan", "dang", "dao", "de", "dei", "den", "deng", "di", "dia", "dian", "diao", "die", "ding", "diu", "dong", "dou", "du", "duan", "dui", "dun", "duo",
        "e", "ei", "en", "eng", "er",
        "fa", "fan", "fang", "fei", "fen", "feng", "fo", "fou", "fu",
        "ga", "gai", "gan", "gang", "gao", "ge", "gei", "gen", "geng", "gong", "gou", "gu", "gua", "guai", "guan", "guang", "gui", "gun", "guo",
        "ha", "hai", "han", "hang", "hao", "he", "hei", "hen", "heng", "hong", "hou", "hu", "hua", "huai", "huan", "huang", "hui", "hun", "huo",
        "ji", "jia", "jian", "jiang", "jiao", "jie", "jin", "jing", "jiong", "jiu", "ju", "juan", "jue", "jun",
        "ka", "kai", "kan", "kang", "kao", "ke", "kei", "ken", "keng", "kong", "kou", "ku", "kua", "kuai", "kuan", "kuang", "kui", "kun", "kuo",
        "la", "lai", "lan", "lang", "lao", "le", "lei", "leng", "li", "lia", "lian", "liang", "liao", "lie", "lin", "ling", "liu", "lo", "long", "lou", "lu", "luan", "lue", "lun", "luo", "lv", "lve",
        "ma", "mai", "man", "mang", "mao", "me", "mei", "men", "meng", "mi", "mian", "miao", "mie", "min", "ming", "miu", "mo", "mou", "mu",
        "na", "nai", "nan", "nang", "nao", "ne", "nei", "nen", "neng", "ni", "nian", "niang", "niao", "nie", "nin", "ning", "niu", "nong", "nou", "nu", "nuan", "nue", "nuo", "nv", "nve",
        "o", "ou",
        "pa", "pai", "pan", "pang", "pao", "pei", "pen", "peng", "pi", "pian", "piao", "pie", "pin", "ping", "po", "pou", "pu",
        "qi", "qia", "qian", "qiang", "qiao", "qie", "qin", "qing", "qiong", "qiu", "qu", "quan", "que", "qun",
        "ran", "rang", "rao", "re", "ren", "reng", "ri", "rong", "rou", "ru", "rua", "ruan", "rui", "run", "ruo",
        "sa", "sai", "san", "sang", "sao", "se", "sen", "seng", "sha", "shai", "shan", "shang", "shao", "she", "shei", "shen", "sheng", "shi", "shou", "shu", "shua", "shuai", "shuan", "shuang", "shui", "shun", "shuo", "si", "song", "sou", "su", "suan", "sui", "sun", "suo",
        "ta", "tai", "tan", "tang", "tao", "te", "tei", "teng", "ti", "tian", "tiao", "tie", "ting", "tong", "tou", "tu", "tuan", "tui", "tun", "tuo",
        "wa", "wai", "wan", "wang", "wei", "wen", "weng", "wo", "wu",
        "xi", "xia", "xian", "xiang", "xiao", "xie", "xin", "xing", "xiong", "xiu", "xu", "xuan", "xue", "xun",
        "ya", "yan", "yang", "yao", "ye", "yi", "yin", "ying", "yo", "yong", "you", "yu", "yuan", "yue", "yun",
        "za", "zai", "zan", "zang", "zao", "ze", "zei", "zen", "zeng", "zha", "zhai", "zhan", "zhang", "zhao", "zhe", "zhei", "zhen", "zheng", "zhi", "zhong", "zhou", "zhu", "zhua", "zhuai", "zhuan", "zhuang", "zhui", "zhun", "zhuo", "zi", "zong", "zou", "zu", "zuan", "zui", "zun", "zuo"
    )

    private val KNOWN_TONELESS_DISYLLABIC_PINYIN: Map<String, List<String>> = mapOf(
        "meiyou" to listOf("mei", "you"),
        "ziji" to listOf("zi", "ji"),
        "shijie" to listOf("shi", "jie"),
        "zhidao" to listOf("zhi", "dao"),
        "keneng" to listOf("ke", "neng"),
        "yiyang" to listOf("yi", "yang"),
        "qingchu" to listOf("qing", "chu"),
        "jingyan" to listOf("jing", "yan"),
        "zhengfu" to listOf("zheng", "fu"),
        "jingcha" to listOf("jing", "cha"),
        "jundui" to listOf("jun", "dui"),
        "guojia" to listOf("guo", "jia"),
        "lingdao" to listOf("ling", "dao"),
        "sharen" to listOf("sha", "ren"),
        "siwang" to listOf("si", "wang"),
        "baozha" to listOf("bao", "zha"),
        "zhadan" to listOf("zha", "dan"),
        "zidan" to listOf("zi", "dan"),
        "shouqiang" to listOf("shou", "qiang"),
        "buqiang" to listOf("bu", "qiang"),
        "kaiqiang" to listOf("kai", "qiang"),
        "dupin" to listOf("du", "pin"),
        "fubai" to listOf("fu", "bai"),
        "hexie" to listOf("he", "xie"),
        "shenme" to listOf("shen", "me"),
        "zenme" to listOf("zen", "me"),
        "yinwei" to listOf("yin", "wei"),
        "suoyi" to listOf("suo", "yi"),
        "zheyang" to listOf("zhe", "yang"),
        "nayang" to listOf("na", "yang"),
        "difang" to listOf("di", "fang"),
        "shihou" to listOf("shi", "hou"),
        "ganjue" to listOf("gan", "jue"),
        "zhuanmen" to listOf("zhuan", "men"),
        "weixian" to listOf("wei", "xian"),
        "caokong" to listOf("cao", "kong"),
        "gaochao" to listOf("gao", "chao"),
        "youhuo" to listOf("you", "huo"),
        "chiluoluo" to listOf("chi", "luo", "luo")
    )

    private val ACTIVE_SPLIT_RADICALS: Map<String, String> = linkedMapOf(
        "木仓" to "枪",
        "火暴" to "爆",
        "火乍" to "炸",
        "弓单" to "弹",
        "火包" to "炮",
        "弓虽" to "强",
        "犭句" to "狗"
    )

    private val SPLIT_RADICAL_FALSE_CONTEXT_RE: Map<String, Regex> = mapOf(
        "木仓" to Regex("(?:红木|实木|樟木|楠木|松木|杉木|硬木|原木|朽木|棺木|沉木|乌木|檀木|梨木|古)木?仓|木仓(?:库|房|储|廪|栈|拆|里|底|促)|(?:粮仓|抬仓|仓底|米仓|粮食|木材|架空|倒回去|每个木仓)"),
        "火乍" to Regex("(?:大|小|烈|烛|灯|篝|炉|柴|炭|怒|心|神|鬼|魔|妖|战|炮|烟|业|灵|邪|真|异|圣)火乍|火乍(?:起|现|然|熟|明|暗|灭|熄|暖|冷|寒)"),
        "火包" to Regex("(?:之|柴|炭|大|小|文|武|香|烟|神|异|灵|圣|真|魔|妖|业|烈|怒|绿|似|焰|地|天|天雷地|超)火包|火包(?:着|围|裹|里|裏|住|括|含|容|没|在|拯|厢|成|起|覆|装|扎|袱|间|子|饺)"),
        "弓虽" to Regex("(?:此|手里|手中|拉|弯|张|强|硬|长|短|铁|木|宝|神)的?弓虽|弓虽(?:然|是|有|无|非|未|不|已|在|说|小|大|好|强|弱|比|败|老|残|破)"),
        "弓单" to Regex("(?:强|拉|持|弯|张|铁|长|硬)弓单|弓单(?:手|骑|臂|膝|脚|挑|枪|剑|刀|身|人)")
    )
    private val HUOBAO_VALID_FOLLOW_RE = Regex("^(?:炸|火乍|破(?![绽损坏旧烂苍]))")
    private val GONG_SUI_VALID_FOLLOW_RE = Regex("^(?:女干|奸|暴|吻|行|制|盗|迫|大|烈|悍|者|势|硬|抢|占|夺|横|盛|健|壮|劲|调)")
    private val GONG_SUI_VALID_PREV_RE = Regex("(?:勉|坚|顽|倔|逞|富|自|加|增|变|最|极|超|很|太|够|更|挺)$")

    private val ENGLISH_AND_SLANG_STOPLIST: Set<String> = setOf(
        "ok", "no", "up", "in", "on", "to", "by", "at", "of", "as", "is", "be", "do", "go", "so",
        "he", "me", "we", "my", "it", "or", "an", "vs", "cp", "hp", "mp", "lv", "id", "qq", "pk",
        "ko", "mv", "tv", "dj", "ai", "ui", "vr", "ar", "pc", "os", "ip", "cd", "bg", "gm", "np",
        "op", "sp", "ss", "sr", "ur", "ps", "em", "ha", "hi", "yo", "ya", "oh", "ah", "eh", "um",
        "uh", "mm", "hm", "ex", "re", "ad", "ed", "er", "am", "pm", "cm", "km", "kg", "mg", "ml",
        "hz", "db", "kb", "mb", "gb", "tb", "px", "pt", "ms", "ns", "us", "xp", "ap", "ac", "dc",
        "rua", "hhh", "orz", "qaq", "emm", "woc", "tql", "yyds", "nsdd", "aws", "bug", "npc", "vip",
        "app", "atm", "ceo", "cfo", "cto", "diy", "dna", "faq", "gps", "icu", "ios", "ktv", "led",
        "nba", "pdf", "phd", "png", "ppt", "pro", "pub", "ram", "rmb", "rom", "rpg", "sdk", "seo",
        "sim", "sms", "spa", "sql", "ssd", "suv", "txt", "url", "usb", "vpn", "www",
        "act", "add", "age", "air", "all", "and", "any", "are", "ask", "bag", "ban", "bat", "bay",
        "bed", "bet", "bit", "box", "boy", "bus", "but", "buy", "can", "cap", "car", "cat", "cup",
        "cut", "dad", "day", "die", "dig", "dog", "dot", "dry", "due", "ear", "eat", "egg", "end",
        "era", "etc", "eye", "fan", "far", "fat", "fee", "few", "fit", "fix", "fly", "fog", "for",
        "fox", "fun", "gas", "get", "god", "got", "gun", "gym", "had", "has", "hat", "her", "him",
        "his", "hit", "hot", "ice", "ill", "ink", "jam", "jar", "jaw", "jet", "job", "joy", "key",
        "kid", "kit", "lab", "lap", "law", "lay", "leg", "let", "lid", "lie", "lip", "log",
        "lot", "low", "mad", "man", "map", "mat", "max", "may", "men", "min", "mix", "mob", "mod",
        "mom", "mud", "mug", "net", "new", "nod", "nor", "not", "now", "nut", "oak", "odd", "off",
        "oil", "old", "one", "opt", "our", "out", "owe", "own", "pad", "pan", "par", "pat", "pay",
        "pea", "pen", "per", "pet", "pie", "pig", "pin", "pit", "pop", "pot", "put", "rag", "ran",
        "rap", "rat", "raw", "ray", "red", "rib", "rid", "rig", "rim", "rip", "rob", "rod", "rot",
        "row", "rub", "rug", "run", "sad", "sat", "saw", "say", "sea", "see", "set", "sew", "she",
        "shy", "sin", "sip", "sir", "sit", "six", "ski", "sky", "sly", "sob", "sod", "son", "sow",
        "soy", "spy", "sub", "sue", "sum", "sun", "sup", "tab", "tag", "tan", "tap", "tar", "tax",
        "tea", "ten", "the", "thy", "tie", "tin", "tip", "toe", "ton", "too", "top", "tow", "toy",
        "try", "tub", "tug", "two", "use", "van", "vat", "vet", "via", "vow", "wad", "wag", "wan",
        "war", "wax", "way", "web", "wed", "wee", "wet", "who", "why", "wig", "win", "wit", "woe",
        "wok", "won", "woo", "wow", "wry", "yak", "yam", "yap", "yaw", "yea", "yes", "yet", "you",
        "zap", "zen", "zip", "zoo", "lol", "omg", "wtf", "btw", "fyi", "tbh", "bro", "sis", "boss",
        "cool", "good", "nice", "love", "like", "name", "game", "time", "girl", "baby", "dear",
        "miss", "home", "life", "room", "door", "open", "over", "back", "down", "more", "some",
        "very", "just", "only", "make", "take", "give", "come", "know", "look", "want", "need",
        "help", "call", "play", "work", "real", "true", "fake", "free", "high", "fast",
        "slow", "soft", "hard", "dark", "blue", "pink", "gold", "star", "king", "lord", "hero",
        "rank", "buff", "nerf", "tank", "dps", "skill", "item", "pass", "fail", "show", "test",
        "data", "code", "file", "mail", "site", "link", "page", "post", "chat", "live", "news",
        "info", "note", "plan", "list", "menu", "auto", "mode", "size", "type", "level", "card",
        "team", "club", "city", "town", "park", "cafe", "shop", "bank", "safe", "exit", "stop",
        "wait", "stay", "move", "turn", "left", "next", "last", "zero", "solo", "dual", "mini",
        "mega", "plus", "copy", "save", "load", "edit", "view", "read", "send", "done", "yeah",
        "okay", "sorry", "hello", "bye", "thanks", "please",
        "sha", "la", "da", "le", "de", "di", "en", "ba", "bo", "bu", "ca", "ce", "ci", "cu",
        "ei", "fa", "fo", "ge", "gu", "hu", "ji", "ka", "ke", "ku", "li", "lo",
        "lu", "lv", "ma", "mi", "mu", "na", "ne", "ni", "nv", "ou", "pa", "pi", "po", "pu",
        "qi", "qu", "ru", "sa", "se", "su", "ta", "te", "ti", "tu", "wa", "wo", "wu",
        "xi", "xu", "ye", "yi", "yu", "za", "ze", "zi", "zu",
        "ben", "bin", "dun", "fen", "gen", "hen", "jin", "kin", "lin",
        "nan", "nin", "qin", "san", "sen", "tin", "wen",
        "xin", "yan", "yen", "yin", "zan", "ping", "bang", "bing", "ding", "dong",
        "fang", "feng", "gang", "gong", "hang", "hong", "jing", "kang", "kong",
        "lang", "ling", "long", "mang", "ming", "nang", "ning", "nong", "pang", "peng",
        "qing", "rang", "ring", "rong", "sang", "sing", "song", "tang", "tong", "wang",
        "weng", "xing", "yang", "ying", "yong", "zang", "zeng", "zong",
        "bai", "bao", "bei", "bie", "cao", "chi", "dai", "dao", "dou", "dui", "gai", "gao",
        "gou", "gui", "hai", "hao", "hei", "hou", "hua", "hui", "hun", "jia", "jie", "jiu",
        "jue", "kai", "kao", "kou", "kui", "lai", "lao", "lei", "liu", "mai", "mao",
        "mei", "mou", "nai", "nao", "nei", "nie", "niu", "pai", "pao", "pei", "qia",
        "qie", "qiu", "que", "rao", "rou", "rui", "sai", "sao", "shi", "shu", "shua", "shui",
        "tai", "tao", "tui", "wai", "wei", "xia", "xie", "xiu", "xue", "yao",
        "yue", "zai", "zao", "zei", "zha", "zhe", "zhi", "zhu", "zou", "zui", "guo", "duo",
        "luo", "nuo", "tuo", "zuo", "cuo", "suo", "ruo", "kuo", "huo", "shuo"
    )

    private val WILD_COMMON_TONELESS_PINYIN: Set<String> = setOf(
        "zuo", "fu", "zai", "pu", "su", "mo", "han", "yu", "ren", "sha", "si", "zheng", "qiang",
        "zha", "xue", "du", "jing", "cha", "jun", "dui", "dang", "guo", "ling", "tan", "luan",
        "kan", "zhan", "yin", "she", "rou", "xiong", "tun", "luo", "cao", "gan", "ri", "zhen",
        "biao", "jian", "sao", "chun", "yao", "mi", "nu", "bi", "se", "xing", "shen", "pi",
        "bo", "ni", "ba", "diao", "neng", "meng", "cang", "kuang",
        "dan", "shou", "tou", "jiao", "lian", "qing", "mian", "guang", "huang", "shuang", "lou"
    )

    private val EUROPEAN_ACCENT_LOANWORDS: Set<String> = setOf(
        "café", "cafe", "pokémon", "pokemon", "résumé", "resume", "cliché", "cliche",
        "fiancé", "fiance", "fiancée", "déjà", "voilà", "saké", "crème", "maté", "über",
        "naïve", "façade", "jalapeño", "pinata", "piñata", "entrées", "entrée", "soiree",
        "soirée", "rené", "müller", "zürich", "münchen", "düsseldorf", "köln", "françois",
        "josé", "andré", "chloé", "zoë", "noël", "brontë", "beyoncé", "sauté", "puree",
        "purée", "flambé", "soufflé", "touché", "protégé", "attache", "attaché", "passe",
        "passé", "risqué", "blase", "blasé", "fête", "bête", "tête", "élite", "pâté",
        "décor", "délit", "délits", "mêlée", "crêpe", "abbé", "curé", "coupé", "buffé",
        "à", "chào", "très", "cảm", "không", "bientôt", "merci"
    )

    private val TONE_CHARS_ESCAPED: String = TONE_VOWEL_MAP.keys.joinToString("") { Regex.escape(it.toString()) }
    private val TONE_PINYIN_SYLLABLE_RE =
        Regex("[A-Za-z$TONE_CHARS_ESCAPED]*[$TONE_CHARS_ESCAPED][A-Za-z$TONE_CHARS_ESCAPED']*")
    private val SPACED_BULLET_TONE_PINYIN_RE =
        Regex("([A-Za-z$TONE_CHARS_ESCAPED]*[$TONE_CHARS_ESCAPED][A-Za-z$TONE_CHARS_ESCAPED]*)(?:\\s*[·•・]\\s*([A-Za-z$TONE_CHARS_ESCAPED]+))+")
    private val PAREN_PRONUNCIATION_GLOSS_PREFIX_RE =
        Regex("[\\u4e00-\\u9fff]\\s*[（(]\\s*(?:音|读作|读音|拼音|念作|念)?[：:，,\\s]*$")
    private val PAREN_PRONUNCIATION_GLOSS_MID_PREFIX_RE =
        Regex("[\\u4e00-\\u9fff]\\s*[（(][^）)]{0,16}[\\s,，；;]$")
    private val PAREN_PRONUNCIATION_GLOSS_SUFFIX_RE =
        Regex("^\\s*(?:[，,；;][^）)]{0,20})?[）)]")
    private val LATIN_PHRASE_LEFT_RE = Regex("[A-Za-zÀ-ÿ\\u1E00-\\u1EFF]['\\s]+$")
    private val LATIN_PHRASE_RIGHT_RE = Regex("^['\\s]+[A-Za-zÀ-ÿ\\u1E00-\\u1EFF]")

    private val TONELESS_INLINE_PINYIN_RE =
        Regex("(?<![A-Za-z0-9_.\\-/])([a-z]{2,12})(?![A-Za-z0-9_.\\-/(\\[])")
    private val CJK_NEIGHBOR_OR_PUNCT_CHARS: Set<Char> =
        "，。！？：；“”‘’（）【】《》『』「」—…、,.?!~～\n".toSet()

    private val STAR_INTERRUPTED_WORD_RE = Regex("(?<=[\\u4e00-\\u9fff])([*＊`])(?=[\\u4e00-\\u9fff])")
    private val STAR_MATH_PAIR_RE =
        Regex("(?:(?:长|宽|高|底|边|半径|直径|面积|体积|力量|敏捷|智力|精神|防御|攻击|伤害|生命|法力|数量|等级|倍率|系数|装甲值?)\\s*[*＊]\\s*(?:长|宽|高|底|边|\\d)|[*＊]\\s*\\d)")
    private val BOX_OR_STAR_CENSOR_RE =
        Regex("(?:□□+|██+|■■+|(?<=[\\u4e00-\\u9fff])[*＊]{2,6}|[*＊]{2,6}(?=[\\u4e00-\\u9fff])|口{3,6})")
    private val GUARDED_TWO_KOU_CENSOR_RE = Regex(
        "(?<![一二两三四五六七八九十百千万半几大小满吞喝咽吃咬吸吐漱入出枪胸袖衣袋户门窗山洞伤刀剑碗杯瓶茶酒水饭菜肉血气人牲借藉港关渡路街村镇家丁胃忌苦顺随矢绝夸海开闭张封灭住松改回还破脱虎狼羊猪牛马蛇鱼心])" +
            "口口" +
            "(?!口|声|水|粮|相|流|传|称|生|皆|袋|茶|酒|饭|汤|气|血|唾|奶|粥|肉|菜|径|音|碑|号|吃|喝|吞|咽|咬|刁|臭|渴|干|燥|甜|苦|辣|酸|咸|香|滑|脆|嫩|酥|紧|松|严|实|快|慢|笨|拙|吻|舌|齿|牙|唇|鼻|眼|心|腹|语|言|词|诀|令|供|述|授|试|译|才|风|味|感|福|德|业|角|闷)"
    )
    private val GBK_QMARK_HOLE_RE = Regex("(?<=[\\u4e00-\\u9fff])\\?(?=[\\u4e00-\\u9fff])")

    private val INTERROGATIVE_CLAUSE_TAIL_RE = Regex(
        "(?:什么|怎么|怎样|如何|回事|真的|假的|为什么|凭什么|干嘛|干什么|何必|难道|莫非|岂非|岂不是|是不是|对不对|好不好|行不行|能不能|可不可以|冷不冷|热不热|痛不痛|怕不怕|敢不敢|去不去|来不来|吃不吃|喝不喝|信不信|懂不懂|知不知道|不是|可以|行吗|好吗|对吗|是吧|去哪|在哪|是谁|东西|意思|后代|钱|[吗呢吧啊呀么嘛哇哦咦谁哪怎何岂几多啥是]|[\\u4e00-\\u9fff]不[\\u4e00-\\u9fff])$"
    )
    private val INTERROGATIVE_CLAUSE_INTERNAL_RE = Regex(
        "(?:为何|何必|何苦|何以|何处|何时|何人|何事|何况|何妨|何故|怎么|怎样|怎会|怎能|怎敢|怎的|为什么|凭什么|干什么|干嘛|多少|几时|几个|几分|几成|几人|几句|难道|莫非|莫不是|难不成|岂非|岂不是|岂能|岂敢|是不是|对不对|好不好|行不行|能不能|有没有|冷不冷|怕不怕|可否|是否|真的没|当真)"
    )
    private val SNEER_ECHO_QMARK_PREFIX_RE =
        Regex("(?:^|[，。！？；：“\\n])(?:呵|呵呵|哈|哈哈|咦|呃|哦|噢|嗯|啧|切|哼)[，,][\\u4e00-\\u9fff]{1,6}$")
    private val NEW_SENTENCE_HEAD_AFTER_QMARK_RE = Regex(
        "^(?:为什么|怎么|怎样|难道|难不成|莫非|岂不是|不过|但是|可是|只是|然而|即便|就算|哪怕|如果|要是|只要|只有|除非|既然|虽然|而且|于是|然后|接着|所以|因此|还是|或者|那|这|他|她|它|我|你|您|咱)"
    )
    private val HALFWIDTH_PUNCT_STYLE_RE =
        Regex("(?:[\\u4e00-\\u9fff][!;,][\\u4e00-\\u9fff]|[\\u4e00-\\u9fff]!|(?:什么|怎么|怎样|吗|呢|吧|么|啊|呀|哪|谁)\\?|\\?\\?)")
    private val CJK_BEFORE_QMARK_RE = Regex("[\\u4e00-\\u9fff]\\?")
    private val CLAUSE_SPLIT_RE = Regex("[，。！？；：“”‘’（）()\\n]")
    private val FINAL_CN_QMARK_RE = Regex("^[^。！？；：“”\\n]{1,12}？")

    private const val TRANSLIT_LEFT_LEAD =
        "阿|艾|安|奥|巴|巴勃罗|保罗|贝|比|彼得|波|布|布莱士|查|达|大卫|丹|德|迪|蒂|多|恩|法|菲|弗|格|哈|海|汉|亨|霍|吉|杰|金|卡|凯|科|克|拉|莱|兰|劳|雷|里|莉|卢|鲁|罗|洛|玛|马|迈|麦|梅|米|莫|姆|娜|纳|尼|帕|佩|乔|萨|塞|桑|瑟|莎|史|斯|索|塔|泰|汤|特|托|瓦|维|威廉|温|沃|希|夏|肖|谢|亚|伊|约翰|詹|查理"
    private const val TRANSLIT_RIGHT_TAIL =
        "阿|艾|安|奥|巴|班|贝|比|波|布|查|达|丹|德|迪|蒂|多|尔|恩|法|菲|弗|夫|格|哈|海|汉|霍|吉|杰|卡|凯|科|克|拉|莱|兰|劳|雷|里|莉|李|卢|鲁|罗|洛|玛|马|麦|梅|米|莫|姆|娜|纳|尼|诺|帕|佩|普|奇|乔|乔治|萨|塞|桑|瑟|莎|史|斯|苏|索|塔|泰|特|托|瓦|维|温|沃|西|希|亚|伊|兹|塞纳|斯塔克|辛哈那|陈纳德|巴尔卡斯|帕斯卡"
    private val FOREIGN_TRANSLATED_NAME_SEP_RE = Regex(
        "(?<![\\u4e00-\\u9fff])(?:$TRANSLIT_LEFT_LEAD)(?:[·\\-]?[\\u4e00-\\u9fff]){0,2}[?`](?:[\\u4e00-\\u9fff]){0,2}(?:$TRANSLIT_RIGHT_TAIL)|" +
            "(?:克莱尔|霍莉|约翰|托尼|彼得|斯蒂芬|布鲁斯|克拉克|查理|威廉|大卫|爱德华|亚历山大|迈克尔|乔治|杰克|史蒂夫|奥利弗|马丁|尼克|史密斯|素拉|伊尔|柯克)[?`](?:李|塞纳|斯塔克|辛哈那|帕克|弗瑞|布朗|史密斯|琼斯|威廉|科尔森|奥斯本|费尔奇)|" +
            "(?:保罗[?`]乔治|巴勃罗[?`]巴尔卡斯|布莱士[?`]帕斯卡)"
    )
    private val INVALID_FOREIGN_LEFT_TAIL: Set<Char> = "是吗呢吧么啊嘛谁怎啥西的了在有和与".toSet()

    private val DOMAIN_TLD_LOOKAHEAD_RE = Regex(
        "(?:^|\\.)(?:com\\.cn|net\\.cn|org\\.cn|com\\.tw|co\\.uk|com|net|org|cc|la|cn|tw|io|me|info|xyz|top|vip|club|site|tv|so|pw|biz|co|uk|app|点)(?![A-Za-z])",
        RegexOption.IGNORE_CASE
    )
    private val URL_HOST_PREFIX_RE =
        Regex("(?:https?://)?(?:www|m|wap|[a-z0-9\\-]+)(?:\\.[a-z0-9\\-]+)*$", RegexOption.IGNORE_CASE)
    private val GAME_STAT_PREFIX_RE = Regex("^(?:lv|no|hp|mp|sp)$", RegexOption.IGNORE_CASE)

    fun normalizeWithOffsets(text: String): NormalizedTextView {
        if (text.isEmpty()) {
            return NormalizedTextView("", "", IntArray(0), IntArray(0), emptyList())
        }
        val normChars = StringBuilder(text.length)
        val starts = ArrayList<Int>(text.length)
        val ends = ArrayList<Int>(text.length)
        val nOrig = text.length

        var i = 0
        while (i < nOrig) {
            val ch = text[i]
            if (ch in ZERO_WIDTH_CHARS || ch.code == 0) {
                i += 1
                continue
            }
            if (ch == '\r') {
                if (i + 1 < nOrig && text[i + 1] == '\n') {
                    normChars.append('\n')
                    starts.add(i)
                    ends.add(i + 2)
                    i += 2
                } else {
                    normChars.append('\n')
                    starts.add(i)
                    ends.add(i + 1)
                    i += 1
                }
                continue
            }
            if (Character.isHighSurrogate(ch) && i + 1 < nOrig && Character.isLowSurrogate(text[i + 1])) {
                normChars.append(ch).append(text[i + 1])
                starts.add(i)
                starts.add(i + 1)
                ends.add(i + 1)
                ends.add(i + 2)
                i += 2
                continue
            }

            val mapped = if (ch in OBFUSCATED_DOT_CHARS) {
                if (isUrlDotContext(text, i)) '.' else '·'
            } else {
                normalizeSingleChar(ch)
            }

            if (normChars.isNotEmpty() && Character.getType(mapped) == Character.NON_SPACING_MARK.toInt()) {
                val lastIdx = normChars.length - 1
                val combined = Normalizer.normalize("${normChars[lastIdx]}$mapped", Normalizer.Form.NFC)
                if (combined.length == 1) {
                    normChars.setCharAt(lastIdx, combined[0])
                    ends[ends.lastIndex] = i + 1
                    i += 1
                    continue
                }
            }

            normChars.append(mapped)
            starts.add(i)
            ends.add(i + 1)
            i += 1
        }

        val normText = normChars.toString()
        val startsArr = starts.toIntArray()
        val endsArr = ends.toIntArray()
        val clues = detectClueSpans(text, normText, startsArr, endsArr)
        return NormalizedTextView(
            originalText = text,
            normalizedText = normText,
            normToOrigStart = startsArr,
            normToOrigEnd = endsArr,
            clueSpans = clues
        )
    }

    fun applyPatchOverlay(originalText: String, patches: List<Triple<Int, Int, String>>): String {
        if (patches.isEmpty()) return originalText
        val nOrig = originalText.length
        val ordered = patches.sortedWith(compareBy<Triple<Int, Int, String>> { it.first }.thenBy { it.second })
        val out = StringBuilder(nOrig + 32)
        var cursor = 0
        for ((s, e, repl) in ordered) {
            require(s in 0..e && e <= nOrig) { "Invalid patch span ($s, $e) for text length $nOrig" }
            require(s >= cursor) { "Overlapping patch span ($s, $e) after cursor $cursor" }
            out.append(originalText, cursor, s)
            out.append(repl)
            cursor = e
        }
        out.append(originalText, cursor, nOrig)
        return out.toString()
    }

    internal fun segmentPinyinSyllables(rawSpan: String): List<Pair<String, Int>> {
        val partsRaw = rawSpan.split('\'').filter { it.isNotEmpty() }
        if (partsRaw.size > 1) {
            val multi = ArrayList<Pair<String, Int>>()
            for (p in partsRaw) {
                val segs = segmentPinyinSyllables(p)
                if (segs.isEmpty()) return emptyList()
                multi.addAll(segs)
            }
            return multi
        }

        val baseChars = StringBuilder(rawSpan.length)
        val charTones = ArrayList<Int>(rawSpan.length)
        for (ch in rawSpan) {
            val tv = TONE_VOWEL_MAP[ch]
            if (tv != null) {
                baseChars.append(tv.first)
                charTones.add(tv.second)
            } else if (ch.isLetter()) {
                baseChars.append(ch.lowercaseChar())
                charTones.add(0)
            }
        }
        val baseStr = baseChars.toString()
        val n = baseStr.length
        if (n == 0) return emptyList()

        val knownToneless = KNOWN_TONELESS_DISYLLABIC_PINYIN[baseStr]
        if (knownToneless != null && charTones.all { it == 0 }) {
            return knownToneless.map { it to 0 }
        }

        val dp = arrayOfNulls<List<Pair<Int, Int>>>(n + 1)
        dp[0] = emptyList()
        for (i in 0 until n) {
            val cur = dp[i] ?: continue
            for (len in minOf(6, n - i) downTo 1) {
                val sub = baseStr.substring(i, i + len)
                if (sub in ALL_MANDARIN_SYLLABLES) {
                    var nonZeroTones = 0
                    for (k in i until (i + len)) {
                        if (charTones[k] > 0) nonZeroTones += 1
                    }
                    if (nonZeroTones > 1) continue
                    val cand = cur + (i to (i + len))
                    val prevBest = dp[i + len]
                    if (
                        prevBest == null ||
                        cand.size < prevBest.size ||
                        (cand.size == prevBest.size && (cand[0].second - cand[0].first) > (prevBest[0].second - prevBest[0].first))
                    ) {
                        dp[i + len] = cand
                    }
                }
            }
        }

        val solved = dp[n] ?: return emptyList()
        return solved.map { (s, e) ->
            var tone = 0
            for (k in s until e) {
                if (charTones[k] > 0) {
                    tone = charTones[k]
                    break
                }
            }
            baseStr.substring(s, e) to tone
        }
    }

    private fun normalizeSingleChar(ch: Char): Char {
        if (ch in PRESERVED_CJK_FULLWIDTH_PUNCT) return ch
        if (ch == '―') return '—'
        val cp = ch.code
        var cur = ch
        if (cp in 0xF900..0xFAFF) {
            val nfc = Normalizer.normalize(cur.toString(), Normalizer.Form.NFC)
            if (nfc.length == 1) cur = nfc[0]
        }
        OOV_TRAD_TO_SIMP_MAP[cur]?.let { return it }
        if (cur.code == 0x3000) return ' '
        if (cur.code in 0xFF01..0xFF5E) return (cur.code - 0xFEE0).toChar()
        return cur
    }

    private fun isUrlDotContext(text: String, idx: Int): Boolean {
        var prevI = idx - 1
        while (prevI >= 0 && (text[prevI] in ZERO_WIDTH_CHARS || text[prevI].code == 0)) prevI -= 1
        var nextI = idx + 1
        while (nextI < text.length && (text[nextI] in ZERO_WIDTH_CHARS || text[nextI].code == 0)) nextI += 1
        if (prevI < 0 || nextI >= text.length) return false

        val prevC = text[prevI]
        val prevIsAscii = prevC in 'A'..'Z' || prevC in 'a'..'z' || prevC in '0'..'9' ||
            prevC.code in 0xFF21..0xFF5A || prevC.code in 0xFF10..0xFF19
        if (!prevIsAscii) return false

        val leftRev = StringBuilder()
        var lp = prevI
        var prevWasDot = false
        while (lp >= 0 && leftRev.length < 28) {
            val lc = text[lp]
            if (lc in ZERO_WIDTH_CHARS || lc.code == 0) {
                lp -= 1
                continue
            }
            if (lc in OBFUSCATED_DOT_CHARS || lc == '.') {
                if (prevWasDot) break
                leftRev.append('.')
                prevWasDot = true
            } else if (lc in 'A'..'Z' || lc in 'a'..'z' || lc in '0'..'9' || lc == '-' || lc == ':' || lc == '/') {
                leftRev.append(lc)
                prevWasDot = false
            } else if (lc.code in 0xFF21..0xFF5A || lc.code in 0xFF10..0xFF19) {
                leftRev.append((lc.code - 0xFEE0).toChar())
                prevWasDot = false
            } else {
                break
            }
            lp -= 1
        }
        val leftTok = leftRev.reverse().toString().trimStart('.')

        val rightSb = StringBuilder()
        var rp = nextI
        prevWasDot = false
        while (rp < text.length && rightSb.length < 28) {
            val rc = text[rp]
            if (rc in ZERO_WIDTH_CHARS || rc.code == 0) {
                rp += 1
                continue
            }
            if (rc in OBFUSCATED_DOT_CHARS || rc == '.') {
                if (prevWasDot) break
                rightSb.append('.')
                prevWasDot = true
            } else if (rc in 'A'..'Z' || rc in 'a'..'z' || rc in '0'..'9' || rc == '-' || rc == '点') {
                rightSb.append(rc)
                prevWasDot = false
            } else if (rc.code in 0xFF21..0xFF5A || rc.code in 0xFF10..0xFF19) {
                rightSb.append((rc.code - 0xFEE0).toChar())
                prevWasDot = false
            } else {
                break
            }
            rp += 1
        }
        val rightTok = rightSb.toString().trimEnd('.')

        if (leftTok.isEmpty() || rightTok.isEmpty()) return false
        val r0 = rightTok[0]
        if (!(r0.code < 128 && r0.isLetterOrDigit())) return false
        val leftLastLbl = leftTok.lowercase(Locale.ROOT).substringAfterLast('.')
        if (leftLastLbl == "www" || leftLastLbl == "m" || leftLastLbl == "wap") return true
        if (GAME_STAT_PREFIX_RE.matches(leftLastLbl) && rightTok.all { it.isDigit() }) return false
        if (leftTok.all { it.isDigit() } && rightTok.startsWith("点")) return false
        return DOMAIN_TLD_LOOKAHEAD_RE.containsMatchIn(rightTok) && URL_HOST_PREFIX_RE.containsMatchIn(leftTok)
    }

    private fun isEuropeanLoanword(rawTok: String): Boolean {
        val low = rawTok.lowercase(Locale.ROOT).trim('\'')
        if (low in EUROPEAN_ACCENT_LOANWORDS) return true
        if (rawTok.any { it.isUpperCase() } && !rawTok.all { !it.isLetter() || it.isUpperCase() }) return true
        return false
    }

    private fun isCleanSplitRadicalHit(text: String, splitPair: String, startIdx: Int): Boolean {
        if (splitPair == "火暴") {
            val end = minOf(text.length, startIdx + splitPair.length + 3)
            val after = text.substring(startIdx + splitPair.length, end)
            return HUOBAO_VALID_FOLLOW_RE.containsMatchIn(after)
        }
        val guardRe = SPLIT_RADICAL_FALSE_CONTEXT_RE[splitPair]
        if (guardRe != null) {
            val pad = if (splitPair == "木仓") 14 else 5
            val ctxS = maxOf(0, startIdx - pad)
            val ctxE = minOf(text.length, startIdx + splitPair.length + pad)
            if (guardRe.containsMatchIn(text.substring(ctxS, ctxE))) return false
        }
        if (splitPair == "弓虽") {
            val pre = text.substring(maxOf(0, startIdx - 2), startIdx)
            val after = text.substring(startIdx + splitPair.length, minOf(text.length, startIdx + splitPair.length + 3))
            return GONG_SUI_VALID_FOLLOW_RE.containsMatchIn(after) || GONG_SUI_VALID_PREV_RE.containsMatchIn(pre)
        }
        return true
    }

    private fun isForeignNameQmarkDot(text: String, sepIdx: Int): Boolean {
        if (sepIdx <= 0 || sepIdx + 1 >= text.length) return false
        val leftCh = text[sepIdx - 1]
        val rightCh = text[sepIdx + 1]
        if (leftCh in INVALID_FOREIGN_LEFT_TAIL) return false
        if (leftCh == '山' && rightCh == '林') return false
        if (leftCh == '西' && rightCh == '安') return false
        if (sepIdx >= 2) {
            val prev2 = text.substring(sepIdx - 2, sepIdx)
            if (prev2 == "东西" || prev2 == "意思" || prev2 == "后代" || prev2 == "什么" ||
                prev2 == "怎么" || prev2 == "谁啊" || prev2 == "真的" || prev2 == "假的"
            ) {
                return false
            }
        }
        val s = maxOf(0, sepIdx - 5)
        val e = minOf(text.length, sepIdx + 6)
        val sub = text.substring(s, e)
        val relSep = sepIdx - s
        for (m in FOREIGN_TRANSLATED_NAME_SEP_RE.findAll(sub)) {
            if (m.range.first < relSep && relSep < m.range.last + 1) return true
        }
        return false
    }

    private fun isGenuineGbkQmarkHole(text: String, qmarkIdx: Int): Boolean {
        if (qmarkIdx <= 0 || qmarkIdx + 1 >= text.length) return false
        val localS = maxOf(0, qmarkIdx - 25)
        val localE = minOf(text.length, qmarkIdx + 26)
        val localCtx = text.substring(localS, localE)
        if (HALFWIDTH_PUNCT_STYLE_RE.findAll(localCtx).count() >= 2) return false
        if (CJK_BEFORE_QMARK_RE.findAll(localCtx).count() >= 2 && !localCtx.contains('？')) return false
        val prevSpan = text.substring(maxOf(0, qmarkIdx - 22), qmarkIdx)
        if (SNEER_ECHO_QMARK_PREFIX_RE.containsMatchIn(prevSpan)) return false
        val clauseBefore = prevSpan.split(CLAUSE_SPLIT_RE).lastOrNull().orEmpty()
        val nextWindow = text.substring(qmarkIdx + 1, minOf(text.length, qmarkIdx + 5))
        val restClause = text.substring(qmarkIdx + 1, minOf(text.length, qmarkIdx + 18))
        val clauseHasFinalCnQmark = FINAL_CN_QMARK_RE.containsMatchIn(restClause)
        if (!clauseHasFinalCnQmark) {
            if (INTERROGATIVE_CLAUSE_TAIL_RE.containsMatchIn(clauseBefore) ||
                INTERROGATIVE_CLAUSE_INTERNAL_RE.containsMatchIn(clauseBefore)
            ) {
                return false
            }
        }
        if (NEW_SENTENCE_HEAD_AFTER_QMARK_RE.containsMatchIn(nextWindow) &&
            clauseBefore.length >= 2 &&
            !clauseHasFinalCnQmark
        ) {
            return false
        }
        return true
    }

    private fun detectClueSpans(
        origText: String,
        normText: String,
        starts: IntArray,
        ends: IntArray
    ): List<DetectedClueSpan> {
        if (normText.isEmpty()) return emptyList()
        val clues = ArrayList<DetectedClueSpan>()
        val occupiedToneRanges = ArrayList<Pair<Int, Int>>()

        fun origBounds(ns: Int, ne: Int): Pair<Int, Int> = starts[ns] to ends[ne - 1]
        fun isCjk(ch: Char): Boolean = ch in '\u4e00'..'\u9fff'

        // 1a. Spaced-bullet multi-syllable tone pinyin
        for (m in SPACED_BULLET_TONE_PINYIN_RE.findAll(normText)) {
            val ns = m.range.first
            val ne = m.range.last + 1
            val parts = m.value.split('·', '•', '・').map { it.trim() }.filter { it.isNotEmpty() }
            val allSyls = ArrayList<Pair<String, Int>>()
            var valid = parts.size >= 2
            for (part in parts) {
                if (isEuropeanLoanword(part)) {
                    valid = false
                    break
                }
                val segs = segmentPinyinSyllables(part)
                if (segs.isEmpty()) {
                    valid = false
                    break
                }
                allSyls.addAll(segs)
            }
            if (!valid) continue
            val (os, oe) = origBounds(ns, ne)
            val payload = allSyls.joinToString("+") { (b, t) -> if (t > 0) "$b$t" else b }
            clues.add(
                DetectedClueSpan(
                    kind = "tone_pinyin",
                    normStart = ns,
                    normEnd = ne,
                    origStart = os,
                    origEnd = oe,
                    rawSurface = origText.substring(os, oe),
                    cluePayload = payload,
                    targetLen = allSyls.size,
                    syllables = allSyls
                )
            )
            occupiedToneRanges.add(ns to ne)
        }

        // 1b. Standard tone-marked pinyin
        for (m in TONE_PINYIN_SYLLABLE_RE.findAll(normText)) {
            val ns = m.range.first
            val ne = m.range.last + 1
            if (occupiedToneRanges.any { (a, b) -> a <= ns && ne <= b }) continue
            val rawTok = m.value
            if (isEuropeanLoanword(rawTok)) continue
            val leftCh = if (ns > 0) normText[ns - 1] else '\u0000'
            val rightCh = if (ne < normText.length) normText[ne] else '\u0000'
            val adjCjk = isCjk(leftCh) || isCjk(rightCh)
            if (!adjCjk) {
                val leftSub = normText.substring(maxOf(0, ns - 14), ns)
                val rightSub = normText.substring(ne, minOf(normText.length, ne + 14))
                if (LATIN_PHRASE_LEFT_RE.containsMatchIn(leftSub) || LATIN_PHRASE_RIGHT_RE.containsMatchIn(rightSub)) {
                    continue
                }
            }
            val preCtx = normText.substring(maxOf(0, ns - 18), ns)
            val postCtx = normText.substring(ne, minOf(normText.length, ne + 22))
            if ((PAREN_PRONUNCIATION_GLOSS_PREFIX_RE.containsMatchIn(preCtx) ||
                    PAREN_PRONUNCIATION_GLOSS_MID_PREFIX_RE.containsMatchIn(preCtx)) &&
                PAREN_PRONUNCIATION_GLOSS_SUFFIX_RE.containsMatchIn(postCtx)
            ) {
                continue
            }
            val syls = segmentPinyinSyllables(rawTok)
            if (syls.isEmpty()) continue
            val (os, oe) = origBounds(ns, ne)
            val payload = syls.joinToString("+") { (b, t) -> if (t > 0) "$b$t" else b }
            clues.add(
                DetectedClueSpan(
                    kind = "tone_pinyin",
                    normStart = ns,
                    normEnd = ne,
                    origStart = os,
                    origEnd = oe,
                    rawSurface = origText.substring(os, oe),
                    cluePayload = payload,
                    targetLen = maxOf(1, syls.size),
                    syllables = syls
                )
            )
        }

        // 2. Toneless inline pinyin
        for (m in TONELESS_INLINE_PINYIN_RE.findAll(normText)) {
            val g1 = m.groups[1] ?: continue
            val syl = g1.value.lowercase(Locale.ROOT)
            val ns = g1.range.first
            val ne = g1.range.last + 1
            if (occupiedToneRanges.any { (a, b) -> a <= ns && ne <= b }) continue
            val leftCh = if (ns > 0) normText[ns - 1] else '\u0000'
            val rightCh = if (ne < normText.length) normText[ne] else '\u0000'
            val leftCjk = ns > 0 && isCjk(leftCh)
            val rightCjk = ne < normText.length && isCjk(rightCh)
            val leftCjkPunct = ns == 0 || leftCh in CJK_NEIGHBOR_OR_PUNCT_CHARS
            val rightCjkPunct = ne == normText.length || rightCh in CJK_NEIGHBOR_OR_PUNCT_CHARS
            val rightDigitTail = ne < normText.length && rightCh.isDigit()

            val preCtx = normText.substring(maxOf(0, ns - 18), ns)
            val postCtx = normText.substring(ne, minOf(normText.length, ne + 22))
            if ((PAREN_PRONUNCIATION_GLOSS_PREFIX_RE.containsMatchIn(preCtx) ||
                    PAREN_PRONUNCIATION_GLOSS_MID_PREFIX_RE.containsMatchIn(preCtx)) &&
                PAREN_PRONUNCIATION_GLOSS_SUFFIX_RE.containsMatchIn(postCtx)
            ) {
                continue
            }
            if (syl in ENGLISH_AND_SLANG_STOPLIST &&
                syl !in KNOWN_TONELESS_DISYLLABIC_PINYIN &&
                syl !in WILD_COMMON_TONELESS_PINYIN
            ) {
                continue
            }

            val knownSeq = KNOWN_TONELESS_DISYLLABIC_PINYIN[syl]
            if (knownSeq != null && (leftCjk || rightCjk || (leftCjkPunct && (rightCjkPunct || rightDigitTail)))) {
                val (os, oe) = origBounds(ns, ne)
                clues.add(
                    DetectedClueSpan(
                        kind = "toneless_pinyin",
                        normStart = ns,
                        normEnd = ne,
                        origStart = os,
                        origEnd = oe,
                        rawSurface = origText.substring(os, oe),
                        cluePayload = knownSeq.joinToString("+"),
                        targetLen = knownSeq.size,
                        syllables = knownSeq.map { it to 0 }
                    )
                )
            } else if (syl in WILD_COMMON_TONELESS_PINYIN && (
                    (leftCjk && rightCjk) ||
                        (leftCjk && rightCjkPunct && syl.length >= 2) ||
                        (leftCjkPunct && rightCjk && syl.length >= 2)
                )
            ) {
                val (os, oe) = origBounds(ns, ne)
                clues.add(
                    DetectedClueSpan(
                        kind = "toneless_pinyin",
                        normStart = ns,
                        normEnd = ne,
                        origStart = os,
                        origEnd = oe,
                        rawSurface = origText.substring(os, oe),
                        cluePayload = syl,
                        targetLen = 1,
                        syllables = listOf(syl to 0)
                    )
                )
            } else if (syl in ALL_MANDARIN_SYLLABLES &&
                syl.length >= 3 &&
                leftCjk &&
                rightCjk &&
                syl !in ENGLISH_AND_SLANG_STOPLIST
            ) {
                val (os, oe) = origBounds(ns, ne)
                clues.add(
                    DetectedClueSpan(
                        kind = "toneless_pinyin",
                        normStart = ns,
                        normEnd = ne,
                        origStart = os,
                        origEnd = oe,
                        rawSurface = origText.substring(os, oe),
                        cluePayload = syl,
                        targetLen = 1,
                        syllables = listOf(syl to 0)
                    )
                )
            }
        }

        // 3. Split radicals
        for ((splitPair, targetCh) in ACTIVE_SPLIT_RADICALS) {
            var pos = 0
            while (true) {
                val idx = normText.indexOf(splitPair, pos)
                if (idx < 0) break
                val ns = idx
                val ne = idx + splitPair.length
                if (isCleanSplitRadicalHit(normText, splitPair, ns)) {
                    val (os, oe) = origBounds(ns, ne)
                    clues.add(
                        DetectedClueSpan(
                            kind = "split_radical",
                            normStart = ns,
                            normEnd = ne,
                            origStart = os,
                            origEnd = oe,
                            rawSurface = origText.substring(os, oe),
                            cluePayload = targetCh,
                            targetLen = 1
                        )
                    )
                }
                pos = ne
            }
        }

        // 4. Star-interrupted words & backtick foreign names
        for (m in STAR_INTERRUPTED_WORD_RE.findAll(normText)) {
            val g1 = m.groups[1] ?: continue
            val sepS = g1.range.first
            val sepE = g1.range.last + 1
            val sepStr = g1.value
            if ((sepStr == "*" || sepStr == "＊") &&
                STAR_MATH_PAIR_RE.containsMatchIn(normText.substring(maxOf(0, sepS - 3), minOf(normText.length, sepE + 3)))
            ) {
                continue
            }
            val (osSep, oeSep) = origBounds(sepS, sepE)
            if (sepStr == "`" && isForeignNameQmarkDot(normText, sepS)) {
                clues.add(
                    DetectedClueSpan(
                        kind = "foreign_name_dot_qmark",
                        normStart = sepS,
                        normEnd = sepE,
                        origStart = osSep,
                        origEnd = oeSep,
                        rawSurface = origText.substring(osSep, oeSep),
                        cluePayload = "·",
                        targetLen = 1
                    )
                )
            } else {
                clues.add(
                    DetectedClueSpan(
                        kind = "star_interrupted",
                        normStart = sepS,
                        normEnd = sepE,
                        origStart = osSep,
                        origEnd = oeSep,
                        rawSurface = origText.substring(osSep, oeSep),
                        cluePayload = "${normText[sepS - 1]}${normText[sepE]}",
                        targetLen = 0
                    )
                )
            }
        }

        // 5. Box / star /口口 censor holes
        val seenBoxRanges = ArrayList<Pair<Int, Int>>()
        for (rx in listOf(BOX_OR_STAR_CENSOR_RE, GUARDED_TWO_KOU_CENSOR_RE)) {
            for (m in rx.findAll(normText)) {
                val ns = m.range.first
                val ne = m.range.last + 1
                if (seenBoxRanges.any { (a, b) -> a <= ns && ne <= b }) continue
                if (ne - ns == 1 && (normText[ns] == '*' || normText[ns] == '＊')) continue
                if ((normText[ns] == '*' || normText[ns] == '＊') &&
                    STAR_MATH_PAIR_RE.containsMatchIn(normText.substring(maxOf(0, ns - 3), minOf(normText.length, ne + 3)))
                ) {
                    continue
                }
                seenBoxRanges.add(ns to ne)
                val (os, oe) = origBounds(ns, ne)
                clues.add(
                    DetectedClueSpan(
                        kind = "censor_box",
                        normStart = ns,
                        normEnd = ne,
                        origStart = os,
                        origEnd = oe,
                        rawSurface = origText.substring(os, oe),
                        cluePayload = "len=${ne - ns}",
                        targetLen = (ne - ns).coerceIn(1, 4)
                    )
                )
            }
        }

        // 6. GBK '?' holes & foreign-name '?' middle-dots
        for (m in GBK_QMARK_HOLE_RE.findAll(normText)) {
            val ns = m.range.first
            val ne = m.range.last + 1
            if (isForeignNameQmarkDot(normText, ns)) {
                val (os, oe) = origBounds(ns, ne)
                clues.add(
                    DetectedClueSpan(
                        kind = "foreign_name_dot_qmark",
                        normStart = ns,
                        normEnd = ne,
                        origStart = os,
                        origEnd = oe,
                        rawSurface = origText.substring(os, oe),
                        cluePayload = "·",
                        targetLen = 1
                    )
                )
                continue
            }
            if (!isGenuineGbkQmarkHole(normText, ns)) continue
            val (os, oe) = origBounds(ns, ne)
            clues.add(
                DetectedClueSpan(
                    kind = "gbk_qmark",
                    normStart = ns,
                    normEnd = ne,
                    origStart = os,
                    origEnd = oe,
                    rawSurface = origText.substring(os, oe),
                    cluePayload = "?",
                    targetLen = 1
                )
            )
        }

        // 7. Traditional -> Simplified tracked positions
        for (ns in normText.indices) {
            val os = starts[ns]
            val oe = ends[ns]
            if (oe - os == 1) {
                val rawC = origText[os]
                val simp = OOV_TRAD_TO_SIMP_MAP[rawC]
                if (simp != null) {
                    clues.add(
                        DetectedClueSpan(
                            kind = "trad_norm",
                            normStart = ns,
                            normEnd = ns + 1,
                            origStart = os,
                            origEnd = oe,
                            rawSurface = rawC.toString(),
                            cluePayload = "$rawC->$simp",
                            targetLen = 1
                        )
                    )
                }
            }
        }

        clues.sortWith(compareBy<DetectedClueSpan> { it.normStart }.thenBy { it.normEnd })
        return clues
    }
}
