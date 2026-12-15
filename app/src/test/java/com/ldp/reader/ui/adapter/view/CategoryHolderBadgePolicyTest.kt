package com.ldp.reader.ui.adapter.view

import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryHolderBadgePolicyTest {
    @Test
    fun showsWrongChapterBadgeOnlyForWrongAndBadExtraction() {
        assertTrue(CategoryHolder.shouldShowWrongChapterBadge(V8ChapterMarkState.WRONG.name))
        assertTrue(CategoryHolder.shouldShowWrongChapterBadge(V8ChapterMarkState.BAD_EXTRACTION.name))
        assertFalse(CategoryHolder.shouldShowWrongChapterBadge(V8ChapterMarkState.NON_STORY.name))
        assertFalse(CategoryHolder.shouldShowWrongChapterBadge(V8ChapterMarkState.NORMAL.name))
        assertFalse(CategoryHolder.shouldShowWrongChapterBadge(V8ChapterMarkState.INCONCLUSIVE.name))
        assertFalse(CategoryHolder.shouldShowWrongChapterBadge(null))
        assertFalse(CategoryHolder.shouldShowWrongChapterBadge(""))
    }
}
