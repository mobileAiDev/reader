package com.ldp.reader.source

import com.ldp.reader.sourceengine.legado.HttpRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.reflect.KClass

class OkHttpSourceEngineFetcherRateLimitTest {
    @Before
    fun setUp() {
        OkHttpSourceEngineFetcher.clearHostRateStatesForTest()
        SourceNetworkPriorityGate.resetForTest()
    }

    @After
    fun tearDown() {
        OkHttpSourceEngineFetcher.clearHostRateStatesForTest()
        SourceNetworkPriorityGate.resetForTest()
    }

    @Test
    fun healthyHostHasZeroDelayAndFullRecommendedProbeConcurrency() {
        val sleepCalls = AtomicInteger(0)
        val fetcher = OkHttpSourceEngineFetcher(
            connectTimeoutMillis = 1_000,
            readTimeoutMillis = 2_000,
            callFactory = { request -> scriptedCall(request, code = 200, body = "ok") },
            sleeper = { sleepCalls.incrementAndGet() }
        )

        assertEquals(6, fetcher.recommendedProbeConcurrency("https://healthy-host.example/book/1", 6))
        assertEquals(6, OkHttpSourceEngineFetcher.recommendedProbeConcurrency("healthy-host.example", 6))
        assertEquals(6, fetcher.recommendedProbeConcurrency(null, 6))
        assertEquals(6, fetcher.recommendedProbeConcurrency("   ", 6))

        val response = fetcher.fetch(HttpRequest("https://healthy-host.example/book/1"))

        assertEquals("ok", response.body)
        assertEquals(0, sleepCalls.get())
        assertEquals(6, fetcher.recommendedProbeConcurrency("https://healthy-host.example/book/1", 6))
    }

    @Test
    fun retriesHttp429And503AndSucceedsOnSubsequent200() {
        val now = AtomicLong(1_000L)
        val attempts429 = AtomicInteger(0)
        val attempts503 = AtomicInteger(0)
        val fetcher = OkHttpSourceEngineFetcher(
            connectTimeoutMillis = 1_000,
            readTimeoutMillis = 2_000,
            callFactory = { request ->
                when (request.url.host) {
                    "limit-429.example" -> {
                        val attempt = attempts429.incrementAndGet()
                        if (attempt == 1) {
                            // Also verify 429 with null response body retries cleanly.
                            scriptedCall(request, code = 429, body = null)
                        } else {
                            scriptedCall(request, code = 200, body = "recovered-429")
                        }
                    }
                    else -> {
                        val attempt = attempts503.incrementAndGet()
                        if (attempt == 1) {
                            scriptedCall(request, code = 503, body = "busy")
                        } else {
                            scriptedCall(request, code = 200, body = "recovered-503")
                        }
                    }
                }
            },
            clockMillis = { now.get() },
            sleeper = { sliceMs -> now.addAndGet(sliceMs) }
        )

        val res429 = fetcher.fetch(HttpRequest("https://limit-429.example/ch/1"))
        val res503 = fetcher.fetch(HttpRequest("https://limit-503.example/ch/1"))

        assertEquals("recovered-429", res429.body)
        assertEquals(2, attempts429.get())
        assertEquals("recovered-503", res503.body)
        assertEquals(2, attempts503.get())
    }

