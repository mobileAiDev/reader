package com.ldp.reader.sourceengine.content.v8

import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8CleanAction
import com.ldp.reader.sourceengine.content.v8.V8NovelStateOutputType
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8DiagnosticSink
import com.ldp.reader.sourceengine.content.v8.V8SparseSemanticModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V8SourceChapterValidatorTest {
    private val validator = V8SourceChapterValidator(
        semanticModel = V8SparseSemanticModel(),
        config = V8PsbmtConfig(
            minLowThreshold = 0.015,
            maxLowThreshold = 0.055,
            lowThresholdMinDrop = 0.02,
            normalThresholdMinDrop = 0.01,
            minNormalThresholdGap = 0.01,
            futureRescueThreshold = 0.08,
            tailClusterFutureThreshold = 0.12
        )
    )

    @Test
    fun mapsSparseSuspectPollutionToInconclusive() {
        val book = bookChapters()
        val current = storyText(book[3]).take(136) + storyText(foreignChapter()).drop(30)
        val diagnostics = ArrayList<String>()

        val result = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-a",
                chapters = listOf(
                    V8ChapterInput(0, "第一章", storyText(book[0])),
                    V8ChapterInput(1, "第二章", storyText(book[1])),
                    V8ChapterInput(2, "第三章", storyText(book[2])),
                    V8ChapterInput(3, "第四章", current),
                    V8ChapterInput(4, "第五章", storyText(book[4]))
                ),
                markableChapterIndexes = setOf(3),
                contextChapterIndexes = setOf(0, 1, 2),
                diagnosticSink = V8DiagnosticSink { line -> diagnostics.add(line) }
            )
        )

        assertEquals(1, result.marks.size)
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, result.marks.single().state)
        assertEquals(4, result.latestObservedOrdinal)
        assertEquals(null, result.firstBadTailOrdinal)
        assertTrue(diagnostics.any { line -> line.startsWith("v8.mark.finish ") })
    }

    @Test
    fun keepsSameBookChapterNormal() {
        val book = bookChapters()

        val result = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-a",
                chapters = listOf(
                    V8ChapterInput(0, "第一章", storyText(book[0])),
                    V8ChapterInput(1, "第二章", storyText(book[1])),
                    V8ChapterInput(2, "第三章", storyText(book[2])),
                    V8ChapterInput(3, "第四章", storyText(book[3])),
                    V8ChapterInput(4, "第五章", storyText(book[4]))
                ),
                markableChapterIndexes = setOf(3),
                contextChapterIndexes = setOf(0, 1, 2)
            )
        )

        assertEquals(V8ChapterMarkState.NORMAL, result.marks.single().state)
        assertEquals(4, result.latestObservedOrdinal)
        assertEquals(4, result.latestNormalOrdinal)
        assertEquals(null, result.firstBadTailOrdinal)
    }

    @Test
    fun returnsInconclusiveWhenPreviousContextIsMissing() {
        val book = bookChapters()

        val result = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-a",
                chapters = listOf(
                    V8ChapterInput(3, "第四章", storyText(book[3])),
                    V8ChapterInput(4, "第五章", storyText(book[4]))
                ),
                markableChapterIndexes = setOf(3)
            )
        )

        assertEquals(V8ChapterMarkState.INCONCLUSIVE, result.marks.single().state)
        assertEquals(4, result.latestObservedOrdinal)
        assertEquals(0, result.latestNormalOrdinal)
        assertEquals(null, result.firstBadTailOrdinal)
    }

    @Test
    fun reportsEarliestCredibleBadTailBoundary() {
        val result = V8SourceRunResult(
            title = "尾部探针",
            author = "test",
            sourceKey = "source-a",
            marks = (755..762).map { index -> mark(index, V8ChapterMarkState.NORMAL) } +
                listOf(
                    mark(763, V8ChapterMarkState.WRONG),
                    mark(764, V8ChapterMarkState.WRONG),
                    mark(765, V8ChapterMarkState.WRONG)
                ),
            planningMarks = emptyList()
        )

        assertEquals(764, result.firstBadTailOrdinal)
    }

    @Test
    fun isolatedBadChapterDoesNotPoisonLaterNormalChapter() {
        val book = bookChapters()
        val badTail = "今天请假，明天恢复更新。感谢大家，求月票。"

        val result = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-a",
                chapters = listOf(
                    V8ChapterInput(0, "第一章", storyText(book[0])),
                    V8ChapterInput(1, "第二章", storyText(book[1])),
                    V8ChapterInput(2, "第三章", storyText(book[2])),
                    V8ChapterInput(3, "请假一天", badTail),
                    V8ChapterInput(4, "第五章", storyText(book[3])),
                    V8ChapterInput(5, "第六章", storyText(book[4]))
                ),
                markableChapterIndexes = setOf(3, 4),
                contextChapterIndexes = setOf(0, 1, 2)
            )
        )

        val brief = result.marks.joinToString("\n") { mark -> "${mark.chapterIndex} ${mark.state} ${mark.reasons}" }
        assertEquals(brief, V8ChapterMarkState.NON_STORY, result.marks[0].state)
        assertEquals(brief, V8ChapterMarkState.NORMAL, result.marks[1].state)
    }

    @Test
    fun contentQualityForeignWarningDoesNotBypassPsbmt() {
        val book = bookChapters()
        val current = storyText(book[3])

        val result = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-a",
                chapters = listOf(
                    V8ChapterInput(0, "第一章", storyText(book[0])),
                    V8ChapterInput(1, "第二章", storyText(book[1])),
                    V8ChapterInput(2, "第三章", storyText(book[2])),
                    V8ChapterInput(
                        3,
                        "第四章",
                        current,
                        V8ContentQualitySignal(
                            qualityScore = 30,
                            coherenceScore = 0,
                            cleanedLength = current.length,
                            warnings = listOf("content-may-belong-to-other-book")
                        )
                    )
                ),
                markableChapterIndexes = setOf(3),
                contextChapterIndexes = setOf(0, 1, 2)
            )
        )

        assertEquals(V8ChapterMarkState.NORMAL, result.marks.single().state)
    }

    @Test
    fun contentQualityCoherenceWarningDoesNotBypassPsbmt() {
        val book = bookChapters()
        val current = storyText(book[3])

        val result = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-a",
                chapters = listOf(
                    V8ChapterInput(0, "第一章", storyText(book[0])),
                    V8ChapterInput(1, "第二章", storyText(book[1])),
                    V8ChapterInput(2, "第三章", storyText(book[2])),
                    V8ChapterInput(
                        3,
                        "第四章",
                        current,
                        V8ContentQualitySignal(
                            qualityScore = 80,
                            coherenceScore = 80,
                            cleanedLength = current.length,
                            warnings = listOf("content-coherence-warning")
                        )
                    )
                ),
                markableChapterIndexes = setOf(3),
                contextChapterIndexes = setOf(0, 1, 2)
            )
        )

        assertEquals(V8ChapterMarkState.NORMAL, result.marks.single().state)
    }

    @Test
    fun targetChaptersDoNotBecomeReferenceForLaterTargetsInSameRun() {
        val book = bookChapters()
        val recorder = RecordingSemanticModel()
        val validator = V8SourceChapterValidator(
            semanticModel = recorder,
            config = V8PsbmtConfig(
                minLowThreshold = 0.015,
                maxLowThreshold = 0.055,
                lowThresholdMinDrop = 0.02,
                normalThresholdMinDrop = 0.01,
                minNormalThresholdGap = 0.01,
                futureRescueThreshold = 0.08,
                tailClusterFutureThreshold = 0.12
            )
        )

        val result = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-a",
                chapters = listOf(
                    V8ChapterInput(0, "第一章", storyText(book[0])),
                    V8ChapterInput(1, "第二章", storyText(book[1])),
                    V8ChapterInput(2, "第三章", storyText(book[2])),
                    V8ChapterInput(3, "第四章", storyText(book[3])),
                    V8ChapterInput(4, "第五章", storyText(book[4]))
                ),
                markableChapterIndexes = setOf(3, 4),
                contextChapterIndexes = setOf(0, 1, 2)
            )
        )

        val brief = result.marks.joinToString("\n") { mark -> "${mark.chapterIndex} ${mark.state}" }
        assertEquals(brief, V8ChapterMarkState.NORMAL, result.marks[0].state)
        assertEquals(2, recorder.calls.size)
        assertTrue(recorder.calls[1].referenceTexts.any { text -> text.contains("顾南衣推开武馆后门") })
        assertTrue(recorder.calls[1].referenceTexts.any { text -> text.contains("顾南衣收住呼吸") })
        assertTrue(recorder.calls[1].referenceTexts.any { text -> text.contains("三江盟客人坐在武馆正堂") })
        assertTrue(recorder.calls[1].referenceTexts.none { text -> text.contains("雨声忽然变急") })
    }

    @Test
    fun exactDetectorInputCacheReusesComputationButContentChangeInvalidatesIt() {
        val book = bookChapters()
        val recorder = RecordingSemanticModel()
        val validator = V8SourceChapterValidator(
            semanticModel = recorder,
            config = V8PsbmtConfig(
                minLowThreshold = 0.015,
                maxLowThreshold = 0.055,
                lowThresholdMinDrop = 0.02,
                normalThresholdMinDrop = 0.01,
                minNormalThresholdGap = 0.01,
                futureRescueThreshold = 0.08,
                tailClusterFutureThreshold = 0.12
            )
        )
        val diagnostics = ArrayList<String>()
        val request = V8SourceRunRequest(
            title = "武馆旧案",
            author = "test",
            sourceKey = "source-a",
            chapters = listOf(
                V8ChapterInput(0, "第一章", storyText(book[0])),
                V8ChapterInput(1, "第二章", storyText(book[1])),
                V8ChapterInput(2, "第三章", storyText(book[2])),
                V8ChapterInput(3, "第四章", storyText(book[3])),
                V8ChapterInput(4, "第五章", storyText(book[4]))
            ),
            markableChapterIndexes = setOf(3),
            contextChapterIndexes = setOf(0, 1, 2),
            diagnosticSink = V8DiagnosticSink { line -> diagnostics.add(line) }
        )

        val first = validator.validate(request)
        assertEquals(1, recorder.calls.size)
        val second = validator.validate(request)

        assertEquals(first.marks.map { mark -> mark.chapterIndex to mark.state }, second.marks.map { mark -> mark.chapterIndex to mark.state })
        assertEquals(1, recorder.calls.size)
        assertTrue(diagnostics.any { line -> line.contains("detectorCacheHits=1") })

        val changedRequest = request.copy(
            chapters = request.chapters.map { chapter ->
                if (chapter.index == 3) {
                    chapter.copy(content = chapter.content + "顾南衣又把残谱翻到最后一页，确认墨迹仍未干透。")
                } else {
                    chapter
                }
            }
        )
        validator.validate(changedRequest)

        assertEquals(2, recorder.calls.size)
    }

    @Test
    fun frontChapterValidationIncludesBidirectionalContextAnchorsAndStaysNormal() {
        val book = bookChapters()
        val recorder = RecordingSemanticModel()
        val validator = V8SourceChapterValidator(
            semanticModel = recorder,
            config = V8PsbmtConfig(
                minLowThreshold = 0.015,
                maxLowThreshold = 0.055,
                lowThresholdMinDrop = 0.02,
                normalThresholdMinDrop = 0.01,
                minNormalThresholdGap = 0.01,
                futureRescueThreshold = 0.08,
                tailClusterFutureThreshold = 0.12
            )
        )
        val chapters = (0 until 45).map { index ->
            val variant = "第${index + 1}节北境风声渐起，顾南衣与沈听澜沿着石阶继续前行。"
            V8ChapterInput(index, "第${index + 1}章", storyText(book[index % book.size] + variant))
        }
        val result = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-bi",
                chapters = chapters,
                markableChapterIndexes = setOf(1),
                contextChapterIndexes = setOf(0, 20, 40)
            )
        )

        assertEquals(V8ChapterMarkState.NORMAL, result.marks.single { it.chapterIndex == 1 }.state)
        assertTrue(recorder.calls.isNotEmpty())
        val refs = recorder.calls.last().referenceTexts
        assertTrue(refs.any { it.contains("第21节北境风声渐起") })
        assertTrue(refs.any { it.contains("第41节北境风声渐起") })
    }

    @Test
    fun detectsExactFullDuplicateAndDuplicateSuffixWithDifferentPrefix() {
        val book = bookChapters()
        val validator = V8SourceChapterValidator(
            semanticModel = V8SparseSemanticModel(),
            config = V8PsbmtConfig(
                minLowThreshold = 0.015,
                maxLowThreshold = 0.055,
                lowThresholdMinDrop = 0.02,
                normalThresholdMinDrop = 0.01,
                minNormalThresholdGap = 0.01,
                futureRescueThreshold = 0.08,
                tailClusterFutureThreshold = 0.12
            )
        )
        val sharedSuffix = nonRepeatingProse(seed = 70, sentenceCount = 24)
        val dupTargetBody = nonRepeatingProse(seed = 10, sentenceCount = 24) + sharedSuffix
        val chapters = (0 until 12).map { index ->
            val content = when (index) {
                2 -> dupTargetBody
                10 -> dupTargetBody
                11 -> nonRepeatingProse(seed = 90, sentenceCount = 18) + sharedSuffix
                else -> storyText(book[index % book.size]) + "\n" + nonRepeatingProse(seed = 10 + index * 3, sentenceCount = 10)
            }
            V8ChapterInput(index, "第${index + 1}章", content)
        }
        assertTrue(v8RepeatedNgramRatio(dupTargetBody.take(2_000)) < 0.35)
        val result = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-dup",
                chapters = chapters,
                markableChapterIndexes = setOf(8, 9, 10, 11),
                contextChapterIndexes = setOf(0, 1, 2, 3, 4)
            )
        )

        assertEquals(V8ChapterMarkState.NORMAL, result.marks.single { it.chapterIndex == 8 }.state)
        assertEquals(V8ChapterMarkState.WRONG, result.marks.single { it.chapterIndex == 10 }.state)
        assertEquals(V8ChapterMarkState.WRONG, result.marks.single { it.chapterIndex == 11 }.state)
    }

    @Test
    fun safeCoOccurrenceBridgeRecognizesRecurringAllyInSameRegion() {
        val book = bookChapters()
        val validator = V8SourceChapterValidator(
            semanticModel = V8SparseSemanticModel(),
            config = V8PsbmtConfig(
                minLowThreshold = 0.015,
                maxLowThreshold = 0.055,
                lowThresholdMinDrop = 0.02,
                normalThresholdMinDrop = 0.01,
                minNormalThresholdGap = 0.01,
                futureRescueThreshold = 0.08,
                tailClusterFutureThreshold = 0.12
            )
        )
        val allySentences = (book[1] + book[2] + book[3]).map { sentence ->
            sentence.replace("顾南衣", "苏青崖").replace("沈听澜", "苏青崖").replace("老掌柜", "苏青崖")
        }
        val chapters = (0 until 12).map { index ->
            val text = when {
                index < 5 -> storyText(book[index])
                index in 5..8 -> buildString {
                    repeat(6) { round ->
                        append("顾南衣推开武馆后门，苏青崖沉声道三江盟伏虎劲残谱已送往黑水寨。")
                        append("沈听澜抱着刀匣站在廊下，苏青崖皱眉察看北境药材与旧铜钱第").append(round).append("页。")
                    }
                }
                else -> storyText(allySentences.subList((index - 9) * 2, (index - 9) * 2 + 5))
            }
            V8ChapterInput(index, "第${index + 1}章", text)
        }
        val result = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-bridge",
                chapters = chapters,
                markableChapterIndexes = (5..11).toSet(),
                contextChapterIndexes = setOf(0, 1, 2, 3, 4)
            )
        )

        assertEquals(V8ChapterMarkState.NORMAL, result.marks.single { it.chapterIndex == 11 }.state)
    }

    @Test
    fun tailClusterRefinementRescuesSplicedOrZeroCastHoleSurroundedByWrongChapters() {
        val book = bookChapters()
        val validator = V8SourceChapterValidator(
            semanticModel = V8SparseSemanticModel(),
            config = V8PsbmtConfig(
                minLowThreshold = 0.015,
                maxLowThreshold = 0.055,
                lowThresholdMinDrop = 0.02,
                normalThresholdMinDrop = 0.01,
                minNormalThresholdGap = 0.01,
                futureRescueThreshold = 0.08,
                tailClusterFutureThreshold = 0.12
            )
        )
        val foreignBase = richUniqueProse(offset = 1_200, count = 24, castLead = "韩砚", foreign = true)
        val holeChapter = richUniqueProse(offset = 1_500, count = 12, castLead = "老掌柜") +
            richUniqueProse(offset = 1_600, count = 16, castLead = "韩砚", foreign = true)
        val chapters = (0 until 16).map { index ->
            val text = when {
                index <= 10 -> storyText(book[index % book.size])
                index == 13 -> holeChapter
                else -> foreignBase + richUniqueProse(offset = 1_300 + index * 20, count = 10, castLead = "阿诺", foreign = true)
            }
            V8ChapterInput(index, "第${index + 1}章", text)
        }
        val result = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-hole",
                chapters = chapters,
                markableChapterIndexes = (5..15).toSet(),
                contextChapterIndexes = setOf(0, 1, 2, 3, 4)
            )
        )

        assertEquals(V8ChapterMarkState.NORMAL, result.marks.single { it.chapterIndex == 10 }.state)
        assertEquals(V8ChapterMarkState.WRONG, result.marks.single { it.chapterIndex == 11 }.state)
        assertEquals(V8ChapterMarkState.WRONG, result.marks.single { it.chapterIndex == 12 }.state)
        assertEquals(V8ChapterMarkState.WRONG, result.marks.single { it.chapterIndex == 13 }.state)
        assertEquals(V8ChapterMarkState.WRONG, result.marks.single { it.chapterIndex == 14 }.state)
        assertEquals(V8ChapterMarkState.WRONG, result.marks.single { it.chapterIndex == 15 }.state)
    }

    @Test
    fun trailingAuthorNoteEssayIsStrippedWithoutTrippingWrongOrNoiseGateAndPreservesEmbeddedSplice() {
        val book = bookChapters()
        val validator = V8SourceChapterValidator(
            semanticModel = V8SparseSemanticModel(),
            config = V8PsbmtConfig(
                minLowThreshold = 0.015,
                maxLowThreshold = 0.055,
                lowThresholdMinDrop = 0.02,
                normalThresholdMinDrop = 0.01,
                minNormalThresholdGap = 0.01,
                futureRescueThreshold = 0.08,
                tailClusterFutureThreshold = 0.12,
                minDualWrongSemanticMedian = 0.02
            )
        )
        fun ownChapter(seed: Int): String =
            book[seed % book.size].joinToString("\n") + "\n" +
                richUniqueProse(offset = seed * 11, count = 20, castLead = "顾南衣", foreign = false)

        val cleanWithLongNote = ownChapter(5) + "\n———————\n作者有话要说：\n" +
            richUniqueProse(offset = 3_100, count = 26, castLead = "笔者", foreign = true)
        val splicedAfterNote = ownChapter(4) +
            "\n———————\n作者有话要说：\n简短说明。\n第88章 异界风暴突袭\n" +
            richUniqueProse(offset = 1_800, count = 30, castLead = "韩砚", foreign = true)

        val chapters = (0 until 12).map { index ->
            val text = when (index) {
                7 -> cleanWithLongNote
                9 -> splicedAfterNote
                else -> ownChapter(index)
            }
            V8ChapterInput(index, "第${index + 1}章", text)
        }
        val result = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-author-note",
                chapters = chapters,
                markableChapterIndexes = (5..11).toSet(),
                contextChapterIndexes = setOf(0, 1, 2, 3, 4)
            )
        )

        val mark7 = result.marks.single { it.chapterIndex == 7 }
        val mark9 = result.marks.single { it.chapterIndex == 9 }
        assertEquals("expected ch7 NORMAL, got $mark7", V8ChapterMarkState.NORMAL, mark7.state)
        assertEquals("expected ch9 WRONG, got $mark9", V8ChapterMarkState.WRONG, mark9.state)
    }

    @Test
    fun bridgedRerunPreservesWrongToSuspectDowngradeOnIsolatedChapterWhilePromotingInsideSustainedBadTail() {
        val book = bookChapters()
        val refAngles = doubleArrayOf(0.30, 0.42, 0.54, 0.36, 0.48)
        val bandSemanticModel = object : V8SemanticModel {
            override fun build(
                referenceTexts: List<String>,
                currentText: String,
                futureTexts: List<String>,
                config: V8PsbmtConfig
            ): V8SemanticSpace {
                val windows = ArrayList<String>()
                val chapterIndexes = ArrayList<Int>()
                val refVectors = ArrayList<V8SparseVector>()
                fun vec(text: String, refIdx: Int?): V8SparseVector {
                    val angle = when {
                        text.contains("FOREIGN_END_MARKER") -> 1.65
                        text.contains("TARGET_BAND_MARKER") -> 1.05
                        refIdx != null -> refAngles[refIdx % refAngles.size]
                        else -> 0.42
                    }
                    return mapOf("d0" to kotlin.math.cos(angle), "d1" to kotlin.math.sin(angle))
                }
                referenceTexts.forEachIndexed { chIdx, ref ->
                    v8SlidingWindows(ref.take(5_000), config.windowSize, config.windowStride, config.minWindowChars).forEach { w ->
                        windows.add(w)
                        chapterIndexes.add(chIdx)
                        refVectors.add(vec(w, chIdx))
                    }
                }
                val idf = v8BuildIdf(
                    windows + v8SlidingWindows(currentText.take(2_800), config.windowSize, config.windowStride, config.minWindowChars),
                    config
                )
                return V8SemanticSpace(
                    referenceWindows = windows,
                    referenceVectors = refVectors,
                    idf = idf,
                    vectorizer = { w -> vec(w, null) },
                    config = config,
                    referenceWindowChapterIndexes = chapterIndexes.toIntArray()
                )
            }
        }
        val testValidator = V8SourceChapterValidator(
            semanticModel = bandSemanticModel,
            config = V8PsbmtConfig(
                minLowThreshold = 0.015,
                maxLowThreshold = 0.055,
                lowThresholdMinDrop = 0.02,
                normalThresholdMinDrop = 0.01,
                minNormalThresholdGap = 0.01,
                futureRescueThreshold = 0.08,
                tailClusterFutureThreshold = 0.12,
                maxFutureChapters = 0,
                minDualWrongSemanticMedian = 0.45
            )
        )
        val sharedPlainScene = "窗纸微温，檐角滴水，茶盏泛黄。"
        fun ownBaseChapter(seed: Int): String =
            book[seed % book.size].joinToString("\n") + "\n" +
                sharedPlainScene + "\n" +
                richUniqueProse(offset = seed * 11, count = 16, castLead = "顾南衣", foreign = false)

        // Chapters 5 & 6 cleanly bridge associated character "苏晚舟" via protagonist "顾南衣".
        val bridgeCleanA = ownBaseChapter(5) + "\n" +
            ("顾南衣看向前方说道：「苏晚舟你先去查看药库。」苏晚舟笑道：「顾南衣师兄放心，苏晚舟这就前往。」").repeat(3)
        val bridgeCleanB = ownBaseChapter(6) + "\n" +
            ("顾南衣在长廊停步对苏晚舟说道：「小心伏兵。」苏晚舟点头道：「苏晚舟早已备好信号。」").repeat(3)

        // Target chapter 8 omits base cast and shares zero WorldFingerprint terms with refs. Block 0 (~210 chars) carries
        // TARGET_BAND_MARKER (1/4 windows low semantic -> prefixBelongs=false, semanticLowRatio=0.25, semanticMedian=0.99);
        // remaining ~600 chars carry 3 clean semantic windows + bridged associate "苏晚舟" + ordinary 4-char overlaps:
        // Pass 1 (castZeroRel=1, logit~4.2) -> WRONG_CONFIRMED; Pass 2 (bridged 苏晚舟, logit~2.0 -> prob~0.88) -> SUSPECT!
        val bridgedSuspectBody = buildString {
            append("TARGET_BAND_MARKER 檐角滴水。寒夜霜风掠过荒凉戈壁，孤零零的泥墙外只剩干枯荆棘在沙地上来回滚动，")
            append("牧羊人熄灭炭盆里的最后一点火星，把羊皮袄裹紧肩头，仰望阴沉天幕下迟迟不肯消散的浓云与远山雪线，")
            append("远处砂砾被风卷起敲打着残破木栅，几只寒鸦掠过灰白地平线渐渐消失在低垂暮霭深处，")
            append("狂风呼啸着越过干涸盐沼，将残存的枯叶吹散到荒原尽头。")
            append("\n窗纸微温。苏晚舟把干瘪的水囊系回腰间，沿着龟裂河床缓缓向北行进，沿途只见风蚀砾石与废弃驼铃，")
            append("干燥的北风吹散沙丘表面的足印，远方干涸盐沼泛着惨淡微光，仿佛千万片碎裂云母散落在无人荒原之间，")
            append("行囊角落里那半枚旧木牌随步伐轻轻晃动，提醒他尽快赶在落日前穿过前方那片无人沙梁。")
            append("\n茶盏泛黄。荒草掩映的旧磨坊内积满尘埃，苏晚舟拨开蛛网检查木门插销，又仔细辨认石槽边缘留下的干涸印记，")
            append("暮色逐渐合拢四野，旅人坐在石坎旁掰开半块麦饼，静待夜风平息后继续赶路前往下一处干涸渡槽，")
            append("夜凉如水，远处沙丘轮廓在星光下静静起伏，风声穿行废墟之间发出低沉呜咽，旅人重新背起行囊踏上北行古路，")
            append("微弱星辉洒落在斑驳墙垣与裂石之间，苏晚舟借着天边清冷微光辨明方向，一步一步走入苍茫夜色深处。")
        }

        val foreignTail = (0..3).map { k ->
            buildString {
                repeat(4) { lineIdx ->
                    append("FOREIGN_END_MARKER ")
                    append(richUniqueProse(offset = 5_000 + k * 700 + lineIdx * 90, count = 6, castLead = "韩砚", foreign = true))
                    append("\n")
                }
            }
        }

        val isolatedChapters = (0..15).map { idx ->
            val content = when (idx) {
                5 -> bridgeCleanA
                6 -> bridgeCleanB
                11 -> bridgedSuspectBody
                else -> ownBaseChapter(idx)
            }
            V8ChapterInput(idx, "第${idx + 1}章", content)
        }
        val isolatedResult = testValidator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-bridge-suspect-isolated",
                chapters = isolatedChapters,
                markableChapterIndexes = (5..15).toSet(),
                contextChapterIndexes = setOf(0, 1, 2, 3, 4)
            )
        )
        val isolatedMark11 = isolatedResult.marks.single { it.chapterIndex == 11 }
        assertEquals("Expected isolated bridged chapter 11 downgraded WRONG -> INCONCLUSIVE, got=$isolatedMark11", V8ChapterMarkState.INCONCLUSIVE, isolatedMark11.state)
        assertEquals(V8NovelStateOutputType.UNCERTAIN, isolatedMark11.suggestionState)
        assertTrue("Expected v8 castBridged=true reason on ch11, got=${isolatedMark11.reasons}", isolatedMark11.reasons.any { it.contains("castBridged=true") })

        val badTailChapters = (0..15).map { idx ->
            val content = when {
                idx == 5 -> bridgeCleanA
                idx == 6 -> bridgeCleanB
                idx == 11 -> bridgedSuspectBody
                idx >= 12 -> foreignTail[idx - 12]
                else -> ownBaseChapter(idx)
            }
            V8ChapterInput(idx, "第${idx + 1}章", content)
        }
        val badTailResult = testValidator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-bridge-suspect-badtail",
                chapters = badTailChapters,
                markableChapterIndexes = (5..15).toSet(),
                contextChapterIndexes = setOf(0, 1, 2, 3, 4)
            )
        )
        val badTailMark11 = badTailResult.marks.single { it.chapterIndex == 11 }
        val tailSummary = badTailResult.marks.map { "${it.chapterIndex}:${it.state}:${it.reasons.firstOrNull().orEmpty()}" }
        assertEquals(
            "Expected bridged SUSPECT ch11 inside sustained bad tail 11..15 still promoted to WRONG, boundary=${badTailResult.firstBadTailOrdinal}, marks=$tailSummary, ch11=$badTailMark11",
            V8ChapterMarkState.WRONG,
            badTailMark11.state
        )
    }

    private fun nonRepeatingProse(seed: Int, sentenceCount: Int): String {
        val lexicon = "春夏秋冬风雨雷电霜雪雾露云霞虹霓日月星辰天地玄黄宇宙洪荒山川湖海江河溪涧松竹梅兰菊荷桃李梧桐杨柳" +
            "琴棋书画诗酒花茶剑戟刀枪弓矢矛盾钟鼓磬瑟笙箫笛筝青红紫绿蓝白黑灰金银铜铁玉石琉璃琥珀玛瑙翡翠" +
            "城郭楼台亭阁廊桥轩窗槛户庭院阶除南北东西高低远近明暗清浊轻重缓急喜怒哀乐悲欢离合"
        return buildString {
            append("顾南衣推开武馆后门，沈听澜抱着刀匣站在廊下。\n")
            for (i in 0 until sentenceCount) {
                val base = seed * 37 + i * 19
                for (j in 0 until 28) {
                    val idx = (base + j * (7 + (i % 5)) + j * j) % lexicon.length
                    append(lexicon[idx])
                }
                append("。\n")
            }
        }
    }

    private fun richUniqueProse(
        offset: Int,
        count: Int,
        castLead: String,
        foreign: Boolean = false
    ): String {
        val leads = if (foreign) {
            listOf(castLead, "舰队参谋", "巡逻机师", "观测员", "领航长", "机械师", "信号兵", "航道官", "侦察员", "工程兵", "护卫长")
        } else {
            listOf(castLead, "沈听澜", "三江盟管事", "老掌柜", "镖局趟子手", "山寺沙弥", "茶楼说书人", "铁匠铺学徒", "药堂大夫", "渡船老翁", "夜巡捕快")
        }
        val adj = if (foreign) {
            listOf("深蓝", "银白", "冰冷", "荒凉", "幽暗", "璀璨", "寂静", "浩瀚", "悬浮", "高耸", "破碎", "遥远", "沉重", "金属", "透明", "电磁", "量子", "脉冲", "轨道", "真空", "失重", "炽热", "漫长", "奇异", "微弱", "巨大", "微小", "倾斜", "旋转", "斑白", "崭新", "废旧", "漆黑")
        } else {
            listOf("潮湿", "昏黄", "古旧", "凛冽", "清脆", "沉稳", "斑驳", "幽深", "稀疏", "绵密", "苍茫", "低沉", "敏锐", "熟悉", "陌路", "急促", "微弱", "厚重", "陈年", "泛黄", "湿冷", "温暖", "孤零", "喧嚣", "安宁", "凌厉", "破败", "严密", "崎岖", "清凉", "晦暗", "陡峭", "荒僻")
        }
        val nouns = if (foreign) {
            listOf("星港", "战舰", "雷达", "舱门", "引擎", "通道", "光屏", "警报", "矿站", "殖民地", "宇航服", "反应堆", "跃迁点", "小行星", "防御塔", "巡逻艇", "脉冲炮", "推进器", "休眠舱", "全息图", "信号塔", "引力波", "空间站", "穿梭机", "蓄能池", "星图仪", "传感器", "气密门")
        } else {
            listOf("武馆", "青砖", "廊下", "丹田", "铜钟", "镖局", "火漆", "药材", "铜钱", "窗纸", "正堂", "茶盏", "后巷", "铜哨", "残谱", "破庙", "演武场", "竹林", "石阶", "剑匣", "灯笼", "驿站", "渡口", "马厩", "厢房", "药杵", "石碑", "木栏")
        }
        val verbs = if (foreign) {
            listOf("扫描", "校准", "启动", "锁定", "拦截", "检修", "观测", "演算", "警戒", "充能", "对接", "巡航", "破译", "撤离", "部署", "监测", "记录", "调整", "激活", "切换", "重启", "稳固", "测定", "分析", "追踪")
        } else {
            listOf("推开", "收住", "扣紧", "查验", "揣摩", "聆听", "翻阅", "拭去", "整理", "巡视", "拾起", "辨认", "护住", "敲响", "跨过", "驻足", "思索", "点头", "皱眉", "掸落", "摸索", "掀开", "拨开", "藏好", "递出")
        }
        val prepA = listOf("从", "在", "于", "沿", "自", "顺", "经", "越", "入", "向", "对", "望", "绕", "靠", "凭")
        val prepB = listOf("寻得", "见到", "察觉", "听闻", "记起", "触及", "换取", "核对", "留下", "藏起", "带走", "借来", "点亮", "解开", "封存")
        val weather = listOf("晨霜", "暮霭", "斜阳", "微风", "夜露", "薄雾", "残月", "惊雷", "骤雨", "寒星", "流云", "初雪", "晴昼", "浓云", "晚霞", "细雨", "清辉")
        val endings = listOf("而已", "未定", "可查", "无踪", "待续", "犹存", "难辨", "甚清", "已毕", "再议", "可寻", "如旧", "生寒")
        return buildString {
            for (i in 0 until count) {
                val a = offset + i * 17 + 5
                val b = offset * 3 + i * 23 + 11
                val c = offset * 7 + i * 31 + 19
                append(leads[(a + i) % leads.size])
                    .append(verbs[b % verbs.size])
                    .append(adj[c % adj.size])
                    .append(nouns[(a + b) % nouns.size])
                    .append("，")
                    .append(prepA[(b + c) % prepA.size])
                    .append(weather[(a * 2 + c) % weather.size])
                    .append(prepB[(a + b * 2) % prepB.size])
                    .append(adj[(b * 3 + i) % adj.size])
                    .append(nouns[(c * 5 + i * 2) % nouns.size])
                    .append("，且言")
                    .append(nouns[(a + c * 3 + 7) % nouns.size])
                    .append(endings[(a + b + c) % endings.size])
                    .append("。")
            }
        }
    }

    private fun storyText(sentences: List<String>): String {
        return buildString {
            repeat(10) { round ->
                sentences.forEach { sentence ->
                    append(sentence).append("第").append(round).append("轮。")
                }
            }
        }
    }

    private fun bookChapters(): List<List<String>> {
        return listOf(
            listOf(
                "顾南衣推开武馆后门，雨水顺着檐角落下，演武场上的青砖已经被拳劲震出细纹。",
                "沈听澜抱着刀匣站在廊下，提醒他今日擂台不同往常，三江盟的客人都在暗处观望。",
                "老掌柜翻出一卷泛黄拳谱，上面记着伏虎劲、碎玉步和当年北境一战的残缺注解。"
            ),
            listOf(
                "顾南衣收住呼吸，把气血压回丹田，等铜钟第三声响起才缓缓踏入雨幕。",
                "城西镖局送来的密信还带着火漆，信中只说黑水寨又劫了一批药材。",
                "沈听澜把刀匣扣紧，三江盟的暗号在窗纸上留下两道淡淡划痕。"
            ),
            listOf(
                "三江盟客人坐在武馆正堂，茶盏旁压着一枚黑水寨的旧铜钱。",
                "顾南衣看出铜钱边缘有伏虎劲留下的震纹，心里已经猜到来人目的。",
                "沈听澜低声提醒他，北境旧案和这枚铜钱之间恐怕还有一层牵连。"
            ),
            listOf(
                "雨声忽然变急，顾南衣听见后巷传来短促铜哨，正是三江盟约定的求援信号。",
                "沈听澜先一步推开窗，刀匣中寒光一闪，黑水寨的探子已经越过墙头。",
                "老掌柜没有出声，只把那卷伏虎劲残谱塞进顾南衣怀里。"
            ),
            listOf(
                "天亮以后，顾南衣和沈听澜在城外破庙会合，三江盟的人已经撤得干干净净。",
                "残谱上多出一行细字，指向北境雨夜里失踪的第二批药材。",
                "顾南衣知道黑水寨不会善罢甘休，便决定先回武馆稳住弟子。"
            )
        )
    }

    @Test
    fun strictCleanFastPathSkipsSemanticBuildWhenOwnProtagonistMatchesEveryZone() {
        val refs = (0 until 6).map { idx ->
            V8ChapterInput(idx, "第${idx + 1}章 演武风波", richCleanStory(seed = idx))
        }
        val target = V8ChapterInput(6, "第7章 破庙夜会", richCleanStory(seed = 6))
        val recorder = RecordingSemanticModel()
        val fastValidator = V8SourceChapterValidator(semanticModel = recorder)

        val result = fastValidator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "fast-clean",
                chapters = refs + target,
                markableChapterIndexes = setOf(6),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )

        val mark = result.marks.single()
        assertEquals(mark.reasons.joinToString("\n"), V8ChapterMarkState.NORMAL, mark.state)
        assertTrue(mark.reasons.joinToString(), mark.reasons.any { it.contains("fastPathClean=true") })
        assertEquals("clean fast path should not invoke semanticModel.build", 0, recorder.calls.size)
    }

    @Test
    fun strictCleanFastPathFallsBackToSemanticModelWhenAnyGuardFails() {
        val refs = (0 until 6).map { idx ->
            V8ChapterInput(idx, "第${idx + 1}章 演武风波", richCleanStory(seed = idx))
        }
        val cleanBase = richCleanStory(seed = 7)
        val foreignTailBlock = storyText(foreignChapter())

        fun validateCase(caseName: String, chapter: V8ChapterInput, extras: List<V8ChapterInput> = emptyList()) {
            val recorder = RecordingSemanticModel()
            val v = V8SourceChapterValidator(semanticModel = recorder)
            val result = v.validate(
                V8SourceRunRequest(
                    title = "武馆旧案",
                    author = "test",
                    sourceKey = caseName,
                    chapters = refs + extras + chapter,
                    markableChapterIndexes = setOf(chapter.index),
                    contextChapterIndexes = (0 until 6).toSet()
                )
            )
            val mark = result.marks.single()
            assertTrue(
                "$caseName should invoke semanticModel.build, reasons=${mark.reasons}",
                recorder.calls.isNotEmpty()
            )
            assertTrue(
                "$caseName must not set fastPathClean",
                mark.reasons.none { it.contains("fastPathClean=true") }
            )
        }

        // (a) Late tail splice without any extracted protagonist in final 40%
        val refCast = V8BookCastProfile.build(
            referenceTexts = refs.map { it.content },
            bookTitle = "武馆旧案",
            referenceTitles = refs.map { it.title }
        )
        assertTrue(refCast.protagonists.isNotEmpty())
        var strippedTail = cleanBase.takeLast(cleanBase.length * 40 / 100)
        refCast.protagonists.forEach { member ->
            strippedTail = strippedTail.replace(member.name, "路人甲")
        }
        val noTailProtag = cleanBase.take(cleanBase.length * 60 / 100) + strippedTail
        validateCase("lateTailNoProtag", V8ChapterInput(6, "第7章", noTailProtag))

        // (b) Foreign lead name in tail (multiple distinct foreign name frames in tail)
        val foreignLeadTail = cleanBase.take(cleanBase.length * 65 / 100) + foreignTailBlock
        validateCase("foreignLeadTail", V8ChapterInput(6, "第7章", foreignLeadTail))

        // (c) Length cliff (< 70% of peer median length ~1368, yet >= 600 so only length-cliff blocks fast path)
        val shortCliff = cleanBase.lines().take(12).joinToString("\n")
        validateCase("lengthCliff", V8ChapterInput(6, "第7章", shortCliff))

        // (d) Abrupt ending / soup tail without terminal punctuation
        val abruptSoupTail = cleanBase.take(cleanBase.length * 55 / 100) + "\n" + nonRepeatingProse(100, 18).trimEnd('\n', '。')
        validateCase("abruptSoup", V8ChapterInput(6, "第7章", abruptSoupTail))

        // (e) 1st-person narration (>= 45% 我 vs 他/她)
        val firstPersonBody = cleanBase.replace("顾南衣", "我").replace("沈听澜", "顾南衣")
        validateCase("firstPerson", V8ChapterInput(6, "第7章", firstPersonBody))

        // (f) Mid-chapter embedded chapter heading
        val midPos = cleanBase.length / 2
        val embeddedHeading = cleanBase.substring(0, midPos) + "\n第一百零九章 星际战舰启航\n" + cleanBase.substring(midPos)
        validateCase("embeddedHeading", V8ChapterInput(6, "第7章", embeddedHeading))
    }

    @Test
    fun reusesReferenceProfilesForIdenticalContextAndInvalidatesOnChange() {
        val refs = (0 until 6).map { idx ->
            V8ChapterInput(idx, "第${idx + 1}章 演武风波", richCleanStory(seed = idx))
        }
        val t1 = V8ChapterInput(6, "第7章", richCleanStory(seed = 6))
        val t2 = V8ChapterInput(7, "第8章", richCleanStory(seed = 7))
        val validator = V8SourceChapterValidator(semanticModel = RecordingSemanticModel())

        val first = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "ref-cache-1",
                chapters = refs + t1 + t2,
                markableChapterIndexes = setOf(6),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )
        val second = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "ref-cache-2",
                chapters = refs + t1 + t2,
                markableChapterIndexes = setOf(7),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )
        assertEquals(V8ChapterMarkState.NORMAL, first.marks.single().state)
        assertEquals(V8ChapterMarkState.NORMAL, second.marks.single().state)

        val mutatedRefs = refs.map { ch ->
            if (ch.index == 0) {
                ch.copy(content = foreignChapter().joinToString("\n") + "\n" + foreignChapter().joinToString("\n"))
            } else {
                ch
            }
        }
        val afterChange = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "ref-cache-3",
                chapters = mutatedRefs + t2,
                markableChapterIndexes = setOf(7),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )
        assertEquals(V8ChapterMarkState.NORMAL, afterChange.marks.single().state)
    }

    @Test
    fun primitiveRepeatedNgramRatioMatchesReferenceBitForBit() {
        fun referenceRatio(text: String): Double {
            val compactText = text.filterNot { it.isWhitespace() }
            val counts = LinkedHashMap<String, Int>()
            var total = 0
            for (size in 2..4) {
                if (compactText.length < size) continue
                for (index in 0..compactText.length - size) {
                    val end = index + size
                    if (!(index until end).any { compactText[it] in '\u4e00'..'\u9fff' }) continue
                    val gram = compactText.substring(index, end)
                    counts[gram] = (counts[gram] ?: 0) + 1
                    total += 1
                }
            }
            if (total == 0) return 1.0
            val repeated = counts.values.sumOf { if (it > 1) it else 0 }
            return repeated.toDouble() / total
        }

        val samples = listOf(
            "",
            "单字",
            "ASCII only 12345 without any CJK!",
            "顾南衣走在青石板上，微雨。\n沈听澜站在廊下。\r\n\t",
            "Mixed 你好 world 测试 42 和 你好 世界 测试 42。",
            (0 until 6).joinToString("\n") { seed -> richCleanStory(seed) }
        )
        samples.forEachIndexed { idx, sample ->
            assertEquals(
                "Mismatch on sample #$idx",
                java.lang.Double.doubleToLongBits(referenceRatio(sample)),
                java.lang.Double.doubleToLongBits(v8RepeatedNgramRatio(sample))
            )
        }
    }

    @Test
    fun prepareOrFastPathReturnsCachedForBothNormalAndWrongEntries() {
        val refs = (0 until 4).map { idx ->
            V8ChapterContext(idx, "第${idx + 1}章", richCleanStory(seed = idx))
        }
        val cleanChapter = V8ChapterContext(4, "第5章", richCleanStory(seed = 5))
        val wrongChapter = V8ChapterContext(5, "第6章", (foreignChapter().joinToString("\n") + "\n").repeat(6))

        val detector = V8PsbmtDetector(
            config = V8PsbmtConfig(
                minLowThreshold = 0.015,
                maxLowThreshold = 0.055,
                lowThresholdMinDrop = 0.02,
                normalThresholdMinDrop = 0.01,
                minNormalThresholdGap = 0.01,
                futureRescueThreshold = 0.08,
                tailClusterFutureThreshold = 0.12
            ),
            semanticModel = V8SparseSemanticModel()
        )
        val normalInput = V8PsbmtInput(
            previousChapters = refs,
            current = cleanChapter,
            nextChapters = listOf(wrongChapter)
        )
        val firstNormal = detector.detect(normalInput)
        val cachedNormal = detector.prepareOrFastPath(normalInput).outcome
        assertTrue(
            "Expected Cached for NORMAL, got=$cachedNormal",
            cachedNormal is V8PreBgeOutcome.Cached && cachedNormal.result.status == firstNormal.status
        )

        val wrongInput = V8PsbmtInput(
            previousChapters = refs,
            current = wrongChapter,
            nextChapters = emptyList()
        )
        val firstWrong = detector.detect(wrongInput)
        assertTrue(
            "Expected abnormal status for foreign chapter, got=${firstWrong.status}",
            firstWrong.status == V8PsbmtStatus.WRONG_CONFIRMED || firstWrong.status == V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED
        )
        val cachedWrong = detector.prepareOrFastPath(wrongInput).outcome
        assertTrue(
            "Expected Cached for abnormal entry, got=$cachedWrong",
            cachedWrong is V8PreBgeOutcome.Cached &&
                cachedWrong.result.status == firstWrong.status &&
                cachedWrong.result.cacheHit
        )
    }

    @Test
    fun fastPathAllowsSoftWrapHardBreakWhenMultiHitTailPresentButBlocksSingleHit() {
        val refs = (0 until 6).map { idx ->
            V8ChapterInput(idx, "第${idx + 1}章 演武风波", richCleanStory(seed = idx))
        }
        val refCast = V8BookCastProfile.build(
            referenceTexts = refs.map { it.content },
            bookTitle = "武馆旧案",
            referenceTitles = refs.map { it.title }
        )
        assertTrue(refCast.protagonists.isNotEmpty())
        val mainProtag = refCast.protagonists.first().name

        val lines = richCleanStory(seed = 7).lines().filter { it.isNotBlank() }.toMutableList()
        // Insert a soft-wrapped mid-sentence break within offset 40..720 so hardBreak=true fires
        lines[2] = lines[2].trimEnd('。', '！', '？')
        val softWrappedClean = lines.joinToString("\n") + "\n"

        val multiHitRecorder = RecordingSemanticModel()
        val multiHitValidator = V8SourceChapterValidator(semanticModel = multiHitRecorder)
        val multiHitResult = multiHitValidator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "hardbreak-multihit",
                chapters = refs + V8ChapterInput(6, "第7章", softWrappedClean),
                markableChapterIndexes = setOf(6),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )
        val multiMark = multiHitResult.marks.single()
        assertEquals(V8ChapterMarkState.NORMAL, multiMark.state)
        assertTrue("Expected fastPathClean on multi-hit soft wrap", multiMark.reasons.any { it.contains("fastPathClean=true") })
        assertTrue("Expected 0 semanticModel.build calls", multiHitRecorder.calls.isEmpty())

        // Replace all cast members in the tail except 1 single stray hit at the very end -> ownScore < 3.2 -> falls back
        val prefixSplit = (softWrappedClean.length * 55) / 100
        val headPart = softWrappedClean.substring(0, prefixSplit)
        val castNames = refCast.members.map { it.name }.sortedByDescending { it.length }
        val rawTailLines = softWrappedClean.substring(prefixSplit).lines().filter { it.isNotBlank() }.map { line ->
            var masked = line
            castNames.forEach { memberName ->
                masked = masked.replace(memberName, "路人甲")
            }
            masked
        }.toMutableList()
        rawTailLines[rawTailLines.lastIndex] = rawTailLines.last().replaceFirst("路人甲", mainProtag)
        val singleHitTailSoftWrap = headPart + rawTailLines.joinToString("\n") + "\n"

        val singleHitRecorder = RecordingSemanticModel()
        val singleHitValidator = V8SourceChapterValidator(semanticModel = singleHitRecorder)
        val singleHitResult = singleHitValidator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "hardbreak-singlehit",
                chapters = refs + V8ChapterInput(6, "第7章", singleHitTailSoftWrap),
                markableChapterIndexes = setOf(6),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )
        val singleMark = singleHitResult.marks.single()
        assertFalse(
            "Single-hit tail with hardBreak must not take fast path, reasons=${singleMark.reasons}",
            singleMark.reasons.any { it.contains("fastPathClean=true") }
        )
        assertTrue("Expected fallback to semanticModel.build", singleHitRecorder.calls.isNotEmpty())
    }

    @Test
    fun fastPathAcceptsTwoHitSoleProtagonistChapterAboveCastProtectMinOwnScore() {
        val refs = (0 until 6).map { idx ->
            V8ChapterInput(idx, "第${idx + 1}章 演武风波", richCleanStory(seed = idx))
        }
        val refCast = V8BookCastProfile.build(
            referenceTexts = refs.map { it.content },
            bookTitle = "武馆旧案",
            referenceTitles = refs.map { it.title }
        )
        val mainProtag = refCast.protagonists.first().name
        val base = richCleanStory(seed = 8)
        val lines = base.lines().filter { it.isNotBlank() }
        val nonEmptyLines = lines.map { line ->
            var masked = line
            refCast.members.map { it.name }.sortedByDescending { it.length }.forEach { memberName ->
                masked = masked.replace(memberName, "随从")
            }
            masked
        }.toMutableList()
        // Place exact 2 hits of mainProtag in tail/deepTail -> ln(1+2)*3.0 = 3.2958 (>= 3.0, < 3.3!)
        nonEmptyLines[nonEmptyLines.lastIndex - 2] = nonEmptyLines[nonEmptyLines.lastIndex - 2].replaceFirst("随从", mainProtag)
        nonEmptyLines[nonEmptyLines.lastIndex] = nonEmptyLines[nonEmptyLines.lastIndex].replaceFirst("随从", mainProtag)
        val twoHitChapter = nonEmptyLines.joinToString("\n") + "\n"

        val recorder = RecordingSemanticModel()
        val twoHitValidator = V8SourceChapterValidator(semanticModel = recorder)
        val res = twoHitValidator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "two-hit-fastpath",
                chapters = refs + V8ChapterInput(6, "第7章", twoHitChapter),
                markableChapterIndexes = setOf(6),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )
        val mark = res.marks.single()
        assertEquals(V8ChapterMarkState.NORMAL, mark.state)
        assertTrue(
            "Expected fastPathClean on 2-hit protagonist (ln(3)*3.0=3.296 >= 3.0), reasons=${mark.reasons}",
            mark.reasons.any { it.contains("fastPathClean=true") }
        )
        assertTrue("Expected 0 semanticModel.build calls", recorder.calls.isEmpty())
    }

    @Test
    fun strictCleanFastPathAllowsLongCliffWithStrongProtagonistWhileBlockingShortAndWeakCliffs() {
        fun cleanDistinctChapter(seed: Int, targetMinChars: Int): String {
            val places = listOf(
                "青石老街尽头的茶肆二楼", "西山古刹外面的松林小径", "城南漕运码头的货栈角落",
                "药王谷后山的温泉竹舍", "太守府书房外的回廊砖道", "清风观丹房西侧的偏殿"
            )
            val topics = listOf(
                "那半页泛黄的账册线索", "昨夜城门外留下的马蹄印记", "三江盟暗中调动人手的密信",
                "北境边军遗失的那批粮草契约", "秋闱考场附近突然冒出的陌生摊贩", "老掌柜临终前塞进袖中的铜牌"
            )
            val actions = listOf(
                "蹲下身仔细辨认木匣上的刻痕", "顺手合上窗棂以免惊动楼下行人", "抬手接过掌柜递来的粗瓷茶碗",
                "沿着青砖墙根慢慢摸到后门边沿", "从内衬夹层抽出一枚旧式印信", "压低嗓音叮嘱随从先守住楼梯口"
            )
            val sb = StringBuilder()
            var round = 0
            while (sb.length < targetMinChars) {
                val p = places[(seed * 3 + round) % places.size]
                val t = topics[(seed * 5 + round * 2) % topics.size]
                val a = actions[(seed * 7 + round * 3) % actions.size]
                val num = seed * 100 + round
                sb.append(
                    when (round % 3) {
                        0 -> "顾南衣走进${p}，低声说道：“先查第${num}份卷宗里记录的${t}。”说着${a}。\n"
                        1 -> "暮色落下来的时候，顾南衣点了点头，在${p}附近反复推敲${t}的来龙去脉，随后${a}。\n"
                        else -> "石阶上第${num}道灯影晃了晃，顾南衣笑道：“不必慌张。”说罢便谈起${t}，顺势${a}。\n"
                    }
                )
                round += 1
            }
            return sb.toString()
        }

        val refs = (0 until 6).map { index ->
            V8ChapterInput(index, "第${index + 1}章", cleanDistinctChapter(seed = index + 1, targetMinChars = 3_600))
        }
        val refCast = V8BookCastProfile.build(refs.map { it.content }, bookTitle = "武馆旧案")
        assertTrue(refCast.reliable && refCast.protagonists.isNotEmpty())
        val mainProtag = refCast.protagonists.first().name

        // 1. Short cliff (< 1800 chars vs ~3600 baseline) must NOT hit fastPathClean even with own protagonist
        val shortCliff = cleanDistinctChapter(seed = 20, targetMinChars = 1_200).take(1_250)
        // 2. Long legitimate cliff (~2400 chars: >= 1800 and 0.66 < 0.70 of 3600) with >=2 protag hits hits fastPathClean
        val longCliff = cleanDistinctChapter(seed = 30, targetMinChars = 2_400)
        // 3. Long cliff with only 1 protagonist hit (< 2 required on cliff) must NOT hit fastPathClean
        val singleHitLongCliff = run {
            val maskedLines = longCliff.lines().filter { it.isNotBlank() }.map { line ->
                var masked = line
                refCast.members.map { it.name }.sortedByDescending { it.length }.forEach { memberName ->
                    masked = masked.replace(memberName, "门人")
                }
                masked
            }.toMutableList()
            val lastIdx = maskedLines.lastIndex
            maskedLines[lastIdx] = maskedLines[lastIdx].replaceFirst("门人", mainProtag)
            maskedLines.joinToString("\n") + "\n"
        }
        // 4. Long cliff with foreign tail in deepTail must NOT hit fastPathClean (replace last 650 chars so deepTail has 0 protag hits)
        val foreignTailCliff = longCliff.substring(0, (longCliff.length - 650).coerceAtLeast(800)) +
            "\n" + (1..12).joinToString("\n") { round ->
                "韩砚在第${round}舱室核对星舰航图说道：“阿诺，殖民区跃迁信标刚才彻底断开了。”\n" +
                    "阿诺笑着点头回应道：“指挥官已经下令开启脉冲主炮准备强行突围。”"
            } + "\n"

        val shortRecorder = RecordingSemanticModel()
        val shortRes = V8SourceChapterValidator(semanticModel = shortRecorder).validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "short-cliff",
                chapters = refs + V8ChapterInput(6, "第7章", shortCliff),
                markableChapterIndexes = setOf(6),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )
        assertTrue(
            "Short cliff < 1800 chars must not fastPathClean, reasons=${shortRes.marks.single().reasons}",
            shortRes.marks.single().reasons.none { it.contains("fastPathClean=true") }
        )
        assertTrue("Short cliff should invoke semantic model", shortRecorder.calls.isNotEmpty())

        val longRecorder = RecordingSemanticModel()
        val longRes = V8SourceChapterValidator(semanticModel = longRecorder).validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "long-cliff",
                chapters = refs + V8ChapterInput(6, "第7章", longCliff),
                markableChapterIndexes = setOf(6),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )
        assertEquals(V8ChapterMarkState.NORMAL, longRes.marks.single().state)
        assertTrue(
            "Long cliff >= 1800 chars with >=2 protag hits should fastPathClean, reasons=${longRes.marks.single().reasons}",
            longRes.marks.single().reasons.any { it.contains("fastPathClean=true") }
        )
        assertTrue("Long cliff fastPath should avoid semantic calls", longRecorder.calls.isEmpty())

        val singleRecorder = RecordingSemanticModel()
        val singleRes = V8SourceChapterValidator(semanticModel = singleRecorder).validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "single-protag-cliff",
                chapters = refs + V8ChapterInput(6, "第7章", singleHitLongCliff),
                markableChapterIndexes = setOf(6),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )
        assertTrue(
            "Single-protagonist cliff must not fastPathClean, reasons=${singleRes.marks.single().reasons}",
            singleRes.marks.single().reasons.none { it.contains("fastPathClean=true") }
        )
        assertTrue("Single-protagonist cliff should invoke semantic model", singleRecorder.calls.isNotEmpty())

        val foreignRecorder = RecordingSemanticModel()
        val foreignRes = V8SourceChapterValidator(semanticModel = foreignRecorder).validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "foreign-tail-cliff",
                chapters = refs + V8ChapterInput(6, "第7章", foreignTailCliff),
                markableChapterIndexes = setOf(6),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )
        assertTrue(
            "Foreign-tail cliff must not fastPathClean, reasons=${foreignRes.marks.single().reasons}",
            foreignRes.marks.single().reasons.none { it.contains("fastPathClean=true") }
        )
        assertTrue("Foreign-tail cliff should invoke semantic model", foreignRecorder.calls.isNotEmpty())
    }

    @Test
    fun strictCleanFastPathSupportsSupportingOwnCastInDeepTailOnNonCliff() {
        // n = 3 refs -> maxProtags = 2, so the 3rd named cast member enters SUPPORTING (weight = 1.5)
        fun multiCastChapter(seed: Int): String {
            val base = richCleanStory(seed)
            return buildString {
                append(base)
                append("林青山说道：“先把城西那批货账核对一遍，天亮前务必送去总号。”\n")
                append("林青山点了点头，低声提醒旁人留意城门口的巡夜差役。\n")
                append("周明远说道：“各处暗哨都已就位，只等主事下令行动。”\n")
                append("周明远笑了笑，将火折子收进袖袋里。\n")
                append("沈听澜说道：“账册我都誊抄妥当了，今夜便随队同行。”\n")
                append("沈听澜笑道：“放心，这套暗号绝不会出错。”\n")
            }
        }

        val refs = (0 until 3).map { index ->
            V8ChapterInput(index, "第${index + 1}章", multiCastChapter(seed = index))
        }
        val refCast = V8BookCastProfile.build(refs.map { it.content }, bookTitle = "武馆旧案")
        assertTrue("Expected supporting member, cast=${refCast.members}", refCast.supporting.isNotEmpty())
        val mainProtag = refCast.protagonists.first().name
        val supportMember = refCast.supporting.first().name

        val baseLines = richCleanStory(seed = 12).lines().filter { it.isNotBlank() }.toMutableList()
        val deepTailStartIdx = (baseLines.size * 3) / 4
        for (i in deepTailStartIdx..baseLines.lastIndex) {
            baseLines[i] = baseLines[i].replace(mainProtag, supportMember)
        }
        val supportingTailChapter = baseLines.joinToString("\n") + "\n"

        val recorder = RecordingSemanticModel()
        val res = V8SourceChapterValidator(semanticModel = recorder).validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "supporting-deeptail",
                chapters = refs + V8ChapterInput(3, "第4章", supportingTailChapter),
                markableChapterIndexes = setOf(3),
                contextChapterIndexes = (0 until 3).toSet()
            )
        )
        val mark = res.marks.single()
        assertEquals(V8ChapterMarkState.NORMAL, mark.state)
        assertTrue(
            "Expected fastPathClean when non-cliff deepTail holds own supporting cast, reasons=${mark.reasons}",
            mark.reasons.any { it.contains("fastPathClean=true") }
        )
        assertTrue("Expected 0 semantic calls", recorder.calls.isEmpty())
    }

    @Test
    fun lazyFutureEvaluationSkipsFutureVectorizationOnCleanChapterAndRunsOnDivergentChapter() {
        val delegate = V8SparseSemanticModel()
        val vectorizedTexts = ArrayList<String>()
        fun testSparseVec(text: String, idf: Map<String, Double>): Map<String, Double> {
            val counts = LinkedHashMap<String, Int>()
            val nMax = text.length.coerceAtLeast(1)
            for (n in 2..4) {
                for (i in 0..(text.length - n)) {
                    val gram = text.substring(i, i + n)
                    counts[gram] = (counts[gram] ?: 0) + 1
                }
            }
            if (counts.isEmpty()) return mapOf(text.take(nMax) to 1.0)
            val weighted = LinkedHashMap<String, Double>(counts.size)
            var sumSq = 0.0
            counts.forEach { (g, c) ->
                val w = (1.0 + kotlin.math.ln(c.toDouble())) * (idf[g] ?: 1.0)
                weighted[g] = w
                sumSq += w * w
            }
            val norm = kotlin.math.sqrt(sumSq).coerceAtLeast(1e-9)
            weighted.replaceAll { _, v -> v / norm }
            return weighted
        }
        val trackingModel = object : V8SemanticModel {
            override fun build(
                referenceTexts: List<String>,
                currentText: String,
                futureTexts: List<String>,
                config: V8PsbmtConfig
            ): V8SemanticSpace {
                val base = delegate.build(referenceTexts, currentText, futureTexts, config)
                val chapterIndexes = IntArray(base.referenceWindows.size)
                var ptr = 0
                referenceTexts.forEachIndexed { chIdx, refText ->
                    val count = v8SlidingWindows(
                        refText.take(5_000),
                        config.windowSize,
                        config.windowStride,
                        config.minWindowChars
                    ).size
                    repeat(count) {
                        if (ptr < chapterIndexes.size) {
                            chapterIndexes[ptr] = chIdx
                            ptr += 1
                        }
                    }
                }
                return V8SemanticSpace(
                    referenceWindows = base.referenceWindows,
                    referenceVectors = base.referenceWindows.map { win -> testSparseVec(win, base.idf) },
                    idf = base.idf,
                    vectorizer = { text ->
                        vectorizedTexts.add(text)
                        testSparseVec(text, base.idf)
                    },
                    config = config,
                    referenceWindowChapterIndexes = chapterIndexes
                )
            }
        }
        val refs = (0 until 5).map { idx ->
            V8ChapterContext(idx, "第${idx + 1}章", richCleanStory(seed = idx))
        }
        val futureMarker = "星港主舰跃迁指令标记未来检测"
        val futureChapter = V8ChapterContext(
            index = 6,
            title = "第7章",
            text = richCleanStory(seed = 8) +
                "\n顾南衣顺手收起那枚标注${futureMarker}的铜牌，低声问道：“后院暗门可都锁好了？”\n"
        )
        // Force clean chapter past fastPath with an embedded heading line
        val cleanWithoutFastPath = V8ChapterContext(
            index = 5,
            title = "第6章",
            text = richCleanStory(seed = 5).let { body ->
                val mid = body.length / 2
                body.substring(0, mid) + "\n第6章 续\n" + body.substring(mid)
            }
        )

        val detector = V8PsbmtDetector(semanticModel = trackingModel)
        vectorizedTexts.clear()
        val cleanRes = detector.detect(
            V8PsbmtInput(
                previousChapters = refs,
                current = cleanWithoutFastPath,
                nextChapters = listOf(futureChapter)
            )
        )
        assertEquals(V8PsbmtStatus.NORMAL, cleanRes.status)
        assertTrue(
            "Lazy future eval must NOT vectorize future marker on clean NORMAL chapter",
            vectorizedTexts.none { it.contains(futureMarker) }
        )

        val longForeignParagraphs = (1..18).joinToString("\n") { round ->
            when (round % 3) {
                0 -> "韩砚站在第${round}舰队指挥舱，盯着全息星图说道：“猎户悬臂跃迁航道刚刚被激光封锁了。”"
                1 -> "阿诺点了点头，把加密芯片插进反应堆终端笑道：“第九殖民区的护盾还能撑十分钟。”"
                else -> "副官林克沿着金属舱壁快步走来，低声问道：“巡洋舰的脉冲炮充能完成了没有？”"
            }
        }
        val divergentChapter = V8ChapterContext(
            index = 5,
            title = "第6章",
            text = longForeignParagraphs
        )
        vectorizedTexts.clear()
        detector.detect(
            V8PsbmtInput(
                previousChapters = refs,
                current = divergentChapter,
                nextChapters = listOf(futureChapter)
            )
        )
        assertTrue(
            "Divergent chapter MUST trigger future evidence vectorization, len=${divergentChapter.text.length}, vecCount=${vectorizedTexts.size}",
            vectorizedTexts.any { it.contains(futureMarker) }
        )
    }

    @Test
    fun qualityCachePreservesIdenticalMarksAcrossMultiEpochValidationRuns() {
        val validator = V8SourceChapterValidator(semanticModel = RecordingSemanticModel())
        val refs = (0 until 6).map { idx ->
            V8ChapterInput(idx, "第${idx + 1}章", richCleanStory(seed = idx))
        }
        val ch6 = V8ChapterInput(6, "第7章", richCleanStory(seed = 15))
        val ch7Text = (1..18).joinToString("\n") { round ->
            when (round % 3) {
                0 -> "韩砚站在第${round}舰队指挥舱，盯着全息星图说道：“猎户悬臂跃迁航道刚刚被激光封锁了。”"
                1 -> "阿诺点了点头，把加密芯片插进反应堆终端笑道：“第九殖民区的护盾还能撑十分钟。”"
                else -> "副官林克沿着金属舱壁快步走来，低声问道：“巡洋舰的脉冲炮充能完成了没有？”"
            }
        }
        val ch7 = V8ChapterInput(7, "第8章", ch7Text)
        val ch8NonStory = V8ChapterInput(8, "请假条", "今天家里临时有事需要处理，先请假一天，明天恢复双更，还请各位书友多多包涵。")

        val firstRun = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "cache-epoch-1",
                chapters = refs + ch6 + ch7 + ch8NonStory,
                markableChapterIndexes = setOf(6, 8),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )
        val secondRun = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "cache-epoch-2",
                chapters = refs + ch6 + ch7 + ch8NonStory,
                markableChapterIndexes = setOf(6, 7, 8),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )
        val thirdRun = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "cache-epoch-3",
                chapters = refs + ch6 + ch7 + ch8NonStory,
                markableChapterIndexes = setOf(6, 7, 8),
                contextChapterIndexes = (0 until 6).toSet()
            )
        )
        val firstMark6 = firstRun.marks.single { it.chapterIndex == 6 }
        val secondMark6 = secondRun.marks.single { it.chapterIndex == 6 }
        val thirdMark6 = thirdRun.marks.single { it.chapterIndex == 6 }
        assertEquals(firstMark6.state, secondMark6.state)
        assertEquals(firstMark6.qualityType, secondMark6.qualityType)
        assertEquals(secondMark6.state, thirdMark6.state)
        assertEquals(secondMark6.qualityType, thirdMark6.qualityType)

        val secondMark7 = secondRun.marks.single { it.chapterIndex == 7 }
        val thirdMark7 = thirdRun.marks.single { it.chapterIndex == 7 }
        assertTrue("Expected ch7 not NORMAL, got ${secondMark7.state}", secondMark7.state != V8ChapterMarkState.NORMAL)
        assertEquals(secondMark7.state, thirdMark7.state)
        assertEquals(secondMark7.qualityType, thirdMark7.qualityType)

        val firstMark8 = firstRun.marks.single { it.chapterIndex == 8 }
        val secondMark8 = secondRun.marks.single { it.chapterIndex == 8 }
        val thirdMark8 = thirdRun.marks.single { it.chapterIndex == 8 }
        assertEquals(V8ChapterMarkState.NON_STORY, firstMark8.state)
        assertEquals(firstMark8.state, secondMark8.state)
        assertEquals(secondMark8.state, thirdMark8.state)
    }

    @Test
    fun hasAnyOwnMemberAndCachedIdentitySketchMatchFullBaselineBitExact() {
        val refs = (0 until 5).map { idx ->
            V8ChapterInput(idx, "第${idx + 1}章", richCleanStory(seed = idx))
        }
        val refTexts = refs.map { it.content }
        val castProfile = V8BookCastProfile.build(refTexts, bookTitle = "武馆旧案")
        assertTrue(castProfile.reliable)

        val ownBody = richCleanStory(seed = 9)
        val foreignBody = (1..10).joinToString("\n") { round ->
            "第${round}舰队穿过猎户悬臂折跃信标，韩砚坐在全息战情室里核对能源反应堆读数，阿诺抱着加密光盘提醒第九殖民区护盾仅剩三成。"
        }
        val splicedBody = ownBody.substring(0, 600) + "\n" + foreignBody
        for ((text, offset) in listOf(
            ownBody to 0,
            ownBody to 300,
            foreignBody to 0,
            splicedBody to 0,
            splicedBody to 601,
            splicedBody to splicedBody.length
        )) {
            val expectedHasOwn = if (offset >= text.length) false else castProfile.match(text.substring(offset)).ownScore > 0.0
            assertEquals(
                "Mismatch for hasAnyOwnMember at offset=$offset len=${text.length}",
                expectedHasOwn,
                castProfile.hasAnyOwnMember(text, offset)
            )
        }

        // Also test ASCII handle boundary matching inside hasAnyOwnMember
        val asciiRefs = (0 until 3).map { idx ->
            "Kaplan stepped onto the bridge at sector ${idx + 1}. Kaplan spoke softly: \"Check reactor core.\"\n" +
                "Kaplan checked the navigation log. Kaplan nodded to the crew.\n" +
                richCleanStory(seed = idx)
        }
        val asciiCast = V8BookCastProfile.build(asciiRefs, bookTitle = "Orbital")
        val superOnly = "Kaplanian sensors detected nothing at sector 9."
        val exactAscii = "At dusk Kaplan inspected the lower deck."
        assertEquals(asciiCast.match(superOnly).ownScore > 0.0, asciiCast.hasAnyOwnMember(superOnly, 0))
        assertEquals(asciiCast.match(exactAscii).ownScore > 0.0, asciiCast.hasAnyOwnMember(exactAscii, 0))
        assertEquals(asciiCast.match(exactAscii.substring(15)).ownScore > 0.0, asciiCast.hasAnyOwnMember(exactAscii, 15))

        // Verify V8OverlayIdfMap + V8IdentitySketch.buildFromCached matches v8BuildIdf + V8IdentitySketch.build bit-exact
        val cfg = V8PsbmtConfig()
        val refWindows = refTexts.flatMap { t -> v8SlidingWindows(t.take(5_000), cfg.windowSize, cfg.windowStride, cfg.minWindowChars) }
        val extraWindows = v8SlidingWindows(ownBody.take(2_800), cfg.windowSize, cfg.windowStride, cfg.minWindowChars) +
            v8SlidingWindows(foreignBody.take(2_800), cfg.windowSize, cfg.windowStride, cfg.minWindowChars)
        val fullIdf = v8BuildIdf(refWindows + extraWindows, cfg)

        val cachedNgrams = v8BuildReferenceIdentityNgrams(refTexts, refWindows, cfg)
        val deltaDf = HashMap<String, Int>()
        extraWindows.forEach { w ->
            v8CharNgramCounts(w, cfg.identityMinGram, cfg.identityMaxGram, chineseOnly = true).keys.forEach { gram ->
                deltaDf[gram] = (deltaDf[gram] ?: 0) + 1
            }
        }
        val overlayIdf = V8OverlayIdfMap(cachedNgrams.refWindowDf, deltaDf, (refWindows.size + extraWindows.size).coerceAtLeast(1))

        val baselineSketch = V8IdentitySketch.build(refTexts, fullIdf, cfg)
        val cachedSketch = V8IdentitySketch.buildFromCached(cachedNgrams, overlayIdf, cfg)
        assertEquals(baselineSketch.size, cachedSketch.size)
        assertEquals(baselineSketch.hasAtLeastTerms(cfg.minIdentitySketchTerms), cachedSketch.hasAtLeastTerms(cfg.minIdentitySketchTerms))
        assertEquals(baselineSketch.hasAtLeastTerms(baselineSketch.size + 1), cachedSketch.hasAtLeastTerms(baselineSketch.size + 1))

        for (seg in listOf(ownBody.take(200), ownBody, foreignBody.take(300))) {
            assertEquals(baselineSketch.support(seg).toBits(), cachedSketch.support(seg).toBits())
            for (excludedIdx in -1..refTexts.size) {
                assertEquals(
                    baselineSketch.supportExcludingChapter(seg, excludedIdx).toBits(),
                    cachedSketch.supportExcludingChapter(seg, excludedIdx).toBits()
                )
            }
        }
    }

    @Test
    fun needsFutureContextFlagStaysFalseForFastPathCleanAndTrueWhenFutureNeeded() {
        val references = (0 until 8).map { idx ->
            V8ChapterInput(index = idx, title = "第${idx + 1}章", content = richCleanStory(idx))
        }
        val validator = V8SourceChapterValidator(semanticModel = V8SparseSemanticModel())
        val cleanChapter = V8ChapterInput(index = 8, title = "第9章 夜行", content = richCleanStory(8))
        val cleanRun = validator.validate(
            V8SourceRunRequest(
                title = "三江行",
                author = "作者",
                sourceKey = "test-source",
                chapters = references + cleanChapter,
                markableChapterIndexes = setOf(8),
                contextChapterIndexes = (0 until 8).toSet()
            )
        )
        assertFalse("pure-clean fast-path chapter must not request Pass 2 future fetch", 8 in cleanRun.needsFutureContextIndexes)

        val foreignChapterInput = V8ChapterInput(
            index = 8,
            title = "第9章 星空港",
            content = buildString { repeat(10) { append(foreignChapter().joinToString("\n")).append('\n') } }
        )
        val suspectRun = validator.validate(
            V8SourceRunRequest(
                title = "三江行",
                author = "作者",
                sourceKey = "test-source",
                chapters = references + foreignChapterInput,
                markableChapterIndexes = setOf(8),
                contextChapterIndexes = (0 until 8).toSet()
            )
        )
        assertTrue("foreign/suspect chapter without future neighbor must set needsFutureContextIndexes", 8 in suspectRun.needsFutureContextIndexes)
    }

    @Test
    fun preservesSameBookMultiPovSuffixAndRejectsForeignDomainSplice() {
        assertTrue(
            V8PsbmtDetector.isStrongSameBookPovSuffix(
                prefixRatio = 1.03,
                suffixRatio = 1.07,
                suffixRawCosine = 0.275,
                selfCosine = 0.128,
                wholeCastOwnScore = 12.79,
                foreignLeadScore = 3.86,
                suffixPersonFlip = false,
                embeddedHeading = false,
                postSemLowRatio = 0.18
            )
        )
        assertFalse(
            V8PsbmtDetector.isStrongSameBookPovSuffix(
                prefixRatio = 1.03,
                suffixRatio = 0.25,
                suffixRawCosine = 0.275,
                selfCosine = 0.128,
                wholeCastOwnScore = 12.79,
                foreignLeadScore = 3.86,
                suffixPersonFlip = false,
                embeddedHeading = false,
                postSemLowRatio = 0.18
            )
        )
        assertFalse(
            V8PsbmtDetector.isStrongSameBookPovSuffix(
                prefixRatio = 1.03,
                suffixRatio = 1.07,
                suffixRawCosine = 0.275,
                selfCosine = 0.128,
                wholeCastOwnScore = 12.79,
                foreignLeadScore = 7.5,
                suffixPersonFlip = false,
                embeddedHeading = false,
                postSemLowRatio = 0.18
            )
        )
        assertFalse(
            V8PsbmtDetector.isStrongSameBookPovSuffix(
                prefixRatio = 1.03,
                suffixRatio = 1.07,
                suffixRawCosine = 0.275,
                selfCosine = 0.128,
                wholeCastOwnScore = 12.79,
                foreignLeadScore = 3.86,
                suffixPersonFlip = true,
                embeddedHeading = false,
                postSemLowRatio = 0.18
            )
        )
        assertFalse(
            V8PsbmtDetector.isStrongSameBookPovSuffix(
                prefixRatio = 1.03,
                suffixRatio = 1.07,
                suffixRawCosine = 0.275,
                selfCosine = 0.128,
                wholeCastOwnScore = 12.79,
                foreignLeadScore = 3.86,
                suffixPersonFlip = false,
                embeddedHeading = true,
                postSemLowRatio = 0.18
            )
        )
        assertFalse(
            V8PsbmtDetector.isStrongSameBookPovSuffix(
                prefixRatio = 1.03,
                suffixRatio = 1.07,
                suffixRawCosine = 0.275,
                selfCosine = 0.128,
                wholeCastOwnScore = 12.79,
                foreignLeadScore = 3.86,
                suffixPersonFlip = false,
                embeddedHeading = false,
                postSemLowRatio = 0.50
            )
        )
        assertFalse(
            V8PsbmtDetector.isStrongSameBookPovSuffix(
                prefixRatio = 1.03,
                suffixRatio = 1.07,
                suffixRawCosine = 0.275,
                selfCosine = 0.05,
                wholeCastOwnScore = 12.79,
                foreignLeadScore = 3.86,
                suffixPersonFlip = false,
                embeddedHeading = false,
                postSemLowRatio = 0.18
            )
        )

        val references = (0..4).map { idx ->
            V8ChapterInput(
                index = idx,
                title = "第${idx + 1}章 正文",
                content = richCleanStory(idx)
            )
        }
        val prefixOwn = richCleanStory(0).lines().take(16).joinToString("\n")
        val sameBookPovSuffix = (0..15).joinToString("\n") { round ->
            when (round % 4) {
                0 -> "苏景行立在三江盟议事厅檐下，目光扫过青砖天井里陈列的黑水寨密信，心中推演着伏虎劲拳谱上的批注。"
                1 -> "苏景行从檀香盒内取出北境残案卷宗，转头吩咐随从封锁三江盟后院井栏，勿让黑水寨探子窥得伏虎劲真意。"
                2 -> "闻讯赶来的许知微与苏景行并肩站在西厢茶案旁，低声核对三江盟各堂口呈上的北境残案口供与伏虎劲脉络。"
                else -> "暮色里苏景行按住腰间长剑，再次审视黑水寨传来的密信与三江盟旧账，确认北境残案的关键仍在青砖天井。"
            }
        }
        val multiPovChapter = V8ChapterInput(
            index = 5,
            title = "第6章 另一路人马",
            content = "$prefixOwn\n$sameBookPovSuffix"
        )
        val foreignSuffixA = (0..11).joinToString("\n") { foreignChapter().joinToString("\n") }
        val splicedForeignChapterA = V8ChapterInput(
            index = 6,
            title = "第7章 正常章节",
            content = "${richCleanStory(0).take(140)}\n$foreignSuffixA"
        )
        val inputs = references + listOf(multiPovChapter, splicedForeignChapterA)
        val request = V8SourceRunRequest(
            title = "三江行",
            author = "测试作者",
            sourceKey = "src-pov-test",
            chapters = inputs,
            markableChapterIndexes = setOf(5, 6),
            contextChapterIndexes = (0..4).toSet()
        )

        val result = V8SourceChapterValidator(semanticModel = V8SparseSemanticModel()).validate(request)
        val byIdx = result.marks.associateBy { it.chapterIndex }
        val planningByIdx = result.planningMarks.associateBy { it.chapterIndex }

        assertEquals(V8ChapterMarkState.NORMAL, byIdx.getValue(5).state)
        assertEquals(V8ChapterMarkState.WRONG, planningByIdx.getValue(6).state)
    }

    @Test
    fun rescuesCoherentEnsemblePovChaptersViaAdjacentEntityContinuityWithoutRescuingForeignBook() {
        val refs = (0..4).map { idx -> V8ChapterInput(idx, "第${idx + 1}章", richCleanStory(idx)) }
        val ensembleTailForCh5 = buildString {
            append(richCleanStory(5))
            repeat(4) { idx ->
                append("严柏说道前坡雾重(${idx + 1})，林若愚点头说道确需小心行事。")
                append("钟平开口说道先守住清溪谷栈道，严柏对钟平与林若愚说道各自备好信号。")
            }
        }
        val ensembleCh6 = buildString {
            repeat(22) { idx ->
                append("严柏说道栈道湿滑(${idx + 1})，钟平点头询问是否已收到林若愚从北坡传回的讯号。")
                append("林若愚开口说道碑文尚未残缺，严柏对钟平说道切莫惊动对岸埋伏的精锐。")
            }
        }
        val foreignCh7 = buildString {
            repeat(12) { idx ->
                append("陆行舟在霓虹咖啡厅翻开并购协议，陈助理递来证券交易所的最新财务报表(${idx + 1})。")
                append("陆行舟推开顶层会议室玻璃门，告知陈助理明早九点准时召开华尔街路演说明会。")
            }
        }
        val chapters = refs + listOf(
            V8ChapterInput(5, "第6章 栈道会合", ensembleTailForCh5),
            V8ChapterInput(6, "第7章 雨夜共守", ensembleCh6),
            V8ChapterInput(7, "第8章 资本并购", foreignCh7),
            V8ChapterInput(8, "第9章 归途", richCleanStory(8))
        )
        val coherentSemantic = object : V8SemanticModel {
            override fun build(
                referenceTexts: List<String>,
                currentText: String,
                futureTexts: List<String>,
                config: V8PsbmtConfig
            ): V8SemanticSpace {
                val windows = referenceTexts.flatMap { txt ->
                    v8SlidingWindows(txt.take(5_000), config.windowSize, config.windowStride, config.minWindowChars)
                }
                fun vec(s: String): Map<String, Double> {
                    return if (s.contains("顾南衣") || s.contains("沈听澜") || s.contains("三江盟")) {
                        mapOf("own" to 0.96, "other" to 0.28)
                    } else {
                        mapOf("own" to 0.12, "other" to 0.992)
                    }
                }
                val chIdx = windows.indices.map { 0 }.toIntArray()
                val allWin = windows + v8SlidingWindows(currentText, config.windowSize, config.windowStride, config.minWindowChars)
                return V8SemanticSpace(
                    referenceWindows = windows,
                    referenceVectors = windows.map(::vec),
                    idf = v8BuildIdf(allWin, config),
                    vectorizer = ::vec,
                    config = config,
                    referenceWindowChapterIndexes = chIdx
                )
            }
        }
        val result = V8SourceChapterValidator(semanticModel = coherentSemantic).validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "src-ensemble-continuity",
                chapters = chapters,
                markableChapterIndexes = setOf(5, 6, 7, 8),
                contextChapterIndexes = (0..4).toSet()
            )
        )
        val byIdx = result.marks.associateBy { it.chapterIndex }
        assertEquals(V8ChapterMarkState.NORMAL, byIdx.getValue(5).state)
        assertEquals(
            "Coherent adjacent ensemble POV chapter sharing entities must be rescued: ${byIdx[6]}",
            V8ChapterMarkState.NORMAL,
            byIdx.getValue(6).state
        )
        assertTrue(byIdx.getValue(6).reasons.any { it.contains("adjacentEntityContinuity=true") })
        assertEquals(
            "Genuine foreign-book chapter sharing zero adjacent entities must stay WRONG: ${byIdx[7]}",
            V8ChapterMarkState.WRONG,
            byIdx.getValue(7).state
        )
    }

    @Test
    fun rescuesMultiChapterNonSurnameSidePovChainAndDominantCoLeadSplitWithoutRescuingRealSplice() {
        val refs = (0..4).map { idx ->
            V8ChapterInput(idx, "第${idx + 1}章 主角主线", richCleanStory(idx))
        }
        val sidePovCh5 = buildString {
            repeat(52) { idx ->
                append("巴尔小镇机械厂内，弗兰克询问麦拓今日订单进展如何(${idx + 1})，麦拓笑着说道这批图纸正与巴勃罗核对。\n")
            }
        }
        val sidePovCh6 = buildString {
            repeat(52) { idx ->
                append("石阳县车间外，弗兰克问道本地模具交期能赶上吗(${idx + 1})，麦拓叹道热处理排班紧张，弗兰克拍了拍麦拓笑着保证全力协调。\n")
            }
        }
        // Ch7: clean chapter anchored to main cast whose opening exposition has NO dialogue verbs on 弗兰克/麦拓
        val normalBridgeCh7 = buildString {
            append("弗兰克和麦拓欢天喜地签完协议返程，这批定制夹具和机床零件成本比海外低了一大截，弗兰克与麦拓一路感叹产业链集聚效应。\n")
            repeat(50) { idx ->
                append("回到北境武馆后院，顾南衣与沈听澜对着三江盟账簿核对海外机床订单(${idx + 1})。\n")
            }
        }
        // Ch8: real unrelated foreign chapter (zero shared entities) -> must stay WRONG
        val foreignCh8 = buildString {
            repeat(48) { idx ->
                append("太空城指挥大厅内，克里斯汀娜激活跃迁引擎，机甲编队穿过陨石带前往猎户星域(${idx + 1})。\n")
            }
        }
        // Ch9: clean own-cast chapter introducing secondary co-lead 赤霄将军 (2 occurrences in body + title, below bridge threshold 3)
        // -> Ch10 has richCleanStory prefix + 赤霄将军 battle suffix -> PREFIX_SUFFIX_FOREIGN_TEXT rescued by entity continuity.
        val ownCh9WithLead = richCleanStory(9) + "\n" +
            "赤霄将军冷笑道今日必破三江盟山门。顾南衣对沈听澜说道此人不可小觑。赤霄将军沉声道明日再来讨教。\n"
        val coLeadPrefix = richCleanStory(10).take(900) + "\n" +
            "赤霄将军冷笑道今日谁敢出阵，顾南衣对沈听澜说道先守阵眼，赤霄将军盯着山门连挥战戟。\n"
        val coLeadSuffix = buildString {
            repeat(30) { idx ->
                append("阵云裂开，赤霄将军沉声道今日必破孤城(${idx + 1})，守军将领冷笑道绝不后退半步，赤霄将军盯着城楼激战至天明。\n")
            }
        }
        val genuineSplicePrefix = richCleanStory(11).take(900) + "\n" +
            "顾南衣对沈听澜说道山门戒备不可松懈，赤霄将军沉声道暂且退兵整顿旧部。\n"
        val genuineForeignSuffix = buildString {
            repeat(30) { idx ->
                append("艾莉丝推开摩天大楼落地窗，证券大盘一片飘红，华尔街投行经理凯文递来并购合同(${idx + 1})。\n")
            }
        }
        val chapters = refs + listOf(
            V8ChapterInput(5, "第6章 越洋订单", sidePovCh5),
            V8ChapterInput(6, "第7章 前店后厂", sidePovCh6),
            V8ChapterInput(7, "第8章 产业集群", normalBridgeCh7),
            V8ChapterInput(8, "第9章 星海远航", foreignCh8),
            V8ChapterInput(9, "第10章 赤霄将军", ownCh9WithLead),
            V8ChapterInput(10, "第11章 困兽之斗", coLeadPrefix + coLeadSuffix),
            V8ChapterInput(11, "第12章 异书拼接", genuineSplicePrefix + genuineForeignSuffix)
        )
        val semantic = object : V8SemanticModel {
            override fun build(
                referenceTexts: List<String>,
                currentText: String,
                futureTexts: List<String>,
                config: V8PsbmtConfig
            ): V8SemanticSpace {
                val windows = referenceTexts.flatMap { txt ->
                    v8SlidingWindows(txt.take(5_000), config.windowSize, config.windowStride, config.minWindowChars)
                }
                fun vec(s: String): Map<String, Double> {
                    return if (s.contains("顾南衣") || s.contains("沈听澜") || s.contains("三江盟")) {
                        mapOf("own" to 0.96, "other" to 0.28)
                    } else {
                        mapOf("own" to 0.12, "other" to 0.992)
                    }
                }
                val chIdx = windows.indices.map { 0 }.toIntArray()
                val allWin = windows + v8SlidingWindows(currentText, config.windowSize, config.windowStride, config.minWindowChars)
                return V8SemanticSpace(
                    referenceWindows = windows,
                    referenceVectors = windows.map(::vec),
                    idf = v8BuildIdf(allWin, config),
                    vectorizer = ::vec,
                    config = config,
                    referenceWindowChapterIndexes = chIdx
                )
            }
        }
        val result = V8SourceChapterValidator(semanticModel = semantic).validate(
            V8SourceRunRequest(
                title = "重工武馆",
                author = "test",
                sourceKey = "src-multi-pov",
                chapters = chapters,
                markableChapterIndexes = (5..11).toSet(),
                contextChapterIndexes = (0..4).toSet()
            )
        )
        val byIdx = result.marks.associateBy { it.chapterIndex }
        assertEquals("Co-lead ch7 exposition bridge must be NORMAL: ${byIdx[7]}", V8ChapterMarkState.NORMAL, byIdx.getValue(7).state)
        assertEquals("Hop 1 ch6 side-POV into ch7 must be NORMAL: ${byIdx[6]}", V8ChapterMarkState.NORMAL, byIdx.getValue(6).state)
        assertEquals("Hop 2 ch5 side-POV chain into ch6 must be NORMAL: ${byIdx[5]}", V8ChapterMarkState.NORMAL, byIdx.getValue(5).state)
        assertEquals("Real foreign chapter ch8 must stay WRONG: ${byIdx[8]}", V8ChapterMarkState.WRONG, byIdx.getValue(8).state)
        assertEquals("ch9 must be NORMAL: ${byIdx[9]}", V8ChapterMarkState.NORMAL, byIdx.getValue(9).state)
        assertEquals("Co-lead continuation ch10 across prefix/suffix must be NORMAL: ${byIdx[10]}", V8ChapterMarkState.NORMAL, byIdx.getValue(10).state)
        assertEquals("Genuine foreign suffix splice ch11 must stay WRONG: ${byIdx[11]}", V8ChapterMarkState.WRONG, byIdx.getValue(11).state)
    }

    @Test
    fun rescuesPrefixSuffixContinuationViaNextChapterDominantForeignLeadAndRejectsUnrelatedSplice() {
        val refs = (0..4).map { idx -> V8ChapterInput(idx, "第${idx + 1}章", richCleanStory(idx)) }

        // Path 1: ch5 has clean prefix + 1 mention of 韩千绝, then long suffix starring 韩千绝.
        // ch6 (OWN_CAST_CLEAN) has 0 mentions of 韩千绝 in first 900 chars, then >=3 mentions after char 950.
        val ch5Prefix = richCleanStory(5).take(400) +
            "\n探子急报黑水寨副首领韩千绝正率队赶往外城。\n" +
            richCleanStory(5).drop(400).take(500)
        val ch5Suffix = buildString {
            repeat(28) { idx ->
                append("青石巷伏击骤起，韩千绝沉声道休想走脱(${idx + 1})，刀光劈开雨幕逼得守卫节节败退。\n")
            }
        }
        val ch6NextHeadNoLead = richCleanStory(6) + richCleanStory(6).take(250)
        val ch6NextTailWithLead = "\n另一侧街道火光冲天，韩千绝皱眉盯着石墙，韩千绝低声喝令部众合围，韩千绝亲自压阵截断退路，顾南衣随后赶至。\n"

        // Path 2: ch7 has 0 mentions of 慕容雪 in prefix, but >=2 shared entities (慕容雪 + 萧剑) with ch8 nextFull.
        val ch7Prefix = richCleanStory(7).take(900)
        val ch7Suffix = buildString {
            repeat(28) { idx ->
                append("北城驿馆外，慕容雪沉声道莫要多言(${idx + 1})，萧剑握紧剑柄站在台阶旁戒备四方。\n")
            }
        }
        val ch8NextHeadNoLead = richCleanStory(8) + richCleanStory(8).take(250)
        val ch8NextTailWithCorrob = "\n驿馆后院内，慕容雪沉声道局势已变，慕容雪与萧剑并肩退守长廊，慕容雪提醒萧剑，立刻发出暗号，顾南衣赶来接应。\n"

        // Negative A: ch9 suffix has 段天涯, but ch10 (OWN_CAST_CLEAN) does NOT contain 段天涯 -> stays WRONG.
        val ch9Prefix = richCleanStory(9).take(400) +
            "\n段天涯的名字只在卷宗一角略过。\n" +
            richCleanStory(9).drop(400).take(500)
        val ch9Suffix = buildString {
            repeat(28) { idx ->
                append("摩天港湾霓虹闪烁，段天涯沉声道启动舱门(${idx + 1})，全息屏幕不断刷新星际航道坐标。\n")
            }
        }
        val ch10OwnNoLead = richCleanStory(10)

        // Negative B: ch11 suffix has 洛青云, and ch12 contains only 世界名词 三江盟 without protagonist (no OWN_CAST_CLEAN) -> stays WRONG.
        val ch11Prefix = richCleanStory(11).take(400) +
            "\n洛青云曾留下一封书信。\n" +
            richCleanStory(11).drop(400).take(500)
        val ch11Suffix = buildString {
            repeat(28) { idx ->
                append("海外码头风雪交加，洛青云沉声道准备登船(${idx + 1})，护卫连忙清点货箱数目。\n")
            }
        }
        val ch12NoProtagOwnCast = buildString {
            repeat(42) { idx ->
                append("三江盟总舵议事厅内账册堆积(${idx + 1})，外门执事核对渡口货物往来记录后退出正厅，洛青云正站在门外等候消息。\n")
            }
        }

        val chapters = refs + listOf(
            V8ChapterInput(5, "第6章 巷战突袭", ch5Prefix + ch5Suffix),
            V8ChapterInput(6, "第7章 后院合围", ch6NextHeadNoLead + ch6NextTailWithLead),
            V8ChapterInput(7, "第8章 驿馆风云", ch7Prefix + ch7Suffix),
            V8ChapterInput(8, "第9章 暗号相会", ch8NextHeadNoLead + ch8NextTailWithCorrob),
            V8ChapterInput(9, "第10章 港湾幻境", ch9Prefix + ch9Suffix),
            V8ChapterInput(10, "第11章 回归日常", ch10OwnNoLead),
            V8ChapterInput(11, "第12章 码头夜行", ch11Prefix + ch11Suffix),
            V8ChapterInput(12, "第13章 账册核对", ch12NoProtagOwnCast)
        )

        val semantic = object : V8SemanticModel {
            override fun build(
                referenceTexts: List<String>,
                currentText: String,
                futureTexts: List<String>,
                config: V8PsbmtConfig
            ): V8SemanticSpace {
                val windows = referenceTexts.flatMap { txt ->
                    v8SlidingWindows(txt.take(5_000), config.windowSize, config.windowStride, config.minWindowChars)
                }
                fun vec(s: String): Map<String, Double> {
                    return if (s.contains("顾南衣") || s.contains("沈听澜") || s.contains("三江盟")) {
                        mapOf("own" to 0.96, "other" to 0.28)
                    } else {
                        mapOf("own" to 0.12, "other" to 0.992)
                    }
                }
                val chIdx = windows.indices.map { 0 }.toIntArray()
                val allWin = windows + v8SlidingWindows(currentText, config.windowSize, config.windowStride, config.minWindowChars)
                return V8SemanticSpace(
                    referenceWindows = windows,
                    referenceVectors = windows.map(::vec),
                    idf = v8BuildIdf(allWin, config),
                    vectorizer = ::vec,
                    config = config,
                    referenceWindowChapterIndexes = chIdx
                )
            }
        }

        val result = V8SourceChapterValidator(semanticModel = semantic).validate(
            V8SourceRunRequest(
                title = "重工武馆",
                author = "test",
                sourceKey = "src-next-lead-rescue",
                chapters = chapters,
                markableChapterIndexes = (5..12).toSet(),
                contextChapterIndexes = (0..4).toSet()
            )
        )
        val byIdx = result.marks.associateBy { it.chapterIndex }
        assertTrue(
            "ch6 must carry OWN_CAST_CLEAN_REASON: ${byIdx.getValue(6).reasons}",
            byIdx.getValue(6).reasons.any { it.trim() == V8TailBoundarySelector.OWN_CAST_CLEAN_REASON }
        )
        assertEquals("ch5 rescued via next-chapter 韩千绝 + prefix>=1: ${byIdx[5]}", V8ChapterMarkState.NORMAL, byIdx.getValue(5).state)
        assertTrue(
            "ch8 must carry OWN_CAST_CLEAN_REASON: ${byIdx.getValue(8).reasons}",
            byIdx.getValue(8).reasons.any { it.trim() == V8TailBoundarySelector.OWN_CAST_CLEAN_REASON }
        )
        assertEquals("ch7 rescued via next-chapter 慕容雪 + 萧剑 shared>=2: ${byIdx[7]}", V8ChapterMarkState.NORMAL, byIdx.getValue(7).state)
        assertEquals("ch9 unrelated 段天涯 must stay WRONG: ${byIdx[9]}", V8ChapterMarkState.WRONG, byIdx.getValue(9).state)
        assertFalse(
            "ch12 without protagonist must NOT carry OWN_CAST_CLEAN_REASON",
            byIdx.getValue(12).reasons.any { it.trim() == V8TailBoundarySelector.OWN_CAST_CLEAN_REASON }
        )
        assertEquals("ch11 without OWN_CAST_CLEAN next chapter must stay WRONG: ${byIdx[11]}", V8ChapterMarkState.WRONG, byIdx.getValue(11).state)
    }

    @Test
    fun rescuesAntagonistCutawayChainAcrossVerifiedNormalCutawayWhileBlockingSoupAndUnrelatedPastes() {
        val refs = (0..4).map { idx -> V8ChapterInput(idx, "第${idx + 1}章", richCleanStory(idx)) }

        // ch6..ch8 form a coherent 3-chapter antagonist POV chain (萧莫言, 段青崖, 柳随风)
        // followed by a 1-chapter unrelated protag cutaway ch9 (顾南衣/沈听澜),
        // then ch10 (verified own-cast NORMAL, castOwn >= 3.0) where surviving scout 顾一帆 reports back on 段青崖.
        val ch6Chain = buildString {
            repeat(45) { idx ->
                append("北岭密林夜雨未歇(${idx + 1})，萧莫言盯着俘虏冷笑道，段青崖皱眉问道山谷布防图，柳随风点头沉默片刻。\n")
            }
        }
        val ch7Chain = buildString {
            repeat(45) { idx ->
                append("山洞石壁火把噼啪(${idx + 1})，萧莫言取出秘药沉声道，段青崖抬头看向洞口，柳随风转身握紧长刀。\n")
            }
        }
        val ch8ChainTail = buildString {
            repeat(45) { idx ->
                append("晨雾散尽前(${idx + 1})，段青崖沉声道伪造图谱交给顾一帆，萧莫言点头看向柳随风。\n")
            }
            append("顾一帆点头转身离开山洞。\n".repeat(4))
        }
        val ch9Cutaway = richCleanStory(9)
        val ch10ReportBack = richCleanStory(10) +
            "\n营帐内，顾一帆低声道残破布防图已带回(${1})，顾一帆点头告知众人段青崖仍在山脊埋伏，顾南衣闻言立刻传令。\n" +
            "顾一帆皱眉说道，段青崖皱眉盯着北岭暗哨，顾南衣与沈听澜对视一眼。\n"

        // ch11..ch12 form an unrelated alien-scifi paste across ch13 cutaway (0 shared entities with ch14)
        val ch11Unrelated = buildString {
            repeat(45) { idx ->
                append("星港三号船坞警报闪烁(${idx + 1})，卡尔文抬头盯着仪表说道，莉娜转身皱眉问道跃迁窗口。\n")
            }
        }
        val ch12Cutaway = richCleanStory(12)
        val ch13OwnEnd = richCleanStory(13)

        val chapters = refs + listOf(
            V8ChapterInput(6, "第7章 林间审讯", ch6Chain),
            V8ChapterInput(7, "第8章 毒计逼供", ch7Chain),
            V8ChapterInput(8, "第9章 纵虎归山", ch8ChainTail),
            V8ChapterInput(9, "第10章 中途插曲", ch9Cutaway),
            V8ChapterInput(10, "第11章 携图归营", ch10ReportBack),
            V8ChapterInput(11, "第12章 曲率异常", ch11Unrelated),
            V8ChapterInput(12, "第13章 营外风雪", ch12Cutaway),
            V8ChapterInput(13, "第14章 清晨巡防", ch13OwnEnd)
        )

        val semantic = object : V8SemanticModel {
            override fun build(
                referenceTexts: List<String>,
                currentText: String,
                futureTexts: List<String>,
                config: V8PsbmtConfig
            ): V8SemanticSpace {
                val windows = referenceTexts.flatMap { txt ->
                    v8SlidingWindows(txt.take(5_000), config.windowSize, config.windowStride, config.minWindowChars)
                }
                fun vec(s: String): Map<String, Double> {
                    return if (s.contains("顾南衣") || s.contains("沈听澜")) {
                        mapOf("own" to 0.96, "other" to 0.28)
                    } else {
                        mapOf("own" to 0.12, "other" to 0.992)
                    }
                }
                val chIdx = windows.indices.map { 0 }.toIntArray()
                val allWin = windows + v8SlidingWindows(currentText, config.windowSize, config.windowStride, config.minWindowChars)
                return V8SemanticSpace(
                    referenceWindows = windows,
                    referenceVectors = windows.map(::vec),
                    idf = v8BuildIdf(allWin, config),
                    vectorizer = ::vec,
                    config = config,
                    referenceWindowChapterIndexes = chIdx
                )
            }
        }

        val result = V8SourceChapterValidator(semanticModel = semantic).validate(
            V8SourceRunRequest(
                title = "重工武馆",
                author = "test",
                sourceKey = "src-cutaway-chain",
                chapters = chapters,
                markableChapterIndexes = (6..13).toSet(),
                contextChapterIndexes = (0..4).toSet()
            )
        )
        val byIdx = result.marks.associateBy { it.chapterIndex }
        assertEquals("ch8 bridged across ch9 cutaway to ch10 must be NORMAL: ${byIdx[8]}", V8ChapterMarkState.NORMAL, byIdx.getValue(8).state)
        assertEquals("ch7 bridged to ch8 must be NORMAL: ${byIdx[7]}", V8ChapterMarkState.NORMAL, byIdx.getValue(7).state)
        assertEquals("ch6 chained to ch7 must be NORMAL: ${byIdx[6]}", V8ChapterMarkState.NORMAL, byIdx.getValue(6).state)
        assertEquals("ch11 unrelated paste across ch12 cutaway must stay WRONG: ${byIdx[11]}", V8ChapterMarkState.WRONG, byIdx.getValue(11).state)
    }

    @Test
    fun detectsMiddleSliceDuplicatesWithLeadingNoteAndTrailingFooterAndExposesHelper() {
        fun uniqueOwnChapter(seed: Int, sentences: Int = 38): String {
            val prose = nonRepeatingProse(seed = seed, sentenceCount = sentences)
            return prose + "\n顾南衣推开武馆后门，沈听澜抱着刀匣站在廊下。老掌柜检查三江盟伏虎劲残谱。\n"
        }

        val refs = (0 until 5).map { idx ->
            V8ChapterInput(idx, "第${idx + 1}章", richCleanStory(idx))
        }
        val ch5Original = uniqueOwnChapter(seed = 20, sentences = 38)
        assertTrue(v8RepeatedNgramRatio(ch5Original.take(2_000)) < 0.35)

        val ch8LeadingAndTrailing =
            "各位读者好，今天更新稍微晚了一刻钟，还请大家多多包涵。\n" +
                ch5Original +
                "\n请记住本站最新地址每天更新不断档阅读愉快。"
        val ch9MissingEnding =
            ch5Original.substringBeforeLast("。\n") +
                "。\n另外补上一句完全不同的收尾文字用于验证中间切片查重生效。"
        val ch10Distinct = uniqueOwnChapter(seed = 80, sentences = 38)
        // Short (< 800 compact chars) chapter sharing only a middle slice should NOT trigger middle-slice dup detection.
        val shared480 = ch5Original.filter { it in '\u4e00'..'\u9fff' }.drop(250).take(480)
        val ch11TooShortForMidDup =
            nonRepeatingProse(seed = 120, sentenceCount = 3).trim() +
                shared480 +
                nonRepeatingProse(seed = 121, sentenceCount = 3).trim()

        val allChapters = refs + listOf(
            V8ChapterInput(5, "第6章 原章", ch5Original),
            V8ChapterInput(8, "第9章 带前后注重复", ch8LeadingAndTrailing),
            V8ChapterInput(9, "第10章 缺尾句重复", ch9MissingEnding),
            V8ChapterInput(10, "第11章 全新正文", ch10Distinct),
            V8ChapterInput(11, "第12章 短中段重合", ch11TooShortForMidDup)
        )

        val helperMatches = validator.findExactDuplicateMatches(
            chapters = allChapters,
            targetChapterIndexes = setOf(8, 9, 10, 11)
        )
        assertEquals(mapOf(8 to 5, 9 to 5), helperMatches)

        val runResult = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-mid-dup",
                chapters = allChapters,
                markableChapterIndexes = setOf(8, 9, 10),
                contextChapterIndexes = (0 until 5).toSet()
            )
        )
        val byIdx = runResult.marks.associateBy { it.chapterIndex }
        assertEquals(V8ChapterMarkState.WRONG, byIdx.getValue(8).state)
        assertTrue(byIdx.getValue(8).reasons.any { it.contains("v8 duplicateSuffixOf=5") })
        assertEquals(V8ChapterMarkState.WRONG, byIdx.getValue(9).state)
        assertTrue(byIdx.getValue(9).reasons.any { it.contains("v8 duplicateSuffixOf=5") })
        assertTrue(byIdx.getValue(10).reasons.none { it.contains("duplicate") })
    }

    @Test
    fun sparseAwareDualClusterRefinementBridgesWideGapAndLookbackWithoutCrossingTwoChapterCleanIsland() {
        val refs = (0 until 5).map { idx ->
            V8ChapterInput(idx, "第${idx + 1}章", richCleanStory(idx))
        }
        val cleanGuards = (5..10).map { idx ->
            V8ChapterInput(idx, "第${idx + 1}章", richCleanStory(idx))
        }
        val foreignBase = richUniqueProse(offset = 1_200, count = 24, castLead = "韩砚", foreign = true)
        val foreign20 = V8ChapterInput(
            20,
            "第21章",
            foreignBase + richUniqueProse(offset = 1_400, count = 10, castLead = "阿诺", foreign = true)
        )
        val foreignTail = (50..52).map { idx ->
            V8ChapterInput(
                idx,
                "第${idx + 1}章",
                foreignBase + richUniqueProse(offset = 1_600 + idx * 20, count = 10, castLead = "阿诺", foreign = true)
            )
        }
        // Own-cast prefix keeps chapter initially NORMAL/INCONCLUSIVE without OWN_CAST_CLEAN, while foreign suffix triggers DUAL_CAST.
        val holeSuffixContent = richUniqueProse(offset = 2_100, count = 12, castLead = "老掌柜") +
            richUniqueProse(offset = 2_300, count = 16, castLead = "韩砚", foreign = true)
        val lookbackHole15 = V8ChapterInput(15, "第16章", holeSuffixContent)
        val interiorHole35 = V8ChapterInput(35, "第36章", holeSuffixContent)

        val sparseResult = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-sparse-dual",
                chapters = refs + cleanGuards + listOf(lookbackHole15, foreign20, interiorHole35) + foreignTail,
                markableChapterIndexes = (5..10).toSet() + setOf(15, 20, 35, 50, 51, 52),
                contextChapterIndexes = (0 until 5).toSet()
            )
        )
        val sparsePlanByIdx = sparseResult.planningMarks.associateBy { it.chapterIndex }
        val sparseByIdx = sparseResult.marks.associateBy { it.chapterIndex }

        assertEquals(V8ChapterMarkState.NORMAL, sparseByIdx.getValue(10).state)
        assertTrue(
            "expected lookback hole ch15 within 16-chapter lookback before ch20 to get dual tail tag, got=${sparsePlanByIdx[15]}",
            sparsePlanByIdx.getValue(15).reasons.any {
                it == V8TailBoundarySelector.DUAL_CAST_BAD_TAIL_REASON ||
                    it == V8TailBoundarySelector.DUAL_BIGRAM_BAD_TAIL_REASON
            }
        )
        assertEquals(
            "expected ch35 between sparse ch20 and ch50 (gap=30) to be promoted WRONG, got=${sparseByIdx[35]}",
            V8ChapterMarkState.WRONG,
            sparseByIdx.getValue(35).state
        )

        // Adding 2 chapter-adjacent NORMALs (34, 35) strictly between 20 and 50 must prevent bridging 20 and 50.
        val cleanIsland34 = V8ChapterInput(34, "第35章", richCleanStory(34))
        val cleanIsland35 = V8ChapterInput(35, "第36章", richCleanStory(35))
        val blockedResult = validator.validate(
            V8SourceRunRequest(
                title = "武馆旧案",
                author = "test",
                sourceKey = "source-sparse-dual-blocked",
                chapters = refs + cleanGuards + listOf(lookbackHole15, foreign20, cleanIsland34, cleanIsland35) + foreignTail,
                markableChapterIndexes = (5..10).toSet() + setOf(15, 20, 34, 35, 50, 51, 52),
                contextChapterIndexes = (0 until 5).toSet()
            )
        )
        val blockedPlanByIdx = blockedResult.planningMarks.associateBy { it.chapterIndex }
        assertFalse(
            "2-chapter clean island (34, 35) must stop ch20..ch50 cluster bridging so ch15 is not dual-tagged",
            blockedPlanByIdx.getValue(15).reasons.any {
                it == V8TailBoundarySelector.DUAL_CAST_BAD_TAIL_REASON ||
                    it == V8TailBoundarySelector.DUAL_BIGRAM_BAD_TAIL_REASON
            }
        )
    }

    private fun richCleanStory(seed: Int): String {
        val locales = listOf("东廊石阶", "西厢茶案", "后圃井栏", "南轩竹榻", "前厅木桌", "偏屋药碾", "青砖天井", "松下石凳")
        val props = listOf("粗瓷碗", "铁算盘", "檀香盒", "朱漆匣", "绿萼梅", "竹青砚", "油纸帖", "麻绳捆")
        val weathers = listOf("微雨斜飘", "暮色渐浓", "晨露未晞", "晚风拂檐", "薄雾初散", "晴光入窗", "寒风掠梢", "月影挪移")
        val locale = locales[seed % locales.size]
        val prop = props[seed % props.size]
        val weather = weathers[seed % weathers.size]
        val units = listOf(
            "顾南衣走过${locale}边沿，${weather}之际看见青砖缝里积水微晃，沈听澜抱着刀匣站在廊下低声提醒他今日三江盟来访不同寻常。\n",
            "老掌柜从${locale}下取出一卷泛黄伏虎劲拳谱，顾南衣借着昏黄油灯翻看${prop}旁夹着的批注，发现北境残案和黑水寨的密信竟然互相印证。\n",
            "三江盟使者坐在${locale}附近饮茶，顾南衣盯着对方放在${prop}旁的旧痕，与沈听澜交换眼神后不动声色试探北境旧事。\n",
            "后巷突然响起急促铜哨，${weather}之中顾南衣收住气血率先掠过${locale}，沈听澜拔刀封住墙头退路，拦下两名前来窥探黑水寨的探子。\n"
        )
        return buildString {
            repeat(24) { round ->
                append(units[(seed + round) % units.size])
            }
        }
    }

    private fun foreignChapter(): List<String> {
        return listOf(
            "韩砚站在太空港候机厅，透明穹顶外的货运飞船缓慢升空，机械警卫扫描着每一张通行证。",
            "阿诺把芯片藏进袖口，低声说第九殖民区已经失联，星网只剩下一段被截断的求救信号。",
            "指挥官在全息沙盘上标出跃迁坐标，蓝色光点穿过小行星带，最后停在废弃矿站旁边。"
        )
    }

    private fun mark(index: Int, state: V8ChapterMarkState): V8ChapterMarkResult {
        return V8ChapterMarkResult(
            chapterIndex = index,
            chapterTitle = "第${index + 1}章",
            state = state,
            confidence = 0.9,
            qualityType = null,
            suggestionState = if (state == V8ChapterMarkState.WRONG) {
                V8NovelStateOutputType.POLLUTED_SUFFIX
            } else {
                V8NovelStateOutputType.NORMAL
            },
            action = if (state == V8ChapterMarkState.WRONG) V8CleanAction.MARK_ONLY else V8CleanAction.KEEP,
            reasons = emptyList()
        )
    }

    private class RecordingSemanticModel : V8SemanticModel {
        private val delegate = V8SparseSemanticModel()
        val calls = ArrayList<BuildCall>()

        override fun build(
            referenceTexts: List<String>,
            currentText: String,
            futureTexts: List<String>,
            config: V8PsbmtConfig
        ): V8SemanticSpace {
            calls.add(BuildCall(referenceTexts, currentText, futureTexts))
            return delegate.build(referenceTexts, currentText, futureTexts, config)
        }
    }

    private data class BuildCall(
        val referenceTexts: List<String>,
        val currentText: String,
        val futureTexts: List<String>
    )
}
