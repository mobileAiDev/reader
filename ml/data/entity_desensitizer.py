#!/usr/bin/env python3
"""Deterministic, domain-agnostic Chinese entity slot desensitizer.

Extracts high-confidence PER, LOC, and ORG entities from context/anchor texts and
current chapter paragraphs using structural dialogue-speaker, honorific,
suffix, co-occurrence, and recurring-candidate heuristics (no hardcoded book,
character, or site blacklists). Designed to be mirrored 1:1 in Kotlin
(`V9EntityDesensitizer.kt`).
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from dataclasses import dataclass
import json
from pathlib import Path
import re
from typing import Sequence

ENT_PER = "[ENT_PER]"
ENT_LOC = "[ENT_LOC]"
ENT_ORG = "[ENT_ORG]"

# ---------------------------------------------------------------------------
# Linguistic & structural tables (domain-agnostic; mirrorable 1:1 in Kotlin)
# ---------------------------------------------------------------------------

SURNAMES: frozenset[str] = frozenset(
    "赵钱孙李周吴郑王冯陈褚卫蒋沈韩杨朱秦尤许何吕施张孔曹严华金魏陶姜"
    "戚谢邹喻柏水窦章云苏潘葛奚范彭郎鲁韦昌马苗凤花方俞任袁柳酆鲍史唐"
    "费廉岑薛雷贺倪汤滕殷罗毕郝邬安常乐于时傅皮卞齐康伍余元卜顾孟平黄"
    "和穆萧尹姚邵湛汪祁毛禹狄米贝明臧计伏成戴谈宋茅庞熊纪舒屈项祝董梁"
    "杜阮蓝闵席季麻强贾路娄危江童颜郭梅盛林刁钟徐邱骆高夏蔡田樊胡凌霍"
    "虞万支柯管卢莫经房裘缪干解应宗丁宣邓郁单杭洪包诸左石崔吉钮龚程嵇"
    "邢滑裴陆荣翁荀羊惠甄曲家封芮储靳汲糜松井段富巫乌焦巴弓牧山谷车侯"
    "全班仰秋仲伊宫宁仇栾甘厉戎祖武符刘景詹束龙叶幸司韶郜黎蓟薄印宿白"
    "怀蒲从索籍赖卓蔺屠蒙池乔阴郁苍双闻莘党翟谭贡劳姬申扶堵冉宰雍桑桂"
    "濮牛寿通边扈燕冀浦尚农温别庄晏柴瞿阎充慕连茹习宦艾鱼容向古易慎戈"
    "廖庾终居衡步都耿满弘匡国文寇广禄东欧沃利蔚越夔隆师巩晁敖融冷辛阚"
    "简饶空曾沙养鞠须丰巢关相查后荆红游竺权盖益桓墨楚洛鬼寂风"
)

COMPOUND_SURNAMES: tuple[str, ...] = (
    "欧阳", "太史", "端木", "上官", "司马", "东方", "独孤", "南宫", "闻人",
    "夏侯", "诸葛", "尉迟", "皇甫", "公孙", "慕容", "钟离", "长孙", "宇文",
    "司徒", "司空", "轩辕", "令狐", "百里", "呼延", "东郭", "西门", "拓跋",
    "纳兰", "完颜",
)

TRANSLIT_CHARS: frozenset[str] = frozenset(
    "克莱恩阿米尔斯德维特罗伯安娜杰莉莎奥黛丽伦纳霍森梅班邓肯威廉查理"
    "艾玛乔治亚历山大弗兰伊白马丁布鲁汤姆约翰彼得保尼休福萨格拉诺卡巴"
    "托达菲哈吉科洛帕瑞塔瓦希扎莫雷迪凯蒂戴密逊沃贝爱瑟琳达"
)

AFFIX_NAME_CHARS: frozenset[str] = frozenset("老小阿")

HONORIFIC_SUFFIXES: tuple[str, ...] = (
    "道人", "真人", "真君", "仙子", "仙师", "老祖", "老怪", "大夫",
    "博士", "教授", "先生", "小姐", "公子", "郡主", "王爷", "公主", "将军",
    "队长", "师兄", "师姐", "师弟", "师妹", "师叔", "师伯", "长老", "掌门",
    "宗主", "门主", "殿主", "阁主", "谷主", "峰主", "盟主", "族长", "家主",
    "少主", "夫人", "老爷", "少爷", "姑娘", "掌柜", "护法", "院长", "大师",
    "大人", "道友", "前辈", "陛下", "殿下", "总裁", "经理", "警官", "医生",
    "局长", "校长", "老师", "记者",
)

# Titles where prefix MUST be a real surname/name (never occupational modifiers like 外科医生)
STRICT_SURNAME_HONORIFICS: frozenset[str] = frozenset({
    "博士", "教授", "先生", "小姐", "公子", "郡主", "王爷", "公主", "将军",
    "队长", "夫人", "老爷", "少爷", "姑娘", "院长", "大人", "总裁", "经理",
    "警官", "医生", "局长", "校长", "老师", "记者", "大夫", "老祖", "大师",
    "前辈", "掌柜",
})

SHORT_TITLE_SURNAME_SUFFIXES: tuple[str, ...] = (
    "总", "董", "哥", "姐", "叔", "伯", "姨", "爷",
)

GENERIC_TITLE_PREFIXES: frozenset[str] = frozenset({
    "大", "二", "三", "四", "五", "六", "七", "八", "九", "十", "老", "小",
    "男", "女", "众", "各", "本", "贵", "此", "那", "这", "某", "该", "内",
    "外", "前", "新", "好", "坏", "臭", "死", "傻", "笨", "副", "首", "正",
    "黑衣", "白衣", "灰衣", "红衣", "青衣", "绿衣", "黄衣", "紫衣", "蓝衣",
    "亲传", "核心", "外门", "内门", "太上", "执法", "传功", "首席", "代理",
    "各位", "诸位", "那位", "这位", "某个", "一个", "两名", "三名", "年轻",
    "年长", "中年", "老年", "青年", "少年", "少女", "实习", "主治", "主任",
    "主刀", "资深", "年资", "优秀", "普通", "专业", "专职", "兼职", "荣誉",
    "名誉", "随行", "贴身", "物理", "化学", "数学", "生物", "历史", "文学",
    "外科", "内科", "儿科", "骨科", "眼科", "牙科", "妇科", "精神", "心理",
    "中学", "小学", "大学", "高中", "初中", "国公", "世子", "安国", "皇室",
    "大佐", "少佐", "中佐", "大将", "中将", "少将", "上校", "中校", "少校",
    "大校", "上尉", "中尉", "少尉", "总", "副总", "常务", "执行", "高级",
    "中级", "初级", "特级", "一等", "二等", "三等", "帝国", "王国", "朝廷",
    "国家", "当地", "本地", "外地", "外国", "中国", "日本", "美国", "英国",
    "副团长", "副连长", "副营长", "副师长", "副旅长", "副军长", "副司令",
    "同派系", "派系", "会见", "圣子", "太子", "皇子", "世子",
})

REALM_PREFIXES: frozenset[str] = frozenset({
    "炼气", "筑基", "结丹", "金丹", "元婴", "化神", "炼虚", "合体", "大乘",
    "渡劫", "先天", "宗师", "武圣", "天仙", "真仙", "金仙", "太乙", "大罗",
    "混元", "斗皇", "斗宗", "斗尊", "斗圣", "斗帝", "魂尊", "魂宗", "魂王",
    "魂帝", "魂圣", "灵境", "真境", "神境", "圣境", "仙境",
})

LEFT_PHRASE_TRIMMERS: tuple[str, ...] = (
    "多亏", "多谢", "感谢", "麻烦", "请问", "打扰", "拜托", "有劳", "辛苦",
    "已经", "曾经", "刚才", "刚刚", "正在", "将要", "就要", "随后", "随即",
    "接着", "然后", "最后", "终于", "其实", "原来", "结果", "居然", "竟然",
    "果然", "确实", "实在", "真的", "简直", "几乎", "完全", "彻底", "根本",
    "一直", "总是", "经常", "偶尔", "突然", "忽然", "顿时", "立刻", "马上",
    "连忙", "急忙", "赶紧", "不由", "不禁", "微微", "轻轻", "缓缓", "慢慢",
    "悄悄", "偷偷", "静静", "默默", "似乎", "仿佛", "好像", "大概", "或许",
    "也许", "应该", "必须", "一定", "肯定", "当然", "自然", "不过", "但是",
    "然而", "虽然", "因为", "所以", "如果", "要是", "假如", "哪怕", "就算",
    "既然", "只要", "只有", "无论", "不管", "而且", "并且", "甚至", "或者",
    "还是", "只是", "不是", "没有", "不会", "不能", "不用", "不必", "不知",
    "除了", "包括", "以及", "关于", "对于", "至于", "由于", "为了", "按照",
    "根据", "通过", "经过", "随着", "沿着", "顺着", "对着", "朝着", "向着",
    "望着", "看着", "盯着", "听着", "想着", "带着", "领着", "陪着", "跟着",
    "拉着", "扶着", "上见", "下见", "只见", "却见", "忽见", "遥见", "远见",
    "却是", "正是", "乃是", "竟是", "也是", "还是", "都是", "就是",
)

LEAD_TRIM: frozenset[str] = frozenset(
    "对向朝冲见听让把被连跟和与而但却若在从按照这那是都就又还很更最只才便"
    "已将正可能非不也我你他她它其此谁某一给帮替陪问叫唤喊看望盯到识认找等"
    "离走回进出坐站拉扶拍边说请象像带要谢亏"
)
FORCE_LEADING_PREPS: frozenset[str] = frozenset(
    "对从在把被让给跟和与而但却若按照这那是都就又还很更最只才便已将正可能非"
    "不也我你他她它其此谁某一共见听连替陪问叫唤喊看望盯朝冲到识认找等离走"
    "回进出坐站拉扶拍边请象像带要谢亏"
)
TRAIL_TRIM: frozenset[str] = frozenset(
    "的了着过们也都在又就还才便却则之知说道问笑看听想轻缓急突忽手心眼脸"
    "眉口身中里上下前后旁边一不太正地得将反禀喝叹"
)
STRICT_TRAIL_CHARS: frozenset[str] = frozenset(
    "的了着过们也都在又就还才便却则之知说道问笑看听想不一将反禀喝叹地得然而"
)
HARD_STOP_CHARS: frozenset[str] = frozenset(
    "的了着过是在有和与及或也都就还又很更最这那哪个些么吗呢啊吧把被从对为以"
    "而但却所其谁不我你他她它两几半每各怎到"
)
PERSON_FORBIDDEN_TAIL_CHARS: frozenset[str] = frozenset(
    "区市县镇村省厅局署司禀喝叹步拳掌诀峪"
)
NUMERAL_CHARS: frozenset[str] = frozenset("零〇一二三四五六七八九十百千万亿")
MEASURE_CHARS: frozenset[str] = frozenset(
    "个人名位道声次步天年月日时分秒种件把条张座间片层重卷章回节岁斤尺丈里米"
)
MIDDLE_FUNCTION_CHARS: frozenset[str] = frozenset("之以亦若如")
COHESIVE_MIDDLE_FUNCTION_CHARS: frozenset[str] = frozenset("不为其中从与和有")

QUESTION_HE_WORDS: frozenset[str] = frozenset({
    "如何", "为何", "几何", "任何", "奈何", "缘何", "因何", "作何", "是何",
    "有何", "无何", "何人", "何事", "何时", "何处", "何必", "何故", "何苦",
    "何尝", "何况", "何止", "何等", "何方", "何须", "何不", "何曾", "何其",
    "何物", "何去", "何来", "何在", "何用", "何干", "何谓", "何解", "何从",
    "何堪", "何足", "何异", "何妨", "何至于", "何以",
})

ABB_ADVERB_TAILS: frozenset[str] = frozenset({
    "巴巴", "睁睁", "狠狠", "翼翼", "诺诺", "洋洋", "哈哈", "丽丽", "慢慢",
    "默默", "大大", "悄悄", "茫茫", "漆漆", "冰冰", "眯眯", "吞吞", "匆匆",
    "甸甸", "腾腾", "冲冲", "森森", "沉沉", "昏昏", "幽幽", "惶惶", "凄凄",
    "惨惨", "凛凛", "刷刷", "呵呵", "嘿嘿", "嘻嘻", "彤彤", "溜溜", "滋滋",
    "咧咧", "腾腾",
})

TRAILING_TWO_CHAR_STOPS: frozenset[str] = frozenset({
    "自己", "众人", "对方", "平静", "沉默", "点头", "摇头", "起身", "转身",
    "开口", "说道", "问道", "笑道", "冷笑", "苦笑", "微笑", "轻笑", "大笑",
    "低声", "轻声", "沉声", "大声", "失声", "仰头", "警惕", "坚定", "暗暗",
    "连忙", "急忙", "赶紧", "惊讶", "震惊", "疑惑", "诧异", "转头", "扭头",
    "回头", "抬头", "低头", "如此", "自主", "耐烦", "思议", "顿时", "立刻",
    "马上", "不由", "不禁", "微微", "轻轻", "缓缓", "慢慢", "悄悄", "默默",
    "认真", "头疼", "介绍", "固执", "激动", "叹息", "发狠", "乖巧", "颔首",
    "仔细", "谨慎", "冷静", "淡定", "满意", "满足", "得意", "尴尬", "无奈",
    "犹豫", "思索", "沉吟", "苦涩", "悲伤", "愤怒", "欢喜", "高兴", "兴奋", "严厉",
})

STOP_WORDS: frozenset[str] = frozenset({
    "自己", "众人", "对方", "两人", "二人", "三人", "几人", "此人", "那人", "这人",
    "有人", "无人", "大家", "别人", "他人", "旁人", "外人", "来人", "敌人", "对手",
    "他们", "她们", "我们", "你们", "它们", "咱们", "彼此", "各自", "双方", "什么",
    "怎么", "如何", "为何", "哪里", "那里", "这里", "这边", "那边", "此时", "此刻",
    "当时", "如今", "现在", "以后", "以前", "之后", "之前", "刚才", "刚刚", "随后",
    "随即", "接着", "然后", "最后", "终于", "其实", "原来", "结果", "反正", "毕竟",
    "不过", "但是", "然而", "虽然", "因为", "所以", "如果", "要是", "假如", "哪怕",
    "就算", "既然", "只要", "只有", "无论", "不管", "而且", "并且", "甚至", "或者",
    "还是", "只是", "不是", "没有", "不会", "不能", "不用", "不必", "不知", "明白",
    "清楚", "觉得", "感觉", "以为", "认为", "似乎", "仿佛", "好像", "大概", "或许",
    "也许", "应该", "必须", "一定", "肯定", "当然", "自然", "果然", "确实", "实在",
    "真的", "居然", "竟然", "简直", "几乎", "完全", "彻底", "根本", "已经", "曾经",
    "一直", "总是", "经常", "偶尔", "突然", "忽然", "顿时", "立刻", "马上", "连忙",
    "急忙", "赶紧", "不由", "不禁", "微微", "轻轻", "缓缓", "慢慢", "悄悄", "偷偷",
    "静静", "默默", "紧紧", "死死", "狠狠", "直直", "深深", "淡淡", "冷冷", "低声",
    "轻声", "沉声", "大声", "小声", "高声", "悄声", "恭声", "齐声", "冷声", "朗声",
    "厉声", "嘶声", "柔声", "哑声", "轻笑", "微笑", "苦笑", "冷笑", "大笑", "摇头",
    "点头", "沉默", "开口", "说话", "回答", "问道", "说道", "起身", "转身", "抬头",
    "低头", "片刻", "良久", "半晌", "许久", "瞬间", "刹那", "同时", "一边", "一面",
    "重新", "再次", "继续", "开始", "结束", "停止", "少年", "少女", "青年", "中年",
    "老者", "老人", "老头", "老汉", "老妇", "男子", "女子", "男人", "女人", "汉子",
    "大汉", "孩童", "孩子", "小孩", "妇人", "丫头", "小子", "家伙", "东西", "人物",
    "存在", "身影", "背影", "人影", "黑影", "师兄", "师姐", "师弟", "师妹", "师娘",
    "师父", "师尊", "师傅", "师叔", "师伯", "师祖", "徒弟", "弟子", "长老", "掌门",
    "宗主", "门主", "阁主", "殿主", "峰主", "谷主", "观主", "族长", "家主", "少主",
    "圣女", "圣子", "仙子", "仙师", "道长", "道人", "真人", "真君", "散修", "修士",
    "魔修", "妖修", "前辈", "晚辈", "道友", "兄台", "公子", "小姐", "姑娘", "夫人",
    "老爷", "大人", "少爷", "殿下", "陛下", "皇帝", "太后", "皇后", "王爷", "世子",
    "郡主", "公主", "将军", "统领", "士兵", "侍卫", "护卫", "丫鬟", "婢女", "奴才",
    "太监", "大夫", "郎中", "先生", "老板", "掌柜", "伙计", "小二", "客人", "宾客",
    "村民", "百姓", "书生", "秀才", "和尚", "捕快", "官差", "官员", "医生", "护士",
    "病人", "警察", "警官", "队长", "副队", "队员", "局长", "老师", "教授", "博士",
    "院长", "校长", "学生", "同学", "同事", "经理", "总裁", "秘书", "司机", "保镖",
    "保安", "记者", "父亲", "母亲", "爸爸", "妈妈", "爹爹", "娘亲", "爷爷", "奶奶",
    "叔叔", "阿姨", "伯伯", "婶婶", "大叔", "小叔", "大伯", "二叔", "小姨", "大姨",
    "哥哥", "姐姐", "弟弟", "妹妹", "大哥", "二哥", "三哥", "大姐", "小妹", "兄弟",
    "姐妹", "儿子", "女儿", "丈夫", "妻子", "老婆", "老公", "朋友", "好友", "家人",
    "母女", "父子", "夫妻", "夫妇", "兄妹", "姐弟", "护法", "代表", "全身", "浑身",
    "满身", "周身", "金色", "银色", "白色", "黑色", "红色", "蓝色", "绿色", "紫色",
    "黄色", "青色", "灰色", "血色", "暗色", "脸色", "面色", "神色", "神情", "表情",
    "颜色", "厉害", "远方", "前方", "后方", "上方", "下方", "东方", "西方", "南方",
    "北方", "沙发", "茶几", "白痴", "笨蛋", "混蛋", "蠢货", "废物", "垃圾", "傻瓜",
    "微冷", "微寒", "微暖", "微红", "微白", "微沉", "微眯", "微动", "微变", "微皱",
    "遵命", "领命", "得令", "告辞", "失礼", "多谢", "承让", "不敢", "见谅", "抱歉",
    "打扰", "保重", "明月", "烈日", "骄阳", "星辰", "苍穹", "大地", "天空", "云层",
    "乌云", "出口", "入口", "门口", "窗口", "路口", "心中", "心里", "内心", "脑海",
    "意识", "目光", "眼神", "视线", "眉头", "嘴角", "声音", "嗓音", "语气", "话语",
    "话音", "气息", "气势", "灵气", "灵力", "真气", "真元", "修为", "境界", "实力",
    "力量", "光芒", "剑光", "刀光", "火焰", "身体", "身躯", "身子", "双手", "右手",
    "左手", "手指", "拳头", "手掌", "肩膀", "胸口", "后背", "脑袋", "头发", "眼睛",
    "双眸", "瞳孔", "脸上", "面上", "头上", "手中", "手里", "怀里", "怀中", "身上",
    "脚下", "面前", "眼前", "身后", "身旁", "身边", "旁边", "耳边", "周围", "四周",
    "远处", "近处", "空中", "半空", "天上", "地下", "地上", "地面", "房间", "屋里",
    "屋外", "门外", "门内", "窗外", "院子", "大厅", "大殿", "山洞", "洞府", "森林",
    "树林", "山谷", "山峰", "后山", "前山", "江湖", "天下", "世界", "天地", "人间",
    "空间", "时间", "时候", "地方", "位置", "方向", "距离", "速度", "动作", "样子",
    "模样", "事情", "问题", "情况", "消息", "线索", "秘密", "计划", "办法", "方法",
    "机会", "原因", "理由", "目的", "代价", "好处", "危险", "麻烦", "宝物", "法宝",
    "武器", "丹药", "灵石", "药材", "秘籍", "功法", "神通", "法术", "阵法", "符箓",
    "飞剑", "长剑", "衣服", "衣袖", "长袍", "桌子", "椅子", "床上", "茶杯", "手机",
    "电脑", "汽车", "脚步", "呼吸", "心跳", "空气", "阳光", "月光", "星光", "灯光",
    "夜色", "雨水", "风声", "雷声", "天气", "今天", "明天", "昨天", "今夜", "今晚",
    "晚上", "深夜", "清晨", "黄昏", "白天", "夜晚", "不错", "很好", "没事", "不好",
    "不行", "可以", "是的", "好的", "谢谢", "请问", "放心", "小心", "别动", "住手",
    "站住", "闭嘴", "快走", "快跑", "救命", "一旁", "一起", "一同", "一道", "一直",
    "一样", "一般", "一切", "所有", "全部", "整个", "半个", "几个", "多个", "两个",
    "三个", "唯一", "第一", "第二", "第三", "略作", "稍作", "思考", "犹豫", "思索",
    "沉吟", "喃喃", "自语", "暗暗", "顺便", "随便", "难怪", "幸好", "还好", "可惜",
    "真是", "倒是", "干脆", "索性", "勉强", "故意", "特意", "专门", "顺手", "随手",
    "亲手", "亲自", "单独", "独自", "互相", "相互", "人类", "地球", "宇宙", "太阳",
    "文明", "历史", "科学", "物理", "研究", "实验", "系统", "数据", "信息", "信号",
    "网络", "程序", "软件", "公司", "政府", "国家", "社会", "组织", "机构", "军方",
    "基地", "中心", "部门", "单位", "会议", "报告", "文件", "资料", "任务", "行动",
    "工作", "生活", "生命", "死亡", "未来", "过去", "真相", "事实", "现实", "梦想",
    "希望", "恐惧", "愤怒", "惊讶", "震惊", "疑惑", "困惑", "好奇", "兴奋", "紧张",
    "担心", "害怕", "无奈", "失望", "满意", "满足", "高兴", "开心", "难过", "伤心",
    "痛苦", "平静", "冷静", "严肃", "认真", "仔细", "简单", "复杂", "普通", "特殊",
    "奇怪", "诡异", "神秘", "可怕", "恐怖", "强大", "弱小", "重要", "关键", "主要",
    "基本", "正常", "异常", "明显", "模糊", "巨大", "微小", "漫长", "短暂", "年轻",
    "年老", "熟悉", "陌生", "安全", "自由", "命运", "意义", "价值", "关系", "影响",
    "变化", "发展", "过程", "状态", "程度", "范围", "条件", "环境", "气氛", "道门",
    "仙门", "宗门", "魔门", "正道", "魔道", "妖族", "人族", "魔族", "鬼族", "龙族",
    "武者", "凡人", "序列", "非凡", "神明", "天使", "恶魔", "怪物", "老道", "贫道",
    "在下", "老夫", "老朽", "本座", "本尊", "本王", "本官", "本宫", "小人", "奴婢",
    "属下", "卑职", "阁下", "诸位", "各位", "列位", "众位", "二位", "三位", "几名",
    "数名", "多名", "一名", "两名", "三名", "那名", "这名", "那个", "这个", "那些",
    "这些", "某种", "那种", "这种", "任何", "其他", "其余", "另外", "左右", "上下",
    "前后", "内外", "东西", "南北", "知道", "笑着", "说着", "看着", "听着", "想着",
    "安抚", "安慰", "安定", "平安", "平常", "平稳", "平时", "常见", "常人", "从来",
    "公平", "公正", "公开", "高大", "高低", "高亮", "光明", "光亮", "光滑", "白光",
    "金光", "红光", "青光", "黑光", "冷光", "寒光", "古怪", "古老", "古代", "温和",
    "温柔", "温暖", "寒冷", "冰冷", "冷漠", "冷淡", "江山", "山林", "花草", "木头",
    "石头", "黄金", "白银", "金钱", "文雅", "文章", "文字", "武功", "武力", "武艺",
    "马车", "马上", "龙吟", "风云", "风雨", "风雪", "雷电", "雷霆", "蓝天", "白云",
    "青山", "绿水", "万里", "千里", "百年", "十年", "千年", "万年", "皇上", "丞相",
    "太傅", "尚书", "侍郎", "知府", "县令", "巡抚", "钦差", "总督", "国师", "太子",
    "皇子", "娘娘", "贵妃", "嫔妃", "王妃", "夫君", "相公", "祖母", "祖父", "外公",
    "外婆", "表哥", "表姐", "表妹", "表弟", "嫂子", "姐夫", "妹夫", "姑姑", "姑父",
    "舅舅", "舅妈", "岳父", "岳母", "婆婆", "公公", "宿主", "玩家", "主播", "裁判",
    "教练", "解说", "粉丝", "网友", "舰长", "船长", "副官", "参谋", "司令", "团长",
    "营长", "连长", "排长", "班长", "首长", "长官", "元帅", "教官", "神父", "主教",
    "牧师", "骑士", "法师", "巫师", "爵士", "伯爵", "公爵", "侯爵", "子爵", "男爵",
    "村长", "药师", "卫兵", "石像", "失声", "宣纸", "爸妈", "父母", "家长", "成功",
    "失败", "解释", "家庙", "坚定", "老实", "哈哈", "呵呵", "嘿嘿", "平日", "后面",
    "前面", "里面", "外面", "包里", "警惕", "冷汗", "束缚", "仰头", "货郎", "家里",
    "房里", "安静", "起来", "闻言", "老大", "发现", "直接", "小小", "下去", "下来",
    "后来", "干净", "吩咐", "双眼", "方面", "游戏", "安排", "大叫", "高手", "上来",
    "房门", "家族", "相信", "相比", "小厮", "毕业", "转头", "悠悠", "小鬼", "管事",
    "应付", "解决", "试探", "成员", "经脉", "经商", "古墓", "水面", "后退", "大吃",
    "没错", "干嘛", "房子", "武林", "高明", "大喝", "大喜", "路边", "前走", "当即",
    "重重", "淡定", "家中", "包裹", "高高", "甘心", "恭敬", "时刻", "庞大", "诧异",
    "焦急", "后者", "大怒", "双目", "大门", "包围", "感慨", "说罢", "阴阳", "强硬",
    "阴气", "扭头", "石板", "如此", "元素", "传音", "风暴", "提醒", "势力", "凌厉",
    "张口", "强行", "斟酌", "时机", "轰隆", "闻声", "沙哑", "封印", "心路", "钱袋",
    "枯骨", "金身", "女士", "房东", "上去", "大骂", "郑重", "冷不防", "冷不丁",
    "殷勤", "谨慎", "庄丁", "高声", "大白天", "牧羊犬", "大咧咧", "副院长",
    "实习生", "大吼", "后视镜", "双眼睛", "双手剑", "屠龙刀", "山羊胡", "山羊头",
    "父王", "母后", "母妃", "皇兄", "皇姐", "皇弟", "皇妹", "明眸", "大宝贝",
    "少林派", "圣子", "太子", "皇子", "世子", "掌门人", "副掌院",
    "少年人", "中年人", "老年人", "年轻人", "小姑娘", "大姑娘", "老夫人", "大夫人",
    "二夫人", "大少爷", "大小姐", "二小姐", "二少爷", "老太爷", "老太太", "教书先生",
    "黑衣人", "白衣人", "中年男子", "青年男子", "白衣女子", "黑衣男子", "灰衣老者",
    "绿衣少女", "大师兄", "二师兄", "三师兄", "小师弟", "小师妹", "大师姐", "二师姐",
    "掌门师兄", "精神病", "精神病院", "老天爷", "老天", "上天", "阎王", "鬼魂",
    "男老师", "女老师", "老前辈", "老先生", "老大人", "老太婆", "老家伙", "小家伙",
}) | QUESTION_HE_WORDS

ALNUM_STOP_WORDS: frozenset[str] = frozenset({
    "http", "https", "www", "com", "net", "org", "cn", "html", "htm", "php",
    "jsp", "asp", "script", "function", "var", "let", "const", "return", "null",
    "true", "false", "undefined", "nbsp", "amp", "quot", "div", "span", "href",
    "src", "onclick", "document", "window", "vip", "svip", "app", "ok", "ps",
    "id", "qq", "pk", "hp", "mp", "xp", "exp", "lv", "npc", "boss", "bgm", "cg",
    "op", "ed", "tv", "pc", "usb", "cpu", "led", "wifi", "ai", "vr", "ar", "ui",
    "ux", "api", "sdk", "url", "ios", "mac", "win", "pdf", "txt", "jpg", "png",
    "gif", "mp3", "mp4", "kg", "km", "cm", "mm", "dm", "mg", "ml", "hz", "khz",
    "mhz", "ghz", "mb", "gb", "kb", "tb", "ms", "am", "pm", "fps", "dpi", "mvp",
    "ssr", "sr", "ur", "pvp", "pve", "max", "min", "no", "btw", "etc", "vs",
    "iq", "eq", "dna", "rna", "atm", "ceo", "cto", "cfo", "coo", "hr", "pr",
    "it", "ktv", "mv", "cd", "dvd", "gps", "cctv", "nba", "cba", "lol", "rpg",
    "mmorpg", "slg", "moba", "ent", "per", "loc", "org",
    "the", "and", "for", "are", "but", "not", "you", "with", "this", "that",
    "from", "have", "one", "all", "what", "when", "where", "who", "why", "how",
    "yes", "she", "her", "his", "him", "its", "our", "out", "off", "way", "man",
    "day", "get", "got", "can", "will", "just", "like", "time", "know", "take",
    "see", "come", "over", "back", "only", "into", "your", "than", "then", "them",
    "some", "more", "very", "good", "well", "love", "life", "best", "last", "long",
    "make", "much", "most", "even", "also", "such", "here", "need", "want", "say",
    "said", "told", "look", "down", "chapter", "page", "index", "loading", "error",
    "alert", "console", "log", "push", "ii", "iii", "iv", "vi", "vii", "viii",
    "ix", "xi", "xii", "xx",
})

GENERIC_LOC_ORG_WORDS: frozenset[str] = frozenset({
    "宗门", "山门", "仙门", "魔门", "道门", "大门", "房门", "后门", "前门", "城门",
    "石门", "木门", "铁门", "出门", "进门", "开门", "关门", "上门", "敲门", "守门",
    "衙门", "脑门", "命门", "法门", "玄门", "佛门", "名门", "寒门", "豪门", "旁门",
    "偏门", "暗门", "侧门", "正门", "同门", "师门", "内门", "外门", "入门", "部门",
    "窍门", "专门", "他们", "我们", "你们", "人们", "山谷", "山峰", "山村", "小镇",
    "村庄", "城市", "城镇", "大殿", "偏殿", "宫殿", "正殿", "主殿", "宝殿", "神殿",
    "佛殿", "金殿", "皇殿", "王殿", "内殿", "外殿", "后殿", "前殿", "书院", "学院",
    "医院", "法院", "院子", "前院", "后院", "庭院", "小院", "大院", "别院", "外院",
    "内院", "东院", "西院", "南院", "北院", "住院", "出院", "入院", "房间", "府邸",
    "洞府", "官府", "王府", "政府", "基地", "协会", "社会", "公司", "小山", "大山",
    "高山", "荒山", "深山", "青山", "后山", "前山", "半山", "悬崖", "山崖", "深渊",
    "海岛", "小岛", "国家", "全国", "王国", "帝国", "王朝", "皇朝", "朝廷", "外国",
    "出国", "回国", "建国", "灭国", "亡国", "叛国", "爱国", "天国", "中国", "美国",
    "英国", "法国", "德国", "日本", "韩国", "俄国", "家族", "宗族", "氏族", "世家",
    "人族", "妖族", "魔族", "鬼族", "龙族", "族群", "民族", "大家", "人家", "家里",
    "家中", "家人", "回家", "世界", "天下", "人间", "天地", "地方", "空间", "时间",
    "时候", "县城", "省城", "京城", "皇城", "王城", "都城", "古城", "大城", "小城",
    "内城", "外城", "主城", "边城", "满城", "全城", "出城", "进城", "入城", "回城",
    "攻城", "守城", "破城", "围城", "屠城", "倾城", "连城", "同城", "本城", "老城",
    "新城", "大海", "湖水", "河水", "江水", "海岸", "海面", "湖面", "河面", "海底",
    "山顶", "山腰", "山脚", "山下", "山上", "山林", "森林", "树林", "大道", "街道",
    "小道", "道路", "大街", "小街", "老街", "长街", "满街", "上街", "逛街", "过街",
    "广场", "市场", "商场", "集团", "银行", "学校", "校园", "教室", "班级", "部队",
    "军队", "士兵", "大会", "误会", "体会", "领会", "理会", "聚会", "约会", "宴会",
    "盛会", "商会", "工会", "教会", "公会", "帮会", "盟会", "法会", "学会", "晚会",
    "舞会", "不会", "就会", "也会", "还会", "才会", "一会", "开会", "散会", "委员会",
    "研究院", "科学院", "研究所", "实验室", "办公室", "会议室", "公安局", "派出所",
    "司令部", "精神病院", "幼儿园", "火车站", "飞机场", "电视台", "俱乐部", "大局",
    "全局", "结局", "僵局", "残局", "破局", "布局", "出局", "入局", "终局", "上司",
    "官司", "侍卫", "护卫", "守卫", "保卫", "防卫", "自卫", "门卫", "警卫", "前卫",
    "后卫", "中卫", "暗卫", "影卫", "大楼", "高楼", "酒楼", "茶楼", "青楼", "塔楼",
    "钟楼", "鼓楼", "城楼", "阁楼", "上楼", "下楼", "进楼", "出楼", "幽谷", "深谷",
    "低谷", "峡谷", "河谷", "领域", "区域", "地域", "海域", "空域", "疆域", "异域",
    "外域", "圣域", "神域", "魔域", "鬼域", "星域", "星球", "星系", "大陆", "位面",
    "秘境", "遗迹", "小山村", "小城镇", "大城市", "老百姓", "不知道", "不可能", "没什么",
    "没关系", "忍不住", "不由得", "为什么", "怎么样", "事实上", "实际上", "小阁楼",
    "大院子", "城门口", "山脚下", "大殿内", "大殿中", "客厅", "卧室", "厨房", "书房",
    "厢房", "偏房", "正房", "客房", "病房", "牢房", "茅屋", "木屋", "石屋", "小楼",
    "阁老", "内阁", "总管", "分舵", "总部", "分部", "分院", "总院", "山脉", "山岭",
    "海港", "海湾", "海岛", "岛屿", "大河", "小河", "大江", "江河", "湖泊", "小溪",
    "溪流", "荒漠", "沙漠", "草原", "戈壁", "平原", "盆地", "高原", "城镇", "乡村",
    "村落", "村子", "屯子", "集市", "坊市", "夜市", "鬼市", "黑市", "茶馆", "酒馆",
    "客栈", "旅馆", "宾馆", "酒店", "饭店", "商店", "店铺", "药铺", "书店", "大厦",
    "小区", "住宅", "别墅", "庄园", "农庄", "山庄", "宅院", "府衙", "县衙", "衙门",
    "皇宫", "王宫", "宫廷", "深宫", "冷宫", "后宫", "东宫", "寝宫", "神庙", "寺庙",
    "古刹", "道观", "观音", "高塔", "宝塔", "石塔", "山洞", "石洞", "溶洞", "树洞",
    "地洞", "地牢", "天牢", "大牢", "监狱", "看守所", "拘留所", "大军", "敌军", "友军",
    "叛军", "援军", "孤军", "全军", "三军", "禁军", "边军", "海军", "陆军", "空军",
    "将军", "大将", "主将", "副将", "偏将", "女将", "老将", "猛将", "神将", "天将",
    "魔将", "鬼将", "战将", "名将", "小将", "将领", "军团", "兵团", "师团", "战队",
    "小队", "大队", "中队", "分队", "卫队", "团队", "舰队", "船队", "车队", "商队",
    "马队", "队伍", "联军", "同盟", "联盟", "仙盟", "魔盟", "商盟", "武盟", "妖盟",
    "黑帮", "大帮", "小帮", "丐帮", "邪教", "魔教", "圣教", "正教", "宗教", "国教",
    "道教", "佛教", "神教", "血教", "祖师", "老祖", "宗师", "正宗", "祖宗", "大宗",
    "小宗", "本宗", "贵宗", "名宗", "仙宗", "魔宗", "剑宗", "刀宗", "枪宗", "丹宗",
    "器宗", "阵宗", "符宗", "鬼宗", "尸宗", "血宗", "妖宗", "流派", "门派", "大派",
    "小派", "正派", "邪派", "名派", "反派", "党派", "学派", "本派", "贵派", "两派",
    "各派", "诸派", "一派", "气派", "做派", "作风", "天界", "仙界", "魔界", "妖界",
    "鬼界", "冥界", "神界", "灵界", "凡界", "下界", "上界", "外界", "内界", "各界",
    "万界", "三界", "六界", "境界", "眼界", "地界", "交界", "结界", "阵界", "星界",
    "异界", "虚界", "幻界", "梦界", "新闻", "报道", "公告", "发布会", "记者会",
    "运动会", "研讨会", "演唱会", "董事会", "股东会", "学生会", "居委会", "村委会",
    "组委会", "红十字会", "老地方", "新地方", "好地方", "什么地方", "居民楼", "教学楼",
    "办公楼", "宿舍楼", "写字楼", "综合楼", "实验楼", "公寓楼", "家属楼", "筒子楼",
    "丘陵地区", "山区", "地区", "郊区", "市区", "新区", "老区", "景区", "园区", "战区",
    "军区", "矿区", "灾区", "禁区", "盲区", "误区", "新区", "片区", "学区", "社区",
    "饲养区", "风景区", "工业区", "商业区", "住宅区", "生活区", "核心区", "缓冲区",
    "地方医院", "人民医院", "中心医院", "第一医院", "附属医院", "综合医院", "精神医院",
    "种子世界", "精神世界", "现实世界", "虚拟世界", "内心世界", "魔法世界", "修仙世界",
    "中等学府", "高等学府", "顶级学府", "知名学府", "饲养基地", "秘密基地", "军事基地",
    "训练基地", "生产基地", "研发基地", "航天基地", "空军基地", "海军基地", "后勤基地",
    "国公府", "侯爷府", "将军府", "宰相府", "丞相府", "尚书府", "侍郎府", "太傅府",
    "王爷府", "亲王府", "世子府", "公主府", "郡主府", "城主府", "宗主府", "族长府",
    "知府", "县府", "首府", "学府", "幕府", "洞天福地", "日军", "美军", "国军", "友军",
    "国民党军", "八路军", "新四军", "解放军", "红军", "皇军", "伪军",
    "知县", "县令", "知府", "工作室", "中介公司", "没落贵族", "帝国贵族", "黑人护卫",
    "咖啡馆", "图书馆", "体育馆", "博物馆", "美术馆", "大使馆", "领事馆", "纪念馆",
    "展览馆", "殡仪馆", "游泳馆", "健身馆", "游击区", "巍峨青山",
    "副掌院", "文明世界", "星辰大海", "圣子派",
})

GENERIC_LOC_ORG_PREFIX_FRAGMENTS: frozenset[str] = frozenset({
    "老式", "新式", "大型", "小型", "中型", "巨型", "微型", "普通", "高级", "低级",
    "初级", "中级", "高级", "顶级", "中等", "高等", "初等", "地方", "本地", "外地",
    "公共", "私人", "民用", "军用", "官方", "民间", "秘密", "公开", "独立", "联合",
    "饲养", "种植", "生产", "加工", "制造", "实验", "研究", "训练", "教学", "办公",
    "居民", "住宅", "商业", "工业", "农业", "军事", "科技", "文化", "教育", "卫生",
    "医疗", "交通", "金融", "旅游", "娱乐", "体育", "丘陵", "平原", "山地", "森林",
    "沙漠", "海洋", "宇宙", "虚空", "混沌", "精神", "现实", "虚拟", "未知", "神秘",
    "古老", "破旧", "荒废", "繁华", "热闹", "偏僻", "遥远", "附近", "周边", "周围",
})

# ---------------------------------------------------------------------------
# Compiled patterns (portable to java.util.regex.Pattern / Kotlin Regex)
# ---------------------------------------------------------------------------

_SUBJ_VERBS = (
    "说道|笑道|冷笑道|沉声道|轻声道|低声道|问道|叹道|喝道|喊道|怒道|叫道|答道|回道|"
    "喃喃道|解释道|提醒道|吩咐道|回应道|反问道|追问道|惊呼道|苦笑道|淡淡道|微笑道|"
    "朗声道|开口道|缓缓道|继续道|补充道|打断道|"
    "道：|说：|问：|笑：|喊：|叫：|叹：|道“|说“|问“|笑“|喝“|叹“|说，\"|说，“|"
    "道，|笑了一声|叹了口气|摇了摇头|点了点头|皱了皱眉|皱眉|眉头一皱|眉头微皱|"
    "挑了挑眉|微微一愣|微微一笑|微微点头|淡淡一笑|脸色一变|脸色微变|神色一变|面色一变|"
    "目光微沉|目光一凝|嘴角微扬|心中一动|心中暗道|心里暗道|深吸一口气|摆了摆手|"
    "笑了笑|愣了一下|沉默了|沉默片刻|闻言|见状|冷哼一声|抱拳|拱手|站起身|转过身|"
    "抬起头|低下头|睁开眼|眯起眼|看向|望向|望着|盯着|看着|瞥了|扫了|瞪了|接过|收起|"
    "握紧|掏出|取出|拔出|祭出|拍了拍|拉住|走上前|走了过来|走了过去|"
    "的目光|的眼神|的眉头|的嘴角|的脸上|的脸色|的神色|的声音|的身影|的手中|的心中|的心里|的脑海"
)

_OBJ_PREPS = (
    "看着|望着|盯着|瞥了|瞪了|拉住|扶起|拍了拍|打量着|询问|告诉|提醒|递给|交给|"
    "冲着|朝着|对着|看向|望向|对|向|朝|冲|问|唤|叫|喊|帮|替|陪|跟|被|让|将|把"
)

_PUNCT_BREAK = r"(?:$|[，。！？、；：“”‘’（）【】《》「」『』\s,.\-!?:])"

SUBJ_PATTERN = re.compile(rf"([\u4e00-\u9fff]{{2,5}})(?=(?:{_SUBJ_VERBS}))")
OBJ_PATTERN = re.compile(
    rf"(?:{_OBJ_PREPS})([\u4e00-\u9fff]{{2,4}})(?={_PUNCT_BREAK}|[的说问道笑也都在又就还便才])"
)
VOC_PATTERN = re.compile(r"[“「『]([\u4e00-\u9fff]{2,4})[，！、]")

_HONORIFIC_ALTS = "|".join(re.escape(s) for s in HONORIFIC_SUFFIXES)
HONORIFIC_PATTERN = re.compile(rf"([\u4e00-\u9fff]{{1,5}})({_HONORIFIC_ALTS})")

_SHORT_TITLE_ALTS = "|".join(re.escape(s) for s in SHORT_TITLE_SURNAME_SUFFIXES)
SHORT_TITLE_PATTERN = re.compile(
    rf"(?<![\u4e00-\u9fff])([\u4e00-\u9fff](?:{_SHORT_TITLE_ALTS}))(?={_PUNCT_BREAK}|[的说问道笑也都在又就还便才])"
)

ALNUM_NAME_PATTERN = re.compile(
    r"(?<![A-Za-z0-9_./:-])([A-Z][A-Za-z0-9_-]{1,15})(?![A-Za-z0-9_./:-])"
)

# Locations & Orgs (capture generous prefix so boundary-char splitting is clean!)
_LOC_LONG_SUFFIXES = (
    "星系|星域|星球|大陆|位面|秘境|遗迹|广场|大厦|小区|酒店|别墅|山庄|庄园|"
    "山脉|森林|湖泊|沙漠|草原|盆地|高原|海峡|半岛|港口|渡口|遗址|分舵"
)
_LOC_SINGLE_SUFFIXES = "城镇村郡州省域界洲国岛港湾山峰岭谷崖渊海湖江河关乡县市区街巷殿阁楼府馆亭塔"
LOC_PATTERN = re.compile(
    rf"([\u4e00-\u9fff]{{1,8}}(?:{_LOC_LONG_SUFFIXES})|[\u4e00-\u9fff]{{2,8}}[{_LOC_SINGLE_SUFFIXES}])"
)

_ORG_LONG_SUFFIXES = (
    "宗门|道宗|剑宗|魔宗|仙宗|圣宗|神宗|学院|研究院|科学院|研究所|实验室|"
    "事务所|俱乐部|委员会|派出所|公安局|出版社|电视台|航空公司|"
    "协会|公会|商会|教会|帮会|盟会|集团|银行|舰队|基地|战队|军团|兵团|"
    "佣兵团|骑士团|冒险团|海贼团|猎人团|帝国|王国|王朝|朝廷|世家|皇朝|医院|镖局"
)
_ORG_SINGLE_SUFFIXES = "宗派盟帮局司卫院堂社署族"
ORG_PATTERN = re.compile(
    rf"([\u4e00-\u9fff]{{1,8}}(?:{_ORG_LONG_SUFFIXES})|[\u4e00-\u9fff]{{2,8}}[{_ORG_SINGLE_SUFFIXES}])"
)
ORG_CTX_SUFFIX_PATTERN = re.compile(
    r"(?:加入|拜入|出自|创立|掌管|投靠|身为|乃是|灭了)([\u4e00-\u9fff]{2,5}[门教帮会派宗团])(?="
    + _PUNCT_BREAK
    + r"|[的弟子长老门主掌门教主帮主会长团长人中下内])"
)

LOC_PREFIX_TRIGGERS = re.compile(r"(?:来到|前往|抵达|位于|回到|进入|走出|离开|逃往|赶往|坐落于?)")
ORG_PREFIX_TRIGGERS = re.compile(r"(?:加入|拜入|出自|创立|掌管|投靠|身为|所属)")

_LOC_ORG_BREAK_CHARS: frozenset[str] = frozenset(
    "的了着过是在有和与及或到去来回进出入离往朝向把被让将给从对为于"
    "这那某其全满整半各每零〇一二三四五六七八九十百千万亿几多数字级"
    "座片块条根张栋幢间所家个只色种类别打搬绕开关拆买租占"
    "逃跑飞走吃喝坐站躺看听望盯说讲问答笑哭叫喊见登爬踏"
)
_LOC_ORG_HARD_CHARS: frozenset[str] = frozenset(
    "的了着过是在有和与及或也都就还又很更最这那哪个些么吗呢啊吧把被从对为以"
    "而但却所其谁不我你他她它两几半每各怎到打搬绕吃喝做"
)
_URL_OR_CODE_RE = re.compile(r"(?i)(?:https?://|www\.|function\(|</?\w+|;\s*$|\bvar\b|\bconst\b)")


@dataclass(frozen=True)
class EntityCatalog:
    """Extracted entity inventory and span->slot mapping."""

    persons: tuple[str, ...]
    locations: tuple[str, ...]
    orgs: tuple[str, ...]
    entity_to_tag: dict[str, str]
    counts: dict[str, int]


def _is_cjk(ch: str) -> bool:
    return "\u4e00" <= ch <= "\u9fff"


def _has_compound_surname(s: str) -> bool:
    return len(s) >= 3 and any(s.startswith(cs) for cs in COMPOUND_SURNAMES)


def _has_honorific_suffix(s: str) -> bool:
    return len(s) >= 3 and any(s.endswith(suf) for suf in HONORIFIC_SUFFIXES)


def _is_generic_realm_noun(s: str) -> bool:
    if s in REALM_PREFIXES:
        return True
    return len(s) >= 3 and s[-1] in ("期", "境", "层", "重", "阶") and s[:-1] in REALM_PREFIXES


def _is_generic_realm_honorific(s: str) -> bool:
    if s in STOP_WORDS or len(s) < 3:
        return False
    for suf in HONORIFIC_SUFFIXES:
        if s.endswith(suf):
            prefix = s[: -len(suf)]
            if prefix in REALM_PREFIXES:
                return True
            if len(prefix) >= 2 and prefix[-1] in ("期", "境") and prefix[:-1] in REALM_PREFIXES:
                return True
    return False


def _strip_left_phrases(s: str, min_rem: int = 2) -> str:
    changed = True
    while changed and len(s) > min_rem:
        changed = False
        for pref in LEFT_PHRASE_TRIMMERS:
            if s.startswith(pref) and len(s) - len(pref) >= min_rem:
                s = s[len(pref) :]
                changed = True
                break
    return s


def _clean_honorific_match(prefix_raw: str, suffix: str) -> str | None:
    """Clean `prefix_raw` + `suffix` strictly so verbs/modifiers don't stick."""
    p = _strip_left_phrases(prefix_raw.strip(), min_rem=1)
    while len(p) >= 2 and (p[0] in LEAD_TRIM or p[0] in HARD_STOP_CHARS):
        p = p[1:]
    if not p or p in GENERIC_TITLE_PREFIXES or p in REALM_PREFIXES:
        return None
    if len(p) == 1 and p in "位名个请找待听免家比大老小上下前后男女左右同常由":
        return None
    if any(ch in HARD_STOP_CHARS or ch in NUMERAL_CHARS for ch in p):
        return None
    if suffix in STRICT_SURNAME_HONORIFICS:
        if len(p) >= 3 and any(p.endswith(cs) for cs in COMPOUND_SURNAMES):
            for cs in COMPOUND_SURNAMES:
                if p.endswith(cs):
                    p = cs
                    break
        elif len(p) == 2 and _has_compound_surname(p + suffix[0]):
            pass
        elif p[0] in SURNAMES and len(p) <= 2:
            pass
        elif len(p) >= 2 and p[-1] in SURNAMES and p[:-1] in GENERIC_TITLE_PREFIXES:
            p = p[-1]
        elif len(p) >= 2 and p[0] not in SURNAMES:
            trimmed = None
            for i in range(1, len(p)):
                sub = p[i:]
                if sub in GENERIC_TITLE_PREFIXES:
                    continue
                if (len(sub) in (1, 2) and sub[0] in SURNAMES) or any(sub.startswith(cs) for cs in COMPOUND_SURNAMES):
                    trimmed = sub
                    break
            if trimmed is None:
                return None
            p = trimmed
        else:
            return None
    else:
        if len(p) > 2 and not any(p.startswith(cs) for cs in COMPOUND_SURNAMES):
            p = p[-2:]
        if p in GENERIC_TITLE_PREFIXES or p in REALM_PREFIXES or p in STOP_WORDS:
            return None
        if len(p) == 1 and p not in SURNAMES and p not in AFFIX_NAME_CHARS:
            return None
        if len(p) >= 2 and (p[0] in GENERIC_TITLE_PREFIXES or p[1:] in STOP_WORDS):
            return None

    full = p + suffix
    if p in GENERIC_TITLE_PREFIXES or p in STOP_WORDS:
        return None
    if full in STOP_WORDS or full in GENERIC_LOC_ORG_WORDS or _is_generic_realm_honorific(full):
        return None
    if any(full.startswith(gp) and gp != p for gp in GENERIC_TITLE_PREFIXES if len(gp) >= 2):
        return None
    return full


