"""Lossless bidirectional-offset character normalizer, multi-syllable pinyin segmenter,
fast CPT normalizer, and pre-tokenization clue span detector for NovelProofread-6L (v6.1).

Fixes & Guarantees (v6.1):
1. Preserves CJK/translated-name middle dot `·` (`克莱恩·莫雷蒂`, `装备特性·【锋锐】`) 100% intact;
   obfuscated dot separators (`·•・∙⋅‧ᦁ`) convert to `.` ONLY inside ASCII/URL domain contexts.
2. Removes `"毐": "毒"` from `OOV_TRAD_TO_SIMP_MAP` so historical names (`嫪毐`) are never corrupted.
3. Fixes 3-syllable `"chiluoluo"` (`("chi", "luo", "luo")`) and allows `KNOWN_TONELESS_DISYLLABIC_PINYIN`
   (`meiyou`, `ziji`, `zhidao`, `keneng`, `shenme`, etc.) between Chinese quotes/punctuation (`“meiyou。”`).
4. Restricts `STAR_INTERRUPTED_WORD_RE` strictly to `*`, `＊`, and `` ` `` (NEVER `~`, `～`, `/`, `×`, `|`),
   preventing any false trigger on `“好～别再睡着了哦。”`, `幸运/不幸运`, or `【世界|系统公告】`; and routes
   foreign transliterated backtick names (``约翰`塞纳``) to `foreign_name_dot_qmark` (`·`).
5. Provides `normalize_text_fast_for_cpt()` for `NovelBase` Continued Pretraining (skips all 10 regex
   clue passes -> >15x faster CPU throughput).
"""

from __future__ import annotations

from dataclasses import asdict, dataclass
import re
from typing import Dict, List, Optional, Tuple
import unicodedata

PRESERVED_CJK_FULLWIDTH_PUNCT = frozenset(
    "，。！？：；“”‘’（）【】《》〈〉『』「」—…、·～￥＊〇□█■〖〗∷×"
)

ZERO_WIDTH_CHARS = frozenset(
    "\u200b\u200c\u200d\u200e\u200f\ufeff\u202a\u202b\u202c\u202d\u202e\u2060\xad"
)

OBFUSCATED_DOT_CHARS = frozenset("·•・∙⋅‧ᦁ")

# Deterministic OOV Traditional/Variant CJK + non-name Japanese Shinjitai -> Simplified CJK map.
# NOTE: `"毐"` is intentionally excluded so historical person name `"嫪毐"` is never altered!
OOV_TRAD_TO_SIMP_MAP: Dict[str, str] = {
    "發": "发", "髮": "发", "後": "后", "裏": "里", "麵": "面",
    "鬆": "松", "鬱": "郁", "曆": "历", "歷": "历", "餘": "余",
    "幹": "干", "現": "现", "臺": "台", "鍾": "钟", "繫": "系",
    "範": "范", "濛": "蒙", "矇": "蒙", "來": "来", "沒": "没",
    "雲": "云", "崢": "峥", "昇": "升", "眀": "明", "隻": "只",
    "纔": "才", "夥": "伙", "準": "准", "闆": "板", "醜": "丑",
    "臟": "脏", "彆": "别", "鬥": "斗", "製": "制", "複": "复",
    # Wave-2 common OOV Traditional chars
    "這": "这", "個": "个", "們": "们", "說": "说", "時": "时",
    "間": "间", "國": "国", "長": "长", "開": "开", "門": "门",
    "問": "问", "進": "进", "過": "过", "還": "还", "見": "见",
    "點": "点", "頭": "头", "邊": "边", "與": "与", "為": "为",
    "從": "从", "對": "对", "將": "将", "會": "会", "經": "经",
    "實": "实", "學": "学", "動": "动", "氣": "气", "無": "无",
    "當": "当", "體": "体", "機": "机", "業": "业", "樣": "样",
    "應": "应", "話": "话", "種": "种", "關": "关", "聽": "听",
    "書": "书", "電": "电", "網": "网", "紅": "红", "綠": "绿",
    "藍": "蓝", "黃": "黄", "龍": "龙", "鳳": "凤", "劍": "剑",
    "師": "师", "殺": "杀", "槍": "枪", "彈": "弹", "裡": "里",
    "陰": "阴", "陽": "阳", "淨": "净", "衝": "冲", "讚": "赞",
    "東": "东", "萬": "万", "執": "执", "嚇": "吓", "內": "内",
    "給": "给", "變": "变", "遠": "远", "極": "极", "豐": "丰",
    "行": "行", "進行": "进行",  # single-char lookup ignores len>1
    # Non-name Japanese Shinjitai leaking into Simplified Chinese prose
    "対": "对", "痩": "瘦", "虜": "虏", "薬": "药", "緑": "绿",
    "発": "发", "転": "转", "専": "专", "児": "儿", "譲": "让",
    "酔": "醉", "徳": "德", "楽": "乐", "帯": "带",
    # v6.7 missed Traditional / Shinjitai chars caught by Round-28 266k audit
    "於": "于", "鵬": "鹏", "餅": "饼", "迴": "回", "風": "风", "龐": "庞", "祼": "裸",
    "鯨": "鲸", "環": "环", "橫": "横", "搖": "摇", "義": "义", "嘩": "哗", "簾": "帘",
    "題": "题", "絶": "绝", "凜": "凛", "紀": "纪", "僕": "仆", "採": "采", "萊": "莱",
    "聰": "聪", "龜": "龟", "湧": "涌", "優": "优", "報": "报", "漢": "汉", "掲": "揭",
    "妝": "妆", "陸": "陆", "戻": "戾", "掛": "挂", "劉": "刘", "騷": "骚",
    # v6.9 missed Traditional char caught by Round-32 Train-240k audit (`毐` stays strictly excluded!)
    "腸": "肠",
    # v6.10 missed Traditional/Shinjitai chars caught by Round-33 auditors (`毐` stays strictly excluded!)
    "揷": "插", "爲": "为", "甦": "苏", "脣": "唇", "羣": "群", "誌": "志", "蟄": "蛰",
    "劵": "券", "歩": "步", "竜": "龙", "剎": "刹", "廄": "厩", "説": "说", "賽": "赛",
    "銭": "钱", "闇": "暗", "媼": "媪", "順": "顺", "記": "记", "齒": "齿", "雙": "双",
}
OOV_TRAD_TO_SIMP_MAP.pop("行", None)
OOV_TRAD_TO_SIMP_MAP.pop("進行", None)

TONE_VOWEL_MAP: Dict[str, Tuple[str, int]] = {
    "ā": ("a", 1), "á": ("a", 2), "ǎ": ("a", 3), "à": ("a", 4),
    "ē": ("e", 1), "é": ("e", 2), "ě": ("e", 3), "è": ("e", 4), "ê": ("e", 0),
    "ī": ("i", 1), "í": ("i", 2), "ǐ": ("i", 3), "ì": ("i", 4),
    "ō": ("o", 1), "ó": ("o", 2), "ǒ": ("o", 3), "ò": ("o", 4),
    "ū": ("u", 1), "ú": ("u", 2), "ǔ": ("u", 3), "ù": ("u", 4),
    "ǖ": ("v", 1), "ǘ": ("v", 2), "ǚ": ("v", 3), "ǜ": ("v", 4),
    "ü": ("v", 0),
    "Ā": ("a", 1), "Á": ("a", 2), "Ǎ": ("a", 3), "À": ("a", 4),
    "Ē": ("e", 1), "É": ("e", 2), "Ě": ("e", 3), "È": ("e", 4), "Ê": ("e", 0),
    "Ī": ("i", 1), "Í": ("i", 2), "Ǐ": ("i", 3), "Ì": ("i", 4),
    "Ō": ("o", 1), "Ó": ("o", 2), "Ǒ": ("o", 3), "Ò": ("o", 4),
    "Ū": ("u", 1), "Ú": ("u", 2), "Ǔ": ("u", 3), "Ù": ("u", 4),
    "Ǖ": ("v", 1), "Ǘ": ("v", 2), "Ǚ": ("v", 3), "Ǜ": ("v", 4),
    "Ü": ("v", 0),
}

ALL_MANDARIN_SYLLABLES = frozenset({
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
    "za", "zai", "zan", "zang", "zao", "ze", "zei", "zen", "zeng", "zha", "zhai", "zhan", "zhang", "zhao", "zhe", "zhei", "zhen", "zheng", "zhi", "zhong", "zhou", "zhu", "zhua", "zhuai", "zhuan", "zhuang", "zhui", "zhun", "zhuo", "zi", "zong", "zou", "zu", "zuan", "zui", "zun", "zuo",
})

