"""Phonetic-exact (ICU Mandarin Pinyin + novel corpus frequency) confusion graph,
disyllabic anti-censor injectors, window-local ENTITY_LOCK, and 100% replay-verified
character-coordinate `ops` synthesizer for NovelProofread-6L (v6.0).

Fixes over v1-v5:
1. ZERO alphabetical dictionary stitching: replaces the 81 multi-syllable stitched strings
   with `ml/prep/vocab_pinyin_freq.json` (7,479 CJK chars with Apple ICU `Han-Latin` syllable,
   tone, polyphones, and 52.8M-char novel frequencies) + vetted 2-4 char visual pairs.
   (`脓` has 0 edge to `女/牛/暖`; `颓` has 0 edge to `吞/团`; `了` has 0 edge to `钉`;
   `待` has 0 edge to `犬`; `刚` has 0 edge to `炕`; `头` has 0 edge to `卖`; `为` has 15+ real homophones).
2. Covers all ~415 Mandarin syllables in `PINYIN_SYLLABLE_CANDIDATES` + 45+ real wild disyllabic
   & monosyllabic anti-censor injections (`méiyou`, `zìjǐ`, `shìjiè`, `zhīdao`, `kěnéng`, etc.).
3. Expands `ENTITY_LOCK` with window-local dialogue-attributed / honorific character names and
   translated `·` names so secondary cast names (e.g. `商灵`) are never corrupted.
4. Tracks exact character-level mutations through all 3 corruption stages so 100% of `ops` carry
   verified final `(noisy_start, noisy_end, replacement)` AND post-typesetting `(para_idx, pos)`,
   enforced on every generated sample by `assert replay_ops_to_clean(noisy_text, ops) == clean_target`.
"""

from __future__ import annotations

from collections import Counter
import json
import math
from pathlib import Path
import random
import re
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple

from ml.prep.char_normalizer import ACTIVE_SPLIT_RADICALS, OOV_TRAD_TO_SIMP_MAP, apply_patch_overlay

VOCAB_PINYIN_FREQ_PATH = Path(__file__).resolve().parent / "vocab_pinyin_freq.json"

# ---------------------------------------------------------------------------
# 1. Pure Grammar Groups & Vetted 2-to-4-Char Visual/OCR Pairs (Zero Transitive Chains!)
# ---------------------------------------------------------------------------

GRAMMAR_FUNCTION_GROUPS: Tuple[str, ...] = (
    "的得地",
    "在再",
    "那哪",
    "做作",
    "他她它",
    "已以",
    "象像",
    "账帐",
    "坐座",
    "度渡",
    "副幅",
    "覆复",
    "辨辩辫瓣",
    "燥躁澡噪",
)

# Strictly visual-only pairs (2-4 visually confusable glyphs each; NO phonetic/semantic chain!).
PURE_VISUAL_CONFUSION_GROUPS: Tuple[str, ...] = (
    "己已巳",
    "戊戌戍戎",
    "未末",
    "土士",
    "日曰",
    "人入八",
    "刀刁力",
    "九几",
    "大太",
    "太犬",
    "王玉",
    "木本术",
    "天夫",
    "失矢",
    "午牛",
    "干千于",
    "今令",
    "氏民",
    "白百自目",
    "且具",
    "真直",
    "田由甲申",
    "买卖",
    "免兔",
    "侯候",
    "待侍",
    "即既",
    "拔拨",
    "刺剌",
    "折拆析",
    "治冶",
    "准淮",
    "洒酒",
    "茶荼",
    "崇祟",
    "赢嬴羸",
    "灸炙",
    "盲肓",
    "耍要",
    "栗粟",
    "眨贬",
    "泛乏",
    "徒徙陡",
    "博搏膊",
    "璧壁",
    "暇瑕",
    "缈渺淼",
    "廷延",
    "孤狐弧",
    "狼狠恨",
    "晴睛蜻",
    "幕墓慕暮募",
    "蓝篮槛褴",
)

# High-value 2-char / 4-char real human typo pairs: STRICTLY (clean_standard_word, wrong_typo_word)!
COMMON_WORD_TYPO_PAIRS: Tuple[Tuple[str, str], ...] = (
    ("再接再厉", "再接再励"),
    ("迫不及待", "迫不急待"),
    ("一如既往", "一如继往"),
    ("走投无路", "走头无路"),
    ("川流不息", "穿流不息"),
    ("世外桃源", "世外桃园"),
    ("谈笑风生", "谈笑风声"),
    ("金榜题名", "金榜提名"),
    ("滥竽充数", "烂竽充数"),
    ("墨守成规", "默守成规"),
    ("变本加厉", "变本加利"),
    ("明察秋毫", "明查秋毫"),
    ("不可思议", "不可思义"),
    ("兴高采烈", "兴高彩烈"),
    ("鸦雀无声", "雅雀无声"),
    ("焕然一新", "换然一新"),
    ("直截了当", "直接了当"),
    ("按部就班", "按步就班"),
    ("不胫而走", "不径而走"),
    ("相辅相成", "相辅相承"),
    ("出其不意", "出奇不意"),
    ("既往不咎", "既住不咎"),
    ("鬼鬼祟祟", "鬼鬼崇崇"),
    ("如火如荼", "如火如茶"),
    ("针砭时弊", "针贬时弊"),
    ("莫名其妙", "莫明其妙"),
    ("走火入魔", "走火入磨"),
    ("无可奈何", "无可耐何"),
    ("小心翼翼", "小心奕奕"),
    ("水泄不通", "水泻不通"),
    ("盘根错节", "盘根错结"),
    ("措手不及", "措手不急"),
    ("拭目以待", "试目以待"),
    ("一筹莫展", "一愁莫展"),
    ("不省人事", "不醒人事"),
    ("九霄云外", "九宵云外"),
    ("工于心计", "攻于心计"),
    ("供认不讳", "供认不韪"),
    ("期期艾艾", "吃吃艾艾"),
    ("目的地", "目得地"),
    ("原形毕露", "原型毕露"),
    ("世故", "事故"),
    ("寒暄", "寒喧"),
    ("松弛", "松驰"),
    ("脉搏", "脉膊"),
    ("震撼", "震憾"),
    ("凑合", "凑和"),
    ("股份", "股分"),
    ("账号", "帐号"),
    ("竟然", "竞然"),
    ("已经", "己经"),
    ("自己", "自已"),
    ("因为", "因位"),
    ("所以", "所已"),
    ("时候", "时侯"),
    ("候补", "侯补"),
    ("拔出", "拨出"),
    ("眼神", "狠神"),
    ("冷静", "令静"),
    ("威胁", "威协"),
    ("妥协", "妥胁"),
    ("抱歉", "报歉"),
    ("报销", "抱销"),
    ("寒碜", "寒掺"),
    ("既然", "即然"),
    ("即使", "既使"),
    ("应该", "因该"),
    ("好像", "好象"),
    ("实在", "是在"),
    ("居然", "居让"),
    ("反应", "反映"),
    ("厉害", "利害"),
    ("必须", "必需"),
    ("交代", "交待"),
    ("弹壳", "蛋壳"),
    ("信任", "新任"),
    ("纪律", "记录"),
    ("对峙", "对持"),
    ("聚焦", "焦距"),
    ("封喉", "封侯"),
    ("恭候", "恭侯"),
    ("流下", "留下"),
    ("过渡", "过度"),
    ("财大气粗", "太大气粗"),
    ("火眼金睛", "火眼晶晶"),
    ("一举两得", "一举两德"),
    ("一模一样", "一摸一样"),
    ("忍不住", "忍不着"),
    ("不知道", "不知到"),
    ("没想到", "没想道"),
    ("忍不住", "忍不住"),
    ("艰难", "坚难"),
    ("虚晃", "徐晃"),
    ("逞口舌之快", "呈口舌之快"),
    ("大音希声", "大音稀声"),
    ("不然", "不让"),
    ("突然", "徒然"),
    ("否则", "否者"),
    ("确实", "确是"),
    ("难道", "难到"),
    ("容易", "荣意"),
    ("明白", "民白"),
    ("继续", "继序"),
    ("准备", "准倍"),
    ("出现", "出先"),
    ("发现", "发先"),
    ("决定", "决订"),
    ("办法", "办发"),
    ("离开", "离看"),
    ("声音", "声因"),
    ("开始", "开使"),
    ("以前", "己前"),
    ("以后", "己后"),
    ("以为", "己为"),
    ("以上", "己上"),
    ("一直", "己直"),
    ("其实", "其是"),
    ("刚才", "刚财"),
    ("顿时", "钝时"),
    ("竟然", "敬然"),
    ("忽然", "呼然"),
    ("虽然", "随然"),
    ("然后", "让后"),
    ("或者", "或着"),
    ("可能", "可冷"),
    ("眼睛", "眼晴"),
    ("脸上", "脸尚"),
    ("嘴角", "嘴交"),
    ("手指", "手只"),
    ("摇头", "摇投"),
    ("点头", "点投"),
    ("转身", "转生"),
    ("抬头", "抬投"),
    ("脸色", "脸社"),
    ("皱眉", "皱没"),
    ("呼吸", "呼系"),
    ("咳嗽", "咳受"),
    ("身体", "生体"),
    ("心里", "心礼"),
    ("脚步", "交步"),
    ("力量", "力亮"),
    ("武器", "五器"),
    ("攻击", "公击"),
    ("防御", "防玉"),
    ("修炼", "修练"),
    ("境界", "境届"),
    ("气息", "气系"),
)
# Deduplicate while preserving order & removing identity/ambiguous (`委屈`/`原型`/`唯一`/`唯独` removed!)
COMMON_WORD_TYPO_PAIRS = tuple(
    dict.fromkeys((a, b) for a, b in COMMON_WORD_TYPO_PAIRS if a != b)
)

# 1-to-many Traditional/Variant -> Context-sensitive Simplified disambiguation rules (NO `惟一`/`惟独` forced rewrite!)
TRAD_SIMP_AMBIGUOUS_PAIRS: Tuple[Tuple[str, str], ...] = (
    ("乾坤", "干坤"),
    ("乾隆", "干隆"),
    ("乾元", "干元"),
    ("干净", "乾净"),
    ("干燥", "乾燥"),
    ("干脆", "乾脆"),
    ("干涸", "乾涸"),
    ("慰藉", "慰借"),
    ("狼藉", "狼借"),
    ("借口", "藉口"),
    ("凭借", "凭藉"),
    ("借助", "藉助"),
    ("宫商角徵羽", "宫商角征羽"),
    ("征收", "徵收"),
    ("出征", "出徵"),
    ("征服", "徵服"),
    ("象征", "象徵"),
    ("特征", "特徵"),
    ("一目了然", "一目瞭然"),
    ("了解", "瞭解"),
    ("明了", "明瞭"),
    ("翻天覆地", "翻天复地"),
    ("覆盖", "复盖"),
    ("覆灭", "复灭"),
    ("全军覆没", "全军复没"),
    ("重蹈覆辙", "重蹈复辙"),
    ("恢复", "恢覆"),
    ("答复", "答覆"),
    ("反复", "反覆"),
    ("黏液", "粘液"),
    ("黏稠", "粘稠"),
    ("粘贴", "黏贴"),
    ("算账", "算帐"),
    ("结账", "结帐"),
    ("蚊帐", "蚊账"),
    ("帐篷", "账篷"),
    ("雕像", "雕象"),
    ("现象", "现像"),
    ("印象", "印像"),
    ("座位", "坐位"),
    ("宝座", "宝坐"),
    ("坐落", "座落"),
    ("欢度", "欢渡"),
    ("虚度", "虚渡"),
    ("渡劫", "度劫"),
    ("渡河", "度河"),
    ("一副手套", "一幅手套"),
    ("一幅画", "一副画"),
)

# Rebalanced real-world anti-censor & pirate-anti-crawl injections:
# >=85% sensitive/editorial/split-radical/star/backtick/paren-pinyin; benign stopwords kept separate (<=15% chance)!
BENIGN_STOPWORD_CENSOR_INJECTIONS: Tuple[Tuple[str, Tuple[str, ...]], ...] = (
    ("没有", ("meiyou",)),
    ("自己", ("ziji",)),
    ("知道", ("zhidao",)),
    ("什么", ("shenme",)),
    ("怎么", ("zenme",)),
    ("因为", ("yinwei",)),
    ("所以", ("suoyi",)),
    ("可能", ("keneng",)),
    ("一样", ("yiyang",)),
    ("时候", ("shihou",)),
    ("身体", ("(身shēn)体", "shēn体", "身*体")),
    ("身后", ("(身shēn)后",)),
    ("身影", ("(身shēn)影",)),
    ("制作", ("制zuo",)),
    ("恢复", ("恢fu",)),
    ("存在", ("存zai",)),
    ("告诉", ("告su",)),
    ("计划", ("计*划", "计`划")),
    ("行动", ("行*动", "行`动")),
    ("目标", ("目*标", "目`标")),
    ("秘密", ("秘*密", "秘`密")),
    ("战斗", ("战*斗", "战`斗")),
    ("组织", ("组*织", "组`织")),
    ("国家", ("guó家", "guojia", "国*家", "国`家")),
    ("领导", ("lǐng导", "lingdao", "领*导")),
)

EDITORIAL_CENSOR_INJECTIONS: Tuple[Tuple[str, Tuple[str, ...]], ...] = (
    # Sensitive/editorial pirate anti-censor pinyin, split-radicals, star-interrupted, backtick-split, & `(汉py)` wrappers
    ("政府", ("政*府", "政`府", "zhèng府", "zheng府", "zhèngfǔ", "(政zhèng)府")),
    ("杀人", ("shā人", "sha人", "shārén", "shā • rén", "杀*人", "杀`人", "(杀shā)人")),
    ("死亡", ("sǐ亡", "si亡", "sǐwáng", "死*亡", "死`亡")),
    ("手枪", ("手木仓", "手qiāng", "手qiang", "手*枪", "手`枪")),
    ("步枪", ("步木仓", "步qiāng", "步*枪", "步`枪")),
    ("开枪", ("开木仓", "开qiāng", "开*枪", "开`枪")),
    ("长枪", ("长木仓", "长qiāng", "长*枪")),
    ("爆炸", ("火暴火乍", "火暴炸", "bào炸", "bàozhà", "爆*炸", "爆`炸")),
    ("炸弹", ("火乍弓单", "炸弓单", "zhà弹", "zhàdàn", "炸*弹", "炸`弹")),
    ("子弹", ("子弓单", "子dàn", "子*弹", "子`弹")),
    ("火炮", ("火火包", "火pào", "火*炮")),
    ("警察", ("jǐng察", "jing察", "jǐngchá", "警*察")),
    ("军队", ("jūn队", "jun队", "jūnduì", "军*队")),
    ("鲜血", ("鲜xuè", "鲜xue", "鲜*血", "(鲜xiān)血", "鲜(血xuè)")),
    ("血腥", ("xuè腥", "血*腥", "血`腥")),
    ("砍杀", ("kǎn杀", "砍*杀", "砍`杀")),
    ("黑帮", ("hēi帮", "黑*帮", "黑`帮")),
    ("腐败", ("fǔ败", "fubai", "腐*败")),
    ("毒品", ("dú品", "dupin", "毒*品", "毒`品")),
    ("禁毒", ("禁dú", "禁*毒")),
    ("胸口", ("(胸xiōng)口", "胸*口", "xiōng口")),
    ("胸肌", ("xiōng肌", "xiong肌", "(胸xiōng)肌")),
    ("赤裸", ("赤luǒ", "赤*裸", "赤`裸")),
    ("赤裸裸", ("chiluoluo", "赤`裸`裸", "赤*裸*裸")),
    ("诱惑", ("yòu惑", "youhuo", "诱*惑", "诱`惑")),
    ("欲望", ("欲`望", "欲*望", "yu望", "yùwàng", "(欲yù)望")),
    ("暴力", ("bào力", "暴*力", "暴`力")),
    ("自杀", ("自shā", "自*杀", "自`杀")),
    ("操控", ("cāo控", "操*控", "操`控")),
    ("危险性", ("危险xìng", "危险*性")),
    ("抚摸", ("抚mo",)),
    ("汉奸", ("han奸", "汉*奸")),
    ("调教", ("调`教", "调*教")),
    ("呻吟", ("呻`吟", "呻*吟")),
    ("滚蛋", ("滚*蛋", "滚`蛋")),
    ("混蛋", ("混*蛋", "混`蛋")),
    ("强行", ("弓虽行", "强*行")),
    ("疯狂", ("疯*狂", "疯`狂")),
    ("血肉", ("血*肉", "血`肉")),
    ("武器", ("武*器", "武`器")),
    ("暗杀", ("暗*杀", "暗`杀", "暗shā")),
    ("刺杀", ("刺*杀", "刺`杀", "刺shā")),
    ("毒药", ("毒*药", "毒`药", "dú药")),
    ("鲜红", ("鲜*红", "(鲜xiān)红")),
)

# High-frequency polyphone dominant-reading whitelist for realistic synthetic `CHAR_TYPO`
# (prevents `了->liǎo` 92%, `大->dài` 91%, `的->dì` 84%, `着->zhuó` 83%, `会->kuài` 25%, `都->dū` 69% explosions!).
POLYPHONE_SYNTH_ALLOWLIST: Dict[str, Tuple[str, ...]] = {
    "的": ("得", "地"),  # guarded below against turning valid `X的+V` into `X地+V`
    "地": ("的", "得"),
    "得": ("的", "地"),
    "了": (),  # avoid `了->撩/瞭/僚/料` (`liǎo` noise) in random single-char synthesis
    "着": (),  # avoid `着->卓/灼/镯` (`zhuó` noise)
    "大": ("太", "打", "搭", "达"),
    "都": ("斗", "逗", "抖", "豆"),
    "还": ("孩", "海", "害", "嗨"),
    "没": ("每", "美", "妹", "眉", "煤", "梅"),
    "会": ("回", "汇", "灰", "毁", "悔", "惠", "绘", "辉"),
    "说": ("硕", "烁", "朔", "数"),
    "为": ("位", "味", "未", "卫", "委", "围", "维", "微"),
    "弹": ("淡", "但", "单", "担", "蛋", "旦"),
    "重": ("众", "种", "中", "仲", "钟"),
    "长": ("常", "场", "厂", "肠", "尝", "唱"),
    "行": ("形", "型", "刑", "醒", "兴", "星"),
    "只": ("指", "纸", "止", "旨", "知", "之", "支"),
    "看": ("砍", "坎", "堪", "刊", "康"),
    "传": ("穿", "船", "川", "喘", "串"),
    "藏": ("仓", "苍", "舱", "沧"),
    "操": (),  # avoid `操->草` slang conflict
    "草": (),
    "吗": (),  # avoid `吗<->嘛` modal conflict
    "嘛": (),
    "哪": ("那",),  # avoid `哪<->呐`
    "呐": (),
    "他": (),  # avoid ungrounded pronoun gender swap
    "她": (),
    "它": (),
    "祂": (),
    "炁": (),
    "气": ("汽", "器", "弃", "泣", "契", "起", "期", "七"),
    "唯": ("微", "危", "违", "围", "维"),
    "惟": (),
    "那": ("哪", "拿", "纳", "娜"),
}

