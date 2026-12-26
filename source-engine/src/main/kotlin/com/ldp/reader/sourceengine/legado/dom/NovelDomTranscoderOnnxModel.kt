package com.ldp.reader.sourceengine.legado.dom

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.google.gson.JsonParser
import org.jsoup.nodes.Element
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

data class ScoredDomCandidate(
    val selector: String,
    val probability: Float,
    val qualityScore: Int,
    val previewInfo: String = ""
)

data class NeuralDomChapterExtraction(
    val title: String,
    val selector: String,
    val paragraphs: List<String>,
    val text: String,
    val cjkChars: Int,
    val sameChapterNextPageUrl: String?,
    val nextChapterUrl: String?,
    val predictedPageType: String,
    val latencyMs: Long,
    val confidence: Float = 0f,
    val topCandidates: List<ScoredDomCandidate> = emptyList(),
    val nextPageCandidates: List<ScoredDomCandidate> = emptyList(),
    val verified: Boolean = true
)

data class NeuralDomTocChapterLink(
    val title: String,
    val url: String
)

data class NeuralDomTocExtraction(
    val chapters: List<NeuralDomTocChapterLink>,
    val mainContainerSelector: String,
    val decoyRejectedCount: Int,
    val predictedPageType: String,
    val latencyMs: Long,
    val viewAllTocUrl: String? = null,
    val nextTocPageUrl: String? = null,
    val selectPaginationUrls: List<String> = emptyList(),
    val confidence: Float = 0f,
    val topTocCandidates: List<ScoredDomCandidate> = emptyList(),
    val viewAllTocCandidates: List<ScoredDomCandidate> = emptyList(),
    val verified: Boolean = true
)

data class NeuralDomSearchBookItem(
    val name: String,
    val bookUrl: String,
    val author: String = "",
    val lastChapter: String = "",
    val probability: Float = 0f
)

data class NeuralDomSearchExtraction(
    val books: List<NeuralDomSearchBookItem>,
    val predictedPageType: String,
    val latencyMs: Long
)

interface DomTranscoderExtractor {
    fun extractChapterFromHtml(htmlDoc: String, pageUrl: String = ""): NeuralDomChapterExtraction
    fun extractTocChaptersFromHtml(htmlDoc: String, tocUrl: String = ""): NeuralDomTocExtraction
    fun extractSearchBooksFromHtml(htmlDoc: String, pageUrl: String = ""): NeuralDomSearchExtraction =
        NeuralDomSearchExtraction(emptyList(), "ANTI_BOT_OR_ERROR", 0L)
}

/**
 * ONNX Runtime JVM/Android engine for `NovelDomTranscoder-v3`
 * (`8-Layer Relational DOM Transformer, d_model=384, ffn=1536, 7 inputs with 16384-bucket lexical+URL hashes,
 * MAX_DOM_NODES=1024, Temperature-Calibrated Top-K Candidates + Zero-Network Closed-Loop Self-Adaptive Verifier`).
 */
