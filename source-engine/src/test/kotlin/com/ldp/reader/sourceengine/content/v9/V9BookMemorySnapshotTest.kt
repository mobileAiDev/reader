package com.ldp.reader.sourceengine.content.v9

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

class V9BookMemorySnapshotTest {

    @Test
    fun serializesCompactSnapshotUnder60KbAndPreservesRoundTripPrecision() {
        val rng = Random(20261215L)
        val memStyle = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE) { i ->
            if (i < 4 * 384) (rng.nextFloat() * 2f - 1f) * 0.5f else 0f
        }
        val memPlot = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE) { i ->
            if (i < 8 * 384) (rng.nextFloat() * 2f - 1f) * 0.8f else 0f
        }
        val styleCentroid = FloatArray(V9BookMemorySnapshot.STYLE_CENTROID_SIZE) {
            (rng.nextFloat() * 2f - 1f) * 0.25f
        }
        val w1 = FloatArray(V9BookMemorySnapshot.TTT_W1_SIZE) { (rng.nextFloat() * 2f - 1f) * 0.2f }
        val b1 = FloatArray(V9BookMemorySnapshot.TTT_B1_SIZE) { (rng.nextFloat() * 2f - 1f) * 0.05f }
        val w2 = FloatArray(V9BookMemorySnapshot.TTT_W2_SIZE) { (rng.nextFloat() * 2f - 1f) * 0.1f }
        val b2 = FloatArray(V9BookMemorySnapshot.TTT_B2_SIZE) { (rng.nextFloat() * 2f - 1f) * 0.05f }

        val graph = V9HippoGraphSnapshot(
            nodes = listOf(
                V9HippoNodeSnapshot("林渊", V9HippoNodeState.MAIN, null, 12, 9),
                V9HippoNodeSnapshot("青云宗", V9HippoNodeState.MAIN, null, 12, 7),
                V9HippoNodeSnapshot("韩立", V9HippoNodeState.PENDING, "branch-13", 13, 1)
            ),
            edges = listOf(
                V9HippoEdgeSnapshot("林渊", "青云宗", 4.5f)
            )
        )

        val snapshot = V9BookMemorySnapshot(
            memStyle = memStyle,
            memPlot = memPlot,
            styleCentroid = styleCentroid,
            tttState = V9TitansState(w1 = w1, b1 = b1, w2 = w2, b2 = b2, stepCount = 12),
            hippoGraph = graph,
            confirmedChapterCount = 12,
            lastConfirmedChapterIndex = 12
        )

        val bytes = snapshot.toBytes()
        assertTrue("Expected snapshot size < 60 KB, got ${bytes.size} bytes", bytes.size < 60 * 1024)

        val restored = V9BookMemorySnapshot.fromBytes(bytes)
        assertEquals(12, restored.confirmedChapterCount)
        assertEquals(12, restored.lastConfirmedChapterIndex)
        assertEquals(12, restored.tttState.stepCount)
        assertEquals(graph, restored.hippoGraph)

        assertArrayEquals(styleCentroid, restored.styleCentroid, 1e-6f)
        assertArrayEquals(b1, restored.tttState.b1, 1e-6f)
        assertArrayEquals(b2, restored.tttState.b2, 1e-6f)
        assertFloat16Close(memStyle, restored.memStyle, maxRelErr = 2e-3f)
        assertFloat16Close(memPlot, restored.memPlot, maxRelErr = 2e-3f)
        assertFloat16Close(w1, restored.tttState.w1, maxRelErr = 2e-3f)
        assertFloat16Close(w2, restored.tttState.w2, maxRelErr = 2e-3f)
    }

    @Test
    fun worstCaseIncompressibleDenseRandomSnapshotStillStaysUnder60Kb() {
        val rng = Random(99L)
        val snapshot = V9BookMemorySnapshot(
            memStyle = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE) { rng.nextFloat() * 2f - 1f },
            memPlot = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE) { rng.nextFloat() * 2f - 1f },
            styleCentroid = FloatArray(V9BookMemorySnapshot.STYLE_CENTROID_SIZE) { rng.nextFloat() },
            tttState = V9TitansState(
                w1 = FloatArray(V9BookMemorySnapshot.TTT_W1_SIZE) { rng.nextFloat() * 2f - 1f },
                b1 = FloatArray(V9BookMemorySnapshot.TTT_B1_SIZE) { rng.nextFloat() },
                w2 = FloatArray(V9BookMemorySnapshot.TTT_W2_SIZE) { rng.nextFloat() * 2f - 1f },
                b2 = FloatArray(V9BookMemorySnapshot.TTT_B2_SIZE) { rng.nextFloat() },
                stepCount = 42
            ),
            hippoGraph = V9HippoGraphSnapshot(
                nodes = (1..30).map { V9HippoNodeSnapshot("角色$it", V9HippoNodeState.MAIN, null, it, it) },
                edges = (1..29).map { V9HippoEdgeSnapshot("角色$it", "角色${it + 1}", 1.5f) }
            ),
            confirmedChapterCount = 42,
            lastConfirmedChapterIndex = 41
        )
        val bytes = snapshot.toBytes()
        assertTrue("Expected incompressible snapshot < 60 KB, got ${bytes.size} bytes", bytes.size < 60 * 1024)
        val restored = V9BookMemorySnapshot.fromBytes(bytes)
        assertEquals(snapshot.hippoGraph, restored.hippoGraph)
    }

    @Test
    fun rejectsCorruptMagicVersionTruncatedAndTrailingPayloads() {
        val baseBytes = V9BookMemorySnapshot.empty().toBytes()

        val badMagic = baseBytes.copyOf().apply { this[0] = 'X'.code.toByte() }
        assertFailsWithIllegalArgument { V9BookMemorySnapshot.fromBytes(badMagic) }

        val badVersion = baseBytes.copyOf().apply { this[5] = 9 }
        assertFailsWithIllegalArgument { V9BookMemorySnapshot.fromBytes(badVersion) }

        val badFlag = baseBytes.copyOf().apply { this[6] = 7 }
        assertFailsWithIllegalArgument { V9BookMemorySnapshot.fromBytes(badFlag) }

        val truncated = baseBytes.copyOf(baseBytes.size / 2)
        assertFailsWithIllegalArgument { V9BookMemorySnapshot.fromBytes(truncated) }

        val shortHeader = byteArrayOf(0x4E, 0x56, 0x39)
        assertFailsWithIllegalArgument { V9BookMemorySnapshot.fromBytes(shortHeader) }

        // Corrupt uncompressed payload with trailing byte
        val rawSnapshot = V9BookMemorySnapshot(
            memStyle = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE) { it * 1e-4f },
            memPlot = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE) { it * 1e-4f },
            styleCentroid = FloatArray(V9BookMemorySnapshot.STYLE_CENTROID_SIZE),
            tttState = V9TitansFastWeightMemory().snapshotState()
        )
        val rawBytes = rawSnapshot.toBytes()
        val withTrailing = rawBytes + byteArrayOf(0x01)
        assertFailsWithIllegalArgument { V9BookMemorySnapshot.fromBytes(withTrailing) }
    }

    @Test
    fun float16HandlesZeroSubnormalsAndSpecialCases() {
        val values = floatArrayOf(0f, -0f, 1f, -1f, 0.5f, 1.0009766f, 65504f, -65504f, 1e-5f, -3e-6f)
        for (v in values) {
            val encoded = V9BookMemorySnapshot.floatToHalf(v)
            val decoded = V9BookMemorySnapshot.halfToFloat(encoded)
            val tol = maxOf(1e-6f, abs(v) * 1.5e-3f)
            assertTrue("Value $v round-tripped to $decoded", abs(v - decoded) <= tol)
        }
    }

    @Test
    fun pinnedRingSlotIndexPinsEarlyAnchorsAndRotatesRemainingSlots() {
        assertEquals(2, V9BookMemorySnapshot.PINNED_ANCHOR_SLOTS)
        assertEquals(6, V9BookMemorySnapshot.MEM_STYLE_RING_SLOTS)
        assertEquals(14, V9BookMemorySnapshot.MEM_PLOT_RING_SLOTS)

        val styleSlots = (0 until 15).map { w ->
            V9BookMemorySnapshot.pinnedRingSlotIndex(w, V9BookMemorySnapshot.MEM_STYLE_SLOTS)
        }
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 7, 2, 3, 4, 5, 6, 7, 2), styleSlots)

        val plotSlots = (0 until 20).map { w ->
            V9BookMemorySnapshot.pinnedRingSlotIndex(w, V9BookMemorySnapshot.MEM_PLOT_SLOTS)
        }
        assertEquals(
            listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 2, 3, 4, 5),
            plotSlots
        )
    }

    private fun assertFloat16Close(expected: FloatArray, actual: FloatArray, maxRelErr: Float) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            val e = expected[i]
            val a = actual[i]
            val tol = maxOf(1e-3f, abs(e) * maxRelErr)
            assertTrue("Mismatch at [$i]: expected=$e actual=$a", abs(e - a) <= tol)
        }
    }

    private fun assertFailsWithIllegalArgument(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException", threw)
    }
}
