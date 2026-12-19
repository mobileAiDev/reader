"""Text cleaning, Chinese cast/location extraction, and entity masking utilities for V9 probes.

Zero-leakage design: all heuristics operate strictly on the local book/sample
provided at runtime with zero corpus-wide IDF or holdout file references.
"""

from __future__ import annotations

import math
import re
from typing import Dict, FrozenSet, List, Optional, Set, Tuple

HTML_BR_TAG = re.compile(r"(?i)<\s*br\s*/?\s*>")
HTML_P_CLOSE_TAG = re.compile(r"(?i)</\s*p\s*>")
HTML_ANY_TAG = re.compile(r"<[^>]+>")

SHELL_PATTERNS = [
    re.compile(r"(?i)(https?://|www\.|\.com|\.net|\.org|最新网址|最新地址|网址)"),
    re.compile(r"(请收藏|加入书签|收藏本站|方便下次阅读)"),
    re.compile(r"(上一章|下一章|返回目录|点击下一页|本章未完)"),
    re.compile(r"(手机用户|手机版|客户端|APP|app下载|微信公众号)"),
    re.compile(r"(推荐票|月票|求票|投票)"),
]

TRAILING_SEPARATOR_REGEX = re.compile(r"^[-—–=*~·＿_\s]{3,}$")
TRAILING_AUTHOR_NOTE_REGEX = re.compile(
    r"^(?:[-—–=*~·＿_\s]{0,20})(?:作者有话要说|作者的话|作者寄语|作者题外话|题外话|小剧场|求月票|月票抽奖)(?:\s*[：:].*|\s*)$"
)
TRAILING_SEPARATOR_AUTHOR_NOTE_REGEX = re.compile(r"^作者说(?:\s*[：:].*|\s*)$")
TRAILING_PS_NOTE_REGEX = re.compile(r"^(?:P\.?S\.?|附言)\s*[：:].*$", re.IGNORECASE)

QUOTE_REGEX = re.compile(r'[“「『"][^”」』"]*[”」』"]')

NON_STORY_TITLE_RE = re.compile(
    r"(?:档案|转贴|外篇|相关|信息|番外|感言|请假|通知|公告|设定|后记|序言|序章|楔子|单章|致谢|完本|推书|抽奖|中奖|求票|求双倍)"
)
NON_STORY_BODY_RE = re.compile(
    r"^(?:由于文章|首先申明|本章节专门用于|看了书评|各位书友|今天请假|抱歉今天|本月总结|求个月票|拜票)"
)

SUBJ_VERBS = (
    "说道|笑道|冷笑道|沉声道|轻声道|低声道|问道|叹道|喝道|喊道|怒道|叫道|答道|回道|喃喃道|解释道|提醒道|吩咐道|回应道|反问道|追问道|惊呼道|苦笑道|淡淡道|微笑道|朗声道|开口道|缓缓道|继续道|补充道|打断道|"
    "道：|说：|问：|笑：|喊：|叫：|叹：|"
    "摇了摇头|点了点头|皱了皱眉|皱眉|眉头一皱|眉头微皱|挑了挑眉|微微一愣|微微一笑|微微点头|淡淡一笑|脸色一变|脸色微变|神色一变|面色一变|目光微沉|目光一凝|嘴角微扬|心中一动|心中暗道|心里暗道|深吸一口气|叹了口气|摆了摆手|笑了笑|愣了一下|沉默了|沉默片刻|"
    "闻言|见状|一愣|一惊|一怔|冷哼一声|抱拳|拱手|行礼|点头|摇头|转身|起身|坐下|站在|抬头|低头|抬眼|睁开眼|闭上眼|眯起眼|"
    "看向|望向|望着|盯着|看着|瞥了|扫了|瞪了|听着|听完|接过|收起|握紧|拿着|掏出|取出|拔出|祭出|拍了拍|拉住|走上前|走了过来|走了过去|"
    "的目光|的眼神|的眉头|的嘴角|的脸上|的脸色|的神色|的声音|的身影|的手中|的心中|的心里|的脑海"
)
OBJ_PREPS = (
    "看着|望着|盯着|瞥了|瞪了|拉住|扶起|拍了拍|打量着|询问|告诉|提醒|递给|交给|冲着|朝着|对着|看向|望向|对|向|朝|冲|问|唤|叫|喊|帮|替|陪|跟|被|让|将|把"
)
PUNCT_BREAK = r"(?:$|[，。！？、；：“”‘’（）【】《》「」『』\s,.\-!?:])"

