package com.ldp.reader.sourceengine.content.v8

import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class V8DenseBgeVectorTest {
    @Test
    fun primitiveDenseStoragePreservesLegacyMapContract() {
        val input = floatArrayOf(3.0f, 0.0f, -4.0f, Float.MIN_VALUE)
        val legacy = legacyNormalizedMap(input)
        val optimized = v8NormalizedDenseBgeVector(input)

        assertTrue(optimized is V8DenseBgeVector)
        assertEquals(legacy, optimized)
        assertEquals(optimized, legacy)
        assertEquals(legacy.hashCode(), optimized.hashCode())
        assertTrue(optimized.entries.contains(legacy.entries.first()))
        assertEquals(legacy.keys.toList(), optimized.keys.toList())
        assertEquals(legacy.values.toList(), optimized.values.toList())
        assertEquals(legacy["bge:2"], optimized["bge:2"])
        assertNull(optimized["bge:1"])
        assertNull(optimized["bge:01"])
        assertNull(optimized["other:2"])
        assertEquals(input.size * Double.SIZE_BYTES, (optimized as V8DenseBgeVector).retainedValueBytes)
    }

    @Test
    fun optimizedCosineIsBitEquivalentToLegacyMapCalculation() {
        val leftValues = floatArrayOf(3.0f, 0.0f, 4.0f, 1.0f, 2.0f)
        val rightValues = floatArrayOf(6.0f, 2.0f, 8.0f, 1.0f, 0.5f)
        val legacyLeft = legacyNormalizedMap(leftValues)
        val legacyRight = legacyNormalizedMap(rightValues)
        val denseLeft = v8NormalizedDenseBgeVector(leftValues)
        val denseRight = v8NormalizedDenseBgeVector(rightValues)
        val expectedBits = legacyCosine(legacyLeft, legacyRight).toBits()

        assertEquals(expectedBits, v8Cosine(denseLeft, denseRight).toBits())
        assertEquals(expectedBits, v8Cosine(denseLeft, legacyRight).toBits())
        assertEquals(expectedBits, v8Cosine(legacyLeft, denseRight).toBits())
    }

    @Test
    fun fiveHundredTwelveDimensionsRetainOnlyFourKiBOfNumericPayload() {
        val optimized = v8NormalizedDenseBgeVector(
            FloatArray(512) { index -> (index + 1).toFloat() }
        ) as V8DenseBgeVector

        assertEquals(512, optimized.dimensions)
        assertEquals(512, optimized.size)
        assertEquals(4 * 1024, optimized.retainedValueBytes)
    }

    @Test
    fun compactDiskCacheRoundTripsAndMigratesV1WithoutAnotherOnnxRun() {
        val modelDir = firstExistingDirectory(
            "app/src/main/assets/bge-small-zh-v1.5-onnx",
            "../app/src/main/assets/bge-small-zh-v1.5-onnx"
        )
        val modelFile = File(modelDir, "model_quantized.onnx")
        val modelDataFile = File(modelDir, "model_quantized.onnx_data")
        val vocabFile = File(modelDir, "vocab.txt")
        assumeTrue(
            "missing BGE test assets: ${modelDir.absolutePath}",
            modelFile.isFile && (modelDataFile.isFile || modelFile.length() > 1_000_000L) && vocabFile.isFile
        )

        val cacheDir = Files.createTempDirectory("v8-dense-bge-cache").toFile()
        try {
            val first = V8BgeSemanticModel(
                modelFile = modelFile,
                vocabFile = vocabFile,
                maxTokens = 160,
                maxEmbeddingCacheEntries = 1,
                diskCacheDir = cacheDir
            ).use { model ->
                model.embed("方夕收起阵旗，沿着青山洞府缓步而行。").also {
                    assertTrue(it is V8DenseBgeVector)
                    assertEquals(1L, model.cacheStats().onnxRuns)
                    assertEquals(1L, model.cacheStats().diskWrites)
                    assertEquals(1, model.cacheStats().memoryEntries)
                    assertEquals(4L * 1024L, model.cacheStats().memoryValueBytes)
                }
            }
            val cacheFile = cacheDir.listFiles()?.single()
            assertEquals(4L * 1024L, cacheFile?.length())

            val restored = V8BgeSemanticModel(
                modelFile = modelFile,
                vocabFile = vocabFile,
                maxTokens = 160,
                maxEmbeddingCacheEntries = 1,
                diskCacheDir = cacheDir
            ).use { model ->
                model.embed("方夕收起阵旗，沿着青山洞府缓步而行。").also {
                    assertEquals(1L, model.cacheStats().diskHits)
                    assertEquals(0L, model.cacheStats().onnxRuns)
                }
            }

            assertEquals(first, restored)
            assertEquals(1.0.toBits(), v8Cosine(first, restored).toBits())

            writeLegacyV1Cache(cacheFile!!, first as V8DenseBgeVector)
            assertEquals(4L * 1024L + 12L, cacheFile.length())
            val migrated = V8BgeSemanticModel(
                modelFile = modelFile,
                vocabFile = vocabFile,
                maxTokens = 160,
                maxEmbeddingCacheEntries = 1,
                diskCacheDir = cacheDir
            ).use { model ->
                model.embed("方夕收起阵旗，沿着青山洞府缓步而行。").also {
                    assertEquals(1L, model.cacheStats().diskHits)
                    assertEquals(0L, model.cacheStats().onnxRuns)
                    assertEquals(1L, model.cacheStats().diskMigrations)
                }
            }

            assertEquals(first, migrated)
            assertEquals(1.0.toBits(), v8Cosine(first, migrated).toBits())
            assertEquals(4L * 1024L, cacheFile.length())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun referenceSemanticCachePrefersBatchVectorizerWhenProvided() {
        var singleCalls = 0
        var batchCalls = 0
        val cache = V8ReferenceSemanticCache(
            vectorizer = {
                singleCalls += 1
                emptyMap()
            },
            batchVectorizer = { texts ->
                batchCalls += 1
                texts.mapIndexed { idx, _ ->
                    mapOf("bge:0" to (1.0 + idx * 0.01))
                }
            }
        )
        val config = V8PsbmtConfig(windowSize = 64, windowStride = 64, minWindowChars = 32)
        val sampleText = "林风走出石屋，山风拂面而来，灵气比昨日浓郁了数倍。远处灵田里青禾摇曳，药园弟子正弯腰松土，一切井然有序。".repeat(3)

        val first = cache.getOrBuild(listOf(sampleText), config)
        val second = cache.getOrBuild(listOf(sampleText), config)

        assertTrue(first.referenceWindows.size >= 2)
        assertEquals(0, singleCalls)
        assertEquals(1, batchCalls)
        assertEquals(first.referenceVectors.size, second.referenceVectors.size)
        assertEquals(first.referenceSelfSupports.toList(), second.referenceSelfSupports.toList())
    }

    @Test
    fun embedAllMatchesSingleEmbedAndDeduplicatesUniqueTexts() {
        val modelDir = firstExistingDirectory(
            "app/src/main/assets/bge-small-zh-v1.5-onnx",
            "../app/src/main/assets/bge-small-zh-v1.5-onnx"
        )
        val modelFile = File(modelDir, "model_quantized.onnx")
        val modelDataFile = File(modelDir, "model_quantized.onnx_data")
        val vocabFile = File(modelDir, "vocab.txt")
        assumeTrue(
            "missing BGE test assets: ${modelDir.absolutePath}",
            modelFile.isFile && (modelDataFile.isFile || modelFile.length() > 1_000_000L) && vocabFile.isFile
        )

        val cacheDir = Files.createTempDirectory("v8-batch-bge").toFile()
        try {
            val samples = listOf(
                "秦桑收起飞剑，立在山崖边凝望远处幽谷中的灵雾翻涌。",
                "山风吹拂着青竹林，远处钟声悠长，药田里的灵草泛着微光，几名外门弟子低声交谈着今日宗门大比的安排。",
                "短句。",
                "秦桑收起飞剑，立在山崖边凝望远处幽谷中的灵雾翻涌。",
                "夜色沉沉，阵法光幕外的妖兽嘶吼声此起彼伏，守阵修士紧握灵石随时准备出手。",
                "大殿之中檀香袅袅，几位长老坐在玉案旁低声商议着秘境开启之事。陈庆站在殿门外静静等候，指尖摩挲着腰间那枚温润玉佩，回想昨日坊市中偶然听闻的传言，心头微动却未露出半分异色。",
                "黑风谷深处寒意刺骨，峭壁间灵藤缠绕，几道青色剑影在幽暗岩缝中一闪而逝。为首修士袖袍轻甩，数张赤红符箓化作火网迎面罩下，将扑来的妖禽逼退数丈之外，山谷回荡着沉闷的轰鸣声。",
                "清晨薄雾还未散尽，外城集市已经喧闹起来，铁匠铺的打铁声与灵谷摊贩的吆喝交织在一处。年轻弟子背着竹篓穿行在人群之间，将刚采来的几株青露草仔细收好，准备赶在午时前送往丹房。",
                "月色如水洒在幽静小院，石桌旁的灯火微微晃动，老者合上手中泛黄的玉简，抬眼看向院门方向。片刻后院门吱呀推开，风尘仆仆的弟子大步走入，从怀中取出一只刻满古纹的青铜匣放在桌上。"
            )
            val singles = V8BgeSemanticModel(
                modelFile = modelFile,
                vocabFile = vocabFile,
                maxTokens = 224,
                maxEmbeddingCacheEntries = 64
            ).use { model ->
                samples.map { text -> model.embed(text) }
            }

            val batched = V8BgeSemanticModel(
                modelFile = modelFile,
                vocabFile = vocabFile,
                maxTokens = 224,
                maxEmbeddingCacheEntries = 64,
                diskCacheDir = cacheDir
            ).use { model ->
                val firstPass = model.embedAll(samples, batchSize = 4)
                assertEquals(8L, model.cacheStats().onnxRuns)
                val secondPass = model.embedAll(samples, batchSize = 4)
                assertEquals(8L, model.cacheStats().onnxRuns)
                assertEquals(9L, model.cacheStats().memoryHits)
                assertEquals(firstPass, secondPass)
                firstPass
            }

            assertEquals(singles.size, batched.size)
            singles.indices.forEach { idx ->
                val sim = v8Cosine(singles[idx], batched[idx])
                assertTrue("Cosine mismatch at index $idx: $sim", sim >= 0.995)
            }
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    private fun legacyNormalizedMap(values: FloatArray): Map<String, Double> {
        var norm = 0.0
        values.forEach { value -> norm += value.toDouble() * value.toDouble() }
        val divisor = sqrt(norm)
        return buildMap {
            values.forEachIndexed { index, value ->
                val normalized = value.toDouble() / divisor
                if (normalized != 0.0) put("bge:$index", normalized)
            }
        }
    }

    private fun legacyCosine(left: Map<String, Double>, right: Map<String, Double>): Double {
        val smaller = if (left.size <= right.size) left else right
        val larger = if (left.size <= right.size) right else left
        var dot = 0.0
        smaller.forEach { (term, value) -> dot += value * (larger[term] ?: 0.0) }
        return dot.coerceIn(0.0, 1.0)
    }

    private fun firstExistingDirectory(vararg paths: String): File {
        return paths.map(::File).firstOrNull { file -> file.isDirectory } ?: File(paths.first())
    }

    private fun writeLegacyV1Cache(file: File, vector: V8DenseBgeVector) {
        DataOutputStream(file.outputStream().buffered()).use { output ->
            output.writeInt(0x56384247)
            output.writeInt(1)
            output.writeInt(vector.dimensions)
            for (index in 0 until vector.dimensions) {
                output.writeDouble(vector.valueAt(index))
            }
        }
    }
}
