package com.ridelink.app.music

/**
 * The five transport entry points an **external** media controller may reach (SEC-010, ADR-022
 * Amendment A2): the lock screen, the system media controls, a Bluetooth helmet's buttons arriving as
 * media keys, a notification, or any app holding the session token.
 *
 * [MusicCoordinator] is the one implementation in production, and each of these is the same call the
 * in-app transport makes — through `MusicCoordinator`'s sync gate, so a press from outside the app is
 * leader-ordered in synchronised mode (ADR-024 A14) and local otherwise. Nothing else an external
 * controller can ask for exists on this interface: speed, repeat, shuffle, volume, the queue and the
 * media items are the coordinator's and the coexistence owner's alone (ADR-024, ADR-027), and
 * `MusicSessionPlayer` refuses them rather than forwarding them to the real player.
 *
 * The interface exists so that routing can be proved without a real repository or indexer, and so the
 * session player cannot reach anything on [MusicCoordinator] beyond these five.
 */
interface ExternalTransport {
    fun play()

    fun pause()

    fun seek(positionMs: Long)

    fun next()

    fun previous()
}
