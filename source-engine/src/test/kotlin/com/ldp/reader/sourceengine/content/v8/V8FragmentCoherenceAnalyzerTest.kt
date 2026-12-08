package com.ldp.reader.sourceengine.content.v8

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V8FragmentCoherenceAnalyzerTest {
    private fun ownReferenceChapters(): List<String> = listOf(
        """
        暮色沉入青玄宗山腰，顾南衣提着一盏青铜古灯沿石阶走回竹院，庭前灵泉发出清越水声。
        沈听澜早已候在廊下石桌旁，见顾南衣归来，便将半卷绘满雷纹的剑诀拓本推到灯影之下。
        两人借着青铜古灯的微光核对剑诀口诀，顾南衣指尖轻叩剑匣，提及昨夜后山阵盘曾现异动。
        沈听澜闻言微微点头，叮嘱顾南衣明晨先去藏经阁查明三百年前青玄宗旧案，再作打算。
        山风拂过竹林，青铜古灯火苗摇曳不定，映得庭中青石板泛起一层淡青色微光。
        顾南衣收起拓本与竹简，又从袖中取出昨日在坊市买来的玄铁符纸铺在石桌上仔细裁切。
        沈听澜提壶为两人续上热茶，轻声分析黑煞教近来频频窥探青玄宗护山阵眼的真实用意。
        谈毕正事，顾南衣回到东厢静室打坐调息，将剑诀口诀在识海中连贯推演了三遍方才歇下。
        夜半时分庭外灵泉微响，竹影在青石墙上轻轻晃动，顾南衣指尖法印缓缓收拢归于平静。
        """.trimIndent(),
        """
        翌晨大雾未散，顾南衣独自踏入青玄宗藏经阁二层，架上满是前代长老留下的阵盘残注。
        守阁老者坐在窗边翻阅旧账，瞥见顾南衣腰间玉牌，随口提起三百年前雷泽禁制崩裂之事。
        顾南衣顺着老者指点的方向抽出那册玄铁封皮手札，里面恰记录着沈听澜师门先辈的姓氏。
        半个时辰后沈听澜也赶到藏经阁，两人对照手札与剑诀口诀，终于串起阵盘缺角之谜。
        临下楼时山钟三响，顾南衣将拓本收入袖中，与沈听澜并肩穿过雾气回到竹院。
        守阁老者目送顾南衣与沈听澜走下木梯，转头望向窗外云海，轻轻合上手中泛黄的宗门卷宗。
        回到竹院后，顾南衣立刻按照手札所载方位在院中摆出九枚青铜阵旗反复校验灵力流转。
        沈听澜站在一旁手持朱砂笔记录每枚阵旗的灵光明暗，忙到午后才将全部数值核校完毕。
        午膳过后两人略作休整，便开始收拾随身丹药与护身符箓，只等夜色降临前往后山探阵。
        """.trimIndent(),
        """
        夜雨再起，竹院檐水滴落成线，顾南衣在室内盘膝运转剑诀口诀，剑匣嗡鸣不止。
        沈听澜站在窗外檐下替他护法，留意到远处后山阵坛方向忽有一道微弱灵光一闪即逝。
        待顾南衣收功推门而出，沈听澜立刻说出方才异象，两人当即决定携带青铜古灯前往探查。
        行至半山石径，石缝间果然残留着与藏经阁手札吻合的玄色阵纹，顾南衣俯身细细描摹。
        直到三更鼓响两人才悄然返回竹院，商定次日请师尊出关再议阵坛之事。
        踏进竹院大门时，雨势渐渐转小，沈听澜抖落斗篷上的水珠，顺手将青铜古灯挂回廊下。
        顾南衣取出宣纸重绘方才在半山石缝中所见的玄色阵纹，与藏经阁手札里的残图一一比对。
        比对之下果然发现其中两处节点与青玄宗主阵脉络相连，若不及时修补恐致山门灵气外泄。
        沈听澜见顾南衣神色凝重，便安慰他待明日师尊出关定夺后，两人一同前往雷泽加固阵眼。
        """.trimIndent(),
        """
        翌日下午师尊出关召见顾南衣与沈听澜，接过两人呈上的玄色阵纹摹本沉吟良久。
        正殿香炉青烟袅袅，师尊取出半枚残缺阵盘与摹本相合，果然严丝合缝毫无偏差。
        顾南衣请命独自前往雷泽边缘验证旧阵眼，沈听澜则留守青玄宗照看竹院与藏经阁。
        临别前师尊将青玄宗祖传护身玉符交到顾南衣手中，叮嘱遇险即刻传讯回山。
        夜幕降临时顾南衣御剑离开山门，青铜古灯微光沿着山脊逐渐隐入云海。
        沈听澜站在山门石牌坊前目送剑光远去，直至夜风吹散云雾才转身返回藏经阁轮值。
        守阁老者得知顾南衣已携祖传玉符前往雷泽，便从暗格里又取出两张避雷灵符交给沈听澜备用。
        此后三日青玄宗上下外松内紧，沈听澜每日傍晚都会沿竹院后山石径巡查一圈以防黑煞教偷袭。
        第四日清晨东方天际刚泛鱼肚白，沈听澜怀中传讯玉佩忽然微微发烫，正是顾南衣从雷泽发来的平安讯息。
        """.trimIndent()
    )

    private fun multiBookSentenceSoupTail(lineCount: Int = 22): List<String> = listOf(
        "清晨街角早餐铺飘出豆浆香气，林伟拧开保温杯看了一眼手机里的股票行情。",
        "星际联邦第三舰队刚刚跃迁出猎户座旋臂，副官发现跃迁引擎冷却液开始报警。",
        "御花园石阶边，萧贵妃抚摸着白猫轻笑一声，示意贴身宫女把蜜饯端去东暖阁。",
        "病房走廊尽头灯火通明，主治医师摘下口罩对陈太太解释明早手术的麻醉风险。",
        "足球场南侧看台爆发出震耳欲聋的欢呼，前锋带球突破两名后卫起脚劲射。",
        "黑暗地下实验室里，机械义体发出低频嗡鸣，黑客正在尝试破解生物防火墙。",
        "古玩市场深处摊位前，老周举起放大镜端详那只缺口的青花瓷碗犹豫不决。",
        "沙漠绿洲边缘风沙骤起，骆驼商队赶在日落前把帐篷固定在背风沙丘后面。",
        "幼儿园放学铃响起时，王阿姨蹲下身帮小宇重新系紧松开的蓝色运动鞋带。",
        "交易所电子大屏一片绿意，基金经理眉头紧锁翻动着昨晚刚打印的财务报表。",
        "雪山半腰木屋内炉火正旺，登山队长掏出卫星电话核对明晨冲顶的气象窗口。",
        "夜市烧烤摊烟雾缭绕，几个刚考完试的大学生举起冰镇汽水碰杯庆祝暑假。",
        "考古队在墓道尽头停下脚步，手电光柱扫过壁画上奇异的羽蛇神图腾。",
        "婚礼司仪清了清嗓子走上花门舞台，台下亲友纷纷举起手机准备录下宣誓。",
        "海岸边礁石激起雪白浪花，老渔民检查完渔网破口便推着小木船下水收笼。",
        "深夜咖啡馆只剩靠窗一桌客人，设计师盯着数位板反复修改最后一张海报。",
        "古代驿站马夫牵来两匹枣红骏马，提醒江湖侠客前方黑松林近日颇不安宁。",
        "高中晚自习教室安静极了，窗外蝉鸣阵阵，同桌悄悄递来半块薄荷橡皮。",
        "远洋货轮甲板上集装箱码得整整齐齐，大副拿着对讲机核对今日泊位编号。",
        "拍卖行后台休息室里，鉴定师摘下白手套轻声告知经理那幅山水画系属赝品。",
        "城市地铁早高峰车厢拥挤不堪，上班族戴着降噪耳机默背今天的英文讲稿。",
        "农家小院石榴树下摆着竹凉床，奶奶摇着蒲扇给孙女讲述从前河边捉萤火虫。",
        "电竞馆蓝色聚光灯瞬间亮起，解说员语速飞快分析打野选手绕后包抄的时机。",
        "热带雨林深处浓雾弥漫，植物学家小心采集叶片背面的罕见蕨类孢子样本。"
    ).take(lineCount)

    @Test
    fun detectsShortAndMidLengthVipPreviewWithHardBreakAndWholeChapterSoup() {
        val refs = ownReferenceChapters()
        val cast = V8BookCastProfile.build(refs)
        val world = V8WorldFingerprint.build(refs, cast.members.mapTo(HashSet()) { it.name })
        val salient = V8SalientNgramProfile.build(refs)
        assertTrue(cast.reliable)

        val preview = listOf(
            "顾南衣收起剑诀步出竹院，夜风掠过青石板。",
            "前面黑影骤然晃动，仿佛有什么东西正悄然逼近。",
            "顾南衣凝视石阶" // 7-char unpunctuated VIP hard break
        )
        val soup22 = multiBookSentenceSoupTail(22)
        val shortLines = preview + soup22
        val shortRes = analyzeLines("第500章 夜探", shortLines, cast, world, salient, peerMedianLength = 4_100)
        assertTrue("expected confirmed hard-break ~1170 soup, got $shortRes", shortRes.confirmed)
        assertTrue(shortRes.hardBreak)
        assertNotNull(shortRes.splitOffset)

        // VIP preview ending cleanly with '。' + ~1950 chars of soup tail
        val punctPreview = listOf(
            "顾南衣在藏经阁翻阅玄铁手札，沈听澜提着青铜古灯站在身旁仔细核对。",
            "两人商议片刻后决定先封锁山门阵盘，再查清黑煞教密探究竟躲在何处。",
            "顾南衣推开石门走出大殿，眼前云海翻涌不止。"
        )
        val midSoupLines = punctPreview + multiBookSentenceSoupTail(24)
        val midRes = analyzeLines("第501章 线索", midSoupLines, cast, world, salient, peerMedianLength = 4_100)
        assertTrue("expected confirmed ~1950 soup even without hard break, got $midRes", midRes.confirmed)

        // Whole-chapter sentence soup (no VIP preview at all)
        val wholeSoupRes = analyzeLines("第502章 迷雾", multiBookSentenceSoupTail(24), cast, world, salient, peerMedianLength = 4_100)
        assertTrue("expected confirmed whole-chapter soup, got $wholeSoupRes", wholeSoupRes.confirmed)
    }

    @Test
    fun protectsShortCohesiveChapterSidePovPaginatedAndWatermarkLine() {
        val refs = ownReferenceChapters()
        val cast = V8BookCastProfile.build(refs)
        val world = V8WorldFingerprint.build(refs, cast.members.mapTo(HashSet()) { it.name })
        val salient = V8SalientNgramProfile.build(refs)

        // 1. Short (~1100-char) genuine chapter with own cast & coherent prose
        val shortOwnLines = listOf(
            "清晨细雨洒在青玄宗竹院青砖上，顾南衣早早起身擦拭长剑。",
            "沈听澜端着热茶走入廊下，笑道：「昨晚阵盘异动可曾查出端倪？」",
            "顾南衣接过茶盏轻轻抿了一口，答道：「后山阵纹似与三百年前旧案有关。」",
            "沈听澜皱眉思索片刻，从袖中取出那册泛黄剑诀拓本摊在石桌上。",
            "两人俯身细看拓本边角的朱砂批注，赫然发现与师尊遗留玉符纹理相同。",
            "「既如此，今日我们再去藏经阁二层核对一次。」顾南衣沉声提议。",
            "沈听澜点头应下，随手将桌上阵盘残片与剑诀拓本小心收入木匣。",
            "出院门时守山弟子前来禀报，山下药铺掌柜送来一封急信与两瓶丹药。",
            "顾南衣拆信扫过数行，与沈听澜对视一眼，神色顿时凝重了几分。",
            "信中所提黑煞教密探昨晚已在镇外露面，目标正是青玄宗藏经阁残卷。",
            "两人不敢耽搁半分，立刻转回正殿向师尊禀明山下急信所示变故。",
            "师尊听罢当机立断，命顾南衣与沈听澜即刻分头守住山门与竹院密室。"
        )
        val shortClean = analyzeLines("第18章 急信", shortOwnLines, cast, world, salient, peerMedianLength = 4_100)
        assertFalse("short coherent chapter must stay non-soup: $shortClean", shortClean.confirmed || shortClean.suspect)

        // 2. Side-POV coherent chapter (zero protagonist, repeating side characters & coherent paragraphs)
        val sidePovLines = listOf(
            "墨长老独自站在海神山悬崖边，望着下方翻滚的墨色海浪久久不语。",
            "身旁青年弟子韩清上前拱手道：「启禀墨长老，海神山北麓阵旗已尽数埋好。」",
            "墨长老微微颔首，从袖中取出一枚玄冰令牌交给韩清：「今夜你亲自盯着北麓阵眼。」",
            "韩清双手接过玄冰令牌仔细收好，又低声问道：「若七煞殿修士强攻阵眼该如何处置？」",
            "「无需与七煞殿正面对拼，只需催动玄冰令牌引动海潮封锁山道即可。」墨长老冷声吩咐。",
            "韩清领命转身下山，刚走到山腰石亭便迎面撞上同样赶来巡查阵眼的苏师姐。",
            "苏师姐打量着韩清手中令牌笑道：「墨长老竟连玄冰令牌都交给你了，看来北麓最要紧。」",
            "韩清苦笑着摇摇头，将墨长老方才交待七煞殿动向的密令低声转述给苏师姐听。",
            "两人并肩沿着石阶巡视海神山北麓阵旗，逐一检查每座阵眼灵石耗损情形。",
            "行至半途忽闻海面传来低沉号角，韩清与苏师姐脸色微变，齐齐望向雾海深处。",
            "三艘黑帆楼船正破开海浪缓缓靠岸，船首立着的正是七煞殿左使魏苍。",
            "韩清握紧玄冰令牌深吸一口气，传音让苏师姐先回海神山山顶通知墨长老开启主阵。"
        )
        val sideRes = analyzeLines("第590章 密令", sidePovLines, cast, world, salient, peerMedianLength = 4_100)
        assertFalse("coherent side-POV must not trigger soup: $sideRes", sideRes.confirmed || sideRes.suspect)

        // 3. Watermark trailing after terminal punctuation (`。攫欝攫`) must not create fake hard break,
        // and paginated chapter titles like `(1/2)` are exempt from length-cliff prior.
        val watermarkLines = shortOwnLines.toMutableList().apply {
            this[1] = "沈听澜端着热茶走入廊下，笑着询问昨晚后山阵盘异动是否已经查出端倪。攫欝攫"
        }
        val wmRes = analyzeLines("第19章 急信(1/2)", watermarkLines, cast, world, salient, peerMedianLength = 4_100)
        assertFalse("trailing watermark after period must not trigger hard break: $wmRes", wmRes.hardBreak)
        assertFalse(wmRes.confirmed || wmRes.suspect)
    }

    @Test
    fun psbmtDetectorMarksVipSoupWrongConfirmedAndBlocksPollutedFutureRescue() {
        val refs = ownReferenceChapters()
        val detector = V8PsbmtDetector(maxResultCacheEntries = 0, maxCleanCacheEntries = 0)
        val vipSoupCurrent = (
            listOf(
                "顾南衣拎着青铜古灯踏出竹院，夜雨正急。",
                "顾南衣凝视阵盘"
            ) + multiBookSentenceSoupTail(22)
            ).joinToString("\n")
        val pollutedFuture = (
            listOf(
                "顾南衣回到藏经阁，却见阁门半掩。",
                "沈听澜低声询问"
            ) + multiBookSentenceSoupTail(22)
            ).joinToString("\n")

        val res = detector.detect(
            V8PsbmtInput(
                previousChapters = refs.mapIndexed { idx, txt -> V8ChapterContext(idx, "第${idx + 1}章", txt) },
                current = V8ChapterContext(20, "第21章 夜雨", vipSoupCurrent),
                nextChapters = listOf(V8ChapterContext(21, "第22章 藏经阁", pollutedFuture)),
                peerMedianLength = 4_100
            )
        )
        assertEquals(V8PsbmtStatus.WRONG_CONFIRMED, res.status)
        assertEquals(true, res.evidence["fragmentSoup"])
        assertEquals(true, res.evidence["dualStrongWrong"])
        assertFalse(res.evidence["futureRescue"] == true)
    }

    @Test
    fun detectsLongLateTailSoupAndSingleHitCastSoupWhilePreservingLongCleanProse() {
        val refs = ownReferenceChapters()
        val cast = V8BookCastProfile.build(refs, "青灯行")
        val world = V8WorldFingerprint.build(refs)
        val salient = V8SalientNgramProfile.build(refs)

        // 1. Coherent ~6000-char chapter must NOT be flagged by late-tail soup check.
        val longCoherentLines = buildList {
            repeat(55) { i ->
                val topic = when (i % 3) {
                    0 -> "夜雨顺着竹院青瓦淅沥滑落，顾南衣将青铜古灯挂上石柱，灯焰照亮檐下潮湿的青苔痕迹。"
                    1 -> "沈听澜推开藏经阁侧门，手里提着三江盟送来的檀木匣，低声说起黑水寨昨夜伏龙劲残局。"
                    else -> "石阶尽头茶烟未散，两人沿着竹院廊道细细核对旧案卷宗，灯芯噼啪炸出一点星火。"
                }
                add("$topic(${i + 1})")
            }
        }
        val coherentLongRes = analyzeLines(
            "第601章 夜雨连夜",
            longCoherentLines,
            cast,
            world,
            salient,
            peerMedianLength = 5_800
        )
        assertFalse("long coherent prose must remain clean: $coherentLongRes", coherentLongRes.confirmed)

        // 2. ~1900-char chapter where a short own prefix breaks into multi-book soup containing 1 coincidental own name.
        val mediumSingleHitSoup = listOf(
            "顾南衣收好阵盘起身离开竹院，正准备赶往城南坊市。",
            "沿途修士交头接耳，忽然一阵灵气波动自云海"
        ) + listOf(
            "沈听澜端起冰镇可乐看了眼霓虹招牌，心里暗自盘算明天拍卖会的底价。"
        ) + multiBookSentenceSoupTail(15)
        val mediumSoupRes = analyzeLines(
            "第602章 长街夜话",
            mediumSingleHitSoup,
            cast,
            world,
            salient,
            peerMedianLength = 6_200
        )
        assertTrue("short hard-break soup with 1 coincidental cast hit must confirm: $mediumSoupRes", mediumSoupRes.confirmed)

        // 3. Long chapter with coherent own prefix (~3200 chars) + disjoint late-tail pirate soup (~850 chars)
        // including 1 coincidental own-cast hit in the soup tail.
        val soupTail = multiBookSentenceSoupTail(22)
        val lateTailSoupLines = buildList {
            repeat(72) { i ->
                add("顾南衣与沈听澜并肩行过竹院石阶，沿途商议三江盟与黑水寨旧约，掌心青铜古灯稳稳照亮前路(${i + 1})。")
            }
            addAll(soupTail.take(12))
            add("沈听澜端起冰镇可乐看了眼霓虹招牌，心里暗自盘算明天拍卖会的底价。")
            addAll(soupTail.drop(12))
        }
        val lateTailRes = analyzeLines(
            "第603章 晚风入户",
            lateTailSoupLines,
            cast,
            world,
            salient,
            peerMedianLength = 5_700
        )
        assertTrue("long chapter polluted with late-tail soup must confirm: $lateTailRes", lateTailRes.confirmed)

        // 4. Long coherent chapter ending with a short 16-line bulleted recommendation blurb (< 580 CJK / < 13 substantive lines)
        // must NOT trigger late-tail soup confirmation.
        val shortBlurbLines = listOf(
            "【新书预告：极夜降临之后的旧日遗响究竟来自何方？】",
            "【高塔之上沉睡千年的守望者何时苏醒？】",
            "【深海裂隙中的青铜祭坛仍旧回荡古老歌谣！】",
            "——他站在十字路口。",
            "“你听说过凌晨四点的钟楼吗？”",
            "“没听过。”路人甲摇摇头。",
            "“很好，那现在跟我一起翻开第一页吧。”",
            "城市霓虹在细雨里轻轻闪烁，便利店门铃忽然叮咚一响，柜台后的少年抬起头微笑。",
            "“欢迎光临，请问需要热咖啡还是冰汽水？”",
            "“随手拿两罐青柠苏打就行。”",
            "——故事从一张写满奇怪涂鸦的泛黄车票开始，所有答案都在末班列车终点等待揭晓。",
            "“准备好了吗？”",
            "“准备好了。”",
            "“那就出发吧！”",
            "（新书求收藏求追读！）",
            "“……？”"
        )
        val coherentWithBlurbLines = buildList {
            repeat(72) { i ->
                add("顾南衣与沈听澜并肩行过竹院石阶，沿途商议三江盟与黑水寨旧约，掌心青铜古灯稳稳照亮前路(${i + 1})。")
            }
            addAll(shortBlurbLines)
        }
        val blurbRes = analyzeLines(
            "第604章 晚灯微明",
            coherentWithBlurbLines,
            cast,
            world,
            salient,
            peerMedianLength = 5_700
        )
        assertFalse("short trailing author blurb must remain clean: $blurbRes", blurbRes.confirmed)
    }

    @Test
    fun detectsCompactUltraLateTailMultiBookSoupOnExtraLongChapterWhilePreservingCoherentEndings() {
        val refs = ownReferenceChapters()
        val cast = V8BookCastProfile.build(refs, "青灯行")
        val world = V8WorldFingerprint.build(refs)
        val salient = V8SalientNgramProfile.build(refs)

        val coherentPrefixLines = (1..108).map { i ->
            "顾南衣与沈听澜沿着青石长街勘查三江盟旧档，沿途核对黑水寨灵气波动记录(${i})。"
        }
        val compactMultiBookSoupTail = listOf(
            "程咬金挥舞宣花斧站在校场边哈哈大笑，望着远方烟尘说道这一战定要大获全胜，陛下自有厚赏赐下。",
            "白童惜盯着桌上的咖啡杯微微走神，陆先生轻声问道今晚是否还要加班处理财务报表以及并购条款。",
            "周然收起飞剑纵身掠入迷雾幽谷，韩长老提醒众人前方禁制危机四伏切勿轻举妄动以免触动杀阵。",
            "赵无极冷哼一声震碎金色符箓，对王腾说道区区残阵也想困住我等神宗传人，简直自寻死路罢了。",
            "叶知秋推开便利店玻璃门买了一瓶苏打水，转身看见林小婉正站在地铁站台前挥手示意快上末班车。",
            "陈北玄负手立于云海之巅俯瞰万城灯火，苏仙子淡淡问道百年之约是否还算数，莫要忘了当日誓言。",
            "陈大勇启动火星殖民地第三号反应堆，刘博士皱眉看着传感器屏幕上的红灯闪烁不断，准备紧急停机。",
            "张少游把玩着黑色玉简嘴角露出一抹笑意，李掌门沉声道此事绝不可泄露给外宗之人，否则后果难料。",
            "孙天宇踩着银色滑板穿过霓虹夜市街巷，周老板笑着递来两串刚烤好的鱿鱼须招呼熟客先坐一会儿。"
        )
        val extraLongWithCompactSoup = coherentPrefixLines + compactMultiBookSoupTail
        assertTrue(extraLongWithCompactSoup.joinToString("").length >= 4_500)

        val res = analyzeLines(
            "第701章 长章尾汤",
            extraLongWithCompactSoup,
            cast,
            world,
            salient,
            peerMedianLength = 4_800
        )
        assertTrue("5000+ char chapter ending in 9-paragraph disjoint multi-book soup must confirm: $res", res.confirmed)

        val normalExtraLong = coherentPrefixLines + (96..104).map { i ->
            "顾南衣收起手中青铜古灯，对沈听澜说道今日三江盟卷宗已经全部厘清(${i})。"
        }
        val normalRes = analyzeLines(
            "第702章 长章善终",
            normalExtraLong,
            cast,
            world,
            salient,
            peerMedianLength = 4_800
        )
        assertFalse("coherent extra-long ending must stay clean: $normalRes", normalRes.confirmed)
    }

    private fun analyzeLines(
        title: String,
        lines: List<String>,
        cast: V8BookCastProfile,
        world: V8WorldFingerprint,
        salient: V8SalientNgramProfile,
        peerMedianLength: Int?
    ): V8FragmentSoupResult {
        val offsets = ArrayList<Int>(lines.size)
        var cursor = 0
        lines.forEach { line ->
            offsets.add(cursor)
            cursor += line.length
        }
        return V8FragmentCoherenceAnalyzer.analyze(
            chapterTitle = title,
            cleanedBody = lines.joinToString(""),
            keptLines = lines,
            keptLineOffsets = offsets,
            castProfile = cast,
            worldFingerprint = world,
            salientProfile = salient,
            peerMedianLength = peerMedianLength
        )
    }
}