    @Test
    fun nonRateLimitHttpErrorFailsImmediatelyWithoutRetryOrCooldown() {
        val attempts404 = AtomicInteger(0)
        val attempts500 = AtomicInteger(0)
        val sleepCalls = AtomicInteger(0)
        val fetcher = OkHttpSourceEngineFetcher(
            connectTimeoutMillis = 1_000,
            readTimeoutMillis = 2_000,
            callFactory = { request ->
                when (request.url.host) {
                    "not-found.example" -> {
                        attempts404.incrementAndGet()
                        scriptedCall(request, code = 404, body = "missing")
                    }
                    else -> {
                        attempts500.incrementAndGet()
                        scriptedCall(request, code = 500, body = "error")
                    }
                }
            },
            sleeper = { sleepCalls.incrementAndGet() }
        )

        val err404 = runCatching { fetcher.fetch(HttpRequest("https://not-found.example/a")) }
        val err500 = runCatching { fetcher.fetch(HttpRequest("https://server-err.example/b")) }

        assertTrue(err404.exceptionOrNull() is IllegalStateException)
        assertTrue(err500.exceptionOrNull() is IllegalStateException)
        assertEquals(1, attempts404.get())
        assertEquals(1, attempts500.get())
        assertEquals(0, sleepCalls.get())
        assertEquals(6, fetcher.recommendedProbeConcurrency("https://not-found.example", 6))
        assertEquals(6, fetcher.recommendedProbeConcurrency("https://server-err.example", 6))
    }

    @Test
    fun exhaustsMaxRateLimitRetriesOnPersistent429AndDropsConcurrencyToOne() {
        val now = AtomicLong(5_000L)
        val attempts = AtomicInteger(0)
        val fetcher = OkHttpSourceEngineFetcher(
            connectTimeoutMillis = 1_000,
            readTimeoutMillis = 2_000,
            callFactory = { request ->
                attempts.incrementAndGet()
                scriptedCall(request, code = 429, body = "too many")
            },
            clockMillis = { now.get() },
            sleeper = { sliceMs -> now.addAndGet(sliceMs) }
        )

        val failure = runCatching { fetcher.fetch(HttpRequest("https://always-429.example/ch/1")) }

        assertTrue(failure.exceptionOrNull() is IllegalStateException)
        assertTrue(failure.exceptionOrNull()?.message?.contains("429") == true)
        assertEquals(4, attempts.get())
        assertEquals(1, fetcher.recommendedProbeConcurrency("https://always-429.example/ch/2", 6))
    }

    @Test
    fun parsesNumericRetryAfterBoundedBetween200MsAnd5000MsAndFallsBackOnHttpDate() {
        fun measureBackoffMs(retryAfterHeader: String): Long {
            OkHttpSourceEngineFetcher.clearHostRateStatesForTest()
            val now = AtomicLong(10_000L)
            val attempts = AtomicInteger(0)
            val sleptMs = AtomicLong(0L)
            val fetcher = OkHttpSourceEngineFetcher(
                connectTimeoutMillis = 1_000,
                readTimeoutMillis = 2_000,
                callFactory = { request ->
                    if (attempts.incrementAndGet() == 1) {
                        scriptedCall(
                            request = request,
                            code = 429,
                            body = "slow down",
                            headers = mapOf("Retry-After" to retryAfterHeader)
                        )
                    } else {
                        scriptedCall(request = request, code = 200, body = "ok")
                    }
                },
                clockMillis = { now.get() },
                sleeper = { sliceMs ->
                    now.addAndGet(sliceMs)
                    sleptMs.addAndGet(sliceMs)
                }
            )
            assertEquals("ok", fetcher.fetch(HttpRequest("https://retry-after.example/ch")).body)
            return sleptMs.get()
        }

        assertEquals(200L, measureBackoffMs("0"))
        assertEquals(1_000L, measureBackoffMs("1"))
        assertEquals(5_000L, measureBackoffMs("60"))
        val fallbackMs = measureBackoffMs("Wed, 21 Oct 2015 07:28:00 GMT")
        assertTrue("expected exponential backoff >= 600ms, got $fallbackMs", fallbackMs in 600L..800L)
    }

