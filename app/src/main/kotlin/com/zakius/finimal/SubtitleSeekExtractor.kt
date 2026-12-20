@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.zakius.finimal

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.mkv.EbmlProcessor
import androidx.media3.extractor.text.SubtitleParser
import io.github.peerless2012.ass.media.AssHandler

// Matroska element IDs.
private const val SEGMENT = 0x18538067
private const val TIMECODE_SCALE = 0x2AD7B1
private const val TRACK_ENTRY = 0xAE
private const val TRACK_NUMBER = 0xD7
private const val TRACK_TYPE = 0x83
private const val CUES = 0x1C53BB6B
private const val CUE_TIME = 0xB3
private const val CUE_TRACK_POSITIONS = 0xB7
private const val CUE_TRACK = 0xF7
private const val CUE_CLUSTER_POSITION = 0xF1
private const val CUE_DURATION = 0xB2

private const val TRACK_TYPE_SUBTITLE = 0x11L

// A line that started longer ago than this before the seek target stays hidden. Rereading from its cluster would
// download that much video again on every seek. In the library, 5 of 160,000 lines last longer.
private const val MAX_LOOKBACK_US = 30_000_000L

/**
 * Shows the subtitle lines that are on screen at a seek target. Media3 resumes reading at the video keyframe before the
 * target, so a line that started before that keyframe was never read, and nothing showed until the next line.
 * mkvmerge indexes every subtitle block with its start, duration and cluster. On a seek, this extractor first goes back
 * to the cluster of the earliest line of a [shown] track still on screen at the target. Video and audio before the
 * target are decoded and dropped as on any seek.
 */
class SubtitleSeekExtractor(parsers: SubtitleParser.Factory, ass: AssHandler, shown: ShownSubtitles) : Extractor {
    private val mkv = SubtitleCueExtractor(parsers, ass, shown)
    private var rewindTo = -1L

    override fun sniff(input: ExtractorInput) = mkv.sniff(input)

    override fun init(output: ExtractorOutput) = mkv.init(output)

    override fun seek(position: Long, timeUs: Long) {
        mkv.seek(position, timeUs)
        val start = mkv.lineStart(timeUs)
        rewindTo = if (start in 0 until position) start else -1
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (rewindTo < 0) return mkv.read(input, seekPosition)
        seekPosition.position = rewindTo
        rewindTo = -1
        return Extractor.RESULT_SEEK
    }

    override fun release() {
        mkv.release()
        mkv.releaseInflater()
    }

    override fun getUnderlyingImplementation(): Extractor = mkv
}

/**
 * The Matroska track numbers of the text tracks the player shows, read by [SubtitleSeekExtractor] on the loading thread.
 * Null while the player doesn't know the tracks yet, as when it resumes an episode: then every subtitle track counts.
 */
class ShownSubtitles : Player.Listener {
    @Volatile var numbers: Set<Long>? = null
        private set

    override fun onTracksChanged(tracks: Tracks) {
        if (tracks.groups.isEmpty()) {
            numbers = null
            return
        }
        val shown = HashSet<Long>()
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSelected(i)) continue
                // Media3 sets a Matroska track's id to its track number, with an "n:" prefix when it merges sources.
                // A sideloaded file's id ("ext3") isn't a number, and it needs no rewind: it is read whole.
                val number = group.getTrackFormat(i).id?.substringAfterLast(':')?.toLongOrNull() ?: continue
                shown.add(number)
            }
        }
        numbers = shown
    }
}

/** Keeps the index entries for subtitle blocks, which Media3 reads past: it seeks by the video track's entries only. */
private class SubtitleCueExtractor(
    parsers: SubtitleParser.Factory,
    ass: AssHandler,
    private val shown: ShownSubtitles,
) : ZlibMatroskaExtractor(parsers, ass) {
    private class Line(val track: Long, val start: Long, val end: Long, val cluster: Long)

    private val lines = ArrayList<Line>()
    private val subtitleTracks = HashSet<Long>()
    private var segmentStart = 0L
    private var timecodeScale = 1_000_000L
    private var entryNumber = 0L
    private var entryType = 0L
    private var cueTime = 0L
    private var cueTrack = 0L
    private var cueCluster = -1L
    private var cueDuration = 0L

    /** File position of the cluster holding the earliest subtitle line on screen at [timeUs], or -1 if none is. */
    fun lineStart(timeUs: Long): Long {
        val time = timeUs * 1000 / timecodeScale
        val earliest = (timeUs - MAX_LOOKBACK_US) * 1000 / timecodeScale
        val shownNow = shown.numbers
        var cluster = -1L
        for (line in lines) {
            if (line.track !in subtitleTracks || (shownNow != null && line.track !in shownNow)) continue
            if (line.start > time || line.end <= time || line.start < earliest) continue
            if (cluster < 0 || line.cluster < cluster) cluster = line.cluster
        }
        return if (cluster < 0) -1 else segmentStart + cluster
    }

    // Media3 skips CueDuration as an unknown element unless it is given a type.
    override fun getElementType(id: Int): Int {
        if (id == CUE_DURATION) return EbmlProcessor.ELEMENT_TYPE_UNSIGNED_INT
        return super.getElementType(id)
    }

    override fun startMasterElement(id: Int, contentPosition: Long, contentSize: Long) {
        when (id) {
            SEGMENT -> segmentStart = contentPosition
            // Media3 reads the index again if it restarts before it has finished setting up.
            CUES -> lines.clear()
            TRACK_ENTRY -> entryType = 0
            CUE_TRACK_POSITIONS -> {
                cueCluster = -1
                cueDuration = 0
            }
        }
        super.startMasterElement(id, contentPosition, contentSize)
    }

    override fun integerElement(id: Int, value: Long) {
        when (id) {
            CUE_DURATION -> {
                cueDuration = value
                return
            }
            TIMECODE_SCALE -> timecodeScale = value
            TRACK_NUMBER -> entryNumber = value
            TRACK_TYPE -> entryType = value
            CUE_TIME -> cueTime = value
            CUE_TRACK -> cueTrack = value
            CUE_CLUSTER_POSITION -> cueCluster = value
        }
        super.integerElement(id, value)
    }

    override fun endMasterElement(id: Int) {
        if (id == TRACK_ENTRY && entryType == TRACK_TYPE_SUBTITLE) subtitleTracks.add(entryNumber)
        if (id == CUE_TRACK_POSITIONS && cueCluster >= 0 && cueDuration > 0) {
            lines.add(Line(cueTrack, cueTime, cueTime + cueDuration, cueCluster))
        }
        super.endMasterElement(id)
    }
}
