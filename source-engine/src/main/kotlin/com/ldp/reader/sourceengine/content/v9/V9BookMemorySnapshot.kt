package com.ldp.reader.sourceengine.content.v9

import com.ldp.reader.sourceengine.content.v8.V8BookCastProfile
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import java.util.zip.Inflater

/** Chapter verification state emitted by the streamlined V10 model-first cognitive validator. */
enum class V9BranchState {
    MAIN,
    SUSPENDED_BRANCH,
    CIRCUIT_BROKEN
}

/**
 * Lightweight single-pass core-cast anchor extractor replacing the legacy 5-pass regex + 256-node
 * HippoRAG Personalized PageRank graph.
 *
 * Extracts only high-confidence recurring protagonist/character names (`O(1)` hash lookup, capped at
 * [MAX_CORE_CAST] names per book) to guard legitimate POV shifts and convict same-author foreign-book bleeds.
 */
object V9CoreCastExtractor {
    const val MAX_CORE_CAST = 32

    fun extractCoreCast(text: String, maxNames: Int = MAX_CORE_CAST): Set<String> {
        if (text.isBlank() || maxNames <= 0) return emptySet()
        val out = LinkedHashSet<String>(minOf(maxNames, 32))
        for (name in V8BookCastProfile.extractStrongEntityNames(text, minRawHits = 2)) {
            val trimmed = name.trim()
            if (trimmed.length in 2..6 && trimmed !in V8BookCastProfile.V5_STOP_WORDS) {
                out.add(trimmed)
                if (out.size >= maxNames) return out
            }
        }
        for (name in V8BookCastProfile.extractRecurringFramedEntities(text, minFrameHits = 2)) {
            val trimmed = name.trim()
            if (trimmed.length in 2..6 && trimmed !in V8BookCastProfile.V5_STOP_WORDS) {
                out.add(trimmed)
                if (out.size >= maxNames) return out
            }
        }
        return out
    }

    fun mergeCoreCast(
        existing: Set<String>,
        newCandidates: Collection<String>,
        maxNames: Int = MAX_CORE_CAST
    ): Set<String> {
        if (existing.size >= maxNames || newCandidates.isEmpty()) return existing
        val merged = LinkedHashSet<String>(minOf(maxNames, existing.size + newCandidates.size))
        merged.addAll(existing)
        for (cand in newCandidates) {
            if (merged.size >= maxNames) break
            val trimmed = cand.trim()
            if (trimmed.length in 2..6) {
                merged.add(trimmed)
            }
        }
        return merged
    }
}

/**
 * Lean per-book neural memory snapshot (`"NV10"` v2 binary format).
 *
 * Strips out the legacy 33 KB Titans online MLP matrices and 512-edge HippoRAG graph serialization,
 * retaining ONLY what `NovelGuardNet` (`12L-768d`) actually consumes:
 * - `memStyle` (`8 x 384` float16-packed neural style memory slots)
 * - `memPlot` (`16 x 384` float16-packed neural plot memory slots)
 * - `styleCentroid` (`128` float32 running book style vector)
 * - `coreCast` (`<= 32` O(1) confirmed protagonist/anchor names)
 *
 * Uncompressed fixed payload shrinks by ~65% (`52.5 KB -> 18.9 KB`, typically `< 6 KB` compressed),
 * while [fromBytes] remains transparently backward-compatible with legacy `"NV9M"` v1 files on disk.
 */
