package io.github.depotcore.amphora

import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import build.amphora.plugin.FileBroker
import io.github.depotcore.core.DepotFileSink
import io.github.depotcore.core.DepotFileStat
import io.github.depotcore.core.DepotReadSession
import io.github.depotcore.core.DepotWriteSession
import io.github.depotcore.core.SinkDisconnectedException
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Adapts Amphora's out-of-process [FileBroker] to `:depotcore-core`'s [DepotFileSink].
 *
 * Translates Binder `DeadObjectException` into [SinkDisconnectedException] so `:depotcore-core`'s
 * downloader automatically pauses in `WAITING_SINK` (`STATUS_WAITING_HOST`) and resumes when
 * the host reconnects.
 */
class AmphoraBrokerSink(private val broker: FileBroker) : DepotFileSink {
    override fun stat(relPath: String): DepotFileStat? = wrapIpc {
        val st = broker.stat(relPath) ?: return@wrapIpc null
        DepotFileStat(relPath = st.relPath ?: relPath, sizeBytes = st.sizeBytes, isDir = st.isDir)
    }

    override fun openWriteSession(relPath: String): DepotWriteSession = wrapIpc {
        val ch = broker.openWriteChannel(relPath)
        object : DepotWriteSession {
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
                ch.close()
            }
        }
    }

    override fun openReadSession(relPath: String): DepotReadSession? = wrapIpc {
        val pfd = try {
            broker.open(relPath, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (_: IllegalStateException) {
            return@wrapIpc null
        }
        val stream = ParcelFileDescriptor.AutoCloseInputStream(pfd)
        val ch = stream.channel
        object : DepotReadSession {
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
                stream.close()
            }
        }
    }

    override fun createEmptyFile(relPath: String) = wrapIpc {
        val mode = ParcelFileDescriptor.MODE_WRITE_ONLY or
            ParcelFileDescriptor.MODE_CREATE or
            ParcelFileDescriptor.MODE_TRUNCATE
        broker.open(relPath, mode).close()
    }

    override fun writeTruncated(relPath: String, data: ByteArray) = wrapIpc {
        val mode = ParcelFileDescriptor.MODE_WRITE_ONLY or
            ParcelFileDescriptor.MODE_CREATE or
            ParcelFileDescriptor.MODE_TRUNCATE
        val pfd = broker.open(relPath, mode)
        ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { out ->
            if (data.isNotEmpty()) out.write(data)
        }
    }

    override fun mkdirs(relPath: String) = wrapIpc {
        if (relPath.isBlank()) return@wrapIpc
        val existing = broker.stat(relPath)
        if (existing != null && existing.isDir) return@wrapIpc
        // IFileBroker guarantees MODE_CREATE implies mkdir -p of parent directories.
        val sentinel = "$relPath/.amphora-dir-init"
        val mode = ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE
        broker.open(sentinel, mode).close()
        runCatching { broker.delete(sentinel, recursive = false) }
        Unit
    }

    override fun rename(fromRel: String, toRel: String): Boolean = wrapIpc {
        broker.rename(fromRel, toRel)
    }

    override fun delete(relPath: String, recursive: Boolean): Boolean = wrapIpc {
        broker.delete(relPath, recursive)
    }

    override fun listTree(excludePrefixes: Set<String>): Pair<Map<String, Long>, Set<String>> = wrapIpc {
        val files = LinkedHashMap<String, Long>()
        val dirs = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        queue.add("")
        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            var token: String? = null
            while (true) {
                val page = try {
                    broker.list(dir, token, 100)
                } catch (_: IllegalStateException) {
                    break
                }
                for (entry in page.entries.orEmpty()) {
                    val rel = entry.relPath ?: continue
                    if (excludePrefixes.any { rel == it || rel.startsWith("$it/") || rel.startsWith(it) }) continue
                    if (entry.isDir) {
                        dirs += rel
                        queue.addLast(rel)
                    } else {
                        files[rel] = entry.sizeBytes
                    }
                }
                val next = page.nextPageToken
                if (next.isNullOrEmpty() || next == token) break
                token = next
            }
        }
        files to dirs
    }

    override fun computeSha1(relPath: String): ByteArray? = wrapIpc {
        val pfd = try {
            broker.open(relPath, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (_: IllegalStateException) {
            return@wrapIpc null
        }
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            val digest = MessageDigest.getInstance("SHA-1")
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) digest.update(buf, 0, n)
            }
            digest.digest()
        }
    }

    override fun allocatableBytes(): Long = wrapIpc {
        broker.allocatableBytes()
    }

    private inline fun <T> wrapIpc(block: () -> T): T = try {
        block()
    } catch (e: DeadObjectException) {
        throw SinkDisconnectedException(e)
    } catch (e: RemoteException) {
        if (e is DeadObjectException) {
            throw SinkDisconnectedException(e)
        } else {
            throw IOException("Host FileBroker IPC failed: ${e.message}", e)
        }
    }
}