def _clean_person_candidate(raw: str) -> str | None:
    s = _strip_left_phrases(raw.strip())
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

    # Only trim a leading char of a 4-char match if it's a grammatical lead char
    if len(s) == 4 and s[0] in LEAD_TRIM and not _has_compound_surname(s) and not _has_honorific_suffix(s):
        s = s[1:]

    if not (2 <= len(s) <= 5):
        return None
    if s in STOP_WORDS or s in GENERIC_LOC_ORG_WORDS or s in TRAILING_TWO_CHAR_STOPS:
        return None
    if s[-1] in PERSON_FORBIDDEN_TAIL_CHARS:
        return None
    if _is_generic_realm_honorific(s) or _is_generic_realm_noun(s):
        return None
    if len(s) >= 3 and (s[-2:] in TRAILING_TWO_CHAR_STOPS or s[1:] in STOP_WORDS):
        return None
    if "羊头" in s:
        return None
    if len(s) == 3 and s[1] == s[2]:
        if s[1:] in ABB_ADVERB_TAILS or s[1] in HARD_STOP_CHARS or s[1] == "何":
            return None
        if s[0] not in SURNAMES and s[0] not in AFFIX_NAME_CHARS and not _has_honorific_suffix(s):
            return None
    if "何" in s and (s in QUESTION_HE_WORDS or s[0] != "何"):
        return None
    if any(ch in HARD_STOP_CHARS for ch in s):
        allowed_mid = (
            len(s) == 3
            and s[0] in SURNAMES
            and (s[1] in MIDDLE_FUNCTION_CHARS or s[1] in COHESIVE_MIDDLE_FUNCTION_CHARS)
            and s[2] not in HARD_STOP_CHARS
        )
        if not allowed_mid:
            return None
    if any(ch in NUMERAL_CHARS for ch in s):
        if s[0] in NUMERAL_CHARS or s[-1] in MEASURE_CHARS:
            return None
        if not (len(s) == 3 and s[0] in SURNAMES):
            return None
    return None if (s in STOP_WORDS or len(s) < 2) else s


