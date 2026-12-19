package com.ldp.reader.sourceengine.content.v9

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import java.util.zip.Inflater

/** Node lifecycle state inside the HippoRAG entity association graph. */
enum class V9HippoNodeState {
    MAIN,
    PENDING
}

/** Serializable snapshot of a node in [V9HippoRagGraph]. */
data class V9HippoNodeSnapshot(
    val name: String,
    val state: V9HippoNodeState,
    val branchId: String?,
    val lastSeenChapterIndex: Int,
    val hitCount: Int
)

/** Serializable snapshot of a weighted undirected edge between [from] and [to]. */
data class V9HippoEdgeSnapshot(
    val from: String,
    val to: String,
    val weight: Float
)

/** Serializable snapshot of the full HippoRAG graph. */
data class V9HippoGraphSnapshot(
    val nodes: List<V9HippoNodeSnapshot> = emptyList(),
    val edges: List<V9HippoEdgeSnapshot> = emptyList()
)

/**
 * Compact fast-weight state of [V9TitansFastWeightMemory] (`128 -> 64 -> 128` residual MLP).
 */
data class V9TitansState(
    val w1: FloatArray,
    val b1: FloatArray,
    val w2: FloatArray,
    val b2: FloatArray,
    val stepCount: Int = 0
) {
    init {
        require(w1.size == V9BookMemorySnapshot.TTT_W1_SIZE) {
            "Expected w1 size ${V9BookMemorySnapshot.TTT_W1_SIZE}, got ${w1.size}"
        }
        require(b1.size == V9BookMemorySnapshot.TTT_B1_SIZE) {
            "Expected b1 size ${V9BookMemorySnapshot.TTT_B1_SIZE}, got ${b1.size}"
        }
        require(w2.size == V9BookMemorySnapshot.TTT_W2_SIZE) {
            "Expected w2 size ${V9BookMemorySnapshot.TTT_W2_SIZE}, got ${w2.size}"
        }
        require(b2.size == V9BookMemorySnapshot.TTT_B2_SIZE) {
            "Expected b2 size ${V9BookMemorySnapshot.TTT_B2_SIZE}, got ${b2.size}"
        }
        require(stepCount >= 0) { "stepCount must be non-negative, got $stepCount" }
    }

    /** Returns a deep copy of this state. */
    fun copyState(): V9TitansState {
        return V9TitansState(
            w1 = w1.copyOf(),
            b1 = b1.copyOf(),
            w2 = w2.copyOf(),
            b2 = b2.copyOf(),
            stepCount = stepCount
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is V9TitansState) return false
        return stepCount == other.stepCount &&
            w1.contentEquals(other.w1) &&
            b1.contentEquals(other.b1) &&
            w2.contentEquals(other.w2) &&
            b2.contentEquals(other.b2)
    }

    override fun hashCode(): Int {
        var result = w1.contentHashCode()
        result = 31 * result + b1.contentHashCode()
        result = 31 * result + w2.contentHashCode()
        result = 31 * result + b2.contentHashCode()
        result = 31 * result + stepCount
        return result
    }
}

/**
 * Compact per-book cognitive memory snapshot with IEEE-754 float16 packing for large tensors
 * (`memStyle`, `memPlot`, `W1`, `W2`) and strict binary `"NV9M"` v1 serialization.
 */
