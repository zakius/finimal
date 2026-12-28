@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.zakius.finimal

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.media3.common.Format
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import finimal.core.VideoInfo
import java.util.Locale
import kotlinx.coroutines.delay

/** The decoders in use. Media3 only announces them when they start, so this has to listen from before playback. */
class DecoderNames : AnalyticsListener {
    var video: String? = null
        private set
    var audio: String? = null
        private set

    override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
        video = decoderName
    }

    override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
        video = null
    }

    override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
        audio = decoderName
    }

    override fun onAudioDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
        audio = null
    }
}

/** What the server knows about the file being played. Matroska files leave these out of Media3's own format. */
class SourceInfo(val video: VideoInfo?, val bitrate: Int?)

/** The counterpart of mpv's stats page on the desktop. [source] is null when the file played isn't the original. */
@Composable
fun PlaybackInfo(player: ExoPlayer, decoders: DecoderNames, transcoding: Boolean, source: SourceInfo?, modifier: Modifier) {
    var text by remember { mutableStateOf("") }
    LaunchedEffect(player, transcoding, source) {
        while (true) {
            text = describe(player, decoders, transcoding, source)
            delay(500)
        }
    }
    Text(text, color = Color.White, style = MaterialTheme.typography.labelSmall,
        modifier = modifier.background(Color(0x99000000), MaterialTheme.shapes.small).padding(8.dp))
}

private fun describe(player: ExoPlayer, decoders: DecoderNames, transcoding: Boolean, source: SourceInfo?): String {
    val lines = mutableListOf<String>()
    lines += when {
        transcoding -> "Playing: transcoded by the server"
        source == null -> "Playing: transcoded download"
        else -> "Playing: original file"
    }

    val video = player.videoFormat
    if (video != null) {
        val fps = if (video.frameRate > 0) video.frameRate else source?.video?.fps
        val rate = if (fps != null) String.format(Locale.ROOT, ", %.2f fps", fps) else ""
        lines += "Video: ${codecLabel(video)}, ${video.width}×${video.height}$rate"
    }
    val decoder = decoders.video
    lines += when {
        decoder == null -> "Video decoder: none"
        HardwareDecoders.isHardware(decoder) -> "Video decoder: $decoder (hardware)"
        else -> "Video decoder: $decoder (software)"
    }
    val frames = player.videoDecoderCounters
    if (frames != null) {
        frames.ensureUpdated()
        lines += "Dropped frames: ${frames.droppedBufferCount} of ${frames.droppedBufferCount + frames.renderedOutputBufferCount}"
    }

    val audio = player.audioFormat
    if (audio != null) lines += "Audio: ${codecLabel(audio)}, ${audio.channelCount} ch, ${audio.sampleRate} Hz"
    if (decoders.audio != null) lines += "Audio decoder: ${decoders.audio}"

    val bitrate = source?.bitrate ?: video?.bitrate ?: Format.NO_VALUE
    if (bitrate > 0) lines += String.format(Locale.ROOT, "Bitrate: %.1f Mbps", bitrate / 1_000_000f)
    lines += "Buffered: ${player.totalBufferedDuration / 1000} s"
    return lines.joinToString("\n")
}

private fun codecLabel(format: Format): String =
    when (val name = format.sampleMimeType.orEmpty().substringAfter('/').removePrefix("x-vnd.on2.").removePrefix("vnd.")) {
        "avc" -> "H.264"
        "av01" -> "AV1"
        "mp4a-latm" -> "AAC"
        else -> name.uppercase()
    }
