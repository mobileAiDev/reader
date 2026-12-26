package com.ldp.reader.source

import android.content.Context
import com.ldp.reader.App
import com.ldp.reader.sourceengine.content.ContentCleaner
import com.ldp.reader.sourceengine.content.proofread.ChapterProofreadResult
import com.ldp.reader.sourceengine.content.proofread.ChapterProofreader
import com.ldp.reader.sourceengine.content.proofread.NovelProofreadOnnxModel
import com.ldp.reader.sourceengine.content.v8.V8BgeSemanticModel
import com.ldp.reader.sourceengine.content.v8.V8SourceChapterValidator
import com.ldp.reader.sourceengine.content.v8.V8SparseSemanticModel
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import com.ldp.reader.sourceengine.content.v8.V8SourceRunResult
import com.ldp.reader.sourceengine.content.v9.V9BookMemorySnapshot
import com.ldp.reader.sourceengine.content.v9.V9ChapterAnalyzer
import com.ldp.reader.sourceengine.content.v9.V9CognitiveChapterValidator
import com.ldp.reader.sourceengine.content.v9.V9CognitiveRunResult
import com.ldp.reader.sourceengine.content.v9.V9NovelGuardModel
import com.ldp.reader.sourceengine.legado.HttpFetcher
import com.ldp.reader.sourceengine.legado.LegadoSourceEngine
import com.ldp.reader.sourceengine.legado.dom.DomTranscoderExtractor
import com.ldp.reader.sourceengine.legado.dom.NeuralDomChapterExtraction
import com.ldp.reader.sourceengine.legado.dom.NeuralDomSearchExtraction
import com.ldp.reader.sourceengine.legado.dom.NeuralDomTocExtraction
import com.ldp.reader.sourceengine.legado.dom.NovelDomTranscoderOnnxModel
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal object SourceEngineV8BgeModelProvider {
    private val releaseExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "v8-v9-onnx-idle-release").apply { isDaemon = true }
    }

    private val v8Slot = ModelSlot(
        createdEvent = "source_v8_bge_model_created",
        releasedEvent = "source_v8_bge_model_released",
        factory = ::createV8Holder,
        onRelease = { holder ->
            val stats = holder.model?.cacheStats()
            runCatching { holder.model?.close() }
            AiBridgeTrace.fields(
                "reason" to "idle",
                "memoryEntries" to (stats?.memoryEntries ?: 0),
                "memoryValueKiB" to ((stats?.memoryValueBytes ?: 0L) / 1024L)
            )
        }
    )

    private val v9Slot = ModelSlot(
        createdEvent = "source_v9_novel_guard_model_created",
        releasedEvent = "source_v9_novel_guard_model_released",
        factory = ::createV9Holder,
        onRelease = { holder ->
            runCatching { holder.model.close() }
            AiBridgeTrace.fields("reason" to "idle")
        }
    )

    private val proofreadSlot = ModelSlot(
        createdEvent = "source_novel_proofread_6l_model_created",
        releasedEvent = "source_novel_proofread_6l_model_released",
        factory = ::createProofreadModel,
        onRelease = { model ->
            runCatching { model.close() }
            AiBridgeTrace.fields("reason" to "idle")
        }
    )

    private val domTranscoderSlot = ModelSlot(
        createdEvent = "source_dom_transcoder_v3_model_created",
        releasedEvent = "source_dom_transcoder_v3_model_released",
        factory = ::createDomTranscoderModel,
        onRelease = { model ->
            runCatching { model.close() }
            AiBridgeTrace.fields("reason" to "idle")
        }
    )

    private val proofreadResultCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(MAX_PROOFREAD_CACHE_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
                return size > MAX_PROOFREAD_CACHE_ENTRIES
            }
        }
    )

    @Volatile
    private var v9BundledCache: Boolean? = null

    @Volatile
    private var proofreadBundledCache: Boolean? = null

    @Volatile
    private var domTranscoderBundledCache: Boolean? = null

    internal fun appContextOrNull(): Context? {
        return try {
            App.getContext()
        } catch (_: NullPointerException) {
            null
        }
    }

    /** Returns true when `assets/novel-guard-v9-onnx/model_quantized.onnx` is bundled in the APK. */
    fun isV9ModelBundled(context: Context? = null): Boolean {
        if (context == null) {
            v9BundledCache?.let { return it }
        }
        val ctx = context ?: appContextOrNull() ?: return false
        val entries = ctx.assets?.list(V9_ASSET_DIR) ?: return false
        val bundled = MODEL_FILE in entries
        if (context == null) {
            v9BundledCache = bundled
        }
        return bundled
    }

    /**
     * Validates [request], automatically routing to [V9CognitiveChapterValidator] whenever
     * `assets/novel-guard-v9-onnx/model_quantized.onnx` is bundled (never falling back silently to V8).
     */
    fun useValidator(request: V8SourceRunRequest): V8SourceRunResult {
        return if (isV9ModelBundled()) {
            useCognitiveValidator { validator -> validator.validate(request) }
        } else {
            useValidator { validator -> validator.validate(request) }
        }
    }

    /** Executes [block] against the V8 BGE validator instance (kept until Wave 3 V9 asset cutover). */
    fun <T> useValidator(block: (V8SourceChapterValidator) -> T): T {
        return v8Slot.use { holder -> block(holder.validator) }
    }

    /** Executes [block] against the V9 cognitive chapter validator backed by `novel-guard-v9-onnx`. */
    fun <T> useCognitiveValidator(block: (V9CognitiveChapterValidator) -> T): T {
        return v9Slot.use { holder -> block(holder.validator) }
    }

    /** Validates [request] via the V9 cognitive chapter validator backed by `novel-guard-v9-onnx`. */
    fun useCognitiveValidatorRequest(request: V8SourceRunRequest): V8SourceRunResult =
        useCognitiveValidator { it.validate(request) }

    /**
     * Validates [request] via [V9CognitiveChapterValidator.validateCognitive], optionally running
     * from an isolated [initialSnapshotOverride] without persisting back to disk.
     */
    fun useCognitiveValidatorRun(
        request: V8SourceRunRequest,
        initialSnapshotOverride: V9BookMemorySnapshot? = null,
        persistSnapshotOverride: Boolean? = null
    ): V9CognitiveRunResult = useCognitiveValidator { validator ->
        validator.validateCognitive(
            request = request,
            initialSnapshotOverride = initialSnapshotOverride,
            persistSnapshotOverride = persistSnapshotOverride
        )
    }

    /** Executes [block] against the single-chapter V9 ONNX [V9ChapterAnalyzer] for surgical stitching. */
    fun <T> useChapterAnalyzer(block: (V9ChapterAnalyzer) -> T): T {
        return v9Slot.use { holder -> block(holder.model) }
    }

    /** Returns true when `assets/novel-proofread-6l-onnx/model_quantized.onnx` is bundled in the APK. */
    fun isProofreadModelBundled(context: Context? = null): Boolean {
        if (context == null) {
            proofreadBundledCache?.let { return it }
        }
        val ctx = context ?: appContextOrNull() ?: return false
        val entries = ctx.assets?.list(PROOFREAD_ASSET_DIR) ?: return false
        val bundled = MODEL_FILE in entries && VOCAB_FILE in entries && CONFUSION_TABLES_FILE in entries
        if (context == null) {
            proofreadBundledCache = bundled
        }
        return bundled
    }

    /** Returns true when `assets/novel-dom-transcoder-onnx/model_quantized.onnx` is bundled in the APK. */
    fun isDomTranscoderBundled(context: Context? = null): Boolean {
        if (context == null) {
            domTranscoderBundledCache?.let { return it }
        }
        val ctx = context ?: appContextOrNull() ?: return false
        val entries = ctx.assets?.list(DOM_ASSET_DIR) ?: return false
        val bundled = MODEL_FILE in entries
        if (context == null) {
            domTranscoderBundledCache = bundled
        }
        return bundled
    }

    fun <T> useProofreader(block: (NovelProofreadOnnxModel) -> T): T {
        return proofreadSlot.use(block)
    }

    fun <T> useDomTranscoder(block: (NovelDomTranscoderOnnxModel) -> T): T {
        return domTranscoderSlot.use(block)
    }

    /**
     * Runs `NovelProofread-6L` with a fixed-point SHA-256 LRU cache (`sha(in) -> out` and `sha(out) -> out`),
     * avoiding duplicate ONNX passes when a freshly cleaned chapter is immediately opened by `NetPageLoader`.
     */
    fun proofreadChapterCached(
        rawText: String,
        chapterTitle: String = "",
        bookName: String = "",
        author: String = ""
    ): ChapterProofreadResult {
        if (rawText.length < 40 || !isProofreadModelBundled()) {
            return ChapterProofreadResult(rawText, false, 0, 0, 0, 0, 0, 0L)
        }
        val key = sha256Hex(rawText)
        proofreadResultCache[key]?.let { cached ->
            return ChapterProofreadResult(cached, cached != rawText, 0, 0, 0, 0, 0, 0L)
        }
        val res = useProofreader { model ->
            model.proofreadChapter(
                rawText = rawText,
                chapterTitle = chapterTitle,
                bookName = bookName,
                author = author
            )
        }
        val out = res.text.ifBlank { rawText }
        proofreadResultCache[key] = out
        proofreadResultCache[sha256Hex(out)] = out
        AiBridgeTrace.event(
            "source_novel_proofread_6l_applied",
            bookName.ifBlank { "reader" },
            AiBridgeTrace.fields(
                "chapter" to chapterTitle.take(40),
                "changed" to res.changed,
                "windows" to res.windowCount,
                "changedWindows" to res.changedWindowCount,
                "charEdits" to res.charEditCount,
                "bioDels" to res.bioDeleteTokenCount,
                "bndEdits" to res.boundaryEditCount,
                "latencyMs" to res.latencyMs
            )
        )
        return if (out === res.text) res else res.copy(text = out, changed = out != rawText)
    }

    fun asChapterProofreader(enabled: () -> Boolean = { ReaderFeatureSwitches.isCleanContentEnabled() }): ChapterProofreader {
        return object : ChapterProofreader {
            override fun proofreadChapter(
                rawText: String,
                chapterTitle: String,
                bookName: String,
                author: String,
                protectedTerms: Collection<String>
            ): ChapterProofreadResult {
                if (!enabled() || !isProofreadModelBundled()) {
                    return ChapterProofreadResult(rawText, false, 0, 0, 0, 0, 0, 0L)
                }
                return proofreadChapterCached(
                    rawText = rawText,
                    chapterTitle = chapterTitle,
                    bookName = bookName,
                    author = author
                )
            }
        }
    }

    fun createNeuralLegadoEngine(fetcher: HttpFetcher): LegadoSourceEngine {
        return LegadoSourceEngine(
            fetcher = fetcher,
            contentCleaner = ContentCleaner(neuralProofreader = asChapterProofreader()),
            domTranscoder = asDomTranscoderExtractor()
        )
    }

    fun asDomTranscoderExtractor(): DomTranscoderExtractor {
        return object : DomTranscoderExtractor {
            override fun extractChapterFromHtml(htmlDoc: String, pageUrl: String): NeuralDomChapterExtraction {
                if (!isDomTranscoderBundled()) {
                    return NeuralDomChapterExtraction("", "", emptyList(), "", 0, null, null, "OTHER_OR_BLOCKED", 0L)
                }
                return useDomTranscoder { model ->
                    model.extractChapterFromHtml(htmlDoc, pageUrl)
                }.also { res ->
                    AiBridgeTrace.event(
                        "source_dom_transcoder_chapter_applied",
                        pageUrl.take(80),
                        AiBridgeTrace.fields(
                            "selector" to res.selector,
                            "cjkChars" to res.cjkChars,
                            "confidence" to res.confidence,
                            "verified" to res.verified,
                            "topK" to res.topCandidates.size,
                            "hasSubpage" to (res.sameChapterNextPageUrl != null),
                            "pageType" to res.predictedPageType,
                            "latencyMs" to res.latencyMs
                        )
                    )
                }
            }

            override fun extractTocChaptersFromHtml(htmlDoc: String, tocUrl: String): NeuralDomTocExtraction {
                if (!isDomTranscoderBundled()) {
                    return NeuralDomTocExtraction(emptyList(), "", 0, "ANTI_BOT_OR_ERROR", 0L)
                }
                return useDomTranscoder { model ->
                    model.extractTocChaptersFromHtml(htmlDoc, tocUrl)
                }.also { res ->
                    AiBridgeTrace.event(
                        "source_dom_transcoder_toc_applied",
                        tocUrl.take(80),
                        AiBridgeTrace.fields(
                            "selector" to res.mainContainerSelector,
                            "chapters" to res.chapters.size,
                            "confidence" to res.confidence,
                            "verified" to res.verified,
                            "decoysRejected" to res.decoyRejectedCount,
                            "hopCandidates" to res.viewAllTocCandidates.size,
                            "hasNextToc" to (res.nextTocPageUrl != null || res.selectPaginationUrls.isNotEmpty()),
                            "pageType" to res.predictedPageType,
                            "latencyMs" to res.latencyMs
                        )
                    )
                }
            }

            override fun extractSearchBooksFromHtml(htmlDoc: String, pageUrl: String): NeuralDomSearchExtraction {
                if (!isDomTranscoderBundled()) {
                    return NeuralDomSearchExtraction(emptyList(), "ANTI_BOT_OR_ERROR", 0L)
                }
                return useDomTranscoder { model ->
                    model.extractSearchBooksFromHtml(htmlDoc, pageUrl)
                }.also { res ->
                    AiBridgeTrace.event(
                        "source_dom_transcoder_search_applied",
                        pageUrl.take(80),
                        AiBridgeTrace.fields(
                            "books" to res.books.size,
                            "pageType" to res.predictedPageType,
                            "latencyMs" to res.latencyMs
                        )
                    )
                }
            }
        }
    }

    private fun createV8Holder(): V8Holder {
        val context = requireNotNull(App.getContext()) {
            "App context is unavailable for V8 ONNX model initialization"
        }
        val assetEntries = context.assets?.list(V8_ASSET_DIR)?.toSet().orEmpty()
        if (MODEL_FILE !in assetEntries || VOCAB_FILE !in assetEntries) {
            // Legacy BGE asset was retired in favor of V10 NovelGuard; degrade cleanly instead of crashing.
            return V8Holder(
                model = null,
                validator = V8SourceChapterValidator(V8SparseSemanticModel())
            )
        }
        val modelDir = File(context.filesDir, V8_CACHE_DIR_NAME).apply { mkdirs() }
        ensureAssetsUpToDate(
            context = context,
            assetDir = V8_ASSET_DIR,
            modelDir = modelDir,
            requiredFiles = V8_REQUIRED_ASSET_FILES,
            optionalFiles = listOf(MODEL_DATA_FILE),
            bundleStamp = V8_ASSET_BUNDLE_STAMP
        )
        val model = V8BgeSemanticModel(
            modelFile = File(modelDir, MODEL_FILE),
            vocabFile = File(modelDir, VOCAB_FILE),
            maxTokens = BGE_MAX_TOKENS,
            maxEmbeddingCacheEntries = 2048,
            diskCacheDir = File(context.cacheDir, EMBEDDING_CACHE_DIR_NAME),
            cacheNamespace = EMBEDDING_CACHE_DIR_NAME,
            intraOpNumThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
            asyncDiskWrites = true
        )
        return V8Holder(
            model = model,
            validator = V8SourceChapterValidator(model)
        )
    }

    private fun createV9Holder(): V9Holder {
        val context = requireNotNull(App.getContext()) {
            "App context is unavailable for V9 NovelGuard ONNX model initialization"
        }
        val assetEntries = context.assets?.list(V9_ASSET_DIR)?.toSet().orEmpty()
        check(MODEL_FILE in assetEntries && VOCAB_FILE in assetEntries && CONFIG_FILE in assetEntries) {
            "Incomplete or missing V9 NovelGuard ONNX assets under assets/$V9_ASSET_DIR: found=$assetEntries"
        }
        val modelDir = File(context.filesDir, V9_CACHE_DIR_NAME).apply { mkdirs() }
        ensureAssetsUpToDate(
            context = context,
            assetDir = V9_ASSET_DIR,
            modelDir = modelDir,
            requiredFiles = V9_REQUIRED_ASSET_FILES,
            optionalFiles = listOf(MODEL_DATA_FILE),
            bundleStamp = V9_ASSET_BUNDLE_STAMP
        )
        val model = V9NovelGuardModel(
            modelFile = File(modelDir, MODEL_FILE),
            vocabFile = File(modelDir, VOCAB_FILE),
            intraOpNumThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        )
        val memoryStore = V9BookMemoryFileStore(context)
        return V9Holder(
            model = model,
            memoryStore = memoryStore,
            validator = V9CognitiveChapterValidator(
                analyzer = model,
                memoryStore = memoryStore
            )
        )
    }

    private fun createProofreadModel(): NovelProofreadOnnxModel {
        val context = requireNotNull(App.getContext()) {
            "App context is unavailable for NovelProofread-6L ONNX initialization"
        }
        val modelDir = File(context.filesDir, PROOFREAD_CACHE_DIR_NAME).apply { mkdirs() }
        ensureAssetsUpToDate(
            context = context,
            assetDir = PROOFREAD_ASSET_DIR,
            modelDir = modelDir,
            requiredFiles = PROOFREAD_REQUIRED_ASSET_FILES,
            optionalFiles = emptyList(),
            bundleStamp = PROOFREAD_ASSET_BUNDLE_STAMP
        )
        return NovelProofreadOnnxModel(
            modelFile = File(modelDir, MODEL_FILE),
            vocabFile = File(modelDir, VOCAB_FILE),
            confusionTablesFile = File(modelDir, CONFUSION_TABLES_FILE),
            configFile = File(modelDir, CONFIG_FILE),
            intraOpNumThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        )
    }

    private fun createDomTranscoderModel(): NovelDomTranscoderOnnxModel {
        val context = requireNotNull(App.getContext()) {
            "App context is unavailable for NovelDomTranscoder-v3 ONNX initialization"
        }
        val modelDir = File(context.filesDir, DOM_CACHE_DIR_NAME).apply { mkdirs() }
        ensureAssetsUpToDate(
            context = context,
            assetDir = DOM_ASSET_DIR,
            modelDir = modelDir,
            requiredFiles = DOM_REQUIRED_ASSET_FILES,
            optionalFiles = emptyList(),
            bundleStamp = DOM_ASSET_BUNDLE_STAMP
        )
        return NovelDomTranscoderOnnxModel(
            modelFile = File(modelDir, MODEL_FILE),
            intraOpNumThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
            configFile = File(modelDir, CONFIG_FILE)
        )
    }

    private fun sha256Hex(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val hex = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }

    private fun ensureAssetsUpToDate(
        context: Context,
        assetDir: String,
        modelDir: File,
        requiredFiles: List<String>,
        optionalFiles: List<String>,
        bundleStamp: String
    ) {
        val stampFile = File(modelDir, ASSET_STAMP_FILE)
        val assetEntries = context.assets.list(assetDir)?.toSet().orEmpty()
        val missingRequired = requiredFiles.filterNot { it in assetEntries }
        check(missingRequired.isEmpty()) {
            "Missing required ONNX asset files in assets/$assetDir: $missingRequired"
        }
        val expectedFiles = requiredFiles + optionalFiles.filter { it in assetEntries }
        val hasAllFiles = expectedFiles.all { name ->
            val file = File(modelDir, name)
            file.isFile && file.length() > 0L
        }
        val stampMatches = hasAllFiles &&
            stampFile.isFile &&
            runCatching { stampFile.readText(Charsets.UTF_8).trim() == bundleStamp }.getOrDefault(false)
        if (stampMatches) return

        optionalFiles.filterNot { it in assetEntries }.forEach { absent ->
            File(modelDir, absent).delete()
        }
        expectedFiles.forEach { name ->
            copyAssetOverwrite(context, "$assetDir/$name", File(modelDir, name))
        }
        stampFile.writeText(bundleStamp, Charsets.UTF_8)
    }

    private fun copyAssetOverwrite(context: Context, assetPath: String, destination: File) {
        destination.parentFile?.mkdirs()
        val temp = File(destination.parentFile, "${destination.name}.tmp")
        try {
            context.assets.open(assetPath).use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            }
            if (destination.exists()) destination.delete()
            if (!temp.renameTo(destination)) {
                temp.copyTo(destination, overwrite = true)
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private class ModelSlot<H : Any>(
        private val createdEvent: String,
        private val releasedEvent: String,
        private val factory: () -> H,
        private val onRelease: (H) -> String
    ) {
        private val lock = Any()
        private var holder: H? = null
        private var activeUses = 0
        private var releaseFuture: ScheduledFuture<*>? = null

        fun <T> use(block: (H) -> T): T {
            val selected = synchronized(lock) {
                releaseFuture?.cancel(false)
                releaseFuture = null
                val current = holder ?: factory().also { created ->
                    holder = created
                    AiBridgeTrace.event(
                        createdEvent,
                        "global",
                        AiBridgeTrace.fields("idleReleaseMs" to IDLE_RELEASE_MS)
                    )
                }
                activeUses += 1
                current
            }
            return try {
                block(selected)
            } finally {
                synchronized(lock) {
                    activeUses -= 1
                    if (activeUses == 0) scheduleIdleRelease(selected)
                }
            }
        }

        private fun scheduleIdleRelease(expected: H) {
            releaseFuture?.cancel(false)
            releaseFuture = releaseExecutor.schedule(
                {
                    val released = synchronized(lock) {
                        if (activeUses == 0 && holder === expected) {
                            holder = null
                            releaseFuture = null
                            expected
                        } else {
                            null
                        }
                    }
                    released?.let { idleHolder ->
                        val fields = onRelease(idleHolder)
                        AiBridgeTrace.event(releasedEvent, "global", fields)
                    }
                },
                IDLE_RELEASE_MS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    private const val V8_ASSET_DIR = "bge-small-zh-v1.5-onnx"
    private const val V8_CACHE_DIR_NAME = "source_engine_bge_small_zh_v1_5_v3"
    private const val EMBEDDING_CACHE_DIR_NAME = "source_engine_bge_embeddings_v3"
    private const val BGE_MAX_TOKENS = 224
    private const val V8_ASSET_BUNDLE_STAMP = "bge-v3-real-v1.5-maxTokens224"

    private const val V9_ASSET_DIR = "novel-guard-v9-onnx"
    private const val V9_CACHE_DIR_NAME = "source_engine_novel_guard_v9"
    private const val V9_ASSET_BUNDLE_STAMP = "novel-guard-v11-qwen4-35b-novelbase-stage2c-l1011"

    private const val PROOFREAD_ASSET_DIR = "novel-proofread-6l-onnx"
    private const val PROOFREAD_CACHE_DIR_NAME = "source_engine_novel_proofread_6l"
    private const val PROOFREAD_ASSET_BUNDLE_STAMP = "novel-proofread-6l-v11-qwen4-35b-int8"
    private const val CONFUSION_TABLES_FILE = "confusion_tables_compact.json"
    private const val MAX_PROOFREAD_CACHE_ENTRIES = 128

    private const val DOM_ASSET_DIR = "novel-dom-transcoder-onnx"
    private const val DOM_CACHE_DIR_NAME = "source_engine_novel_dom_transcoder_v3"
    private const val DOM_ASSET_BUNDLE_STAMP = "novel-dom-transcoder-v3-8l-384d-7in-topk-int8"

    private const val ASSET_STAMP_FILE = ".asset_stamp"
    private const val MODEL_FILE = "model_quantized.onnx"
    private const val MODEL_DATA_FILE = "model_quantized.onnx_data"
    private const val VOCAB_FILE = "vocab.txt"
    private const val CONFIG_FILE = "config.json"
    private const val IDLE_RELEASE_MS = 60_000L

    private val V8_REQUIRED_ASSET_FILES = listOf(MODEL_FILE, VOCAB_FILE, CONFIG_FILE)
    private val V9_REQUIRED_ASSET_FILES = listOf(MODEL_FILE, VOCAB_FILE, CONFIG_FILE)
    private val PROOFREAD_REQUIRED_ASSET_FILES = listOf(MODEL_FILE, VOCAB_FILE, CONFIG_FILE, CONFUSION_TABLES_FILE)
    private val DOM_REQUIRED_ASSET_FILES = listOf(MODEL_FILE, CONFIG_FILE)

    private data class V8Holder(
        val model: V8BgeSemanticModel?,
        val validator: V8SourceChapterValidator
    )

    private data class V9Holder(
        val model: V9NovelGuardModel,
        val memoryStore: V9BookMemoryFileStore,
        val validator: V9CognitiveChapterValidator
    )
}