# Disjoint domain pools & watermark pools between `train` and `val` (0.00% cross-split leakage!)
TRAIN_FAKE_DOMAINS: Tuple[Tuple[str, str], ...] = (
    # 5 alpha_only
    ("ewenxue.com", "E文学"),
    ("linshuxs.org", "林书文学"),
    ("moyunxs.cc", "墨韵小说"),
    ("cangqiongwx.net", "苍穹文轩"),
    ("qingfengxs.la", "清风书屋"),
    # 4 word+1digit
    ("duwanjuan8.cc", "读万卷"),
    ("ikxsw9.org", "爱看小说网"),
    ("siluke6.cc", "思路客"),
    ("shumeng7.net", "书盟中文"),
    # 4 word+2digits
    ("biqu88.cc", "笔趣阁"),
    ("xshu99.la", "新书屋"),
    ("kanshu77.org", "看书网"),
    ("dushu55.net", "读书吧"),
    # 3 3+digits / lead-digits
    ("miaobi520.net", "妙笔阁"),
    ("tianyu365.la", "天域小说"),
    ("95shuba.net", "九五书吧"),
)
VAL_FAKE_DOMAINS: Tuple[Tuple[str, str], ...] = (
    # 5 alpha_only
    ("wanbenwx.org", "完本神站"),
    ("qingkongxs.cc", "清空小说"),
    ("xinyuexs.net", "新悦书屋"),
    ("yunmengwx.org", "云梦书坊"),
    ("langrenxs.la", "浪人书库"),
    # 4 word+1digit
    ("iyuedu9.la", "悦读中文"),
    ("xinghai8.cc", "星海阁"),
    ("wenxuan5.org", "文轩阁"),
    ("shulou3.net", "书楼阅读"),
    # 4 word+2digits
    ("shuyun49.com", "书韵网"),
    ("zhuige62.cc", "追阁小说"),
    ("yunting28.org", "云亭书院"),
    ("lanxi37.la", "兰溪文阁"),
    # 3 3+digits / lead-digits
    ("moshu520.com", "墨书文学"),
    ("73fengye.net", "枫叶小说"),
    ("yueshu360.cc", "阅书阁"),
)

TRAIN_INLINE_WATERMARK_TEMPLATES: Tuple[str, ...] = (
    "[{dom}]",
    "({dom})",
    "【记住本站域名：{dom}】",
    "（手机阅读请访问 {dom}）",
    "@无限好文，尽在{site}",
    "<{dom}>",
    "〔{dom}〕",
    "『{site} {dom}』",
)
VAL_INLINE_WATERMARK_TEMPLATES: Tuple[str, ...] = (
    "[首发：{dom}]",
    "({site}·{dom})",
    "【最新章节：{dom}】",
    "（更多好书请上 {site} {dom}）",
    "@精彩好文，尽在{site}",
    "<{site} {dom}>",
    "〔极速更新：{dom}〕",
    "『{site}无弹窗 {dom}』",
)
INLINE_WATERMARK_TEMPLATES: Tuple[str, ...] = TRAIN_INLINE_WATERMARK_TEMPLATES


# ---------------------------------------------------------------------------
# 2. Phonetic Table Loader & Zero-Stitching Confusion Graph Builder
# ---------------------------------------------------------------------------


def _load_vocab_pinyin_freq() -> Dict[str, Dict[str, Any]]:
    if not VOCAB_PINYIN_FREQ_PATH.is_file():
        raise FileNotFoundError(
            f"Missing {VOCAB_PINYIN_FREQ_PATH}; run ml/prep/build_pinyin_and_freq_table.py first."
        )
    data = json.loads(VOCAB_PINYIN_FREQ_PATH.read_text(encoding="utf-8"))
    return data["chars"]


def _is_gb2312_simplified(ch: str) -> bool:
    try:
        ch.encode("gb2312")
        return True
    except UnicodeEncodeError:
        return False


def _fuzzy_syllable_variants(syl: str) -> List[str]:
    """Generate single-feature authentic Chinese IME fuzzy-pinyin variants (never cross-vowel!)."""
    out: List[str] = []
    # 1. Retroflex vs alveolar sibilant initials: zh/z, ch/c, sh/s, n/l, f/h
    for a, b in (("zh", "z"), ("ch", "c"), ("sh", "s"), ("n", "l"), ("f", "h")):
        if syl.startswith(a):
            out.append(b + syl[len(a) :])
        elif syl.startswith(b) and not syl.startswith(a):
            out.append(a + syl[len(b) :])
    # 2. Front vs back nasal finals: in/ing, en/eng, ian/iang, uan/uang, an/ang
    for a, b in (("ing", "in"), ("eng", "en"), ("iang", "ian"), ("uang", "uan")):
        if syl.endswith(a):
            out.append(syl[: -len(a)] + b)
            break
        elif syl.endswith(b):
            out.append(syl[: -len(b)] + a)
            break
    else:
        for a, b in (("ang", "an"),):
            if syl.endswith(a):
                out.append(syl[: -len(a)] + b)
            elif syl.endswith(b):
                out.append(syl[: -len(b)] + a)
    return list(dict.fromkeys(out))


def build_pinyin_syllable_candidates(
    vocab_chars: Optional[Set[str]] = None,
    max_per_key: int = 64,
) -> Dict[str, str]:
    """Build complete syllable -> frequency-ranked CJK candidate strings for ALL ~415 Mandarin syllables
    (both tone-specific `wei4` and toneless `wei`, including `lue->lve`/`nue->nve`) from `vocab_pinyin_freq.json`.
    """
    table = _load_vocab_pinyin_freq()
    by_tone_syl: Dict[str, List[Tuple[int, str]]] = {}
    by_base_syl: Dict[str, List[Tuple[int, str]]] = {}

    for ch, info in table.items():
        if vocab_chars is not None and ch not in vocab_chars:
            continue
        freq = int(info.get("freq", 0))
        seen_base: Set[str] = set()
        for syl, tone in info.get("readings", ()):
            if tone in (1, 2, 3, 4):
                by_tone_syl.setdefault(f"{syl}{tone}", []).append((freq, ch))
            if syl not in seen_base:
                seen_base.add(syl)
                by_base_syl.setdefault(syl, []).append((freq, ch))

    # Alias `lue -> lve` and `nue -> nve` so wild/tone-free `lue`/`nue` never return 0 candidates!
    for alias_k, src_k in (("lue", "lve"), ("nue", "nve")):
        if src_k in by_base_syl and alias_k not in by_base_syl:
            by_base_syl[alias_k] = list(by_base_syl[src_k])
        for t in (1, 2, 3, 4):
            if f"{src_k}{t}" in by_tone_syl and f"{alias_k}{t}" not in by_tone_syl:
                by_tone_syl[f"{alias_k}{t}"] = list(by_tone_syl[f"{src_k}{t}"])

    JP_PY_CAND_BAN = frozenset("仏峠")
    out: Dict[str, str] = {}
    for k, arr in {**by_base_syl, **by_tone_syl}.items():
        arr_sorted = sorted(arr, key=lambda x: (-x[0], x[1]))
        cleaned_all = [
            ch for freq_c, ch in arr_sorted
            if ch not in JP_PY_CAND_BAN
            and ch not in OOV_TRAD_TO_SIMP_MAP
            and (freq_c > 0 or _is_gb2312_simplified(ch))
        ]
        uniq_chars = list(dict.fromkeys(ch for ch in cleaned_all if _is_gb2312_simplified(ch)))[:max_per_key]
        if not uniq_chars:
            fallback_all = [
                ch for _, ch in arr_sorted
                if ch not in JP_PY_CAND_BAN and ch not in OOV_TRAD_TO_SIMP_MAP
            ]
            uniq_chars = list(dict.fromkeys(fallback_all))[:max_per_key]
        if uniq_chars:
            out[k] = "".join(uniq_chars)
    return out


PINYIN_SYLLABLE_CANDIDATES: Dict[str, str] = (
    build_pinyin_syllable_candidates() if VOCAB_PINYIN_FREQ_PATH.is_file() else {}
)


# Guaranteed fallback homophone/near-homophone edges for the 11 rare-syllable CJK chars that used to have deg=0
ZERO_DEG_RESCUE_EDGES: Tuple[Tuple[str, Tuple[str, ...]], ...] = (
    ("能", ("嫩", "农", "冷", "棱", "宁")),
    ("给", ("该", "归", "己", "记", "系", "极")),
    ("谁", ("水", "睡", "税", "随", "虽", "垂")),
    ("抓", ("爪", "专", "扎", "刷", "眨")),
    ("俩", ("两", "连", "亮", "良", "粮")),
    ("嗯", ("恩", "摁", "唔", "嗯")),
    ("诶", ("哎", "唉", "呃", "诶")),
    ("谬", ("缪", "妙", "庙", "缪")),
    ("嗲", ("爹", "跌", "点", "垫")),
    ("耨", ("怒", "奴", "农")),
    ("仏", ("佛", "仿", "伏")),
    ("丢", ("去", "丘", "纠", "留", "流")),
    ("贼", ("则", "责", "择", "泽", "灾")),
    ("润", ("运", "韵", "顺", "纯", "准")),
    ("拽", ("转", "抓", "甩", "摔", "帅")),
    ("哟", ("哦", "呀", "呦", "约", "摇")),
    ("剖", ("破", "抛", "跑", "泡", "剥")),
)


def build_confusion_table_dict(
    vocab_chars: Optional[Set[str]] = None,
    max_candidates_per_char: int = 63,
) -> Dict[str, List[str]]:
    """Build linguistically clean, GB2312-filtered, frequency-ranked, symmetric character confusion map.

    Guarantees:
    - Zero alphabetical dictionary stitching.
    - Zero Japanese Kokuji/Shinjitai or `freq < 80` archaic glyphs flooding common heads' top-24!
    - Covers ALL 7,480 single CJK chars (rescues `能/给/谁/抓/俩/嗯/诶/谬/嗲/耨/仏`).
    - Includes `n/l`, `f/h`, `待/侍`, `即/既`, and 63-slot budget matching `max_candidates=64`.
    """
    table = _load_vocab_pinyin_freq()
    char_freq: Dict[str, int] = {ch: int(info.get("freq", 0)) for ch, info in table.items()}

    by_exact_syl_tone: Dict[Tuple[str, int], List[str]] = {}
    by_base_syl: Dict[str, List[str]] = {}
    for ch, info in table.items():
        if vocab_chars is not None and ch not in vocab_chars:
            continue
        for syl, tone in info.get("readings", ()):
            by_exact_syl_tone.setdefault((syl, int(tone)), []).append(ch)
            by_base_syl.setdefault(syl, []).append(ch)

    weighted_adj: Dict[str, Dict[str, float]] = {}

    def _add_edge(src: str, dst: str, tier_w: float, allow_non_gb2312: bool = False) -> None:
        if src == dst:
            return
        if vocab_chars is not None and (src not in vocab_chars or dst not in vocab_chars):
            return
        if not allow_non_gb2312 and not _is_gb2312_simplified(dst):
            return
        dst_freq = char_freq.get(dst, 1)
        score = tier_w * 20.0 + math.log1p(max(1, dst_freq))
        bucket = weighted_adj.setdefault(src, {})
        if score > bucket.get(dst, -1.0):
            bucket[dst] = score

    # Tier 4: Grammar groups, explicit word pairs & rescue edges for `能/给/谁/抓/俩/嗯`
    for grp in GRAMMAR_FUNCTION_GROUPS:
        for a in grp:
            for b in grp:
                _add_edge(a, b, 4.0)

    for src_r, dsts_r in ZERO_DEG_RESCUE_EDGES:
        for dst_r in dsts_r:
            if dst_r != src_r:
                _add_edge(src_r, dst_r, 3.8, allow_non_gb2312=True)
                # Only add reverse edge onto `src_r` if `src_r` is a real frequent simplified char (>= 80),
                # so rare/Shinjitai rescue glyphs (`仏`/`耨`/`嗲`) never pollute common chars' top-24!
                if char_freq.get(src_r, 0) >= 80 and _is_gb2312_simplified(src_r):
                    _add_edge(dst_r, src_r, 3.5, allow_non_gb2312=False)

    for clean_w, noisy_w in COMMON_WORD_TYPO_PAIRS + TRAD_SIMP_AMBIGUOUS_PAIRS:
        if len(clean_w) == len(noisy_w):
            for ca, cb in zip(clean_w, noisy_w):
                if ca != cb:
                    _add_edge(ca, cb, 4.0)
                    _add_edge(cb, ca, 4.0)

    # Tier 2b: Vetted 2-4 char visual/OCR confusion groups (within-group only, non-transitive!)
    for vgrp in PURE_VISUAL_CONFUSION_GROUPS:
        for a in vgrp:
            for b in vgrp:
                if char_freq.get(b, 0) >= 80:
                    _add_edge(a, b, 2.3)

    # Tier 3, Tier 2a, Tier 1: Syllable-exact & single-feature fuzzy pinyin
    for ch, info in table.items():
        if vocab_chars is not None and ch not in vocab_chars:
            continue
        for syl, tone in info.get("readings", ()):
            tone_i = int(tone)
            # Tier 3: Exact syllable + exact tone (`freq >= 80`, GB2312 only)
            for cand in by_exact_syl_tone.get((syl, tone_i), ()):
                if char_freq.get(cand, 0) >= 80:
                    _add_edge(ch, cand, 3.0)
            # Tier 2a: Exact syllable, any tone (`freq >= 180`, GB2312 only)
            for cand in by_base_syl.get(syl, ()):
                if char_freq.get(cand, 0) >= 180:
                    _add_edge(ch, cand, 2.0)
            # Tier 1: Single-feature fuzzy pinyin (`zh/z`, `ch/c`, `sh/s`, `n/l`, `f/h`, `in/ing`, `en/eng`, `an/ang`)
            if char_freq.get(ch, 0) >= 100:
                for fz_syl in _fuzzy_syllable_variants(syl):
                    min_fz = 1000 if fz_syl[:1] in ("f", "h") and syl[:1] in ("f", "h") and fz_syl[:1] != syl[:1] else 600
                    for cand in by_exact_syl_tone.get((fz_syl, tone_i), ()):
                        if char_freq.get(cand, 0) >= min_fz:
                            _add_edge(ch, cand, 1.0)

    from ml.model.proofread_tokenizer import symmetrize_char_confusion_map

    out: Dict[str, List[str]] = {}
    for ch in sorted(weighted_adj.keys()):
        ranked = sorted(weighted_adj[ch].items(), key=lambda kv: (-kv[1], kv[0]))[:max_candidates_per_char]
        if ranked:
            out[ch] = [k for k, _ in ranked]
    return symmetrize_char_confusion_map(out, max_candidates=max_candidates_per_char, min_rev_freq=80)


# ---------------------------------------------------------------------------
# 3. Hard-Negative Special Block Detectors & Window-Local ENTITY_LOCK
# ---------------------------------------------------------------------------

_BRACKET_PAIRS_9: Tuple[Tuple[str, str], ...] = (
    ("“", "”"),
    ("‘", "’"),
    ("「", "」"),
    ("『", "』"),
    ("【", "】"),
    ("（", "）"),
    ("《", "》"),
    ("[", "]"),
    ("{", "}"),
)
_BRACKET_PAIRS_SINGLE_DEPTH = frozenset({"“", "‘"})


_BRACKET_PAIRS_ALL: Tuple[Tuple[str, str], ...] = _BRACKET_PAIRS_9 + (
    ("(", ")"),
    ("〖", "〗"),
    ("〔", "〕"),
    ("〈", "〉"),
    ("［", "］"),
    ("｛", "｝"),
)
_BRACKET_OPEN_TO_CLOSE: Dict[str, str] = dict(_BRACKET_PAIRS_ALL)
_BRACKET_CLOSE_TO_OPEN: Dict[str, str] = {cl: op for op, cl in _BRACKET_PAIRS_ALL}


def are_all_brackets_well_nested(text: str) -> bool:
    """Verify strict count equality AND cross-pair stack validity across all 10 primary + 5 extra bracket/quote pairs (never bypassing ASCII `()` on emoticons!)."""
    if not text:
        return True
    stack: List[str] = []
    open_quotes: Set[str] = set()
    for ch in text:
        if ch in _BRACKET_OPEN_TO_CLOSE:
            if ch in _BRACKET_PAIRS_SINGLE_DEPTH:
                if ch in open_quotes:
                    return False
                open_quotes.add(ch)
            stack.append(ch)
        elif ch in _BRACKET_CLOSE_TO_OPEN:
            expected_op = _BRACKET_CLOSE_TO_OPEN[ch]
            if not stack or stack[-1] != expected_op:
                return False
            stack.pop()
            if expected_op in _BRACKET_PAIRS_SINGLE_DEPTH:
                open_quotes.discard(expected_op)
    return not stack


