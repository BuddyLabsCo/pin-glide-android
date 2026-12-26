package com.buddylabs.pinglide.ui.pairing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.pairing.PairingEntryState

@Composable
internal fun ReceiverRecoveryConfirmation(
    state: PairingEntryState,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    AlertDialog(
        onDismissRequest = { if (!state.pending) onCancel() },
        title = {
            Text(
                stringResource(R.string.receiver_confirm_title),
                modifier = Modifier.semantics { heading() }
            )
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(stringResource(R.string.pairing_recover_confirm_copy))
                Text(
                    stringResource(
                        R.string.receiver_identifier,
                        state.recoveryReceiverId.orEmpty()
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !state.pending,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(
                    stringResource(
                        if (state.pending) {
                            R.string.receiver_recovering
                        } else {
                            R.string.pairing_recover_confirm
                        }
                    )
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onCancel,
                enabled = !state.pending,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(stringResource(R.string.pairing_cancel))
            }
        }
    )
}
