package com.ldp.reader.sourceengine.content.v8

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

interface V8SemanticModel {
    fun build(
        referenceTexts: List<String>,
        currentText: String,
        futureTexts: List<String>,
        config: V8PsbmtConfig
    ): V8SemanticSpace
}

interface V8SemanticCacheStatsProvider {
    fun cacheStats(): V8SemanticCacheStats
}

data class V8SemanticCacheStats(
    val memoryHits: Long = 0,
    val diskHits: Long = 0,
    val onnxRuns: Long = 0,
    val diskWrites: Long = 0,
    val diskMigrations: Long = 0,
    val diskEvictions: Long = 0,
    val memoryEntries: Int = 0,
    val memoryValueBytes: Long = 0
) {
    fun deltaSince(previous: V8SemanticCacheStats): V8SemanticCacheStats {
        return V8SemanticCacheStats(
            memoryHits = memoryHits - previous.memoryHits,
            diskHits = diskHits - previous.diskHits,
            onnxRuns = onnxRuns - previous.onnxRuns,
            diskWrites = diskWrites - previous.diskWrites,
            diskMigrations = diskMigrations - previous.diskMigrations,
            diskEvictions = diskEvictions - previous.diskEvictions,
            memoryEntries = memoryEntries,
            memoryValueBytes = memoryValueBytes
        )
    }
}

class V8SparseSemanticModel : V8SemanticModel {
    override fun build(
        referenceTexts: List<String>,
        currentText: String,
        futureTexts: List<String>,
        config: V8PsbmtConfig
    ): V8SemanticSpace {
        val (referenceWindows, chapterIndexes) = v8ChapterWindows(referenceTexts, config)
        val allWindows = referenceWindows +
            v8SlidingWindows(currentText.take(2_800), config.windowSize, config.windowStride, config.minWindowChars) +
            futureTexts.flatMap { text ->
                v8SlidingWindows(text.take(2_800), config.windowSize, config.windowStride, config.minWindowChars)
            }
        val idf = v8BuildIdf(allWindows, config)
        val referenceVectors = referenceWindows.map { window ->
            v8SparseVector(window, idf, config.semanticMinGram, config.semanticMaxGram)
        }
        return V8SemanticSpace(
            referenceWindows = referenceWindows,
            referenceVectors = referenceVectors,
            idf = idf,
            vectorizer = { text -> v8SparseVector(text, idf, config.semanticMinGram, config.semanticMaxGram) },
            config = config,
            referenceWindowChapterIndexes = chapterIndexes
        )
    }
}

