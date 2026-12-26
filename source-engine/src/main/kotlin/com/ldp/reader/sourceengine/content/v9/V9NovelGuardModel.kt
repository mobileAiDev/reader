package com.ldp.reader.sourceengine.content.v9

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.exp

/** Calibrated thresholds and sequence budgets for [V9NovelGuardModel] and [V9CognitiveChapterValidator]. */
data class V9ModelThresholds(
    val soupProbThreshold: Float = 0.55f,
    val paraContamThreshold: Float = 0.55f,
    val cutProbThreshold: Float = 0.45f,
    val styleCosineThreshold: Float = 0.45f,
    val styleMatchProbThreshold: Float = 0.40f,
    val foreignChapterProbThreshold: Float = 0.55f,
    val midSpliceProbThreshold: Float = 0.50f,
    val nonStoryProbThreshold: Float = 0.60f,
    val localCoherenceProbeMin: Float = 0.05f,
    val borderlineLow: Float = 0.25f,
    val borderlineHigh: Float = 0.75f,
    val fastSeqLen: Int = V9Tokenizer.DEFAULT_MAX_SEQ_LEN,
    val fullSeqLen: Int = MAX_FULL_SEQ_LEN,
    val maxParas: Int = V9Tokenizer.DEFAULT_MAX_PARAS,
    val storyAnomalyProbThreshold: Float = 1.0f,
    val cutLocalizationMinProb: Float = 0.45f,
    val soupStyleCorroborationMaxMatch: Float = 0.65f,
    val soupUnconditionalThreshold: Float = 0.92f,
    val jointForeignProbThreshold: Float = 0.92f,
    val jointForeignMaxStyleMatch: Float = 0.18f,
    val jointForeignMaxStyleCos: Float = 0.35f,
    val jointForeignMaxCleanProb: Float = 0.05f,
    val coldStartForeignProbThreshold: Float = 0.70f,
    val coldStartMaxCleanProb: Float = 0.25f,
    val coldStartLocalProbeMin: Float = 0.115f,
    val foreignLogOddsThreshold: Float = 100.0f,
    val coldStartForeignLogOddsThreshold: Float = 100.0f
) {
    init {
        require(fastSeqLen in 4..fullSeqLen) {
            "fastSeqLen ($fastSeqLen) must be in 4..fullSeqLen ($fullSeqLen)"
        }
        require(fullSeqLen in 4..MAX_FULL_SEQ_LEN) {
            "fullSeqLen ($fullSeqLen) must be in 4..$MAX_FULL_SEQ_LEN"
        }
        require(maxParas >= 1) { "maxParas must be >= 1, got $maxParas" }
    }

    companion object {
        const val MAX_FULL_SEQ_LEN = 4096

        /** Canonical calibrated thresholds matching bundled V10 `config.json`. */
        val V10_CALIBRATED = V9ModelThresholds(
            soupProbThreshold = 0.25f,
            paraContamThreshold = 0.96f,
            cutProbThreshold = 0.92f,
            styleCosineThreshold = 0.05f,
            styleMatchProbThreshold = 0.10f,
            foreignChapterProbThreshold = 0.96f,
            midSpliceProbThreshold = 0.85f,
            nonStoryProbThreshold = 0.70f,
            localCoherenceProbeMin = 0.02f,
            borderlineLow = 0.35f,
            borderlineHigh = 0.85f,
            fastSeqLen = 1280,
            fullSeqLen = 2048,
            maxParas = 96,
            storyAnomalyProbThreshold = 0.97f,
            cutLocalizationMinProb = 0.45f,
            soupStyleCorroborationMaxMatch = 0.60f,
            soupUnconditionalThreshold = 0.92f,
            jointForeignProbThreshold = 0.94f,
            jointForeignMaxStyleMatch = 0.35f,
            jointForeignMaxStyleCos = 0.30f,
            jointForeignMaxCleanProb = 0.03f,
            coldStartForeignProbThreshold = 0.75f,
            coldStartMaxCleanProb = 0.25f,
            coldStartLocalProbeMin = 0.0f,
            foreignLogOddsThreshold = 3.5f,
            coldStartForeignLogOddsThreshold = 100.0f
        )

        /** Canonical calibrated thresholds matching bundled PK-winner V11 `config.json`. */
        val V11_CALIBRATED = V9ModelThresholds(
            soupProbThreshold = 0.45f,
            paraContamThreshold = 0.998f,
            cutProbThreshold = 0.98f,
            styleCosineThreshold = 0.10f,
            styleMatchProbThreshold = 0.08f,
            foreignChapterProbThreshold = 0.96f,
            midSpliceProbThreshold = 0.85f,
            nonStoryProbThreshold = 0.90f,
            localCoherenceProbeMin = 0.0f,
            borderlineLow = 0.35f,
            borderlineHigh = 0.85f,
            fastSeqLen = 1280,
            fullSeqLen = 2048,
            maxParas = 96,
            storyAnomalyProbThreshold = 0.97f,
            cutLocalizationMinProb = 0.45f,
            soupStyleCorroborationMaxMatch = 0.70f,
            soupUnconditionalThreshold = 0.92f,
            jointForeignProbThreshold = 0.94f,
            jointForeignMaxStyleMatch = 0.35f,
            jointForeignMaxStyleCos = 0.30f,
            jointForeignMaxCleanProb = 0.03f,
            coldStartForeignProbThreshold = 0.65f,
            coldStartMaxCleanProb = 0.25f,
            coldStartLocalProbeMin = 0.0f,
            foreignLogOddsThreshold = 3.8f,
            coldStartForeignLogOddsThreshold = 100.0f
        )

        /** Serializes thresholds to JSON using snake_case keys matching `config.json`. */
        fun toJson(thresholds: V9ModelThresholds): String {
            val obj = JsonObject()
            obj.addProperty("soup_prob_threshold", thresholds.soupProbThreshold)
            obj.addProperty("para_contam_threshold", thresholds.paraContamThreshold)
            obj.addProperty("cut_prob_threshold", thresholds.cutProbThreshold)
            obj.addProperty("style_cosine_threshold", thresholds.styleCosineThreshold)
            obj.addProperty("style_match_prob_threshold", thresholds.styleMatchProbThreshold)
            obj.addProperty("foreign_chapter_prob_threshold", thresholds.foreignChapterProbThreshold)
            obj.addProperty("story_anomaly_prob_threshold", thresholds.storyAnomalyProbThreshold)
            obj.addProperty("mid_splice_prob_threshold", thresholds.midSpliceProbThreshold)
            obj.addProperty("cut_localization_min_prob", thresholds.cutLocalizationMinProb)
            obj.addProperty("non_story_prob_threshold", thresholds.nonStoryProbThreshold)
            obj.addProperty("local_coherence_probe_min", thresholds.localCoherenceProbeMin)
            obj.addProperty("borderline_low", thresholds.borderlineLow)
            obj.addProperty("borderline_high", thresholds.borderlineHigh)
            obj.addProperty("fast_seq_len", thresholds.fastSeqLen)
            obj.addProperty("full_seq_len", thresholds.fullSeqLen)
            obj.addProperty("max_paras", thresholds.maxParas)
            obj.addProperty("soup_style_corroboration_max_match", thresholds.soupStyleCorroborationMaxMatch)
            obj.addProperty("soup_unconditional_threshold", thresholds.soupUnconditionalThreshold)
            obj.addProperty("joint_foreign_prob_threshold", thresholds.jointForeignProbThreshold)
            obj.addProperty("joint_foreign_max_style_match", thresholds.jointForeignMaxStyleMatch)
            obj.addProperty("joint_foreign_max_style_cos", thresholds.jointForeignMaxStyleCos)
            obj.addProperty("joint_foreign_max_clean_prob", thresholds.jointForeignMaxCleanProb)
            obj.addProperty("cold_start_foreign_prob_threshold", thresholds.coldStartForeignProbThreshold)
            obj.addProperty("cold_start_max_clean_prob", thresholds.coldStartMaxCleanProb)
            obj.addProperty("cold_start_local_probe_min", thresholds.coldStartLocalProbeMin)
            obj.addProperty("foreign_log_odds_threshold", thresholds.foreignLogOddsThreshold)
            obj.addProperty("cold_start_foreign_log_odds_threshold", thresholds.coldStartForeignLogOddsThreshold)
            return obj.toString()
        }

        /** Parses thresholds from JSON string (`thresholds` block or root object), defaulting missing fields. */
        fun fromJson(
            json: String,
            defaults: V9ModelThresholds = V9ModelThresholds(),
            sourceLabel: String = "JSON"
        ): V9ModelThresholds {
            val parsed = JsonParser.parseString(json)
            require(parsed.isJsonObject) {
                "V9 config.json must be a JSON object: $sourceLabel"
            }
            val root = parsed.asJsonObject
            val obj = if (root.has("thresholds") && root.get("thresholds").isJsonObject) {
                root.getAsJsonObject("thresholds")
            } else {
                root
            }
            return V9ModelThresholds(
                soupProbThreshold = readFloat(obj, defaults.soupProbThreshold, "soupProbThreshold", "soup_prob_threshold"),
                paraContamThreshold = readFloat(obj, defaults.paraContamThreshold, "paraContamThreshold", "para_contam_threshold"),
                cutProbThreshold = readFloat(obj, defaults.cutProbThreshold, "cutProbThreshold", "cut_prob_threshold"),
                styleCosineThreshold = readFloat(obj, defaults.styleCosineThreshold, "styleCosineThreshold", "style_cosine_threshold"),
                styleMatchProbThreshold = readFloat(obj, defaults.styleMatchProbThreshold, "styleMatchProbThreshold", "style_match_prob_threshold"),
                foreignChapterProbThreshold = readFloat(obj, defaults.foreignChapterProbThreshold, "foreignChapterProbThreshold", "foreign_chapter_prob_threshold"),
                midSpliceProbThreshold = readFloat(obj, defaults.midSpliceProbThreshold, "midSpliceProbThreshold", "mid_splice_prob_threshold"),
                nonStoryProbThreshold = readFloat(obj, defaults.nonStoryProbThreshold, "nonStoryProbThreshold", "non_story_prob_threshold"),
                localCoherenceProbeMin = readFloat(obj, defaults.localCoherenceProbeMin, "localCoherenceProbeMin", "local_coherence_probe_min"),
                borderlineLow = readFloat(obj, defaults.borderlineLow, "borderlineLow", "borderline_low"),
                borderlineHigh = readFloat(obj, defaults.borderlineHigh, "borderlineHigh", "borderline_high"),
                fastSeqLen = readInt(obj, defaults.fastSeqLen, "fastSeqLen", "fast_seq_len"),
                fullSeqLen = readInt(obj, defaults.fullSeqLen, "fullSeqLen", "full_seq_len"),
                maxParas = readInt(obj, defaults.maxParas, "maxParas", "max_paras"),
                storyAnomalyProbThreshold = readFloat(
                    obj,
                    defaults.storyAnomalyProbThreshold,
                    "storyAnomalyProbThreshold",
                    "story_anomaly_prob_threshold"
                ),
                cutLocalizationMinProb = readFloat(
                    obj,
                    defaults.cutLocalizationMinProb,
                    "cutLocalizationMinProb",
                    "cut_localization_min_prob"
                ),
                soupStyleCorroborationMaxMatch = readFloat(
                    obj,
                    defaults.soupStyleCorroborationMaxMatch,
                    "soupStyleCorroborationMaxMatch",
                    "soup_style_corroboration_max_match"
                ),
                soupUnconditionalThreshold = readFloat(
                    obj,
                    defaults.soupUnconditionalThreshold,
                    "soupUnconditionalThreshold",
                    "soup_unconditional_threshold"
                ),
                jointForeignProbThreshold = readFloat(
                    obj,
                    defaults.jointForeignProbThreshold,
                    "jointForeignProbThreshold",
                    "joint_foreign_prob_threshold"
                ),
                jointForeignMaxStyleMatch = readFloat(
                    obj,
                    defaults.jointForeignMaxStyleMatch,
                    "jointForeignMaxStyleMatch",
                    "joint_foreign_max_style_match"
                ),
                jointForeignMaxStyleCos = readFloat(
                    obj,
                    defaults.jointForeignMaxStyleCos,
                    "jointForeignMaxStyleCos",
                    "joint_foreign_max_style_cos"
                ),
                jointForeignMaxCleanProb = readFloat(
                    obj,
                    defaults.jointForeignMaxCleanProb,
                    "jointForeignMaxCleanProb",
                    "joint_foreign_max_clean_prob"
                ),
                coldStartForeignProbThreshold = readFloat(
                    obj,
                    defaults.coldStartForeignProbThreshold,
                    "coldStartForeignProbThreshold",
                    "cold_start_foreign_prob_threshold"
                ),
                coldStartMaxCleanProb = readFloat(
                    obj,
                    defaults.coldStartMaxCleanProb,
                    "coldStartMaxCleanProb",
                    "cold_start_max_clean_prob"
                ),
                coldStartLocalProbeMin = readFloat(
                    obj,
                    defaults.coldStartLocalProbeMin,
                    "coldStartLocalProbeMin",
                    "cold_start_local_probe_min"
                ),
                foreignLogOddsThreshold = readFloat(
                    obj,
                    defaults.foreignLogOddsThreshold,
                    "foreignLogOddsThreshold",
                    "foreign_log_odds_threshold"
                ),
                coldStartForeignLogOddsThreshold = readFloat(
                    obj,
                    defaults.coldStartForeignLogOddsThreshold,
                    "coldStartForeignLogOddsThreshold",
                    "cold_start_foreign_log_odds_threshold"
                )
            )
        }

        /** Alias for [fromJson] supporting callers expecting `parseJson`. */
        fun parseJson(
            json: String,
            defaults: V9ModelThresholds = V9ModelThresholds()
        ): V9ModelThresholds = fromJson(json, defaults)

        /** Loads thresholds from [configFile] (`thresholds` block or root object), defaulting missing fields to [defaults]. */
        fun fromConfigFile(
            configFile: File,
            defaults: V9ModelThresholds = V9ModelThresholds()
        ): V9ModelThresholds {
            return fromJson(
                json = configFile.readText(Charsets.UTF_8),
                defaults = defaults,
                sourceLabel = configFile.absolutePath
            )
        }

        private fun readFloat(obj: JsonObject, default: Float, vararg keys: String): Float {
            for (key in keys) {
                val elem = obj.get(key)
                if (elem != null && !elem.isJsonNull) {
                    return elem.asFloat
                }
            }
            return default
        }

        private fun readInt(obj: JsonObject, default: Int, vararg keys: String): Int {
            for (key in keys) {
                val elem = obj.get(key)
                if (elem != null && !elem.isJsonNull) {
                    return elem.asInt
                }
            }
            return default
        }
    }
}