SUBJ_PATTERN = re.compile(r"([\u4e00-\u9fff]{2,4})(?=(?:%s))" % SUBJ_VERBS)
OBJ_PATTERN = re.compile(r"(?:%s)([\u4e00-\u9fff]{2,4})(?=%s|[的说问道笑也都在又就还便才])" % (OBJ_PREPS, PUNCT_BREAK))
VOC_PATTERN = re.compile(r"[“「『]([\u4e00-\u9fff]{2,4})[，！、]")

LEAD_TRIM = set(
    "对向朝冲见听让把被连跟和与而但却若在从按照这那是都就又还很更最只才便已将正可能非不也我你他她它其此谁某一给帮替陪问叫唤喊看望盯到识认找等离走回进出坐站拉扶拍边"
)
FORCE_LEADING_PREPS = set(
    "对从在把被让给跟和与而但却若按照这那是都就又还很更最只才便已将正可能非不也我你他她它其此谁某一见听连替陪问叫唤喊看望盯朝冲到识认找等离走回进出坐站拉扶拍边"
)
TRAIL_TRIM = set(
    "的了着过们也都在又就还才便却则之知道说问笑看听想微轻缓急突忽手心眼脸眉口身中里上下前后旁边一不太正地得将"
)
STRICT_TRAIL_CHARS = set("的了着过们也都在又就还才便却则之知道说问笑看听想不一将")
# Note: '何' excluded from HARD_STOP_CHARS because it is a common surname (V5 fix).
HARD_STOP_CHARS = set("的了着过是在有和与及或也都很更最这那哪个些么吗呢啊吧把被从对为以而但却所其谁不我也你他她它两几半每各怎别子")
MIDDLE_FUNCTION_CHARS = set("之以亦若如")
NUMERAL_CHARS = set("零〇一二两三四五六七八九十百千万亿")
MEASURE_CHARS = set("个人名位道声次步天年月日时分秒种件把条张座间片层重卷章回节岁斤尺丈里米")
AFFIX_NAME_CHARS = set("老小阿大")

SURNAMES = set(
    "赵钱孙李周吴郑王冯陈褚卫蒋沈韩杨朱秦尤许何吕施张孔曹严华金魏陶姜戚谢邹喻柏水窦章云苏潘葛奚范彭郎鲁韦昌马苗凤花方俞任袁柳酆鲍史唐费廉岑薛雷贺倪汤滕殷罗毕郝邬安常乐于时傅皮卞齐康伍余元卜顾孟平黄和穆萧尹姚邵湛汪祁毛禹狄米贝明臧计伏成戴谈宋茅庞熊纪舒屈项祝董梁杜阮蓝闵席季麻强贾路娄危江童颜郭梅盛林刁钟徐邱骆高夏蔡田樊胡凌霍虞万支柯管卢莫经房裘缪干解应宗丁宣邓郁单杭洪包诸左石崔吉钮龚程嵇邢滑裴陆荣翁荀羊惠甄曲家封芮储靳汲糜松井段富巫乌焦巴弓牧山谷车侯全班仰秋仲伊宫宁仇栾甘厉戎祖武符刘景詹束龙叶幸司韶郜黎蓟薄印宿白怀蒲从索籍赖卓蔺屠蒙池乔阴郁苍双闻莘党翟谭贡劳姬申扶堵冉宰雍桑桂濮牛寿通边扈燕冀浦尚农温别庄晏柴瞿阎充慕连茹习宦艾鱼容向古易慎戈廖庾终居衡步都耿满弘匡国文寇广禄东欧沃利蔚越夔隆师巩晁敖融冷辛阚简饶空曾沙养鞠须丰巢关相查后荆红游竺权盖益桓墨楚洛鬼寂"
)
COMPOUND_SURNAMES = [
    "欧阳", "太史", "端木", "上官", "司马", "东方", "独孤", "南宫", "闻人", "夏侯", "诸葛", "尉迟",
    "皇甫", "公孙", "慕容", "钟离", "长孙", "宇文", "司徒", "司空", "轩辕", "令狐", "百里", "呼延",
    "东郭", "西门", "拓跋", "纳兰", "完颜",
]
TRANSLIT_CHARS = set(
    "克莱恩阿米尔斯德维特罗伯安娜杰莉莎奥黛丽伦纳霍森梅班邓肯威廉查理艾玛乔治亚历山大弗兰伊白马丁布鲁汤姆约翰彼得保尼休福萨格拉诺卡巴托达菲哈吉科洛帕瑞塔瓦希扎莫雷迪凯蒂戴密逊沃贝琼凯特珍妮史密斯布朗威尔逊"
)
TRANSLIT_NAME_RE = re.compile(r"([\u4e00-\u9fff]{2,3}·[\u4e00-\u9fff]{2,3})")
HONORIFIC_SUFFIXES = [
    "道人", "真人", "真君", "仙子", "仙师", "老祖", "老怪", "老头", "大夫", "博士", "教授", "先生",
    "小姐", "公子", "郡主", "王爷", "公主", "将军", "队长", "师兄", "师姐", "师弟", "师妹", "师叔",
    "师伯", "长老", "掌门", "宗主", "夫人", "老爷", "少爷", "姑娘", "掌柜", "护法", "院长", "大师",
    "太师", "师太", "爷",
]
NON_NAME_ADJS_NOUNS: FrozenSet[str] = frozenset([
    "强悍", "黄色", "红色", "黑色", "白色", "蓝色", "绿色", "紫色", "金色", "银色", "国党", "棋局",
    "回头", "哈哈", "无奈", "调好", "平静", "惊恐", "愤怒", "犹豫", "沉默", "高兴", "开心", "难受",
    "委屈", "激动", "紧张", "害怕", "痛苦", "绝望", "疯狂", "淡然", "漠然", "冷漠", "傲然", "肃然",
    "茫然", "恍然", "愕然", "骇然", "欣然", "毅然", "黯然", "泰然", "安然", "突然", "忽然", "必然",
    "果然", "居然", "竟然", "显然", "虽然", "然而", "不过", "但是", "只是", "可是", "因为", "所以",
    "如果", "虽然", "只要", "只有", "无论", "不管", "而且", "或者", "甚至", "其实", "原来", "结果",
])