class V8BgeSemanticModel(
    modelFile: File,
    vocabFile: File,
    private val maxTokens: Int = 224,
    maxEmbeddingCacheEntries: Int = 512,
    private val diskCacheDir: File? = null,
    private val maxDiskCacheEntries: Int = 50_000,
    private val maxDiskCacheBytes: Long = 512L * 1024L * 1024L,
    private val cacheNamespace: String = "v8-bge-embedding-v3",
    intraOpNumThreads: Int = 0,
    private val asyncDiskWrites: Boolean = false
) : V8SemanticModel, V8SemanticCacheStatsProvider, AutoCloseable {
    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession = OrtSession.SessionOptions().use { options ->
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        if (intraOpNumThreads > 0) {
            options.setIntraOpNumThreads(intraOpNumThreads)
        }
        environment.createSession(modelFile.absolutePath, options)
    }
    private val supportsDynamicBatch: Boolean =
        (session.inputInfo["input_ids"]?.info as? TensorInfo)?.shape?.getOrNull(0) == -1L
    private val supportsDynamicSequenceLength: Boolean =
        (session.inputInfo["input_ids"]?.info as? TensorInfo)?.shape?.getOrNull(1) == -1L
    private val tokenizer = V8BgeTokenizer(vocabFile.readLines(Charsets.UTF_8))
    private val modelFingerprint = listOf(modelFile, File(modelFile.parentFile, "${modelFile.name}_data"), vocabFile)
        .filter { file -> file.isFile }
        .joinToString("|") { file -> "${file.name}:${file.length()}:${file.lastModified()}" }
    private val embeddingCache = object : LinkedHashMap<String, V8SparseVector>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V8SparseVector>?): Boolean {
            return size > maxEmbeddingCacheEntries
        }
    }
    private val referenceSemanticCache = V8ReferenceSemanticCache(::embed, ::embedAll, 4)
    private val diskCacheWriteCount = AtomicInteger(0)
    private val diskWriteExecutor: ThreadPoolExecutor? = if (asyncDiskWrites && diskCacheDir != null) {
        ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            LinkedBlockingQueue(2048),
            ThreadFactory { runnable ->
                Thread(runnable, "v8-bge-disk-cache").apply { isDaemon = true }
            },
            ThreadPoolExecutor.DiscardPolicy()
        )
    } else {
        null
    }

    val inputNames: Set<String>
        get() = session.inputNames

    val outputNames: Set<String>
        get() = session.outputNames

    override fun build(
        referenceTexts: List<String>,
        currentText: String,
        futureTexts: List<String>,
        config: V8PsbmtConfig
    ): V8SemanticSpace {
        val reference = referenceSemanticCache.getOrBuild(referenceTexts, config)
        val extraWindows =
            v8SlidingWindows(currentText.take(2_800), config.windowSize, config.windowStride, config.minWindowChars) +
                futureTexts.flatMap { text ->
                    v8SlidingWindows(text.take(2_800), config.windowSize, config.windowStride, config.minWindowChars)
                }
        val deltaDf = HashMap<String, Int>()
        extraWindows.forEach { window ->
            v8CharNgramCounts(window, config.identityMinGram, config.identityMaxGram, chineseOnly = true)
                .keys
                .forEach { gram -> deltaDf[gram] = (deltaDf[gram] ?: 0) + 1 }
        }
        val documentCount = (reference.referenceWindows.size + extraWindows.size).coerceAtLeast(1)
        val idf = V8OverlayIdfMap(reference.identityNgrams.refWindowDf, deltaDf, documentCount)
        return V8SemanticSpace(
            referenceWindows = reference.referenceWindows,
            referenceVectors = reference.referenceVectors,
            idf = idf,
            vectorizer = ::embed,
            config = config,
            referenceSelfSupports = reference.referenceSelfSupports,
            referenceWindowChapterIndexes = reference.referenceWindowChapterIndexes,
            referenceIdentityNgrams = reference.identityNgrams
        )
    }

    fun embed(text: String): V8SparseVector {
        synchronized(embeddingCache) {
            embeddingCache[text]?.let { cached ->
                memoryHits += 1
                return cached
            }
        }
        val vector = readDiskEmbedding(text)?.also { diskHits += 1 } ?: runBge(text).also { result ->
            onnxRuns += 1
            writeDiskEmbedding(text, result)
        }
        synchronized(embeddingCache) {
            embeddingCache[text] = vector
        }
        return vector
    }

    fun prefetch(texts: Collection<String>, batchSize: Int = DEFAULT_ONNX_BATCH_SIZE) {
        if (texts.isEmpty()) return
        val afterMemory = synchronized(embeddingCache) {
            texts.asSequence()
                .distinct()
                .filter { text -> !embeddingCache.containsKey(text) }
                .toList()
        }
        if (afterMemory.isEmpty()) return
        val misses = ArrayList<String>(afterMemory.size)
        val diskLoaded = ArrayList<Pair<String, V8SparseVector>>()
        afterMemory.forEach { text ->
            val diskVec = readDiskEmbedding(text)
            if (diskVec != null) {
                diskHits += 1
                diskLoaded.add(text to diskVec)
            } else {
                misses.add(text)
            }
        }
        if (diskLoaded.isNotEmpty()) {
            synchronized(embeddingCache) {
                diskLoaded.forEach { (text, vec) -> embeddingCache[text] = vec }
            }
        }
        if (misses.isNotEmpty()) {
            runBgeBatchAndCache(misses, batchSize)
        }
    }

    @JvmOverloads
    fun embedAll(texts: List<String>, batchSize: Int = DEFAULT_ONNX_BATCH_SIZE): List<V8SparseVector> {
        if (texts.isEmpty()) return emptyList()
        val resolved = HashMap<String, V8SparseVector>(texts.size)
        val uniqueMisses = LinkedHashSet<String>()
        synchronized(embeddingCache) {
            texts.forEach { text ->
                val hit = resolved[text] ?: embeddingCache[text]
                if (hit != null) {
                    resolved[text] = hit
                    memoryHits += 1
                } else {
                    uniqueMisses.add(text)
                }
            }
        }
        if (uniqueMisses.isNotEmpty()) {
            val onnxMisses = ArrayList<String>(uniqueMisses.size)
            val diskLoaded = ArrayList<Pair<String, V8SparseVector>>()
            uniqueMisses.forEach { text ->
                val diskVec = readDiskEmbedding(text)
                if (diskVec != null) {
                    diskHits += 1
                    resolved[text] = diskVec
                    diskLoaded.add(text to diskVec)
                } else {
                    onnxMisses.add(text)
                }
            }
            if (diskLoaded.isNotEmpty()) {
                synchronized(embeddingCache) {
                    diskLoaded.forEach { (text, vec) -> embeddingCache[text] = vec }
                }
            }
            if (onnxMisses.isNotEmpty()) {
                resolved.putAll(runBgeBatchAndCache(onnxMisses, batchSize))
            }
        }
        return texts.map { text -> resolved.getValue(text) }
    }

    override fun close() {
        diskWriteExecutor?.let { executor ->
            executor.shutdown()
            runCatching { executor.awaitTermination(200, TimeUnit.MILLISECONDS) }
        }
        session.close()
    }

    private fun readEmbedding(value: Any): FloatArray {
        @Suppress("UNCHECKED_CAST")
        return when (value) {
            is Array<*> -> {
                val first = value.firstOrNull()
                when (first) {
                    is FloatArray -> first
                    is Array<*> -> clsPool(first as Array<FloatArray>)
                    else -> error("Unsupported BGE output tensor value: ${value.javaClass.name}")
                }
            }
            is FloatArray -> value
            else -> error("Unsupported BGE output tensor value: ${value.javaClass.name}")
        }
    }

    private fun clsPool(tokens: Array<FloatArray>): FloatArray {
        return tokens.firstOrNull() ?: FloatArray(0)
    }

    private fun readBatchEmbeddings(value: Any, batchCount: Int): List<FloatArray> {
        val rows = value as? Array<*>
            ?: error("Unsupported BGE batch output tensor value: ${value.javaClass.name}")
        require(rows.size == batchCount) {
            "Expected BGE batch output size $batchCount but got ${rows.size}"
        }
        return rows.map { row ->
            when (row) {
                is FloatArray -> row
                is Array<*> -> @Suppress("UNCHECKED_CAST") clsPool(row as Array<FloatArray>)
                else -> error("Unsupported BGE batch row value: ${row?.javaClass?.name}")
            }
        }
    }

    private fun Map<String, OnnxTensor>.useAll(block: () -> V8SparseVector): V8SparseVector {
        try {
            return block()
        } finally {
            values.forEach { tensor -> tensor.close() }
        }
    }

    private inline fun <R> Map<String, OnnxTensor>.useAllGeneric(block: () -> R): R {
        try {
            return block()
        } finally {
            values.forEach { tensor -> tensor.close() }
        }
    }

    private fun readDiskEmbedding(text: String): V8SparseVector? {
        val dir = diskCacheDir ?: return null
        if (!dir.isDirectory) return null
        val file = diskCacheFile(text) ?: return null
        if (!file.isFile) return null
        return runCatching {
            val fileLength = file.length()
            var legacyFormat = false
            val values = DataInputStream(file.inputStream().buffered()).use { input ->
                val size = if (
                    fileLength > 0L &&
                    fileLength % Double.SIZE_BYTES == 0L
                ) {
                    (fileLength / Double.SIZE_BYTES)
                        .takeIf { dimensions -> dimensions <= Int.MAX_VALUE }
                        ?.toInt()
                        ?: return@runCatching null
                } else {
                    legacyFormat = true
                    if (
                        fileLength < LEGACY_DISK_CACHE_HEADER_BYTES ||
                        (fileLength - LEGACY_DISK_CACHE_HEADER_BYTES) % Double.SIZE_BYTES != 0L
                    ) {
                        return@runCatching null
                    }
                    if (input.readInt() != DISK_CACHE_MAGIC) return@runCatching null
                    if (input.readInt() != DISK_CACHE_VERSION) return@runCatching null
                    input.readInt()
                }
                if (size <= 0 || size > MAX_REASONABLE_BGE_DIMENSIONS) return@runCatching null
                val expectedLength = size.toLong() * Double.SIZE_BYTES +
                    if (legacyFormat) LEGACY_DISK_CACHE_HEADER_BYTES else 0L
                if (fileLength != expectedLength) return@runCatching null
                DoubleArray(size) { input.readDouble() }
            }
            val vector = V8DenseBgeVector(values)
            if (legacyFormat && writeDiskEmbeddingFile(file, vector)) {
                diskMigrations += 1
            }
            file.setLastModified(System.currentTimeMillis())
            vector
        }.getOrNull()
    }

    private fun writeDiskEmbedding(text: String, vector: V8SparseVector) {
        val executor = diskWriteExecutor
        if (executor != null && !executor.isShutdown) {
            executor.execute {
                val file = diskCacheFile(text) ?: return@execute
                writeDiskEmbeddingAndCount(file, vector)
            }
        } else {
            val file = diskCacheFile(text) ?: return
            writeDiskEmbeddingAndCount(file, vector)
        }
    }

    private fun writeDiskEmbeddingAndCount(file: File, vector: V8SparseVector) {
        if (writeDiskEmbeddingFile(file, vector)) {
            diskWrites += 1
            if (diskCacheWriteCount.incrementAndGet() % DISK_CACHE_EVICT_INTERVAL == 0) {
                evictDiskCache()
            }
        }
    }

    private fun writeDiskEmbeddingFile(file: File, vector: V8SparseVector): Boolean {
        return runCatching {
            file.parentFile?.mkdirs()
            val denseVector = vector as? V8DenseBgeVector
            val dimensions = denseVector?.dimensions ?: vector.keys
                .asSequence()
                .mapNotNull { key -> key.removePrefix(BGE_DIMENSION_PREFIX).toIntOrNull() }
                .maxOrNull()
                ?.plus(1)
                ?: return@runCatching false
            if (dimensions <= 0 || dimensions > MAX_REASONABLE_BGE_DIMENSIONS) {
                return@runCatching false
            }
            val temp = File(file.parentFile, "${file.name}.tmp")
            DataOutputStream(temp.outputStream().buffered()).use { output ->
                for (index in 0 until dimensions) {
                    output.writeDouble(
                        denseVector?.valueAt(index) ?: vector["$BGE_DIMENSION_PREFIX$index"] ?: 0.0
                    )
                }
            }
            if (file.exists() && !file.delete()) {
                temp.delete()
                return@runCatching false
            }
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
            file.isFile && file.length() == dimensions.toLong() * Double.SIZE_BYTES
        }.getOrDefault(false)
    }

    private fun diskCacheFile(text: String): File? {
        val dir = diskCacheDir ?: return null
        val key = md5(
            buildString {
                append(cacheNamespace).append('\n')
                append("tensor=").append("v2").append('\n')
                append("dynamicSeq=").append(supportsDynamicSequenceLength).append('\n')
                append("model=").append(modelFingerprint).append('\n')
                append("maxTokens=").append(maxTokens).append('\n')
                append("length=").append(text.length).append('\n')
                append(text)
            }
        )
        return File(dir, "${key}.bin")
    }

    private fun evictDiskCache() {
        val dir = diskCacheDir ?: return
        val files = dir.listFiles { file -> file.isFile && file.extension == "bin" }?.toMutableList() ?: return
        var totalBytes = files.sumOf { file -> file.length() }
        if (files.size <= maxDiskCacheEntries && totalBytes <= maxDiskCacheBytes) return
        files.sortBy { file -> file.lastModified() }
        var remainingFiles = files.size
        var evictionIndex = 0
        while (
            evictionIndex < files.size &&
            (remainingFiles > maxDiskCacheEntries || totalBytes > maxDiskCacheBytes)
        ) {
            val file = files[evictionIndex]
            evictionIndex += 1
            val length = file.length()
            if (file.delete()) {
                remainingFiles -= 1
                totalBytes -= length
                diskEvictions += 1
            }
        }
    }

    private fun runBge(text: String): V8SparseVector {
        val encoded = tokenizer.encode(
            text = text,
            maxTokens = maxTokens,
            padToMaxTokens = !supportsDynamicSequenceLength
        )
        return runBgeEncoded(encoded)
    }

    private fun runBgeEncoded(encoded: V8BgeEncoding): V8SparseVector {
        val inputs = LinkedHashMap<String, OnnxTensor>()
        inputs["input_ids"] = OnnxTensor.createTensor(environment, arrayOf(encoded.inputIds))
        inputs["attention_mask"] = OnnxTensor.createTensor(environment, arrayOf(encoded.attentionMask))
        if (session.inputNames.contains("token_type_ids")) {
            inputs["token_type_ids"] = OnnxTensor.createTensor(environment, arrayOf(LongArray(encoded.inputIds.size)))
        }
        return inputs.useAll {
            session.run(inputs).use { output ->
                val names = session.outputNames
                val selectedName = when {
                    names.contains("sentence_embedding") -> "sentence_embedding"
                    names.contains("last_hidden_state") -> "last_hidden_state"
                    names.contains("pooler_output") -> "pooler_output"
                    else -> names.first()
                }
                v8NormalizedDenseBgeVector(readEmbedding(output[selectedName].get().value))
            }
        }
    }

    private fun runBgeBatchAndCache(
        misses: List<String>,
        batchSize: Int
    ): Map<String, V8SparseVector> {
        val out = LinkedHashMap<String, V8SparseVector>(misses.size)
        val encodedItems = misses.map { text ->
            EncodedBatchItem(
                text = text,
                encoded = tokenizer.encode(
                    text = text,
                    maxTokens = maxTokens,
                    padToMaxTokens = !supportsDynamicSequenceLength
                )
            )
        }
        if (!supportsDynamicBatch || encodedItems.size == 1 || batchSize <= 1) {
            encodedItems.forEach { item ->
                val vector = runBgeEncoded(item.encoded)
                onnxRuns += 1
                writeDiskEmbedding(item.text, vector)
                synchronized(embeddingCache) {
                    embeddingCache[item.text] = vector
                }
                out[item.text] = vector
            }
            return out
        }

        val sorted = encodedItems.sortedBy { item -> item.encoded.inputIds.size }
        val chunkLimit = batchSize.coerceAtLeast(1)
        val padId = tokenizer.padTokenId
        val needsTokenTypeIds = session.inputNames.contains("token_type_ids")
        val batches = ArrayList<List<EncodedBatchItem>>()
        var currentBatch = ArrayList<EncodedBatchItem>(chunkLimit)
        sorted.forEach { item ->
            if (currentBatch.isNotEmpty() &&
                (currentBatch.size >= chunkLimit ||
                    item.encoded.inputIds.size - currentBatch.first().encoded.inputIds.size > MAX_BATCH_PADDING_SLACK)
            ) {
                batches.add(currentBatch)
                currentBatch = ArrayList(chunkLimit)
            }
            currentBatch.add(item)
        }
        if (currentBatch.isNotEmpty()) {
            batches.add(currentBatch)
        }
        batches.forEach { chunk ->
            if (chunk.size == 1) {
                val item = chunk.first()
                val vector = runBgeEncoded(item.encoded)
                onnxRuns += 1
                writeDiskEmbedding(item.text, vector)
                synchronized(embeddingCache) {
                    embeddingCache[item.text] = vector
                }
                out[item.text] = vector
                return@forEach
            }
            val b = chunk.size
            val maxLen = chunk.maxOf { item -> item.encoded.inputIds.size }
            val inputIdsBatch = Array(b) { row ->
                val src = chunk[row].encoded.inputIds
                if (src.size == maxLen) {
                    src
                } else {
                    LongArray(maxLen) { idx -> if (idx < src.size) src[idx] else padId }
                }
            }
            val attentionMaskBatch = Array(b) { row ->
                val src = chunk[row].encoded.attentionMask
                if (src.size == maxLen) {
                    src
                } else {
                    LongArray(maxLen) { idx -> if (idx < src.size) src[idx] else 0L }
                }
            }
            val inputs = LinkedHashMap<String, OnnxTensor>()
            inputs["input_ids"] = OnnxTensor.createTensor(environment, inputIdsBatch)
            inputs["attention_mask"] = OnnxTensor.createTensor(environment, attentionMaskBatch)
            if (needsTokenTypeIds) {
                inputs["token_type_ids"] = OnnxTensor.createTensor(environment, Array(b) { LongArray(maxLen) })
            }
            val vectors = inputs.useAllGeneric {
                session.run(inputs).use { output ->
                    val names = session.outputNames
                    val selectedName = when {
                        names.contains("sentence_embedding") -> "sentence_embedding"
                        names.contains("last_hidden_state") -> "last_hidden_state"
                        names.contains("pooler_output") -> "pooler_output"
                        else -> names.first()
                    }
                    readBatchEmbeddings(output[selectedName].get().value, b)
                        .map { raw -> v8NormalizedDenseBgeVector(raw) }
                }
            }
            onnxRuns += b.toLong()
            chunk.forEachIndexed { index, item ->
                val vector = vectors[index]
                writeDiskEmbedding(item.text, vector)
                out[item.text] = vector
            }
            synchronized(embeddingCache) {
                chunk.forEachIndexed { index, item ->
                    embeddingCache[item.text] = vectors[index]
                }
            }
        }
        return out
    }

    override fun cacheStats(): V8SemanticCacheStats {
        val memorySnapshot = synchronized(embeddingCache) {
            embeddingCache.size to embeddingCache.values.sumOf { vector ->
                (vector as? V8DenseBgeVector)?.retainedValueBytes?.toLong() ?: 0L
            }
        }
        return V8SemanticCacheStats(
            memoryHits = memoryHits,
            diskHits = diskHits,
            onnxRuns = onnxRuns,
            diskWrites = diskWrites,
            diskMigrations = diskMigrations,
            diskEvictions = diskEvictions,
            memoryEntries = memorySnapshot.first,
            memoryValueBytes = memorySnapshot.second
        )
    }

    private fun md5(value: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { byte -> "%02x".format(byte) }
    }

    private data class EncodedBatchItem(
        val text: String,
        val encoded: V8BgeEncoding
    )

    companion object {
        const val DEFAULT_ONNX_BATCH_SIZE = 16
        private const val MAX_BATCH_PADDING_SLACK = 16
        private const val DISK_CACHE_MAGIC = 0x56384247
        private const val DISK_CACHE_VERSION = 1
        private const val LEGACY_DISK_CACHE_HEADER_BYTES = Int.SIZE_BYTES * 3L
        private const val DISK_CACHE_EVICT_INTERVAL = 512
        private const val MAX_REASONABLE_BGE_DIMENSIONS = 4096
    }

    @Volatile
    private var memoryHits: Long = 0
    @Volatile
    private var diskHits: Long = 0
    @Volatile
    private var onnxRuns: Long = 0
    @Volatile
    private var diskWrites: Long = 0
    @Volatile
    private var diskMigrations: Long = 0
    @Volatile
    private var diskEvictions: Long = 0
}

