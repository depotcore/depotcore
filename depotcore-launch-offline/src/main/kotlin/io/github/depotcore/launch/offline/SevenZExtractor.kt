package io.github.depotcore.launch.offline

import org.tukaani.xz.DeltaOptions
import org.tukaani.xz.LZMA2InputStream
import org.tukaani.xz.LZMAInputStream
import org.tukaani.xz.X86Options
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.zip.CRC32

/**
 * Minimal pure-Kotlin 7z archive extractor supporting multi-stream coders (specifically x86 BCJ2),
 * LZMA2, LZMA, Delta, and BCJ filters using `org.tukaani:xz` — zero JNI and zero `commons-compress`
 * dependency.
 *
 * Designed specifically for allowlisted extraction of verified runtime archives (such as
 * `gbe_fork`'s `emu-win-release-*.7z`, which packs solid `Delta + LZMA2 + LZMA + BCJ2` blocks
 * that Apache Commons Compress rejects with "Multi input/output stream coders are not yet supported").
 */
internal object SevenZExtractor {
    private val SIGNATURE = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)

    private const val K_END = 0x00
    private const val K_HEADER = 0x01
    private const val K_MAIN_STREAMS_INFO = 0x04
    private const val K_FILES_INFO = 0x05
    private const val K_PACK_INFO = 0x06
    private const val K_UNPACK_INFO = 0x07
    private const val K_SUB_STREAMS_INFO = 0x08
    private const val K_SIZE = 0x09
    private const val K_CRC = 0x0A
    private const val K_FOLDER = 0x0B
    private const val K_CODERS_UNPACK_SIZE = 0x0C
    private const val K_NUM_UNPACK_STREAM = 0x0D
    private const val K_EMPTY_STREAM = 0x0E
    private const val K_EMPTY_FILE = 0x0F
    private const val K_NAME = 0x11
    private const val K_ENCODED_HEADER = 0x17

    private val CODER_COPY = byteArrayOf(0x00)
    private val CODER_DELTA = byteArrayOf(0x03)
    private val CODER_LZMA2 = byteArrayOf(0x21)
    private val CODER_LZMA = byteArrayOf(0x03, 0x01, 0x01)
    private val CODER_BCJ_X86 = byteArrayOf(0x03, 0x03, 0x01, 0x03)
    private val CODER_BCJ2 = byteArrayOf(0x03, 0x03, 0x01, 0x1B)

    /**
     * Streams every non-directory entry whose normalized path (`/` separators, no leading `/`)
     * satisfies [predicate] to [onEntry]. Folders containing no matching entries are skipped
     * completely without decompressing them.
     */
    fun extractMatching(
        archiveFile: File,
        predicate: (normalizedPath: String) -> Boolean,
        onEntry: (normalizedPath: String, stream: InputStream, size: Long) -> Unit,
    ): Int {
        FileChannel.open(archiveFile.toPath(), StandardOpenOption.READ).use { channel ->
            val headerBytes = readArchiveHeader(channel)
            val header = parseHeader(ByteReader(headerBytes))
            val streams = header.streamsInfo ?: return 0
            val files = header.files

            // Map each non-empty file to its (folderIndex, size).
            var folderIdx = 0
            var streamInFolder = 0
            var subIdx = 0
            val folderMatches = HashMap<Int, MutableList<Pair<String, Long>>>()
            val folderPlan = Array(streams.folders.size) { ArrayList<Pair<String?, Long>>() }

            for (file in files) {
                if (file.isEmptyStream) {
                    if (!file.isDirectory && predicate(file.name)) {
                        onEntry(file.name, ByteArrayInputStream(ByteArray(0)), 0L)
                    }
                    continue
                }
                while (folderIdx < streams.folders.size && streamInFolder >= streams.numUnpackStreams[folderIdx]) {
                    folderIdx++
                    streamInFolder = 0
                }
                if (folderIdx >= streams.folders.size) {
                    throw IOException("7z stream count mismatch")
                }
                val size = streams.subStreamSizes[subIdx++]
                val matched = predicate(file.name)
                folderPlan[folderIdx].add((if (matched) file.name else null) to size)
                if (matched) {
                    folderMatches.getOrPut(folderIdx) { ArrayList() }.add(file.name to size)
                }
                streamInFolder++
            }

            var extracted = 0
            var packStreamCursor = 0
            for (fIdx in streams.folders.indices) {
                val folder = streams.folders[fIdx]
                val packCount = folder.packedStreamIndices.size
                val packBase = packStreamCursor
                packStreamCursor += packCount

                val entries = folderPlan[fIdx]
                val lastWantedIndex = entries.indexOfLast { it.first != null }
                if (lastWantedIndex < 0) continue

                val folderInput = openFolderStream(channel, streams, folder, packBase)
                folderInput.use { stream ->
                    for (eIdx in 0..lastWantedIndex) {
                        val (name, size) = entries[eIdx]
                        if (name != null) {
                            val bounded = ExactLengthInputStream(stream, size)
                            onEntry(name, bounded, size)
                            bounded.drainRemaining()
                            extracted++
                        } else {
                            skipFully(stream, size)
                        }
                    }
                }
            }
            return extracted
        }
    }

    private fun readArchiveHeader(channel: FileChannel): ByteArray {
        val sig = ByteArray(32)
        readChannelFully(channel, 0L, sig)
        for (i in SIGNATURE.indices) {
            if (sig[i] != SIGNATURE[i]) throw IOException("Not a valid 7z archive (bad signature)")
        }
        val bb = ByteBuffer.wrap(sig).order(ByteOrder.LITTLE_ENDIAN)
        val startCrc = bb.getInt(8).toLong() and 0xFFFFFFFFL
        val nextHeaderOffset = bb.getLong(12)
        val nextHeaderSize = bb.getLong(20)
        val nextHeaderCrc = bb.getInt(28).toLong() and 0xFFFFFFFFL

        val crc = CRC32().apply { update(sig, 12, 20) }.value
        if (crc != startCrc) throw IOException("7z start header CRC mismatch")
        if (nextHeaderOffset < 0L || nextHeaderSize <= 0L || nextHeaderSize > 64L * 1024L * 1024L) {
            throw IOException("Invalid 7z next header bounds: offset=$nextHeaderOffset size=$nextHeaderSize")
        }

        val rawNext = ByteArray(nextHeaderSize.toInt())
        readChannelFully(channel, 32L + nextHeaderOffset, rawNext)
        val actualNextCrc = CRC32().apply { update(rawNext) }.value
        if (actualNextCrc != nextHeaderCrc) throw IOException("7z next header CRC mismatch")

        val reader = ByteReader(rawNext)
        return when (val firstId = reader.readByte()) {
            K_HEADER -> rawNext
            K_ENCODED_HEADER -> {
                val encStreams = parseStreamsInfo(reader)
                if (encStreams.folders.size != 1) {
                    throw IOException("Unsupported encoded 7z header folder count: ${encStreams.folders.size}")
                }
                val folder = encStreams.folders[0]
                val expectedSize = folder.finalUnpackSize().toInt()
                val decoded = ByteArrayOutputStream(expectedSize)
                openFolderStream(channel, encStreams, folder, 0).use { input ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        decoded.write(buf, 0, n)
                    }
                }
                val bytes = decoded.toByteArray()
                if (bytes.isEmpty() || (bytes[0].toInt() and 0xFF) != K_HEADER) {
                    throw IOException("Decoded 7z header missing kHeader marker")
                }
                bytes
            }
            else -> throw IOException("Unexpected 7z header marker: 0x${firstId.toString(16)}")
        }
    }

    private fun parseHeader(r: ByteReader): Header {
        val marker = r.readByte()
        if (marker != K_HEADER) throw IOException("Expected kHeader, got 0x${marker.toString(16)}")
        var streamsInfo: StreamsInfo? = null
        var files: List<FileEntry> = emptyList()
        while (true) {
            when (val id = r.readByte()) {
                K_END -> break
                K_MAIN_STREAMS_INFO -> streamsInfo = parseStreamsInfo(r)
                K_FILES_INFO -> files = parseFilesInfo(r)
                else -> throw IOException("Unsupported 7z header section: 0x${id.toString(16)}")
            }
        }
        return Header(streamsInfo, files)
    }

    private fun parseStreamsInfo(r: ByteReader): StreamsInfo {
        var packPos = 0L
        var packSizes = LongArray(0)
        var folders: List<Folder> = emptyList()
        var numUnpackStreams = IntArray(0)
        var subStreamSizes = LongArray(0)

        while (true) {
            when (val id = r.readByte()) {
                K_END -> break
                K_PACK_INFO -> {
                    packPos = r.readUint64()
                    val numPackStreams = r.readUint64().toInt()
                    packSizes = LongArray(numPackStreams)
                    while (true) {
                        when (val pid = r.readByte()) {
                            K_END -> break
                            K_SIZE -> for (i in 0 until numPackStreams) packSizes[i] = r.readUint64()
                            K_CRC -> skipDigests(r, numPackStreams)
                            else -> throw IOException("Unsupported kPackInfo field: 0x${pid.toString(16)}")
                        }
                    }
                }
                K_UNPACK_INFO -> {
                    while (true) {
                        when (val uid = r.readByte()) {
                            K_END -> break
                            K_FOLDER -> {
                                val numFolders = r.readUint64().toInt()
                                val external = r.readByte()
                                if (external != 0) throw IOException("External 7z folders not supported")
                                folders = List(numFolders) { parseFolder(r) }
                            }
                            K_CODERS_UNPACK_SIZE -> {
                                for (folder in folders) {
                                    folder.unpackSizes = LongArray(folder.totalOutStreams) { r.readUint64() }
                                }
                            }
                            K_CRC -> {
                                val digests = readDigests(r, folders.size)
                                for (i in folders.indices) {
                                    folders[i].hasCrc = digests[i] != null
                                }
                            }
                            else -> throw IOException("Unsupported kUnpackInfo field: 0x${uid.toString(16)}")
                        }
                    }
                }
                K_SUB_STREAMS_INFO -> {
                    numUnpackStreams = IntArray(folders.size) { 1 }
                    var explicitSizes = false
                    while (true) {
                        when (val sid = r.readByte()) {
                            K_END -> break
                            K_NUM_UNPACK_STREAM -> {
                                for (i in folders.indices) numUnpackStreams[i] = r.readUint64().toInt()
                            }
                            K_SIZE -> {
                                explicitSizes = true
                                val all = ArrayList<Long>()
                                for (i in folders.indices) {
                                    val count = numUnpackStreams[i]
                                    if (count == 0) continue
                                    var sum = 0L
                                    for (j in 0 until count - 1) {
                                        val sz = r.readUint64()
                                        all.add(sz)
                                        sum += sz
                                    }
                                    all.add(folders[i].finalUnpackSize() - sum)
                                }
                                subStreamSizes = all.toLongArray()
                            }
                            K_CRC -> {
                                var numDigests = 0
                                for (i in folders.indices) {
                                    if (numUnpackStreams[i] != 1 || !folders[i].hasCrc) {
                                        numDigests += numUnpackStreams[i]
                                    }
                                }
                                skipDigests(r, numDigests)
                            }
                            else -> throw IOException("Unsupported kSubStreamsInfo field: 0x${sid.toString(16)}")
                        }
                    }
                    if (!explicitSizes) {
                        val all = ArrayList<Long>()
                        for (i in folders.indices) {
                            if (numUnpackStreams[i] == 1) all.add(folders[i].finalUnpackSize())
                        }
                        subStreamSizes = all.toLongArray()
                    }
                }
                else -> throw IOException("Unsupported StreamsInfo section: 0x${id.toString(16)}")
            }
        }

        if (numUnpackStreams.isEmpty() && folders.isNotEmpty()) {
            numUnpackStreams = IntArray(folders.size) { 1 }
            subStreamSizes = LongArray(folders.size) { folders[it].finalUnpackSize() }
        }

        val packOffsets = LongArray(packSizes.size)
        var off = 32L + packPos
        for (i in packSizes.indices) {
            packOffsets[i] = off
            off += packSizes[i]
        }

        return StreamsInfo(packOffsets, packSizes, folders, numUnpackStreams, subStreamSizes)
    }

    private fun parseFolder(r: ByteReader): Folder {
        val numCoders = r.readUint64().toInt()
        val coders = ArrayList<Coder>(numCoders)
        var totalIn = 0
        var totalOut = 0
        for (i in 0 until numCoders) {
            val flags = r.readByte()
            val idSize = flags and 0x0F
            val isComplex = (flags and 0x10) != 0
            val hasAttrs = (flags and 0x20) != 0
            val id = r.readBytes(idSize)
            val numIn = if (isComplex) r.readUint64().toInt() else 1
            val numOut = if (isComplex) r.readUint64().toInt() else 1
            val props = if (hasAttrs) r.readBytes(r.readUint64().toInt()) else ByteArray(0)
            coders.add(Coder(id, numIn, numOut, props, totalIn, totalOut))
            totalIn += numIn
            totalOut += numOut
        }
        val numBindPairs = totalOut - 1
        val bindPairs = List(numBindPairs) {
            BindPair(inIndex = r.readUint64().toInt(), outIndex = r.readUint64().toInt())
        }
        val numPackedStreams = totalIn - numBindPairs
        val packedIndices = if (numPackedStreams == 1) {
            val boundIn = bindPairs.mapTo(HashSet()) { it.inIndex }
            val free = (0 until totalIn).first { it !in boundIn }
            intArrayOf(free)
        } else {
            IntArray(numPackedStreams) { r.readUint64().toInt() }
        }
        return Folder(coders, bindPairs, packedIndices, totalIn, totalOut)
    }

    private fun parseFilesInfo(r: ByteReader): List<FileEntry> {
        val numFiles = r.readUint64().toInt()
        val isEmptyStream = BooleanArray(numFiles)
        var emptyFiles: BooleanArray? = null
        var names = Array(numFiles) { "" }

        while (true) {
            val propId = r.readByte()
            if (propId == K_END) break
            val propSize = r.readUint64().toInt()
            val propBytes = r.readBytes(propSize)
            val pr = ByteReader(propBytes)
            when (propId) {
                K_EMPTY_STREAM -> {
                    val bits = pr.readBitSet(numFiles)
                    for (i in 0 until numFiles) isEmptyStream[i] = bits[i]
                }
                K_EMPTY_FILE -> {
                    val emptyCount = isEmptyStream.count { it }
                    emptyFiles = pr.readBitSet(emptyCount)
                }
                K_NAME -> {
                    val external = pr.readByte()
                    if (external != 0) throw IOException("External 7z file names not supported")
                    names = Array(numFiles) { pr.readUtf16NullTerminated().replace('\\', '/').trimStart('/') }
                }
                else -> {
                    // Skip timestamps, attributes, anti-items, dummy padding, etc.
                }
            }
        }

        var emptyIdx = 0
        return List(numFiles) { i ->
            val empty = isEmptyStream[i]
            val isDir = if (empty) {
                val isEmptyFile = emptyFiles?.getOrNull(emptyIdx) == true
                emptyIdx++
                !isEmptyFile
            } else {
                false
            }
            FileEntry(name = names[i], isEmptyStream = empty, isDirectory = isDir)
        }
    }

    private fun openFolderStream(
        channel: FileChannel,
        streams: StreamsInfo,
        folder: Folder,
        packBase: Int,
    ): InputStream {
        val boundOut = folder.bindPairs.mapTo(HashSet()) { it.outIndex }
        val finalOutIndex = (0 until folder.totalOutStreams).first { it !in boundOut }
        return buildOutputStream(channel, streams, folder, packBase, finalOutIndex)
    }

    private fun buildInputStream(
        channel: FileChannel,
        streams: StreamsInfo,
        folder: Folder,
        packBase: Int,
        inIndex: Int,
    ): InputStream {
        val bind = folder.bindPairs.firstOrNull { it.inIndex == inIndex }
        if (bind != null) {
            return buildOutputStream(channel, streams, folder, packBase, bind.outIndex)
        }
        val packedPos = folder.packedStreamIndices.indexOf(inIndex)
        if (packedPos < 0) throw IOException("Unbound 7z input stream $inIndex")
        val globalPackIdx = packBase + packedPos
        return BufferedInputStream(
            ChannelSliceInputStream(channel, streams.packOffsets[globalPackIdx], streams.packSizes[globalPackIdx]),
            32 * 1024,
        )
    }

    private fun buildOutputStream(
        channel: FileChannel,
        streams: StreamsInfo,
        folder: Folder,
        packBase: Int,
        outIndex: Int,
    ): InputStream {
        val coder = folder.coders.first { outIndex in it.outStart until (it.outStart + it.numOutStreams) }
        val unpackSize = folder.unpackSizes[outIndex]
        if (coder.id.contentEquals(CODER_BCJ2)) {
            if (coder.numInStreams != 4 || coder.numOutStreams != 1) {
                throw IOException("Unexpected BCJ2 stream arity: ${coder.numInStreams}->${coder.numOutStreams}")
            }
            val mainIn = buildInputStream(channel, streams, folder, packBase, coder.inStart)
            val callIn = buildInputStream(channel, streams, folder, packBase, coder.inStart + 1)
            val jumpIn = buildInputStream(channel, streams, folder, packBase, coder.inStart + 2)
            val rangeIn = buildInputStream(channel, streams, folder, packBase, coder.inStart + 3)
            return Bcj2InputStream(mainIn, callIn, jumpIn, rangeIn, unpackSize)
        }
        if (coder.numInStreams != 1 || coder.numOutStreams != 1) {
            throw IOException("Unsupported multi-stream 7z coder: ${coder.id.toHex()}")
        }
        val upstream = buildInputStream(channel, streams, folder, packBase, coder.inStart)
        return when {
            coder.id.contentEquals(CODER_COPY) -> upstream
            coder.id.contentEquals(CODER_LZMA2) -> {
                if (coder.props.size != 1) throw IOException("Invalid LZMA2 props length: ${coder.props.size}")
                val p = coder.props[0].toInt() and 0xFF
                if (p > 40) throw IOException("Invalid LZMA2 dict byte: $p")
                val dictSize = if (p == 40) {
                    LZMA2InputStream.DICT_SIZE_MAX
                } else {
                    (2 or (p and 1)) shl (p / 2 + 11)
                }
                LZMA2InputStream(upstream, dictSize)
            }
            coder.id.contentEquals(CODER_LZMA) -> {
                if (coder.props.size != 5) throw IOException("Invalid LZMA props length: ${coder.props.size}")
                val propByte = coder.props[0]
                val dictSize = ByteBuffer.wrap(coder.props, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
                LZMAInputStream(upstream, unpackSize, propByte, dictSize)
            }
            coder.id.contentEquals(CODER_DELTA) -> {
                val distance = if (coder.props.isEmpty()) 1 else (coder.props[0].toInt() and 0xFF) + 1
                DeltaOptions(distance).getInputStream(upstream)
            }
            coder.id.contentEquals(CODER_BCJ_X86) -> X86Options().getInputStream(upstream)
            else -> throw IOException("Unsupported 7z coder ID: ${coder.id.toHex()}")
        }
    }

    private fun readDigests(r: ByteReader, count: Int): Array<Int?> {
        val allDefined = r.readByte() != 0
        val defined = if (allDefined) BooleanArray(count) { true } else r.readBitSet(count)
        return Array(count) { i -> if (defined[i]) r.readInt32LE() else null }
    }

    private fun skipDigests(r: ByteReader, count: Int) {
        readDigests(r, count)
    }

    private fun readChannelFully(channel: FileChannel, position: Long, dest: ByteArray) {
        val buf = ByteBuffer.wrap(dest)
        var pos = position
        while (buf.hasRemaining()) {
            val n = channel.read(buf, pos)
            if (n < 0) throw EOFException("Unexpected EOF reading 7z archive at $pos")
            pos += n
        }
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        var remaining = bytes
        val scratch = ByteArray(16 * 1024)
        while (remaining > 0L) {
            val n = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
            if (n < 0) throw EOFException("Unexpected EOF skipping $remaining bytes in 7z folder")
            remaining -= n
        }
    }

    private data class Header(val streamsInfo: StreamsInfo?, val files: List<FileEntry>)

    private data class FileEntry(val name: String, val isEmptyStream: Boolean, val isDirectory: Boolean)

    private data class StreamsInfo(
        val packOffsets: LongArray,
        val packSizes: LongArray,
        val folders: List<Folder>,
        val numUnpackStreams: IntArray,
        val subStreamSizes: LongArray,
    )

    private data class Coder(
        val id: ByteArray,
        val numInStreams: Int,
        val numOutStreams: Int,
        val props: ByteArray,
        val inStart: Int,
        val outStart: Int,
    )

    private data class BindPair(val inIndex: Int, val outIndex: Int)

    private class Folder(
        val coders: List<Coder>,
        val bindPairs: List<BindPair>,
        val packedStreamIndices: IntArray,
        val totalInStreams: Int,
        val totalOutStreams: Int,
    ) {
        var unpackSizes: LongArray = LongArray(0)
        var hasCrc: Boolean = false

        fun finalUnpackSize(): Long {
            val boundOut = bindPairs.mapTo(HashSet()) { it.outIndex }
            val idx = (0 until totalOutStreams).first { it !in boundOut }
            return unpackSizes[idx]
        }
    }

    /** Stateless positional slice over a shared [FileChannel] so multiple BCJ2 sub-streams never race. */
    private class ChannelSliceInputStream(private val channel: FileChannel, startOffset: Long, length: Long) :
        InputStream() {
        private var pos = startOffset
        private val end = startOffset + length
        private val one = ByteArray(1)

        override fun read(): Int = if (read(one, 0, 1) == 1) one[0].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val rem = end - pos
            if (rem <= 0L) return -1
            val toRead = minOf(len.toLong(), rem).toInt()
            val n = channel.read(ByteBuffer.wrap(b, off, toRead), pos)
            if (n > 0) pos += n
            return n
        }
    }

    private class ExactLengthInputStream(private val delegate: InputStream, length: Long) : InputStream() {
        private var remaining = length
        private val one = ByteArray(1)

        override fun read(): Int = if (read(one, 0, 1) == 1) one[0].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = delegate.read(b, off, toRead)
            if (n < 0) throw EOFException("Truncated 7z entry ($remaining bytes missing)")
            remaining -= n
            return n
        }

        fun drainRemaining() {
            if (remaining > 0L) skipFully(delegate, remaining)
            remaining = 0L
        }
    }

    /**
     * 7-Zip BCJ2 4-stream x86 branch filter decoder (faithful to LZMA SDK `Bcj2.c`).
     * Merges `mainIn` (code/data), `callIn` (0xE8 absolute targets), `jumpIn` (0xE9 / 0F 8x targets),
     * and `rangeIn` (adaptive binary range coder bits).
     */
    private class Bcj2InputStream(
        private val mainIn: InputStream,
        private val callIn: InputStream,
        private val jumpIn: InputStream,
        private val rangeIn: InputStream,
        private val expectedSize: Long,
    ) : InputStream() {
        private val probs = IntArray(256 + 2) { 1024 }
        private var range: Long = 0xFFFFFFFFL
        private var code: Long = 0L
        private var prevByte: Int = 0
        private var ip: Int = 0
        private var produced: Long = 0L

        private val pending = ByteArray(4)
        private var pendingPos = 0
        private var pendingLen = 0
        private var initialized = false
        private val one = ByteArray(1)

        private fun ensureInit() {
            if (initialized) return
            initialized = true
            // First byte is a dummy 0 byte; next 4 bytes initialize the 32-bit big-endian range code.
            val first = rangeIn.read()
            if (first < 0) throw EOFException("Empty BCJ2 range stream")
            var c = 0L
            for (i in 0 until 4) {
                val b = rangeIn.read()
                if (b < 0) throw EOFException("Truncated BCJ2 range header")
                c = (c shl 8) or (b.toLong() and 0xFFL)
            }
            code = c and 0xFFFFFFFFL
        }

        private fun decodeBit(probIndex: Int): Int {
            val prob = probs[probIndex]
            val bound = (range ushr 11) * prob
            val bit: Int
            if (code < bound) {
                range = bound
                probs[probIndex] = prob + ((2048 - prob) ushr 5)
                bit = 0
            } else {
                range = (range - bound) and 0xFFFFFFFFL
                code = (code - bound) and 0xFFFFFFFFL
                probs[probIndex] = prob - (prob ushr 5)
                bit = 1
            }
            if ((range and 0xFF000000L) == 0L) {
                val next = rangeIn.read()
                if (next < 0) throw EOFException("Unexpected EOF in BCJ2 range stream")
                range = (range shl 8) and 0xFFFFFFFFL
                code = ((code shl 8) or (next.toLong() and 0xFFL)) and 0xFFFFFFFFL
            }
            return bit
        }

        private fun readBigEndianInt(stream: InputStream): Int {
            val b0 = stream.read()
            val b1 = stream.read()
            val b2 = stream.read()
            val b3 = stream.read()
            if ((b0 or b1 or b2 or b3) < 0) throw EOFException("Unexpected EOF in BCJ2 target stream")
            return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }

        override fun read(): Int = if (read(one, 0, 1) == 1) one[0].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (produced >= expectedSize) return -1
            if (len == 0) return 0
            ensureInit()

            var written = 0
            while (written < len && produced < expectedSize) {
                if (pendingPos < pendingLen) {
                    val v = pending[pendingPos++]
                    b[off + written++] = v
                    prevByte = v.toInt() and 0xFF
                    ip++
                    produced++
                    continue
                }

                val next = mainIn.read()
                if (next < 0) break
                b[off + written++] = next.toByte()
                ip++
                produced++

                val isCall = next == 0xE8
                val isJmp = next == 0xE9
                val isJcc = prevByte == 0x0F && (next and 0xF0) == 0x80
                if (isCall || isJmp || isJcc) {
                    val probIdx = when {
                        isCall -> prevByte
                        isJmp -> 256
                        else -> 257
                    }
                    prevByte = next
                    if (decodeBit(probIdx) == 1) {
                        val dest = readBigEndianInt(if (isCall) callIn else jumpIn)
                        val rel = dest - (ip + 4)
                        pending[0] = (rel and 0xFF).toByte()
                        pending[1] = ((rel ushr 8) and 0xFF).toByte()
                        pending[2] = ((rel ushr 16) and 0xFF).toByte()
                        pending[3] = ((rel ushr 24) and 0xFF).toByte()
                        pendingPos = 0
                        pendingLen = 4
                    }
                } else {
                    prevByte = next
                }
            }
            return if (written == 0) -1 else written
        }

        override fun close() {
            var firstError: Throwable? = null
            for (s in arrayOf(mainIn, callIn, jumpIn, rangeIn)) {
                try {
                    s.close()
                } catch (t: Throwable) {
                    if (firstError == null) firstError = t
                }
            }
            if (firstError is IOException) throw firstError
        }
    }

    private class ByteReader(private val data: ByteArray) {
        private var pos = 0

        fun readByte(): Int {
            if (pos >= data.size) throw EOFException("Unexpected EOF in 7z header")
            return data[pos++].toInt() and 0xFF
        }

        fun readBytes(count: Int): ByteArray {
            if (count < 0 || pos + count > data.size) throw EOFException("Unexpected EOF reading $count bytes")
            return data.copyOfRange(pos, pos + count).also { pos += count }
        }

        fun readInt32LE(): Int {
            val b = readBytes(4)
            return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int
        }

        fun readUint64(): Long {
            val first = readByte()
            var mask = 0x80
            var value = 0L
            for (i in 0 until 8) {
                if ((first and mask) == 0) {
                    val high = (first and (mask - 1)).toLong()
                    return value or (high shl (8 * i))
                }
                value = value or (readByte().toLong() shl (8 * i))
                mask = mask ushr 1
            }
            return value
        }

        fun readBitSet(count: Int): BooleanArray {
            val result = BooleanArray(count)
            var current = 0
            var mask = 0
            for (i in 0 until count) {
                if (mask == 0) {
                    current = readByte()
                    mask = 0x80
                }
                result[i] = (current and mask) != 0
                mask = mask ushr 1
            }
            return result
        }

        fun readUtf16NullTerminated(): String {
            val sb = StringBuilder()
            while (true) {
                val lo = readByte()
                val hi = readByte()
                val ch = lo or (hi shl 8)
                if (ch == 0) break
                sb.append(ch.toChar())
            }
            return sb.toString()
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
