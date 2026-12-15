package com.ldp.reader.sourceengine.content.v8

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V8ValidationPlannerTest {
    private val planner = V8ValidationPlanner()

    @Test
    fun selectsBookMemoryForShortBookWhoseWholeCatalogIsTailRiskWindow() {
        val chapters = (0 until 97).map { index ->
            V8ValidationChapter(index = index, title = "第${index + 1}章 青灯照影")
        }

        val plan = planner.selectChapters(chapters) { position, _ ->
            storyContent(position)
        }

        assertEquals(97, plan.targetIndexes.size)
        assertEquals(V8ValidationPlanner.targetContextCount(97), plan.usableContext)
        assertEquals(V8ValidationPlanner.targetContextCount(97), plan.contextPositions.size)
        assertTrue(plan.contextPositions.all { position -> position in chapters.indices })
        assertTrue(plan.contextPositions.any { position -> position < 97 / 2 })
    }

    @Test
    fun keepsNonStoryTitlesOutOfTargetsAndContext() {
        val chapters = listOf(
            V8ValidationChapter(index = 0, title = "第一章 青灯照影"),
            V8ValidationChapter(index = 1, title = "第二章 山门夜雨"),
            V8ValidationChapter(index = 2, title = "请假条"),
            V8ValidationChapter(index = 3, title = "第三章 剑气入云"),
            V8ValidationChapter(index = 4, title = "第四章 石桥听雷"),
            V8ValidationChapter(index = 5, title = "第五章 古卷生尘"),
            V8ValidationChapter(index = 6, title = "第六章 明月照庭"),
            V8ValidationChapter(index = 7, title = "第七章 云台问道"),
            V8ValidationChapter(index = 8, title = "第八章 松风过峡"),
            V8ValidationChapter(index = 9, title = "第九章 寒泉映剑"),
            V8ValidationChapter(index = 10, title = "第十章 夜渡青溪")
        )

        val plan = planner.selectChapters(chapters) { position, _ ->
            storyContent(position)
        }

        assertTrue(2 !in plan.targetIndexes)
        assertTrue(2 !in plan.contextIndexes)
    }

    @Test
    fun rejectsUnparseableCatalogRowsBeforeV8() {
        val chapters = (0 until 97).map { index ->
            val title = when (index) {
                52 -> "鹤守抄，真可笑！"
                else -> "第${index + 1}章 青灯照影"
            }
            V8ValidationChapter(index = index, title = title)
        }

        val plan = planner.selectChapters(chapters) { position, _ ->
            storyContent(position)
        }

        assertTrue(52 !in plan.targetIndexes)
        assertTrue(52 !in plan.contextIndexes)
        assertTrue(51 in plan.targetIndexes)
        assertTrue(53 in plan.targetIndexes)
    }

    @Test
    fun recognizesSectionAndNumericCatalogTitles() {
        assertTrue(V8CatalogTitleClassifier.isStoryChapterTitle("第一百二十二节 第一次试车"))
        assertTrue(V8CatalogTitleClassifier.isStoryChapterTitle("685、举国搜拿"))
        assertTrue(V8CatalogTitleClassifier.isStoryChapterTitle("第六十九章：膏黄仙人"))
        assertTrue(V8CatalogTitleClassifier.isStoryChapterTitle("【琼明神女录】（1-3）"))
        assertTrue(V8CatalogTitleClassifier.isStoryChapterTitle("【琼明神女录】（第4-6章）"))
        assertFalse(V8CatalogTitleClassifier.isStoryChapterTitle("鹤守抄，真可笑！"))
        assertTrue(V8CatalogTitleClassifier.isStoryChapterTitle("第一百四十五章 合作的请求（求月票）"))
        assertFalse(V8CatalogTitleClassifier.isStoryChapterTitle("第12章 求月票"))
        assertFalse(V8CatalogTitleClassifier.isStoryChapterTitle("求月票"))
        assertFalse(V8CatalogTitleClassifier.isStoryChapterTitle("第2283章 番外篇：聂无名10"))
        assertFalse(V8CatalogTitleClassifier.isStoryChapterTitle("第221章 番外一 玉珠"))
    }

    @Test
    fun expandsBadTailBackwardsUntilCleanBoundaryIsObserved() {
        val chapters = (0 until 1_107).map { index ->
            V8ValidationChapter(index, "第${index + 1}章 正文")
        }
        val plan = V8ValidationPlan(
            analysisPositions = emptyList(),
            targetPositions = chapters.indices.toSet(),
            contextPositions = emptySet(),
            targetIndexes = chapters.map { chapter -> chapter.index }.toSet(),
            contextIndexes = emptySet(),
            rolesByPosition = emptyMap(),
            rolesByChapterIndex = emptyMap(),
            usableContext = V8ValidationPlanner.MIN_USABLE_CONTEXT_CHAPTERS
        )
        val planner = V8ValidationPlanner()

        var current = planner.initialTargetIndexes(plan, chapters)
        var rounds = 0
        while (rounds < 20) {
            val marks = current.sorted().map { index ->
                mark(index, if (index >= 959) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)
            }
            val next = planner.expandedTargetIndexes(
                chapters = chapters,
                currentTargetIndexes = current,
                marks = marks
            )
            if (next == current) {
                break
            }
            current = next
            rounds++
        }

        assertTrue((951..959).all { index -> index in current })
        assertTrue("expected O(log N) boundary search targets, got ${current.size}", current.size <= 55)
    }

    @Test
    fun selectContextPositionsOnLargeBookUsesFrontAndMiddleAnchorsBelowHalfPlusFivePercent() {
        val chapters = (0 until 2_871).map { index ->
            V8ValidationChapter(index, "第${index + 1}章 正文")
        }
        val plan = V8ValidationPlanner().selectChapters(chapters) { position, _ ->
            storyContent(position)
        }

        assertEquals(V8ValidationPlanner.targetContextCount(2_871), plan.contextPositions.size)
        assertTrue(
            "expected all ${plan.contextPositions.size} anchors < 1580, got ${plan.contextPositions.sorted()}",
            plan.contextPositions.all { position -> position < 1_580 }
        )
    }

    @Test
    fun findCatalogTitleAnomalyPositionsDetectsOrdinalResetJumpAndDuplicate() {
        val chapters = (0 until 200).map { index ->
            val title = when (index) {
                25 -> "第26章 青羊观夜雨听剑声"
                in 120..124 -> "第${index - 119}章 新卷开启"
                150 -> "第999章 突然跳转"
                180 -> "第26章 青羊观夜雨听剑声"
                else -> "第${index + 1}章 正文"
            }
            V8ValidationChapter(index, title)
        }
        val anomalies = V8ValidationPlanner().findCatalogTitleAnomalyPositions(chapters, maxHints = 6)

        assertTrue("expected ordinal reset at 120, got $anomalies", 120 in anomalies)
        assertTrue("expected ordinal jump at 150, got $anomalies", 150 in anomalies)
        assertTrue("expected ordinal duplicate at 180, got $anomalies", 180 in anomalies)
        assertFalse("single jump recovery at 151 should not trigger false reset: $anomalies", 151 in anomalies)
    }

    @Test
    fun expandsFourHundredChapterBadTailWithinLogBudget() {
        val chapters = (0 until 1_107).map { index ->
            V8ValidationChapter(index, "第${index + 1}章 正文")
        }
        val planner = V8ValidationPlanner()
        val plan = V8ValidationPlan(
            analysisPositions = emptyList(),
            targetPositions = chapters.indices.toSet(),
            contextPositions = emptySet(),
            targetIndexes = chapters.map { chapter -> chapter.index }.toSet(),
            contextIndexes = emptySet(),
            rolesByPosition = emptyMap(),
            rolesByChapterIndex = emptyMap(),
            usableContext = V8ValidationPlanner.MIN_USABLE_CONTEXT_CHAPTERS
        )

        var current = planner.initialTargetIndexes(plan, chapters)
        var rounds = 0
        while (rounds < 20) {
            val marks = current.sorted().map { index ->
                mark(index, if (index >= 707) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)
            }
            val next = planner.expandedTargetIndexes(
                chapters = chapters,
                currentTargetIndexes = current,
                marks = marks
            )
            if (next == current) {
                break
            }
            current = next
            rounds++
        }

        assertTrue((699..707).all { index -> index in current })
        assertTrue("expected <= 55 targets for 400-ch bad tail, got ${current.size}", current.size <= 55)
    }

    @Test
    fun sparseCleanSampleDoesNotBlockBadClusterBacktracking() {
        val chapters = (0 until 107).map { index ->
            V8ValidationChapter(index, "第${index + 1}章 正文")
        }
        val planner = V8ValidationPlanner()
        val initial = setOf(42, 58, 74, 83, 91, 92, 93, 94, 95, 96, 98, 99, 100, 101, 102, 103, 104, 105, 106)

        val expanded = planner.expandedTargetIndexes(
            chapters = chapters,
            currentTargetIndexes = initial,
            marks = listOf(
                mark(74, V8ChapterMarkState.NORMAL),
                mark(83, V8ChapterMarkState.WRONG),
                mark(91, V8ChapterMarkState.WRONG)
            )
        )

        assertTrue(expanded.contains(78))
        assertTrue(expanded.contains(79))
        assertTrue(expanded.contains(80))
        assertTrue(expanded.contains(81))
        assertTrue(expanded.contains(82))
    }

    @Test
    fun isolatedNearTailBadSampleDoesNotExpand() {
        val chapters = (0 until 107).map { index ->
            V8ValidationChapter(index, "第${index + 1}章 正文")
        }
        val planner = V8ValidationPlanner()
        val initial = setOf(42, 58, 74, 83, 91, 92, 93, 94, 95, 96, 98, 99, 100, 101, 102, 103, 104, 105, 106)

        val expanded = planner.expandedTargetIndexes(
            chapters = chapters,
            currentTargetIndexes = initial,
            marks = listOf(
                mark(74, V8ChapterMarkState.NORMAL),
                mark(83, V8ChapterMarkState.NORMAL),
                mark(91, V8ChapterMarkState.WRONG)
            )
        )

        assertEquals(initial, expanded)
    }

    @Test
    fun v5CatalogTitleClassifierExcludesNonStoryWhileKeepingNumberedStoryChapters() {
        listOf(
            "番外 初雪",
            "番外1：风起",
            "外篇 银月",
            "外传 往事",
            "特别篇",
            "主角档案（银月版）",
            "人物档案",
            "角色介绍",
            "第一卷 作品相关：人物设定",
            "行会相关",
            "国器信息",
            "世界观",
            "境界划分",
            "内容简介",
            "转贴：升级表",
            "作者的话",
            "上架感言",
            "完本感言",
            "请假条",
            "求月票",
            "后记",
            "前言",
            "序言",
            "简介",
            "感言",
            "单章",
            "推书",
            "第五百九十一章 融合成功！【番外】",
            "第10章 番外：初雪",
            "第5章 请假",
            "第8章 单章",
            "第9章 感言",
            "第12章 求月票"
        ).forEach { nonStoryTitle ->
            assertFalse("expected non-story title to be rejected: $nonStoryTitle", V8CatalogTitleClassifier.isStoryChapterTitle(nonStoryTitle))
        }

        listOf(
            "第十章 终章之战",
            "第5章 序幕",
            "第一章 介绍对象",
            "第一百二十二节 第一次试车",
            "685、举国搜拿",
            "第六十九章：膏黄仙人",
            "楔子",
            "序章",
            "引子"
        ).forEach { storyTitle ->
            assertTrue("expected story title to be accepted: $storyTitle", V8CatalogTitleClassifier.isStoryChapterTitle(storyTitle))
        }

        assertFalse(V8CatalogTitleClassifier.isAnchorSafeTitle("引子"))
        assertFalse(V8CatalogTitleClassifier.isAnchorSafeTitle("楔子"))
        assertFalse(V8CatalogTitleClassifier.isAnchorSafeTitle("序章"))
        assertFalse(V8CatalogTitleClassifier.isAnchorSafeTitle("序幕"))
        assertFalse(V8CatalogTitleClassifier.isAnchorSafeTitle("终章"))
        assertFalse(V8CatalogTitleClassifier.isAnchorSafeTitle("尾声"))
        assertFalse(V8CatalogTitleClassifier.isAnchorSafeTitle("第0章 序章"))
        assertFalse(V8CatalogTitleClassifier.isAnchorSafeTitle("第5章 序幕"))
        assertTrue(V8CatalogTitleClassifier.isAnchorSafeTitle("第十章 终章之战"))
        assertTrue(V8CatalogTitleClassifier.isAnchorSafeTitle("第一章 介绍对象"))
    }

    @Test
    fun v5PlannerPrefersAnchorSafeTitlesWithAdaptivePrologueSkipAndBoundedProbes() {
        val chapters = (0 until 220).map { index ->
            val title = when (index) {
                0 -> "楔子"
                1 -> "序章：初遇"
                2 -> "序幕"
                in 3..4 -> "第${index}章 序曲"
                else -> "第${index + 1}章 正文"
            }
            V8ValidationChapter(index, title)
        }
        var probes = 0
        val plan = planner.selectChapters(chapters) { position, _ ->
            probes += 1
            storyContent(position)
        }

        assertEquals(12, plan.usableContext)
        assertTrue("expected probe budget <= 64, got $probes", probes <= 64)
        assertTrue("expected prologue positions 0..4 skipped, got ${plan.contextPositions.sorted()}", plan.contextPositions.all { it >= 5 })

        val shortMixedChapters = listOf(
            V8ValidationChapter(0, "楔子"),
            V8ValidationChapter(1, "序章"),
            V8ValidationChapter(2, "第一章 启程"),
            V8ValidationChapter(3, "第二章 山门"),
            V8ValidationChapter(4, "第三章 问道"),
            V8ValidationChapter(5, "第四章 古阵"),
            V8ValidationChapter(6, "第五章 归途"),
            V8ValidationChapter(7, "第六章 余波"),
            V8ValidationChapter(8, "尾声"),
            V8ValidationChapter(9, "终章")
        )
        val shortPlan = planner.selectChapters(shortMixedChapters) { position, _ -> storyContent(position) }
        assertEquals(V8ValidationPlanner.MIN_USABLE_CONTEXT_CHAPTERS, shortPlan.usableContext)
        assertTrue((2..7).all { it in shortPlan.contextPositions })
    }

    @Test
    fun isolatedEarlyBadSampleDoesNotDriveTailExpansion() {
        val chapters = (0 until 95).map { index ->
            V8ValidationChapter(index, "第${index + 1}章 正文")
        }
        val planner = V8ValidationPlanner()
        val initial = setOf(
            31, 47, 63, 71,
            79, 80, 81, 82, 83, 84, 85, 86,
            87, 88, 89, 90, 91, 92, 93, 94
        )

        val expanded = planner.expandedTargetIndexes(
            chapters = chapters,
            currentTargetIndexes = initial,
            marks = listOf(
                mark(31, V8ChapterMarkState.WRONG),
                mark(47, V8ChapterMarkState.NORMAL),
                mark(71, V8ChapterMarkState.WRONG)
            ) + (79..94).map { index -> mark(index, V8ChapterMarkState.WRONG) }
        )

        assertFalse(expanded.contains(7))
        assertTrue(expanded.contains(39))
        assertTrue(expanded.contains(69))
    }

    @Test
    fun isolatedNonTailBadSampleDoesNotExpand() {
        val chapters = (0 until 95).map { index ->
            V8ValidationChapter(index, "第${index + 1}章 正文")
        }
        val planner = V8ValidationPlanner()
        val initial = setOf(31, 47, 63, 71, 79, 80, 81, 82, 83, 84, 85, 86, 87, 88, 89, 90, 91, 92, 93, 94)

        val expanded = planner.expandedTargetIndexes(
            chapters = chapters,
            currentTargetIndexes = initial,
            marks = listOf(
                mark(31, V8ChapterMarkState.WRONG),
                mark(47, V8ChapterMarkState.NORMAL),
                mark(63, V8ChapterMarkState.NORMAL),
                mark(71, V8ChapterMarkState.NORMAL)
            )
        )

        assertEquals(initial, expanded)
    }

    @Test
    fun primaryContextCandidatePositionsMatchesInitialProbedPositions() {
        val chapters = (0 until 120).map { index ->
            V8ValidationChapter(index = index, title = "第${index + 1}章 正文")
        }
        val probed = ArrayList<Int>()
        val plan = planner.selectChapters(chapters) { position, _ ->
            probed.add(position)
            storyContent(position)
        }
        val candidates = planner.primaryContextCandidatePositions(chapters)

        assertEquals(V8ValidationPlanner.targetContextCount(120), candidates.size)
        assertEquals(candidates, probed)
        assertEquals(candidates.toSet(), plan.contextPositions)
    }

    @Test
    fun allowsUnnumberedFinalChaptersUnlessExplicitNonStoryTitle() {
        val chapters = (0 until 30).map { idx ->
            val title = when (idx) {
                12 -> "无题测试"
                28 -> "请假"
                29 -> "不好说"
                else -> "第${idx + 1}章 青灯照影"
            }
            V8ValidationChapter(index = idx, title = title)
        }
        val plan = planner.selectChapters(chapters) { pos, _ -> storyContent(pos) }
        assertTrue("middle unnumbered title must still be excluded", 12 !in plan.targetIndexes)
        assertTrue("explicit final non-story title '请假' must stay excluded", 28 !in plan.targetIndexes)
        assertTrue("non-excluded unnumbered final chapter '不好说' must be scanned", 29 in plan.targetIndexes)
        assertTrue("non-excluded unnumbered final chapter must never be an anchor", 29 !in plan.contextIndexes)
    }

    @Test
    fun rejectsDateRevisionLogsAndRecognizesColonBareIntegerAndOrdinalTitles() {
        assertFalse(V8CatalogTitleClassifier.isStoryChapterTitle("8.28修改进度"))
        assertTrue(V8CatalogTitleClassifier.isExplicitNonStoryTitle("8.28修改进度"))
        assertFalse(V8CatalogTitleClassifier.isStoryChapterTitle("9.22修文说明"))
        assertTrue(V8CatalogTitleClassifier.isExplicitNonStoryTitle("9.22修文说明"))
        assertFalse(V8CatalogTitleClassifier.isStoryChapterTitle("10.1请假"))
        assertTrue(V8CatalogTitleClassifier.isExplicitNonStoryTitle("10.1请假"))
        assertFalse(V8CatalogTitleClassifier.isStoryChapterTitle("第二章写不完了，请假"))
        assertTrue(V8CatalogTitleClassifier.isExplicitNonStoryTitle("第二章写不完了，请假"))

        assertTrue(V8CatalogTitleClassifier.isStoryChapterTitle("12: 风起"))
        assertTrue(V8CatalogTitleClassifier.isAnchorSafeTitle("12: 风起"))
        assertTrue(V8CatalogTitleClassifier.isStoryChapterTitle("12：夜雨"))
        assertTrue(V8CatalogTitleClassifier.isAnchorSafeTitle("12：夜雨"))
        assertTrue(V8CatalogTitleClassifier.isStoryChapterTitle("42"))
        assertTrue(V8CatalogTitleClassifier.isAnchorSafeTitle("42"))
        assertFalse(V8CatalogTitleClassifier.isStoryChapterTitle("0"))
        assertTrue(V8CatalogTitleClassifier.isStoryChapterTitle("第九十八"))
        assertTrue(V8CatalogTitleClassifier.isAnchorSafeTitle("第九十八"))
        assertFalse(V8CatalogTitleClassifier.isStoryChapterTitle("一二三"))
    }

    @Test
    fun fallsBackToNonExcludedTitlesOnPoeticCatalogWithoutInvertingContextToTail() {
        val chapters = (0 until 60).map { idx ->
            val title = when (idx) {
                0 -> "楔子"
                12 -> "请假条"
                58 -> "8.28修改进度"
                59 -> "尾声"
                else -> "暮雨第${idx}幕"
            }
            V8ValidationChapter(index = idx, title = title)
        }

        val flags = V8CatalogTitleClassifier.filterStoryChaptersWithFallback(chapters.map { it.title })
        assertTrue(flags[0])
        assertTrue(flags[5])
        assertFalse(flags[12])
        assertFalse(flags[58])
        assertTrue(flags[59])

        val plan = planner.selectChapters(chapters) { pos, _ -> storyContent(pos) }
        assertEquals(V8ValidationPlanner.targetContextCount(60), plan.usableContext)
        assertFalse(12 in plan.targetIndexes)
        assertFalse(58 in plan.targetIndexes)
        assertTrue(5 in plan.targetIndexes)
        assertTrue(plan.contextPositions.all { pos -> pos in 1 until 36 && pos != 12 })
    }

    @Test
    fun selectContextPositionsPrefersThreeHundredPlusCharsAndBackfillsWhenFewerThanEight() {
        val shortStory = "林渊推开青石门步入山谷，风声穿过古松带来微凉夜意，远处钟声悠然传来。\n".repeat(6).trim()
        assertTrue(shortStory.length in 180..299)
        val longStory = storyContent(1)
        assertTrue(longStory.length >= 300)

        val mixedChapters = (0 until 30).map { idx ->
            V8ValidationChapter(index = idx, title = "第${idx + 1}章 正文")
        }
        val mixedPlan = planner.selectChapters(mixedChapters) { pos, _ ->
            if (pos < 8) shortStory else longStory
        }
        assertEquals(V8ValidationPlanner.MIN_USABLE_CONTEXT_CHAPTERS, mixedPlan.usableContext)
        assertTrue(
            "expected all >= 8 anchors from >= 300-char chapters, got ${mixedPlan.contextPositions.sorted()}",
            mixedPlan.contextPositions.all { pos -> pos >= 8 }
        )

        val mostlyShortChapters = (0 until 12).map { idx ->
            V8ValidationChapter(index = idx, title = "第${idx + 1}章 正文")
        }
        val backfillPlan = planner.selectChapters(mostlyShortChapters) { pos, _ ->
            if (pos < 4) longStory else shortStory
        }
        assertEquals(V8ValidationPlanner.MIN_USABLE_CONTEXT_CHAPTERS, backfillPlan.usableContext)
        assertTrue((0 until 4).all { pos -> pos in backfillPlan.contextPositions })
    }

    @Test
    fun expandedTargetIndexesIncludesSuspectRecheckAndUnguardedSingleBadClusterWhileExcludingNonStory() {
        assertFalse(V8ChapterMarkState.NON_STORY.isBadForTail)
        assertTrue(V8ChapterMarkState.WRONG.isBadForTail)
        assertTrue(V8ChapterMarkState.BAD_EXTRACTION.isBadForTail)

        val chapters = (0 until 107).map { index ->
            V8ValidationChapter(index, "第${index + 1}章 正文")
        }
        val initial = setOf(42, 58, 74, 83, 91, 92, 93, 94, 95, 96, 98, 99, 100, 101, 102, 103, 104, 105, 106)

        val suspectMark91 = mark(91, V8ChapterMarkState.INCONCLUSIVE).copy(
            suggestionState = V8NovelStateOutputType.UNCERTAIN,
            action = V8CleanAction.KEEP,
            reasons = listOf("v8 status=${V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED} type=${V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT} offset=null")
        )
        val expandedFromSingleSuspect = planner.expandedTargetIndexes(
            chapters = chapters,
            currentTargetIndexes = initial,
            marks = listOf(
                mark(74, V8ChapterMarkState.NORMAL),
                suspectMark91
            )
        )
        assertTrue("expected single unguarded SUSPECT_RECHECK_REQUIRED to expand, got $expandedFromSingleSuspect", expandedFromSingleSuspect.size > initial.size)
        assertTrue(82 in expandedFromSingleSuspect)

        val expandedFromNonStoryOnly = planner.expandedTargetIndexes(
            chapters = chapters,
            currentTargetIndexes = initial,
            marks = listOf(
                mark(74, V8ChapterMarkState.NORMAL),
                mark(91, V8ChapterMarkState.NON_STORY)
            )
        )
        assertEquals(initial, expandedFromNonStoryOnly)
    }

    private fun mark(index: Int, state: V8ChapterMarkState): V8ChapterMarkResult {
        return V8ChapterMarkResult(
            chapterIndex = index,
            chapterTitle = "第${index + 1}章",
            state = state,
            confidence = 0.9,
            qualityType = null,
            suggestionState = V8NovelStateOutputType.NORMAL,
            action = V8CleanAction.KEEP,
            reasons = emptyList()
        )
    }

    private fun storyContent(seed: Int): String {
        return buildString {
            repeat(12) { round ->
                append("沈青提着青铜灯穿过雨后的山门，石阶旁的灵泉映出第")
                append(seed + round)
                append("道剑痕。")
                append("白长老把旧卷摊在案上，提醒众弟子今夜云台法阵不可有失。")
                append("远处钟声渐沉，竹林深处的飞剑传来细微震鸣。")
            }
        }
    }
}
