@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.zakius.finimal

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.text.SubtitleParser
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.extractor.AssMatroskaExtractor
import java.util.zip.InflaterInputStream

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
    private val zlibTracks = HashSet<Long>()
    private var entryNumber = 0L
    private var entryZlib = false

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
        if (id == TRACK_ENTRY && entryZlib) zlibTracks.add(entryNumber)
        super.endMasterElement(id)
    }

    override fun binaryElement(id: Int, contentSize: Int, input: ExtractorInput) {
        if ((id != SIMPLE_BLOCK && id != BLOCK) || zlibTracks.isEmpty()) {
            super.binaryElement(id, contentSize, input)
            return
        }
        // Peeked, not read: if a read fails partway, Media3 calls again from the block's start.
        val head = ByteArray(minOf(contentSize, 8))
        input.peekFully(head, 0, head.size)
        input.resetPeekPosition()
        // The block starts with its track number, an EBML variable-length integer of 1 to 8 bytes.
        val first = head[0].toInt() and 0xFF
        val numberLength = Integer.numberOfLeadingZeros(first) - 23
        if (first == 0 || numberLength + 3 > contentSize) {
            super.binaryElement(id, contentSize, input)
            return
        }
        var number = (first and (0xFF shr numberLength)).toLong()
        for (i in 1 until numberLength) number = (number shl 8) or (head[i].toLong() and 0xFF)
        if (number !in zlibTracks) {
            super.binaryElement(id, contentSize, input)
            return
        }
        val block = ByteArray(contentSize)
        input.peekFully(block, 0, contentSize)
        input.resetPeekPosition()
        // After the track number: a 2-byte timecode and a flags byte, whose lacing bits mean several frames.
        val headerLength = numberLength + 3
        val laced = block[headerLength - 1].toInt() and 0x06 != 0
        if (laced) {
            super.binaryElement(id, contentSize, input)
            return
        }
        val frame = InflaterInputStream(block.inputStream(headerLength, contentSize - headerLength)).readBytes()
        val inflated = block.copyOf(headerLength) + frame
        val start = input.position
        input.skipFully(contentSize)
        super.binaryElement(id, inflated.size, DefaultExtractorInput(BytesReader(inflated), start, inflated.size.toLong()))
    }
}

private class BytesReader(private val bytes: ByteArray) : DataReader {
    private var position = 0

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (position == bytes.size) return C.RESULT_END_OF_INPUT
        val count = minOf(length, bytes.size - position)
        bytes.copyInto(buffer, offset, position, position + count)
        position += count
        return count
    }
}
