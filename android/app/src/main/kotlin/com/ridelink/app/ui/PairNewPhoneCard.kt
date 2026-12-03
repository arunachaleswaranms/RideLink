package com.ridelink.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.ridelink.core.sessionfsm.SessionStatus

/**
 * ADR-030 Amendment A2's explicit pairing mode. Shown only while searching with a trusted phone
 * already stored, because that is the only time an unknown phone is refused by default; with none
 * stored, a first meeting needs no extra step and this never appears.
 */
@Composable
internal fun PairNewPhoneCard(
    open: Boolean,
    onOpen: () -> Unit,
    onCancel: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(RideSpace.lg).semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(RideSpace.sm),
        ) {
            if (open) {
                Text("Pairing mode is on", style = MaterialTheme.typography.titleMedium)
                Text(PAIRING_MODE_OPEN_HINT, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = onCancel) { Text("Cancel") }
            } else {
                Text(PAIRING_MODE_CLOSED_HINT, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = onOpen) { Text("Pair a new phone") }
            }
        }
    }
}

/** Whether [PairNewPhoneCard] belongs on screen: searching, a phone already trusted, no code showing. */
internal fun showsPairNewPhone(
    status: SessionStatus,
    hasTrustedPeer: Boolean,
    pairingPromptShowing: Boolean,
): Boolean = status == SessionStatus.DISCOVERING && hasTrustedPeer && !pairingPromptShowing

internal const val PAIRING_MODE_CLOSED_HINT = "Only your paired phone can connect."
internal const val PAIRING_MODE_OPEN_HINT =
    "Open RideLink on the new phone. Pairing mode closes after one pairing attempt, or in 2 minutes."