SYS_PANEL_LINE_RE = re.compile(
    r"(?:^[\s【\[\(（]*(?:(?:宿主|姓名|曾用名|性别|民族|出生时间|年龄|身高|体重|所属门派|门派|阵营|身份|介绍|备注|简介|说明|效果|评价|时间|地点|目标|条件|进度|消耗|冷却|品质|品阶|理智|体力|耐力|幸运|魅力|悟性|根骨|灵根|修为|积分|金币|声望|好感度|境界|等级|功法|武技|技能|体质|血脉|寿元|经验值?|属性|四维属性|面板|职业|称号|生命值|法力值|力量|敏捷|智力|精神|防御|攻击力?|战力|天赋|任务|主线任务|任务提示\d*|新增玩法\d*|全新玩法|奖励|背包|商城|当前状态|状态|选择|原料|提炼消耗|提示|警告|消息提示|目前宿主主子)\s*[:：\]】\)）]|系统(?:提示|公告|警告|通知)\s*[:：！!\]】]|系统\s*(?:[:：](?!\s*[“「『])|[\]】]))|"
    r"^宿主姓名\s*[:：]|"
    r"^【(?:成功击杀|获得|解锁|恭喜|宿主|叮|警告|系统|技能|装备|任务|脱出副本|通关|直播间结算|能力限定|悬赏金额|犯罪事件|特性[一二三四五六七八九十\d]*|检测到|神通)|"
    r"^[\s【\[\(（]*叮[！!，,](?!.*(?:微信|手机|短信|门铃|电梯|闹钟|提示音))[^\n]{0,16}(?:宿主|系统|恭喜|任务|奖励|解锁|获得|激活|绑定|升级|警告|提示|成功|完成)|"
    r"^\s*(?:(?:HP|MP|EXP|ATK|DEF)\s*[:：=]\s*\d+|(?:LV|Lv)\.?\s*\d+(?:\s*$|\s*[（\(【\[]|\s+[\u4e00-\u9fff]{1,6}\s*$))|"
    r"^[\s【\[]*[\u4e00-\u9fff]{2,6}\s*[:：]\s*\d+\s*(?:/\s*\d+|\+|%|级|层|阶|点)[\s】\]]*$)"
)
FORUM_CHAT_LINE_RE = re.compile(
    r"(?:^\s*(?:\d{1,4}\s*[楼L]\s*[:：;；]|(?:楼主|(?i:lz)|沙发|板凳|层主|楼上|楼下|匿名网友|网友|弹幕|私聊|世界频道|评论区|热评\d*|评论\d*|群主)\s*[:：]|管理员\s*[:：](?!\s*[“「『])|［[^］]{1,12}］\s*[:：]|\[[^\]]{1,12}\]\s*[:：]|【(?:弹幕|私聊|世界频道|评论区|热评|网友|论坛|群聊)[^】]{0,12}】)|"
    r"^[\s—\-]*【(?:求助|讨论|吐槽|爆料|直播(?!间结算)|吃瓜|八卦|提问(?!——)|悬赏(?!金额)|热帖)[^】]{0,40}】|"
    r"^\s*@[\u4e00-\u9fffA-Za-z0-9_]{2,14}\s*[:：])"
)
_SYS_KEY_IN_BRACKET_RE = re.compile(
    r"^【(?:姓名|曾用名|性别|民族|出生时间|年龄|身高|体重|所属门派|门派|阵营|身份|介绍|备注|简介|说明|效果|评价|时间|地点|目标|条件|进度|消耗|冷却|品质|品阶|理智|体力|耐力|幸运|魅力|悟性|根骨|灵根|修为|积分|金币|声望|好感度|宿主|目前宿主|属性|四维属性|当前状态|状态|选择|奖励|任务|主线任务|任务提示|新增玩法|全新玩法|提示|警告|原料|提炼消耗|等级|境界|技能|功法|物品|装备|称号|玩家|脱出副本|通关|直播间结算|能力限定|悬赏金额|犯罪事件|特性[一二三四五六七八九十\d]*|检测到|神通)"
)
VERSE_OR_LETTER_RE = re.compile(
    r"^(?:[\u4e00-\u9fff]{5}[，；][\u4e00-\u9fff]{5}|[\u4e00-\u9fff]{7}[，；][\u4e00-\u9fff]{7})[。！？；]$"
)
VERSE_QUATRAIN_RE = re.compile(
    r"^(?:(?:[\u4e00-\u9fff]{5}[，；][\u4e00-\u9fff]{5}[。！？；]){2}|(?:[\u4e00-\u9fff]{7}[，；][\u4e00-\u9fff]{7}[。！？；]){2})$"
)
VERSE_INTRO_CUE_RE = re.compile(
    r"(?:诗云|诗曰|词曰|偈曰|联曰|上联|下联|吟道|念道|题诗|赋诗|赋诗一首|写道|朗声道|低吟|唱道|歌曰)[：:，,]?$"
)
NON_VERSE_PROSE_CUE_RE = re.compile(
    r"(?:[她他它你您咱的了着过把被就都也挺刚正没这那个里吗呢吧啊呀哦哈嘿]|"
    r"知道|怎么|什么|没有|基本|联系|报名|秘书|篮球|回到|进屋|开门|不再|一口气|深吸|点头|眉头|心中|"
    r"容易|拿到|线索|消息|沉默|表情|显得|警惕|微微一笑|心惊肉跳|浑身|得意|越想越|先行|便让|不语|"
    r"心想|理解|成为|不如|黄级|玄级|地级|天级|闭卷|考试|奖金|第[一二两三四五六七八九十百千]+|"
    r"炒|蒸|炖|焖|拌|烤|煎|炸|卤|煮|腊肉|豆豉|豆腐|茄子|白菜|"
    r"一[档端边面个项条步次]是|米。|厘米|公里|公斤|毫升|分钟|小时|可还行|毫无反应|闷哼|耳熟|"
    r"师[兄姐弟妹]|屁股|乳房|脚掌|头颅|脖颈|水母|舟身|足尖|轻点|"
    r"不足，但|有限，但|格斗家|亲笔|结案|地球|政客|家常便饭|不配其位|此间非彼间|杀戮百姓|不仁|不义|"
    r"一城之县|相距亦|半日功夫|心平气和|心如止水|团花扇|曹孟德|曹丞相|五行划分|属五行|修士所求|"
    r"不屑一顾|渐渐重视|深深恐惧|兵权之所在|随之以兴|随之以亡|身后是光明|身前是黑暗|平坦富贵|峭壁吊桥|"
    r"此女如|打架一时爽|看山是山|站起身来|广袖轻拂|挪不开|若是在|只是|但是|不过|因为|所以|如果|虽然|"
    r"又[\u4e00-\u9fff]，|再[\u4e00-\u9fff]，|[\u4e00-\u9fff]{2}在[\u4e00-\u9fff]{2}[，。][\u4e00-\u9fff]{2}在[\u4e00-\u9fff]{2}|[0-9]|？$)"
)
_STRICT_NON_VERSE_ADJ_RE = re.compile(
    r"(?:[她他它你您咱的了着吗呢吧啊呀哦哈嘿]|"
    r"知道|怎么|什么|没有|只是|但是|不过|因为|所以|如果|虽然|"
    r"不足，但|有限，但|亲笔|结案|地球|政客|站起身来|广袖轻拂|"
    r"师[兄姐弟妹]|屁股|乳房|第[一二两三四五六七八九十百千]+|[0-9]|？$)"
)
SPLIT_DIALOGUE_ATTRIB_RE = re.compile(
    r"[”」』][^“”「」『』\n]{1,16}(?:道|说|问|笑|叹|喝|吼|骂|叫|应|答|喃喃|低语|冷笑|沉声)[，,：:]\s*[“「『]"
)

# Window-local proper-name detector (Wave-2 expanded translit charset, compound names & stopword hardening)
LOCAL_PROPER_NAME_RE = re.compile(
    r"(?:(?<=[，。！？：“”」』\n])|^)([\u4e00-\u9fff]{2,4})"
    r"(?=(?:说道|笑道|冷笑道|怒道|问道|喝道|叹道|摇头道|点头道|沉声道|淡淡道|轻声道|开口道|师兄|师姐|师弟|师妹|师父|师尊|公子|小姐|长老|宗主|掌门|大人|将军|殿下|陛下))"
)
TRANSLIT_NAME_CHAR_CLASS = (
    "阿埃艾爱安奥巴白班邦拜保鲍贝本比毕彼波博布蔡查理察茨达戴丹德迪蒂丁东多道登尔恩法凡菲芬丰弗芙夫福盖甘高戈格根古哈海汉豪赫亨胡霍"
    "吉基加嘉贾简杰金卡凯坎康科柯克肯夸库奎拉莱兰朗劳勒雷里丽莉利林琳卢鲁路露罗洛伦玛马迈麦曼梅米莫摩默穆姆娜纳南尼妮诺欧帕派潘佩彭皮珀普"
    "奇齐丘乔琴琼瑞萨赛桑瑟森莎山尚申什史斯司丝苏索塔泰坦汤唐特提汀托瓦娃威维温文沃乌西希席夏肖谢辛休逊亚伊依耶因英尤约詹珍泽朱卓兹佐贡明厄施魏拔茱朵"
    "思伽努迭华塞强萝考莲舍烈冯歌内圣杜沙珊费邓雅韦顿"
    "士敦图涅纽馥锡滕津切热汗农季奈斐培柏玻勃哥让蕾罕"
)
TRANSLATED_DOT_NAME_RE = re.compile(
    rf"[{TRANSLIT_NAME_CHAR_CLASS}]{{1,10}}(?:·[{TRANSLIT_NAME_CHAR_CLASS}]{{1,10}})+"
)
COMMON_COMPOUND_SURNAMES: Tuple[str, ...] = (
    "欧阳", "司马", "上官", "诸葛", "皇甫", "东方", "南宫", "慕容", "独孤", "宇文",
    "长孙", "轩辕", "令狐", "端木", "公孙", "尉迟", "百里", "呼延", "司徒", "司空",
    "夏侯", "钟离", "闻人", "太史", "申屠",
)
COMMON_SINGLE_SURNAMES = frozenset(
    "赵钱孙李周吴郑王冯陈褚卫蒋沈韩杨朱秦尤许何吕施张孔曹严华金魏陶姜戚谢邹喻柏水窦章云苏潘葛奚范彭郎"
    "鲁韦昌马苗凤花方俞任袁柳酆鲍史唐费廉岑薛雷贺倪汤滕殷罗毕郝邬安常乐于时傅皮卞齐康伍余元卜顾孟平黄"
    "和穆萧尹姚邵湛汪祁毛禹狄米贝明臧计伏成戴谈宋茅庞熊纪舒屈项祝董梁杜阮蓝闵席季麻强贾路娄危江童颜郭"
    "梅盛林刁钟徐邱骆高夏蔡田樊胡凌霍虞万支柯昝管卢莫经房裘缪干解应宗丁宣贲邓郁单杭洪包诸左石崔吉钮龚"
    "程嵇邢滑裴陆荣翁荀羊於惠甄曲家封芮羿储靳汲邴糜松井段富巫乌焦巴弓牧隗山谷车侯宓蓬全郗班仰秋仲伊宫"
    "宁仇栾暴甘钭厉戎祖武符刘景詹束龙叶幸司韶郜黎蓟薄印宿白怀蒲邰从鄂索咸籍赖卓蔺屠蒙池乔阴郁胥能苍双"
    "闻莘党翟谭贡劳逄姬申扶堵冉宰郦雍郤璩桑桂濮牛寿通边扈燕冀郏浦尚农温别庄晏柴瞿阎充慕连茹习宦艾鱼容"
    "向古易慎戈廖庾终暨居衡步都耿满弘匡国文寇广禄阙东欧殳沃利蔚越夔隆师巩厍聂晁勾敖融冷訾辛阚那简饶空"
    "曾毋沙乜养鞠须丰巢关蒯相查后荆红游竺权逯盖益桓公楚商墨君夜洛风秦"
)
LOCAL_NAME_STOPWORDS = frozenset({
    "自己", "他们", "她们", "我们", "你们", "大家", "众人", "有人", "一人", "两人", "三人", "那人", "这人",
    "老者", "少年", "少女", "青年", "女子", "男子", "男人", "女人", "汉子", "妇人", "老人", "小孩", "先生",
    "随后", "然后", "忽然", "突然", "只是", "可是", "不过", "此时", "这时", "顿时", "连忙", "急忙", "微微",
    "抬头", "低头", "转身", "起身", "摇头", "点头", "开口", "轻声", "冷声", "沉声", "大声", "低声", "接着",
    "军少", "大少", "二少", "三少", "少爷", "老爷", "夫人", "小姐", "公子", "世子", "太子", "皇子", "王爷",
    "陛下", "殿下", "将军", "大人", "长老", "宗主", "掌门", "师兄", "师姐", "师弟", "师妹", "师父", "师尊",
    "县令", "知府", "知县", "掌柜", "老板", "小二", "护卫", "侍女", "丫鬟", "太监", "和尚", "道士", "老道",
    "一边", "不由", "缓缓", "继续", "这位", "那位", "诸位", "各位", "列位", "在座", "随即", "厉声", "哈哈", "冷冷",
    "不禁", "淡淡", "默默", "静静", "轻轻", "慢慢", "渐渐", "果然", "居然", "竟然", "显然", "当然", "自然",
    "虽然", "既然", "纵然", "赶紧", "立刻", "马上", "直接", "干脆", "索性", "终于", "总算", "到底", "究竟",
    "难道", "莫非", "忍不住", "便开口",
    # Wave-1 & Wave-2 audited false-lock common words / adverbs / truncated idioms / slang
    "怀疑", "好意思", "关心", "打开", "关上", "于是", "公主", "方才", "闻言", "冷静", "冷漠", "居高临", "似笑非",
    "心中暗", "国队长", "明大人", "张照片", "张脸", "戴绿帽", "胡说八", "窗关", "卧槽", "尼玛", "特么", "他娘的",
    "破防", "老六", "边走边", "急声", "会儿", "余人", "家主", "谷主", "宫主", "山主", "明白", "比赛", "成绩",
    "古董", "僧人", "女孩", "水中", "异种", "弟兄", "阴影", "印证", "冷厉", "无妨", "贼哈哈哈", "强者", "向前",
    "后头", "余光", "淡然", "补充", "左边", "松开", "平淡", "冷哼", "嘀咕", "干活", "上面", "口袋", "宿舍",
    "舒服", "容易", "淘汰", "苍白", "快速", "周边", "温声", "没好气", "哎呀", "管家", "干掉", "车骑", "连声",
    "左相", "宰相", "高声", "齐声", "元首", "富家", "牧师", "郑重地", "关切地", "终于是", "于是他", "于是反",
    "贺喜", "全赖", "平静", "方丈", "梅花", "黄山", "松果", "大神", "虫族", "宗宗主", "开玩", "于原书", "动之王",
    "偏头", "叹口气", "车内", "方发来", "方脸", "方手", "方真", "宫里", "红牌姑娘", "哈哈哈", "哈哈哈哈",
    # v6.5 audited false-lock verbs, adverbs, nouns, fragments & truncated names
    "主动", "眼底", "相当于", "全收敛", "令抬", "推开", "推开门", "卧室门", "推开房门", "还专门", "是专门",
    "整座城", "他出门", "她出门", "有关部门", "其他城", "卧房的门", "根据门", "整个巨门", "还有城", "七座城",
    "他们的境", "至今境", "眼下城", "维护城", "顾琳在城", "张洋双", "时间宝", "空军基", "纪录片", "车厢门",
    "空间宝", "高级玩", "游戏主", "任何搜", "索引擎", "时间吗", "经决定", "应该能", "成他们", "洛成两",
    # v6.6 audited false-lock stopwords, titles, generic places & ASCII acronyms
    "相当", "使劲儿", "仙君", "宫女", "娘子", "小哥", "兄长大人", "仿生人", "游乐园", "游戏公司",
    "辣鸡武学院", "车门", "关门", "城门", "家门", "庄门", "之境", "危境", "王境", "单身狗",
    "CP", "Cp", "IP", "QAQ", "PPT", "Hey", "Sir", "TM", "RMB", "FBI", "AC",
    # v6.7 audited common nouns, profanity, junk phrases & truncated wild cast tokens (Round-28 SA3/SA6/SA7)
    "污染", "因此", "知晓", "地图", "房车", "权杖", "下水", "军师", "圣僧", "美人", "蘑菇",
    "关上", "包书", "压抑", "呆呆", "淡声", "窗关", "简短", "解开",
    "Fuck", "FuckYou", "Shit", "MMP", "MD", "TMD", "Wow", "Madam", "Close", "New", "BUFF", "Buff", "BOSS-", "SS",
    "全文字", "段时间", "万美金", "平方公", "满脸堆", "相比于", "相比起", "后立刻", "全身覆",
    "许多事", "许多人", "左右两", "任务", "任务奖", "国务院", "平公司", "全宇宙", "季后赛",
    "管理层", "双胞胎", "师兄弟", "毛茸茸", "黑云压城", "奉中央镇", "既然镇", "半个仙城", "祸害村",
    "来京城", "去京城", "为曼城", "嗯嗯", "好啦", "哦哦", "哗啦", "好哦", "呼啦",
    # v6.8 audited false-lock common nouns, particles, titles & truncated wild cast tokens (Round-30)
    "污染物", "咬牙", "车上", "叹气", "白衣", "之声", "感染", "哎哟", "好嘞", "喜欢",
    "家老二", "家夫人", "个战谷", "祝家五", "破庙殿", "文物", "物品栏", "张昊先", "林林总", "来镇镇",
    "封魔瓶", "封神榜", "养老院", "幸存者", "金丹修", "支军队", "国民党", "国家队", "黄色光", "蓝星污",
    "梅竹马", "安眠药", "房间内", "暴力网", "唐僧四", "闻晓眼", "闻晓觉", "叶枫连", "苗笙几", "米多几",
    "江户川", "宫野明", "田纲吉", "路德维", "林少宫", "山东义", "王杨林", "裴老夫", "宇文化", "宇文成",
    "通丧尸", "山顶阵", "山谷内", "巫塔空", "风身法", "通火山", "霍格沃", "邓布利", "罗大陆", "封号斗",
    "公主殿", "元帅阁", "霍德帝", "齐美管", "元空间", "家学院", "古草原", "万大军", "曾头市", "雷公石",
    "夏里·辛普森本", "强弩之", "之境", "伊尔缪", "万年前", "单手剑",
    # v6.9 generic non-person nouns, roles, laughs & clipped title stems (Round-32 SA8/SA10/SA11/SA12)
    "机甲", "丧尸", "怪兽", "小女孩", "小男孩", "后续", "患者", "宝宝", "进化者", "大军",
    "一朵小花", "朵小花", "老太太", "太皇太后", "虫皇陛下", "系统", "宿主", "玩家",
    "技能", "属性", "装备", "道具", "物品", "副本", "世界", "星球", "宇宙", "联邦",
    "帝国", "王国", "王朝", "国家", "政府", "军队", "士兵", "警察", "医生", "护士",
    "老师", "学生", "教授", "院长", "校长", "局长", "队长", "队员", "团长", "皇帝",
    "皇后", "皇子", "王妃", "太后", "丞相", "刺客", "杀手", "法师", "战士", "骑士",
    "猎人", "修士", "仙人", "妖兽", "魔兽", "灵兽", "神兽", "鬼魂", "僵尸", "骷髅",
    "精灵", "兽人", "恶魔", "天使", "神明", "主角", "配角", "反派", "炮灰", "路人",
    "群众", "百姓", "民众", "村民", "市民", "贵族", "富豪", "商人", "员工", "工人",
    "农民", "土匪", "强盗", "海盗", "山贼", "流氓", "混混", "小偷", "骗子", "罪犯",
    "犯人", "奴隶", "仆人", "侍卫", "保安", "司机", "保镖", "厨师", "记者", "主播",
    "明星", "演员", "歌手", "导演", "作者", "读者", "网友", "粉丝", "队友", "对手",
    "敌人", "仇人", "朋友", "好友", "闺蜜", "兄弟", "姐妹", "父母", "父亲", "母亲",
    "爸爸", "妈妈", "爷爷", "奶奶", "叔叔", "阿姨", "哥哥", "姐姐", "弟弟", "妹妹",
    "儿子", "女儿", "丈夫", "妻子", "老公", "老婆", "男友", "女友", "男孩", "男生",
    "女生", "帅哥", "美女", "大叔", "大妈", "老头", "老太", "老大", "老二", "老三",
    "孩子", "婴儿", "儿童", "中年", "长辈", "晚辈", "前辈", "徒弟", "弟子", "师傅",
    "病人", "伤员", "死者", "亡灵", "尸体", "嘻嘻", "咯咯", "嘿嘿", "呵呵", "呜呜",
    "哇哇", "哼哼", "啧啧", "咳咳",
    # v6.10 generic nouns, adverbs, laughs & doubled suffixes (Round-33 Entity-Lock)
    "储物袋", "储物戒", "东家", "藏书阁", "参谋长", "摄政王", "通讯员", "红袍", "方式", "平民",
    "元神", "卫生间", "吸血鬼", "小胖子", "习惯", "严重", "方身", "地球人", "克隆人", "水果",
    "元力", "保护值", "红发", "王室", "聊天频", "斩铁刀", "文武", "高中", "石碑", "贝壳",
    "经历", "单纯", "乌黑", "温热", "牛奶", "权力", "广告", "白菜", "石头", "欧尼酱",
    "容貌", "宫内", "水平", "幸福", "仇恨", "利益", "白骨", "乌鸦", "乐呵呵", "哎哟祖宗",
    "区区宫殿", "区区阁", "宫宫务", "武州州城", "学院院长", "文院院长", "武院院长", "兽峰峰主",
    "幽峰峰主", "器峰峰主", "金太太", "华山派", "夜色镇", "庄府村", "石桥村", "田星府",
    "毕竟", "幸亏", "幸好", "何况", "尤其", "尤其是", "霍然", "明白人", "当即起身", "当即开口",
    "直接开口", "直接开", "当即含", "发现城", "毕竟城", "直接镇", "毕竟镇", "顿时镇", "以及公司",
    "顿时村", "难怪村", "毕竟江城", "毕竟殿", "毕竟村", "以及政府", "直接将宗律", "于机甲",
    "方机甲", "机甲老师", "嚯哈哈哈", "汪汪汪", "哇哈哈哈",
})
LOCAL_NAME_FORBIDDEN_CHARS = frozenset("的了着过把被在和与向对从到说笑看想便就都也又很挺刚正没这那哪谁怎什不无非别莫勿忍")
LOCAL_NAME_ACTION_TAILS = frozenset("摇点开转低抬起侧挥摆皱叹笑怒喝问冷沉轻淡微顿略忙老他大反询苦连急赶失")
DOT_NAME_TRAILING_WORD_BIGRAMS = frozenset({
    "希望", "希冀", "大人", "大声", "大笑", "大怒", "大惊", "大叫", "大喝", "大家", "大师", "大公", "大帝",
    "白色", "白天", "白眼", "安静", "安全", "安心", "说道", "笑道", "问道", "喝道", "叹道", "怒道", "看着",
    "看向", "心中", "心里", "已经", "突然", "虽然", "因为", "所以", "知道", "明白", "觉得", "发现", "没有",
    "可以", "如果", "就是", "不是", "只是", "还是", "可是", "但是", "而且", "或者", "以及", "这个", "那个",
    "博士", "加入", "加上", "加油", "加快", "加强", "加深", "加大", "加重", "加速", "加盟", "哈哈",
    "夫妇", "加罚", "施加", "比赛", "本赛", "根本", "基本", "因伤", "因病", "因此", "王室", "王朝", "王国",
    "先生", "小姐", "夫人", "教授", "队长", "教练", "主席", "总统", "陛下", "殿下", "公爵", "伯爵", "爵士",
    "局长", "高高", "高举", "强壮", "西雅", "肯定", "顿时", "莫属", "什么",
    "以为", "本身", "本来", "本人", "本场", "本届", "本轮", "本年", "本周", "本月", "本日",
})
_DOT_RIGHT_STOP_CHARS = frozenset("因赛加根王道说笑问看想打走来去站坐跟和与向对从到在是为有也都很更最已正忽突竟却但而并将要会能可被把让给")
_DOT_LEFT_STOP_BIGRAMS = frozenset({
    "主席", "首席", "出席", "缺席", "退席", "离席", "坐席", "酒席", "宴席",
    "知道", "明白", "比赛", "赛里", "封盖", "调查", "经理", "思考", "相比", "许诺", "比肩", "作为",
    "还是", "但是", "可是", "只是", "因为", "所以", "虽然", "如果", "就是", "不是", "或者", "以及",
    "包括", "连同", "除了", "而且", "甚至", "然后", "随后", "于是", "居然", "竟然", "果然", "其实",
})