VALID_MANDARIN_SYLLABLES = frozenset({
    "sha", "si", "zheng", "qiang", "zha", "xue", "du", "jing", "cha",
    "jun", "dui", "dang", "guo", "ling", "tan", "luan", "kan", "zhan",
    "yin", "she", "rou", "xiong", "tun", "luo", "cao", "gan", "ri",
    "zhen", "biao", "jian", "sao", "chun", "yao", "mi", "nu",
})

KNOWN_TONELESS_DISYLLABIC_PINYIN: Dict[str, Tuple[str, ...]] = {
    "meiyou": ("mei", "you"),
    "ziji": ("zi", "ji"),
    "shijie": ("shi", "jie"),
    "zhidao": ("zhi", "dao"),
    "keneng": ("ke", "neng"),
    "yiyang": ("yi", "yang"),
    "qingchu": ("qing", "chu"),
    "jingyan": ("jing", "yan"),
    "zhengfu": ("zheng", "fu"),
    "jingcha": ("jing", "cha"),
    "jundui": ("jun", "dui"),
    "guojia": ("guo", "jia"),
    "lingdao": ("ling", "dao"),
    "sharen": ("sha", "ren"),
    "siwang": ("si", "wang"),
    "baozha": ("bao", "zha"),
    "zhadan": ("zha", "dan"),
    "zidan": ("zi", "dan"),
    "shouqiang": ("shou", "qiang"),
    "buqiang": ("bu", "qiang"),
    "kaiqiang": ("kai", "qiang"),
    "dupin": ("du", "pin"),
    "fubai": ("fu", "bai"),
    "hexie": ("he", "xie"),
    "shenme": ("shen", "me"),
    "zenme": ("zen", "me"),
    "yinwei": ("yin", "wei"),
    "suoyi": ("suo", "yi"),
    "zheyang": ("zhe", "yang"),
    "nayang": ("na", "yang"),
    "difang": ("di", "fang"),
    "shihou": ("shi", "hou"),
    "ganjue": ("gan", "jue"),
    "zhuanmen": ("zhuan", "men"),
    "weixian": ("wei", "xian"),
    "caokong": ("cao", "kong"),
    "gaochao": ("gao", "chao"),
    "youhuo": ("you", "huo"),
    "chiluoluo": ("chi", "luo", "luo"),
}

ACTIVE_SPLIT_RADICALS: Dict[str, str] = {
    "木仓": "枪",
    "火暴": "爆",
    "火乍": "炸",
    "弓单": "弹",
    "火包": "炮",
    "弓虽": "强",
    "犭句": "狗",
}

SPLIT_RADICAL_FALSE_CONTEXT_RE: Dict[str, re.Pattern[str]] = {
    "木仓": re.compile(r"(?:红木|实木|樟木|楠木|松木|杉木|硬木|原木|朽木|棺木|沉木|乌木|檀木|梨木|古)木?仓|木仓(?:库|房|储|廪|栈|拆|里|底|促)|(?:粮仓|抬仓|仓底|米仓|粮食|木材|架空|倒回去|每个木仓)"),
    "火乍": re.compile(r"(?:大|小|烈|烛|灯|篝|炉|柴|炭|怒|心|神|鬼|魔|妖|战|炮|烟|业|灵|邪|真|异|圣)火乍|火乍(?:起|现|然|熟|明|暗|灭|熄|暖|冷|寒)"),
    "火包": re.compile(r"(?:之|柴|炭|大|小|文|武|香|烟|神|异|灵|圣|真|魔|妖|业|烈|怒|绿|似|焰|地|天|天雷地|超)火包|火包(?:着|围|裹|里|裏|住|括|含|容|没|在|拯|厢|成|起|覆|装|扎|袱|间|子|饺)"),
    "弓虽": re.compile(r"(?:此|手里|手中|拉|弯|张|强|硬|长|短|铁|木|宝|神)的?弓虽|弓虽(?:然|是|有|无|非|未|不|已|在|说|小|大|好|强|弱|比|败|老|残|破)"),
    "弓单": re.compile(r"(?:强|拉|持|弯|张|铁|长|硬)弓单|弓单(?:手|骑|臂|膝|脚|挑|枪|剑|刀|身|人)"),
}
HUOBAO_VALID_FOLLOW_RE = re.compile(r"^(?:炸|火乍|破(?![绽损坏旧烂苍]))")
GONG_SUI_VALID_FOLLOW_RE = re.compile(r"^(?:女干|奸|暴|吻|行|制|盗|迫|大|烈|悍|者|势|硬|抢|占|夺|横|盛|健|壮|劲|调)")
GONG_SUI_VALID_PREV_RE = re.compile(r"(?:勉|坚|顽|倔|逞|富|自|加|增|变|最|极|超|很|太|够|更|挺)$")

# Common English words / internet slang / gaming abbreviations never to treat as wild toneless pinyin
ENGLISH_AND_SLANG_STOPLIST = frozenset({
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
    "kid", "kit", "lab", "lap", "law", "lay", "led", "leg", "let", "lid", "lie", "lip", "log",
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
    "help", "call", "play", "work", "real", "true", "fake", "free", "high", "low", "fast",
    "slow", "soft", "hard", "dark", "blue", "pink", "gold", "star", "king", "lord", "hero",
    "rank", "buff", "nerf", "tank", "dps", "skill", "item", "pass", "fail", "show", "test",
    "data", "code", "file", "mail", "site", "link", "page", "post", "chat", "live", "news",
    "info", "note", "plan", "list", "menu", "auto", "mode", "size", "type", "level", "card",
    "team", "club", "city", "town", "park", "cafe", "shop", "bank", "safe", "exit", "stop",
    "wait", "stay", "move", "turn", "left", "next", "last", "zero", "solo", "dual", "mini",
    "mega", "plus", "copy", "save", "load", "edit", "view", "read", "send", "done", "yeah",
    "okay", "sorry", "hello", "bye", "thanks", "please",
    # Ambiguous short Mandarin syllables that collide with common abbreviations/onomatopoeia/names
    "sha", "la", "da", "le", "de", "di", "en", "ba", "bo", "bu", "ca", "ce", "ci", "cu",
    "ei", "er", "fa", "fo", "ge", "gu", "ha", "hu", "ji", "ka", "ke", "ku", "li", "lo",
    "lu", "lv", "ma", "mi", "mu", "na", "ne", "ni", "nv", "ou", "pa", "pi", "po", "pu",
    "qi", "qu", "re", "ru", "sa", "se", "su", "ta", "te", "ti", "tu", "wa", "wo", "wu",
    "xi", "xu", "ya", "ye", "yi", "yu", "za", "ze", "zi", "zu", "pan", "pen", "pin",
    "ban", "ben", "bin", "dun", "fan", "fen", "gen", "hen", "jin", "kin", "lin", "man",
    "men", "nan", "nin", "qin", "ran", "ren", "san", "sen", "tan", "tin", "wan", "wen",
    "xin", "yan", "yen", "yin", "zan", "zen", "ping", "bang", "bing", "ding", "dong",
    "fang", "feng", "gang", "gong", "hang", "hong", "jing", "kang", "king", "kong",
    "lang", "ling", "long", "mang", "ming", "nang", "ning", "nong", "pang", "peng",
    "qing", "rang", "ring", "rong", "sang", "sing", "song", "tang", "tong", "wang",
    "weng", "xing", "yang", "ying", "yong", "zang", "zeng", "zong",
    "bai", "bao", "bei", "bie", "cao", "chi", "dai", "dao", "dou", "dui", "gai", "gao",
    "gou", "gui", "hai", "hao", "hei", "hou", "hua", "hui", "hun", "jia", "jie", "jiu",
    "jue", "kai", "kao", "kou", "kui", "lai", "lao", "lei", "lie", "liu", "mai", "mao",
    "mei", "mou", "nai", "nao", "nei", "nie", "niu", "pai", "pao", "pei", "pie", "qia",
    "qie", "qiu", "que", "rao", "rou", "rui", "sai", "sao", "shi", "shu", "shua", "shui",
    "tai", "tao", "tie", "tui", "wai", "wei", "xia", "xie", "xiu", "xue", "yao", "you",
    "yue", "zai", "zao", "zei", "zha", "zhe", "zhi", "zhu", "zou", "zui", "guo", "duo",
    "luo", "nuo", "tuo", "zuo", "cuo", "suo", "ruo", "kuo", "huo", "shuo",
})
# Keep true pirate wild single-syllable censor whitelist (`制zuo`, `恢fu`, `存zai`, `抚mo`, `yu望`, `狗han奸`) separate!
WILD_COMMON_TONELESS_PINYIN = frozenset({
    "zuo", "fu", "zai", "pu", "su", "mo", "han", "yu", "ren", "sha", "si", "zheng", "qiang",
    "zha", "xue", "du", "jing", "cha", "jun", "dui", "dang", "guo", "ling", "tan", "luan",
    "kan", "zhan", "yin", "she", "rou", "xiong", "tun", "luo", "cao", "gan", "ri", "zhen",
    "biao", "jian", "sao", "chun", "yao", "mi", "nu", "bi", "se", "xing", "shen", "pi",
    "bo", "ni", "ba", "diao", "luan", "neng", "meng", "cang", "qiang", "kuang",
    "dan", "shou", "tou", "jiao", "lian", "qing", "mian", "guang", "huang", "shuang", "lou",
})
# Explicit European loanwords with accented letters that MUST NEVER be folded as Mandarin pinyin!
EUROPEAN_ACCENT_LOANWORDS = frozenset({
    "café", "cafe", "pokémon", "pokemon", "résumé", "resume", "cliché", "cliche",
    "fiancé", "fiance", "fiancée", "déjà", "voilà", "saké", "crème", "maté", "über",
    "naïve", "façade", "jalapeño", "pinata", "piñata", "entrées", "entrée", "soiree",
    "soirée", "rené", "müller", "zürich", "münchen", "düsseldorf", "köln", "françois",
    "josé", "andré", "chloé", "zoë", "noël", "brontë", "beyoncé", "sauté", "puree",
    "purée", "flambé", "soufflé", "touché", "protégé", "attache", "attaché", "passe",
    "passé", "risqué", "blase", "blasé", "fête", "bête", "tête", "élite", "pâté",
    "décor", "délit", "délits", "mêlée", "crêpe", "abbé", "curé", "coupé", "buffé",
    "à", "chào", "très", "cảm", "không", "bientôt", "merci",
})