    @Test
    fun hostCooldownEscalatesRecommendedConcurrencyAndDecaysOn2xxAndExpiresAfter45s() {
        val now = AtomicLong(100_000L)
        val scriptedCodes = ArrayDeque(listOf(429, 429, 429, 200, 200, 200, 200))
        val fetcher = OkHttpSourceEngineFetcher(
            connectTimeoutMillis = 1_000,
            readTimeoutMillis = 2_000,
            callFactory = { request ->
                val code = scriptedCodes.removeFirst()
                scriptedCall(
                    request = request,
                    code = code,
                    body = if (code == 200) "ok" else "limit",
                    headers = if (code == 429) mapOf("Retry-After" to "0.2") else emptyMap()
                )
            },
            clockMillis = { now.get() },
            sleeper = { sliceMs -> now.addAndGet(sliceMs) }
        )

        // Single request fails 3 retries -> after 1st, 2nd, 3rd 429s then 4th attempt returns 200 (decays 1200 -> 850)
        val first = fetcher.fetch(HttpRequest("https://Escalating.Example:8443/book/1"))
        assertEquals("ok", first.body)
        // After 3x 429 (1200ms) + 1x 200 (decays to 850ms >= 800ms): severe cooldown -> concurrency 1
        assertEquals(1, fetcher.recommendedProbeConcurrency("escalating.example", 6))
        assertEquals(1, fetcher.recommendedProbeConcurrency("https://ESCALATING.EXAMPLE/other", 6))

        // 2nd consecutive 200: 850ms -> 500ms (initial cooldown -> concurrency 2)
        fetcher.fetch(HttpRequest("https://escalating.example/book/2"))
        assertEquals(2, fetcher.recommendedProbeConcurrency("https://escalating.example/book/2", 6))

        // 3rd consecutive 200: 500ms -> 250ms (initial cooldown -> concurrency 2)
        fetcher.fetch(HttpRequest("https://escalating.example/book/3"))
        assertEquals(2, fetcher.recommendedProbeConcurrency("https://escalating.example/book/3", 6))

        // 4th consecutive 200: 250ms -> 0ms (healthy -> full concurrency)
        fetcher.fetch(HttpRequest("https://escalating.example/book/4"))
        assertEquals(6, fetcher.recommendedProbeConcurrency("https://escalating.example/book/4", 6))

        // Now trigger severe cooldown again, then let 45s cooldown window expire
        val expiredCodes = ArrayDeque(listOf(429, 429, 200))
        val sleepMsAfterExpiry = AtomicLong(0L)
        val expiryFetcher = OkHttpSourceEngineFetcher(
            connectTimeoutMillis = 1_000,
            readTimeoutMillis = 2_000,
            callFactory = { request ->
                val code = expiredCodes.removeFirst()
                scriptedCall(
                    request = request,
                    code = code,
                    body = "ok",
                    headers = if (code == 429) mapOf("Retry-After" to "0.2") else emptyMap()
                )
            },
            clockMillis = { now.get() },
            sleeper = { sliceMs ->
                now.addAndGet(sliceMs)
                sleepMsAfterExpiry.addAndGet(sliceMs)
            }
        )
        expiryFetcher.fetch(HttpRequest("https://expiry.example/1"))
        // 2x 429 (850ms) + 1x 200 (500ms) -> initial cooldown (concurrency 2)
        assertEquals(2, expiryFetcher.recommendedProbeConcurrency("https://expiry.example/1", 6))

        now.addAndGet(45_001L)
        assertEquals(6, expiryFetcher.recommendedProbeConcurrency("https://expiry.example/1", 6))

        sleepMsAfterExpiry.set(0L)
        val healthyFetcher = OkHttpSourceEngineFetcher(
            connectTimeoutMillis = 1_000,
            readTimeoutMillis = 2_000,
            callFactory = { request -> scriptedCall(request, code = 200, body = "fresh") },
            clockMillis = { now.get() },
            sleeper = { sliceMs ->
                now.addAndGet(sliceMs)
                sleepMsAfterExpiry.addAndGet(sliceMs)
            }
        )
        assertEquals("fresh", healthyFetcher.fetch(HttpRequest("https://expiry.example/2")).body)
        assertEquals(0L, sleepMsAfterExpiry.get())
    }

