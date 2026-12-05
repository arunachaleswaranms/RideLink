package com.ridelink.data.trustedpeers

import com.ridelink.core.model.PeerId
import com.ridelink.core.model.SpkiHash
import com.ridelink.core.security.ForgetOutcome
import com.ridelink.core.security.PinReplacementRefusedException
import com.ridelink.core.security.TrustedPeer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Trust that survives a reboot (PROTOCOL §4.5, ADR-012).
 *
 * The interesting failures here are not "does it round-trip" but what happens when the file is
 * wrong: a corrupted store must cost a re-pair, not a crash at launch, and a stored pin must never
 * be replaced by anything short of an explicit forget.
 */
class TrustedPeerPersistenceTest {
    @TempDir
    lateinit var directory: File

    private val alice = PeerId("aaaaaaaaaaaaaaaa")
    private val bob = PeerId("bbbbbbbbbbbbbbbb")
    private val aliceSpki = SpkiHash("sha256:" + "11".repeat(32))
    private val otherSpki = SpkiHash("sha256:" + "22".repeat(32))

    private fun store() = FileTrustedPeerStore(File(directory, "trusted_peers.json"))

    private fun peer(
        peerId: PeerId = alice,
        spki: SpkiHash = aliceSpki,
        lastSeen: Long = 100,
    ) = TrustedPeer(peerId, spki, "Rider", 50, lastSeen)

    @Test
    fun `a remembered peer survives a new store instance`() {
        store().remember(peer())

        val reloaded = assertNotNull(store().byPeerId(alice), "trust must outlive the process")
        assertEquals(aliceSpki, reloaded.identitySpkiSha256)
        assertEquals("Rider", reloaded.displayName)
        assertEquals(50, reloaded.pairedAtEpochSeconds)
    }

    @Test
    fun `lookup by SPKI finds the same record as lookup by peer id`() {
        store().remember(peer())
        assertEquals(store().byPeerId(alice), store().bySpki(aliceSpki))
        assertNull(store().bySpki(otherSpki))
    }

    @Test
    fun `last_seen_at can be refreshed but the pin cannot be replaced`() {
        val store = store()
        store.remember(peer(lastSeen = 100))
        store.remember(peer(lastSeen = 999)) // same key: a refresh, allowed
        assertEquals(999, assertNotNull(store.byPeerId(alice)).lastSeenAtEpochSeconds)

        // ADR-012: a different key under the same peer_id is a new identity, and adopting it
        // silently is exactly the "auto re-pair" the design forbids.
        assertFailsWith<PinReplacementRefusedException> { store.remember(peer(spki = otherSpki)) }
        assertEquals(aliceSpki, assertNotNull(store.byPeerId(alice)).identitySpkiSha256)
    }

    @Test
    fun `forgetting a peer is what makes re-pairing possible`() {
        val store = store()
        store.remember(peer())
        store.forget(alice)
        assertNull(store.byPeerId(alice))

        store.remember(peer(spki = otherSpki)) // now allowed — the user asked for it
        assertEquals(otherSpki, assertNotNull(store.byPeerId(alice)).identitySpkiSha256)
    }

    /**
     * STATUS §4 problem 126: *Forget peer* removes the selected record and nothing else — not the
     * other phone's record, and not the durable `peer_id` that sits in the same directory (the
     * identity key itself lives in Android Keystore, which this store cannot reach at all).
     */
    @Test
    fun `forgetting one peer removes only that record and leaves the rest of the directory alone`() {
        val peerIdFile = File(directory, "peer_id")
        val localPeerId = LocalPeerIdStore(peerIdFile).loadOrCreate()
        val peerIdBytes = peerIdFile.readBytes()
        val store = store()
        store.remember(peer())
        store.remember(peer(peerId = bob, spki = otherSpki))

        store.forget(alice)

        val reloaded = store()
        assertNull(reloaded.byPeerId(alice), "the forgotten pin must not come back after a restart")
        assertEquals(otherSpki, assertNotNull(reloaded.byPeerId(bob)).identitySpkiSha256, "the other phone stays trusted")
        assertEquals(1, reloaded.all().size)
        assertTrue(peerIdBytes.contentEquals(peerIdFile.readBytes()), "this phone's peer_id is not touched")
        assertEquals(localPeerId, LocalPeerIdStore(peerIdFile).loadOrCreate())
        assertEquals(setOf("peer_id", "trusted_peers.json"), directory.listFiles()!!.map { it.name }.toSet())

        store.forget(PeerId("cccccccccccccccc")) // unknown: a no-op, never an error
        assertEquals(1, store().all().size)
    }