/** Neural per-paragraph and chapter-level predictions emitted by [V9ChapterAnalyzer.analyzeChapter]. */
data class V9ChapterAnalysis(
    val paraContamProbs: FloatArray,
    val paraGainPreds: FloatArray,
    val paraProbeSummary: Array<FloatArray>,
    val chapterProbs: FloatArray,
    val soupProb: Float,
    val cutParaIndex: Int?,
    val cutProb: Float,
    val styleVec: FloatArray,
    val styleMatch: Float,
    val memStyleNext: FloatArray,
    val memPlotNext: FloatArray,
    val tttEmbed: FloatArray,
    val latencyMs: Long,
    val usedFullResolution: Boolean
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is V9ChapterAnalysis) return false
        return soupProb == other.soupProb &&
            cutParaIndex == other.cutParaIndex &&
            cutProb == other.cutProb &&
            styleMatch == other.styleMatch &&
            latencyMs == other.latencyMs &&
            usedFullResolution == other.usedFullResolution &&
            paraContamProbs.contentEquals(other.paraContamProbs) &&
            paraGainPreds.contentEquals(other.paraGainPreds) &&
            paraProbeSummary.contentDeepEquals(other.paraProbeSummary) &&
            chapterProbs.contentEquals(other.chapterProbs) &&
            styleVec.contentEquals(other.styleVec) &&
            memStyleNext.contentEquals(other.memStyleNext) &&
            memPlotNext.contentEquals(other.memPlotNext) &&
            tttEmbed.contentEquals(other.tttEmbed)
    }

    override fun hashCode(): Int {
        var result = paraContamProbs.contentHashCode()
        result = 31 * result + paraGainPreds.contentHashCode()
        result = 31 * result + paraProbeSummary.contentDeepHashCode()
        result = 31 * result + chapterProbs.contentHashCode()
        result = 31 * result + soupProb.hashCode()
        result = 31 * result + (cutParaIndex ?: -1)
        result = 31 * result + cutProb.hashCode()
        result = 31 * result + styleVec.contentHashCode()
        result = 31 * result + styleMatch.hashCode()
        result = 31 * result + memStyleNext.contentHashCode()
        result = 31 * result + memPlotNext.contentHashCode()
        result = 31 * result + tttEmbed.contentHashCode()
        result = 31 * result + latencyMs.hashCode()
        result = 31 * result + usedFullResolution.hashCode()
        return result
    }

    companion object {
        const val CHAPTER_CLASS_CLEAN_CONTIGUOUS = 0
        const val CHAPTER_CLASS_WHOLE_FOREIGN = 1
        const val CHAPTER_CLASS_MID_SPLICE = 2
        const val CHAPTER_CLASS_VIP_SOUP = 3
        const val CHAPTER_CLASS_NON_STORY_OR_STUB = 4
        const val NUM_CHAPTER_CLASSES = 5
        const val PROBE_SUMMARY_DIM = 3
        const val STYLE_DIM = V9BookMemorySnapshot.STYLE_CENTROID_SIZE
        const val TTT_DIM = V9BookMemorySnapshot.TTT_IN_DIM
    }
}

