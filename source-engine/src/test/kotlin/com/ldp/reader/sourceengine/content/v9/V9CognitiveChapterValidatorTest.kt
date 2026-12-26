package com.ldp.reader.sourceengine.content.v9

import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8PsbmtType
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V9CognitiveChapterValidatorTest {

    private class InMemoryStore : V9BookMemoryStore {
        val data = LinkedHashMap<String, ByteArray>()
        override fun load(bookKey: String): V9BookMemorySnapshot? {
            return data[bookKey]?.let { V9BookMemorySnapshot.fromBytes(it) }
        }

        override fun save(bookKey: String, snapshot: V9BookMemorySnapshot) {
            data[bookKey] = snapshot.toBytes()
        }
    }

    private class StubAnalyzer(
        override val thresholds: V9ModelThresholds = V9ModelThresholds(),
        private val fn: (prevTail: String?, paragraphs: List<String>) -> V9ChapterAnalysis
    ) : V9ChapterAnalyzer {
        val observedPrevTails = ArrayList<String?>()

        override fun analyzeChapter(
            prevTail: String?,
            paragraphs: List<String>,
            nextHead: String?,
            memStyleIn: FloatArray,
            memPlotIn: FloatArray,
            maxSeqLen: Int,
            allowFullResolutionRetry: Boolean
        ): V9ChapterAnalysis {
            assertNull("Online V10 validator must never pass nextHead lookahead", nextHead)
            observedPrevTails.add(prevTail)
            return fn(prevTail, paragraphs)
        }
    }

    private fun makeAnalysis(
        paraCount: Int,
        cleanProb: Float = 0.92f,
        foreignProb: Float = 0.03f,
        midSpliceProb: Float = 0.02f,
        vipSoupProb: Float = 0.02f,
        nonStoryProb: Float = 0.01f,
        soupProb: Float = 0.02f,
        cutParaIndex: Int? = null,
        cutProb: Float = 0.05f,
        styleVecFirst: Float = 1.0f,
        styleMatchLogit: Float = 2.2f,
        contamFromPara: Int = Int.MAX_VALUE,
        rBook: Float = 0.35f,
        rLocal: Float = 0.45f
    ): V9ChapterAnalysis {
        val styleVec = FloatArray(V9ChapterAnalysis.STYLE_DIM) { idx -> if (idx == 0) styleVecFirst else 0.05f }
        val contam = FloatArray(paraCount) { idx -> if (idx >= contamFromPara) 0.88f else 0.04f }
        val probes = Array(paraCount) { floatArrayOf(rBook, rLocal, 0.20f) }
        return V9ChapterAnalysis(
            paraContamProbs = contam,
            paraGainPreds = FloatArray(paraCount) { 0.3f },
            paraProbeSummary = probes,
            chapterProbs = floatArrayOf(cleanProb, foreignProb, midSpliceProb, vipSoupProb, nonStoryProb),
            soupProb = soupProb,
            cutParaIndex = cutParaIndex,
            cutProb = cutProb,
            styleVec = styleVec,
            styleMatch = styleMatchLogit,
            memStyleNext = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE) { 0.12f },
            memPlotNext = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE) { 0.08f },
            tttEmbed = styleVec.copyOf(),
            latencyMs = 4L,
            usedFullResolution = false
        )
    }

    private fun richChapterBody(protagonist: String, sect: String, seed: Int): String {
        return (1..6).joinToString("\n") { p ->
            "${protagonist}站在${sect}的大殿前，望着远方翻涌的云海说道：“第${seed}重剑意已经圆满，今日便下山历练。”" +
                "${protagonist}抬手握住长剑，${sect}众长老纷纷点头称赞，山风吹拂着青石阶上的落叶。"
        }
    }

    @Test
    fun confirmsCleanChaptersAndProtectsCoreCastAnchoredPovShiftWhileConvictingSameAuthorForeignBleed() {
        val store = InMemoryStore()
        val analyzer = StubAnalyzer { _, paras ->
            val joined = paras.joinToString("\n")
            when {
                joined.contains("异书主角萧炎") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.15f,
                    foreignProb = 0.78f,
                    styleVecFirst = 0.98f, // Same author style!
                    styleMatchLogit = 1.8f // High style match, 0 core-cast overlap -> must convict!
                )
                joined.contains("支线视角") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.42f,
                    foreignProb = 0.62f, // Borderline foreign false alarm, but >=2 coreCast anchors ("林渊", "青云宗")!
                    styleVecFirst = 0.96f,
                    styleMatchLogit = 1.4f
                )
                else -> makeAnalysis(paraCount = paras.size)
            }
        }
        val validator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = store)

        val chapters = listOf(
            V8ChapterInput(0, "第1章 初入仙门", richChapterBody("林渊", "青云宗", 1)),
            V8ChapterInput(1, "第2章 剑冢试炼", richChapterBody("林渊", "青云宗", 2)),
            V8ChapterInput(2, "第3章 支线视角风云", "支线视角展开。\n" + richChapterBody("林渊", "青云宗", 3)),
            V8ChapterInput(3, "第4章 斗气大陆异书", (1..6).joinToString("\n") {
                "异书主角萧炎在乌坦城广场上盘膝而坐，望着指尖戒灵苦笑摇头，斗之气三段的石碑刺眼无比，周围族人议论纷纷。"
            })
        )
        val out = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "忘语",
                sourceKey = "local-source-a",
                chapters = chapters,
                markableChapterIndexes = setOf(2, 3),
                contextChapterIndexes = setOf(0, 1)
            )
        )

        val marks = out.runResult.marks.associateBy { it.chapterIndex }
        assertEquals(V8ChapterMarkState.NORMAL, marks.getValue(2).state)
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(3).state)
        assertTrue(marks.getValue(3).reasons.any { it.contains("whole_chapter_foreign_borderline") })
        assertTrue("Core cast should capture recurring protagonist 林渊", "林渊" in out.memorySnapshot.coreCast)
        assertEquals(3, out.memorySnapshot.confirmedChapterCount)
    }

    @Test
    fun detectsMidChapterSpliceAndVipSoupAndClearsPrevTailAcrossOrdinalGap() {
        val analyzer = StubAnalyzer { _, paras ->
            val joined = paras.joinToString("\n")
            when {
                joined.contains("缝合污染后半章") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.12f,
                    midSpliceProb = 0.74f,
                    cutParaIndex = 3,
                    cutProb = 0.86f,
                    contamFromPara = 3
                )
                joined.contains("VIP乱码碎片汤") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.04f,
                    vipSoupProb = 0.91f,
                    soupProb = 0.94f
                )
                else -> makeAnalysis(paraCount = paras.size)
            }
        }
        val validator = V9CognitiveChapterValidator(analyzer = analyzer)

        // Notice ordinal jump from 第10章 (index 0) -> 第15章 (index 1, skipped 4 chapters in pirate TOC!)
        val chapters = listOf(
            V8ChapterInput(0, "第10章 山雨欲来", richChapterBody("林渊", "青云宗", 10)),
            V8ChapterInput(1, "第15章 缺章后的正常章", richChapterBody("林渊", "青云宗", 15)),
            V8ChapterInput(
                2,
                "第16章 半章缝合",
                (1..3).joinToString("\n") { "林渊在青云宗后山演练剑诀，剑气纵横百丈，惊起飞鸟无数，长老抚须微笑。" } +
                    "\n" +
                    (1..3).joinToString("\n") { "缝合污染后半章外书总裁推开摩天大楼办公室玻璃门，冷声吩咐秘书收购财团股份。" }
            ),
            V8ChapterInput(
                3,
                "第17章 碎片汤",
                (1..6).joinToString("\n") { "VIP乱码碎片汤防盗随机打乱句群段落拼接毫无逻辑连贯可言的机器混淆文本段第${it}条。" }
            )
        )

        val out = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "忘语",
                sourceKey = "local-source-b",
                chapters = chapters,
                markableChapterIndexes = setOf(0, 1, 2, 3),
                contextChapterIndexes = emptySet()
            )
        )

        // Index 0 has no prevTail; Index 1 MUST ALSO receive null prevTail due to ordinal jump (第10章 -> 第15章)!
        assertNull(analyzer.observedPrevTails[0])
        assertNull("Ordinal gap 第10章 -> 第15章 must zero prevTail", analyzer.observedPrevTails[1])
        // Index 2 follows normal 第15章 -> 第16章 contiguously -> receives non-null prevTail!
        assertNotNull("Contiguous 第15章 -> 第16章 must receive prevTail", analyzer.observedPrevTails[2])

        val marks = out.runResult.marks.associateBy { it.chapterIndex }
        assertEquals(V8ChapterMarkState.NORMAL, marks.getValue(0).state)
        assertEquals(V8ChapterMarkState.NORMAL, marks.getValue(1).state)
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(2).state)
        assertTrue(marks.getValue(2).reasons.any { it.contains("mid_chapter_splice_borderline") })
        assertEquals(3, out.diagnosticsByChapterIndex.getValue(2).cutParaIndex)
        assertEquals(V8ChapterMarkState.WRONG, marks.getValue(3).state)
        assertTrue(marks.getValue(3).reasons.any { it.contains("fragmentSoup=true") })
    }

    @Test
    fun splitMultipartChaptersWithSameOrdinalRemainContiguous() {
        assertTrue(
            V9CognitiveChapterValidator.areChaptersOrdinalContiguous(
                prevTitle = "第十二章 剑气长城（上）",
                prevIndex = 11,
                currentTitle = "第十二章 剑气长城（下）",
                currentIndex = 12
            )
        )
        assertFalse(
            V9CognitiveChapterValidator.areChaptersOrdinalContiguous(
                prevTitle = "第十二章 剑气长城",
                prevIndex = 11,
                currentTitle = "第十六章 远游海外",
                currentIndex = 12
            )
        )
    }

    @Test
    fun foregroundChapterGateTriggersRepairOnlyOnConfirmedCircuitBroken() {
        val snap = V9BookMemorySnapshot(
            memStyle = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
            memPlot = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE),
            styleCentroid = FloatArray(V9BookMemorySnapshot.STYLE_CENTROID_SIZE) { if (it == 0) 1f else 0f },
            coreCast = setOf("林渊", "青云宗", "苏晴"),
            confirmedChapterCount = 8,
            lastConfirmedChapterIndex = 7
        )
        val cleanGate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
            chapterIndex = 8,
            cleanText = richChapterBody("林渊", "青云宗", 8),
            analysis = makeAnalysis(paraCount = 6),
            thresholds = V9ModelThresholds(),
            snapshot = snap
        )
        assertEquals(V9BranchState.MAIN, cleanGate.branchState)
        assertFalse(cleanGate.shouldTriggerRepair)

        val badGate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
            chapterIndex = 9,
            cleanText = "外书碎片汤乱码章节内容",
            analysis = makeAnalysis(paraCount = 5, cleanProb = 0.05f, vipSoupProb = 0.90f, soupProb = 0.93f),
            thresholds = V9ModelThresholds(),
            snapshot = snap
        )
        assertEquals(V9BranchState.CIRCUIT_BROKEN, badGate.branchState)
        assertTrue(badGate.shouldTriggerRepair)
    }

    @Test
    fun giantChapterTailWindowFallbackCatchesTrailingSoupAndDowngradesWeakNonSoupTriggers() {
        val analyzer = StubAnalyzer { _, paras ->
            val joined = paras.joinToString("\n")
            when {
                joined.contains("长章尾部碎片汤") && !joined.contains("长章开头正常正文") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.05f,
                    vipSoupProb = 0.85f,
                    soupProb = 0.90f
                )
                joined.contains("无切点弱拼接") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.25f,
                    midSpliceProb = 0.72f,
                    cutParaIndex = null,
                    cutProb = 0.08f
                )
                joined.contains("风格漂移低外书") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.40f,
                    foreignProb = 0.15f,
                    styleVecFirst = -1.0f,
                    styleMatchLogit = -3.0f
                )
                joined.contains("探针低但非水文") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.82f,
                    nonStoryProb = 0.01f,
                    rLocal = 0.01f
                )
                else -> makeAnalysis(paraCount = paras.size)
            }
        }
        val validator = V9CognitiveChapterValidator(analyzer = analyzer)
        val longHead = (1..90).joinToString("\n") { "长章开头正常正文林渊在青云宗练剑第${it}式剑意凝练无比云海翻涌山风吹拂青石阶。" }
        val longTailSoup = (1..95).joinToString("\n") { "长章尾部碎片汤随机拼接外书片段第${it}条完全无关的现代都市角色对话内容。" }
        val chapters = listOf(
            V8ChapterInput(0, "第1章 基线", richChapterBody("林渊", "青云宗", 1)),
            V8ChapterInput(1, "第2章 巨章尾汤", longHead + "\n" + longTailSoup),
            V8ChapterInput(2, "第3章 无切点弱拼接", (1..6).joinToString("\n") { "无切点弱拼接林渊在青云宗与师兄弟议论天下大势第${it}段。" }),
            V8ChapterInput(3, "第4章 风格漂移", (1..6).joinToString("\n") { "风格漂移低外书全新支线角色周吉在废土基地巡逻第${it}段。" }),
            V8ChapterInput(4, "第5章 探针偏低", (1..6).joinToString("\n") { "探针低但非水文师春与众人继续筹划北上事宜第${it}段。" })
        )
        val out = validator.validateCognitive(
            V8SourceRunRequest(
                title = "长章测试",
                author = "作者",
                sourceKey = "local-src-tail",
                chapters = chapters,
                markableChapterIndexes = setOf(1, 2, 3, 4),
                contextChapterIndexes = setOf(0)
            )
        )
        val marks = out.runResult.marks.associateBy { it.chapterIndex }
        assertEquals(V8ChapterMarkState.WRONG, marks.getValue(1).state)
        assertTrue(marks.getValue(1).reasons.any { it.contains("tail_window_fragment_soup") })
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(2).state)
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(3).state)
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(4).state)
    }

    @Test
    fun lowSoupNonSoupAndGrayZoneVipSoupAreDowngradedToInconclusive() {
        val analyzer = StubAnalyzer(thresholds = V9ModelThresholds(soupProbThreshold = 0.25f)) { _, paras ->
            val joined = paras.joinToString("\n")
            when {
                joined.contains("灰区汤") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.25f,
                    vipSoupProb = 0.60f,
                    soupProb = 0.35f
                )
                joined.contains("仅类概率汤") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.20f,
                    vipSoupProb = 0.55f,
                    soupProb = 0.12f
                )
                joined.contains("强风格漂移") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.02f,
                    foreignProb = 0.96f,
                    styleVecFirst = -1.0f,
                    styleMatchLogit = -4.0f
                )
                joined.contains("有切点低汤拼接") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.10f,
                    midSpliceProb = 0.85f,
                    soupProb = 0.02f,
                    cutParaIndex = 3,
                    cutProb = 0.90f,
                    contamFromPara = 3
                )
                joined.contains("高水文类低汤") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.05f,
                    nonStoryProb = 0.90f,
                    soupProb = 0.0f
                )
                joined.contains("尾窗仅切点") && !joined.contains("长章头部") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.12f,
                    midSpliceProb = 0.80f,
                    soupProb = 0.02f,
                    cutParaIndex = 2,
                    cutProb = 0.88f
                )
                joined.contains("强碎片汤") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.02f,
                    vipSoupProb = 0.85f,
                    soupProb = 0.46f,
                    styleMatchLogit = -2.0f
                )
                else -> makeAnalysis(paraCount = paras.size)
            }
        }
        val validator = V9CognitiveChapterValidator(analyzer = analyzer)
        val longHead = (1..90).joinToString("\n") { "长章头部林渊在青云宗练剑第${it}式剑意凝练无比云海翻涌山风吹拂青石阶。" }
        val longTailCutOnly = (1..95).joinToString("\n") { "尾窗仅切点正常剧情林渊继续推进主线第${it}段无任何碎片汤乱序特征。" }
        val chapters = listOf(
            V8ChapterInput(0, "第1章 基线", richChapterBody("林渊", "青云宗", 1)),
            V8ChapterInput(1, "第2章 灰区汤", (1..6).joinToString("\n") { "灰区汤章节内容第${it}段林渊站在山门前看着远方云海翻涌心中思索下一程历练路线与阵法布置。" }),
            V8ChapterInput(2, "第3章 仅类概率汤", (1..6).joinToString("\n") { "仅类概率汤章节内容第${it}段师兄弟们聚在演武场外低声交谈讨论宗门大比规则与奖励。" }),
            V8ChapterInput(3, "第4章 强风格漂移", (1..6).joinToString("\n") { "强风格漂移章节内容第${it}段全新支线角色在陌生废土基地巡逻检查外围防御阵地信号塔。" }),
            V8ChapterInput(4, "第5章 有切点低汤", (1..6).joinToString("\n") { "有切点低汤拼接章节内容第${it}段众人围坐木桌旁核对舆图并商议明日清晨出发的具体路线。" }),
            V8ChapterInput(5, "第6章 高水文类", (1..6).joinToString("\n") { "高水文类低汤卷末感言内容第${it}段这一卷因为更新节奏原因写了两个月谢谢大家一路支持陪伴。" }),
            V8ChapterInput(6, "第7章 尾窗仅切点", longHead + "\n" + longTailCutOnly),
            V8ChapterInput(7, "第8章 强碎片汤", (1..6).joinToString("\n") { "强碎片汤外书随机句子拼接第${it}段完全无关的都市医院与古代江湖角色交叉出现在同一章节。" })
        )
        val out = validator.validateCognitive(
            V8SourceRunRequest(
                title = "收紧规则测试",
                author = "作者",
                sourceKey = "local-src-strict",
                chapters = chapters,
                markableChapterIndexes = setOf(1, 2, 3, 4, 5, 6, 7),
                contextChapterIndexes = setOf(0)
            )
        )
        val marks = out.runResult.marks.associateBy { it.chapterIndex }
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(1).state)
        assertTrue(marks.getValue(1).reasons.any { it.contains("fragment_soup_borderline") })
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(2).state)
        assertTrue(marks.getValue(2).reasons.any { it.contains("fragment_soup_borderline") })
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(3).state)
        assertTrue(marks.getValue(3).reasons.any { it.contains("style_mismatch_borderline") })
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(4).state)
        assertTrue(marks.getValue(4).reasons.any { it.contains("mid_chapter_splice_borderline") })
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(5).state)
        assertTrue(marks.getValue(5).reasons.any { it.contains("local_coherence_low_borderline") })
        assertEquals(V8ChapterMarkState.NORMAL, marks.getValue(6).state)
        assertEquals(V8ChapterMarkState.WRONG, marks.getValue(7).state)
        assertTrue(marks.getValue(7).reasons.any { it.contains("fragment_soup_high") })
    }

    @Test
    fun v10MultiHeadHighConvictionModesTriggerCircuitBrokenWhileSuffixCastAndPostscriptsStayProtected() {
        val v10Thresholds = V9ModelThresholds(
            soupProbThreshold = 0.25f,
            soupStyleCorroborationMaxMatch = 0.60f,
            soupUnconditionalThreshold = 0.92f,
            paraContamThreshold = 0.96f,
            cutProbThreshold = 0.92f,
            styleCosineThreshold = 0.05f,
            styleMatchProbThreshold = 0.10f,
            foreignChapterProbThreshold = 0.96f,
            storyAnomalyProbThreshold = 0.97f,
            midSpliceProbThreshold = 0.85f,
            nonStoryProbThreshold = 0.70f,
            localCoherenceProbeMin = 0.02f,
            jointForeignProbThreshold = 0.94f,
            jointForeignMaxStyleMatch = 0.35f,
            jointForeignMaxStyleCos = 0.30f,
            jointForeignMaxCleanProb = 0.03f,
            fullSeqLen = 2048
        )
        val analyzer = StubAnalyzer(thresholds = v10Thresholds) { _, paras ->
            val joined = paras.joinToString("\n")
            when {
                joined.contains("开卷公告非正文") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.02f,
                    nonStoryProb = 0.94f,
                    soupProb = 0.01f
                )
                joined.contains("高置信真实缝合") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.02f,
                    midSpliceProb = 0.91f,
                    soupProb = 0.02f,
                    cutParaIndex = 3,
                    cutProb = 0.95f,
                    contamFromPara = 3
                ).copy(
                    paraContamProbs = FloatArray(paras.size) { idx -> if (idx >= 3) 0.97f else 0.03f }
                )
                joined.contains("同主角转场切镜") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.02f,
                    midSpliceProb = 0.91f,
                    soupProb = 0.02f,
                    cutParaIndex = 3,
                    cutProb = 0.95f
                ).copy(
                    paraContamProbs = FloatArray(paras.size) { idx -> if (idx >= 3) 0.97f else 0.03f }
                )
                joined.contains("错抓网页报错页") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.005f,
                    nonStoryProb = 0.985f,
                    soupProb = 0.02f
                )
                joined.contains("作者卷末感言") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.08f,
                    nonStoryProb = 0.88f,
                    soupProb = 0.01f
                )
                joined.contains("外书整章异体") -> makeAnalysis(
                    paraCount = paras.size,
                    cleanProb = 0.004f,
                    foreignProb = 0.98f,
                    soupProb = 0.02f,
                    styleVecFirst = -1.0f,
                    styleMatchLogit = -3.5f
                )
                else -> makeAnalysis(paraCount = paras.size)
            }
        }
        val validator = V9CognitiveChapterValidator(analyzer = analyzer)
        val chapters = listOf(
            V8ChapterInput(0, "公告", "开卷公告非正文：本书本周三上架，感谢各位书友长期以来的支持与鼓励，上架当日将连续更新十章，敬请期待后续精彩剧情发展。"),
            V8ChapterInput(1, "第1章 入门", richChapterBody("林渊", "青云宗", 1)),
            V8ChapterInput(2, "第2章 试剑", richChapterBody("林渊", "青云宗", 2)),
            V8ChapterInput(
                3,
                "第3章 真缝合",
                (1..3).joinToString("\n") { "高置信真实缝合，林渊站在青云宗后山的演武台上运转剑诀，第${it}道剑气划破晨雾，周围观战的弟子纷纷低声赞叹。" } +
                    "\n" +
                    (1..3).joinToString("\n") { "艾伦在赛博空间端起电磁脉冲枪扫射合金舱门，第${it}波红光警报骤然拉响，装甲机甲沿着金属走廊飞速逼近。" }
            ),
            V8ChapterInput(
                4,
                "第4章 转场",
                (1..3).joinToString("\n") { "同主角转场切镜，青云宗山门钟声接连响起第${it}声，山谷间云海翻涌，长老们纷纷起身望向北方天际。" } +
                    "\n" +
                    (1..3).joinToString("\n") { "夜幕笼罩古镇长街，林渊独自推开茶馆木窗，仔细查探手中那枚泛着微光的旧玉简，寻找第${it}条线索。" }
            ),
            V8ChapterInput(
                5,
                "第5章 错抓HTML",
                (1..4).joinToString("\n") { "错抓网页报错页：本章只包含大量重复的站点版权说明与导语文字，第${it}段没有任何实际人物行动或故事推进，属于典型的无效占位页面。" }
            ),
            V8ChapterInput(
                6,
                "第6章 高水文类",
                (1..6).joinToString("\n") { "作者卷末感言内容第${it}段这一卷因为更新节奏原因写了两个月谢谢大家一路支持陪伴。" }
            ),
            V8ChapterInput(
                7,
                "第7章 异书整章",
                (1..6).joinToString("\n") { "外书整章异体：太空战舰舰长紧盯着量子雷达屏幕上的红点，冷声下令所有炮台充能并立即开启第${it}号曲率引擎逃离星云。" }
            )
        )
        val out = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "忘语",
                sourceKey = "local-src-v10",
                chapters = chapters,
                markableChapterIndexes = setOf(3, 4, 5, 6, 7),
                contextChapterIndexes = setOf(0, 1, 2)
            )
        )
        assertEquals("Warm-start must skip non-story preface anchor 0", setOf(1, 2), out.committedAnchorIndexes)
        val marks = out.runResult.marks.associateBy { it.chapterIndex }

        // Mode 2: high-conviction localized mid-chapter splice with 0 suffix coreCast -> WRONG + PREFIX_SUFFIX_FOREIGN_TEXT
        assertEquals(V8ChapterMarkState.WRONG, marks.getValue(3).state)
        assertTrue(marks.getValue(3).reasons.any { it.contains("mid_chapter_splice_high") })
        assertTrue(marks.getValue(3).reasons.any { it.contains(V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT.name) })
        assertTrue(marks.getValue(3).reasons.any { it.contains("v9 spliceCut=3 prefixEnd=3") })
        assertTrue(out.diagnosticsByChapterIndex.getValue(3).hasMidSplice)

        // Suffix coreCast guard protects clean scene break -> INCONCLUSIVE
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(4).state)
        assertTrue(marks.getValue(4).reasons.any { it.contains("mid_chapter_splice_borderline") })
        assertFalse(out.diagnosticsByChapterIndex.getValue(4).hasMidSplice)

        // Mode 3: overwhelming non-story / HTML stub -> WRONG; moderate author postscript -> INCONCLUSIVE
        assertEquals(V8ChapterMarkState.WRONG, marks.getValue(5).state)
        assertTrue(marks.getValue(5).reasons.any { it.contains("non_story_corrupt_high") })
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(6).state)
        assertTrue(marks.getValue(6).reasons.any { it.contains("local_coherence_low_borderline") })

        // Mode 4: warm whole-chapter foreign bleed (confirmed >= 2, 0 cast, dual style rejection) -> WRONG
        assertEquals(V8ChapterMarkState.WRONG, marks.getValue(7).state)
        assertTrue(marks.getValue(7).reasons.any { it.contains("whole_chapter_foreign_high") })
    }

    @Test
    fun plotDisconnectConvictsSameAuthorWholeForeignWhenWarmBookProbeCollapses() {
        val snap = V9BookMemorySnapshot(
            memStyle = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
            memPlot = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE),
            styleCentroid = FloatArray(V9BookMemorySnapshot.STYLE_CENTROID_SIZE) { if (it == 0) 1f else 0f },
            coreCast = setOf("林渊", "青云宗", "苏晴"),
            confirmedChapterCount = 6,
            lastConfirmedChapterIndex = 5
        )
        val sameAuthorForeign = makeAnalysis(
            paraCount = 6,
            cleanProb = 0.005f,
            foreignProb = 0.98f,
            soupProb = 0.01f,
            styleVecFirst = 0.99f, // Same author style!
            styleMatchLogit = 2.0f, // Style head fooled, plot probe collapsed!
            rBook = 0.02f,
            rLocal = 0.35f
        )
        val obsEval = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 6,
            cleanText = (1..6).joinToString("\n") { "太空战舰舰长盯着量子雷达下令开启第${it}号曲率引擎。" },
            analysis = sameAuthorForeign,
            thresholds = V9ModelThresholds.V10_CALIBRATED,
            confirmedChapterCount = snap.confirmedChapterCount,
            styleCentroid = snap.styleCentroid,
            coreCast = snap.coreCast
        )
        assertEquals(V9BranchState.CIRCUIT_BROKEN, obsEval.observation.state)
        assertTrue(obsEval.observation.foreignTriggered)
        assertEquals("whole_chapter_foreign_plot_disconnect_high", obsEval.observation.reason)
    }

    @Test
    fun deployedV10ProductionOnnxAssetAndCalibratedConfigRunEndToEnd() {
        val modelFile = resolveRepoFile("app/src/main/assets/novel-guard-v9-onnx/model_quantized.onnx")
        val vocabFile = resolveRepoFile("app/src/main/assets/novel-guard-v9-onnx/vocab.txt")
        V9NovelGuardModel(modelFile = modelFile, vocabFile = vocabFile, intraOpNumThreads = 2).use { model ->
            assertEquals(V9ModelThresholds.V11_CALIBRATED.localCoherenceProbeMin, model.thresholds.localCoherenceProbeMin, 1e-6f)
            assertEquals(V9ModelThresholds.V11_CALIBRATED.paraContamThreshold, model.thresholds.paraContamThreshold, 1e-6f)
            assertEquals(V9ModelThresholds.V11_CALIBRATED.cutProbThreshold, model.thresholds.cutProbThreshold, 1e-6f)
            assertEquals(2048, model.thresholds.fullSeqLen)

            val validator = V9CognitiveChapterValidator(analyzer = model)
            val clean1 = (1..12).joinToString("\n") { i ->
                "林渊沿着青云宗外门的青石长阶一步步登上剑台，山风卷起松涛，他按住腰间木剑轻声自语：“第${i}息剑意已稳，今日便去长老殿领下历练令牌。”"
            }
            val clean2 = (1..12).joinToString("\n") { i ->
                "苏晴站在青云宗藏书阁檐下等候片刻，见林渊拾阶而来便递过一枚温热玉简，低声提醒他北境黑风谷近日妖气频生，宗门第${i}批弟子早已先一步出发。"
            }
            val clean3 = (1..12).joinToString("\n") { i ->
                "次日黎明，林渊背起剑匣随苏晴走出青云宗山门，两人沿官道向北疾行，沿途灵雾渐散，远处连绵群峰映着朝霞，第${i}处驿站已在眼底缓缓浮现。"
            }
            val htmlCorruptParas = listOf(
                "var _hmt = _hmt || []; (function() { var hm = document.createElement('script'); hm.src = 'https://hm.baidu.com/hm.js?abcdef123456'; })();",
                "<div class=\"chapter-content\" id=\"ChapterText\" style=\"font-size:18px;\">正在加载正文内容，请稍候……如长时间未显示请刷新页面或切换备用线路！</div>",
                "window.location.href = '/wap/error_404.html?from=redirect&ref=1024'; document.cookie = 'vip_token=expired; path=/';",
                "本站所有小说为转载作品，所有章节均由网友上传，转载至本站只是为了宣传本书让更多读者欣赏，版权归原作者所有。",
                "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><title>502 Bad Gateway - nginx/1.24.0</title></head><body><center><h1>502 Bad Gateway</h1></center></body></html>",
                "function decryptContent(key, payload){ return atob(payload).split('').map(function(c,i){ return String.fromCharCode(c.charCodeAt(0)^key.charCodeAt(i%key.length)); }).join(''); }"
            )
            val htmlCorrupt = htmlCorruptParas.joinToString("\n")
            val soupFragments = listOf(
                "季前赛哨声刚响，前锋陈默带球连过两名后卫直逼禁区底线，全场球迷齐声高呼射门，裁判抬手示意角球。",
                "“股东大会上把华尔街那份并购协议压下去，今晚十点前我要看到新财务报表。”顾总冷着脸摔下钢笔。",
                "量子推进器忽然过载报警，副舰长扑向主控台拉下红色紧急断电闸门，整座星舰走廊瞬间陷入赤红警示灯影中。",
                "产房门外张阿姨急得来回踱步，手里紧攥着刚熬好的红糖鸡蛋汤保温桶不敢松开，嘴里不断念叨母子平安。",
                "直播间公屏瞬间被火箭刷满，主播摘下电竞耳机对着麦克风喊道这波团战视野给得太晚，打野根本没法接大。",
                "宫墙红瓦映着残阳，贵妃扶着宫女手臂缓缓踏入御花园，冷笑一声吩咐将那封密信连夜烧成灰烬免留后患。",
                "刑侦队长蹲在雨夜巷口翻开法医勘验报告，指着死者袖口残留的白色粉末沉声说这已经是本市第三起连环案。",
                "菜市场尽头的早点摊冒起腾腾白雾，王大叔利落地往油锅里下了两根油条，笑着招呼排队的上班族别急。",
                "魔法学院禁书库穹顶浮现古老符文，学徒艾莉亚翻动羊皮卷轴时不小心打翻墨水瓶，紫光顿时吞没整张长桌。",
                "病房里的心电监护仪发出急促嘀鸣，主任医师推开门大声喊道准备肾上腺素和除颤仪，立刻通知家属签字。"
            ).joinToString("\n")

            val out = validator.validateCognitive(
                V8SourceRunRequest(
                    title = "青云剑途",
                    author = "测试作者",
                    sourceKey = "local-v10-smoke",
                    chapters = listOf(
                        V8ChapterInput(0, "第1章 初上剑台", clean1),
                        V8ChapterInput(1, "第2章 藏书阁叮嘱", clean2),
                        V8ChapterInput(2, "第3章 启程北境", clean3),
                        V8ChapterInput(3, "第4章 页面错误", htmlCorrupt),
                        V8ChapterInput(4, "第5章 杂糅碎章", soupFragments)
                    ),
                    markableChapterIndexes = setOf(2, 3, 4),
                    contextChapterIndexes = setOf(0, 1)
                )
            )
            val marks = out.runResult.marks.associateBy { it.chapterIndex }
            assertEquals("Clean xianxia continuation should remain NORMAL", V8ChapterMarkState.NORMAL, marks.getValue(2).state)
            assertTrue(
                "Raw HTML corrupt chapter should be caught as WRONG or BAD_EXTRACTION, got ${marks.getValue(3).state}",
                marks.getValue(3).state == V8ChapterMarkState.WRONG || marks.getValue(3).state == V8ChapterMarkState.BAD_EXTRACTION
            )
            assertEquals("Cross-genre fragment soup should trigger WRONG under V10", V8ChapterMarkState.WRONG, marks.getValue(4).state)

            // Also verify raw V10 neural head directly convicts unstripped HTML via non_story_corrupt_high.
            val rawHtmlAnalysis = model.analyzeChapter(
                prevTail = clean2.takeLast(600),
                paragraphs = htmlCorruptParas,
                nextHead = null,
                memStyleIn = out.memorySnapshot.memStyle,
                memPlotIn = out.memorySnapshot.memPlot
            )
            val rawHtmlGate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
                chapterIndex = 3,
                cleanText = htmlCorrupt,
                analysis = rawHtmlAnalysis,
                thresholds = model.thresholds,
                snapshot = out.memorySnapshot
            )
            assertTrue(
                "Direct V10 neural gate must trigger repair on raw HTML corrupt text: ${rawHtmlGate.observationEval.observation}",
                rawHtmlGate.shouldTriggerRepair
            )
            assertTrue(rawHtmlGate.observationEval.observation.nonStoryTriggered)
        }
    }

    private fun resolveRepoFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath),
            File("../..", relativePath)
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate repo file '$relativePath' from ${File(".").absolutePath}")
    }
}
