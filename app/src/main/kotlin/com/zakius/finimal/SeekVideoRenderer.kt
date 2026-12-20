@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.zakius.finimal

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.container.NalUnitUtil
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import java.nio.ByteBuffer

/**
 * An exact seek decodes every frame from the keyframe before the target and drops them. In H.264 about half of those
 * are frames no other frame refers to, so they can be dropped before decoding. Media3 does that for samples flagged
 * [C.BUFFER_FLAG_NOT_DEPENDED_ON], but its Matroska extractor never sets the flag; this renderer sets it.
 */
class SeekVideoRenderer(builder: Builder) : MediaCodecVideoRenderer(builder) {
    override fun shouldDiscardDecoderInputBuffer(buffer: DecoderInputBuffer): Boolean {
        val data = buffer.data
        if (data != null && buffer.timeUs < lastResetPositionUs && codecInfo?.mimeType == MimeTypes.VIDEO_H264 &&
            !isDependedOn(data, data.position())
        ) {
            buffer.addFlag(C.BUFFER_FLAG_NOT_DEPENDED_ON)
        }
        return super.shouldDiscardDecoderInputBuffer(buffer)
    }
}

/**
 * Whether another frame may refer to the Annex B sample `data[0, end)`; true when it holds no NAL unit. The first slice
 * settles it, since all slices of a picture are referred to or none is (H.264 7.4.1), so the payload is never scanned.
 */
private fun isDependedOn(data: ByteBuffer, end: Int): Boolean {
    var found = false
    var i = 0
    // Emulation prevention keeps 00 00 01 out of NAL unit payloads, so each one starts a unit.
    while (i + 3 < end) {
        if (data.get(i) == 0.toByte() && data.get(i + 1) == 0.toByte() && data.get(i + 2) == 1.toByte()) {
            val header = data.get(i + 3)
            if (NalUnitUtil.isH264NalUnitDependedOn(header)) return true
            val type = header.toInt() and 0x1F
            if (type in 1..5) return false // a slice
            found = true
            i += 3
        } else {
            i++
        }
    }
    return !found
}
