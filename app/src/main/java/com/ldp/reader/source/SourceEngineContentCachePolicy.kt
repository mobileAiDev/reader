package com.ldp.reader.source

import android.util.Log
import com.ldp.reader.model.bean.CollBookBean
import com.ldp.reader.utils.BookCacheKey
import com.ldp.reader.utils.BookManager
import com.ldp.reader.utils.FileUtils
import java.io.File

object SourceEngineContentCachePolicy {
    private const val CACHE_VERSION = "source-engine-content-v12"
    private const val MARKER_FILE = ".source_engine_content_cache_version"
    private const val TAG = "SourceEngineCache"
    const val DEFAULT_MAX_PER_BOOK_CACHE_BYTES: Long = 64L * 1024L * 1024L
    const val DEFAULT_MAX_PER_BOOK_CHAPTER_FILES: Int = 6_000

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

    /**
     * Builds the protected `.nb` cache filenames belonging to the currently active source catalog
     * so per-book quota eviction never deletes active-source cached chapters.
     */
    fun activeCatalogCacheFileNames(
        cacheBookId: String?,
        chapterLinks: Iterable<String?>,
        chapterTitles: Iterable<String?> = emptyList()
    ): Set<String> {
        val id = cacheBookId?.takeIf { it.isNotBlank() } ?: return emptySet()
        val titles = chapterTitles.toList()
        val protected = LinkedHashSet<String>()
        chapterLinks.forEachIndexed { index, link ->
            val title = titles.getOrNull(index)
            val cacheName = runCatching {
                SourceEngineChapterContentCacheKey.fileName(id, title, link)
            }.getOrNull() ?: return@forEachIndexed
            val segment = BookCacheKey.fileSegment(cacheName)?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
            protected.add(segment + FileUtils.SUFFIX_CHAPTER_CACHE)
        }
        return protected
    }

    /**
     * Retains historical old-source chapter cache files up to a per-book cap while 100% protecting
     * every `.nb` file belonging to [protectedActiveFileNames]. Evicts oldest unprotected `.nb`
     * files by `lastModified()` ascending (then filename) until both byte and file-count limits
     * are satisfied or no unprotected files remain.
     */
    fun enforcePerBookQuota(
        folder: File?,
        protectedActiveFileNames: Set<String> = emptySet(),
        maxTotalBytes: Long = DEFAULT_MAX_PER_BOOK_CACHE_BYTES,
        maxChapterFiles: Int = DEFAULT_MAX_PER_BOOK_CHAPTER_FILES
    ): Int {
        if (folder == null || !folder.exists() || !folder.isDirectory) return 0
        val cacheFiles = folder.listFiles()
            ?.filter { file -> file.isFile && file.name.endsWith(FileUtils.SUFFIX_CHAPTER_CACHE) }
            .orEmpty()
        var totalBytes = cacheFiles.sumOf { it.length() }
        var totalFiles = cacheFiles.size
        if (totalBytes <= maxTotalBytes && totalFiles <= maxChapterFiles) return 0

        val evictable = cacheFiles
            .filter { file -> file.name !in protectedActiveFileNames }
            .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        var evicted = 0
        for (file in evictable) {
            if (totalBytes <= maxTotalBytes && totalFiles <= maxChapterFiles) break
            val size = file.length()
            FileUtils.deleteFile(file.absolutePath)
            if (!file.exists()) {
                totalBytes = (totalBytes - size).coerceAtLeast(0L)
                totalFiles = (totalFiles - 1).coerceAtLeast(0)
                evicted += 1
            }
        }
        if (evicted > 0) {
            Log.i(
                TAG,
                "enforcePerBookQuota folder=${folder.name} evicted=$evicted remainingFiles=$totalFiles remainingBytes=$totalBytes"
            )
        }
        return evicted
    }

    private fun isSourceEngineBook(book: CollBookBean): Boolean {
        return SourceEngineBookRoute.isBookId(book.get_id()) ||
            SourceEngineBookRoute.isShelfBookId(book.get_id()) ||
            SourceEngineBookRoute.isBookId(book.bookIdInBiquge)
    }
}