    @Test
    fun concurrentCallersAgainstCooldownHostArePacedWithoutSlamming() = runBlocking {
        val pacedStartTimes = Collections.synchronizedList(ArrayList<Long>())
        val twoHitCalls = AtomicInteger(0)
        val pacedFetcher = OkHttpSourceEngineFetcher(
            connectTimeoutMillis = 1_000,
            readTimeoutMillis = 2_000,
            callFactory = { request ->
                if (request.url.encodedPath == "/seed") {
                    if (twoHitCalls.incrementAndGet() <= 2) {
                        scriptedCall(
                            request = request,
                            code = 429,
                            body = "limit",
                            headers = mapOf("Retry-After" to "0.2")
                        )
                    } else {
                        scriptedCall(request = request, code = 200, body = "seed-ok")
                    }
                } else {
                    pacedStartTimes.add(System.currentTimeMillis())
                    scriptedCall(request = request, code = 200, body = "ok")
                }
            }
        )
        assertEquals("seed-ok", pacedFetcher.fetch(HttpRequest("https://paced-host.example/seed")).body)
        assertEquals(2, pacedFetcher.recommendedProbeConcurrency("https://paced-host.example", 6))

        val jobs = (1..3).map { idx ->
            async(Dispatchers.IO) {
                pacedFetcher.fetch(HttpRequest("https://paced-host.example/chapter/$idx")).body
            }
        }
        val results = withTimeout(5_000L) { jobs.awaitAll() }
        assertEquals(listOf("ok", "ok", "ok"), results)

        val sortedTimes = synchronized(pacedStartTimes) { pacedStartTimes.sorted() }
        assertEquals(3, sortedTimes.size)
        val firstGap = sortedTimes[1] - sortedTimes[0]
        assertTrue("expected serialized pacing gap >= 200ms, got ${firstGap}ms ($sortedTimes)", firstGap >= 200L)
    }