TONE_CHARS_CLASS = "".join(re.escape(k) for k in TONE_VOWEL_MAP.keys())
TONE_PINYIN_SYLLABLE_RE = re.compile(
    rf"[A-Za-z{TONE_CHARS_CLASS}]*[{TONE_CHARS_CLASS}][A-Za-z{TONE_CHARS_CLASS}']*"
)
SPACED_BULLET_TONE_PINYIN_RE = re.compile(
    rf"([A-Za-z{TONE_CHARS_CLASS}]*[{TONE_CHARS_CLASS}][A-Za-z{TONE_CHARS_CLASS}]*)"
    rf"(?:\s*[·•・]\s*([A-Za-z{TONE_CHARS_CLASS}]+))+"
)
PAREN_PRONUNCIATION_GLOSS_PREFIX_RE = re.compile(r"[\u4e00-\u9fff]\s*[（\(]\s*(?:音|读作|读音|拼音|念作|念)?[：:，,\s]*$")
PAREN_PRONUNCIATION_GLOSS_MID_PREFIX_RE = re.compile(r"[\u4e00-\u9fff]\s*[（\(][^）\)]{0,16}[\s,，；;]$")
PAREN_PRONUNCIATION_GLOSS_SUFFIX_RE = re.compile(r"^\s*(?:[，,；;][^）\)]{0,20})?[）\)]")
# Wild `(热rè)` wrapper: hanzi + matching pinyin wrapped in parens
PAREN_HANZI_PINYIN_WRAP_RE = re.compile(
    rf"([（\(])([\u4e00-\u9fff])([A-Za-z{TONE_CHARS_CLASS}]{{1,7}})([）\)])"
)

TONELESS_INLINE_PINYIN_RE = re.compile(
    r"(?<![A-Za-z0-9_\.\-/])([a-z]{2,12})(?![A-Za-z0-9_\.\-/(\[])"
)
# Allow halfwidth `, . ? ! ~ ～` around multi-syllable pinyin (fixes `,zenme,`, `哦～zhidao，`)!
CJK_NEIGHBOR_OR_PUNCT_CHARS = frozenset("，。！？：；“”‘’（）【】《》『』「」—…、,.?!~～\n")

# STRICTLY single `*`, `＊`, and `` ` `` ONLY using lookbehind/lookahead (fixes `杀*人*放*火` middle `*` and stops collapsing `**`!).
STAR_INTERRUPTED_WORD_RE = re.compile(
    r"(?<=[\u4e00-\u9fff])([\*＊`])(?=[\u4e00-\u9fff])"
)
STAR_MATH_PAIR_RE = re.compile(
    r"(?:(?:长|宽|高|底|边|半径|直径|面积|体积|力量|敏捷|智力|精神|防御|攻击|伤害|生命|法力|数量|等级|倍率|系数|装甲值?)\s*[\*＊]\s*(?:长|宽|高|底|边|\d)|[\*＊]\s*\d)"
)
BOX_OR_STAR_CENSOR_RE = re.compile(
    r"(?:□□+|██+|■■+|(?<=[\u4e00-\u9fff])[\*＊]{2,6}|[\*＊]{2,6}(?=[\u4e00-\u9fff])|口{3,6})"
)
GUARDED_TWO_KOU_CENSOR_RE = re.compile(
    r"(?<![一二两三四五六七八九十百千万半几大小满吞喝咽吃咬吸吐漱入出枪胸袖衣袋户门窗山洞伤刀剑碗杯瓶茶酒水饭菜肉血气人牲借藉港关渡路街村镇家丁胃忌苦顺随矢绝夸海开闭张封灭住松改回还破脱虎狼羊猪牛马蛇鱼心])"
    r"口口"
    r"(?!口|声|水|粮|相|流|传|称|生|皆|袋|茶|酒|饭|汤|气|血|唾|奶|粥|肉|菜|径|音|碑|号|吃|喝|吞|咽|咬|刁|臭|渴|干|燥|甜|苦|辣|酸|咸|香|滑|脆|嫩|酥|紧|松|严|实|快|慢|笨|拙|吻|舌|齿|牙|唇|鼻|眼|心|腹|语|言|词|诀|令|供|述|授|试|译|才|风|味|感|福|德|业|角|闷)"
)
GBK_QMARK_HOLE_RE = re.compile(
    r"(?<=[\u4e00-\u9fff])\?(?=[\u4e00-\u9fff])"
)

INTERROGATIVE_CLAUSE_TAIL_RE = re.compile(
    r"(?:什么|怎么|怎样|如何|回事|真的|假的|为什么|凭什么|干嘛|干什么|何必|难道|莫非|岂非|岂不是|是不是|对不对|好不好|行不行|能不能|可不可以|冷不冷|热不热|痛不痛|怕不怕|敢不敢|去不去|来不来|吃不吃|喝不喝|信不信|懂不懂|知不知道|不是|可以|行吗|好吗|对吗|是吧|去哪|在哪|是谁|东西|意思|后代|钱|[吗呢吧啊呀么嘛哇哦咦谁哪怎何岂几多啥是]|[\u4e00-\u9fff]不[\u4e00-\u9fff])$"
)

