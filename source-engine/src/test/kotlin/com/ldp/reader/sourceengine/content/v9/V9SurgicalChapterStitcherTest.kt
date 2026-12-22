package com.ldp.reader.sourceengine.content.v9

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V9SurgicalChapterStitcherTest {

    private val stitcher = V9SurgicalChapterStitcher()

    @Test
    fun plansSuffixGraftWhenAtLeastThreeCleanParagraphsPrecedeCutAndWholeReplaceOtherwise() {
        val paras = (1..6).map { "第${it}段正文内容。" }
        val healthyPlan = stitcher.planRepair(
            paragraphs = paras,
            paraContamProbs = floatArrayOf(0.05f, 0.06f, 0.08f, 0.09f, 0.12f, 0.07f),
            cutParaIndex = null,
            soupIndex = 0.05f,
            chapterState = V9BranchState.MAIN
        )
        assertEquals(V9RepairAction.NONE, healthyPlan.action)

        val graftPlan = stitcher.planRepair(
            paragraphs = paras,
            paraContamProbs = floatArrayOf(0.05f, 0.08f, 0.10f, 0.85f, 0.92f, 0.95f),
            cutParaIndex = 3,
            soupIndex = 0.62f,
            chapterState = V9BranchState.CIRCUIT_BROKEN
        )
        assertEquals(V9RepairAction.SUFFIX_GRAFT, graftPlan.action)
        assertEquals(3, graftPlan.healthyPrefixEndPara)

        val replacePlan = stitcher.planRepair(
            paragraphs = paras,
            paraContamProbs = floatArrayOf(0.05f, 0.10f, 0.88f, 0.92f, 0.94f, 0.96f),
            cutParaIndex = 2,
            soupIndex = 0.70f,
            chapterState = V9BranchState.CIRCUIT_BROKEN
        )
        assertEquals(V9RepairAction.WHOLE_CHAPTER_REPLACE, replacePlan.action)
        assertNull(replacePlan.healthyPrefixEndPara)
    }

    @Test
    fun alignsWithinPlusMinusFiveOffsetRejectingMirrorsAndFarChapters() {
        val prefix = listOf(
            "清晨雾气散尽，林渊拎着剑匣走出青云宗竹林，石阶上还留着昨夜露水。",
            "苏晴抱剑迎上前来，低声提起长老殿昨夜传出的阵盘异动。",
            "两人穿过古松小径踏入偏厅，青铜灯盏在石案两侧静静燃烧。"
        )
        val candidates = listOf(
            // Mirror of primary host -> must be skipped
            V9AlternateChapterCandidate(
                sourceHost = "https://m.primary-site.example/ch/60",
                chapterIndex = 60,
                chapterTitle = "第六十章 竹林试剑",
                paragraphs = prefix + listOf("林渊激活阵盘，灵气如潮水般涌入石室。")
            ),
            // Outside ±5 offset (offset +8) -> must be skipped
            V9AlternateChapterCandidate(
                sourceHost = "https://alt-far.example/ch/68",
                chapterIndex = 68,
                chapterTitle = "第六十章 竹林试剑",
                paragraphs = prefix + listOf("林渊激活阵盘，灵气如潮水般涌入石室。")
            ),
            // Valid non-mirror candidate shifted by +2 (due to extra/merged chapters)
            V9AlternateChapterCandidate(
                sourceHost = "https://alt-good.example/ch/62",
                chapterIndex = 62,
                chapterTitle = "第60章 竹林试剑",
                paragraphs = listOf("上章回顾：山雨欲来。") + prefix + listOf(
                    "林渊将焚天灵剑置于石案中央，苏晴催动玉佩缓缓引动护阵微光。",
                    "青州城方向钟声隐约传来，石殿内的阵纹终于彻底点亮。"
                )
            )
        )

        val match = stitcher.alignAlternateChapter(
            healthyPrefixParagraphs = prefix,
            primaryTitle = "第六十章 竹林试剑",
            primaryOrdinal = 60,
            candidateChapters = candidates,
            primaryHost = "https://www.primary-site.example/read/60"
        )

        assertNotNull(match)
        assertEquals("https://alt-good.example/ch/62", match!!.candidateChapter.sourceHost)
        assertEquals(3, match.anchorParaIndexInB) // index 3 is "两人穿过古松小径..."
        assertTrue("Expected strong anchorScore >= 0.8, got ${match.anchorScore}", match.anchorScore >= 0.8)
    }

    @Test
    fun stitchesCleanPrefixWithAlignedSuffixAndRejectsOnSeamVerificationFailure() {
        val primary = listOf(
            "清晨雾气散尽，林渊拎着剑匣走出青云宗竹林。",
            "苏晴抱剑迎上前来，低声提起长老殿阵盘异动。",
            "两人穿过古松小径踏入偏厅，青铜灯盏静静燃烧。",
            "【拼接错章】赛博空间警报红灯频闪，艾伦拔出电磁脉冲枪。",
            "【拼接错章】黑客小队攻破防火墙，霓虹街区上空响起轰鸣。"
        )
        val altParagraphs = listOf(
            "上章回顾：山雨欲来。",
            "清晨雾气散尽，林渊拎着剑匣走出青云宗竹林。",
            "苏晴抱剑迎上前来，低声提起长老殿阵盘异动。",
            "两人穿过古松小径踏入偏厅，青铜灯盏静静燃烧。",
            "林渊将焚天灵剑置于石案中央，苏晴催动玉佩引动护阵微光。",
            "阵纹点亮之际，长老殿外松涛阵阵吹动檐角风铃。"
        )
        val plan = stitcher.planRepair(
            paragraphs = primary,
            paraContamProbs = floatArrayOf(0.05f, 0.06f, 0.07f, 0.95f, 0.97f),
            cutParaIndex = 3,
            soupIndex = 0.55f,
            chapterState = V9BranchState.CIRCUIT_BROKEN
        )
        val anchor = stitcher.alignAlternateChapter(
            healthyPrefixParagraphs = primary.subList(0, plan.healthyPrefixEndPara!!),
            primaryTitle = "第六十章 竹林试剑",
            primaryOrdinal = 60,
            candidateChapters = listOf(
                V9AlternateChapterCandidate(
                    sourceHost = "https://alt-good.example",
                    chapterIndex = 61,
                    chapterTitle = "第60章 竹林试剑",
                    paragraphs = altParagraphs
                )
            )
        )
        assertNotNull(anchor)

        var seenSeamWindow: List<String> = emptyList()
        val accepted = stitcher.stitchAndVerify(
            primaryParagraphs = primary,
            repairPlan = plan,
            alternateParagraphs = altParagraphs,
            anchorMatch = anchor
        ) { seamWindow ->
            seenSeamWindow = seamWindow
            V9SeamVerification(seamContamProb = 0.08f, soupIndex = 0.06f, cutTriggered = false)
        }

        assertEquals(V9StitchStatus.SUFFIX_GRAFTED, accepted.status)
        assertEquals("https://alt-good.example", accepted.sourceHost)
        assertEquals(3, accepted.cutParaIndex)
        assertNotNull(accepted.stitchedText)
        val expectedLines = primary.subList(0, 3) + altParagraphs.subList(4, 6)
        assertEquals(expectedLines.joinToString("\n"), accepted.stitchedText)
        assertEquals(primary.subList(0, 3).joinToString("\n"), accepted.healthyPrefixText)
        assertTrue(seenSeamWindow.contains("两人穿过古松小径踏入偏厅，青铜灯盏静静燃烧。"))
        assertTrue(seenSeamWindow.contains("林渊将焚天灵剑置于石案中央，苏晴催动玉佩引动护阵微光。"))

        // Rejected seam verification must fail explicitly without returning unverified text.
        val rejected = stitcher.stitchAndVerify(
            primaryParagraphs = primary,
            repairPlan = plan,
            alternateParagraphs = altParagraphs,
            anchorMatch = anchor
        ) {
            V9SeamVerification(seamContamProb = 0.82f, soupIndex = 0.12f, cutTriggered = true, reason = "seam_cut")
        }
        assertEquals(V9StitchStatus.REJECTED, rejected.status)
        assertNull(rejected.stitchedText)
        assertTrue(rejected.reason.contains("seam_verification_failed"))

        // Whole-chapter replacement path.
        val wholePlan = V9RepairPlan(V9RepairAction.WHOLE_CHAPTER_REPLACE, null, 0, "whole_wrong")
        val wholeAnchor = V9AnchorMatch(
            V9AlternateChapterCandidate("https://alt-whole.example", 60, "第60章", altParagraphs),
            anchorParaIndexInB = -1,
            anchorScore = 0.9
        )
        val wholeReplaced = stitcher.stitchAndVerify(
            primaryParagraphs = primary,
            repairPlan = wholePlan,
            alternateParagraphs = altParagraphs,
            anchorMatch = wholeAnchor
        ) {
            V9SeamVerification(seamContamProb = 0.04f, soupIndex = 0.03f, cutTriggered = false)
        }
        assertEquals(V9StitchStatus.REPLACED_WHOLE_CHAPTER, wholeReplaced.status)
        assertEquals(altParagraphs.joinToString("\n"), wholeReplaced.stitchedText)
    }

    @Test
    fun derivesStitcherConfigFromCalibratedModelThresholds() {
        val thresholds = V9ModelThresholds(
            soupProbThreshold = 0.90f,
            paraContamThreshold = 0.998f,
            midSpliceProbThreshold = 0.85f
        )
        val cfg = V9StitcherConfig.fromThresholds(thresholds)
        assertEquals(0.998f, cfg.paraContamThreshold, 1e-5f)
        assertEquals(0.50f, cfg.cleanPrefixMaxContamProb, 1e-5f)
        assertEquals(0.90f, cfg.soupTriggerThreshold, 1e-5f)
        assertEquals(0.70f, cfg.maxSeamContamProb, 1e-5f)
        assertEquals(0.75f, cfg.maxSeamSoupIndex, 1e-5f)

        val v10Cfg = V9StitcherConfig.fromThresholds(
            V9ModelThresholds(
                soupProbThreshold = 0.25f,
                paraContamThreshold = 0.96f,
                midSpliceProbThreshold = 0.85f
            )
        )
        assertEquals(0.96f, v10Cfg.paraContamThreshold, 1e-5f)
        assertEquals(0.50f, v10Cfg.cleanPrefixMaxContamProb, 1e-5f)
        assertEquals(0.45f, v10Cfg.soupTriggerThreshold, 1e-5f)
        assertEquals(0.70f, v10Cfg.maxSeamContamProb, 1e-5f)
        assertEquals(0.25f, v10Cfg.maxSeamSoupIndex, 1e-5f)
    }
}
