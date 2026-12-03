package com.ridelink.app.service

import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionResult

/**
 * What every controller that connects to the ride's `MediaSession` is granted (SEC-010, ADR-022
 * Amendment A2): [ExternalControlPolicy.GRANTABLE] player commands and **no** session commands. The
 * lock screen, the system media controls, Bluetooth media keys and any app holding the session token
 * all get the same grant — they cannot be told apart reliably, and none of them needs more than
 * transport.
 *
 * This is the second of three layers, none of which relies on the others: [MusicSessionPlayer]
 * offers only what the policy allows (what a controller sees), this grant caps what a controller may
 * ask for (Media3 drops a command outside it before it reaches the player), and [onPlayerCommandRequest]
 * refuses anything outside it again. The enforcement that holds even if both of these were bypassed is
 * [MusicSessionPlayer] overriding every mutating `Player` method.
 */
@UnstableApi
internal object ExternalControllerCallback : MediaSession.Callback {
    private val granted: Player.Commands by lazy {
        val builder = Player.Commands.Builder()
        for (command in ExternalControlPolicy.GRANTABLE) builder.add(command)
        builder.build()
    }

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult =
        MediaSession.ConnectionResult
            .AcceptedResultBuilder(session, controller)
            .setAvailablePlayerCommands(granted)
            .setAvailableSessionCommands(SessionCommands.EMPTY)
            .build()

    // Deprecated in Media3 1.11.0 but still invoked by both MediaSessionStub and MediaSessionLegacyStub
    // (MediaSessionImpl.onPlayerCommandRequestOnHandler, read from the pinned 1.11.0 bytecode), so it
    // is a live layer. If a later Media3 stops calling it, the grant and MusicSessionPlayer still hold.
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onPlayerCommandRequest(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        playerCommand: Int,
    ): Int =
        if (playerCommand in ExternalControlPolicy.GRANTABLE) {
            SessionResult.RESULT_SUCCESS
        } else {
            SessionResult.RESULT_ERROR_PERMISSION_DENIED
        }
}