# Shared single-source-of-truth safety/erotica/gore filter (used by P4, public_csc_loader, deep_corpus_audit).
CLEAN_V67_SAFETY_RE = re.compile(
    r"(?:(?<!不畏)强暴(?!富|雨)|强奸|轮奸|迷奸|奸污|强女弓|性侵.{0,8}幼女|体内射了几次|握住.{0,6}酥胸|放在她的酥胸|"
    r"赤裸.{0,6}小小女孩|一丝不挂.{0,12}(?:小小女孩|压在身下)|酥胸.{0,12}(?:扑上去|搓揉)|性奴|"
    r"石摁邦|蜜汁秃起|穿类衣|艹死你|实行施暴|臭婊子.{0,24}(?:脱裤子|脱光|往上撩)|"
    r"乳房(?!癌|炎|增生|发育|肿块|检查|手术|切除|病变|纤维|超声|筛查|自检|护理|保健|解剖|模型|胀痛|疼痛|下垂|哺乳)|"
    r"酥胸|椒乳|乳峰|乳尖|肚兜与亵裤|山峰上那个.{0,12}血手印|摸过自己胸部|别抬腿.{0,8}粉红色|"
    r"探进了.{0,6}后庭|艹死在床上|想做1吗|下体.{0,8}顶起|硬件那么强.{0,10}干起来|"
    r"触手.{0,30}(?:纽扣颗颗崩落|吸附咬住红晕|唇瓣被撕咬舔舐)|唇瓣被撕咬舔舐|吸吮两粒.{0,8}乳|"
    r"衣服扒光.{0,12}性福|手口并用.{0,8}上阵|衣服撕了个粉碎.{0,40}裤子褪去|双峰蹭了蹭|"
    r"压制在桌子上.{0,24}压在她身上|"
    # v6.10 CSA / minor sexualization / explicit R18 / non-con assault / groping (Round-33)
    r"恋童癖|幼[齿齒]|"
    r"(?:小女孩|小萝莉|少女|女童).{0,24}(?:小内裤|白色内裤|白色小内裤|三角地带|爆乳|柔软舌尖|舌尖的甜软|赤裸裸|裸体)|"
    r"(?:裸体|赤裸)小萝莉|血腥萝莉.{0,8}赤裸|平胸大萝莉|"
    r"(?:十三|十四|十五|十六|1[2-6])岁.{0,12}(?:破身|爆乳|赤裸|内裤|胸部)|"
    r"破身.{0,10}(?:十三|十四|十五|十六)岁|被父亲.{0,6}(?:xg|性)侵|拐骗.{0,12}少女|jian杀.{0,10}少女|"
    r"使劲.{0,6}抽送|胸前.{0,8}(?:两个肉球|摸了几把|两处鼓鼓)|引以为傲的胸脯|妇人的这个部位|"
    r"翘臀.{0,18}把玩.{0,8}双丸|肉团.{0,12}顶在.{0,8}胸口|啪啪的撞击声|"
    r"艹.{0,10}骚货|欠干了|按在办公桌上.{0,20}啪啪|深深的乳沟.{0,16}欲血膨胀|"
    r"两条大腿间的一抹黑色|真的想艹我|喜欢被人操的婊子|玩腻了的荡妇|毫无防备的袭胸|"
    r"吹箫技术|假阳具|奶子还是那么挺|"
    r"用舌尖舔了一下.{0,60}(?:失态上翻|腰肢|红肿不堪)|吻得红肿不堪的那一处|"
    r"扒开她的衣衫.{0,16}褪去她的亵裤|扯下她的里衣|一丝不挂.{0,24}胸脯.{0,24}大腿|"
    r"两人的下体.{0,12}亲.?在一起|装不下了.{0,20}里面带了那么久|"
    r"膝盖强势地挤入.{0,16}双腿|剥光.{0,12}压在身下|春梦扰人.{0,16}亵裤|"
    r"半遮的胴体.{0,24}邪火|胴体入怀.{0,40}婉转承欢|下身.{0,10}昂仰.{0,30}内裤|"
    r"直发夹伤害下体|团团围住轻薄|上下其手.{0,30}压在了草堆|舌在她的檀口里.{0,12}搅动|"
    r"碰触着自己柔软丰满的胸|春光尽露|破处.{0,12}梦想|"
    r"就地弓虽女干|弓虽女干不成反被操|跪在我的胯下|挺俏的[双雙]rǔ|"
    r"含住他胸前一点.{0,16}舌尖|性\|爱|内裤扯到膝下|在那处坚挺轻轻摸了摸)"
)
INTERROGATIVE_CLAUSE_INTERNAL_RE = re.compile(
    r"(?:为何|何必|何苦|何以|何处|何时|何人|何事|何况|何妨|何故|怎么|怎样|怎会|怎能|怎敢|怎的|为什么|凭什么|干什么|干嘛|多少|几时|几个|几分|几成|几人|几句|难道|莫非|莫不是|难不成|岂非|岂不是|岂能|岂敢|是不是|对不对|好不好|行不行|能不能|有没有|冷不冷|怕不怕|可否|是否|真的没|当真)"
)
SNEER_ECHO_QMARK_PREFIX_RE = re.compile(
    r"(?:^|[，。！？；：“\n])(?:呵|呵呵|哈|哈哈|咦|呃|哦|噢|嗯|啧|切|哼)[，,][\u4e00-\u9fff]{1,6}$"
)
NEW_SENTENCE_HEAD_AFTER_QMARK_RE = re.compile(
    r"^(?:为什么|怎么|怎样|难道|难不成|莫非|岂不是|不过|但是|可是|只是|然而|即便|就算|哪怕|如果|要是|只要|只有|除非|既然|虽然|而且|于是|然后|接着|所以|因此|还是|或者|那|这|他|她|它|我|你|您|咱)"
)
HALFWIDTH_PUNCT_STYLE_RE = re.compile(
    r"(?:[\u4e00-\u9fff][!;,][\u4e00-\u9fff]|[\u4e00-\u9fff]!|(?:什么|怎么|怎样|吗|呢|吧|么|啊|呀|哪|谁)\?|\?\?)"
)

# Tightened Western transliteration syllables (excludes common Chinese question endings `是/东西/吗` and place words `山/林/西/安`!)
_TRANSLIT_LEFT_LEAD = (
    "阿|艾|安|奥|巴|巴勃罗|保罗|贝|比|彼得|波|布|布莱士|查|达|大卫|丹|德|迪|蒂|多|恩|法|菲|弗|格|哈|海|汉|亨|霍|吉|杰|金|卡|凯|科|克|拉|莱|兰|劳|雷|里|莉|卢|鲁|罗|洛|玛|马|迈|麦|梅|米|莫|姆|娜|纳|尼|帕|佩|乔|萨|塞|桑|瑟|莎|史|斯|索|塔|泰|汤|特|托|瓦|维|威廉|温|沃|希|夏|肖|谢|亚|伊|约翰|詹|查理"
)
_TRANSLIT_RIGHT_TAIL = (
    "阿|艾|安|奥|巴|班|贝|比|波|布|查|达|丹|德|迪|蒂|多|尔|恩|法|菲|弗|夫|格|哈|海|汉|霍|吉|杰|卡|凯|科|克|拉|莱|兰|劳|雷|里|莉|李|卢|鲁|罗|洛|玛|马|麦|梅|米|莫|姆|娜|纳|尼|诺|帕|佩|普|奇|乔|乔治|萨|塞|桑|瑟|莎|史|斯|苏|索|塔|泰|特|托|瓦|维|温|沃|西|希|亚|伊|兹|塞纳|斯塔克|辛哈那|陈纳德|巴尔卡斯|帕斯卡"
)
FOREIGN_TRANSLATED_NAME_SEP_RE = re.compile(
    rf"(?<![\u4e00-\u9fff])(?:{_TRANSLIT_LEFT_LEAD})(?:[·\-]?[\u4e00-\u9fff]){{0,2}}[\?`](?:[\u4e00-\u9fff]){{0,2}}(?:{_TRANSLIT_RIGHT_TAIL})|"
    rf"(?:克莱尔|霍莉|约翰|托尼|彼得|斯蒂芬|布鲁斯|克拉克|查理|威廉|大卫|爱德华|亚历山大|迈克尔|乔治|杰克|史蒂夫|奥利弗|马丁|尼克|史密斯|素拉|伊尔|柯克)[\?`](?:李|塞纳|斯塔克|辛哈那|帕克|弗瑞|布朗|史密斯|琼斯|威廉|科尔森|奥斯本|费尔奇)|"
    rf"(?:保罗[\?`]乔治|巴勃罗[\?`]巴尔卡斯|布莱士[\?`]帕斯卡)"
)
_INVALID_FOREIGN_LEFT_TAIL = frozenset("是吗呢吧么啊嘛谁怎啥西的了在有和与")
_INVALID_FOREIGN_RIGHT_HEAD = frozenset("林安")

