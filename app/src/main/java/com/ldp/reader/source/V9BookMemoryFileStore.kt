package com.ldp.reader.source

import android.content.Context
import com.ldp.reader.sourceengine.content.v9.V9BookMemorySnapshot
import com.ldp.reader.sourceengine.content.v9.V9BookMemoryStore
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Atomic file-backed [V9BookMemoryStore] persisting per-book [V9BookMemorySnapshot] payloads
 * under `filesDir/source_engine_book_memory_v10/` with strict [V9BookMemorySnapshot.fromBytes] verification
 * and bounded LRU cleanup by file count and total byte size.
 */
internal class V9BookMemoryFileStore internal constructor(
    private val rootDir: File,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    private val logger: (String) -> Unit = { }
) : V9BookMemoryStore {

    constructor(
        context: Context,
        maxFiles: Int = DEFAULT_MAX_FILES,
        maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
        logger: (String) -> Unit = { }
    ) : this(
        rootDir = File((context.applicationContext ?: context).filesDir, DIRECTORY_NAME),
        maxFiles = maxFiles,
        maxTotalBytes = maxTotalBytes,
        logger = logger
    ) {
        // Drop legacy V9-v3 and V10 latent snapshots so incompatible embedding spaces are never mixed with V11.
        runCatching {
            val baseFilesDir = (context.applicationContext ?: context).filesDir
            File(baseFilesDir, LEGACY_V9_DIRECTORY_NAME).takeIf { it.exists() }?.deleteRecursively()
            File(baseFilesDir, LEGACY_V10_DIRECTORY_NAME).takeIf { it.exists() }?.deleteRecursively()
        }
    }

    private val lock = Any()

    init {
        require(maxFiles >= 1) { "maxFiles must be >= 1, got $maxFiles" }
        require(maxTotalBytes >= 1024L) { "maxTotalBytes must be >= 1024, got $maxTotalBytes" }
    }

    override fun load(bookKey: String): V9BookMemorySnapshot? {
        if (bookKey.isBlank()) return null
        val target = snapshotFileForKey(bookKey)
        synchronized(lock) {
            if (!target.isFile) return null
            val bytes = try {
                target.readBytes()
            } catch (e: Throwable) {
                logger("V9BookMemoryFileStore.load read failed for ${target.name}: ${e.message}")
                target.delete()
                return null
            }
            val parsed = try {
                V9BookMemorySnapshot.fromBytes(bytes)
            } catch (e: Throwable) {
                logger("V9BookMemoryFileStore.load rejected corrupt snapshot ${target.name}: ${e.message}")
                target.delete()
                return null
            }
            target.setLastModified(System.currentTimeMillis())
            return parsed
        }
    }

    override fun save(bookKey: String, snapshot: V9BookMemorySnapshot) {
        if (bookKey.isBlank()) return
        val bytes = snapshot.toBytes()
        // Validate serialized framing before replacing any existing snapshot on disk.
        V9BookMemorySnapshot.fromBytes(bytes)
        val target = snapshotFileForKey(bookKey)
        synchronized(lock) {
            if (!rootDir.exists() && !rootDir.mkdirs()) {
                throw IllegalStateException("Failed to create V9 book memory directory: ${rootDir.absolutePath}")
            }
            val tmpFile = File(rootDir, "${target.name}.${System.nanoTime()}.$TMP_EXTENSION")
            try {
                FileOutputStream(tmpFile).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    fos.fd.sync()
                }
                moveAtomicallyOrReplace(tmpFile, target)
                target.setLastModified(System.currentTimeMillis())
                pruneIfNeededLocked(protectedFile = target)
            } finally {
                if (tmpFile.exists()) {
                    tmpFile.delete()
                }
            }
        }
    }

    fun delete(bookKey: String): Boolean {
        if (bookKey.isBlank()) return false
        synchronized(lock) {
            return snapshotFileForKey(bookKey).delete()
        }
    }

    fun clearAll() {
        synchronized(lock) {
            rootDir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    file.delete()
                }
            }
        }
    }

    internal fun snapshotFileForKey(bookKey: String): File {
        return File(rootDir, "${sha256Hex(bookKey)}.$SNAPSHOT_EXTENSION")
    }

    private fun moveAtomicallyOrReplace(tmpFile: File, targetFile: File) {
        try {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    private fun pruneIfNeededLocked(protectedFile: File) {
        val entries = rootDir.listFiles()?.toList().orEmpty()
        entries.filter { it.isFile && it.name.endsWith(".$TMP_EXTENSION") }.forEach { staleTmp ->
            staleTmp.delete()
        }
        val snapshots = entries
            .filter { it.isFile && it.name.endsWith(".$SNAPSHOT_EXTENSION") }
            .sortedBy { it.lastModified() }
            .toMutableList()

        var totalBytes = snapshots.sumOf { it.length() }
        val iterator = snapshots.iterator()
        while (iterator.hasNext() && (snapshots.size > maxFiles || totalBytes > maxTotalBytes)) {
            val candidate = iterator.next()
            if (candidate == protectedFile) continue
            val candidateLen = candidate.length()
            if (candidate.delete()) {
                totalBytes -= candidateLen
                iterator.remove()
            }
        }
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    companion object {
        const val DIRECTORY_NAME = "source_engine_book_memory_v11"
        const val LEGACY_V10_DIRECTORY_NAME = "source_engine_book_memory_v10"
        const val LEGACY_V9_DIRECTORY_NAME = "source_engine_book_memory_v9"
        const val SNAPSHOT_EXTENSION = "nv9m"
        private const val TMP_EXTENSION = "tmp"
        const val DEFAULT_MAX_FILES = 128
        const val DEFAULT_MAX_TOTAL_BYTES = 8L * 1024L * 1024L
    }
}
