package com.ldp.reader.sourceengine.content.v8

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V8V5SignalsTest {

    @Test
    fun salientProfileFiltersFunctionBigramsRespectsDfAndDetectsMidSplice() {
        val funcOnly = listOf(
            "的是。的是。的是。的是。的是。的是。的是。的是。的是。的是。",
            "没有。没有。没有。没有。没有。没有。没有。没有。没有。没有。"
        )
        val funcProfile = V8SalientNgramProfile.build(funcOnly)
        assertFalse(funcProfile.reliable)

        val refs = listOf(
            "青云宗议事堂内，林渊手持青云灵剑，注视着台上的星辰阵法与墨玉令牌，幽冥玄石静静躺在石盒中。" +
                "没有没有，的是的是，自己自己，说道说道，星辰阵法缓缓运转，青云灵剑发出清鸣，墨玉令牌泛起微光。",
            "后山禁地里，林渊再次催动星辰阵法，将青云灵剑与墨玉令牌放在石台中央，赤炎丹炉随即亮起。" +
                "什么什么，怎么怎么，因为因为，所以所以，星辰阵法灵气充沛，青云灵剑锋芒毕露，墨玉令牌印记清晰。"
        )
        val profile = V8SalientNgramProfile.build(refs)
        assertTrue(profile.reliable)
        assertTrue(profile.looMedian > 0.0)
        for (fg in listOf("没有", "的是", "自己", "说道", "什么", "怎么", "因为", "所以")) {
            assertEquals("Function bigram $fg should have zero salient weight", 0.0, profile.score(fg).rawCos, 1e-9)
        }

        val repeatedDf2Text = "星辰阵法，青云灵剑，墨玉令牌。".repeat(4)
        val singleDf1Text = "幽冥玄石，赤炎丹炉，青云宗内。".repeat(3)
        val repeatedScore = profile.score(repeatedDf2Text)
        val singleScore = profile.score(singleDf1Text)
        assertTrue("Expected df>=2 score > df=1 score", repeatedScore.rawCos > singleScore.rawCos)

        val expectedRatio = repeatedScore.rawCos / max(profile.looMedian, 0.02)
        assertTrue(abs(repeatedScore.ratio - expectedRatio) < 1e-9)

        val tinyRefs = listOf(
            "星辰阵法，青云灵剑。" + "的是。了一。自己。说道。一个。没有。不是。这个。那个。他们。".repeat(12),
            "青云灵剑，墨玉令牌。" + "什么。怎么。如何。知道。觉得。应该。必须。因为。所以。但是。".repeat(12)
        )
        val tinyProfile = V8SalientNgramProfile.build(tinyRefs)
        val tinyScore = tinyProfile.score("星辰阵法，墨玉令牌。")
        val flooredRatio = tinyScore.rawCos / max(tinyProfile.looMedian, 0.02)
        assertTrue(abs(tinyScore.ratio - flooredRatio) < 1e-9)

        val ownPrefix = ("青云宗内，林渊握紧青云灵剑驱动星辰阵法，墨玉令牌护住心脉。\n").repeat(32)
        val foreignSuffix = ("赛博警署大楼顶层，艾伦拔出电磁脉冲枪瞄准霓虹无人机，义体过载警报响彻街区。\n").repeat(32)
        val sliceTotalLen = 1_200
        for (pct in listOf(25, 50, 75)) {
            val targetCut = (sliceTotalLen * pct) / 100
            val pLen = targetCut.coerceAtLeast(240)
            val sLen = (sliceTotalLen - pLen).coerceAtLeast(360)
            val spliced = ownPrefix.take(pLen).trimEnd('\n') + "\n" + foreignSuffix.take(sLen)
            val cast = V8BookCastProfile.build(refs)
            val mid = V8SalientNgramProfile.scanMidChapterSplice(
                text = spliced,
                salientProfile = profile,
                castProfile = cast,
                minPrefixChars = 160,
                minSuffixChars = 300
            )
            assertNotNull("Expected mid splice result at $pct%", mid)
            assertTrue("Expected prefixRatio > suffixRatio at $pct%", mid!!.prefixRatio > mid.suffixRatio)
            assertTrue("Expected positive drop at $pct%", mid.drop > 0.0)
            assertTrue("Expected low selfCosine at $pct%", mid.selfCosine < 0.30)
        }
    }

    @Test
    fun worldFingerprintCapturesAllSevenCategoriesExcludesCastAndUrlsAndScoresTail() {
        val refs = listOf(
            "青云宗，长老林渊施展《九霄剑诀》，手中只有这把，焚天灵剑。此时筑基期灵压震动，青州城与「灵脉核心」，RX-90信标闪烁。\nhttps://example.com/a.js var_x=1;",
            "星辰阁内林渊再演《九霄剑诀》，挥动这柄，焚天灵剑，护住「灵脉核心」。筑基期气势震动，青州城，RX-90与，青云宗密令激活。\nfunction initMenu() { return 1; }",
            "离开，青州城后，林渊在，青云宗秘库取出「灵脉核心」与这口，焚天灵剑。他运转《九霄剑诀》稳固筑基期修为，RX-90终端随之校准。"
        )
        val cast = V8BookCastProfile.build(refs)
        val knownCast = cast.protagonists.mapTo(HashSet()) { it.name } + setOf("林渊")
        val fp = V8WorldFingerprint.build(refs, knownCastNames = knownCast)

        assertTrue(fp.usable)
        val cats = fp.terms.values.mapTo(HashSet()) { it.category }
        assertTrue("Missing categories; got=$cats, terms=${fp.terms.keys}", cats.containsAll(V8WorldCategory.entries))
        assertFalse(fp.terms.keys.any { key -> key.contains("林渊") })
        assertFalse(fp.terms.keys.any { key ->
            val lower = key.lowercase()
            lower.contains("https") || lower.contains("example") || lower.contains("function") || lower.contains("var_x")
        })

        val ownText = "林渊在青云宗广场施展《九霄剑诀》，手中焚天灵剑呼应「灵脉核心」与RX-90，引动青州城筑基期灵脉。"
        val ownMatch = fp.match(ownText)
        assertTrue(ownMatch.ownWorldScore > 0.0)
        assertEquals(0.0, ownMatch.foreignWorldAllScore, 1e-9)

        val foreignText = "天魔殿少主运转《血煞魔功》与《血煞魔功》，祭出魔渊剑踏入魔渊谷，天魔殿号令再起，魔渊剑震鸣不止。"
        val foreignMatch = fp.match(foreignText)
        assertTrue(foreignMatch.foreignWorldAllScore > 0.0)
        assertTrue(foreignMatch.foreignWorldAllHits >= 2)

        val combined = ownText.repeat(3) + foreignText
        val tailOnly = fp.tailSliceScore(combined, ownText.repeat(3).length)
        assertEquals(0.0, tailOnly.ownWorldScore, 1e-9)
        assertTrue(tailOnly.foreignWorldAllScore > 0.0)
    }

    @Test
    fun v5CastProfileHeuristicsHandleHeSurnameAbbStopsMultiPovAndAlnum() {
        val fillerNoise = "她眼巴巴看着窗外，小心地眼睁睁退去，绝不心翼翼。" +
            "她后退半步，高明之处可见一斑，大怒之下，老夫人淡定摇头，幽幽看着众人，诧异又焦急，前者无表情。"
        val ch1 = ("何妍站在门前说道：「为何你要如此逼问？无论如何都不行，任何条件我都拒绝。」何妍皱眉叹道，何妍望向风萧萧。" +
            "风萧萧点头笑道，风萧萧看向旁人。司婆婆点头笑道，司婆婆转身道。殷素素皱眉说道，殷素素摇头叹道。" +
            "Alice说道：「K-01已经就位。」" +
            fillerNoise).repeat(2)
        val ch2 = ("何妍皱眉低语，何以琛却冷静笑道：「风萧萧的判断没错。」何妍点头叹道。" +
            "司婆婆笑道，司婆婆转身看去。殷素素说道，殷素素点头起身。乔晶晶笑着点头，赵雅雅看向前方，凌妙妙说道。" +
            "Alice摇头看向K-01说道：「重量只有10kg或20cm。」\nhttps://example.org/a.js\nfunction runScript() {}\n" +
            "风萧萧转身走上前，何妍转身看向窗外。" + fillerNoise).repeat(2)
        val ch3 = ("何以琛看向何妍低声说道：「不管为何发生变故，任何阻碍都挡不住我们。」何妍冷静答道。" +
            "风萧萧与殷素素、司婆婆、乔晶晶、赵雅雅、凌妙妙齐声问道：「Alice和K-01准备好了吗？」沈墨推门而入。" +
            fillerNoise).repeat(2)
        val ch4 = ("沈墨持刀步入长街，沈墨看着前方冷声说道：「这一局必须赢，陆离在西门等我。」" +
            "沈墨转身离去，沈墨目光如电。何妍在楼上望见沈墨，风萧萧随后跟上。" + fillerNoise).repeat(2)
        val ch5 = ("陆离登上城楼，陆离挥剑叹道：「沈墨已经出发，顾寒很快也会赶到。」" +
            "陆离纵身跃下，陆离神色冷峻。沈墨在街角停步，陆离随后接应，顾寒吹响哨音。" + fillerNoise).repeat(2)
        val ch6 = ("顾寒推开密室大门，顾寒低声说道：「何妍和沈墨分头行事，K-01记录着时间，Alice负责接应。」" +
            "顾寒拿起长弓，顾寒凝视远方。陆离与顾寒交换眼神，风萧萧守在后方。" + fillerNoise).repeat(2)

        val profile = V8BookCastProfile.build(listOf(ch1, ch2, ch3, ch4, ch5, ch6))
        assertTrue("Expected reliable cast profile", profile.reliable)
        val memberNames = profile.members.mapTo(HashSet()) { it.name }

        // '何' refined: keep real 何* names, block question/adverb compounds
        assertTrue("Expected 何妍 kept, got=$memberNames", "何妍" in memberNames)
        assertFalse("为何" in memberNames)
        assertFalse("如何" in memberNames)
        assertFalse("任何" in memberNames)

        // '风' + ABB refined: keep 风萧萧/司婆婆/殷素素, block 眼巴巴/眼睁睁/心翼翼
        assertTrue("Expected 风萧萧 kept, got=$memberNames", "风萧萧" in memberNames)
        assertTrue("Expected 司婆婆 kept, got=$memberNames", "司婆婆" in memberNames)
        assertTrue("Expected 殷素素 kept, got=$memberNames", "殷素素" in memberNames)
        assertFalse("眼巴巴" in memberNames)
        assertFalse("眼睁睁" in memberNames)
        assertFalse("心翼翼" in memberNames)

        // 28 STOP_WORDS sample blocked
        for (stop in listOf("后退", "高明", "大怒", "老夫人", "无表情", "淡定", "幽幽", "诧异", "焦急", "后者")) {
            assertFalse("Stop word leaked: $stop", stop in memberNames)
        }

        // Latin/alphanumeric handles kept while URLs/JS/units blocked
        assertTrue("Expected Alice kept, got=$memberNames", "Alice" in memberNames)
        assertTrue("Expected K-01 kept, got=$memberNames", "K-01" in memberNames)
        for (noise in listOf("https", "http", "function", "var", "kg", "cm")) {
            assertFalse("Alnum noise leaked: $noise", noise in memberNames)
        }

        // Multi-POV scaling (n >= 6 allows up to 4 protagonists >= 0.35 coverage)
        assertTrue(
            "Expected >= 3 protagonists in multi-POV 6-ref build, got=${profile.protagonists}",
            profile.protagonists.size >= 3
        )
        assertTrue(profile.protagonists.size <= 4)
    }

    @Test
    fun filterConsistentReferencesEvictsIsolatedLowSalientOutlierWhileKeepingSubArc() {
        fun mainChapter(idx: Int): V8ChapterInput {
            val body = "青云山外门演武场内，林渊手持玄铁长剑与大师兄对练，周围弟子议论青云宗大比。" +
                "林渊运转吐纳心法，长剑破风而出，大师兄点头赞许林渊的剑招愈发纯熟，青州灵气汇聚。"
            return V8ChapterInput(idx, "第${idx + 1}章 演武练剑", body.repeat(3))
        }
        fun subArcChapter(idx: Int, dayHint: String): V8ChapterInput {
            val body = "太古秘境深处，天劫丹鼎发出轰鸣，苏婉与墨渊并肩稳住天劫丹鼎的雷纹阵盘，$dayHint。" +
                "苏婉祭出寒冰玉符，墨渊以赤焰灵印护住天劫丹鼎，二人携手压制雷劫余波。"
            return V8ChapterInput(idx, "第${idx + 1}章 秘境炼鼎", body.repeat(3))
        }
        val isolatedOutlier = V8ChapterInput(
            index = 3,
            title = "第四章 异常插播",
            content = ("机甲维修车间里，技师用液压扳手拧紧反应堆法兰，星舰引擎测试报告显示推进剂压力正常，" +
                "星港调度台通知货运穿梭机立即返航补充液氮燃料，货舱清单核对无误。").repeat(3)
        )

        val chapters = listOf(
            mainChapter(0),
            mainChapter(1),
            mainChapter(2),
            isolatedOutlier,
            mainChapter(4),
            subArcChapter(5, "第一日阵纹稳固"),
            subArcChapter(6, "第二日丹鼎功成")
        )
        val filtered = V8BookCastProfile.filterConsistentReferences(
            chapters = chapters,
            minKeep = 5,
            bookTitle = "青云问道"
        )
        val keptIndexes = filtered.mapTo(HashSet()) { it.index }
        assertFalse("Expected isolated low-salient outlier 3 evicted, kept=$keptIndexes", 3 in keptIndexes)
        assertTrue("Expected 2-chapter sub-arc anchor 5 preserved, kept=$keptIndexes", 5 in keptIndexes)
        assertTrue("Expected 2-chapter sub-arc anchor 6 preserved, kept=$keptIndexes", 6 in keptIndexes)
    }

    @Test
    fun qualityGateRejectsLongUnnumberedNonStoryProfileAndStripsJsCallLines() {
        val gate = V8ChapterQualityGate()
        val longArchiveBody = ("姓名：林银月\n年龄：十八岁\n功法：太虚幻影步、寒月剑诀。\n" +
            "背景：银月家族这一代的天之骄女，从小跟随宗门长老在寒渊谷修行，性格冷峻却心怀苍生。\n").repeat(65)
        assertTrue(longArchiveBody.length > 3200)
        val archiveRes = gate.inspect(V8ChapterInput(10, "主角档案（银月版）", longArchiveBody))
        assertEquals(V8ChapterQualityType.NON_STORY, archiveRes.type)

        val storyProse = "林渊推开木门走进青州客栈，店小二端来热茶。林渊取出传讯玉符查看宗门任务，决定连夜动身。\n".repeat(12)
        val numberedEndStory = gate.inspect(V8ChapterInput(9, "第十章 终章之战", storyProse))
        assertEquals(V8ChapterQualityType.CLEAN_STORY, numberedEndStory.type)

        val numberedBonus = gate.inspect(V8ChapterInput(10, "第10章 番外：作者感言", storyProse))
        assertEquals(V8ChapterQualityType.NON_STORY, numberedBonus.type)

        val jsTailChapter = storyProse + "\nzj_bktj();\n"
        val jsRes = gate.inspect(V8ChapterInput(11, "第十一章 夜探山门", jsTailChapter))
        assertTrue(jsRes.metrics.codeLines >= 1)
        assertTrue(jsRes.metrics.removedLines >= 1)
        assertFalse(jsRes.cleanText.contains("zj_bktj"))

        assertTrue(
            V8ChapterQualityGate.isAuthorNoteOrMetaChapter(
                "上架感言",
                "感谢大家一直以来的支持，明天中午十二点正式上架，求首订求月票，本书不会太监。"
            )
        )
    }

    @Test
    fun detectorStripsJsAndUnheaderedAuthorNoteWithoutFalseWrongButCatchesEmbeddedSplice() {
        val detector = V8PsbmtDetector(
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
        val refs = listOf(
            V8ChapterContext(0, "第一章 初入青云", ("青云宗内，林渊手持青云灵剑演练星辰阵法，弟子们在演武场切磋修为，长老林墨点头赞许。").repeat(12)),
            V8ChapterContext(1, "第二章 夜探藏经", ("夜色下林渊与苏晴潜入青云宗藏经阁，苏晴催动玉佩挡住禁制，林渊记下残缺剑谱。").repeat(12)),
            V8ChapterContext(2, "第三章 宗门大比", ("宗门大比擂台上，林渊施展青云灵剑击败对手，苏晴与长老林墨在看台微笑颔首。").repeat(12))
        )
        val mainBody = ("第四章清晨，林渊擦拭青云灵剑走上演武台，苏晴递来一枚灵丹笑道：「今日宗门大比决赛要小心。」林渊点头运转星辰阵法心法迎敌。").repeat(11)
        val unheaderedNote = "\nzj_bktj();\n看到有些书友在书评区问最近更新为什么慢了一点，其实作者这周感冒刚恢复，明天恢复双更，求各位月票和订阅支持一下本书！"
        val withNote = detector.detect(
            V8PsbmtInput(
                previousChapters = refs,
                current = V8ChapterContext(3, "第四章 决赛交锋", mainBody + unheaderedNote)
            )
        )
        assertEquals(V8PsbmtStatus.NORMAL, withNote.status)
        assertFalse(detector.cleanBody(mainBody + unheaderedNote, "第四章 决赛交锋").contains("zj_bktj"))
        assertFalse(detector.cleanBody(mainBody + unheaderedNote, "第四章 决赛交锋").contains("求各位月票"))

        val embeddedForeign = "\n第888章 陌生都市\n" +
            ("沈天南开着红色跑车驶入江海市机场高速，助理汇报集团股价下跌，财务总监林浩等待签字并准备召开董事会。").repeat(14)
        val splicedAfterNote = detector.detect(
            V8PsbmtInput(
                previousChapters = refs,
                current = V8ChapterContext(3, "第四章 决赛交锋", mainBody + unheaderedNote + embeddedForeign)
            )
        )
        assertTrue(
            "Expected WRONG or SUSPECT when embedded foreign chapter follows author note, got=${splicedAfterNote.status}",
            splicedAfterNote.status == V8PsbmtStatus.WRONG_CONFIRMED ||
                splicedAfterNote.status == V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED
        )
    }

    @Test
    fun v5TailGuardsProtectEdgeOwnChaptersAndGuardedForeignLeadCatchesDominantIntruder() {
        val foreignMarker = "江海市红色跑车董事会财务总监"
        val denseModel = DenseControlSemanticModel(foreignMarker)
        val detector = V8PsbmtDetector(
            config = V8PsbmtConfig(
                safeSuffixLowRatio = 0.0,
                maxFutureChapters = 0
            ),
            semanticModel = denseModel
        )
        // Rich varied multi-sentence prose (>= 550 chars per ref) so V8IdentitySketch has >= 80 distinct terms
        val richBase = listOf(
            "清晨雾气弥漫青云宗山脚，林渊背着木箱沿青石台阶登上外门广场，苏晴早已在碑亭前等候多时。" +
                "两位弟子取出传讯玉牌查验身份，随后穿过古松小径步入传功殿，殿内灵灯如昼照亮四周墙面古刻。" +
                "林渊运转《九霄剑诀》感受周围充沛灵脉，焚天灵剑在剑匣中发出轻颤，青州城远处的钟声顺风传来。" +
                "苏晴轻声提醒今日筑基期试炼规则繁琐，必须先稳住「灵脉核心」护阵再开启石门机关，切忌贸然深入寒潭。" +
                "两人站在廊檐下清点阵旗数量，又核对各处执事名录与灵石配额，直至旭日东升方才缓步踏入石殿。",
            "午后烈日倾泻在演武坪上，林渊握紧焚天灵剑缓缓步入剑阵中心，苏晴站在石栏旁观察阵纹变化。" +
                "周围几名外门长老低声议论青州城近日商队异常减少的消息，猜测荒原古迹或已提前苏醒。" +
                "随着口诀念罢，《九霄剑诀》化作数道清冽剑气掠过石柱，「灵脉核心」骤然亮起淡金色光幕。" +
                "林渊收剑归鞘额角微微见汗，苏晴立刻递上冰镇灵茶与新绘制的青云宗地形简图以备夜巡之用。" +
                "傍晚钟鼓齐鸣之时，内门师兄送来新一批药材清单与轮值玉简，叮嘱两人夜半按时前往北坡查验阵基。",
            "暮色降临时后山药田笼罩薄霜，林渊提灯检查赤血灵芝长势，苏晴则在石屋里整理前代笔记。" +
                "桌上摊开的皮纸详细标注青州城暗渠走向与历次筑基期考核要点，字里行间多次提及「灵脉核心」隐患。" +
                "林渊推门进屋擦拭焚天灵剑上的水汽，两人对照星图推演《九霄剑诀》第三重变化直到三更鼓响。" +
                "窗外松涛阵阵吹动檐角铜铃，青云宗护山大阵光华流转不息，护佑着整座静谧山门渡过寒夜。" +
                "翌晨雾散之后，巡山弟子送回南门回执，确认沿途禁制一切安好且无外敌窥伺。",
            "深夜鼓楼风声渐紧，林渊与苏晴赶往镇妖塔底查看封印裂痕，沿途火把映红古老青铜门扉。" +
                "塔壁镌刻的古篆微弱闪烁，显然与青州城地下「灵脉核心」波动息息相关，不容半点松懈。" +
                "林渊深吸一口气再次催动《九霄剑诀》，焚天灵剑斩落数缕逸散黑气，苏晴紧接着抛出阵旗补全缺口。" +
                "一刻钟后震动渐渐平息，筑基期灵压重归稳固，两人并肩拾级而上返回青云宗东侧值房休整。" +
                "清晨交接班时，值守执事仔细登记当夜灵纹损耗数据，并将玉碟妥善封存进青石密匣之内。"
        ).map { it + " " + it }
        val customRefs = richBase.mapIndexed { i, prose ->
            val extra = if (i < 2) "陈管家提着灯笼在院门外静候吩咐。陈管家低声汇报库房账目已清点完毕，随后缓步退入廊下。" else ""
            V8ChapterContext(i, "第${i + 1}章 青州问道", prose + extra)
        }

        // 1. Guarded foreign-lead override catches completely foreign chapter even if 1 stray low-cast supporting name hit exists
        val intruderWithMinorSupporting = (
            "陈管家低头退出大门，随后" +
                ("$foreignMarker，秦风大步走入江海市交易大厅。" +
                    "秦风冷声说道：「把所有海外账户冻结，顺便通知律师起草并购违约函。」" +
                    "秦风盯着电脑大盘皱起眉头，秦风抬手示意助手退下，秦风亲自拨通电话警告对手。" +
                    "大厅外霓虹闪烁车流穿梭，证券记者纷纷举起相机围堵集团旋转门，秦风面色阴沉走进专用电梯。").repeat(4)
            )
        val overrideRes = detector.detect(
            V8PsbmtInput(
                previousChapters = customRefs,
                current = V8ChapterContext(4, "第五章 都市风暴", intruderWithMinorSupporting)
            )
        )
        assertEquals(V8PsbmtStatus.WRONG_CONFIRMED, overrideRes.status)
        assertEquals(true, overrideRes.evidence["wholeDominantForeignOverride"])

        // 2. Scene-break epilogue guard + Title-tail guard keep late reflective own-chapter NORMAL when foreignLeadScore == 0.0
        val ownPart = richBase[0] + richBase[1]
        val tailAfterSceneBreak = "\n※※※\n" +
            "岁月如梭转眼数月过去，青州归途上的夕阳染红了古道边每一片落叶，晚风轻拂山林带来久违宁静。" +
            "当年种种风波早已尘埃落定，独行旅人缓步经过石桥回望远处灯火，心中只剩对故土平安的浅浅祝福。"
        val sceneProtected = detector.detect(
            V8PsbmtInput(
                previousChapters = customRefs.mapIndexed { i, ctx -> V8ChapterContext(i, ctx.title, richBase[i]) },
                current = V8ChapterContext(4, "第五章 青州归途", ownPart + tailAfterSceneBreak)
            )
        )
        assertEquals(V8PsbmtStatus.NORMAL, sceneProtected.status)
        assertEquals(0.0, sceneProtected.evidence["wholeCastForeignLeadScore"])
    }

    @Test
    fun validatorSamplesEvenlySpacedBgeReferencesAndBridgesMaxTwoHops() {
        val recordingModel = RecordingSemanticModel()
        val validator = V8SourceChapterValidator(
            semanticModel = recordingModel,
            config = V8PsbmtConfig(
                minLowThreshold = 0.015,
                maxLowThreshold = 0.055,
                lowThresholdMinDrop = 0.02,
                normalThresholdMinDrop = 0.01,
                minNormalThresholdGap = 0.01,
                futureRescueThreshold = 0.08,
                tailClusterFutureThreshold = 0.12,
                maxReferenceChapters = 5
            )
        )

        val sceneDetails = listOf(
            "松风竹林晨雾缭绕，飞瀑石阶水汽微凉，外门试剑石刻满历代掌门批注",
            "丹房赤铜药炉火候正旺，药童捧着雪莲玉盒穿行廊庑清点药材年份",
            "藏经阁三层樟木书架排列整齐，古篆竹简记载上古御气口诀与星象",
            "北崖寒潭冰棱悬垂数丈，冷冽潭水映照峭壁铭文令经脉运行愈发沉稳",
            "山脚集市茶肆客旅往来不绝，铁匠铺叮当锤炼玄铁剑坯并校验锋芒",
            "荒岭古刹残碑半掩青苔之中，雨夜灯笼照亮檐角铜铃随风发出低吟",
            "玄江渡口木桥潮声起伏，渔舟点亮油灯缓缓穿过芦苇浅滩停靠石埠",
            "西岭幽洞晶矿微光闪烁，石壁天然纹理犹如棋盘纵横蕴含玄奥变化",
            "观星高台铜仪刻度精密，夜幕降临之际北斗星辉倾泻在九宫玉盘之上",
            "古冢石碑矗立荒原深处，残剑插在青岩裂缝记录昔年宗门立誓旧事",
            "正殿玉阶庄严肃穆，守殿长老掀开锦盒展现历代流传的镇宗信物"
        )
        val contexts = (0 until 10).map { idx ->
            val detail = sceneDetails[idx]
            val prose = if (idx < 7) {
                "REF_ANCHOR_$idx 青云宗内，林渊说道：「苏晴师妹请看。」$detail。"
            } else {
                "REF_ANCHOR_$idx 青云宗内，林渊与苏晴同行，苏晴笑道：「林渊师兄请看。」陈老点头。$detail。"
            }
            V8ChapterInput(idx, "第${idx + 1}章 修剑之路", (prose + detail).repeat(6))
        }
        val extraChapter = V8ChapterInput(
            index = 10,
            title = "第十一章 长老传承",
            content = ("REF_ANCHOR_10 青云宗大殿内，林渊手持长剑向弟子们演练剑法，苏晴协助布阵。${sceneDetails[10]}。").repeat(6)
        )
        validator.validate(
            V8SourceRunRequest(
                title = "青云剑录",
                author = "test",
                sourceKey = "source-v5",
                chapters = contexts + extraChapter,
                markableChapterIndexes = setOf(10),
                contextChapterIndexes = (0..9).toSet()
            )
        )
        assertTrue(recordingModel.recordedReferenceBatches.isNotEmpty())
        val firstBatch = recordingModel.recordedReferenceBatches.first()
        assertEquals(5, firstBatch.size)
        val markers = firstBatch.map { text ->
            Regex("""REF_ANCHOR_(\d+)""").find(text)!!.groupValues[1].toInt()
        }
        // Evenly spaced across 0..9 should span front (0), middle, and end (9), NOT 5..9 takeLast(5)!
        assertEquals(0, markers.first())
        assertEquals(9, markers.last())
        assertTrue("Expected evenly spaced markers across 0..9, got=$markers", markers.any { it in 3..6 })

        // Verify bounded 2-hop bridging via V8BookCastProfile.discoverBridgedNames (each ref >= 180 chars)
        val baseRefs = listOf(
            "林渊站在青云广场说道：「今日入门试炼开始。」林渊拔剑指向演武石，四周弟子屏息凝神等待命令。".repeat(6),
            "林渊走进议事堂冷声笑道：「所有弟子听令。」林渊凝神推演剑诀，堂下众人纷纷抱拳行礼应声。".repeat(6),
            "林渊在藏经阁翻阅古籍，林渊摇头叹道：「剑意仍差一线。」林渊随即收好玉简推门而出。".repeat(6)
        )
        val baseCast = V8BookCastProfile.build(baseRefs)
        assertTrue(baseCast.reliable)
        assertTrue(baseCast.protagonists.any { it.name == "林渊" })

        val hop1Chapters = listOf(
            10 to ("林渊看向前方说道：「苏晴你随我巡山。」苏晴点头道：「明白，苏晴这就点齐阵盘。」林渊与苏晴同往。").repeat(5),
            11 to ("林渊在长廊停步对苏晴说道：「小心埋伏。」苏晴轻声笑道：「苏晴早有准备。」二人并肩而行。").repeat(5)
        )
        val hop1 = baseCast.discoverBridgedNames(hop1Chapters, allowAssociatedAnchors = false)
        assertTrue("Expected Hop-1 苏晴 associated, got=${hop1.profile.associated.map { it.name }}", hop1.profile.associated.any { it.name == "苏晴" })

        val hop2And3Chapters = hop1Chapters + listOf(
            12 to ("苏晴走到石室前说道：「前辈请出山。」陈老缓缓道：「开启护山剑阵。」苏晴行礼，陈老点头，陈老转身看向阵心。" +
                "山谷间风声渐息，石阶上落满苍翠松针，众人屏息等待阵纹合拢，火把将古殿映照得通明如昼。"),
            13 to ("苏晴捧着玉简对陈老说道：「阵纹有变。」陈老皱眉：「先稳住阵心。」陈老笑道，苏晴立刻接过阵盘站在左侧。" +
                "石壁符文流转微光，古井旁灵泉静静涌动，守夜弟子各自退到廊外保持警惕。"),
            // Hop-3 candidate 周四 only co-occurs with 陈老 (Hop-2), NOT directly with base or Hop-1, so must remain unbridged after 2 hops
            14 to ("陈老站在谷口问道：「周四何在？」周四说道：「已在暗处布防。」周四点头，周四转身隐入雾中，陈老随后跟上。" +
                "谷外迷雾翻涌不定，林间飞鸟惊起数丈，夜风吹动青铜古铃发出清脆声响。"),
            15 to ("陈老翻开兵书对周四说道：「今夜奇袭。」周四笑道：「必不负所托。」周四起身，陈老望向远方。" +
                "远处营帐灯火稀疏，山道两侧石碑历经风雨已略显斑驳，众人静待子时号角。")
        )
        val hop2 = hop1.profile.discoverBridgedNames(hop2And3Chapters, allowAssociatedAnchors = true)
        val hop2Names = hop2.profile.associated.mapTo(HashSet()) { it.name }
        assertTrue("Expected Hop-1 苏晴 + Hop-2 陈老 in associated, got=$hop2Names", "苏晴" in hop2Names && "陈老" in hop2Names)
        assertFalse("Expected Hop-3 周四 NOT bridged within strict 2-hop boundary, got=$hop2Names", "周四" in hop2Names)
    }

    @Test
    fun n12WeightsRemainBoundedAtThreeXAndN5MatchesLegacyFormula() {
        // N <= 5 stays bit-for-bit identical: 1.0 + 0.5 * (df - 1)
        assertEquals(1.0, V8SalientNgramProfile.dfWeight(df = 1, refCount = 5), 1e-9)
        assertEquals(2.0, V8SalientNgramProfile.dfWeight(df = 3, refCount = 5), 1e-9)
        assertEquals(3.0, V8SalientNgramProfile.dfWeight(df = 5, refCount = 5), 1e-9)

        // N = 12 caps max df boost linearly at 3.0 (never 1 + 0.5 * 11 = 6.5)
        assertEquals(1.0, V8SalientNgramProfile.dfWeight(df = 1, refCount = 12), 1e-9)
        assertEquals(1.0 + 0.5 * (5 * 4.0 / 11.0), V8SalientNgramProfile.dfWeight(df = 6, refCount = 12), 1e-9)
        assertEquals(3.0, V8SalientNgramProfile.dfWeight(df = 12, refCount = 12), 1e-9)

        val ref5 = (0 until 5).map { idx ->
            "第${idx}节，青云宗长老林渊施展《九霄剑诀》，手持焚天灵剑稳固，青州城「灵脉核心」。星辰阵法${idx}运转，墨玉令牌闪烁。"
        }
        val sal5 = V8SalientNgramProfile.build(ref5)
        assertTrue(sal5.reliable)

        val ref12 = (0 until 12).map { idx ->
            "第${idx}节，青云宗长老林渊施展《九霄剑诀》，手持焚天灵剑稳固，青州城「灵脉核心」。星辰阵法${idx}运转，墨玉令牌闪烁。"
        }
        val sal12 = V8SalientNgramProfile.build(ref12)
        assertTrue(sal12.reliable)
        val fp12 = V8WorldFingerprint.build(ref12, knownCastNames = setOf("林渊"))
        assertTrue(fp12.usable)
        val qingyun = fp12.terms["青云宗"]!!
        val expectedCapWeight = qingyun.category.weight * 1.25 * 3.0 * (1.0 + 0.25 * ln(1.0 + qingyun.totalHits.toDouble()))
        assertEquals(expectedCapWeight, qingyun.weight, 1e-9)
        assertTrue(sal12.score("星辰阵法，青云灵剑，墨玉令牌。").rawCos > 0.0)
    }

    @Test
    fun midFusionLogitMonotonicallyIncreasesWhenSuffixSemanticDrops() {
        val foreignMarker = "星际机甲反应堆液氮燃料"
        val mildForeignMarker = "半熟悉边陲小城风声"
        val refs = listOf(
            "清晨雾气弥漫青云宗山脚，林渊背着木箱沿青石台阶登上外门广场，苏晴早已在碑亭前等候多时。" +
                "两位弟子取出传讯玉牌查验身份，随后穿过古松小径步入传功殿，殿内灵灯如昼照亮四周墙面古刻。" +
                "林渊运转《九霄剑诀》感受周围充沛灵脉，焚天灵剑在剑匣中发出轻颤，青州城远处的钟声顺风传来。" +
                "苏晴轻声提醒今日筑基期试炼规则繁琐，必须先稳住「灵脉核心」护阵再开启石门机关。",
            "午后烈日倾泻在演武坪上，林渊握紧焚天灵剑缓缓步入剑阵中心，苏晴站在石栏旁观察阵纹变化。" +
                "周围几名外门长老低声议论青州城近日商队异常减少的消息，猜测荒原古迹或已提前苏醒。" +
                "随着口诀念罢，《九霄剑诀》化作数道清冽剑气掠过石柱，「灵脉核心」骤然亮起淡金色光幕。" +
                "林渊收剑归鞘额角微微见汗，苏晴立刻递上冰镇灵茶与新绘制的青云宗地形简图。",
            "暮色降临时后山药田笼罩薄霜，林渊提灯检查赤血灵芝长势，苏晴则在石屋里整理前代笔记。" +
                "桌上摊开的皮纸详细标注青州城暗渠走向与历次筑基期考核要点，字里行间多次提及「灵脉核心」。" +
                "林渊推门进屋擦拭焚天灵剑上的水汽，两人对照星图推演《九霄剑诀》第三重变化直到三更鼓响。" +
                "窗外松涛阵阵吹动檐角铜铃，青云宗护山大阵光华流转不息，护佑着整座静谧山门渡过寒夜。",
            "深夜鼓楼风声渐紧，林渊与苏晴赶往镇妖塔底查看封印裂痕，沿途火把映红古老青铜门扉。" +
                "塔壁镌刻的古篆微弱闪烁，显然与青州城地下「灵脉核心」波动息息相关，不容半点松懈。" +
                "林渊深吸一口气再次催动《九霄剑诀》，焚天灵剑斩落数缕逸散黑气，苏晴紧接着抛出阵旗补全缺口。" +
                "一刻钟后震动渐渐平息，筑基期灵压重归稳固，两人并肩拾级而上返回青云宗东侧值房休整。"
        ).map { V8ChapterContext(0, "ref", "$it $it") }.mapIndexed { i, ctx -> ctx.copy(index = i, title = "第${i + 1}章") }

        val prefixOwn = (refs[0].text + " " + refs[1].text + " " + refs[2].text).take(1_150)
        val sameTextSuffix = (
            "陈老推开破庙木门望向漫天飞雪，炉火余烬早已冷却，案头只留半卷泛黄账簿。" +
                "街巷尽头传来更夫竹梆声响，陈老披上粗布棉袄沿着冰冻河岸缓缓行进。" +
                "渡口石桥积霜厚重难行，陈老弯腰拾起断桨仔细端详上面的古老刻痕。" +
                "客栈油灯昏黄摇曳，陈老坐在木凳上静听北风呼啸与檐冰坠地脆响。"
            ).repeat(4)
        val currentSameSuffix = prefixOwn + "\n" + sameTextSuffix

        val mildDetector = V8PsbmtDetector(
            config = V8PsbmtConfig(safeSuffixLowRatio = 0.0, maxFutureChapters = 0),
            semanticModel = SuffixDropSemanticModel(dropTargetMarker = "陈老", suffixAngle = 0.72)
        )
        val severeDetector = V8PsbmtDetector(
            config = V8PsbmtConfig(safeSuffixLowRatio = 0.0, maxFutureChapters = 0),
            semanticModel = SuffixDropSemanticModel(dropTargetMarker = "陈老", suffixAngle = 1.45)
        )

        val mildRes = mildDetector.detect(V8PsbmtInput(refs, V8ChapterContext(4, "第五章", currentSameSuffix)))
        val severeRes = severeDetector.detect(V8PsbmtInput(refs, V8ChapterContext(4, "第五章", currentSameSuffix)))
        val mildLogit = (mildRes.evidence["midFusionLogit"] as? Double)
        val severeLogit = (severeRes.evidence["midFusionLogit"] as? Double)
        assertNotNull("Expected midFusionLogit evaluated on mild drop: ${mildRes.evidence}", mildLogit)
        assertNotNull("Expected midFusionLogit evaluated on severe drop: ${severeRes.evidence}", severeLogit)
        assertTrue(
            "Expected severe semantic drop to raise midFusionLogit: severe=$severeLogit vs mild=$mildLogit",
            severeLogit!! > mildLogit!!
        )
        assertFalse(foreignMarker == mildForeignMarker)
    }

    @Test
    fun salientGateRejectsShortTrailingPercentAndWorldFingerprintHandlesDashedAlnumBoundaries() {
        val refs = listOf(
            "青云宗长老林渊施展《九霄剑诀》，手中只有这把，焚天灵剑。此时筑基期灵压震动，青州城与「灵脉核心」，随身RX-90信标闪烁。",
            "星辰阁内林渊再演《九霄剑诀》，挥动这柄，焚天灵剑，护住「灵脉核心」。筑基期气势震动，青州城，RX-90与，青云宗密令激活。",
            "离开，青州城后，林渊在，青云宗秘库取出「灵脉核心」与这口，焚天灵剑。他运转《九霄剑诀》稳固筑基期修为，RX-90终端随之校准。"
        )
        val salient = V8SalientNgramProfile.build(refs)
        val cast = V8BookCastProfile.build(refs)

        // Long own prefix (~2,400 chars) + 360-char disjoint foreign suffix (~13% < 18% min suffix percent) -> rejected by looseSalientGate
        val longPrefix = ("青云宗长老林渊施展《九霄剑诀》，手持焚天灵剑护住「灵脉核心」，青州城灵气浑厚。").repeat(65)
        val shortTail = ("赛博警署大楼顶层，艾伦拔出电磁脉冲枪瞄准霓虹无人机，义体过载警报响彻街区。").repeat(9)
        assertTrue(shortTail.length * 100 < (longPrefix.length + shortTail.length) * 18)
        val midRejected = V8SalientNgramProfile.scanMidChapterSplice(
            text = longPrefix + shortTail,
            salientProfile = salient,
            castProfile = cast
        )
        // Either null or not salientGate (if cast took over it would still check spatial ratio >= 22%)
        assertTrue(midRejected == null || (!midRejected.salientGate && !midRejected.spatialCastTakeover))

        // Dashed alnum boundary scan without per-term Regex: xRX-90 or RX-90b should NOT count as RX-90 own match,
        // and foreign repeated dashed alnum like MK-42 (not xMK-42) counts accurately
        val fp = V8WorldFingerprint.build(refs, knownCastNames = setOf("林渊"))
        val sameWithBoundary = fp.match("RX-90在青云宗响起，而非xRX-90或RX-90b，同时敌方反复出现MK-42与MK-42机甲。")
        assertTrue("Expected ownWorldScore > 0 for RX-90 + 青云宗", sameWithBoundary.ownWorldScore > 0.0)
        assertTrue("Expected foreignWorldAllScore > 0 for MK-42", sameWithBoundary.foreignWorldAllScore > 0.0)

        val fpMk = V8WorldFingerprint.build(
            listOf(
                "青云宗配备MK-42型号战甲，RX-90测试完成。",
                "星辰阁内MK-42型号战甲启动，RX-90校准完毕。"
            )
        )
        // xMK-42 is NOT MK-42 boundary match, so MK-42 repeated cleanly on alt wouldn't collide with xmk-42 in refs
        val fpSub = V8WorldFingerprint.build(
            listOf(
                "青云宗测试xMK-42与MK-42b型号。",
                "星辰阁记录xMK-42与MK-42b型号。"
            )
        )
        val subMatch = fpSub.match("对手连发两次MK-42，再次启动MK-42攻击。")
        assertTrue("Expected boundary-checked MK-42 treated as foreign despite xMK-42/MK-42b in refs", subMatch.foreignWorldAllScore > 0.0)
        assertTrue(fpMk.usable)
    }

    @Test
    fun pureSuspectPairWithoutBadMarkDoesNotTriggerDualClusterBadTailRefinement() {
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
        val refChapters = (0 until 5).map { idx ->
            V8ChapterInput(
                idx,
                "第${idx + 1}章 修剑",
                ("青云宗山脚林渊与苏晴并肩演练九霄剑诀，焚天灵剑照亮青州城护阵与碑亭。").repeat(12)
            )
        }
        val suspectTail = ("林渊穿过竹林步入夜色，" + "陌生长街霓虹车流穿梭，沉船港货轮鸣笛起航，孤零零的灯塔闪着冷光。").repeat(8)
        val allChapters = refChapters + listOf(
            V8ChapterInput(5, "第六章 疑点一", suspectTail),
            V8ChapterInput(6, "第七章 疑点二", suspectTail),
            V8ChapterInput(7, "第八章 正文延续", ("青云宗内林渊与苏晴检查九霄剑诀阵眼，一切安好。").repeat(12))
        )
        val result = validator.validate(
            V8SourceRunRequest(
                title = "青云剑录",
                author = "test",
                sourceKey = "src-dual-guard",
                chapters = allChapters,
                markableChapterIndexes = setOf(5, 6, 7),
                contextChapterIndexes = setOf(0, 1, 2, 3, 4)
            )
        )
        // Chapter 7 must NOT get promoted to WRONG via dual-cluster if no mark in 5..7 had isBadForTail
        val badMarks = result.marks.filter { it.state.isBadForTail }
        assertTrue("Expected no dual-cluster WRONG cascade on pure non-bad tail, got=$badMarks", badMarks.none { it.chapterIndex == 7 })
    }

    @Test
    fun duplicateAndNearDuplicateAnchorsDoNotInflateLooMedianWhilePreservingMinKeepFallback() {
        val chapterA = (
            "青云宗山门外苍松蔽日，林渊背负赤霄长剑踏上青玉古阶，掌门传人正在碑林刻录护山符阵。" +
                "灵泉瀑布轰鸣奔涌，石亭铜鼎袅袅升起檀香，林渊说道：「弟子陆续领走演武木牌与御风令。」"
            ).repeat(4)
        val chapterB = (
            "暮雨笼罩江南镜城港码头，林渊提灯走过湿滑青石长街，货栈掌柜正清点盐铁船契与茶叶箱。" +
                "寒潮拍击残破木桥发出沉闷声响，画舫灯笼随夜风轻轻晃动，林渊笑道：「今晚记清三更梆音。」"
            ).repeat(4)
        val chapterADup1 = "第2章 碑林石刻\n$chapterA"
        val chapterADup2 = "第3章 符阵古阶\n$chapterA"

        val distinctProfile = V8SalientNgramProfile.build(listOf(chapterA, chapterB))
        val dedupedProfile = V8SalientNgramProfile.build(listOf(chapterA, chapterADup1, chapterADup2, chapterB))
        assertEquals(2, dedupedProfile.referenceCount)
        assertTrue(
            "Expected deduped looMedian < 0.55 (not inflated near 1.0), got=${dedupedProfile.looMedian}",
            dedupedProfile.looMedian < 0.55
        )
        assertEquals(distinctProfile.looMedian, dedupedProfile.looMedian, 1e-9)

        // Fallback when fewer than 2 unique chapters remain
        val duplicatedOnlyProfile = V8SalientNgramProfile.build(listOf(chapterA, chapterADup1))
        assertTrue(duplicatedOnlyProfile.reliable)
        assertEquals(2, duplicatedOnlyProfile.referenceCount)

        // Direct helper behavior + minKeep fallback
        val inputs = listOf(chapterA, chapterADup1, chapterADup2, chapterB)
        assertEquals(listOf(chapterA, chapterB), V8SalientNgramProfile.deduplicateNearDuplicateTexts(inputs, minKeep = 2))
        assertEquals(inputs, V8SalientNgramProfile.deduplicateNearDuplicateTexts(inputs, minKeep = 3))

        // Validator propagates deduplication before BGE / Cast / Salient / World baselines
        val recordingModel = RecordingSemanticModel()
        val validator = V8SourceChapterValidator(
            semanticModel = recordingModel,
            config = V8PsbmtConfig(minReferenceChapters = 2, maxFutureChapters = 0)
        )
        val chapters = listOf(
            V8ChapterInput(0, "第一章 山门古阶", chapterA),
            V8ChapterInput(1, "第二章 碑林石刻", chapterADup1),
            V8ChapterInput(2, "第三章 符阵古阶", chapterADup2),
            V8ChapterInput(3, "第四章 镜城码头", chapterB),
            V8ChapterInput(4, "第五章 夜潮再起", chapterB)
        )
        validator.validate(
            V8SourceRunRequest(
                title = "青云镜城",
                author = "test",
                sourceKey = "src-dedup",
                chapters = chapters,
                markableChapterIndexes = setOf(4),
                contextChapterIndexes = setOf(0, 1, 2, 3)
            )
        )
        assertEquals(1, recordingModel.recordedReferenceBatches.size)
        assertEquals(2, recordingModel.recordedReferenceBatches.single().size)
    }

    @Test
    fun titleClassifierAndQualityGateHandleMonthlyTicketSuffixesAndNumberedExtras() {
        val gate = V8ChapterQualityGate()
        val storyBody = (
            "清晨雾气弥漫青云宗山脚，林渊背着木箱沿青石台阶登上外门广场，苏晴早已在碑亭前等候多时。" +
                "两人穿过古松小径步入传功殿，殿内灵灯如昼照亮四周墙面古刻，青州城远处的钟声顺风传来。"
            ).repeat(3)

        assertTrue(V8CatalogTitleClassifier.isStoryChapterTitle("第一百四十五章 合作的请求（求月票）"))
        val parentheticalTicket = gate.inspect(V8ChapterInput(145, "第一百四十五章 合作的请求（求月票）", storyBody))
        assertTrue("Expected story chapter usable: $parentheticalTicket", parentheticalTicket.usableForStory)

        for (nonStoryTitle in listOf(
            "第12章 求月票",
            "求月票",
            "第2283章 番外篇：聂无名10",
            "第221章 番外一 玉珠"
        )) {
            assertFalse("Expected non-story title classifier reject: $nonStoryTitle", V8CatalogTitleClassifier.isStoryChapterTitle(nonStoryTitle))
            val q = gate.inspect(V8ChapterInput(12, nonStoryTitle, storyBody))
            assertFalse("Expected quality gate unusable for '$nonStoryTitle': $q", q.usableForStory)
            assertEquals("Expected NON_STORY type for '$nonStoryTitle': $q", V8ChapterQualityType.NON_STORY, q.type)
        }
    }

    @Test
    fun bridgedAssociatedTailProtectionHandlesMildEarlySpeakerAndRejectsForeignOrSplicedTail() {
        val refs = listOf(
            "清晨雾气弥漫青云宗山脚，林渊背着木箱沿青石台阶登上外门广场，苏晴早已在碑亭前等候多时。" +
                "两位弟子取出传讯玉牌查验身份，随后穿过古松小径步入传功殿，殿内灵灯如昼照亮四周墙面古刻。" +
                "林渊运转《九霄剑诀》感受周围充沛灵脉，焚天灵剑在剑匣中发出轻颤，青州城远处的钟声顺风传来。" +
                "苏晴轻声提醒今日筑基期试炼规则繁琐，必须先稳住「灵脉核心」护阵再开启石门机关。",
            "午后烈日倾泻在演武坪上，林渊握紧焚天灵剑缓缓步入剑阵中心，苏晴站在石栏旁观察阵纹变化。" +
                "周围几名外门长老低声议论青州城近日商队异常减少的消息，猜测荒原古迹或已提前苏醒。" +
                "随着口诀念罢，《九霄剑诀》化作数道清冽剑气掠过石柱，「灵脉核心」骤然亮起淡金色光幕。" +
                "林渊收剑归鞘额角微微见汗，苏晴立刻递上冰镇灵茶与新绘制的青云宗地形简图。",
            "暮色降临时后山药田笼罩薄霜，林渊提灯检查赤血灵芝长势，苏晴则在石屋里整理前代笔记。" +
                "桌上摊开的皮纸详细标注青州城暗渠走向与历次筑基期考核要点，字里行间多次提及「灵脉核心」。" +
                "林渊推门进屋擦拭焚天灵剑上的水汽，两人对照星图推演《九霄剑诀》第三重变化直到三更鼓响。" +
                "窗外松涛阵阵吹动檐角铜铃，青云宗护山大阵光华流转不息，护佑着整座静谧山门渡过寒夜。",
            "深夜鼓楼风声渐紧，林渊与苏晴赶往镇妖塔底查看封印裂痕，沿途火把映红古老青铜门扉。" +
                "塔壁镌刻的古篆微弱闪烁，显然与青州城地下「灵脉核心」波动息息相关，不容半点松懈。" +
                "林渊深吸一口气再次催动《九霄剑诀》，焚天灵剑斩落数缕逸散黑气，苏晴紧接着抛出阵旗补全缺口。" +
                "一刻钟后震动渐渐平息，筑基期灵压重归稳固，两人并肩拾级而上返回青云宗东侧值房休整。"
        ).mapIndexed { i, text -> V8ChapterContext(i, "第${i + 1}章", "$text $text") }

        val baseCast = V8BookCastProfile.build(refs.map { it.text })
        assertTrue(baseCast.reliable)
        assertFalse("陈老 must not appear in base cast before bridging", baseCast.members.any { it.name == "陈老" })

        val bridgedCast = baseCast.discoverBridgedNames(
            listOf(
                4 to ("林渊站在山道前说道：「陈老先请。」陈老点头道：「破阵要紧。」陈老笑道：「陈老早已备齐旗幡。」").repeat(4),
                5 to ("林渊望着石壁问道：「陈老怎么看？」陈老皱眉道：「阵纹松动。」陈老说道：「陈老这就出手。」").repeat(4)
            ),
            allowAssociatedAnchors = false
        ).profile
        assertTrue(
            "Expected 陈老 bridged as ASSOCIATED: ${bridgedCast.members}",
            bridgedCast.associated.any { it.name == "陈老" }
        )

        val prefixOwn = (refs[0].text + " " + refs[1].text + " " + refs[2].text + " " + refs[3].text).take(1_650)
        val leadNeutral = (
            "破庙瓦檐下积霜渐厚，寒鸦掠过枯枝落入荒野，北风卷着枯叶拍打残破木窗。" +
                "破庙石阶苔痕泛出幽微青色，远处渡口冻水无声流淌，夜色缓缓笼罩整片荒原。"
            ).repeat(2)
        val chenEarly = (
            "陈老推开破庙木门，目光扫过斑驳壁画。" +
                "陈老守在破庙火堆旁，翻开泛黄旧账簿。" +
                "陈老俯身拾起半截断桨，端详破庙墙角刻痕。" +
                "陈老披上粗布棉袄，沿着破庙冰冻阶梯缓缓踱步。" +
                "陈老停在破庙廊柱下，仔细倾听檐外寒风呼啸。" +
                "陈老借着破庙微弱火光，重新抄录手边残缺纸页。"
            )
        val gapNeutral = (
            "破庙香炉早已被风吹翻，断壁残垣之间回荡着沉闷风啸，冷雾顺着石缝弥漫空院。" +
                "破庙院外枯草在霜夜伏倒，檐冰碎裂坠地发出清脆回响，孤灯火苗摇曳不定，四周荒原寂静无声。" +
                "破庙后窗半掩着，冰冷夜风卷着碎雪穿过石隙，落在地砖积灰之上。"
            ).repeat(4)
        val hanMild = "，韩立说道：「夜色深沉，先避风雪。」" +
            "，韩立点头：「火堆尚暖，足以御寒。」" +
            "，韩立笑道：「且听破庙外风声渐歇。」"
        val hanHeavy = hanMild +
            "，韩立问道：「渡口船夫何时才回？」" +
            "，韩立叹道：「寒霜蔽路，实在难行。」" +
            "，韩立摇头：「今夜恐怕只能留宿破庙。」" +
            "，韩立皱眉：「干粮已尽，须另寻出处。」"
        val tailOwnChen = (
            "破庙深处钟声余韵沉沉散去，陈老默默整理桌案上的几卷旧谱与粗麻行囊，" +
                "仔细查看火塘余烬确认火星不会随夜风溅起引燃枯草。破庙角落寒意透骨，" +
                "陈老搓了搓冻僵手指重又添了几根干柴，静待黎明前最后一刻霜雾散尽。" +
                "远方灰白微光透入破庙窗棂之时，陈老吹熄残灯起身背起行囊推门而出，" +
                "陈老踩着咔嚓作响的霜层缓步踏上通往渡口的幽静土路，背影渐渐融入薄雾。"
            )
        val tailSpliceForeign = (
            "破庙之外夜雨突至，周明踩着泥泞石板冲进破庙廊下抖落蓑衣雨水，周明目光冷峻地打量火堆余烬。" +
                "周明从怀中摸出一枚刻着陌生徒徽的铁牌置于破庙供桌之上，低声吩咐随行暗哨封锁前院。" +
                "周明说道：「此地不宜久留。」周明笑道：「线索已然入手。」周明点头：「立刻撤往渡口。」周明起身：「随我来。」"
            ).repeat(2)

        val detector = V8PsbmtDetector(
            config = V8PsbmtConfig(safeSuffixLowRatio = 0.0, maxFutureChapters = 0),
            semanticModel = SuffixDropSemanticModel(dropTargetMarker = "破庙", suffixAngle = 1.45)
        )

        fun tailSlice40(remainder: String): String {
            val tailLen = maxOf(400, (remainder.length * 40) / 100).coerceAtMost(remainder.length)
            return remainder.takeLast(tailLen)
        }

        // 1. Rescue: bridged ASSOCIATED ChenLao strong in suffix (>= 2.0) & tail40 (>= 1.24),
        // minor un-bridged HanLi in earlier suffix (0 < foreignLeadScore < 4.5), clean tail40 (0.0)
        val suffixRescue = leadNeutral + chenEarly + hanMild + gapNeutral + tailOwnChen
        val sufMatchRescue = bridgedCast.match(suffixRescue)
        val tailMatchRescue = bridgedCast.match(tailSlice40(suffixRescue))
        assertTrue("Expected sufCast.ownScore >= 2.0, got ${sufMatchRescue.ownScore}", sufMatchRescue.ownScore >= 2.0)
        assertTrue("Expected tailCast.ownScore >= 1.24, got ${tailMatchRescue.ownScore}", tailMatchRescue.ownScore >= 1.24)
        assertTrue(
            "Expected 0 < sufCast.foreignLeadScore < 4.5, got ${sufMatchRescue.foreignLeadScore}",
            sufMatchRescue.foreignLeadScore > 0.0 && sufMatchRescue.foreignLeadScore < 4.5
        )
        assertEquals(0.0, tailMatchRescue.foreignLeadScore, 1e-9)

        val resRescue = detector.detect(
            V8PsbmtInput(
                previousChapters = refs,
                current = V8ChapterContext(6, "第六章", prefixOwn + "\n" + suffixRescue),
                castProfileOverride = bridgedCast
            )
        )
        assertEquals(V8PsbmtStatus.NORMAL, resRescue.status)
        assertEquals(V8PsbmtType.NONE, resRescue.type)

        // Control: identical text with baseCast (陈老 un-bridged) -> NOT protected, triggers mid-splice WRONG_CONFIRMED
        val resUnbridgedControl = detector.detect(
            V8PsbmtInput(
                previousChapters = refs,
                current = V8ChapterContext(6, "第六章", prefixOwn + "\n" + suffixRescue),
                castProfileOverride = baseCast
            )
        )
        assertEquals(false, resUnbridgedControl.evidence["midTailProtected"])
        assertEquals(V8PsbmtStatus.WRONG_CONFIRMED, resUnbridgedControl.status)

        // 2a. Non-rescue: foreign lead in final 40% tail (tailCast.foreignLeadScore > 0.0)
        val suffixTailForeign = leadNeutral + chenEarly + gapNeutral + tailOwnChen + hanMild
        val tailMatchTailForeign = bridgedCast.match(tailSlice40(suffixTailForeign))
        assertTrue("Expected tailCast.foreignLeadScore > 0.0", tailMatchTailForeign.foreignLeadScore > 0.0)
        val resTailForeign = detector.detect(
            V8PsbmtInput(
                previousChapters = refs,
                current = V8ChapterContext(7, "第七章", prefixOwn + "\n" + suffixTailForeign),
                castProfileOverride = bridgedCast
            )
        )
        assertEquals(false, resTailForeign.evidence["midTailProtected"])
        assertNull(resTailForeign.evidence["midTailProtectReason"])
        assertEquals(V8PsbmtStatus.WRONG_CONFIRMED, resTailForeign.status)

        // 2b. Non-rescue: heavy un-bridged speaker in suffix (sufCast.foreignLeadScore >= 4.5)
        val suffixHeavyForeign = leadNeutral + chenEarly + hanHeavy + gapNeutral + tailOwnChen
        val sufMatchHeavy = bridgedCast.match(suffixHeavyForeign)
        val tailMatchHeavy = bridgedCast.match(tailSlice40(suffixHeavyForeign))
        assertTrue("Expected sufCast.foreignLeadScore >= 4.5, got ${sufMatchHeavy.foreignLeadScore}", sufMatchHeavy.foreignLeadScore >= 4.5)
        assertEquals(0.0, tailMatchHeavy.foreignLeadScore, 1e-9)
        val resHeavyForeign = detector.detect(
            V8PsbmtInput(
                previousChapters = refs,
                current = V8ChapterContext(8, "第八章", prefixOwn + "\n" + suffixHeavyForeign),
                castProfileOverride = bridgedCast
            )
        )
        assertEquals(false, resHeavyForeign.evidence["midTailProtected"])
        assertNull(resHeavyForeign.evidence["midTailProtectReason"])
        assertEquals(V8PsbmtStatus.WRONG_CONFIRMED, resHeavyForeign.status)

        // 2c. Non-rescue: spliced foreign final 40% tail (tailCast.associatedHits == 0)
        val suffixSplicedTail = leadNeutral + chenEarly + hanMild + gapNeutral + tailSpliceForeign
        val sufMatchSpliced = bridgedCast.match(suffixSplicedTail)
        val tailMatchSpliced = bridgedCast.match(tailSlice40(suffixSplicedTail))
        assertEquals(0, tailMatchSpliced.associatedHits)
        assertTrue("Expected suffix still matches 陈老 overall", sufMatchSpliced.associatedHits >= 1)
        val resSplicedTail = detector.detect(
            V8PsbmtInput(
                previousChapters = refs,
                current = V8ChapterContext(9, "第九章", prefixOwn + "\n" + suffixSplicedTail),
                castProfileOverride = bridgedCast
            )
        )
        assertEquals(false, resSplicedTail.evidence["midTailProtected"])
        assertNull(resSplicedTail.evidence["midTailProtectReason"])
        assertEquals(V8PsbmtStatus.WRONG_CONFIRMED, resSplicedTail.status)
    }

    @Test
    fun corruptedFutureTailDisqualifiesMutualFutureRescueWhileCleanAndSamePersonRetainTrust() {
        val sharedProse = "晨雾悄然散去，青砖古巷静谧如初，微风吹动檐角铜铃发出清脆声响，四下寂静只余风声飘荡，残霜映照石壁微光渐散。"
        val wrongSharedBody = "铁骑沿着荒漠干河床缓慢行进，朔风卷起砂砾敲打残破盾牌，远处沙脊线在暮色里绵延起伏，篝火余烬随夜风轻颤。"
        val refs3rd = listOf(
            "清晨雾气弥漫青云宗山脚，林渊背着木箱沿青石台阶登上外门广场，苏晴早已在碑亭前等候多时。" +
                "两位弟子取出传讯玉牌查验身份，他随后穿过古松小径步入传功殿，殿内灵灯如昼照亮四周墙面古刻。" +
                "林渊运转《九霄剑诀》感受周围充沛灵脉，焚天灵剑在剑匣中发出轻颤，青州城远处的钟声顺风传来。" +
                "她轻声提醒今日筑基期试炼规则繁琐，他必须先稳住「灵脉核心」护阵再开启石门机关，切忌贸然深入寒潭。" +
                "两人站在廊檐下清点阵旗数量，他又核对各处执事名录与灵石配额，直至旭日东升他方才缓步踏入石殿。",
            "午后烈日倾泻在演武坪上，林渊握紧焚天灵剑缓缓步入剑阵中心，苏晴站在石栏旁观察阵纹变化。" +
                "周围几名外门长老低声议论青州城近日商队异常减少的消息，他猜测荒原古迹或已提前苏醒。" +
                "随着口诀念罢，《九霄剑诀》化作数道清冽剑气掠过石柱，「灵脉核心」骤然亮起淡金色光幕。" +
                "他收剑归鞘额角微微见汗，她立刻递上冰镇灵茶与新绘制的青云宗地形简图以备夜巡之用。" +
                "傍晚钟鼓齐鸣之时，内门师兄送来新一批药材清单与轮值玉简，叮嘱他与她夜半按时前往北坡查验阵基。",
            "暮色降临时后山药田笼罩薄霜，林渊提灯检查赤血灵芝长势，她则在石屋里整理前代笔记。" +
                "桌上摊开的皮纸详细标注青州城暗渠走向与历次筑基期考核要点，他与她多次对照星图标记「灵脉核心」隐患。" +
                "林渊推门进屋擦拭焚天灵剑上的水汽，两人推演《九霄剑诀》第三重变化直到三更鼓响。" +
                "窗外松涛阵阵吹动檐角铜铃，青云宗护山大阵光华流转不息，护佑着整座静谧山门渡过寒夜。" +
                "翌晨雾散之后，他携巡山弟子送回南门回执，她确认沿途禁制一切安好且无外敌窥伺。",
            "深夜鼓楼风声渐紧，林渊与苏晴赶往镇妖塔底查看封印裂痕，火把映红古老青铜门扉。" +
                "他凝视塔壁微弱闪烁的古篆，显然此物与青州城地下「灵脉核心」波动息息相关不容半点松懈。" +
                "林渊深吸一口气再次催动《九霄剑诀》，焚天灵剑斩落数缕逸散黑气，她紧接着抛出阵旗补全缺口。" +
                "一刻钟后震动渐渐平息，筑基期灵压重归稳固，他与她并肩拾级而上返回青云宗东侧值房休整。" +
                "清晨交接班时，他随值守执事仔细登记当夜灵纹损耗数据，她将玉碟妥善封存进青石密匣之内。"
        ).mapIndexed { idx, prose ->
            V8ChapterContext(idx, "第${idx + 1}章", "$prose $sharedProse $prose $sharedProse")
        }

        val currentMarker = "寒漠铁骑"
        val futureMarker = "未来测试章"
        val detector = V8PsbmtDetector(
            config = V8PsbmtConfig(safeSuffixLowRatio = 0.0, maxFutureChapters = 1),
            semanticModel = MutualRescueControlSemanticModel(currentMarker = currentMarker, futureMarker = futureMarker)
        )

        val wrongCurrentText = (
            "$currentMarker，$wrongSharedBody" +
                "他在沙丘背风处勒住战马，手中长枪指向远处残破土垛，战旗在朔风里猎猎作响，斥候策马回营禀报粮道动静。"
            ).let { body -> List(4) { body }.joinToString(" ") }
        val wrongCurrent = V8ChapterContext(4, "第五章 沙场变局", wrongCurrentText)

        fun paddedFuture(chunk: String): String =
            "$futureMarker，$currentMarker，$sharedProse$wrongSharedBody$chunk"
                .let { seg -> "$seg $seg" }

        // 1. Future tail with ZERO own cast + ZERO own world + strong foreign lead (秦风 >= 3.5) -> NOT future.trusted, NO futureRescue
        val foreignLeadFuture = paddedFuture(
            "秦风挥手示意骑兵停下，秦风说道：「前方风沙太急。」" +
                "秦风点头：「先扎营避风。」秦风笑道：「粮草尚足。」" +
                "秦风问道：「斥候可曾归队？」秦风皱眉：「再探一次。」" +
                "他整理铁甲巡视营盘，他命士卒点起篝火并亲手校准长弓弦索，他嘱咐副将守夜勿失。"
        )
        val foreignCastMatch = V8BookCastProfile.build(refs3rd.map { it.text }).match(foreignLeadFuture)
        assertEquals(0.0, foreignCastMatch.ownScore, 1e-9)
        assertTrue("Expected foreignLeadScore >= 3.5, got ${foreignCastMatch.foreignLeadScore}", foreignCastMatch.foreignLeadScore >= 3.5)

        val resForeignFuture = detector.detect(
            V8PsbmtInput(
                previousChapters = refs3rd,
                current = wrongCurrent,
                nextChapters = listOf(V8ChapterContext(5, "第六章 异界营盘", foreignLeadFuture))
            )
        )
        assertEquals(false, resForeignFuture.evidence["wholeFutureRescue"])
        assertEquals(V8PsbmtStatus.WRONG_CONFIRMED, resForeignFuture.status)

        // 2. Future tail on 3rd-person book switching to ZERO own cast + ZERO own world + 1st-person narrative -> NOT future.trusted
        val firstPersonFuture = paddedFuture(
            "我在寒漠独自前行，我踩碎冻土，我握紧长枪，我听见朔风呼啸，我抬头辨认星位，" +
                "我沿着沙脊寻找水源，我拂去甲胄霜雪，我在篝火旁静坐，我将干粮分作两半，我起身巡视营地并终究迈步。"
        )
        val builtCast = V8BookCastProfile.build(refs3rd.map { it.text })
        val fpCastMatch = builtCast.match(firstPersonFuture)
        val fpWorldMatch = V8WorldFingerprint.build(refs3rd.map { it.text }, builtCast.members.mapTo(HashSet()) { it.name })
            .match(firstPersonFuture)
        val refNar = V8NarrationStyle.combine(refs3rd.map { it.text })
        val futNar = V8NarrationStyle.analyze(firstPersonFuture)
        assertTrue("Expected cast reliable & ratio >= 0.70: ${builtCast.reliable} ${builtCast.referenceHitRatio}", builtCast.reliable && builtCast.referenceHitRatio >= 0.70)
        assertEquals("Unexpected own cast match: ${fpCastMatch.matchedNames}", 0.0, fpCastMatch.ownScore, 1e-9)
        assertTrue("Unexpected own world match: $fpWorldMatch", fpWorldMatch.ownWorldScore < 2.0)
        assertTrue("Expected ref 3rdP reliable < 0.10: $refNar", refNar.reliable && refNar.firstPersonRatio < 0.10)
        assertTrue("Expected fut 1stP reliable >= 0.35: $futNar", futNar.reliable && futNar.firstPersonRatio >= 0.35)
        val resFirstPersonFuture = detector.detect(
            V8PsbmtInput(
                previousChapters = refs3rd,
                current = wrongCurrent,
                nextChapters = listOf(V8ChapterContext(5, "第六章 独行荒漠", firstPersonFuture))
            )
        )
        assertEquals(false, resFirstPersonFuture.evidence["wholeFutureRescue"])
        assertEquals(V8PsbmtStatus.WRONG_CONFIRMED, resFirstPersonFuture.status)

        // 3a. Clean negative control: future chapter containing own cast (林渊 ownScore > 0.0) retains future.trusted == true and rescues
        val ownCastFuture = paddedFuture(
            "林渊独自策马掠过风口并回营整军。" +
                "我在寒漠独自前行，我踩碎冻土，我握紧长枪，我听见朔风呼啸，我抬头辨认星位，" +
                "我沿着沙脊寻找水源，我拂去甲胄霜雪，我在篝火旁静坐，我将干粮分作两半，我起身巡视营地。"
        )
        val resOwnCastFuture = detector.detect(
            V8PsbmtInput(
                previousChapters = refs3rd,
                current = wrongCurrent,
                nextChapters = listOf(V8ChapterContext(5, "第六章 归队汇合", ownCastFuture))
            )
        )
        assertEquals(true, resOwnCastFuture.evidence["wholeFutureRescue"])
        assertEquals(V8PsbmtStatus.NORMAL, resOwnCastFuture.status)

        // 3b-i. Clean negative control: same-person castless future with NO strong foreign lead retains future.trusted == true and rescues
        val samePersonCastlessFuture = paddedFuture(
            "他在寒漠独自前行，他踩碎冻土，他握紧长枪，他听见朔风呼啸，他抬头辨认星位，他沿着沙脊寻找水源，" +
                "她拂去披风霜雪，她在篝火旁静坐，她将干粮分作两半，他听着战马低嘶，他起身巡视营地并终究迈步。"
        )
        val resSamePersonCastless = detector.detect(
            V8PsbmtInput(
                previousChapters = refs3rd,
                current = wrongCurrent,
                nextChapters = listOf(V8ChapterContext(5, "第六章 荒漠同途", samePersonCastlessFuture))
            )
        )
        assertEquals(true, resSamePersonCastless.evidence["wholeFutureRescue"])
        assertEquals(V8PsbmtStatus.NORMAL, resSamePersonCastless.status)

        // 3b-ii (c). Genuine zero-cast future with >= 2 distinct own-world terms (青云宗 + 九霄剑诀, ownWorldHits >= 2) retains trust/rescue
        val ownWorldFuture = paddedFuture(
            "青云宗传令以《九霄剑诀》探阵，我在寒漠踩碎冻土，我握长枪辨星位，我听朔风并起身前行。"
        )
        val builtWorld3rd = V8WorldFingerprint.build(refs3rd.map { it.text }, builtCast.members.mapTo(HashSet()) { it.name })
        val ownWorldMatch = builtWorld3rd.match(ownWorldFuture)
        assertTrue("Expected ownWorldHits >= 2 && ownWorldScore >= 2.0, got $ownWorldMatch", ownWorldMatch.ownWorldHits >= 2 && ownWorldMatch.ownWorldScore >= 2.0)
        val resOwnWorld = detector.detect(
            V8PsbmtInput(
                previousChapters = refs3rd,
                current = wrongCurrent,
                nextChapters = listOf(V8ChapterContext(5, "第六章 宗门秘令", ownWorldFuture))
            )
        )
        assertEquals("evidence=${resOwnWorld.evidence}", true, resOwnWorld.evidence["wholeFutureRescue"])
        assertEquals("evidence=${resOwnWorld.evidence}", V8PsbmtStatus.NORMAL, resOwnWorld.status)

        // (b) 3rd-person -> 1st-person corrupted future WITH single shared 1-term footer watermark (卷末记号: ownWorldHits == 1, ownWorldScore >= 2.0) -> STILL disqualified
        val refsWatermark = refs3rd.mapIndexed { idx, ctx ->
            ctx.copy(text = "${ctx.text} （第${idx + 1}章卷末记号：甲乙丙丁） （第${idx + 1}章卷末记号：戊己庚辛）")
        }
        val wmCast = V8BookCastProfile.build(refsWatermark.map { it.text })
        val wmWorld = V8WorldFingerprint.build(refsWatermark.map { it.text }, wmCast.members.mapTo(HashSet()) { it.name })
        val firstPersonWatermarkFuture = paddedFuture(
            "我在寒漠独自前行，我踩碎冻土，我握紧长枪，我听见朔风呼啸，我抬头辨认星位，" +
                "我沿着沙脊寻找水源，我拂去甲胄霜雪，我在篝火旁静坐，我将干粮分作两半，我起身巡视营地并终究迈步。" +
                "（第6章卷末记号：甲乙丙丁）（第6章卷末记号：戊己庚辛）（第6章卷末记号：壬癸子丑）"
        )
        val wmFutureCast = wmCast.match(firstPersonWatermarkFuture)
        val wmFutureWorld = wmWorld.match(firstPersonWatermarkFuture)
        assertEquals("Expected zero own cast on watermarked corrupted future: ${wmFutureCast.matchedNames}", 0.0, wmFutureCast.ownScore, 1e-9)
        assertEquals("Expected single-term footer watermark only (ownWorldHits == 1), got $wmFutureWorld", 1, wmFutureWorld.ownWorldHits)
        assertTrue("Expected single-term watermark ownWorldScore >= 2.0, got $wmFutureWorld", wmFutureWorld.ownWorldScore >= 2.0)
        val resWatermark = detector.detect(
            V8PsbmtInput(
                previousChapters = refsWatermark,
                current = wrongCurrent,
                nextChapters = listOf(V8ChapterContext(5, "第六章 水印错章", firstPersonWatermarkFuture))
            )
        )
        assertEquals(false, resWatermark.evidence["wholeFutureRescue"])
        assertEquals(V8PsbmtStatus.WRONG_CONFIRMED, resWatermark.status)

        // (f) Clean non-world deep-tail unique suffix produces zero world terms
        assertTrue(V8WorldFingerprint.extractWorldTerms("（1000·申辛申寅辰丙子卯）").isEmpty())
    }

    @Test
    fun firstPersonBookFutureEvaluationAllowsNewCompanionButDisqualifiesPersonFlipOrCorruptedForeignWorld() {
        val sharedProse = "晨雾悄然散去，青砖古巷静谧如初，微风吹动檐角铜铃发出清脆声响，四下寂静只余风声飘荡，残霜映照石壁微光渐散。"
        val wrongSharedBody = "铁骑沿着荒漠干河床缓慢行进，朔风卷起砂砾敲打残破盾牌，远处沙脊线在暮色里绵延起伏，篝火余烬随夜风轻颤。"
        val refs1st = listOf(
            "清晨雾气弥漫青云宗山脚，我背着木箱沿青石台阶登上外门广场，苏晴早已在碑亭前等候多时。" +
                "苏晴取出传讯玉牌查验身份，我随后穿过古松小径步入传功殿，殿内灵灯如昼照亮四周墙面古刻。" +
                "我运转《九霄剑诀》感受周围充沛灵脉，焚天灵剑在剑匣中发出轻颤，青州城远处的钟声顺风传来。" +
                "苏晴轻声提醒今日筑基期试炼规则繁琐，我必须先稳住「灵脉核心」护阵再开启石门机关，切忌贸然深入寒潭。" +
                "我站在廊檐下清点阵旗数量，我又核对各处执事名录与灵石配额，直至旭日东升我方才缓步踏入石殿。",
            "午后烈日倾泻在演武坪上，我握紧焚天灵剑缓缓步入剑阵中心，苏晴站在石栏旁观察阵纹变化。" +
                "几位外门长老低声议论青州城近日商队异常减少的消息，我猜测荒原古迹或已提前苏醒。" +
                "随着我念罢口诀，《九霄剑诀》化作数道清冽剑气掠过石柱，「灵脉核心」骤然亮起淡金色光幕。" +
                "我收剑归鞘额角微微见汗，苏晴立刻递上冰镇灵茶与我新绘制的青云宗地形简图以备夜巡之用。" +
                "傍晚钟鼓齐鸣之时，内门师兄送来新一批药材清单与轮值玉简，叮嘱我与苏晴夜半按时前往北坡查验阵基。",
            "暮色降临时后山药田笼罩薄霜，我提灯检查赤血灵芝长势，苏晴则在石屋里整理前代笔记。" +
                "桌上摊开的皮纸详细标注青州城暗渠走向与历次筑基期考核要点，我与苏晴多次对照星图标记「灵脉核心」隐患。" +
                "我推门进屋擦拭焚天灵剑上的水汽，我与苏晴推演《九霄剑诀》第三重变化直到三更鼓响。" +
                "窗外松涛阵阵吹动檐角铜铃，青云宗护山大阵光华流转不息，我守在阵旁直到寒夜渐退。" +
                "翌晨雾散之后，我携巡山弟子送回南门回执，苏晴确认沿途禁制一切安好且无外敌窥伺。",
            "深夜鼓楼风声渐紧，我与苏晴赶往镇妖塔底查看封印裂痕，火把映红古老青铜门扉。" +
                "我凝视塔壁微弱闪烁的古篆，我深知此物与青州城地下「灵脉核心」波动息息相关不容半点松懈。" +
                "我深吸一口气再次催动《九霄剑诀》，焚天灵剑斩落数缕逸散黑气，苏晴紧接着抛出阵旗补全缺口。" +
                "一刻钟后震动渐渐平息，筑基期灵压重归稳固，我与苏晴并肩拾级而上返回青云宗东侧值房休整。" +
                "清晨交接班时，我随值守执事仔细登记当夜灵纹损耗数据，苏晴将玉碟妥善封存进青石密匣之内。"
        ).mapIndexed { idx, prose ->
            V8ChapterContext(idx, "第${idx + 1}章", "$prose $sharedProse $prose $sharedProse")
        }

        val currentMarker = "寒漠铁骑"
        val futureMarker = "未来测试章"
        val detector = V8PsbmtDetector(
            config = V8PsbmtConfig(safeSuffixLowRatio = 0.0, maxFutureChapters = 1),
            semanticModel = MutualRescueControlSemanticModel(currentMarker = currentMarker, futureMarker = futureMarker)
        )
        val cast1st = V8BookCastProfile.build(refs1st.map { it.text })
        val world1st = V8WorldFingerprint.build(refs1st.map { it.text }, cast1st.members.mapTo(HashSet()) { it.name })
        val nar1st = V8NarrationStyle.combine(refs1st.map { it.text })
        assertTrue("Expected 1stP cast reliable & hitRatio >= 0.70: ${cast1st.reliable} ${cast1st.referenceHitRatio}", cast1st.reliable && cast1st.referenceHitRatio >= 0.70)
        assertTrue("Expected 1stP refs >= 0.65: $nar1st", nar1st.reliable && nar1st.firstPersonRatio >= 0.65)

        val wrongCurrent1stText = (
            "$currentMarker，$wrongSharedBody" +
                "我在沙丘背风处勒住战马，我手中长枪指向远处残破土垛，战旗在朔风里猎猎作响，我望着斥候策马回营禀报粮道动静。"
            ).let { body -> List(4) { body }.joinToString(" ") }
        val wrongCurrent1st = V8ChapterContext(4, "第五章 沙场变局", wrongCurrent1stText)

        fun padded1stFuture(chunk: String): String =
            "$futureMarker，$currentMarker，$sharedProse$wrongSharedBody$chunk"
                .let { seg -> "$seg $seg" }

        // (d) 1st-person book + same-person 1st-person future mentioning new arc companion (foreignLead 4.0..5.5, foreignWorldAll == 0.0) -> retains trust/rescue
        val companionFuture = padded1stFuture(
            "，秦风说道：「风急。」，秦风点头：「避风。」，秦风笑道：「粮足。」我踩冻土，我握长枪，我辨星位，我拂霜雪，我守篝火，我独自前行。"
        )
        val compCast = cast1st.match(companionFuture)
        val compWorld = world1st.match(companionFuture)
        assertEquals(0.0, compCast.ownScore, 1e-9)
        assertTrue(
            "Expected foreignLeadScore in [4.0, 5.5], got ${compCast.foreignLeadScore}",
            compCast.foreignLeadScore >= 4.0 && compCast.foreignLeadScore < 5.5
        )
        assertEquals("Expected foreignWorldAllScore == 0.0, got $compWorld", 0.0, compWorld.foreignWorldAllScore, 1e-9)
        val resCompanion = detector.detect(
            V8PsbmtInput(
                previousChapters = refs1st,
                current = wrongCurrent1st,
                nextChapters = listOf(V8ChapterContext(5, "第六章 新遇同行", companionFuture))
            )
        )
        assertEquals("evidence=${resCompanion.evidence}", true, resCompanion.evidence["wholeFutureRescue"])
        assertEquals("evidence=${resCompanion.evidence}", V8PsbmtStatus.NORMAL, resCompanion.status)

        // (e1) 1st-person book flipping to 3rd-person future (ref >= 0.65 -> future <= 0.10) -> disqualified
        val thirdPersonFlipFuture = padded1stFuture(
            "他在寒漠独自前行，他踩碎冻土，他握紧长枪，他听见朔风呼啸，他抬头辨认星位，他沿着沙脊寻找水源，" +
                "她拂去披风霜雪，她在篝火旁静坐，她将干粮分作两半，他听着战马低嘶，他起身巡视营地并终究迈步。"
        )
        val flipNar = V8NarrationStyle.analyze(thirdPersonFlipFuture)
        assertTrue("Expected 3rdP flip future <= 0.10: $flipNar", flipNar.reliable && flipNar.firstPersonRatio <= 0.10)
        val res1stTo3rd = detector.detect(
            V8PsbmtInput(
                previousChapters = refs1st,
                current = wrongCurrent1st,
                nextChapters = listOf(V8ChapterContext(5, "第六章 错源三称", thirdPersonFlipFuture))
            )
        )
        assertEquals(false, res1stTo3rd.evidence["wholeFutureRescue"])
        assertEquals(V8PsbmtStatus.WRONG_CONFIRMED, res1stTo3rd.status)

        // (e2) 1st-person book with 1st-person future containing strong foreignLead (>= 5.5) AND foreignWorldAllScore >= 3.0 -> disqualified
        val heavyForeignWorldFuture = padded1stFuture(
            "我在星际舰队甲板巡逻，我在铁血帝国边界警戒，" +
                "我在星际舰队休整，我听见铁血帝国警报鸣响，" +
                "，秦风说道：「星际舰队已就位。」" +
                "，秦风笑道：「铁血帝国舰群出发。」" +
                "，秦风点头：「启动跃迁。」" +
                "，秦风问道：「燃料充足否？」" +
                "我握紧手中步枪，我走过合金走廊，我抬头注视星图，我等待指令下达并保持戒备。"
        )
        val heavyCast = cast1st.match(heavyForeignWorldFuture)
        val heavyWorld = world1st.match(heavyForeignWorldFuture)
        assertEquals(0.0, heavyCast.ownScore, 1e-9)
        assertTrue("Expected foreignLeadScore >= 5.5, got ${heavyCast.foreignLeadScore}", heavyCast.foreignLeadScore >= 5.5)
        assertTrue("Expected foreignWorldAllScore >= 3.0, got $heavyWorld", heavyWorld.foreignWorldAllScore >= 3.0)
        val resHeavyForeign1st = detector.detect(
            V8PsbmtInput(
                previousChapters = refs1st,
                current = wrongCurrent1st,
                nextChapters = listOf(V8ChapterContext(5, "第六章 异世星舰", heavyForeignWorldFuture))
            )
        )
        assertEquals(false, resHeavyForeign1st.evidence["wholeFutureRescue"])
        assertEquals(V8PsbmtStatus.WRONG_CONFIRMED, resHeavyForeign1st.status)
    }

    @Test
    fun mixedFirstPersonFramedRefAllowsFirstPersonCompanionFutureButRejectsThirdPersonOrPureThirdPersonFlip() {
        val sharedProse = "晨雾悄然散去，青砖古巷静谧如初，微风吹动檐角铜铃发出清脆声响，四下寂静只余风声飘荡，残霜映照石壁微光渐散。"
        val wrongSharedBody = "铁骑沿着荒漠干河床缓慢行进，朔风卷起砂砾敲打残破盾牌，远处沙脊线在暮色里绵延起伏，篝火余烬随夜风轻颤。"

        // Each ref has 4x '我' and 16x '他'/'她' -> firstPersonRatio = 0.20 (in [0.15, 0.35)), reliable total >= 20
        val pronounMixChunk = "他查看石阶，她递上玉简，他点头称善，她转身望向廊外，他轻声吩咐，她握住剑柄，" +
            "他又探看禁制，她微笑应下，他抬眼观测风势，她静立一旁，他细查暗纹，她收拢披风，" +
            "他缓步前行，她随行护法，他再察炉鼎，她记下时辰，我也随之巡视，我细辨灵纹，我记下要点，我悄然退后。"
        val refsMixed = listOf(
            "清晨雾气弥漫青云宗山脚，林渊背着木箱沿青石台阶登上外门广场，苏晴早已在碑亭前等候多时。" +
                "林渊运转《九霄剑诀》感受灵脉，焚天灵剑在剑匣中轻颤，青州城钟声顺风传来，筑基期护阵与「灵脉核心」微光闪烁。",
            "午后烈日倾泻演武坪上，林渊握紧焚天灵剑步入剑阵中心，苏晴站在石栏旁观察阵纹变化。" +
                "《九霄剑诀》化作清冽剑气掠过青州城商道图卷，「灵脉核心」亮起淡金光幕，青云宗执事送来轮值玉简。",
            "暮色降临后山药田笼罩薄霜，林渊提灯检查赤血灵芝，苏晴整理青州城暗渠笔记并标记「灵脉核心」隐患。" +
                "两人推演《九霄剑诀》第三重变化，青云宗护山大阵光华流转，南门巡山回执确认禁制完好。",
            "深夜鼓楼风声渐紧，林渊与苏晴赶往镇妖塔底查看封印裂痕，火把映红青铜门扉与「灵脉核心」古篆。" +
                "林渊以《九霄剑诀》与焚天灵剑斩落黑气，苏晴抛出阵旗补全青云宗缺口并登记当夜灵纹损耗。"
        ).mapIndexed { idx, prose ->
            V8ChapterContext(idx, "第${idx + 1}章", "$prose $pronounMixChunk $sharedProse $prose $pronounMixChunk")
        }

        val currentMarker = "寒漠铁骑"
        val futureMarker = "未来测试章"
        val detector = V8PsbmtDetector(
            config = V8PsbmtConfig(safeSuffixLowRatio = 0.0, maxFutureChapters = 1),
            semanticModel = MutualRescueControlSemanticModel(currentMarker = currentMarker, futureMarker = futureMarker)
        )
        val castMixed = V8BookCastProfile.build(refsMixed.map { it.text })
        val worldMixed = V8WorldFingerprint.build(refsMixed.map { it.text }, castMixed.members.mapTo(HashSet()) { it.name })
        val narMixed = V8NarrationStyle.combine(refsMixed.map { it.text })
        assertTrue("Expected reliable mixed cast: ${castMixed.reliable} ${castMixed.referenceHitRatio}", castMixed.reliable && castMixed.referenceHitRatio >= 0.70)
        assertTrue(
            "Expected refNar in [0.15, 0.35), got $narMixed",
            narMixed.reliable && narMixed.firstPersonRatio >= 0.15 && narMixed.firstPersonRatio < 0.35
        )

        val wrongCurrentMixed = V8ChapterContext(
            4,
            "第五章 沙场变局",
            "$currentMarker，$wrongSharedBody"
                .let { body -> "$body 我在沙丘背风处勒马前行，我听见风沙呼啸并握紧长枪，我凝视战旗并留意斥候动静。" }
                .let { chunk -> List(4) { chunk }.joinToString(" ") }
        )
        fun paddedFuture(chunk: String): String =
            "$futureMarker，$currentMarker，$sharedProse$wrongSharedBody$chunk"
                .let { seg -> "$seg $seg" }

        // Edge 1: refNar in [0.15, 0.35) + 1stP future (>= 0.35, below personFlip delta < 0.65) + arc companion (foreignLead 4.0..5.2 < 5.5, foreignWorld < 3.0) -> retains rescue
        val mixedComp1stFuture = paddedFuture(
            "，秦风说道：「风急。」，秦风点头：「避风。」，秦风笑道：「粮足。」" +
                "我踩冻土，我握长枪，我辨星位，我拂霜雪，我守篝火，他紧随其后，她查看行囊。"
        )
        val compNar = V8NarrationStyle.analyze(mixedComp1stFuture)
        val compCast = castMixed.match(mixedComp1stFuture)
        val compWorld = worldMixed.match(mixedComp1stFuture)
        assertTrue("Expected 1stP future >= 0.35 without flip, got $compNar", compNar.reliable && compNar.firstPersonRatio >= 0.35 && !V8NarrationStyle.isPersonFlip(narMixed, compNar))
        assertEquals(0.0, compCast.ownScore, 1e-9)
        assertTrue("Expected foreignLead in [4.0, 5.2], got ${compCast.foreignLeadScore}", compCast.foreignLeadScore >= 4.0 && compCast.foreignLeadScore <= 5.2)
        assertTrue("Expected foreignWorldAllScore < 3.0, got $compWorld", compWorld.foreignWorldAllScore < 3.0)
        val resEdge1 = detector.detect(
            V8PsbmtInput(
                previousChapters = refsMixed,
                current = wrongCurrentMixed,
                nextChapters = listOf(V8ChapterContext(5, "第六章 迷雾同行", mixedComp1stFuture))
            )
        )
        assertEquals("evidence=${resEdge1.evidence}", true, resEdge1.evidence["wholeFutureRescue"])
        assertEquals("evidence=${resEdge1.evidence}", V8PsbmtStatus.NORMAL, resEdge1.status)

        // Edge 2: same refNar ~ 0.20 + 3rd-person future (< 0.35) with foreignLead >= 3.5 -> STILL disqualified
        val mixedComp3rdFuture = paddedFuture(
            "，秦风说道：「风急。」，秦风点头：「避风。」，秦风笑道：「粮足。」" +
                "他踩冻土，他握长枪，他辨星位，他拂霜雪，她守篝火，他巡视营地并戒备前行。"
        )
        val comp3rdNar = V8NarrationStyle.analyze(mixedComp3rdFuture)
        val comp3rdCast = castMixed.match(mixedComp3rdFuture)
        assertTrue("Expected 3rdP future < 0.35, got $comp3rdNar", comp3rdNar.reliable && comp3rdNar.firstPersonRatio < 0.35)
        assertTrue("Expected foreignLead >= 3.5, got ${comp3rdCast.foreignLeadScore}", comp3rdCast.foreignLeadScore >= 3.5)
        val resEdge2 = detector.detect(
            V8PsbmtInput(
                previousChapters = refsMixed,
                current = wrongCurrentMixed,
                nextChapters = listOf(V8ChapterContext(5, "第六章 异营三称", mixedComp3rdFuture))
            )
        )
        assertEquals("evidence=${resEdge2.evidence}", false, resEdge2.evidence["wholeFutureRescue"])
        assertEquals("evidence=${resEdge2.evidence}", V8PsbmtStatus.WRONG_CONFIRMED, resEdge2.status)

        // Edge 3: pure 3rd-person refNar (< 0.10) + 1st-person future (>= 0.35) -> STILL disqualified via personFlip
        val refsPure3rd = refsMixed.mapIndexed { idx, ctx ->
            val pure3rdText = ctx.text.replace('我', '他')
            V8ChapterContext(idx, ctx.title, pure3rdText)
        }
        val pure3rdNar = V8NarrationStyle.combine(refsPure3rd.map { it.text })
        assertTrue("Expected pure 3rdP refNar < 0.10, got $pure3rdNar", pure3rdNar.reliable && pure3rdNar.firstPersonRatio < 0.10)
        val pure1stFuture = paddedFuture(
            "我在寒漠踩冻土，我握长枪，我辨星位，我拂霜雪，我守篝火，我听战马低嘶，我起身巡视营地。"
        )
        val resEdge3 = detector.detect(
            V8PsbmtInput(
                previousChapters = refsPure3rd,
                current = wrongCurrentMixed,
                nextChapters = listOf(V8ChapterContext(5, "第六章 一称错源", pure1stFuture))
            )
        )
        assertEquals("evidence=${resEdge3.evidence}", false, resEdge3.evidence["wholeFutureRescue"])
        assertEquals("evidence=${resEdge3.evidence}", V8PsbmtStatus.WRONG_CONFIRMED, resEdge3.status)
    }

    private class RecordingSemanticModel : V8SemanticModel {
        private val delegate = V8SparseSemanticModel()
        val recordedReferenceBatches = ArrayList<List<String>>()

        override fun build(
            referenceTexts: List<String>,
            currentText: String,
            futureTexts: List<String>,
            config: V8PsbmtConfig
        ): V8SemanticSpace {
            recordedReferenceBatches.add(referenceTexts.toList())
            return delegate.build(referenceTexts, currentText, futureTexts, config)
        }
    }

    private class DenseControlSemanticModel(
        private val foreignMarker: String
    ) : V8SemanticModel {
        override fun build(
            referenceTexts: List<String>,
            currentText: String,
            futureTexts: List<String>,
            config: V8PsbmtConfig
        ): V8SemanticSpace {
            val windows = ArrayList<String>()
            val chapterIndexes = ArrayList<Int>()
            val refVectors = ArrayList<V8SparseVector>()
            val angles = doubleArrayOf(0.18, 0.34, 0.50, 0.26)

            fun vecForWindow(text: String, refIdx: Int? = null): V8SparseVector {
                if (text.contains(foreignMarker) || text.contains("秦风")) {
                    return mapOf("f0" to 0.40, "f1" to 0.916515138991168)
                }
                val angle = if (refIdx != null) angles[refIdx % angles.size] else 0.32
                val x = cos(angle)
                val y = sin(angle)
                return mapOf("d0" to x, "d1" to y)
            }

            referenceTexts.forEachIndexed { chIdx, refText ->
                val sliced = v8SlidingWindows(refText.take(5_000), config.windowSize, config.windowStride, config.minWindowChars)
                sliced.forEach { win ->
                    windows.add(win)
                    chapterIndexes.add(chIdx)
                    refVectors.add(vecForWindow(win, chIdx))
                }
            }
            val idf = v8BuildIdf(
                windows +
                    v8SlidingWindows(currentText.take(2_800), config.windowSize, config.windowStride, config.minWindowChars) +
                    futureTexts.flatMap { text ->
                        v8SlidingWindows(text.take(2_800), config.windowSize, config.windowStride, config.minWindowChars)
                    },
                config
            )
            return V8SemanticSpace(
                referenceWindows = windows,
                referenceVectors = refVectors,
                idf = idf,
                vectorizer = { text -> vecForWindow(text, null) },
                config = config,
                referenceWindowChapterIndexes = chapterIndexes.toIntArray()
            )
        }
    }

    private class SuffixDropSemanticModel(
        private val dropTargetMarker: String,
        private val suffixAngle: Double
    ) : V8SemanticModel {
        override fun build(
            referenceTexts: List<String>,
            currentText: String,
            futureTexts: List<String>,
            config: V8PsbmtConfig
        ): V8SemanticSpace {
            val windows = ArrayList<String>()
            val chapterIndexes = ArrayList<Int>()
            val refVectors = ArrayList<V8SparseVector>()
            val angles = doubleArrayOf(0.18, 0.34, 0.50, 0.26)

            fun vecForWindow(text: String, refIdx: Int? = null): V8SparseVector {
                val angle = when {
                    text.contains(dropTargetMarker) -> suffixAngle
                    refIdx != null -> angles[refIdx % angles.size]
                    else -> 0.30
                }
                return mapOf("d0" to cos(angle), "d1" to sin(angle))
            }

            referenceTexts.forEachIndexed { chIdx, refText ->
                v8SlidingWindows(refText.take(5_000), config.windowSize, config.windowStride, config.minWindowChars).forEach { win ->
                    windows.add(win)
                    chapterIndexes.add(chIdx)
                    refVectors.add(vecForWindow(win, chIdx))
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
                vectorizer = { text -> vecForWindow(text, null) },
                config = config,
                referenceWindowChapterIndexes = chapterIndexes.toIntArray()
            )
        }
    }

    private class MutualRescueControlSemanticModel(
        private val currentMarker: String,
        private val futureMarker: String
    ) : V8SemanticModel {
        override fun build(
            referenceTexts: List<String>,
            currentText: String,
            futureTexts: List<String>,
            config: V8PsbmtConfig
        ): V8SemanticSpace {
            val windows = ArrayList<String>()
            val chapterIndexes = ArrayList<Int>()
            val refVectors = ArrayList<V8SparseVector>()

            val refAngles = doubleArrayOf(0.0, 0.28, 0.48, 0.28)

            fun vecForWindow(text: String, refIdx: Int?): V8SparseVector {
                val angle = when {
                    refIdx != null -> refAngles[refIdx % refAngles.size]
                    futureTexts.any { ft -> ft.contains(text) } -> 0.50
                    currentText.contains(text) -> 0.68
                    else -> 0.28
                }
                return mapOf("d0" to cos(angle), "d1" to sin(angle))
            }

            referenceTexts.forEachIndexed { chIdx, refText ->
                v8SlidingWindows(refText.take(5_000), config.windowSize, config.windowStride, config.minWindowChars).forEach { win ->
                    windows.add(win)
                    chapterIndexes.add(chIdx)
                    refVectors.add(vecForWindow(win, chIdx))
                }
            }
            val idf = v8BuildIdf(
                windows +
                    v8SlidingWindows(currentText.take(2_800), config.windowSize, config.windowStride, config.minWindowChars) +
                    futureTexts.flatMap { text ->
                        v8SlidingWindows(text.take(2_800), config.windowSize, config.windowStride, config.minWindowChars)
                    },
                config
            )
            return V8SemanticSpace(
                referenceWindows = windows,
                referenceVectors = refVectors,
                idf = idf,
                vectorizer = { text -> vecForWindow(text, null) },
                config = config,
                referenceWindowChapterIndexes = chapterIndexes.toIntArray()
            )
        }
    }
}
