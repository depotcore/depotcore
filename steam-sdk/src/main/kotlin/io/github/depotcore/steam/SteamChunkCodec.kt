package io.github.depotcore.steam

import android.annotation.SuppressLint
import `in`.dragonbra.javasteam.steam.cdn.DepotChunk
import `in`.dragonbra.javasteam.types.ChunkData
import `in`.dragonbra.javasteam.util.Adler32
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic and integrity helpers for Steam depot chunks and files.
 *
 * Delegates Valve VZip (LZMA), VZstd (Zstd via 16 KB aligned `zstd-jni`), and ZIP chunk decoding
 * to JavaSteam's [DepotChunk.process], then enforces full SHA-1 verification against `chunkID`
 * (and Adler32 checksum) before any byte is written to the [DepotFileSink].
 */
object SteamChunkCodec {
    /**
     * Decrypts, decompresses, and verifies a raw CDN chunk payload into a freshly sized byte array.
     * Throws [IOException] if size, Adler32, or SHA-1 verification fails.
     */
    fun decodeAndVerify(chunk: ChunkData, rawEncrypted: ByteArray, depotKey: ByteArray): ByteArray {
        SteamCryptoInit.ensureInitialized()
        val chunkId = chunk.chunkID ?: throw IOException("Missing chunkID in depot chunk")
        val dest = ByteArray(chunk.uncompressedLength)
        val written = try {
            DepotChunk.process(chunk, rawEncrypted, dest, depotKey)
        } catch (e: Exception) {
            throw IOException("Failed to decode depot chunk ${hex(chunkId)}: ${e.message}", e)
        }
        if (written != chunk.uncompressedLength) {
            throw IOException(
                "Chunk ${hex(chunkId)} size mismatch: expected ${chunk.uncompressedLength}, got $written",
            )
        }
        verifyUncompressed(dest, chunkId, chunk.checksum)
        return dest
    }

    /** Verifies an already-decompressed chunk buffer against Steam's Adler32 and SHA-1 `chunkID`. */
    fun verifyUncompressed(uncompressed: ByteArray, expectedChunkIdSha1: ByteArray, expectedAdler32: Int) {
        val actualAdler = Adler32.calculate(uncompressed)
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
}
