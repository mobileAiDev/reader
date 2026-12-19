package com.ldp.reader.sourceengine.content.v9

import com.ldp.reader.sourceengine.content.v8.V8BookCastProfile
import com.ldp.reader.sourceengine.content.v8.V8WorldCategory
import com.ldp.reader.sourceengine.content.v8.V8WorldFingerprint
import kotlin.math.exp
import kotlin.math.ln

/** Result of running Personalized PageRank across [V9HippoRagGraph]. */
data class V9HippoPprResult(
    val branchScores: Map<String, Double>,
    val nodeScores: Map<String, Double>,
    val convergedBranchIds: Set<String>
)

/**
 * Dynamic weighted entity co-occurrence graph supporting `MAIN` anchors and isolated `PENDING(branchId)` islands.
 *
 * Uses Personalized PageRank diffused from `MAIN` anchor nodes to detect when a suspended `PENDING` branch
 * bridges back into the confirmed story world, while keeping isolated branches unpromoted.
 */
class V9HippoRagGraph(
    private val maxNodes: Int = DEFAULT_MAX_NODES,
    private val edgeDecayFactor: Float = DEFAULT_EDGE_DECAY_FACTOR,
    private val minEdgeWeight: Float = DEFAULT_MIN_EDGE_WEIGHT,
    private val convergenceRatioThreshold: Double = DEFAULT_CONVERGENCE_RATIO_THRESHOLD,
    private val minBranchRawMass: Double = DEFAULT_MIN_BRANCH_RAW_MASS,
    private val maxEdges: Int = DEFAULT_MAX_EDGES
) {
    private val nodes = LinkedHashMap<String, MutableNode>()
    private val adjacency = LinkedHashMap<String, LinkedHashMap<String, Float>>()

    init {
        require(maxNodes >= 8) { "maxNodes must be at least 8, got $maxNodes" }
        require(edgeDecayFactor in 0.05f..1.0f) { "edgeDecayFactor must be in [0.05, 1.0], got $edgeDecayFactor" }
        require(maxEdges >= 16) { "maxEdges must be at least 16, got $maxEdges" }
    }

    /** Current number of entity nodes in the graph. */
    val nodeCount: Int
        get() = nodes.size

    /** Current number of undirected edges in the graph. */
    val edgeCount: Int
        get() = adjacency.values.sumOf { it.size } / 2

    /** Returns an immutable snapshot of a node by [name], or null if absent. */
    fun node(name: String): V9HippoNodeSnapshot? = nodes[name]?.toSnapshot()

    /** Returns all current `MAIN` entity names. */
    fun mainEntities(): Set<String> {
        return nodes.values
            .asSequence()
            .filter { it.state == V9HippoNodeState.MAIN }
            .mapTo(LinkedHashSet()) { it.name }
    }

    /** Returns all current `PENDING` entity names grouped by branch ID. */
    fun pendingEntitiesByBranch(): Map<String, Set<String>> {
        val out = LinkedHashMap<String, LinkedHashSet<String>>()
        nodes.values.forEach { node ->
            if (node.state == V9HippoNodeState.PENDING && node.branchId != null) {
                out.getOrPut(node.branchId!!) { LinkedHashSet() }.add(node.name)
            }
        }
        return out
    }

    /**
     * Extracts entities from raw chapter [text] using repo's statistical cast and world-term extractors
     * (`V8BookCastProfile` and `V8WorldFingerprint`), then ingests them into the graph.
     */
    fun ingestChapterText(
        chapterIndex: Int,
        text: String,
        isMain: Boolean,
        branchId: String? = null
    ): Set<String> {
        val entities = extractChapterEntities(text)
        ingestChapter(chapterIndex, entities, isMain, branchId)
        return entities
    }

    /**
     * Ingests [entities] from a chapter at [chapterIndex], adding co-occurrence weighted edges
     * and maintaining node state (`MAIN` or `PENDING(branchId)`).
     */
    fun ingestChapter(
        chapterIndex: Int,
        entities: Collection<String>,
        isMain: Boolean,
        branchId: String? = null
    ) {
        if (isMain) {
            require(branchId == null) { "MAIN chapter ingestion must have branchId == null, got $branchId" }
        } else {
            require(!branchId.isNullOrBlank()) { "PENDING chapter ingestion requires non-blank branchId" }
        }

        val uniqueEntities = entities
            .asSequence()
            .map { it.trim() }
            .filter { it.length >= 2 }
            .distinct()
            .toList()
        if (uniqueEntities.isEmpty()) return

        for (entity in uniqueEntities) {
            val existing = nodes[entity]
            if (existing == null) {
                nodes[entity] = MutableNode(
                    name = entity,
                    state = if (isMain) V9HippoNodeState.MAIN else V9HippoNodeState.PENDING,
                    branchId = if (isMain) null else branchId,
                    lastSeenChapterIndex = chapterIndex,
                    hitCount = 1
                )
                adjacency[entity] = LinkedHashMap()
            } else {
                existing.lastSeenChapterIndex = maxOf(existing.lastSeenChapterIndex, chapterIndex)
                existing.hitCount += 1
                if (isMain && existing.state == V9HippoNodeState.PENDING) {
                    existing.state = V9HippoNodeState.MAIN
                    existing.branchId = null
                }
            }
        }

        for (i in uniqueEntities.indices) {
            val u = uniqueEntities[i]
            val uAdj = adjacency.getValue(u)
            for (j in i + 1 until uniqueEntities.size) {
                val v = uniqueEntities[j]
                val vAdj = adjacency.getValue(v)
                val updated = (uAdj[v] ?: 0f) + 1.0f
                uAdj[v] = updated
                vAdj[u] = updated
            }
        }

        if (nodes.size > maxNodes) {
            decayAndPrune(
                currentEntities = uniqueEntities.toSet(),
                currentChapterIndex = chapterIndex
            )
        }
        if (edgeCount > maxEdges) {
            pruneExcessEdges()
        }
    }

    /**
     * Diffuses Personalized PageRank activation from all `MAIN` anchor nodes across undirected co-occurrence edges.
     *
     * Returns per-branch summed PPR probability mass, per-node PPR scores, and [V9HippoPprResult.convergedBranchIds]
     * for pending branches that bridge to `MAIN` anchors and receive sustained mass.
     */
    fun runPersonalizedPageRank(
        damping: Double = DEFAULT_PPR_DAMPING,
        iterations: Int = DEFAULT_PPR_ITERATIONS
    ): V9HippoPprResult {
        require(damping in 0.0..1.0) { "damping must be in [0.0, 1.0], got $damping" }
        require(iterations >= 1) { "iterations must be >= 1, got $iterations" }

        if (nodes.isEmpty()) {
            return V9HippoPprResult(emptyMap(), emptyMap(), emptySet())
        }

        val nodeList = nodes.values.toList()
        val n = nodeList.size
        val indexByName = HashMap<String, Int>(n * 2)
        var mainCount = 0
        nodeList.forEachIndexed { idx, node ->
            indexByName[node.name] = idx
            if (node.state == V9HippoNodeState.MAIN) mainCount += 1
        }
        if (mainCount == 0) {
            val zeroNodes = nodeList.associate { it.name to 0.0 }
            val zeroBranches = nodeList
                .asSequence()
                .mapNotNull { it.branchId }
                .distinct()
                .associateWith { 0.0 }
            return V9HippoPprResult(zeroBranches, zeroNodes, emptySet())
        }

        val teleport = DoubleArray(n)
        val uniformMain = 1.0 / mainCount.toDouble()
        for (i in 0 until n) {
            if (nodeList[i].state == V9HippoNodeState.MAIN) {
                teleport[i] = uniformMain
            }
        }

        val deg = DoubleArray(n)
        val neighborIndices = Array(n) { IntArray(0) }
        val neighborWeights = Array(n) { DoubleArray(0) }
        for (i in 0 until n) {
            val adj = adjacency[nodeList[i].name].orEmpty()
            val idxArr = IntArray(adj.size)
            val wArr = DoubleArray(adj.size)
            var totalW = 0.0
            var k = 0
            adj.forEach { (nbr, w) ->
                val nbrIdx = indexByName[nbr] ?: return@forEach
                val wd = w.toDouble()
                idxArr[k] = nbrIdx
                wArr[k] = wd
                totalW += wd
                k += 1
            }
            neighborIndices[i] = if (k == adj.size) idxArr else idxArr.copyOf(k)
            neighborWeights[i] = if (k == adj.size) wArr else wArr.copyOf(k)
            deg[i] = totalW
        }

        var rank = teleport.copyOf()
        var nextRank = DoubleArray(n)
        val oneMinusDamping = 1.0 - damping

        repeat(iterations) {
            nextRank.fill(0.0)
            var danglingMass = 0.0
            for (v in 0 until n) {
                val rv = rank[v]
                if (rv == 0.0) continue
                val d = deg[v]
                if (d <= 0.0) {
                    danglingMass += rv
                } else {
                    val scale = damping * rv / d
                    val nbrs = neighborIndices[v]
                    val ws = neighborWeights[v]
                    for (j in nbrs.indices) {
                        nextRank[nbrs[j]] += scale * ws[j]
                    }
                }
            }
            val teleportWeight = oneMinusDamping + damping * danglingMass
            for (u in 0 until n) {
                if (teleport[u] > 0.0) {
                    nextRank[u] += teleportWeight * teleport[u]
                }
            }
            val tmp = rank
            rank = nextRank
            nextRank = tmp
        }

        val nodeScores = LinkedHashMap<String, Double>(n * 2)
        val branchScores = LinkedHashMap<String, Double>()
        for (i in 0 until n) {
            val node = nodeList[i]
            val score = rank[i]
            nodeScores[node.name] = score
            if (node.state == V9HippoNodeState.PENDING && node.branchId != null) {
                branchScores[node.branchId!!] = (branchScores[node.branchId!!] ?: 0.0) + score
            }
        }

        val convergenceThreshold = maxOf(minBranchRawMass, convergenceRatioThreshold / mainCount.toDouble())
        val converged = branchScores.entries
            .asSequence()
            .filter { (_, score) -> score >= convergenceThreshold }
            .mapTo(LinkedHashSet()) { it.key }

        return V9HippoPprResult(
            branchScores = branchScores,
            nodeScores = nodeScores,
            convergedBranchIds = converged
        )
    }

    /** Transitions all `PENDING` nodes belonging to [branchId] to `MAIN` and returns their entity names. */
    fun promoteBranch(branchId: String): Set<String> {
        require(branchId.isNotBlank()) { "branchId cannot be blank" }
        val promoted = LinkedHashSet<String>()
        nodes.values.forEach { node ->
            if (node.state == V9HippoNodeState.PENDING && node.branchId == branchId) {
                node.state = V9HippoNodeState.MAIN
                node.branchId = null
                promoted.add(node.name)
            }
        }
        return promoted
    }

    /** Removes all `PENDING` nodes belonging to [branchId] and all edges incident to them. */
    fun purgeBranch(branchId: String): Set<String> {
        require(branchId.isNotBlank()) { "branchId cannot be blank" }
        val toRemove = nodes.values
            .filter { it.state == V9HippoNodeState.PENDING && it.branchId == branchId }
            .map { it.name }
        toRemove.forEach { removeNode(it) }
        return toRemove.toSet()
    }

    /** Exports an immutable [V9HippoGraphSnapshot] of all nodes and undirected edges. */
    fun toSnapshot(): V9HippoGraphSnapshot {
        val nodeSnapshots = nodes.values.map { it.toSnapshot() }
        val edgeSnapshots = ArrayList<V9HippoEdgeSnapshot>()
        val seenPairs = HashSet<String>()
        adjacency.forEach { (u, nbrs) ->
            nbrs.forEach { (v, w) ->
                val pairKey = if (u < v) "$u\u0000$v" else "$v\u0000$u"
                if (seenPairs.add(pairKey) && w > 0f) {
                    val left = if (u < v) u else v
                    val right = if (u < v) v else u
                    edgeSnapshots.add(V9HippoEdgeSnapshot(left, right, w))
                }
            }
        }
        val boundedEdges = if (edgeSnapshots.size > maxEdges) {
            val (pendingEdges, mainEdges) = edgeSnapshots.partition(::isPendingIncidentEdge)
            val edgeOrder = compareByDescending<V9HippoEdgeSnapshot> { it.weight }
                .thenBy { it.from }
                .thenBy { it.to }
            val keptPending = pendingEdges.sortedWith(edgeOrder).take(maxEdges)
            val remainingBudget = (maxEdges - keptPending.size).coerceAtLeast(0)
            val keptMain = if (remainingBudget > 0) {
                mainEdges.sortedWith(edgeOrder).take(remainingBudget)
            } else {
                emptyList()
            }
            keptPending + keptMain
        } else {
            edgeSnapshots
        }
        return V9HippoGraphSnapshot(nodeSnapshots, boundedEdges)
    }

    private fun isPendingIncidentEdge(edge: V9HippoEdgeSnapshot): Boolean {
        return nodes[edge.from]?.state == V9HippoNodeState.PENDING ||
            nodes[edge.to]?.state == V9HippoNodeState.PENDING
    }

    private fun pruneExcessEdges() {
        val pairs = ArrayList<V9HippoEdgeSnapshot>()
        val seenPairs = HashSet<String>()
        adjacency.forEach { (u, nbrs) ->
            nbrs.forEach { (v, w) ->
                val left = if (u < v) u else v
                val right = if (u < v) v else u
                if (left != right && w > 0f && seenPairs.add("$left\u0000$right")) {
                    pairs.add(V9HippoEdgeSnapshot(left, right, w))
                }
            }
        }
        if (pairs.size <= maxEdges) return
        val toDropCount = pairs.size - maxEdges
        val (pendingIncidentPairs, mainOnlyPairs) = pairs.partition(::isPendingIncidentEdge)
        val edgeOrder = compareBy<V9HippoEdgeSnapshot> { it.weight }
            .thenBy { it.from }
            .thenBy { it.to }
        val sortedMain = mainOnlyPairs.sortedWith(edgeOrder)
        val toDrop = if (sortedMain.size >= toDropCount) {
            sortedMain.take(toDropCount)
        } else {
            val remaining = toDropCount - sortedMain.size
            sortedMain + pendingIncidentPairs.sortedWith(edgeOrder).take(remaining)
        }
        toDrop.forEach { edge ->
            adjacency[edge.from]?.remove(edge.to)
            adjacency[edge.to]?.remove(edge.from)
        }
    }

    private fun decayAndPrune(currentEntities: Set<String>, currentChapterIndex: Int) {
        // Decay MAIN-only edge weights across existing graph while leaving PENDING-incident edges intact.
        val edgeIter = adjacency.entries.iterator()
        while (edgeIter.hasNext()) {
            val (u, nbrMap) = edgeIter.next()
            val uPending = nodes[u]?.state == V9HippoNodeState.PENDING
            val inner = nbrMap.entries.iterator()
            while (inner.hasNext()) {
                val entry = inner.next()
                if (uPending || nodes[entry.key]?.state == V9HippoNodeState.PENDING) {
                    continue
                }
                val decayed = entry.value * edgeDecayFactor
                if (decayed < minEdgeWeight) {
                    inner.remove()
                } else {
                    entry.setValue(decayed)
                }
            }
        }

        if (nodes.size <= maxNodes) return
        val toEvictCount = nodes.size - maxNodes
        val refChapterIndex = maxOf(
            currentChapterIndex,
            nodes.values.maxOfOrNull { it.lastSeenChapterIndex } ?: currentChapterIndex
        )
        val victims = nodes.values
            .asSequence()
            .filter { it.state == V9HippoNodeState.MAIN && it.name !in currentEntities }
            .sortedWith(
                compareBy<MutableNode> { retentionScore(it, refChapterIndex) }
                    .thenBy { it.lastSeenChapterIndex }
                    .thenBy { it.hitCount }
                    .thenBy { it.name }
            )
            .take(toEvictCount)
            .map { it.name }
            .toList()
        victims.forEach { removeNode(it) }
    }

    private fun retentionScore(node: MutableNode, refChapterIndex: Int): Double {
        val age = (refChapterIndex - node.lastSeenChapterIndex).coerceAtLeast(0).toDouble()
        val recency = exp(-LN_2 * age / RECENCY_HALF_LIFE_CHAPTERS)
        val freq = 1.0 + ln(node.hitCount.coerceAtLeast(1).toDouble())
        val effectiveRecency = recency + 0.12 * (1.0 - recency)
        return freq * effectiveRecency
    }

    private fun removeNode(name: String) {
        nodes.remove(name)
        val nbrs = adjacency.remove(name) ?: return
        nbrs.keys.forEach { other ->
            adjacency[other]?.remove(name)
        }
    }

    private class MutableNode(
        val name: String,
        var state: V9HippoNodeState,
        var branchId: String?,
        var lastSeenChapterIndex: Int,
        var hitCount: Int
    ) {
        fun toSnapshot(): V9HippoNodeSnapshot {
            return V9HippoNodeSnapshot(name, state, branchId, lastSeenChapterIndex, hitCount)
        }
    }

    companion object {
        const val DEFAULT_MAX_NODES = 256
        const val DEFAULT_MAX_EDGES = 512
        const val DEFAULT_EDGE_DECAY_FACTOR = 0.95f
        const val DEFAULT_MIN_EDGE_WEIGHT = 0.05f
        const val DEFAULT_PPR_DAMPING = 0.85
        const val DEFAULT_PPR_ITERATIONS = 12
        const val DEFAULT_CONVERGENCE_RATIO_THRESHOLD = 0.01
        const val DEFAULT_MIN_BRANCH_RAW_MASS = 1e-4

        private const val LN_2 = 0.6931471805599453
        private const val RECENCY_HALF_LIFE_CHAPTERS = 80.0

        private val SHORT_ACTION_SUBJ_RE = Regex(
            """(?:^|[，。！？；：“”‘’「」『』\s])([\u4e00-\u9fff]{2,3})(?=(?:点头|摇头|起身|转身|皱眉|抱拳|拱手))"""
        )

        /** Extracts chapter entities by reusing repo's `V8BookCastProfile`, `V8WorldFingerprint`, and `V9EntityDesensitizer`. */
        fun extractChapterEntities(text: String): Set<String> {
            if (text.isBlank()) return emptySet()
            val out = LinkedHashSet<String>()
            out.addAll(V8BookCastProfile.extractStrongEntityNames(text, minRawHits = 1))
            out.addAll(V8BookCastProfile.extractRecurringFramedEntities(text, minFrameHits = 2))
            V8WorldFingerprint.extractWorldTerms(text).forEach { (key, info) ->
                if (info.category == V8WorldCategory.ORG ||
                    info.category == V8WorldCategory.LOCATION ||
                    info.category == V8WorldCategory.TECHNIQUE ||
                    info.category == V8WorldCategory.ARTIFACT ||
                    info.category == V8WorldCategory.QUOTED_TERM
                ) {
                    val normalized = key.removePrefix("alnum:")
                    if (normalized.length >= 2) {
                        out.add(normalized)
                    }
                }
            }
            out.addAll(V9EntityDesensitizer().extractEntities(text).keys)
            SHORT_ACTION_SUBJ_RE.findAll(text).forEach { m ->
                val cand = m.groupValues[1]
                if (cand !in V8BookCastProfile.V5_STOP_WORDS) {
                    out.addAll(V8BookCastProfile.extractStrongEntityNames("${cand}说道", minRawHits = 1))
                }
            }
            return out
        }

        /** Reconstructs a [V9HippoRagGraph] from a persisted [V9HippoGraphSnapshot]. */
        fun fromSnapshot(
            snapshot: V9HippoGraphSnapshot,
            maxNodes: Int = DEFAULT_MAX_NODES,
            edgeDecayFactor: Float = DEFAULT_EDGE_DECAY_FACTOR,
            minEdgeWeight: Float = DEFAULT_MIN_EDGE_WEIGHT,
            convergenceRatioThreshold: Double = DEFAULT_CONVERGENCE_RATIO_THRESHOLD,
            minBranchRawMass: Double = DEFAULT_MIN_BRANCH_RAW_MASS,
            maxEdges: Int = DEFAULT_MAX_EDGES
        ): V9HippoRagGraph {
            val graph = V9HippoRagGraph(
                maxNodes = maxNodes,
                edgeDecayFactor = edgeDecayFactor,
                minEdgeWeight = minEdgeWeight,
                convergenceRatioThreshold = convergenceRatioThreshold,
                minBranchRawMass = minBranchRawMass,
                maxEdges = maxEdges
            )
            snapshot.nodes.forEach { node ->
                graph.nodes[node.name] = MutableNode(
                    name = node.name,
                    state = node.state,
                    branchId = node.branchId,
                    lastSeenChapterIndex = node.lastSeenChapterIndex,
                    hitCount = node.hitCount
                )
                graph.adjacency[node.name] = LinkedHashMap()
            }
            snapshot.edges.forEach { edge ->
                val uAdj = graph.adjacency[edge.from]
                    ?: throw IllegalArgumentException("Snapshot edge references missing node: ${edge.from}")
                val vAdj = graph.adjacency[edge.to]
                    ?: throw IllegalArgumentException("Snapshot edge references missing node: ${edge.to}")
                uAdj[edge.to] = edge.weight
                vAdj[edge.from] = edge.weight
            }
            return graph
        }
    }
}