    @Test
    fun background429RetryReleasesAllSlotsDuringBackoffAndDoesNotBlockForegroundOrCancel() = runBlocking {
        val backgroundEnteredBackoff = CountDownLatch(1)
        val allowBackoffResume = CountDownLatch(1)
        val firstSleep = AtomicBoolean(true)
        val backgroundCalls = AtomicInteger(0)
        val foregroundCalls = AtomicInteger(0)
        val backgroundCountDuringSleep = AtomicInteger(-1)
        val foregroundCanAcquireAllGlobalSlots = AtomicBoolean(false)

        val fetcher = OkHttpSourceEngineFetcher(
            connectTimeoutMillis = 1_000,
            readTimeoutMillis = 5_000,
            callFactory = { request ->
                if (request.url.host == "bg-429.example") {
                    if (backgroundCalls.incrementAndGet() == 1) {
                        scriptedCall(
                            request = request,
                            code = 429,
                            body = "limit",
                            headers = mapOf("Retry-After" to "3")
                        )
                    } else {
                        scriptedCall(request = request, code = 200, body = "bg-ok")
                    }
                } else {
                    foregroundCalls.incrementAndGet()
                    scriptedCall(request = request, code = 200, body = "fg-ok")
                }
            },
            sleeper = { sliceMs ->
                if (firstSleep.compareAndSet(true, false)) {
                    backgroundCountDuringSleep.set(SourceNetworkPriorityGate.backgroundCount())
                    val maxGlobal = SourceNetworkPriorityGate.globalMaxConcurrentRequestsForTest()
                    val probeScope = SourceRequestScope(999L, "slot-check", SourceRequestPriority.FOREGROUND)
                    var acquired = 0
                    try {
                        repeat(maxGlobal) {
                            SourceNetworkPriorityGate.acquireNetworkSlot(probeScope, SourceRequestPriority.FOREGROUND)
                            acquired += 1
                        }
                        foregroundCanAcquireAllGlobalSlots.set(acquired == maxGlobal)
                    } finally {
                        repeat(acquired) {
                            SourceNetworkPriorityGate.releaseNetworkSlot(probeScope, SourceRequestPriority.FOREGROUND)
                        }
                    }
                    backgroundEnteredBackoff.countDown()
                    allowBackoffResume.await(2, TimeUnit.SECONDS)
                }
                Thread.sleep(minOf(sliceMs, 25L))
            }
        )

        val bgScope = SourceRequestScope(100L, "bg-v8", SourceRequestPriority.BACKGROUND)
        val bgDeferred = async(Dispatchers.IO + fetcher.requestScopeContext(bgScope)) {
            runCatching { fetcher.fetch(HttpRequest("https://bg-429.example/ch/1")).body }
        }

        assertTrue(backgroundEnteredBackoff.await(2, TimeUnit.SECONDS))
        assertEquals(
            "background count must be 0 during 429 backoff sleep",
            0,
            backgroundCountDuringSleep.get()
        )
        assertTrue(
            "all global network slots must be released before 429 backoff sleep",
            foregroundCanAcquireAllGlobalSlots.get()
        )

        // Foreground request must execute immediately without being blocked by background's 3s backoff!
        val fgScope = SourceRequestScope(101L, "fg-read", SourceRequestPriority.FOREGROUND)
        val fgResult = withTimeout(500L) {
            SourceNetworkForegroundPriority.entered("read", "chapter") {
                async(Dispatchers.IO + fetcher.requestScopeContext(fgScope)) {
                    fetcher.fetch(HttpRequest("https://fg-read.example/ch/1")).body
                }.await()
            }
        }
        assertEquals("fg-ok", fgResult)
        assertEquals(1, foregroundCalls.get())

        // Cancelling background scope during backoff sleep must abort promptly without issuing a 2nd HTTP call
        val cancelAt = System.currentTimeMillis()
        fetcher.cancel(bgScope)
        allowBackoffResume.countDown()
        val bgOutcome = withTimeout(500L) { bgDeferred.await() }
        val cancelLatencyMs = System.currentTimeMillis() - cancelAt

        assertTrue("cancelled background 429 retry must fail", bgOutcome.isFailure)
        assertTrue("expected prompt cancel latency, got ${cancelLatencyMs}ms", cancelLatencyMs < 400L)
        assertEquals(1, backgroundCalls.get())
    }

    private fun scriptedCall(
        request: Request,
        code: Int,
        body: String?,
        headers: Map<String, String> = emptyMap()
    ): Call {
        return object : Call {
            private val cancelled = AtomicBoolean(false)
            private val executed = AtomicBoolean(false)

            override fun request(): Request = request

            override fun execute(): Response {
                executed.set(true)
                val headerBuilder = Headers.Builder()
                headers.forEach { (name, value) -> headerBuilder.add(name, value) }
                return Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "HTTP $code")
                    .headers(headerBuilder.build())
                    .apply {
                        if (body != null) {
                            body(body.toResponseBody("text/plain".toMediaType()))
                        }
                    }
                    .build()
            }

            override fun enqueue(responseCallback: Callback) = error("not used")

            override fun cancel() {
                cancelled.set(true)
            }

            override fun isExecuted(): Boolean = executed.get()

            override fun isCanceled(): Boolean = cancelled.get()

            override fun clone(): Call = error("not used")

            override fun timeout(): Timeout = Timeout()

            override fun <T : Any> tag(type: KClass<T>): T? = null

            override fun <T> tag(type: Class<out T>): T? = null

            override fun <T : Any> tag(type: KClass<T>, computeIfAbsent: () -> T): T = computeIfAbsent()

            override fun <T : Any> tag(type: Class<T>, computeIfAbsent: () -> T): T = computeIfAbsent()
        }
    }
}