def _looks_like_person_name(s: str, frame_chapters: int, frame_hits: int) -> bool:
    if len(s) in (2, 3) and s[0] in SURNAMES:
        return True
    if len(s) in (3, 4) and _has_compound_surname(s):
        return True
    if len(s) in (3, 4, 5) and _has_honorific_suffix(s):
        return True
    if 2 <= len(s) <= 4 and sum(1 for ch in s if ch in TRANSLIT_CHARS) >= max(2, len(s) - 1):
        return True
    if len(s) == 2 and s[0] in AFFIX_NAME_CHARS and frame_hits >= 2:
        return True
    if len(s) in (2, 3) and frame_chapters >= 2 and frame_hits >= 3:
        return True
    if len(s) in (2, 3) and frame_hits >= 4:
        return True
    return False


def _count_occurrences(text: str, needle: str, is_ascii: bool = False) -> int:
    if not needle or len(text) < len(needle):
        return 0
    if not is_ascii:
        return text.count(needle)
    count = 0
    start = 0
    nlen = len(needle)
    tlen = len(text)
    while True:
        idx = text.find(needle, start)
        if idx < 0:
            break
        end = idx + nlen
        left_ok = idx == 0 or not (text[idx - 1].isalnum() or text[idx - 1] == "_")
        right_ok = end == tlen or not (text[end].isalnum() or text[end] == "_")
        if left_ok and right_ok:
            count += 1
        start = end
    return count


