package com.ldp.reader.source

import com.ldp.reader.sourceengine.legado.HttpFetcher
import com.ldp.reader.sourceengine.legado.HttpRequest
import com.ldp.reader.sourceengine.legado.HttpResponse
import com.ldp.reader.sourceengine.legado.LegadoRuleSet
import com.ldp.reader.sourceengine.legado.LegadoSourceEngine
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.SourceBook
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Search waterfall V2 scheduling behaviour (lanes instead of tier barriers).
 */
class SourceSearchWaterfallV2Test {
    @Test
    fun bookPersonalSourceIsSearchedInTheFirstWindowWhateverItsStaticTier() = runBlocking {
        val keyword = "个人优先测试书"
        val tierOne = (1..17).map { index ->
            searchSource("一线源${index.toString().padStart(2, '0')}", "https://tier-one-${index.toString().padStart(2, '0')}.example")
        }
        val personal = searchSource("本书已验证源", "https://personal-tier-three.example")
        val sources = tierOne + personal
        val router = SourceQualityRouter(
            storage = InMemorySourceQualityStorage(),
            seed = qualitySeed(tierOne.map { it to 1 } + listOf(personal to 3), personalScore = 4_200)
        )
        router.recordTrustedCatalogResolved(sourceBook(personal, keyword), chapterCount = 1_200, rawChapterCount = 1_200)
        assertTrue(router.personalWaterfallSourcesForBook(sources, keyword).any { it.sourceUrl == personal.sourceUrl })

        val fetcher = OrderRecordingSearchFetcher(delayMs = 150L)
        val engine = LegadoSourceEngine(fetcher)
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { sources },
            sourceFinder = { url -> sources.first { it.sourceUrl == url } },
            sourceQualityRouter = router
        )

        withTimeout(10_000L) { provider.searchBooksProgressively(keyword) {} }

        val firstWindow = fetcher.requestedUrls().take(16)
        assertTrue(
            "personal source must be in the first 16 search requests; first=$firstWindow",
            firstWindow.contains(searchEndpoint(personal))
        )
    }

    @Test
    fun oneSlowTierOneSourceDoesNotHoldBackTheNextLane() = runBlocking {
        val keyword = "慢源不阻塞测试书"
        val tierOne = (1..8).map { index -> searchSource("一线源$index", "https://slow-lane-one-$index.example") }
        val tierTwo = searchSource("二线源", "https://slow-lane-two.example")
        val sources = tierOne + tierTwo
        val slowUrl = searchEndpoint(tierOne.first())
        val fetcher = OrderRecordingSearchFetcher(
            delayMs = 40L,
            delayByUrl = mapOf(slowUrl to 2_500L)
        )
        val engine = LegadoSourceEngine(fetcher)
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { sources },
            sourceFinder = { url -> sources.first { it.sourceUrl == url } },
            sourceQualityRouter = SourceQualityRouter(
                storage = InMemorySourceQualityStorage(),
                seed = qualitySeed(tierOne.map { it to 1 } + listOf(tierTwo to 2))
            ),
            // Only the completion ratio may unlock lane 2 within this test.
            searchTierOneSettleTimeoutMs = 60_000L,
            searchProgressPollIntervalMs = 20L
        )

        withTimeout(15_000L) { provider.searchBooksProgressively(keyword) {} }

        val tierTwoStarted = fetcher.startedAt(searchEndpoint(tierTwo))
        val slowEnded = fetcher.endedAt(slowUrl)
        assertTrue("tier two must be requested; seen=${fetcher.requestedUrls()}", tierTwoStarted != null)
        assertTrue("slow tier one source must finish", slowEnded != null)
        assertTrue(
            "tier two must start before the slow tier one source returns (started=$tierTwoStarted slowEnded=$slowEnded)",
            tierTwoStarted!! < slowEnded!!
        )
    }

    internal companion object {
        const val EMPTY_SEARCH_HTML = "<html><body><table><tbody>" +
            "<tr><th>小说</th><th>最新章节</th><th>作者</th></tr>" +
            "</tbody></table></body></html>"

        fun searchSource(name: String, baseUrl: String): BookSource {
            return BookSource(
                sourceName = name,
                sourceUrl = baseUrl,
                sourceGroup = null,
                sourceComment = null,
                enabled = true,
                headers = emptyMap(),
                searchUrl = "$baseUrl/modules/article/search.php,{'charset':'utf-8','method':'POST','body':'searchkey={{key}}&type=submit'}",
                ruleSearch = LegadoRuleSet(
                    "ruleSearch",
                    mapOf(
                        "author" to "td.2@text",
                        "bookList" to "tbody tr!0",
                        "bookUrl" to "td.0@a@href",
                        "lastChapter" to "td.1@a@text",
                        "name" to "td.0@a@text"
                    )
                ),
                ruleBookInfo = LegadoRuleSet("ruleBookInfo", emptyMap()),
                ruleToc = LegadoRuleSet("ruleToc", emptyMap()),
                ruleContent = LegadoRuleSet("ruleContent", emptyMap()),
                diagnostics = emptyList()
            )
        }

        fun searchEndpoint(source: BookSource): String = "${source.sourceUrl}/modules/article/search.php"

        fun sourceBook(source: BookSource, name: String): SourceBook {
            return SourceBook(
                source = source,
                name = name,
                author = "测试作者",
                bookUrl = "${source.sourceUrl}/book/1",
                coverUrl = "",
                intro = "",
                kind = "",
                lastChapter = ""
            )
        }

        fun qualitySeed(rows: List<Pair<BookSource, Int>>, personalScore: Int = 4_200): SourceQualitySeed {
            return SourceQualitySeed.fromTsv(
                rows.joinToString("\n") { (source, tier) ->
                    val score = when (tier) {
                        1 -> 9_000
                        2 -> 6_000
                        else -> personalScore
                    }
                    "source\t${source.sourceUrl}\t${source.sourceName}\t$tier\ttest\t$score\t0\t0\t0\t0\t0\ttest"
                }
            )
        }
    }

    internal class OrderRecordingSearchFetcher(
        private val delayMs: Long = 0L,
        private val delayByUrl: Map<String, Long> = emptyMap(),
        private val bodies: Map<String, String> = emptyMap()
    ) : HttpFetcher {
        private val requested = CopyOnWriteArrayList<String>()
        private val events = CopyOnWriteArrayList<Triple<String, String, Long>>()

        override fun fetch(request: HttpRequest): HttpResponse {
            requested.add(request.url)
            events.add(Triple("start", request.url, System.currentTimeMillis()))
            try {
                Thread.sleep(delayByUrl[request.url] ?: delayMs)
            } finally {
                events.add(Triple("end", request.url, System.currentTimeMillis()))
            }
            return HttpResponse(request.url, bodies[request.url] ?: EMPTY_SEARCH_HTML)
        }

        fun requestedUrls(): List<String> = requested.toList()

        fun startedAt(url: String): Long? = events.firstOrNull { it.first == "start" && it.second == url }?.third

        fun endedAt(url: String): Long? = events.firstOrNull { it.first == "end" && it.second == url }?.third
    }
}
