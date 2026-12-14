package io.github.depotcore.core

import android.annotation.SuppressLint
import com.github.luben.zstd.Zstd
import org.tukaani.xz.LZMAInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin cryptographic, decompression, and integrity helpers for Steam depot chunks.
 *
 * Supports AES-256-ECB(IV) + AES-256-CBC decryption, Valve VZip (`VZ` / LZMA), Valve VZstd
 * (`VSZa` / 16 KB aligned `zstd-jni`), and legacy ZIP (`PK\x03\x04`) payloads, followed by
 * strict Steam Adler-32 (seed 0) and SHA-1 `chunkID` verification.
 */
object SteamChunkCodec {
    /** Hard upper bound on a single decompressed Steam depot chunk (guards against malformed OOM frames). */
    const val MAX_UNCOMPRESSED_CHUNK_BYTES = 64 * 1024 * 1024

    private const val ADLER_MOD = 65521L
    private const val ADLER_NMAX = 5552
    private const val VZIP_HEADER_LEN = 7
    private const val VZIP_PROPS_LEN = 5
    private const val VZIP_FOOTER_LEN = 10
    private const val VZSTD_HEADER_LEN = 8
    private const val VZSTD_FOOTER_LEN = 15

    /**
     * Decrypts, decompresses, and verifies a raw CDN chunk payload into a freshly sized byte array.
     * Throws [IOException] if decryption, decompression, size, Adler-32, or SHA-1 verification fails.
     */
    fun decodeAndVerify(chunk: DepotChunkSpec, rawEncrypted: ByteArray, depotKey: ByteArray): ByteArray {
        val chunkId = chunk.chunkIdSha1
        if (chunkId.isEmpty()) throw IOException("Missing chunkID in depot chunk")
        if (chunk.uncompressedLength !in 0..MAX_UNCOMPRESSED_CHUNK_BYTES) {
            throw IOException(
                "Invalid uncompressed chunk length for ${hex(chunkId)}: ${chunk.uncompressedLength}",
            )
        }
        val decrypted = try {
            decryptAes256EcbCbc(rawEncrypted, depotKey)
        } catch (e: Exception) {
            throw IOException("Failed to decrypt depot chunk ${hex(chunkId)}: ${e.message}", e)
        }
        val uncompressed = try {
            decompressPayload(decrypted, chunk.uncompressedLength)
        } catch (e: Exception) {
            throw IOException("Failed to decompress depot chunk ${hex(chunkId)}: ${e.message}", e)
        }
        if (uncompressed.size != chunk.uncompressedLength) {
            throw IOException(
                "Chunk ${hex(chunkId)} size mismatch: expected ${chunk.uncompressedLength}, got ${uncompressed.size}",
            )
        }
        verifyUncompressed(uncompressed, chunkId, chunk.checksumAdler32)
        return uncompressed
    }

    /** Decompresses a decrypted Valve chunk frame (`VSZa` Zstd, `VZ` LZMA, `PK` ZIP, or raw). */
    fun decompressPayload(decrypted: ByteArray, expectedLength: Int): ByteArray {
        if (expectedLength !in 0..MAX_UNCOMPRESSED_CHUNK_BYTES) {
            throw IOException("Invalid expected uncompressed length: $expectedLength")
        }
        val maxSize = if (expectedLength > 0) expectedLength else MAX_UNCOMPRESSED_CHUNK_BYTES
        return when {
            isVzstd(decrypted) -> decompressVzstd(decrypted, maxSize)
            isVzip(decrypted) -> decompressVzip(decrypted, maxSize)
            isZip(decrypted) -> decompressZip(decrypted, expectedLength, maxSize)
            else -> decrypted
        }
    }

