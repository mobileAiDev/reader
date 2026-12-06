package com.ldp.reader.ui.fragment;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.ldp.reader.model.bean.BookChapterBean;
import com.ldp.reader.model.bean.CollBookBean;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class BookShelfViewModelSyncTest {

    @Test
    public void onlineBookIdsExcludeLocalBooksAndInvalidIds() {
        List<String> ids = BookShelfViewModel.onlineBookIdsFrom(Arrays.asList(
                book("1001", false),
                book("-2029479232", false),
                book("C:/local/book.txt", true),
                book("path-md5-local", true),
                book("not-a-server-id", false),
                book("1002", false)
        ));

        assertEquals(Arrays.asList("1001", "-2029479232", "1002"), ids);
    }

    @Test
    public void mergedSyncIdsKeepServerIdsAndOnlyOnlineLocalShelfIds() {
        List<String> ids = BookShelfViewModel.mergeServerAndLocalOnlineIds(
                Arrays.asList(3001L, -3003L, 3002L),
                Arrays.asList(
                        book("3002", false),
                        book("4001", false),
                        book("D:/books/local.txt", true),
                        book("local-md5", true)
                )
        );

        assertEquals(Arrays.asList("3001", "-3003", "3002", "4001"), ids);
    }

    @Test
    public void sourceEngineShelfBooksFromIncludesOnlyNonLocalSourceEngineShelfIds() {
        List<CollBookBean> selected = BookShelfViewModel.sourceEngineShelfBooksFrom(Arrays.asList(
                book("source_engine_shelf_abc", false),
                book("source_engine_shelf_local", true),
                book("1001", false),
                book("source_engine_book_v1_sample", false),
                null
        ));

        assertEquals(1, selected.size());
        assertEquals("source_engine_shelf_abc", selected.get(0).get_id());
    }

    @Test
    public void applySourceEngineShelfUpdateMarksUpdateOnlyWhenChaptersAppend() {
        CollBookBean appendBook = book("source_engine_shelf_append", false);
        appendBook.setUpdate(false);
        appendBook.setChaptersCount(2);
        appendBook.setLastChapter("第2章 起风");
        appendBook.setUpdated("2026-01-01T00:00:00.000Z");
        List<BookChapterBean> existing = Arrays.asList(
                chapter("https://site.example/book/1/1.html", "第1章 初遇"),
                chapter("https://site.example/book/1/2.html", "第2章 起风")
        );
        List<BookChapterBean> refreshed = Arrays.asList(
                chapter("https://site.example/book/1/1.html", "第1章 初遇"),
                chapter("https://site.example/book/1/2.html", "第2章 起风"),
                chapter("https://site.example/book/1/3.html", "第3章 夜雨"),
                chapter("https://site.example/book/1/4.html", "第4章 破局")
        );

        BookShelfViewModel.SourceEngineShelfUpdateResult appendResult =
                BookShelfViewModel.applySourceEngineShelfUpdate(appendBook, existing, refreshed, 1770000000000L);

        assertTrue(appendResult.getApplied());
        assertTrue(appendResult.getHasNewChapters());
        assertEquals(2, appendResult.getAppendedChapters());
        assertTrue(appendBook.getIsUpdate());
        assertEquals(4, appendBook.getChaptersCount());
        assertEquals("第4章 破局", appendBook.getLastChapter());
        assertTrue(!appendBook.getUpdated().equals("2026-01-01T00:00:00.000Z"));

        CollBookBean titleRepairBook = book("source_engine_shelf_repair", false);
        titleRepairBook.setUpdate(false);
        titleRepairBook.setChaptersCount(2);
        titleRepairBook.setLastChapter("第2章 尾...");
        titleRepairBook.setUpdated("2026-01-01T00:00:00.000Z");
        List<BookChapterBean> existingShort = Arrays.asList(
                chapter("https://site.example/book/2/1.html", "第1章 开篇"),
                chapter("https://site.example/book/2/2.html", "第2章 尾...")
        );
        List<BookChapterBean> refreshedFixed = Arrays.asList(
                chapter("https://site.example/book/2/1.html", "第1章 开篇"),
                chapter("https://site.example/book/2/2.html", "第2章 尾声完整标题")
        );

        BookShelfViewModel.SourceEngineShelfUpdateResult repairResult =
                BookShelfViewModel.applySourceEngineShelfUpdate(titleRepairBook, existingShort, refreshedFixed, 1770000000000L);

        assertTrue(repairResult.getApplied());
        assertFalse(repairResult.getHasNewChapters());
        assertTrue(repairResult.getSafeTitleUpgrades() >= 1);
        assertFalse(titleRepairBook.getIsUpdate());
        assertEquals("2026-01-01T00:00:00.000Z", titleRepairBook.getUpdated());
        assertEquals("第2章 尾声完整标题", titleRepairBook.getLastChapter());

        List<BookChapterBean> incompatible = Arrays.asList(
                chapter("https://other.example/book/9/1.html", "第1章 开篇"),
                chapter("https://other.example/book/9/2.html", "第2章 异源")
        );
        BookShelfViewModel.SourceEngineShelfUpdateResult rejected =
                BookShelfViewModel.applySourceEngineShelfUpdate(titleRepairBook, existingShort, incompatible, 1770000000000L);
        assertFalse(rejected.getApplied());

        CollBookBean hydrateBook = book("source_engine_shelf_hydrate", false);
        hydrateBook.setUpdate(false);
        hydrateBook.setChaptersCount(2);
        hydrateBook.setLastChapter("第2章 尾声完整标题");
        hydrateBook.setUpdated("2026-01-01T00:00:00.000Z");
        BookShelfViewModel.SourceEngineShelfUpdateResult hydrateResult =
                BookShelfViewModel.applySourceEngineShelfUpdate(
                        hydrateBook,
                        Collections.<BookChapterBean>emptyList(),
                        refreshedFixed,
                        1770000000000L
                );
        assertTrue(hydrateResult.getApplied());
        assertFalse(hydrateResult.getHasNewChapters());
        assertFalse(hydrateBook.getIsUpdate());
        assertEquals("2026-01-01T00:00:00.000Z", hydrateBook.getUpdated());
    }

    private static BookChapterBean chapter(String link, String title) {
        BookChapterBean chapter = new BookChapterBean();
        chapter.setId("id-" + link.hashCode());
        chapter.setLink(link);
        chapter.setTitle(title);
        return chapter;
    }

    private static CollBookBean book(String id, boolean local) {
        CollBookBean book = new CollBookBean();
        book.set_id(id);
        book.setLocal(local);
        return book;
    }
}
