package com.tx24.spicyplayer.playback

internal enum class LinkFailure { Permanent, Temporary }

internal fun interface SpotifyConnector {
    /** Calls exactly one of the first two; onDropped may follow onConnected. */
    fun connect(onConnected: (Link) -> Unit, onFailed: (LinkFailure) -> Unit, onDropped: () -> Unit)
    fun interface Link { fun close() }
}

internal class SpotifyKeepAlive(
    private val connector: SpotifyConnector,
    /** Runs the block after the delay; the returned function cancels it. */
    private val schedule: (delayMs: Long, block: () -> Unit) -> (() -> Unit),
) {
    private var running = false
    private var generation = 0
    private var failures = 0
    private var link: SpotifyConnector.Link? = null
    private var cancelRetry: (() -> Unit)? = null

    fun start() {
        if (running) return
        running = true
        failures = 0
        connect()
    }

    fun stop() {
        running = false
        generation++
        cancelRetry?.invoke()
        cancelRetry = null
        link?.close()
        link = null
    }

    private fun connect() {
        val attempt = ++generation
        connector.connect(
            onConnected = { opened ->
                if (attempt == generation) {
                    link = opened
                    failures = 0
                } else opened.close()
            },
            onFailed = { failure ->
                if (attempt == generation && failure == LinkFailure.Temporary) retryLater()
            },
            onDropped = {
                if (attempt == generation) {
                    link = null
                    retryLater()
                }
            },
        )
    }

    private fun retryLater() {
        val delayMs = RETRY_DELAYS_MS[failures.coerceAtMost(RETRY_DELAYS_MS.lastIndex)]
        failures++
        cancelRetry = schedule(delayMs) {
            cancelRetry = null
            connect()
        }
    }

    private companion object {
        val RETRY_DELAYS_MS = listOf(1_000L, 5_000L, 30_000L, 60_000L)
    }
}
