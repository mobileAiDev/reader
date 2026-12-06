package com.ldp.reader.ui.activity

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadViewModelTailSyncTest {
    @Test
    fun shouldSyncCatalogOnChapterRefreshCoversLastThreeChapters() {
        assertFalse(ReadViewModel.shouldSyncCatalogOnChapterRefresh(-1, 100))
        assertFalse(ReadViewModel.shouldSyncCatalogOnChapterRefresh(96, 100))
        assertTrue(ReadViewModel.shouldSyncCatalogOnChapterRefresh(97, 100))
        assertTrue(ReadViewModel.shouldSyncCatalogOnChapterRefresh(98, 100))
        assertTrue(ReadViewModel.shouldSyncCatalogOnChapterRefresh(99, 100))
        assertFalse(ReadViewModel.shouldSyncCatalogOnChapterRefresh(100, 100))

        assertTrue(ReadViewModel.shouldSyncCatalogOnChapterRefresh(0, 2))
        assertTrue(ReadViewModel.shouldSyncCatalogOnChapterRefresh(1, 2))
        assertFalse(ReadViewModel.shouldSyncCatalogOnChapterRefresh(2, 2))

        assertFalse(ReadViewModel.shouldSyncCatalogOnChapterRefresh(0, 0))
    }
}
