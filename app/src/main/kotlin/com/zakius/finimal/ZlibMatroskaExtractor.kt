@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.zakius.finimal

import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.text.SubtitleParser
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.extractor.AssMatroskaExtractor
import java.io.EOFException
import java.util.zip.DataFormatException
import java.util.zip.Inflater

// Matroska element IDs.
private const val TRACK_ENTRY = 0xAE
private const val TRACK_NUMBER = 0xD7
private const val CONTENT_COMPRESSION = 0x5034
private const val CONTENT_COMPRESSION_ALGORITHM = 0x4254
private const val SIMPLE_BLOCK = 0xA3
private const val BLOCK = 0xA1

/**
 * Reads Matroska tracks that are zlib-compressed, as mkvmerge leaves subtitle tracks in some releases. Media3 rejects
 * zlib when a file names it, and when the file leaves the algorithm at its default, which is zlib, Media3 reads the
 * compressed bytes as plain text, so libass gets nothing it can show. Each block of such a track is inflated here,
 * before Media3 reads it.
 */
open class ZlibMatroskaExtractor(parsers: SubtitleParser.Factory, ass: AssHandler) : AssMatroskaExtractor(parsers, ass, 0) {
    // Bit n is set when track n is zlib-compressed. Every block is looked up, and a set of Long would box its number.
    private var zlibMask = 0L
    // The zlib tracks whose numbers don't fit the mask.
    private val highZlibTracks = HashSet<Long>()
    private var entryNumber = 0L
    private var entryZlib = false

    // True while Media3 reads a block itself. If that fails partway, it calls again from where the read stopped, where
    // there is no track number to look at.
    private var passingThrough = false

    // Reused from block to block.
    private val head = ByteArray(8)
    private var blockBuf = ByteArray(0)
    private var inflatedBuf = ByteArray(4096)
    private val inflatedInput = BytesInput()
    // Created at the first zlib block: Media3 never releases an extractor that it only sniffed the file with.
    private var inflater: Inflater? = null

    /** Frees the inflater's native memory. Call it along with [release], which Media3 made final. */
    fun releaseInflater() {
        inflater?.end()
        inflater = null
    }

    override fun startMasterElement(id: Int, contentPosition: Long, contentSize: Long) {
        if (id == TRACK_ENTRY) entryZlib = false
        if (id == CONTENT_COMPRESSION) entryZlib = true
        super.startMasterElement(id, contentPosition, contentSize)
    }

    override fun integerElement(id: Int, value: Long) {
        if (id == TRACK_NUMBER) entryNumber = value
        if (id == CONTENT_COMPRESSION_ALGORITHM) {
            entryZlib = value == 0L
            if (entryZlib) return
        }
        super.integerElement(id, value)
    }

    override fun endMasterElement(id: Int) {
        if (id == TRACK_ENTRY && entryZlib) {
            if (entryNumber in 0..63) zlibMask = zlibMask or (1L shl entryNumber.toInt())
            else highZlibTracks.add(entryNumber)
        }
        super.endMasterElement(id)
    }

    override fun seek(position: Long, timeUs: Long) {
        passingThrough = false
        super.seek(position, timeUs)
    }

    override fun binaryElement(id: Int, contentSize: Int, input: ExtractorInput) {
        if ((id != SIMPLE_BLOCK && id != BLOCK) || (zlibMask == 0L && highZlibTracks.isEmpty())) {
            super.binaryElement(id, contentSize, input)
            return
        }
        if (passingThrough) {
            passThrough(id, contentSize, input)
            return
        }
        // Peeked, not read: if a peek fails partway, Media3 calls again from the block's start.
        input.peekFully(head, 0, minOf(contentSize, head.size))
        input.resetPeekPosition()
        // The block starts with its track number, an EBML variable-length integer of 1 to 8 bytes.
        val first = head[0].toInt() and 0xFF
        val numberLength = Integer.numberOfLeadingZeros(first) - 23
        if (first == 0 || numberLength + 3 > contentSize) {
            passThrough(id, contentSize, input)
            return
        }
        var number = (first and (0xFF shr numberLength)).toLong()
        for (i in 1 until numberLength) number = (number shl 8) or (head[i].toLong() and 0xFF)
        val zlib = if (number < 64) zlibMask and (1L shl number.toInt()) != 0L else number in highZlibTracks
        if (!zlib) {
            passThrough(id, contentSize, input)
            return
        }
        if (blockBuf.size < contentSize) blockBuf = ByteArray(contentSize)
        input.peekFully(blockBuf, 0, contentSize)
        input.resetPeekPosition()
        // After the track number: a 2-byte timecode and a flags byte, whose lacing bits mean several frames.
        val headerLength = numberLength + 3
        val laced = blockBuf[headerLength - 1].toInt() and 0x06 != 0
        if (laced) {
            passThrough(id, contentSize, input)
            return
        }
        val inflatedLength = inflateBlock(headerLength, contentSize)
        inflatedInput.reset(inflatedBuf, inflatedLength, input.position)
        input.skipFully(contentSize)
        super.binaryElement(id, inflatedLength, inflatedInput)
    }