/** Contract for running single-chapter V9 NovelGuard neural inference. */
interface V9ChapterAnalyzer {
    val thresholds: V9ModelThresholds

    fun analyzeChapter(
        prevTail: String?,
        paragraphs: List<String>,
        nextHead: String?,
        memStyleIn: FloatArray = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
        memPlotIn: FloatArray = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE),
        maxSeqLen: Int = thresholds.fastSeqLen,
        allowFullResolutionRetry: Boolean = true
    ): V9ChapterAnalysis
}

/**
 * ONNX Runtime JVM bridge for `NovelGuardNet` (`novel-guard-v9-onnx`).
 *
 * Implements adaptive `1280 -> 4096` sequence resolution retry on borderline chapters and
 * maps merged paragraph slot predictions back to the caller's exact input paragraph indices.
 */
class V9NovelGuardModel(
    modelFile: File,
    vocabFile: File,
    intraOpNumThreads: Int = 0,
    thresholds: V9ModelThresholds = V9ModelThresholds()
) : V9ChapterAnalyzer, AutoCloseable {

    override val thresholds: V9ModelThresholds = File(modelFile.parentFile, CONFIG_FILE_NAME).let { cfg ->
        if (cfg.isFile) V9ModelThresholds.fromConfigFile(cfg, thresholds) else thresholds
    }

    private val environment: OrtEnvironment
    private val session: OrtSession
    private val tokenizer: V9Tokenizer
    private val closed = AtomicBoolean(false)

    init {
        require(modelFile.isFile) { "V9 ONNX model file does not exist: ${modelFile.absolutePath}" }
        require(vocabFile.isFile) { "V9 vocab file does not exist: ${vocabFile.absolutePath}" }
        tokenizer = V9Tokenizer.fromVocabFile(vocabFile)
        environment = OrtEnvironment.getEnvironment()
        session = OrtSession.SessionOptions().use { options ->
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            // Disable arena/pattern pre-allocation for dynamic seqLen/numParas shapes to keep RSS parity.
            options.setMemoryPatternOptimization(false)
            options.setCPUArenaAllocator(false)
            options.setInterOpNumThreads(1)
            if (intraOpNumThreads > 0) {
                options.setIntraOpNumThreads(intraOpNumThreads)
            }
            environment.createSession(modelFile.absolutePath, options)
        }
        val missingInputs = REQUIRED_INPUT_NAMES - session.inputNames
        val missingOutputs = REQUIRED_OUTPUT_NAMES - session.outputNames
        require(missingInputs.isEmpty() && missingOutputs.isEmpty()) {
            "Invalid NovelGuard ONNX I/O contract at ${modelFile.name}: " +
                "missingInputs=$missingInputs, missingOutputs=$missingOutputs"
        }
    }

    val inputNames: Set<String>
        get() = session.inputNames

    val outputNames: Set<String>
        get() = session.outputNames

    override fun analyzeChapter(
        prevTail: String?,
        paragraphs: List<String>,
        nextHead: String?,
        memStyleIn: FloatArray,
        memPlotIn: FloatArray,
        maxSeqLen: Int,
        allowFullResolutionRetry: Boolean
    ): V9ChapterAnalysis {
        check(!closed.get()) { "V9NovelGuardModel has been closed" }
        require(memStyleIn.size == V9BookMemorySnapshot.MEM_STYLE_SIZE) {
            "Expected memStyleIn size ${V9BookMemorySnapshot.MEM_STYLE_SIZE}, got ${memStyleIn.size}"
        }
        require(memPlotIn.size == V9BookMemorySnapshot.MEM_PLOT_SIZE) {
            "Expected memPlotIn size ${V9BookMemorySnapshot.MEM_PLOT_SIZE}, got ${memPlotIn.size}"
        }
        require(maxSeqLen in 4..thresholds.fullSeqLen) {
            "maxSeqLen ($maxSeqLen) must be in 4..${thresholds.fullSeqLen}"
        }

        if (paragraphs.isEmpty()) {
            val chapterProbs = FloatArray(V9ChapterAnalysis.NUM_CHAPTER_CLASSES)
            chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_NON_STORY_OR_STUB] = 1f
            return V9ChapterAnalysis(
                paraContamProbs = FloatArray(0),
                paraGainPreds = FloatArray(0),
                paraProbeSummary = emptyArray(),
                chapterProbs = chapterProbs,
                soupProb = 0f,
                cutParaIndex = null,
                cutProb = 0f,
                styleVec = FloatArray(V9ChapterAnalysis.STYLE_DIM),
                styleMatch = 0f,
                memStyleNext = memStyleIn.copyOf(),
                memPlotNext = memPlotIn.copyOf(),
                tttEmbed = FloatArray(V9ChapterAnalysis.TTT_DIM),
                latencyMs = 0L,
                usedFullResolution = false
            )
        }

        val startedNs = System.nanoTime()
        val fastEncoded = tokenizer.packChapter(
            prevTail = prevTail,
            paragraphs = paragraphs,
            nextHead = nextHead,
            maxSeqLen = maxSeqLen,
            maxParas = thresholds.maxParas,
            padToMaxSeqLen = false,
            padToMaxParas = false
        )
        val firstPass = runSinglePass(
            encoded = fastEncoded,
            memStyleIn = memStyleIn,
            memPlotIn = memPlotIn,
            originalParaCount = paragraphs.size,
            startedNs = startedNs,
            usedFullResolution = false
        )

        if (!shouldRetryFullResolution(firstPass, fastEncoded.wasTruncated, maxSeqLen, allowFullResolutionRetry)) {
            return firstPass
        }

        val fullEncoded = tokenizer.packChapter(
            prevTail = prevTail,
            paragraphs = paragraphs,
            nextHead = nextHead,
            maxSeqLen = thresholds.fullSeqLen,
            maxParas = thresholds.maxParas,
            padToMaxSeqLen = false,
            padToMaxParas = false
        )
        if (fullEncoded == fastEncoded) {
            return firstPass
        }

        return runSinglePass(
            encoded = fullEncoded,
            memStyleIn = memStyleIn,
            memPlotIn = memPlotIn,
            originalParaCount = paragraphs.size,
            startedNs = startedNs,
            usedFullResolution = true
        )
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            session.close()
        }
    }

    internal fun shouldRetryFullResolution(
        analysis: V9ChapterAnalysis,
        wasTruncated: Boolean,
        maxSeqLen: Int,
        allowFullResolutionRetry: Boolean
    ): Boolean {
        return Companion.shouldRetryFullResolution(
            analysis = analysis,
            thresholds = thresholds,
            wasTruncated = wasTruncated,
            maxSeqLen = maxSeqLen,
            allowFullResolutionRetry = allowFullResolutionRetry
        )
    }

    internal fun isHighConfidenceWholeChapterTerminal(analysis: V9ChapterAnalysis): Boolean {
        return Companion.isHighConfidenceWholeChapterTerminal(analysis, thresholds)
    }

    private fun isBorderline(analysis: V9ChapterAnalysis): Boolean {
        return Companion.isBorderline(analysis, thresholds)
    }

    private fun hasAnyAnomalySignal(analysis: V9ChapterAnalysis): Boolean {
        return Companion.hasAnyAnomalySignal(analysis, thresholds)
    }

    private fun runSinglePass(
        encoded: V9EncodedChapter,
        memStyleIn: FloatArray,
        memPlotIn: FloatArray,
        originalParaCount: Int,
        startedNs: Long,
        usedFullResolution: Boolean
    ): V9ChapterAnalysis {
        val seqLen = encoded.actualSeqLen
        val numParas = encoded.actualNumParas
        require(seqLen >= 3 && numParas >= 1) {
            "Encoded chapter must have non-empty tokens and paragraphs (seqLen=$seqLen, numParas=$numParas)"
        }

        val inputIdsLong = LongArray(seqLen) { encoded.inputIds[it].toLong() }
        val attentionMaskLong = LongArray(seqLen) { encoded.attentionMask[it].toLong() }
        val segmentIdsLong = LongArray(seqLen) { encoded.segmentIds[it].toLong() }
        val paraPositionsLong = LongArray(numParas) { encoded.paraPositions[it].toLong() }

        val inputs = LinkedHashMap<String, OnnxTensor>(7)
        return try {
            inputs[INPUT_IDS] = OnnxTensor.createTensor(
                environment,
                LongBuffer.wrap(inputIdsLong),
                longArrayOf(1L, seqLen.toLong())
            )
            inputs[ATTENTION_MASK] = OnnxTensor.createTensor(
                environment,
                LongBuffer.wrap(attentionMaskLong),
                longArrayOf(1L, seqLen.toLong())
            )
            inputs[SEGMENT_IDS] = OnnxTensor.createTensor(
                environment,
                LongBuffer.wrap(segmentIdsLong),
                longArrayOf(1L, seqLen.toLong())
            )
            inputs[PARA_POSITIONS] = OnnxTensor.createTensor(
                environment,
                LongBuffer.wrap(paraPositionsLong),
                longArrayOf(1L, numParas.toLong())
            )
            inputs[PARA_MASK] = OnnxTensor.createTensor(
                environment,
                FloatBuffer.wrap(encoded.paraMask),
                longArrayOf(1L, numParas.toLong())
            )
            inputs[MEM_STYLE_IN] = OnnxTensor.createTensor(
                environment,
                FloatBuffer.wrap(memStyleIn),
                longArrayOf(1L, V9BookMemorySnapshot.MEM_STYLE_SLOTS.toLong(), V9BookMemorySnapshot.SLOT_DIM.toLong())
            )
            inputs[MEM_PLOT_IN] = OnnxTensor.createTensor(
                environment,
                FloatBuffer.wrap(memPlotIn),
                longArrayOf(1L, V9BookMemorySnapshot.MEM_PLOT_SLOTS.toLong(), V9BookMemorySnapshot.SLOT_DIM.toLong())
            )

            session.run(inputs).use { result ->
                val styleVec = readFloatTensor(result, OUTPUT_STYLE_VEC, V9ChapterAnalysis.STYLE_DIM)
                val styleMatchArr = readFloatTensor(result, OUTPUT_STYLE_MATCH, 1)
                val slotContamLogits = readFloatTensor(result, OUTPUT_PARA_CONTAM_LOGITS, numParas)
                val slotGainPreds = readFloatTensor(result, OUTPUT_PARA_GAIN_PRED, numParas)
                val slotProbeFlat = readFloatTensor(
                    result,
                    OUTPUT_PARA_PROBE_SUMMARY,
                    numParas * V9ChapterAnalysis.PROBE_SUMMARY_DIM
                )
                val chapterLogits = readFloatTensor(result, OUTPUT_CHAPTER_LOGITS, V9ChapterAnalysis.NUM_CHAPTER_CLASSES)
                val soupLogitArr = readFloatTensor(result, OUTPUT_SOUP_LOGIT, 1)
                val cutLogits = readFloatTensor(result, OUTPUT_CUT_LOGITS, numParas + 1)
                val memStyleNext = readFloatTensor(result, OUTPUT_MEM_STYLE_NEXT, V9BookMemorySnapshot.MEM_STYLE_SIZE)
                val memPlotNext = readFloatTensor(result, OUTPUT_MEM_PLOT_NEXT, V9BookMemorySnapshot.MEM_PLOT_SIZE)
                val tttEmbed = if (OUTPUT_TTT_EMBED in session.outputNames) {
                    readFloatTensor(result, OUTPUT_TTT_EMBED, V9ChapterAnalysis.TTT_DIM)
                } else {
                    styleVec.copyOf()
                }

                val paraContamProbs = FloatArray(originalParaCount)
                val paraGainPreds = FloatArray(originalParaCount)
                val paraProbeSummary = Array(originalParaCount) { FloatArray(V9ChapterAnalysis.PROBE_SUMMARY_DIM) }

                encoded.mergedParagraphIndices.forEachIndexed { slotIdx, origRange ->
                    val contamProb = sigmoid(slotContamLogits[slotIdx])
                    val gainPred = slotGainPreds[slotIdx]
                    val probeOffset = slotIdx * V9ChapterAnalysis.PROBE_SUMMARY_DIM
                    val rBook = slotProbeFlat[probeOffset]
                    val rLocal = slotProbeFlat[probeOffset + 1]
                    val rSink = slotProbeFlat[probeOffset + 2]
                    for (origIdx in origRange) {
                        paraContamProbs[origIdx] = contamProb
                        paraGainPreds[origIdx] = gainPred
                        paraProbeSummary[origIdx][0] = rBook
                        paraProbeSummary[origIdx][1] = rLocal
                        paraProbeSummary[origIdx][2] = rSink
                    }
                }

                val chapterProbs = softmax(chapterLogits)
                val soupProb = sigmoid(soupLogitArr[0])

                val cutProbs = softmax(cutLogits)
                var bestAllIdx = 0
                var bestAllProb = cutProbs[0]
                for (i in 1..numParas) {
                    if (cutProbs[i] > bestAllProb) {
                        bestAllProb = cutProbs[i]
                        bestAllIdx = i
                    }
                }
                var bestParaSlot = 0
                var bestParaCutProb = cutProbs[0]
                for (i in 1 until numParas) {
                    if (cutProbs[i] > bestParaCutProb) {
                        bestParaCutProb = cutProbs[i]
                        bestParaSlot = i
                    }
                }
                val cutLocFloor = minOf(thresholds.cutProbThreshold, thresholds.cutLocalizationMinProb)
                val cutParaIndex = if (bestAllIdx < numParas && bestAllProb >= cutLocFloor) {
                    encoded.mergedParagraphIndices[bestAllIdx].first
                } else {
                    null
                }
                val cutProb = if (cutParaIndex != null) bestAllProb else bestParaCutProb
                val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)

                V9ChapterAnalysis(
                    paraContamProbs = paraContamProbs,
                    paraGainPreds = paraGainPreds,
                    paraProbeSummary = paraProbeSummary,
                    chapterProbs = chapterProbs,
                    soupProb = soupProb,
                    cutParaIndex = cutParaIndex,
                    cutProb = cutProb,
                    styleVec = styleVec,
                    styleMatch = styleMatchArr[0],
                    memStyleNext = memStyleNext,
                    memPlotNext = memPlotNext,
                    tttEmbed = tttEmbed,
                    latencyMs = elapsedMs,
                    usedFullResolution = usedFullResolution
                )
            }
        } finally {
            inputs.values.forEach { tensor -> tensor.close() }
        }
    }

    private fun readFloatTensor(result: OrtSession.Result, name: String, expectedElements: Int): FloatArray {
        val optional = result.get(name)
        check(optional.isPresent) { "Missing ONNX output tensor '$name'" }
        val tensor = optional.get() as? OnnxTensor
            ?: error("Expected OnnxTensor for output '$name', got ${optional.get().javaClass.name}")
        val buf = tensor.floatBuffer
        val actual = buf.remaining()
        check(actual == expectedElements) {
            "Unexpected element count for output '$name': expected $expectedElements, got $actual"
        }
        val out = FloatArray(expectedElements)
        buf.get(out)
        for (v in out) {
            check(v.isFinite()) { "Non-finite value in ONNX output '$name': $v" }
        }
        return out
    }

    companion object {
        const val CONFIG_FILE_NAME = "config.json"

        const val INPUT_IDS = "input_ids"
        const val ATTENTION_MASK = "attention_mask"
        const val SEGMENT_IDS = "segment_ids"
        const val PARA_POSITIONS = "para_positions"
        const val PARA_MASK = "para_mask"
        const val MEM_STYLE_IN = "mem_style_in"
        const val MEM_PLOT_IN = "mem_plot_in"

        const val OUTPUT_STYLE_VEC = "style_vec"
        const val OUTPUT_STYLE_MATCH = "style_match"
        const val OUTPUT_PARA_CONTAM_LOGITS = "para_contam_logits"
        const val OUTPUT_PARA_GAIN_PRED = "para_gain_pred"
        const val OUTPUT_PARA_PROBE_SUMMARY = "para_probe_summary"
        const val OUTPUT_CHAPTER_LOGITS = "chapter_logits"
        const val OUTPUT_SOUP_LOGIT = "soup_logit"
        const val OUTPUT_CUT_LOGITS = "cut_logits"
        const val OUTPUT_MEM_STYLE_NEXT = "mem_style_next"
        const val OUTPUT_MEM_PLOT_NEXT = "mem_plot_next"
        const val OUTPUT_TTT_EMBED = "ttt_embed"

        val REQUIRED_INPUT_NAMES = setOf(
            INPUT_IDS,
            ATTENTION_MASK,
            SEGMENT_IDS,
            PARA_POSITIONS,
            PARA_MASK,
            MEM_STYLE_IN,
            MEM_PLOT_IN
        )

        val REQUIRED_OUTPUT_NAMES = setOf(
            OUTPUT_STYLE_VEC,
            OUTPUT_STYLE_MATCH,
            OUTPUT_PARA_CONTAM_LOGITS,
            OUTPUT_PARA_GAIN_PRED,
            OUTPUT_PARA_PROBE_SUMMARY,
            OUTPUT_CHAPTER_LOGITS,
            OUTPUT_SOUP_LOGIT,
            OUTPUT_CUT_LOGITS,
            OUTPUT_MEM_STYLE_NEXT,
            OUTPUT_MEM_PLOT_NEXT
        )

        internal fun isHighConfidenceWholeChapterTerminal(
            analysis: V9ChapterAnalysis,
            thresholds: V9ModelThresholds
        ): Boolean {
            val soupProb = analysis.soupProb
            val vipSoupProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
            val wholeForeignProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN]
            val midSpliceProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE]
            val nonStoryProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_NON_STORY_OR_STUB]
            val cleanProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS]
            val needsCutLocalization = analysis.cutParaIndex != null ||
                midSpliceProb >= thresholds.midSpliceProbThreshold ||
                (cleanProb < 0.70f && analysis.cutProb >= thresholds.cutProbThreshold)
            if (needsCutLocalization) return false
            val terminalNonStory = nonStoryProb >= maxOf(0.95f, thresholds.nonStoryProbThreshold) && cleanProb < 0.03f
            return soupProb >= 0.95f || vipSoupProb >= 0.95f || wholeForeignProb >= 0.98f || terminalNonStory
        }

        internal fun isBorderline(
            analysis: V9ChapterAnalysis,
            thresholds: V9ModelThresholds
        ): Boolean {
            val cleanProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS]
            val storyAnom = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN] +
                analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] +
                analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
            val cutBorderline = analysis.cutParaIndex != null &&
                cleanProb < 0.70f &&
                analysis.cutProb in thresholds.borderlineLow..thresholds.borderlineHigh
            return analysis.soupProb in thresholds.borderlineLow..thresholds.borderlineHigh ||
                storyAnom in thresholds.borderlineLow..thresholds.borderlineHigh ||
                cutBorderline
        }

        internal fun hasAnyAnomalySignal(
            analysis: V9ChapterAnalysis,
            thresholds: V9ModelThresholds
        ): Boolean {
            val storyAnom = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN] +
                analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] +
                analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
            val maxContamRun = if (analysis.paraContamProbs.isEmpty()) {
                0
            } else {
                V9CognitiveChapterValidator.maxContiguousContamRun(
                    analysis.paraContamProbs,
                    thresholds.paraContamThreshold
                )
            }
            return analysis.soupProb >= thresholds.soupProbThreshold ||
                analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP] >= thresholds.soupProbThreshold ||
                analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN] >= thresholds.foreignChapterProbThreshold ||
                analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] >= thresholds.midSpliceProbThreshold ||
                storyAnom >= thresholds.storyAnomalyProbThreshold ||
                analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_NON_STORY_OR_STUB] >= thresholds.nonStoryProbThreshold ||
                V9CognitiveChapterValidator.isCutTriggeringMidSplice(analysis, thresholds) ||
                (analysis.paraContamProbs.isNotEmpty() &&
                    maxContamRun >= maxOf(2, analysis.paraContamProbs.size / 4))
        }

        internal fun shouldRetryFullResolution(
            analysis: V9ChapterAnalysis,
            thresholds: V9ModelThresholds,
            wasTruncated: Boolean,
            maxSeqLen: Int,
            allowFullResolutionRetry: Boolean
        ): Boolean {
            if (!allowFullResolutionRetry || !wasTruncated || maxSeqLen >= thresholds.fullSeqLen) {
                return false
            }
            if (isHighConfidenceWholeChapterTerminal(analysis, thresholds)) {
                return false
            }
            return isBorderline(analysis, thresholds) || hasAnyAnomalySignal(analysis, thresholds)
        }

        internal fun sigmoid(logit: Float): Float {
            return when {
                logit >= 0f -> {
                    val z = exp(-logit.toDouble())
                    (1.0 / (1.0 + z)).toFloat()
                }
                else -> {
                    val z = exp(logit.toDouble())
                    (z / (1.0 + z)).toFloat()
                }
            }
        }

        internal fun softmax(logits: FloatArray): FloatArray {
            if (logits.isEmpty()) return FloatArray(0)
            var maxLogit = logits[0]
            for (i in 1 until logits.size) {
                if (logits[i] > maxLogit) maxLogit = logits[i]
            }
            val exps = DoubleArray(logits.size)
            var sum = 0.0
            for (i in logits.indices) {
                val e = exp((logits[i] - maxLogit).toDouble())
                exps[i] = e
                sum += e
            }
            val denom = if (sum > 0.0) sum else 1.0
            return FloatArray(logits.size) { i -> (exps[i] / denom).toFloat() }
        }
    }
}