data class V8ReferenceIdentityNgrams(
    val chapterCounts: List<Map<String, Int>>,
    val frequency: Map<String, Int>,
    val coverage: Map<String, Int>,
    val refWindowDf: Map<String, Int>
)

internal fun v8BuildReferenceIdentityNgrams(
    referenceTexts: List<String>,
    referenceWindows: List<String>,
    config: V8PsbmtConfig
): V8ReferenceIdentityNgrams {
    val chapterCounts = referenceTexts.map { text ->
        v8CharNgramCounts(v8Compact(text.take(5_000)), config.identityMinGram, config.identityMaxGram, chineseOnly = true)
    }
    val frequency = LinkedHashMap<String, Int>()
    val coverage = LinkedHashMap<String, Int>()
    chapterCounts.forEach { counts ->
        counts.forEach { (gram, count) -> frequency[gram] = (frequency[gram] ?: 0) + count }
        counts.keys.forEach { gram -> coverage[gram] = (coverage[gram] ?: 0) + 1 }
    }
    val refWindowDf = LinkedHashMap<String, Int>()
    referenceWindows.forEach { window ->
        v8CharNgramCounts(window, config.identityMinGram, config.identityMaxGram, chineseOnly = true)
            .keys
            .forEach { gram -> refWindowDf[gram] = (refWindowDf[gram] ?: 0) + 1 }
    }
    return V8ReferenceIdentityNgrams(
        chapterCounts = chapterCounts,
        frequency = frequency,
        coverage = coverage,
        refWindowDf = refWindowDf
    )
}

