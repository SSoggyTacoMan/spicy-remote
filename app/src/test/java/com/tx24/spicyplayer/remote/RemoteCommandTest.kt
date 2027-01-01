package com.tx24.spicyplayer.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteCommandTest {
    private val song = RemotePlayback(RemoteTrack("a", "Song", "A", "", 200_000, null), isPlaying = true, positionMs = 60_000, deviceName = "Mac")
    private val nextSong = song.copy(track = song.track.copy(id = "b"), positionMs = 0)

    @Test fun onlyAPlayingSongMovesOn() {
        assertEquals(61_000L, song.after(1_000).positionMs)
        assertEquals(60_000L, song.copy(isPlaying = false).after(1_000).positionMs)
        assertEquals(200_000L, song.after(500_000).positionMs)
    }

    @Test fun onlyAPlayingSongEnds() {
        assertFalse(song.ended)
        assertTrue(song.after(500_000).ended)
        assertFalse(song.copy(isPlaying = false, positionMs = 200_000).ended)
        assertFalse(song.copy(track = song.track.copy(durationMs = 0)).after(500_000).ended)
    }

    @Test fun effectsKnownAtOnceAreApplied() {
        assertEquals(song.copy(isPlaying = false), RemoteCommand.Pause.applied(song))
        assertEquals(song.copy(positionMs = 5), RemoteCommand.Seek(5).applied(song))
        assertNull(RemoteCommand.Next.applied(song))
    }

    @Test fun anAnswerFromBeforeTheCommandIsNoticed() {
        assertFalse(RemoteCommand.Pause.shownBy(song, song))
        assertTrue(RemoteCommand.Pause.shownBy(song, song.copy(isPlaying = false)))
        assertFalse(RemoteCommand.Seek(120_000).shownBy(song, song.after(500)))
        assertTrue(RemoteCommand.Seek(120_000).shownBy(song, song.copy(positionMs = 120_800)))
        assertFalse(RemoteCommand.Next.shownBy(song, song.after(500)))
        assertTrue(RemoteCommand.Next.shownBy(song, nextSong))
    }

    @Test fun previousMayStartTheSameSongOver() {
        assertFalse(RemoteCommand.Previous.shownBy(song, song.after(500)))
        assertTrue(RemoteCommand.Previous.shownBy(song, song.copy(positionMs = 700)))
    }

    @Test fun commandConfirmationBoundariesAreExclusive() {
        assertFalse(RemoteCommand.Seek(120_000).shownBy(song, song.copy(positionMs = 116_000)))
        assertTrue(RemoteCommand.Seek(120_000).shownBy(song, song.copy(positionMs = 116_001)))
        assertFalse(RemoteCommand.Previous.shownBy(song, song.copy(positionMs = 5_000)))
        assertTrue(RemoteCommand.Previous.shownBy(song, song.copy(positionMs = 4_999)))
    }

    @Test fun onlyAClientIdsShapePasses() {
        listOf(CLIENT_ID, " $CLIENT_ID\n", CLIENT_ID.uppercase()).forEach { assertEquals(CLIENT_ID, clientIdIn(it)) }
        listOf("", "https://developer.spotify.com/da", CLIENT_ID.dropLast(1), CLIENT_ID + "0").forEach { assertNull(it, clientIdIn(it)) }
    }
}