def _requires_middle_cohesion(s: str) -> bool:
    return (
        len(s) == 3
        and s[0] in SURNAMES
        and s[1] in COHESIVE_MIDDLE_FUNCTION_CHARS
        and s[2] not in HARD_STOP_CHARS
    )


def _has_middle_function_cohesion(candidate: str, texts: Sequence[str], total_hits: int) -> bool:
    if not _requires_middle_cohesion(candidate):
        return True
    if total_hits < 2:
        return False
    xy = candidate[:2]
    yz = candidate[1:]
    cjk_before_yz = 0
    cjk_after_xy = 0
    for txt in texts:
        tlen = len(txt)
        pos = 1
        while True:
            idx = txt.find(yz, pos)
            if idx < 0:
                break
            if _is_cjk(txt[idx - 1]):
                cjk_before_yz += 1
            pos = idx + 1
        pos = 0
        max_start = tlen - 3
        while pos <= max_start:
            idx = txt.find(xy, pos)
            if idx < 0 or idx > max_start:
                break
            if _is_cjk(txt[idx + 2]):
                cjk_after_xy += 1
            pos = idx + 1
    if cjk_before_yz < total_hits or cjk_after_xy < total_hits:
        return False
    return (total_hits / cjk_before_yz) >= 0.60 and (total_hits / cjk_after_xy) >= 0.60