internal class V8OverlayIdfMap(
    private val baseDf: Map<String, Int>,
    private val deltaDf: Map<String, Int>,
    private val documentCount: Int
) : kotlin.collections.AbstractMap<String, Double>() {
    override fun containsKey(key: String): Boolean = baseDf.containsKey(key) || deltaDf.containsKey(key)

    override fun get(key: String): Double? {
        val count = (baseDf[key] ?: 0) + (deltaDf[key] ?: 0)
        if (count <= 0) return null
        return ln((documentCount + 1.0) / (count + 1.0)) + 0.2
    }

    override val entries: Set<Map.Entry<String, Double>>
        get() {
            val all = LinkedHashMap<String, Double>(baseDf.size + deltaDf.size)
            baseDf.keys.forEach { key -> get(key)?.let { value -> all[key] = value } }
            deltaDf.keys.forEach { key ->
                if (!all.containsKey(key)) get(key)?.let { value -> all[key] = value }
            }
            return all.entries
        }
}

internal data class V8ReferenceSemanticBundle(
    val referenceWindows: List<String>,
    val referenceVectors: List<V8SparseVector>,
    val referenceWindowChapterIndexes: IntArray,
    val referenceSelfSupports: DoubleArray,
    val identityNgrams: V8ReferenceIdentityNgrams
)