data class V9BookMemorySnapshot(
    val memStyle: FloatArray,
    val memPlot: FloatArray,
    val styleCentroid: FloatArray,
    val tttState: V9TitansState,
    val hippoGraph: V9HippoGraphSnapshot = V9HippoGraphSnapshot(),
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

    /** Returns an isolated deep copy safe to reuse across read-only probe executions. */
    fun deepCopy(): V9BookMemorySnapshot {
        return V9BookMemorySnapshot(
            memStyle = memStyle.copyOf(),
            memPlot = memPlot.copyOf(),
            styleCentroid = styleCentroid.copyOf(),
            tttState = tttState.copyState(),
            hippoGraph = V9HippoGraphSnapshot(
                nodes = hippoGraph.nodes.toList(),
                edges = hippoGraph.edges.toList()
            ),
            confirmedChapterCount = confirmedChapterCount,
            lastConfirmedChapterIndex = lastConfirmedChapterIndex
        )
    }

    /** Serializes this snapshot to a compact `"NV9M"` v1 binary payload. */
    fun toBytes(): ByteArray {
        val rawPayload = encodePayload()
        val compressed = deflateIfSmaller(rawPayload)
        val useCompression = compressed != null
        val headerSize = if (useCompression) HEADER_BYTES + 4 else HEADER_BYTES
        val payload = compressed ?: rawPayload
        val out = ByteBuffer.allocate(headerSize + payload.size).order(ByteOrder.BIG_ENDIAN)
        out.put(MAGIC_BYTES)
        out.putShort(FORMAT_VERSION.toShort())
        out.put(if (useCompression) FLAG_ZLIB else FLAG_RAW)
        if (useCompression) {
            out.putInt(rawPayload.size)
        }
        out.put(payload)
        return out.array()
    }

    private fun encodePayload(): ByteArray {
        val nodeIndexByName = LinkedHashMap<String, Int>(hippoGraph.nodes.size)
        val encodedNodes = hippoGraph.nodes.mapIndexed { idx, node ->
            require(node.name.isNotBlank()) { "HippoGraph node name cannot be blank" }
            require(nodeIndexByName.put(node.name, idx) == null) {
                "Duplicate HippoGraph node name: ${node.name}"
            }
            val nameBytes = node.name.toByteArray(Charsets.UTF_8)
            val branchBytes = node.branchId?.toByteArray(Charsets.UTF_8)
            EncodedNode(nameBytes, node.state, branchBytes, node.lastSeenChapterIndex, node.hitCount)
        }
        val encodedEdges = hippoGraph.edges.map { edge ->
            val u = requireNotNull(nodeIndexByName[edge.from]) { "Unknown edge source node: ${edge.from}" }
            val v = requireNotNull(nodeIndexByName[edge.to]) { "Unknown edge target node: ${edge.to}" }
            require(u != v) { "Self-loop edge not permitted: ${edge.from}" }
            require(edge.weight.isFinite() && edge.weight > 0f) {
                "Edge weight must be finite and > 0, got ${edge.weight}"
            }
            EncodedEdge(u, v, edge.weight)
        }

        val graphBytes = 8 +
            encodedNodes.sumOf {
                14 + it.nameBytes.size + if (it.branchBytes != null) 4 + it.branchBytes.size else 0
            } +
            encodedEdges.size * 12
        val totalPayloadBytes = BASE_FIXED_PAYLOAD_BYTES + graphBytes
        val buf = ByteBuffer.allocate(totalPayloadBytes).order(ByteOrder.BIG_ENDIAN)

        buf.putInt(confirmedChapterCount)
        buf.putInt(lastConfirmedChapterIndex)

        putFloat16Array(buf, memStyle)
        putFloat16Array(buf, memPlot)
        putFloat32Array(buf, styleCentroid)

        buf.putInt(tttState.stepCount)
        putFloat16Array(buf, tttState.w1)
        putFloat32Array(buf, tttState.b1)
        putFloat16Array(buf, tttState.w2)
        putFloat32Array(buf, tttState.b2)

        buf.putInt(encodedNodes.size)
        for (node in encodedNodes) {
            require(node.nameBytes.size <= MAX_STRING_BYTES) {
                "Node name too long: ${node.nameBytes.size} bytes"
            }
            buf.putInt(node.nameBytes.size)
            buf.put(node.nameBytes)
            buf.put(node.state.ordinal.toByte())
            if (node.branchBytes != null) {
                require(node.branchBytes.size <= MAX_STRING_BYTES) {
                    "Branch ID too long: ${node.branchBytes.size} bytes"
                }
                buf.put(1.toByte())
                buf.putInt(node.branchBytes.size)
                buf.put(node.branchBytes)
            } else {
                buf.put(0.toByte())
            }
            buf.putInt(node.lastSeenChapterIndex)
            buf.putInt(node.hitCount)
        }

        buf.putInt(encodedEdges.size)
        for (edge in encodedEdges) {
            buf.putInt(edge.u)
            buf.putInt(edge.v)
            buf.putFloat(edge.weight)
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
        return memStyle.contentEquals(other.memStyle) &&
            memPlot.contentEquals(other.memPlot) &&
            styleCentroid.contentEquals(other.styleCentroid) &&
            tttState == other.tttState &&
            hippoGraph == other.hippoGraph &&
            confirmedChapterCount == other.confirmedChapterCount &&
            lastConfirmedChapterIndex == other.lastConfirmedChapterIndex
    }

    override fun hashCode(): Int {
        var result = memStyle.contentHashCode()
        result = 31 * result + memPlot.contentHashCode()
        result = 31 * result + styleCentroid.contentHashCode()
        result = 31 * result + tttState.hashCode()
        result = 31 * result + hippoGraph.hashCode()
        result = 31 * result + confirmedChapterCount
        result = 31 * result + lastConfirmedChapterIndex
        return result
    }

    private class EncodedNode(
        val nameBytes: ByteArray,
        val state: V9HippoNodeState,
        val branchBytes: ByteArray?,
        val lastSeenChapterIndex: Int,
        val hitCount: Int
    )

    private class EncodedEdge(
        val u: Int,
        val v: Int,
        val weight: Float
    )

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
        const val TTT_HIDDEN_DIM = 64
        const val TTT_OUT_DIM = 128
        const val TTT_W1_SIZE = TTT_IN_DIM * TTT_HIDDEN_DIM     // 8192
        const val TTT_B1_SIZE = TTT_HIDDEN_DIM                  // 64
        const val TTT_W2_SIZE = TTT_HIDDEN_DIM * TTT_OUT_DIM    // 8192
        const val TTT_B2_SIZE = TTT_OUT_DIM                     // 128

        private val MAGIC_BYTES = byteArrayOf(0x4E, 0x56, 0x39, 0x4D) // "NV9M"
        private const val FORMAT_VERSION = 1
        private const val HEADER_BYTES = 7
        private const val FLAG_RAW: Byte = 0
        private const val FLAG_ZLIB: Byte = 1

        private const val MAX_PAYLOAD_BYTES = 512 * 1024
        private const val MAX_GRAPH_NODES = 4096
        private const val MAX_GRAPH_EDGES = 65536
        private const val MAX_STRING_BYTES = 1024

        // Fixed payload bytes excluding variable graph section:
        // counts(8) + arrayLenHeaders(7*4=28) + memStyle(6144) + memPlot(12288) + styleCentroid(512)
        // + stepCount(4) + w1(16384) + b1(256) + w2(16384) + b2(512)
        private const val BASE_FIXED_PAYLOAD_BYTES = 52_520

        /** Creates an empty initial snapshot for a book with zero-residual Titans weights. */
        fun empty(titansMemory: V9TitansFastWeightMemory = V9TitansFastWeightMemory()): V9BookMemorySnapshot {
            return V9BookMemorySnapshot(
                memStyle = FloatArray(MEM_STYLE_SIZE),
                memPlot = FloatArray(MEM_PLOT_SIZE),
                styleCentroid = FloatArray(STYLE_CENTROID_SIZE),
                tttState = titansMemory.snapshotState(),
                hippoGraph = V9HippoGraphSnapshot(),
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
         * Deserializes a [V9BookMemorySnapshot] from `"NV9M"` v1 binary bytes, enforcing strict
         * header, bounds, finite-value, graph-index, and exact EOF validation.
         */
        fun fromBytes(bytes: ByteArray): V9BookMemorySnapshot {
            require(bytes.size >= HEADER_BYTES) {
                "Corrupt NV9M snapshot: too short (${bytes.size} bytes)"
            }
            for (i in MAGIC_BYTES.indices) {
                require(bytes[i] == MAGIC_BYTES[i]) {
                    "Invalid NV9M magic header"
                }
            }
            val headerBuf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            headerBuf.position(4)
            val version = headerBuf.short.toInt() and 0xFFFF
            require(version == FORMAT_VERSION) {
                "Unsupported NV9M version: $version"
            }
            val flag = headerBuf.get()
            val payloadBytes = when (flag) {
                FLAG_RAW -> {
                    val remaining = bytes.size - HEADER_BYTES
                    require(remaining <= MAX_PAYLOAD_BYTES) {
                        "Payload exceeds maximum allowed bytes: $remaining"
                    }
                    bytes.copyOfRange(HEADER_BYTES, bytes.size)
                }
                FLAG_ZLIB -> {
                    require(bytes.size >= HEADER_BYTES + 4) {
                        "Truncated compressed NV9M header"
                    }
                    val expectedUncompressedSize = headerBuf.int
                    require(expectedUncompressedSize in BASE_FIXED_PAYLOAD_BYTES..MAX_PAYLOAD_BYTES) {
                        "Invalid uncompressed payload length: $expectedUncompressedSize"
                    }
                    inflateExact(bytes, HEADER_BYTES + 4, bytes.size - (HEADER_BYTES + 4), expectedUncompressedSize)
                }
                else -> throw IllegalArgumentException("Unsupported NV9M compression flag: $flag")
            }

            val buf = ByteBuffer.wrap(payloadBytes).order(ByteOrder.BIG_ENDIAN)
            requireRemaining(buf, 8, "header counts")
            val confirmedChapterCount = buf.int
            val lastConfirmedChapterIndex = buf.int
            require(confirmedChapterCount >= 0) {
                "Negative confirmedChapterCount: $confirmedChapterCount"
            }

            val memStyle = readFloat16Array(buf, MEM_STYLE_SIZE, "memStyle")
            val memPlot = readFloat16Array(buf, MEM_PLOT_SIZE, "memPlot")
            val styleCentroid = readFloat32Array(buf, STYLE_CENTROID_SIZE, "styleCentroid")

            requireRemaining(buf, 4, "stepCount")
            val stepCount = buf.int
            require(stepCount >= 0) { "Negative stepCount: $stepCount" }

            val w1 = readFloat16Array(buf, TTT_W1_SIZE, "w1")
            val b1 = readFloat32Array(buf, TTT_B1_SIZE, "b1")
            val w2 = readFloat16Array(buf, TTT_W2_SIZE, "w2")
            val b2 = readFloat32Array(buf, TTT_B2_SIZE, "b2")

            requireRemaining(buf, 4, "nodeCount")
            val nodeCount = buf.int
            require(nodeCount in 0..MAX_GRAPH_NODES) {
                "Invalid HippoGraph nodeCount: $nodeCount"
            }
            val nodes = ArrayList<V9HippoNodeSnapshot>(nodeCount)
            val seenNodeNames = HashSet<String>(nodeCount * 2)
            for (i in 0 until nodeCount) {
                requireRemaining(buf, 4, "node[$i].nameLen")
                val nameLen = buf.int
                require(nameLen in 1..MAX_STRING_BYTES) { "Invalid node[$i] name length: $nameLen" }
                requireRemaining(buf, nameLen + 2, "node[$i] body")
                val nameBytes = ByteArray(nameLen)
                buf.get(nameBytes)
                val name = nameBytes.toString(Charsets.UTF_8)
                require(name.isNotBlank() && seenNodeNames.add(name)) {
                    "Invalid or duplicate node name at index $i"
                }

                val stateOrd = buf.get().toInt() and 0xFF
                require(stateOrd in V9HippoNodeState.entries.indices) {
                    "Invalid node[$i] state ordinal: $stateOrd"
                }
                val state = V9HippoNodeState.entries[stateOrd]
                val hasBranch = buf.get().toInt()
                require(hasBranch == 0 || hasBranch == 1) {
                    "Invalid node[$i] branch flag: $hasBranch"
                }
                val branchId = if (hasBranch == 1) {
                    requireRemaining(buf, 4, "node[$i].branchLen")
                    val branchLen = buf.int
                    require(branchLen in 1..MAX_STRING_BYTES) {
                        "Invalid node[$i] branchId length: $branchLen"
                    }
                    requireRemaining(buf, branchLen, "node[$i].branchId")
                    val branchBytes = ByteArray(branchLen)
                    buf.get(branchBytes)
                    branchBytes.toString(Charsets.UTF_8)
                } else {
                    null
                }
                require((state == V9HippoNodeState.MAIN && branchId == null) ||
                    (state == V9HippoNodeState.PENDING && !branchId.isNullOrBlank())) {
                    "Inconsistent state/branchId at node[$i]"
                }
                requireRemaining(buf, 8, "node[$i] metadata")
                val lastSeenChapter = buf.int
                val hitCount = buf.int
                require(hitCount >= 0) { "Negative hitCount at node[$i]: $hitCount" }
                nodes.add(V9HippoNodeSnapshot(name, state, branchId, lastSeenChapter, hitCount))
            }

            requireRemaining(buf, 4, "edgeCount")
            val edgeCount = buf.int
            require(edgeCount in 0..MAX_GRAPH_EDGES) {
                "Invalid HippoGraph edgeCount: $edgeCount"
            }
            requireRemaining(buf, edgeCount * 12, "edges")
            val edges = ArrayList<V9HippoEdgeSnapshot>(edgeCount)
            for (i in 0 until edgeCount) {
                val u = buf.int
                val v = buf.int
                val weight = buf.float
                require(u in 0 until nodeCount && v in 0 until nodeCount && u != v) {
                    "Invalid edge[$i] endpoints ($u, $v) for nodeCount=$nodeCount"
                }
                require(weight.isFinite() && weight > 0f) {
                    "Invalid edge[$i] weight: $weight"
                }
                edges.add(V9HippoEdgeSnapshot(nodes[u].name, nodes[v].name, weight))
            }

            require(!buf.hasRemaining()) {
                "Unexpected trailing ${buf.remaining()} bytes at end of NV9M snapshot"
            }

            return V9BookMemorySnapshot(
                memStyle = memStyle,
                memPlot = memPlot,
                styleCentroid = styleCentroid,
                tttState = V9TitansState(w1 = w1, b1 = b1, w2 = w2, b2 = b2, stepCount = stepCount),
                hippoGraph = V9HippoGraphSnapshot(nodes = nodes, edges = edges),
                confirmedChapterCount = confirmedChapterCount,
                lastConfirmedChapterIndex = lastConfirmedChapterIndex
            )
        }

        /** Converts a 32-bit IEEE-754 [Float] to 16-bit IEEE-754 binary16 bits (round-to-nearest-even). */
        fun floatToHalf(value: Float): Short {
            val fbits = java.lang.Float.floatToIntBits(value)
            val sign = (fbits ushr 16) and 0x8000
            var valBits = fbits and 0x7FFF_FFFF
            if (valBits >= 0x7F80_0000) {
                if (valBits > 0x7F80_0000) {
                    return (sign or 0x7E00).toShort()
                }
                return (sign or 0x7C00).toShort()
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
                            "Compressed NV9M payload exceeded declared uncompressed length"
                        }
                        break
                    }
                    val count = inflater.inflate(out, written, space)
                    if (count == 0) {
                        require(!inflater.needsInput() && !inflater.needsDictionary() && inflater.finished()) {
                            "Truncated or corrupt compressed NV9M payload"
                        }
                    }
                    written += count
                }
                require(written == expectedUncompressedSize) {
                    "Decompressed NV9M length mismatch: expected $expectedUncompressedSize, got $written"
                }
                require(inflater.bytesRead == length.toLong()) {
                    "Unexpected trailing bytes after compressed NV9M payload: read ${inflater.bytesRead} of $length"
                }
                out
            } finally {
                inflater.end()
            }
        }
    }
}
