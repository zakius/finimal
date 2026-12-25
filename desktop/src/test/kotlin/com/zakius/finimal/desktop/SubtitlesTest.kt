package com.zakius.finimal.desktop

import com.zakius.finimal.SubtitleChoice
import com.zakius.finimal.burnInIndex
import com.zakius.finimal.languageLocale
import com.zakius.finimal.sameLanguage
import com.zakius.finimal.sideloadedSubs
import com.zakius.finimal.startSubtitle
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import java.util.Locale
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitlesTest {
    private fun sub(index: Int, lang: String, text: Boolean, external: Boolean = false, forced: Boolean = false) = MediaStream(
        type = MediaStreamType.SUBTITLE, index = index, language = lang, isTextSubtitleStream = text, isExternal = external,
        isInterlaced = false, isDefault = false, isForced = forced, isHearingImpaired = false, isOriginal = false, supportsExternalStream = text,
    )

    private val source = MediaSourceInfo(
        mediaStreams = listOf(sub(2, "eng", text = true), sub(3, "jpn", text = false), sub(4, "pol", text = true, external = true)),
        protocol = org.jellyfin.sdk.model.api.MediaProtocol.FILE, type = org.jellyfin.sdk.model.api.MediaSourceType.DEFAULT,
        isRemote = false, readAtNativeFramerate = false, ignoreDts = false, ignoreIndex = false, genPtsInput = false,
        supportsTranscoding = true, supportsDirectStream = true, supportsDirectPlay = true, isInfiniteStream = false,
        requiresOpening = false, requiresClosing = false, requiresLooping = false, supportsProbing = true,
        transcodingSubProtocol = org.jellyfin.sdk.model.api.MediaStreamProtocol.HTTP, hasSegments = false,
    )
    private val item = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.EPISODE, mediaSources = listOf(source))

    @Test fun directPlayLoadsOnlyExternalFiles() = assertEquals(listOf(4), sideloadedSubs(item, transcode = false).map { it.index })

    @Test fun transcodeAlsoLoadsEmbeddedText() = assertEquals(listOf(2, 4), sideloadedSubs(item, transcode = true).map { it.index })

    @Test fun burnsInOnlyAPictureSubtitleInTheChosenLanguage() {
        assertEquals(3, burnInIndex(source, SubtitleChoice.Language("ja")))
        assertNull(burnInIndex(source, SubtitleChoice.Language("en")))
        assertNull(burnInIndex(source, SubtitleChoice.Off))
        assertNull(burnInIndex(source.copy(mediaStreams = listOf(sub(5, "und", text = false))), SubtitleChoice.Off), "off never burns in")
        assertNull(burnInIndex(source, null))
    }

    @Test fun mpvCountsTheFilesOwnTracksOfEachType() {
        val video = sub(0, "und", text = false).copy(type = MediaStreamType.VIDEO)
        val audio = sub(1, "jpn", text = false).copy(type = MediaStreamType.AUDIO)
        val file = source.copy(mediaStreams = listOf(sub(5, "ger", text = true, external = true), video, audio) + source.mediaStreams!!)
        assertEquals("1", trackId(file, 1))
        assertEquals("1", trackId(file, 2))
        assertEquals("2", trackId(file, 3))
        assertNull(trackId(file, 4), "a subtitle in its own file")
        assertNull(trackId(file, null))
    }

    // Matroska files and Jellyfin say "ger", Media3 stores "de", and other files say "deu".
    @Test fun aLanguageMatchesItselfInEveryCode() {
        for ((bibliographic, short) in listOf("ger" to "de", "fre" to "fr", "chi" to "zh", "cze" to "cs", "dut" to "nl", "gre" to "el", "rum" to "ro")) {
            assertTrue(sameLanguage(bibliographic, short), bibliographic)
            assertTrue(sameLanguage(short, bibliographic), bibliographic)
        }
        assertTrue(sameLanguage("deu", "ger"))
        assertTrue(sameLanguage("pt-BR", "por"))
        assertTrue(sameLanguage("ger-DE", "de"))
        assertTrue(sameLanguage("GER", "de"))
        assertFalse(sameLanguage("ger", "dut"))
    }

    @Test fun aLanguageHasANameInEveryCode() {
        for (code in listOf("de", "ger", "deu", "GER")) {
            assertEquals("German", languageLocale(code).getDisplayLanguage(Locale.ENGLISH), code)
        }
        assertEquals("Japanese", languageLocale("jpn").getDisplayLanguage(Locale.ENGLISH))
    }

    private val signsFirst = source.copy(mediaStreams = listOf(sub(3, "eng", text = true, forced = true), sub(4, "eng", text = true),
        sub(5, "jpn", text = true)))

    @Test fun startsWithTheServerDefaultWhenNothingIsRemembered() {
        assertEquals(4, startSubtitle(signsFirst.copy(defaultSubtitleStreamIndex = 4), null)?.index)
        assertNull(startSubtitle(signsFirst, null), "the server chose none")
    }

    @Test fun aRememberedLanguageTakesTheServerDefaultInIt() =
        assertEquals(4, startSubtitle(signsFirst.copy(defaultSubtitleStreamIndex = 4), SubtitleChoice.Language("en"))?.index)

    @Test fun aRememberedLanguageSkipsForcedTracks() =
        assertEquals(4, startSubtitle(signsFirst.copy(defaultSubtitleStreamIndex = 5), SubtitleChoice.Language("en"))?.index)

    @Test fun offStartsWithNone() = assertNull(startSubtitle(signsFirst.copy(defaultSubtitleStreamIndex = 4), SubtitleChoice.Off))
}
