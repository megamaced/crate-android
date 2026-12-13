package com.megamaced.crate.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.megamaced.crate.R
import com.megamaced.crate.data.auth.StoredAccount
import com.nextcloud.android.sso.ImportSsoAccount
import com.nextcloud.android.sso.model.SingleSignOnAccount

/**
 * Lets the user pick an account from the Nextcloud Files app and grant Crate
 * access to it. The returned function opens the picker; [onPicked] receives
 * the account, or null when the user cancelled or the picker failed, in which
 * case the picker has shown its own explanation.
 */
@Composable
fun rememberFilesAppAccountPicker(onPicked: (StoredAccount.FilesApp?) -> Unit): () -> Unit {
    val launcher = rememberLauncherForActivityResult(ImportSsoAccount()) { picked ->
        onPicked(picked?.toStoredAccount())
    }
    return { launcher.launch(null) }
}

private fun SingleSignOnAccount.toStoredAccount(): StoredAccount.FilesApp? {
    val name = name?.takeIf { it.isNotBlank() } ?: return null
    val userId = userId?.takeIf { it.isNotBlank() } ?: return null
    val url = url?.takeIf { it.isNotBlank() } ?: return null
    val type = type?.takeIf { it.isNotBlank() } ?: return null
    return StoredAccount.FilesApp(host = url, accountName = name, userId = userId, accountType = type)
}

/**
 * Asks the user to grant access again when the Nextcloud Files app no longer
 * accepts Crate's grant. [onGranted] takes the account picked and says
 * whether it is the signed-in one.
 */
@Composable
fun FilesAppAccessDialog(
    onGranted: (StoredAccount.FilesApp) -> Boolean,
    onDismiss: () -> Unit,
) {
    var wrongAccount by rememberSaveable { mutableStateOf(false) }
    val pickAccount = rememberFilesAppAccountPicker { account ->
        if (account != null) wrongAccount = !onGranted(account)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.files_access_title)) },
        text = {
            Column {
                Text(stringResource(R.string.files_access_message))
                if (wrongAccount) {
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = stringResource(R.string.files_access_wrong_account),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = pickAccount) { Text(stringResource(R.string.files_access_allow)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.files_access_later)) }
        },
    )
}
