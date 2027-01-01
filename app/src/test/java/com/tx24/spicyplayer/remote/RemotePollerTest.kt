package com.tx24.spicyplayer.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemotePollerTest {
    private fun playback(position: Long, isPlaying: Boolean = true, duration: Long = 200_000) = ApiResult.Playback(
        RemotePlayback(RemoteTrack("a", "Song", "A", "", duration, null), isPlaying, position, "Mac"), 0, 0,
    )

    @Test fun playingAsksEveryThreeSeconds() = assertEquals(3_000L, nextPollMs(playback(10_000), false))

    @Test fun theSongsEndIsAskedAboutRightAfterIt() = assertEquals(1_700L, nextPollMs(playback(198_800), false))

    @Test fun aSongPastItsEndIsNotAskedInALoop() {
        assertEquals(500L, nextPollMs(playback(200_500), false))
        assertEquals(3_000L, nextPollMs(playback(205_000), false))
    }

    @Test fun theEndSlackBoundaryDoesNotCauseAPollLoop() {
        assertEquals(500L, nextPollMs(playback(202_000), false))
        assertEquals(3_000L, nextPollMs(playback(202_001), false))
    }

    @Test fun anUnknownLengthAsksEveryThreeSeconds() = assertEquals(3_000L, nextPollMs(playback(10_000, duration = 0), false))

    @Test fun aFreshPauseAsksEveryThreeSeconds() {
        assertEquals(3_000L, nextPollMs(playback(10_000, isPlaying = false), false, pausedForMs = 0L))
        assertEquals(3_000L, nextPollMs(playback(10_000, isPlaying = false), false, pausedForMs = 59_999L))
    }

    @Test fun aLongPauseOrIdleAsksEveryTenSeconds() {
        assertEquals(10_000L, nextPollMs(playback(10_000, isPlaying = false), false, pausedForMs = 60_000L))
        assertEquals(10_000L, nextPollMs(playback(10_000, isPlaying = false), false))
        assertEquals(10_000L, nextPollMs(ApiResult.Playback(null, 0, 0), false))
        assertEquals(10_000L, nextPollMs(ApiResult.Playback(null, 0, 0), false, pausedForMs = 0L))
    }

    @Test fun aCommandIsCheckedSoon() {
        assertEquals(500L, nextPollMs(playback(10_000), true))
        assertEquals(500L, nextPollMs(playback(10_000, isPlaying = false), true))
    }

    @Test fun waitIsKeptEvenAfterACommand() {
        assertEquals(60_000L, nextPollMs(ApiResult.Wait(60_000, false), false))
        assertEquals(60_000L, nextPollMs(ApiResult.Wait(60_000, true), true))
    }

    @Test fun offlineTriesAgainInFiveSeconds() = assertEquals(5_000L, nextPollMs(ApiResult.Offline, false))

    @Test fun whatOnlyTheUserCanFixStops() {
        assertNull(nextPollMs(ApiResult.SignedOut, false))
        assertNull(nextPollMs(ApiResult.SignedOut, true))
        assertNull(nextPollMs(ApiResult.Refused, false))
        assertNull(nextPollMs(ApiResult.BadClient, false))
    }
}
