package com.tx24.spicyplayer.playback

import android.app.Application
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import com.tx24.spicyplayer.remote.Following
import org.junit.After
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BestSessionTest {
    private val context = RuntimeEnvironment.getApplication()
    private val openSessions = mutableListOf<MediaSession>()

    @After fun releaseSessions() {
        openSessions.forEach(MediaSession::release)
    }

    private fun controller(
        packageName: String,
        state: Int,
        remote: Boolean = false,
        spotifyId: String? = null,
    ): MediaController {
        val session = MediaSession(context, "test")
        openSessions += session
        val controller = MediaController(context, session.sessionToken)
        val playbackInfo = ReflectionHelpers.callConstructor(MediaController.PlaybackInfo::class.java)
        ReflectionHelpers.setField(
            playbackInfo,
            "mPlaybackType",
            if (remote) MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE
            else MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL,
        )
        shadowOf(controller).apply {
            setPackageName(packageName)
            setPlaybackState(
                PlaybackState.Builder()
                    .setState(state, 1_000L, if (state == PlaybackState.STATE_PLAYING) 1f else 0f)
                    .build(),
            )
            setPlaybackInfo(playbackInfo)
            setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "Song")
                    .apply {
                        spotifyId?.let { id ->
                            putString(MediaMetadata.METADATA_KEY_MEDIA_ID, id)
                        }
                    }
                    .build(),
            )
        }
        return controller
    }

    private fun pick(
        sessions: List<MediaController>,
        current: MediaController? = null,
        servers: Following? = null,
    ): MediaController? = bestSession(
        sessions,
        current?.sessionToken,
        SessionStickiness(graceMs = 0L),
        nowMs = 0L,
        servers = servers,
    )

    @Test fun playingLocalPlayerWinsOverRemoteMirror() {
        val remote = controller("remote", PlaybackState.STATE_PLAYING, remote = true)
        val local = controller("local", PlaybackState.STATE_PLAYING)
        assertSame(local, pick(listOf(remote, local)))
    }

    @Test fun playingRemoteMirrorWinsOverPausedLocalPlayer() {
        val local = controller("local", PlaybackState.STATE_PAUSED)
        val remote = controller("remote", PlaybackState.STATE_PLAYING, remote = true)
        assertSame(remote, pick(listOf(local, remote)))
    }

    @Test fun activeCurrentSessionKeepsPriority() {
        val local = controller("local", PlaybackState.STATE_PLAYING)
        val current = controller("current", PlaybackState.STATE_PLAYING, remote = true)
        assertSame(current, pick(listOf(local, current), current = current))
    }

    @Test fun currentSessionIsFallbackWhenNothingPlays() {
        val other = controller("other", PlaybackState.STATE_PAUSED)
        val current = controller("current", PlaybackState.STATE_PAUSED)
        assertSame(current, pick(listOf(other, current), current = current))
    }

    @Test fun serversPassOverOutdatedSpotifySessions() {
        val outdated = controller(
            SPOTIFY,
            PlaybackState.STATE_PLAYING,
            remote = true,
            spotifyId = OLD_TRACK,
        )
        val bridge = controller(
            OWN_PACKAGE,
            PlaybackState.STATE_PLAYING,
            remote = true,
            spotifyId = NEW_TRACK,
        )
        assertSame(bridge, pick(listOf(outdated, bridge), servers = Following(NEW_TRACK)))
    }

    @Test fun serversKeepPausedSpotifyOnTheSameSong() {
        val outdated = controller(SPOTIFY, PlaybackState.STATE_PAUSED, spotifyId = OLD_TRACK)
        val remote = controller("remote", PlaybackState.STATE_PAUSED, remote = true)
        val sameSong = controller(SPOTIFY, PlaybackState.STATE_PAUSED, spotifyId = NEW_TRACK)
        assertSame(
            sameSong,
            pick(listOf(outdated, remote, sameSong), servers = Following(NEW_TRACK)),
        )
    }

    private companion object {
        const val SPOTIFY = "com.spotify.music"
        const val OWN_PACKAGE = "com.tx24.spicyplayer.next.remote"
        const val OLD_TRACK = "aaaaaaaaaaaaaaaaaaaaaa"
        const val NEW_TRACK = "bbbbbbbbbbbbbbbbbbbbbb"
    }
}