    @Test
    fun `a corrupt store reads as empty rather than crashing at launch`() {
        val file = File(directory, "trusted_peers.json")
        file.writeText("{ this is not json")
        // Losing trust costs a re-pair with a fresh SAS, which is safe. Throwing here would brick
        // the app over a damaged file — a far worse outcome than a prompt.
        assertTrue(FileTrustedPeerStore(file).all().isEmpty())
    }

    @Test
    fun `a record with a malformed identifier is dropped, not adopted`() {
        val file = File(directory, "trusted_peers.json")
        file.writeText(
            """
            [
              {"peerId":"NOTHEX","identitySpkiSha256":"${aliceSpki.value}","displayName":"x",
               "pairedAtEpochSeconds":1,"lastSeenAtEpochSeconds":2},
              {"peerId":"${bob.value}","identitySpkiSha256":"sha256:TOO-SHORT","displayName":"x",
               "pairedAtEpochSeconds":1,"lastSeenAtEpochSeconds":2},
              {"peerId":"${alice.value}","identitySpkiSha256":"${aliceSpki.value}","displayName":"ok",
               "pairedAtEpochSeconds":1,"lastSeenAtEpochSeconds":2}
            ]
            """.trimIndent(),
        )
        val loaded = FileTrustedPeerStore(file).all()
        assertEquals(1, loaded.size, "only the well-formed record may survive: $loaded")
        assertEquals(alice, loaded.single().peerId)
    }

    @Test
    fun `writes are atomic so a crash cannot leave a half-written pin`() {
        val file = File(directory, "trusted_peers.json")
        val store = FileTrustedPeerStore(file)
        store.remember(peer())
        store.remember(peer(peerId = bob, spki = otherSpki))

        assertEquals(2, FileTrustedPeerStore(file).all().size)
        assertTrue(
            directory.listFiles()!!.none { it.name.endsWith(".tmp") },
            "the temporary file must not be left behind",
        )
    }

    @Test
    fun `the local peer id is generated once and then stable`() {
        val file = File(directory, "peer_id")
        val first = LocalPeerIdStore(file).loadOrCreate()
        val second = LocalPeerIdStore(file).loadOrCreate()
        assertEquals(first, second, "peer_id is durable (PROTOCOL §2) — regenerating it would unpair the device")
        assertTrue(Regex("^[0-9a-f]{16}$").matches(first.value))
    }

    @Test
    fun `a corrupt peer id file is regenerated rather than adopted`() {
        val file = File(directory, "peer_id")
        file.writeText("not-a-peer-id")
        val regenerated = LocalPeerIdStore(file).loadOrCreate()
        assertTrue(Regex("^[0-9a-f]{16}$").matches(regenerated.value))
        assertEquals(regenerated, LocalPeerIdStore(file).loadOrCreate(), "and then it is stable")
    }

    // ---- SEC-007: revocation ----------------------------------------------------------------------

    private val carol = PeerId("cccccccccccccccc")
    private val carolSpki = SpkiHash("sha256:" + "33".repeat(32))

    @Test
    fun `forgetting one phone keeps every other paired phone, across a restart`() {
        val store = store()
        store.remember(peer())
        store.remember(peer(peerId = carol, spki = carolSpki))

        assertEquals(ForgetOutcome.FORGOTTEN, store.forget(alice))

        assertNull(store.byPeerId(alice))
        val reloaded = store()
        assertNull(reloaded.byPeerId(alice), "a forgotten pin must not come back after a restart")
        assertEquals(carolSpki, assertNotNull(reloaded.byPeerId(carol)).identitySpkiSha256, "the other record is untouched")
    }