internal class V8ReferenceSemanticCache(
    private val vectorizer: (String) -> V8SparseVector
) {
    private var batchVectorizer: ((List<String>) -> List<V8SparseVector>)? = null
    private var maxEntries: Int = DEFAULT_MAX_CACHE_ENTRIES

    constructor(
        vectorizer: (String) -> V8SparseVector,
        batchVectorizer: (List<String>) -> List<V8SparseVector>
    ) : this(vectorizer) {
        this.batchVectorizer = batchVectorizer
    }

    constructor(
        vectorizer: (String) -> V8SparseVector,
        batchVectorizer: (List<String>) -> List<V8SparseVector>,
        maxEntries: Int
    ) : this(vectorizer, batchVectorizer) {
        this.maxEntries = maxEntries.coerceAtLeast(1)
    }
    private val lock = Any()
    private val entries = object : LinkedHashMap<Key, V8ReferenceSemanticBundle>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, V8ReferenceSemanticBundle>?): Boolean {
            return size > maxEntries.coerceAtLeast(1)
        }
    }

    fun getOrBuild(
        referenceTexts: List<String>,
        config: V8PsbmtConfig
    ): V8ReferenceSemanticBundle {
        val key = Key(
            referenceTexts = referenceTexts.toList(),
            windowSize = config.windowSize,
            windowStride = config.windowStride,
            minWindowChars = config.minWindowChars,
            identityMinGram = config.identityMinGram,
            identityMaxGram = config.identityMaxGram
        )
        synchronized(lock) {
            entries[key]?.let { cached -> return cached }
        }

        val (referenceWindows, chapterIndexes) = v8ChapterWindows(referenceTexts, config)
        val referenceVectors = batchVectorizer?.invoke(referenceWindows) ?: referenceWindows.map(vectorizer)
        val bundle = V8ReferenceSemanticBundle(
            referenceWindows = referenceWindows,
            referenceVectors = referenceVectors,
            referenceWindowChapterIndexes = chapterIndexes,
            referenceSelfSupports = v8ReferenceSelfSupports(referenceVectors, chapterIndexes),
            identityNgrams = v8BuildReferenceIdentityNgrams(referenceTexts, referenceWindows, config)
        )
        return synchronized(lock) {
            entries[key] ?: bundle.also { built -> entries[key] = built }
        }
    }

    internal fun cachedEntryCount(): Int = synchronized(lock) { entries.size }

    private data class Key(
        val referenceTexts: List<String>,
        val windowSize: Int,
        val windowStride: Int,
        val minWindowChars: Int,
        val identityMinGram: Int,
        val identityMaxGram: Int
    )

    private companion object {
        private const val DEFAULT_MAX_CACHE_ENTRIES = 1
    }
}

class V8SemanticSpace(
    val referenceWindows: List<String>,
    private val referenceVectors: List<V8SparseVector>,
    val idf: Map<String, Double>,
    private val vectorizer: (String) -> V8SparseVector,
    private val config: V8PsbmtConfig,
    private val referenceSelfSupports: DoubleArray? = null,
    private val referenceWindowChapterIndexes: IntArray = IntArray(referenceVectors.size) { -1 },
    internal val referenceIdentityNgrams: V8ReferenceIdentityNgrams? = null
) {
    private val vectorCache = LinkedHashMap<String, V8SparseVector>()
    private var cachedReferenceAdjMedian: Double? = null
    private var referenceAdjMedianComputed = false

    fun referenceChapterIndex(referenceWindowIndex: Int): Int {
        return referenceWindowChapterIndexes.getOrElse(referenceWindowIndex) { -1 }
    }

    fun adjacentWindowCosineMedian(vectors: List<V8SparseVector>): Double? {
        if (vectors.size < 2) return null
        val cosines = ArrayList<Double>(vectors.size - 1)
        for (i in 0 until vectors.lastIndex) {
            cosines.add(v8Cosine(vectors[i], vectors[i + 1]))
        }
        return if (cosines.isEmpty()) null else v8Median(cosines)
    }

    fun referenceAdjacentWindowCosineMedian(): Double? {
        if (referenceAdjMedianComputed) return cachedReferenceAdjMedian
        referenceAdjMedianComputed = true
        if (referenceVectors.size < 2) return null
        val adjacentCosines = ArrayList<Double>()
        for (i in 0 until referenceVectors.lastIndex) {
            val chA = referenceChapterIndex(i)
            val chB = referenceChapterIndex(i + 1)
            if (chA >= 0 && chA == chB || (chA < 0 && chB < 0)) {
                adjacentCosines.add(v8Cosine(referenceVectors[i], referenceVectors[i + 1]))
            }
        }
        cachedReferenceAdjMedian = if (adjacentCosines.isEmpty()) null else v8Median(adjacentCosines)
        return cachedReferenceAdjMedian
    }

    fun referenceSupport(segment: String): Double {
        val vectors = segmentVectors(segment)
        if (vectors.isEmpty() || referenceVectors.isEmpty()) return 0.0
        return v8Median(vectors.map { vector ->
            v8TopCosineMean(vector, referenceVectors, limit = 8)
        })
    }

    fun referenceSelfSupport(window: String, referenceWindowIndex: Int): Double {
        if (
            referenceWindows.getOrNull(referenceWindowIndex) == window &&
            referenceSelfSupports != null &&
            referenceWindowIndex in referenceSelfSupports.indices
        ) {
            return referenceSelfSupports[referenceWindowIndex]
        }
        val vector = vector(window)
        return v8TopCosineMean(
            vector = vector,
            candidates = referenceVectors,
            limit = 8,
            excludedIndex = referenceWindowIndex,
            excludedChapterIndexes = referenceWindowChapterIndexes,
            excludedChapter = referenceChapterIndex(referenceWindowIndex)
        )
    }

    fun segmentVectors(text: String): List<V8SparseVector> {
        return v8SlidingWindows(text, config.windowSize, config.windowStride, config.minWindowChars)
            .map { window -> vector(window) }
    }

    fun crossSupport(left: String, rightVectors: List<V8SparseVector>): Double {
        if (rightVectors.isEmpty()) return 0.0
        val leftScores = segmentVectors(left).map { vector ->
            v8TopCosineMean(vector, rightVectors, limit = 4)
        }
        return v8Median(leftScores)
    }

    private fun vector(text: String): V8SparseVector {
        return vectorCache.getOrPut(text) { vectorizer(text) }
    }
}