def _clean_loc_org(raw: str, min_len: int = 3) -> str | None:
    """Split at the rightmost boundary/verb/classifier char before the suffix."""
    s = raw.strip()
    cut_pos = -1
    for i in range(len(s) - min_len + 1):
        if s[i] in _LOC_ORG_BREAK_CHARS:
            cut_pos = i
    if cut_pos >= 0:
        s = s[cut_pos + 1 :]
    s = _strip_left_phrases(s)
    if len(s) >= 4 and s[0] in ("上", "下"):
        s = s[1:]
    if not (min_len <= len(s) <= 7):
        return None
    if s.endswith(("世界", "大海", "贵族", "护卫", "公司")):
        return None
    if s.endswith("国") and len(s) >= 3 and s[-3] in SURNAMES and s[-2] in "志建卫振保忠荣庆富文武成安康德明光华俊杰强伟勇军民海山":
        return None
    if len(s) >= 4 and s.startswith(("副团长", "副连长", "副营长", "副师长", "团长", "连长", "营长")):
        return None
    if s in GENERIC_LOC_ORG_WORDS or s in STOP_WORDS or _is_generic_realm_noun(s):
        return None
    if any(ch in _LOC_ORG_HARD_CHARS or ch in NUMERAL_CHARS for ch in s):
        return None
    if any(s.startswith(frag) for frag in GENERIC_LOC_ORG_PREFIX_FRAGMENTS):
        return None
    if len(s) == 3 and s[0] in ("大", "小", "老", "新", "某", "本", "该", "贵", "各", "前", "后", "内", "外", "满", "全", "半", "上", "下"):
        return None
    return s