STOP_WORDS: FrozenSet[str] = frozenset([
    "自己", "众人", "对方", "两人", "二人", "三人", "几人", "此人", "那人", "这人", "有人", "无人", "大家",
    "别人", "他人", "旁人", "外人", "来人", "敌人", "对手", "他们", "她们", "我们", "你们", "它们", "咱们",
    "彼此", "各自", "双方", "什么", "怎么", "如何", "为何", "哪里", "那里", "这里", "这边", "那边", "此时",
    "此刻", "当时", "如今", "现在", "以后", "以前", "之后", "之前", "刚才", "刚刚", "随后", "随即", "接着",
    "然后", "最后", "终于", "其实", "原来", "结果", "反正", "毕竟", "不过", "但是", "然而", "虽然", "因为",
    "所以", "如果", "要是", "假如", "哪怕", "就算", "既然", "只要", "只有", "无论", "不管", "而且", "并且",
    "甚至", "或者", "还是", "只是", "不是", "没有", "不会", "不能", "不用", "不必", "不知", "明白", "清楚",
    "觉得", "感觉", "以为", "认为", "似乎", "仿佛", "好像", "大概", "或许", "也许", "应该", "必须", "一定",
    "肯定", "当然", "自然", "果然", "确实", "实在", "真的", "居然", "竟然", "简直", "几乎", "完全", "彻底",
    "根本", "已经", "曾经", "一直", "总是", "经常", "偶尔", "突然", "忽然", "顿时", "立刻", "马上", "连忙",
    "急忙", "赶紧", "不由", "微微", "轻轻", "缓缓", "慢慢", "悄悄", "偷偷", "静静", "默默", "紧紧", "死死",
    "狠狠", "直直", "深深", "淡淡", "冷冷", "低声", "轻声", "沉声", "大声", "小声", "高声", "悄声", "恭声",
    "齐声", "冷声", "朗声", "厉声", "嘶声", "柔声", "哑声", "轻笑", "微笑", "苦笑", "冷笑", "大笑",
    "摇头", "点头", "沉默", "开口", "说话", "回答", "问道", "说道", "起身", "转身", "抬头", "低头", "片刻",
    "良久", "半晌", "许久", "瞬间", "刹那", "同时", "一边", "一面", "重新", "再次", "继续", "开始", "结束",
    "停止", "少年", "少女", "青年", "中年", "老者", "老人", "老头", "老汉", "老妇", "男子", "女子", "男人",
    "女人", "汉子", "大汉", "孩童", "孩子", "小孩", "妇人", "丫头", "小子", "家伙", "东西", "人物", "存在",
    "身影", "背影", "人影", "黑影", "师兄", "师姐", "师弟", "师妹", "师娘", "师父", "师尊", "师傅", "师叔",
    "师伯", "师祖", "徒弟", "弟子", "长老", "掌门", "宗主", "门主", "阁主", "殿主", "峰主", "谷主", "观主",
    "族长", "家主", "少主", "圣女", "圣子", "仙子", "仙师", "道长", "道人", "真人", "真君", "散修", "修士",
    "魔修", "妖修", "前辈", "晚辈", "道友", "兄台", "公子", "小姐", "姑娘", "夫人", "老爷", "大人", "少爷",
    "殿下", "陛下", "皇帝", "太后", "皇后", "王爷", "世子", "郡主", "公主", "将军", "统领", "士兵", "侍卫",
    "护卫", "丫鬟", "婢女", "奴才", "太监", "大夫", "郎中", "先生", "老板", "掌柜", "伙计", "小二", "客人",
    "宾客", "村民", "百姓", "书生", "秀才", "和尚", "捕快", "官差", "官员", "医生", "护士", "病人", "警察",
    "警官", "队长", "副队", "队员", "局长", "老师", "教授", "博士", "院长", "校长", "学生", "同学", "同事",
    "经理", "总裁", "秘书", "司机", "保镖", "记者", "父亲", "母亲", "爸爸", "妈妈", "爹爹", "娘亲", "爷爷",
    "奶奶", "叔叔", "阿姨", "伯伯", "婶婶", "大叔", "小叔", "大伯", "二叔", "哥哥", "姐姐", "弟弟", "妹妹",
    "大哥", "二哥", "三哥", "大姐", "小妹", "兄弟", "姐妹", "儿子", "女儿", "丈夫", "妻子", "老婆", "老公",
    "朋友", "好友", "家人", "夫妻", "夫妇", "兄妹", "姐弟", "护法", "代表", "全身", "浑身", "满身", "周身",
    "脸色", "面色", "神色", "神情", "表情", "目光", "眼神", "视线", "眉头", "嘴角", "声音", "嗓音", "语气",
    "身体", "身躯", "身子", "双手", "右手", "左手", "心中", "心里", "内心", "脑海", "意识", "知道", "笑着",
    "说着", "看着", "听着", "想着", "老大", "高明", "东西", "南北", "左右", "上下", "前后", "内外", "一个",
    "两个", "三个", "几个", "多少", "所有", "全部", "整个", "一般", "一样", "一直", "一起", "一旁", "一声",
    "一道", "今天", "明天", "昨天", "今晚", "晚上", "深夜", "清晨", "黄昏", "白天", "夜晚", "安全", "自由",
    "命运", "人类", "地球", "宇宙", "太阳", "文明", "历史", "科学", "系统", "数据", "信息", "公司", "政府",
    "国家", "社会", "组织", "机构", "基地", "中心", "部门", "单位", "医院", "学校", "学院", "宗门", "江湖",
])

