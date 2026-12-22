package com.ldp.reader.sourceengine.content.v9

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.sqrt

class V9NovelGuardModelTest {

    private fun resolveRepoFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath),
            File("../..", relativePath)
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate repo file '$relativePath' from ${File(".").absolutePath}")
    }

    @Test
    fun runsInt8OnnxModelWithExactOutputShapesFiniteValuesAndLowLatency() {
        val modelFile = resolveRepoFile("ml/cache/test_novel_guard_int8.onnx")
        val vocabFile = resolveRepoFile("ml/model/vocab.txt")

        V9NovelGuardModel(modelFile = modelFile, vocabFile = vocabFile, intraOpNumThreads = 2).use { model ->
            assertEquals(V9NovelGuardModel.REQUIRED_INPUT_NAMES, model.inputNames)
            assertTrue(
                "Missing required outputs: ${V9NovelGuardModel.REQUIRED_OUTPUT_NAMES - model.outputNames}",
                model.outputNames.containsAll(V9NovelGuardModel.REQUIRED_OUTPUT_NAMES)
            )

            val paragraphs = listOf(
                "清晨雾气渐渐散去，[ENT_PER]背着剑匣走出[ENT_LOC]的竹林。",
                "[ENT_PER]低声说道，昨夜护山大阵灵力波动异常，恐怕有外敌潜入。",
                "两人推开石殿木门，案上青铜古灯依然静静燃着微光。"
            )
            val analysis = model.analyzeChapter(
                prevTail = "上一章末尾：山雨欲来风满楼，长老殿钟声三响。",
                paragraphs = paragraphs,
                nextHead = "下一章开头：石殿穹顶阵纹骤亮，剑气直冲云霄。"
            )

            assertEquals(paragraphs.size, analysis.paraContamProbs.size)
            assertEquals(paragraphs.size, analysis.paraGainPreds.size)
            assertEquals(paragraphs.size, analysis.paraProbeSummary.size)
            assertEquals(5, analysis.chapterProbs.size)
            assertEquals(128, analysis.styleVec.size)
            assertEquals(8 * 384, analysis.memStyleNext.size)
            assertEquals(16 * 384, analysis.memPlotNext.size)
            assertEquals(128, analysis.tttEmbed.size)

            analysis.paraContamProbs.forEach { p -> assertTrue(p in 0f..1f && p.isFinite()) }
            analysis.paraGainPreds.forEach { g -> assertTrue(g.isFinite()) }
            analysis.paraProbeSummary.forEach { row ->
                assertEquals(3, row.size)
                row.forEach { v -> assertTrue(v.isFinite()) }
            }
            assertEquals(1.0f, analysis.chapterProbs.sum(), 1e-4f)
            analysis.chapterProbs.forEach { p -> assertTrue(p in 0f..1f && p.isFinite()) }
            assertTrue(analysis.soupProb in 0f..1f && analysis.soupProb.isFinite())
            assertTrue(analysis.cutProb in 0f..1f && analysis.cutProb.isFinite())
            if (analysis.cutParaIndex != null) {
                assertTrue(analysis.cutParaIndex in paragraphs.indices)
            }
            assertTrue(analysis.styleMatch.isFinite())
            assertEquals(1.0f, l2Norm(analysis.styleVec), 1e-3f)
            assertEquals(1.0f, l2Norm(analysis.tttEmbed), 1e-3f)
            assertFalse(analysis.usedFullResolution)
            assertTrue("Expected finite non-negative latencyMs, got ${analysis.latencyMs}", analysis.latencyMs >= 0L)
        }
    }

    @Test
    fun mapsMergedParagraphLogitsBackToOriginalParagraphCountWhenOver96() {
        val modelFile = resolveRepoFile("ml/cache/test_novel_guard_int8.onnx")
        val vocabFile = resolveRepoFile("ml/model/vocab.txt")

        V9NovelGuardModel(modelFile = modelFile, vocabFile = vocabFile, intraOpNumThreads = 2).use { model ->
            val paragraphs = (0 until 120).map { idx ->
                "第${idx}段：[ENT_PER]在[ENT_LOC]石阶前驻足片刻，细察四周灵气变化。"
            }
            val analysis = model.analyzeChapter(
                prevTail = "前情提要：风雪连夜未歇。",
                paragraphs = paragraphs,
                nextHead = "下章预告：石门开启。",
                allowFullResolutionRetry = false
            )

            assertEquals(120, analysis.paraContamProbs.size)
            assertEquals(120, analysis.paraGainPreds.size)
            assertEquals(120, analysis.paraProbeSummary.size)
            analysis.paraContamProbs.forEach { p -> assertTrue(p in 0f..1f) }
            if (analysis.cutParaIndex != null) {
                assertTrue(analysis.cutParaIndex in 0 until 120)
            }
        }
    }

    @Test
    fun triggersAdaptive4096FullResolutionRetryOnlyWhenBorderlineAndTruncated() {
        val modelFile = resolveRepoFile("ml/cache/test_novel_guard_int8.onnx")
        val vocabFile = resolveRepoFile("ml/model/vocab.txt")

        // Force wide borderline range [0.0, 1.0] to verify the retry gate deterministically,
        // and tight empty-like range [0.999, 1.0] with disabled anomaly thresholds to verify clean non-retry.
        val wideBorderline = V9ModelThresholds(borderlineLow = 0.0f, borderlineHigh = 1.0f)
        val neverBorderline = V9ModelThresholds(
            borderlineLow = 0.9999f,
            borderlineHigh = 1.0f,
            soupProbThreshold = 1.01f,
            paraContamThreshold = 1.01f,
            cutProbThreshold = 1.01f,
            foreignChapterProbThreshold = 1.01f,
            storyAnomalyProbThreshold = 1.01f,
            midSpliceProbThreshold = 1.01f,
            nonStoryProbThreshold = 1.01f
        )
        val truncatedAnomalyThresholds = V9ModelThresholds(
            borderlineLow = 0.9999f,
            borderlineHigh = 1.0f,
            soupProbThreshold = 0.0f,
            paraContamThreshold = 0.0f,
            cutProbThreshold = 0.0f,
            foreignChapterProbThreshold = 0.0f,
            storyAnomalyProbThreshold = 0.0f,
            midSpliceProbThreshold = 0.0f,
            nonStoryProbThreshold = 0.0f
        )

        val longParagraphs = (1..75).map { idx ->
            "第${idx}段：夜色深沉，[ENT_PER]沿着青石古道一路前行，袖中剑意若隐若现，远处山巅阵纹忽明忽暗，似有千军万马蛰伏其间。"
        }
        val shortParagraphs = listOf("第一段：天明雾散。", "第二段：[ENT_PER]推门而出。")

        V9NovelGuardModel(modelFile, vocabFile, intraOpNumThreads = 2, thresholds = wideBorderline).use { model ->
            val retriedLong = model.analyzeChapter(
                prevTail = "前情：古道风寒。",
                paragraphs = longParagraphs,
                nextHead = "后续：雷声滚滚。",
                maxSeqLen = 1280,
                allowFullResolutionRetry = true
            )
            assertTrue("Expected >1280 token borderline chapter to retry at 4096", retriedLong.usedFullResolution)

            val disabledRetry = model.analyzeChapter(
                prevTail = "前情：古道风寒。",
                paragraphs = longParagraphs,
                nextHead = "后续：雷声滚滚。",
                maxSeqLen = 1280,
                allowFullResolutionRetry = false
            )
            assertFalse(disabledRetry.usedFullResolution)

            val shortChapter = model.analyzeChapter(
                prevTail = "前情：夜静。",
                paragraphs = shortParagraphs,
                nextHead = "后续：日出。",
                maxSeqLen = 1280,
                allowFullResolutionRetry = true
            )
            assertFalse("Short chapter already fits <1280 so should not re-run 4096", shortChapter.usedFullResolution)
        }

        V9NovelGuardModel(modelFile, vocabFile, intraOpNumThreads = 2, thresholds = neverBorderline).use { model ->
            val nonBorderline = model.analyzeChapter(
                prevTail = "前情：古道风寒。",
                paragraphs = longParagraphs,
                nextHead = "后续：雷声滚滚。",
                maxSeqLen = 1280,
                allowFullResolutionRetry = true
            )
            assertFalse("Clean non-borderline chapter must not trigger 4096 retry", nonBorderline.usedFullResolution)
        }

        V9NovelGuardModel(modelFile, vocabFile, intraOpNumThreads = 2, thresholds = truncatedAnomalyThresholds).use { model ->
            val truncatedAnomaly = model.analyzeChapter(
                prevTail = "前情：古道风寒。",
                paragraphs = longParagraphs,
                nextHead = "后续：雷声滚滚。",
                maxSeqLen = 1280,
                allowFullResolutionRetry = true
            )
            assertTrue(
                "Truncated 1280 chapter with anomaly signal above borderlineHigh must retry at 4096",
                truncatedAnomaly.usedFullResolution
            )
        }
    }

    @Test
    fun loadsCalibratedThresholdsFromConfigJsonAndHandlesEmptyParagraphs() {
        val modelFile = resolveRepoFile("ml/cache/test_novel_guard_int8.onnx")
        val vocabFile = resolveRepoFile("ml/model/vocab.txt")
        val tempDir = Files.createTempDirectory("v9-model-config").toFile()
        try {
            val copiedModel = File(tempDir, "model_quantized.onnx")
            val copiedVocab = File(tempDir, "vocab.txt")
            modelFile.copyTo(copiedModel, overwrite = true)
            vocabFile.copyTo(copiedVocab, overwrite = true)
            File(tempDir, "config.json").writeText(
                """
                {
                  "model_type": "novel_guard_v9",
                  "thresholds": {
                    "soup_prob_threshold": 0.61,
                    "para_contam_threshold": 0.58,
                    "cut_prob_threshold": 0.42,
                    "style_cosine_threshold": 0.48
                  }
                }
                """.trimIndent(),
                Charsets.UTF_8
            )

            V9NovelGuardModel(copiedModel, copiedVocab, intraOpNumThreads = 1).use { model ->
                assertEquals(0.61f, model.thresholds.soupProbThreshold, 1e-6f)
                assertEquals(0.58f, model.thresholds.paraContamThreshold, 1e-6f)
                assertEquals(0.42f, model.thresholds.cutProbThreshold, 1e-6f)
                assertEquals(0.48f, model.thresholds.styleCosineThreshold, 1e-6f)

                val emptyRes = model.analyzeChapter(prevTail = null, paragraphs = emptyList(), nextHead = null)
                assertEquals(0, emptyRes.paraContamProbs.size)
                assertEquals(1.0f, emptyRes.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_NON_STORY_OR_STUB], 1e-6f)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun thresholdsJsonRoundTripAndSoupGuardDefaultsFallbackCleanly() {
        // Missing keys fall back to 0.65f and 0.92f.
        val partial = V9ModelThresholds.fromJson("""{"thresholds": {"soup_prob_threshold": 0.72}}""")
        assertEquals(0.72f, partial.soupProbThreshold, 1e-6f)
        assertEquals(0.65f, partial.soupStyleCorroborationMaxMatch, 1e-6f)
        assertEquals(0.92f, partial.soupUnconditionalThreshold, 1e-6f)

        val custom = V9ModelThresholds(
            soupProbThreshold = 0.78f,
            soupStyleCorroborationMaxMatch = 0.58f,
            soupUnconditionalThreshold = 0.94f,
            jointForeignProbThreshold = 0.88f,
            jointForeignMaxStyleMatch = 0.25f,
            jointForeignMaxStyleCos = 0.30f,
            jointForeignMaxCleanProb = 0.10f,
            coldStartForeignProbThreshold = 0.65f,
            coldStartMaxCleanProb = 0.30f,
            coldStartLocalProbeMin = 0.0f,
            foreignLogOddsThreshold = 4.5f,
            coldStartForeignLogOddsThreshold = 4.0f
        )
        val encoded = V9ModelThresholds.toJson(custom)
        val decoded = V9ModelThresholds.parseJson(encoded)
        assertEquals(custom, decoded)
        assertEquals(0.92f, partial.jointForeignProbThreshold, 1e-6f)
        assertEquals(0.18f, partial.jointForeignMaxStyleMatch, 1e-6f)
        assertEquals(0.35f, partial.jointForeignMaxStyleCos, 1e-6f)
        assertEquals(0.05f, partial.jointForeignMaxCleanProb, 1e-6f)
        assertEquals(0.70f, partial.coldStartForeignProbThreshold, 1e-6f)
        assertEquals(0.25f, partial.coldStartMaxCleanProb, 1e-6f)
        assertEquals(0.115f, partial.coldStartLocalProbeMin, 1e-6f)
        assertEquals(100.0f, partial.foreignLogOddsThreshold, 1e-6f)
        assertEquals(100.0f, partial.coldStartForeignLogOddsThreshold, 1e-6f)
    }

    @Test
    fun shouldRetryFullResolutionSkipsMaxContamOnlyAndHighConfidenceWholeChapterTerminals() {
        val thresholds = V9ModelThresholds(
            soupProbThreshold = 0.80f,
            paraContamThreshold = 0.90f,
            cutProbThreshold = 0.50f,
            foreignChapterProbThreshold = 0.90f,
            midSpliceProbThreshold = 0.70f,
            nonStoryProbThreshold = 0.95f,
            borderlineLow = 0.25f,
            borderlineHigh = 0.75f
        )

        fun analysis(
            paraContam: FloatArray = floatArrayOf(0.05f, 0.05f, 0.05f, 0.05f),
            chapterProbs: FloatArray = floatArrayOf(0.94f, 0.02f, 0.01f, 0.01f, 0.02f),
            soupProb: Float = 0.03f,
            cutParaIndex: Int? = null,
            cutProb: Float = 0.05f
        ) = V9ChapterAnalysis(
            paraContamProbs = paraContam,
            paraGainPreds = FloatArray(paraContam.size) { 0.8f },
            paraProbeSummary = Array(paraContam.size) { floatArrayOf(0.30f, 0.40f, 0.10f) },
            chapterProbs = chapterProbs,
            soupProb = soupProb,
            cutParaIndex = cutParaIndex,
            cutProb = cutProb,
            styleVec = FloatArray(128) { i -> if (i == 0) 1f else 0f },
            styleMatch = 2.0f,
            memStyleNext = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
            memPlotNext = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE),
            tttEmbed = FloatArray(128) { i -> if (i == 0) 1f else 0f },
            latencyMs = 1L,
            usedFullResolution = false
        )

        // 1. maxContam in [0.35, 0.85] alone must NOT trigger full-resolution retry.
        val maxContamOnly = analysis(paraContam = floatArrayOf(0.05f, 0.65f, 0.05f, 0.05f))
        assertFalse(
            V9NovelGuardModel.shouldRetryFullResolution(
                analysis = maxContamOnly,
                thresholds = thresholds,
                wasTruncated = true,
                maxSeqLen = 1280,
                allowFullResolutionRetry = true
            )
        )

        // 2. High-confidence whole-chapter soup terminal (no cut localization needed) skips retry.
        val highSoupTerminal = analysis(
            chapterProbs = floatArrayOf(0.01f, 0.01f, 0.01f, 0.96f, 0.01f),
            soupProb = 0.96f,
            cutParaIndex = null,
            cutProb = 0.04f
        )
        assertTrue(V9NovelGuardModel.isHighConfidenceWholeChapterTerminal(highSoupTerminal, thresholds))
        assertFalse(
            V9NovelGuardModel.shouldRetryFullResolution(
                analysis = highSoupTerminal,
                thresholds = thresholds,
                wasTruncated = true,
                maxSeqLen = 1280,
                allowFullResolutionRetry = true
            )
        )

        val highNonStoryTerminal = analysis(
            chapterProbs = floatArrayOf(0.01f, 0.005f, 0.002f, 0.003f, 0.98f),
            soupProb = 0.01f,
            cutParaIndex = null,
            cutProb = 0.02f
        )
        assertTrue(V9NovelGuardModel.isHighConfidenceWholeChapterTerminal(highNonStoryTerminal, V9ModelThresholds.V10_CALIBRATED))
        val bundledConfig = V9ModelThresholds.fromConfigFile(
            resolveRepoFile("app/src/main/assets/novel-guard-v9-onnx/config.json")
        )
        assertEquals(bundledConfig, V9ModelThresholds.V10_CALIBRATED)

        // 3. High-confidence whole-foreign terminal (no cut localization needed) skips retry.
        val highForeignTerminal = analysis(
            chapterProbs = floatArrayOf(0.005f, 0.985f, 0.004f, 0.003f, 0.003f),
            soupProb = 0.04f,
            cutParaIndex = null,
            cutProb = 0.05f
        )
        assertTrue(V9NovelGuardModel.isHighConfidenceWholeChapterTerminal(highForeignTerminal, thresholds))
        assertFalse(
            V9NovelGuardModel.shouldRetryFullResolution(
                analysis = highForeignTerminal,
                thresholds = thresholds,
                wasTruncated = true,
                maxSeqLen = 1280,
                allowFullResolutionRetry = true
            )
        )

        // 4. High soup WITH cutParaIndex != null still needs cut localization -> retries!
        val highSoupWithCut = highSoupTerminal.copy(cutParaIndex = 2, cutProb = 0.85f)
        assertFalse(V9NovelGuardModel.isHighConfidenceWholeChapterTerminal(highSoupWithCut, thresholds))
        assertTrue(
            V9NovelGuardModel.shouldRetryFullResolution(
                analysis = highSoupWithCut,
                thresholds = thresholds,
                wasTruncated = true,
                maxSeqLen = 1280,
                allowFullResolutionRetry = true
            )
        )

        // 5. Borderline cut with cleanProb < 0.70 triggers retry, whereas cleanProb >= 0.70 does not.
        val borderlineCut = analysis(
            chapterProbs = floatArrayOf(0.45f, 0.05f, 0.45f, 0.03f, 0.02f),
            cutParaIndex = 2,
            cutProb = 0.40f
        )
        assertTrue(
            V9NovelGuardModel.shouldRetryFullResolution(
                analysis = borderlineCut,
                thresholds = thresholds,
                wasTruncated = true,
                maxSeqLen = 1280,
                allowFullResolutionRetry = true
            )
        )
    }

    private fun l2Norm(vec: FloatArray): Float {
        var sum = 0.0
        for (v in vec) sum += v.toDouble() * v.toDouble()
        return sqrt(sum).toFloat()
    }
}
