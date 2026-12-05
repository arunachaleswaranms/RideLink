package com.ridelink.core.security

import com.ridelink.core.model.PeerId
import com.ridelink.core.model.SpkiHash

/**
 * Where [TrustedPeer] records live between rides (PROTOCOL §4.5, ADR-012).
 *
 * The interface is in the domain layer and the storage is not, so the pin logic can be exhausted
 * by a laptop test without a device, a file system or a keystore anywhere in the picture.
 *
 * **Nothing stored through this interface is a secret.** A trusted-peer record is a `peer_id`, an
 * `identity_spki_sha256`, a display name and two timestamps — the SPKI hash is a digest of a
 * *public* key, and the peer hands its certificate to anyone who opens a TLS connection to it.
 * What must stay secret is the private key, and that never comes near here: it lives in Android
 * Keystore / the iOS Keychain and is never serialised at all. So an implementation needs
 * *integrity* (an attacker who can rewrite the pin can substitute an identity) rather than
 * confidentiality, and app-private storage supplies it.
 *
 * Implementations must be safe to call from multiple coroutines/threads.
 */
interface TrustedPeerStore {
    /** The pin lookup PROTOCOL §4.1 specifies: by the `peer_id` the peer claimed in HELLO. */
    fun byPeerId(peerId: PeerId): TrustedPeer?

    /** Lookup by identity. Used to answer "have we met this key before, under any name?". */
    fun bySpki(identitySpkiSha256: SpkiHash): TrustedPeer?

    fun all(): List<TrustedPeer>

    /**
     * Records a peer as trusted after a successful SAS confirmation, or refreshes `last_seen_at`
     * on an existing one.
     *
     * Implementations must **not** silently overwrite a stored `identity_spki_sha256` with a
     * different one for the same `peer_id`: that is precisely the "auto re-pair" ADR-012 forbids,
     * and it would turn a `pin_mismatch` into a silent identity substitution. Changing a pin
     * requires [forget] first, which is a user action.
     */
    fun remember(peer: TrustedPeer)

    /**
     * Refreshes `last_seen_at` on the record that **still** pins [identitySpkiSha256] for [peerId],
     * and does nothing otherwise. Never creates a record: a refresh that arrives after the user forgot
     * the peer — an event still queued, a callback still in flight — must not bring the pin back
     * (SEC-007). Returns whether a record was refreshed. A failure to persist a timestamp is not
     * reported: it changes nothing about trust.
     */
    fun touch(
        peerId: PeerId,
        identitySpkiSha256: SpkiHash,
        lastSeenAtEpochSeconds: Long,
    ): Boolean

    /**
     * The explicit user action that makes a re-pair (and a fresh SAS on both screens) possible, and
     * SEC-007's revocation.
     *
     * Removes **only** [peerId]'s record: never another peer's, and never anything that is not a
     * trusted-peer record (the identity key, the local `peer_id`, the library and settings live
     * elsewhere and are not reachable from here). An unknown [peerId] is [ForgetOutcome.NOT_STORED],
     * never an error.
     *
     * The record is removed from what this process trusts **first and unconditionally** — from the
     * moment this returns, [byPeerId] no longer answers it, whatever happens to the file. Only then is
     * the removal persisted, and the outcome says which of three things is true. [ForgetOutcome.NOT_PERSISTED]
     * means the record may be read back after a restart; calling [forget] again retries the write even
     * though the record is no longer in memory. Nothing is thrown: a forget that did not reach storage is
     * reported, never mistaken for success (ADR-012 Amendment A4; Amendment A10 reconciles it with
     * Amendment A1's Forget, which is offered only in `IDLE`). Production code reaches this only through
     * `ControlSessionManager.trustGate`, which serialises it with the trust gate (ADR-012 Amendment A1).
     */
    fun forget(peerId: PeerId): ForgetOutcome
}

/** What [TrustedPeerStore.forget] achieved (SEC-007). Never reported to the user as success unless [FORGOTTEN]. */
enum class ForgetOutcome {
    /** Removed from memory, and storage no longer holds it. */
    FORGOTTEN,

    /** Nothing was stored for that `peer_id`, in memory or in storage. */
    NOT_STORED,

    /** Removed from memory for this process, but storage could not be rewritten. Retry. */
    NOT_PERSISTED,
}

/** Thrown when [TrustedPeerStore.remember] would change a stored pin without an explicit [TrustedPeerStore.forget]. */
class PinReplacementRefusedException(
    peerId: PeerId,
) : IllegalStateException(
        "refusing to replace the stored identity for $peerId; forget the peer and pair again (ADR-012)",
    )

/**
 * A [TrustedPeerStore] with no persistence. The default until a platform store is wired in, and
 * the one every unit test uses.
 *
 * Being in-memory is not a security shortcut — see the interface's note on why these records are
 * not secret — it simply means trust does not survive a process restart, which a test wants and a
 * ride does not.
 */
class InMemoryTrustedPeerStore(
    initial: List<TrustedPeer> = emptyList(),
) : TrustedPeerStore {
    private val lock = Any()
    private val peers = LinkedHashMap<String, TrustedPeer>()

    init {
        initial.forEach { peers[it.peerId.value] = it }
    }

    override fun byPeerId(peerId: PeerId): TrustedPeer? = synchronized(lock) { peers[peerId.value] }

    override fun bySpki(identitySpkiSha256: SpkiHash): TrustedPeer? =
        synchronized(lock) { peers.values.firstOrNull { it.identitySpkiSha256 == identitySpkiSha256 } }

    override fun all(): List<TrustedPeer> = synchronized(lock) { peers.values.toList() }

    override fun remember(peer: TrustedPeer) {
        synchronized(lock) {
            val existing = peers[peer.peerId.value]
            if (existing != null && existing.identitySpkiSha256 != peer.identitySpkiSha256) {
                throw PinReplacementRefusedException(peer.peerId)
            }
            peers[peer.peerId.value] = peer
        }
    }

    override fun touch(
        peerId: PeerId,
        identitySpkiSha256: SpkiHash,
        lastSeenAtEpochSeconds: Long,
    ): Boolean =
        synchronized(lock) {
            val existing = peers[peerId.value]?.takeIf { it.identitySpkiSha256 == identitySpkiSha256 } ?: return false
            peers[peerId.value] = existing.copy(lastSeenAtEpochSeconds = lastSeenAtEpochSeconds)
            true
        }

    override fun forget(peerId: PeerId): ForgetOutcome =
        synchronized(lock) { if (peers.remove(peerId.value) != null) ForgetOutcome.FORGOTTEN else ForgetOutcome.NOT_STORED }
}
