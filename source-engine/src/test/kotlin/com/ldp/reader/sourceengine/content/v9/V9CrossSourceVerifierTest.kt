package com.ldp.reader.sourceengine.content.v9

import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class V9CrossSourceVerifierTest {

    private class RecordingV9Analyzer(
        override val thresholds: V9ModelThresholds = V9ModelThresholds(),
        private val handler: (
            prevTail: String?,
            paragraphs: List<String>,
            nextHead: String?,
            memStyleIn: FloatArray,
            memPlotIn: FloatArray
        ) -> V9ChapterAnalysis
    ) : V9ChapterAnalyzer {
        data class Call(
            val prevTail: String?,
            val paragraphs: List<String>,
            val nextHead: String?,
            val memStyleIn: FloatArray,
            val memPlotIn: FloatArray
        )

        val calls = ArrayList<Call>()

        override fun analyzeChapter(
            prevTail: String?,
            paragraphs: List<String>,
            nextHead: String?,
            memStyleIn: FloatArray,
            memPlotIn: FloatArray,
            maxSeqLen: Int,
            allowFullResolutionRetry: Boolean
        ): V9ChapterAnalysis {
            calls.add(Call(prevTail, paragraphs, nextHead, memStyleIn.copyOf(), memPlotIn.copyOf()))
            return handler(prevTail, paragraphs, nextHead, memStyleIn, memPlotIn)
        }
    }

    private fun buildAnalysis(
        paraCount: Int,
        soupProb: Float = 0.04f,
        cutParaIndex: Int? = null,
        paraContamProbs: FloatArray = FloatArray(paraCount) { 0.04f },
        chapterClass: Int = V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS,
        rBook: Float = 0.35f,
        rLocal: Float = 0.45f,
        styleMatchLogit: Float = 3.0f
    ): V9ChapterAnalysis {
        val chProbs = FloatArray(V9ChapterAnalysis.NUM_CHAPTER_CLASSES) { 0.01f }
        chProbs[chapterClass] = 0.94f
        return V9ChapterAnalysis(
            paraContamProbs = paraContamProbs,
            paraGainPreds = FloatArray(paraCount) { 0.8f },
            paraProbeSummary = Array(paraCount) { floatArrayOf(rBook, rLocal, 0.05f) },
            chapterProbs = chProbs,
            soupProb = soupProb,
            cutParaIndex = cutParaIndex,
            cutProb = if (cutParaIndex != null) 0.90f else 0.02f,
            styleVec = FloatArray(V9ChapterAnalysis.STYLE_DIM) { i -> if (i == 0) 1f else 0f },
            styleMatch = styleMatchLogit,
            memStyleNext = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE) { 0.05f },
            memPlotNext = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE) { 0.05f },
            tttEmbed = FloatArray(V9ChapterAnalysis.TTT_DIM) { i -> if (i == 0) 1f else 0f },
            latencyMs = 2L,
            usedFullResolution = false
        )
    }

    private val ch799Tail =
        "夜色深沉，林渊收起焚天灵剑回到青云宗洞府，苏晴在院外约定明日卯时一道前去探查禁地灵脉。"
    private val ch801Head =
        "清晨钟声再响，林渊与苏晴穿过禁地石门，只见石柱之上昨夜留下的剑痕依旧泛着淡青灵光。"

    private val cleanCh800Paragraphs = listOf(
        "翌日破晓时分，林渊背着玄铁剑匣走出青云宗洞府，石阶上凝结着薄薄晨露，苏晴已在古松下等候多时并递来热茶。",
        "两人沿着青石古道赶往后山禁地，途中遇见执事弟子正在巡检护山大阵，彼此拱手示意后继续沿着松林石阶向前赶路。",
        "行至禁地石碑前，林渊取出长老赐下的青玉令牌贴合阵眼凹槽，厚重石门伴随低沉机括声响缓缓向两侧开启。",
        "苏晴持剑护在身侧警惕望向幽暗石道，示意林渊先以神识探查石壁上刻画的古老剑纹走向与残存灵气波动。"
    )

    private val colludedVipSoupParagraphs = listOf(
        "星舰指挥室内红色警报灯不停闪烁，副官大喊量子引擎即将过载，所有机甲编队立即撤离外层金属甲板并开启护盾。",
        "御书房外大雪纷飞，老太监捧着鎏金暖炉快步走进西偏殿，低声奏报江南粮仓今夜突发大火的十万火急军情。",
        "菜市场东门摊位前挤满主妇，老张擦了擦额头汗水称好三条鲜活鲫鱼递给邻居，随即转身热情招呼下一位客人。",
        "手术台上无影灯骤然亮起，主刀医生接过无菌血管钳切开缝合，旁边心电监护仪屏幕上曲线平稳跳动发出滴答声响。"
    )

    private val colludedForeignParagraphs = listOf(
        "艾伦站在摩天大楼落地窗前俯瞰霓虹车流，秘书敲门汇报纳斯达克科技股开盘后已暴涨十二个百分点，股东请求立刻通话。",
        "财务总监林浩翻开笔记本电脑报表说道，海外并购基金下午三点正式签约，请总裁立刻收拾文件前往国际机场贵宾室。",
        "黑色迈巴赫缓缓驶出地下车库，保镖戴上蓝牙耳机确认沿途高架桥路段监控无异常情况，车队顺着主干道疾驰而去。",
        "两个小时后私人飞机冲上云霄，艾伦端起黑咖啡审阅欧洲芯片实验室发来的最新晶圆良率测试报告与季度营收预测。"
    )

    @Test
    fun coldStartColludedPirateMirrorsServingVipSoupOrForeignAreVetoedNeverConfirmedGenuine() {
        val soupAnalyzer = RecordingV9Analyzer { _, paras, _, _, _ ->
            buildAnalysis(
                paraCount = paras.size,
                soupProb = 0.86f,
                chapterClass = V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP
            )
        }
        val soupAlts = listOf(
            V9AlternateChapterCandidate(
                sourceHost = "https://pirate-b.example",
                chapterIndex = 800,
                chapterTitle = "第800章 禁地石门",
                paragraphs = colludedVipSoupParagraphs,
                chapterOrdinal = 800
            ),
            V9AlternateChapterCandidate(
                sourceHost = "https://pirate-c.example",
                chapterIndex = 800,
                chapterTitle = "第800章 禁地石门",
                paragraphs = colludedVipSoupParagraphs,
                chapterOrdinal = 800
            )
        )
        val soupVerdict = V9CrossSourceVerifier.verify(
            primaryHost = "https://pirate-a.example",
            primaryChapterIndex = 800,
            primaryTitle = "第800章 禁地石门",
            primaryOrdinal = 800,
            primaryContent = colludedVipSoupParagraphs.joinToString("\n"),
            alternateCandidates = soupAlts,
            analyzer = soupAnalyzer,
            primaryPrevTail = ch799Tail,
            primaryNextHead = ch801Head,
            memStyleIn = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
            memPlotIn = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE)
        )
        assertNotEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, soupVerdict.verdict)
        assertEquals(V8CrossSourceVerdict.CONFIRMED_WRONG, soupVerdict.verdict)
        assertTrue(soupAnalyzer.calls.size >= 3)
        assertTrue(soupAnalyzer.calls.all { it.prevTail == ch799Tail && it.nextHead == ch801Head })

        // Cold-start WHOLE_FOREIGN triggered by prevTail seam break, mirrored identically across 2 pirate domains.
        val foreignAnalyzer = RecordingV9Analyzer { prevTail, paras, nextHead, _, _ ->
            val foreignSeamBroken = prevTail != null && paras.firstOrNull()?.contains("艾伦") == true
            buildAnalysis(
                paraCount = paras.size,
                soupProb = 0.10f,
                chapterClass = if (foreignSeamBroken) {
                    V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN
                } else {
                    V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS
                },
                rBook = 0.02f,
                rLocal = if (foreignSeamBroken) 0.15f else 0.45f
            )
        }
        val foreignAlts = listOf(
            V9AlternateChapterCandidate(
                sourceHost = "https://mirror-site-1.example",
                chapterIndex = 800,
                chapterTitle = "第800章 禁地石门",
                paragraphs = colludedForeignParagraphs,
                chapterOrdinal = 800
            ),
            V9AlternateChapterCandidate(
                sourceHost = "https://mirror-site-2.example",
                chapterIndex = 800,
                chapterTitle = "第800章 禁地石门",
                paragraphs = colludedForeignParagraphs,
                chapterOrdinal = 800
            )
        )
        val foreignVerdict = V9CrossSourceVerifier.verify(
            primaryHost = "https://pirate-a.example",
            primaryChapterIndex = 800,
            primaryTitle = "第800章 禁地石门",
            primaryOrdinal = 800,
            primaryContent = colludedForeignParagraphs.joinToString("\n"),
            alternateCandidates = foreignAlts,
            analyzer = foreignAnalyzer,
            primaryPrevTail = ch799Tail,
            primaryNextHead = ch801Head,
            memStyleIn = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
            memPlotIn = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE)
        )
        assertNotEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, foreignVerdict.verdict)
        assertEquals(V8CrossSourceVerdict.CONFIRMED_WRONG, foreignVerdict.verdict)
        assertTrue(foreignAnalyzer.calls.all { it.prevTail == ch799Tail && it.nextHead == ch801Head })
    }

    @Test
    fun primaryLocalVetoBlocksMirroredBadChapterEvenWhenTweakedAlternateAppearsClean() {
        val skewedAnalyzer = RecordingV9Analyzer { _, paras, _, _, _ ->
            val isPrimary = paras.first().contains("首发盗版水印")
            if (isPrimary) {
                buildAnalysis(
                    paraCount = paras.size,
                    soupProb = 0.12f,
                    chapterClass = V9ChapterAnalysis.CHAPTER_CLASS_NON_STORY_OR_STUB,
                    rLocal = 0.01f
                )
            } else {
                // Simulate a tweaked colluded mirror that slips just below alt thresholds.
                buildAnalysis(
                    paraCount = paras.size,
                    soupProb = 0.10f,
                    chapterClass = V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS,
                    rLocal = 0.35f
                )
            }
        }
        val primaryStub = listOf("首发盗版水印：本章暂缺，请明日再来看更新公告与请假说明。") +
            colludedForeignParagraphs.take(3)
        val tweakedMirrors = listOf(
            V9AlternateChapterCandidate(
                sourceHost = "https://pirate-two.example",
                chapterIndex = 800,
                chapterTitle = "第800章 禁地石门",
                paragraphs = colludedForeignParagraphs,
                chapterOrdinal = 800
            ),
            V9AlternateChapterCandidate(
                sourceHost = "https://pirate-three.example",
                chapterIndex = 800,
                chapterTitle = "第800章 禁地石门",
                paragraphs = colludedForeignParagraphs,
                chapterOrdinal = 800
            )
        )
        val verdict = V9CrossSourceVerifier.verify(
            primaryHost = "https://pirate-one.example",
            primaryChapterIndex = 800,
            primaryTitle = "第800章 禁地石门",
            primaryOrdinal = 800,
            primaryContent = primaryStub.joinToString("\n"),
            alternateCandidates = tweakedMirrors,
            analyzer = skewedAnalyzer,
            primaryPrevTail = ch799Tail,
            primaryNextHead = ch801Head
        )
        assertNotEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, verdict.verdict)
        assertEquals(V8CrossSourceVerdict.CONFIRMED_WRONG, verdict.verdict)
    }

    @Test
    fun altHealthyCheckRejectsLowLocalCoherenceOrNonNullCutParaAndLegitCleanAgreementPasses() {
        val strictAltAnalyzer = RecordingV9Analyzer { _, paras, _, _, _ ->
            val joined = paras.joinToString("\n")
            when {
                joined.contains("低连贯备源") -> buildAnalysis(
                    paraCount = paras.size,
                    soupProb = 0.05f,
                    chapterClass = V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS,
                    rLocal = 0.01f // Below localCoherenceProbeMin (0.05f)
                )
                joined.contains("半章拼接备源") -> buildAnalysis(
                    paraCount = paras.size,
                    soupProb = 0.05f,
                    cutParaIndex = 2, // Must fail altHealthyByV9 even if soup/foreign probs are low
                    chapterClass = V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS,
                    rLocal = 0.45f
                )
                else -> buildAnalysis(
                    paraCount = paras.size,
                    soupProb = 0.04f,
                    chapterClass = V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS,
                    rLocal = 0.48f
                )
            }
        }

        // Primary clean, alternates fail strict altHealthyByV9 -> must NOT be CONFIRMED_GENUINE.
        val badAltsVerdict = V9CrossSourceVerifier.verify(
            primaryHost = "https://primary.example",
            primaryChapterIndex = 800,
            primaryTitle = "第800章 禁地石门",
            primaryOrdinal = 800,
            primaryContent = cleanCh800Paragraphs.joinToString("\n"),
            alternateCandidates = listOf(
                V9AlternateChapterCandidate(
                    sourceHost = "https://low-local-alt.example",
                    chapterIndex = 800,
                    chapterTitle = "第800章 禁地石门",
                    paragraphs = listOf("低连贯备源：段落前后脱节。") + cleanCh800Paragraphs.drop(1),
                    chapterOrdinal = 800
                ),
                V9AlternateChapterCandidate(
                    sourceHost = "https://cut-alt.example",
                    chapterIndex = 800,
                    chapterTitle = "第800章 禁地石门",
                    paragraphs = listOf("半章拼接备源：前方正常。") + cleanCh800Paragraphs.drop(1),
                    chapterOrdinal = 800
                )
            ),
            analyzer = strictAltAnalyzer,
            primaryPrevTail = ch799Tail,
            primaryNextHead = ch801Head
        )
        assertNotEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, badAltsVerdict.verdict)

        // Legitimate clean agreement across independent domains -> CONFIRMED_GENUINE stays green.
        val genuineVerdict = V9CrossSourceVerifier.verify(
            primaryHost = "https://primary.example",
            primaryChapterIndex = 800,
            primaryTitle = "第800章 禁地石门",
            primaryOrdinal = 800,
            primaryContent = cleanCh800Paragraphs.joinToString("\n"),
            alternateCandidates = listOf(
                V9AlternateChapterCandidate(
                    sourceHost = "https://legit-alt.example",
                    chapterIndex = 801,
                    chapterTitle = "第八百章 禁地石门",
                    paragraphs = cleanCh800Paragraphs,
                    chapterOrdinal = 800
                )
            ),
            analyzer = strictAltAnalyzer,
            primaryPrevTail = ch799Tail,
            primaryNextHead = ch801Head
        )
        assertEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, genuineVerdict.verdict)
    }

    @Test
    fun altHealthUsesContiguousContamRunAndOutOfRangeCutParaUsesSymmetricTailSlice() {
        val sixCleanParagraphs = cleanCh800Paragraphs + listOf(
            "石道尽头渐渐开阔起来，一座刻满剑纹的古老石台映入眼帘，四周灵气化作淡白雾气缓缓缭绕旋转。",
            "林渊上前半步细看石台中央凹槽，与苏晴对视一眼后齐齐戒备四周动静，准备迎接禁地真正的考验。"
        )
        val altAnalyzer = RecordingV9Analyzer { _, paras, _, _, _ ->
            val joined = paras.joinToString("\n")
            when {
                joined.contains("散点抖动备源") -> buildAnalysis(
                    paraCount = paras.size,
                    soupProb = 0.04f,
                    paraContamProbs = floatArrayOf(0.95f, 0.05f, 0.95f, 0.05f, 0.95f, 0.05f),
                    rLocal = 0.45f
                )
                joined.contains("连续坏尾备源") -> buildAnalysis(
                    paraCount = paras.size,
                    soupProb = 0.04f,
                    paraContamProbs = floatArrayOf(0.05f, 0.05f, 0.05f, 0.05f, 0.95f, 0.95f),
                    rLocal = 0.45f
                )
                else -> buildAnalysis(
                    paraCount = paras.size,
                    soupProb = 0.04f,
                    cutParaIndex = null,
                    rLocal = 0.45f
                )
            }
        }

        // Scattered alt paraContamProbs (run=1 < max(2, 6/4)=2) still passes altHealthyByV9 -> CONFIRMED_GENUINE.
        val scatteredAltVerdict = V9CrossSourceVerifier.verify(
            primaryHost = "https://primary.example",
            primaryChapterIndex = 800,
            primaryTitle = "第800章 禁地石门",
            primaryOrdinal = 800,
            primaryContent = sixCleanParagraphs.joinToString("\n"),
            alternateCandidates = listOf(
                V9AlternateChapterCandidate(
                    sourceHost = "https://scattered-alt.example",
                    chapterIndex = 800,
                    chapterTitle = "第800章 禁地石门",
                    paragraphs = listOf("散点抖动备源：" + sixCleanParagraphs.first()) + sixCleanParagraphs.drop(1),
                    chapterOrdinal = 800
                )
            ),
            analyzer = altAnalyzer,
            primaryPrevTail = ch799Tail,
            primaryNextHead = ch801Head,
            suspectCutParaIndex = sixCleanParagraphs.size
        )
        assertEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, scatteredAltVerdict.verdict)

        // Contiguous tail contam on alternate (run=2 >= max(2, 6/4)=2) fails altHealthyByV9.
        val contigAltVerdict = V9CrossSourceVerifier.verify(
            primaryHost = "https://primary.example",
            primaryChapterIndex = 800,
            primaryTitle = "第800章 禁地石门",
            primaryOrdinal = 800,
            primaryContent = sixCleanParagraphs.joinToString("\n"),
            alternateCandidates = listOf(
                V9AlternateChapterCandidate(
                    sourceHost = "https://contig-alt.example",
                    chapterIndex = 800,
                    chapterTitle = "第800章 禁地石门",
                    paragraphs = listOf("连续坏尾备源：" + sixCleanParagraphs.first()) + sixCleanParagraphs.drop(1),
                    chapterOrdinal = 800
                )
            ),
            analyzer = altAnalyzer,
            primaryPrevTail = ch799Tail,
            primaryNextHead = ch801Head,
            suspectCutParaIndex = sixCleanParagraphs.size
        )
        assertNotEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, contigAltVerdict.verdict)

        // Out-of-bounds suspectCutParaIndex == size falls back to symmetric whole/tail check (!hasPrefixCut):
        // matching tail passes, diverged tail does not falsely pass prefix-only match.
        val symmetricMatch = V9CrossSourceVerifier.verify(
            primaryHost = "https://primary.example",
            primaryChapterIndex = 800,
            primaryTitle = "第800章 禁地石门",
            primaryOrdinal = 800,
            primaryContent = sixCleanParagraphs.joinToString("\n"),
            alternateCandidates = listOf(
                V9AlternateChapterCandidate(
                    sourceHost = "https://sym-alt.example",
                    chapterIndex = 800,
                    chapterTitle = "第800章 禁地石门",
                    paragraphs = sixCleanParagraphs,
                    chapterOrdinal = 800
                )
            ),
            analyzer = altAnalyzer,
            primaryPrevTail = ch799Tail,
            primaryNextHead = ch801Head,
            suspectCutParaIndex = sixCleanParagraphs.size
        )
        assertEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, symmetricMatch.verdict)

        val divergedTail = V9CrossSourceVerifier.verify(
            primaryHost = "https://primary.example",
            primaryChapterIndex = 800,
            primaryTitle = "第800章 禁地石门",
            primaryOrdinal = 800,
            primaryContent = sixCleanParagraphs.joinToString("\n"),
            alternateCandidates = listOf(
                V9AlternateChapterCandidate(
                    sourceHost = "https://bad-tail-alt.example",
                    chapterIndex = 800,
                    chapterTitle = "第800章 禁地石门",
                    paragraphs = sixCleanParagraphs.take(3) + colludedForeignParagraphs.take(3),
                    chapterOrdinal = 800
                )
            ),
            analyzer = altAnalyzer,
            primaryPrevTail = ch799Tail,
            primaryNextHead = ch801Head,
            suspectCutParaIndex = sixCleanParagraphs.size
        )
        assertNotEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, divergedTail.verdict)
    }
}