TRAILING_TWO_CHAR_STOPS = frozenset([
    "自己", "众人", "对方", "平静", "沉默", "点头", "摇头", "起身", "转身", "开口", "说道", "问道", "笑道",
    "冷笑", "苦笑", "微笑", "轻笑", "大笑", "低声", "轻声", "沉声", "大声", "失声", "仰头", "警惕", "坚定",
])

LOC_PREP_RE = re.compile(
    r"(?:在|到|去|回|出|进|入|离开|前往|来到|位于|来自|经过|穿过|抵达|驻守|逃往|赶往|走向|走进|走出|回到|到达|身处)"
    r"([\u4e00-\u9fff]{2,4}(?:城|镇|村|郡|州|府|域|界|洲|国|岛|港|湾|山|岗|岭|谷|峰|崖|渊|湖|江|河|关|区|县|街|路|宗|派|阁|殿|宫|院|堂|帮|盟|庄|堡|寨|庙|观|寺|学院|医院|大学|基地|广场|大陆|秘境|星域|星球))"
)
LOC_STRICT_RE = re.compile(
    r"([\u4e00-\u9fff]{1,3}"
    r"(?:城|镇|村|郡|州|府|岛|港|湾|岗|岭|谷|峰|崖|渊|湖|江|河|宗|派|阁|殿|宫|堂|帮|盟|庄|堡|寨|庙|观|寺|学院|研究院|医院|大学|基地|广场|大道|大陆|秘境|遗迹|星域|星球))"
)
WORLD_LEAD_STOP = set("这那某本该其去来在到回进出传入上下前后左右大小老新正副总满全半数几每各一二三四五六七八九十个座片条处间声阵种件把张时曾能如正将已从喜弟般生")
WORLD_STOP_CHARS = set(
    "的了着过是在有和与及或也都很更最这那哪个些么吗呢啊吧把被从对为以而但所其谁不我你他她它怎"
    "到来自去往于向曾将给让使好远近高低多少早晚加之能得会要该又再还只才就"
)
GENERIC_LOC_TERMS: FrozenSet[str] = frozenset([
    "宗门", "山门", "仙门", "魔门", "道门", "大门", "房门", "后门", "前门", "城门", "石门", "木门", "铁门",
    "山谷", "山峰", "山村", "小镇", "村庄", "城市", "城镇", "大殿", "偏殿", "宫殿", "正殿", "主殿", "书院",
    "学院", "医院", "法院", "院子", "前院", "后院", "庭院", "房间", "府邸", "洞府", "官府", "王府", "政府",
    "基地", "协会", "社会", "公司", "集团", "小山", "大山", "高山", "荒山", "深山", "青山", "后山", "前山",
    "半山", "悬崖", "山崖", "深渊", "海岛", "小岛", "国家", "全国", "王国", "帝国", "王朝", "皇朝", "朝廷",
    "中国", "美国", "英国", "日本", "世界", "天下", "人间", "天地", "地方", "空间", "大陆", "星球", "星系",
    "星域", "宇宙", "地球", "城市", "县城", "省城", "京城", "皇城", "王城", "都城", "古城", "大城", "小城",
    "内城", "外城", "主城", "边城", "大海", "湖水", "河水", "江水", "海岸", "海面", "湖面", "河面", "海底",
    "山顶", "山腰", "山脚", "山下", "山上", "山林", "森林", "树林", "大道", "街道", "小道", "道路", "广场",
    "大学", "中学", "小学", "研究院", "科学院", "委员会", "公会", "商会", "帮派", "宗派", "门派", "家族",
    "江山", "山河", "河川", "山川", "湖泊", "海峡", "海域", "海湾", "港口", "荒原", "草原", "沙漠", "荒漠",
    "秘境", "遗迹", "古迹", "战场", "广场", "市场", "商场", "学校", "教室", "食堂", "宿舍", "客厅", "卧室",
    "书房", "厨房", "大厅", "走廊", "楼梯", "电梯", "病房", "手术室", "会议室", "办公室", "实验室",
    "下山", "上山", "进山", "出山", "入山", "进城", "出城", "回城", "入城", "攻城", "守城", "屠城", "倾城",
    "满城", "全城", "同城", "本城", "老城", "新城", "关外", "关内", "开关", "闭关", "出关", "过关", "海关",
    "火山", "冰山", "雪山", "矿山", "灵山", "仙山", "名山", "群山", "大河", "小河", "长河", "天河", "银河",
    "星海", "苦海", "血海", "火海", "花海", "人海", "脑海", "心海", "识海", "气海", "丹田", "仙界", "魔界",
    "妖界", "鬼界", "冥界", "天界", "神界", "灵界", "凡界", "下界", "上界", "异界", "外界", "边界", "结界",
    "领域", "疆域", "地域", "区域", "海域", "空域", "星域", "神域", "圣域", "禁域", "绝域",
])