private fun v8ChapterWindows(
    referenceTexts: List<String>,
    config: V8PsbmtConfig
): Pair<List<String>, IntArray> {
    val windows = ArrayList<String>()
    val chapterIndexes = ArrayList<Int>()
    referenceTexts.forEachIndexed { chapterIndex, text ->
        val sliced = v8SlidingWindows(text.take(5_000), config.windowSize, config.windowStride, config.minWindowChars)
        sliced.forEach { window ->
            windows.add(window)
            chapterIndexes.add(chapterIndex)
        }
    }
    return windows to chapterIndexes.toIntArray()
}

private fun v8ReferenceSelfSupports(
    referenceVectors: List<V8SparseVector>,
    referenceWindowChapterIndexes: IntArray
): DoubleArray {
    return DoubleArray(referenceVectors.size) { referenceWindowIndex ->
        v8TopCosineMean(
            vector = referenceVectors[referenceWindowIndex],
            candidates = referenceVectors,
            limit = 8,
            excludedIndex = referenceWindowIndex,
            excludedChapterIndexes = referenceWindowChapterIndexes,
            excludedChapter = referenceWindowChapterIndexes.getOrElse(referenceWindowIndex) { -1 }
        )
    }
}

class V8IdentitySketch private constructor(
    private val frequency: Map<String, Int>,
    private val coverage: Map<String, Int>,
    private val chapterCounts: List<Map<String, Int>>,
    private val idf: Map<String, Double>,
    private val config: V8PsbmtConfig
) {
    private val supportCache = LinkedHashMap<String, Double>()

    val size: Int by lazy(LazyThreadSafetyMode.NONE) { countQualified(Int.MAX_VALUE) }

    fun hasAtLeastTerms(minTerms: Int): Boolean {
        if (minTerms <= 0) return true
        return countQualified(minTerms) >= minTerms
    }

    private fun countQualified(limit: Int): Int {
        var qualified = 0
        frequency.forEach { (gram, totalCount) ->
            val cov = coverage[gram] ?: return@forEach
            if (totalCount <= 0 || cov <= 0) return@forEach
            val rarity = idf[gram] ?: 0.2
            val weight = ln(1.0 + totalCount) *
                ln(1.0 + cov) *
                rarity *
                sqrtLen(gram.length)
            if (weight >= config.minIdentityWeight) {
                qualified += 1
                if (qualified >= limit) return qualified
            }
        }
        return qualified
    }

    fun support(segment: String): Double {
        return supportCache.getOrPut(segment) {
            scoreSegment(segment, excludedChapterIndex = -1)
        }
    }

    fun supportExcludingChapter(segment: String, excludedChapterIndex: Int): Double {
        if (excludedChapterIndex !in chapterCounts.indices || chapterCounts.size < 2) {
            return support(segment)
        }
        return scoreSegment(segment, excludedChapterIndex)
    }

    private fun scoreSegment(segment: String, excludedChapterIndex: Int): Double {
        val grams = v8CharNgramCounts(v8Compact(segment), config.identityMinGram, config.identityMaxGram, chineseOnly = true)
        val excluded = if (excludedChapterIndex in chapterCounts.indices && chapterCounts.size >= 2) {
            chapterCounts[excludedChapterIndex]
        } else {
            null
        }
        var shared = 0.0
        var total = 0.0
        grams.forEach { (gram, count) ->
            val sl = sqrtLen(gram.length)
            val rarity = idf[gram] ?: 0.2
            val base = sl * rarity * count
            total += base
            val totalCount = frequency[gram] ?: return@forEach
            val totalCov = coverage[gram] ?: return@forEach
            val remCount = if (excluded != null) totalCount - (excluded[gram] ?: 0) else totalCount
            val remCov = if (excluded != null) totalCov - (if (excluded.containsKey(gram)) 1 else 0) else totalCov
            if (remCount > 0 && remCov > 0) {
                val weight = ln(1.0 + remCount) * ln(1.0 + remCov) * rarity * sl
                if (weight >= config.minIdentityWeight) {
                    shared += min(base, weight * count)
                }
            }
        }
        return if (total <= 0.0) 0.0 else (shared / total).coerceIn(0.0, 1.0)
    }

    companion object {
        private val SQRT_TABLE = DoubleArray(16) { len -> sqrt(len.toDouble()) }

        private fun sqrtLen(len: Int): Double {
            return if (len in SQRT_TABLE.indices) SQRT_TABLE[len] else sqrt(len.toDouble())
        }

        internal fun buildFromCached(
            cached: V8ReferenceIdentityNgrams,
            idf: Map<String, Double>,
            config: V8PsbmtConfig
        ): V8IdentitySketch {
            return V8IdentitySketch(
                frequency = cached.frequency,
                coverage = cached.coverage,
                chapterCounts = cached.chapterCounts,
                idf = idf,
                config = config
            )
        }

        fun build(
            referenceTexts: List<String>,
            idf: Map<String, Double>,
            config: V8PsbmtConfig
        ): V8IdentitySketch {
            val chapterCounts = referenceTexts.map { text ->
                v8CharNgramCounts(v8Compact(text.take(5_000)), config.identityMinGram, config.identityMaxGram, chineseOnly = true)
            }
            val frequency = LinkedHashMap<String, Int>()
            val coverage = LinkedHashMap<String, Int>()
            chapterCounts.forEach { counts ->
                counts.forEach { (gram, count) -> frequency[gram] = (frequency[gram] ?: 0) + count }
                counts.keys.forEach { gram -> coverage[gram] = (coverage[gram] ?: 0) + 1 }
            }
            return V8IdentitySketch(frequency, coverage, chapterCounts, idf, config)
        }
    }
}

