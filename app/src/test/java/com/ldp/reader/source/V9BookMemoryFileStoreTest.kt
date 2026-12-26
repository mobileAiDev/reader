package com.ldp.reader.source

import com.ldp.reader.sourceengine.content.v9.V9BookMemorySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class V9BookMemoryFileStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun atomicSaveAndLoadRoundTripsSnapshotWithoutLeavingTempFiles() {
        assertEquals("source_engine_book_memory_v11", V9BookMemoryFileStore.DIRECTORY_NAME)
        val dir = tempFolder.newFolder("v9_mem")
        val store = V9BookMemoryFileStore(rootDir = dir)
        val snapshot = sampleSnapshot(confirmedCount = 12, lastIndex = 11)

        val key = "local-source-primary\n青云剑途\n忘语"
        assertNull(store.load(key))

        store.save(key, snapshot)
        val persistedFile = store.snapshotFileForKey(key)
        assertTrue(persistedFile.isFile)
        assertTrue(persistedFile.length() in 1L..24_000L)
        assertTrue(dir.listFiles()?.none { it.name.endsWith(".tmp") } == true)

        val reloaded = store.load(key)
        assertNotNull(reloaded)
        assertEquals(snapshot.confirmedChapterCount, reloaded!!.confirmedChapterCount)
        assertEquals(snapshot.lastConfirmedChapterIndex, reloaded.lastConfirmedChapterIndex)
        assertEquals(snapshot.coreCast, reloaded.coreCast)
        assertEquals(snapshot.styleCentroid.size, reloaded.styleCentroid.size)
        assertEquals(snapshot.styleCentroid[0], reloaded.styleCentroid[0], 1e-4f)
        assertEquals(snapshot.memStyle[3], reloaded.memStyle[3], 1e-2f)
        assertEquals(snapshot.memPlot[5], reloaded.memPlot[5], 1e-2f)
    }

    @Test
    fun rejectsAndEvictsCorruptOrTruncatedSnapshotSafely() {
        val dir = tempFolder.newFolder("v9_mem_corrupt")
        val logs = ArrayList<String>()
        val store = V9BookMemoryFileStore(rootDir = dir, logger = logs::add)
        val key = "corrupt-key"
        val snapshot = sampleSnapshot(confirmedCount = 4, lastIndex = 3)
        store.save(key, snapshot)

        val target = store.snapshotFileForKey(key)
        assertTrue(target.isFile)
        target.writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05))

        val loaded = store.load(key)
        assertNull(loaded)
        assertFalse("Corrupt snapshot file must be quarantined/deleted", target.exists())
        assertTrue(logs.any { it.contains("rejected corrupt snapshot") })

        store.save(key, snapshot)
        assertEquals(4, store.load(key)?.confirmedChapterCount)
    }

    @Test
    fun prunesOldestFilesWhenMaxFilesCapExceeded() {
        val dir = tempFolder.newFolder("v9_mem_prune")
        val store = V9BookMemoryFileStore(rootDir = dir, maxFiles = 2, maxTotalBytes = 1024L * 1024L)
        val snap = sampleSnapshot(confirmedCount = 1, lastIndex = 0)

        store.save("book-1", snap)
        store.snapshotFileForKey("book-1").setLastModified(1_000L)
        store.save("book-2", snap)
        store.snapshotFileForKey("book-2").setLastModified(2_000L)
        store.save("book-3", snap)

        val remaining = dir.listFiles { file ->
            file.isFile && file.name.endsWith(".${V9BookMemoryFileStore.SNAPSHOT_EXTENSION}")
        }?.toList().orEmpty()
        assertEquals(2, remaining.size)
        assertFalse(store.snapshotFileForKey("book-1").exists())
        assertTrue(store.snapshotFileForKey("book-3").exists())
    }

    private fun sampleSnapshot(confirmedCount: Int, lastIndex: Int): V9BookMemorySnapshot {
        val memStyle = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE) { i -> ((i % 7) - 3) * 0.1f }
        val memPlot = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE) { i -> ((i % 11) - 5) * 0.05f }
        val styleCentroid = FloatArray(V9BookMemorySnapshot.STYLE_CENTROID_SIZE) { i ->
            if (i == 0) 0.9f else 0.01f
        }
        return V9BookMemorySnapshot(
            memStyle = memStyle,
            memPlot = memPlot,
            styleCentroid = styleCentroid,
            coreCast = setOf("林渊", "青云宗"),
            confirmedChapterCount = confirmedCount,
            lastConfirmedChapterIndex = lastIndex
        )
    }
}