_ADVERB_PREFIX_NAME_BAN = (
    "后来", "之前", "之后", "以前", "以后", "于是", "由于", "关于", "对于", "至于", "处于", "属于", "位于",
)


_PARTICLE_ADVERB_TAILS = frozenset("地得着了过吧呢吗啊呀哦嗯啦嘛")
_DOUBLE_SUFFIX_LOCK_RE = re.compile(r"([城门境谷殿宗阁县村府堂楼派山国])\1$")


def is_plausible_chinese_person_name(cand: str) -> bool:
    """Validate a 2-to-4 char Chinese character name candidate with surname gating & zero adverb/title leaks."""
    if not cand or len(cand) < 2 or len(cand) > 4:
        return False
    if cand in LOCAL_NAME_STOPWORDS or cand.startswith(_ADVERB_PREFIX_NAME_BAN):
        return False
    if cand[-1] in _PARTICLE_ADVERB_TAILS or cand.endswith(("出来", "起来", "下去")):
        return False
    if any(c in LOCAL_NAME_FORBIDDEN_CHARS for c in cand):
        return False
    if cand[0] == cand[1]:
        return False
    if len(cand) == 2 and cand.endswith(("少", "爷", "哥", "姐", "弟", "妹", "叔", "伯", "婶", "姨", "公", "婆", "老", "总", "长", "官", "令", "王", "皇", "帝", "主", "人")):
        return False
    if cand.startswith(COMMON_COMPOUND_SURNAMES):
        return 3 <= len(cand) <= 4
    if len(cand) in (2, 3) and cand[0] in COMMON_SINGLE_SURNAMES:
        return True
    return False


_ANY_SPEAKER_QUOTE_RE = re.compile(
    r"^[^【\[\n]{1,36}(?:声音|道|说|问|笑|叹|喝|叫|喊|评价|怨念)\s*[:：]\s*[“「『]"
)
_BARE_ELLIPSIS_DIVIDER_RE = re.compile(r"^[…\.—\-~～\s]+$")
_CHAT_BARRAGE_SYS_EXCLUDE_RE = re.compile(
    r"(?:叮|系统|宿主|奖励|任务|积分|副本|通关|结算|技能|属性|警告|能力限定|悬赏金额|犯罪事件)"
)


def classify_special_block(para: str) -> str:
    """Return 'SYS_PANEL' | 'CHAT_FORUM' | 'VERSE_KEEP' | 'CLEAN' for a single line."""
    s = para.strip()
    if not s or _BARE_ELLIPSIS_DIVIDER_RE.match(s):
        return "CLEAN"
    if _ANY_SPEAKER_QUOTE_RE.match(s):
        return "CLEAN"
    if _SYS_KEY_IN_BRACKET_RE.match(s) and ("：" in s or ":" in s or "】" in s):
        return "SYS_PANEL"
    if not s.startswith(("“", "「", "『")) and SYS_PANEL_LINE_RE.search(s):
        return "SYS_PANEL"
    if (
        FORUM_CHAT_LINE_RE.search(s)
        and not s.endswith("】。")
        and not re.search(r"(?:记住本站|作者的话|第[一二两三四五六七八九十百千万\d]+章)", s)
    ):
        return "CHAT_FORUM"
    if VERSE_QUATRAIN_RE.match(s) and not NON_VERSE_PROSE_CUE_RE.search(s):
        return "VERSE_KEEP"
    return "CLEAN"


_ADJACENT_CHAT_LINE_RE = re.compile(
    r"^(?:\d{1,4}\s*[楼L]\s*$|[^\n，。！？：“”]{1,14}\s*[:：]|\[[^\]]{1,12}\]\s*[:：]|【[^】]{2,40}】|「[^」]{2,60}」$)"
)
_ADJACENT_VERSE_RE = re.compile(r"^(?:[\u4e00-\u9fff]{3,10}[，；。！？]){1,4}$")
_ADJACENT_SYS_KV_RE = re.compile(r"^[\s【\[]*[\u4e00-\u9fffA-Za-z0-9]{1,8}\s*[:：]")
_SPEAKER_DIALOGUE_LINE_RE = re.compile(
    r"^[\u4e00-\u9fff]{1,10}(?:说道?|笑道?|问道?|冷笑道?|低声道?|沉声道?|心想|心里想|暗道|叹道|喝道|喊道|怒道|叫道)?\s*[:：]\s*[“「『]"
)
_NARRATIVE_VERB_LINE_RE = re.compile(
    r"(?:说道|笑道|问道|冷笑|叹了口气|眨了下眼|顿了顿|看了两眼|嘴巴张成|才发现|言归正传|绵长的沉默|心想|心里|点了点头|摇了摇头|皱了皱眉|转过身|回想起了)"
)
_BARE_FORUM_FLOOR_HDR_RE = re.compile(
    r"^\s*(?:\d{1,4}\s*[楼L]|楼主|LZ|沙发|板凳|层主|热评\d*|评论\d*)\s*[:：]\s*$",
    re.IGNORECASE,
)
_SYS_SANDWICH_KW_RE = re.compile(
    r"(?:效果|技能|冷却|属性|经验|等级|任务|奖励|宿主|系统|收容物|伤害|消耗|持续|被动|主动|^\d+[.、])"
)
_SYS_ADJ_SPEAKER_VERB_RE = re.compile(r"^[\u4e00-\u9fff]{1,8}(?:说道|笑道|问道|冷笑|心想|低声|沉声)\s*[:：]")


def classify_window_special_blocks(paras: Sequence[str]) -> List[str]:
    tags = [classify_special_block(p) for p in paras]
    n_p = len(paras)
    # Reclassify Weibo / 热评 / 群聊 / 帖子 blocks mistakenly triggered as SYS_PANEL
    for i in range(n_p):
        if tags[i] == "SYS_PANEL" and i > 0 and re.search(r"(?:微博|热评|群聊|帖子)", paras[i - 1]):
            tags[i] = "CHAT_FORUM"

    # v6.10: Recover contiguous >=3 short bracketed `【...】` barrage runs as CHAT_FORUM (1,009+ rows!)
    run_s = 0
    while run_s < n_p:
        ps_r = paras[run_s].strip()
        is_barrage_cand = (
            tags[run_s] == "CLEAN"
            and bool(re.match(r"^【[^】\n]{2,55}】$", ps_r))
            and not _SYS_KEY_IN_BRACKET_RE.match(ps_r)
            and not _CHAT_BARRAGE_SYS_EXCLUDE_RE.search(ps_r)
            and not re.search(r"“[^”]*”", ps_r)
        )
        if not is_barrage_cand:
            run_s += 1
            continue
        run_e = run_s + 1
        while run_e < n_p:
            ps_e = paras[run_e].strip()
            if (
                tags[run_e] == "CLEAN"
                and bool(re.match(r"^【[^】\n]{2,55}】$", ps_e))
                and not _SYS_KEY_IN_BRACKET_RE.match(ps_e)
                and not _CHAT_BARRAGE_SYS_EXCLUDE_RE.search(ps_e)
                and not re.search(r"“[^”]*”", ps_e)
            ):
                run_e += 1
            else:
                break
        if (run_e - run_s) >= 3:
            for k_r in range(run_s, run_e):
                tags[k_r] = "CHAT_FORUM"
        run_s = run_e

    cand = [
        (tags[i] == "CLEAN" and bool(VERSE_OR_LETTER_RE.match(p.strip())) and not NON_VERSE_PROSE_CUE_RE.search(p))
        for i, p in enumerate(paras)
    ]
    for i, is_v in enumerate(cand):
        if not is_v:
            continue
        prev_is_v = (i > 0 and cand[i - 1]) or (
            i > 1 and cand[i - 2] and len(paras[i - 1].strip()) <= 14 and not NON_VERSE_PROSE_CUE_RE.search(paras[i - 1])
        )
        next_is_v = (i + 1 < n_p and cand[i + 1]) or (
            i + 2 < n_p and cand[i + 2] and len(paras[i + 1].strip()) <= 14 and not NON_VERSE_PROSE_CUE_RE.search(paras[i + 1])
        )
        prev_intro = i > 0 and bool(VERSE_INTRO_CUE_RE.search(paras[i - 1].strip()))
        if prev_is_v or next_is_v or prev_intro:
            tags[i] = "VERSE_KEEP"

    # v6.10 hardened 3-pass contiguous & sandwiched propagation (zero prose/ellipsis/dialogue bleed!)
    for _pass in range(3):
        for i in range(n_p):
            if tags[i] != "CLEAN":
                continue
            ps = paras[i].strip()
            if not ps or _BARE_ELLIPSIS_DIVIDER_RE.match(ps):
                continue
            prev_t = tags[i - 1] if i > 0 else "CLEAN"
            next_t = tags[i + 1] if i + 1 < n_p else "CLEAN"
            adj = (prev_t, next_t)
            is_speaker = bool(_SPEAKER_DIALOGUE_LINE_RE.match(ps)) or bool(_ANY_SPEAKER_QUOTE_RE.match(ps))
            is_narr = bool(_NARRATIVE_VERB_LINE_RE.search(ps))
            prev_is_bare_hdr = i > 0 and prev_t == "CHAT_FORUM" and bool(_BARE_FORUM_FLOOR_HDR_RE.match(paras[i - 1].strip()))
            prev2_is_bare_hdr = (
                i > 1
                and tags[i - 2] == "CHAT_FORUM"
                and prev_t == "CHAT_FORUM"
                and bool(_BARE_FORUM_FLOOR_HDR_RE.match(paras[i - 2].strip()))
                and len(ps) <= 50
            )

            # Bind body lines (plus at most 1 short non-narrative continuation) right after bare `NL：` headers (`book_idx=1511`)
            if (prev_is_bare_hdr or prev2_is_bare_hdr) and not is_speaker and not is_narr:
                tags[i] = "CHAT_FORUM"
                continue

            # Never bleed SYS_PANEL or CHAT_FORUM onto speaker dialogue or narrative prose lines (except bracketed `【…“…”…】`!)
            is_bracketed_sys = ps.startswith("【") and ps.endswith("】") and not _CHAT_BARRAGE_SYS_EXCLUDE_RE.match(ps)
            if (is_speaker or is_narr or (ps.startswith("“") and not is_bracketed_sys)) and ("SYS_PANEL" in adj or "CHAT_FORUM" in adj):
                continue

            # Sandwiched propagation (strict structural markers only — ZERO plain prose / bare `……` auto-fill!)
            if prev_t == "SYS_PANEL" and next_t == "SYS_PANEL":
                if (
                    (_ADJACENT_SYS_KV_RE.match(ps) and ("“" not in ps or is_bracketed_sys))
                    or ps.startswith(("【", "["))
                    or ps.endswith(("】", "]"))
                    or bool(re.match(r"^\d+[.、]", ps))
                ):
                    tags[i] = "SYS_PANEL"
                    continue
            if prev_t == "CHAT_FORUM" and next_t == "CHAT_FORUM":
                if bool(_ADJACENT_CHAT_LINE_RE.match(ps)) or prev_is_bare_hdr:
                    tags[i] = "CHAT_FORUM"
                    continue
            if prev_t == "VERSE_KEEP" and next_t == "VERSE_KEEP":
                if (VERSE_OR_LETTER_RE.match(ps) or VERSE_QUATRAIN_RE.match(ps)) and not _STRICT_NON_VERSE_ADJ_RE.search(ps):
                    tags[i] = "VERSE_KEEP"
                    continue

            # Adjacent propagation (allows bracketed `【…：…“…”…】` for `SYS_PANEL`, strict metered verse for `VERSE_KEEP`!)
            if "SYS_PANEL" in adj and (not _SYS_ADJ_SPEAKER_VERB_RE.match(ps)) and (
                (ps.startswith("【") and ps.endswith("】"))
                or ("“" not in ps and (ps.startswith("【") or ps.endswith("】") or bool(re.match(r"^[\u4e00-\u9fff]{2,6}\s*[:：]", ps))))
            ):
                tags[i] = "SYS_PANEL"
            elif "CHAT_FORUM" in adj and _ADJACENT_CHAT_LINE_RE.match(ps) and not ps.startswith(("“", "『")) and not _SYS_KEY_IN_BRACKET_RE.match(ps):
                tags[i] = "CHAT_FORUM"
            elif "VERSE_KEEP" in adj and not ps.startswith(("“", "「", "『")):
                if (VERSE_OR_LETTER_RE.match(ps) or VERSE_QUATRAIN_RE.match(ps)) and not _STRICT_NON_VERSE_ADJ_RE.search(ps):
                    tags[i] = "VERSE_KEEP"
    return tags