    @Test
    fun `forgetting the last phone leaves an empty store, which is first-meeting behaviour`() {
        val store = store()
        store.remember(peer())
        assertEquals(ForgetOutcome.FORGOTTEN, store.forget(alice))
        assertTrue(store.all().isEmpty())
        assertTrue(store().all().isEmpty())
        assertEquals(ForgetOutcome.NOT_STORED, store.forget(alice), "a second forget has nothing to do")
    }

    @Test
    fun `a forget that cannot be written is reported, revokes for this process, and succeeds on retry`() {
        val store = store()
        store.remember(peer())
        store.remember(peer(peerId = carol, spki = carolSpki))

        assertTrue(directory.setWritable(false), "test setup: make the store's directory read-only")
        try {
            assertEquals(ForgetOutcome.NOT_PERSISTED, store.forget(alice), "a failed write must never read as success")
            assertNull(store.byPeerId(alice), "revoked for this process regardless of the file")
            assertNotNull(store().byPeerId(alice), "honestly: the file still names it, so a restart would trust it")
        } finally {
            directory.setWritable(true)
        }

        assertEquals(ForgetOutcome.FORGOTTEN, store.forget(alice), "the retry writes even though memory already forgot it")
        assertNull(store().byPeerId(alice))
        assertNotNull(store().byPeerId(carol))
    }

    @Test
    fun `a refresh never brings a forgotten pin back`() {
        val store = store()
        store.remember(peer(lastSeen = 100))
        assertTrue(store.touch(alice, aliceSpki, 200), "a live record is refreshed")
        assertEquals(200, assertNotNull(store.byPeerId(alice)).lastSeenAtEpochSeconds)

        store.forget(alice)
        // A PairingSucceeded or reconnect callback that was already queued when the user tapped Forget.
        assertFalse(store.touch(alice, aliceSpki, 300))
        assertNull(store.byPeerId(alice))
        assertNull(store().byPeerId(alice))
    }

    @Test
    fun `a refresh for a different key changes nothing`() {
        val store = store()
        store.remember(peer(lastSeen = 100))
        assertFalse(store.touch(alice, otherSpki, 999))
        assertEquals(100, assertNotNull(store.byPeerId(alice)).lastSeenAtEpochSeconds)
        assertEquals(aliceSpki, assertNotNull(store.byPeerId(alice)).identitySpkiSha256, "touch is never a pin replacement")
    }

    @Test
    fun `after a forget the same peer id may pair again with a new key, which is the recovery path`() {
        val store = store()
        store.remember(peer())
        assertFailsWith<PinReplacementRefusedException> { store.remember(peer(spki = otherSpki)) }
        assertEquals(ForgetOutcome.FORGOTTEN, store.forget(alice))
        store.remember(peer(spki = otherSpki))
        assertEquals(otherSpki, assertNotNull(store().byPeerId(alice)).identitySpkiSha256)
    }

    // ---- SEC-009: a stored name is shown by the same rule as a fresh one ---------------------------

    @Test
    fun `a display name stored before SEC-009 is sanitised when read`() {
        val file = File(directory, "trusted_peers.json")
        // JSON escapes, as a file written before SEC-009 would hold them.
        val hostile = "\\u202eenohP\\nVerified \\u200b" + "x".repeat(200)
        file.writeText(
            """
            [{"peerId":"${alice.value}","identitySpkiSha256":"${aliceSpki.value}","displayName":"$hostile",
              "pairedAtEpochSeconds":1,"lastSeenAtEpochSeconds":2}]
            """.trimIndent(),
        )
        val name = assertNotNull(FileTrustedPeerStore(file).byPeerId(alice)).displayName
        assertFalse(name.any { it == '\n' || it == '\u202e' || it == '\u200b' }, "controls survived: $name")
        assertTrue(name.codePointCount(0, name.length) <= 64)
        assertTrue(name.startsWith("enohP Verified "), name)
    }

    @Test
    fun `a display name is sanitised before it is written`() {
        val store = store()
        store.remember(TrustedPeer(alice, aliceSpki, "Line one\nLine two\u2066", 50, 100))
        assertEquals("Line one Line two", assertNotNull(store().byPeerId(alice)).displayName)
    }
}
