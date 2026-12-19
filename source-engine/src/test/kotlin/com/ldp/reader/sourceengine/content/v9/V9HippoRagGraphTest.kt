package com.ldp.reader.sourceengine.content.v9

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V9HippoRagGraphTest {

    @Test
    fun isolatedPendingIslandStaysUnconvergedUntilBridgeCoOccurrenceTriggersPpr() {
        val graph = V9HippoRagGraph()
        graph.ingestChapter(1, listOf("林渊", "苏晴", "青云宗", "青州城"), isMain = true)
        graph.ingestChapter(2, listOf("林渊", "青云宗", "焚天剑"), isMain = true)

        // Ingest an isolated POV island for two chapters.
        graph.ingestChapter(3, listOf("韩立", "青元剑", "天南域"), isMain = false, branchId = "branch-3")
        graph.ingestChapter(4, listOf("韩立", "厉飞雨", "天南域"), isMain = false, branchId = "branch-3")

        val pprBeforeBridge = graph.runPersonalizedPageRank(damping = 0.85, iterations = 12)
        assertEquals(0.0, pprBeforeBridge.branchScores["branch-3"] ?: -1.0, 1e-12)
        assertFalse("branch-3" in pprBeforeBridge.convergedBranchIds)

        // Bridge chapter: MAIN anchor 苏晴 co-occurs with PENDING 韩立.
        graph.ingestChapter(5, listOf("苏晴", "韩立"), isMain = false, branchId = "branch-3")
        val pprAfterBridge = graph.runPersonalizedPageRank(damping = 0.85, iterations = 12)
        assertTrue((pprAfterBridge.branchScores["branch-3"] ?: 0.0) > 0.0)
        assertTrue("branch-3" in pprAfterBridge.convergedBranchIds)

        val promoted = graph.promoteBranch("branch-3")
        assertTrue(promoted.containsAll(listOf("韩立", "青元剑", "天南域", "厉飞雨")))
        assertEquals(V9HippoNodeState.MAIN, graph.node("韩立")?.state)
        assertNull(graph.node("韩立")?.branchId)
        assertTrue(graph.pendingEntitiesByBranch().isEmpty())
    }

    @Test
    fun purgeRemovesPendingIslandAndSnapshotRoundTripsCleanly() {
        val graph = V9HippoRagGraph()
        graph.ingestChapter(1, listOf("林渊", "青云宗"), isMain = true)
        graph.ingestChapter(2, listOf("林渊", "异域修士"), isMain = false, branchId = "branch-2")

        val purged = graph.purgeBranch("branch-2")
        assertEquals(setOf("异域修士"), purged)
        assertNull(graph.node("异域修士"))
        assertEquals(2, graph.nodeCount)
        assertEquals(1, graph.edgeCount)

        val restored = V9HippoRagGraph.fromSnapshot(graph.toSnapshot())
        assertEquals(graph.toSnapshot(), restored.toSnapshot())
    }

    @Test
    fun respectsMaxNodesCapByDecayingAndEvictingStaleNodesAndExtractsFromText() {
        val graph = V9HippoRagGraph(maxNodes = 10)
        (1..6).forEach { chapter ->
            graph.ingestChapter(chapter, listOf("实体A$chapter", "实体B$chapter", "实体C$chapter"), isMain = true)
        }
        assertTrue("Expected nodeCount <= 10, got ${graph.nodeCount}", graph.nodeCount <= 10)

        val extracted = V9HippoRagGraph.extractChapterEntities(
            "清晨雾气弥漫青云宗，林渊说道：“我们前往青州城。”苏晴点头握紧焚天灵剑。"
        )
        assertTrue("林渊" in extracted)
        assertTrue("苏晴" in extracted)
        assertTrue("青云宗" in extracted || "青州城" in extracted)
    }

    @Test
    fun enforcesMaxEdgesCapAndKeepsFullSnapshotUnder60Kb() {
        val graph = V9HippoRagGraph(maxNodes = 256, maxEdges = 512)
        val rng = java.util.Random(2026L)
        for (ch in 0 until 200) {
            val entities = (0 until 12).map { "角色_${(ch * 7 + it * 13) % 240}" }
            graph.ingestChapter(ch, entities, isMain = true)
        }
        assertTrue("Expected edgeCount <= 512, got ${graph.edgeCount}", graph.edgeCount <= 512)
        val snap = graph.toSnapshot()
        assertTrue("Expected snapshot.edges.size <= 512, got ${snap.edges.size}", snap.edges.size <= 512)

        val memSnapshot = V9BookMemorySnapshot(
            memStyle = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE) { rng.nextFloat() * 2f - 1f },
            memPlot = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE) { rng.nextFloat() * 2f - 1f },
            styleCentroid = FloatArray(V9BookMemorySnapshot.STYLE_CENTROID_SIZE) { rng.nextFloat() },
            tttState = V9TitansState(
                w1 = FloatArray(V9BookMemorySnapshot.TTT_W1_SIZE) { rng.nextFloat() * 2f - 1f },
                b1 = FloatArray(V9BookMemorySnapshot.TTT_B1_SIZE) { rng.nextFloat() },
                w2 = FloatArray(V9BookMemorySnapshot.TTT_W2_SIZE) { rng.nextFloat() * 2f - 1f },
                b2 = FloatArray(V9BookMemorySnapshot.TTT_B2_SIZE) { rng.nextFloat() },
                stepCount = 200
            ),
            hippoGraph = snap,
            confirmedChapterCount = 200,
            lastConfirmedChapterIndex = 199
        )
        val bytes = memSnapshot.toBytes()
        assertTrue("Expected dense snapshot < 60KB, got ${bytes.size} bytes", bytes.size < 60 * 1024)
        assertEquals(snap.edges.size, V9BookMemorySnapshot.fromBytes(bytes).hippoGraph.edges.size)
    }

    @Test
    fun protectsPendingNodesAndEdgesUnderSaturationAndEvictsStaleQ1BeforeActiveQ4Cast() {
        assertEquals(0.95f, V9HippoRagGraph.DEFAULT_EDGE_DECAY_FACTOR, 1e-6f)

        val graph = V9HippoRagGraph(maxNodes = 10, maxEdges = 16, edgeDecayFactor = 0.95f, minEdgeWeight = 0.01f)
        // Q1 stale entities at chapter 1 (hitCount = 3 each) vs active protagonist -> 5*4/2 = 10 edges.
        repeat(3) {
            graph.ingestChapter(1, listOf("主角林渊", "旧章路人甲", "旧章路人乙", "旧章路人丙", "旧章路人丁"), isMain = true)
        }
        // PENDING island added at chapter 2 with an edge to MAIN anchor.
        graph.ingestChapter(2, listOf("暂挂新角", "暂挂地点"), isMain = false, branchId = "branch-2")
        graph.ingestChapter(2, listOf("主角林渊", "暂挂新角"), isMain = false, branchId = "branch-2")

        // Advance to Q4 (chapter 300) with newer MAIN cast saturating maxNodes (10) & maxEdges (16).
        repeat(2) {
            graph.ingestChapter(298, listOf("主角林渊", "后期伙伴丙", "后期伙伴丁", "后期伙伴戊"), isMain = true)
        }
        graph.ingestChapter(300, listOf("主角林渊", "最新反派戊", "最新宗门己", "最新法宝庚", "最新城池辛"), isMain = true)

        assertTrue("Expected nodeCount <= 10, got ${graph.nodeCount}", graph.nodeCount <= 10)
        assertTrue("Expected edgeCount <= 16, got ${graph.edgeCount}", graph.edgeCount <= 16)

        // PENDING nodes must NEVER be evicted under saturation!
        assertEquals(V9HippoNodeState.PENDING, graph.node("暂挂新角")?.state)
        assertEquals(V9HippoNodeState.PENDING, graph.node("暂挂地点")?.state)

        // Active protagonist & Q4 entities survive ahead of stale Q1 entities.
        assertEquals(V9HippoNodeState.MAIN, graph.node("主角林渊")?.state)
        assertEquals(V9HippoNodeState.MAIN, graph.node("最新反派戊")?.state)
        assertNull(graph.node("旧章路人甲"))
        assertNull(graph.node("旧章路人乙"))

        // PENDING-incident edges must NOT decay and must be prioritized in snapshot truncation.
        val snap = graph.toSnapshot()
        assertTrue(snap.edges.size <= 16)
        val pendingEdge = snap.edges.firstOrNull {
            (it.from == "暂挂地点" && it.to == "暂挂新角") || (it.from == "暂挂新角" && it.to == "暂挂地点")
        }
        assertTrue("Expected PENDING-PENDING edge preserved without decay, got $snap", pendingEdge != null && pendingEdge.weight == 1.0f)
        val bridgeEdge = snap.edges.firstOrNull {
            (it.from == "主角林渊" && it.to == "暂挂新角") || (it.from == "暂挂新角" && it.to == "主角林渊")
        }
        assertTrue("Expected MAIN-PENDING bridge edge preserved without decay", bridgeEdge != null && bridgeEdge.weight == 1.0f)
    }
}
