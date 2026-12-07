package com.ldp.reader.sourceengine.content.v8

import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8CleanAction
import com.ldp.reader.sourceengine.content.v8.V8NovelStateOutputType
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8DiagnosticSink
import com.ldp.reader.sourceengine.content.v8.V8SparseSemanticModel
import org.junit.Assert.assertEquals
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
