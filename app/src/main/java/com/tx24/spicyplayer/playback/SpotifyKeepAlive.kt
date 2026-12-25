package com.tx24.spicyplayer.playback

internal enum class LinkFailure { Permanent, Temporary }

internal interface SpotifyConnector {
    /** Calls exactly one of the first two; onDropped may follow onConnected. */
    fun connect(onConnected: (Link) -> Unit, onFailed: (LinkFailure) -> Unit, onDropped: () -> Unit)
    fun interface Link { fun close() }
}

internal class SpotifyKeepAlive(
    private val connector: SpotifyConnector,
    /** Runs the block after the delay; the returned function cancels it. */
    private val schedule: (delayMs: Long, block: () -> Unit) -> (() -> Unit),
) {
    fun start() = Unit

    fun stop() = Unit
}