def extract_entities(
    texts: Sequence[str],
    context_texts: Sequence[str] = (),
) -> EntityCatalog:
    """Extract high-confidence PER, LOC, and ORG spans across texts + context."""
    all_texts = [t for t in (*context_texts, *texts) if t and t.strip()]
    if not all_texts:
        return EntityCatalog((), (), (), {}, {})

    frame_hits: Counter[str] = Counter()
    frame_doc_sets: dict[str, set[int]] = defaultdict(set)
    alnum_hits: Counter[str] = Counter()

    for doc_idx, txt in enumerate(all_texts):
        for pat, weight in (
            (SUBJ_PATTERN, 2),
            (OBJ_PATTERN, 1),
            (VOC_PATTERN, 1),
            (SHORT_TITLE_PATTERN, 1),
        ):
            for m in pat.finditer(txt):
                cand = _clean_person_candidate(m.group(1))
                if not cand:
                    continue
                if pat is SHORT_TITLE_PATTERN and cand[0] not in SURNAMES:
                    continue
                frame_hits[cand] += weight
                frame_doc_sets[cand].add(doc_idx)

        for m in HONORIFIC_PATTERN.finditer(txt):
            cand = _clean_honorific_match(m.group(1), m.group(2))
            if not cand:
                continue
            frame_hits[cand] += 2
            frame_doc_sets[cand].add(doc_idx)

        if any("A" <= c <= "Z" for c in txt):
            for line in txt.splitlines():
                if _URL_OR_CODE_RE.search(line):
                    continue
                for m in ALNUM_NAME_PATTERN.finditer(line):
                    token = m.group(1)
                    if token.lower() in ALNUM_STOP_WORDS or token.isdigit():
                        continue
                    alnum_hits[token] += 1

    total_hits: dict[str, int] = {}
    person_candidates: list[str] = []
    for cand, fh in frame_hits.items():
        fdocs = len(frame_doc_sets[cand])
        if not _looks_like_person_name(cand, frame_chapters=fdocs, frame_hits=fh):
            continue
        rh = sum(_count_occurrences(t, cand, is_ascii=False) for t in all_texts)
        if rh < 2 and fh < 2:
            continue
        if not _has_middle_function_cohesion(cand, all_texts, rh):
            continue
        total_hits[cand] = rh
        person_candidates.append(cand)

    person_candidates.sort(
        key=lambda c: (-len(frame_doc_sets[c]), -frame_hits[c], -total_hits[c], -len(c), c)
    )
    kept_persons: list[str] = []
    for cand in person_candidates:
        chits = total_hits[cand]
        noisy_wrapper = any(
            existing in cand
            and chits <= total_hits[existing] * 0.45
            and not _has_honorific_suffix(cand)
            for existing in kept_persons
        )
        shifted_frag = any(
            len(existing) == 3
            and len(cand) == 3
            and cand.startswith(existing[1:])
            and chits <= total_hits[existing] * 0.45
            and not _has_honorific_suffix(cand)
            for existing in kept_persons
        )
        if not noisy_wrapper and not shifted_frag:
            kept_persons.append(cand)

    for token, cnt in sorted(alnum_hits.items(), key=lambda kv: (-kv[1], -len(kv[0]), kv[0])):
        if cnt >= 2:
            kept_persons.append(token)
            total_hits[token] = cnt

    person_set = set(kept_persons)

    # 2. Location & Organization extraction
    loc_ctx_hits: Counter[str] = Counter()
    org_ctx_hits: Counter[str] = Counter()
    loc_raw_cands: set[str] = set()
    org_raw_cands: set[str] = set()

    for txt in all_texts:
        for m in LOC_PATTERN.finditer(txt):
            cand = _clean_loc_org(m.group(1), min_len=3)
            if cand:
                loc_raw_cands.add(cand)
                left = txt[max(0, m.start() - 4) : m.start() + max(0, len(m.group(1)) - len(cand))]
                if LOC_PREFIX_TRIGGERS.search(left):
                    loc_ctx_hits[cand] += 1

        for m in ORG_PATTERN.finditer(txt):
            cand = _clean_loc_org(m.group(1), min_len=3)
            if cand:
                # Guard against "X派人/派去/..." verb false positives
                if cand.endswith("派") and m.end() < len(txt) and txt[m.end()] in "人去来出遣往兵驻":
                    continue
                org_raw_cands.add(cand)
                left = txt[max(0, m.start() - 4) : m.start() + max(0, len(m.group(1)) - len(cand))]
                if ORG_PREFIX_TRIGGERS.search(left):
                    org_ctx_hits[cand] += 1

        for m in ORG_CTX_SUFFIX_PATTERN.finditer(txt):
            cand = _clean_loc_org(m.group(1), min_len=3)
            if cand:
                if cand.endswith("派") and m.end() < len(txt) and txt[m.end()] in "人去来出遣往兵驻":
                    continue
                org_raw_cands.add(cand)
                org_ctx_hits[cand] += 1

    def _overlaps_person(cand: str) -> bool:
        return any(p == cand or (len(p) >= 2 and (p in cand or cand in p)) for p in person_set)

    kept_orgs: list[str] = []
    for cand in sorted(org_raw_cands, key=lambda s: (-len(s), s)):
        if _overlaps_person(cand):
            continue
        rh = sum(_count_occurrences(t, cand, is_ascii=False) for t in all_texts)
        if rh >= 2 or org_ctx_hits[cand] >= 1:
            kept_orgs.append(cand)
            total_hits[cand] = rh

    org_set = set(kept_orgs)
    kept_locs: list[str] = []
    for cand in sorted(loc_raw_cands, key=lambda s: (-len(s), s)):
        if cand in org_set or _overlaps_person(cand):
            continue
        rh = sum(_count_occurrences(t, cand, is_ascii=False) for t in all_texts)
        if rh >= 2 or loc_ctx_hits[cand] >= 1:
            kept_locs.append(cand)
            total_hits[cand] = rh

    def _prune_sub_noise(items: list[str]) -> list[str]:
        by_hits = sorted(items, key=lambda s: (-total_hits[s], -len(s), s))
        kept: list[str] = []
        for item in by_hits:
            if any(
                ex in item and len(item) > len(ex) and total_hits[item] <= total_hits[ex] * 0.40
                for ex in kept
            ):
                continue
            kept.append(item)
        return sorted(kept, key=lambda s: (-len(s), s))

    kept_persons = sorted(set(kept_persons), key=lambda s: (-len(s), s))
    kept_orgs = _prune_sub_noise(kept_orgs)
    kept_locs = _prune_sub_noise(kept_locs)

    entity_to_tag: dict[str, str] = {}
    for p in kept_persons:
        entity_to_tag[p] = ENT_PER
    for o in kept_orgs:
        entity_to_tag.setdefault(o, ENT_ORG)
    for loc in kept_locs:
        entity_to_tag.setdefault(loc, ENT_LOC)

    return EntityCatalog(
        persons=tuple(kept_persons),
        locations=tuple(kept_locs),
        orgs=tuple(kept_orgs),
        entity_to_tag=entity_to_tag,
        counts={k: total_hits[k] for k in entity_to_tag},
    )