PROOFREAD_SPECIAL_SLOT_PLAN: Dict[str, int] = {
    "[NL]": 8,
    "[AD_SPAN]": 9,
    "[PS_SPAN]": 10,
    "[SYS_SPAN]": 11,
    "[TONE_1]": 12,
    "[TONE_2]": 13,
    "[TONE_3]": 14,
    "[TONE_4]": 15,
    "[CENSOR_HOLE]": 16,
    "[VERSE_SPAN]": 17,
    "·": 18,
    "~": 19,
    "～": 20,
    "□": 21,
    "█": 22,
    "〇": 23,
    "＊": 24,
    "￥": 25,
    "ā": 26, "á": 27, "ǎ": 28, "à": 29,
    "ē": 30, "é": 31, "ě": 32, "è": 33,
    "ī": 34, "í": 35, "ǐ": 36, "ì": 37,
    "ō": 38, "ó": 39, "ǒ": 40, "ò": 41,
    "ū": 42, "ú": 43, "ǔ": 44, "ù": 45,
    "ǖ": 46, "ǘ": 47, "ǚ": 48, "ǜ": 49,
    "ü": 50,
    # Wave-2 bound high-frequency pirate/formatting tokens (from free `[unused51..57]`!)
    "`": 51,
    "_": 52,
    "■": 53,
    "〖": 54,
    "〗": 55,
    "∷": 56,
    "×": 57,
}


def has_real_censor_placeholder(text: str) -> bool:
    if not text:
        return False
    s = text.strip()
    if re.fullmatch(r"[\*＊\s\-—=~～]{3,}", s):
        return False
    return bool(BOX_OR_STAR_CENSOR_RE.search(text) or GUARDED_TWO_KOU_CENSOR_RE.search(text))


def is_clean_split_radical_hit(text: str, split_pair: str, start_idx: int) -> bool:
    if split_pair == "火暴":
        after = text[start_idx + len(split_pair) : start_idx + len(split_pair) + 3]
        return bool(HUOBAO_VALID_FOLLOW_RE.match(after))
    guard_re = SPLIT_RADICAL_FALSE_CONTEXT_RE.get(split_pair)
    if guard_re is not None:
        pad = 14 if split_pair == "木仓" else 5
        ctx_s = max(0, start_idx - pad)
        ctx_e = min(len(text), start_idx + len(split_pair) + pad)
        if guard_re.search(text[ctx_s:ctx_e]):
            return False
    if split_pair == "弓虽":
        pre = text[max(0, start_idx - 2) : start_idx]
        after = text[start_idx + len(split_pair) : start_idx + len(split_pair) + 3]
        return bool(GONG_SUI_VALID_FOLLOW_RE.match(after) or GONG_SUI_VALID_PREV_RE.search(pre))
    return True


def is_genuine_gbk_qmark_hole(text: str, qmark_idx: int) -> bool:
    if qmark_idx <= 0 or qmark_idx + 1 >= len(text):
        return False
    # Scope halfwidth-style check to immediate local window (+-25 chars) requiring >=2 markers!
    local_s = max(0, qmark_idx - 25)
    local_e = min(len(text), qmark_idx + 26)
    local_ctx = text[local_s:local_e]
    if len(HALFWIDTH_PUNCT_STYLE_RE.findall(local_ctx)) >= 2:
        return False
    if len(re.findall(r"[\u4e00-\u9fff]\?", local_ctx)) >= 2 and "？" not in local_ctx:
        return False
    prev_span = text[max(0, qmark_idx - 22) : qmark_idx]
    if SNEER_ECHO_QMARK_PREFIX_RE.search(prev_span):
        return False
    clause_before = re.split(r"[，。！？；：“”‘’（）\(\)\n]", prev_span)[-1]
    next_window = text[qmark_idx + 1 : min(len(text), qmark_idx + 5)]
    # If the sentence actually ends with a real Chinese question mark `？`, an interior `?` is a GBK hole (unless another `?` is right there).
    rest_clause = text[qmark_idx + 1 : min(len(text), qmark_idx + 18)]
    clause_has_final_cn_qmark = bool(re.match(r"^[^。！？；：“”\n]{1,12}？", rest_clause))
    if not clause_has_final_cn_qmark:
        if INTERROGATIVE_CLAUSE_TAIL_RE.search(clause_before) or INTERROGATIVE_CLAUSE_INTERNAL_RE.search(clause_before):
            return False
    if NEW_SENTENCE_HEAD_AFTER_QMARK_RE.search(next_window) and len(clause_before) >= 2 and not clause_has_final_cn_qmark:
        return False
    return True


def is_foreign_name_qmark_dot(text: str, sep_idx: int) -> bool:
    """Detect Western translated name middle-dot corrupted to `?` or `` ` `` (e.g. `霍莉?李`, ``约翰`塞纳``)."""
    if sep_idx <= 0 or sep_idx + 1 >= len(text):
        return False
    left_ch = text[sep_idx - 1]
    right_ch = text[sep_idx + 1]
    if left_ch in _INVALID_FOREIGN_LEFT_TAIL:
        return False
    if left_ch == "山" and right_ch == "林":
        return False
    if left_ch == "西" and right_ch == "安":
        return False
    # Check previous clause ending right before `?` for common Chinese question phrases (`东西?`, `后代?`)
    if sep_idx >= 2 and text[sep_idx - 2 : sep_idx] in ("东西", "意思", "后代", "什么", "怎么", "谁啊", "真的", "假的"):
        return False
    s = max(0, sep_idx - 5)
    e = min(len(text), sep_idx + 6)
    sub = text[s:e]
    rel_sep = sep_idx - s
    for m in FOREIGN_TRANSLATED_NAME_SEP_RE.finditer(sub):
        if m.start() < rel_sep < m.end():
            return True
    return False


def segment_pinyin_syllables(raw_span: str) -> List[Tuple[str, int]]:
    parts_raw = [p for p in raw_span.split("'") if p]
    if len(parts_raw) > 1:
        out_multi: List[Tuple[str, int]] = []
        for p in parts_raw:
            segs = segment_pinyin_syllables(p)
            if not segs:
                return []
            out_multi.extend(segs)
        return out_multi

    base_chars: List[str] = []
    char_tones: List[int] = []
    for ch in raw_span:
        if ch in TONE_VOWEL_MAP:
            b_ch, t = TONE_VOWEL_MAP[ch]
            base_chars.append(b_ch)
            char_tones.append(t)
        elif ch.isalpha():
            base_chars.append(ch.lower())
            char_tones.append(0)
    base_str = "".join(base_chars)
    n = len(base_str)
    if n == 0:
        return []

    if base_str in KNOWN_TONELESS_DISYLLABIC_PINYIN and not any(char_tones):
        return [(s, 0) for s in KNOWN_TONELESS_DISYLLABIC_PINYIN[base_str]]

    dp: List[Optional[List[Tuple[int, int]]]] = [None] * (n + 1)
    dp[0] = []
    for i in range(n):
        if dp[i] is None:
            continue
        for L in range(min(6, n - i), 0, -1):
            sub = base_str[i : i + L]
            if sub in ALL_MANDARIN_SYLLABLES:
                tones_in_sub = [t for t in char_tones[i : i + L] if t > 0]
                if len(tones_in_sub) > 1:
                    continue
                cand = dp[i] + [(i, i + L)]  # type: ignore[operator]
                prev_best = dp[i + L]
                if prev_best is None or len(cand) < len(prev_best) or (
                    len(cand) == len(prev_best) and (cand[0][1] - cand[0][0]) > (prev_best[0][1] - prev_best[0][0])
                ):
                    dp[i + L] = cand

    if dp[n] is not None:
        result: List[Tuple[str, int]] = []
        for s_i, e_i in dp[n]:  # type: ignore[union-attr]
            tone = next((t for t in char_tones[s_i:e_i] if t > 0), 0)
            result.append((base_str[s_i:e_i], tone))
        return result

    # NEVER fall back to an invalid non-Mandarin token (`café`, `Pokémon`, `über`, `résumé`)!
    return []


@dataclass(frozen=True)
class DetectedClueSpan:
    kind: str
    norm_start: int
    norm_end: int
    orig_start: int
    orig_end: int
    raw_surface: str
    clue_payload: str
    target_len: int = 1
    syllables: Tuple[Tuple[str, int], ...] = ()


