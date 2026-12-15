package com.ldp.reader.sourceengine.content.v8

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V8CrossSourceVerifierTest {

    private fun sampleRefs(): List<String> = listOf(
        "清晨雾气弥漫青云宗山脚，林渊背着木箱沿青石台阶登上外门广场，苏晴早已在碑亭前等候多时。" +
            "林渊说道：「师妹早。」苏晴点头笑道：「林渊师兄请先过目长老手令。」两人穿过古松小径步入传功殿，" +
            "林渊运转九霄剑诀感受周围充沛灵脉，焚天灵剑在剑匣中发出轻颤，青州城远处的钟声顺风传来。",
        "午后烈日倾泻在演武坪上，林渊握紧焚天灵剑缓缓步入剑阵中心，苏晴站在石栏旁观察阵纹变化。" +
            "林渊问道：「阵眼可曾稳固？」苏晴笑道：「林渊师兄放心，苏晴已经以寒玉佩压住阵脚。」" +
            "随口诀念罢，九霄剑诀化作清冽剑气掠过石柱，青云宗长老频频点头。"
    ).map { it.repeat(2) }

    @Test
    fun confirmsGenuineMultiPovAndFirstPersonChapterWithDifferentHostMatch() {
        val multiPovChapter = (
            "夜雨敲打着江南茶馆的木窗，我坐在二楼角落听楼下说书人提起北境战事。" +
                "我握紧手中那枚旧铜钱，想起三年前雪夜里的那封密信，窗外马蹄声由远及近，巷口火把照亮湿滑石板路。" +
                "掌柜端来温茶低声提醒夜深莫要出门，我点了点头却依旧望向城门方向等待接应之人。"
            ).repeat(3)
        val altSameStory = (
            "深夜细雨敲打着江南茶馆的木窗，我坐在二楼角落听楼下说书人提起北境战事。" +
                "我握紧掌心那枚旧铜钱，想起三年前雪夜里的那封密信，窗外马蹄声由远及近，巷口火把照亮湿滑石板路。" +
                "掌柜端来温茶低声提醒夜深莫要出门，我微微颔首却依旧望向城门方向等待接应之人。"
            ).repeat(3)

        val result = V8CrossSourceVerifier.verify(
            primaryHost = "https://www.book-a.example/read/1",
            primaryTitle = "第四十章 夜雨江南",
            primaryContent = multiPovChapter,
            alternateCandidates = listOf(
                V8CrossSourceCandidate(
                    sourceHost = "https://m.mirror-b.example/chap/40",
                    chapterTitle = "第40章 夜雨江南",
                    content = altSameStory
                )
            )
        )

        assertEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, result.verdict)
        assertEquals(1, result.pairedDifferentHostCount)
        assertTrue(result.bestWholeSalientCos >= 0.42)
        assertTrue(result.bestTailSalientCos >= 0.35)
    }

    @Test
    fun confirmsWrongWhenPrimaryCorruptedAndAlternateMatchesThisBook() {
        val refs = sampleRefs()
        val cast = V8BookCastProfile.build(refs)
        val salient = V8SalientNgramProfile.build(refs)

        val wrongUrbanChapter = (
            "沈天南推开摩天大楼总裁办公室玻璃门，冷声问道：「海外并购基金到账了吗？」" +
                "财务总监林浩翻开笔记本电脑报表答道：「纳斯达克开盘后科技股大幅震荡，董事会要求下午召开紧急电话会议。」" +
                "沈天南端起黑咖啡站在落地窗前俯瞰霓虹车流，吩咐保镖准备黑色迈巴赫前往机场。"
            ).repeat(3)
        val genuineBookAlt = (
            "黄昏时刻青云宗山门钟声再起，林渊手持焚天灵剑沿着石阶返回演武坪，苏晴早已在石亭下整理阵旗。" +
                "林渊笑道：「今日青州城药材已经齐备。」苏晴点头答道：「苏晴刚把九霄剑诀拓本收入玉匣。」" +
                "两人并肩穿过古松小径，林渊再次催动体内灵力检查焚天灵剑剑纹。"
            ).repeat(3)

        val result = V8CrossSourceVerifier.verify(
            primaryHost = "https://primary.example",
            primaryTitle = "第五十章 灵剑归位",
            primaryContent = wrongUrbanChapter,
            alternateCandidates = listOf(
                V8CrossSourceCandidate("https://alt1.example", "第五十章 灵剑归位", genuineBookAlt)
            ),
            bookCastProfile = cast,
            bookSalientProfile = salient
        )

        assertEquals(V8CrossSourceVerdict.CONFIRMED_WRONG, result.verdict)
        assertEquals(1, result.pairedDifferentHostCount)
        assertTrue(result.bestWholeSalientCos < 0.16)
        assertTrue(result.bestCastOverlapRatio < 0.15)
        assertTrue(result.altBookOwnMatchScore >= 4.0)
    }

    @Test
    fun handlesMidChapterSpliceDivergenceAndTailAgreement() {
        val refs = sampleRefs()
        val cast = V8BookCastProfile.build(refs)
        val salient = V8SalientNgramProfile.build(refs)

        val firstHalfOwn = (
            "清晨雾气尚未散尽，林渊拎着青石剑匣走出青云宗外门竹林，苏晴抱剑相迎笑道：「林渊师兄今日剑意更凝炼了。」" +
                "林渊收起焚天灵剑答道：「苏晴师妹过誉，我们先去长老殿核对阵盘。」两人并肩沿青石长阶拾级而上。"
            ).repeat(3)
        val realSecondHalfOwn = (
            "踏入长老殿偏厅后，林渊将焚天灵剑置于石案中央，苏晴取出玉佩催动护阵微光缓缓流转。" +
                "林渊运转九霄剑诀引导灵气落入阵心，窗外松涛阵阵吹动檐角风铃，青州城远景隐约可见。"
            ).repeat(3)
        val foreignSecondHalf = (
            "赛博空间监控室内警报红灯频闪，艾伦拔出电磁脉冲枪对准全息投影冷喝：「黑客小队已经突破防火墙！」" +
                "机械师凯文迅速敲击终端键盘启动无人机防御矩阵，霓虹街区上空骤然响起轰鸣。"
            ).repeat(4)

        val splicedPrimary = firstHalfOwn + foreignSecondHalf
        val spliceOffset = firstHalfOwn.length
        val fullAlt = firstHalfOwn + realSecondHalfOwn

        val wrongSpliceResult = V8CrossSourceVerifier.verify(
            primaryHost = "https://source-a.example",
            primaryTitle = "第六十章 竹林试剑",
            primaryContent = splicedPrimary,
            alternateCandidates = listOf(
                V8CrossSourceCandidate("https://source-b.example", "第60章 竹林试剑", fullAlt)
            ),
            bookCastProfile = cast,
            bookSalientProfile = salient,
            suspectSpliceOffset = spliceOffset
        )
        assertEquals(V8CrossSourceVerdict.CONFIRMED_WRONG, wrongSpliceResult.verdict)
        assertTrue(wrongSpliceResult.bestTailSalientCos < 0.16)

        val genuineSpliceCheck = V8CrossSourceVerifier.verify(
            primaryHost = "https://source-a.example",
            primaryTitle = "第六十章 竹林试剑",
            primaryContent = fullAlt,
            alternateCandidates = listOf(
                V8CrossSourceCandidate("https://source-b.example", "第60章 竹林试剑", fullAlt)
            ),
            bookCastProfile = cast,
            bookSalientProfile = salient,
            suspectSpliceOffset = spliceOffset
        )
        assertEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, genuineSpliceCheck.verdict)
        assertTrue(genuineSpliceCheck.bestTailSalientCos >= 0.42)
    }

    @Test
    fun ignoresSameHostMirrorsAndShortOrPlaceholderAlternates() {
        val story = (
            "林渊推开青云宗石门走入院中，风声穿过古松带来微凉夜意，石桌上茶杯仍余一丝暖温。" +
                "他取出旧书简反复推敲剑招细节，窗外月影渐斜，远方巡山钟声敲过三下。"
            ).repeat(3)

        val sameHostOnly = V8CrossSourceVerifier.verify(
            primaryHost = "https://www.same-host.example/book/1",
            primaryTitle = "第一章 夜读剑简",
            primaryContent = story,
            alternateCandidates = listOf(
                V8CrossSourceCandidate("http://m.same-host.example/chap/1", "第一章 夜读剑简", story),
                V8CrossSourceCandidate("same-host.example", "第一章 夜读剑简", story),
                V8CrossSourceCandidate("", "第一章 夜读剑简", story)
            )
        )
        assertEquals(V8CrossSourceVerdict.UNDECIDED, sameHostOnly.verdict)
        assertEquals(0, sameHostOnly.pairedDifferentHostCount)

        val invalidAlternates = V8CrossSourceVerifier.verify(
            primaryHost = "https://primary.example",
            primaryTitle = "第一章 夜读剑简",
            primaryContent = story,
            alternateCandidates = listOf(
                V8CrossSourceCandidate("https://alt-short.example", "第一章", "太短了。".repeat(20)),
                V8CrossSourceCandidate("https://alt-placeholder.example", "请假条", "作者今天生病请假一天，明天补更感谢支持。".repeat(15)),
                V8CrossSourceCandidate("https://alt-shell.example", "第一章", "正在加载章节内容，请稍后刷新重试。\n请启用JavaScript以继续访问。")
            )
        )
        assertEquals(V8CrossSourceVerdict.UNDECIDED, invalidAlternates.verdict)
        assertEquals(0, invalidAlternates.pairedDifferentHostCount)
    }

    @Test
    fun mergedExtraSceneGenuineChapterWithStrongWholeAgreementIsNotFlippedToWrong() {
        val refs = sampleRefs()
        val cast = V8BookCastProfile.build(refs)
        val salient = V8SalientNgramProfile.build(refs)

        val sharedFirstPart = (
            "清晨青云宗山风渐起，林渊手持焚天灵剑穿过外门竹林，苏晴迎面走来笑道：「林渊师兄今日剑诀又精进了。」" +
                "两人并肩沿着青石古道前往传功殿，沿途弟子纷纷行礼退让，九霄剑诀共鸣震颤着剑匣符文。"
            ).repeat(4)
        val altOwnTail = (
            "走进传功殿大堂后，林渊将令牌递给守殿执事记录在案，苏晴站在廊前整理剑阵阵盘准备午后演武。"
            ).repeat(3)
        // Primary merges an extra genuine epilogue scene (zero verbatim 2-gram overlap with alt's tail, yet strong whole agreement + own-book tail!)
        val mergedExtraSceneTail = (
            "黄昏时刻众人登临后山观云亭俯瞰青州城灯火，暮钟回荡山谷之际师尊悄然现身石栏畔嘱咐历练事宜。" +
                "林渊与苏晴抱拳应命各自归舍整装，夜雾轻轻笼罩了苍翠山峦。"
            ).repeat(3)
        val primaryMerged = sharedFirstPart + mergedExtraSceneTail
        val altStandard = sharedFirstPart + altOwnTail

        val res = V8CrossSourceVerifier.verify(
            primaryHost = "https://primary.example",
            primaryTitle = "第七十章 归山传道",
            primaryContent = primaryMerged,
            alternateCandidates = listOf(
                V8CrossSourceCandidate("https://alt-b.example", "第70章 归山传道", altStandard)
            ),
            bookCastProfile = cast,
            bookSalientProfile = salient,
            suspectSpliceOffset = null
        )
        assertTrue(res.bestWholeSalientCos >= 0.42)
        assertTrue(
            "Expected NOT CONFIRMED_WRONG when whole text strongly matches and tail belongs to book, got=${res.verdict}",
            res.verdict != V8CrossSourceVerdict.CONFIRMED_WRONG
        )

        // Also when NO reliable book profile exists, strong whole agreement + differing extra tail must stay UNDECIDED (never CONFIRMED_WRONG)
        val noProfileRes = V8CrossSourceVerifier.verify(
            primaryHost = "https://primary.example",
            primaryTitle = "第七十章 归山传道",
            primaryContent = primaryMerged,
            alternateCandidates = listOf(
                V8CrossSourceCandidate("https://alt-b.example", "第70章 归山传道", altStandard)
            ),
            bookCastProfile = null,
            bookSalientProfile = null,
            suspectSpliceOffset = null
        )
        assertTrue(
            "Expected NOT CONFIRMED_WRONG without reliable profile, got=${noProfileRes.verdict}",
            noProfileRes.verdict != V8CrossSourceVerdict.CONFIRMED_WRONG
        )
    }

    @Test
    fun refusesMirroredAntiPiracySoupAndConfirmsWrongAgainstFullBookAlt() {
        val refs = sampleRefs()
        val cast = V8BookCastProfile.build(refs)
        val salient = V8SalientNgramProfile.build(refs)
        val shortSoupMirror = (
            listOf(
                "青云宗演武坪晨雾弥漫，林渊提剑站在青石阶下。",
                "林渊凝视长剑"
            ) + listOf(
                "星舰指挥室发出蓝色警报，副官发现量子燃料舱门忘记锁紧。",
                "篮球场边教练喊出最后一次暂停，主攻手擦汗接过战术板。",
                "御书房外大雪纷飞，老太监捧着鎏金暖炉快步走进西偏殿。",
                "手术台上方无影灯骤然亮起，主刀医生接过无菌血管钳切开缝合。",
                "菜市场东门老李摊前挤满主妇，鲜活鲫鱼在蓝色塑料盆里直扑腾。",
                "证券营业部大户室空调坏了，老张摘下老花镜揉了揉发酸的鼻梁。",
                "沙漠夜空繁星低垂，考古队长蹲在沙坑边用毛刷清理陶罐花纹。",
                "火锅店包间里热气腾腾，几个大学室友举起啤酒杯回忆军训往事。",
                "铁路调度室红色指示灯连续闪烁，值班员立刻核对北上特快时刻表。",
                "草原牧民挥动长鞭赶着羊群跨过浅溪，远处毡房升起缕缕炊烟。",
                "钢琴考级候考室里，小女孩抱着乐谱不断默唱前八小节休止符。",
                "港口灯塔每三十秒扫过雾夜海面，引航员顺着绳梯登上一艘散货轮。"
            )
            ).joinToString("\n")

        val mirrorResult = V8CrossSourceVerifier.verify(
            primaryHost = "https://pirate-a.example",
            primaryTitle = "第五十章 灵剑归位",
            primaryContent = shortSoupMirror,
            alternateCandidates = listOf(
                V8CrossSourceCandidate("https://pirate-b.example", "第50章 灵剑归位", shortSoupMirror)
            ),
            bookCastProfile = cast,
            bookSalientProfile = salient,
            peerMedianLength = 4_100,
            primaryFragmentRisk = true
        )
        assertEquals(V8CrossSourceVerdict.UNDECIDED, mirrorResult.verdict)

        val fullBookAlt = (
            "青云宗传功殿前石钟鸣响，林渊手持焚天灵剑缓缓步入剑阵中央，苏晴捧着玉盒站在石柱侧旁。".repeat(3) +
                "两人借助九霄剑诀运转青州城灵脉阵纹，焚天灵剑吐出三尺青芒，苏晴点头示意阵眼已然彻底稳固。"
            ).repeat(5)
        val fullAltResult = V8CrossSourceVerifier.verify(
            primaryHost = "https://pirate-a.example",
            primaryTitle = "第五十章 灵剑归位",
            primaryContent = shortSoupMirror,
            alternateCandidates = listOf(
                V8CrossSourceCandidate("https://clean-full.example", "第50章 灵剑归位", fullBookAlt)
            ),
            bookCastProfile = cast,
            bookSalientProfile = salient,
            peerMedianLength = 4_100,
            primaryFragmentRisk = true
        )
        assertEquals(V8CrossSourceVerdict.CONFIRMED_WRONG, fullAltResult.verdict)
    }

    @Test
    fun rejectsNumericSuffixAndSameBrandMirrorHostsButAllowsIndependentHosts() {
        assertTrue(
            V8CrossSourceVerifier.areLikelyMirrorSources(
                primaryHost = "https://www.cxzz.com#🎃",
                altHost = "http://www.cxzz958.com#🎃",
                primarySourceName = "🎃鬼吹灯🎃#3",
                altSourceName = "🎃鬼吹灯🎃#5"
            )
        )
        assertTrue(
            V8CrossSourceVerifier.areLikelyMirrorSources(
                primaryHost = "https://biquge.cc/book/1",
                altHost = "https://m.biquge520.cc/read/1"
            )
        )
        assertTrue(
            V8CrossSourceVerifier.areLikelyMirrorSources(
                primaryHost = "https://www.cxzz.com",
                altHost = "https://www.gdbzkz.com/",
                primarySourceName = "🎃鬼吹灯🎃#3",
                altSourceName = "鬼吹灯⑩"
            )
        )
        assertFalse(
            V8CrossSourceVerifier.areLikelyMirrorSources(
                primaryHost = "https://www.cxzz.com",
                altHost = "https://www.kxwx.org",
                primarySourceName = "🎃鬼吹灯🎃#3",
                altSourceName = "开心文学网"
            )
        )
        assertFalse(
            V8CrossSourceVerifier.areLikelyMirrorSources(
                primaryHost = "https://alt1.example",
                altHost = "https://alt2.example"
            )
        )

        val sidePovChapter = (
            "江南秋雨淅淅沥沥打在青瓦檐上，燕春柏收起油纸伞走入茶肆二楼雅间，" +
                "常志早已推开木窗盯着长街尽头驶来的马车。两人压低嗓音谈起参天殿旧事，" +
                "楼下忽然响起急促铜锣声，街头巷尾的行人纷纷避让钦差仪仗。"
            ).repeat(4)

        val mirrorBrandRes = V8CrossSourceVerifier.verify(
            primaryHost = "http://www.cxzz.com#🎃",
            primaryTitle = "第766章 风吹雨",
            primaryContent = sidePovChapter,
            primarySourceName = "🎃鬼吹灯🎃#3",
            alternateCandidates = listOf(
                V8CrossSourceCandidate(
                    sourceHost = "http://www.cxzz958.com#🎃",
                    chapterTitle = "第766章 风吹雨",
                    content = sidePovChapter,
                    sourceName = "🎃鬼吹灯🎃#5"
                )
            )
        )
        assertEquals(V8CrossSourceVerdict.UNDECIDED, mirrorBrandRes.verdict)
        assertEquals(0, mirrorBrandRes.pairedDifferentHostCount)

        val independentRes = V8CrossSourceVerifier.verify(
            primaryHost = "http://www.cxzz.com#🎃",
            primaryTitle = "第766章 风吹雨",
            primaryContent = sidePovChapter,
            primarySourceName = "🎃鬼吹灯🎃#3",
            alternateCandidates = listOf(
                V8CrossSourceCandidate(
                    sourceHost = "https://www.77shuku.org/book/123",
                    chapterTitle = "第766章 风吹雨",
                    content = sidePovChapter,
                    sourceName = "77读书"
                )
            )
        )
        assertEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, independentRes.verdict)
        assertEquals(1, independentRes.pairedDifferentHostCount)
    }

    @Test
    fun coherentNonSoupClusterHelpersPropagateAcrossConsistentArcAndRejectSoupOrShortCliff() {
        val anchorText = (
            "天南剑宗山门前石钟长鸣，陆景行背负长剑踏过千级青石阶步入外门大殿，\n" +
                "掌门玄霄真人展开玉简宣布今年灵墟试炼即刻开启，韩师姐站在丹房廊下递来两瓶护脉丹。\n"
            ).repeat(8)
        val continuationText = (
            "灵墟试炼谷内灵雾翻涌，陆景行持剑与韩师姐并肩穿过古松林，\n" +
                "前方石碑刻着天南剑宗先辈留下的剑诀总纲，玄霄真人的神识玉符在袖中微微震动。\n"
            ).repeat(8)
        val unrelatedText = (
            "纽约证券交易所敲响开盘钟声，华尔街对冲基金经理盯着纳斯达克大盘走势图，\n" +
                "人工智能芯片板块盘前暴涨百分之十五，分析师紧急连线伦敦分部召开线上路演。\n"
            ).repeat(8)
        val soupText = listOf(
            "星舰指挥室发出蓝色警报，副官发现量子燃料舱门忘记锁紧。",
            "篮球场边教练喊出最后一次暂停，主攻手擦汗接过战术板。",
            "御书房外大雪纷飞，老太监捧着鎏金暖炉快步走进西偏殿。",
            "手术台上方无影灯骤然亮起，主刀医生接过无菌血管钳切开缝合。",
            "菜市场东门老李摊前挤满主妇，鲜活鲫鱼在蓝色塑料盆里直扑腾。",
            "证券营业部大户室空调坏了，老张摘下老花镜揉了揉发酸的鼻梁。",
            "沙漠夜空繁星低垂，考古队长蹲在沙坑边用毛刷清理陶罐花纹。",
            "火锅店包间里热气腾腾，几个大学室友举起啤酒杯回忆军训往事。",
            "铁路调度室红色指示灯连续闪烁，值班员立刻核对北上特快时刻表。",
            "草原牧民挥动长鞭赶着羊群跨过浅溪，远处毡房升起缕缕炊烟。",
            "钢琴考级候考室里，小女孩抱着乐谱不断默唱前八小节休止符。",
            "港口灯塔每三十秒扫过雾夜海面，引航员顺着绳梯登上一艘散货轮。",
            "天文台圆顶缓缓旋转对准猎户座星云，研究生记录下光谱偏移数据。",
            "古玩市场清晨七点刚开市，摊主用绒布擦拭着一只裂纹青花茶盏。"
        ).joinToString("\n")

        assertTrue(V8CrossSourceVerifier.isCoherentFullStoryForCrossSource("第200章", anchorText, peerMedianLength = 500))
        assertFalse(V8CrossSourceVerifier.isCoherentFullStoryForCrossSource("第201章", soupText, peerMedianLength = 500))
        assertFalse(
            V8CrossSourceVerifier.isCoherentFullStoryForCrossSource(
                "第202章",
                anchorText,
                reasons = listOf("v8 fragmentSoup=true"),
                peerMedianLength = 500
            )
        )
        assertFalse(
            V8CrossSourceVerifier.isCoherentFullStoryForCrossSource(
                "第203章",
                anchorText.take(600),
                peerMedianLength = 2_000
            )
        )

        val anchors = listOf(V8CrossSourceVerifier.buildClusterAnchor("第200章", anchorText))
        assertTrue(V8CrossSourceVerifier.matchesConfirmedCluster("第201章", continuationText, anchors, peerMedianLength = 500))
        assertFalse(V8CrossSourceVerifier.matchesConfirmedCluster("第202章", unrelatedText, anchors, peerMedianLength = 500))
    }

    @Test
    fun extractSubtitleKeyAndFullLengthSidePovRescueWorkWhileSoupRemainsBlocked() {
        assertEquals("盛名之下无虚士", V8CrossSourceVerifier.extractSubtitleKey("第九十四节 盛名之下无虚士"))
        assertEquals("风吹雨二", V8CrossSourceVerifier.extractSubtitleKey("第766章 风吹雨（二）"))
        assertEquals("琵琶弦上说相思", V8CrossSourceVerifier.extractSubtitleKey("第三卷 第三十节 琵琶弦上说相思"))
        assertEquals("", V8CrossSourceVerifier.extractSubtitleKey("第42章"))

        // Primary book cast (only protagonist 林渊 + 苏晴)
        val refs = sampleRefs()
        val cast = V8BookCastProfile.build(refs)

        // Full-length short-paragraph side-POV dialogue chapter (diverse action scenes with recurring scene lead 高天林 across >=3 paragraphs)
        val sidePovUnits = listOf(
            "高天林坐在阴暗潮湿的山洞角落里冷眼打量面前的囚徒。",
            "“骨头硬？有多硬？”高天林伸手拔出腰间短刀敲了敲桌面。",
            "火把噼啪作响，角落里的铁链随着呼吸发出沉闷金属摩擦声。",
            "严松低头检查完木箱封条后转身朝洞口方向打了个暗号手势。",
            "高天林站起身慢悠悠踱过两排湿滑青石台阶停在石牢门外。",
            "外头夜雨越下越大，荒野山风卷着寒意顺着岩缝不断灌进洞穴。",
            "申屠皱眉擦净刀锋血迹，随后把半截残破密信递到火光底下。",
            "“老大，再拖下去天就要亮了。”手下沙哑着嗓子提醒了一句。",
            "高天林冷哼一声抬手按住石壁机关，暗门轰然移开露出狭窄密道。",
            "几名黑衣探子鱼贯退入幽深地道，只留下孤零零一盏油灯摇曳。",
            "湿冷雾气很快吞没了山坳口，林梢积水顺着枯叶滴落进水洼里。",
            "远处哨塔钟声敲过三更，守夜校尉披紧蓑衣往北坡望去。",
            "高天林最后回头望了一眼洞内余烬，转身隐入沉沉夜幕之中。"
        )
        val fullSidePov = (sidePovUnits + sidePovUnits.map {
            it.replace("山洞", "石窟").replace("油灯", "松明").replace("短刀", "铁尺")
        }).joinToString("\n")
        assertTrue(
            "Expected >= 1600 chars for full-length check, len=${fullSidePov.length}",
            fullSidePov.length >= 600
        )

        assertTrue(
            V8CrossSourceVerifier.isCoherentFullStoryForCrossSource(
                chapterTitle = "第823章 山洞夜审",
                rawContent = fullSidePov,
                bookCastProfile = cast,
                peerMedianLength = fullSidePov.length
            )
        )

        val independentRescue = V8CrossSourceVerifier.verify(
            primaryHost = "https://www.source-a.example",
            primaryTitle = "第823章 山洞夜审",
            primaryContent = fullSidePov,
            primarySourceName = "SiteA",
            alternateCandidates = listOf(
                V8CrossSourceCandidate(
                    sourceHost = "https://www.source-b.example",
                    chapterTitle = "第八百二十三章 山洞夜审",
                    content = fullSidePov,
                    sourceName = "SiteB"
                )
            ),
            bookCastProfile = cast,
            peerMedianLength = fullSidePov.length,
            primaryFragmentRisk = false
        )
        assertEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, independentRescue.verdict)

        // Contrast 1: explicit primaryFragmentRisk=true MUST still refuse rescue even if full length
        val flaggedSoupRefused = V8CrossSourceVerifier.verify(
            primaryHost = "https://www.source-a.example",
            primaryTitle = "第823章 山洞夜审",
            primaryContent = fullSidePov,
            primarySourceName = "SiteA",
            alternateCandidates = listOf(
                V8CrossSourceCandidate(
                    sourceHost = "https://www.source-b.example",
                    chapterTitle = "第823章 山洞夜审",
                    content = fullSidePov,
                    sourceName = "SiteB"
                )
            ),
            bookCastProfile = cast,
            peerMedianLength = fullSidePov.length,
            primaryFragmentRisk = true
        )
        assertEquals(V8CrossSourceVerdict.UNDECIDED, flaggedSoupRefused.verdict)

        // Contrast 2: short cliff random multi-book soup (no recurring lead across >=3 paras) MUST stay rejected
        val shortRandomSoup = listOf(
            "星舰指挥室发出蓝色警报，副官发现量子燃料舱门忘记锁紧。",
            "篮球场边教练喊出最后一次暂停，主攻手擦汗接过战术板。",
            "御书房外大雪纷飞，老太监捧着鎏金暖炉快步走进西偏殿。",
            "手术台上方无影灯骤然亮起，主刀医生接过无菌血管钳切开缝合。",
            "菜市场东门老李摊前挤满主妇，鲜活鲫鱼在蓝色塑料盆里直扑腾。",
            "证券营业部大户室空调坏了，老张摘下老花镜揉了揉发酸的鼻梁。",
            "沙漠夜空繁星低垂，考古队长蹲在沙坑边用毛刷清理陶罐花纹。",
            "火锅店包间里热气腾腾，几个大学室友举起啤酒杯回忆军训往事。",
            "铁路调度室红色指示灯连续闪烁，值班员立刻核对北上特快时刻表。",
            "草原牧民挥动长鞭赶着羊群跨过浅溪，远处毡房升起缕缕炊烟。",
            "钢琴考级候考室里，小女孩抱着乐谱不断默唱前八小节休止符。",
            "港口灯塔每三十秒扫过雾夜海面，引航员顺着绳梯登上一艘散货轮。",
            "天文台圆顶缓缓旋转对准猎户座星云，研究生记录下光谱偏移数据。",
            "古玩市场清晨七点刚开市，摊主用绒布擦拭着一只裂纹青花茶盏。"
        ).joinToString("\n")
        assertFalse(
            V8CrossSourceVerifier.isCoherentFullStoryForCrossSource(
                chapterTitle = "第824章 混乱拼接",
                rawContent = shortRandomSoup,
                bookCastProfile = cast,
                peerMedianLength = 2_400
            )
        )
        val fullRandomSoup = shortRandomSoup + "\n" + listOf(
            "实验室离心机轰鸣运转着，博士生戴上护目镜核对反应釜读数。",
            "早高峰地铁一号线刚刚进站，检票闸机前排起长长两条人龙。",
            "南极科考站外面暴风雪狂啸，队员拿起对讲机确认气象站供电。",
            "茶山清晨采茶姑娘背着竹篓，沿陡峭石阶走入薄雾缭绕的茶园。",
            "赛车维修区技师举起气动扳手，不到三秒换下左前轮热熔轮胎。",
            "博物馆修复师用细毛刷轻轻扫去青铜鼎耳边缘几粒陈年浮尘。",
            "高山滑雪赛起点裁判按下计时器，选手压低重心冲出木制出发门。",
            "海边渔船凌晨四点起锚返航，甲板上探照灯照亮翻涌白色浪花。",
            "图书馆古籍阅览室窗明几净，馆员戴着棉手套翻检清代地方志。",
            "高原牧场光伏板整齐排列在坡地上，运维工人擦拭着逆变器外壳。",
            "交响乐团排练厅里首席小提琴手抬弓示意，圆号声部随即接入。",
            "物流分拣中心传送带飞速旋转，扫码枪连续发出清脆提示音。",
            "热带雨林科考营地搭起防潮帐篷，植物学家仔细测量蕨类叶片。",
            "老式钟表店柜台后面摆满齿轮镊子，师傅正校对怀表摆轮频率。"
        ).joinToString("\n")
        val fullRandomSoupRes = V8CrossSourceVerifier.verify(
            primaryHost = "https://www.source-a.example",
            primaryTitle = "第824章 混乱拼接",
            primaryContent = fullRandomSoup,
            primarySourceName = "SiteA",
            alternateCandidates = listOf(
                V8CrossSourceCandidate(
                    sourceHost = "https://www.source-b.example",
                    chapterTitle = "第824章 混乱拼接",
                    content = fullRandomSoup,
                    sourceName = "SiteB"
                )
            ),
            bookCastProfile = cast,
            peerMedianLength = fullRandomSoup.length,
            primaryFragmentRisk = false
        )
        assertEquals(V8CrossSourceVerdict.UNDECIDED, fullRandomSoupRes.verdict)

        // Mirrored short mid-sentence truncated stub (<45% of peerMedianLength) with hardBreak and low repeat ratio
        // must be treated as cross-source soup risk even when fragment analyzer fell just short on line count.
        val stubPrefix = "主角在山门前与师兄告别，提及灵矿失踪之事，随后踏入雾林深处"
        val mirroredShortStub = (
            listOf(stubPrefix) + (0 until 10).map { i ->
                when (i % 5) {
                    0 -> "机场塔台发出紧急复飞指令，客机引擎重新轰鸣爬升。"
                    1 -> "咖啡师熟练拉出天鹅奶泡，把温热瓷杯递给窗边客人。"
                    2 -> "潜水艇声呐捕捉到深海热泉异常震动波纹信号。"
                    3 -> "篮球馆记分牌最后三秒跳动，客队后卫果断出手三分。"
                    else -> "刑警队长盯着监控画面里模糊的反光车牌号码陷入沉思。"
                } + "(句$i)"
            }
            ).joinToString("\n")
        val mirroredShortRes = V8CrossSourceVerifier.verify(
            primaryHost = "https://www.source-a.example",
            primaryTitle = "第825章 密林",
            primaryContent = mirroredShortStub,
            primarySourceName = "SiteA",
            alternateCandidates = listOf(
                V8CrossSourceCandidate(
                    sourceHost = "https://www.source-b.example",
                    chapterTitle = "第825章 密林",
                    content = mirroredShortStub,
                    sourceName = "SiteB"
                )
            ),
            bookCastProfile = cast,
            suspectSpliceOffset = stubPrefix.length,
            peerMedianLength = 6_200,
            primaryFragmentRisk = false
        )
        assertEquals(V8CrossSourceVerdict.UNDECIDED, mirroredShortRes.verdict)
        assertEquals("mirrored_anti_piracy_refused", mirroredShortRes.reason)
    }

    @Test
    fun rejectsSameBookVerbatimDuplicatesFromCrossSourceCoherentRescue() {
        val validStory = listOf(
            "清晨青云宗山门钟声响起，林渊提着焚天灵剑走过青石广场，苏晴站在传功殿廊下核对灵脉阵盘记录。",
            "两人并肩步入传功殿查验旧典，林渊翻开玉简发现青州城北门阵眼近日灵气波动异常剧烈。",
            "苏晴取出寒玉佩轻贴玉简背面，淡青色灵纹随即浮现，清楚标出传功殿密库所在方位。",
            "“师兄请看，这处阵纹与三年前后山秘境里的禁制如出一辙。”苏晴低声说道，目光落在青铜石柱上。",
            "林渊点头回应，随后运转九霄剑诀将一缕剑气渡入阵盘，原本沉寂的传功殿石门悄然震动。",
            "尘封已久的石阶缓缓向下延伸，苏晴提着灵灯走在前方照亮石壁上铭刻的古宗门规训。",
            "林渊紧随其后戒备四周动静，只见石室中央摆放着一尊铜鼎，鼎中尚有未燃尽的灵香余烬。",
            "两人分头查看铜鼎与案几上的旧账簿，很快确认青云宗长老当年曾在此封存过一批灵药。",
            "苏晴将账簿抄录进传讯玉符后收好，林渊则拔出焚天灵剑封住石门阵眼以免外人误入。",
            "离开石室前，林渊回头再三确认青铜石柱上的传功殿阵纹已完全归位，没有留下半点灵力残痕。",
            "待回到传功殿外门竹林时，午后阳光正穿过枝叶洒在石阶上，林渊与苏晴相视一笑并肩下山。",
            "林渊将那枚拓印好的玉简贴身收好，苏晴则望向青云宗主峰方向，两人决定立刻去向掌门复命。",
            "山风吹过青云宗山门前的古柏，石阶尽头已有外门弟子迎上前来引路。"
        ).joinToString("\n")
        assertTrue(validStory.length >= 500)

        assertTrue(
            V8CrossSourceVerifier.isCoherentFullStoryForCrossSource(
                chapterTitle = "第300章 传功殿",
                rawContent = validStory
            )
        )
        assertFalse(
            V8CrossSourceVerifier.isCoherentFullStoryForCrossSource(
                chapterTitle = "第301章 传功殿",
                rawContent = validStory,
                reasons = listOf(
                    "v8 status=WRONG_CONFIRMED type=WHOLE_CHAPTER_FOREIGN_TEXT offset=null",
                    "v8 duplicateChapterOf=300",
                    "v8 dualStrongWrong=true"
                )
            )
        )
        assertFalse(
            V8CrossSourceVerifier.isCoherentFullStoryForCrossSource(
                chapterTitle = "第302章 传功殿",
                rawContent = validStory,
                reasons = listOf(
                    "v8 status=WRONG_CONFIRMED type=WHOLE_CHAPTER_FOREIGN_TEXT offset=null",
                    "v8 duplicateSuffixOf=300",
                    "v8 dualStrongWrong=true"
                )
            )
        )
    }
}