def _compile_replacer(entity_to_tag: dict[str, str]) -> re.Pattern[str] | None:
    if not entity_to_tag:
        return None
    priority = {ENT_PER: 0, ENT_ORG: 1, ENT_LOC: 2}
    ordered = sorted(
        entity_to_tag.keys(),
        key=lambda k: (-len(k), priority.get(entity_to_tag[k], 9), k),
    )
    parts: list[str] = []
    for ent in ordered:
        escaped = re.escape(ent)
        if ent.isascii():
            parts.append(rf"(?<![A-Za-z0-9_]){escaped}(?![A-Za-z0-9_])")
        else:
            parts.append(escaped)
    return re.compile("|".join(parts))


def desensitize_texts(texts: Sequence[str], catalog: EntityCatalog) -> list[str]:
    """Replace all catalog entities in texts longest-match-first in a single pass."""
    pattern = _compile_replacer(catalog.entity_to_tag)
    if pattern is None:
        return list(texts)
    mapping = catalog.entity_to_tag
    return [pattern.sub(lambda m: mapping[m.group(0)], txt) for txt in texts]


def desensitize_chapter(
    paragraphs: Sequence[str],
    context_texts: Sequence[str] = (),
) -> tuple[list[str], EntityCatalog]:
    """Extract entities from context + paragraphs and return desensitized paragraphs."""
    catalog = extract_entities(texts=paragraphs, context_texts=context_texts)
    return desensitize_texts(paragraphs, catalog), catalog


