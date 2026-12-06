package com.ldp.reader.ui.fragment

import com.ldp.reader.model.bean.BookChapterBean
import com.ldp.reader.model.bean.CollBookBean
import com.ldp.reader.source.sourceIntegrityPersistedReason
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookShelfViewModelSourceUpdateTest {
    @Test
    fun applySourceEngineShelfUpdatePreservesExistingV8IntegrityMarksWhenAppending() {
        val book = CollBookBean().apply {
            set_id("source_engine_shelf_v8_preserve")
            setLocal(false)
            setUpdate(false)
            chaptersCount = 2
            lastChapter = "第2章 错章"
        }
        val existing = listOf(
            BookChapterBean().apply {
                id = "c1"
                link = "https://site.example/book/1/1.html"
                title = "第1章 正文"
            },
            BookChapterBean().apply {
                id = "c2"
                link = "https://site.example/book/1/2.html"
                title = "第2章 错章"
                sourceIntegrityState = V8ChapterMarkState.WRONG.name
                sourceIntegrityConfidence = 0.85
                sourceIntegrityReason = sourceIntegrityPersistedReason(listOf("v8"))
            }
        )
        val refreshed = listOf(
            BookChapterBean().apply {
                id = "c1"
                link = "https://site.example/book/1/1.html"
                title = "第1章 正文"
            },
            BookChapterBean().apply {
                id = "c2"
                link = "https://site.example/book/1/2.html"
                title = "第2章 错章"
            },
            BookChapterBean().apply {
                id = "c3"
                link = "https://site.example/book/1/3.html"
                title = "第3章 新章"
            }
        )

        val result = BookShelfViewModel.applySourceEngineShelfUpdate(
            existingBook = book,
            existingChapters = existing,
            refreshedChapters = refreshed,
            nowMillis = 1770000000000L
        )

        assertTrue(result.applied)
        assertTrue(result.hasNewChapters)
        assertEquals(1, result.appendedChapters)
        val persistedChapters = book.bookChapters.orEmpty()
        assertEquals(3, persistedChapters.size)
        assertEquals(V8ChapterMarkState.WRONG.name, persistedChapters[1].sourceIntegrityState)
        assertEquals(sourceIntegrityPersistedReason(listOf("v8")), persistedChapters[1].sourceIntegrityReason)
    }
}