    /** Verifies an already-decompressed chunk buffer against Steam's Adler-32 and SHA-1 `chunkID`. */
    fun verifyUncompressed(uncompressed: ByteArray, expectedChunkIdSha1: ByteArray, expectedAdler32: Int) {
        val actualAdler = adler32(uncompressed)
        if (actualAdler != expectedAdler32) {
            throw IOException(
                "Chunk ${hex(expectedChunkIdSha1)} Adler32 mismatch: expected $expectedAdler32, got $actualAdler",
            )
        }
        val actualSha1 = sha1(uncompressed)
        if (!actualSha1.contentEquals(expectedChunkIdSha1)) {
            throw IOException(
                "Chunk SHA-1 mismatch: expected ${hex(expectedChunkIdSha1)}, got ${hex(actualSha1)}",
            )
        }
    }

    /**
     * Valve SteamPipe Adler-32 checksum (starts from `initial = 0`, unlike RFC 1950's seed `1`).
     */
    fun adler32(data: ByteArray, initial: Int = 0): Int {
        var a = (initial and 0xFFFF).toLong()
        var b = ((initial ushr 16) and 0xFFFF).toLong()
        var i = 0
        val len = data.size
        while (i < len) {
            val end = minOf(len, i + ADLER_NMAX)
            while (i < end) {
                a += (data[i].toInt() and 0xFF).toLong()
                b += a
                i++
            }
            a %= ADLER_MOD
            b %= ADLER_MOD
        }
        return ((b shl 16) or a).toInt()
    }

    /**
     * Encrypts [plain] using Steam's depot chunk scheme:
     * first 16 bytes = AES-256-ECB(iv, depotKey), remainder = AES-256-CBC(plain, depotKey, iv).
     */
    @SuppressLint("GetInstance")
    fun encryptAes256EcbCbc(plain: ByteArray, depotKey: ByteArray, iv: ByteArray): ByteArray {
        require(depotKey.size == 32) { "Steam depot key must be 32 bytes" }
        require(iv.size == 16) { "AES IV must be 16 bytes" }
        val keySpec = SecretKeySpec(depotKey, "AES")
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, keySpec)
        val encryptedIv = ecb.doFinal(iv)

