package com.tx24.spicyplayer.playback

import android.content.Context
import android.util.Log
import com.spotify.android.appremote.api.ConnectionParams
import com.spotify.android.appremote.api.Connector
import com.spotify.android.appremote.api.SpotifyAppRemote
import com.spotify.android.appremote.api.error.AuthenticationFailedException
import com.spotify.android.appremote.api.error.CouldNotFindSpotifyApp
import com.spotify.android.appremote.api.error.NotLoggedInException
import com.spotify.android.appremote.api.error.UnsupportedFeatureVersionException
import com.spotify.android.appremote.api.error.UserNotAuthorizedException

internal class AppRemoteConnector(context: Context, private val clientId: String) : SpotifyConnector {
    private val context = context.applicationContext

    override fun connect(
        onConnected: (SpotifyConnector.Link) -> Unit,
        onFailed: (LinkFailure) -> Unit,
        onDropped: () -> Unit,
    ) {
        val connected = onConnected
        val params = ConnectionParams.Builder(clientId)
            .setRedirectUri("spicyremote://callback")
            .showAuthView(!permissionDeclined)
            .build()
        SpotifyAppRemote.connect(context, params, object : Connector.ConnectionListener {
            private var open: SpotifyAppRemote? = null
            private var ended = false

            override fun onConnected(remote: SpotifyAppRemote) {
                if (ended) SpotifyAppRemote.disconnect(remote)
                if (ended || open != null) return
                open = remote
                Log.i(TAG, "connected")
                remote.playerApi.subscribeToPlayerState().setEventCallback { state ->
                    Log.i(TAG, "state ${state.track?.name} paused=${state.isPaused}")
                }
                connected(SpotifyConnector.Link {
                    ended = true
                    SpotifyAppRemote.disconnect(remote)
                })
            }

            override fun onFailure(error: Throwable) {
                if (ended) return
                ended = true
                Log.w(TAG, "link failed: ${error.javaClass.simpleName}")
                if (error is UserNotAuthorizedException) permissionDeclined = true
                val remote = open ?: return onFailed(classify(error))
                SpotifyAppRemote.disconnect(remote)
                onDropped()
            }
        })
    }

    private fun classify(error: Throwable): LinkFailure = when (error) {
        is CouldNotFindSpotifyApp,
        is NotLoggedInException,
        is UserNotAuthorizedException,
        is AuthenticationFailedException,
        is UnsupportedFeatureVersionException -> LinkFailure.Permanent
        else -> LinkFailure.Temporary
    }

    private companion object {
        const val TAG = "SpotifyLink"
        var permissionDeclined = false
    }
}