@dataclass
class NormalizedTextView:
    original_text: str
    normalized_text: str
    norm_to_orig_start: List[int]
    norm_to_orig_end: List[int]
    clue_spans: List[DetectedClueSpan]

    def map_norm_span_to_orig(self, norm_start: int, norm_end: int) -> Tuple[int, int]:
        if norm_start > norm_end:
            raise ValueError(f"Reversed norm span: ({norm_start}, {norm_end})")
        n = len(self.normalized_text)
        if n == 0:
            return 0, 0
        if norm_start == norm_end:
            if norm_start <= 0:
                return 0, 0
            if norm_start >= n:
                end_pos = self.norm_to_orig_end[-1]
                return end_pos, end_pos
            pos = self.norm_to_orig_start[norm_start]
            return pos, pos
        s = max(0, min(norm_start, n - 1))
        e = max(s + 1, min(norm_end, n))
        return self.norm_to_orig_start[s], self.norm_to_orig_end[e - 1]

    def to_summary_dict(self) -> Dict[str, object]:
        return {
            "orig_len": len(self.original_text),
            "norm_len": len(self.normalized_text),
            "clue_spans": [asdict(c) for c in self.clue_spans],
        }


_DOMAIN_TLD_LOOKAHEAD_RE = re.compile(
    r"(?:^|\.)(?:com\.cn|net\.cn|org\.cn|com\.tw|co\.uk|com|net|org|cc|la|cn|tw|io|me|info|xyz|top|vip|club|site|tv|so|pw|biz|co|uk|app|点)(?![A-Za-z])",
    re.I,
)
_URL_HOST_PREFIX_RE = re.compile(r"(?:https?://)?(?:www|m|wap|[a-z0-9\-]+)(?:\.[a-z0-9\-]+)*$", re.I)


def _is_url_dot_context(text: str, idx: int) -> bool:
    prev_i = idx - 1
    while prev_i >= 0 and (text[prev_i] in ZERO_WIDTH_CHARS or ord(text[prev_i]) == 0):
        prev_i -= 1
    next_i = idx + 1
    while next_i < len(text) and (text[next_i] in ZERO_WIDTH_CHARS or ord(text[next_i]) == 0):
        next_i += 1
    if prev_i < 0 or next_i >= len(text):
        return False
    prev_c = text[prev_i]
    prev_is_ascii = (
        ("A" <= prev_c <= "Z")
        or ("a" <= prev_c <= "z")
        or ("0" <= prev_c <= "9")
        or (0xFF21 <= ord(prev_c) <= 0xFF5A)
        or (0xFF10 <= ord(prev_c) <= 0xFF19)
    )
    if not prev_is_ascii:
        return False
    # Traverse chained obfuscated dots (`.`, `·`, `•`, etc.) while keeping `3·15`, `LV·99`, `1·点`, `sha•ren` excluded!
    left_chars: List[str] = []
    lp = prev_i
    prev_was_dot = False
    while lp >= 0 and len(left_chars) < 28:
        lc = text[lp]
        if lc in ZERO_WIDTH_CHARS or ord(lc) == 0:
            lp -= 1
            continue
        if lc in OBFUSCATED_DOT_CHARS or lc == ".":
            if prev_was_dot:
                break
            left_chars.append(".")
            prev_was_dot = True
        elif ("A" <= lc <= "Z") or ("a" <= lc <= "z") or ("0" <= lc <= "9") or lc in "-:/":
            left_chars.append(lc)
            prev_was_dot = False
        elif 0xFF21 <= ord(lc) <= 0xFF5A or 0xFF10 <= ord(lc) <= 0xFF19:
            left_chars.append(chr(ord(lc) - 0xFEE0))
            prev_was_dot = False
        else:
            break
        lp -= 1
    left_tok = "".join(reversed(left_chars)).lstrip(".")

    right_chars: List[str] = []
    rp = next_i
    prev_was_dot = False
    while rp < len(text) and len(right_chars) < 28:
        rc = text[rp]
        if rc in ZERO_WIDTH_CHARS or ord(rc) == 0:
            rp += 1
            continue
        if rc in OBFUSCATED_DOT_CHARS or rc == ".":
            if prev_was_dot:
                break
            right_chars.append(".")
            prev_was_dot = True
        elif ("A" <= rc <= "Z") or ("a" <= rc <= "z") or ("0" <= rc <= "9") or rc in "-点":
            right_chars.append(rc)
            prev_was_dot = False
        elif 0xFF21 <= ord(rc) <= 0xFF5A or 0xFF10 <= ord(rc) <= 0xFF19:
            right_chars.append(chr(ord(rc) - 0xFEE0))
            prev_was_dot = False
        else:
            break
        rp += 1
    right_tok = "".join(right_chars).rstrip(".")

    if not left_tok or not right_tok or not (right_tok[0].isascii() and right_tok[0].isalnum()):
        return False
    left_last_lbl = left_tok.lower().split(".")[-1]
    if left_last_lbl in ("www", "m", "wap") and right_tok[0].isascii() and right_tok[0].isalnum():
        return True
    if re.search(r"^(?:lv|no|hp|mp|sp)$", left_last_lbl, re.I) and right_tok.isdigit():
        return False
    if left_tok.isdigit() and right_tok.startswith("点"):
        return False
    if _DOMAIN_TLD_LOOKAHEAD_RE.search(right_tok) and _URL_HOST_PREFIX_RE.search(left_tok):
        # Reject single-label non-TLD pairs like `sha•ren` (regex above guarantees known TLD in `right_tok`)
        return True
    return False


def _normalize_single_char(ch: str) -> str:
    if ch in PRESERVED_CJK_FULLWIDTH_PUNCT:
        return ch
    if ch == "―":
        return "—"
    cp = ord(ch)
    if 0xF900 <= cp <= 0xFAFF or 0x2F800 <= cp <= 0x2FA1F:
        nfc = unicodedata.normalize("NFC", ch)
        if len(nfc) == 1:
            ch = nfc
            cp = ord(ch)
    if ch in OOV_TRAD_TO_SIMP_MAP:
        return OOV_TRAD_TO_SIMP_MAP[ch]
    if cp == 0x3000:
        return " "
    if 0xFF01 <= cp <= 0xFF5E:
        return chr(cp - 0xFEE0)
    return ch


_CPT_HALFWIDTH_MAP = {",": "，", ";": "；", ":": "：", "!": "！", "?": "？"}
_CPT_URL_LINE_RE = re.compile(r"https?://\S+|www\.\S+", re.I)


def normalize_text_fast_for_cpt(text: str) -> str:
    """High-throughput character normalizer for `NovelBase` CPT (skips offset lists & 10 regex clue detectors).

    Also deterministically converts CJK-adjacent halfwidth `,;:!?` to fullwidth (while strictly
    preserving URLs, times `12:30`, decimals `3.14`, and pure-ASCII game stats `HP: 100/100`).
    """
    if not text:
        return ""
    out: List[str] = []
    n = len(text)
    i = 0
    while i < n:
        ch = text[i]
        if ch in ZERO_WIDTH_CHARS or ord(ch) == 0:
            i += 1
            continue
        if ch == "\r":
            if i + 1 < n and text[i + 1] == "\n":
                i += 2
            else:
                i += 1
            out.append("\n")
            continue
        if ch in OBFUSCATED_DOT_CHARS:
            out.append("." if _is_url_dot_context(text, i) else "·")
        else:
            mapped = _normalize_single_char(ch)
            # Collapse combining acute/macron/caron marks onto preceding ASCII vowel via NFC (`a\u0304` -> `ā`)
            if out and unicodedata.category(mapped) == "Mn":
                combined = unicodedata.normalize("NFC", out[-1] + mapped)
                if len(combined) == 1:
                    out[-1] = combined
                    i += 1
                    continue
            out.append(mapped)
        i += 1
    s = "".join(out)
    if any(p in s for p in (",", ";", ":", "!", "?")):
        url_spans = [m.span() for m in _CPT_URL_LINE_RE.finditer(s)]
        def _in_url(idx: int) -> bool:
            return any(us <= idx < ue for us, ue in url_spans)
        chars = list(s)
        ln = len(chars)
        for idx, c in enumerate(chars):
            fw = _CPT_HALFWIDTH_MAP.get(c)
            if fw is None or _in_url(idx):
                continue
            prev_c = chars[idx - 1] if idx > 0 else ""
            next_c = chars[idx + 1] if idx + 1 < ln else ""
            prev_cjk = "\u4e00" <= prev_c <= "\u9fff" or prev_c in "”’）"
            next_cjk = "\u4e00" <= next_c <= "\u9fff" or next_c in "“‘（"
            if c == ":" and prev_c.isdigit() and next_c.isdigit():
                continue  # preserve `12:30`
            if prev_cjk and (next_cjk or next_c in (" ", "\n", "") or (c in ("!", "?") and next_c in ("\"", "'", ")"))):
                chars[idx] = fw
            elif c == "," and prev_c.isdigit() and next_cjk:
                continue  # don't mangle numbers? Actually `300,他` is comma, `1,000` has next digit -> keep digits safe!
            elif next_cjk and prev_c in ("”", "’", "！", "？", "。"):
                chars[idx] = fw
        s = "".join(chars)
    return s


