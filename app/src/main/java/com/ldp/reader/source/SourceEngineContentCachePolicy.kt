package com.ldp.reader.source

import android.util.Log
import com.ldp.reader.model.bean.CollBookBean
import com.ldp.reader.utils.BookManager
import com.ldp.reader.utils.FileUtils
import java.io.File

object SourceEngineContentCachePolicy {
    private const val CACHE_VERSION = "source-engine-content-v12"
    private const val MARKER_FILE = ".source_engine_content_cache_version"
    private const val TAG = "SourceEngineCache"

    fun ensureFresh(book: CollBookBean?) {
        if (book == null || !isSourceEngineBook(book)) {
            return
        }

        val folder = File(BookManager.cacheFolderPath(book.get_id()))
        val marker = File(folder, MARKER_FILE)
        val currentVersion = runCatching { if (marker.exists()) marker.readText() else null }.getOrNull()
        if (currentVersion == CACHE_VERSION) {
            return
        }

        if (folder.exists()) {
            folder.listFiles()
                ?.filter { file -> file.isFile && file.name.endsWith(FileUtils.SUFFIX_CHAPTER_CACHE) }
                ?.forEach { file -> FileUtils.deleteFile(file.absolutePath) }
        }
        folder.mkdirs()
        marker.writeText(CACHE_VERSION)
        BookManager.getInstance().clear()
        Log.i(TAG, "sourceEngineContentCacheInvalidated book=${book.title} version=$CACHE_VERSION")
    }

    /**
     * Stamps a cache folder written or verified by the current source-engine pipeline so a later
     * [ensureFresh] check on book open does not wipe freshly downloaded `.txt` chapter caches.
     */
    fun markFreshForFolder(folder: File?) {
        if (folder == null) return
        runCatching {
            if (!folder.exists() && !folder.mkdirs()) return
            val marker = File(folder, MARKER_FILE)
            val currentVersion = if (marker.exists()) marker.readText() else null
            if (currentVersion != CACHE_VERSION) {
                marker.writeText(CACHE_VERSION)
            }
        }
    }

    private fun isSourceEngineBook(book: CollBookBean): Boolean {
        return SourceEngineBookRoute.isBookId(book.get_id()) ||
            SourceEngineBookRoute.isShelfBookId(book.get_id()) ||
            SourceEngineBookRoute.isBookId(book.bookIdInBiquge)
    }
}