typealias V8SparseVector = Map<String, Double>

/**
 * BGE output is dense. Keeping it in the historical Map contract avoids a
 * detector-wide API change, while the dimensions themselves stay in one
 * primitive array instead of 512 map nodes, boxed Doubles, and key Strings.
 */
internal class V8DenseBgeVector(
    private val denseValues: DoubleArray
) : AbstractMap<String, Double>() {
    private val nonZeroCount = denseValues.count { value -> value != 0.0 }

    val dimensions: Int
        get() = denseValues.size

    val retainedValueBytes: Int
        get() = denseValues.size * Double.SIZE_BYTES

    override val size: Int
        get() = nonZeroCount

    override fun containsKey(key: String): Boolean = get(key) != null

    override fun get(key: String): Double? {
        val index = bgeDimensionIndex(key) ?: return null
        val value = denseValues.getOrNull(index) ?: return null
        return value.takeIf { candidate -> candidate != 0.0 }
    }

    override val entries: Set<Map.Entry<String, Double>> = object : AbstractSet<Map.Entry<String, Double>>() {
        override val size: Int
            get() = nonZeroCount

        override fun iterator(): Iterator<Map.Entry<String, Double>> {
            return object : Iterator<Map.Entry<String, Double>> {
                private var nextIndex = findNextNonZero(0)

                override fun hasNext(): Boolean = nextIndex < denseValues.size

                override fun next(): Map.Entry<String, Double> {
                    if (!hasNext()) throw NoSuchElementException()
                    val index = nextIndex
                    val value = denseValues[index]
                    nextIndex = findNextNonZero(index + 1)
                    return java.util.AbstractMap.SimpleImmutableEntry(
                        "$BGE_DIMENSION_PREFIX$index",
                        value
                    )
                }
            }
        }
    }

    internal fun valueAt(index: Int): Double = denseValues[index]

    internal inline fun forEachNonZero(action: (index: Int, value: Double) -> Unit) {
        denseValues.forEachIndexed { index, value ->
            if (value != 0.0) action(index, value)
        }
    }

    private fun findNextNonZero(startIndex: Int): Int {
        var index = startIndex
        while (index < denseValues.size && denseValues[index] == 0.0) index += 1
        return index
    }
}

internal fun v8NormalizedDenseBgeVector(values: FloatArray): V8SparseVector {
    var norm = 0.0
    values.forEach { value -> norm += value.toDouble() * value.toDouble() }
    val divisor = sqrt(norm).takeIf { it > 0.0 } ?: return emptyMap()
    return V8DenseBgeVector(
        DoubleArray(values.size) { index -> values[index].toDouble() / divisor }
    )
}

internal fun v8BuildIdf(windows: List<String>, config: V8PsbmtConfig): Map<String, Double> {
    val df = LinkedHashMap<String, Int>()
    windows.forEach { window ->
        v8CharNgramCounts(v8Compact(window), config.semanticMinGram, config.identityMaxGram, chineseOnly = false)
            .keys
            .forEach { gram -> df[gram] = (df[gram] ?: 0) + 1 }
    }
    val documentCount = windows.size.coerceAtLeast(1)
    return df.mapValues { (_, count) -> ln((documentCount + 1.0) / (count + 1.0)) + 0.2 }
}

internal fun v8SlidingWindows(text: String, size: Int, stride: Int, minChars: Int): List<String> {
    val compact = v8Compact(text)
    if (compact.length < minChars) return emptyList()
    if (compact.length <= size) return listOf(compact)
    val windows = ArrayList<String>()
    var start = 0
    while (start + minChars <= compact.length) {
        windows.add(compact.substring(start, min(compact.length, start + size)))
        if (start + size >= compact.length) break
        start += stride
    }
    return windows
}

internal fun v8Median(values: List<Double>): Double {
    if (values.isEmpty()) return 0.0
    val sorted = values.sorted()
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2.0
}

private fun v8SparseVector(text: String, idf: Map<String, Double>, minGram: Int, maxGram: Int): V8SparseVector {
    val values = LinkedHashMap<String, Double>()
    v8CharNgramCounts(v8Compact(text), minGram, maxGram, chineseOnly = false).forEach { (gram, count) ->
        values[gram] = (1.0 + ln(count.toDouble())) * (idf[gram] ?: 0.2) * sqrt(gram.length.toDouble())
    }
    return v8Normalize(values)
}

private fun v8Normalize(values: Map<String, Double>): V8SparseVector {
    val norm = sqrt(values.values.sumOf { value -> value * value })
    if (norm <= 0.0) return emptyMap()
    return values.mapValues { (_, value) -> value / norm }
}

internal fun v8Cosine(left: V8SparseVector, right: V8SparseVector): Double {
    if (left.isEmpty() || right.isEmpty()) return 0.0
    val smaller = if (left.size <= right.size) left else right
    val larger = if (left.size <= right.size) right else left
    var dot = 0.0
    when {
        smaller is V8DenseBgeVector && larger is V8DenseBgeVector -> {
            smaller.forEachNonZero { index, value ->
                val other = if (index < larger.dimensions) larger.valueAt(index) else 0.0
                dot += value * other
            }
        }
        smaller is V8DenseBgeVector -> {
            smaller.forEachNonZero { index, value ->
                dot += value * (larger["$BGE_DIMENSION_PREFIX$index"] ?: 0.0)
            }
        }
        larger is V8DenseBgeVector -> {
            smaller.forEach { (term, value) -> dot += value * (larger[term] ?: 0.0) }
        }
        else -> {
            smaller.forEach { (term, value) -> dot += value * (larger[term] ?: 0.0) }
        }
    }
    return dot.coerceIn(0.0, 1.0)
}

private fun bgeDimensionIndex(key: String): Int? {
    if (!key.startsWith(BGE_DIMENSION_PREFIX)) return null
    val index = key.substring(BGE_DIMENSION_PREFIX.length).toIntOrNull() ?: return null
    if (key != "$BGE_DIMENSION_PREFIX$index") return null
    return index.takeIf { candidate -> candidate >= 0 }
}

private const val BGE_DIMENSION_PREFIX = "bge:"

internal fun v8CharNgramCounts(text: String, minGram: Int, maxGram: Int, chineseOnly: Boolean): Map<String, Int> {
    val counts = LinkedHashMap<String, Int>()
    if (text.isEmpty()) return counts
    for (size in minGram..maxGram) {
        if (text.length < size) continue
        for (index in 0..text.length - size) {
            val gram = text.substring(index, index + size)
            if (chineseOnly && !gram.any { char -> char in '\u4e00'..'\u9fff' }) continue
            counts[gram] = (counts[gram] ?: 0) + 1
        }
    }
    return counts
}