        val cbc = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cbc.init(Cipher.ENCRYPT_MODE, keySpec, IvParameterSpec(iv))
        val body = cbc.doFinal(plain)
        return encryptedIv + body
    }

    /** Decrypts Steam's AES-256-ECB(IV) + AES-256-CBC(payload) envelope using standard JCA AES. */
    @SuppressLint("GetInstance")
    fun decryptAes256EcbCbc(encrypted: ByteArray, depotKey: ByteArray): ByteArray {
        require(depotKey.size == 32) { "Steam depot key must be 32 bytes" }
        require(encrypted.size > 16) { "Encrypted Steam payload too short" }
        val keySpec = SecretKeySpec(depotKey, "AES")
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.DECRYPT_MODE, keySpec)
        val iv = ecb.doFinal(encrypted, 0, 16)

        val cbc = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cbc.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv))
        return cbc.doFinal(encrypted, 16, encrypted.size - 16)
    }

    fun sha1(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)

    fun hex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val alphabet = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = alphabet[v ushr 4]
            chars[i * 2 + 1] = alphabet[v and 0x0F]
        }
        return String(chars)
    }

    private fun isVzstd(data: ByteArray): Boolean = data.size > VZSTD_HEADER_LEN + VZSTD_FOOTER_LEN &&
        data[0] == 'V'.code.toByte() &&
        data[1] == 'S'.code.toByte() &&
        data[2] == 'Z'.code.toByte() &&
        data[3] == 'a'.code.toByte()

    private fun isVzip(data: ByteArray): Boolean = data.size > VZIP_HEADER_LEN + VZIP_PROPS_LEN + VZIP_FOOTER_LEN &&
        data[0] == 'V'.code.toByte() &&
        data[1] == 'Z'.code.toByte()

    private fun isZip(data: ByteArray): Boolean = data.size > 4 &&
        data[0] == 0x50.toByte() &&
        data[1] == 0x4B.toByte() &&
        data[2] == 0x03.toByte() &&
        data[3] == 0x04.toByte()

    private fun decompressVzstd(frame: ByteArray, maxSize: Int): ByteArray {
        val footerStart = frame.size - VZSTD_FOOTER_LEN
        if (frame[frame.size - 3] != 'z'.code.toByte() ||
            frame[frame.size - 2] != 's'.code.toByte() ||
            frame[frame.size - 1] != 'v'.code.toByte()
        ) {
            throw IOException("Invalid VZstd footer magic")
        }
        val bb = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        val expectedCrc = bb.getInt(footerStart)
        val uncompressedSize = bb.getInt(footerStart + 4)
        if (uncompressedSize < 0 || uncompressedSize > maxSize) {
            throw IOException("Invalid VZstd uncompressed size: $uncompressedSize (max $maxSize)")
        }
        val compressed = frame.copyOfRange(VZSTD_HEADER_LEN, footerStart)
        val out = ByteArray(uncompressedSize)
        val written = Zstd.decompress(out, compressed)
        if (Zstd.isError(written)) {
            throw IOException("Zstd decompression error: ${Zstd.getErrorName(written)}")
        }
        if (written.toInt() != uncompressedSize) {
            throw IOException("VZstd size mismatch: expected $uncompressedSize, got $written")
        }
        val actualCrc = CRC32().apply { update(out) }.value.toInt()
        if (actualCrc != expectedCrc) {
            throw IOException("VZstd CRC32 mismatch: expected $expectedCrc, got $actualCrc")
        }
        return out
    }

    private fun decompressVzip(frame: ByteArray, maxSize: Int): ByteArray {
        val footerStart = frame.size - VZIP_FOOTER_LEN
        if (frame[frame.size - 2] != 'z'.code.toByte() || frame[frame.size - 1] != 'v'.code.toByte()) {
            throw IOException("Invalid VZip footer magic")
        }
        val bb = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        val expectedCrc = bb.getInt(footerStart)
        val uncompressedSize = bb.getInt(footerStart + 4)
        if (uncompressedSize < 0 || uncompressedSize > maxSize) {
            throw IOException("Invalid VZip uncompressed size: $uncompressedSize (max $maxSize)")
        }

        val bodyStart = VZIP_HEADER_LEN + VZIP_PROPS_LEN
        val bodyLen = footerStart - bodyStart
        val lzmaStream = ByteArray(13 + bodyLen)
        System.arraycopy(frame, VZIP_HEADER_LEN, lzmaStream, 0, VZIP_PROPS_LEN)
        ByteBuffer.wrap(lzmaStream, 5, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(uncompressedSize.toLong())
        System.arraycopy(frame, bodyStart, lzmaStream, 13, bodyLen)

        val out = ByteArray(uncompressedSize)
        LZMAInputStream(ByteArrayInputStream(lzmaStream)).use { input ->
            var offset = 0
            while (offset < uncompressedSize) {
                val n = input.read(out, offset, uncompressedSize - offset)
                if (n < 0) break
                offset += n
            }
            if (offset != uncompressedSize) {
                throw IOException("VZip truncated stream: expected $uncompressedSize, got $offset")
            }
        }
        val actualCrc = CRC32().apply { update(out) }.value.toInt()
        if (actualCrc != expectedCrc) {
            throw IOException("VZip CRC32 mismatch: expected $expectedCrc, got $actualCrc")
        }
        return out
    }

    private fun decompressZip(frame: ByteArray, expectedLength: Int, maxSize: Int): ByteArray {
        ZipInputStream(ByteArrayInputStream(frame)).use { zis ->
            zis.nextEntry ?: throw IOException("Empty ZIP chunk payload")
            val initialCap = expectedLength.coerceIn(256, 4 * 1024 * 1024)
            val out = ByteArrayOutputStream(initialCap)
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val n = zis.read(buf)
                if (n < 0) break
                if (n > 0) {
                    total += n
                    if (total > maxSize.toLong()) {
                        throw IOException("ZIP chunk exceeds max uncompressed size ($maxSize)")
                    }
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        }
    }
}
