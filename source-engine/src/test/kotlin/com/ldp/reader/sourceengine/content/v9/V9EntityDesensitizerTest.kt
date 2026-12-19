package com.ldp.reader.sourceengine.content.v9

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V9EntityDesensitizerTest {

    private val desensitizer = V9EntityDesensitizer()

    @Test
    fun replacesDialogueSpeakersHonorificsLocationsAndOrgs() {
        val text = buildString {
            appendLine("林渊加入青云宗后，清晨背着木箱来到青石城。")
            appendLine("“师兄早。”苏晴微微点头笑道，“张长老已经前往青石城议事了。”")
            append("林渊看着苏晴说道：“我们稍后离开黑风谷，再去拜访陈教授创立的天剑盟。”")
        }

        val result = desensitizer.desensitize(text)

        assertTrue(result.text.contains("[ENT_PER]"))
        assertTrue(result.text.contains("[ENT_LOC]"))
        assertTrue(result.text.contains("[ENT_ORG]"))
        assertFalse("林渊 should be masked: ${result.text}", result.text.contains("林渊"))
        assertFalse("苏晴 should be masked: ${result.text}", result.text.contains("苏晴"))
        assertFalse("张长老 should be masked: ${result.text}", result.text.contains("张长老"))
        assertFalse("陈教授 should be masked: ${result.text}", result.text.contains("陈教授"))
        assertFalse("青石城 should be masked: ${result.text}", result.text.contains("青石城"))
        assertFalse("黑风谷 should be masked: ${result.text}", result.text.contains("黑风谷"))
        assertFalse("青云宗 should be masked: ${result.text}", result.text.contains("青云宗"))
        assertFalse("天剑盟 should be masked: ${result.text}", result.text.contains("天剑盟"))

        val expected = buildString {
            appendLine("[ENT_PER]加入[ENT_ORG]后，清晨背着木箱来到[ENT_LOC]。")
            appendLine("“师兄早。”[ENT_PER]微微点头笑道，“[ENT_PER]已经前往[ENT_LOC]议事了。”")
            append("[ENT_PER]看着[ENT_PER]说道：“我们稍后离开[ENT_LOC]，再去拜访[ENT_PER]创立的[ENT_ORG]。”")
        }
        assertEquals(expected, result.text)
    }

    @Test
    fun detectsCompoundSurnamesTranslitAlnumAndAppliesLongestMatchFirst() {
        val paragraphs = listOf(
            "慕容长风看着南风中等学府，克莱恩说道：“今天前往南风学府旧址。”",
            "随后慕容长风来到南风中等学府，克莱恩对Alice说道：“不要忘记启明研究院。”",
            "Alice微微点头：“启明研究院的资料已经转交。”"
        )

        val result = desensitizer.desensitizeParagraphs(paragraphs)

        assertEquals(3, result.paragraphs.size)
        assertEquals(
            "[ENT_PER]看着[ENT_LOC]，[ENT_PER]说道：“今天前往[ENT_LOC]旧址。”",
            result.paragraphs[0]
        )
        assertEquals(
            "随后[ENT_PER]来到[ENT_LOC]，[ENT_PER]对[ENT_PER]说道：“不要忘记[ENT_ORG]。”",
            result.paragraphs[1]
        )
        assertEquals(
            "[ENT_PER]微微点头：“[ENT_ORG]的资料已经转交。”",
            result.paragraphs[2]
        )
        assertEquals(V9EntityType.PER, result.entityTypes["慕容长风"])
        assertEquals(V9EntityType.PER, result.entityTypes["克莱恩"])
        assertEquals(V9EntityType.PER, result.entityTypes["Alice"])
        assertEquals(V9EntityType.LOC, result.entityTypes["南风中等学府"])
        assertEquals(V9EntityType.LOC, result.entityTypes["南风学府"])
        assertEquals(V9EntityType.ORG, result.entityTypes["启明研究院"])
    }

    @Test
    fun preservesCommonPronounsAndGenericNounsWithoutFalseMasking() {
        val text = "众人坐在大殿里沉默不语，我们和自己都没有离开青山，普通公司也不会在这里开会。"
        val result = desensitizer.desensitize(text)

        assertEquals(text, result.text)
        assertTrue(result.spans.isEmpty())
    }

    @Test
    fun producesDeterministicOutputAcrossRepeatedInvocations() {
        val sample = "林先生来到东海城外问道：“王院长何时离开苍穹学院？”\n“马上就到。”王院长答道。"
        val first = desensitizer.desensitize(sample)
        val second = desensitizer.desensitize(sample)

        assertEquals(first.text, second.text)
        assertEquals(first.spans, second.spans)
        assertEquals(first.entityTypes, second.entityTypes)
    }

    @Test
    fun matchesPythonGoldenEntityCasesAcross100StratifiedChapters() {
        val file = listOf(
            File("ml/data/golden_entity_cases.json"),
            File("../ml/data/golden_entity_cases.json")
        ).firstOrNull { it.isFile }
        org.junit.Assume.assumeTrue("Local golden_entity_cases.json not present", file != null)
        val payload = file!!.reader(Charsets.UTF_8).use { reader ->
            Gson().fromJson(reader, GoldenEntityPayload::class.java)
        }
        assertEquals(100, payload.cases.size)

        var perGold = 0
        var perMatch = 0
        var locGold = 0
        var locMatch = 0
        var orgGold = 0
        var orgMatch = 0

        payload.cases.forEach { c ->
            val res = desensitizer.desensitizeParagraphs(
                paragraphs = c.paragraphs,
                additionalContextTexts = c.contextTexts
            )
            val predPer = res.entityTypes.filterValues { it == V9EntityType.PER }.keys
            val predLoc = res.entityTypes.filterValues { it == V9EntityType.LOC }.keys
            val predOrg = res.entityTypes.filterValues { it == V9EntityType.ORG }.keys
            val goldPer = c.extractedEntities["PER"].orEmpty().toSet()
            val goldLoc = c.extractedEntities["LOC"].orEmpty().toSet()
            val goldOrg = c.extractedEntities["ORG"].orEmpty().toSet()

            assertEquals("${c.caseId} PER mismatch", goldPer, predPer)
            assertEquals("${c.caseId} LOC mismatch", goldLoc, predLoc)
            assertEquals("${c.caseId} ORG mismatch", goldOrg, predOrg)
            assertEquals("${c.caseId} desensitized paragraphs mismatch", c.desensitizedParagraphs, res.paragraphs)

            perGold += goldPer.size
            perMatch += predPer.count { it in goldPer }
            locGold += goldLoc.size
            locMatch += predLoc.count { it in goldLoc }
            orgGold += goldOrg.size
            orgMatch += predOrg.count { it in goldOrg }
        }

        assertEquals(595, perGold)
        assertEquals(161, locGold)
        assertEquals(61, orgGold)
        assertEquals(perGold, perMatch)
        assertEquals(locGold, locMatch)
        assertEquals(orgGold, orgMatch)
    }

    private data class GoldenEntityPayload(
        val cases: List<GoldenEntityCase>
    )

    private data class GoldenEntityCase(
        @SerializedName("case_id") val caseId: String,
        @SerializedName("context_texts") val contextTexts: List<String>,
        val paragraphs: List<String>,
        @SerializedName("extracted_entities") val extractedEntities: Map<String, List<String>>,
        @SerializedName("desensitized_paragraphs") val desensitizedParagraphs: List<String>
    )
}
