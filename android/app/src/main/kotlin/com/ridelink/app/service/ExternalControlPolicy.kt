package com.ridelink.app.service

import androidx.media3.common.C
import androidx.media3.common.Player

/**
 * Which `Player` commands an external media controller is offered, and where the two derived
 * transport targets land (SEC-010, ADR-022 Amendment A2). Pure: no Android type, no clock, no I/O, so
 * the JVM suite pins it directly and [MusicSessionPlayer] — the one place it is enforced — only reads
 * it.
 *
 * There are three kinds of command and **no fourth**:
 *
 * - [ROUTED]: transport. Each is offered when the real player offers it (a seek needs a seekable item)
 *   and is never executed by the real player: [MusicSessionPlayer] hands it to
 *   `com.ridelink.app.music.ExternalTransport`, the same call an in-app tap makes.
 * - [FORCED]: next/previous, offered whatever the single-item player says. Only the queue owner knows
 *   what "next" means; the real player never holds more than the selected item (ADR-022).
 * - [READS]: what a controller needs to draw itself — current item, timeline, metadata, volume level,
 *   audio attributes, text and tracks. Passed through when the real player offers them.
 *
 * Everything else is **unsupported** and never offered: preparing, speed and pitch, repeat, shuffle,
 * player volume (ADR-027's coexistence gain lives there), device volume, audio attributes, track
 * selection, video surfaces, playlist metadata, media items and the queue, seeking to another media
 * item, and release. Not offering a command is advertisement; the refusal itself is
 * [MusicSessionPlayer] overriding every mutating `Player` method, which the JVM suite proves is
 * exhaustive against the pinned Media3 version.
 */
internal object ExternalControlPolicy {
    val ROUTED: Set<Int> =
        setOf(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_STOP,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD,
        )

    val FORCED: Set<Int> =
        setOf(
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
        )

    val READS: Set<Int> =
        setOf(
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_MEDIA_ITEMS_METADATA,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_GET_AUDIO_ATTRIBUTES,
            Player.COMMAND_GET_VOLUME,
            Player.COMMAND_GET_DEVICE_VOLUME,
            Player.COMMAND_GET_TEXT,
            Player.COMMAND_GET_TRACKS,
        )

    /** Every command a controller may ever be granted: the session's connection grant (ADR-022 A2). */
    val GRANTABLE: Set<Int> = ROUTED + FORCED + READS

    /** Whether [command] is offered now, given whether the real player offers it now. */
    fun isAvailable(
        command: Int,
        realPlayerOffers: (Int) -> Boolean,
    ): Boolean =
        when (command) {
            in FORCED -> true
            in ROUTED, in READS -> realPlayerOffers(command)
            else -> false
        }

    /** Media3's own fast-forward target (`BasePlayer.seekToOffset`): clamped to the item's end when known. */
    fun seekForwardTarget(
        positionMs: Long,
        incrementMs: Long,
        durationMs: Long,
    ): Long {
        val target = positionMs + incrementMs
        val capped = if (durationMs == C.TIME_UNSET) target else minOf(target, durationMs)
        return capped.coerceAtLeast(0)
    }

    /** Media3's own rewind target: never before the start. */
    fun seekBackTarget(
        positionMs: Long,
        incrementMs: Long,
    ): Long = (positionMs - incrementMs).coerceAtLeast(0)
}