class NovelDomTranscoderOnnxModel(
    modelFile: File,
    intraOpNumThreads: Int = 0,
    configFile: File? = File(modelFile.parentFile, "config.json")
) : DomTranscoderExtractor, AutoCloseable {

    private val environment: OrtEnvironment
    private val session: OrtSession
    private val closed = AtomicBoolean(false)
    val temperature: Float

    init {
        require(modelFile.isFile) { "NovelDomTranscoder ONNX file missing: ${modelFile.absolutePath}" }
        temperature = loadCalibratedTemperature(configFile)
        environment = OrtEnvironment.getEnvironment()
        session = OrtSession.SessionOptions().use { options ->
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            options.setMemoryPatternOptimization(false)
            options.setCPUArenaAllocator(false)
            options.setInterOpNumThreads(1)
            if (intraOpNumThreads > 0) {
                options.setIntraOpNumThreads(intraOpNumThreads)
            }
            environment.createSession(modelFile.absolutePath, options)
        }
        val missingIn = REQUIRED_INPUTS - session.inputNames
        val missingOut = REQUIRED_OUTPUTS - session.outputNames
        require(missingIn.isEmpty() && missingOut.isEmpty()) {
            "NovelDomTranscoder-v3 ONNX I/O mismatch: missingIn=$missingIn, missingOut=$missingOut"
        }
    }

    override fun extractChapterFromHtml(htmlDoc: String, pageUrl: String): NeuralDomChapterExtraction {
        check(!closed.get()) { "NovelDomTranscoderOnnxModel has been closed" }
        val t0 = System.nanoTime()
        val feats = DomPageFeaturizer.featurizeRealHtmlPage(htmlDoc, pageUrl)
        val n = feats.elements.size
        if (n == 0) {
            return NeuralDomChapterExtraction(
                title = "",
                selector = "",
                paragraphs = emptyList(),
                text = "",
                cjkChars = 0,
                sameChapterNextPageUrl = null,
                nextChapterUrl = null,
                predictedPageType = "ANTI_BOT_OR_ERROR",
                latencyMs = 0L,
                confidence = 0f,
                topCandidates = emptyList(),
                nextPageCandidates = emptyList(),
                verified = false
            )
        }

        val (nodeLogits, pageLogits) = runSession(feats)
        val pageProbs = softmaxSlice(pageLogits, 0, NUM_PAGE_TYPES, temperature)
        val predPageType = DOM_PAGE_TYPES[argmax(pageProbs, 0, NUM_PAGE_TYPES)]

        // 1. Valid body candidate pool + calibrated neural prior probabilities
        val rawBodyIndices = ArrayList<Int>(n)
        val lowLinkBodyIndices = ArrayList<Int>(n)
        val bodyLogits = FloatArray(n) { -1e9f }
        for (i in 0 until n) {
            val el = feats.elements[i]
            val tname = el.normalName().lowercase(Locale.ROOT)
            val attrIc = "${el.id()} ${el.className()}"
            if (tname !in NON_BODY_TAGS && !DomPageFeaturizer.BOOK_INTRO_ATTR_RE.containsMatchIn(attrIc)) {
                rawBodyIndices.add(i)
                bodyLogits[i] = nodeLogits[i * NUM_NODE_ROLES + ROLE_CONTENT_BODY]
                if (feats.denseFeats[i][12] <= 0.38f) {
                    lowLinkBodyIndices.add(i)
                }
            }
        }
        val validBodyIndices = if (lowLinkBodyIndices.isNotEmpty()) lowLinkBodyIndices else rawBodyIndices

        if (validBodyIndices.isEmpty()) {
            val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
            return NeuralDomChapterExtraction(
                title = "",
                selector = "",
                paragraphs = emptyList(),
                text = "",
                cjkChars = 0,
                sameChapterNextPageUrl = null,
                nextChapterUrl = null,
                predictedPageType = predPageType,
                latencyMs = elapsed,
                confidence = 0f,
                topCandidates = emptyList(),
                nextPageCandidates = emptyList(),
                verified = false
            )
        }

        val validLogitArr = FloatArray(validBodyIndices.size) { k -> bodyLogits[validBodyIndices[k]] }
        val priorProbsValid = softmaxSlice(validLogitArr, 0, validLogitArr.size, temperature)
        val priorMap = HashMap<Int, Float>(validBodyIndices.size * 2)
        validBodyIndices.forEachIndexed { k, idx -> priorMap[idx] = priorProbsValid[k] }

        val rankedByLogit = validBodyIndices.sortedByDescending { bodyLogits[it] }

        // Build Top-4 closed-loop probe pool (+ cleanest inner prose descendants of Top-4, up to 6 containers)
        val probeIndices = ArrayList<Int>(6)
        probeIndices.addAll(rankedByLogit.take(4))
        for (outerIdx in ArrayList(probeIndices)) {
            val outerEl = feats.elements[outerIdx]
            var bestDesc = -1
            var bestDescSc = -1e9f
            for (j in validBodyIndices) {
                if (j in probeIndices) continue
                val candEl = feats.elements[j]
                if (isStrictDescendant(candEl, outerEl) && (feats.denseFeats[j][31] > 0.5f || feats.denseFeats[j][4] > 0.45f)) {
                    val sc = bodyLogits[j] + 2.0f * feats.denseFeats[j][31] + feats.denseFeats[j][18]
                    if (sc > bestDescSc) {
                        bestDescSc = sc
                        bestDesc = j
                    }
                }
            }
            if (bestDesc >= 0 && probeIndices.size < 6) {
                probeIndices.add(bestDesc)
            }
        }

        val probedInfo = HashMap<Int, ContainerNarrativeMetrics>(probeIndices.size * 2)
        for (idx in probeIndices) {
            probedInfo[idx] = DomPageFeaturizer.evaluateContainerNarrativeMetrics(feats.elements[idx])
        }
        if (probedInfo.values.all { it.totalCjk < 100 }) {
            var bestAlt = -1
            var bestAltSc = -1e9f
            for (j in validBodyIndices) {
                if (j !in probeIndices && (feats.denseFeats[j][31] > 0.5f || feats.denseFeats[j][4] > 0.48f)) {
                    val sc = bodyLogits[j] + feats.denseFeats[j][4] * 2.0f + feats.denseFeats[j][31]
                    if (sc > bestAltSc) {
                        bestAltSc = sc
                        bestAlt = j
                    }
                }
            }
            if (bestAlt >= 0) {
                probeIndices.add(bestAlt)
                probedInfo[bestAlt] = DomPageFeaturizer.evaluateContainerNarrativeMetrics(feats.elements[bestAlt])
            }
        }

        val maxNarCjk = maxOf(1, probedInfo.values.maxOf { it.narrativeCjk })
        val maxTotCjk = maxOf(1, probedInfo.values.maxOf { it.totalCjk })

        val utilities = HashMap<Int, Float>(probeIndices.size * 2)
        val qualityScores = HashMap<Int, Int>(probeIndices.size * 2)
        val ln401 = ln(401.0)

        for (idx in probeIndices) {
            val elK = feats.elements[idx]
            val mK = probedInfo.getValue(idx)
            val narK = mK.narrativeCjk
            val totK = mK.totalCjk
            val noiseK = mK.wrapperNoiseRatio
            var pEff = priorMap[idx] ?: 1e-4f

            val retention = if (maxNarCjk >= 60) narK.toFloat() / maxNarCjk.toFloat() else totK.toFloat() / maxTotCjk.toFloat()
            val effCjkForVol = if (narK >= 60) narK else (totK * 0.75f).toInt()
            val volFactor = minOf(1.0, ln(1.0 + maxOf(0, effCjkForVol).toDouble()) / ln401).toFloat()
            val narrativeQuality = 0.55f * retention + 0.45f * volFactor

            var wrapsCleanerInner = false
            for (innerIdx in probeIndices) {
                if (innerIdx == idx) continue
                val elIn = feats.elements[innerIdx]
                if (isStrictDescendant(elIn, elK)) {
                    val mIn = probedInfo.getValue(innerIdx)
                    val preserves75 = if (narK >= 80) {
                        mIn.narrativeCjk >= maxOf(80, (narK * 0.75f).toInt())
                    } else {
                        mIn.totalCjk >= maxOf(100, (totK * 0.80f).toInt())
                    }
                    val cleanerIn = mIn.wrapperNoiseRatio + 0.015f < noiseK ||
                        mIn.rawLinkCjk + 4 < mK.rawLinkCjk ||
                        (feats.denseFeats[innerIdx][18] > 0.5f && feats.denseFeats[innerIdx][30] + 0.015f < feats.denseFeats[idx][30])
                    if (preserves75 && cleanerIn) {
                        wrapsCleanerInner = true
                        break
                    }
                }
            }

            var drillBonus = 0f
            for (outerIdx in probeIndices) {
                if (outerIdx == idx) continue
                val elOut = feats.elements[outerIdx]
                if (isStrictDescendant(elK, elOut)) {
                    val mOut = probedInfo.getValue(outerIdx)
                    val preserves75 = if (mOut.narrativeCjk >= 80) {
                        narK >= maxOf(80, (mOut.narrativeCjk * 0.75f).toInt())
                    } else {
                        totK >= maxOf(100, (mOut.totalCjk * 0.80f).toInt())
                    }
                    val cleanerThanOut = noiseK + 0.015f < mOut.wrapperNoiseRatio ||
                        mK.rawLinkCjk + 4 < mOut.rawLinkCjk ||
                        (feats.denseFeats[idx][18] > 0.5f && feats.denseFeats[idx][30] + 0.015f < feats.denseFeats[outerIdx][30])
                    if (preserves75 && cleanerThanOut) {
                        pEff = maxOf(pEff, 0.85f * (priorMap[outerIdx] ?: 0f))
                        drillBonus = 1.0f
                    }
                }
            }

            val drillAdj = if (wrapsCleanerInner) -2.5f else drillBonus
            val linkDensPen = 3.0f * feats.denseFeats[idx][12]
            val tinyBubblePen = if (totK < 80 && maxTotCjk >= 140) 5.0f else 0f
            val uK = (1.0 * ln((pEff + 1e-4f).toDouble())).toFloat() +
                3.2f * narrativeQuality -
                4.5f * noiseK -
                linkDensPen -
                tinyBubblePen +
                drillAdj
            utilities[idx] = uK

            val qRaw = (100f * (0.65f * narrativeQuality + 0.35f * (1f - noiseK)) - (if (wrapsCleanerInner) 22f else 0f)).roundToInt()
            qualityScores[idx] = qRaw.coerceIn(0, 100)
        }

        val sortedProbe = probeIndices.sortedByDescending { utilities.getValue(it) }
        val bestBodyIdx = sortedProbe.first()
        val bestMetrics = probedInfo.getValue(bestBodyIdx)
        val paras = bestMetrics.paragraphs
        val cleanText = paras.joinToString("\n")
        val chosenSel = feats.selectors[bestBodyIdx]

        val postUtilArr = FloatArray(sortedProbe.size) { k -> utilities.getValue(sortedProbe[k]) }
        val postRaw = softmaxSlice(postUtilArr, 0, postUtilArr.size, 1.0f)
        val bestNodeProbs = softmaxSlice(nodeLogits, bestBodyIdx * NUM_NODE_ROLES, NUM_NODE_ROLES, temperature)
        var roleGate = minOf(
            1f,
            maxOf(0.25f, bestNodeProbs[ROLE_CONTENT_BODY] + if (bestMetrics.narrativeCjk >= 120) 0.55f else 0f)
        )

        val headTailSample = cleanText.take(500) + "\n" + cleanText.takeLast(300)
        val isHijackedSpam = DomPageFeaturizer.NON_NOVEL_HIJACK_RE.containsMatchIn(headTailSample)
        val verified = !isHijackedSpam &&
            bestMetrics.totalCjk >= 80 &&
            (bestMetrics.narrativeCjk >= 45 || (bestMetrics.totalCjk >= 120 && bestMetrics.punctChars >= 4)) &&
            bestMetrics.punctChars >= 3 &&
            bestMetrics.wrapperNoiseRatio <= 0.58f &&
            (predPageType != "ANTI_BOT_OR_ERROR" || (bestMetrics.narrativeCjk >= 180 && bestMetrics.wrapperNoiseRatio < 0.25f))
        if (!verified) {
            roleGate = minOf(roleGate, 0.18f)
        }

        val topCandidates = ArrayList<ScoredDomCandidate>(3)
        val seenSels = HashSet<String>(6)
        sortedProbe.forEachIndexed { rankPos, idx ->
            val selK = feats.selectors[idx]
            if (seenSels.add(selK) && topCandidates.size < 3) {
                val mK = probedInfo.getValue(idx)
                topCandidates.add(
                    ScoredDomCandidate(
                        selector = selK,
                        probability = (postRaw[rankPos] * roleGate).coerceIn(0f, 1f),
                        qualityScore = qualityScores.getValue(idx),
                        previewInfo = String.format(Locale.ROOT, "narCjk=%d,noise=%.2f", mK.narrativeCjk, mK.wrapperNoiseRatio)
                    )
                )
            }
        }
        val confidence = topCandidates.firstOrNull()?.probability ?: 0f

        // 2. CHAPTER_TITLE
        var bestTitleIdx = 0
        var bestTitleScore = -1e9f
        for (i in 0 until n) {
            val sc = nodeLogits[i * NUM_NODE_ROLES + ROLE_CHAPTER_TITLE]
            if (sc > bestTitleScore) {
                bestTitleScore = sc
                bestTitleIdx = i
            }
        }
        val title = if (bestTitleScore > nodeLogits[bestTitleIdx * NUM_NODE_ROLES + ROLE_OTHER]) {
            feats.elements[bestTitleIdx].text().trim().take(80)
        } else {
            ""
        }

        // 3. Forward-Only SAME_CHAPTER_NEXT_PAGE + Top-3 `nextPageCandidates` vs NEXT_CHAPTER
        data class RawSubCand(val logit: Float, val url: String, val label: String, val roleProb: Float)
        val rawSubCands = ArrayList<RawSubCand>()
        var bestNextChUrl: String? = null
        var bestNextChScore = -1e9f
        val curSubIdx = DomPageFeaturizer.extractSubpageIndex(pageUrl)

        for (i in 0 until n) {
            val el = feats.elements[i]
            if (el.normalName().lowercase(Locale.ROOT) != "a") continue
            val normTxt = DomPageFeaturizer.normalizeNavLabel(el.text())
            if (DomPageFeaturizer.PREV_CHAPTER_TEXT_RE.matches(normTxt) || normTxt.contains("上一")) continue
            val href = el.absUrl("href").ifBlank { DomPageFeaturizer.resolveUrlSafe(pageUrl, el.attr("href")) }.trim()
            if (href.isEmpty() || href.startsWith("javascript:", ignoreCase = true) || href == "#") continue

            val candSubIdx = DomPageFeaturizer.extractSubpageIndex(href)
            val canBeForwardSub = (pageUrl.isBlank() && DomPageFeaturizer.SUBPAGE_HREF_RE.containsMatchIn(href)) ||
                (candSubIdx >= 1 && candSubIdx > curSubIdx && DomPageFeaturizer.isForwardSubpageLink(pageUrl, href, normTxt))

            val base = i * NUM_NODE_ROLES
            val otherSc = nodeLogits[base + ROLE_OTHER]
            val subSc = nodeLogits[base + ROLE_SAME_CHAPTER_NEXT_PAGE]
            val nxtSc = nodeLogits[base + ROLE_NEXT_CHAPTER]
            val predRole = argmax(nodeLogits, base, NUM_NODE_ROLES)

            val isSubpage = canBeForwardSub && (
                predRole == ROLE_SAME_CHAPTER_NEXT_PAGE ||
                    (subSc > otherSc && subSc > nxtSc) ||
                    (feats.denseFeats[i][27] > 0.5f && maxOf(subSc, nxtSc) > otherSc)
                )
            val isNextCh = !isSubpage && (predRole == ROLE_NEXT_CHAPTER || nxtSc > otherSc)

            if (isSubpage) {
                val aProbs = softmaxSlice(nodeLogits, base, NUM_NODE_ROLES, temperature)
                rawSubCands.add(RawSubCand(subSc, href, normTxt.ifEmpty { "subpage" }, aProbs[ROLE_SAME_CHAPTER_NEXT_PAGE]))
            } else if (isNextCh && nxtSc > bestNextChScore) {
                bestNextChScore = nxtSc
                bestNextChUrl = href
            }
        }

        rawSubCands.sortByDescending { it.logit }
        val nextPageCandidates = ArrayList<ScoredDomCandidate>(3)
        val seenSubUrls = HashSet<String>()
        for (sc in rawSubCands) {
            if (seenSubUrls.add(sc.url) && nextPageCandidates.size < 3) {
                val pRole = sc.roleProb.coerceIn(0.01f, 0.999f)
                nextPageCandidates.add(
                    ScoredDomCandidate(
                        selector = sc.url,
                        probability = pRole,
                        qualityScore = (pRole * 100f).roundToInt().coerceIn(50, 100),
                        previewInfo = sc.label
                    )
                )
            }
        }
        val bestSubUrl = nextPageCandidates.firstOrNull()?.selector

        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
        return NeuralDomChapterExtraction(
            title = title,
            selector = chosenSel,
            paragraphs = paras,
            text = cleanText,
            cjkChars = bestMetrics.totalCjk,
            sameChapterNextPageUrl = bestSubUrl,
            nextChapterUrl = bestNextChUrl,
            predictedPageType = predPageType,
            latencyMs = elapsedMs,
            confidence = confidence,
            topCandidates = topCandidates,
            nextPageCandidates = nextPageCandidates,
            verified = verified
        )
    }

    override fun extractTocChaptersFromHtml(htmlDoc: String, tocUrl: String): NeuralDomTocExtraction {
        check(!closed.get()) { "NovelDomTranscoderOnnxModel has been closed" }
        val t0 = System.nanoTime()
        val feats = DomPageFeaturizer.featurizeRealHtmlPage(htmlDoc, tocUrl)
        val n = feats.elements.size
        if (n == 0) {
            return NeuralDomTocExtraction(
                chapters = emptyList(),
                mainContainerSelector = "",
                decoyRejectedCount = 0,
                predictedPageType = "ANTI_BOT_OR_ERROR",
                latencyMs = 0L,
                verified = false
            )
        }

        val (nodeLogits, pageLogits) = runSession(feats)
        val predPageType = DOM_PAGE_TYPES[argmax(softmaxSlice(pageLogits, 0, NUM_PAGE_TYPES, temperature), 0, NUM_PAGE_TYPES)]
        val hasFullTocOnPage = (0 until n).any { feats.denseFeats[it][17] > 0.5f }

        // 1. Detail -> Full TOC Two-Hop Top-3 Probabilistic Candidates (`viewAllTocCandidates`)
        data class RawHopCand(val utility: Float, val url: String, val label: String)
        val hopRawList = ArrayList<RawHopCand>()
        val normTocBase = tocUrl.trim().trimEnd('/')

        for (i in 0 until n) {
            val el = feats.elements[i]
            val tn = el.normalName().lowercase(Locale.ROOT)
            val base = i * NUM_NODE_ROLES
            val hopSc = nodeLogits[base + ROLE_VIEW_ALL_TOC_LINK]
            val otherSc = nodeLogits[base + ROLE_OTHER]
            val predRole = argmax(nodeLogits, base, NUM_NODE_ROLES)
            if (tn == "a") {
                val href = el.absUrl("href").ifBlank { DomPageFeaturizer.resolveUrlSafe(tocUrl, el.attr("href")) }.trim()
                if (href.isEmpty() || href.startsWith("javascript:", ignoreCase = true) || href.endsWith("#")) continue
                if (normTocBase.isNotEmpty() && href.trimEnd('/') == normTocBase) continue

                val normTxt = DomPageFeaturizer.normalizeNavLabel(el.text())
                val hasHrefCue = DomPageFeaturizer.VIEW_ALL_TOC_HREF_RE.containsMatchIn(href)
                val hasTxtCue = DomPageFeaturizer.VIEW_ALL_TOC_TEXT_RE.containsMatchIn(normTxt)
                if (predRole == ROLE_VIEW_ALL_TOC_LINK ||
                    hopSc > otherSc - 0.6f ||
                    feats.denseFeats[i][33] > 0.5f ||
                    hasHrefCue ||
                    hasTxtCue
                ) {
                    val isStartReadLeaf = DomPageFeaturizer.START_READING_TEXT_RE.matches(normTxt) ||
                        DomPageFeaturizer.CHAPTER_LEAF_HREF_RE.containsMatchIn(href)
                    val candU = (hopSc - otherSc) / temperature +
                        3.0f * feats.denseFeats[i][33] +
                        (if (hasHrefCue) 1.2f else 0f) -
                        (if (isStartReadLeaf && !hasHrefCue) 1.8f else 0f)
                    hopRawList.add(RawHopCand(candU, href, el.text().trim().take(32)))
                }
            } else if (tn == "meta" && el.attr("property").lowercase(Locale.ROOT).contains("read_url")) {
                val cUrl = DomPageFeaturizer.resolveUrlSafe(tocUrl, el.attr("content")).trim()
                if (cUrl.isNotEmpty() && (normTocBase.isEmpty() || cUrl.trimEnd('/') != normTocBase)) {
                    hopRawList.add(RawHopCand(2.5f, cUrl, "meta:og:novel:read_url"))
                }
            }
        }

        hopRawList.sortByDescending { it.utility }
        val dedupHops = ArrayList<RawHopCand>(4)
        val seenHopUrls = HashSet<String>()
        for (hc in hopRawList) {
            if (seenHopUrls.add(hc.url)) {
                dedupHops.add(hc)
                if (dedupHops.size >= 4) break
            }
        }

        val viewAllTocCandidates = ArrayList<ScoredDomCandidate>(3)
        if (dedupHops.isNotEmpty()) {
            val hopUtilArr = FloatArray(dedupHops.size) { k -> dedupHops[k].utility }
            val hopProbs = softmaxSlice(hopUtilArr, 0, hopUtilArr.size, 1.0f)
            val topClamped = dedupHops[0].utility.coerceIn(-6f, 6f)
            val topGate = (1.0 / (1.0 + exp(-topClamped.toDouble()))).toFloat().coerceAtLeast(0.35f)
            for (idxH in 0 until minOf(3, dedupHops.size)) {
                val hc = dedupHops[idxH]
                val pH = (hopProbs[idxH] * topGate).coerceIn(0.01f, 0.999f)
                val qH = (50f + 12f * hc.utility).roundToInt().coerceIn(10, 100)
                viewAllTocCandidates.add(
                    ScoredDomCandidate(
                        selector = hc.url,
                        probability = pH,
                        qualityScore = qH,
                        previewInfo = hc.label
                    )
                )
            }
        }
        val bestHopUrl = viewAllTocCandidates.firstOrNull()?.selector

        // 2. Multi-Page TOC Pagination (`ROLE_TOC_NEXT_PAGE` + `<select>` `ROLE_TOC_PAGE_SELECT`)
        var bestNextTocUrl: String? = null
        var bestNextTocSc = -1e9f
        val selectUrls = ArrayList<String>()
        val seenSelectUrls = HashSet<String>()
        for (i in 0 until n) {
            val el = feats.elements[i]
            val tn = el.normalName().lowercase(Locale.ROOT)
            val base = i * NUM_NODE_ROLES
            val predRole = argmax(nodeLogits, base, NUM_NODE_ROLES)
            if (tn == "select" && (
                    predRole == ROLE_TOC_PAGE_SELECT ||
                        nodeLogits[base + ROLE_TOC_PAGE_SELECT] > nodeLogits[base + ROLE_OTHER] ||
                        feats.denseFeats[i][35] > 0.5f
                    )
            ) {
                val onchange = el.attr("onchange")
                for (opt in el.select("option")) {
                    val rawVal = opt.attr("value").trim()
                    if (rawVal.isEmpty()) continue
                    val resolved = resolveSelectOptionUrl(tocUrl, rawVal, onchange)
                    if (resolved.isNotEmpty() && seenSelectUrls.add(resolved)) {
                        selectUrls.add(resolved)
                    }
                }
            } else if (tn == "a") {
                val ntSc = nodeLogits[base + ROLE_TOC_NEXT_PAGE]
                val normATxt = DomPageFeaturizer.normalizeNavLabel(el.text())
                val isExplicitTocNext = feats.denseFeats[i][34] > 0.5f &&
                    DomPageFeaturizer.TOC_NEXT_PAGE_TEXT_RE.matches(normATxt)
                if (predRole == ROLE_TOC_NEXT_PAGE ||
                    (ntSc > nodeLogits[base + ROLE_OTHER] && feats.denseFeats[i][34] > 0.5f) ||
                    isExplicitTocNext
                ) {
                    val href = el.absUrl("href").ifBlank { DomPageFeaturizer.resolveUrlSafe(tocUrl, el.attr("href")) }.trim()
                    val candSc = if (isExplicitTocNext) maxOf(ntSc, 0.5f) else ntSc
                    if (href.isNotEmpty() && !href.startsWith("javascript:", ignoreCase = true) && !href.endsWith("#") && candSc > bestNextTocSc) {
                        bestNextTocSc = candSc
                        bestNextTocUrl = href
                    }
                }
            }
        }

        // 3. Top-4 TOC Container Closed-Loop Adaptive Verifier (`stemHomogeneity` + sequence continuity)
        var decoyRejected = 0
        val rejectedTocCands = ArrayList<Pair<Float, Int>>()
        val validTocIndices = ArrayList<Int>()
        val tocLogits = HashMap<Int, Float>()
        val minRescueALog = (ln(9.0) / 6.0 - 1e-4).toFloat()

        for (i in 0 until n) {
            val tname = feats.elements[i].normalName().lowercase(Locale.ROOT)
            if (tname !in TOC_CONTAINER_TAGS) continue
            val base = i * NUM_NODE_ROLES
            val mainSc = nodeLogits[base + ROLE_TOC_MAIN_LIST]
            val decoySc = nodeLogits[base + ROLE_TOC_LATEST_DECOY]
            val predRole = argmax(nodeLogits, base, NUM_NODE_ROLES)

            val isShortDescendingDecoy = hasFullTocOnPage &&
                feats.denseFeats[i][16] > 0.5f &&
                (feats.denseFeats[i][15] > 0.55f || feats.denseFeats[i][19] > 0.5f)
            if (predRole == ROLE_TOC_LATEST_DECOY || decoySc > mainSc || isShortDescendingDecoy) {
                decoyRejected += 1
                if (!isShortDescendingDecoy && feats.denseFeats[i][10] >= minRescueALog) {
                    rejectedTocCands.add(mainSc to i)
                }
                continue
            }
            validTocIndices.add(i)
            tocLogits[i] = mainSc
        }

        var validTopMaxCh = 0
        if (validTocIndices.isNotEmpty()) {
            for (idxChk in validTocIndices.sortedByDescending { tocLogits.getValue(it) }.take(4)) {
                validTopMaxCh = maxOf(validTopMaxCh, extractTocTrialFromContainer(feats.elements[idxChk], tocUrl).chapters.size)
            }
        }
        if (validTopMaxCh < 6 && rejectedTocCands.isNotEmpty()) {
            rejectedTocCands.sortByDescending { it.first }
            for ((scR, idxR) in rejectedTocCands.take(4)) {
                val trR = extractTocTrialFromContainer(feats.elements[idxR], tocUrl)
                if (trR.chapters.size >= 8) {
                    validTocIndices.add(idxR)
                    tocLogits[idxR] = scR
                    decoyRejected = maxOf(0, decoyRejected - 1)
                }
            }
        }

        if (validTocIndices.isEmpty()) {
            val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
            return NeuralDomTocExtraction(
                chapters = emptyList(),
                mainContainerSelector = "",
                decoyRejectedCount = decoyRejected,
                predictedPageType = predPageType,
                latencyMs = elapsed,
                viewAllTocUrl = bestHopUrl,
                nextTocPageUrl = bestNextTocUrl,
                selectPaginationUrls = selectUrls,
                confidence = viewAllTocCandidates.firstOrNull()?.probability ?: 0f,
                topTocCandidates = emptyList(),
                viewAllTocCandidates = viewAllTocCandidates,
                verified = viewAllTocCandidates.isNotEmpty()
            )
        }

        val rankedToc = validTocIndices.sortedByDescending { tocLogits.getValue(it) }
        val priorTocArr = FloatArray(rankedToc.size) { k -> tocLogits.getValue(rankedToc[k]) }
        val priorTocProbs = softmaxSlice(priorTocArr, 0, priorTocArr.size, temperature)
        val priorTocMap = HashMap<Int, Float>(rankedToc.size * 2)
        rankedToc.forEachIndexed { k, idx -> priorTocMap[idx] = priorTocProbs[k] }

        val probeToc = ArrayList<Int>(6)
        probeToc.addAll(rankedToc.take(4))
        for (outerIdx in ArrayList(probeToc)) {
            val outerEl = feats.elements[outerIdx]
            for (j in rankedToc) {
                if (j in probeToc) continue
                if (isStrictDescendant(feats.elements[j], outerEl) && feats.denseFeats[j][11] > 0.35f) {
                    probeToc.add(j)
                    if (probeToc.size >= 6) break
                }
            }
        }

        val trials = HashMap<Int, TocContainerTrial>(probeToc.size * 2)
        for (idx in probeToc) {
            trials[idx] = extractTocTrialFromContainer(feats.elements[idx], tocUrl)
        }
        val maxProbeChapters = trials.values.maxOfOrNull { it.chapters.size } ?: 0

        val tocUtilities = HashMap<Int, Float>(probeToc.size * 2)
        val tocQScores = HashMap<Int, Int>(probeToc.size * 2)
        val ln31 = ln(31.0)

        for (idx in probeToc) {
            val tr = trials.getValue(idx)
            val cntK = tr.chapters.size
            var pEff = priorTocMap[idx] ?: 1e-4f
            val countSc = minOf(1.0, ln(1.0 + cntK.toDouble()) / ln31).toFloat()
            val stemH = tr.stemHomogeneity
            val titleR = tr.chTitleRate
            val seqC = tr.seqContinuity

            var wrapsInnerToc = false
            val elK = feats.elements[idx]
            for (innerIdx in probeToc) {
                if (innerIdx == idx) continue
                if (isStrictDescendant(feats.elements[innerIdx], elK)) {
                    val cntIn = trials.getValue(innerIdx).chapters.size
                    if (cntIn >= 8 && cntIn >= (cntK * 0.80f).toInt()) {
                        wrapsInnerToc = true
                        break
                    }
                }
            }
            for (outerIdx in probeToc) {
                if (outerIdx != idx && isStrictDescendant(elK, feats.elements[outerIdx])) {
                    val cntOut = trials.getValue(outerIdx).chapters.size
                    if (cntK >= 8 && cntK >= (cntOut * 0.80f).toInt()) {
                        pEff = maxOf(pEff, 0.90f * (priorTocMap[outerIdx] ?: 0f))
                    }
                }
            }

            val tinyWidgetPen = if (cntK < 6 && maxProbeChapters >= 8) 8.0f else 0f
            val emptyPen = if (cntK < 3) 4.0f else if (stemH < 0.45f && titleR < 0.35f && cntK < 18) 1.5f else 0f
            val wrapPen = if (wrapsInnerToc) 0.75f else 0f
            val uT = (1.0 * ln((pEff + 1e-4f).toDouble())).toFloat() +
                2.6f * stemH +
                2.2f * countSc +
                1.8f * titleR +
                1.2f * seqC -
                emptyPen -
                tinyWidgetPen -
                wrapPen
            tocUtilities[idx] = uT

            val qT = (100f * (0.35f * stemH + 0.30f * countSc + 0.20f * titleR + 0.15f * seqC) -
                (if (wrapsInnerToc) 12f else 0f) -
                (if (tinyWidgetPen > 0f) 35f else 0f)).roundToInt()
            tocQScores[idx] = qT.coerceIn(0, 100)
        }

        val sortedToc = probeToc.sortedByDescending { tocUtilities.getValue(it) }
        val bestIdx = sortedToc.first()
        val bestTrial = trials.getValue(bestIdx)
        if (bestTrial.trimmedDecoy) {
            decoyRejected += 1
        }

        val tocPostArr = FloatArray(sortedToc.size) { k -> tocUtilities.getValue(sortedToc[k]) }
        val tocPost = softmaxSlice(tocPostArr, 0, tocPostArr.size, 1.0f)
        val bestCnt = bestTrial.chapters.size
        val verified = (bestCnt >= 3 && (bestTrial.stemHomogeneity >= 0.45f || bestTrial.chTitleRate >= 0.30f)) ||
            (bestCnt >= 18 && (bestTrial.stemHomogeneity >= 0.25f || bestTrial.chTitleRate >= 0.12f || bestTrial.seqContinuity >= 0.55f)) ||
            viewAllTocCandidates.isNotEmpty()
        val tocGate = if (bestTrial.chapters.size >= 6 && verified) 0.96f else if (verified) 0.65f else 0.15f

        val topTocCandidates = ArrayList<ScoredDomCandidate>(3)
        val seenTocSels = HashSet<String>(6)
        sortedToc.forEachIndexed { rankPos, idx ->
            val selT = feats.selectors[idx]
            if (seenTocSels.add(selT) && topTocCandidates.size < 3) {
                val trK = trials.getValue(idx)
                topTocCandidates.add(
                    ScoredDomCandidate(
                        selector = selT,
                        probability = (tocPost[rankPos] * tocGate).coerceIn(0f, 1f),
                        qualityScore = tocQScores.getValue(idx),
                        previewInfo = String.format(Locale.ROOT, "chapters=%d,stem=%.2f", trK.chapters.size, trK.stemHomogeneity)
                    )
                )
            }
        }

        val confidence = topTocCandidates.firstOrNull()?.probability ?: 0f
        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
        return NeuralDomTocExtraction(
            chapters = bestTrial.chapters,
            mainContainerSelector = feats.selectors[bestIdx],
            decoyRejectedCount = decoyRejected,
            predictedPageType = predPageType,
            latencyMs = elapsedMs,
            viewAllTocUrl = bestHopUrl,
            nextTocPageUrl = bestNextTocUrl,
            selectPaginationUrls = selectUrls,
            confidence = confidence,
            topTocCandidates = topTocCandidates,
            viewAllTocCandidates = viewAllTocCandidates,
            verified = verified
        )
    }

    override fun extractSearchBooksFromHtml(htmlDoc: String, pageUrl: String): NeuralDomSearchExtraction {
        check(!closed.get()) { "NovelDomTranscoderOnnxModel has been closed" }
        val t0 = System.nanoTime()
        val feats = DomPageFeaturizer.featurizeRealHtmlPage(htmlDoc, pageUrl)
        val n = feats.elements.size
        if (n == 0) {
            return NeuralDomSearchExtraction(emptyList(), "ANTI_BOT_OR_ERROR", 0L)
        }

        val (nodeLogits, pageLogits) = runSession(feats)
        val predPageType = DOM_PAGE_TYPES[argmax(softmaxSlice(pageLogits, 0, NUM_PAGE_TYPES, temperature), 0, NUM_PAGE_TYPES)]

        val cardIndices = ArrayList<Int>()
        for (i in 0 until n) {
            if (feats.denseFeats[i][42] > 0.5f) continue
            val base = i * NUM_NODE_ROLES
            val predRole = argmax(nodeLogits, base, NUM_NODE_ROLES)
            if (predRole == ROLE_SEARCH_RESULT_ITEM ||
                nodeLogits[base + ROLE_SEARCH_RESULT_ITEM] > nodeLogits[base + ROLE_OTHER] - 0.35f
            ) {
                cardIndices.add(i)
            }
        }

        val innerCards = cardIndices.filter { i ->
            cardIndices.count { j -> j != i && isStrictDescendant(feats.elements[j], feats.elements[i]) } < 2
        }

        val books = ArrayList<NeuralDomSearchBookItem>()
        val seenUrls = HashSet<String>()

        for (ci in innerCards) {
            val cardEl = feats.elements[ci]
            val cardProbs = softmaxSlice(nodeLogits, ci * NUM_NODE_ROLES, NUM_NODE_ROLES, temperature)
            val cardProb = cardProbs[ROLE_SEARCH_RESULT_ITEM]
            var bestAnchor: Element? = null
            var bestProb = cardProb
            var bestSc = -1e9f
            for (j in 0 until n) {
                val candEl = feats.elements[j]
                if (candEl.normalName().lowercase(Locale.ROOT) != "a") continue
                if (!isStrictDescendant(candEl, cardEl)) continue
                val t = DomPageFeaturizer.extractBookTitleFromAnchor(candEl)
                if (t.isEmpty() || t.length > 40 ||
                    DomPageFeaturizer.CHAPTER_TITLE_RE.containsMatchIn(t) ||
                    DomPageFeaturizer.TOC_NAV_NOISE_RE.matches(DomPageFeaturizer.normalizeNavLabel(t))
                ) {
                    continue
                }
                val jBase = j * NUM_NODE_ROLES
                val sc = nodeLogits[jBase + ROLE_BOOK_TITLE_LINK] - nodeLogits[jBase + ROLE_OTHER] + 1.5f * feats.denseFeats[j][40]
                if (sc > bestSc) {
                    bestSc = sc
                    bestAnchor = candEl
                    val aProbs = softmaxSlice(nodeLogits, jBase, NUM_NODE_ROLES, temperature)
                    bestProb = maxOf(cardProb, aProbs[ROLE_BOOK_TITLE_LINK])
                }
            }
            if (bestAnchor == null) {
                bestAnchor = cardEl.select("a[href]").take(6).firstOrNull { a ->
                    val t = DomPageFeaturizer.extractBookTitleFromAnchor(a)
                    val rh = a.attr("href").trim()
                    t.length in 1..40 &&
                        rh.isNotEmpty() &&
                        !rh.startsWith("javascript:", ignoreCase = true) &&
                        !rh.startsWith("#") &&
                        !DomPageFeaturizer.CHAPTER_TITLE_RE.containsMatchIn(t) &&
                        !DomPageFeaturizer.TOC_NAV_NOISE_RE.matches(DomPageFeaturizer.normalizeNavLabel(t))
                }
            }
            if (bestAnchor != null) {
                val bUrl = bestAnchor.absUrl("href")
                    .ifBlank { DomPageFeaturizer.resolveUrlSafe(pageUrl, bestAnchor.attr("href")) }
                    .trim()
                val bName = DomPageFeaturizer.extractBookTitleFromAnchor(bestAnchor)
                if (bUrl.isNotEmpty() && bName.isNotEmpty() && seenUrls.add(bUrl)) {
                    val cardText = cardEl.text()
                    val author = AUTHOR_EXTRACT_RE.find(cardText)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                    val latest = cardEl.select("a[href]")
                        .firstOrNull { it !== bestAnchor && DomPageFeaturizer.CHAPTER_TITLE_RE.containsMatchIn(it.text()) }
                        ?.text()?.trim().orEmpty()
                    books.add(
                        NeuralDomSearchBookItem(
                            name = bName,
                            bookUrl = bUrl,
                            author = author,
                            lastChapter = latest,
                            probability = bestProb.coerceIn(0.05f, 0.999f)
                        )
                    )
                }
            }
        }

        if (books.isEmpty()) {
            data class CandLink(val sc: Float, val title: String, val url: String, val prob: Float)
            val candLinks = ArrayList<CandLink>()
            for (i in 0 until n) {
                val el = feats.elements[i]
                if (el.normalName().lowercase(Locale.ROOT) != "a") continue
                val base = i * NUM_NODE_ROLES
                val sc = nodeLogits[base + ROLE_BOOK_TITLE_LINK]
                val otherSc = nodeLogits[base + ROLE_OTHER]
                val rawHref = el.attr("href").trim()
                val isStrongBookA = feats.denseFeats[i][40] > 0.5f && DomPageFeaturizer.BOOK_CARD_HREF_RE.containsMatchIn(rawHref)
                if (argmax(nodeLogits, base, NUM_NODE_ROLES) == ROLE_BOOK_TITLE_LINK ||
                    sc > otherSc - 0.55f ||
                    isStrongBookA
                ) {
                    val t = DomPageFeaturizer.extractBookTitleFromAnchor(el)
                    val bUrl = el.absUrl("href").ifBlank { DomPageFeaturizer.resolveUrlSafe(pageUrl, rawHref) }.trim()
                    if (t.length in 1..40 && bUrl.isNotEmpty() &&
                        !DomPageFeaturizer.CHAPTER_TITLE_RE.containsMatchIn(t) &&
                        !DomPageFeaturizer.TOC_NAV_NOISE_RE.matches(DomPageFeaturizer.normalizeNavLabel(t))
                    ) {
                        val aProbs = softmaxSlice(nodeLogits, base, NUM_NODE_ROLES, temperature)
                        val pA = maxOf(if (isStrongBookA) 0.25f else 0.05f, aProbs[ROLE_BOOK_TITLE_LINK]).coerceAtMost(0.999f)
                        candLinks.add(CandLink((sc - otherSc) + 2.5f * feats.denseFeats[i][40], t, bUrl, pA))
                    }
                }
            }
            candLinks.sortByDescending { it.sc }
            for (c in candLinks.take(20)) {
                if (seenUrls.add(c.url)) {
                    books.add(NeuralDomSearchBookItem(name = c.title, bookUrl = c.url, probability = c.prob))
                }
            }
        }

        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
        return NeuralDomSearchExtraction(books = books, predictedPageType = predPageType, latencyMs = elapsedMs)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            session.close()
        }
    }

    private data class TocContainerTrial(
        val chapters: List<NeuralDomTocChapterLink>,
        val trimmedDecoy: Boolean,
        val stemHomogeneity: Float,
        val chTitleRate: Float,
        val seqContinuity: Float
    )

    private fun extractTocTrialFromContainer(chosen: Element, tocUrl: String): TocContainerTrial {
        val (anchorElements, trimmedSharedDecoy) = collectMainTocAnchors(chosen)
        val rawLinks = ArrayList<NeuralDomTocChapterLink>(anchorElements.size)
        for (a in anchorElements) {
            val title = a.text().trim()
            val normTitle = DomPageFeaturizer.normalizeNavLabel(title)
            if (title.isEmpty() || DomPageFeaturizer.TOC_NAV_NOISE_RE.matches(normTitle)) continue
            val rawHref = a.absUrl("href").ifBlank { DomPageFeaturizer.resolveUrlSafe(tocUrl, a.attr("href")) }.trim()
            if (rawHref.isEmpty() || rawHref.startsWith("javascript:", ignoreCase = true) || rawHref.contains('#')) continue
            if (DomPageFeaturizer.CHAPTER_TITLE_RE.containsMatchIn(title) || title.length >= 2) {
                rawLinks.add(NeuralDomTocChapterLink(title = title, url = rawHref))
            }
        }

        val totalChapterMatches = rawLinks.count { DomPageFeaturizer.CHAPTER_TITLE_RE.containsMatchIn(it.title) }
        var startOffset = 0
        if (totalChapterMatches >= 10) {
            while (startOffset < minOf(5, rawLinks.size) &&
                !DomPageFeaturizer.CHAPTER_TITLE_RE.containsMatchIn(rawLinks[startOffset].title) &&
                rawLinks[startOffset].title.length <= 10
            ) {
                startOffset += 1
            }
        }

        var dupTrimmed = false
        if (rawLinks.size - startOffset >= 24) {
            var dupPrefixLen = 0
            for (k in minOf(20, (rawLinks.size - startOffset) / 3) downTo 1) {
                val tailUrls = HashSet<String>(rawLinks.size - startOffset - k)
                for (idx in (startOffset + k) until rawLinks.size) {
                    tailUrls.add(rawLinks[idx].url)
                }
                val allInTail = (startOffset until (startOffset + k)).all { idx -> rawLinks[idx].url in tailUrls }
                if (allInTail) {
                    dupPrefixLen = k
                    break
                }
            }
            if (dupPrefixLen > 0) {
                startOffset += dupPrefixLen
                dupTrimmed = true
            }
        }

        val links = ArrayList<NeuralDomTocChapterLink>(maxOf(0, rawLinks.size - startOffset))
        val seenUrls = HashSet<String>()
        for (idx in startOffset until rawLinks.size) {
            val item = rawLinks[idx]
            if (seenUrls.add(item.url)) {
                links.add(item)
            }
        }

        if (links.size >= 15) {
            val sampleNums = links.take(80).mapNotNull { FIRST_INT_RE.find(it.title)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            if (sampleNums.size >= 10) {
                var descP = 0
                var ascP = 0
                for (k in 0 until (sampleNums.size - 1)) {
                    if (sampleNums[k + 1] < sampleNums[k]) descP += 1
                    else if (sampleNums[k + 1] > sampleNums[k]) ascP += 1
                }
                if (descP.toFloat() / maxOf(1, descP + ascP).toFloat() >= 0.70f) {
                    links.reverse()
                }
            }
        }

        if (links.isEmpty()) {
            return TocContainerTrial(emptyList(), trimmedSharedDecoy || dupTrimmed, 0f, 0f, 0f)
        }

        val sampleLinks = links.take(120)
        val bucketCounts = HashMap<String, Int>(sampleLinks.size)
        var maxBucketCnt = 0
        var titleMatchCnt = 0
        for (lk in sampleLinks) {
            if (DomPageFeaturizer.CHAPTER_TITLE_RE.containsMatchIn(lk.title)) titleMatchCnt += 1
            val bkt = DomPageFeaturizer.urlBookStemBucket(lk.url)
            if (bkt.isNotEmpty()) {
                val c = (bucketCounts[bkt] ?: 0) + 1
                bucketCounts[bkt] = c
                if (c > maxBucketCnt) maxBucketCnt = c
            }
        }
        val stemHomogeneity = maxBucketCnt.toFloat() / sampleLinks.size.toFloat()
        val chTitleRate = titleMatchCnt.toFloat() / sampleLinks.size.toFloat()

        val numsAfter = sampleLinks.take(80).mapNotNull { FIRST_INT_RE.find(it.title)?.groupValues?.getOrNull(1)?.toIntOrNull() }
        val seqContinuity = if (numsAfter.size >= 2) {
            var ascA = 0
            var descA = 0
            for (k in 0 until (numsAfter.size - 1)) {
                if (numsAfter[k + 1] > numsAfter[k]) ascA += 1
                else if (numsAfter[k + 1] < numsAfter[k]) descA += 1
            }
            var seq = ascA.toFloat() / maxOf(1, ascA + descA).toFloat()
            if (numsAfter.first() <= 5) seq = minOf(1f, seq + 0.15f)
            seq
        } else {
            if (chTitleRate >= 0.5f) 0.5f else 0.2f
        }

        return TocContainerTrial(
            chapters = links,
            trimmedDecoy = trimmedSharedDecoy || dupTrimmed,
            stemHomogeneity = stemHomogeneity,
            chTitleRate = chTitleRate,
            seqContinuity = seqContinuity
        )
    }

    private fun resolveSelectOptionUrl(tocUrl: String, rawValue: String, onchange: String): String {
        if (rawValue.contains('/') || rawValue.endsWith(".html", ignoreCase = true) ||
            rawValue.endsWith(".htm", ignoreCase = true) || rawValue.contains("page=", ignoreCase = true)
        ) {
            return DomPageFeaturizer.resolveUrlSafe(tocUrl, rawValue)
        }
        if (rawValue.all { it.isDigit() } && onchange.isNotBlank()) {
            val m = ONCHANGE_TPL_RE.find(onchange)
            if (m != null) {
                val synthesized = m.groupValues[1] + rawValue + m.groupValues[2]
                return DomPageFeaturizer.resolveUrlSafe(tocUrl, synthesized)
            }
        }
        return ""
    }

    private fun runSession(feats: ExtractedDomPageFeatures): Pair<FloatArray, FloatArray> {
        val n = feats.elements.size
        val attrFlat = LongArray(n * 6)
        val textFlat = LongArray(n * DomPageFeaturizer.NUM_TEXT_HASH_SLOTS)
        val denseFlat = FloatArray(n * DomPageFeaturizer.NUM_DENSE_FEATURES)
        val nodeMask = LongArray(n) { 1L }

        for (i in 0 until n) {
            System.arraycopy(feats.attrHashIds[i], 0, attrFlat, i * 6, 6)
            System.arraycopy(
                feats.textHashIds[i],
                0,
                textFlat,
                i * DomPageFeaturizer.NUM_TEXT_HASH_SLOTS,
                DomPageFeaturizer.NUM_TEXT_HASH_SLOTS
            )
            System.arraycopy(
                feats.denseFeats[i],
                0,
                denseFlat,
                i * DomPageFeaturizer.NUM_DENSE_FEATURES,
                DomPageFeaturizer.NUM_DENSE_FEATURES
            )
        }

        val inputs = LinkedHashMap<String, OnnxTensor>(7)
        return try {
            inputs[IN_TAG_IDS] = OnnxTensor.createTensor(environment, LongBuffer.wrap(feats.tagIds), longArrayOf(1L, n.toLong()))
            inputs[IN_PARENT_TAG_IDS] = OnnxTensor.createTensor(environment, LongBuffer.wrap(feats.parentTagIds), longArrayOf(1L, n.toLong()))
            inputs[IN_DEPTH_IDS] = OnnxTensor.createTensor(environment, LongBuffer.wrap(feats.depthIds), longArrayOf(1L, n.toLong()))
            inputs[IN_ATTR_HASH_IDS] = OnnxTensor.createTensor(environment, LongBuffer.wrap(attrFlat), longArrayOf(1L, n.toLong(), 6L))
            inputs[IN_TEXT_HASH_IDS] = OnnxTensor.createTensor(
                environment,
                LongBuffer.wrap(textFlat),
                longArrayOf(1L, n.toLong(), DomPageFeaturizer.NUM_TEXT_HASH_SLOTS.toLong())
            )
            inputs[IN_DENSE_FEATS] = OnnxTensor.createTensor(
                environment,
                FloatBuffer.wrap(denseFlat),
                longArrayOf(1L, n.toLong(), DomPageFeaturizer.NUM_DENSE_FEATURES.toLong())
            )
            inputs[IN_NODE_MASK] = OnnxTensor.createTensor(environment, LongBuffer.wrap(nodeMask), longArrayOf(1L, n.toLong()))

            session.run(inputs).use { result ->
                val nodeLogits = readFloatTensor(result, OUT_NODE_ROLE_LOGITS, n * NUM_NODE_ROLES)
                val pageLogits = readFloatTensor(result, OUT_PAGE_TYPE_LOGITS, NUM_PAGE_TYPES)
                nodeLogits to pageLogits
            }
        } finally {
            inputs.values.forEach { it.close() }
        }
    }

    private fun isStrictDescendant(child: Element, ancestor: Element): Boolean {
        var cur = child.parent()
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent()
        }
        return false
    }

    private fun collectMainTocAnchors(chosen: Element): Pair<List<Element>, Boolean> {
        var listRoot = chosen
        val totalAnchors = chosen.select("a[href]").size
        if (totalAnchors >= 8) {
            val singleListChild = chosen.children().firstOrNull { ch ->
                ch.normalName().lowercase(Locale.ROOT) in setOf("dl", "ul", "ol") &&
                    ch.select("a[href]").size >= (totalAnchors * 0.85f).toInt()
            }
            if (singleListChild != null) {
                listRoot = singleListChild
            }
        }

        val children = listRoot.children()
        var sawLatestHeader = false
        var mainSectionStartChildIdx = -1
        for (idx in children.indices) {
            val ch = children[idx]
            val tn = ch.normalName().lowercase(Locale.ROOT)
            val isHeader = tn in setOf("dt", "h1", "h2", "h3", "h4") ||
                (tn in setOf("li", "div", "p") && ch.select("a[href]").isEmpty() && ch.text().trim().length in 2..80)
            if (!isHeader) continue
            val hdrTxt = ch.text().trim()
            if (DomPageFeaturizer.LATEST_CUE_RE.containsMatchIn(hdrTxt)) {
                sawLatestHeader = true
            } else if (sawLatestHeader || (idx > 0 && DomPageFeaturizer.TOC_CUE_RE.containsMatchIn(hdrTxt))) {
                var anchorsAfter = 0
                for (k in (idx + 1) until children.size) {
                    anchorsAfter += children[k].select("a[href]").size
                    if (anchorsAfter >= 8) break
                }
                if (anchorsAfter >= 8) {
                    mainSectionStartChildIdx = idx + 1
                    break
                }
            }
        }

        if (mainSectionStartChildIdx in 1 until children.size) {
            val out = ArrayList<Element>()
            for (k in mainSectionStartChildIdx until children.size) {
                val ch = children[k]
                if (ch.normalName().equals("a", ignoreCase = true) && ch.hasAttr("href")) {
                    out.add(ch)
                } else {
                    out.addAll(ch.select("a[href]"))
                }
            }
            if (out.size >= 8) {
                return out to true
            }
        }
        return listRoot.select("a[href]") to false
    }

    private fun softmaxSlice(arr: FloatArray, offset: Int, len: Int, temp: Float): FloatArray {
        val out = FloatArray(len)
        if (len == 0) return out
        val t = temp.coerceAtLeast(0.05f).toDouble()
        var maxScaled = Double.NEGATIVE_INFINITY
        for (i in 0 until len) {
            val v = arr[offset + i].toDouble() / t
            if (v > maxScaled) maxScaled = v
        }
        if (!maxScaled.isFinite()) return out
        var sum = 0.0
        for (i in 0 until len) {
            val shifted = (arr[offset + i].toDouble() / t - maxScaled).coerceIn(-60.0, 0.0)
            val e = exp(shifted)
            out[i] = e.toFloat()
            sum += e
        }
        if (sum > 0.0) {
            val inv = (1.0 / sum).toFloat()
            for (i in 0 until len) {
                out[i] *= inv
            }
        }
        return out
    }

    private fun argmax(arr: FloatArray, offset: Int, len: Int): Int {
        var bestIdx = 0
        var bestVal = arr[offset]
        for (i in 1 until len) {
            if (arr[offset + i] > bestVal) {
                bestVal = arr[offset + i]
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun readFloatTensor(result: OrtSession.Result, name: String, expectedElements: Int): FloatArray {
        val tensor = result.get(name).orElseThrow { IllegalStateException("Missing ONNX output '$name'") } as OnnxTensor
        val buf = tensor.floatBuffer
        check(buf.remaining() == expectedElements) {
            "Unexpected float element count for '$name': expected $expectedElements, got ${buf.remaining()}"
        }
        val out = FloatArray(expectedElements)
        buf.get(out)
        return out
    }

    companion object {
        private const val IN_TAG_IDS = "tag_ids"
        private const val IN_PARENT_TAG_IDS = "parent_tag_ids"
        private const val IN_DEPTH_IDS = "depth_ids"
        private const val IN_ATTR_HASH_IDS = "attr_hash_ids"
        private const val IN_TEXT_HASH_IDS = "text_hash_ids"
        private const val IN_DENSE_FEATS = "dense_feats"
        private const val IN_NODE_MASK = "node_mask"

        private const val OUT_NODE_ROLE_LOGITS = "node_role_logits"
        private const val OUT_PAGE_TYPE_LOGITS = "page_type_logits"

        private val REQUIRED_INPUTS = setOf(
            IN_TAG_IDS,
            IN_PARENT_TAG_IDS,
            IN_DEPTH_IDS,
            IN_ATTR_HASH_IDS,
            IN_TEXT_HASH_IDS,
            IN_DENSE_FEATS,
            IN_NODE_MASK
        )
        private val REQUIRED_OUTPUTS = setOf(OUT_NODE_ROLE_LOGITS, OUT_PAGE_TYPE_LOGITS)

        private val NON_BODY_TAGS = setOf(
            "a", "input", "button", "form", "nav", "header", "footer",
            "h1", "h2", "h3", "h4", "ul", "ol", "dl", "dt", "dd", "li", "tr", "table",
            "p", "span", "b", "strong", "em", "i", "font", "select", "option", "meta"
        )
        private val TOC_CONTAINER_TAGS = setOf("ul", "ol", "dl", "table", "div", "section", "article", "main", "body")

        private const val NUM_NODE_ROLES = 15
        private const val ROLE_OTHER = 0
        private const val ROLE_CONTENT_BODY = 1
        private const val ROLE_CHAPTER_TITLE = 2
        private const val ROLE_SAME_CHAPTER_NEXT_PAGE = 3
        private const val ROLE_NEXT_CHAPTER = 4
        private const val ROLE_TOC_MAIN_LIST = 5
        private const val ROLE_TOC_LATEST_DECOY = 6
        private const val ROLE_SEARCH_CONTROL = 7
        private const val ROLE_INLINE_AD_NOISE = 8
        private const val ROLE_SEARCH_RESULT_ITEM = 9
        private const val ROLE_BOOK_TITLE_LINK = 10
        private const val ROLE_VIEW_ALL_TOC_LINK = 11
        private const val ROLE_TOC_NEXT_PAGE = 12
        private const val ROLE_TOC_PAGE_SELECT = 13
        private const val ROLE_TOC_PAGER_CONTAINER = 14

        private val DOM_PAGE_TYPES = arrayOf(
            "HOME_OR_PORTAL",
            "SEARCH_RESULT_LIST",
            "BOOK_DETAIL_ONLY",
            "BOOK_TOC_PAGE",
            "CHAPTER_CONTENT",
            "ANTI_BOT_OR_ERROR"
        )
        private const val NUM_PAGE_TYPES = 6

        private val FIRST_INT_RE = Regex("(\\d+)")
        private val AUTHOR_EXTRACT_RE = Regex("(?:作者[:：\\s]*|著[:：\\s]*)([\\u4e00-\\u9fffA-Za-z0-9_·]{2,16})")
        private val ONCHANGE_TPL_RE = Regex("""['"]([^'"]*?)['"]\s*\+\s*this\.value\s*\+\s*['"]([^'"]*?)['"]""")

        private fun loadCalibratedTemperature(configFile: File?): Float {
            if (configFile == null || !configFile.isFile) return 1.0f
            return runCatching {
                val obj = JsonParser.parseString(configFile.readText(Charsets.UTF_8)).asJsonObject
                if (obj.has("temperature")) {
                    obj.get("temperature").asFloat.coerceIn(0.1f, 5.0f)
                } else {
                    1.0f
                }
            }.getOrDefault(1.0f)
        }
    }
}
