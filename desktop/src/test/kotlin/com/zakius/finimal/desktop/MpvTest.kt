package com.zakius.finimal.desktop

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.unit.IntSize
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MpvTest {
    private fun waitFor(timeoutMs: Long = 15_000, what: String, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!check()) {
            if (System.currentTimeMillis() > deadline) error("timed out waiting for $what")
            Thread.sleep(50)
        }
    }

    @Test fun playsAGeneratedClipToTheEnd() {
        val mpv = Mpv(mapOf("ao" to "null"))
        try {
            mpv.resize(320, 180)
            mpv.load("av://lavfi:testsrc=duration=2:size=320x240:rate=25", 0.0)
            waitFor(what = "a frame") { mpv.frame != null }
            val frame = assertNotNull(mpv.frame)
            assertEquals(320, frame.width)
            assertEquals(180, frame.height)
            waitFor(what = "the duration") { mpv.duration > 1.5 }
            mpv.seek(1.5)
            waitFor(what = "the end") { mpv.eof }
            assertTrue(mpv.position >= 1.5, "position ${mpv.position}")
            assertNull(mpv.error)
        } finally {
            mpv.close()
        }
    }

    @Test fun aSmallVideoIsNotEnlargedToTheCanvas() {
        val mpv = Mpv(mapOf("ao" to "null"))
        try {
            mpv.resize(1280, 960)
            mpv.load("av://lavfi:testsrc=duration=10:size=320x180:rate=25", 0.0)
            waitFor(what = "a frame at the video's size") { mpv.frame?.width == 320 }
            waitFor(what = "the start") { mpv.playbackStart != null }
            assertEquals(240, mpv.frame?.height)
        } finally {
            mpv.close()
        }
    }

    @Test fun renderSizeKeepsTheCanvasShapeWithoutEnlargingTheVideo() {
        fun size(canvasW: Int, canvasH: Int, videoW: Int, videoH: Int, subtitles: Boolean = false) =
            renderSize(canvasW, canvasH, videoW, videoH, subtitles)
        assertEquals(IntSize(1920, 1080), size(3840, 2160, 1920, 1080))
        assertEquals(IntSize(1920, 1080), size(3840, 2160, 1920, 800), "bars above and below")
        assertEquals(IntSize(1280, 720), size(3840, 2160, 960, 720), "bars at the sides")
        assertEquals(IntSize(1280, 696), size(3840, 2088, 1237, 696), "uneven canvas")
        assertEquals(IntSize(1920, 1080), size(1920, 1080, 3840, 2160), "a larger video shrinks to the canvas")
        assertEquals(IntSize(3840, 2160), size(3840, 2160, 0, 0), "unknown video size")
        assertEquals(IntSize(1920, 1080), size(3840, 2160, 854, 480, subtitles = true), "subtitles stay sharp")
        assertEquals(IntSize(1280, 720), size(1280, 720, 854, 480, subtitles = true), "never above the canvas")
    }

    @Test fun findsWhatTheSystemCannotDecode() {
        fun video(codec: String, decoder: String?, selected: Boolean = true, picture: Boolean = false) =
            Mpv.Track("1", "video", null, null, selected, null, 0, codec, decoder, picture)
        val sound = Mpv.Track("1", "audio", null, null, true, 2, 1, "aac", "aac", false)
        assertEquals(DecoderGap.SlowH264, decoderGap(listOf(video("h264", "libopenh264"), sound)))
        assertEquals(DecoderGap.NoPicture("HEVC"), decoderGap(listOf(video("hevc", null, selected = false), sound)))
        assertNull(decoderGap(listOf(video("h264", "h264"), sound)))
        assertNull(decoderGap(listOf(video("av1", null), sound)), "an mpv too old to name its decoder")
        assertNull(decoderGap(listOf(video("mjpeg", null, selected = false, picture = true), sound)), "cover art")
    }

    @Test fun statsPageShowsWhilePaused() {
        val mpv = Mpv(mapOf("ao" to "null", "pause" to "yes"))
        try {
            mpv.resize(640, 360)
            mpv.load("av://lavfi:color=black:duration=5:size=640x360:rate=25", 0.0)
            waitFor(what = "the start") { mpv.playbackStart != null && mpv.frame?.width == 640 }
            fun lit(): Boolean {
                val pixels = IntArray(640 * 360)
                mpv.frame!!.readPixels(pixels)
                return pixels.any { it and 0xff > 128 }
            }
            assertTrue(!lit(), "the clip is black")
            mpv.toggleStats()
            waitFor(what = "the stats page") { lit() }
            mpv.toggleStats()
            waitFor(what = "the stats page to go") { !lit() }
        } finally {
            mpv.close()
        }
    }

    @Test fun closingUnderLoadIsSafe() {
        repeat(15) { round ->
            val mpv = Mpv(mapOf("ao" to "null"))
            mpv.resize(160, 90)
            mpv.load("av://lavfi:testsrc=duration=5:size=320x240:rate=50", 0.0)
            val callers = (1..3).map {
                kotlin.concurrent.thread {
                    repeat(200) {
                        mpv.tracks()
                        mpv.get("time-pos")
                        mpv.seek(1.0)
                    }
                }
            }
            Thread.sleep(30L * round % 200)
            mpv.close()
            callers.forEach { it.join() }
        }
        Thread.sleep(500)
    }

    @Test fun startsAtTheGivenPosition() {
        val mpv = Mpv(mapOf("ao" to "null"))
        try {
            mpv.resize(64, 36)
            mpv.load("av://lavfi:testsrc=duration=10:size=64x48:rate=10", 6.0)
            waitFor(what = "the position") { mpv.loaded && mpv.position >= 5.9 }
            assertTrue(mpv.position < 9, "position ${mpv.position}")
        } finally {
            mpv.close()
        }
    }

    /**
     * Opens keyframes.mkv paused at [start], with the Polish audio and subtitles chosen, as for a remembered language, and checks
     * that playback began at [expected] and that no frame showed before. [check] also gets every position shown so far.
     * The clip has keyframes at 0, 8, 16, 24 and 50 s and a subtitle from 15.5 to 19 s. It was made with:
     * ffmpeg -f lavfi -i testsrc=d=60:s=64x48:r=5 -f lavfi -i anullsrc=r=8000:cl=mono:d=60 -f lavfi -i anullsrc=r=8000:cl=mono:d=60
     * -i line.srt -map 0 -map 1 -map 2 -map 3 -c:v libx264 -g 1000 -sc_threshold 0 -force_key_frames 0,8,16,24,50 -c:a flac
     * -c:s srt -metadata:s:a:0 language=eng -metadata:s:a:1 language=pol -metadata:s:s:0 language=pol keyframes.mkv
     */
    private fun opened(start: Double, expected: Double, atKeyframe: Boolean = true, check: (Mpv, MutableList<Double>) -> Unit = { _, _ -> }) {
        val clip = File.createTempFile("keyframes", ".mkv")
        javaClass.getResourceAsStream("/keyframes.mkv")!!.use { input -> clip.outputStream().use { input.copyTo(it) } }
        val mpv = Mpv(mapOf("ao" to "null", "pause" to "yes"))
        val positions = CopyOnWriteArrayList<Double>()
        val startsAtFirstFrame = CopyOnWriteArrayList<Double?>()
        // Called after each change to the player's state, by the thread that made it, so nothing shown is missed.
        val changes = Snapshot.registerGlobalWriteObserver {
            if (mpv.position > 0) positions += mpv.position
            if (mpv.frame != null && startsAtFirstFrame.isEmpty()) startsAtFirstFrame += mpv.playbackStart
        }
        try {
            mpv.set("aid", "2")
            mpv.set("sid", "1")
            mpv.load(clip.path, start, atKeyframe)
            // After the load, because mpv draws a black frame at once.
            mpv.resize(64, 48)
            waitFor(what = "the first frame") { mpv.playbackStart != null && startsAtFirstFrame.isNotEmpty() }
            assertEquals(expected, mpv.playbackStart!!, 0.01)
            waitFor(what = "the position") { kotlin.math.abs(mpv.position - expected) < 0.01 }
            if (atKeyframe) assertNotNull(startsAtFirstFrame.first(), "a frame showed before the start was settled")
            check(mpv, positions)
        } finally {
            changes.dispose()
            mpv.close()
            clip.delete()
        }
    }

    @Test fun aStartAtAKeyframeKeepsWhatPlaysThere() {
        opened(22.0, expected = 16.0) { mpv, _ ->
            waitFor(what = "the subtitle that began before the keyframe") { mpv.get("sub-text") == "Began earlier" }
            assertEquals("2", mpv.get("aid"))
        }
        opened(22.0, expected = 22.0, atKeyframe = false)
    }

    @Test fun aStartFarFromAKeyframeIsExactAndHidesTheKeyframe() = opened(47.0, expected = 47.0) { _, positions ->
        assertEquals(47.0, positions.min(), 0.01)
    }

    @Test fun seeksAfterAStartAtAKeyframeAreExact() {
        opened(22.0, expected = 16.0) { mpv, positions ->
            positions.clear()
            mpv.seek(4.0)
            mpv.play()
            // mpv reports 4.0 while it still seeks. Only playback gets past it, from 0 if the seek went to the keyframe.
            waitFor(what = "playback after the seek") { mpv.position in 4.5..7.5 }
            assertTrue(positions.min() > 3.9, "positions $positions")
        }
    }

    /**
     * late-seeks.ts has keyframes every 8 s. It was made with:
     * ffmpeg -f lavfi -i testsrc=d=30:s=64x48:r=5 -c:v libx264 -g 40 -keyint_min 40 -sc_threshold 0 late-seeks.ts
     */
    @Test fun aTransportStreamStartsAndSeeksExactly() {
        val clip = File.createTempFile("late-seeks", ".ts")
        javaClass.getResourceAsStream("/late-seeks.ts")!!.use { input -> clip.outputStream().use { input.copyTo(it) } }
        val mpv = Mpv(mapOf("ao" to "null", "pause" to "yes"))
        try {
            mpv.resize(64, 48)
            mpv.searchFromEarlier()
            mpv.load(clip.path, 20.0)
            waitFor(what = "the start") { mpv.playbackStart != null }
            assertEquals(20.0, mpv.playbackStart!!, 0.21)
            mpv.seek(10.0)
            mpv.play()
            // mpv reports 10.0 while it still seeks. Without the earlier search it goes on from 16.
            waitFor(what = "playback after the seek") { mpv.position in 10.5..14.0 }
        } finally {
            mpv.close()
            clip.delete()
        }
    }

    @Test fun quickSkipsAddUp() {
        val clip = File.createTempFile("late-seeks", ".ts")
        javaClass.getResourceAsStream("/late-seeks.ts")!!.use { input -> clip.outputStream().use { input.copyTo(it) } }
        val mpv = Mpv(mapOf("ao" to "null", "pause" to "yes"))
        try {
            mpv.resize(64, 48)
            mpv.searchFromEarlier()
            mpv.load(clip.path, 2.0)
            waitFor(what = "the start") { mpv.playbackStart != null }
            repeat(4) { mpv.seek(mpv.skipOrigin() + 5) }
            mpv.seek(mpv.skipOrigin() - 5)
            waitFor(what = "the last seek") { !mpv.buffering && kotlin.math.abs(mpv.position - 17.0) < 0.3 }
            mpv.play()
            waitFor(what = "skips to count from playback again") { mpv.skipOrigin() > 18.0 }
            assertEquals(mpv.position, mpv.skipOrigin(), 0.5)
        } finally {
            mpv.close()
            clip.delete()
        }
    }

    @Test fun anAudioTrackTheFileLacksIsReplaced() {
        val clip = File.createTempFile("keyframes", ".mkv")
        javaClass.getResourceAsStream("/keyframes.mkv")!!.use { input -> clip.outputStream().use { input.copyTo(it) } }
        val mpv = Mpv(mapOf("ao" to "null"))
        try {
            mpv.set("aid", "3")
            mpv.onLoaded = { mpv.replaceMissingAudio(mpv.tracks()) }
            mpv.load(clip.path, 0.0)
            waitFor(what = "the default audio track") { mpv.tracks().any { it.id == "1" && it.type == "audio" && it.selected } }
        } finally {
            mpv.close()
            clip.delete()
        }
    }

    /**
     * tracks.mkv was made with:
     * ffmpeg -f lavfi -i testsrc=duration=1:size=64x48:rate=5 -f lavfi -i anullsrc=r=8000:cl=stereo:d=1
     * -f lavfi -i anullsrc=r=48000:cl=5.1:d=1 -i one-line.srt -map 0 -map 1 -map 2 -map 3 -c:v ffv1 -c:a flac -c:s srt
     * -metadata:s:a:0 language=eng -metadata:s:a:0 title='Director "cut"' -metadata:s:a:1 language=jpn
     * -metadata:s:s:0 language=pol -metadata:s:s:0 title='Pełne napisy' -disposition:a:0 default tracks.mkv
     */
    @Test fun readsEveryFieldOfTheTrackList() {
        val clip = File.createTempFile("tracks", ".mkv")
        val subtitle = File.createTempFile("added", ".srt")
        javaClass.getResourceAsStream("/tracks.mkv")!!.use { input -> clip.outputStream().use { input.copyTo(it) } }
        subtitle.writeText("1\n00:00:00,000 --> 00:00:01,000\nHello\n")
        val mpv = Mpv(mapOf("ao" to "null", "sid" to "no"))
        try {
            assertEquals(emptyList(), mpv.tracks(), "nothing loaded")
            mpv.load(clip.path, 0.0)
            waitFor(what = "the file") { mpv.loaded }
            mpv.command("sub-add", subtitle.path, "select", "Dodane świeżo", "ger")
            waitFor(what = "the added subtitle") { mpv.tracks().any { it.title == "Dodane świeżo" && it.selected } }
            val fields = mpv.tracks().map { listOf(it.id, it.type, it.language, it.title, it.selected, it.channels, it.fileIndex) }
            val expected = listOf(
                listOf("1", "video", null, null, true, null, 0),
                listOf("1", "audio", "eng", "Director \"cut\"", true, 2, 1),
                listOf("2", "audio", "jpn", null, false, 6, 2),
                listOf("1", "sub", "pol", "Pełne napisy", false, null, 3),
                listOf("2", "sub", "ger", "Dodane świeżo", true, null, null),
            )
            assertEquals(expected, fields)
        } finally {
            mpv.close()
            clip.delete()
            subtitle.delete()
        }
    }

    @Test fun cachedUntilGrowsInHalfSecondSteps() {
        val mpv = Mpv(mapOf("ao" to "null", "cache" to "no", "demuxer-readahead-secs" to "1"))
        try {
            mpv.load("av://lavfi:sine=duration=20", 0.0)
            val seen = mutableListOf(0.0)
            waitFor(what = "the cache to grow") {
                // Sampled faster than packets arrive, so an unthrottled value would show its small steps.
                repeat(50) {
                    val now = mpv.cachedUntil
                    if (now != seen.last()) seen += now
                    Thread.sleep(1)
                }
                seen.last() >= 4
            }
            val steps = seen.zipWithNext { a, b -> b - a }
            assertTrue(steps.all { it >= 0.5 }, "cachedUntil went through $seen")
            mpv.command("stop")
            waitFor(what = "the reset") { mpv.cachedUntil == 0.0 }
        } finally {
            mpv.close()
        }
    }

    @Test fun aMissingFileIsAnError() {
        val mpv = Mpv(mapOf("ao" to "null"))
        try {
            mpv.load("/nonexistent/file.mkv", 0.0)
            waitFor(what = "the error") { mpv.error != null }
        } finally {
            mpv.close()
        }
    }
}