HONORIFIC_SUFFIXES_2CHAR = (
    "师兄", "师姐", "师弟", "师妹", "师父", "师尊", "公子", "小姐", "长老", "宗主", "掌门",
    "大人", "将军", "殿下", "陛下", "少爷", "老爷", "夫人", "先生", "前辈", "道友", "真人", "仙子",
)
# General foreign `·` name span (broader than narrow translit class so `德埃尔·西蒙斯`, `路易斯·康福克·蒂芙尼` are never truncated!)
FULL_DOT_NAME_SPAN_RE = re.compile(r"[\u4e00-\u9fff]{1,10}(?:·[\u4e00-\u9fff]{1,10})+")
PLACE_ORG_REALM_RE = re.compile(
    r"(?:(?<=[在到去回从入出望过])|^|(?<=[，。：“\n]))([\u4e00-\u9fff]{2,3}(?:村|镇|县城|县|城|宗门|仙门|魔门|宗|殿|阁|谷|山脉|郡|府|书院|学院|学府|公园|大厦|酒店|医院|公司|集团))(?![下主令口长老祖])"
)
_PLACE_BAD_PREFIX_CHARS = frozenset(
    "一二两三四五六七八九十百千万几每各整全其推开关敲出进房卧巨专部维护眼下至今根据这那某大小旧新古老主副内外东西南北前后边孤空死废鬼的在是有还也了"
    "我你他她它咱赶先前往回因所如使希记觉准强让把被给从向"
    "得着过个作虽只已就都却而但又且若为免震愁引气盖来去至比叫令帮跟和与同连此当"
)
_CAST_BAD_TAIL_CHARS = frozenset(
    "的了着过地得在是从到把被给向对和与跟为手淡冷打才我你他她它上中下里外"
    "还点听道摇望只却见闻感心微呢将带再并要当随赶轻拍自虽有等发笑叹哼已吃走跑站坐看说问叫喊哭惊愣怔呆咬抓拉推抽拔挥举抬低转回进出"
    "双门境城部期们吗能直慢瞪盯用此脸拿皱急身朝立面眯嘿哈让所吧比"
)
_CAST_3CHAR_NONPERSON_TAILS = frozenset("瓶榜院队内空污法市石党尸阵原修者殿阁帝管几眼觉连光网")
_BAD_LOCK_PREFIX_RE = re.compile(
    r"^(?:此时|当时|同时|暂时|羡慕|得知?|免得|作为|虽然|只要|只有|只是|而且|已经|知道|相信|喜欢|堂堂|"
    r"个(?=[\u4e00-\u9fff]{2})|家老|家夫人|世家|甚至|竟然|居然|仿佛|似乎|简直|果然|难道|莫非|"
    r"不过|但是|可是|然而|如果|因为|所以|无论|不管|除非|既然|纵然|哪怕|即便|即使|除了|关于|对于|"
    r"至于|按照|根据|通过|经过|随着|沿着|朝着|向着|对着|为了|由于|"
    r"尽管|立刻|马上|立即|好像|应该|连忙|急忙|赶紧|赶忙|或许|也许|可能|肯定|一定|必定|"
    r"突然|忽然|刚刚|刚才|正在|曾经|一直|总是|经常|常常|根本|完全|彻底|几乎|差点|险些|"
    r"实在|确实|的确|当然|自然|显然|明显|分明|本来|原本|原来|结果|最终|终于|"
    r"毕竟|幸亏|幸好|难怪|当即|发现|以及|或者|直接|顿时|瞬间|索性|何况|尤其|霍然|区区|乐呵呵|哎哟|哗啦|呜呜|哇咔咔|"
    r"渐渐|慢慢|轻轻|悄悄|偷偷|暗暗|默默|静静|缓缓|微微|淡淡|冷冷|狠狠|紧紧|死死|深深|重重|纷纷|陆续|不断|不停|不住)"
)
_CAST_STOPWORDS_RE = re.compile(
    r"^(?:尤其是|应该是|简直是|居然是|其实|但是|不过|虽然|因为|所以|如果|可是|而且|还是|就是|都是|也是|只是|不是|真是|正是|更是|乃是|像是|好像|似乎|仿佛|突然|忽然|竟然|闻言|于是|文化|山坡|武器|怀疑|沙发|司令|安家|"
    r"越来越|全世界|经验值|华夏国|武道界|全网最|家收藏|更新速|经可以|双手撑|容易积|师改造|常怀疑|强弩之|万欧元|万点功|君爬墙|商雪脸|刘表赶|蔡大|毛利小|诸星大|贝尔摩|"
    r"费阅读|费好书|费福彩|万金币|万美元|万英镑|万美金|平方公|通讯器|冷却时|国民政|公安局|房地产|时间|毕竟|欧氏集|强尼快|能量碎|仇者大|"
    r"章[一二三四五六七八九十百千万\d]+|全文字|段时间|满脸堆|相比于|相比起|后立刻|全身覆|许多事|许多人|左右两|任务奖?|国务院|平公司|全宇宙|季后赛|管理层|双胞胎|师兄弟|毛茸茸|"
    r"^[A-Za-z0-9_\-]+$)",
    re.IGNORECASE,
)
_CAST_BAD_SUFFIX_EXACT_RE = re.compile(r"([城门境谷殿宗阁县村府堂楼派山国郡镇])\1")
_DOT_TRANSLIT_CHECK_RE = re.compile(rf"^[{TRANSLIT_NAME_CHAR_CLASS}]{{1,10}}(?:·[{TRANSLIT_NAME_CHAR_CLASS}]{{1,10}})+$")
_DOT_EXTEND_TRANSLIT_CHARS = frozenset(
    (TRANSLIT_NAME_CHAR_CLASS.replace("道", ""))
    + "泰伯修莉佛内蒙扎蒂菲娅尼克勒昂纳瓦拉特斯玛恩韦利顿布雷佐杜兰艾伦森雅伊夫甘朵鲁霍格沃邓施魏迈圣拔茱拜穆沙柯赛欧夸派珊胡比弗逊明厄耶托芙伦亚罗兹豪思伽努迭华塞强萝考莲舍烈冯歌费"
    + "士敦图涅纽馥锡滕津切热汗农季奈斐培柏玻勃哥让蕾罕"
)
_DOT_LEAD_TRIM_VERBS = frozenset("道比里盖查理加赛多想看问说向对跟和被把让给")