    private fun passThrough(id: Int, contentSize: Int, input: ExtractorInput) {
        passingThrough = true
        super.binaryElement(id, contentSize, input)
        passingThrough = false
    }

    /** Fills [inflatedBuf] with the header and the inflated frame of the block in [blockBuf], and returns their length. */
    private fun inflateBlock(headerLength: Int, blockLength: Int): Int {
        val inflater = inflater ?: Inflater().also { inflater = it }
        inflater.reset()
        inflater.setInput(blockBuf, headerLength, blockLength - headerLength)
        blockBuf.copyInto(inflatedBuf, 0, 0, headerLength)
        var length = headerLength
        try {
            while (!inflater.finished()) {
                if (length == inflatedBuf.size) inflatedBuf = inflatedBuf.copyOf(length * 2)
                val count = inflater.inflate(inflatedBuf, length, inflatedBuf.size - length)
                if (count == 0 && !inflater.finished()) {
                    throw ParserException.createForMalformedContainer("Truncated zlib block", null)
                }
                length += count
            }
        } catch (e: DataFormatException) {
            throw ParserException.createForMalformedContainer("Invalid zlib block", e)
        }
        return length
    }
}

/**
 * Reads the first bytes of an array, as if they were at some position of a file. Media3's DefaultExtractorInput would
 * allocate a 64 KB peek buffer for each block. As there, reading or skipping moves the peek position to the read position.
 */
private class BytesInput : ExtractorInput {
    private var bytes = ByteArray(0)
    private var length = 0
    private var startPosition = 0L
    private var offset = 0
    private var peekOffset = 0

    fun reset(bytes: ByteArray, length: Int, startPosition: Long) {
        this.bytes = bytes
        this.length = length
        this.startPosition = startPosition
        offset = 0
        peekOffset = 0
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val from = this.offset
        val count = skip(length)
        if (count > 0) bytes.copyInto(buffer, offset, from, from + count)
        return count
    }

    override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
        val from = this.offset
        if (!skipFully(length, allowEndOfInput)) return false
        bytes.copyInto(target, offset, from, from + length)
        return true
    }

    override fun readFully(target: ByteArray, offset: Int, length: Int) {
        readFully(target, offset, length, false)
    }

    override fun skip(length: Int): Int {
        val count = available(offset, length)
        if (count > 0) offset += count
        peekOffset = offset
        return count
    }

    override fun skipFully(length: Int, allowEndOfInput: Boolean): Boolean {
        if (!hasFully(offset, length, allowEndOfInput)) return false
        offset += length
        peekOffset = offset
        return true
    }

    override fun skipFully(length: Int) {
        skipFully(length, false)
    }

    override fun peek(target: ByteArray, offset: Int, length: Int): Int {
        val count = available(peekOffset, length)
        if (count > 0) {
            bytes.copyInto(target, offset, peekOffset, peekOffset + count)
            peekOffset += count
        }
        return count
    }

    override fun peekFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
        val from = peekOffset
        if (!advancePeekPosition(length, allowEndOfInput)) return false
        bytes.copyInto(target, offset, from, from + length)
        return true
    }

    override fun peekFully(target: ByteArray, offset: Int, length: Int) {
        peekFully(target, offset, length, false)
    }

    override fun advancePeekPosition(length: Int, allowEndOfInput: Boolean): Boolean {
        if (!hasFully(peekOffset, length, allowEndOfInput)) return false
        peekOffset += length
        return true
    }

    override fun advancePeekPosition(length: Int) {
        advancePeekPosition(length, false)
    }

    override fun resetPeekPosition() {
        peekOffset = offset
    }

    override fun getPeekPosition() = startPosition + peekOffset

    override fun getPosition() = startPosition + offset

    override fun getLength() = length.toLong()

    override fun <E : Throwable> setRetryPosition(position: Long, e: E) {
        startPosition = position - offset
        throw e
    }

    private fun available(from: Int, wanted: Int): Int {
        if (wanted == 0) return 0
        if (from == length) return C.RESULT_END_OF_INPUT
        return minOf(wanted, length - from)
    }

    private fun hasFully(from: Int, wanted: Int, allowEndOfInput: Boolean): Boolean {
        if (wanted <= length - from) return true
        if (allowEndOfInput && from == length) return false
        throw EOFException()
    }
}
