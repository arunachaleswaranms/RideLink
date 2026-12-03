package com.ridelink.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import com.ridelink.app.session.ForgetPeerResult
import com.ridelink.core.security.ForgetPeerPolicy
import com.ridelink.core.security.TrustedPeer
import com.ridelink.core.sessionfsm.SessionStatus

/**
 * The *Paired phones* list and its *Forget* control (STATUS §4 problem 126, SEC-007; ADR-012 Amendments A1, A4 and
 * A10).
 *
 * Forgetting is the only recovery ADR-012 allows from a changed identity key, so it is a deliberate,
 * confirmed action: the dialog says that the next connection asks for the six-digit code again, and
 * that nothing else on this phone changes. The button is disabled — with the reason shown — outside
 * `IDLE`, from the same policy the coordinator enforces; the coordinator would refuse it anyway.
 *
 * Each row shows the name the other phone reported when it paired (already sanitised, SEC-009, and never a verified
 * identity) and the pinned identity redacted to 6 hex (ARCHITECTURE §11), which is enough to tell two records apart
 * and far too little to identify a device.
 *
 * A forget that did not reach storage is **never** reported as done (SEC-007): the phone is untrusted for now and has
 * left the list, so [unsaved] keeps it on screen — with the message that it may be trusted again after a restart, and
 * Try again — until a retry is saved. The caller holds [unsaved] so that the message outlives the last listed phone.
 */
@Composable
internal fun PairedPhonesSection(
    peers: List<TrustedPeer>,
    status: SessionStatus,
    unsaved: TrustedPeer?,
    onUnsavedChange: (TrustedPeer?) -> Unit,
    onForget: (TrustedPeer) -> ForgetPeerResult,
) {
    if (peers.isEmpty() && unsaved == null) return
    // The peer_id of the row being confirmed. Survives rotation; the record itself is re-read from
    // [peers], so a dialog can never act on a phone that is no longer in the list.
    var confirming by rememberSaveable { mutableStateOf<String?>(null) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    val unavailable = forgetPeerUnavailableHint(status)

    fun forget(peer: TrustedPeer) {
        val result = onForget(peer)
        message = forgetPeerResultLabel(result).takeIf { result != ForgetPeerResult.NOT_PERSISTED }
        when (result) {
            ForgetPeerResult.NOT_PERSISTED -> onUnsavedChange(peer)
            ForgetPeerResult.FORGOTTEN, ForgetPeerResult.NOT_STORED -> if (unsaved?.peerId == peer.peerId) onUnsavedChange(null)
            ForgetPeerResult.REFUSED_SESSION_ACTIVE -> Unit
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(RideSpace.sm)) {
        if (peers.isNotEmpty()) {
            NavigationGroup {
                peers.forEach { peer ->
                    PairedPhoneRow(peer, enabled = unavailable == null) {
                        message = null
                        confirming = peer.peerId.value
                    }
                }
            }
        }
        unsaved?.let { phone ->
            Column(
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(RideSpace.xs),
            ) {
                Text(
                    "${reportedName(phone)}: ${forgetPeerResultLabel(ForgetPeerResult.NOT_PERSISTED)}",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(onClick = { forget(phone) }, enabled = unavailable == null) { Text("Try again") }
            }
        }
        (message ?: unavailable)?.let { text ->
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    val target = peers.firstOrNull { it.peerId.value == confirming }
    if (target != null) {
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text("Forget ${reportedName(target)}?") },
            text = { Text(forgetPeerConfirmation(reportedName(target))) },
            confirmButton = {
                TextButton(onClick = {
                    confirming = null
                    forget(target)
                }) { Text("Forget phone") }
            },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PairedPhoneRow(
    peer: TrustedPeer,
    enabled: Boolean,
    onForget: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = RideSpace.touch + RideSpace.sm)
            .padding(horizontal = RideSpace.lg, vertical = RideSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RideSpace.lg),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                reportedName(peer),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clipToBounds(),
            )
            Text(
                peer.identitySpkiSha256.toString(),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onForget, enabled = enabled) { Text("Forget") }
    }
}

/**
 * Why *Forget* is disabled in [status], or null when it is offered (STATUS §4 problem 126). Reads the
 * same [ForgetPeerPolicy] the coordinator enforces, so the button and the refusal cannot disagree.
 */
internal fun forgetPeerUnavailableHint(status: SessionStatus): String? =
    when {
        ForgetPeerPolicy.permits(status) -> null
        status == SessionStatus.DISCOVERING -> "Tap Stop searching first, then forget the phone."
        status == SessionStatus.PAIRING || status == SessionStatus.CONNECTING ->
            "Finish or cancel the code check first, then end the session to forget the phone."
        status == SessionStatus.ENDING -> "Closing the connection…"
        else -> "End the session first, then forget the phone."
    }

/** The confirmation dialog's body: what forgetting does, and what it deliberately leaves alone. */
internal fun forgetPeerConfirmation(name: String): String =
    "This phone will stop trusting $name. The next time the two phones connect, both screens will " +
        "show a six-digit code that you must compare and confirm again. Forget this phone on the " +
        "other phone too. This phone's own identity, your music and your settings are not changed."

/** What a forget's result tells the user; null when the list itself already says it. Never "done" unless it was. */
internal fun forgetPeerResultLabel(result: ForgetPeerResult): String? =
    when (result) {
        ForgetPeerResult.FORGOTTEN -> null
        ForgetPeerResult.NOT_STORED -> "That phone was already forgotten."
        ForgetPeerResult.NOT_PERSISTED ->
            "This phone no longer trusts it for now, but RideLink could not save the change, so it may be " +
                "trusted again after RideLink restarts. Try again."
        ForgetPeerResult.REFUSED_SESSION_ACTIVE -> "End the session first, then forget the phone."
    }

/** A stored name is the other phone's own claim, never a verified identity (SEC-009). Empty becomes a neutral label. */
internal fun reportedName(phone: TrustedPeer): String = phone.displayName.ifEmpty { "Unnamed phone" }

/** SEC-009: how the pairing card names the other phone — as a report, never as a verified identity. */
internal fun reportedNameLabel(name: String): String =
    if (name.isEmpty()) "The other phone did not report a name" else "Name reported by the other phone: $name"
