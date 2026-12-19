package com.ldp.reader.sourceengine.content.v9

import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8ChapterQualityGate
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerdict
import com.ldp.reader.sourceengine.content.v8.V8DiagnosticSink
import com.ldp.reader.sourceengine.content.v8.V8PsbmtType
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class V9CognitiveChapterValidatorTest {

    private class InMemoryStore : V9BookMemoryStore {
        val data = LinkedHashMap<String, ByteArray>()
        override fun load(bookKey: String): V9BookMemorySnapshot? {
            return data[bookKey]?.let { V9BookMemorySnapshot.fromBytes(it) }
        }

        override fun save(bookKey: String, snapshot: V9BookMemorySnapshot) {
            data[bookKey] = snapshot.toBytes()
        }
    }

    private class FakeV9Analyzer(
        override val thresholds: V9ModelThresholds = V9ModelThresholds(),
        private val handler: (paragraphs: List<String>, memStyleIn: FloatArray, memPlotIn: FloatArray) -> V9ChapterAnalysis
    ) : V9ChapterAnalyzer {
        override fun analyzeChapter(
            prevTail: String?,
            paragraphs: List<String>,
            nextHead: String?,
            memStyleIn: FloatArray,
            memPlotIn: FloatArray,
            maxSeqLen: Int,
            allowFullResolutionRetry: Boolean
        ): V9ChapterAnalysis {
            return handler(paragraphs, memStyleIn, memPlotIn)
        }
    }

    private fun unitVec(offset: Int, scale: Float = 1f, dim: Int = 128): FloatArray {
        val out = FloatArray(dim)
        val norm = sqrt(16.0).toFloat()
        for (i in 0 until 16) {
            out[(offset + i) % dim] = scale / norm
        }
        return out
    }

    private fun defaultAnalysis(
        paraCount: Int,
        styleVec: FloatArray,
        tttEmbed: FloatArray,
        soupProb: Float = 0.05f,
        cutParaIndex: Int? = null,
        contamFromPara: Int? = null,
        chapterClass: Int = V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS,
        styleMatchLogit: Float = 2.0f,
        rBook: Float = 0.30f,
        rLocal: Float = 0.40f
    ): V9ChapterAnalysis {
        val contam = FloatArray(paraCount) { p ->
            if (contamFromPara != null && p >= contamFromPara) 0.92f else 0.05f
        }
        val probes = Array(paraCount) { floatArrayOf(rBook, rLocal, 0.10f) }
        val chProbs = FloatArray(5) { 0.02f }
        chProbs[chapterClass] = 0.92f
        return V9ChapterAnalysis(
            paraContamProbs = contam,
            paraGainPreds = FloatArray(paraCount) { 0.8f },
            paraProbeSummary = probes,
            chapterProbs = chProbs,
            soupProb = soupProb,
            cutParaIndex = cutParaIndex,
            cutProb = if (cutParaIndex != null) 0.88f else 0.03f,
            styleVec = styleVec,
            styleMatch = styleMatchLogit,
            memStyleNext = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE) { 0.1f },
            memPlotNext = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE) { 0.1f },
            tttEmbed = tttEmbed,
            latencyMs = 5L,
            usedFullResolution = false
        )
    }

    private fun storyChapter(index: Int, title: String, lines: List<String>): V8ChapterInput {
        val body = lines.joinToString("\n")
        return V8ChapterInput(index = index, title = title, content = body)
    }

    @Test
    fun mainFlowSuspendsPovArcAndRetroactivelyPromotesViaHippoRagBridge() {
        val store = InMemoryStore()
        val mainStyle = unitVec(0, 1.0f)
        val mainDelta = FloatArray(128) { i -> if (i < 16) 0.25f else 0f }
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] }
        val povTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] * 1.15f }

        val analyzer = FakeV9Analyzer { paras, _, _ ->
            val joined = paras.joinToString("\n")
            if (joined.contains("街角茶肆") || joined.contains("槐树下意外遇上")) {
                // Unfamiliar POV scene: same style, clean text, low neural r_book so relies on HippoRAG.
                defaultAnalysis(
                    paraCount = paras.size,
                    styleVec = mainStyle,
                    tttEmbed = povTtt,
                    rBook = 0.05f,
                    rLocal = 0.35f
                )
            } else {
                defaultAnalysis(
                    paraCount = paras.size,
                    styleVec = mainStyle,
                    tttEmbed = mainTtt,
                    rBook = 0.35f,
                    rLocal = 0.45f
                )
            }
        }

        val validator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = store)
        val ch0 = storyChapter(
            0, "第一章 入宗",
            listOf(
                "清晨山谷间雾气逐渐散去，林渊背着旧剑匣踏上青云宗外门长长的石阶，石缝里还带着昨夜残留的寒露，山雀在松枝间清脆啼鸣。",
                "苏晴抱剑迎上前来，低声说道长老殿今晨已经正式开启外门试炼，各峰弟子皆已陆续齐聚山门广场，执事正清点名册等待点卯。",
                "两人沿着古松小径缓缓行至偏殿门前，檐下青铜风铃在山风里轻轻摇晃，远处隐约传来晨钟回响，殿内灯火透出温暖微光。",
                "林渊整了整袖口衣襟，从怀中取出青云宗弟子身份木牌，随着人流迈步跨过石阶门槛，心中默默盘算即将开始的剑道考核。"
            )
        )
        val ch1 = storyChapter(
            1, "第二章 试剑",
            listOf(
                "林渊站在青云宗演武场中央，掌心剑意顺着长锋缓缓流转，四周观战的弟子纷纷收声凝神望来，场边记名长老亦微微颔首示意。",
                "苏晴在一旁静观其变，提醒林渊留意对手右路绵密的剑势变化，不可贸然抢攻以免露出破绽，宜先以守代攻摸清虚实。",
                "随着铜锣一声清响，剑光在青石擂台上交错掠过，林渊稳守中宫步步推进，转瞬占住上风，青锋震颤发出清越龙吟。",
                "十余回合之后，对手长剑终于被震偏半寸，林渊收剑抱拳退回原位，四周顿时响起外门弟子赞叹与掌声。"
            )
        )
        // POV switch (only 韩立 / 天南域, no 林渊/苏晴/青云宗 -> SUSPENDED_BRANCH)
        val ch2 = storyChapter(
            2, "第三章 远客",
            listOf(
                "天南域边陲荒城之中秋风骤起，韩立披着黑袍独自走入街角茶肆，在靠窗木桌旁拣了位置坐下，随手将斗笠扣在桌面。",
                "茶肆外官道车马往来不绝，韩立皱眉低声问起驿路近况，掌柜连忙躬身答道北面关隘近来盘查极严，似乎出了大事。",
                "韩立拱手谢过掌柜后独自啜了半口热茶，指尖敲着桌面暗自沉吟，决定连夜动身赶往青州驿站一探究竟，绝不可延误时辰。",
                "日落西山时分，他留下一枚碎银结清茶钱，韩立起身推开木门步入苍茫暮色之中，身影很快消失在荒城北门古道尽头。"
            )
        )
        // Bridge chapter: 韩立 meets 苏晴 -> HippoRAG PPR converges -> ch2 & ch3 promoted to NORMAL!
        val ch3 = storyChapter(
            3, "第四章 重逢",
            listOf(
                "数日之后，韩立沿古道一路北上抵达青州驿站，竟在庭院槐树下意外遇上了独自赶路的苏晴，两人四目相对均感意外。",
                "苏晴抱拳说道，青云宗如今山雨欲来风云骤起，掌门正四处寻找昔年故交，正是需要同道相助之时，务请一道回山。",
                "韩立点头应道此行原为查探灵脉异变而来，两人顾不上多作寒暄，立即牵马整装同行朝着东方官道疾驰而去。",
                "行至半途山坳，苏晴又取出宗门密信交予韩立细看，韩立阅毕神色愈发凝重，当即加快脚程星夜奔赴青云宗。"
            )
        )

        val result = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-1",
                chapters = listOf(ch0, ch1, ch2, ch3),
                markableChapterIndexes = setOf(0, 1, 2, 3),
                contextChapterIndexes = setOf(0, 1)
            )
        )

        val marks = result.runResult.marks.associateBy { it.chapterIndex }
        assertEquals(V8ChapterMarkState.NORMAL, marks.getValue(0).state)
        assertEquals(V8ChapterMarkState.NORMAL, marks.getValue(1).state)
        assertEquals(V8ChapterMarkState.NORMAL, marks.getValue(2).state)
        assertEquals(V8ChapterMarkState.NORMAL, marks.getValue(3).state)
        assertEquals(V9BranchState.MAIN, result.diagnosticsByChapterIndex.getValue(2).branchState)
        assertEquals(4, result.memorySnapshot.confirmedChapterCount)
        assertTrue(result.diagnosticsByChapterIndex.getValue(3).memBytes in 1000..60 * 1024)

        // Verify persisted snapshot loads cleanly in a second validator instance
        val reloaded = store.load("src-1\n青云剑途\n测试作者")
        assertNotNull(reloaded)
        assertEquals(4, reloaded!!.confirmedChapterCount)
        assertEquals(3, reloaded.lastConfirmedChapterIndex)
    }

    @Test
    fun detectsMidSpliceTitansImmuneRejectionCreditExpirationAndDuplicateWithoutPollutingMemory() {
        val store = InMemoryStore()
        val mainStyle = unitVec(0, 1.0f)
        val mainDelta = FloatArray(128) { i -> if (i < 16) 0.25f else 0f }
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] }
        val conflictingForeignTtt = FloatArray(128) { i ->
            if (i < 16) mainStyle[i] - 0.8f else 0.35f
        }

        val analyzer = FakeV9Analyzer { paras, _, _ ->
            val joined = paras.joinToString("\n")
            when {
                joined.contains("电磁脉冲枪") -> defaultAnalysis(
                    paraCount = paras.size,
                    styleVec = mainStyle,
                    tttEmbed = mainTtt,
                    soupProb = 0.68f,
                    cutParaIndex = 3,
                    contamFromPara = 3,
                    chapterClass = V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE
                )
                joined.contains("跃迁引擎") -> defaultAnalysis(
                    paraCount = paras.size,
                    styleVec = mainStyle, // Same author style passes!
                    tttEmbed = conflictingForeignTtt, // Opposing plot direction -> Titans immune rejection!
                    rBook = 0.05f,
                    rLocal = 0.35f
                )
                joined.contains("漫天黄沙") -> defaultAnalysis(
                    paraCount = paras.size,
                    styleVec = mainStyle,
                    tttEmbed = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] * 1.15f },
                    styleMatchLogit = 0.2f,
                    rBook = 0.05f,
                    rLocal = 0.35f
                ).copy(
                    chapterProbs = floatArrayOf(0.65f, 0.25f, 0.04f, 0.03f, 0.03f)
                )
                else -> defaultAnalysis(
                    paraCount = paras.size,
                    styleVec = mainStyle,
                    tttEmbed = mainTtt,
                    rBook = 0.35f,
                    rLocal = 0.45f
                )
            }
        }

        val validator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = store)
        val refs = (0..4).map { idx ->
            storyChapter(
                idx,
                "第${idx + 1}章 正文",
                listOf(
                    "林渊在青云宗山门前静坐吐纳，体内灵气流转不息，沿着经脉缓缓汇入丹田，这是第${idx + 1}章修行开篇，晨雾在山谷间静静流淌。",
                    "苏晴走过石桥说道，昨夜宗门长老已将剑诀玉简送至偏殿案头，嘱咐弟子务必仔细研读不可松懈，傍晚还要赴殿听讲。",
                    "山风吹过松林，青铜香炉里腾起一缕淡烟，两人收剑入鞘并肩走回石殿继续参悟阵盘变化，殿外苍松掩映着漫天霞光。",
                    "待到夜幕缓缓低垂，林渊又点亮案头油灯，细细核对玉简上记载的步法要诀，只觉一身真气越发凝练稳固。",
                    "翌日上午外门钟声九响，各峰新晋弟子云集青石广场领取宗门供奉丹药与灵石，林渊仔细清点后收入储物袋中。",
                    "执事长老站在高台之上宣读本月秘境历练规矩，众人齐声应诺，纷纷回到各自洞府闭关打磨剑招，准备十日后出发。",
                    "午后微雨初霁，林渊在后山竹林练剑百遍，剑锋扫落竹叶化作漫天青影，收势之时气息绵长悠远毫无滞涩。",
                    "苏晴恰在此时携茶壶步入凉亭，见他剑势大有精进不由颔首微哂，两人对坐石凳细谈各峰近日流传的修行心得。",
                    "日影西斜之时，林渊收起焚天剑归鞘，与苏晴一道沿石阶返回外门住处，一路上只闻松涛阵阵伴随着远处溪水潺潺。",
                    "夜深人静，窗外星辉洒满庭院青砖，林渊再度盘膝入定，运转宗门心法稳固境界，为来日大比蓄积灵力。",
                    "翌日清晨卯时初刻，林渊早早起身来到后山瀑布旁借水势锤炼剑意，水花飞溅间青锋稳稳劈开湍急水帘。",
                    "三百余次挥剑过后，他只觉双臂筋骨微微发烫，体内原本滞涩的两处灵窍竟在呼吸吐纳之间豁然贯通。",
                    "正午时分，外门执事弟子前来传话，命他与苏晴明日起程前往青州分坛协助盘点历年灵草入库账册。",
                    "两人收拾妥当随身行囊与身份令牌后，在山门外辞别守门师兄，迎着和煦日光踏上通往东麓集镇的青石大道。",
                    "官道两旁古木参天，行商驼队络绎不绝，林渊沿途留心观察各地风物与灵气变化，暗自记下几处颇为奇特的古迹石碑。",
                    "傍晚抵达青州分坛之时，坛主早已在正堂备下清茶迎候，将历年库存名册摊开在长案之上请二人逐一核验。",
                    "核对账册直至三更时分方才毕功，窗外明月高悬竹梢，林渊推开木窗长舒一口浊气，心中愈发期待宗门大比的到来。"
                )
            )
        }
        val midSpliceCh = storyChapter(
            5, "第6章 混入拼接",
            listOf(
                "林渊与苏晴并肩踏入古松小径，石案两侧青铜灯盏静静燃烧着明亮微光，空气中弥漫着淡淡松香与檀烟气息。",
                "两人仔细查看护山阵盘，灵气顺着古老阵纹缓慢涌动，微光照亮整个石殿穹顶，石壁上的剑痕仿佛也随之苏醒。",
                "林渊取出玉佩贴合阵眼，浑厚钟声霎时间从山巅传遍青州四野，云雾随之翻涌，山下护宗石碑亦泛起淡淡金芒。",
                "【赛博】霓虹雨夜中艾伦拔出电磁脉冲枪，防弹衣上的红点指示灯在走廊里不停闪烁，金属地板映出冷冽蓝光。",
                "【赛博】黑客小队攻破了轨道卫星防火墙，全息屏幕不断滚动着冰冷的红色系统警报，整座都市电网瞬间陷入瘫痪。"
            )
        )
        val tttConflictCh = storyChapter(
            6, "第7章 机甲",
            listOf(
                "舰长站在星际战舰冰冷的金属甲板上，重型机甲军团已经在跃迁引擎旁完成战斗集结，动力炉发出低沉轰鸣声。",
                "副官大步走来汇报说道，第十二星区防线即将面对虫族母舰全面压境，请求立刻开启护盾并调集轨道炮阵列支援。",
                "警报灯在指挥舱内持续鸣响，全舰炮口缓缓充能，准备迎击深空之中逼近的庞大舰队，雷达屏幕上光点密密麻麻。",
                "片刻之后，前锋战机编队率先脱离母舰滑道，尾焰划破漆黑宇宙，朝着小行星带外围的敌方先锋阵线猛扑过去。"
            )
        )
        val exactDuplicateCh = storyChapter(
            7, "第8章 重复章",
            refs[1].content.lines()
        )

        val result = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-2",
                chapters = refs + listOf(midSpliceCh, tttConflictCh, exactDuplicateCh),
                markableChapterIndexes = setOf(5, 6, 7),
                contextChapterIndexes = setOf(0, 1, 2, 3, 4)
            )
        )

        val marks = result.runResult.marks.associateBy { it.chapterIndex }
        assertEquals(V8ChapterMarkState.WRONG, marks.getValue(5).state)
        assertEquals(3, result.diagnosticsByChapterIndex.getValue(5).cutParaIndex)
        assertEquals(V9BranchState.CIRCUIT_BROKEN, result.diagnosticsByChapterIndex.getValue(5).branchState)

        assertEquals(V8ChapterMarkState.WRONG, marks.getValue(6).state)
        assertTrue(result.diagnosticsByChapterIndex.getValue(6).tttImmuneRejected)
        assertEquals(V9BranchState.CIRCUIT_BROKEN, result.diagnosticsByChapterIndex.getValue(6).branchState)

        assertEquals(V8ChapterMarkState.WRONG, marks.getValue(7).state)
        assertTrue(marks.getValue(7).reasons.any { it.contains("duplicateChapterOf=") })

        // Memory only includes the 5 warm-started anchor chapters, NEVER polluted by 5/6/7!
        assertEquals(5, result.memorySnapshot.confirmedChapterCount)
        assertEquals(4, result.memorySnapshot.lastConfirmedChapterIndex)

        // Separate validator testing creditWindow expiration (5 isolated unfamiliar chapters -> CIRCUIT_BROKEN)
        val isolatedBranches = (5..9).map { idx ->
            storyChapter(
                idx,
                "第${idx + 1}章 漠北孤城",
                listOf(
                    "漠北沙海漫天黄沙卷过孤城石墙，游侠萧寒勒住马缰停在破败烽燧之前，第${idx + 1}章夜色降临，朔风卷起阵阵尘烟。",
                    "城中酒肆油灯微弱，萧寒独自擦拭长刀听着窗外风声，始终未见任何中原宗门故人身影，唯有驿卒匆匆走过长街。",
                    "子夜将至，驼铃声渐渐远去，整座漠北孤城只余寒风掠过沙丘，毫无半点故土消息，远方戈壁隐约响起苍凉狼嚎。",
                    "天明之前他重新收拾行囊翻身上马，沿着干涸河床继续向西驰骋，不知前方荒原还要走过多少漫长日夜。"
                )
            )
        }
        val expiredResult = V9CognitiveChapterValidator(analyzer = analyzer).validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-3",
                chapters = refs + isolatedBranches,
                markableChapterIndexes = setOf(5, 6, 7, 8, 9),
                contextChapterIndexes = setOf(0, 1, 2, 3, 4)
            )
        )
        val expiredMarks = expiredResult.runResult.marks.associateBy { it.chapterIndex }
        (5..9).forEach { idx ->
            assertEquals("Expected chapter $idx tripped to WRONG", V8ChapterMarkState.WRONG, expiredMarks.getValue(idx).state)
        }
        assertEquals(5, expiredResult.memorySnapshot.confirmedChapterCount)
    }

    @Test
    fun crossSourceVerifierEliminatesOffsetMisKillAndAlignsWithinFiveAndTenChapterShifts() {
        val ch100Text = """
            清晨山间雾气渐渐散尽，林渊拎着剑匣走出青云宗幽静竹林，青石阶上还留着昨夜晶莹露水。
            苏晴抱剑迎上前来，低声提起长老殿昨夜传出的护山阵盘异动，嘱咐他小心戒备四周动静。
            两人穿过古松小径踏入偏厅，青铜灯盏在石案两侧静静燃烧，映出壁上古老剑刻纹路。
            林渊将焚天灵剑置于石案中央，苏晴催动玉佩缓缓引动护阵微光，阵纹霎时发出低沉嗡鸣。
        """.trimIndent()

        // Case 1: Alternate source has NO aligned match in ±5 window (10-chapter catalog offset with generic titles)
        // Must return UNDECIDED (NOT CONFIRMED_WRONG!).
        val unalignedAlts = listOf(
            V9AlternateChapterCandidate(
                sourceHost = "https://alt-offset.example",
                chapterIndex = 100,
                chapterTitle = "第100章 别的故事段落",
                paragraphs = listOf(
                    "完全不同的后续章节内容，讲述十天之后京城武林大比风波，各方势力纷纷云集演武广场。",
                    "赵无极登台挑战各派高手，广场四周围满观战修士，鼓声震天气氛凝重异常。",
                    "金钟长鸣三声，裁判高声宣读比试规矩，双方随即拔剑交锋剑气纵横四野。"
                )
            )
        )
        val unalignedVerdict = V9CrossSourceVerifier.verify(
            primaryHost = "https://primary.example",
            primaryChapterIndex = 100,
            primaryTitle = "第九十一章 竹林试剑",
            primaryOrdinal = 91,
            primaryContent = ch100Text,
            alternateCandidates = unalignedAlts
        )
        assertEquals(V8CrossSourceVerdict.UNDECIDED, unalignedVerdict.verdict)

        // Case 2: Alternate source shifted by -10 chapters with matching subtitle/ordinal (index 90, "第91章 竹林试剑")
        val shiftedMatchAlts = listOf(
            V9AlternateChapterCandidate(
                sourceHost = "https://alt-shifted.example",
                chapterIndex = 90,
                chapterTitle = "第91章 竹林试剑",
                paragraphs = listOf(
                    "上章回顾：山雨欲来风满楼，长老殿外松涛阵阵。",
                    "清晨山间雾气渐渐散尽，林渊拎着剑匣走出青云宗幽静竹林，青石阶上还留着昨夜晶莹露水。",
                    "苏晴抱剑迎上前来，低声提起长老殿昨夜传出的护山阵盘异动，嘱咐他小心戒备四周动静。",
                    "两人穿过古松小径踏入偏厅，青铜灯盏在石案两侧静静燃烧，映出壁上古老剑刻纹路。",
                    "林渊将焚天灵剑置于石案中央，苏晴催动玉佩缓缓引动护阵微光，阵纹霎时发出低沉嗡鸣。"
                )
            )
        )
        val rescuedVerdict = V9CrossSourceVerifier.verify(
            primaryHost = "https://primary.example",
            primaryChapterIndex = 100,
            primaryTitle = "第九十一章 竹林试剑",
            primaryOrdinal = 91,
            primaryContent = ch100Text,
            alternateCandidates = shiftedMatchAlts
        )
        assertEquals(V8CrossSourceVerdict.CONFIRMED_GENUINE, rescuedVerdict.verdict)
        assertTrue(rescuedVerdict.alignedHostCount >= 1)

        // Case 3: Mid-chapter splice diverges from aligned alternate -> CONFIRMED_WRONG
        val splicedPrimary = """
            清晨山间雾气渐渐散尽，林渊拎着剑匣走出青云宗幽静竹林，青石阶上还留着昨夜晶莹露水。
            苏晴抱剑迎上前来，低声提起长老殿昨夜传出的护山阵盘异动，嘱咐他小心戒备四周动静。
            两人穿过古松小径踏入偏厅，青铜灯盏在石案两侧静静燃烧，映出壁上古老剑刻纹路。
            赛博警报频闪，艾伦拔出电磁脉冲枪冲出空间站走廊，高能激光束瞬间撕裂合金舱门。
            黑客团队成功攻破轨道卫星核心矩阵，全息投影闪烁着令人不安的红色倒计时数字。
        """.trimIndent()
        val spliceVerdict = V9CrossSourceVerifier.verify(
            primaryHost = "https://primary.example",
            primaryChapterIndex = 100,
            primaryTitle = "第九十一章 竹林试剑",
            primaryOrdinal = 91,
            primaryContent = splicedPrimary,
            alternateCandidates = shiftedMatchAlts,
            suspectCutParaIndex = 3
        )
        assertEquals(V8CrossSourceVerdict.CONFIRMED_WRONG, spliceVerdict.verdict)
        assertFalse(spliceVerdict.reason.isBlank())
    }

    @Test
    fun buildBookMemoryKeyUnifiesSourceLabelAndNormalizedUrlAcrossBackgroundAndForeground() {
        val bgKey = V9CognitiveChapterValidator.buildBookMemoryKey(
            sourceKey = "笔趣阁@https://a.example.com/",
            title = "青云剑途",
            author = "测试作者"
        )
        val fgKey = V9CognitiveChapterValidator.buildBookMemoryKey(
            sourceKey = "https://a.example.com",
            title = "青云剑途",
            author = "测试作者"
        )
        assertEquals(fgKey, bgKey)
        assertEquals("https://a.example.com\n青云剑途\n测试作者", bgKey)
        assertEquals(
            V9CognitiveChapterValidator.buildBookMemoryKey("书源X@http://b.example.com///", "Book", "Author"),
            V9CognitiveChapterValidator.buildBookMemoryKey("http://b.example.com", "Book", "Author")
        )

        val store = InMemoryStore()
        val mainStyle = unitVec(0, 1.0f)
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + if (i < 16) 0.25f else 0f }
        val analyzer = FakeV9Analyzer { paras, _, _ ->
            defaultAnalysis(
                paraCount = paras.size,
                styleVec = mainStyle,
                tttEmbed = mainTtt,
                rBook = 0.35f,
                rLocal = 0.45f
            )
        }
        val validator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = store)
        val ch0 = storyChapter(
            0, "第一章 入宗",
            listOf(
                "清晨山谷间雾气逐渐散去，林渊背着旧剑匣踏上青云宗外门长长的石阶，石缝里还带着昨夜残留的寒露，山雀在松枝间清脆啼鸣。",
                "苏晴抱剑迎上前来，低声说道长老殿今晨已经正式开启外门试炼，各峰弟子皆已陆续齐聚山门广场，执事正清点名册等待点卯。",
                "两人沿着古松小径缓缓行至偏殿门前，檐下青铜风铃在山风里轻轻摇晃，远处隐约传来晨钟回响，殿内灯火透出温暖微光。",
                "林渊整了整袖口衣襟，从怀中取出青云宗弟子身份木牌，随着人流迈步跨过石阶门槛，心中默默盘算即将开始的剑道考核。"
            )
        )
        validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "笔趣阁@https://a.example.com/",
                chapters = listOf(ch0),
                markableChapterIndexes = setOf(0),
                contextChapterIndexes = setOf(0)
            )
        )

        val foregroundLoaded = store.load(
            V9CognitiveChapterValidator.buildBookMemoryKey(
                sourceKey = "https://a.example.com",
                title = "青云剑途",
                author = "测试作者"
            )
        )
        assertNotNull(foregroundLoaded)
        assertEquals(1, foregroundLoaded!!.confirmedChapterCount)
        assertTrue(V9CognitiveChapterValidator.hasNonZeroNorm(foregroundLoaded.memStyle))
        assertTrue(V9CognitiveChapterValidator.hasNonZeroNorm(foregroundLoaded.memPlot))
    }

    @Test
    fun foregroundGateRejectsSingleNoisyParagraphAndDefersCleanSuspendedBranch() {
        val mainStyle = unitVec(0, 1.0f)
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + if (i < 16) 0.25f else 0f }
        val cleanText = (1..40).joinToString("\n") { i ->
            "林渊在青云宗后山竹林练剑第${i}式，苏晴在一旁持剑指点剑势变化，清风拂过松林带来淡淡松香。"
        }
        val fortyParas = V9CognitiveChapterValidator.splitCleanParagraphs(cleanText)

        val baselineSnapshot = V9BookMemorySnapshot(
            memStyle = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE) { 0.1f },
            memPlot = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE) { 0.1f },
            styleCentroid = mainStyle.copyOf(),
            tttState = V9TitansFastWeightMemory().snapshotState(),
            hippoGraph = V9HippoRagGraph().apply {
                ingestChapter(0, setOf("林渊", "苏晴", "青云宗"), isMain = true)
            }.toSnapshot(),
            confirmedChapterCount = 3,
            lastConfirmedChapterIndex = 2
        )

        // 1/40 noisy paragraph must NOT trigger repair when cutParaIndex == null and soup is low.
        val singleNoisyAnalysis = defaultAnalysis(
            paraCount = fortyParas.size,
            styleVec = mainStyle,
            tttEmbed = mainTtt,
            soupProb = 0.08f,
            cutParaIndex = null,
            rBook = 0.40f,
            rLocal = 0.45f
        ).let { base ->
            val tweaked = base.paraContamProbs.copyOf()
            tweaked[17] = 0.91f
            base.copy(paraContamProbs = tweaked)
        }
        val noisyGate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
            chapterIndex = 800,
            cleanText = cleanText,
            analysis = singleNoisyAnalysis,
            thresholds = V9ModelThresholds(),
            snapshot = baselineSnapshot
        )
        assertFalse(noisyGate.shouldTriggerRepair)
        assertEquals(V9BranchState.MAIN, noisyGate.branchState)

        // Unfamiliar POV arc (clean style/soup/coherence, no splice, unfamiliar entities) -> SUSPENDED_BRANCH, no repair!
        val povText = listOf(
            "漠北孤城之中风沙骤起，萧寒牵着瘦马缓步走入客栈大堂，柜台后掌柜正拨弄算盘。",
            "萧寒拣了靠窗木桌坐下，随手将斗笠搁在长凳一侧，低声向店小二要了一壶热酒。",
            "窗外北风呼啸卷过土墙，街巷对面铁匠铺仍传来叮当打铁声响，远方暮色沉沉压低天际。",
            "他饮尽半杯热酒后起身推门走向驿道，决定趁夜赶往西陲边关探寻昔日旧部下落。"
        ).joinToString("\n")
        val povAnalysis = defaultAnalysis(
            paraCount = 4,
            styleVec = mainStyle,
            tttEmbed = mainTtt,
            soupProb = 0.06f,
            cutParaIndex = null,
            rBook = 0.05f,
            rLocal = 0.42f
        )
        val povGate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
            chapterIndex = 800,
            cleanText = povText,
            analysis = povAnalysis,
            thresholds = V9ModelThresholds(),
            snapshot = baselineSnapshot
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, povGate.branchState)
        assertFalse(povGate.shouldTriggerRepair)

        // Cold-start Ch.800 (null snapshot -> zero centroid) must NOT fail style baseline check.
        val coldStartGate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
            chapterIndex = 800,
            cleanText = povText,
            analysis = povAnalysis,
            thresholds = V9ModelThresholds(),
            snapshot = null
        )
        assertFalse(coldStartGate.observationEval.hasStyleBaseline)
        assertFalse(coldStartGate.shouldTriggerRepair)
        assertEquals(V9BranchState.MAIN, coldStartGate.branchState)

        // True splice (12/40 contaminated paragraphs) -> CIRCUIT_BROKEN + triggers repair.
        val splicedAnalysis = singleNoisyAnalysis.copy(
            paraContamProbs = FloatArray(fortyParas.size) { i -> if (i >= 28) 0.92f else 0.04f },
            cutParaIndex = 28,
            soupProb = 0.68f
        )
        val spliceGate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
            chapterIndex = 800,
            cleanText = cleanText,
            analysis = splicedAnalysis,
            thresholds = V9ModelThresholds(),
            snapshot = baselineSnapshot
        )
        assertTrue(spliceGate.shouldTriggerRepair)
        assertEquals(V9BranchState.CIRCUIT_BROKEN, spliceGate.branchState)
    }

    @Test
    fun suspendsSoftForeignChapterEvenWhenBookProbeIsElevated() {
        val mainStyle = unitVec(0)
        val mainSnapshot = V9BookMemorySnapshot(
            memStyle = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE) { 0.1f },
            memPlot = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE) { 0.1f },
            styleCentroid = mainStyle,
            tttState = V9TitansFastWeightMemory().snapshotState(),
            hippoGraph = V9HippoGraphSnapshot(),
            confirmedChapterCount = 6,
            lastConfirmedChapterIndex = 5
        )
        val softForeignAnalysis = defaultAnalysis(
            paraCount = 12,
            styleVec = mainStyle,
            tttEmbed = mainStyle,
            soupProb = 0.05f,
            cutParaIndex = null,
            rBook = 0.35f,
            rLocal = 0.45f
        ).copy(
            chapterProbs = floatArrayOf(0.20f, 0.75f, 0.02f, 0.02f, 0.01f)
        )
        val calibratedThresholds = V9ModelThresholds(foreignChapterProbThreshold = 0.95f)
        val obsEval = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 6,
            analysis = softForeignAnalysis,
            thresholds = calibratedThresholds,
            entities = setOf("林渊"),
            confirmedChapterCount = 6,
            styleCentroid = mainStyle,
            mainEntities = setOf("林渊"),
            forceWarmStartAnchor = false
        )
        assertFalse(obsEval.observation.plotFamiliar)

        val gateResult = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
            chapterIndex = 6,
            cleanText = "林渊推开青云宗山门，四下静悄悄一片。",
            analysis = softForeignAnalysis,
            thresholds = calibratedThresholds,
            snapshot = mainSnapshot
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, gateResult.branchState)
        assertFalse(gateResult.shouldTriggerRepair)
    }

    @Test
    fun memorySourceKeyOverridesSourceLabelForNonHttpAndMixedSourceNames() {
        val storeMap = LinkedHashMap<String, V9BookMemorySnapshot>()
        val store = object : V9BookMemoryStore {
            override fun load(bookKey: String): V9BookMemorySnapshot? = storeMap[bookKey]
            override fun save(bookKey: String, snapshot: V9BookMemorySnapshot) {
                storeMap[bookKey] = snapshot
            }
        }
        val mainStyle = FloatArray(128) { idx -> if (idx == 0) 1.0f else 0.0f }
        val analyzer = object : V9ChapterAnalyzer {
            override val thresholds = V9ModelThresholds()
            override fun analyzeChapter(
                prevTail: String?,
                paragraphs: List<String>,
                nextHead: String?,
                memStyleIn: FloatArray,
                memPlotIn: FloatArray,
                maxSeqLen: Int,
                allowFullResolutionRetry: Boolean
            ): V9ChapterAnalysis = defaultAnalysis(
                paraCount = paragraphs.size,
                styleVec = mainStyle,
                tttEmbed = mainStyle,
                rBook = 0.35f,
                rLocal = 0.45f
            )
        }
        val validator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = store)
        val refs = (0..1).map { idx ->
            storyChapter(
                idx,
                "第${idx + 1}章 开篇",
                listOf(
                    "清晨山谷间雾气逐渐散去，林渊拎着旧剑匣踏入青云宗石阶，第${idx + 1}章晨风清冽迎面吹来，石缝冷露尚未蒸发。",
                    "苏晴抱剑迎上前来，细说宗门长老开启古阵一事，两人沿着古松小径并肩步入偏殿研读剑诀与护山秘录。",
                    "殿内青铜香炉幽烟袅袅，四壁镌刻的古篆剑意在油灯映照下隐约流转，长老吩咐众弟子静心吐纳稳固灵脉。",
                    "午后微雨洒落竹林，林渊挥剑百余式练至周身灵气充盈，收势归鞘之时只觉双臂筋骨舒畅通透更胜往昔。",
                    "傍晚时分外门钟声九响，各峰弟子齐聚青石广场清点丹药与灵石，林渊将本月供奉仔细收好便返回洞府歇息。",
                    "夜深人静之后窗外星辉洒满庭院，他再度盘膝入定运转宗门心法，细细梳理白日所见剑招变化直到天明将至。"
                )
            )
        }

        // Case 1: non-HTTP sourceUrl like bundled " 黑岩阅读" -> "黑岩阅读"
        val resNonHttp = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云问道",
                author = "忘语",
                sourceKey = " 黑岩阅读@黑岩阅读",
                chapters = refs,
                markableChapterIndexes = setOf(0, 1),
                contextChapterIndexes = setOf(0, 1),
                memorySourceKey = "黑岩阅读"
            )
        )
        assertEquals(" 黑岩阅读@黑岩阅读", resNonHttp.runResult.sourceKey)
        val expectedNonHttpKey = V9CognitiveChapterValidator.buildBookMemoryKey("黑岩阅读", "青云问道", "忘语")
        assertTrue(storeMap.containsKey(expectedNonHttpKey))
        assertEquals(2, storeMap[expectedNonHttpKey]?.confirmedChapterCount)

        // Case 2: sourceName containing "http://" + trailing slash URL
        val resHttpName = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云问道",
                author = "忘语",
                sourceKey = "http://镜像站点@https://real.example/",
                chapters = refs,
                markableChapterIndexes = setOf(0, 1),
                contextChapterIndexes = setOf(0, 1),
                memorySourceKey = "https://real.example/"
            )
        )
        assertEquals("http://镜像站点@https://real.example/", resHttpName.runResult.sourceKey)
        val expectedHttpKey = V9CognitiveChapterValidator.buildBookMemoryKey("https://real.example", "青云问道", "忘语")
        assertTrue(storeMap.containsKey(expectedHttpKey))
        assertEquals(2, storeMap[expectedHttpKey]?.confirmedChapterCount)
    }

    @Test
    fun policyOneIsolatesWrongChaptersAndCapsPrevTailLookbackAtThree() {
        val mainStyle = unitVec(0, 1.0f)
        val mainDelta = FloatArray(128) { i -> if (i < 16) 0.25f else 0f }
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] }

        data class RecordedCall(
            val firstPara: String,
            val prevTail: String?,
            val nextHead: String?
        )

        fun cleanParas(idx: Int): List<String> = listOf(
            "第${idx}章清晨山风拂过青云宗山门，林渊背着长剑沿着青石阶梯步步向上行进，晨光透出松林映照演武场石碑。",
            "苏晴在偏殿廊下静候多时，见到林渊到来便取出玉简递上前去，提醒今日内门长老将要查验各峰弟子的剑诀修为。",
            "两人商议完毕便一同踏入静室调息吐纳，灵气顺着周天运转缓缓归入丹田，周遭松涛阵阵伴随着远处钟声悠扬。",
            "午后微风轻拂院中翠竹，林渊收剑归鞘立于廊前望向远方云海，心中早已理清接下来前往北境历练的行止安排。"
        )

        fun foreignParas(tag: String): List<String> = listOf(
            "外书入侵_${tag}：星舰舰桥红色警报骤然拉响，副官大喊反物质引擎即将失控，机甲小队全部退入逃生舱。",
            "外书入侵_${tag}：艾伦快速按下跃迁控制面板上的红色按钮，舷窗之外无数脉冲星辰化作流光急速向后掠过。",
            "外书入侵_${tag}：空间站通讯频道传来地球防卫署紧急密令，要求巡洋舰编队立刻转向小行星带外围展开拦截。",
            "外书入侵_${tag}：舰载光脑倒计时只剩下最后十秒，所有作战人员稳稳握紧操纵杆准备迎战前方虫族母舰阵列。"
        )

        fun makeRecordingValidator(records: MutableList<RecordedCall>): V9CognitiveChapterValidator {
            val analyzer = object : V9ChapterAnalyzer {
                override val thresholds = V9ModelThresholds()
                override fun analyzeChapter(
                    prevTail: String?,
                    paragraphs: List<String>,
                    nextHead: String?,
                    memStyleIn: FloatArray,
                    memPlotIn: FloatArray,
                    maxSeqLen: Int,
                    allowFullResolutionRetry: Boolean
                ): V9ChapterAnalysis {
                    val joined = paragraphs.joinToString("\n")
                    records.add(RecordedCall(paragraphs.firstOrNull().orEmpty(), prevTail, nextHead))
                    return if (joined.contains("外书入侵")) {
                        defaultAnalysis(
                            paraCount = paragraphs.size,
                            styleVec = mainStyle,
                            tttEmbed = mainTtt,
                            soupProb = 0.92f,
                            chapterClass = V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN,
                            rBook = 0.02f,
                            rLocal = 0.08f
                        )
                    } else {
                        defaultAnalysis(
                            paraCount = paragraphs.size,
                            styleVec = mainStyle,
                            tttEmbed = mainTtt,
                            rBook = 0.35f,
                            rLocal = 0.45f
                        )
                    }
                }
            }
            return V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = InMemoryStore())
        }

        // Case 1: isolated WRONG at ch2 must never leak foreign text into ch3/ch4 context.
        val isolatedRecords = ArrayList<RecordedCall>()
        val isolatedValidator = makeRecordingValidator(isolatedRecords)
        val isolatedChapters = listOf(
            storyChapter(0, "第1章", cleanParas(0)),
            storyChapter(1, "第2章", cleanParas(1)),
            storyChapter(2, "第3章 错章", foreignParas("孤立")),
            storyChapter(3, "第4章", cleanParas(3)),
            storyChapter(4, "第5章", cleanParas(4))
        )
        val isolatedRes = isolatedValidator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-iso",
                chapters = isolatedChapters,
                markableChapterIndexes = (0..4).toSet(),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        val isoMarks = isolatedRes.runResult.marks.associateBy { it.chapterIndex }
        assertEquals(V8ChapterMarkState.WRONG, isoMarks.getValue(2).state)
        assertEquals(V8ChapterMarkState.NORMAL, isoMarks.getValue(3).state)
        assertEquals(V8ChapterMarkState.NORMAL, isoMarks.getValue(4).state)
        val ch3Call = isolatedRecords.first { it.firstPara.startsWith("第3章清晨") }
        val ch4Call = isolatedRecords.first { it.firstPara.startsWith("第4章清晨") }
        assertTrue(ch3Call.prevTail?.contains("外书入侵") != true)
        assertTrue(ch3Call.nextHead?.contains("外书入侵") != true)
        assertTrue(ch4Call.prevTail?.contains("外书入侵") != true)

        // Case 2: 5 consecutive WRONG chapters (2..6) -> suppress nextHead on k..k+4 (2..6)
        // and enforce prevTail == null beyond lookback distance 3 (chapters 5..7).
        val clusterRecords = ArrayList<RecordedCall>()
        val clusterValidator = makeRecordingValidator(clusterRecords)
        val clusterChapters = listOf(
            storyChapter(0, "第1章", cleanParas(0)),
            storyChapter(1, "第2章", cleanParas(1)),
            storyChapter(2, "第3章", foreignParas("c2")),
            storyChapter(3, "第4章", foreignParas("c3")),
            storyChapter(4, "第5章", foreignParas("c4")),
            storyChapter(5, "第6章", foreignParas("c5")),
            storyChapter(6, "第7章", foreignParas("c6")),
            storyChapter(7, "第8章", cleanParas(7))
        )
        val clusterRes = clusterValidator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-cluster",
                chapters = clusterChapters,
                markableChapterIndexes = (0..7).toSet(),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        val clsMarks = clusterRes.runResult.marks.associateBy { it.chapterIndex }
        for (idx in 2..6) assertEquals(V8ChapterMarkState.WRONG, clsMarks.getValue(idx).state)
        assertEquals(V8ChapterMarkState.NORMAL, clsMarks.getValue(7).state)

        for (tag in listOf("c2", "c3", "c4", "c5", "c6")) {
            val call = clusterRecords.first { it.firstPara.startsWith("外书入侵_$tag") }
            assertEquals(null, call.nextHead)
            assertTrue(call.prevTail?.contains("外书入侵") != true)
        }
        for (tag in listOf("c5", "c6")) {
            val call = clusterRecords.first { it.firstPara.startsWith("外书入侵_$tag") }
            assertEquals(null, call.prevTail)
        }
        val ch7Call = clusterRecords.first { it.firstPara.startsWith("第7章清晨") }
        assertEquals(null, ch7Call.prevTail)
    }

    @Test
    fun promotingPendingBranchMergesBridgingChapterStyleCentroidAndCountsAllChapters() {
        val store = InMemoryStore()
        val mainStyle = unitVec(0, 1.0f)
        // L2-normalized bridge styleVec: exact cosine 0.90f with mainStyle (indices 0..15), non-zero on ortho indices 16..31.
        val orthoStyle = unitVec(16, 1.0f)
        val bridgeStyle = FloatArray(128) { i ->
            0.90f * mainStyle[i] + kotlin.math.sqrt(1.0f - 0.90f * 0.90f) * orthoStyle[i]
        }
        val mainDelta = FloatArray(128) { i -> if (i < 16) 0.25f else 0f }
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] }
        val bridgeTtt = FloatArray(128) { i -> bridgeStyle[i] + mainDelta[i] }
        val povTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] * 1.15f }

        val analyzer = object : V9ChapterAnalyzer {
            override val thresholds = V9ModelThresholds()
            override fun analyzeChapter(
                prevTail: String?,
                paragraphs: List<String>,
                nextHead: String?,
                memStyleIn: FloatArray,
                memPlotIn: FloatArray,
                maxSeqLen: Int,
                allowFullResolutionRetry: Boolean
            ): V9ChapterAnalysis {
                val joined = paragraphs.joinToString("\n")
                return when {
                    joined.contains("街角茶肆") -> defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = mainStyle,
                        tttEmbed = povTtt,
                        rBook = 0.05f,
                        rLocal = 0.35f
                    )
                    joined.contains("槐树下意外遇上") -> defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = bridgeStyle,
                        tttEmbed = bridgeTtt,
                        rBook = 0.35f,
                        rLocal = 0.45f
                    )
                    else -> defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = mainStyle,
                        tttEmbed = mainTtt,
                        rBook = 0.35f,
                        rLocal = 0.45f
                    )
                }
            }
        }

        val ch0 = storyChapter(
            0, "第1章 入宗",
            listOf(
                "清晨山谷间雾气逐渐散去，林渊背着旧剑匣踏上青云宗外门长长的石阶，石缝里还带着昨夜残留的寒露，山雀在松枝间清脆啼鸣。",
                "苏晴抱剑迎上前来，低声说道长老殿今晨已经正式开启外门试炼，各峰弟子皆已陆续齐聚山门广场，执事正清点名册等待点卯。",
                "两人沿着古松小径缓缓行至偏殿门前，檐下青铜风铃在山风里轻轻摇晃，远处隐约传来晨钟回响，殿内灯火透出温暖微光。",
                "林渊整了整袖口衣襟，从怀中取出青云宗弟子身份木牌，随着人流迈步跨过石阶门槛，心中默默盘算即将开始的剑道考核。"
            )
        )
        val ch1 = storyChapter(
            1, "第2章 试剑",
            listOf(
                "林渊站在青云宗演武场中央，掌心剑意顺着长锋缓缓流转，四周观战的弟子纷纷收声凝神望来，场边记名长老亦微微颔首示意。",
                "苏晴在一旁静观其变，提醒林渊留意对手右路绵密的剑势变化，不可贸然抢攻以免露出破绽，宜先以守代攻摸清虚实。",
                "随着铜锣一声清响，剑光在青石擂台上交错掠过，林渊稳守中宫步步推进，转瞬占住上风，青锋震颤发出清越龙吟。",
                "十余回合之后，对手长剑终于被震偏半寸，林渊收剑抱拳退回原位，四周顿时响起外门弟子赞叹与掌声。"
            )
        )
        val ch2 = storyChapter(
            2, "第3章 远客",
            listOf(
                "天南域边陲荒城之中秋风骤起，韩立披着黑袍独自走入街角茶肆，在靠窗木桌旁拣了位置坐下，随手将斗笠扣在桌面。",
                "茶肆外官道车马往来不绝，韩立皱眉低声问起驿路近况，掌柜连忙躬身答道北面关隘近来盘查极严，似乎出了大事。",
                "韩立拱手谢过掌柜后独自啜了半口热茶，指尖敲着桌面暗自沉吟，决定连夜动身赶往青州驿站一探究竟，绝不可延误时辰。",
                "日落西山时分，他留下一枚碎银结清茶钱，韩立起身推开木门步入苍茫暮色之中，身影很快消失在荒城北门古道尽头。"
            )
        )
        val ch3 = storyChapter(
            3, "第4章 重逢",
            listOf(
                "数日之后，韩立沿古道一路北上抵达青州驿站，竟在庭院槐树下意外遇上了独自赶路的苏晴，两人四目相对均感意外。",
                "苏晴抱拳说道，青云宗如今山雨欲来风云骤起，掌门正四处寻找昔年故交，正是需要同道相助之时，务请一道回山。",
                "韩立点头应道此行原为查探灵脉异变而来，两人顾不上多作寒暄，立即牵马整装同行朝着东方官道疾驰而去。",
                "行至半途山坳，苏晴又取出宗门密信交予韩立细看，韩立阅毕神色愈发凝重，当即加快脚程星夜奔赴青云宗。"
            )
        )

        val validator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = store)
        val res = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-centroid",
                chapters = listOf(ch0, ch1, ch2, ch3),
                markableChapterIndexes = setOf(0, 1, 2, 3),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        assertEquals(4, res.memorySnapshot.confirmedChapterCount)
        assertTrue(res.memorySnapshot.styleCentroid[16] > 0.02f)
    }

    @Test
    fun contiguousContamRunTriggersMidSpliceWhileScatteredProbsDoNot() {
        val mainStyle = unitVec(0, 1.0f)
        val mainDelta = FloatArray(128) { i -> if (i < 16) 0.25f else 0f }
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] }

        fun eightCleanParas(tag: String): List<String> = (1..8).map { idx ->
            "第${tag}节第${idx}段：林渊在青云宗外门竹林专心吐纳练剑，苏晴在一旁观剑指点身法与灵气节奏，松涛阵阵清风徐来。"
        }

        fun makeValidator(probsForCh2: FloatArray): V9CognitiveChapterValidator {
            val analyzer = object : V9ChapterAnalyzer {
                override val thresholds = V9ModelThresholds()
                override fun analyzeChapter(
                    prevTail: String?,
                    paragraphs: List<String>,
                    nextHead: String?,
                    memStyleIn: FloatArray,
                    memPlotIn: FloatArray,
                    maxSeqLen: Int,
                    allowFullResolutionRetry: Boolean
                ): V9ChapterAnalysis {
                    val isTarget = paragraphs.firstOrNull()?.startsWith("第target节") == true
                    val base = defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = mainStyle,
                        tttEmbed = mainTtt,
                        rBook = 0.35f,
                        rLocal = 0.45f
                    )
                    return if (isTarget) base.copy(paraContamProbs = probsForCh2) else base
                }
            }
            return V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = InMemoryStore())
        }

        val anchor0 = storyChapter(0, "第1章", eightCleanParas("a0"))
        val anchor1 = storyChapter(1, "第2章", eightCleanParas("a1"))
        val targetCh = storyChapter(2, "第3章", eightCleanParas("target"))

        // Scattered [0.95, 0.05, 0.95, 0.05, ...]: max contiguous run = 1 < max(2, 8/4)=2 -> NORMAL.
        val scatteredRes = makeValidator(
            floatArrayOf(0.95f, 0.05f, 0.95f, 0.05f, 0.95f, 0.05f, 0.95f, 0.05f)
        ).validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-scattered",
                chapters = listOf(anchor0, anchor1, targetCh),
                markableChapterIndexes = setOf(0, 1, 2),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        assertEquals(
            V8ChapterMarkState.NORMAL,
            scatteredRes.runResult.marks.first { it.chapterIndex == 2 }.state
        )

        // Contiguous tail [..., 0.95, 0.95]: max contiguous run = 2 >= max(2, 8/4)=2 -> WRONG.
        val contiguousRes = makeValidator(
            floatArrayOf(0.05f, 0.05f, 0.05f, 0.05f, 0.05f, 0.05f, 0.95f, 0.95f)
        ).validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-contig",
                chapters = listOf(anchor0, anchor1, targetCh),
                markableChapterIndexes = setOf(0, 1, 2),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        assertEquals(
            V8ChapterMarkState.WRONG,
            contiguousRes.runResult.marks.first { it.chapterIndex == 2 }.state
        )
    }

    @Test
    fun suspendedBranchSuppressesForeignContextLeakageIntoFollowingChapters() {
        val mainStyle = unitVec(0, 1.0f)
        val mainDelta = FloatArray(128) { i -> if (i < 16) 0.25f else 0f }
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] }

        data class RecordedCall(
            val firstPara: String,
            val prevTail: String?,
            val nextHead: String?
        )

        fun cleanParas(idx: Int): List<String> = listOf(
            "第${idx}章清晨山风拂过青云宗山门，林渊背着长剑沿着青石阶梯步步向上行进，晨光透出松林映照演武场石碑。",
            "苏晴在偏殿廊下静候多时，见到林渊到来便取出玉简递上前去，提醒今日内门长老将要查验各峰弟子的剑诀修为。",
            "两人商议完毕便一同踏入静室调息吐纳，灵气顺着周天运转缓缓归入丹田，周遭松涛阵阵伴随着远处钟声悠扬。",
            "午后微风轻拂院中翠竹，林渊收剑归鞘立于廊前望向远方云海，心中早已理清接下来前往北境历练的行止安排。"
        )

        fun softForeignParas(tag: String): List<String> = listOf(
            "暂挂外书_${tag}：星舰舰桥红色警报骤然拉响，副官大喊反物质引擎即将失控，机甲小队全部退入逃生舱。",
            "暂挂外书_${tag}：艾伦快速按下跃迁控制面板上的红色按钮，舷窗之外无数脉冲星辰化作流光急速向后掠过。",
            "暂挂外书_${tag}：空间站通讯频道传来地球防卫署紧急密令，要求巡洋舰编队立刻转向小行星带外围展开拦截。",
            "暂挂外书_${tag}：舰载光脑倒计时只剩下最后十秒，所有作战人员稳稳握紧操纵杆准备迎战前方虫族母舰阵列。"
        )

        val records = ArrayList<RecordedCall>()
        val analyzer = object : V9ChapterAnalyzer {
            override val thresholds = V9ModelThresholds(foreignChapterProbThreshold = 0.95f)
            override fun analyzeChapter(
                prevTail: String?,
                paragraphs: List<String>,
                nextHead: String?,
                memStyleIn: FloatArray,
                memPlotIn: FloatArray,
                maxSeqLen: Int,
                allowFullResolutionRetry: Boolean
            ): V9ChapterAnalysis {
                val joined = paragraphs.joinToString("\n")
                records.add(RecordedCall(paragraphs.firstOrNull().orEmpty(), prevTail, nextHead))
                val base = defaultAnalysis(
                    paraCount = paragraphs.size,
                    styleVec = mainStyle,
                    tttEmbed = mainTtt,
                    rBook = 0.35f,
                    rLocal = 0.45f
                )
                return if (joined.contains("暂挂外书")) {
                    base.copy(chapterProbs = floatArrayOf(0.20f, 0.75f, 0.02f, 0.02f, 0.01f))
                } else {
                    base
                }
            }
        }

        val validator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = InMemoryStore())
        val chapters = listOf(
            storyChapter(0, "第1章", cleanParas(0)),
            storyChapter(1, "第2章", cleanParas(1)),
            storyChapter(2, "第3章", softForeignParas("k2")),
            storyChapter(3, "第4章", softForeignParas("k3")),
            storyChapter(4, "第5章", softForeignParas("k4"))
        )
        val res = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-suspended-isolation",
                chapters = chapters,
                markableChapterIndexes = (0..4).toSet(),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        val marksByIdx = res.runResult.marks.associateBy { it.chapterIndex }
        assertEquals(V8ChapterMarkState.NORMAL, marksByIdx.getValue(0).state)
        assertEquals(V8ChapterMarkState.NORMAL, marksByIdx.getValue(1).state)
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marksByIdx.getValue(2).state)
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, marksByIdx.getValue(3).state)

        val k3Call = records.first { it.firstPara.startsWith("暂挂外书_k3") }
        assertTrue(k3Call.prevTail?.contains("暂挂外书_k2") != true)
        assertEquals(null, k3Call.nextHead)
    }

    @Test
    fun warmStartAnchorsCommitUnderRealUnitSphereTitansLossAndSkipCorruptSoupAnchor() {
        val store = InMemoryStore()
        val mainStyle = unitVec(0, 1.0f)
        val orthogonalTarget = unitVec(64, 1.0f)
        val validator = V9CognitiveChapterValidator(
            analyzer = FakeV9Analyzer(thresholds = V9ModelThresholds(soupProbThreshold = 0.50f)) { paras, _, _ ->
                val joined = paras.joinToString("\n")
                if (joined.contains("防盗碎片汤锚点")) {
                    defaultAnalysis(
                        paraCount = paras.size,
                        styleVec = unitVec(32, 1.0f),
                        tttEmbed = orthogonalTarget,
                        soupProb = 0.99f,
                        chapterClass = V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP,
                        rBook = 0.02f,
                        rLocal = 0.05f
                    )
                } else {
                    defaultAnalysis(
                        paraCount = paras.size,
                        styleVec = mainStyle,
                        tttEmbed = orthogonalTarget,
                        rBook = 0.14f,
                        rLocal = 0.42f
                    )
                }
            },
            memoryStore = store
        )

        val corruptRef = storyChapter(
            0, "第1章 防盗汤",
            listOf(
                "防盗碎片汤锚点：星舰指挥室红色警报忽然拉响，量子反应堆读数持续飙升，舰长急忙下令全员进入逃生舱准备撤离主舰。",
                "防盗碎片汤锚点：御书房外大雪纷飞不止，老太监端着鎏金手炉匆匆步入西偏殿，低声奏报江南粮仓今夜突发大火的紧急军情。",
                "防盗碎片汤锚点：菜市场东门摊位前挤满主妇，老张擦了擦额头汗水称好三条鲜活鲫鱼递给邻居，转身又热情招呼起下位客人。",
                "防盗碎片汤锚点：实验室显微镜下细胞分裂速度异常加快，研究员记录好最后一组光谱曲线后迅速关闭了无菌操作台电源开关。"
            )
        )
        val cleanRefs = (1..4).map { idx ->
            storyChapter(
                idx, "第${idx + 1}章 正常锚点",
                listOf(
                    "第${idx}章清晨山风拂过青云宗山门，林渊背着长剑沿着青石阶梯步步向上行进，晨光透出松林映照演武场古旧石碑。",
                    "苏晴在偏殿廊下静候多时，见到林渊到来便取出玉简递上前去，提醒今日内门长老将要查验各峰弟子的剑诀修为。",
                    "两人商议完毕便一同踏入静室调息吐纳，灵气顺着周天运转缓缓归入丹田，周遭松涛阵阵伴随着远处晨钟回响悠扬。",
                    "午后微风轻拂院中翠竹，林渊收剑归鞘立于廊前望向远方云海，心中早已理清接下来前往青州历练的诸多行止安排。"
                )
            )
        }
        val cleanTarget = storyChapter(
            5, "第6章 场景切换",
            listOf(
                "城南驿馆之中灯火通明，掌柜正俯身柜台细心核对今夜投宿客商名册与行囊清单，伙计忙着端来热茶招呼远道宾客。",
                "窗外细雨绵绵不断打湿青瓦屋檐，街角巡夜更夫敲响三更竹梆沿着湿滑石板路缓缓走过，巷尾灯笼在风中轻轻晃动。",
                "二楼内室茶香袅袅升起，梨花木案几旁摊开着半幅墨迹未干的江南水路舆图，角落铜壶里的泉水正发出细微沸腾声响。",
                "不多时院门发出轻响，一名身披深青蓑衣的年轻信使快步走入檐下抖落雨水，转身便沿着木梯径直登上二楼雅间廊道。"
            )
        )

        val res = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-warm-start",
                chapters = listOf(corruptRef) + cleanRefs + listOf(cleanTarget),
                markableChapterIndexes = setOf(5),
                contextChapterIndexes = setOf(0, 1, 2, 3, 4)
            )
        )

        assertEquals(5, res.memorySnapshot.confirmedChapterCount)
        assertNull(res.memorySnapshot.hippoGraph.nodes.firstOrNull { it.name.contains("防盗碎片汤") })
        val ch5Mark = res.runResult.marks.first { it.chapterIndex == 5 }
        assertEquals(V8ChapterMarkState.NORMAL, ch5Mark.state)
        assertEquals(V9BranchState.MAIN, res.diagnosticsByChapterIndex.getValue(5).branchState)
    }

    @Test
    fun decoupledCutParaIndexAvoidsFalseMidSpliceOnCleanAndTriggersOnStructuralSignal() {
        val mainStyle = unitVec(0, 1.0f)
        val thresholds = V9ModelThresholds(cutProbThreshold = 0.95f, cutLocalizationMinProb = 0.45f)

        val benignCutAnalysis = defaultAnalysis(
            paraCount = 12,
            styleVec = mainStyle,
            tttEmbed = mainStyle,
            cutParaIndex = 6,
            rBook = 0.14f,
            rLocal = 0.42f
        ).copy(
            cutProb = 0.60f,
            chapterProbs = floatArrayOf(0.92f, 0.04f, 0.02f, 0.01f, 0.01f)
        )
        assertFalse(V9CognitiveChapterValidator.isCutTriggeringMidSplice(benignCutAnalysis, thresholds))
        val benignObs = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 10,
            analysis = benignCutAnalysis,
            thresholds = thresholds,
            entities = setOf("路人甲"),
            confirmedChapterCount = 4,
            styleCentroid = mainStyle,
            mainEntities = setOf("林渊")
        )
        assertFalse(benignObs.observation.hasMidSplice)
        assertTrue(benignObs.observation.plotFamiliar)

        val highConfCutButCleanAnalysis = benignCutAnalysis.copy(cutProb = 0.96f)
        assertFalse(V9CognitiveChapterValidator.isCutTriggeringMidSplice(highConfCutButCleanAnalysis, thresholds))

        val highConfCutAnalysis = benignCutAnalysis.copy(
            cutProb = 0.96f,
            chapterProbs = floatArrayOf(0.40f, 0.05f, 0.50f, 0.03f, 0.02f)
        )
        assertTrue(V9CognitiveChapterValidator.isCutTriggeringMidSplice(highConfCutAnalysis, thresholds))
        val spliceObs = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 11,
            analysis = highConfCutAnalysis,
            thresholds = thresholds,
            entities = setOf("艾伦"),
            confirmedChapterCount = 4,
            styleCentroid = mainStyle,
            mainEntities = setOf("林渊")
        )
        assertTrue(spliceObs.observation.hasMidSplice)
    }

    @Test
    fun qualityGateStripsMidChapterPaginationHeadersWhileKeepingCleanStory() {
        val gate = V8ChapterQualityGate()
        val ch = V8ChapterInput(
            index = 5,
            title = "第5章 怀孕了",
            content = """
                第5章怀孕了 (第1/2页)
                一开口，贝琳眼泪忍不住往下掉，她深吸一口气转身走出电梯。
                外头正好有人要用电梯，两扇门缓缓往两边移开，她在众人异样的目光中快步离开医院大厅。
                午后的阳光透过走廊玻璃窗洒在地面上，她的手心却一片冰凉，脑海里乱成一团。
                第5章怀孕了 (第2/2页)
                趴在卫生间吐被黎禾看到了，之后就被她拉着去做了个全面检查，结果比她预想的还要意外。
                黎禾站在办公桌旁递过来一张报告单，神色认真地叮嘱她这几天多注意休息，别再一个人硬撑。
                贝琳握紧手里的纸页沉默良久，窗外车水马龙的喧嚣仿佛瞬间远去，她必须尽快想清楚接下来的打算。
            """.trimIndent()
        )
        val res = gate.inspect(ch)
        assertTrue("Expected pagination-trimmed chapter to remain usableForStory", res.usableForStory)
        assertFalse("Expected 第1/2页 marker stripped", res.cleanText.contains("第1/2页"))
        assertFalse("Expected 第2/2页 marker stripped", res.cleanText.contains("第2/2页"))
        assertTrue("Expected mid-chapter story prose preserved", res.cleanText.contains("黎禾站在办公桌旁"))
    }

    @Test
    fun highConfidenceCleanChapterWithoutEntityOverlapPromotesCleanlyAtCreditWindow() {
        val mainStyle = unitVec(0, 1.0f)
        val mainDelta = FloatArray(128) { i -> if (i < 16) 0.25f else 0f }
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] }
        val moderatelyDriftedTtt = FloatArray(128) { i -> if (i in 16..31) 0.25f else mainTtt[i] }
        val recordedNextHeads = ArrayList<String?>()

        val analyzer = object : V9ChapterAnalyzer {
            override val thresholds = V9ModelThresholds()
            override fun analyzeChapter(
                prevTail: String?,
                paragraphs: List<String>,
                nextHead: String?,
                memStyleIn: FloatArray,
                memPlotIn: FloatArray,
                maxSeqLen: Int,
                allowFullResolutionRetry: Boolean
            ): V9ChapterAnalysis {
                recordedNextHeads.add(nextHead)
                val joined = paragraphs.joinToString("\n")
                return if (joined.contains("陌路角色")) {
                    defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = mainStyle,
                        tttEmbed = moderatelyDriftedTtt,
                        soupProb = 0.02f,
                        styleMatchLogit = 1.6f,
                        rBook = 0.04f,
                        rLocal = 0.42f
                    ).copy(chapterProbs = floatArrayOf(0.96f, 0.01f, 0.01f, 0.01f, 0.01f))
                } else {
                    defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = mainStyle,
                        tttEmbed = mainTtt,
                        soupProb = 0.02f,
                        styleMatchLogit = 2.0f,
                        rBook = 0.35f,
                        rLocal = 0.45f
                    )
                }
            }
        }

        val ch0 = storyChapter(
            0, "第1章",
            listOf(
                "清晨山风拂过青云宗山门石阶，林渊背着旧剑匣沿着松林小径缓缓向上走去，露水打湿了青衫袖口。",
                "苏晴在偏殿廊下静候多时，提醒今日外门长老将要查验各峰弟子剑诀修为，各堂执事正清点名册等待。",
                "两人商议完毕便一同踏入静室调息吐纳，灵气顺着周天缓缓归入丹田，远处山崖间传来阵阵悠长钟声。",
                "午后微风轻拂院中翠竹，林渊收剑归鞘望向远方云海，仔细整理好前往北境历练所需的干粮与丹药行囊。"
            )
        )
        val ch1 = storyChapter(
            1, "第2章",
            listOf(
                "翌日晨光微露之际，林渊沿着后山石径前往藏经阁二楼抄录历代剑谱心法，阁内木架上摆满泛黄竹简。",
                "苏晴随手递来一只青玉茶盏，叮嘱他在离开山门前往北境之前记得再去拜别师叔，免得礼数有所疏漏。",
                "微风掠过檐角青铜风铃，竹林深处隐约传来阵阵清脆钟鸣与山涧流水声，日影在青石阶前缓缓斜移。",
                "傍晚收整完毕之后，两人趁着天边晚霞余晖回到各自住处歇息，默默静候次日清晨启程赴北境的时刻。"
            )
        )
        val cleanNoOverlap = (2..7).map { idx ->
            storyChapter(
                idx, "第${idx + 1}章 远行",
                listOf(
                    "第${idx + 1}章陌路角色顾清风披着蓑衣独自步入江南南城街巷，青石板路在檐下灯笼微光映照下泛起湿润光泽。",
                    "顾清风低声问道近来水路盐运货船为何频频延误，茶寮掌柜叹气答道官府近来盘查极严，客商皆闭口不言。",
                    "夜雨敲打窗棂发出沙沙声响，顾清风收好油纸伞静坐屋角翻阅随身旧账簿，烛火摇曳映出一页页工整墨字。",
                    "天将破晓之际，顾清风起身走向远处渡口，随着一声低沉号角响起，乌篷木船缓缓解缆顺流驶入晨雾之中。"
                )
            )
        }

        // Before reaching creditWindow=5 (Ch 2..5), side-arc chapters remain SUSPENDED_BRANCH / INCONCLUSIVE without polluting MAIN.
        val prefixValidator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = InMemoryStore())
        val prefixRes = prefixValidator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-strong-clean-prefix",
                chapters = listOf(ch0, ch1) + cleanNoOverlap.take(4),
                markableChapterIndexes = (0..5).toSet(),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        assertEquals(2, prefixRes.memorySnapshot.confirmedChapterCount)
        (2..5).forEach { idx ->
            assertEquals(V8ChapterMarkState.INCONCLUSIVE, prefixRes.runResult.marks.first { it.chapterIndex == idx }.state)
            assertEquals(V9BranchState.SUSPENDED_BRANCH, prefixRes.diagnosticsByChapterIndex.getValue(idx).branchState)
        }
        assertFalse(
            prefixRes.memorySnapshot.hippoGraph.nodes.any {
                it.name == "顾清风" && it.state == V9HippoNodeState.MAIN
            }
        )

        // Reaching creditWindow=5 on Ch 6 promotes Ch 2..6 retroactively via clean_side_arc_exempted so Ch 7 lands directly in MAIN.
        recordedNextHeads.clear()
        val validator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = InMemoryStore())
        val res = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-strong-clean",
                chapters = listOf(ch0, ch1) + cleanNoOverlap,
                markableChapterIndexes = (0..7).toSet(),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        assertEquals(8, recordedNextHeads.size)
        val marksByIdx = res.runResult.marks.associateBy { it.chapterIndex }
        (2..7).forEach { idx ->
            assertEquals(V8ChapterMarkState.NORMAL, marksByIdx.getValue(idx).state)
            assertEquals(V9BranchState.MAIN, res.diagnosticsByChapterIndex.getValue(idx).branchState)
        }
        assertTrue(marksByIdx.getValue(6).reasons.any { it.contains("clean_side_arc_exempted") })
        assertTrue(marksByIdx.getValue(7).reasons.any { it.contains("main_confirmed") })
        assertTrue(
            res.memorySnapshot.hippoGraph.nodes.any {
                it.name == "顾清风" && it.state == V9HippoNodeState.MAIN
            }
        )
        assertEquals(8, res.memorySnapshot.confirmedChapterCount)
        assertTrue(res.runResult.needsFutureContextIndexes.isEmpty())
        assertTrue(recordedNextHeads.all { it == null })
    }

    @Test
    fun softForeignChapterSharingGenericEntityIsBlockedFromHippoRagSelfPromotion() {
        val mainStyle = unitVec(0, 1.0f)
        val mainDelta = FloatArray(128) { i -> if (i < 16) 0.25f else 0f }
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] }

        val analyzer = object : V9ChapterAnalyzer {
            override val thresholds = V9ModelThresholds(foreignChapterProbThreshold = 0.98f)
            override fun analyzeChapter(
                prevTail: String?,
                paragraphs: List<String>,
                nextHead: String?,
                memStyleIn: FloatArray,
                memPlotIn: FloatArray,
                maxSeqLen: Int,
                allowFullResolutionRetry: Boolean
            ): V9ChapterAnalysis {
                val joined = paragraphs.joinToString("\n")
                return if (joined.contains("星际软侵入")) {
                    defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = mainStyle,
                        tttEmbed = mainTtt,
                        soupProb = 0.05f,
                        styleMatchLogit = 2.0f,
                        rBook = 0.05f,
                        rLocal = 0.42f
                    ).copy(chapterProbs = floatArrayOf(0.02f, 0.95f, 0.01f, 0.01f, 0.01f))
                } else {
                    defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = mainStyle,
                        tttEmbed = mainTtt,
                        soupProb = 0.02f,
                        styleMatchLogit = 2.0f,
                        rBook = 0.35f,
                        rLocal = 0.45f
                    )
                }
            }
        }

        val ch0 = storyChapter(
            0, "第1章",
            listOf(
                "第1章清晨山谷间雾气逐渐散去，林渊背着旧剑匣踏上青云宗外门石阶，山雀在松枝间清脆啼鸣。",
                "苏晴抱剑迎上前来，提醒大长老说道今晨长老殿已经开启外门试炼，各峰弟子皆已齐聚山门广场听候点卯。",
                "两人沿着古松小径缓缓行至偏殿门前，檐下青铜风铃在山风里轻轻摇晃，远处隐约传来晨钟回响悠扬。",
                "林渊整了整袖口衣襟，从怀中取出青云宗弟子身份木牌跨过门槛，心中默默盘算即将开始的剑道考核。"
            )
        )
        val ch1 = storyChapter(
            1, "第2章",
            listOf(
                "第2章翌日晨光微露之际，林渊站在青云宗演武场中央静候考核，场边大长老说道弟子须以守代攻稳住根基。",
                "苏晴在长老殿外廊下静观其变，低声叮嘱林渊留意对手右路绵密的剑势变化，不可贸然抢攻以免露出破绽。",
                "随着铜锣一声清响，剑光在青石擂台上交错掠过，林渊稳守中宫步步推进，青锋震颤发出清越龙吟声。",
                "十余回合之后，对手长剑终于被震偏半寸，林渊收剑抱拳退回原位，四周顿时响起外门弟子赞叹掌声。"
            )
        )
        val softForeignChapters = (2..3).map { idx ->
            storyChapter(
                idx, "第${idx + 1}章 星港",
                listOf(
                    "星际软侵入第${idx + 1}章：反物质反应堆轰鸣不止，舰长克劳德说道巡洋舰护盾仅剩三成，先退回长老殿轨道港整修。",
                    "克劳德盯着全息星图皱眉沉吟，舰队大长老说道虫族母舰已经封锁跃迁航道，所有机甲编队立刻开启隐形力场。",
                    "指挥舱内警报光束不住闪烁，副官连忙将跃迁坐标输入主控光脑，舷窗外无数脉冲星辰化作流光急速掠过。",
                    "片刻之后主炮矩阵完成充能，克劳德握紧操纵杆下令全舰转向小行星带外围，准备迎接下一轮高能粒子冲击。"
                )
            )
        }

        val validator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = InMemoryStore())
        val res = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-soft-foreign-generic",
                chapters = listOf(ch0, ch1) + softForeignChapters,
                markableChapterIndexes = (0..3).toSet(),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        val marks = res.runResult.marks.associateBy { it.chapterIndex }
        assertEquals(V8ChapterMarkState.NORMAL, marks.getValue(0).state)
        assertEquals(V8ChapterMarkState.NORMAL, marks.getValue(1).state)
        (2..3).forEach { idx ->
            assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(idx).state)
            assertEquals(V9BranchState.SUSPENDED_BRANCH, res.diagnosticsByChapterIndex.getValue(idx).branchState)
        }
        assertEquals(2, res.memorySnapshot.confirmedChapterCount)
        assertTrue(res.memorySnapshot.hippoGraph.nodes.none { it.name.contains("克劳德") })
    }

    @Test
    fun twoConsecutiveStrongTailAnomalyChaptersFastTripToCircuitBroken() {
        val mainStyle = unitVec(0, 1.0f)
        val mainDelta = FloatArray(128) { i -> if (i < 16) 0.25f else 0f }
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] }

        val analyzer = object : V9ChapterAnalyzer {
            override val thresholds = V9ModelThresholds(foreignChapterProbThreshold = 0.98f)
            override fun analyzeChapter(
                prevTail: String?,
                paragraphs: List<String>,
                nextHead: String?,
                memStyleIn: FloatArray,
                memPlotIn: FloatArray,
                maxSeqLen: Int,
                allowFullResolutionRetry: Boolean
            ): V9ChapterAnalysis {
                val joined = paragraphs.joinToString("\n")
                return if (joined.contains("强尾异常")) {
                    defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = mainStyle,
                        tttEmbed = mainTtt,
                        soupProb = 0.25f,
                        styleMatchLogit = 2.0f,
                        rBook = 0.04f,
                        rLocal = 0.40f
                    ).copy(chapterProbs = floatArrayOf(0.03f, 0.90f, 0.02f, 0.02f, 0.03f))
                } else {
                    defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = mainStyle,
                        tttEmbed = mainTtt,
                        soupProb = 0.02f,
                        styleMatchLogit = 2.0f,
                        rBook = 0.35f,
                        rLocal = 0.45f
                    )
                }
            }
        }

        val anchors = (0..1).map { idx ->
            storyChapter(
                idx, "第${idx + 1}章",
                listOf(
                    "第${idx + 1}章清晨山风拂过青云宗山门，林渊背着旧剑匣沿着青石阶梯缓步上行，松林间晨雾淡淡散开。",
                    "苏晴在偏殿廊下静候多时，提醒今日外门长老将要查验各峰弟子剑诀修为，各堂执事正清点名册等待。",
                    "两人商议完毕便一同踏入静室调息吐纳，灵气顺着周天缓缓归入丹田，远处山崖间传来阵阵悠长钟声。",
                    "午后微风轻拂院中翠竹，林渊收剑归鞘望向远方云海，仔细整理好前往北境历练所需的干粮与丹药行囊。"
                )
            )
        }
        val strongTailChapters = (2..3).map { idx ->
            storyChapter(
                idx, "第${idx + 1}章 异界",
                listOf(
                    "强尾异常第${idx + 1}章：霓虹暴雨倾盆而下，雇佣兵艾伦检查着手中的脉冲步枪弹匣，独自穿过废弃地铁站台。",
                    "地下黑市全息广告牌不停闪烁，机械义肢商贩压低嗓音向他兜售来历不明的军用级神经芯片与解码器。",
                    "艾伦扫视街角巡逻的无人机阵列，悄然拉高风衣领口拐入潮湿巷道，准备按约定时间联络地下黑客小队。",
                    "午夜钟声敲响之际，整座摩天大楼外墙玻璃同时亮起红色系统警报，轨道防空炮台缓缓转向夜空深处。"
                )
            )
        }

        val validator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = InMemoryStore())
        val res = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-fast-trip",
                chapters = anchors + strongTailChapters,
                markableChapterIndexes = (0..3).toSet(),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        val marks = res.runResult.marks.associateBy { it.chapterIndex }
        assertEquals(V8ChapterMarkState.NORMAL, marks.getValue(0).state)
        assertEquals(V8ChapterMarkState.NORMAL, marks.getValue(1).state)
        (2..3).forEach { idx ->
            assertEquals(V8ChapterMarkState.WRONG, marks.getValue(idx).state)
            assertEquals(V9BranchState.CIRCUIT_BROKEN, res.diagnosticsByChapterIndex.getValue(idx).branchState)
            assertTrue(marks.getValue(idx).reasons.any { it.contains("consecutive_anomaly_fast_trip") })
        }
        assertEquals(2, res.memorySnapshot.confirmedChapterCount)
    }

    @Test
    fun lowAnomalySuspendedTailAfterCleanGuardStaysInconclusiveWithoutTailUpgrade() {
        val mainStyle = unitVec(0, 1.0f)
        val mainDelta = FloatArray(128) { i -> if (i < 16) 0.25f else 0f }
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] }
        val povTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] * 1.15f }

        val analyzer = FakeV9Analyzer { paras, _, _ ->
            val joined = paras.joinToString("\n")
            if (joined.contains("天南域荒城")) {
                defaultAnalysis(
                    paraCount = paras.size,
                    styleVec = mainStyle,
                    tttEmbed = povTtt,
                    soupProb = 0.02f,
                    styleMatchLogit = 1.6f,
                    rBook = 0.04f,
                    rLocal = 0.42f
                ).copy(chapterProbs = floatArrayOf(0.94f, 0.02f, 0.01f, 0.01f, 0.02f))
            } else {
                defaultAnalysis(
                    paraCount = paras.size,
                    styleVec = mainStyle,
                    tttEmbed = mainTtt,
                    soupProb = 0.02f,
                    styleMatchLogit = 2.0f,
                    rBook = 0.35f,
                    rLocal = 0.45f
                )
            }
        }

        val cleanChapters = (0..7).map { idx ->
            storyChapter(
                idx, "第${idx + 1}章 正文",
                listOf(
                    "第${idx + 1}章清晨山谷间雾气逐渐散去，林渊背着旧剑匣踏上青云宗外门石阶，山雀在松枝间清脆啼鸣。",
                    "苏晴抱剑迎上前来，低声说道长老殿今晨已经正式开启外门试炼，各峰弟子皆已齐聚山门广场听候点卯。",
                    "两人沿着古松小径缓缓行至偏殿门前，檐下青铜风铃在山风里轻轻摇晃，远处隐约传来晨钟回响悠扬。",
                    "林渊整了整袖口衣襟，从怀中取出青云宗弟子身份木牌跨过门槛，心中默默盘算即将开始的剑道考核。"
                )
            )
        }
        val povTail = (8..10).map { idx ->
            storyChapter(
                idx, "第${idx + 1}章 远客",
                listOf(
                    "天南域荒城第${idx + 1}章秋风骤起，韩立披着黑袍独自走入街角茶肆，在靠窗木桌旁拣了个静僻位置坐下。",
                    "茶肆外官道车马往来不绝，韩立皱眉低声问起驿路近况，掌柜连忙躬身答道北面关隘近来盘查极严。",
                    "韩立拱手谢过掌柜后独自啜了半口热茶，指尖敲着桌面暗自沉吟，决定连夜赶往青州驿站一探究竟。",
                    "日落西山时分他留下一枚碎银结清茶钱，起身推开木门步入苍茫暮色之中，身影很快消失在古道尽头。"
                )
            )
        }

        val validator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = InMemoryStore())
        val res = validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-clean-pov-tail",
                chapters = cleanChapters + povTail,
                markableChapterIndexes = (0..10).toSet(),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        val marks = res.runResult.marks.associateBy { it.chapterIndex }
        (0..7).forEach { idx ->
            assertEquals(V8ChapterMarkState.NORMAL, marks.getValue(idx).state)
            assertEquals(V9BranchState.MAIN, res.diagnosticsByChapterIndex.getValue(idx).branchState)
        }
        (8..10).forEach { idx ->
            assertEquals(V8ChapterMarkState.INCONCLUSIVE, marks.getValue(idx).state)
            assertEquals(V9BranchState.SUSPENDED_BRANCH, res.diagnosticsByChapterIndex.getValue(idx).branchState)
            assertTrue(marks.getValue(idx).reasons.any { it.contains("type=${V8PsbmtType.NONE}") })
        }
        assertEquals(8, res.memorySnapshot.confirmedChapterCount)
    }

    @Test
    fun strictContiguousPrevTailSuppressesContextWhenPrecedingChapterMissingOrBad() {
        val mainStyle = unitVec(0, 1.0f)
        val mainDelta = FloatArray(128) { i -> if (i < 16) 0.25f else 0f }
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] }
        val prevTailByFirstPara = LinkedHashMap<String, String?>()

        val analyzer = object : V9ChapterAnalyzer {
            override val thresholds = V9ModelThresholds()
            override fun analyzeChapter(
                prevTail: String?,
                paragraphs: List<String>,
                nextHead: String?,
                memStyleIn: FloatArray,
                memPlotIn: FloatArray,
                maxSeqLen: Int,
                allowFullResolutionRetry: Boolean
            ): V9ChapterAnalysis {
                prevTailByFirstPara[paragraphs.first()] = prevTail
                return defaultAnalysis(
                    paraCount = paragraphs.size,
                    styleVec = mainStyle,
                    tttEmbed = mainTtt,
                    rBook = 0.35f,
                    rLocal = 0.45f
                )
            }
        }

        fun cleanAt(idx: Int) = storyChapter(
            idx, "第${idx + 1}章",
            listOf(
                "第${idx}章标志：清晨山风拂过青云宗山门，林渊背着旧剑匣沿着青石阶梯缓步上行，松林间晨雾淡淡散开。",
                "苏晴在偏殿廊下静候多时，提醒今日外门长老将要查验各峰弟子剑诀修为，各堂执事正清点名册等待。",
                "两人商议完毕便一同踏入静室调息吐纳，灵气顺着周天缓缓归入丹田，远处山崖间传来阵阵悠长钟声。",
                "午后微风轻拂院中翠竹，林渊收剑归鞘望向远方云海，仔细整理好前往北境历练所需的干粮与丹药行囊。"
            )
        )

        // Missing chapter 3 between 2 and 4 -> ch 4 must receive prevTail = null (strict index == 1 contiguity).
        val validator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = InMemoryStore())
        validator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-strict-prevtail",
                chapters = listOf(cleanAt(0), cleanAt(1), cleanAt(2), cleanAt(4), cleanAt(5)),
                markableChapterIndexes = setOf(0, 1, 2, 4, 5),
                contextChapterIndexes = setOf(0, 1)
            )
        )

        assertNotNull(prevTailByFirstPara.entries.first { it.key.startsWith("第2章标志") }.value)
        assertNull(prevTailByFirstPara.entries.first { it.key.startsWith("第4章标志") }.value)
        assertNotNull(prevTailByFirstPara.entries.first { it.key.startsWith("第5章标志") }.value)
    }

    @Test
    fun coldStartForeignDiscontinuityAndBorderlineSoupStyleGuardBehaveConsistently() {
        val mainStyle = unitVec(0, 1.0f)
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + if (i < 16) 0.25f else 0f }
        val thresholds = V9ModelThresholds(
            soupProbThreshold = 0.75f,
            soupUnconditionalThreshold = 0.92f,
            soupStyleCorroborationMaxMatch = 0.65f,
            foreignChapterProbThreshold = 0.90f
        )

        // 1. Cold-start discontinuity: wholeForeign=0.42 + meanLocalProbe=0.08 (<0.115) fails stylePasses.
        val coldDiscontinuity = defaultAnalysis(
            paraCount = 4,
            styleVec = mainStyle,
            tttEmbed = mainTtt,
            soupProb = 0.05f,
            rBook = 0.02f,
            rLocal = 0.08f
        ).copy(chapterProbs = floatArrayOf(0.50f, 0.42f, 0.04f, 0.02f, 0.02f))
        val coldEval = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 0,
            analysis = coldDiscontinuity,
            thresholds = thresholds,
            entities = setOf("陌生角色"),
            confirmedChapterCount = 0,
            styleCentroid = FloatArray(128),
            mainEntities = emptySet()
        )
        assertFalse(coldEval.observation.stylePasses)
        assertTrue(coldEval.hardFailureWithoutTitans)

        // 2. Borderline soup (0.85 in [0.75, 0.92)) with strong style match (sigmoid(1.5) ~= 0.818 >= 0.65):
        //    soupLow stays true; main-entity overlap keeps it MAIN, no overlap suspends safely.
        val borderlineSoupAnalysis = defaultAnalysis(
            paraCount = 4,
            styleVec = mainStyle,
            tttEmbed = mainTtt,
            soupProb = 0.85f,
            styleMatchLogit = 1.5f,
            rBook = 0.05f,
            rLocal = 0.40f
        ).copy(chapterProbs = floatArrayOf(0.82f, 0.05f, 0.03f, 0.08f, 0.02f))
        val overlapEval = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 5,
            analysis = borderlineSoupAnalysis,
            thresholds = thresholds,
            entities = setOf("林渊"),
            confirmedChapterCount = 3,
            styleCentroid = mainStyle,
            mainEntities = setOf("林渊")
        )
        assertTrue(overlapEval.observation.soupLow)
        assertTrue(overlapEval.observation.plotFamiliar)

        val noOverlapEval = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 5,
            analysis = borderlineSoupAnalysis,
            thresholds = thresholds,
            entities = setOf("路人乙"),
            confirmedChapterCount = 3,
            styleCentroid = mainStyle,
            mainEntities = setOf("林渊")
        )
        assertTrue(noOverlapEval.observation.soupLow)
        assertFalse(noOverlapEval.observation.plotFamiliar)

        // 3. Unconditional soup (>= 0.92) still fails soupLow despite high styleMatch!
        val unconditionalSoupAnalysis = borderlineSoupAnalysis.copy(soupProb = 0.94f)
        val unconditionalEval = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 6,
            analysis = unconditionalSoupAnalysis,
            thresholds = thresholds,
            entities = setOf("林渊"),
            confirmedChapterCount = 3,
            styleCentroid = mainStyle,
            mainEntities = setOf("林渊")
        )
        assertFalse(unconditionalEval.observation.soupLow)
    }

    @Test
    fun emitsV9NativeSequentialMarksWithoutV8TailBoundaryUpgradeAndScreensCorruptWarmStartAnchors() {
        val mainStyle = unitVec(0, 1.0f)
        val mainDelta = FloatArray(128) { i -> if (i < 16) 0.25f else 0f }
        val mainTtt = FloatArray(128) { i -> mainStyle[i] + mainDelta[i] }

        val analyzer = object : V9ChapterAnalyzer {
            override val thresholds = V9ModelThresholds(foreignChapterProbThreshold = 0.90f)
            override fun analyzeChapter(
                prevTail: String?,
                paragraphs: List<String>,
                nextHead: String?,
                memStyleIn: FloatArray,
                memPlotIn: FloatArray,
                maxSeqLen: Int,
                allowFullResolutionRetry: Boolean
            ): V9ChapterAnalysis {
                val joined = paragraphs.joinToString("\n")
                return when {
                    joined.contains("暖启混接锚点") -> defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = mainStyle,
                        tttEmbed = mainTtt,
                        cutParaIndex = 2,
                        contamFromPara = 2,
                        chapterClass = V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE,
                        rBook = 0.05f,
                        rLocal = 0.35f
                    )
                    joined.contains("暖启纯外书锚点") -> defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = mainStyle,
                        tttEmbed = mainTtt,
                        rBook = 0.05f,
                        rLocal = 0.35f
                    ).copy(chapterProbs = floatArrayOf(0.01f, 0.96f, 0.01f, 0.01f, 0.01f))
                    joined.contains("疑似坏尾侧线") -> defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = mainStyle,
                        tttEmbed = mainTtt,
                        soupProb = 0.05f,
                        styleMatchLogit = 1.2f,
                        rBook = 0.04f,
                        rLocal = 0.40f
                    ).copy(chapterProbs = floatArrayOf(0.50f, 0.40f, 0.04f, 0.03f, 0.03f))
                    else -> defaultAnalysis(
                        paraCount = paragraphs.size,
                        styleVec = mainStyle,
                        tttEmbed = mainTtt,
                        rBook = 0.35f,
                        rLocal = 0.45f
                    )
                }
            }
        }

        fun cleanAt(idx: Int) = storyChapter(
            idx, "第${idx + 1}章",
            listOf(
                "第${idx + 1}章清晨山谷间雾气逐渐散去，林渊背着旧剑匣踏上青云宗外门石阶，山雀在松枝间清脆啼鸣。",
                "苏晴抱剑迎上前来，低声说道长老殿今晨已经正式开启外门试炼，各峰弟子皆已齐聚山门广场听候点卯。",
                "两人沿着古松小径缓缓行至偏殿门前，檐下青铜风铃在山风里轻轻摇晃，远处隐约传来晨钟回响悠扬。",
                "林渊整了整袖口衣襟，从怀中取出青云宗弟子身份木牌跨过门槛，心中默默盘算即将开始的剑道考核。"
            )
        )

        val badWarmAnchor1 = storyChapter(
            1, "第2章 坏锚点1",
            listOf(
                "暖启混接锚点：清晨林渊走入青云宗竹林，雾气缭绕在青石板路四周显得分外宁静祥和。",
                "苏晴随手递来一只玉简，嘱咐他认真准备即将开始的宗门比试不可有任何疏忽懈怠。",
                "赛博警报突然响彻轨道舱，星际陆战队队员全员启动电磁脉冲武器准备拦截来袭敌舰。",
                "人工智能主机倒计时只剩五秒，整个空间站防御矩阵瞬间切换为红色战备应急模式。"
            )
        )
        val badWarmAnchor2 = storyChapter(
            2, "第3章 坏锚点2",
            listOf(
                "暖启纯外书锚点：华尔街投行高管查理推开玻璃会议室大门，大屏幕上标普指数正在剧烈波动。",
                "助理抱着一摞并购重组协议快步跟进，汇报欧洲半导体供应链最新季度的资本支出预期。",
                "查理端起意式浓缩咖啡俯瞰曼哈顿车流，决定下午三点前敲定跨境基金的对冲交易策略。",
                "夜幕降临之际，私人飞机已经停在纽瓦克机场跑道旁等待随时起飞前往伦敦金融城。"
            )
        )
        val suspectTail = (9..11).map { idx ->
            storyChapter(
                idx, "第${idx + 1}章 尾声",
                listOf(
                    "疑似坏尾侧线第${idx + 1}章：大漠孤城黄沙漫卷，游侠萧寒牵着瘦马缓步走过荒废城门石阶，寒风吹得衣袂猎猎作响。",
                    "城中酒肆掌柜擦拭着旧铜壶低声叹气，说道近来南北商路中断已经许久未见往来客商，街巷之间显得冷清萧条。",
                    "萧寒拣了角落木桌坐下歇息，借着微弱油灯细细擦拭长刀刃口上的斑驳沙尘与旧日缺口，仔细留意门外动静。",
                    "深夜北风呼啸掠过残破城垛，他起身拢紧披风留下一枚银钱，决定天亮之前便动身赶往西面黑水河谷查探消息。"
                )
            )
        }

        // First verify warm-start screening skips mid-splice & whole-foreign anchors once confirmedCount > 0.
        val warmValidator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = InMemoryStore())
        val warmRes = warmValidator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-warm-screen",
                chapters = listOf(cleanAt(0), badWarmAnchor1, badWarmAnchor2, cleanAt(3)),
                markableChapterIndexes = setOf(3),
                contextChapterIndexes = setOf(0, 1, 2)
            )
        )
        assertEquals(2, warmRes.memorySnapshot.confirmedChapterCount)

        // Second verify V9-native marks == planningMarks (no V8TailBoundarySelector tail upgrade of POSSIBLE_TAIL_CLUSTER).
        val cleanGuard = (0..8).map { cleanAt(it) }
        val nativeValidator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = InMemoryStore())
        val nativeRes = nativeValidator.validateCognitive(
            V8SourceRunRequest(
                title = "青云剑途",
                author = "测试作者",
                sourceKey = "src-native-marks",
                chapters = cleanGuard + suspectTail,
                markableChapterIndexes = (0..11).toSet(),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        assertEquals(nativeRes.runResult.planningMarks, nativeRes.runResult.marks)
        val marksByIdx = nativeRes.runResult.marks.associateBy { it.chapterIndex }
        (9..11).forEach { idx ->
            assertEquals(V8ChapterMarkState.INCONCLUSIVE, marksByIdx.getValue(idx).state)
            assertTrue(marksByIdx.getValue(idx).reasons.any { it.contains("POSSIBLE_TAIL_CLUSTER") })
        }
    }

    @Test
    fun calibratedJointForeignColdStartAndCutRelaxationThresholdsApplyCleanly() {
        val mainStyle = unitVec(0, 1.0f)
        val lowCosStyle = unitVec(32, 1.0f)
        val calibrated = V9ModelThresholds(
            cutProbThreshold = 0.70f,
            cutLocalizationMinProb = 0.45f,
            jointForeignProbThreshold = 0.85f,
            jointForeignMaxStyleMatch = 0.25f,
            jointForeignMaxStyleCos = 0.25f,
            jointForeignMaxCleanProb = 0.10f,
            coldStartForeignProbThreshold = 0.65f,
            coldStartMaxCleanProb = 0.30f,
            coldStartLocalProbeMin = 0.0f
        )

        // 1. Calibrated jointStyleForeignFailure triggers even below 0.92.
        val jointForeign = defaultAnalysis(
            paraCount = 6,
            styleVec = lowCosStyle,
            tttEmbed = lowCosStyle,
            styleMatchLogit = -1.5f,
            rBook = 0.02f,
            rLocal = 0.20f
        ).copy(chapterProbs = floatArrayOf(0.06f, 0.87f, 0.03f, 0.02f, 0.02f))
        val jointEval = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 8,
            analysis = jointForeign,
            thresholds = calibrated,
            entities = setOf("异书人物"),
            confirmedChapterCount = 4,
            styleCentroid = mainStyle,
            mainEntities = setOf("林渊")
        )
        assertFalse(jointEval.observation.stylePasses)

        // 2. Calibrated coldStartLocalProbeMin=0f prevents false alarm at wf=0.42, rLocal=0.08,
        //    while coldStartForeignProbThreshold=0.65 + cp0<0.30 still catches real cold-start foreign.
        val mildCleanCold = defaultAnalysis(
            paraCount = 6,
            styleVec = mainStyle,
            tttEmbed = mainStyle,
            rBook = 0.02f,
            rLocal = 0.08f
        ).copy(chapterProbs = floatArrayOf(0.50f, 0.42f, 0.04f, 0.02f, 0.02f))
        val mildColdEval = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 800,
            analysis = mildCleanCold,
            thresholds = calibrated,
            entities = setOf("林渊"),
            confirmedChapterCount = 0,
            styleCentroid = FloatArray(128),
            mainEntities = emptySet()
        )
        assertTrue(mildColdEval.observation.stylePasses)

        val strongColdForeign = mildCleanCold.copy(
            chapterProbs = floatArrayOf(0.22f, 0.68f, 0.05f, 0.03f, 0.02f)
        )
        val strongColdEval = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 800,
            analysis = strongColdForeign,
            thresholds = calibrated,
            entities = setOf("外书主角"),
            confirmedChapterCount = 0,
            styleCentroid = FloatArray(128),
            mainEntities = emptySet()
        )
        assertFalse(strongColdEval.observation.stylePasses)

        // 3. Relaxed 0.55f / 0.25f isCutTriggeringMidSplice catches structural=0.27 with cp0=0.52.
        val relaxedCut = defaultAnalysis(
            paraCount = 12,
            styleVec = mainStyle,
            tttEmbed = mainStyle,
            cutParaIndex = 5,
            rBook = 0.12f,
            rLocal = 0.30f
        ).copy(
            cutProb = 0.75f,
            chapterProbs = floatArrayOf(0.52f, 0.17f, 0.24f, 0.03f, 0.04f)
        )
        assertTrue(V9CognitiveChapterValidator.isCutTriggeringMidSplice(relaxedCut, calibrated))
    }

    @Test
    fun foreignLogOddsThresholdsSeparateHighRatioForeignFromUncertainBorderline() {
        val mainStyle = unitVec(0, 1.0f)
        val thresholds = V9ModelThresholds(
            foreignChapterProbThreshold = 0.97f,
            storyAnomalyProbThreshold = 1.0f,
            styleCosineThreshold = -0.25f,
            styleMatchProbThreshold = 0.05f,
            coldStartForeignProbThreshold = 0.98f,
            coldStartMaxCleanProb = 0.05f,
            coldStartLocalProbeMin = 0.0f,
            foreignLogOddsThreshold = 4.5f,
            coldStartForeignLogOddsThreshold = 4.0f
        )

        // (a) Warm-start: cp1=0.88, cp0=0.005 (logOdds=5.17 >= 4.5) -> fails; cp1=0.88, cp0=0.05 (logOdds=2.87) -> passes.
        val warmSharpForeign = defaultAnalysis(
            paraCount = 6,
            styleVec = mainStyle,
            tttEmbed = mainStyle,
            styleMatchLogit = 1.0f,
            rBook = 0.25f,
            rLocal = 0.35f
        ).copy(chapterProbs = floatArrayOf(0.005f, 0.88f, 0.05f, 0.03f, 0.035f))
        val warmSharpEval = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 10,
            analysis = warmSharpForeign,
            thresholds = thresholds,
            entities = setOf("陌生角色"),
            confirmedChapterCount = 4,
            styleCentroid = mainStyle,
            mainEntities = setOf("林渊")
        )
        assertFalse(warmSharpEval.observation.stylePasses)

        val warmBorderline = warmSharpForeign.copy(
            chapterProbs = floatArrayOf(0.05f, 0.88f, 0.03f, 0.02f, 0.02f)
        )
        val warmBorderlineEval = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 10,
            analysis = warmBorderline,
            thresholds = thresholds,
            entities = setOf("林渊"),
            confirmedChapterCount = 4,
            styleCentroid = mainStyle,
            mainEntities = setOf("林渊")
        )
        assertTrue(warmBorderlineEval.observation.stylePasses)

        // (b) Cold-start: cp1=0.72, cp0=0.008 (logOdds=4.50 >= 4.0) -> fails; cp1=0.72, cp0=0.10 (logOdds=1.97) -> passes.
        val coldSharpForeign = warmSharpForeign.copy(
            chapterProbs = floatArrayOf(0.008f, 0.72f, 0.12f, 0.08f, 0.072f)
        )
        val coldSharpEval = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 800,
            analysis = coldSharpForeign,
            thresholds = thresholds,
            entities = setOf("陌生角色"),
            confirmedChapterCount = 0,
            styleCentroid = FloatArray(128),
            mainEntities = emptySet()
        )
        assertFalse(coldSharpEval.observation.stylePasses)

        val coldBorderline = coldSharpForeign.copy(
            chapterProbs = floatArrayOf(0.10f, 0.72f, 0.10f, 0.05f, 0.03f)
        )
        val coldBorderlineEval = V9CognitiveChapterValidator.evaluateSingleChapterObservation(
            chapterIndex = 800,
            analysis = coldBorderline,
            thresholds = thresholds,
            entities = setOf("林渊"),
            confirmedChapterCount = 0,
            styleCentroid = FloatArray(128),
            mainEntities = emptySet()
        )
        assertTrue(coldBorderlineEval.observation.stylePasses)
    }

    @Test
    fun cleanBaselineSnapshotOverrideStaysReadOnlyAndUnpersisted() {
        val store = InMemoryStore()
        val mainStyle = unitVec(0)
        val foreignStyle = unitVec(64)
        val analyzer = FakeV9Analyzer { paragraphs, _, _ ->
            val joined = paragraphs.joinToString("\n")
            if (joined.contains("外书")) {
                defaultAnalysis(
                    paraCount = paragraphs.size,
                    styleVec = foreignStyle,
                    tttEmbed = foreignStyle,
                    chapterClass = V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN,
                    styleMatchLogit = -3.0f,
                    rBook = 0.02f,
                    rLocal = 0.05f
                )
            } else {
                defaultAnalysis(
                    paraCount = paragraphs.size,
                    styleVec = mainStyle,
                    tttEmbed = mainStyle,
                    chapterClass = V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS,
                    styleMatchLogit = 2.5f,
                    rBook = 0.35f,
                    rLocal = 0.45f
                )
            }
        }
        fun cleanBody(idx: Int): String = (1..6).joinToString("\n") { p ->
            "林渊提着青钢剑沿着青云宗山道缓步前行，第${idx + 1}章第${p}段苏晴在石阶旁查看古老护山剑纹灵光与灵阵流转，松风阵阵吹过山谷显得格外宁静。"
        }
        fun foreignBody(idx: Int): String = (1..6).joinToString("\n") { p ->
            "外书主角驾驶装甲机甲冲出空间站泊位，第${idx + 1}章第${p}段电磁脉冲枪与等离子主炮在星际战场上激烈交火，指挥官冷声下达跃迁撤离指令。"
        }
        val validator = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = store)
        val baselineChapters = listOf(
            V8ChapterInput(0, "第1章", cleanBody(0)),
            V8ChapterInput(1, "第2章", cleanBody(1))
        )
        val baselineReq = V8SourceRunRequest(
            title = "快照隔离测试",
            author = "作者甲",
            sourceKey = "源A@https://a.example",
            chapters = baselineChapters,
            markableChapterIndexes = emptySet(),
            contextChapterIndexes = setOf(0, 1)
        )
        val baselineRes = validator.validateCognitive(
            request = baselineReq,
            initialSnapshotOverride = V9BookMemorySnapshot.empty(),
            persistSnapshotOverride = true
        )
        val frozen = baselineRes.memorySnapshot.deepCopy()
        val frozenBytesBefore = frozen.toBytes()
        val persistedBefore = store.data.toMap()

        val probeReq = V8SourceRunRequest(
            title = "快照隔离测试",
            author = "作者甲",
            sourceKey = "源A@https://a.example",
            chapters = listOf(
                V8ChapterInput(50, "第51章", cleanBody(50)),
                V8ChapterInput(51, "第52章", foreignBody(51))
            ),
            markableChapterIndexes = setOf(50, 51),
            contextChapterIndexes = emptySet()
        )
        val probeRes = validator.validateCognitive(
            request = probeReq,
            initialSnapshotOverride = frozen,
            persistSnapshotOverride = false
        )
        assertEquals(V8ChapterMarkState.NORMAL, probeRes.runResult.marks.first { it.chapterIndex == 50 }.state)
        assertEquals(V8ChapterMarkState.WRONG, probeRes.runResult.marks.first { it.chapterIndex == 51 }.state)
        assertTrue(
            "Caller's frozen snapshot must remain byte-for-byte unchanged",
            frozenBytesBefore.contentEquals(frozen.toBytes())
        )
        assertEquals("persistSnapshotOverride=false must not touch memoryStore", persistedBefore, store.data)
    }
}
