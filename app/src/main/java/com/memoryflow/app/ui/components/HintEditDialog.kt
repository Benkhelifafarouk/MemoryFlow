package com.memoryflow.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.memoryflow.app.R
import com.memoryflow.app.review.FairQueue

/**
 * Material 3 dialog that adds or edits the two offline hints of one card.
 *
 * Used after a wrong answer in the quiz screen (with the word just missed) and from the
 * weak-word lists on Home and in the deck detail screen. [onSave] receives the two hints
 * already normalized by [FairQueue.normalizeHints]; the caller writes them to SQLite through
 * the Repository so they are available from the next review on.
 */
@Composable
fun HintEditDialog(
    word: String,
    meaning: String,
    initialHint1: String,
    initialHint2: String,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit
) {
    // key(word, meaning) so opening the dialog for another card resets the fields.
    var hint1 by remember(word, meaning) { mutableStateOf(initialHint1) }
    var hint2 by remember(word, meaning) { mutableStateOf(initialHint2) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.hint_edit_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (word.isNotBlank() || meaning.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.hint_edit_word, word, meaning),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    text = stringResource(R.string.hint_edit_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = hint1,
                    onValueChange = { hint1 = it.take(FairQueue.MAX_HINT_LENGTH) },
                    label = { Text(stringResource(R.string.add_hint1)) },
                    supportingText = { Text(stringResource(R.string.add_hint1_hint)) },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = hint2,
                    onValueChange = { hint2 = it.take(FairQueue.MAX_HINT_LENGTH) },
                    label = { Text(stringResource(R.string.add_hint2)) },
                    supportingText = { Text(stringResource(R.string.add_hint2_hint)) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val (clean1, clean2) = FairQueue.normalizeHints(hint1, hint2)
                onSave(clean1, clean2)
            }) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}
