package io.github.depotcore.core

import android.annotation.SuppressLint
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale

/** Metadata for a file or directory inside a [DepotFileSink]. */
data class DepotFileStat(val relPath: String, val sizeBytes: Long, val isDir: Boolean)

/** Reusable positional write handle for a single staged `.part` file. */
interface DepotWriteSession : Closeable {
    fun writeAt(offset: Long, data: ByteArray)
}

/** Reusable positional read handle for chunk-level delta reuse during updates. */
interface DepotReadSession : Closeable {
    /** Reads exactly [length] bytes at [offset], or returns `null` if unavailable/truncated. */
    fun readAt(offset: Long, length: Int): ByteArray?
}

/**
 * Thrown by a [DepotFileSink] implementation when an out-of-process storage broker temporarily
 * disconnects (e.g. Android Binder `DeadObjectException`) and can be reattached later.
 */
class SinkDisconnectedException(cause: Throwable? = null) : IOException("Storage sink disconnected", cause)

/**
 * Storage abstraction used by [SteamDepotDownloader].
 *
 * Keeps the SDK decoupled from any specific filesystem or IPC mechanism: standard Android/JVM
 * apps can use [LocalDirectoryFileSink], while sandboxed plugins can bridge an out-of-process
 * file broker or Android SAF document tree.
 */
interface DepotFileSink {
    fun stat(relPath: String): DepotFileStat?
    fun openWriteSession(relPath: String): DepotWriteSession
    fun openReadSession(relPath: String): DepotReadSession? = null
    fun createEmptyFile(relPath: String)
    fun mkdirs(relPath: String)
    fun rename(fromRel: String, toRel: String): Boolean
    fun delete(relPath: String, recursive: Boolean): Boolean
    fun listTree(excludePrefixes: Set<String> = emptySet()): Pair<Map<String, Long>, Set<String>>
    fun computeSha1(relPath: String): ByteArray?
    fun allocatableBytes(): Long

    fun writeAt(relPath: String, offset: Long, data: ByteArray) {
        openWriteSession(relPath).use { it.writeAt(offset, data) }
    }

    /**
     * Atomically truncates/creates [relPath] and writes [data] in one step when supported.
     * Eliminates a separate `createEmptyFile` IPC round-trip on single-chunk files.
     */
    fun writeTruncated(relPath: String, data: ByteArray) {
        createEmptyFile(relPath)
        if (data.isNotEmpty()) writeAt(relPath, 0L, data)
    }
}

/**
 * Ready-to-use [DepotFileSink] backed by a standard local directory ([File]).
 *
 * Performs case-insensitive segment resolution when looking up existing paths on case-sensitive
 * Linux/Android filesystems so Windows Steam depots with mixed directory casing never split into
 * duplicate sibling directories.
 */