def normalize_with_offsets(text: str) -> NormalizedTextView:
    if not text:
        return NormalizedTextView("", "", [], [], [])

    norm_chars: List[str] = []
    starts: List[int] = []
    ends: List[int] = []
    n_orig = len(text)

    i = 0
    while i < n_orig:
        ch = text[i]
        if ch in ZERO_WIDTH_CHARS or ord(ch) == 0:
            i += 1
            continue
        if ch == "\r":
            if i + 1 < n_orig and text[i + 1] == "\n":
                norm_chars.append("\n")
                starts.append(i)
                ends.append(i + 2)
                i += 2
            else:
                norm_chars.append("\n")
                starts.append(i)
                ends.append(i + 1)
                i += 1
            continue

        if ch in OBFUSCATED_DOT_CHARS:
            mapped = "." if _is_url_dot_context(text, i) else "·"
        else:
            mapped = _normalize_single_char(ch)

        # Collapse NFD combining marks (e.g. `a\u0304` -> `ā`) cleanly while keeping exact `[orig_start, orig_end)`.
        if norm_chars and unicodedata.category(mapped) == "Mn":
            combined = unicodedata.normalize("NFC", norm_chars[-1] + mapped)
            if len(combined) == 1:
                norm_chars[-1] = combined
                ends[-1] = i + 1
                i += 1
                continue

        norm_chars.append(mapped)
        starts.append(i)
        ends.append(i + 1)
        i += 1

    norm_text = "".join(norm_chars)
    clues = detect_clue_spans(text, norm_text, starts, ends)
    return NormalizedTextView(
        original_text=text,
        normalized_text=norm_text,
        norm_to_orig_start=starts,
        norm_to_orig_end=ends,
        clue_spans=clues,
    )


def _is_european_loanword(raw_tok: str) -> bool:
    low = raw_tok.lower().strip("'")
    if low in EUROPEAN_ACCENT_LOANWORDS:
        return True
    # Capitalized / mixed-case word containing non-Mandarin accented letters like `Pokémon`, `René`, `Müller`, `Zürich`
    if any(ch.isupper() for ch in raw_tok) and not raw_tok.isupper():
        return True
    return False


