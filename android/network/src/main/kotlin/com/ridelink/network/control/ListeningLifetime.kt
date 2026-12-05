package com.ridelink.network.control

/**
 * One listening lifetime of [ControlSessionManager] — from `startListening` until End Session retires it — and
 * the fence that makes **ending it** and **registering session-owned work in it** mutually exclusive (STATUS §4
 * problem 167, ADR-031 Amendment A1).
 *
 * ADR-031 §1 latched the lifetime at End Session, and [ControlSessionManager.promote] re-proved that latch once,
 * under `stateLock` — a coroutine `Mutex` that `beginShutdown` never takes, so the two did interleave. Nothing
 * re-proved it afterwards either: a promotion that had already decided could publish a pairing prompt, launch a
 * read loop, start a keepalive and activate a session **after** End Session had stopped and cancelled
 * everything it could see. `shutdown()` then joined that late keepalive (a 6–8 s delay in production, a hang in
 * a test whose clock barely moves), and a late clock-sync loop — which has no exit of its own — would have held
 * it for ever.
 *
 * The rule this type enforces: **every session-owned registration runs inside [ifLive], and End Session's first
 * act is [retire].** Both hold this object's monitor, so a registration either completes before the lifetime
 * ends — and End Session, which reads the manager's fields after [retire], sees and cancels everything it
 * created — or never runs at all. Nothing inside [ifLive] may suspend, block, or write to the network: it
 * assigns fields, launches coroutines and emits events, nothing more, so End Session never waits on it.
 *
 * **The captured reference is the ownership token** (CLAUDE.md rule 21). A candidate takes the lifetime that is
 * current when its handling begins — the accept loop's own, or the one a dial or reconnect ladder was started
 * in — and carries it to its promotion. A promotion that resumes after `startListening` has begun a *new*
 * lifetime therefore still names the old, retired one, and cannot take the new lifetime's slot: the boolean this
 * replaced was reset by `startListening`, which is exactly when a stale promotion would have read it as live.
 */
internal class ListeningLifetime {
    private var retired = false

    val isRetired: Boolean
        @Synchronized get() = retired

    /** End Session's latch. Idempotent; true only for the call that retired it. */
    @Synchronized
    fun retire(): Boolean {
        val first = !retired
        retired = true
        return first
    }

    /**
     * Runs [register] only while this lifetime is live, atomically with respect to [retire], and returns its
     * result — or null, having run nothing, once the lifetime has ended. [register] must not suspend, block or
     * write: End Session waits for it.
     */
    @Synchronized
    fun <T> ifLive(register: () -> T): T? = if (retired) null else register()
}

/**
 * Where a promotion, an activation or a reconnect is — a test seam ([ControlSessionManager.lifecycleProbe]) for
 * STATUS §4 problem 167's deterministic regressions, which hold a promotion at exactly these points while End
 * Session runs. Null in production. The probe runs on the promoting thread and may block it; the points marked
 * *inside the fence* run under [ListeningLifetime.ifLive], so End Session waits for them.
 */
internal enum class LifecycleProbe {
    /** In `promote`, past its entry check, before the slot decision. */
    PROMOTION_ENTERED,

    /** The slot has been taken; nothing session-owned registered yet. */
    PROMOTION_DECIDED,

    /** Inside the fence, about to launch the read loop and the keepalive. */
    PROMOTION_REGISTERING,

    /** Inside the fence, the authenticated record installed; `Connected` and the clock loop not yet. */
    ACTIVATION_INSTALLED,

    /** Inside the fence, a reconnect ladder about to start. */
    RECONNECT_ADMITTED,

    /**
     * A local pairing decision about to be applied — before its pin can be written, outside every fence
     * (the pairing-completion ownership regressions, ADR-031 Amendment A2).
     */
    PAIRING_DECISION,

    /**
     * The initiator's `PAIR_REQUEST` about to be written — after its prompt is published, outside every fence
     * (STATUS §4 problem 175's ordering regression).
     */
    PAIR_REQUEST_WRITE,
}
