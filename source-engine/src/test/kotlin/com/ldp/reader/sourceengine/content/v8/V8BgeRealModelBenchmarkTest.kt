package com.ldp.reader.sourceengine.content.v8

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class V8BgeRealModelBenchmarkTest {
    private fun modelAssetDir(): File {
        val dir = listOf(
            File("app/src/main/assets/bge-small-zh-v1.5-onnx"),
            File("../app/src/main/assets/bge-small-zh-v1.5-onnx")
        ).firstOrNull { it.isDirectory } ?: File("app/src/main/assets/bge-small-zh-v1.5-onnx")
        val modelFile = File(dir, "model_quantized.onnx")
        val dataFile = File(dir, "model_quantized.onnx_data")
        val vocabFile = File(dir, "vocab.txt")
        assumeTrue(
            "missing BGE ONNX assets at ${dir.absolutePath}",
            modelFile.isFile && (dataFile.isFile || modelFile.length() > 1_000_000L) && vocabFile.isFile
        )
        return dir
    }

    @Test
    fun benchmarksRealOnnxPairwiseCosinesAndDetectorPass() {
        val dir = modelAssetDir()
        val modelFile = File(dir, "model_quantized.onnx")
        val vocabFile = File(dir, "vocab.txt")

        for (tokens in listOf(160, 224)) {
            V8BgeSemanticModel(
                modelFile = modelFile,
                vocabFile = vocabFile,
                maxTokens = tokens
            ).use { model ->
                val sameA = XIANXIA_PREV_0.take(260)
                val sameB = XIANXIA_CURRENT_OK.take(260)
                val sameGenre = OTHER_XIANXIA_BOOK.take(260)
                val crossGenre = SCIFI_BOOK.take(260)
                val spliced = (XIANXIA_CURRENT_OK.take(130) + SCIFI_BOOK.take(130))
                val sceneSwitch = XIANXIA_SCENE_SWITCH.take(260)

                val vecSameA = model.embed(sameA)
                val vecSameB = model.embed(sameB)
                val vecSameGenre = model.embed(sameGenre)
                val vecCrossGenre = model.embed(crossGenre)
                val vecSpliced = model.embed(spliced)
                val vecSceneSwitch = model.embed(sceneSwitch)

                val cSelf = v8Cosine(vecSameA, vecSameA)
                val cConsecutive = v8Cosine(vecSameA, vecSameB)
                val cSameGenre = v8Cosine(vecSameA, vecSameGenre)
                val cCrossGenre = v8Cosine(vecSameA, vecCrossGenre)
                val cSpliced = v8Cosine(vecSameA, vecSpliced)
                val cSceneSwitch = v8Cosine(vecSameA, vecSceneSwitch)

                println(
                    "V8_BGE_COSINES maxTokens=$tokens inputs=${model.inputNames} " +
                        "self=%.4f consecutive=%.4f sameGenre=%.4f crossGenre=%.4f spliced=%.4f sceneSwitch=%.4f onnxRuns=${model.cacheStats().onnxRuns}"
                            .format(cSelf, cConsecutive, cSameGenre, cCrossGenre, cSpliced, cSceneSwitch)
                )

                listOf(cSelf, cConsecutive, cSameGenre, cCrossGenre, cSpliced, cSceneSwitch).forEach { score ->
                    assertTrue("cosine must be finite and within [0, 1], got $score", !score.isNaN() && score in 0.0..1.0)
                }
                assertTrue("self cosine should be near 1.0, got $cSelf", cSelf > 0.999)
                assertTrue(
                    "same-book consecutive ($cConsecutive) should be nontrivial (> 0.5)",
                    cConsecutive > 0.5
                )
            }
        }

        V8BgeSemanticModel(
            modelFile = modelFile,
            vocabFile = vocabFile,
            maxTokens = 224
        ).use { model ->
            val detector = V8PsbmtDetector(semanticModel = model)
            val previous = listOf(
                V8ChapterContext(0, "第1章 青山洞府", XIANXIA_PREV_0),
                V8ChapterContext(1, "第2章 灵脉初成", XIANXIA_PREV_1),
                V8ChapterContext(2, "第3章 阵旗玄机", XIANXIA_PREV_2)
            )
            val next = listOf(V8ChapterContext(4, "第5章 丹成出关", XIANXIA_NEXT_4))

            val startedAt = System.currentTimeMillis()
            val statsBefore = model.cacheStats()
            val normalResult = detector.detect(
                V8PsbmtInput(
                    previousChapters = previous,
                    current = V8ChapterContext(3, "第4章 闭关吐纳", XIANXIA_CURRENT_OK),
                    nextChapters = next
                )
            )
            val sceneResult = detector.detect(
                V8PsbmtInput(
                    previousChapters = previous,
                    current = V8ChapterContext(3, "第4章 坊市淘丹", XIANXIA_SCENE_SWITCH),
                    nextChapters = next
                )
            )
            val crossResult = detector.detect(
                V8PsbmtInput(
                    previousChapters = previous,
                    current = V8ChapterContext(3, "第4章 错章星舰", SCIFI_BOOK),
                    nextChapters = next
                )
            )
            val splicedResult = detector.detect(
                V8PsbmtInput(
                    previousChapters = previous,
                    current = V8ChapterContext(
                        3,
                        "第4章 拼接错章",
                        XIANXIA_CURRENT_OK.take(320) + "\n" + SCIFI_BOOK.take(520)
                    ),
                    nextChapters = next
                )
            )
            val elapsedMs = System.currentTimeMillis() - startedAt
            val delta = model.cacheStats().deltaSince(statsBefore)
            println(
                "V8_DETECTOR_PASS elapsedMs=$elapsedMs onnxRuns=${delta.onnxRuns} " +
                    "memHits=${delta.memoryHits} " +
                    "normal=${normalResult.status} sceneSwitch=${sceneResult.status} " +
                    "cross=${crossResult.status} spliced=${splicedResult.status}"
            )
            assertTrue("detector should complete cleanly", delta.onnxRuns > 0L)
        }
    }

    companion object {
        private const val XIANXIA_PREV_0 =
            "方夕负手立于青山洞府石门之前，袖中灵光一闪，三枚青色玉符悄然落入阵盘凹槽。随着地底二阶灵脉发出一声低沉嗡鸣，淡青色灵雾顺着九曲阵纹漫过石阶，将洞外山风隔绝在禁制之外。\n" +
                "他盘膝坐上蒲团，催动长生诀炼化体内的青木真元，丹田气海内一株碧玉小树微微摇曳，叶片上浮现出玄奥的年轮纹路。\n" +
                "前日从青羊散修手里换来的那尊青铜药鼎，此刻正静静悬在地火口上方，鼎腹隐约透出几缕陈年灵药的苦香。方夕神识沉入储物袋，清点着凝元丹、养魂草与碧玉竹简，打算待这一轮周天圆满便试着炼制一炉碧髓丹，以备半年后冲击筑基后期瓶颈之用。\n" +
                "石室外松涛阵阵，一只青羽灵雀落在古松枝头轻啼数声，又振翅掠过药圃上空。方夕缓缓吐出一口浊气，指尖掐诀引动聚灵阵眼，霎时间整座洞府内的天地灵气凝如实质，顺着经脉百骸源源不断汇入丹田，连带着青铜药鼎表面的云雷纹也随之泛起微光。\n" +
                "他翻开碧玉竹简细细研读丹方注解，将火候转折与灵药投炉的先后次序默记于心，直至夜色漫过青山脊梁，方才阖眸入定养足神念。"

        private const val XIANXIA_PREV_1 =
            "灵脉深处的水声渐渐平息，方夕睁开双眸，瞳孔深处掠过一抹温润的青芒。他屈指一弹，一道凝练真元没入地火阵眼，青铜药鼎四足顿生赤色炎焰，将洞壁映照得通明。\n" +
                "方夕不急不躁，先以神念温养鼎壁半个时辰，待鼎内浊气尽散，方才按照碧玉竹简所载顺序，将百年黄精、青纹果与紫心莲子逐一投入鼎中。神识如丝般探入鼎腹，精细分出一缕灵力包裹住药液，防止灵火过烈烧毁药性。\n" +
                "长生诀本就以绵长温和见长，此刻用于控火恰到好处。约莫三炷香后，鼎盖微震，三颗圆润剔透的碧髓丹破雾而出，表面竟然隐隐绕着一圈丹纹。方夕大喜，迅速取来三只羊脂玉瓶收好灵丹，又将药鼎温洗归位。\n" +
                "略作调息恢复神识之后，他取出昨日在青山坊市记下的灵材清单仔细核对：炼制筑基后期的辅助灵丹尚缺三百年碧心草与星纹赤铜两味主材，恰好坊市西南角的百宝阁过几日便要举办十年一度的小型交换会。\n" +
                "方夕沉吟片刻，在玉简上划去几行已备齐的辅药名目，起身推开石室偏门查验药圃里新栽的凝露草长势，确认灵水灌溉无误才转身回屋歇息。"

        private const val XIANXIA_PREV_2 =
            "翌日清晨，洞府禁制微微波动，方夕收功起身，拂去青衫尘灰，取出昨日收到的青玉传音符贴近眉心。符内传来好友陈元沙哑却笃定的声音：青山坊市今夜将举行十年一度的小型交换会，据闻有几味炼制培婴散的偏门辅药现世，另有散修出手残缺古阵图。\n" +
                "方夕略作沉吟，将青木剑与九宫阵旗收入贴身储物镯，又把容貌微调成一名面色蜡黄的中年散修模样，这才悄然关闭洞府大阵，化作一道微弱青虹掠过松林。\n" +
                "沿途几处灵田里，几名外门杂役正催动行雨术灌溉灵谷，见到半空遁光纷纷低头避让。方夕无意多生事端，收敛全部筑基威压，绕过主干灵道，沿着山涧隐秘小径向着山脚坊市方向行去。\n" +
                "行至半山凉亭时，前方石阶上走来两名背剑巡山的青袍弟子，目光警惕地扫过往来散修的腰牌。方夕神色平静，袖手出示青山坊市颁发的客卿青牌，顺利通过盘查后脚步不停。\n" +
                "不多时，青石古坊市的飞檐与护坊大阵淡金色光幕已遥遥在望，街道两侧灵药铺与法器摊贩传出的喧嚣声随风飘入耳畔。"

        private const val XIANXIA_CURRENT_OK =
            "刚一踏出松林暗道，方夕便将神识放开五里许，确认身后并无暗中尾随的散修气息，这才缓步走到青石牌坊下的入市关口。守卫关口的两名炼气后期修士检查过令牌后并未多问，只递过一枚刻有数字的铁牌，便侧身放行。\n" +
                "方夕攥紧铁牌行至东街茶寮，挑了个靠窗角落坐下，一边抿着苦涩的灵茶，一边不动声色倾听邻桌散修的低声交谈。片刻功夫，邻桌提起交换会将在戌时三刻于百宝阁后院开启，本次入场需缴纳二十块下品灵石或等值灵材作为验资。\n" +
                "方夕心中有数，摸出一把成色上佳的下品灵石放回袖袋，起身沿着东街石板路缓步逛了几间老字号铺面，顺手用五块灵石购入一叠空白隐息符纸，又在角落药摊问过近来碧心草与赤铜矿的行情价格。\n" +
                "待暮色四合，坊市檐角纷纷亮起明珠灯笼，他随着三两戴着斗笠的散修走入百宝阁后院偏门，准备在暗拍前先与熟识掌柜打声招呼，顺道核对今夜拍卖匣子里的几株年份灵草成色，以免错漏真正急需之物。"

        private const val XIANXIA_SCENE_SWITCH =
            "戌时三刻已到，百宝阁后院石门徐徐合拢，六盏聚灵油灯依次点亮，将宽阔的青砖场院照得纤毫毕现。场内已经聚集了三十余名装束各异的修士，有的披着遮掩神识的黑袍，有的直接戴着青铜鬼面，彼此隔开三步远，谁也不多寒暄。\n" +
                "台上一名鹤发老者轻咳一声，袖袍一挥，案几上顿时多出一只巴掌大的赤玉盒。老者缓缓揭开盒盖，一株通体晶莹、叶片脉络如同火焰流淌的三百年碧心草映入众人眼帘，灵气扑面而来，连方夕也忍不住暗暗颔首。\n" +
                "台下立刻响起几道沙哑的报价声，有人出两百枚下品灵石，有人干脆抛出两柄中品法器。方夕并未急着开口，只是手指在袖中轻叩青木剑鞘，冷眼衡量着现场几位气机沉稳的筑基同道。\n" +
                "待竞价声渐渐放缓，黑袍角落里一位声音嘶哑的矮胖修士报出二百八十块下品灵石外加两瓶回气丹的价格，场内一时无人再加。方夕神识微动，确认那株碧心草根须未曾受损，终于屈指轻弹竹牌，稳稳压价拍下赤玉盒，随即不动声色收进贴身储物镯内。"

        private const val XIANXIA_NEXT_4 =
            "夜深子时，交换会终于在最后半卷上古残阵图的竞价声中落下帷幕。方夕虽未抢到那份残阵，却以一枚品相上乘的碧髓丹外加三百块灵石，顺利换到手中的赤玉盒与一小块星纹赤铜，心头早已满意。\n" +
                "他并未在坊市客栈逗留，趁着众人纷纷散去之际，借着夜色与隐息符悄然绕出西侧小门。沿着山涧一路向北飞行百余里，直到感应到洞府禁制传来的熟悉呼应，方夕这才放缓遁速落下身形。\n" +
                "开启石门步入石室，他迅速重新激活聚灵与幻阵两重禁制，从储物镯取出赤玉盒仔细查验灵草根须上的灵纹，见药力保存完好，方夕微松一口气，将其连同星纹赤铜一并妥善封入寒玉匣。\n" +
                "安顿好灵材后，方夕盘膝坐回石室蒲团，运起长生诀调息今夜消耗的真元与神识，同时盘算着明日一早便重开地火阵眼，试着将碧心草与先前的碧髓丹方融合推演，为早日稳固筑基中期修为打下牢靠根基。"

        private const val OTHER_XIANXIA_BOOK =
            "剑气横贯三千里，太虚宗白玉广场上钟鸣九响，三千名背负玄铁重剑的弟子齐齐单膝跪地。高台之上，身着紫金道袍的掌教顾长风手托太乙剑印，声音如雷霆般滚过群山：今日秘境开启，入谷者生死各安天命，唯得剑骨传承者可登真传之位。\n" +
                "队伍末端的少年林渊紧握手中锈迹斑斑的断剑，袖口早已被汗水浸透。三年来他在外门忍辱苦修，每夜于乱葬岗迎着阴风挥剑九千次，只为今日夺回本属于林家的青冥剑谱。\n" +
                "随着空中那道银色空间裂缝轰然张开，漫天紫气倒灌广场，数十名内门天骄率先化作剑虹冲入光幕。林渊深吸一口凛冽寒气，足尖重重点地，跟着人群纵身跃入未知的古剑秘境。\n" +
                "一阵天旋地转之后，林渊跌落在布满青苔的古剑碑林之中，四周石碑上刻满深浅不一的指痕与剑意，每一道剑痕至今仍在缓缓吞吐着冰凉锋芒。"

        private const val SCIFI_BOOK =
            "凌晨两点四十分，新上海近地轨道电梯第三十八号货运舱发出一阵刺耳的电磁告警。首席神经架构师陆沈盯着全息投影屏幕上的量子信道波动图，迅速敲击着机械键盘下达指令：立即切断B7区的所有脑机接口供电，把主服务器的神经网络权重备份到离线冷存储阵列。\n" +
                "窗外十万米之下，长江口超级穹顶正被密集的酸雨与霓虹激光割裂，三架不属于港务局涂装的垂直起降无人机正贴着碳纤维缆绳高速迫近。耳机里传来安全主管林夏急促的呼吸声：对方动用了军用级逻辑炸弹，已经在底层驱动里写入了自毁脚本，我们的防火墙最多还能撑九十秒。\n" +
                "陆沈一把扯下颈后的生物认证芯片插进便携终端，反手拉开应急装备柜里的电磁脉冲步枪，冷声说道：准备手动越权覆盖，今天谁也别想把这批认知模型的数据带出大气层。\n" +
                "话音未落，货舱气密门外骤然闪过一连串高频电弧火花，重力补偿引擎发出的低频啸叫震得钢化舷窗嗡嗡作响，陆沈飞身滚向主控台后方，同时反手按下了整座太空电梯的紧急磁轨制动阀。"
    }
}