def split_paragraphs(text: str) -> list[str]:
    return [line.strip() for line in text.splitlines() if line.strip()]


def export_golden_cases(corpus_path: str | Path, out_path: str | Path, n: int = 100) -> dict:
    """Export n deterministic golden test cases from a corpus JSON file."""
    src = Path(corpus_path)
    dst = Path(out_path)
    data = json.loads(src.read_text(encoding="utf-8"))
    books = list(data.get("books", []))
    if not books:
        raise ValueError(f"No books found in {src}")

    by_genre: dict[str, list[dict]] = defaultdict(list)
    for b in books:
        if len(b.get("chapters", [])) >= 5:
            by_genre[str(b.get("genre", "unknown"))].append(b)
    for g in by_genre:
        by_genre[g].sort(key=lambda b: str(b.get("title", "")))

    genres = sorted(by_genre.keys())
    selected: list[tuple[dict, int]] = []
    idx_by_genre = {g: 0 for g in genres}
    while len(selected) < n:
        progressed = False
        for g in genres:
            pool = by_genre[g]
            if not pool:
                continue
            b = pool[idx_by_genre[g] % len(pool)]
            idx_by_genre[g] += 1
            chs = b["chapters"]
            ch_pos = min(
                len(chs) - 1,
                4 + ((len(selected) // max(1, len(genres))) % max(1, len(chs) - 4)),
            )
            selected.append((b, ch_pos))
            progressed = True
            if len(selected) >= n:
                break
        if not progressed:
            break

    cases: list[dict] = []
    for case_idx, (book, ch_pos) in enumerate(selected):
        chs = book["chapters"]
        ctx_indices = [i for i in range(min(3, len(chs))) if i != ch_pos]
        if not ctx_indices:
            ctx_indices = [0]
        context_texts = [chs[i]["text"][:2000] for i in ctx_indices]
        paras = split_paragraphs(chs[ch_pos]["text"])[:16]
        desens, catalog = desensitize_chapter(paras, context_texts=context_texts)
        cases.append({
            "case_id": f"golden_{case_idx:03d}",
            "book_title": book.get("title", ""),
            "genre": book.get("genre", ""),
            "chapter_title": chs[ch_pos].get("title", ""),
            "context_texts": context_texts,
            "paragraphs": paras,
            "extracted_entities": {
                "PER": list(catalog.persons),
                "LOC": list(catalog.locations),
                "ORG": list(catalog.orgs),
            },
            "desensitized_paragraphs": desens,
        })

    payload = {
        "version": 1,
        "count": len(cases),
        "slot_markers": [ENT_PER, ENT_LOC, ENT_ORG],
        "cases": cases,
    }
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return payload


def main() -> None:
    parser = argparse.ArgumentParser(description="Chinese entity slot desensitizer & golden exporter.")
    parser.add_argument(
        "--corpus",
        default="/Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/bge_eval/corpus_200.json",
    )
    parser.add_argument("--out", default="ml/data/golden_entity_cases.json")
    parser.add_argument("--n", type=int, default=100)
    args = parser.parse_args()
    payload = export_golden_cases(args.corpus, args.out, n=args.n)
    cases = payload["cases"]
    per_cnt = sum(len(c["extracted_entities"]["PER"]) for c in cases)
    loc_cnt = sum(len(c["extracted_entities"]["LOC"]) for c in cases)
    org_cnt = sum(len(c["extracted_entities"]["ORG"]) for c in cases)
    print(
        f"GOLDEN_CASES_EXPORTED count={len(cases)} PER={per_cnt} LOC={loc_cnt} ORG={org_cnt} -> {args.out}"
    )


if __name__ == "__main__":
    main()