def _has_duplicated_dot_token(sub: str) -> bool:
    parts = sub.split("·")
    if len(parts) >= 4 and len(parts) % 2 == 0 and parts[: len(parts) // 2] == parts[len(parts) // 2 :]:
        return True
    for pt in parts:
        lp = len(pt)
        if lp >= 4 and lp % 2 == 0 and pt[: lp // 2] == pt[lp // 2 :]:
            return True
    return False


def _trim_dot_name_span(seg_txt: str, s_i: int, e_i: int) -> Tuple[int, int]:
    """Strip leading/trailing verbs/titles/duplicated tokens while preserving real endings (`本`/`士`/`敦`/`明`/`图`)."""
    n_s = len(seg_txt)
    while s_i < e_i:
        sub_l = seg_txt[s_i:e_i]
        if "·" not in sub_l:
            break
        first_seg = sub_l.split("·", 1)[0]
        if len(first_seg) >= 3 and sub_l[:2] in _DOT_LEFT_STOP_BIGRAMS:
            s_i += 2
            continue
        if len(first_seg) >= 2 and s_i >= 1 and seg_txt[s_i - 1 : s_i + 1] in _DOT_LEFT_STOP_BIGRAMS and seg_txt[s_i] in _DOT_LEAD_TRIM_VERBS:
            s_i += 1
            continue
        if len(first_seg) >= 4 and first_seg[:2] == first_seg[2:4]:
            s_i += 2
            continue
        break
    while e_i > s_i:
        sub = seg_txt[s_i:e_i]
        if "·" not in sub:
            break
        last_seg = sub.rsplit("·", 1)[-1]
        if len(last_seg) >= 3 and sub[-2:] in ("本赛", "比赛", "根本", "基本", "本身", "本来", "本人", "本场", "王室", "局长", "施加", "夫妇", "明白", "高高", "高举", "强壮", "西雅", "肯定", "顿时", "莫属", "什么", "教练", "队长", "先生", "小姐", "夫人"):
            e_i -= 2
            continue
        if len(last_seg) >= 3 and sub[-1] in ("加", "因", "道") and not last_seg.endswith("兰道"):
            e_i -= 1
            continue
        if e_i < n_s and seg_txt[e_i - 1 : e_i + 1] in DOT_NAME_TRAILING_WORD_BIGRAMS and len(last_seg) >= 3:
            e_i -= 1
            continue
        if sub.endswith("哈哈") and len(last_seg) >= 4:
            e_i -= 2
            continue
        break
    if _has_duplicated_dot_token(seg_txt[s_i:e_i]):
        return s_i, s_i
    return s_i, e_i
_SAFE_LEFT_EXTEND_SURNAMES = (
    COMMON_SINGLE_SURNAMES
    - LOCAL_NAME_FORBIDDEN_CHARS
    - frozenset("从于和空满冷别连向能强平高常明安全成真关长大晓小老红白蓝黄金石水山边左右东西南北方周易段路门家城时慕此当羡")
    - frozenset("后管解充达权单许曾都经明白真正全成同共和与为从向对把被让给将应能可要会想看说问笑道失淡连苦微冷轻急赶")
)
_LEFT_EXTEND_BAD_PREV2 = frozenset({
    "此时", "当时", "羡慕", "同时", "暂时", "有时", "平时", "随时", "即时", "小时", "那时", "这时",
    "随后", "然后", "最后", "之后", "以后", "背后", "身后", "不管", "尽管", "或许", "也许", "曾经",
    "已经", "必须", "到达", "抵达", "传达", "理解", "了解", "化解", "补充", "填充", "充当", "管理",
    "掌管", "看管", "明白", "并且", "而且", "但是", "可是", "只是", "不过", "以为", "认为", "因为",
    "所以", "虽然", "如果", "难道", "仿佛", "似乎", "几乎", "差点", "顿时", "立刻", "马上", "连忙",
    "急忙", "赶忙", "竟然", "居然", "果然", "显然", "自然", "当然", "应该", "可能", "肯定", "一定",
    "完全", "彻底", "实在", "确实", "终于", "结果", "其实", "原来", "本来", "一直", "总是", "经常",
    "慢慢", "渐渐", "轻轻", "微微", "淡淡", "冷冷", "默默", "静静", "缓缓",
})
_RIGHT_GLUE_BAD_BIGRAMS = frozenset({
    "苦笑", "淡淡", "连忙", "微微", "急忙", "冷冷", "赶忙", "轻轻", "微笑", "失笑", "轻笑", "冷笑",
    "嗤笑", "暗笑", "大笑", "怒喝", "喝道", "笑道", "说道", "问道", "叹道", "低声", "沉声", "轻声",
    "冷声", "大声", "转身", "起身", "点头", "摇头", "开口", "顿了", "顿时", "立刻", "马上", "直接",
    "瞬间", "不由", "不禁", "赶紧", "急声", "沉吟", "皱眉", "眯眼", "抬头", "低头", "扭头", "回头",
    "转头", "偏头", "摆手", "挥手", "伸手", "抬手", "拍了", "笑了", "叹了", "看了", "望了", "盯着",
    "看着", "望着", "失声", "失色", "面色", "脸色", "神色", "眼中", "眼里", "心中", "心里", "闻言", "见状",
})
_BAD_LOCK_TAIL_AFTER_PLACE = frozenset("下主令口长老祖王后太陛阁伯侯公爵妃爷奶君师尊圣神皇帝")
_PLACE_SUFFIX_CHARS = frozenset("殿阁城村县门谷宗派府帮教家领郡州")
_AT_HANDLE_RE = re.compile(r"@[A-Za-z0-9_\u4e00-\u9fff]{1,16}")
_LAUGH_ONOMATOPOEIA_CHARS = frozenset("哈嘿呵嘻咯嘎噗呜哇哼啧嗯哦啊哟唉诶咳呼哗滴咚啪")
_REFINE_SKIP_NEIGHBORS = frozenset("的了着过地得在是从到把被给向对和与跟为吗呢吧啊呀哦嗯啦嘛说笑道问看想站坐走来去这那某每各")
_REFINE_TITLE_SUFFIXES = frozenset({
    "陛下", "殿下", "大人", "先生", "小姐", "夫人", "老师", "教授", "队长", "老板",
    "医生", "博士", "将军", "长老", "宗主", "掌门", "师兄", "师姐", "师弟", "师妹",
    "领主", "郡王", "城主",
})
_REFINE_LEFT_EXTEND_SURNAMES = COMMON_SINGLE_SURNAMES | frozenset("百慕铃神莉拉易麦高明云乙")
_REFINE_LEFT_BAD_PREV = frozenset("的了着过地得在是从到把被给向对和与跟为小老大这那某每各一二两三")
_VALID_PLACE_SUFFIX_TUPLE = ("村", "镇", "城", "宗", "殿", "阁", "谷", "郡", "府", "书院", "学院")


def sanitize_core_cast(terms: Sequence[str]) -> List[str]:
    """Filter book/window entity anchors: drop titles, junk fragments, verbs, acronyms, sliding-window splits & substrings."""
    cleaned: List[str] = []
    for raw_t in (terms or ()):
        nm = str(raw_t or "").strip()
        if not nm or len(nm) < 2 or nm in LOCAL_NAME_STOPWORDS:
            continue
        if "《" in nm or "》" in nm or "【" in nm or "】" in nm or "（" in nm or "）" in nm:
            continue
        if _CAST_STOPWORDS_RE.search(nm) or _CAST_BAD_SUFFIX_EXACT_RE.search(nm) or re.search(r"([州院峰宫阁殿城])\1", nm) or nm.startswith("区区"):
            continue
        if nm[-1] in _PARTICLE_ADVERB_TAILS or nm.endswith(("出来", "起来", "下去", "氏集")):
            continue
        if len(nm) == 2 and nm[0] == nm[1] and nm[0] in _LAUGH_ONOMATOPOEIA_CHARS:
            continue
        if "·" in nm:
            # Strip stray leading narrative verb `道`/`比` attached to foreign dot-names (`道尼克·弗瑞` -> `尼克·弗瑞`)
            while len(nm.split("·")[0]) >= 3 and nm[0] in ("道", "比", "说", "问", "看", "向", "对", "跟", "和", "被", "把", "让", "给"):
                nm = nm[1:]
            if not _DOT_TRANSLIT_CHECK_RE.match(nm) or _has_duplicated_dot_token(nm):
                continue
        else:
            if nm[0] in ("此", "脸", "拿", "皱", "急", "身", "朝", "立", "面", "眯", "嘿", "哈", "让", "所", "吧", "道", "比"):
                continue
            if _BAD_LOCK_PREFIX_RE.search(nm) or any(c in "得着了过" for c in nm) or "堂堂" in nm:
                continue
            if len(nm) == 3 and (nm[-1] in _CAST_BAD_TAIL_CHARS or nm[-1] in _CAST_3CHAR_NONPERSON_TAILS):
                continue
            if any(c in LOCAL_NAME_FORBIDDEN_CHARS for c in nm) and not nm.startswith(COMMON_COMPOUND_SURNAMES):
                continue
            if len(nm) >= 3 and nm.endswith(("门", "城", "境")) and any(c in _PLACE_BAD_PREFIX_CHARS for c in nm[:-1]):
                continue
        if nm not in cleaned and nm not in LOCAL_NAME_STOPWORDS:
            cleaned.append(nm)

    # Drop 3-char sliding-window overlaps (`ABC` + `BCD`) keeping only valid compound/plausible person names
    three_non_dot = [x for x in cleaned if "·" not in x and len(x) == 3]
    drop_set: Set[str] = set()
    for a in three_non_dot:
        for b in three_non_dot:
            if a != b and a[1:] == b[:2]:
                a_ok = a.startswith(COMMON_COMPOUND_SURNAMES)
                b_ok = b.startswith(COMMON_COMPOUND_SURNAMES)
                if a_ok and not b_ok:
                    drop_set.add(b)
                elif b_ok and not a_ok:
                    drop_set.add(a)
                else:
                    drop_set.add(a)
                    drop_set.add(b)

    survivors = [x for x in cleaned if x not in drop_set]
    dot_survivors = [x for x in survivors if "·" in x]
    out: List[str] = []
    for nm in survivors:
        # Drop ANY exact substring (`len >= 2`) when a strictly longer anchor containing it exists (`明璃`->`顾明璃`)
        if any(o != nm and len(o) > len(nm) and nm in o for o in survivors):
            continue
        # Drop truncated `·` fragment (`尔·斯莱特林`) when a longer `·` name shares its `·<right>` suffix,
        # OR drop 2-part `A·C` when full middle-name `A·...·C` exists (`汤姆·里德尔` vs `汤姆·马沃罗·里德尔`)!
        if "·" in nm:
            parts_nm = nm.split("·")
            l_part, r_part = parts_nm[0], "·".join(parts_nm[1:])
            if len(l_part) <= 2 and any(
                o != nm and o.endswith("·" + r_part) and len(o.split("·", 1)[0]) > len(l_part)
                for o in dot_survivors
            ):
                continue
            if len(parts_nm) == 2 and any(
                o != nm and len(o.split("·")) >= 3 and o.split("·")[0] == parts_nm[0] and o.split("·")[-1] == parts_nm[-1]
                for o in dot_survivors
            ):
                continue
        out.append(nm)
    return out
def _extend_dot_bounds_in_text(seg_txt: str, s_i: int, e_i: int) -> Tuple[int, int]:
    """Walk left/right across translit chars AND internal `·` links, stopping cleanly at verbs/titles."""
    n_s = len(seg_txt)
    steps_l = 0
    while s_i > 0 and steps_l < 12:
        if s_i >= 2 and seg_txt[s_i - 2 : s_i] in _DOT_LEFT_STOP_BIGRAMS:
            break
        prev_c = seg_txt[s_i - 1]
        if prev_c in _DOT_EXTEND_TRANSLIT_CHARS:
            if s_i >= 2 and seg_txt[s_i - 2 : s_i] in _DOT_LEFT_STOP_BIGRAMS:
                break
            s_i -= 1
            steps_l += 1
        elif prev_c == "·" and s_i >= 2 and seg_txt[s_i - 2] in _DOT_EXTEND_TRANSLIT_CHARS:
            s_i -= 2
            steps_l += 2
        else:
            break
    steps_r = 0
    while e_i < n_s and steps_r < 12:
        cur_sub = seg_txt[s_i:e_i]
        last_seg = cur_sub.rsplit("·", 1)[-1]
        ch_r = seg_txt[e_i]
        if e_i + 1 < n_s and seg_txt[e_i : e_i + 2] in DOT_NAME_TRAILING_WORD_BIGRAMS:
            break
        if e_i >= 1 and e_i + 1 < n_s and seg_txt[e_i - 1 : e_i + 1] in DOT_NAME_TRAILING_WORD_BIGRAMS and len(last_seg) >= 2:
            break
        if ch_r in _DOT_RIGHT_STOP_CHARS and len(last_seg) >= 2:
            break
        if ch_r in _DOT_EXTEND_TRANSLIT_CHARS:
            e_i += 1
            steps_r += 1
        elif ch_r == "·" and (e_i + 1) < n_s and seg_txt[e_i + 1] in _DOT_EXTEND_TRANSLIT_CHARS and seg_txt[e_i + 1] not in "【《":
            e_i += 2
            steps_r += 2
        else:
            break
    return _trim_dot_name_span(seg_txt, s_i, e_i)


def refine_book_core_cast_maximal(
    raw_cast: Sequence[str],
    text_samples: Sequence[str],
    max_names: int = 24,
    require_attested: bool = True,
) -> List[str]:
    """Book-level maximal-boundary consensus cleaner eliminating R_TRUNC/L_TRUNC, split dot-names & unattested junk."""
    base = sanitize_core_cast(raw_cast)
    texts = [t for t in text_samples if t]
    if not texts:
        return base[:max_names]

    refined: List[str] = []
    for orig_term in base:
        if "·" in orig_term:
            ext_votes: Counter[str] = Counter()
            standalone_ok = 0
            for t in texts:
                pos = 0
                while True:
                    idx = t.find(orig_term, pos)
                    if idx < 0:
                        break
                    es, ee = _extend_dot_bounds_in_text(t, idx, idx + len(orig_term))
                    cand_ext = t[es:ee]
                    if cand_ext == orig_term:
                        standalone_ok += 1
                    elif "·" in cand_ext and 3 <= len(cand_ext) <= 22:
                        ext_votes[cand_ext] += 1
                    pos = idx + len(orig_term)
            if ext_votes:
                top_ext, top_c = ext_votes.most_common(1)[0]
                if top_c >= standalone_ok:
                    refined.append(top_ext)
                    continue
            if standalone_ok == 0 and require_attested:
                continue
            refined.append(orig_term)
            continue

        # Non-dot term: iteratively expand maximal consensus left/right boundary (up to 2 steps, cap len 4)
        term = orig_term
        keep = True
        for _step in range(2):
            occ = 0
            next_c: Counter[str] = Counter()
            prev_c: Counter[str] = Counter()
            next_hd_c: Counter[str] = Counter()
            prev_hd_c: Counter[str] = Counter()
            _hd_skip = frozenset("的了着过在是从到把给与跟吗呢吧啊呀哦嗯啦嘛这那某每各")
            for t in texts:
                pos = 0
                while True:
                    idx = t.find(term, pos)
                    if idx < 0:
                        break
                    occ += 1
                    if idx + len(term) < len(t):
                        nc = t[idx + len(term)]
                        if "\u4e00" <= nc <= "\u9fff":
                            if nc not in _REFINE_SKIP_NEIGHBORS:
                                next_c[nc] += 1
                            if nc not in _hd_skip:
                                next_hd_c[nc] += 1
                    if idx > 0:
                        pc = t[idx - 1]
                        if "\u4e00" <= pc <= "\u9fff":
                            if pc not in _REFINE_SKIP_NEIGHBORS:
                                prev_c[pc] += 1
                            if pc not in _hd_skip:
                                prev_hd_c[pc] += 1
                    pos = idx + len(term)
            if occ == 0:
                if require_attested:
                    keep = False
                break
            expanded = False
            # v6.10: High-dominance pass (`occ >= 5, dom >= 0.85`) catches `唐士→道`, `陈素→问`, `光同尘←和`, `方身←对`, `方通行←一`!
            if occ >= 5 and next_hd_c:
                top_nh, nh_cnt = next_hd_c.most_common(1)[0]
                if (nh_cnt / occ) >= 0.85:
                    cand_h = term + top_nh
                    if len(term) < 4 and cand_h not in LOCAL_NAME_STOPWORDS and not _BAD_LOCK_PREFIX_RE.search(cand_h) and (term[-1] + top_nh) not in _REFINE_TITLE_SUFFIXES and not cand_h.endswith(("太后", "太太", "陛下", "殿下")):
                        term = cand_h
                        expanded = True
                    else:
                        keep = False
                        break
            if not expanded and occ >= 5 and prev_hd_c:
                top_ph, ph_cnt = prev_hd_c.most_common(1)[0]
                if (ph_cnt / occ) >= 0.85 and top_ph not in _REFINE_LEFT_BAD_PREV:
                    cand_h = top_ph + term
                    if len(term) < 4 and cand_h not in LOCAL_NAME_STOPWORDS and not _BAD_LOCK_PREFIX_RE.search(cand_h) and (top_ph in _REFINE_LEFT_EXTEND_SURNAMES or is_plausible_chinese_person_name(cand_h)):
                        term = cand_h
                        expanded = True
                    else:
                        keep = False
                        break
            if not expanded and occ >= 3 and next_c:
                top_nc, n_cnt = next_c.most_common(1)[0]
                if (n_cnt / occ) >= 0.72 and (term[-1] + top_nc) not in _REFINE_TITLE_SUFFIXES:
                    cand = term + top_nc
                    is_clipped_title = cand.endswith(("太后", "太太", "陛下", "殿下"))
                    if len(term) < 4 and cand not in LOCAL_NAME_STOPWORDS and not is_clipped_title and not _BAD_LOCK_PREFIX_RE.search(cand):
                        term = cand
                        expanded = True
                    else:
                        keep = False
                        break
                elif (n_cnt / occ) >= 0.72 and (term[-1] + top_nc) in _REFINE_TITLE_SUFFIXES:
                    keep = False
                    break
            if not expanded and occ >= 3 and prev_c:
                top_pc, p_cnt = prev_c.most_common(1)[0]
                if (p_cnt / occ) >= 0.72 and top_pc not in _REFINE_LEFT_BAD_PREV:
                    cand = top_pc + term
                    if (
                        len(term) < 4
                        and cand not in LOCAL_NAME_STOPWORDS
                        and not _BAD_LOCK_PREFIX_RE.search(cand)
                        and (top_pc in _REFINE_LEFT_EXTEND_SURNAMES or is_plausible_chinese_person_name(cand))
                    ):
                        term = cand
                        expanded = True
                    else:
                        keep = False
                        break
            if not expanded:
                break
        if not keep:
            continue
        if len(term) == 2 and not is_plausible_chinese_person_name(term):
            if not term.endswith(_VALID_PLACE_SUFFIX_TUPLE):
                continue
        refined.append(term)
    return sanitize_core_cast(refined)[:max_names]


BOOK_TITLE_SPAN_RE = re.compile(r"《[^》\n]{1,18}》")
GENERIC_PLACE_STOPWORDS = frozenset({
    "这个城", "那个城", "一座城", "整个城", "小县城", "大县城", "在县城", "一个村", "两个村", "那个村",
    "这个村", "进入城", "离开城", "整个村", "这座城", "他们城", "我们城", "一家公司", "这家公司", "那家公司",
})


def _merge_overlapping_spans(spans: Sequence[Tuple[int, int]]) -> List[Tuple[int, int]]:
    if not spans:
        return []
    ordered = sorted(set(spans), key=lambda x: (x[0], -x[1]))
    merged: List[Tuple[int, int]] = [ordered[0]]
    for s, e in ordered[1:]:
        ps, pe = merged[-1]
        if s < pe:
            merged[-1] = (ps, max(pe, e))
        else:
            merged.append((s, e))
    return merged


def extract_window_local_entities(text: str) -> List[str]:
    """Extract secondary character names, full `·` names, recurring surname-initial names, places/realms & `《titles》`."""
    found: Set[str] = set()
    n_txt = len(text)
    for m in TRANSLATED_DOT_NAME_RE.finditer(text):
        es_d, ee_d = _trim_dot_name_span(text, m.start(), m.end())
        raw_nm = text[es_d:ee_d]
        segs = raw_nm.split("·")
        if "·" in raw_nm and len(raw_nm) >= 3 and len(segs[0]) >= 1 and len(segs[-1]) >= 2:
            found.add(raw_nm)

    for m in LOCAL_PROPER_NAME_RE.finditer(text):
        cand = m.group(1)
        if len(cand) >= 4 and cand.endswith(HONORIFIC_SUFFIXES_2CHAR):
            cand = cand[:-2]
        next_ch = text[m.end()] if m.end() < n_txt else ""
        if len(cand) == 3 and cand[-1] == "先" and next_ch in "说道笑问看走去来进出把将给":
            cand = cand[:-1]
        while len(cand) >= 3 and (
            cand[-1] == next_ch
            or (next_ch and (cand[-1] + next_ch) in _RIGHT_GLUE_BAD_BIGRAMS)
            or (cand[-1] in LOCAL_NAME_ACTION_TAILS and next_ch in "摇点开笑叹喝怒问说道忙淡微冷轻声头手")
        ):
            cand = cand[:-1]
        if len(cand) >= 3 and m.start() > 0 and (text[m.start() - 1] + cand[0]) in _LEFT_EXTEND_BAD_PREV2:
            cand = cand[1:]
        if is_plausible_chinese_person_name(cand) and not _BAD_LOCK_PREFIX_RE.search(cand):
            found.add(cand)

    # Book titles `《...》`
    for m in BOOK_TITLE_SPAN_RE.finditer(text):
        found.add(m.group(0))

    # Place / sect / realm compounds (e.g. `小池村`, `阳泉县城`, `松鹤堂`, `修身书院`)
    for m in PLACE_ORG_REALM_RE.finditer(text):
        pc = m.group(1)
        suf_len = 2 if pc.endswith(("县城", "宗门", "仙门", "魔门", "山脉", "书院", "学院", "学府", "公园", "大厦", "酒店", "医院", "公司", "集团")) else 1
        pref = pc[:-suf_len]
        if pc.endswith("府") and is_plausible_chinese_person_name(pc[:-1]) and m.end() < n_txt and text[m.end()] == "上":
            found.add(pc[:-1])
            continue
        if (
            pc not in GENERIC_PLACE_STOPWORDS
            and pc not in LOCAL_NAME_STOPWORDS
            and not _CAST_BAD_SUFFIX_EXACT_RE.search(pc)
            and not _BAD_LOCK_PREFIX_RE.search(pc)
            and not any(c in "得着了过" for c in pc)
            and "堂堂" not in pc
            and not pc.startswith(("既然", "半个", "奉", "黑云", "祸害", "来京", "去京", "为曼"))
            and pref
            and not any(c in LOCAL_NAME_FORBIDDEN_CHARS or c in _PLACE_BAD_PREFIX_CHARS for c in pref)
            and pref[-1] not in ("的", "在", "是", "有", "还", "也", "了")
        ):
            found.add(pc)

    return sorted(found)


def compute_entity_lock_spans(
    text: str,
    protected_terms: Sequence[str],
    para_roles: Optional[Sequence[str]] = None,
) -> List[Tuple[int, int]]:
    """Find merged non-overlapping character spans [start, end) matching sanitized bookCoreCast and window-local entities."""
    spans: List[Tuple[int, int]] = []
    if not text:
        return spans
    local_ents = extract_window_local_entities(text)
    clean_protected = sanitize_core_cast(protected_terms)
    clean_protected_set = set(clean_protected)
    # v6.10: Match `·`-containing dot names BEFORE non-dot terms so full `A·B` claims priority over bare first/last names!
    all_terms = sorted(
        dict.fromkeys(
            t for t in clean_protected + local_ents if t and len(t) >= 2
        ),
        key=lambda t: (0 if "·" in t else 1, -len(t)),
    )
    def _extend_span_in_segment(seg_txt: str, idx: int, t_len: int, term: str) -> Tuple[int, int]:
        s_i, e_i = idx, idx + t_len
        if "·" in term:
            es_d, ee_d = _extend_dot_bounds_in_text(seg_txt, s_i, e_i)
            return es_d, ee_d
        elif t_len == 2 and term[0] not in COMMON_SINGLE_SURNAMES and s_i > 0 and seg_txt[s_i - 1] in _SAFE_LEFT_EXTEND_SURNAMES:
            # Extend truncated 2-char given-name cast entries (`子然` -> `韩子然`), NEVER prepending onto complete 2-char surname names (`秦风`, `林旭`)!
            prev_pair = seg_txt[max(0, s_i - 2) : s_i]
            ext_nm = seg_txt[s_i - 1 : e_i]
            if (
                prev_pair not in _LEFT_EXTEND_BAD_PREV2
                and ext_nm not in LOCAL_NAME_STOPWORDS
                and not ext_nm.startswith(_ADVERB_PREFIX_NAME_BAN)
                and not _BAD_LOCK_PREFIX_RE.search(ext_nm)
                and not any(c in LOCAL_NAME_FORBIDDEN_CHARS for c in ext_nm)
            ):
                s_i -= 1
        elif term not in clean_protected_set and (e_i - s_i) >= 3:
            if seg_txt[s_i + 1 : e_i] in clean_protected_set and s_i > 0 and seg_txt[s_i - 1 : s_i + 1] in _LEFT_EXTEND_BAD_PREV2:
                s_i += 1
            if (e_i - s_i) >= 3 and seg_txt[s_i : e_i - 1] in clean_protected_set and e_i < len(seg_txt) and seg_txt[e_i - 1 : e_i + 1] in _RIGHT_GLUE_BAD_BIGRAMS:
                e_i -= 1
        return s_i, e_i

    def _is_valid_matched_span(seg_txt: str, es: int, ee: int, term: str) -> bool:
        if (ee - es) < 2:
            return False
        if term.startswith("《") and term.endswith("》"):
            return True
        # v6.10 B1: STRICT global middle-dot boundary guard on ALL emitted spans (`prev=='·'` / `next=='·'` == 0!)
        if (es > 0 and seg_txt[es - 1] == "·") or (ee < len(seg_txt) and seg_txt[ee] == "·"):
            return False
        sub = seg_txt[es:ee]
        if sub in LOCAL_NAME_STOPWORDS or _CAST_BAD_SUFFIX_EXACT_RE.search(sub):
            return False
        if "·" in sub:
            if _has_duplicated_dot_token(sub):
                return False
            if (
                len(sub.split("·")[0]) == 1
                and es > 0
                and "\u4e00" <= seg_txt[es - 1] <= "\u9fff"
                and seg_txt[es - 1] not in LOCAL_NAME_FORBIDDEN_CHARS
                and seg_txt[es - 1] not in "这那是在和与跟对向从到被把让给说笑问看"
            ):
                return False
        if _BAD_LOCK_PREFIX_RE.search(sub) or any(c in "得着了过" for c in sub) or "堂堂" in sub or sub == "林林总":
            return False
        if sub.startswith("时") and es > 0 and seg_txt[es - 1] in "此当同暂有平随即小那这":
            return False
        if sub[-1] in _PARTICLE_ADVERB_TAILS:
            return False
        if re.fullmatch(r"[A-Za-z0-9_\-]+", sub):
            return False
        # Skip `SS` matched inside `SSR`, etc.
        if ee < len(seg_txt) and sub.isascii() and seg_txt[ee].isascii() and seg_txt[ee].isalpha():
            return False
        if sub.endswith("府") and ee < len(seg_txt) and seg_txt[ee] == "上" and is_plausible_chinese_person_name(sub[:-1]):
            return False
        # Skip truncated `[殿阁城村县门谷宗派府帮教家]` immediately before `[下主令口长老祖]` (`太子殿下`, `白鹿城主`)
        if ee < len(seg_txt) and sub[-1] in _PLACE_SUFFIX_CHARS and seg_txt[ee] in _BAD_LOCK_TAIL_AFTER_PLACE:
            return False
        return True

    def _enforce_balanced_book_titles(merged_spans: List[Tuple[int, int]]) -> List[Tuple[int, int]]:
        clean_out: List[Tuple[int, int]] = []
        n_txt = len(text)
        for s_i, e_i in merged_spans:
            if (e_i - s_i) < 2:
                continue
            sub = text[s_i:e_i]
            if "《" in sub or "》" in sub:
                if sub.count("《") != sub.count("》"):
                    continue
                l_idx = sub.find("《")
                r_idx = sub.rfind("》")
                if l_idx < 0 or r_idx <= l_idx:
                    continue
                s_i, e_i = s_i + l_idx, s_i + r_idx + 1
                if (e_i - s_i) < 3:
                    continue
            elif (s_i > 0 and text[s_i - 1] == "·") or (e_i < n_txt and text[e_i] == "·"):
                continue
            clean_out.append((s_i, e_i))
        return clean_out

    if para_roles is None:
        for term in all_terms:
            pos = 0
            t_len = len(term)
            while True:
                idx = text.find(term, pos)
                if idx < 0:
                    break
                es, ee = _extend_span_in_segment(text, idx, t_len, term)
                if term.endswith("府") and ee < len(text) and text[ee] == "上" and is_plausible_chinese_person_name(text[es : ee - 1]):
                    ee -= 1
                if _is_valid_matched_span(text, es, ee, term):
                    spans.append((es, ee))
                pos = idx + t_len
        return _enforce_balanced_book_titles(_merge_overlapping_spans(spans))

    lines = text.split("\n")
    if len(para_roles) != len(lines):
        raise ValueError(f"para_roles length {len(para_roles)} != lines length {len(lines)}")
    offset = 0
    for ln, role in zip(lines, para_roles):
        if role not in ("AD_COLLAPSE", "AUTHOR_PS"):
            for term in all_terms:
                pos = 0
                t_len = len(term)
                while True:
                    idx = ln.find(term, pos)
                    if idx < 0:
                        break
                    es, ee = _extend_span_in_segment(ln, idx, t_len, term)
                    if term.endswith("府") and ee < len(ln) and ln[ee] == "上" and is_plausible_chinese_person_name(ln[es : ee - 1]):
                        ee -= 1
                    if _is_valid_matched_span(ln, es, ee, term):
                        spans.append((offset + es, offset + ee))
                    pos = idx + t_len
        offset += len(ln) + 1
    return _enforce_balanced_book_titles(_merge_overlapping_spans(spans))


def is_pos_locked(pos: int, end_pos: int, locked_spans: Sequence[Tuple[int, int]]) -> bool:
    for s, e in locked_spans:
        if pos < e and end_pos > s:
            return True
    return False


# ---------------------------------------------------------------------------
# 4. Exact Coordinate-Tracked Corruptor & Deterministic Op Replay Engine
# ---------------------------------------------------------------------------


_FULL_DOMAIN_URL_RE = re.compile(
    r"(?:https?://)?(?<![/\w\-])(?:[A-Za-z0-9\-]+\.)+(?:com\.cn|net\.cn|org\.cn|com\.tw|co\.uk|com|net|org|cc|la|cn|tw|io|me|info|xyz|top|vip|club|site|tv|so|pw|biz|co|uk|app)(?![A-Za-z0-9\-])",
    re.I,
)


def _random_obfuscated_domain(rng: random.Random, split: str = "train") -> Tuple[str, str]:
    pool = VAL_FAKE_DOMAINS if split == "val" else TRAIN_FAKE_DOMAINS
    seps = (".", "·", "•", "~", "点")
    chosen_dom, site_name = rng.choice(pool)
    sep = rng.choice(seps)
    return chosen_dom.replace(".", sep), site_name


def mutate_ad_or_ps_surface(
    raw_ad: str,
    book_title: str,
    rng: random.Random,
    split: str = "train",
    is_ps: bool = False,
) -> str:
    obf_dom, _ = _random_obfuscated_domain(rng, split=split)
    s = _FULL_DOMAIN_URL_RE.sub(obf_dom, raw_ad)
    if book_title and not is_ps:
        clean_bt = re.sub(r'[“”"\'「」『』《》]', "", book_title).replace("［", "[").replace("］", "]").strip()
        if clean_bt:
            book_slots = re.findall(r"《[^》]{1,22}》", s)
            # Only rewrite single-book templates so multi-book PS slots never turn incoherent
            if len(book_slots) == 1:
                s = re.sub(r"《[^》]{1,22}》", f"《{clean_bt}》", s, count=1)
    # Collapse doubled pirate site tokens (`看书窝看书窝` -> `看书窝`) — NEVER mutate real author PS (`一步一步`/`写着写着`)!
    if not is_ps:
        s = re.sub(r"([\u4e00-\u9fff]{2,5})\1", r"\1", s)
    if not is_ps and rng.random() < 0.35 and len(s) >= 8:
        for kw in ("最新章节", "免费阅读", "一秒记住", "首发域名", "微信", "公众号", "书友群"):
            if kw in s:
                ins = rng.choice(("·", "~", "/"))
                s = s.replace(kw, kw[:2] + ins + kw[2:], 1)
                break
    return " ".join(x.strip() for x in s.splitlines() if x.strip()).strip()


def replay_ops_to_clean(noisy_text: str, ops: Sequence[Dict[str, Any]]) -> str:
    """Deterministically apply `ops` to `noisy_text` and return the reconstructed `clean_target`.

    Every op carries verified `[noisy_start, noisy_end)` character coordinates on `noisy_text`
    and exact `replacement` text, guaranteeing 100% lossless replay.
    """
    if not ops:
        return noisy_text
    patches: List[Tuple[int, int, str]] = [
        (int(op["noisy_start"]), int(op["noisy_end"]), str(op["replacement"]))
        for op in ops
    ]
    return apply_patch_overlay(noisy_text, patches)


def _line_and_col_at(line_starts: Sequence[int], global_pos: int) -> Tuple[int, int]:
    """Convert global char index `global_pos` in `noisy_text` to `(para_idx, pos_in_line)`."""
    lo, hi = 0, len(line_starts) - 1
    while lo <= hi:
        mid = (lo + hi) // 2
        if line_starts[mid] <= global_pos:
            lo = mid + 1
        else:
            hi = mid - 1
    p_idx = max(0, hi)
    return p_idx, global_pos - line_starts[p_idx]


class _TrackedSegment:
    """A small piece of text inside a paragraph carrying optional edit metadata `(op_kind, clean_target_str)`."""

    __slots__ = ("noisy", "clean", "op_kind")

    def __init__(self, noisy: str, clean: str, op_kind: Optional[str] = None) -> None:
        self.noisy = noisy
        self.clean = clean
        self.op_kind = op_kind


def _replace_first_unlocked_in_segments(
    segs: List[_TrackedSegment],
    clean_sub: str,
    noisy_rep: str,
    op_kind: str,
    locks: Sequence[Tuple[int, int]],
) -> bool:
    """Find `clean_sub` inside an untouched (`op_kind is None`) segment outside `locks` and split it."""
    cur_off = 0
    for idx, sg in enumerate(segs):
        if sg.op_kind is None and sg.noisy == sg.clean:
            pos = sg.noisy.find(clean_sub)
            while pos >= 0:
                g_s = cur_off + pos
                g_e = g_s + len(clean_sub)
                if not is_pos_locked(g_s, g_e, locks):
                    pre = sg.noisy[:pos]
                    post = sg.noisy[pos + len(clean_sub) :]
                    new_pieces: List[_TrackedSegment] = []
                    if pre:
                        new_pieces.append(_TrackedSegment(pre, pre, None))
                    new_pieces.append(_TrackedSegment(noisy_rep, clean_sub, op_kind))
                    if post:
                        new_pieces.append(_TrackedSegment(post, post, None))
                    segs[idx : idx + 1] = new_pieces
                    return True
                pos = sg.noisy.find(clean_sub, pos + 1)
        cur_off += len(sg.noisy)
    return False


_CHAR_FREQ_MEMO: Optional[Dict[str, int]] = None


def _get_freq_memo() -> Dict[str, int]:
    global _CHAR_FREQ_MEMO
    if _CHAR_FREQ_MEMO is None:
        if VOCAB_PINYIN_FREQ_PATH.is_file():
            data = _load_vocab_pinyin_freq()
            _CHAR_FREQ_MEMO = {k: int(v.get("freq", 0)) for k, v in data.items()}
        else:
            _CHAR_FREQ_MEMO = {}
    return _CHAR_FREQ_MEMO


def _pick_realistic_typo_char(
    orig_c: str,
    confusion_map: Dict[str, List[str]],
    rng: random.Random,
    prev_ch: str = "",
    next_ch: str = "",
) -> Optional[str]:
    """Select a realistic, GB2312-common, frequency-weighted, strictly restorable IME typo."""
    raw_cands = confusion_map.get(orig_c, ())
    if not raw_cands:
        return None
    if orig_c in POLYPHONE_SYNTH_ALLOWLIST:
        allowed = POLYPHONE_SYNTH_ALLOWLIST[orig_c]
        if not allowed:
            return None
        cands = [c for c in allowed if c in raw_cands]
        # Guard reverse-grammar: never turn valid adverbial `X的+verb` into `X地` or vice-versa blindly
        if orig_c == "的" and next_ch in ("说", "道", "问", "笑", "看", "走", "跑", "坐", "站", "想", "听", "抱", "指"):
            return None
    else:
        cands = list(raw_cands[:16])

    freq_map = _get_freq_memo()
    valid: List[str] = []
    weights: List[float] = []
    for c in cands:
        if c == orig_c or not _is_gb2312_simplified(c):
            continue
        f = freq_map.get(c, 0)
        if f < 150:
            continue
        # STRICT RESTORABILITY INVARIANT: `orig_c` MUST be reachable from `c` within top-63!
        rev = confusion_map.get(c, ())
        if orig_c not in rev[:63]:
            continue
        valid.append(c)
        weights.append(max(1.0, math.log1p(f)))
    if not valid:
        return None
    return rng.choices(valid, weights=weights, k=1)[0]


def synthesize_proofread_window(
    clean_paras: Sequence[str],
    book_title: str,
    protected_entities: Sequence[str],
    confusion_map: Dict[str, List[str]],
    ad_pool: Sequence[str],
    ps_pool: Sequence[str],
    rng: random.Random,
    mode: str,
    split: str = "train",
    max_noisy_len: int = 318,
) -> Dict[str, Any]:
    """Generate one multi-task training window for NovelProofread-6L with 100% replay-verified `ops`,
    clean-first entity locks (0 lock-vs-op contradictions!), disjoint train/val ad domains & watermarks,
    length re-budgeting after ad/PS injection, and realistic corruption density.
    """
    # Flatten any embedded `\n` cleanly so para_roles NEVER desyncs
    paras = [ln.strip() for p in clean_paras for ln in str(p).splitlines() if ln.strip()]
    if not paras:
        paras = ["他深吸一口气，目光平静地望向远方的山脉。"]

    block_tags = classify_window_special_blocks(paras)
    has_special_block = any(t != "CLEAN" for t in block_tags)

    if mode == "zero_edit_clean" or (has_special_block and all(t != "CLEAN" for t in block_tags)):
        noisy_text = "\n".join(paras)
        locks = compute_entity_lock_spans(noisy_text, protected_entities, para_roles=block_tags)
        return {
            "mode": "zero_edit_clean",
            "has_special_block": has_special_block,
            "para_roles": list(block_tags),
            "noisy_text": noisy_text,
            "clean_target": noisy_text,
            "entity_lock_spans": locks,
            "ops": [],
        }

    if has_special_block and mode == "typesetting_corrupt" and rng.random() < 0.40:
        noisy_text = "\n".join(paras)
        locks = compute_entity_lock_spans(noisy_text, protected_entities, para_roles=block_tags)
        return {
            "mode": "zero_edit_clean",
            "has_special_block": True,
            "para_roles": list(block_tags),
            "noisy_text": noisy_text,
            "clean_target": noisy_text,
            "entity_lock_spans": locks,
            "ops": [],
        }

    # Re-budget base clean paragraphs FIRST when injecting AD/PS so `ad_and_ps_fold` shares the
    # EXACT same length distribution (~220-318 chars) as `zero_edit_clean` (kills the len>320 shortcut!)
    wm_templates = VAL_INLINE_WATERMARK_TEMPLATES if split == "val" else TRAIN_INLINE_WATERMARK_TEMPLATES
    pending_ad_str = ""
    pending_ps_str = ""
    if mode in ("ad_and_ps_fold", "compound_mixed"):
        if ad_pool and rng.random() < (0.65 if mode == "ad_and_ps_fold" else 0.55):
            pending_ad_str = mutate_ad_or_ps_surface(rng.choice(ad_pool), book_title, rng, split=split)
        if ps_pool and rng.random() < (0.50 if mode == "ad_and_ps_fold" else 0.35):
            cand_ps = mutate_ad_or_ps_surface(rng.choice(ps_pool), book_title, rng, split=split, is_ps=True)
            if cand_ps and len(cand_ps) <= 160:
                pending_ps_str = cand_ps
        extra_budget = (len(pending_ad_str) + (1 if pending_ad_str else 0)) + (len(pending_ps_str) + (1 if pending_ps_str else 0))
        while len(paras) > 1 and (sum(len(p) + 1 for p in paras) + extra_budget) > max_noisy_len:
            # Drop trailing/leading CLEAN paragraph before building clean_gold_target
            drop_i = -1
            for ci in range(len(paras) - 1, -1, -1):
                if block_tags[ci] == "CLEAN":
                    rem_j = "\n".join(paras[:ci] + paras[ci + 1 :])
                    if are_all_brackets_well_nested(rem_j):
                        drop_i = ci
                        break
            if drop_i < 0:
                break
            paras.pop(drop_i)
            block_tags.pop(drop_i)
        # If single remaining paragraphs + ad/PS still exceed ceiling, drop longer PS instead of switching mode
        if (sum(len(p) + 1 for p in paras) + extra_budget) > 430 and pending_ps_str:
            pending_ps_str = ""
        has_special_block = any(t != "CLEAN" for t in block_tags)

    clean_gold_target = "\n".join(paras)
    # Extract entity locks ONCE window-wide on CLEAN text BEFORE any corruption!
    window_local_ents = extract_window_local_entities(clean_gold_target)
    window_protected_entities = list(dict.fromkeys(list(protected_entities) + window_local_ents))

    # Track clean lock spans directly using segment-level locking (`lock_seg` bool!) so locks project
    # with 100% accuracy and NEVER accidentally lock a newly corrupted typo!
    clean_lock_spans = compute_entity_lock_spans(clean_gold_target, window_protected_entities, para_roles=block_tags)

    # Represent each paragraph as `(role, List[_TrackedSegment])`
    para_items: List[Tuple[str, List[_TrackedSegment]]] = [
        (role, [_TrackedSegment(p, p, None)]) for p, role in zip(paras, block_tags)
    ]

    # Step 1: Ad / Author-PS / Inline-Watermark injection
    if mode in ("ad_and_ps_fold", "compound_mixed"):
        injected = False
        clean_idxs = [i for i, (r, _) in enumerate(para_items) if r == "CLEAN"]
        if clean_idxs and rng.random() < 0.35:
            t_i = rng.choice(clean_idxs)
            obf_dom, site_name = _random_obfuscated_domain(rng, split=split)
            wm = rng.choice(wm_templates).format(dom=obf_dom, site=site_name)
            sg0 = para_items[t_i][1][0]
            if len(sg0.noisy) >= 24 and rng.random() < 0.50:
                c_pos = sg0.noisy.find("，", 6)
                ins_at = (c_pos + 1) if c_pos >= 6 else (len(sg0.noisy) // 2)
                para_items[t_i] = (
                    "CLEAN",
                    [
                        _TrackedSegment(sg0.noisy[:ins_at], sg0.clean[:ins_at], None),
                        _TrackedSegment(wm, "", "STRIP_INLINE_WATERMARK"),
                        _TrackedSegment(sg0.noisy[ins_at:], sg0.clean[ins_at:], None),
                    ],
                )
            else:
                para_items[t_i][1].append(_TrackedSegment(wm, "", "STRIP_INLINE_WATERMARK"))
            injected = True

        if pending_ad_str:
            valid_ad_ins = [
                k for k in range(len(para_items) + 1)
                if not (0 < k < len(para_items) and para_items[k - 1][0] != "CLEAN" and para_items[k][0] == para_items[k - 1][0])
            ] or [0, len(para_items)]
            ins_idx = rng.choice(valid_ad_ins)
            para_items.insert(ins_idx, ("AD_COLLAPSE", [_TrackedSegment(pending_ad_str, "", "FOLD_AD_PARA")]))
            injected = True

        if pending_ps_str:
            # Break end-of-window shortcut (25% start, 15% valid mid, 60% end) without splitting special blocks!
            valid_ps_mid = [
                k for k in range(1, len(para_items))
                if not (para_items[k - 1][0] != "CLEAN" and para_items[k][0] == para_items[k - 1][0])
            ]
            pos_r = rng.random()
            if pos_r < 0.25:
                ps_idx = 0
            elif pos_r < 0.40 and valid_ps_mid:
                ps_idx = rng.choice(valid_ps_mid)
            else:
                ps_idx = len(para_items)
            para_items.insert(ps_idx, ("AUTHOR_PS", [_TrackedSegment(pending_ps_str, "", "FOLD_AUTHOR_PS")]))
            injected = True

        if not injected and clean_idxs:
            t_i = clean_idxs[0]
            obf_dom, site_name = _random_obfuscated_domain(rng, split=split)
            wm = rng.choice(wm_templates).format(dom=obf_dom, site=site_name)
            para_items[t_i][1].append(_TrackedSegment(wm, "", "STRIP_INLINE_WATERMARK"))

    # Step 2: Realistic-density character typos, 1-to-many Trad/Simp, full/half-width punct, and wild anti-censor
    # Decouple pure-semantic `CHAR_TYPO` slice (>=40% of `typo_and_censor` windows have ZERO ASCII punct & ZERO pinyin!)
    pure_semantic_typo_window = (mode == "typo_and_censor" and rng.random() < 0.45)
    max_ops_cap = 4 if mode == "typo_and_censor" else (7 if mode == "compound_mixed" else 8)
    ops_emitted_step2 = 0

    if mode in ("typo_and_censor", "compound_mixed"):
        any_char_op = False
        clean_p_idxs = [idx for idx, (r, _) in enumerate(para_items) if r == "CLEAN"]
        rng.shuffle(clean_p_idxs)

        for p_i in clean_p_idxs:
            if ops_emitted_step2 >= max_ops_cap:
                break
            role, segs = para_items[p_i]
            cur_para_str = "".join(s.noisy for s in segs)
            at_locks = [m.span() for m in _AT_HANDLE_RE.finditer(cur_para_str)]
            locks = _merge_overlapping_spans(compute_entity_lock_spans(cur_para_str, window_protected_entities) + at_locks)

            # a) Anti-censor injection (pre-check editorial hits first so benign stopword share stays <=10%!)
            if not pure_semantic_typo_window and ops_emitted_step2 < max_ops_cap and rng.random() < 0.45:
                ed_hits = [(cw, vs) for cw, vs in EDITORIAL_CENSOR_INJECTIONS if cw in cur_para_str]
                if ed_hits:
                    censor_cands = ed_hits
                    rng.shuffle(censor_cands)
                elif rng.random() < 0.008:
                    censor_cands = [(cw, vs) for cw, vs in BENIGN_STOPWORD_CENSOR_INJECTIONS if cw in cur_para_str]
                    rng.shuffle(censor_cands)
                else:
                    censor_cands = []
                for clean_w, variants in censor_cands:
                    rep = rng.choice(variants)
                    if _replace_first_unlocked_in_segments(segs, clean_w, rep, "CENSOR_RESTORE", locks):
                        any_char_op = True
                        ops_emitted_step2 += 1
                        cur_para_str = "".join(s.noisy for s in segs)
                        at_locks = [m.span() for m in _AT_HANDLE_RE.finditer(cur_para_str)]
                        locks = _merge_overlapping_spans(compute_entity_lock_spans(cur_para_str, window_protected_entities) + at_locks)
                        break

            # b) 2-char / 4-char IME word-homophone typo or Trad/Simp disambig
            if ops_emitted_step2 < max_ops_cap and rng.random() < 0.45:
                word_cands = list(COMMON_WORD_TYPO_PAIRS + TRAD_SIMP_AMBIGUOUS_PAIRS)
                rng.shuffle(word_cands)
                for clean_w, wrong_w in word_cands[:100]:
                    if clean_w in cur_para_str and all(
                        ca == cb or ca in confusion_map.get(cb, ())[:63]
                        for ca, cb in zip(clean_w, wrong_w)
                    ):
                        if _replace_first_unlocked_in_segments(segs, clean_w, wrong_w, "WORD_DISAMBIG", locks):
                            any_char_op = True
                            ops_emitted_step2 += 1
                            cur_para_str = "".join(s.noisy for s in segs)
                            at_locks = [m.span() for m in _AT_HANDLE_RE.finditer(cur_para_str)]
                            locks = _merge_overlapping_spans(compute_entity_lock_spans(cur_para_str, window_protected_entities) + at_locks)
                            break

            # c) Single-char realistic GB2312 dominant-reading homophone typo (1 per para, respects density cap!)
            if ops_emitted_step2 < max_ops_cap and rng.random() < (0.85 if pure_semantic_typo_window else 0.55) and len(cur_para_str) >= 10:
                eligible_positions: List[Tuple[int, int, str, str, str]] = []
                g_off = 0
                for s_idx, sg in enumerate(segs):
                    if sg.op_kind is None and sg.noisy == sg.clean:
                        s_len = len(sg.noisy)
                        for c_i, ch in enumerate(sg.noisy):
                            if ch in confusion_map and not is_pos_locked(g_off + c_i, g_off + c_i + 1, locks):
                                p_c = sg.noisy[c_i - 1] if c_i > 0 else ""
                                n_c = sg.noisy[c_i + 1] if c_i + 1 < s_len else ""
                                eligible_positions.append((s_idx, c_i, ch, p_c, n_c))
                    g_off += len(sg.noisy)
                if eligible_positions:
                    rng.shuffle(eligible_positions)
                    for s_idx, c_i, orig_c, p_c, n_c in eligible_positions[:8]:
                        noisy_c = _pick_realistic_typo_char(orig_c, confusion_map, rng, prev_ch=p_c, next_ch=n_c)
                        if noisy_c is None:
                            continue
                        sg = segs[s_idx]
                        pre = sg.noisy[:c_i]
                        post = sg.noisy[c_i + 1 :]
                        pieces: List[_TrackedSegment] = []
                        if pre:
                            pieces.append(_TrackedSegment(pre, pre, None))
                        pieces.append(_TrackedSegment(noisy_c, orig_c, "CHAR_TYPO"))
                        if post:
                            pieces.append(_TrackedSegment(post, post, None))
                        segs[s_idx : s_idx + 1] = pieces
                        any_char_op = True
                        ops_emitted_step2 += 1
                        cur_para_str = "".join(s.noisy for s in segs)
                        locks = compute_entity_lock_spans(cur_para_str, window_protected_entities)
                        break

            # d) Expanded half-width punctuation (`，。？！：；` + STRICTLY atomic paired `（...）`) — skipped on pure_semantic_typo_window!
            if not pure_semantic_typo_window and ops_emitted_step2 < max_ops_cap and rng.random() < 0.30:
                punct_map = (("，", ",", 1.0), ("？", "?", 1.0), ("！", "!", 1.0), ("：", ":", 1.0), ("；", ";", 3.0), ("（", "(", 3.0))
                punct_cands = [pair for pair in punct_map if pair[0] in cur_para_str]
                if punct_cands:
                    chosen_p = rng.choices(punct_cands, weights=[x[2] for x in punct_cands], k=1)[0]
                    fw_p, hw_p = chosen_p[0], chosen_p[1]
                    paired_done = False
                    if fw_p == "（":
                        if ops_emitted_step2 + 2 <= max_ops_cap:
                            cur_off_p = 0
                            for sg_i, sg in enumerate(segs):
                                if sg.op_kind is None and sg.noisy == sg.clean:
                                    m_pr = re.search(r"（([^（）\n]{1,30})）", sg.noisy)
                                    if m_pr:
                                        lp_s, rp_s = cur_off_p + m_pr.start(), cur_off_p + m_pr.end() - 1
                                        if not is_pos_locked(lp_s, lp_s + 1, locks) and not is_pos_locked(rp_s, rp_s + 1, locks):
                                            pre_s = sg.noisy[: m_pr.start()]
                                            mid_s = m_pr.group(1)
                                            post_s = sg.noisy[m_pr.end() :]
                                            rep_segs: List[_TrackedSegment] = []
                                            if pre_s:
                                                rep_segs.append(_TrackedSegment(pre_s, pre_s, None))
                                            rep_segs.append(_TrackedSegment("(", "（", "PUNCT_NORM"))
                                            rep_segs.append(_TrackedSegment(mid_s, mid_s, None))
                                            rep_segs.append(_TrackedSegment(")", "）", "PUNCT_NORM"))
                                            if post_s:
                                                rep_segs.append(_TrackedSegment(post_s, post_s, None))
                                            segs[sg_i : sg_i + 1] = rep_segs
                                            any_char_op = True
                                            ops_emitted_step2 += 2
                                            paired_done = True
                                            break
                                cur_off_p += len(sg.noisy)
                        # NEVER emit single-sided `(`/`）` — fall back strictly to unpaired-safe punctuation!
                        if not paired_done:
                            other_cands = [pair for pair in punct_cands if pair[0] != "（"]
                            if other_cands:
                                alt_p = rng.choices(other_cands, weights=[x[2] for x in other_cands], k=1)[0]
                                if _replace_first_unlocked_in_segments(segs, alt_p[0], alt_p[1], "PUNCT_NORM", locks):
                                    any_char_op = True
                                    ops_emitted_step2 += 1
                    elif _replace_first_unlocked_in_segments(segs, fw_p, hw_p, "PUNCT_NORM", locks):
                        any_char_op = True
                        ops_emitted_step2 += 1

        # Guaranteed fallback on typo_and_censor
        if not any_char_op:
            for role, segs in para_items:
                if role != "CLEAN":
                    continue
                cur_para_str = "".join(s.noisy for s in segs)
                at_locks = [m.span() for m in _AT_HANDLE_RE.finditer(cur_para_str)]
                locks = _merge_overlapping_spans(compute_entity_lock_spans(cur_para_str, window_protected_entities) + at_locks)
                done_fb = False
                g_off = 0
                for s_idx, sg in enumerate(segs):
                    if sg.op_kind is None and sg.noisy == sg.clean:
                        for c_i, ch in enumerate(sg.noisy):
                            if ch in confusion_map and not is_pos_locked(g_off + c_i, g_off + c_i + 1, locks):
                                noisy_c = _pick_realistic_typo_char(ch, confusion_map, rng)
                                if noisy_c is None:
                                    continue
                                pre, post = sg.noisy[:c_i], sg.noisy[c_i + 1 :]
                                pieces_fb: List[_TrackedSegment] = []
                                if pre:
                                    pieces_fb.append(_TrackedSegment(pre, pre, None))
                                pieces_fb.append(_TrackedSegment(noisy_c, ch, "CHAR_TYPO"))
                                if post:
                                    pieces_fb.append(_TrackedSegment(post, post, None))
                                segs[s_idx : s_idx + 1] = pieces_fb
                                done_fb = True
                                break
                    if done_fb:
                        break
                    g_off += len(sg.noisy)
                if done_fb:
                    break
                if _replace_first_unlocked_in_segments(segs, "，", ",", "PUNCT_NORM", locks):
                    break

    # Pre-decide which paragraph boundaries collapse into brick-text:
    # RESTRICT `INSERT_NEWLINE` primarily (>=85%) to unambiguous dialogue / speaker transitions (`”|“`, `”`->narr, `。|“`)!
    # NEVER collapse arbitrarily across two plain narrative sentences (`。|汉`), eliminating the 66.9% Bayes contradiction!
    n_p = len(para_items)
    collapse_after: List[bool] = [False] * max(0, n_p - 1)
    if mode in ("typesetting_corrupt", "compound_mixed") and n_p >= 2:
        for i in range(n_p - 1):
            if para_items[i][0] != "CLEAN" or para_items[i + 1][0] != "CLEAN":
                continue
            prev_txt = "".join(s.noisy for s in para_items[i][1])
            next_txt = "".join(s.noisy for s in para_items[i + 1][1])
            is_dialogue_turn = (
                (prev_txt.endswith(("”", "」", "』")) and next_txt.startswith(("“", "「", "『")))
                or next_txt.startswith(("“", "「", "『"))
                or prev_txt.endswith(("”", "」", "』"))
            )
            prob = 0.72 if is_dialogue_turn else 0.08
            if rng.random() < prob:
                collapse_after[i] = True

    # Step 3: Typesetting reverse destruction — ZERO same-position double ops!
    if mode in ("typesetting_corrupt", "compound_mixed"):
        # a) Missing terminal period OR missing close quote (ONLY when boundary after it is NOT collapsed!)
        for i, (role, segs) in enumerate(para_items):
            if role != "CLEAN" or not segs or segs[-1].op_kind is not None:
                continue
            if i < len(collapse_after) and collapse_after[i]:
                continue  # NEVER collide with `INSERT_NEWLINE` at identical `(ns, ne)`!
            full_p = "".join(s.noisy for s in segs)
            if (
                segs[-1].noisy.endswith("。")
                and not (len(full_p) >= 3 and full_p[-3] == full_p[-2] and full_p[-2] in "城门境谷殿宗阁县村")
                and not (len(full_p) < 8 and "，" in full_p)
                and rng.random() < 0.22
            ):
                last_sg = segs[-1]
                pre = last_sg.noisy[:-1]
                pieces_p: List[_TrackedSegment] = []
                if pre:
                    pieces_p.append(_TrackedSegment(pre, pre, None))
                pieces_p.append(_TrackedSegment("", "。", "MISSING_END_PERIOD"))
                segs[-1:] = pieces_p
            elif (
                segs[-1].noisy.endswith("”")
                and not segs[-1].noisy.rstrip("”").endswith((" ", "\t", "\u3000"))
                and full_p.count("“") == 1
                and full_p.count("”") == 1
                and rng.random() < 0.16
            ):
                # Do NOT create an unclosed quote right before `\n“` (which is valid GB/T 15834 multi-para speech!)
                next_starts_quote = False
                for j in range(i + 1, n_p):
                    if para_items[j][0] not in ("AD_COLLAPSE", "AUTHOR_PS"):
                        nt = "".join(s.noisy for s in para_items[j][1])
                        next_starts_quote = nt.startswith("“")
                        break
                if not next_starts_quote:
                    last_sg = segs[-1]
                    body_pre = last_sg.noisy[:-1]
                    pieces_q: List[_TrackedSegment] = []
                    if body_pre:
                        pieces_q.append(_TrackedSegment(body_pre, body_pre, None))
                    pieces_q.append(_TrackedSegment("", "”", "QUOTE_CLOSE_MISSING"))
                    segs[-1:] = pieces_q

        # b) Mid-sentence hard page-turn / OCR line split (NEVER before punct, NEVER inside entity locks!)
        for role, segs in para_items:
            full_p = "".join(s.noisy for s in segs)
            if (
                role == "CLEAN"
                and len(full_p) >= 32
                and not SPLIT_DIALOGUE_ATTRIB_RE.search(full_p)
                and rng.random() < 0.35
            ):
                p_locks = compute_entity_lock_spans(full_p, window_protected_entities)
                cand_s = [
                    idx for idx, sg in enumerate(segs)
                    if sg.op_kind is None and sg.noisy == sg.clean and len(sg.noisy) >= 20
                ]
                if cand_s:
                    pick_s = rng.choice(cand_s)
                    sg = segs[pick_s]
                    sg_off = sum(len(x.noisy) for x in segs[:pick_s])
                    valid_cuts = [
                        c for c in range(8, len(sg.noisy) - 8)
                        if sg.noisy[c - 1] not in "。！？!?…”」』，、\n"
                        and sg.noisy[c] not in "，。！？；：、…”」』）"
                        and not is_pos_locked(sg_off + c - 1, sg_off + c + 1, p_locks)
                    ]
                    if valid_cuts:
                        cut = rng.choice(valid_cuts)
                        segs[pick_s : pick_s + 1] = [
                            _TrackedSegment(sg.noisy[:cut], sg.clean[:cut], None),
                            _TrackedSegment("\n", "", "MERGE_BREAK"),
                            _TrackedSegment(sg.noisy[cut:], sg.clean[cut:], None),
                        ]
                        break

    # Check if typesetting_corrupt ended up with zero edits so far; strictly target CLEAN paragraphs only!
    if mode == "typesetting_corrupt":
        has_any_seg_op = any(sg.op_kind is not None for _, sgs in para_items for sg in sgs) or any(collapse_after)
        if not has_any_seg_op:
            adj_clean_pair = next(
                (i for i in range(n_p - 1) if para_items[i][0] == "CLEAN" and para_items[i + 1][0] == "CLEAN"),
                -1,
            )
            if adj_clean_pair >= 0:
                collapse_after[adj_clean_pair] = True
            else:
                clean_fb_idxs = [i for i, (r, _) in enumerate(para_items) if r == "CLEAN"]
                for fb_i in clean_fb_idxs:
                    _, segs0 = para_items[fb_i]
                    if segs0 and segs0[-1].noisy.endswith("。"):
                        sg = segs0[-1]
                        segs0[-1:] = [
                            _TrackedSegment(sg.noisy[:-1], sg.clean[:-1], None),
                            _TrackedSegment("", "。", "MISSING_END_PERIOD"),
                        ]
                        break
                    elif segs0 and segs0[0].op_kind is None and len(segs0[0].noisy) >= 16:
                        sg = segs0[0]
                        p_locks = compute_entity_lock_spans(sg.noisy, window_protected_entities)
                        valid_cuts = [
                            c for c in range(5, len(sg.noisy) - 5)
                            if sg.noisy[c - 1] not in "。！？!?…”」』，、\n"
                            and sg.noisy[c] not in "，。！？；：、…”」』）"
                            and not is_pos_locked(c - 1, c + 1, p_locks)
                        ]
                        if valid_cuts:
                            cut = valid_cuts[len(valid_cuts) // 2]
                            segs0[0:1] = [
                                _TrackedSegment(sg.noisy[:cut], sg.clean[:cut], None),
                                _TrackedSegment("\n", "", "MERGE_BREAK"),
                                _TrackedSegment(sg.noisy[cut:], sg.clean[cut:], None),
                            ]
                            break

    # Build linear `doc_segments` so `"".join(s.noisy) == noisy_text` AND `"".join(s.clean) == clean_gold_target`!
    doc_segments: List[_TrackedSegment] = []
    line_roles_builder: List[str] = []
    has_seen_real_para = False
    pending_pre_ads: List[Tuple[str, str]] = []

    for idx, (role, segs) in enumerate(para_items):
        if role in ("AD_COLLAPSE", "AUTHOR_PS"):
            surf = "".join(s.noisy for s in segs)
            op_k = "FOLD_AD_PARA" if role == "AD_COLLAPSE" else "FOLD_AUTHOR_PS"
            if not has_seen_real_para:
                pending_pre_ads.append((surf, op_k))
            else:
                doc_segments.append(_TrackedSegment("\n" + surf, "", op_k))
                line_roles_builder.append(role)
            continue

        if not has_seen_real_para:
            for ad_surf, ad_op in pending_pre_ads:
                doc_segments.append(_TrackedSegment(ad_surf + "\n", "", ad_op))
                line_roles_builder.append("AD_COLLAPSE" if ad_op == "FOLD_AD_PARA" else "AUTHOR_PS")
            pending_pre_ads.clear()
            has_seen_real_para = True
        else:
            prev_real_is_adjacent = idx > 0 and para_items[idx - 1][0] not in ("AD_COLLAPSE", "AUTHOR_PS")
            if prev_real_is_adjacent and collapse_after[idx - 1]:
                doc_segments.append(_TrackedSegment("", "\n", "INSERT_NEWLINE"))
            else:
                doc_segments.append(_TrackedSegment("\n", "\n", None))
                line_roles_builder.append(role)

        if len(line_roles_builder) == 0 or (
            doc_segments and doc_segments[-1].noisy.endswith("\n") and len(line_roles_builder) == sum(s.noisy.count("\n") for s in doc_segments)
        ):
            line_roles_builder.append(role)

        for sg in segs:
            doc_segments.append(sg)
            if sg.noisy == "\n" and sg.op_kind == "MERGE_BREAK":
                line_roles_builder.append(role)

    for ad_surf, ad_op in pending_pre_ads:
        doc_segments.append(_TrackedSegment(ad_surf, "", ad_op))
        line_roles_builder.append("AD_COLLAPSE" if ad_op == "FOLD_AD_PARA" else "AUTHOR_PS")

    noisy_text = "".join(s.noisy for s in doc_segments)
    reconstructed_clean = "".join(s.clean for s in doc_segments)
    assert reconstructed_clean == clean_gold_target, (
        f"Internal segment clean mismatch:\n{reconstructed_clean!r}\n!=\n{clean_gold_target!r}"
    )

    noisy_lines = noisy_text.split("\n")
    assert len(line_roles_builder) == len(noisy_lines), (
        f"para_roles alignment mismatch: {len(line_roles_builder)} != {len(noisy_lines)}"
    )

    line_starts: List[int] = [0]
    for ln in noisy_lines[:-1]:
        line_starts.append(line_starts[-1] + len(ln) + 1)

    # Track which clean lock spans survived 100% untouched (ZERO 1-char stub locks like `'紫'` / `'城'`!)
    edited_clean_ranges: List[Tuple[int, int]] = []
    clean_cursor_pre = 0
    for sg in doc_segments:
        if sg.op_kind is not None and sg.noisy != sg.clean and len(sg.clean) > 0:
            edited_clean_ranges.append((clean_cursor_pre, clean_cursor_pre + len(sg.clean)))
        clean_cursor_pre += len(sg.clean)
    intact_clean_locks = [
        (cls_s, cls_e)
        for cls_s, cls_e in clean_lock_spans
        if (cls_e - cls_s) >= 2
        and not any(cls_s < ec_e and cls_e > ec_s for ec_s, ec_e in edited_clean_ranges)
    ]

    final_ops: List[Dict[str, Any]] = []
    # Project INTACT CLEAN entity lock spans forward onto NOISY coordinates via `doc_segments`!
    clean_cursor = 0
    g_cursor = 0
    projected_locks: List[Tuple[int, int]] = []
    for sg in doc_segments:
        n_len = len(sg.noisy)
        c_len = len(sg.clean)
        if sg.op_kind is not None and sg.noisy != sg.clean:
            ns = g_cursor
            ne = g_cursor + n_len
            anchor_pos = (ns + 1) if (sg.op_kind in ("FOLD_AD_PARA", "FOLD_AUTHOR_PS") and sg.noisy.startswith("\n")) else ns
            p_idx, col_pos = _line_and_col_at(line_starts, min(anchor_pos, max(0, len(noisy_text) - 1)))
            surf_clean = sg.noisy.strip("\n")
            op_rec: Dict[str, Any] = {
                "op": sg.op_kind,
                "para_idx": p_idx,
                "pos": col_pos,
                "noisy_start": ns,
                "noisy_end": ne,
                "orig": sg.noisy,
                "target": sg.clean,
                "replacement": sg.clean,
            }
            if sg.op_kind in ("FOLD_AD_PARA", "FOLD_AUTHOR_PS", "STRIP_INLINE_WATERMARK"):
                op_rec["surface"] = surf_clean[:140]
            final_ops.append(op_rec)
        elif c_len > 0 and n_len == c_len:
            seg_c_s, seg_c_e = clean_cursor, clean_cursor + c_len
            for cls_s, cls_e in intact_clean_locks:
                if seg_c_s <= cls_s and cls_e <= seg_c_e:
                    projected_locks.append((g_cursor + (cls_s - seg_c_s), g_cursor + (cls_e - seg_c_s)))
        g_cursor += n_len
        clean_cursor += c_len

    # Merge adjacent projected lock pieces & strictly exclude len < 2 stubs or ANY overlap with active edit ops!
    merged_locks = _merge_overlapping_spans(projected_locks)
    op_ranges = [(o["noisy_start"], o["noisy_end"]) for o in final_ops]
    locks = [
        (ls, le)
        for ls, le in merged_locks
        if (le - ls) >= 2
        and not any(ls < oe and le > os_ for os_, oe in op_ranges if oe > os_)
        and not any(ls < os_ < le for os_, oe in op_ranges if oe == os_)
    ]

    # HARD INVARIANT 1: 100% replay exactness
    assert replay_ops_to_clean(noisy_text, final_ops) == clean_gold_target, (
        f"Op replay invariant violated on book={book_title} mode={mode}"
    )
    # HARD INVARIANT 2: unique `(noisy_start, noisy_end)` coordinates (ZERO same-position double-op collisions!)
    seen_op_coords: Set[Tuple[int, int]] = set()
    for o in final_ops:
        coord = (int(o["noisy_start"]), int(o["noisy_end"]))
        assert coord not in seen_op_coords, f"Duplicate op coordinate {coord} on book={book_title}"
        seen_op_coords.add(coord)

    if noisy_text == clean_gold_target or not final_ops:
        return {
            "mode": "zero_edit_clean",
            "has_special_block": has_special_block,
            "para_roles": line_roles_builder,
            "noisy_text": noisy_text,
            "clean_target": clean_gold_target,
            "entity_lock_spans": clean_lock_spans,
            "ops": [],
        }

    return {
        "mode": mode,
        "has_special_block": has_special_block,
        "para_roles": line_roles_builder,
        "noisy_text": noisy_text,
        "clean_target": clean_gold_target,
        "entity_lock_spans": locks,
        "ops": final_ops,
    }