def title_key(value: str) -> str:
    out = []
    for ch in value.lower():
        if ch.isspace() or ch in '!"#$%&\'()*+,-./:;<=>?@[\\]^_`{|}~，。！？、；：“”‘’（）【】《》':
            continue
        out.append(ch)
    return "".join(out)


def is_shell_line(line: str, max_shell_chars: int = 96) -> bool:
    if len(line) > max_shell_chars:
        return False
    return any(p.search(line) for p in SHELL_PATTERNS)


def clean_chapter_text(raw: str, chapter_title: str = "") -> Tuple[str, List[str]]:
    """Clean raw chapter HTML/shells/trailing author notes into clean body and non-empty lines."""
    normalized = HTML_BR_TAG.sub("\n", raw)
    normalized = HTML_P_CLOSE_TAG.sub("\n", normalized)
    normalized = HTML_ANY_TAG.sub("", normalized)
    normalized = normalized.replace("\u00a0", " ").replace("&nbsp;", " ")
    normalized = normalized.replace("\r\n", "\n").replace("\r", "\n")

    kept: List[str] = []
    kept_offsets: List[int] = []
    cur_len = 0
    tkey = title_key(chapter_title) if chapter_title.strip() else ""

    raw_lines = [l.strip() for l in normalized.split("\n")]
    non_blank = [l for l in raw_lines if l]
    for idx, line in enumerate(non_blank):
        # Strip leading paginated page marker like "第5章怀孕了 (第1/2页)"
        if idx == 0 and re.match(r"^第.+?\(第\d+/\d+页\)\s*$", line):
            continue
        remove = (
            (idx == 0 and bool(tkey) and title_key(line) == tkey)
            or is_shell_line(line)
            or (len(kept) > 0 and kept[-1] == line)
        )
        if not remove:
            kept_offsets.append(cur_len)
            kept.append(line)
            cur_len += len(line)

    min_explicit = max(400, (cur_len * 35) // 100)
    min_loose = max(400, (cur_len * 55) // 100)
    note_idx = None
    for idx, line in enumerate(kept):
        off = kept_offsets[idx]
        if (off >= min_explicit and TRAILING_AUTHOR_NOTE_REGEX.match(line)) or (
            off >= min_loose
            and idx > 0
            and TRAILING_SEPARATOR_REGEX.match(kept[idx - 1])
            and (TRAILING_SEPARATOR_AUTHOR_NOTE_REGEX.match(line) or TRAILING_PS_NOTE_REGEX.match(line))
        ):
            note_idx = idx
            break

    cut_idx = len(kept)
    if note_idx is not None:
        cut_idx = note_idx
        while cut_idx > 0 and TRAILING_SEPARATOR_REGEX.match(kept[cut_idx - 1]):
            cut_idx -= 1

    final_kept = kept[:cut_idx] if cut_idx < len(kept) else kept
    final_kept = [l for l in final_kept if not TRAILING_SEPARATOR_REGEX.match(l)]
    body = "\n".join(final_kept).strip()
    return body, final_kept


def is_non_story_chapter(title: str, body: str) -> bool:
    t = title.strip()
    is_numbered = bool(re.search(r"第[零一二三四五六七八九十百千万\d]+[章节回话节]", t))
    if not is_numbered and NON_STORY_TITLE_RE.search(t):
        return True
    if not is_numbered and NON_STORY_BODY_RE.search(body.strip()):
        return True
    if re.search(r"(请假|月票|求票|抽奖|感言|番外|单章)", t) and len(body) < 1200:
        return True
    return False


def compute_1st_person_ratio(texts: List[str]) -> Tuple[float, int]:
    first_p = 0
    third_p = 0
    for t in texts:
        narration = QUOTE_REGEX.sub("", t)
        for ch in narration:
            if ch == "我":
                first_p += 1
            elif ch in ("他", "她"):
                third_p += 1
    total = first_p + third_p
    return (first_p / total if total > 0 else 0.0), first_p


def cjk_bigrams(text: str) -> Set[str]:
    cjk = "".join(ch for ch in text if "\u4e00" <= ch <= "\u9fff")
    if len(cjk) < 2:
        return set()
    return {cjk[i : i + 2] for i in range(len(cjk) - 1)}


def has_compound_surname(s: str) -> bool:
    return len(s) >= 3 and any(s.startswith(sn) for sn in COMPOUND_SURNAMES)


def has_honorific_suffix(s: str) -> bool:
    return len(s) >= 3 and any(s.endswith(sf) for sf in HONORIFIC_SUFFIXES)


def clean_candidate_name(raw: str) -> Optional[str]:
    s = raw
    while len(s) >= 2 and s[0] in LEAD_TRIM:
        if len(s) == 2 and s[0] == "向":
            break
        if len(s) == 2 and s[0] in SURNAMES and s[0] not in FORCE_LEADING_PREPS:
            break
        s = s[1:]
    while len(s) >= 2 and s[-1] in TRAIL_TRIM:
        if len(s) == 2 and s[0] in SURNAMES and s[-1] not in STRICT_TRAIL_CHARS:
            break
        s = s[:-1]
    if len(s) == 4 and not has_compound_surname(s) and not has_honorific_suffix(s):
        if s[1] in SURNAMES and s[0] not in TRANSLIT_CHARS:
            s = s[1:]
    if not (2 <= len(s) <= 4):
        return None
    if s in STOP_WORDS or s in NON_NAME_ADJS_NOUNS:
        return None
    if len(s) == 3 and s[1:] in TRAILING_TWO_CHAR_STOPS:
        return None
    if len(s) == 3 and s[1] == s[2] and s[0] not in SURNAMES:
        return None
    if any(ch in HARD_STOP_CHARS for ch in s):
        allowed = len(s) == 3 and s[0] in SURNAMES and s[1] in MIDDLE_FUNCTION_CHARS and s[2] not in HARD_STOP_CHARS
        if not allowed:
            return None
    if s[0] in set("于别子") and len(s) >= 3:
        return None
    if any(ch in NUMERAL_CHARS for ch in s):
        if s[0] in NUMERAL_CHARS or s[-1] in MEASURE_CHARS:
            return None
        if not (len(s) == 3 and s[0] in SURNAMES):
            return None
    return None if (s in STOP_WORDS or s in NON_NAME_ADJS_NOUNS or len(s) < 2) else s


def looks_like_name(s: str, frame_chapters: int, frame_hits: int) -> bool:
    if s in STOP_WORDS or s in NON_NAME_ADJS_NOUNS:
        return False
    if 2 <= len(s) <= 3 and s[0] in SURNAMES:
        return True
    if 3 <= len(s) <= 4 and has_compound_surname(s):
        return True
    if 3 <= len(s) <= 4 and has_honorific_suffix(s) and s not in STOP_WORDS:
        return True
    if 2 <= len(s) <= 4 and sum(1 for ch in s if ch in TRANSLIT_CHARS) >= max(2, len(s) - 1):
        return True
    if len(s) == 2 and s[0] in AFFIX_NAME_CHARS and frame_hits >= 2:
        return True
    if 2 <= len(s) <= 3 and frame_chapters >= 2 and frame_hits >= 4:
        return True
    return False


def extract_chapter_frames(text: str) -> Dict[str, int]:
    counts: Dict[str, int] = {}
    for m in SUBJ_PATTERN.finditer(text):
        c = clean_candidate_name(m.group(1))
        if c:
            counts[c] = counts.get(c, 0) + 2
    for m in OBJ_PATTERN.finditer(text):
        c = clean_candidate_name(m.group(1))
        if c:
            counts[c] = counts.get(c, 0) + 1
    for m in VOC_PATTERN.finditer(text):
        c = clean_candidate_name(m.group(1))
        if c:
            counts[c] = counts.get(c, 0) + 1
    return counts


def _extract_translit_names(text: str) -> Set[str]:
    found: Set[str] = set()
    for m in TRANSLIT_NAME_RE.finditer(text):
        cand = m.group(1)
        left, right = cand.split("·", 1)
        while len(left) > 2 and (left[0] in WORLD_STOP_CHARS or left[0] in LEAD_TRIM or left[0] not in TRANSLIT_CHARS):
            left = left[1:]
        while len(right) > 2 and (right[-1] in WORLD_STOP_CHARS or right[-1] in TRAIL_TRIM or right[-1] not in TRANSLIT_CHARS):
            right = right[:-1]
        norm = f"{left}·{right}"
        if 2 <= len(left) <= 3 and 2 <= len(right) <= 3 and not any(ch in HARD_STOP_CHARS for ch in left + right):
            if sum(1 for ch in left + right if ch in TRANSLIT_CHARS) >= 2:
                found.add(norm)
                if len(left) >= 2 and all(ch in TRANSLIT_CHARS for ch in left):
                    found.add(left)
    return found


def extract_cast_names(texts: List[str], min_chapters: int = 2) -> Set[str]:
    """Extract multi-chapter recurring character names from reference texts."""
    if not texts:
        return set()
    frame_ch: Dict[str, int] = {}
    frame_tot: Dict[str, int] = {}
    for t in texts:
        frames = extract_chapter_frames(t)
        for c, cnt in frames.items():
            frame_ch[c] = frame_ch.get(c, 0) + 1
            frame_tot[c] = frame_tot.get(c, 0) + cnt
    qualified = [
        c for c, fh in frame_tot.items()
        if looks_like_name(c, frame_ch.get(c, 0), fh)
    ]
    out: Set[str] = set()
    eff_min_ch = min(min_chapters, len(texts))
    for c in qualified:
        ch_hits = sum(1 for t in texts if c in t)
        tot_hits = sum(t.count(c) for t in texts)
        if ch_hits >= eff_min_ch and (frame_tot[c] >= 2 or tot_hits >= 3):
            out.add(c)
    for t in texts:
        out |= _extract_translit_names(t)
    return out


def extract_single_chapter_names(text: str) -> Set[str]:
    """Extract likely character names appearing inside a single chapter."""
    frames = extract_chapter_frames(text)
    out: Set[str] = set()
    for c, fh in frames.items():
        if not looks_like_name(c, frame_chapters=1, frame_hits=fh):
            continue
        cnt = text.count(c)
        if fh >= 2 and cnt >= 2:
            out.add(c)
        elif (has_compound_surname(c) or has_honorific_suffix(c)) and cnt >= 1:
            out.add(c)
        elif len(c) == 3 and c[0] in SURNAMES and fh >= 1 and cnt >= 2:
            out.add(c)
    out |= _extract_translit_names(text)
    return out


def clean_location_term(raw: str) -> Optional[str]:
    s = raw.strip()
    while len(s) > 2 and s[0] in WORLD_LEAD_STOP:
        s = s[1:]
    if not (2 <= len(s) <= 5):
        return None
    if any(ch in WORLD_STOP_CHARS for ch in s):
        return None
    if s in GENERIC_LOC_TERMS or s in STOP_WORDS or s in NON_NAME_ADJS_NOUNS:
        return None
    if s[-1] in set("的了着过说问道看听笑走来去"):
        return None
    return s


def extract_location_names(texts: List[str], char_names: Set[str]) -> Set[str]:
    """Extract named locations/organizations from a list of texts (strictly local to sample)."""
    prep_hits: Set[str] = set()
    strict_counts: Dict[str, int] = {}
    for t in texts:
        for m in LOC_PREP_RE.finditer(t):
            c = clean_location_term(m.group(1))
            if c and len(c) >= 2 and c not in char_names and not any(cn in c or c in cn for cn in char_names if len(cn) >= 2):
                prep_hits.add(c)
        for m in LOC_STRICT_RE.finditer(t):
            c = clean_location_term(m.group(1))
            if c and len(c) >= 3 and c not in char_names and not any(cn in c or c in cn for cn in char_names if len(cn) >= 2):
                strict_counts[c] = strict_counts.get(c, 0) + 1
    out: Set[str] = set(prep_hits)
    for term, cnt in strict_counts.items():
        if cnt >= 2:
            if len(term) == 4 and term[:2] in STOP_WORDS:
                continue
            out.add(term)
    return out


def mask_entities_in_sample(
    ctx_text: str,
    paragraphs: List[str],
    extra_ref_texts: Optional[List[str]] = None,
    extra_test_text: Optional[str] = None,
) -> Tuple[str, List[str], Dict[str, object]]:
    """Mask character and location names in ctx_text and paragraphs to [人物] / [地点].

    Extraction is strictly scoped to this sample (zero cross-sample leakage).
    """
    ctx_blocks = [b.strip() for b in ctx_text.split("\n\n") if b.strip()]
    if not ctx_blocks:
        ctx_blocks = [ctx_text]
    ref_scan_blocks = list(extra_ref_texts) if extra_ref_texts else ctx_blocks

    char_names: Set[str] = set()
    char_names |= extract_cast_names(ref_scan_blocks, min_chapters=2)
    for blk in ref_scan_blocks:
        char_names |= extract_single_chapter_names(blk)
    test_joined = "\n".join(paragraphs)
    test_scan = extra_test_text if extra_test_text else test_joined
    char_names |= extract_single_chapter_names(test_scan)
    for p in paragraphs:
        frames = extract_chapter_frames(p)
        for c, fh in frames.items():
            if fh >= 2 and looks_like_name(c, frame_chapters=1, frame_hits=fh):
                char_names.add(c)

    # Filter out any generic location/world terms that slipped in
    char_names = {c for c in char_names if c not in GENERIC_LOC_TERMS and c not in STOP_WORDS}

    loc_names = extract_location_names(ref_scan_blocks + [test_scan], char_names)

    # Unified longest-first replacement map (characters take priority on exact collision)
    entity_map: Dict[str, str] = {}
    for loc in loc_names:
        entity_map[loc] = "[地点]"
    for ch in char_names:
        entity_map[ch] = "[人物]"

    if not entity_map:
        return ctx_text, list(paragraphs), {"n_chars": 0, "n_locs": 0, "char_list": [], "loc_list": [], "replacements": 0}

    ordered = sorted(entity_map.keys(), key=len, reverse=True)
    pattern = re.compile("|".join(re.escape(k) for k in ordered))

    rep_count = 0

    def _sub(match: re.Match) -> str:
        nonlocal rep_count
        rep_count += 1
        return entity_map[match.group(0)]

    masked_ctx = pattern.sub(_sub, ctx_text)
    masked_paras = [pattern.sub(_sub, p) for p in paragraphs]

    stats = {
        "n_chars": len(char_names),
        "n_locs": len(loc_names),
        "char_list": sorted(char_names),
        "loc_list": sorted(loc_names),
        "replacements": rep_count,
    }
    return masked_ctx, masked_paras, stats
