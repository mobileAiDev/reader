package com.ldp.reader.sourceengine.content.v9

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.abs

class V9BookMemorySnapshotTest {

    @Test
    fun serializesLeanNv10SnapshotUnder24KbAndPreservesRoundTripPrecision() {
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
        val cast = setOf("林渊", "青云宗", "苏晴")

        val snapshot = V9BookMemorySnapshot(
            memStyle = memStyle,
            memPlot = memPlot,
            styleCentroid = styleCentroid,
            coreCast = cast,
            confirmedChapterCount = 12,
            lastConfirmedChapterIndex = 12
        )

        val bytes = snapshot.toBytes()
        assertTrue("Expected lean NV10 snapshot < 24 KB, got ${bytes.size} bytes", bytes.size < 24 * 1024)

        val restored = V9BookMemorySnapshot.fromBytes(bytes)
        assertEquals(12, restored.confirmedChapterCount)
        assertEquals(12, restored.lastConfirmedChapterIndex)
        assertEquals(cast, restored.coreCast)

        assertArrayEquals(styleCentroid, restored.styleCentroid, 1e-6f)
        assertFloat16Close(memStyle, restored.memStyle, maxRelErr = 2e-3f)
        assertFloat16Close(memPlot, restored.memPlot, maxRelErr = 2e-3f)
    }

    @Test
    fun worstCaseIncompressibleDenseRandomSnapshotStaysUnder24Kb() {
        val rng = Random(99L)
        val snapshot = V9BookMemorySnapshot(
            memStyle = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE) { rng.nextFloat() * 2f - 1f },
            memPlot = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE) { rng.nextFloat() * 2f - 1f },
            styleCentroid = FloatArray(V9BookMemorySnapshot.STYLE_CENTROID_SIZE) { rng.nextFloat() },
            coreCast = (1..32).mapTo(LinkedHashSet()) { "核心角色$it" },
            confirmedChapterCount = 42,
            lastConfirmedChapterIndex = 41
        )
        val bytes = snapshot.toBytes()
        assertTrue("Expected incompressible NV10 snapshot < 24 KB, got ${bytes.size} bytes", bytes.size < 24 * 1024)
        val restored = V9BookMemorySnapshot.fromBytes(bytes)
        assertEquals(snapshot.coreCast, restored.coreCast)
    }

    @Test
    fun pinnedRingSlotIndexPinsEarlyAnchorsAndRotatesRemainingRing() {
        assertEquals(0, V9BookMemorySnapshot.pinnedRingSlotIndex(0, totalSlots = 8, pinnedSlots = 2))
        assertEquals(1, V9BookMemorySnapshot.pinnedRingSlotIndex(1, totalSlots = 8, pinnedSlots = 2))
        assertEquals(2, V9BookMemorySnapshot.pinnedRingSlotIndex(2, totalSlots = 8, pinnedSlots = 2))
        assertEquals(7, V9BookMemorySnapshot.pinnedRingSlotIndex(7, totalSlots = 8, pinnedSlots = 2))
        assertEquals(2, V9BookMemorySnapshot.pinnedRingSlotIndex(8, totalSlots = 8, pinnedSlots = 2))
        assertEquals(3, V9BookMemorySnapshot.pinnedRingSlotIndex(9, totalSlots = 8, pinnedSlots = 2))
    }

    @Test
    fun transparentlyUpgradesLegacyNv9mV1BinarySnapshot() {
        val nameBytes = "林渊".toByteArray(Charsets.UTF_8)
        val payloadSize = 52_520 + 4 + (4 + nameBytes.size + 1 + 1 + 8) + 4
        val buf = ByteBuffer.allocate(7 + payloadSize).order(ByteOrder.BIG_ENDIAN)
        buf.put(byteArrayOf(0x4E, 0x56, 0x39, 0x4D)) // "NV9M"
        buf.putShort(1.toShort())
        buf.put(0.toByte())
        buf.putInt(5)
        buf.putInt(4)
        buf.putInt(V9BookMemorySnapshot.MEM_STYLE_SIZE)
        repeat(V9BookMemorySnapshot.MEM_STYLE_SIZE) { buf.putShort(V9BookMemorySnapshot.floatToHalf(0.25f)) }
        buf.putInt(V9BookMemorySnapshot.MEM_PLOT_SIZE)
        repeat(V9BookMemorySnapshot.MEM_PLOT_SIZE) { buf.putShort(V9BookMemorySnapshot.floatToHalf(-0.5f)) }
        buf.putInt(V9BookMemorySnapshot.STYLE_CENTROID_SIZE)
        repeat(V9BookMemorySnapshot.STYLE_CENTROID_SIZE) { buf.putFloat(0.1f) }
        buf.putInt(5) // legacy stepCount
        buf.putInt(8192); repeat(8192) { buf.putShort(0) }
        buf.putInt(64); repeat(64) { buf.putFloat(0f) }
        buf.putInt(8192); repeat(8192) { buf.putShort(0) }
        buf.putInt(128); repeat(128) { buf.putFloat(0f) }
        buf.putInt(1) // 1 legacy node
        buf.putInt(nameBytes.size)
        buf.put(nameBytes)
        buf.put(0.toByte()) // MAIN
        buf.put(0.toByte()) // no branch
        buf.putInt(4)
        buf.putInt(3) // hits >= 2 -> migrated into coreCast
        buf.putInt(0) // 0 edges

        val migrated = V9BookMemorySnapshot.fromBytes(buf.array())
        assertEquals(5, migrated.confirmedChapterCount)
        assertEquals(4, migrated.lastConfirmedChapterIndex)
        assertEquals(setOf("林渊"), migrated.coreCast)
        assertEquals(0.25f, migrated.memStyle[0], 1e-3f)
        assertEquals(-0.5f, migrated.memPlot[0], 1e-3f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsCorruptTruncatedPayload() {
        val valid = V9BookMemorySnapshot.empty().toBytes()
        V9BookMemorySnapshot.fromBytes(valid.copyOf(valid.size - 5))
    }

    private fun assertFloat16Close(expected: FloatArray, actual: FloatArray, maxRelErr: Float) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            val e = expected[i]
            val a = actual[i]
            val tol = maxOf(1e-3f, abs(e) * maxRelErr)
            assertTrue("Mismatch at $i: expected=$e actual=$a", abs(e - a) <= tol)
        }
    }
}
