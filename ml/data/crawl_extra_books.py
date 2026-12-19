#!/usr/bin/env python3
"""Crawl 150-250 additional clean Chinese novels with multi-POV, first-person,
and >=25 same-author book pairs while strictly excluding all frozen test sets.

Outputs checkpointed clean corpus to `ml/data_cache/extra_train_books.json`.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, as_completed, wait
import html as html_lib
import json
import os
from pathlib import Path
import re
import threading
import time
import urllib.parse

from bs4 import BeautifulSoup
import requests

BGE_EVAL_DIR = Path(
    "/Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/bge_eval"
)
V6_EVAL_DIR = Path(
    "/Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/v6_live_eval"
)
OUT_DEFAULT = Path("ml/data_cache/extra_train_books.json")
AUTHOR_ALIASES_PATH = Path(__file__).resolve().with_name("author_aliases.json")
_AUTHOR_ALIASES_CACHE: dict | None = None

HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 "
        "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    ),
    "Accept-Language": "zh-CN,zh;q=0.9",
}

NOTICE_TITLE_RE = re.compile(
    r"(?:"
    r"^序(?:言|章|曲|幕|[一二三四五六七八九十\d]+)?(?:[\s:：\-—·，,]|$)"
    r"|(?:^|[\s·:：\-—【\[])(?:自序|代序|前序|总序|序言|序章|序[一二三四五六七八九十\d]*)(?:$|[\s·:：\-—】\]])"
    r"|楔子|感言|请假|通知|公告|简介|人物|设定|目录|活动|VIP|推书|单章|番外说明"
    r"|后记|新书|道歉|抱歉|求票|月票|中奖|致谢|完本|终章感言"
    r")",
    re.IGNORECASE,
)
NOTICE_START_RE = re.compile(r"^(?:各位书友|今天请假|抱歉今天|本月总结|求个月票)")
DIRTY_MARKERS = (
    "<script",
    "<html",
    "cloudflare",
    "404 not found",
    "转码失败",
    "access denied",
    "请开启javascript",
    "正在手打中",
    "请稍等片刻",
)
CHROME_LINE_RE = re.compile(
    r"(?i)(?:首发域名|天才一秒记住|一秒记住|请记住本书|请收藏本站|最新网址|最新地址|"
    r"本章未完[，,]?请翻页|点击下一页继续阅读|穿越小说推荐各位书友|"
    r"l\s*u\s*o\s*x\s*i\s*a|落[·\s]*霞[·^\s]*读[·\s]*书|"
    r"开\s*心\s*文\s*学|xbotaodz|2kk\.la|wxscs\.com|kk169\.la|sangshixs|"
    r"https?://|www\.)"
)
INLINE_CHROME_RE = re.compile(
    r"(?i)(?:\(\s*穿越小说\s*[^)]*\)|（\s*本章未完[^）]*）|\(\s*第\s*\d+\s*/\s*\d+\s*页\s*\)|"
    r"最新网址[:：]\s*\S+|开\s*心\s*文\s*学\s*[Ww]?)"
)

# Curated candidate list: (title, curated_author, genre, tag)
# Any overlap with frozen test sets or corpus_200 is stripped programmatically before crawling.
CANDIDATE_BOOKS: list[tuple[str, str, str, str]] = [
    # --- Same-author extensions for single-book authors in corpus_200 ---
    ("默读", "priest", "modern_romance", "author_pair"),
    ("杀破狼", "priest", "ancient_romance", "author_pair"),
    ("六爻", "priest", "xianxia", "author_pair"),
    ("天涯客", "priest", "wuxia", "author_pair"),
    ("山河表里", "priest", "urban_supernatural", "author_pair"),
    ("残次品", "priest", "scifi", "author_pair"),
    ("坏道", "priest", "mystery_horror", "author_pair"),
    ("铁鹤赋", "卖报小郎君", "historical", "author_pair"),
    ("原来我是妖二代", "卖报小郎君", "urban_supernatural", "author_pair"),
    ("我的姐姐是大明星", "卖报小郎君", "urban", "author_pair"),
    ("妖神记", "发飙的蜗牛", "eastern_fantasy", "author_pair"),
    ("星武神诀", "发飙的蜗牛", "eastern_fantasy", "author_pair"),
    ("九星天辰诀", "发飙的蜗牛", "eastern_fantasy", "author_pair"),
    ("戮仙", "萧鼎", "xianxia", "author_pair"),
    ("天影", "萧鼎", "xianxia", "author_pair"),
    ("猎国", "跳舞", "western_fantasy", "author_pair"),
    ("天王", "跳舞", "urban", "author_pair"),
    ("邪气凛然", "跳舞", "urban", "author_pair"),
    ("天骄无双", "跳舞", "eastern_fantasy", "author_pair"),
    ("主神崛起", "文抄公", "scifi", "author_pair"),
    ("逍遥游", "文抄公", "xianxia", "author_pair"),
    ("掠天记", "黑山老鬼", "xianxia", "author_pair"),
    ("苟在妖武乱世修仙", "文抄公", "xianxia", "author_pair"),
    ("神秘之劫", "文抄公", "western_fantasy", "author_pair"),
    ("超凡黎明", "文抄公", "western_fantasy", "author_pair"),
    ("长公主", "墨书白", "ancient_romance", "author_pair"),
    ("嫁纨绔", "墨书白", "ancient_romance", "author_pair"),
    ("四嫁", "墨书白", "ancient_romance", "author_pair"),
    ("招摇", "九鹭非香", "ancient_romance", "author_pair"),
    ("护心", "九鹭非香", "ancient_romance", "author_pair"),
    ("司命", "九鹭非香", "ancient_romance", "author_pair"),
    ("与凤行", "九鹭非香", "ancient_romance", "author_pair"),
    ("驭鲛记", "九鹭非香", "ancient_romance", "author_pair"),
    ("妙偶天成", "冬天的柳叶", "ancient_romance", "author_pair"),
    ("掌欢", "冬天的柳叶", "ancient_romance", "author_pair"),
    ("韶光慢", "冬天的柳叶", "ancient_romance", "author_pair"),
    ("凡女仙葫", "冬天的柳叶", "xianxia", "author_pair"),
    ("故障乌托邦", "狐尾的笔", "scifi", "author_pair"),
    ("坐忘长生", "狐尾的笔", "xianxia", "author_pair"),
    ("贩罪", "三天两觉", "mystery_horror", "author_pair"),
    ("盖世双谐", "三天两觉", "wuxia", "author_pair"),
    ("大明春色", "齐橙", "historical", "author_pair"),
    ("逆鳞", "柳下挥", "urban", "author_pair"),
    ("猎赝", "柳下挥", "urban", "author_pair"),
    ("民国之文豪崛起", "王梓钧", "historical", "author_pair"),
    ("北宋小厨师", "王梓钧", "historical", "author_pair"),
    ("梦回大明春", "王梓钧", "historical", "author_pair"),
    ("大医无疆", "真熊初墨", "urban", "author_pair"),
    ("踏雪", "更俗", "historical", "author_pair"),
    ("重生之官路商途", "更俗", "urban", "author_pair"),
    ("楚氏春秋", "更俗", "historical", "author_pair"),
    ("晋末长剑", "榴弹怕水", "historical", "author_pair"),
    ("赤色黎明", "榴弹怕水", "historical", "author_pair"),
    ("怪物被杀就会死", "风月", "urban_supernatural", "author_pair"),
    ("寂静杀戮", "风月", "scifi", "author_pair"),
    ("黄昏分界", "黑山老鬼", "xianxia", "author_pair"),
    ("三生道诀", "鹅是老五", "xianxia", "author_pair"),
    ("纨绔疯子", "鹅是老五", "eastern_fantasy", "author_pair"),
    ("仙子请自重", "姬叉", "xianxia", "author_pair"),
    ("娱乐春秋", "姬叉", "xianxia", "author_pair"),
    ("破碎虚空", "黄易", "wuxia", "author_pair"),
    ("日月当空", "黄易", "wuxia", "author_pair"),
    ("良言写意", "木浮生", "modern_romance", "author_pair"),
    ("独家记忆", "木浮生", "modern_romance", "author_pair"),
    ("昭奚旧草", "书海沧生", "ancient_romance", "author_pair"),
    ("太子妃升职记", "鲜橙", "ancient_romance", "author_pair"),
    ("阿麦从军", "鲜橙", "ancient_romance", "author_pair"),
    ("暗格里的秘密", "耳东兔子", "modern_romance", "author_pair"),
    ("三分野", "耳东兔子", "modern_romance", "author_pair"),
    ("有生之年", "Twentine", "modern_romance", "author_pair"),
    ("炽道", "Twentine", "modern_romance", "author_pair"),
    ("忍冬", "Twentine", "modern_romance", "author_pair"),
    ("大明王侯", "贼眉鼠眼", "historical", "author_pair"),
    ("明朝伪君子", "贼眉鼠眼", "historical", "author_pair"),
    ("极品太子爷", "贼眉鼠眼", "historical", "author_pair"),
    ("九品芝麻官", "随轻风去", "historical", "author_pair"),
    ("铁骨", "随轻风去", "historical", "author_pair"),
    ("末世猎手", "咬狗", "scifi", "author_pair"),
    ("维度侵蚀者", "齐佩甲", "game_esports", "author_pair"),
    ("超神玩家", "齐佩甲", "game_esports", "author_pair"),
    ("唐人的餐桌", "孑与2", "historical", "author_pair"),
    ("我不是野人", "孑与2", "historical", "author_pair"),
    ("仙逆", "耳根", "xianxia", "author_pair"),
    ("寸芒", "我吃西红柿", "xianxia", "author_pair"),
    ("宇宙职业选手", "我吃西红柿", "scifi", "author_pair"),
    ("斗罗大陆", "唐家三少", "eastern_fantasy", "author_pair"),
    ("酒神", "唐家三少", "eastern_fantasy", "author_pair"),
    ("琴帝", "唐家三少", "western_fantasy", "author_pair"),
    ("狂神", "唐家三少", "western_fantasy", "author_pair"),
    ("生肖守护神", "唐家三少", "urban_supernatural", "author_pair"),
    ("魔兽剑圣异界纵横", "天蚕土豆", "western_fantasy", "author_pair"),
    ("朱雀记", "猫腻", "urban_supernatural", "author_pair"),
    ("武道宗师", "爱潜水的乌贼", "eastern_fantasy", "author_pair"),
    ("长生界", "辰东", "eastern_fantasy", "author_pair"),
    ("星照不宣", "蝴蝶蓝", "urban_supernatural", "author_pair"),
    ("桃花", "烽火戏诸侯", "eastern_fantasy", "author_pair"),
    ("天神下凡", "烽火戏诸侯", "eastern_fantasy", "author_pair"),
    ("飞狐外传", "金庸", "wuxia", "author_pair"),
    ("雪山飞狐", "金庸", "wuxia", "author_pair"),
    ("神雕侠侣", "金庸", "wuxia", "author_pair"),
    ("何以笙箫默", "顾漫", "modern_romance", "author_pair"),
    # --- New famous multi-book authors (2-4 books each) ---
    ("大梦主", "忘语", "xianxia", "author_pair"),
    ("帝尊", "宅猪", "xianxia", "author_pair"),
    ("人道至尊", "宅猪", "eastern_fantasy", "author_pair"),
    ("临渊行", "宅猪", "eastern_fantasy", "author_pair"),
    ("大道之上", "宅猪", "xianxia", "author_pair"),
    ("独步天下", "宅猪", "eastern_fantasy", "author_pair"),
    ("重生之财源滚滚", "老鹰吃小鸡", "urban", "author_pair"),
    ("高武纪元", "老鹰吃小鸡", "scifi", "author_pair"),
    ("元龙", "飞天鱼", "eastern_fantasy", "author_pair"),
    ("神魔天尊", "飞天鱼", "eastern_fantasy", "author_pair"),
    ("天域苍穹", "风凌天下", "eastern_fantasy", "author_pair"),
    ("我是至尊", "风凌天下", "eastern_fantasy", "author_pair"),
    ("左道倾天", "风凌天下", "eastern_fantasy", "author_pair"),
    ("碧落天刀", "风凌天下", "eastern_fantasy", "author_pair"),
    ("撒野", "巫哲", "modern_romance", "author_pair_1p"),
    ("格格不入", "巫哲", "modern_romance", "author_pair"),
    ("轻狂", "巫哲", "modern_romance", "author_pair"),
    ("解药", "巫哲", "modern_romance", "author_pair"),
    ("狼行成双", "巫哲", "modern_romance", "author_pair"),
    ("魔道祖师", "墨香铜臭", "ancient_romance", "author_pair"),
    ("天官赐福", "墨香铜臭", "ancient_romance", "author_pair"),
    ("人渣反派自救系统", "墨香铜臭", "ancient_romance", "author_pair_1p"),
    ("此间的少年", "江南", "modern_romance", "author_pair"),
    ("天之炽", "江南", "western_fantasy", "author_pair"),
    ("荆棘王座", "江南", "western_fantasy", "author_pair"),
    ("羽传说", "今何在", "eastern_fantasy", "author_pair"),
    ("若星汉天空", "今何在", "western_fantasy", "author_pair"),
    ("我的征途是星辰大海", "今何在", "scifi", "author_pair_1p"),
    ("贼猫", "天下霸唱", "mystery_horror", "author_pair_1p"),
    ("谜踪之国", "天下霸唱", "mystery_horror", "author_pair_1p"),
    ("死亡循环", "天下霸唱", "mystery_horror", "author_pair"),
    ("大漠苍狼", "南派三叔", "mystery_horror", "author_pair_1p"),
    ("怒江之战", "南派三叔", "military_spy", "author_pair"),
    ("巫神纪", "血红", "eastern_fantasy", "author_pair"),
    ("升龙道", "血红", "urban_supernatural", "author_pair"),
    ("邪风曲", "血红", "xianxia", "author_pair"),
    ("光明纪元", "血红", "western_fantasy", "author_pair"),
    ("逆龙道", "血红", "eastern_fantasy", "author_pair"),
    ("龙蛇演义", "梦入神机", "urban", "author_pair"),
    ("黑山老妖", "梦入神机", "xianxia", "author_pair"),
    ("点道为止", "梦入神机", "urban", "author_pair"),
    ("罗浮", "无罪", "xianxia", "author_pair"),
    ("通天之路", "无罪", "xianxia", "author_pair"),
    ("仙魔变", "无罪", "xianxia", "author_pair"),
    ("平天策", "无罪", "eastern_fantasy", "author_pair"),
    ("流氓高手", "无罪", "game_esports", "author_pair"),
    ("飞天", "跃千愁", "xianxia", "author_pair"),
    ("修真界败类", "跃千愁", "xianxia", "author_pair"),
    ("半仙", "跃千愁", "xianxia", "author_pair"),
    ("前任无双", "跃千愁", "xianxia", "author_pair"),
    ("我师兄实在太稳健了", "言归正传", "xianxia", "author_pair"),
    ("天庭最后一个大佬", "言归正传", "xianxia", "author_pair"),
    ("这个人仙太过正经", "言归正传", "xianxia", "author_pair"),
    ("深渊独行", "言归正传", "scifi", "author_pair"),
    ("秦吏", "七月新番", "historical", "author_pair"),
    ("汉阙", "七月新番", "historical", "author_pair"),
    ("春秋我为王", "七月新番", "historical", "author_pair"),
    ("逍遥小书生", "荣小荣", "historical", "author_pair"),
    ("大周仙吏", "荣小荣", "xianxia", "author_pair"),
    ("国士无双", "骁骑校", "historical", "author_pair"),
    ("匹夫的逆袭", "骁骑校", "urban", "author_pair"),
    ("罪恶调查局", "骁骑校", "mystery_horror", "author_pair"),
    ("家园", "酒徒", "historical", "author_pair"),
    ("隋乱", "酒徒", "historical", "author_pair"),
    ("开国功贼", "酒徒", "historical", "author_pair"),
    ("男儿行", "酒徒", "historical", "author_pair"),
    ("余罪", "常书欣", "urban", "author_pair"),
    ("黑锅", "常书欣", "urban", "author_pair"),
    ("重案追缉", "常书欣", "mystery_horror", "author_pair"),
    ("云中歌", "桐华", "ancient_romance", "author_pair"),
    ("大漠谣", "桐华", "ancient_romance", "author_pair"),
    ("最美的时光", "桐华", "modern_romance", "author_pair"),
    ("曾许诺", "桐华", "ancient_romance", "author_pair"),
    ("寂寞空庭春欲晚", "匪我思存", "ancient_romance", "author_pair"),
    ("来不及说我爱你", "匪我思存", "modern_romance", "author_pair"),
    ("千山暮雪", "匪我思存", "modern_romance", "author_pair"),
    ("佳期如梦", "匪我思存", "modern_romance", "author_pair"),
    ("致我们终将逝去的青春", "辛夷坞", "modern_romance", "author_pair"),
    ("山月不知心底事", "辛夷坞", "modern_romance", "author_pair"),
    ("许我向你看", "辛夷坞", "modern_romance", "author_pair"),
    ("暗恋·橘生淮南", "八月长安", "modern_romance", "author_pair"),
    ("你好，旧时光", "八月长安", "modern_romance", "author_pair"),
    ("这么多年", "八月长安", "modern_romance", "author_pair"),
    ("你和我的倾城时光", "丁墨", "modern_romance", "author_pair"),
    ("莫负寒夏", "丁墨", "modern_romance", "author_pair"),
    ("乌云遇皎月", "丁墨", "modern_romance", "author_pair"),
    ("流星·蝴蝶·剑", "古龙", "wuxia", "author_pair_multipov"),
    ("欢乐英雄", "古龙", "wuxia", "author_pair_multipov"),
    ("圆月弯刀", "古龙", "wuxia", "author_pair"),
    ("白玉老虎", "古龙", "wuxia", "author_pair"),
    ("云海玉弓缘", "梁羽生", "wuxia", "author_pair"),
    ("冰川天女传", "梁羽生", "wuxia", "author_pair"),
    ("大唐游侠传", "梁羽生", "wuxia", "author_pair"),
    ("说英雄谁是英雄", "温瑞安", "wuxia", "author_pair_multipov"),
    ("温柔一刀", "温瑞安", "wuxia", "author_pair"),
    ("布衣神相", "温瑞安", "wuxia", "author_pair"),
    ("听雪楼", "沧月", "wuxia", "author_pair"),
    ("七夜雪", "沧月", "wuxia", "author_pair"),
    ("镜·双城", "沧月", "eastern_fantasy", "author_pair_multipov"),
    ("破云", "淮上", "modern_romance", "author_pair"),
    ("破云2吞海", "淮上", "modern_romance", "author_pair"),
    ("不死者", "淮上", "scifi", "author_pair"),
    ("某某", "木苏里", "modern_romance", "author_pair"),
    ("判官", "木苏里", "urban_supernatural", "author_pair"),
    ("一级律师", "木苏里", "modern_romance", "author_pair"),
    ("铜钱龛世", "木苏里", "ancient_romance", "author_pair"),
    ("天宝伏妖录", "非天夜翔", "ancient_romance", "author_pair"),
    ("定海浮生录", "非天夜翔", "ancient_romance", "author_pair"),
    ("二零一三", "非天夜翔", "scifi", "author_pair"),
    ("锦衣卫", "非天夜翔", "historical", "author_pair"),
    ("小白杨", "水千丞", "military_spy", "author_pair"),
    ("火焰戎装", "水千丞", "modern_romance", "author_pair"),
    ("寒武再临", "水千丞", "scifi", "author_pair"),
    ("司藤", "尾鱼", "mystery_horror", "author_pair"),
    ("怨气撞铃", "尾鱼", "mystery_horror", "author_pair"),
    ("七根凶简", "尾鱼", "mystery_horror", "author_pair"),
    ("西出玉门", "尾鱼", "mystery_horror", "author_pair"),
    ("三线轮洄", "尾鱼", "mystery_horror", "author_pair"),
    ("名门医女", "希行", "ancient_romance", "author_pair"),
    ("大帝姬", "希行", "ancient_romance", "author_pair"),
    ("娇娘医经", "希行", "ancient_romance", "author_pair"),
    ("第一侯", "希行", "ancient_romance", "author_pair"),
    ("国色芳华", "意千重", "ancient_romance", "author_pair"),
    ("世婚", "意千重", "ancient_romance", "author_pair"),
    ("卿本风流", "意千重", "ancient_romance", "author_pair"),
    ("凰权", "天下归元", "ancient_romance", "author_pair"),
    ("燕倾天下", "天下归元", "ancient_romance", "author_pair"),
    ("世子很凶", "关关公子", "wuxia", "author_pair"),
    ("仙子很凶", "关关公子", "xianxia", "author_pair"),
    ("显微镜下的大明", "马伯庸", "historical", "author_pair"),
    ("两京十五日", "马伯庸", "historical", "author_pair_multipov"),
    ("长安的荔枝", "马伯庸", "historical", "author_pair"),
    ("太白金星有点烦", "马伯庸", "xianxia", "author_pair"),
    ("大医", "马伯庸", "historical", "author_pair_multipov"),
    ("食南之徒", "马伯庸", "historical", "author_pair"),
    ("超新星纪元", "刘慈欣", "scifi", "author_pair"),
    ("大江大河", "阿耐", "urban", "author_pair_multipov"),
    ("欢乐颂", "阿耐", "modern_romance", "author_pair_multipov"),
    ("都挺好", "阿耐", "urban", "author_pair_multipov"),
    ("在细雨中呼喊", "余华", "urban", "author_pair_1p"),
    ("许三观卖血记", "余华", "urban", "author_pair"),
    ("兄弟", "余华", "urban", "author_pair"),
    ("白银时代", "王小波", "scifi", "author_pair_1p"),
    ("青铜时代", "王小波", "historical", "author_pair_1p"),
    # --- Multi-POV & First-Person classics & genre balance ---
    ("平凡的世界", "路遥", "urban", "multipov_classic"),
    ("白鹿原", "陈忠实", "historical", "multipov_classic"),
    ("尘埃落定", "阿来", "historical", "1p_classic"),
    ("围城", "钱钟书", "urban", "classic"),
    ("繁花", "金宇澄", "urban", "multipov_classic"),
    ("人世间", "梁晓声", "urban", "multipov_classic"),
    ("长恨歌", "王安忆", "urban", "classic"),
    ("边城", "沈从文", "urban", "classic"),
    ("骆驼祥子", "老舍", "urban", "classic"),
    ("四世同堂", "老舍", "historical", "multipov_classic"),
    ("红高粱家族", "莫言", "historical", "1p_classic"),
    ("檀香刑", "莫言", "historical", "multipov_classic"),
    ("蛙", "莫言", "urban", "1p_classic"),
    ("紫阳", "风御九秋", "xianxia", "xianxia"),
    ("残袍", "风御九秋", "urban_supernatural", "author_pair"),
    ("归一", "风御九秋", "xianxia", "author_pair"),
    ("太浩", "无极书虫", "xianxia", "xianxia"),
    ("拔魔", "冰临神下", "xianxia", "author_pair"),
    ("孺子帝", "冰临神下", "historical", "author_pair"),
    ("死人经", "冰临神下", "wuxia", "author_pair"),
    ("大明1566", "刘和平", "historical", "multipov"),
    ("雍正王朝", "二月河", "historical", "author_pair_multipov"),
    ("康熙大帝", "二月河", "historical", "author_pair_multipov"),
    ("乾隆皇帝", "二月河", "historical", "author_pair_multipov"),
    ("大秦帝国", "孙皓晖", "historical", "multipov"),
    ("明朝那些事儿", "当年明月", "historical", "historical"),
    ("冰与火之歌", "乔治·马丁", "western_fantasy", "multipov"),
    ("权力的游戏", "乔治·马丁", "western_fantasy", "multipov"),
    ("魔戒", "托尔金", "western_fantasy", "multipov"),
    ("哈利·波特与魔法石", "J.K.罗琳", "western_fantasy", "western_fantasy"),
    ("沙丘", "弗兰克·赫伯特", "scifi", "multipov"),
    ("基地", "阿西莫夫", "scifi", "multipov"),
    ("我当方士那些年", "崔走召", "mystery_horror", "1p_author_pair"),
    ("我在末世有套房", "晨星LL", "scifi", "author_pair"),
    ("我的一天有48小时", "小呆昭", "urban_supernatural", "1p"),
    ("我有一剑", "青鸾峰上", "eastern_fantasy", "author_pair"),
    ("一剑独尊", "青鸾峰上", "eastern_fantasy", "author_pair"),
    ("无敌剑域", "青鸾峰上", "eastern_fantasy", "author_pair"),
    ("剑道第一仙", "萧瑾瑜", "eastern_fantasy", "eastern_fantasy"),
    ("九星霸体", "平凡魔术师", "eastern_fantasy", "eastern_fantasy"),
    ("太荒吞天诀", "铁马飞桥", "eastern_fantasy", "eastern_fantasy"),
    ("万道龙皇", "牧童听竹", "eastern_fantasy", "eastern_fantasy"),
    ("武神主宰", "暗魔师", "eastern_fantasy", "eastern_fantasy"),
    ("我的冰山美女老婆", "霉干菜烧饼", "urban", "urban"),
    ("都市之最强战神", "烈焰滔滔", "urban", "urban"),
    ("透视之眼", "星辰", "urban", "urban"),
    ("医流武神", "蔡晋", "urban", "urban"),
    ("花都十二钗", "五志", "urban", "urban"),
    ("重生之都市修仙", "十里剑神", "urban_supernatural", "urban_supernatural"),
    ("都市之修仙归来", "布知火舞", "urban_supernatural", "urban_supernatural"),
    ("我真是超级巨星", "尝谕", "urban", "author_pair"),
    ("重活了", "尝谕", "urban", "author_pair"),
    ("重回十七岁", "尝谕", "urban", "author_pair"),
    ("网游之三国无双", "沉默的糕点", "game_esports", "game_esports"),
    ("网游之全职高手", "未知", "game_esports", "game_esports"),
    ("全职法师之圣光降临", "作者：乱", "western_fantasy", "western_fantasy"),
    ("英雄联盟之王者荣耀", "夜未央", "game_esports", "game_esports"),
    ("重装突击", "静官", "game_esports", "author_pair"),
    ("大唐行镖", "金寻者", "wuxia", "wuxia"),
    ("缺月梧桐", "缺月梧桐", "wuxia", "wuxia"),
    ("一代军师", "随波逐流", "historical", "historical"),
    ("铁血宏图", "七月新番", "historical", "historical"),
    ("血色星期一", "东野圭吾", "mystery_horror", "mystery_horror"),
    ("白夜行", "东野圭吾", "mystery_horror", "author_pair"),
    ("嫌疑人X的献身", "东野圭吾", "mystery_horror", "author_pair"),
    ("解忧杂货店", "东野圭吾", "urban", "author_pair"),
    ("恶意", "东野圭吾", "mystery_horror", "author_pair_1p"),
    ("福尔摩斯探案集", "柯南·道尔", "mystery_horror", "1p"),
    ("高术通神", "伸手摘星", "urban_supernatural", "urban_supernatural"),
    ("茅山鬼王", "紫梦幽龙", "mystery_horror", "1p"),
    ("阴阳鬼医", "砂羽", "mystery_horror", "1p"),
    ("猎魔人", "安杰伊·萨普科夫斯基", "western_fantasy", "western_fantasy"),
    ("诡秘：宿命之环", "爱潜水的乌贼", "western_fantasy", "author_pair"),
    ("宿命之环", "爱潜水的乌贼", "western_fantasy", "author_pair"),
    ("深空之影", "大眼珠子", "scifi", "scifi"),
    ("玩家请就位", "黑灯夏火", "game_esports", "game_esports"),
    ("从零开始：机械师", "齐佩甲", "game_esports", "game_esports"),
    ("带着系统去末世", "一缕浮萍", "scifi", "scifi"),
    ("星际争霸之虫族降临", "红警", "scifi", "scifi"),
    ("重回1988", "三月晴", "urban", "urban"),
    ("重生之商业大亨", "大龙", "urban", "urban"),
    ("特种兵之火凤凰", "狼牙", "military_spy", "military_spy"),
    ("弹指惊雷", "狼群", "military_spy", "military_spy"),
    ("雪豹突击队", "特战", "military_spy", "military_spy"),
    ("红色警戒之民国", "沧海", "military_spy", "military_spy"),
    ("谍战之王", "寻青藤", "military_spy", "author_pair"),
    ("潜伏在军统", "小楼", "military_spy", "military_spy"),
    ("我是特种兵之利刃", "刘猛", "military_spy", "military_spy"),
    ("狙击生死线", "刘猛", "military_spy", "author_pair"),
    ("冰是睡着的水", "刘猛", "military_spy", "author_pair"),
    ("狼牙", "刘猛", "military_spy", "author_pair"),
    ("刺客之王", "刘猛", "military_spy", "author_pair"),
    ("斗破之无上之境", "夜雨闻铃", "eastern_fantasy", "eastern_fantasy"),
    ("轻小说：我在东京当神明", "风雪", "light_novel", "light_novel"),
    ("从零开始的异世界生活", "长月达平", "light_novel", "light_novel"),
    ("刀剑神域", "川原砾", "light_novel", "author_pair"),
    ("加速世界", "川原砾", "light_novel", "author_pair"),
    ("魔法禁书目录", "镰池和马", "light_novel", "light_novel"),
    ("关于我转生变成史莱姆这档事", "伏濑", "light_novel", "light_novel"),
    ("无职转生", "理不尽な孙の手", "light_novel", "1p_light_novel"),
    ("盾之勇者成名录", "アネコユサギ", "light_novel", "1p_light_novel"),
    ("OVERLORD", "丸山黄金", "light_novel", "light_novel"),
    ("骨王", "丸山黄金", "light_novel", "light_novel"),
    ("路人女主的养成方法", "丸户史明", "light_novel", "light_novel"),
    ("我的青春恋爱物语果然有问题", "渡航", "light_novel", "1p_light_novel"),
    ("欢迎来到实力至上主义的教室", "衣笠彰梧", "light_novel", "1p_light_novel"),
    ("一拳超人", "ONE", "light_novel", "light_novel"),
    ("精灵宝可梦之大师", "轻泉流响", "light_novel", "author_pair"),
    ("重生之我为书狂", "老猪", "urban", "author_pair"),
    ("开端", "祈祷君", "scifi", "scifi"),
    ("全职高手之巅峰荣耀", "蝴蝶蓝", "game_esports", "author_pair"),
    ("网游之纵横天下2", "失落叶", "game_esports", "author_pair"),
    ("网游之天下第一", "失落叶", "game_esports", "author_pair"),
    ("天行", "失落叶", "game_esports", "author_pair"),
    ("斩仙", "失落叶", "xianxia", "author_pair"),
    ("星辰变后传", "我吃西红柿", "xianxia", "author_pair"),
    ("九重紫2", "吱吱", "ancient_romance", "author_pair"),
    ("金枝", "吱吱", "ancient_romance", "author_pair"),
    ("好事多磨", "吱吱", "ancient_romance", "author_pair"),
    ("慕南枝", "吱吱", "ancient_romance", "author_pair"),
    ("花开锦绣", "吱吱", "ancient_romance", "author_pair"),
    ("表妹万福", "蓬莱客", "ancient_romance", "author_pair"),
    ("辟寒金", "蓬莱客", "ancient_romance", "author_pair"),
    ("折腰2", "蓬莱客", "ancient_romance", "author_pair"),
    ("春江花月", "蓬莱客", "ancient_romance", "author_pair"),
    ("凤回巢", "寻找失落的爱情", "ancient_romance", "ancient_romance"),
    ("庶女有毒", "秦简", "ancient_romance", "ancient_romance"),
    ("重生之药香", "希行", "ancient_romance", "author_pair"),
    ("微微一笑", "顾漫", "modern_romance", "author_pair"),
    ("你是我的小确幸", "东奔西顾", "modern_romance", "author_pair"),
    ("其实楠木可依", "东奔西顾", "modern_romance", "author_pair"),
    ("君子有九思", "东奔西顾", "modern_romance", "author_pair"),
    ("重生之豪门千金", "叶非夜", "modern_romance", "author_pair"),
    ("亿万星辰不及你", "叶非夜", "modern_romance", "author_pair"),
    ("国民老公带回家", "叶非夜", "modern_romance", "author_pair"),
    ("你是我的城池营垒", "沐清雨", "modern_romance", "modern_romance"),
    ("半是蜜糖半是伤", "棋子和松子", "modern_romance", "modern_romance"),
    ("一生一世，黑白影画", "墨宝非宝", "modern_romance", "author_pair"),
    ("轻易放火", "墨宝非宝", "modern_romance", "author_pair"),
    ("神之左手", "墨宝非宝", "game_esports", "author_pair"),
    ("密室困游鱼", "墨宝非宝", "game_esports", "author_pair"),
    ("小南风", "玖月晞", "modern_romance", "author_pair"),
    ("少年的你，如此美丽", "玖月晞", "modern_romance", "author_pair"),
    ("一座城，在等你", "玖月晞", "modern_romance", "author_pair"),
    ("亲爱的阿基米德", "玖月晞", "mystery_horror", "author_pair"),
    ("亲爱的弗洛伊德", "玖月晞", "modern_romance", "author_pair"),
]


def normalize_title(title: str) -> str:
    s = re.sub(r"[（(].*", "", str(title or "")).strip()
    s = s.replace("《", "").replace("》", "").strip()
    return s


def _strip_author_affixes(name: str, aliases_cfg: dict) -> str:
    s = str(name or "").strip()
    if not s:
        return ""
    prefixes = tuple(aliases_cfg.get("strip_prefixes", ()))
    suffixes = tuple(aliases_cfg.get("strip_suffixes", ()))

    changed = True
    while changed and s:
        changed = False
        for pref in prefixes:
            if not pref:
                continue
            if s.startswith(pref):
                s = s[len(pref) :].strip()
                changed = True
            elif pref[-1] in (":", "："):
                stem = re.escape(pref[:-1])
                m = re.match(rf"^{stem}\s*[:：]\s*", s)
                if m:
                    s = s[m.end() :].strip()
                    changed = True

    s = re.sub(r"\s+", "", s)
    changed = True
    while changed and s:
        changed = False
        for suf in suffixes:
            if not suf:
                continue
            min_rem = 2 if len(suf) == 1 else 1
            if s.endswith(suf) and (len(s) - len(suf)) >= min_rem:
                s = s[: -len(suf)]
                changed = True
    return s


def _apply_author_alias_map(name: str, aliases_cfg: dict) -> str:
    aliases = aliases_cfg.get("author_aliases", {})
    if not name or not aliases:
        return name
    lower_map = {str(k).lower(): str(v) for k, v in aliases.items()}
    cur = name
    for _ in range(4):
        nxt = aliases.get(cur)
        if nxt is None:
            nxt = lower_map.get(cur.lower())
        if nxt is None or nxt == cur:
            break
        cur = str(nxt)
    return cur


def _canonicalize_author_core(name: str, aliases_cfg: dict) -> str:
    stripped = _strip_author_affixes(name, aliases_cfg)
    if not stripped:
        return ""
    return _apply_author_alias_map(stripped, aliases_cfg)


def _validate_do_not_merge_pairs(aliases_cfg: dict) -> None:
    for pair in aliases_cfg.get("do_not_merge_pairs", ()):
        if not isinstance(pair, (list, tuple)) or len(pair) != 2:
            raise ValueError(f"Malformed do_not_merge_pairs entry: {pair!r}")
        a, b = pair
        ca = _canonicalize_author_core(str(a), aliases_cfg)
        cb = _canonicalize_author_core(str(b), aliases_cfg)
        if not ca or not cb:
            raise ValueError(f"Empty canonical author in do_not_merge_pairs: {pair!r}")
        if ca.lower() == cb.lower():
            raise ValueError(
                f"do_not_merge_pairs violation: {a!r} and {b!r} collapse to {ca!r}"
            )


def load_author_aliases(path: Path = AUTHOR_ALIASES_PATH, use_cache: bool = True) -> dict:
    """Load author alias truth table and validate do_not_merge_pairs invariants."""
    global _AUTHOR_ALIASES_CACHE
    if use_cache and path == AUTHOR_ALIASES_PATH and _AUTHOR_ALIASES_CACHE is not None:
        return _AUTHOR_ALIASES_CACHE
    if not path.is_file():
        raise FileNotFoundError(f"Missing author aliases config: {path}")
    cfg = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(cfg, dict):
        raise ValueError(f"Invalid author aliases JSON in {path}")
    _validate_do_not_merge_pairs(cfg)
    if use_cache and path == AUTHOR_ALIASES_PATH:
        _AUTHOR_ALIASES_CACHE = cfg
    return cfg


def canonicalize_author(name: str, aliases_cfg: dict | None = None) -> str:
    """Canonicalize an author string while enforcing strip rules, aliases, and do_not_merge_pairs."""
    cfg = load_author_aliases() if aliases_cfg is None else aliases_cfg
    if aliases_cfg is not None:
        _validate_do_not_merge_pairs(cfg)
    return _canonicalize_author_core(name, cfg)


def normalize_author(author: str) -> str:
    return canonicalize_author(author)


def _authors_compatible(
    cand_author: str,
    expected_author: str,
    aliases_cfg: dict | None = None,
) -> bool:
    """Return True if candidate author matches expected_author or if candidate author is unavailable."""
    exp_raw = str(expected_author or "").strip()
    if not exp_raw or exp_raw == "未知":
        return True
    cfg = load_author_aliases() if aliases_cfg is None else aliases_cfg
    exp_canon = _canonicalize_author_core(exp_raw, cfg)
    if not exp_canon:
        return True
    cand_canon = _canonicalize_author_core(cand_author, cfg)
    if not cand_canon:
        return True
    return cand_canon == exp_canon


def resolve_and_verify_author(
    raw_author: str,
    curated_author: str = "",
    title: str = "",
    aliases_cfg: dict | None = None,
) -> tuple[str, str]:
    """Require non-empty scraped author and fail loudly on curated mismatch or title==author."""
    cfg = load_author_aliases() if aliases_cfg is None else aliases_cfg
    if aliases_cfg is not None:
        _validate_do_not_merge_pairs(cfg)
    raw_clean = str(raw_author or "").strip()
    canon_raw = _canonicalize_author_core(raw_clean, cfg)
    if not canon_raw:
        raise ValueError(f"empty_scraped_author for title={title!r}")
    norm_t = normalize_title(title)
    if norm_t and canon_raw.lower() == norm_t.lower():
        raise ValueError(f"author_equals_title for title={title!r}: {canon_raw!r}")
    curated_clean = str(curated_author or "").strip()
    if curated_clean and curated_clean != "未知":
        canon_curated = _canonicalize_author_core(curated_clean, cfg)
        if canon_curated and canon_raw != canon_curated:
            raise ValueError(
                f"author_mismatch for title={title!r}: "
                f"scraped={canon_raw!r} != curated={canon_curated!r}"
            )
    return canon_raw, raw_clean


def load_forbidden_titles() -> set[str]:
    forbidden: set[str] = set()
    for path in (
        BGE_EVAL_DIR / "corpus_holdout_100.json",
        BGE_EVAL_DIR / "corpus_widespan_40.json",
        BGE_EVAL_DIR / "titles_holdout_100_candidates.json",
        BGE_EVAL_DIR / "titles_widespan_40_candidates.json",
        V6_EVAL_DIR / "kouwen_real_full_tail.json",
        V6_EVAL_DIR / "real_pirate_samples.json",
    ):
        if not path.is_file():
            continue
        data = json.loads(path.read_text(encoding="utf-8"))
        if isinstance(data, dict):
            if "books" in data:
                for b in data["books"]:
                    nt = normalize_title(b.get("title") or b.get("bookName") or "")
                    if nt:
                        forbidden.add(nt)
            if "candidates" in data:
                for c in data["candidates"]:
                    nt = normalize_title(c.get("title") or "")
                    if nt:
                        forbidden.add(nt)
            if "controls" in data or "livePirateBooks" in data:
                for k in ("controls", "livePirateBooks"):
                    for b in data.get(k, []):
                        nt = normalize_title(b.get("bookName") or b.get("title") or "")
                        if nt:
                            forbidden.add(nt)
            if "title" in data:
                nt = normalize_title(data["title"])
                if nt:
                    forbidden.add(nt)
    return forbidden


def load_existing_c200_titles() -> set[str]:
    p = BGE_EVAL_DIR / "corpus_200.json"
    if not p.is_file():
        return set()
    data = json.loads(p.read_text(encoding="utf-8"))
    return {normalize_title(b.get("title", "")) for b in data.get("books", []) if b.get("title")}


# ---------------------------------------------------------------------------
# HTTP & Source Adapters
# ---------------------------------------------------------------------------

_THREAD_LOCAL = threading.local()
_SOURCE_SEMS: dict[str, threading.Semaphore] = {}
_SEM_LOCK = threading.Lock()
_SOURCE_FAILS: Counter[str] = Counter()
_DEAD_SOURCES: set[str] = set()


def _get_session() -> requests.Session:
    sess = getattr(_THREAD_LOCAL, "session", None)
    if sess is None:
        sess = requests.Session()
        sess.headers.update(HEADERS)
        _THREAD_LOCAL.session = sess
    return sess


def _get_sem(source_key: str) -> threading.Semaphore:
    with _SEM_LOCK:
        if source_key not in _SOURCE_SEMS:
            _SOURCE_SEMS[source_key] = threading.Semaphore(3)
        return _SOURCE_SEMS[source_key]


def _decode_bytes(raw: bytes) -> str:
    head = raw[:2048].decode("latin1", errors="ignore")
    m = re.search(r'charset\s*=\s*["\']?([a-zA-Z0-9_-]+)', head, re.I)
    if m and "gb" in m.group(1).lower():
        try:
            return raw.decode("gb18030")
        except UnicodeDecodeError:
            pass
    for enc in ("utf-8", "gb18030"):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            pass
    return raw.decode("utf-8", errors="replace")


def _http_fetch(
    source_key: str,
    url: str,
    method: str = "GET",
    data: dict | None = None,
    timeout: float = 8.0,
) -> tuple[str, str]:
    sem = _get_sem(source_key)
    with sem:
        sess = _get_session()
        if method == "POST":
            r = sess.post(url, data=data, timeout=timeout)
        else:
            r = sess.get(url, timeout=timeout)
        r.raise_for_status()
        return r.url, _decode_bytes(r.content)


def _clean_chapter_text(raw_el, ch_title: str) -> str:
    if raw_el is None:
        return ""
    for bad in raw_el.select("script, style, ins, .ad, .ads"):
        bad.decompose()
    raw = raw_el.get_text("\n")
    raw = html_lib.unescape(raw).replace("\xa0", " ").replace("\u3000", " ")
    lines_out: list[str] = []
    norm_ch_title = re.sub(r"\s+", "", ch_title)
    for line in raw.splitlines():
        line = re.sub(r"\s+", " ", line).strip()
        if not line:
            continue
        if CHROME_LINE_RE.search(line):
            continue
        line = INLINE_CHROME_RE.sub("", line).strip()
        if not line:
            continue
        # Strip duplicate leading chapter heading line if identical to chapter title
        if not lines_out and norm_ch_title and re.sub(r"\s+", "", line) == norm_ch_title:
            continue
        lines_out.append(line)
    return "\n".join(lines_out).strip()


def _is_clean_chapter(ch_title: str, text: str) -> bool:
    if len(text) < 480:
        return False
    if NOTICE_TITLE_RE.search(ch_title) or NOTICE_START_RE.match(text):
        return False
    lower = text.lower()
    if "\ufffd" in text or any(m in lower for m in DIRTY_MARKERS):
        return False
    qmarks = text.count("?")
    if qmarks >= 12 and (qmarks / max(1, len(text))) > 0.015:
        return False
    cjk_count = sum(1 for ch in text if "\u4e00" <= ch <= "\u9fff")
    if cjk_count < 320 or (cjk_count / max(1, len(text))) < 0.55:
        return False
    return True


# --- Individual source search / toc / chapter adapters ---

def _search_wxscs(title: str, expected_author: str = ""):
    url = f"https://www.wxscs.com/plus/search.php?q={urllib.parse.quote(title)}"
    final_u, html = _http_fetch("wxscs", url)
    soup = BeautifulSoup(html, "lxml")
    for tr in soup.select("tbody tr"):
        a = tr.select_one("td a")
        if not a:
            continue
        bname = normalize_title(a.get_text(strip=True))
        if bname == title:
            tds = tr.select("td")
            author = tds[1].get_text(strip=True) if len(tds) > 1 else ""
            if _authors_compatible(author, expected_author):
                return bname, author, urllib.parse.urljoin(final_u, a["href"])
    return None


def _toc_wxscs(book_url: str):
    final_u, html = _http_fetch("wxscs", book_url)
    soup = BeautifulSoup(html, "lxml")
    author = ""
    meta_a = soup.select_one('meta[property="og:novel:author"], meta[property="og:author"]')
    if meta_a and meta_a.get("content"):
        author = meta_a["content"].strip()
    links = soup.select("#all-chapter a")
    toc = [(a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"])) for a in links if a.get("href")]
    return author, toc


def _chapter_wxscs(ch_url: str, ch_title: str) -> str:
    pages: list[str] = []
    cur_url = ch_url
    base_stem = ch_url.rsplit(".", 1)[0]
    for _ in range(4):
        final_u, html = _http_fetch("wxscs", cur_url)
        soup = BeautifulSoup(html, "lxml")
        txt = _clean_chapter_text(soup.select_one("#cont-body"), ch_title)
        if txt:
            pages.append(txt)
        next_a = None
        for a in soup.select(".page a"):
            if "下一页" in a.get_text():
                href = urllib.parse.urljoin(final_u, a.get("href", ""))
                if href != cur_url and base_stem in href and "_" in href:
                    next_a = href
                break
        if not next_a:
            break
        cur_url = next_a
    return "\n".join(pages).strip()


def _search_sangshixs(title: str, expected_author: str = ""):
    url = "https://www.sangshixs.com/e/search/index.php"
    final_u, html = _http_fetch(
        "sangshixs",
        url,
        method="POST",
        data={"tbname": "bookname", "show": "title,writer", "tempid": "1", "keyboard": title},
    )
    soup = BeautifulSoup(html, "lxml")
    for tr in soup.select("tbody tr"):
        a = tr.select_one("a")
        if not a:
            continue
        bname = normalize_title(a.get_text(strip=True))
        if bname == title:
            tds = tr.select("td")
            author = tds[-2].get_text(strip=True) if len(tds) >= 2 else ""
            if _authors_compatible(author, expected_author):
                return bname, author, urllib.parse.urljoin(final_u, a["href"])
    return None


def _toc_sangshixs(book_url: str):
    final_u, html = _http_fetch("sangshixs", book_url)
    soup = BeautifulSoup(html, "lxml")
    author = ""
    meta_a = soup.select_one('meta[property="og:novel:author"], meta[property="og:author"]')
    if meta_a and meta_a.get("content"):
        author = meta_a["content"].strip()
    links = soup.select("#booklist li a")
    toc = [(a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"])) for a in links if a.get("href")]
    return author, toc


def _chapter_sangshixs(ch_url: str, ch_title: str) -> str:
    _, html = _http_fetch("sangshixs", ch_url)
    soup = BeautifulSoup(html, "lxml")
    return _clean_chapter_text(soup.select_one("#content"), ch_title)


def _search_xbotaodz(title: str, expected_author: str = ""):
    url = f"http://www.xbotaodz.com/modules/article/search.php?searchkey={urllib.parse.quote(title)}"
    final_u, html = _http_fetch("xbotaodz", url)
    soup = BeautifulSoup(html, "lxml")
    for li in soup.select(".librarylist li"):
        a = li.select_one(".info a")
        if not a:
            continue
        bname = normalize_title(a.get_text(strip=True))
        if bname == title:
            spans = li.select(".info span")
            author = spans[1].get_text(strip=True) if len(spans) > 1 else ""
            if _authors_compatible(author, expected_author):
                return bname, author, urllib.parse.urljoin(final_u, a["href"])
    return None


def _toc_xbotaodz(book_url: str):
    final_u, html = _http_fetch("xbotaodz", book_url)
    soup = BeautifulSoup(html, "lxml")
    author = ""
    li0 = soup.select_one(".novelinfo-l li")
    if li0:
        author = re.sub(r"^作者[:：]\s*", "", li0.get_text(strip=True))
    links = soup.select(".fulldir ul li a")
    toc = [(a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"])) for a in links if a.get("href")]
    return author, toc


def _chapter_xbotaodz(ch_url: str, ch_title: str) -> str:
    _, html = _http_fetch("xbotaodz", ch_url)
    soup = BeautifulSoup(html, "lxml")
    return _clean_chapter_text(soup.select_one("#chaptercontent"), ch_title)


def _search_2kk(title: str, expected_author: str = ""):
    url = "http://m.2kk.la/search.php"
    final_u, html = _http_fetch("2kk", url, method="POST", data={"searchkey": title})
    soup = BeautifulSoup(html, "lxml")
    for blk in soup.select(".hot_sale"):
        p0 = blk.select_one("p")
        a = blk.select_one("a")
        if not a:
            continue
        raw_name = p0.get_text(strip=True) if p0 else a.get_text(strip=True)
        bname = normalize_title(raw_name)
        if bname == title:
            ps = blk.select("p")
            author = ps[1].get_text(strip=True) if len(ps) > 1 else ""
            if _authors_compatible(author, expected_author):
                return bname, author, urllib.parse.urljoin(final_u, a["href"])
    return None


def _toc_2kk(book_url: str):
    final_u, html = _http_fetch("2kk", book_url)
    soup = BeautifulSoup(html, "lxml")
    author = ""
    pa = soup.select_one("p.author")
    if pa:
        author = pa.get_text(strip=True)
    toc_a = soup.find("a", string=re.compile(r"完整目录|查看完整目录|全部章节"))
    if toc_a and toc_a.get("href"):
        final_u, html = _http_fetch("2kk", urllib.parse.urljoin(final_u, toc_a["href"]))
        soup = BeautifulSoup(html, "lxml")
    links = soup.select("#chapterlist p a")
    if not links:
        links = soup.select("#chapterlist a")
    toc = [(a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"])) for a in links if a.get("href")]
    return author, toc


def _chapter_2kk(ch_url: str, ch_title: str) -> str:
    pages: list[str] = []
    cur_url = ch_url
    base_stem = ch_url.rsplit(".", 1)[0]
    for _ in range(5):
        final_u, html = _http_fetch("2kk", cur_url)
        soup = BeautifulSoup(html, "lxml")
        txt = _clean_chapter_text(soup.select_one("#chaptercontent"), ch_title)
        if txt:
            pages.append(txt)
        next_a = soup.find("a", string=re.compile(r"下一页"))
        if next_a and next_a.get("href"):
            href = urllib.parse.urljoin(final_u, next_a["href"])
            if href != cur_url and base_stem in href and "_" in href:
                cur_url = href
                continue
        break
    return "\n".join(pages).strip()


def _search_kk169(title: str, expected_author: str = ""):
    url = f"http://www.kk169.net/modules/article/search.php?q={urllib.parse.quote(title)}"
    final_u, html = _http_fetch("kk169", url)
    soup = BeautifulSoup(html, "lxml")
    for row in soup.select("div.c_row"):
        a = row.select_one(".c_subject a")
        if not a:
            continue
        bname = normalize_title(a.get_text(strip=True))
        if bname == title:
            spans = row.select("div.c_tag span")
            author = spans[1].get_text(strip=True) if len(spans) > 1 else ""
            if _authors_compatible(author, expected_author):
                return bname, author, urllib.parse.urljoin(final_u, a["href"])
    return None


def _toc_kk169(book_url: str):
    final_u, html = _http_fetch("kk169", book_url)
    soup = BeautifulSoup(html, "lxml")
    author = ""
    meta_a = soup.select_one('meta[property="og:novel:author"], meta[property="og:author"]')
    if meta_a and meta_a.get("content"):
        author = meta_a["content"].strip()
    toc_a = soup.select_one("a.b_hot")
    if toc_a and toc_a.get("href"):
        final_u, html = _http_fetch("kk169", urllib.parse.urljoin(final_u, toc_a["href"]))
        soup = BeautifulSoup(html, "lxml")
    links = soup.select(".chapter a")
    toc = [(a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"])) for a in links if a.get("href")]
    return author, toc


def _chapter_kk169(ch_url: str, ch_title: str) -> str:
    _, html = _http_fetch("kk169", ch_url)
    soup = BeautifulSoup(html, "lxml")
    return _clean_chapter_text(soup.select_one("div.acontent"), ch_title)


def _search_luoxiadushu(title: str, expected_author: str = ""):
    url = f"https://luoxiadushu.com/page/1/?s={urllib.parse.quote(title)}"
    final_u, html = _http_fetch("luoxiadushu", url)
    soup = BeautifulSoup(html, "lxml")
    for a in soup.select(".cat-search-item a"):
        bname = normalize_title(a.get_text(strip=True))
        if bname == title:
            author = ""
            if a.parent is not None:
                m = re.search(r"作者\s*[:：]\s*(\S+)", a.parent.get_text(" ", strip=True))
                if m:
                    author = m.group(1).strip()
            if _authors_compatible(author, expected_author):
                return bname, author, urllib.parse.urljoin(final_u, a["href"])
    return None


def _toc_luoxiadushu(book_url: str):
    final_u, html = _http_fetch("luoxiadushu", book_url)
    soup = BeautifulSoup(html, "lxml")
    author = ""
    ps = soup.select(".book-describe > p")
    for p in ps:
        t = p.get_text(strip=True)
        if "作者" in t:
            author = re.sub(r"^.*?作者[:：]\s*", "", t)
            break
    links = soup.select("#content-list ul li a")
    toc = [(a.get_text(strip=True), urllib.parse.urljoin(final_u, a["href"])) for a in links if a.get("href")]
    return author, toc


def _chapter_luoxiadushu(ch_url: str, ch_title: str) -> str:
    _, html = _http_fetch("luoxiadushu", ch_url)
    soup = BeautifulSoup(html, "lxml")
    return _clean_chapter_text(soup.select_one("#nr1"), ch_title)


SOURCES = [
    ("wxscs.com", "wxscs", _search_wxscs, _toc_wxscs, _chapter_wxscs),
    ("sangshixs.com", "sangshixs", _search_sangshixs, _toc_sangshixs, _chapter_sangshixs),
    ("kk169.net", "kk169", _search_kk169, _toc_kk169, _chapter_kk169),
    ("m.2kk.la", "2kk", _search_2kk, _toc_2kk, _chapter_2kk),
    ("xbotaodz.com", "xbotaodz", _search_xbotaodz, _toc_xbotaodz, _chapter_xbotaodz),
    ("luoxiadushu.com", "luoxiadushu", _search_luoxiadushu, _toc_luoxiadushu, _chapter_luoxiadushu),
]


def _pick_chapter_indices(toc: list[tuple[str, str]]) -> list[int]:
    """Select ~18 story chapter indices: early anchors + mid + late chapters."""
    n = len(toc)
    if n < 22:
        return []
    story_indices = [i for i in range(2, n) if not NOTICE_TITLE_RE.search(toc[i][0])]
    if len(story_indices) < 18:
        return []

    selected: list[int] = []
    # 12 early chapters starting around index 4..18
    early = [i for i in story_indices if i >= 4][:12]
    if len(early) < 10:
        early = story_indices[:12]
    selected.extend(early)

    # 3 mid chapters + 3 late chapters when book is long enough
    if len(story_indices) >= 40:
        mid_pos = len(story_indices) // 2
        for idx in story_indices[mid_pos : mid_pos + 3]:
            if idx not in selected:
                selected.append(idx)
        late_pos = max(mid_pos + 4, int(len(story_indices) * 0.85))
        for idx in story_indices[late_pos : late_pos + 3]:
            if idx not in selected:
                selected.append(idx)
    else:
        for idx in story_indices[-6:]:
            if idx not in selected:
                selected.append(idx)
    return sorted(set(selected))


def fetch_one_book(
    title: str,
    curated_author: str,
    genre: str,
    deadline: float,
) -> dict | None:
    if time.monotonic() > deadline:
        return None
    aliases_cfg = load_author_aliases()
    audit_reasons: list[str] = []
    for src_label, src_key, search_fn, toc_fn, ch_fn in SOURCES:
        if time.monotonic() > deadline:
            return None
        if src_key in _DEAD_SOURCES:
            continue
        try:
            hit = search_fn(title, curated_author)
        except Exception:
            _SOURCE_FAILS[src_key] += 1
            if _SOURCE_FAILS[src_key] >= 25:
                _DEAD_SOURCES.add(src_key)
            continue
        _SOURCE_FAILS[src_key] = 0
        if not hit:
            continue
        bname, search_author, book_url = hit
        try:
            toc_author, toc = toc_fn(book_url)
        except Exception:
            continue

        # Fast-fail author verification before fetching chapters
        toc_clean = str(toc_author or "").strip()
        search_clean = str(search_author or "").strip()
        if toc_clean and search_clean:
            c_toc = canonicalize_author(toc_clean, aliases_cfg)
            c_search = canonicalize_author(search_clean, aliases_cfg)
            if c_toc and c_search and c_toc != c_search:
                reason = f"{src_label}:search_toc_author_conflict({c_search!r}!={c_toc!r})"
                audit_reasons.append(reason)
                print(f"[audit-reject] title={bname} {reason}", flush=True)
                continue
        raw_author_str = toc_clean or search_clean
        try:
            resolve_and_verify_author(
                raw_author_str,
                curated_author=curated_author,
                title=bname,
                aliases_cfg=aliases_cfg,
            )
        except ValueError as exc:
            reason = f"{src_label}:{exc}"
            audit_reasons.append(reason)
            print(f"[audit-reject] {reason}", flush=True)
            continue

        wanted = _pick_chapter_indices(toc)
        if len(wanted) < 14:
            continue

        chapters_map: dict[int, dict] = {}
        with ThreadPoolExecutor(max_workers=4) as ch_pool:
            futs = {
                ch_pool.submit(ch_fn, toc[idx][1], toc[idx][0]): idx
                for idx in wanted
            }
            for fut in as_completed(futs):
                idx = futs[fut]
                try:
                    txt = fut.result()
                    ch_title = toc[idx][0].strip()
                    if _is_clean_chapter(ch_title, txt):
                        chapters_map[idx] = {
                            "index": idx,
                            "title": ch_title,
                            "text": txt,
                        }
                except Exception:
                    pass

        if len(chapters_map) < 12:
            continue

        # Deduplicate exact/prefix collisions inside book
        seen_hashes: set[str] = set()
        chapters: list[dict] = []
        for idx in sorted(chapters_map):
            ch = chapters_map[idx]
            sig = ch["text"][:320]
            if sig in seen_hashes:
                continue
            seen_hashes.add(sig)
            chapters.append(ch)
        if len(chapters) < 12:
            continue

        # Check early contiguous run >= 8
        run = 0
        best_run = 0
        prev = None
        for ch in chapters:
            if prev is None or ch["index"] - prev <= 3:
                run += 1
                best_run = max(best_run, run)
            else:
                run = 1
            prev = ch["index"]
        if best_run < 8:
            continue

        raw_author = (str(toc_author or "").strip() or str(search_author or "").strip())
        try:
            final_author, raw_author_clean = resolve_and_verify_author(
                raw_author,
                curated_author=curated_author,
                title=bname,
                aliases_cfg=aliases_cfg,
            )
        except ValueError as exc:
            reason = f"{src_label}:{exc}"
            audit_reasons.append(reason)
            print(f"[audit-reject] {reason}", flush=True)
            continue

        return {
            "title": bname,
            "author": final_author,
            "scrapedAuthor": raw_author_clean,
            "genre": genre,
            "source": src_label,
            "totalToc": len(toc),
            "chapters": chapters,
        }
    if audit_reasons:
        print(f"[audit-reject-final] title={title} curated={curated_author!r} reasons={audit_reasons}", flush=True)
    return None


def save_atomic(path: Path, books: list[dict]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(
        json.dumps({"books": books}, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    os.replace(str(tmp), str(path))


def verify_zero_overlap(books: list[dict], forbidden: set[str]) -> None:
    overlap = [b["title"] for b in books if normalize_title(b.get("title", "")) in forbidden]
    assert not overlap, f"LEAKAGE ERROR: crawled books overlap frozen test sets: {overlap}"


def main() -> None:
    parser = argparse.ArgumentParser(description="Crawl additional clean training books.")
    parser.add_argument("--out", default=str(OUT_DEFAULT))
    parser.add_argument("--target-books", type=int, default=200)
    parser.add_argument("--max-minutes", type=float, default=10.0)
    parser.add_argument("--workers", type=int, default=10)
    args = parser.parse_args()

    out_path = Path(args.out)
    forbidden = load_forbidden_titles()
    existing_c200 = load_existing_c200_titles()

    books_out: list[dict] = []
    seen_titles: set[str] = set()
    if out_path.is_file():
        prev = json.loads(out_path.read_text(encoding="utf-8"))
        for b in prev.get("books", []):
            nt = normalize_title(b.get("title", ""))
            if nt and nt not in forbidden and nt not in existing_c200 and nt not in seen_titles:
                seen_titles.add(nt)
                books_out.append(b)
        print(f"[resume] loaded {len(books_out)} existing clean books from {out_path}")

    # Filter candidate list strictly
    queue: list[tuple[str, str, str]] = []
    seen_cand: set[str] = set()
    for title, author, genre, _tag in CANDIDATE_BOOKS:
        nt = normalize_title(title)
        if not nt or nt in forbidden or nt in existing_c200 or nt in seen_titles or nt in seen_cand:
            continue
        seen_cand.add(nt)
        queue.append((nt, author, genre))

    print(
        f"CRAWL_START existing={len(books_out)} target={args.target_books} "
        f"candidates={len(queue)} forbidden_frozen={len(forbidden)} max_min={args.max_minutes}"
    )

    deadline = time.monotonic() + args.max_minutes * 60.0
    lock = threading.Lock()
    stop_event = threading.Event()
    t0 = time.monotonic()

    if len(books_out) < args.target_books and queue:
        pool = ThreadPoolExecutor(max_workers=args.workers)
        try:
            futs = {}
            for nt, author, genre in queue:
                if len(books_out) >= args.target_books or time.monotonic() > deadline:
                    break
                f = pool.submit(fetch_one_book, nt, author, genre, deadline)
                futs[f] = (nt, author, genre)

            pending = set(futs.keys())
            while pending and len(books_out) < args.target_books and time.monotonic() <= deadline:
                done, pending = wait(pending, timeout=5.0, return_when=FIRST_COMPLETED)
                for fut in done:
                    nt, author, genre = futs[fut]
                    try:
                        book = fut.result()
                    except Exception:
                        book = None
                    if book is not None:
                        with lock:
                            bnt = normalize_title(book["title"])
                            if bnt not in forbidden and bnt not in existing_c200 and bnt not in seen_titles:
                                if len(books_out) < args.target_books:
                                    seen_titles.add(bnt)
                                    books_out.append(book)
                                    n_now = len(books_out)
                                    if n_now % 10 == 0:
                                        save_atomic(out_path, books_out)
                                        print(
                                            f"  [ckpt] {n_now}/{args.target_books} elapsed={time.monotonic()-t0:.1f}s "
                                            f"last={book['title']}({book['author']})[{book['source']},chs={len(book['chapters'])}]",
                                            flush=True,
                                        )
                if len(books_out) >= args.target_books or time.monotonic() > deadline:
                    stop_event.set()
                    for p in pending:
                        p.cancel()
                    break
        finally:
            pool.shutdown(wait=False, cancel_futures=True)

    verify_zero_overlap(books_out, forbidden)
    save_atomic(out_path, books_out)

    # Hard check against holdout_100 and widespan_40 explicitly
    for frozen_name in ("corpus_holdout_100.json", "corpus_widespan_40.json"):
        p = BGE_EVAL_DIR / frozen_name
        fdata = json.loads(p.read_text(encoding="utf-8"))
        ftitles = {normalize_title(b.get("title", "")) for b in fdata.get("books", [])}
        crawled_titles = {normalize_title(b.get("title", "")) for b in books_out}
        overlap = ftitles & crawled_titles
        assert not overlap, f"Overlap with {frozen_name}: {overlap}"

    author_counts = Counter(normalize_author(b.get("author", "")) for b in books_out if normalize_author(b.get("author", "")))
    genre_counts = Counter(b.get("genre", "") for b in books_out)
    source_counts = Counter(b.get("source", "") for b in books_out)
    multi_authors = {a: c for a, c in author_counts.items() if c >= 2}
    print(
        f"\nCRAWL_DONE books={len(books_out)} chapters={sum(len(b['chapters']) for b in books_out)} "
        f"elapsed={time.monotonic()-t0:.1f}s multi_book_authors_in_extra={len(multi_authors)}"
    )
    print("GENRE_COUNTS:", dict(sorted(genre_counts.items())))
    print("SOURCE_COUNTS:", dict(sorted(source_counts.items())))
    print("ZERO_OVERLAP_ASSERTIONS_PASSED: holdout_100=0 widespan_40=0 all_frozen=0")


if __name__ == "__main__":
    main()
