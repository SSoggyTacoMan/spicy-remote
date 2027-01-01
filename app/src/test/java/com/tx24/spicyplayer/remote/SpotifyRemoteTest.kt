package com.tx24.spicyplayer.remote

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The whole way from Spotify's answers to what the app shows, on Android's own clock and main thread. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SpotifyRemoteTest {
    private val context = RuntimeEnvironment.getApplication()
    private val prefs = SpotifyPrefs(context)
    private val spotify = FakeSpotify()
    private val covers = mutableListOf<String>()
    private val messages = mutableListOf<String>()
    private val listener = CoroutineScope(Dispatchers.Unconfined)
    private lateinit var remote: SpotifyRemote

    private val link get() = remote.state.value.link
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before fun signedIn() {
        prefs.tokens = tokens(untilMs = System.currentTimeMillis() + 3_600_000)
        create()
    }

    @After fun close() {
        remote.stop()
        listener.cancel()
    }

    private fun create() {
        remote = SpotifyRemote(context, spotify.client, loadCover = { covers += it; null })
        listener.launch { remote.messages.collect(messages::add) }
    }

    /** Lets time pass in steps of [stepMs], until [condition]; the network is on threads of its own. */
    private fun until(what: String, stepMs: Long = 100, condition: () -> Boolean) {
        val giveUp = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            check(System.nanoTime() < giveUp) { "never happened: $what; link=$link messages=$messages requests=${spotify.requests.size}" }
            main.idleFor(Duration.ofMillis(stepMs))
            Thread.sleep(2)
        }
    }

    private fun follow(progress: Long = 61_000): RemoteLink.Connected {
        spotify.answer(200, playing(progress = progress))
        remote.start()
        until("following", stepMs = 1) { (link as? RemoteLink.Connected)?.song != null }
        return link as RemoteLink.Connected
    }

    @Test fun followsWhatPlaysElsewhere() {
        spotify.always(200, playing())
        assertEquals(RemoteLink.Connected("Song", "A, B", "MacBook Pro", playing = true), follow())
        assertEquals(Following("abc"), SpotifyRemote.following.value)
        assertEquals(listOf("https://i.scdn.co/640"), covers)
    }

    @Test fun nothingPlayingIsNoError() {
        spotify.always(204)
        remote.start()
        until("an answer") { link == RemoteLink.Connected(null, "", "", playing = false) }
        assertEquals(Following(null), SpotifyRemote.following.value)
    }

    @Test fun leavingStopsAsking() {
        spotify.always(200, playing())
        follow()
        remote.stop()
        assertNull(SpotifyRemote.following.value)
        main.idle()
        val asked = spotify.requests.size
        repeat(50) { main.idleFor(Duration.ofSeconds(1)); Thread.sleep(2) }
        assertEquals(asked, spotify.requests.size)
    }

    /** Lets [millis] pass on the main looper in small steps, settling each poll before moving time on. */
    private fun advance(millis: Long, stepMs: Long = 100) {
        var left = millis
        while (left > 0) {
            val step = minOf(stepMs, left)
            main.idleFor(Duration.ofMillis(step))
            awaitSettled()
            left -= step
        }
    }

    /** Waits for a due poll's answer to be handled and the next one scheduled, without moving the clock. */
    private fun awaitSettled() {
        val giveUp = System.nanoTime() + 5_000_000_000
        while (true) {
            main.idle()
            val next = main.nextScheduledTaskTime
            if (next > Duration.ofMillis(SystemClock.uptimeMillis())) return
            check(System.nanoTime() < giveUp) { "the answer never scheduled the next poll" }
            Thread.yield()
        }
    }

    @Test fun aFreshPauseIsAskedAboutEveryThreeSeconds() {
        spotify.always(200, playing(isPlaying = false, progress = 61_000))
        remote.start()
        until("following", stepMs = 1) { (link as? RemoteLink.Connected)?.song != null }
        val before = spotify.requests.count { it.method == "GET" }
        advance(7_000)
        val asked = spotify.requests.count { it.method == "GET" } - before
        assertTrue("expected at least two more polls in 7 s of a fresh pause, got $asked", asked >= 2)
    }

    @Test fun aLongPauseSlowsDownToEveryTenSeconds() {
        spotify.always(200, playing(isPlaying = false, progress = 61_000))
        remote.start()
        until("following", stepMs = 1) { (link as? RemoteLink.Connected)?.song != null }
        advance(70_000)
        val before = spotify.requests.count { it.method == "GET" }
        advance(11_000)
        val asked = spotify.requests.count { it.method == "GET" } - before
        assertTrue("expected one or two polls in 11 s of a long pause, got $asked", asked in 1..2)
    }

    @Test fun aGapBetweenSongsKeepsTheLastSongUntilTheNextAnswer() {
        spotify.answer(200, playing(id = "abc"))
        spotify.answer(204)
        spotify.answer(200, playing(id = "def"))
        spotify.always(200, playing(id = "def"))
        remote.start()
        until("first song", stepMs = 1) { SpotifyRemote.following.value == Following("abc") }
        advance(3_100)
        assertEquals(Following("abc"), SpotifyRemote.following.value)
        until("the next song", stepMs = 1) { SpotifyRemote.following.value == Following("def") }
    }

    @Test fun aCommandPauseStartsFreshPausePolling() {
        spotify.always(200, playing())
        follow()
        spotify.always(200, playing(isPlaying = false))
        spotify.commands(204)
        remote.send(RemoteCommand.Pause)
        until("the pause", stepMs = 1) { (link as? RemoteLink.Connected)?.playing == false }
        val before = spotify.requests.count { it.method == "GET" }
        advance(8_000)
        val asked = spotify.requests.count { it.method == "GET" } - before
        assertTrue("expected fresh-pause polls, got $asked", asked >= 4)
        val afterConfirmation = spotify.requests.count { it.method == "GET" }
        advance(7_000)
        val freshPause = spotify.requests.count { it.method == "GET" } - afterConfirmation
        assertTrue("expected the three-second cadence after confirmation polls, got $freshPause", freshPause in 2..3)
    }

    @Test fun aLostConnectionKeepsTheSongUntilItsEnd() {
        follow(progress = 100_000)
        until("offline") { link == RemoteLink.Offline }
        assertNotNull("the song still has 90 s to go", SpotifyRemote.following.value)
        until("the song's end", stepMs = 1_000) { SpotifyRemote.following.value == null }
        assertEquals(RemoteLink.Offline, link)
        spotify.always(200, playing())
        until("back", stepMs = 1_000) { link is RemoteLink.Connected }
    }

    @Test fun oneMissedAnswerIsNotReported() {
        spotify.answer(200, playing()).noNetwork().always(200, playing())
        remote.start()
        val seen = mutableListOf<RemoteLink>()
        until("three answers") { seen += link; spotify.requests.size >= 4 }
        assertTrue(seen.toString(), RemoteLink.Offline !in seen)
    }

    @Test fun aRefusedCommandIsExplained() {
        spotify.commands(403).always(200, playing())
        follow()
        remote.send(RemoteCommand.Pause)
        until("a message") { messages.isNotEmpty() }
        assertTrue(messages.toString(), "Premium" in messages.single())
        assertTrue("the account itself is fine", link is RemoteLink.Connected)
    }

    @Test fun aFailedCommandIsExplained() {
        spotify.commands(404).always(200, playing())
        follow()
        remote.send(RemoteCommand.Next)
        until("a message") { messages.isNotEmpty() }
        assertTrue("could have worked: $messages", "try again" !in messages.single().lowercase())
    }

    @Test fun aCommandToldToWaitBrieflyIsExplained() {
        spotify.commands(429, retryAfter = "20").always(200, playing())
        follow()
        remote.send(RemoteCommand.Next)
        until("a message", stepMs = 10) { messages.isNotEmpty() }
        assertTrue(messages.toString(), "short break" in messages.single())
        assertTrue("the song stays", link is RemoteLink.Connected)
        remote.send(RemoteCommand.Next)
        assertEquals("held back without asking", 1, spotify.requests.count { it.method == "POST" })
    }

    @Test fun anAnswerStillOnItsWayDoesNotEndTheWait() {
        val answer = CountDownLatch(1)
        spotify.commands(429, retryAfter = "600").always(200, playing())
        follow()
        val asked = spotify.requests.size
        spotify.onRequest = { if (it.method == "GET") answer.await(10, TimeUnit.SECONDS) }
        until("the next question") { spotify.requests.size > asked }
        remote.send(RemoteCommand.Next)
        until("the pause", stepMs = 1) { link is RemoteLink.Paused }
        answer.countDown()
        repeat(50) { main.idleFor(Duration.ofMillis(100)); Thread.sleep(5) }
        assertTrue(link.toString(), link is RemoteLink.Paused)
        assertNull(SpotifyRemote.following.value)
    }

    @Test fun theLongerOfTwoWaitsCounts() {
        val answer = CountDownLatch(1)
        spotify.commands(429, retryAfter = "120").always(200, playing())
        follow()
        spotify.onRequest = { if (it.url.encodedPath.endsWith("/pause")) answer.await(10, TimeUnit.SECONDS) }
        remote.send(RemoteCommand.Pause)
        until("the slow command", stepMs = 1) { spotify.requests.any { it.method == "PUT" } }
        remote.send(RemoteCommand.Next)
        until("the first pause", stepMs = 1) { link is RemoteLink.Paused }
        val first = (link as RemoteLink.Paused).untilMs
        spotify.commands(429, retryAfter = "1200")
        answer.countDown()
        until("the longer pause", stepMs = 1) { (link as RemoteLink.Paused).untilMs > first + 600_000 }
        val asked = spotify.requests.size
        repeat(600) { main.idleFor(Duration.ofSeconds(1)) }
        assertEquals("asked before the longer wait was over", asked, spotify.requests.size)
        assertEquals("said once: $messages", 1, messages.size)
    }

    @Test fun aLateCommandAnswerSaysNothingAfterDisconnecting() {
        val answer = CountDownLatch(1)
        spotify.commands(429, retryAfter = "600").always(200, playing())
        follow()
        spotify.onRequest = { if (it.method == "POST") answer.await(10, TimeUnit.SECONDS) }
        remote.send(RemoteCommand.Next)
        until("the command", stepMs = 1) { spotify.requests.any { it.method == "POST" } }
        remote.disconnect()
        answer.countDown()
        repeat(50) { main.idleFor(Duration.ofMillis(10)); Thread.sleep(5) }
        assertEquals(RemoteLink.NotSetUp, link)
        assertEquals(emptyList<String>(), messages)
    }

    @Test fun aCommandOverTheLimitStopsEverything() {
        spotify.commands(429, retryAfter = "600").always(200, playing())
        follow()
        remote.send(RemoteCommand.Next)
        until("the pause") { link is RemoteLink.Paused }
        val asked = spotify.requests.size
        repeat(500) { main.idleFor(Duration.ofSeconds(1)) }
        assertEquals("asked before the wait was over", asked, spotify.requests.size)
        until("going on", stepMs = 1_000) { link is RemoteLink.Connected }
        assertEquals(1, messages.size)
    }

    @Test fun signingInAgainDoesNotHideALongWait() {
        spotify.answer(429, retryAfter = "3600")
        remote.start()
        until("the pause") { link is RemoteLink.Paused }
        remote.disconnect()
        assertEquals(RemoteLink.NotSetUp, link)
        prefs.tokens = tokens(untilMs = System.currentTimeMillis() + 3_600_000)
        remote.start()
        assertTrue(link.toString(), link is RemoteLink.Paused)
    }

    @Test fun aRefusedAccountStopsAskingAndSaysSo() {
        spotify.always(403)
        remote.start()
        until("refused") { link == RemoteLink.Refused }
        repeat(60) { main.idleFor(Duration.ofSeconds(1)) }
        assertEquals(1, spotify.requests.size)
        assertEquals(1, messages.size)
        spotify.always(200, playing())
        remote.retry()
        until("allowed") { link is RemoteLink.Connected }
    }

    @Test fun anEndedSignInAsksForANewOne() {
        prefs.tokens = tokens(untilMs = 0)
        spotify.answer(400, """{"error":"invalid_grant"}""")
        remote.start()
        until("expired") { link == RemoteLink.Expired }
        assertNull(remote.state.value.signInEndsMs)
        assertTrue(messages.toString(), "Sign in again" in messages.single())
    }

    @Test fun signingInGoesThroughTheBrowser() {
        remote.disconnect()
        remote.useClientId(CLIENT_ID)
        remote.start()
        remote.connect()
        assertEquals(RemoteLink.Waiting, link)
        assertEquals("the same page again", prefs.pending!!.state, remote.waitingPage().substringAfter("state=").substringBefore('&'))
        spotify.answer(200, """{"access_token":"a","expires_in":3600,"refresh_token":"r"}""").always(200, playing())
        remote.finish("$SPOTIFY_REDIRECT?code=c&state=${prefs.pending!!.state}")
        until("connected") { (link as? RemoteLink.Connected)?.song != null }
        assertEquals(listOf("Spotify connected"), messages)
        assertNotNull(remote.state.value.signInEndsMs)
    }

    @Test fun signInsThatDontFinishSayWhy() {
        remote.disconnect()
        remote.useClientId(CLIENT_ID)
        remote.connect()
        remote.finish("$SPOTIFY_REDIRECT?error=access_denied&state=${prefs.pending!!.state}")
        until("declined") { link == RemoteLink.Declined }
        remote.connect()
        remote.finish("$SPOTIFY_REDIRECT?code=c&state=${prefs.pending!!.state}")
        until("offline") { link == RemoteLink.Failed(SignInFailure.Offline) }
        remote.connect()
        remote.noBrowser()
        assertEquals(RemoteLink.Failed(SignInFailure.NoBrowser), link)
        remote.connect()
        remote.cancelSignIn()
        assertEquals(RemoteLink.NotSetUp, link)
    }

    @Test fun aFailedEarlySignInKeepsTheOldOne() {
        spotify.always(200, playing())
        follow()
        remote.connect()
        remote.finish("$SPOTIFY_REDIRECT?error=access_denied&state=${prefs.pending!!.state}")
        until("a message") { messages.isNotEmpty() }
        assertTrue(messages.single(), "still connected" in messages.single())
        assertTrue(link is RemoteLink.Connected)
    }

    @Test fun aSignInOutlivesTheApp() {
        remote.disconnect()
        remote.useClientId(CLIENT_ID)
        remote.connect()
        create()
        assertEquals(RemoteLink.Waiting, link)
        assertEquals(CLIENT_ID, remote.state.value.ownClientId)
    }
}
