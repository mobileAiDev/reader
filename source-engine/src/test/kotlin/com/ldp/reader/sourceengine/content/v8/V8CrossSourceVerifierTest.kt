package com.ldp.reader.sourceengine.content.v8

import org.junit.Assert.assertEquals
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
}