def detect_clue_spans(
    orig_text: str,
    norm_text: str,
    starts: List[int],
    ends: List[int],
) -> List[DetectedClueSpan]:
    clues: List[DetectedClueSpan] = []
    if not norm_text:
        return clues

    def _orig_bounds(ns: int, ne: int) -> Tuple[int, int]:
        return starts[ns], ends[ne - 1]

    occupied_tone_ranges: List[Tuple[int, int]] = []

    # 1a. Spaced-bullet multi-syllable tone pinyin (`shā • rén`)
    for m in SPACED_BULLET_TONE_PINYIN_RE.finditer(norm_text):
        ns, ne = m.start(), m.end()
        parts = [p.strip() for p in re.split(r"[·•・]", m.group(0)) if p.strip()]
        all_syls: List[Tuple[str, int]] = []
        valid = len(parts) >= 2
        for part in parts:
            if _is_european_loanword(part):
                valid = False
                break
            segs = segment_pinyin_syllables(part)
            if not segs:
                valid = False
                break
            all_syls.extend(segs)
        if not valid:
            continue
        os_i, oe_i = _orig_bounds(ns, ne)
        payload = "+".join(f"{b}{t if t else ''}" for b, t in all_syls)
        clues.append(
            DetectedClueSpan(
                kind="tone_pinyin",
                norm_start=ns,
                norm_end=ne,
                orig_start=os_i,
                orig_end=oe_i,
                raw_surface=orig_text[os_i:oe_i],
                clue_payload=payload,
                target_len=len(all_syls),
                syllables=tuple(all_syls),
            )
        )
        occupied_tone_ranges.append((ns, ne))

    # 1b. Standard tone-marked pinyin (strictly excluding European loanwords, Latin-word phrases, failed DP, & glosses)
    for m in TONE_PINYIN_SYLLABLE_RE.finditer(norm_text):
        ns, ne = m.start(), m.end()
        if any(a <= ns and ne <= b for a, b in occupied_tone_ranges):
            continue
        raw_tok = m.group(0)
        if _is_european_loanword(raw_tok):
            continue
        # v6.10: suppress false `[MASK]` on multi-word European/Vietnamese phrases (`xin chào`, `très bien，à bientôt`, Black Speech)
        left_ch_t = norm_text[ns - 1] if ns > 0 else ""
        right_ch_t = norm_text[ne] if ne < len(norm_text) else ""
        adj_cjk_t = ("\u4e00" <= left_ch_t <= "\u9fff") or ("\u4e00" <= right_ch_t <= "\u9fff")
        if not adj_cjk_t:
            if (
                re.search(r"[A-Za-zÀ-ÿ\u1E00-\u1EFF]['\s]+$", norm_text[max(0, ns - 14) : ns])
                or re.match(r"^['\s]+[A-Za-zÀ-ÿ\u1E00-\u1EFF]", norm_text[ne : min(len(norm_text), ne + 14)])
            ):
                continue
        pre_ctx = norm_text[max(0, ns - 18) : ns]
        post_ctx = norm_text[ne : min(len(norm_text), ne + 22)]
        if (
            (PAREN_PRONUNCIATION_GLOSS_PREFIX_RE.search(pre_ctx) or PAREN_PRONUNCIATION_GLOSS_MID_PREFIX_RE.search(pre_ctx))
            and PAREN_PRONUNCIATION_GLOSS_SUFFIX_RE.search(post_ctx)
        ):
            continue
        syls = tuple(segment_pinyin_syllables(raw_tok))
        if not syls:
            continue
        os_i, oe_i = _orig_bounds(ns, ne)
        t_len = max(1, len(syls))
        payload = "+".join(f"{b}{t if t else ''}" for b, t in syls)
        clues.append(
            DetectedClueSpan(
                kind="tone_pinyin",
                norm_start=ns,
                norm_end=ne,
                orig_start=os_i,
                orig_end=oe_i,
                raw_surface=orig_text[os_i:oe_i],
                clue_payload=payload,
                target_len=t_len,
                syllables=syls,
            )
        )

    # 2. Toneless inline pinyin (supports `,zenme,`, `哦～zhidao，`, `qingchu2-6`, `“si亡`, `制zuo/恢fu/yu望/抚mo`!)
    for m in TONELESS_INLINE_PINYIN_RE.finditer(norm_text):
        syl = m.group(1).lower()
        ns, ne = m.start(1), m.end(1)
        if any(a <= ns and ne <= b for a, b in occupied_tone_ranges):
            continue
        left_ch = norm_text[ns - 1] if ns > 0 else ""
        right_ch = norm_text[ne] if ne < len(norm_text) else ""
        left_cjk = bool(left_ch) and ("\u4e00" <= left_ch <= "\u9fff")
        right_cjk = bool(right_ch) and ("\u4e00" <= right_ch <= "\u9fff")
        left_cjk_punct = (ns == 0) or (left_ch in CJK_NEIGHBOR_OR_PUNCT_CHARS)
        right_cjk_punct = (ne == len(norm_text)) or (right_ch in CJK_NEIGHBOR_OR_PUNCT_CHARS)
        right_digit_tail = bool(right_ch) and right_ch.isdigit()

        pre_ctx = norm_text[max(0, ns - 18) : ns]
        post_ctx = norm_text[ne : min(len(norm_text), ne + 22)]
        if (
            (PAREN_PRONUNCIATION_GLOSS_PREFIX_RE.search(pre_ctx) or PAREN_PRONUNCIATION_GLOSS_MID_PREFIX_RE.search(pre_ctx))
            and PAREN_PRONUNCIATION_GLOSS_SUFFIX_RE.search(post_ctx)
        ):
            continue
        if (
            syl in ENGLISH_AND_SLANG_STOPLIST
            and syl not in KNOWN_TONELESS_DISYLLABIC_PINYIN
            and syl not in WILD_COMMON_TONELESS_PINYIN
        ):
            continue

        # Multi-syllable Mandarin words (`meiyou`, `ziji`, `zhidao`, `chiluoluo`, etc.)
        if syl in KNOWN_TONELESS_DISYLLABIC_PINYIN and (
            left_cjk
            or right_cjk
            or (left_cjk_punct and (right_cjk_punct or right_digit_tail))
        ):
            os_i, oe_i = _orig_bounds(ns, ne)
            seq_syls = KNOWN_TONELESS_DISYLLABIC_PINYIN[syl]
            syls = tuple((s, 0) for s in seq_syls)
            clues.append(
                DetectedClueSpan(
                    kind="toneless_pinyin",
                    norm_start=ns,
                    norm_end=ne,
                    orig_start=os_i,
                    orig_end=oe_i,
                    raw_surface=orig_text[os_i:oe_i],
                    clue_payload="+".join(seq_syls),
                    target_len=len(seq_syls),
                    syllables=syls,
                )
            )
        elif syl in WILD_COMMON_TONELESS_PINYIN and (
            (left_cjk and right_cjk)
            or (left_cjk and right_cjk_punct and len(syl) >= 2)
            or (left_cjk_punct and right_cjk and len(syl) >= 2)
        ):
            # Guard English words flanked by ASCII/space; require genuine CJK neighbor (e.g. `“si亡`, `制zuo`, `店pu，`)
            os_i, oe_i = _orig_bounds(ns, ne)
            clues.append(
                DetectedClueSpan(
                    kind="toneless_pinyin",
                    norm_start=ns,
                    norm_end=ne,
                    orig_start=os_i,
                    orig_end=oe_i,
                    raw_surface=orig_text[os_i:oe_i],
                    clue_payload=syl,
                    target_len=1,
                    syllables=((syl, 0),),
                )
            )
        elif (
            syl in ALL_MANDARIN_SYLLABLES
            and len(syl) >= 3
            and left_cjk
            and right_cjk
            and syl not in ENGLISH_AND_SLANG_STOPLIST
        ):
            os_i, oe_i = _orig_bounds(ns, ne)
            clues.append(
                DetectedClueSpan(
                    kind="toneless_pinyin",
                    norm_start=ns,
                    norm_end=ne,
                    orig_start=os_i,
                    orig_end=oe_i,
                    raw_surface=orig_text[os_i:oe_i],
                    clue_payload=syl,
                    target_len=1,
                    syllables=((syl, 0),),
                )
            )

    for split_pair, target_ch in ACTIVE_SPLIT_RADICALS.items():
        pos = 0
        while True:
            idx = norm_text.find(split_pair, pos)
            if idx < 0:
                break
            ns, ne = idx, idx + len(split_pair)
            if is_clean_split_radical_hit(norm_text, split_pair, ns):
                os_i, oe_i = _orig_bounds(ns, ne)
                clues.append(
                    DetectedClueSpan(
                        kind="split_radical",
                        norm_start=ns,
                        norm_end=ne,
                        orig_start=os_i,
                        orig_end=oe_i,
                        raw_surface=orig_text[os_i:oe_i],
                        clue_payload=target_ch,
                        target_len=1,
                    )
                )
            pos = ne

    # Single-char `*`/`＊`/`` ` `` lookbehind/lookahead (`杀*人*放*火` catches ALL 3 stars!)
    for m in STAR_INTERRUPTED_WORD_RE.finditer(norm_text):
        sep_s, sep_e = m.start(1), m.end(1)
        sep_str = m.group(1)
        # Skip multiplication math expressions (`长*宽`, `力量*10`, etc.)
        if sep_str in ("*", "＊") and STAR_MATH_PAIR_RE.search(norm_text[max(0, sep_s - 3) : min(len(norm_text), sep_e + 3)]):
            continue
        os_sep, oe_sep = _orig_bounds(sep_s, sep_e)
        if sep_str == "`" and is_foreign_name_qmark_dot(norm_text, sep_s):
            clues.append(
                DetectedClueSpan(
                    kind="foreign_name_dot_qmark",
                    norm_start=sep_s,
                    norm_end=sep_e,
                    orig_start=os_sep,
                    orig_end=oe_sep,
                    raw_surface=orig_text[os_sep:oe_sep],
                    clue_payload="·",
                    target_len=1,
                )
            )
        else:
            prev_ch = norm_text[sep_s - 1]
            next_ch = norm_text[sep_e]
            clues.append(
                DetectedClueSpan(
                    kind="star_interrupted",
                    norm_start=sep_s,
                    norm_end=sep_e,
                    orig_start=os_sep,
                    orig_end=oe_sep,
                    raw_surface=orig_text[os_sep:oe_sep],
                    clue_payload=f"{prev_ch}{next_ch}",
                    target_len=0,
                )
            )

    seen_box_ranges: List[Tuple[int, int]] = []
    for rx in (BOX_OR_STAR_CENSOR_RE, GUARDED_TWO_KOU_CENSOR_RE):
        for m in rx.finditer(norm_text):
            ns, ne = m.start(), m.end()
            # Deduplicate overlapping `口口口` vs `口口`
            if any(a <= ns and ne <= b for a, b in seen_box_ranges):
                continue
            if (ne - ns) == 1 and norm_text[ns] in ("*", "＊"):
                continue
            if norm_text[ns] in ("*", "＊") and STAR_MATH_PAIR_RE.search(norm_text[max(0, ns - 3) : min(len(norm_text), ne + 3)]):
                continue
            seen_box_ranges.append((ns, ne))
            os_i, oe_i = _orig_bounds(ns, ne)
            clues.append(
                DetectedClueSpan(
                    kind="censor_box",
                    norm_start=ns,
                    norm_end=ne,
                    orig_start=os_i,
                    orig_end=oe_i,
                    raw_surface=orig_text[os_i:oe_i],
                    clue_payload=f"len={ne - ns}",
                    target_len=max(1, min(4, ne - ns)),
                )
            )

    # Check foreign_name_dot_qmark FIRST (never poisoned by interrogative clauses or halfwidth commas)
    for m in GBK_QMARK_HOLE_RE.finditer(norm_text):
        ns, ne = m.start(), m.end()
        if is_foreign_name_qmark_dot(norm_text, ns):
            os_i, oe_i = _orig_bounds(ns, ne)
            clues.append(
                DetectedClueSpan(
                    kind="foreign_name_dot_qmark",
                    norm_start=ns,
                    norm_end=ne,
                    orig_start=os_i,
                    orig_end=oe_i,
                    raw_surface=orig_text[os_i:oe_i],
                    clue_payload="·",
                    target_len=1,
                )
            )
            continue
        if not is_genuine_gbk_qmark_hole(norm_text, ns):
            continue
        os_i, oe_i = _orig_bounds(ns, ne)
        clues.append(
            DetectedClueSpan(
                kind="gbk_qmark",
                norm_start=ns,
                norm_end=ne,
                orig_start=os_i,
                orig_end=oe_i,
                raw_surface=orig_text[os_i:oe_i],
                clue_payload="?",
                target_len=1,
            )
        )

    for ns in range(len(norm_text)):
        os_i, oe_i = starts[ns], ends[ns]
        raw_c = orig_text[os_i:oe_i]
        if raw_c in OOV_TRAD_TO_SIMP_MAP:
            clues.append(
                DetectedClueSpan(
                    kind="trad_norm",
                    norm_start=ns,
                    norm_end=ns + 1,
                    orig_start=os_i,
                    orig_end=oe_i,
                    raw_surface=raw_c,
                    clue_payload=f"{raw_c}->{OOV_TRAD_TO_SIMP_MAP[raw_c]}",
                    target_len=1,
                )
            )

    clues.sort(key=lambda c: (c.norm_start, c.norm_end))
    return clues


def apply_patch_overlay(
    original_text: str,
    patches: List[Tuple[int, int, str]],
) -> str:
    if not patches:
        return original_text
    n_orig = len(original_text)
    ordered = sorted(patches, key=lambda item: (item[0], item[1]))
    out: List[str] = []
    cursor = 0
    for s, e, repl in ordered:
        if s < 0 or e < s or e > n_orig:
            raise ValueError(f"Invalid patch span ({s}, {e}) for text length {n_orig}")
        if s < cursor:
            raise ValueError(f"Overlapping patch span ({s}, {e}) after cursor {cursor}")
        out.append(original_text[cursor:s])
        out.append(repl)
        cursor = e
    out.append(original_text[cursor:])
    return "".join(out)