private fun v8Compact(text: String): String {
    return text
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .filterNot { char -> char.isWhitespace() }
}

private fun v8TopCosineMean(
    vector: V8SparseVector,
    candidates: List<V8SparseVector>,
    limit: Int,
    excludedIndex: Int = -1,
    excludedChapterIndexes: IntArray? = null,
    excludedChapter: Int = -1
): Double {
    val useChapterExclusion = excludedChapter >= 0 &&
        excludedChapterIndexes != null &&
        excludedChapterIndexes.size == candidates.size &&
        excludedChapterIndexes.any { candidateChapter -> candidateChapter != excludedChapter }
    return v8TopMeanBounded(
        valueCount = candidates.size,
        limit = limit,
        isExcluded = { index ->
            if (useChapterExclusion) {
                excludedChapterIndexes!![index] == excludedChapter
            } else {
                index == excludedIndex
            }
        }
    ) { index ->
        v8Cosine(vector, candidates[index])
    }
}

internal fun v8TopMeanBounded(values: DoubleArray, limit: Int): Double {
    return v8TopMeanBounded(values.size, limit) { index -> values[index] }
}

private inline fun v8TopMeanBounded(
    valueCount: Int,
    limit: Int,
    excludedIndex: Int = -1,
    crossinline isExcluded: (Int) -> Boolean = { index -> index == excludedIndex },
    valueAt: (Int) -> Double
): Double {
    var candidateCount = 0
    for (index in 0 until valueCount) {
        if (!isExcluded(index)) candidateCount += 1
    }
    if (candidateCount == 0) return 0.0
    require(limit >= 0) { "Requested element count $limit is less than zero." }
    if (limit == 0) return Double.NaN

    val top = DoubleArray(min(limit, candidateCount))
    var topSize = 0
    for (index in 0 until valueCount) {
        if (isExcluded(index)) continue
        val value = valueAt(index)
        var insertionIndex = topSize
        while (
            insertionIndex > 0 &&
            value.compareTo(top[insertionIndex - 1]) > 0
        ) {
            insertionIndex -= 1
        }

        if (topSize < top.size) {
            if (insertionIndex < topSize) {
                top.copyInto(
                    destination = top,
                    destinationOffset = insertionIndex + 1,
                    startIndex = insertionIndex,
                    endIndex = topSize
                )
            }
            top[insertionIndex] = value
            topSize += 1
        } else if (insertionIndex < top.size) {
            if (insertionIndex < top.lastIndex) {
                top.copyInto(
                    destination = top,
                    destinationOffset = insertionIndex + 1,
                    startIndex = insertionIndex,
                    endIndex = top.lastIndex
                )
            }
            top[insertionIndex] = value
        }
    }

    var sum = 0.0
    for (index in 0 until topSize) sum += top[index]
    return sum / topSize
}

private class V8BgeTokenizer(vocabLines: List<String>) {
    private val vocab = vocabLines
        .filter { line -> line.isNotBlank() }
        .mapIndexed { index, token -> token to index.toLong() }
        .toMap()

    private val clsId = requireId("[CLS]")
    private val sepId = requireId("[SEP]")
    private val unkId = requireId("[UNK]")
    private val padId = requireId("[PAD]")

    val padTokenId: Long
        get() = padId

    fun encode(text: String, maxTokens: Int, padToMaxTokens: Boolean = true): V8BgeEncoding {
        require(maxTokens >= 8) { "maxTokens must be at least 8" }
        val tokenIds = ArrayList<Long>()
        tokenIds.add(clsId)
        basicTokens(text).forEach { token ->
            wordPiece(token).forEach pieceLoop@{ piece ->
                if (tokenIds.size >= maxTokens - 1) return@pieceLoop
                tokenIds.add(vocab[piece] ?: unkId)
            }
        }
        tokenIds.add(sepId)
        if (padToMaxTokens) {
            while (tokenIds.size < maxTokens) tokenIds.add(padId)
        }
        val length = tokenIds.size
        val firstPadding = if (padToMaxTokens) {
            tokenIds.indexOf(padId).takeIf { index -> index >= 0 } ?: length
        } else {
            length
        }
        val attention = LongArray(length) { index -> if (index < firstPadding) 1L else 0L }
        return V8BgeEncoding(tokenIds.toLongArray(), attention)
    }

    private fun requireId(token: String): Long {
        return requireNotNull(vocab[token]) { "Missing BGE vocab token: $token" }
    }

    private fun basicTokens(text: String): List<String> {
        val tokens = ArrayList<String>()
        val buffer = StringBuilder()
        fun flush() {
            if (buffer.isNotEmpty()) {
                tokens.add(buffer.toString().lowercase(Locale.ROOT))
                buffer.setLength(0)
            }
        }
        text.forEach { char ->
            when {
                char.isWhitespace() -> flush()
                char.isCjk() -> {
                    flush()
                    tokens.add(char.toString())
                }
                char.isPunctuation() -> {
                    flush()
                    tokens.add(char.toString())
                }
                else -> buffer.append(char)
            }
        }
        flush()
        return tokens
    }

    private fun wordPiece(token: String): List<String> {
        if (vocab.containsKey(token)) return listOf(token)
        val pieces = ArrayList<String>()
        var start = 0
        while (start < token.length) {
            var end = token.length
            var current: String? = null
            while (start < end) {
                val piece = token.substring(start, end).let { value ->
                    if (start == 0) value else "##$value"
                }
                if (vocab.containsKey(piece)) {
                    current = piece
                    break
                }
                end -= 1
            }
            if (current == null) return listOf("[UNK]")
            pieces.add(current)
            start = end
        }
        return pieces
    }

    private fun Char.isCjk(): Boolean {
        return this in '\u4e00'..'\u9fff'
    }

    private fun Char.isPunctuation(): Boolean {
        return when {
            this in '!'..'/' -> true
            this in ':'..'@' -> true
            this in '['..'`' -> true
            this in '{'..'~' -> true
            this in '\u2000'..'\u206f' -> true
            this in '\u3000'..'\u303f' -> true
            this in '\uff00'..'\uffef' -> true
            else -> false
        }
    }
}

private data class V8BgeEncoding(
    val inputIds: LongArray,
    val attentionMask: LongArray
)