data class V9BookMemorySnapshot(
    val memStyle: FloatArray,
    val memPlot: FloatArray,
    val styleCentroid: FloatArray,
    val coreCast: Set<String> = emptySet(),
    val confirmedChapterCount: Int = 0,
    val lastConfirmedChapterIndex: Int = -1
) {
    init {
        require(memStyle.size == MEM_STYLE_SIZE) {
            "Expected memStyle size $MEM_STYLE_SIZE, got ${memStyle.size}"
        }
        require(memPlot.size == MEM_PLOT_SIZE) {
            "Expected memPlot size $MEM_PLOT_SIZE, got ${memPlot.size}"
        }
        require(styleCentroid.size == STYLE_CENTROID_SIZE) {
            "Expected styleCentroid size $STYLE_CENTROID_SIZE, got ${styleCentroid.size}"
        }
        require(confirmedChapterCount >= 0) {
            "confirmedChapterCount must be >= 0, got $confirmedChapterCount"
        }
    }

    /** Returns an isolated deep copy safe to reuse across read-only dynamic probe windows. */
    fun deepCopy(): V9BookMemorySnapshot {
        return V9BookMemorySnapshot(
            memStyle = memStyle.copyOf(),
            memPlot = memPlot.copyOf(),
            styleCentroid = styleCentroid.copyOf(),
            coreCast = LinkedHashSet(coreCast),
            confirmedChapterCount = confirmedChapterCount,
            lastConfirmedChapterIndex = lastConfirmedChapterIndex
        )
    }

    /** Serializes this snapshot to a compact `"NV10"` v2 binary payload. */
    fun toBytes(): ByteArray {
        val rawPayload = encodeV2Payload()
        val compressed = deflateIfSmaller(rawPayload)
        val useCompression = compressed != null
        val headerSize = if (useCompression) HEADER_BYTES + 4 else HEADER_BYTES
        val payload = compressed ?: rawPayload
        val out = ByteBuffer.allocate(headerSize + payload.size).order(ByteOrder.BIG_ENDIAN)
        out.put(MAGIC_BYTES_V2)
        out.putShort(FORMAT_VERSION_V2.toShort())
        out.put(if (useCompression) FLAG_ZLIB else FLAG_RAW)
        if (useCompression) {
            out.putInt(rawPayload.size)
        }
        out.put(payload)
        return out.array()
    }

    private fun encodeV2Payload(): ByteArray {
        val boundedCast = coreCast
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_CORE_CAST_SERIALIZED)
            .map { name ->
                val bytes = name.toByteArray(Charsets.UTF_8)
                require(bytes.size <= MAX_STRING_BYTES) {
                    "Core cast name too long: ${bytes.size} bytes"
                }
                bytes
            }
            .toList()

        val castBytes = 4 + boundedCast.sumOf { 4 + it.size }
        val totalBytes = V2_FIXED_PAYLOAD_BYTES + castBytes
        val buf = ByteBuffer.allocate(totalBytes).order(ByteOrder.BIG_ENDIAN)

        buf.putInt(confirmedChapterCount)
        buf.putInt(lastConfirmedChapterIndex)
        putFloat16Array(buf, memStyle)
        putFloat16Array(buf, memPlot)
        putFloat32Array(buf, styleCentroid)

        buf.putInt(boundedCast.size)
        for (nameBytes in boundedCast) {
            buf.putInt(nameBytes.size)
            buf.put(nameBytes)
        }
        val written = buf.position()
        return buf.array().copyOf(written)
    }

    private fun deflateIfSmaller(raw: ByteArray): ByteArray? {
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        return try {
            deflater.setInput(raw)
            deflater.finish()
            val baos = ByteArrayOutputStream(raw.size)
            val tmp = ByteArray(4096)
            while (!deflater.finished()) {
                val count = deflater.deflate(tmp)
                if (count == 0) break
                baos.write(tmp, 0, count)
            }
            val compressed = baos.toByteArray()
            if (compressed.size + 4 < raw.size) compressed else null
        } finally {
            deflater.end()
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is V9BookMemorySnapshot) return false
        return confirmedChapterCount == other.confirmedChapterCount &&
            lastConfirmedChapterIndex == other.lastConfirmedChapterIndex &&
            coreCast == other.coreCast &&
            memStyle.contentEquals(other.memStyle) &&
            memPlot.contentEquals(other.memPlot) &&
            styleCentroid.contentEquals(other.styleCentroid)
    }

    override fun hashCode(): Int {
        var result = memStyle.contentHashCode()
        result = 31 * result + memPlot.contentHashCode()
        result = 31 * result + styleCentroid.contentHashCode()
        result = 31 * result + coreCast.hashCode()
        result = 31 * result + confirmedChapterCount
        result = 31 * result + lastConfirmedChapterIndex
        return result
    }

    companion object {
        const val MEM_STYLE_SLOTS = 8
        const val MEM_PLOT_SLOTS = 16
        const val PINNED_ANCHOR_SLOTS = 2
        const val MEM_STYLE_RING_SLOTS = MEM_STYLE_SLOTS - PINNED_ANCHOR_SLOTS
        const val MEM_PLOT_RING_SLOTS = MEM_PLOT_SLOTS - PINNED_ANCHOR_SLOTS
        const val SLOT_DIM = 384
        const val MEM_STYLE_SIZE = MEM_STYLE_SLOTS * SLOT_DIM // 3072
        const val MEM_PLOT_SIZE = MEM_PLOT_SLOTS * SLOT_DIM   // 6144
        const val STYLE_CENTROID_SIZE = 128
        const val TTT_IN_DIM = 128

        private val MAGIC_BYTES_V2 = byteArrayOf(0x4E, 0x56, 0x31, 0x30) // "NV10"
        private val MAGIC_BYTES_V1 = byteArrayOf(0x4E, 0x56, 0x39, 0x4D) // "NV9M" (legacy read-compat)
        private const val FORMAT_VERSION_V2 = 2
        private const val FORMAT_VERSION_V1 = 1
        private const val HEADER_BYTES = 7
        private const val FLAG_RAW: Byte = 0
        private const val FLAG_ZLIB: Byte = 1

        private const val MAX_PAYLOAD_BYTES = 512 * 1024
        private const val MAX_CORE_CAST_SERIALIZED = 256
        private const val MAX_STRING_BYTES = 1024

        // counts(8) + arrayLenHeaders(3*4=12) + memStyle(6144) + memPlot(12288) + styleCentroid(512)
        private const val V2_FIXED_PAYLOAD_BYTES = 18_964
        private const val V1_FIXED_PAYLOAD_BYTES = 52_520
        private const val LEGACY_TTT_W_SIZE = 8192
        private const val LEGACY_TTT_B1_SIZE = 64
        private const val LEGACY_TTT_B2_SIZE = 128

        /** Creates an empty initial snapshot for a book. */
        fun empty(): V9BookMemorySnapshot {
            return V9BookMemorySnapshot(
                memStyle = FloatArray(MEM_STYLE_SIZE),
                memPlot = FloatArray(MEM_PLOT_SIZE),
                styleCentroid = FloatArray(STYLE_CENTROID_SIZE),
                coreCast = emptySet(),
                confirmedChapterCount = 0,
                lastConfirmedChapterIndex = -1
            )
        }

        /**
         * Maps a monotonic [writeCount] to a slot index, permanently pinning the first
         * [pinnedSlots] early-book anchor slots and ring-rotating `[pinnedSlots, totalSlots)`.
         */
        fun pinnedRingSlotIndex(
            writeCount: Int,
            totalSlots: Int,
            pinnedSlots: Int = PINNED_ANCHOR_SLOTS
        ): Int {
            require(writeCount >= 0) { "writeCount must be >= 0, got $writeCount" }
            require(totalSlots >= 1) { "totalSlots must be >= 1, got $totalSlots" }
            require(pinnedSlots in 0..totalSlots) {
                "pinnedSlots ($pinnedSlots) must be in 0..$totalSlots"
            }
            if (writeCount < pinnedSlots || pinnedSlots == totalSlots) {
                return writeCount % totalSlots
            }
            val ringSize = totalSlots - pinnedSlots
            return pinnedSlots + ((writeCount - pinnedSlots) % ringSize)
        }

        /**
         * Deserializes a [V9BookMemorySnapshot] from `"NV10"` v2 binary bytes (or transparently
         * upgrades legacy `"NV9M"` v1 binary bytes by dropping obsolete Titans/HippoRAG blocks).
         */
        fun fromBytes(bytes: ByteArray): V9BookMemorySnapshot {
            require(bytes.size >= HEADER_BYTES) {
                "Corrupt memory snapshot: too short (${bytes.size} bytes)"
            }
            val isV2 = matchesMagic(bytes, MAGIC_BYTES_V2)
            val isV1 = !isV2 && matchesMagic(bytes, MAGIC_BYTES_V1)
            require(isV2 || isV1) { "Invalid memory snapshot magic header" }

            val headerBuf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            headerBuf.position(4)
            val version = headerBuf.short.toInt() and 0xFFFF
            if (isV2) {
                require(version == FORMAT_VERSION_V2) { "Unsupported NV10 version: $version" }
            } else {
                require(version == FORMAT_VERSION_V1) { "Unsupported NV9M version: $version" }
            }

            val minFixedBytes = if (isV2) V2_FIXED_PAYLOAD_BYTES else V1_FIXED_PAYLOAD_BYTES
            val flag = headerBuf.get()
            val payloadBytes = when (flag) {
                FLAG_RAW -> {
                    val remaining = bytes.size - HEADER_BYTES
                    require(remaining in minFixedBytes..MAX_PAYLOAD_BYTES) {
                        "Invalid raw snapshot payload length: $remaining"
                    }
                    bytes.copyOfRange(HEADER_BYTES, bytes.size)
                }
                FLAG_ZLIB -> {
                    require(bytes.size >= HEADER_BYTES + 4) { "Truncated compressed snapshot header" }
                    val expectedUncompressedSize = headerBuf.int
                    require(expectedUncompressedSize in minFixedBytes..MAX_PAYLOAD_BYTES) {
                        "Invalid uncompressed payload length: $expectedUncompressedSize"
                    }
                    inflateExact(bytes, HEADER_BYTES + 4, bytes.size - (HEADER_BYTES + 4), expectedUncompressedSize)
                }
                else -> throw IllegalArgumentException("Unsupported snapshot compression flag: $flag")
            }

            val buf = ByteBuffer.wrap(payloadBytes).order(ByteOrder.BIG_ENDIAN)
            requireRemaining(buf, 8, "header counts")
            val confirmedChapterCount = buf.int
            val lastConfirmedChapterIndex = buf.int
            require(confirmedChapterCount >= 0) { "Negative confirmedChapterCount: $confirmedChapterCount" }

            val memStyle = readFloat16Array(buf, MEM_STYLE_SIZE, "memStyle")
            val memPlot = readFloat16Array(buf, MEM_PLOT_SIZE, "memPlot")
            val styleCentroid = readFloat32Array(buf, STYLE_CENTROID_SIZE, "styleCentroid")

            return if (isV2) {
                requireRemaining(buf, 4, "coreCast.size")
                val castCount = buf.int
                require(castCount in 0..MAX_CORE_CAST_SERIALIZED) {
                    "Invalid coreCast count: $castCount"
                }
                val castSet = LinkedHashSet<String>(castCount)
                for (i in 0 until castCount) {
                    requireRemaining(buf, 4, "coreCast[$i].len")
                    val nameLen = buf.int
                    require(nameLen in 1..MAX_STRING_BYTES) { "Invalid coreCast[$i] length: $nameLen" }
                    requireRemaining(buf, nameLen, "coreCast[$i]")
                    val nameBytes = ByteArray(nameLen)
                    buf.get(nameBytes)
                    val name = nameBytes.toString(Charsets.UTF_8)
                    require(name.isNotBlank() && castSet.add(name)) {
                        "Invalid or duplicate coreCast entry at $i"
                    }
                }
                require(!buf.hasRemaining()) {
                    "Unexpected trailing ${buf.remaining()} bytes at end of NV10 snapshot"
                }
                V9BookMemorySnapshot(
                    memStyle = memStyle,
                    memPlot = memPlot,
                    styleCentroid = styleCentroid,
                    coreCast = castSet,
                    confirmedChapterCount = confirmedChapterCount,
                    lastConfirmedChapterIndex = lastConfirmedChapterIndex
                )
            } else {
                decodeLegacyV1Tail(buf, memStyle, memPlot, styleCentroid, confirmedChapterCount, lastConfirmedChapterIndex)
            }
        }

        private fun decodeLegacyV1Tail(
            buf: ByteBuffer,
            memStyle: FloatArray,
            memPlot: FloatArray,
            styleCentroid: FloatArray,
            confirmedChapterCount: Int,
            lastConfirmedChapterIndex: Int
        ): V9BookMemorySnapshot {
            requireRemaining(buf, 4, "legacy.stepCount")
            val stepCount = buf.int
            require(stepCount >= 0) { "Negative legacy stepCount" }
            readFloat16Array(buf, LEGACY_TTT_W_SIZE, "legacy.w1")
            readFloat32Array(buf, LEGACY_TTT_B1_SIZE, "legacy.b1")
            readFloat16Array(buf, LEGACY_TTT_W_SIZE, "legacy.w2")
            readFloat32Array(buf, LEGACY_TTT_B2_SIZE, "legacy.b2")

            requireRemaining(buf, 4, "legacy.nodeCount")
            val nodeCount = buf.int
            require(nodeCount in 0..4096) { "Invalid legacy nodeCount: $nodeCount" }
            val migratedCast = LinkedHashSet<String>()
            for (i in 0 until nodeCount) {
                requireRemaining(buf, 4, "legacy.node[$i].nameLen")
                val nameLen = buf.int
                require(nameLen in 1..MAX_STRING_BYTES) { "Invalid legacy node name length" }
                requireRemaining(buf, nameLen + 2, "legacy.node[$i]")
                val nameBytes = ByteArray(nameLen)
                buf.get(nameBytes)
                val name = nameBytes.toString(Charsets.UTF_8)
                val stateOrd = buf.get().toInt() and 0xFF
                val hasBranch = buf.get().toInt()
                if (hasBranch == 1) {
                    requireRemaining(buf, 4, "legacy.branchLen")
                    val branchLen = buf.int
                    require(branchLen in 1..MAX_STRING_BYTES) { "Invalid legacy branchLen" }
                    requireRemaining(buf, branchLen, "legacy.branch")
                    buf.position(buf.position() + branchLen)
                }
                requireRemaining(buf, 8, "legacy.nodeMeta")
                buf.int
                val hits = buf.int
                if (stateOrd == 0 && hits >= 2 && migratedCast.size < V9CoreCastExtractor.MAX_CORE_CAST) {
                    migratedCast.add(name)
                }
            }
            requireRemaining(buf, 4, "legacy.edgeCount")
            val edgeCount = buf.int
            require(edgeCount in 0..65536) { "Invalid legacy edgeCount" }
            requireRemaining(buf, edgeCount * 12, "legacy.edges")
            buf.position(buf.position() + edgeCount * 12)
            require(!buf.hasRemaining()) { "Unexpected trailing bytes in legacy NV9M snapshot" }

            return V9BookMemorySnapshot(
                memStyle = memStyle,
                memPlot = memPlot,
                styleCentroid = styleCentroid,
                coreCast = migratedCast,
                confirmedChapterCount = confirmedChapterCount,
                lastConfirmedChapterIndex = lastConfirmedChapterIndex
            )
        }

        private fun matchesMagic(bytes: ByteArray, magic: ByteArray): Boolean {
            if (bytes.size < magic.size) return false
            for (i in magic.indices) {
                if (bytes[i] != magic[i]) return false
            }
            return true
        }

        /** Converts a 32-bit IEEE-754 [Float] to 16-bit IEEE-754 binary16 bits (round-to-nearest-even). */
        fun floatToHalf(value: Float): Short {
            val fbits = java.lang.Float.floatToIntBits(value)
            val sign = (fbits ushr 16) and 0x8000
            var valBits = fbits and 0x7FFF_FFFF
            if (valBits >= 0x7F80_0000) {
                return if (valBits > 0x7F80_0000) (sign or 0x7E00).toShort() else (sign or 0x7C00).toShort()
            }
            if (valBits >= 0x477F_F000) {
                return (sign or 0x7C00).toShort()
            }
            if (valBits >= 0x3880_0000) {
                valBits += 0x0FFF + ((valBits ushr 13) and 1)
                val expAndMant = (valBits - 0x3800_0000) ushr 13
                return (sign or expAndMant).toShort()
            }
            if (valBits < 0x3300_0000) {
                return sign.toShort()
            }
            val exp = valBits ushr 23
            val mant = (valBits and 0x007F_FFFF) or 0x0080_0000
            val shift = 126 - exp
            val halfMant = mant ushr shift
            val rem = mant and ((1 shl shift) - 1)
            val halfPoint = 1 shl (shift - 1)
            val rounded = if (rem > halfPoint || (rem == halfPoint && (halfMant and 1) != 0)) {
                halfMant + 1
            } else {
                halfMant
            }
            return (sign or rounded).toShort()
        }

        /** Converts 16-bit IEEE-754 binary16 [bits] back to 32-bit [Float]. */
        fun halfToFloat(bits: Short): Float {
            val h = bits.toInt() and 0xFFFF
            val sign = (h and 0x8000) shl 16
            val exp = (h ushr 10) and 0x1F
            val mant = h and 0x03FF
            val fbits = when (exp) {
                0 -> {
                    if (mant == 0) {
                        sign
                    } else {
                        var e = 113
                        var m = mant
                        while ((m and 0x0400) == 0) {
                            m = m shl 1
                            e -= 1
                        }
                        m = m and 0x03FF
                        sign or (e shl 23) or (m shl 13)
                    }
                }
                31 -> sign or 0x7F80_0000 or (mant shl 13)
                else -> sign or ((exp + 112) shl 23) or (mant shl 13)
            }
            return java.lang.Float.intBitsToFloat(fbits)
        }

        private fun putFloat16Array(buf: ByteBuffer, array: FloatArray) {
            buf.putInt(array.size)
            for (v in array) {
                require(v.isFinite()) { "Cannot serialize non-finite float value: $v" }
                buf.putShort(floatToHalf(v))
            }
        }

        private fun putFloat32Array(buf: ByteBuffer, array: FloatArray) {
            buf.putInt(array.size)
            for (v in array) {
                require(v.isFinite()) { "Cannot serialize non-finite float value: $v" }
                buf.putFloat(v)
            }
        }

        private fun readFloat16Array(buf: ByteBuffer, expectedSize: Int, fieldName: String): FloatArray {
            requireRemaining(buf, 4, "$fieldName.length")
            val len = buf.int
            require(len == expectedSize) { "Expected $fieldName length $expectedSize, got $len" }
            requireRemaining(buf, len * 2, fieldName)
            return FloatArray(len) {
                val decoded = halfToFloat(buf.short)
                require(decoded.isFinite()) { "Non-finite float16 value in $fieldName: $decoded" }
                decoded
            }
        }

        private fun readFloat32Array(buf: ByteBuffer, expectedSize: Int, fieldName: String): FloatArray {
            requireRemaining(buf, 4, "$fieldName.length")
            val len = buf.int
            require(len == expectedSize) { "Expected $fieldName length $expectedSize, got $len" }
            requireRemaining(buf, len * 4, fieldName)
            return FloatArray(len) {
                val decoded = buf.float
                require(decoded.isFinite()) { "Non-finite float32 value in $fieldName: $decoded" }
                decoded
            }
        }

        private fun requireRemaining(buf: ByteBuffer, needed: Int, label: String) {
            require(needed >= 0 && buf.remaining() >= needed) {
                "Unexpected EOF reading $label: needed $needed bytes, remaining ${buf.remaining()}"
            }
        }

        private fun inflateExact(
            src: ByteArray,
            offset: Int,
            length: Int,
            expectedUncompressedSize: Int
        ): ByteArray {
            val inflater = Inflater()
            return try {
                inflater.setInput(src, offset, length)
                val out = ByteArray(expectedUncompressedSize)
                var written = 0
                while (!inflater.finished()) {
                    val space = expectedUncompressedSize - written
                    if (space == 0) {
                        val probe = ByteArray(1)
                        val extra = inflater.inflate(probe)
                        require(extra == 0 && inflater.finished()) {
                            "Compressed snapshot payload exceeded declared uncompressed length"
                        }
                        break
                    }
                    val count = inflater.inflate(out, written, space)
                    if (count == 0) {
                        require(!inflater.needsInput() && !inflater.needsDictionary() && inflater.finished()) {
                            "Truncated or corrupt compressed snapshot payload"
                        }
                    }
                    written += count
                }
                require(written == expectedUncompressedSize) {
                    "Decompressed snapshot length mismatch: expected $expectedUncompressedSize, got $written"
                }
                require(inflater.bytesRead == length.toLong()) {
                    "Unexpected trailing bytes after compressed snapshot payload: read ${inflater.bytesRead} of $length"
                }
                out
            } finally {
                inflater.end()
            }
        }
    }
}
