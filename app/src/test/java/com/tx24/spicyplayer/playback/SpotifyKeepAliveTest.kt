package com.tx24.spicyplayer.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class SpotifyKeepAliveTest {
    private class Attempt(
        val onConnected: (SpotifyConnector.Link) -> Unit,
        val onFailed: (LinkFailure) -> Unit,
        val onDropped: () -> Unit,
    ) {
        var closed = 0
        fun succeed() = onConnected(SpotifyConnector.Link { closed++ })
    }

    private class Pending(val delayMs: Long, val block: () -> Unit) {
        var cancelled = false
    }

    private val attempts = mutableListOf<Attempt>()
    private val scheduled = mutableListOf<Pending>()
    private val connector = object : SpotifyConnector {
        override fun connect(
            onConnected: (SpotifyConnector.Link) -> Unit,
            onFailed: (LinkFailure) -> Unit,
            onDropped: () -> Unit,
        ) {
            attempts += Attempt(onConnected, onFailed, onDropped)
        }
    }
    private val keepAlive = SpotifyKeepAlive(connector) { delayMs, block ->
        val pending = Pending(delayMs, block)
        scheduled += pending
        val cancel: () -> Unit = { pending.cancelled = true }
        cancel
    }

    @Test fun startConnectsOnce() {
        keepAlive.start(); keepAlive.start()
        assertEquals(1, attempts.size)
    }

    @Test fun stopClosesLink() {
        keepAlive.start(); attempts[0].succeed(); keepAlive.stop()
        assertEquals(1, attempts[0].closed)
    }

    @Test fun lateConnectionAfterStopIsClosed() {
        keepAlive.start(); keepAlive.stop(); attempts[0].succeed()
        assertEquals(1, attempts[0].closed)
    }

    @Test fun permanentFailureDoesNotRetry() {
        keepAlive.start(); attempts[0].onFailed(LinkFailure.Permanent)
        assertEquals(0, scheduled.size)
    }

    @Test fun temporaryFailureBacksOff() {
        keepAlive.start()
        repeat(5) {
            attempts.last().onFailed(LinkFailure.Temporary)
            scheduled.last().block()
        }
        assertEquals(listOf(1_000L, 5_000L, 30_000L, 60_000L, 60_000L), scheduled.map { it.delayMs })
    }

    @Test fun dropReconnectsAndResetsDelay() {
        keepAlive.start()
        attempts[0].onFailed(LinkFailure.Temporary); scheduled[0].block()
        attempts[1].succeed(); attempts[1].onDropped()
        assertEquals(1_000L, scheduled.last().delayMs)
    }

    @Test fun stopCancelsPendingRetry() {
        keepAlive.start(); attempts[0].onFailed(LinkFailure.Temporary); keepAlive.stop()
        assertEquals(true, scheduled[0].cancelled)
        assertEquals(1, attempts.size)
    }

    @Test fun startAfterPermanentFailureTriesAgain() {
        keepAlive.start(); attempts[0].onFailed(LinkFailure.Permanent)
        keepAlive.stop(); keepAlive.start()
        assertEquals(2, attempts.size)
    }

    @Test fun callbacksFromAnOldStartAreIgnored() {
        keepAlive.start(); keepAlive.stop(); keepAlive.start()
        attempts[0].onFailed(LinkFailure.Temporary)
        assertEquals(0, scheduled.size)
    }
}
