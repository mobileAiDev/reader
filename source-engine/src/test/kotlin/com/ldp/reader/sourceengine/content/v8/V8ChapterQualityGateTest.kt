package com.ldp.reader.sourceengine.content.v8

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V8ChapterQualityGateTest {
    private val gate = V8ChapterQualityGate()

    @Test
    fun treatsCalendarDateLogsAndAuthorRevisionNoticesAsNonStoryWhileKeepingDotNumberedChapters() {
        val revisionBody = (
            "今天修改进度是496-519章，修正几处人物背景与前期伏笔，明天继续调整下一卷节奏。\n" +
                "这段剧情里之前写得过于仓促，大家明天见！"
            ).repeat(4)

        val dateLog = gate.inspect(V8ChapterInput(10, "9.22修改进度", revisionBody))
        assertEquals(V8ChapterQualityType.NON_STORY, dateLog.type)
        assertFalse(dateLog.usableForStory)

        val dateNotice = gate.inspect(V8ChapterInput(11, "10.1请假", revisionBody))
        assertEquals(V8ChapterQualityType.NON_STORY, dateNotice.type)

        val storyProse = "林渊推开石门走入大殿，袖中长剑微颤，与沈墨交换眼神后沿着古阶缓缓前行。\n".repeat(12)
        val dotNumberedStory = gate.inspect(V8ChapterInput(12, "9. 青山旧事", storyProse))
        assertEquals(V8ChapterQualityType.CLEAN_STORY, dotNumberedStory.type)
        assertTrue(dotNumberedStory.usableForStory)

        val pauseNumberedStory = gate.inspect(V8ChapterInput(13, "9、夜探古刹", storyProse))
        assertEquals(V8ChapterQualityType.CLEAN_STORY, pauseNumberedStory.type)
        assertTrue(pauseNumberedStory.usableForStory)
    }

    @Test
    fun classifiesCleanBonusExtraWithBodyOpeningMarkerAsNonStoryButLeavesSoupPollutedBonusUsable() {
        val cleanBonusBody = buildString {
            append("第四十九章番外一排行榜风波\n")
            repeat(12) { idx ->
                append("肖奈端起茶杯望向窗外，愚公拿着名单大呼小叫地凑过来问到底怎么回事(${idx + 1})。\n")
            }
        }
        val bonusResult = gate.inspect(V8ChapterInput(48, "第49章 尾声 (2)", cleanBonusBody))
        assertEquals(V8ChapterQualityType.NON_STORY, bonusResult.type)
        assertFalse(bonusResult.usableForStory)

        val soupBonusBody = buildString {
            append("第四十九章番外一排行榜风波\n")
            append("程咬金挥舞宣花斧站在校场边哈哈大笑，望着远方烟尘说道这一战定要大获全胜，陛下自有厚赏。\n")
            append("白童惜盯着桌上的咖啡杯微微走神，陆先生轻声问道今晚是否还要加班处理财务报表。\n")
            append("周然收起飞剑纵身掠入迷雾幽谷，韩长老提醒众人前方禁制危机四伏切勿轻举妄动。\n")
            append("艾莉丝按下舰桥总控台上的红色警报按钮，星舰外围防御护盾在陨石撞击下剧烈闪烁。\n")
            append("赵无极冷哼一声震碎了漫天金色符箓，对王腾说道区区残阵也想困住我等神宗传人。\n")
            append("叶知秋推开便利店玻璃门买了一瓶苏打水，转身看见林小婉正站在地铁站台前挥手。\n")
            append("韩厉在炼丹房外静候地火慢慢熄灭，随即取出一枚碧绿丹药仔仔细细地放进玉瓶中。\n")
            append("苏婉儿挽着竹篮走过青石小桥望向远山，耳边传来早市摊贩热情招揽过往行人的声音。\n")
            append("陈北玄负手立于云海之巅俯瞰万城灯火，苏仙子淡淡问道百年之约是否还算数。\n")
            append("安德鲁启动了火星殖民地第三号反应堆，刘博士皱眉看着传感器屏幕上的红灯闪烁。\n")
            append("陆少游把玩着黑色玉简嘴角露出一抹笑意，李掌门沉声道此事绝不可泄露给外宗之人。\n")
            append("王腾踩着金色祥云大喝一声镇压四方来敌，城头守军顿时爆发出震耳欲聋的欢呼声。\n")
        }
        val soupResult = gate.inspect(V8ChapterInput(49, "第50章 尾声 (3)", soupBonusBody))
        assertTrue("Soup-polluted bonus heading chapter must stay usable so V8 catches soup: $soupResult", soupResult.usableForStory)
    }

    @Test
    fun leavesSoupStuffedNoticeTitlesUsableWhileKeepingGenuineLeaveNoticeNonStory() {
        val cleanLeave = "今天临时有些家事处理完再去医院复查一下，明天恢复两更，还望各位书友多担待些！\n".repeat(4)
        val cleanResult = gate.inspect(V8ChapterInput(913, "9.19请假一天", cleanLeave))
        assertEquals(V8ChapterQualityType.NON_STORY, cleanResult.type)
        assertFalse(cleanResult.usableForStory)

        val multiBookSoup = buildString {
            append("程咬金挥舞宣花斧站在校场边哈哈大笑，望着远方烟尘说道这一战定要大获全胜，陛下自有厚赏。\n")
            append("白童惜盯着桌上的咖啡杯微微走神，陆先生轻声问道今晚是否还要加班处理财务报表。\n")
            append("周然收起飞剑纵身掠入迷雾幽谷，韩长老提醒众人前方禁制危机四伏切勿轻举妄动。\n")
            append("艾莉丝按下舰桥总控台上的红色警报按钮，星舰外围防御护盾在陨石撞击下剧烈闪烁。\n")
            append("赵无极冷哼一声震碎了漫天金色符箓，对王腾说道区区残阵也想困住我等神宗传人。\n")
            append("叶知秋推开便利店玻璃门买了一瓶苏打水，转身看见林小婉正站在地铁站台前挥手。\n")
            append("韩厉在炼丹房外静候地火慢慢熄灭，随即取出一枚碧绿丹药仔仔细细地放进玉瓶中。\n")
            append("苏婉儿挽着竹篮走过青石小桥望向远山，耳边传来早市摊贩热情招揽过往行人的声音。\n")
            append("陈北玄负手立于云海之巅俯瞰万城灯火，苏仙子淡淡问道百年之约是否还算数。\n")
            append("安德鲁启动了火星殖民地第三号反应堆，刘博士皱眉看着传感器屏幕上的红灯闪烁。\n")
            append("陆少游把玩着黑色玉简嘴角露出一抹笑意，李掌门沉声道此事绝不可泄露给外宗之人。\n")
            append("王腾踩着金色祥云大喝一声镇压四方来敌，城头守军顿时爆发出震耳欲聋的欢呼声。\n")
        }
        val soupStrong = gate.inspect(V8ChapterInput(519, "1.5万字加更啦，求月票！", "明天保底万五更新，先睡啦！\n$multiBookSoup"))
        assertTrue("Soup-stuffed 加更 chapter must stay usable so V8 catches soup: $soupStrong", soupStrong.usableForStory)

        val soupWeak = gate.inspect(V8ChapterInput(1098, "请假一天！", multiBookSoup))
        assertTrue("Soup-stuffed 请假 chapter must stay usable so V8 catches soup: $soupWeak", soupWeak.usableForStory)
    }

    @Test
    fun stripsStrictHtmlTagsWhilePreservingKaomojiInequalitiesAndHeartEmoticon() {
        val raw = buildString {
            appendLine("<!DOCTYPE html>")
            appendLine("<!-- 顶部注释\n多行注释 -->")
            appendLine("<div\n  class=\"chapter\"\n  data-note='a>b'>")
            appendLine("<p>林渊看着白板上的不等式 x < 5 且 y > 3，忍不住露出一个表情 >_<，旁边的苏晴也回了个 >；o<；。</p>")
            appendLine("<p>他把<a href=\"https://example.com/1?a=1&b=2\" title=\"x>y\">纸条</a>收进口袋，笑着比了个 <3 心情指数 >_<。</p>")
            appendLine("</div>")
            repeat(6) {
                appendLine("两人沿着青石走廊慢慢前行，灯火把墙上的剑痕照得一清二楚。")
            }
        }

        val result = gate.inspect(V8ChapterInput(20, "第20章 石廊旧记", raw))
        assertTrue(result.usableForStory)
        assertFalse(result.cleanText.contains("DOCTYPE", ignoreCase = true))
        assertFalse(result.cleanText.contains("多行注释"))
        assertFalse(result.cleanText.contains("<div"))
        assertFalse(result.cleanText.contains("<a "))
        assertTrue(result.cleanText.contains("x < 5 且 y > 3"))
        assertTrue(result.cleanText.contains(">_<"))
        assertTrue(result.cleanText.contains(">；o<；"))
        assertTrue(result.cleanText.contains("<3"))
    }

    @Test
    fun alignsNumberedTitlesAndProtectsLongStoryChaptersWithWeakTitleMeta() {
        assertTrue(V8ChapterQualityGate.isNumberedChapterTitle("1457 标题（为盟主星辰加更）"))
        assertTrue(V8ChapterQualityGate.isNumberedChapterTitle("12: 风起"))
        assertTrue(V8ChapterQualityGate.isNumberedChapterTitle("12：夜雨"))
        assertTrue(V8ChapterQualityGate.isNumberedChapterTitle("42"))
        assertTrue(V8ChapterQualityGate.isNumberedChapterTitle("12章 风起"))
        assertTrue(V8ChapterQualityGate.isNumberedChapterTitle("Chapter 5: Dawn"))
        assertTrue(V8ChapterQualityGate.isNumberedChapterTitle("【青云剑录】（1-3）"))
        assertFalse(V8ChapterQualityGate.isNumberedChapterTitle("0"))
        assertFalse(V8ChapterQualityGate.isNumberedChapterTitle("9.21修改进度"))
        assertFalse(V8ChapterQualityGate.isNumberedChapterTitle("1.5万字加更"))

        val longStory = (
            "林渊推开石门踏入古殿，指尖剑气吞吐不定，与苏晴并肩绕过青铜石柱深入内堂。" +
                "殿顶星图缓缓旋转，尘封多年的玉简散发出微弱灵光，两人各自戒备四方动静。\n"
            ).repeat(45).trimEnd()
        assertTrue(longStory.length > 3_000)

        val pureNumberedBonusStory = gate.inspect(
            V8ChapterInput(
                index = 1456,
                title = "1456 云海风云（为盟主星辰加更）",
                content = longStory
            )
        )
        assertEquals(V8ChapterQualityType.CLEAN_STORY, pureNumberedBonusStory.type)

        val spaceNumberedBonusStory = gate.inspect(
            V8ChapterInput(
                index = 1457,
                title = "1457 云海风云（为盟主星辰加更）",
                content = "$longStory\nPS：感谢大家一直以来的支持！"
            )
        )
        assertEquals(V8ChapterQualityType.CLEAN_STORY, spaceNumberedBonusStory.type)
        assertTrue(spaceNumberedBonusStory.usableForStory)

        val unnumberedWeakTitleLongStory = gate.inspect(
            V8ChapterInput(
                index = 1458,
                title = "为盟主星辰加更",
                content = "$longStory\nPS：感谢大家一直以来的支持！"
            )
        )
        assertEquals(V8ChapterQualityType.CLEAN_STORY, unnumberedWeakTitleLongStory.type)
        assertTrue(unnumberedWeakTitleLongStory.usableForStory)

        val mediumWeakTitleOnePs = "林渊沿着山道缓缓前行，夜风掠过松林发出沙沙声响，苏晴紧随其后观察石碑纹路。\n".repeat(35) +
            "PS：感谢大家！"
        assertTrue(mediumWeakTitleOnePs.length in 1_250..1_500)
        val mediumStoryRes = gate.inspect(V8ChapterInput(1459, "月票加更", mediumWeakTitleOnePs))
        assertEquals(V8ChapterQualityType.CLEAN_STORY, mediumStoryRes.type)

        val mediumWeakTitleMultiMeta = mediumWeakTitleOnePs + "\n新书已发，请多多捧场！"
        val mediumMetaRes = gate.inspect(V8ChapterInput(1460, "月票加更", mediumWeakTitleMultiMeta))
        assertEquals(V8ChapterQualityType.NON_STORY, mediumMetaRes.type)

        val denseMetaRant = "昨天实在卡文，状态不好，今天请假，明天恢复更新，新书已发，感谢大家！"
        val denseRantRes = gate.inspect(V8ChapterInput(1461, "说个事", denseMetaRant))
        assertEquals(V8ChapterQualityType.NON_STORY, denseRantRes.type)
    }

    @Test
    fun structuredRevisionChangelogNeverTriggersSoupOverrideWhileRealSoupStillDoes() {
        val structuredLog = listOf(
            "1. 第496章修改前期宗门考核时间线与林渊出场细节。",
            "2. 第497-501章精修长街遭遇战，调整苏晴与韩长老对话顺序。",
            "3. 第502章修订几处错别字与功法名称前后不一致的问题。",
            "4. 第503章删改冗余环境旁白，重写结尾转折悬念。",
            "5. 第504章修文补充陈北玄在药园的动机铺垫。",
            "6. 第505章调整星舰甲板调度剧情，避免和前文冲突。",
            "7. 第506章精修白童惜在咖啡馆摊牌时的心理描写。",
            "8. 第507章修改赵无极破阵时的法术消耗设定。",
            "9. 第508章修订叶知秋和林小婉重逢场景的时间标注。",
            "10. 第509章删改陆少游密室交谈里的重复台词。",
            "11. 第510章重写安德鲁启动反应堆前后的警报段落。",
            "12. 第511章调整苏婉儿过桥段落的视角切换。"
        ).joinToString("\n")

        val dateTitledLog = gate.inspect(V8ChapterInput(512, "9.21修改进度", structuredLog))
        assertEquals(V8ChapterQualityType.NON_STORY, dateTitledLog.type)
        assertFalse(dateTitledLog.usableForStory)

        val updateTitledLog = gate.inspect(V8ChapterInput(513, "更新说明", structuredLog))
        assertEquals(V8ChapterQualityType.NON_STORY, updateTitledLog.type)
        assertFalse(updateTitledLog.usableForStory)
    }

    @Test
    fun treatsShortAuthorLeaveNoticeWithContentUnusableSignalAsNonStoryWhileRejectingPlaceholders() {
        val leaveBody = "第二章有点不太好写，今天肝不完了，请假\n" +
            "《云海仙途》第二章写不完了，请假\n" +
            "正在手打中，请稍等片刻，内容更新后，请重新刷新页面，即可获取最新更新！"
        val contentUnusableSignal = V8ContentQualitySignal(
            qualityScore = 20,
            coherenceScore = 90,
            cleanedLength = 74,
            warnings = listOf("content-unusable")
        )

        val conversationalLeaveTitleResult = gate.inspect(
            V8ChapterInput(
                index = 895,
                title = "第二章写不完了，请假",
                content = leaveBody,
                contentQualitySignal = contentUnusableSignal
            )
        )
        assertEquals(V8ChapterQualityType.NON_STORY, conversationalLeaveTitleResult.type)
        assertFalse(conversationalLeaveTitleResult.usableForStory)

        val numberedBodyLeaveResult = gate.inspect(
            V8ChapterInput(
                index = 896,
                title = "第896章 今日更新",
                content = leaveBody,
                contentQualitySignal = contentUnusableSignal
            )
        )
        assertEquals(V8ChapterQualityType.NON_STORY, numberedBodyLeaveResult.type)

        val cleanupRatioResult = gate.inspect(
            V8ChapterInput(
                index = 897,
                title = "第二章写不完了，请假",
                content = leaveBody,
                contentQualitySignal = V8ContentQualitySignal(
                    qualityScore = 10,
                    coherenceScore = 90,
                    cleanedLength = 74,
                    warnings = listOf("content-unusable", "cleanup-ratio-unusable")
                )
            )
        )
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, cleanupRatioResult.type)

        val placeholderBody = "正在手打中，请稍等片刻，内容更新后，请重新刷新页面，即可获取最新更新！"
        val storyPlaceholderWithSignal = gate.inspect(
            V8ChapterInput(
                index = 898,
                title = "第898章 决战青云之巅",
                content = placeholderBody,
                contentQualitySignal = contentUnusableSignal
            )
        )
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, storyPlaceholderWithSignal.type)

        val storyPlaceholderNoSignal = gate.inspect(
            V8ChapterInput(
                index = 899,
                title = "第899章 决战青云之巅",
                content = placeholderBody
            )
        )
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, storyPlaceholderNoSignal.type)

        val leaveTitlePlaceholderOnly = gate.inspect(
            V8ChapterInput(
                index = 900,
                title = "请假条",
                content = placeholderBody,
                contentQualitySignal = contentUnusableSignal
            )
        )
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, leaveTitlePlaceholderOnly.type)
    }

    @Test
    fun `numbered leave notice with multi-book prose soup overrides NON_STORY while clean leave notice stays NON_STORY`() {
        val gate = V8ChapterQualityGate()
        val soupBody = listOf(
            "程咬金挥舞宣花斧站在校场边哈哈大笑，望着远方烟尘说道这一战定要大获全胜，陛下自有厚赏。",
            "白童惜盯着桌上的咖啡杯微微走神，陆先生轻声问道今晚是否还要加班处理财务报表。",
            "周然收起飞剑纵身掠入迷雾幽谷，韩长老提醒众人前方禁制危机四伏切勿轻举妄动。",
            "艾莉丝按下舰桥总控台上的红色警报按钮，星舰外围防御护盾在陨石撞击下剧烈闪烁。",
            "赵无极冷哼一声震碎了漫天金色符箓，对王腾说道区区残阵也想困住我等神宗传人。",
            "叶知秋推开便利店玻璃门买了一瓶苏打水，转身看见林小婉正站在地铁站台前挥手。",
            "韩厉在炼丹房外静候地火慢慢熄灭，随即取出一枚碧绿丹药仔仔细细地放进玉瓶中。",
            "苏婉儿挽着竹篮走过青石小桥望向远山，耳边传来早市摊贩热情招揽过往行人的声音。",
            "陈北玄负手立于云海之巅俯瞰万城灯火，苏仙子淡淡问道百年之约是否还算数。",
            "安德鲁启动了火星殖民地第三号反应堆，刘博士皱眉看着传感器屏幕上的红灯闪烁。",
            "陆少游把玩着黑色玉简嘴角露出一抹笑意，李掌门沉声道此事绝不可泄露给外宗之人。",
            "王腾踩着金色祥云大喝一声镇压四方来敌，城头守军顿时爆发出震耳欲聋的欢呼声。"
        ).joinToString("\n")

        val soupNotice = gate.inspect(
            V8ChapterInput(
                index = 25,
                title = "第25章 请假一天",
                content = soupBody
            )
        )
        assertTrue(soupNotice.usableForStory)
        assertEquals(V8ChapterQualityType.CLEAN_STORY, soupNotice.type)

        val cleanNotice = gate.inspect(
            V8ChapterInput(
                index = 25,
                title = "第25章 请假一天",
                content = "各位书友抱歉，今天临时有事请假一天，明天恢复两更，感谢支持。"
            )
        )
        assertEquals(V8ChapterQualityType.NON_STORY, cleanNotice.type)
        assertFalse(cleanNotice.usableForStory)
    }

    @Test
    fun flagsPlaceholderTeasersTruncatedPreviewsAntiPiracyAndDuplicateOpeningAsBadExtraction() {
        val teaserPlaceholder = gate.inspect(
            V8ChapterInput(
                index = 630,
                title = "第622章 一些话。",
                content = "林渊沿着青石长廊缓缓前行，抬头望着殿顶星光微敛，耳边传来远处低沉钟鸣，四周弟子神色各异，" +
                    "正观察四周，看向李清虹的目光有几分敬畏与迟疑，似乎都在猜测此番宗门大比究竟会如何收场。\n" +
                    "《玄鉴仙族》第622章 一些话。 正在手打中，请稍等片刻，\n内容更新后，请重新刷新页面，即可获取最新更新！"
            )
        )
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, teaserPlaceholder.type)
        assertFalse(teaserPlaceholder.usableForStory)

        val fullChapterWithTrailingPlaceholder = gate.inspect(
            V8ChapterInput(
                index = 1161,
                title = "第一百零一节 管杀不管埋",
                content = "周吉握紧长剑立于雨夜檐下，与身侧黑衣修士静静对峙良久，院墙外传来急促脚步声与低呼。\n".repeat(12) +
                    "正在手打中，请稍等片刻，内容更新后，需要重新刷新页面，才能获取最新更新！"
            )
        )
        assertTrue(fullChapterWithTrailingPlaceholder.usableForStory)

        val yunqiPreview = gate.inspect(
            V8ChapterInput(
                index = 92,
                title = "第93章 射日之威APP免费",
                content = "阵前哮天犬獠牙森白，喉中滚雷般的低吼震颤敌军肝胆；中军令旗翻卷如浪，十面连环方阵随鼓声裂地推..."
            )
        )
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, yunqiPreview.type)

        val ellipsisPreview = gate.inspect(
            V8ChapterInput(
                index = 1100,
                title = "第1099章 挥之不去的青天阴影",
                content = "他站在山巅俯瞰云海翻涌，心中思绪万千，昔日宗门故旧如今早已各奔东西，唯有身侧老牛依旧沉默相伴。" +
                    "想到此处他不由轻笑一声，挥袖散去周身剑意，决定先去坊市打听消息再作打算，毕竟前路未明..."
            )
        )
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, ellipsisPreview.type)

        val antiPiracyBeg = gate.inspect(
            V8ChapterInput(
                index = 235,
                title = "第234章 天外魔君",
                content = "作者君用心创作，无奈订阅低迷，深夜码字，须养家糊口，起点正版订阅支持！"
            )
        )
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, antiPiracyBeg.type)

        val repeatedHead = "方束打量着钉头草人，目中露出寻思之色，看来这龙渊中的潮气果然乃是怨气，颇是和压胜诅咒一道相契合，一时间他也是暗暗有点可惜，若是能够再多弄些潮气炼化进去便好了。\n"
        val dupOpening = gate.inspect(
            V8ChapterInput(
                index = 547,
                title = "第五百四十六章 安排首尾",
                content = repeatedHead + repeatedHead +
                    "于是他转身离开洞府沿着青石阶走下山去，远方云雾缭绕，山风拂面而来。\n".repeat(18)
            )
        )
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, dupOpening.type)
    }

    @Test
    fun stripsResidualTrailingHtmlAndMalformedDivFragments() {
        val raw = "林渊走入石殿环顾四周，只见残碑林立，灵雾缭绕，古灯忽明忽暗。\n".repeat(10) +
            "<divcss=&ot;ntentadv&ot;>\n" +
            "她轻声道：「我来为陆姐姐宽衣。」</p"
        val result = gate.inspect(V8ChapterInput(64, "第64章 石殿", raw))
        assertTrue(result.usableForStory)
        assertFalse(result.cleanText.contains("ntentadv"))
        assertFalse(result.cleanText.contains("</p"))
        assertTrue(result.cleanText.contains("宽衣"))
    }

    @Test
    fun classifiesYunqiTruncatedPreviewsWithVoteAppealAsBadExtractionNotNonStory() {
        val furen = gate.inspect(
            V8ChapterInput(
                index = 233,
                title = "第188章 宝物有德者居之，辣手摧花（求月票）APP免费",
                content = "裴少卿回京带的人虽然不多。可马车却足足有六辆。除了一辆坐人外，另外五辆主要是装着礼物与吃食..."
            )
        )
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, furen.type)

        val yangshi = gate.inspect(
            V8ChapterInput(
                index = 366,
                title = "第301章 配合演戏 天阴深处【求月票！】APP免费",
                content = "夜色如墨，寒风卷过石阶，他袖中指尖微动，一道暗符悄无声息没入身前阵纹之中，神色平静如水..."
            )
        )
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, yangshi.type)

        val realLeaveNote = gate.inspect(
            V8ChapterInput(
                index = 50,
                title = "第50章 请假条",
                content = "今天临时有事外出，码不完更新了，请假一天，顺便求月票。"
            )
        )
        assertEquals(V8ChapterQualityType.NON_STORY, realLeaveNote.type)

        val realBonusWithAppFree = gate.inspect(
            V8ChapterInput(
                index = 10,
                title = "第10章 上架感言APP免费",
                content = "明天中午正式上架，感谢各位书友一路支持，求首订求月票！"
            )
        )
        assertEquals(V8ChapterQualityType.NON_STORY, realBonusWithAppFree.type)
    }

    @Test
    fun rejectsCustomFontPuaAndReplacementCharGarbleAsBadExtraction() {
        val story = "林渊推开石门踏入古殿，袖中长剑微颤，与沈墨交换眼神后沿着古阶缓缓前行。\n".repeat(10)
        val puaCorrupted = story + "\uE801\uE802\uE803\uE804\uE805\uE806\uE807\uE808\uE809\uE80A\uE80B\uE80C"
        val puaResult = gate.inspect(V8ChapterInput(15, "第15章 古殿", puaCorrupted))
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, puaResult.type)
        assertFalse(puaResult.usableForStory)

        val undecodedEntityPua = story + "&#xe801;&#xe802;&#xe803;&#xe804;&#xe805;&#xe806;&#xe807;&#xe808;&#xe809;&#xe80a;&#xe80b;&#xe80c;"
        val entityPuaResult = gate.inspect(V8ChapterInput(16, "第16章 石阶", undecodedEntityPua))
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, entityPuaResult.type)

        val replacementCorrupted = story + "\uFFFD\uFFFD\uFFFD\uFFFD"
        val replacementResult = gate.inspect(V8ChapterInput(17, "第17章 剑鸣", replacementCorrupted))
        assertEquals(V8ChapterQualityType.BAD_EXTRACTION, replacementResult.type)
    }
}
