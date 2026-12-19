package com.ldp.reader.sourceengine.content.v9

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V9TokenizerTest {

    private fun resolveMlFile(relativePath: String): File {
        val candidates = listOf(
            File("ml/model/$relativePath"),
            File("../ml/model/$relativePath")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate ml/model/$relativePath from working dir ${File(".").absolutePath}")
    }

    private fun loadProductionTokenizer(): V9Tokenizer {
        return V9Tokenizer.fromVocabFile(resolveMlFile("vocab.txt"))
    }

    @Test
    fun verifiesVocabSizeSpecialIdsAndBasicWordPieceWithAtomicSlots() {
        val tokenizer = loadProductionTokenizer()
        assertEquals(12_000, tokenizer.vocabSize)
        assertEquals(V9Tokenizer.PAD_ID, tokenizer.tokenToId("[PAD]"))
        assertEquals(V9Tokenizer.SINK_ID, tokenizer.tokenToId("[SINK]"))
        assertEquals(V9Tokenizer.PARA_ID, tokenizer.tokenToId("[PARA]"))
        assertEquals(V9Tokenizer.CTX_PREV_ID, tokenizer.tokenToId("[CTX_PREV]"))
        assertEquals(V9Tokenizer.CTX_NEXT_ID, tokenizer.tokenToId("[CTX_NEXT]"))
        assertEquals(V9Tokenizer.ENT_PER_ID, tokenizer.tokenToId("[ENT_PER]"))
        assertEquals(V9Tokenizer.ENT_LOC_ID, tokenizer.tokenToId("[ENT_LOC]"))
        assertEquals(V9Tokenizer.ENT_ORG_ID, tokenizer.tokenToId("[ENT_ORG]"))
        assertEquals(V9Tokenizer.UNK_ID, tokenizer.tokenToId("[UNK]"))
        assertEquals(V9Tokenizer.CLS_ID, tokenizer.tokenToId("[CLS]"))
        assertEquals(V9Tokenizer.SEP_ID, tokenizer.tokenToId("[SEP]"))
        assertEquals(V9Tokenizer.MASK_ID, tokenizer.tokenToId("[MASK]"))

        val sample = "[ENT_PER]走进[ENT_LOC]的[ENT_ORG]：Café naïve!\u0000"
        val tokens = tokenizer.tokenize(sample)
        assertEquals("[ENT_PER]", tokens[0])
        assertEquals("走", tokens[1])
        assertEquals("进", tokens[2])
        assertEquals("[ENT_LOC]", tokens[3])
        assertEquals("的", tokens[4])
        assertEquals("[ENT_ORG]", tokens[5])
        assertEquals("：", tokens[6])
        assertTrue(tokens.contains("!") || tokens.contains("！"))
        assertTrue(tokens.none { it.contains("ent_per", ignoreCase = false) })

        val ids = tokenizer.encodeIds(sample)
        assertEquals(V9Tokenizer.ENT_PER_ID, ids[0])
        assertEquals(V9Tokenizer.ENT_LOC_ID, ids[3])
        assertEquals(V9Tokenizer.ENT_ORG_ID, ids[5])
    }

    @Test
    fun matchesPythonGoldenTokenizerCasesBitForBitAt1280And4096() {
        val tokenizer = loadProductionTokenizer()
        val goldenFile = listOf(
            File("ml/model/golden_tokenizer_cases.json"),
            File("../ml/model/golden_tokenizer_cases.json")
        ).firstOrNull { it.isFile }
        org.junit.Assume.assumeTrue("Local golden_tokenizer_cases.json not present", goldenFile != null)
        val payload = goldenFile!!.reader(Charsets.UTF_8).use { reader ->
            Gson().fromJson(reader, GoldenPayload::class.java)
        }
        assertEquals(12_000, payload.vocabSize)
        assertEquals(100, payload.cases.size)

        payload.cases.forEach { case ->
            val packed1280 = tokenizer.packChapter(
                prevTail = case.prevTail,
                paragraphs = case.paragraphs,
                nextHead = case.nextHead,
                maxSeqLen = 1280,
                maxParas = 96
            )
            assertPackedMatches("case=${case.caseId} @1280", case.packed1280, packed1280)

            val packed4096 = tokenizer.packChapter(
                prevTail = case.prevTail,
                paragraphs = case.paragraphs,
                nextHead = case.nextHead,
                maxSeqLen = 4096,
                maxParas = 96
            )
            assertPackedMatches("case=${case.caseId} @4096", case.packed4096, packed4096)
        }
    }

    @Test
    fun supportsPaddingToMaxSeqLenAndMaxParasAndMergesOver96Paras() {
        val tokenizer = loadProductionTokenizer()
        val short120 = (1..120).map { idx ->
            if (idx % 3 == 0) "嗯。" else "第${idx}段正文缓缓展开。"
        }
        val encodedShort = tokenizer.packChapter(
            prevTail = "前情提要：风雪停歇。",
            paragraphs = short120,
            nextHead = "下章预告：风起云涌。",
            maxSeqLen = 1280,
            maxParas = 96,
            padToMaxSeqLen = true,
            padToMaxParas = true
        )

        assertEquals(1280, encodedShort.inputIds.size)
        assertEquals(1280, encodedShort.attentionMask.size)
        assertEquals(1280, encodedShort.segmentIds.size)
        assertEquals(96, encodedShort.paraPositions.size)
        assertEquals(96, encodedShort.paraMask.size)
        assertEquals(96, encodedShort.actualNumParas)
        assertFalse(encodedShort.wasTruncated)
        assertEquals(0, encodedShort.mergedParagraphIndices.first().first)
        assertEquals(short120.lastIndex, encodedShort.mergedParagraphIndices.last().last)
        for (slot in 0 until encodedShort.actualNumParas) {
            assertEquals(1f, encodedShort.paraMask[slot], 0f)
            assertEquals(V9Tokenizer.PARA_ID, encodedShort.inputIds[encodedShort.paraPositions[slot]])
        }
        for (idx in encodedShort.actualSeqLen until 1280) {
            assertEquals(V9Tokenizer.PAD_ID, encodedShort.inputIds[idx])
            assertEquals(0, encodedShort.attentionMask[idx])
            assertEquals(0, encodedShort.segmentIds[idx])
        }

        val long120 = (1..120).map { idx ->
            "第${idx}段正文缓缓展开，远处山风掠过青石古道，少年握紧手中长剑细察四周动静。"
        }
        val overflow1280 = tokenizer.packChapter(
            prevTail = "前情提要：风雪停歇。",
            paragraphs = long120,
            nextHead = "下章预告：风起云涌。",
            maxSeqLen = 1280,
            maxParas = 96
        )
        assertTrue(
            "Expected adaptive merged slot count in 12..96 when overflowing 1280, got ${overflow1280.actualNumParas}",
            overflow1280.actualNumParas in 12..95
        )
        assertTrue("Expected wasTruncated=true when 120 long paragraphs overflow 1280", overflow1280.wasTruncated)

        val full4096 = tokenizer.packChapter(
            prevTail = "前情提要：风雪停歇。",
            paragraphs = short120,
            nextHead = "下章预告：风起云涌。",
            maxSeqLen = 4096,
            maxParas = 96
        )
        assertEquals(96, full4096.actualNumParas)
        assertFalse(full4096.wasTruncated)

        val omnibus15k = (0 until 180).map { i ->
            ("第${i}段风姿长章叙事推进，少年剑客穿行于古城长街与客栈之间，细察风云变幻。").repeat(2)
        }
        val prevLong = "上一章尾巴".repeat(60)
        val nextLong = "下一章开头".repeat(60)
        val omni1280 = tokenizer.packChapter(prevLong, omnibus15k, nextLong, maxSeqLen = 1280, maxParas = 96)
        val estBudget1280 = 1280 - 2 - 120 - 120
        assertTrue(
            "Expected omnibus 1280 actualNumParas <= ${maxOf(12, estBudget1280 / 96)}, got ${omni1280.actualNumParas}",
            omni1280.actualNumParas <= maxOf(12, estBudget1280 / 96)
        )
        assertTrue(omni1280.actualNumParas >= 12)
        val omni2048 = tokenizer.packChapter(prevLong, omnibus15k, nextLong, maxSeqLen = 2048, maxParas = 96)
        val estBudget2048 = 2048 - 2 - 120 - 120
        assertTrue(
            "Expected omnibus 2048 actualNumParas <= ${maxOf(12, estBudget2048 / 96)}, got ${omni2048.actualNumParas}",
            omni2048.actualNumParas <= maxOf(12, estBudget2048 / 96)
        )
        assertTrue(omni2048.actualNumParas >= 12)
    }

    private fun assertPackedMatches(label: String, expected: GoldenPacked, actual: V9EncodedChapter) {
        assertEquals("$label actualSeqLen", expected.actualSeqLen, actual.actualSeqLen)
        assertEquals("$label actualNumParas", expected.actualNumParas, actual.actualNumParas)
        if (expected.wasTruncated != null) {
            assertEquals("$label wasTruncated", expected.wasTruncated, actual.wasTruncated)
        }
        assertArrayEquals("$label inputIds", expected.inputIds.toIntArray(), actual.inputIds)
        assertArrayEquals("$label attentionMask", expected.attentionMask.toIntArray(), actual.attentionMask)
        assertArrayEquals("$label segmentIds", expected.segmentIds.toIntArray(), actual.segmentIds)
        assertArrayEquals("$label paraPositions", expected.paraPositions.toIntArray(), actual.paraPositions)
        assertArrayEquals("$label paraMask", expected.paraMask.toFloatArray(), actual.paraMask, 1e-6f)
        val expectedRanges = expected.paraSpans.map { span -> span[0] until span[1] }
        assertEquals("$label paraSpans", expectedRanges, actual.mergedParagraphIndices)
    }

    private data class GoldenPayload(
        @SerializedName("vocab_size") val vocabSize: Int,
        @SerializedName("cases") val cases: List<GoldenCase>
    )

    private data class GoldenCase(
        @SerializedName("case_id") val caseId: Int,
        @SerializedName("prev_tail") val prevTail: String,
        @SerializedName("paragraphs") val paragraphs: List<String>,
        @SerializedName("next_head") val nextHead: String,
        @SerializedName("packed_1280") val packed1280: GoldenPacked,
        @SerializedName("packed_4096") val packed4096: GoldenPacked
    )

    private data class GoldenPacked(
        @SerializedName("input_ids") val inputIds: List<Int>,
        @SerializedName("attention_mask") val attentionMask: List<Int>,
        @SerializedName("segment_ids") val segmentIds: List<Int>,
        @SerializedName("para_positions") val paraPositions: List<Int>,
        @SerializedName("para_mask") val paraMask: List<Float>,
        @SerializedName("para_spans") val paraSpans: List<List<Int>>,
        @SerializedName("actual_seq_len") val actualSeqLen: Int,
        @SerializedName("actual_num_paras") val actualNumParas: Int,
        @SerializedName("was_truncated") val wasTruncated: Boolean? = null
    )
}
