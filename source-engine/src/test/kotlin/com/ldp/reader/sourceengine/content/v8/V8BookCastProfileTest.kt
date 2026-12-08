package com.ldp.reader.sourceengine.content.v8

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V8BookCastProfileTest {
    @Test
    fun extractsTwoCharNumeralTranslitAndCompoundProtagonists() {
        val refs = listOf(
            buildString {
                repeat(4) {
                    append("秦桑沉声道，青羊观夜风微寒。")
                    append("林七夜皱眉望向长街，赵空城低声问道究竟发生了何事。")
                    append("克莱恩苦笑摇头，阿尔杰站在甲板边沉默片刻。")
                    append("南宫婉轻声道，诸葛青缓缓收起折扇。")
                }
            },
            buildString {
                repeat(4) {
                    append("秦桑微一拱手，向着石阶走去。")
                    append("林七夜转身离开小巷，赵空城立刻跟了上去。")
                    append("克莱恩点头回应，阿尔杰目光微沉。")
                    append("南宫婉闻言起身，诸葛青淡淡一笑。")
                }
            },
            buildString {
                repeat(4) {
                    append("秦桑取出乌木剑，抬头望向山门。")
                    append("林七夜神色一变，对赵空城说道小心。")
                    append("克莱恩深吸一口气，看向窗外。")
                    append("南宫婉微微一愣，诸葛青拱手行礼。")
                }
            }
        )

        val profile = V8BookCastProfile.build(refs)
        assertTrue(profile.reliable)
        val names = profile.members.map { it.name }.toSet()
        assertTrue("expected 秦桑 in $names", "秦桑" in names)
        assertTrue("expected 林七夜 in $names", "林七夜" in names)
        assertTrue("expected 克莱恩 in $names", "克莱恩" in names)
        assertTrue("expected 阿尔杰 in $names", "阿尔杰" in names)
        assertTrue("expected 南宫婉 in $names", "南宫婉" in names)
        assertTrue("expected 诸葛青 in $names", "诸葛青" in names)
    }

    @Test
    fun filtersStopWordsAndAbbReduplications() {
        val refs = listOf(
            "韩立说道：\"今日危险。\"韩立皱眉看向后山，浑身灵气微冷，金色光芒大盛。大师兄齐声遵命。众人眼巴巴说道，那厮笑眯眯说道。",
            "韩立冷笑道，韩立转身对众人说道。后山厉害无比，远方沙发旁全身微冷。大师兄恭声悄声道。某人眼巴巴点头，笑眯眯转身。"
        ).map { text -> text.repeat(4) }

        val profile = V8BookCastProfile.build(refs)
        val names = profile.members.map { it.name }.toSet()
        assertTrue("韩立" in names)
        listOf("全身", "金色", "厉害", "后山", "大师兄", "齐声", "恭声", "悄声", "微冷", "遵命", "眼巴巴", "笑眯眯").forEach { stop ->
            assertFalse("stop word $stop leaked into $names", stop in names)
        }
    }

    @Test
    fun deduplicatesSubstringAliasWithoutStealingSecondProtagonist() {
        val refs = (0 until 4).map { round ->
            buildString {
                repeat(4) {
                    append("叶文洁微微点头，对汪淼说道这只是开始第").append(round).append("节。")
                    append("汪淼皱眉看着电脑上的数据，又问叶文洁细节。")
                    append("叶文洁叹了口气，转身离开实验室。")
                    append("汪淼沉默片刻，低声自语道物理或许并不存在。")
                }
            }
        }

        val profile = V8BookCastProfile.build(refs)
        val protags = profile.protagonists.map { it.name }
        assertTrue("expected 叶文洁 & 汪淼 as protagonists, got $protags", "叶文洁" in protags && "汪淼" in protags)
        assertFalse("文洁 must not steal a cast slot from 叶文洁: ${profile.members}", "文洁" in profile.members.map { it.name })
    }

    @Test
    fun spatialCoOccurrenceBridgesRenameAndAdjacentPovButRejectsMidSplice() {
        val refs = (1..4).map { idx ->
            "张小凡说道第${idx}次试剑。田灵儿笑道，宋大仁点头望向青云山。张小凡收起烧火棍转身离开。"
                .repeat(6)
        }
        val base = V8BookCastProfile.build(refs)
        assertTrue(base.reliable)

        // Co-occurring chapter: 张小凡 + 鬼厉 interleaved within 200 chars and张小凡 present in tail 40%
        val renameChapter = buildString {
            repeat(5) {
                append("鬼厉冷冷望着前方石壁，身旁的影子却仍是当年的张小凡。")
                append("鬼厉低声道莫要多问，张小凡心中旧梦微动。")
            }
        }
        val cleanForeignTailSplice = buildString {
            append("张小凡沉声道今日便到此为止，青山风雪渐停，竹林钟声远去。".repeat(8))
            append("寒风吹过苍茫高原，远处孤峰耸立，云海翻涌不息，千年前的遗迹在夜色中微光闪烁。".repeat(12))
            append("韩立默默催动青元剑诀，玄天斩灵剑化作长虹，韩立眉头一皱说道不可大意，韩立转身遁走。".repeat(6))
        }

        val bridged = base.discoverBridgedNames(
            cleanChapters = listOf(
                132 to renameChapter,
                133 to cleanForeignTailSplice
            ),
            maxGapChapters = 15
        )
        assertTrue("ghost alias 鬼厉 should bridge", "鬼厉" in bridged.sourceChaptersByAssociatedName)
        assertTrue("canRescueChapter nearby should be true", bridged.canRescueChapter(135, "鬼厉冷笑一声挥剑斩下。"))
        assertFalse("canRescueChapter far should be false", bridged.canRescueChapter(180, "鬼厉冷笑一声挥剑斩下。"))
        assertFalse("mid-chapter spliced foreign lead 韩立 must NOT bridge", "韩立" in bridged.sourceChaptersByAssociatedName)
        assertFalse("spliced tail chapter must fail hasBodyOwnCast", base.hasBodyOwnCast(cleanForeignTailSplice))
    }

    @Test
    fun filterConsistentReferencesEvictsOutlierAnchorWithoutStarvingContext() {
        fun ownCh(i: Int) = V8ChapterInput(
            i,
            "第${i}章",
            "秦桑沉声说道石阶之上寒气逼人，寂心道人微微点头，白江澜取出乌木剑巡视四周。".repeat(6)
        )
        val poisoned = V8ChapterInput(
            700,
            "第701章",
            "韩立催动法决说道此事非同小可，墨大夫皱眉望向药园，韩立起身收回灵石。".repeat(6)
        )
        val refs = listOf(ownCh(10), ownCh(120), ownCh(240), ownCh(360), ownCh(480), ownCh(600), poisoned)

        val filtered = V8BookCastProfile.filterConsistentReferences(refs, minKeep = 5)
        assertEquals(6, filtered.size)
        assertFalse(filtered.any { it.index == 700 })
    }

    @Test
    fun narrationStyleDetectsPersonFlipIgnoringDialogueQuotes() {
        val thirdPersonWithQuotes = List(3) {
            "他推开木门望向街口，沉声问道：“我今夜必须走一趟，你可愿随我去？”她摇了摇头，他也沉默了。".repeat(4)
        }
        val firstPersonNarrative = "我独自走过长街，心中暗暗警惕。我看见她站在桥头，我急忙加快脚步，我对自己说不要回头。".repeat(6)

        val refStyle = V8NarrationStyle.combine(thirdPersonWithQuotes)
        val curThirdStyle = V8NarrationStyle.analyze(thirdPersonWithQuotes.first())
        val curFirstStyle = V8NarrationStyle.analyze(firstPersonNarrative)

        assertTrue(refStyle.reliable)
        assertTrue(refStyle.firstPersonRatio < 0.15)
        assertFalse(V8NarrationStyle.isPersonFlip(refStyle, curThirdStyle))
        assertTrue(V8NarrationStyle.isPersonFlip(refStyle, curFirstStyle))
    }

    @Test
    fun detectsEmbeddedChapterHeadingLineAndIgnoresCurrentOrdinal() {
        val rawSpliced = """
            第五十章 幽谷重逢
            秦桑缓步走入幽谷，灵泉边雾气缭绕，松林深处隐约传来钟鸣声。
            他将乌木剑横于膝前，仔细调息体内的真气，直到天边泛起微光才睁开双目。
            秦桑缓步走入幽谷，灵泉边雾气缭绕，松林深处隐约传来钟鸣声。
            他将乌木剑横于膝前，仔细调息体内的真气，直到天边泛起微光才睁开双目。
            秦桑缓步走入幽谷，灵泉边雾气缭绕，松林深处隐约传来钟鸣声。
            他将乌木剑横于膝前，仔细调息体内的真气，直到天边泛起微光才睁开双目。
            秦桑缓步走入幽谷，灵泉边雾气缭绕，松林深处隐约传来钟鸣声。
            他将乌木剑横于膝前，仔细调息体内的真气，直到天边泛起微光才睁开双目。
            第二百零一章 星海跃迁
            战舰缓缓驶出跃迁通道，指挥官盯着全息星图上的红色警报，下令所有护卫舰进入一级戒备。
            透明穹顶之外流光掠过，太空城港口的灯火在漆黑的宇宙背景里格外醒目。
            战舰缓缓驶出跃迁通道，指挥官盯着全息星图上的红色警报，下令所有护卫舰进入一级戒备。
            透明穹顶之外流光掠过，太空城港口的灯火在漆黑的宇宙背景里格外醒目。
            战舰缓缓驶出跃迁通道，指挥官盯着全息星图上的红色警报，下令所有护卫舰进入一级戒备。
            透明穹顶之外流光掠过，太空城港口的灯火在漆黑的宇宙背景里格外醒目。
            战舰缓缓驶出跃迁通道，指挥官盯着全息星图上的红色警报，下令所有护卫舰进入一级戒备。
            透明穹顶之外流光掠过，太空城港口的灯火在漆黑的宇宙背景里格外醒目。
            战舰缓缓驶出跃迁通道，指挥官盯着全息星图上的红色警报，下令所有护卫舰进入一级戒备。
            透明穹顶之外流光掠过，太空城港口的灯火在漆黑的宇宙背景里格外醒目。
        """.trimIndent()
        val offsets = V8BookCastProfile.extractEmbeddedChapterHeadingOffsets(rawSpliced, "第五十章 幽谷重逢")
        assertTrue("expected embedded chapter heading offset, got $offsets", offsets.isNotEmpty())
        assertTrue(offsets.single() in 80..rawSpliced.length)

        val sequentialRaw = """
            第五十章 幽谷重逢
            秦桑缓步走入幽谷，灵泉边雾气缭绕。
            他调息片刻便准备继续赶路，远远看见前方石碑。
            第五十一章 青云再现
            石碑旁刻着古老符文，秦桑驻足凝望。
        """.trimIndent()
        assertTrue(
            V8BookCastProfile.extractEmbeddedChapterHeadingOffsets(sequentialRaw, "第五十章 幽谷重逢").isEmpty()
        )
    }

    @Test
    fun bigramProfileAndMidSpliceScanDetect20And50And65PercentCutoffs() {
        val ownChapters = listOf(
            "秦桑提着青铜灯走过雨后青羊观石阶，观外松林灵泉微响，寂心道人摊开泛黄道经讲授吐纳口诀。白江澜捧来清茶，提醒众弟子今夜山门法阵不可懈怠，黑煞教余孽仍在山下窥伺。".repeat(24),
            "夜深之后秦桑在青羊观后院演练剑诀，乌木剑划过雨丝震碎落叶。寂心道人目光沉静，嘱咐秦桑莫忘翠明山旧事，青砖上残留的剑痕恰与当年师门密卷所述如出一辙。".repeat(24),
            "清晨雾散，白江澜陪着秦桑下翠明山采购灵符与丹药，沿途坊市修士云集。秦桑以两枚灵石换回旧剑穗，心中推演吐纳心法，隐约摸到炼气高阶瓶颈松动之兆。".repeat(24),
            "回到青羊观时寂心道人已候在正殿，桌上放着半截残破阵盘。秦桑仔细端详阵纹脉络，想起黑煞教密探曾提及翠明山南麓古洞藏有前朝修士遗蜕与道经残篇。".repeat(24),
            "三日后秦桑与白江澜同赴古洞探查，松风穿过幽暗石廊。秦桑祭出乌木剑护住周身，灵泉水汽化为寒霜，寂心道人传音叮嘱切莫触碰洞顶禁制阵旗。".repeat(24)
        )
        val foreignChapter = (
            "舰长按下控制台启动星际跃迁引擎，透明舷窗外无数星云掠过，机械警卫沿金属走廊来回巡逻。副官盯着全息雷达喊道，第九殖民区量子信号再次中断，必须立刻派出登陆舱核查矿站反应堆。" +
                "指挥官戴上战术目镜，舱门气压缓缓均衡，激光炮塔已全部充能就绪，太空港航道灯光在幽暗虚空中次第熄灭。"
            ).repeat(24)

        val cast = V8BookCastProfile.build(ownChapters)
        val bigram = V8BigramProfile.build(ownChapters)
        assertTrue(cast.reliable)
        assertTrue(bigram.reliable)

        // Clean own chapter must return null
        val cleanTest = ownChapters[2].take(2_400)
        assertNull(V8BigramProfile.scanMidChapterSplice(cleanTest, bigram, cast))

        // Mid-spliced chapters at 20%, 50%, 65% of ~2,200 chars must be caught!
        val ownBody = ownChapters[1].take(2_200)
        for (frac in listOf(0.20, 0.50, 0.65)) {
            val cut = (ownBody.length * frac).toInt()
            val spliced = ownBody.substring(0, cut) + foreignChapter.take(1_400)
            val result = V8BigramProfile.scanMidChapterSplice(spliced, bigram, cast)
            assertNotNull("failed to detect mid-splice at frac=$frac (cut=$cut, len=${spliced.length})", result)
            assertTrue(
                "offset ${result!!.offset} too far from $cut",
                kotlin.math.abs(result.offset - cut) <= 260
            )
            assertTrue(result.spatialCastTakeover || result.bigramTripleGate)
        }
    }

    @Test
    fun generalStructuralFiltersRejectVerbFragmentsRealmsAndKeepRealNames() {
        val chapters = listOf(
            "韩立说道：「药园灵草须小心收好。」韩立收起玉瓶时，立暗暗问道：「可曾惊动守卫？」立连忙低声道：「并未惊动任何人。」此时林青玄笑道：「青玄接过玉匣便是。」至华真人皱眉问道，齐斟酌点头说道，金丹真人笑道，元婴老祖摇头道，那元婴说道。白刷刷笑道。",
            "韩立转身望着山谷，韩立微微一笑道，立转头问道：「阵眼在何处？」立暗暗沉声道：「就在北侧。」林青玄开口道：「青玄接此密卷，必不负重托。」至华真人沉声道，齐斟酌笑道，金丹真人点头道，元婴老祖微笑道，元婴问道，白刷刷低声道。",
            "韩立收起法器离开大殿，韩立拱手道，林青玄随后赶到笑道，至华真人缓缓道：「诸位小心行事。」齐斟酌接过令符皱眉道，金丹真人沉声道，元婴老祖叹道，林青玄转身看着石壁上的古阵纹络，韩立与林青玄并肩而行，众人一同退出青石大殿。",
            "韩立笑道：「茶楼久候多时。」韩立点头问道，林青玄微微一笑道，林青玄起身拱手道，至华真人笑道：「此行顺利。」齐斟酌拱手微笑道：「幸不辱命。」至华真人与齐斟酌并肩踏入雅间落座饮茶，韩立与林青玄仔细核对宗门手札记载。"
        ).map { it.repeat(3) }

        val profile = V8BookCastProfile.build(chapters)
        assertTrue(profile.reliable)
        val extracted = profile.members.mapTo(HashSet()) { it.name }
        assertTrue("expected real protagonist 韩立 in $extracted", "韩立" in extracted)
        assertTrue("expected real supporting 至华真人 in $extracted", "至华真人" in extracted)
        assertTrue("expected real name 齐斟酌 in $extracted", "齐斟酌" in extracted)
        assertTrue("expected shifted fragment 青玄接 suppressed in $extracted", "青玄接" !in extracted)
        assertTrue("expected adverb fragment 立暗暗 suppressed in $extracted", "立暗暗" !in extracted)
        assertTrue("expected adverb fragment 立连忙 suppressed in $extracted", "立连忙" !in extracted)
        assertTrue("expected verb fragment 立转头 suppressed in $extracted", "立转头" !in extracted)
        assertTrue("expected ABB adverb 白刷刷 suppressed in $extracted", "白刷刷" !in extracted)
        assertTrue("expected realm title 金丹真人 suppressed in $extracted", "金丹真人" !in extracted)
        assertTrue("expected realm title 元婴老祖 suppressed in $extracted", "元婴老祖" !in extracted)
        assertTrue("expected standalone realm 元婴 suppressed in $extracted", "元婴" !in extracted)
    }

    @Test
    fun cohesiveMiddleFunctionNamesAndRejectsFreePhrases() {
        val noise = "众人心中都不敢大意，绝不能轻举妄动，只盼成为宗门栋梁，不知他为何迟疑，一身修为精纯无比。" +
            "他们虽然不敢前行，却也不愿就此放弃，绝不能让对方成为隐患。"
        val chapters = listOf(
            "林为舟沉声道：「夜雾渐浓，诸位且随我巡视山门。」赵不疑点头说道，沈从安握紧长剑望向石阶。旁人冷不防问道：王不敢出手么？张不能独自离开？成为人杰难，陈为何苦笑？修为高又有何用。许不凡低声道了一句。$noise",
            "林为舟笑道：「阵旗已稳，暂且歇息。」赵不疑微微一愣，沈从安起身拱手回应。有人冷不丁问道：王不敢再试？张不能留步？成为人上人太难，陈为何叹息？修为高便能肆意妄为？$noise",
            "林为舟转身望着松林，赵不疑沉声道不可大意，沈从安随后赶到与林为舟并肩而立。张其明笑道此局可解。$noise",
            "林为舟轻声道今夜风紧，赵不疑与沈从安仔细核对名录，张其明微微点头表示赞同。$noise"
        ).map { it.repeat(2) }

        val profile = V8BookCastProfile.build(chapters)
        assertTrue(profile.reliable)
        val extracted = profile.members.mapTo(HashSet()) { it.name }
        assertTrue("expected cohesive 姓+为+X 林为舟 in $extracted", "林为舟" in extracted)
        assertTrue("expected cohesive 姓+不+X 赵不疑 in $extracted", "赵不疑" in extracted)
        assertTrue("expected cohesive 姓+从+X 沈从安 in $extracted", "沈从安" in extracted)
        assertTrue("expected cohesive 姓+其+X 张其明 in $extracted", "张其明" in extracted)
        assertFalse("expected non-cohesive phrase 王不敢 rejected in $extracted", "王不敢" in extracted)
        assertFalse("expected non-cohesive phrase 张不能 rejected in $extracted", "张不能" in extracted)
        assertFalse("expected non-cohesive phrase 成为人 rejected in $extracted", "成为人" in extracted)
        assertFalse("expected non-cohesive phrase 陈为何 rejected in $extracted", "陈为何" in extracted)
        assertFalse("expected non-cohesive phrase 修为高 rejected in $extracted", "修为高" in extracted)
        assertFalse("expected bound adverb 冷不防 rejected in $extracted", "冷不防" in extracted)
        assertFalse("expected bound adverb 冷不丁 rejected in $extracted", "冷不丁" in extracted)
        assertFalse("expected single-occurrence 许不凡 rejected in $extracted", "许不凡" in extracted)

        val singleText = "赵不疑冷笑道，赵不疑转身望向山门，许不凡低声道一句。王不敢上前，众人都不敢多言，谁也不敢轻举妄动。"
        val singleNames = V8BookCastProfile.extractStrongEntityNames(singleText, minRawHits = 1)
        assertTrue("expected cohesive single-text 赵不疑 in $singleNames", "赵不疑" in singleNames)
        assertFalse("expected single-hit 许不凡 rejected in $singleNames", "许不凡" in singleNames)
        assertFalse("expected non-cohesive 王不敢 rejected in $singleNames", "王不敢" in singleNames)
    }
}