class LocalDirectoryFileSink(private val rootDir: File, private val allocatableOverride: Long? = null) :
    DepotFileSink {
    override fun stat(relPath: String): DepotFileStat? {
        val f = resolveExistingOrTarget(relPath)
        if (!f.exists()) return null
        return DepotFileStat(
            relPath = relPath,
            sizeBytes = if (f.isDirectory) 0L else f.length(),
            isDir = f.isDirectory,
        )
    }

    override fun openWriteSession(relPath: String): DepotWriteSession {
        val f = resolveExistingOrTarget(relPath)
        f.parentFile?.mkdirs()
        val raf = RandomAccessFile(f, "rw")
        val ch = raf.channel
        return object : DepotWriteSession {
            override fun writeAt(offset: Long, data: ByteArray) {
                var pos = offset
                val buf = ByteBuffer.wrap(data)
                while (buf.hasRemaining()) {
                    val n = ch.write(buf, pos)
                    if (n <= 0) throw IOException("Short positional write to $relPath at $offset")
                    pos += n
                }
            }

            override fun close() {
                raf.close()
            }
        }
    }

    override fun openReadSession(relPath: String): DepotReadSession? {
        val f = resolveExistingOrTarget(relPath)
        if (!f.isFile) return null
        val raf = RandomAccessFile(f, "r")
        val ch = raf.channel
        return object : DepotReadSession {
            override fun readAt(offset: Long, length: Int): ByteArray? {
                if (offset < 0L || length <= 0) return null
                val out = ByteArray(length)
                val buf = ByteBuffer.wrap(out)
                var pos = offset
                while (buf.hasRemaining()) {
                    val n = ch.read(buf, pos)
                    if (n <= 0) return null
                    pos += n
                }
                return out
            }

            override fun close() {
                raf.close()
            }
        }
    }

    override fun createEmptyFile(relPath: String) {
        val f = resolveExistingOrTarget(relPath)
        f.parentFile?.mkdirs()
        f.writeBytes(ByteArray(0))
    }

    override fun writeTruncated(relPath: String, data: ByteArray) {
        val f = resolveExistingOrTarget(relPath)
        f.parentFile?.mkdirs()
        f.writeBytes(data)
    }

    override fun mkdirs(relPath: String) {
        if (relPath.isBlank()) return
        val dir = resolveExistingOrTarget(relPath)
        dir.mkdirs()
    }

    override fun rename(fromRel: String, toRel: String): Boolean {
        val from = resolveExistingOrTarget(fromRel)
        if (!from.exists()) return false
        val to = resolveExistingOrTarget(toRel)
        to.parentFile?.mkdirs()
        if (to.exists() && to != from) to.delete()
        return from.renameTo(to)
    }

    override fun delete(relPath: String, recursive: Boolean): Boolean {
        val f = resolveExistingOrTarget(relPath)
        if (!f.exists()) return false
        return if (recursive) f.deleteRecursively() else f.delete()
    }

    override fun listTree(excludePrefixes: Set<String>): Pair<Map<String, Long>, Set<String>> {
        val files = LinkedHashMap<String, Long>()
        val dirs = LinkedHashSet<String>()
        if (!rootDir.isDirectory) return files to dirs
        val queue = ArrayDeque<Pair<File, String>>()
        queue.add(rootDir to "")
        while (queue.isNotEmpty()) {
            val (dir, relPrefix) = queue.removeFirst()
            val children = dir.listFiles()?.sortedBy { it.name }.orEmpty()
            for (child in children) {
                val rel = if (relPrefix.isEmpty()) child.name else "$relPrefix/${child.name}"
                if (excludePrefixes.any { rel == it || rel.startsWith("$it/") || rel.startsWith(it) }) continue
                if (child.isDirectory) {
                    dirs += rel
                    queue.addLast(child to rel)
                } else {
                    files[rel] = child.length()
                }
            }
        }
        return files to dirs
    }

    override fun computeSha1(relPath: String): ByteArray? {
        val f = resolveExistingOrTarget(relPath)
        if (!f.isFile) return null
        val digest = MessageDigest.getInstance("SHA-1")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) digest.update(buf, 0, n)
            }
        }
        return digest.digest()
    }

    @SuppressLint("UsableSpace")
    override fun allocatableBytes(): Long = allocatableOverride ?: rootDir.usableSpace

    private fun resolveExistingOrTarget(relPath: String): File {
        if (relPath.isEmpty()) return rootDir
        if (relPath.indexOf('\u0000') >= 0 || relPath.startsWith("/") || relPath.contains('\\')) {
            throw SecurityException("Illegal depot sink path: $relPath")
        }
        var cur = rootDir
        val segments = relPath.split('/').filter { it.isNotEmpty() }
        for (seg in segments) {
            if (seg == "." || seg == "..") {
                throw SecurityException("Path traversal rejected in depot sink: $relPath")
            }
            val exact = File(cur, seg)
            if (exact.exists()) {
                cur = exact
            } else {
                val matched = cur.listFiles()?.firstOrNull { it.name.equals(seg, ignoreCase = true) }
                cur = matched ?: exact
            }
        }
        val rootNorm = rootDir.toPath().toAbsolutePath().normalize()
        val targetNorm = cur.toPath().toAbsolutePath().normalize()
        if (!targetNorm.startsWith(rootNorm)) {
            throw SecurityException("Resolved depot sink path escapes root: $relPath")
        }
        return cur
    }
}
