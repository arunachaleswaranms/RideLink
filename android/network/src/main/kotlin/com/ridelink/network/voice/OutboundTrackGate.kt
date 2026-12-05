package com.ridelink.network.voice

import com.ridelink.core.voice.VoiceEngine

/**
 * STATUS §4 problem 164 (ADR-021 Amendment A10): **a local action that stops transmission never waits on the
 * network.** [VoiceController]'s single consumer performs every `VOICE_*` send itself, so while one write is
 * parked on a peer that stopped reading, nothing queued behind it runs — and a PTT release or a Mute used to be
 * queued behind it, leaving the outbound track enabled until PROTOCOL §1's keepalive ended the link.
 *
 * This is the one owner of writes to the outbound track's enabled state ([VoiceEngine.setMicrophoneMuted]).
 * Every write is serialised by [lock] and computes its value **at the moment of writing**: the writer's own
 * decision, unless [gateClosed] — the intercom gate projected over every intercom input already offered,
 * which only a stop can close — says this side must not transmit. A stop's producer calls [silenceIfClosed]
 * on its own stack, before the consumer is even rung, and that is all it can do: opening the gate stays the
 * consumer's ([write]), behind the negotiation table, so a press is exactly as it was and only a stop got
 * faster. Nothing here touches the capture device (rule 17). Extracted from [VoiceController] for the same
 * reason `ControlKeepalive` was from `ControlSessionManager`: detekt's function ceiling, not raised.
 *
 * Lock order: [lock] may take the controller's mailbox lock (inside [gateClosed]), never the reverse; the
 * engine is called with [lock] held and the mailbox lock **not** held, because the engine's WebRTC callbacks
 * reach the controller's mailbox from the signalling thread a track write blocks on.
 */
internal class OutboundTrackGate(
    private val engine: VoiceEngine,
    private val gateClosed: () -> Boolean,
) {
    private val lock = Any()

    /** Guarded by [lock]. The outbound track may be enabled right now — an engine start enables it. */
    private var mayTransmit = false

    /**
     * Guarded by [lock]. The track was last written with something other than the consumer's own decision —
     * silenced by a stop's producer, or held silent against an enable the projection had already overtaken.
     */
    private var overridden = false

    /**
     * Whether the consumer must re-assert its decision after its next intercom input — which is what keeps a
     * press whose release the mailbox coalesced away (leaving the table's `micMuted` unchanged, so no
     * `SetMicrophoneMuted` action) from being lost.
     */
    val isOverridden: Boolean get() = synchronized(lock) { overridden }

    /** The engine is about to (re)build a track, which it enables: from here a stop must silence it. */
    fun engineStarting() {
        synchronized(lock) { mayTransmit = true }
    }

    /** The engine is about to dispose the track: no write may follow, from any thread. */
    fun trackReleasing() {
        synchronized(lock) {
            mayTransmit = false
            overridden = false
        }
    }

    /** A stop's producer: silences a possibly-live track whose gate the projection has closed. Never enables. */
    fun silenceIfClosed() {
        synchronized(lock) {
            if (!mayTransmit || !gateClosed()) return
            engine.setMicrophoneMuted(true)
            mayTransmit = false
            overridden = true
        }
    }

    /**
     * The consumer's write. [decisionMuted] is its own decision; silence wins if the projected gate is closed —
     * before the engine call, and again after it, because a stop offered while the call ran (on another thread,
     * which then waits for [lock], or re-entrantly on this one) must not be left behind an enable.
     */
    fun write(decisionMuted: Boolean) {
        synchronized(lock) {
            var muted = decisionMuted || gateClosed()
            if (!muted) mayTransmit = true
            engine.setMicrophoneMuted(muted)
            if (!muted && gateClosed()) {
                engine.setMicrophoneMuted(true)
                muted = true
            }
            mayTransmit = !muted
            overridden = muted != decisionMuted
        }
    }
}
