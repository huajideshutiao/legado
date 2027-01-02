package io.legado.app.ui.route

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import io.legado.app.data.entities.BookProgress
import io.legado.app.ui.book.SyncProgressConfirmation
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import legado.ui.generated.resources.Res
import legado.ui.generated.resources.cloud_progress_exceeds_current
import legado.ui.generated.resources.no
import legado.ui.generated.resources.ok
import legado.ui.generated.resources.sync_book_progress_t
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun SyncProgressDialog(
    confirmation: SyncProgressConfirmation,
    onConfirm: (BookProgress) -> Unit,
) {
    val progress = confirmation.pending.collectAsState().value ?: return
    key(progress) {
        AppAlertDialog(
            onDismissRequest = { confirmation.consume(progress) },
            title = stringResource(Res.string.sync_book_progress_t),
            message = stringResource(Res.string.cloud_progress_exceeds_current),
            okButton = AlertButton(
                text = stringResource(Res.string.ok),
                dismissOnClick = false,
            ) {
                if (confirmation.consume(progress)) onConfirm(progress)
            },
            cancelButton = AlertButton(stringResource(Res.string.no)),
        )
    }
}
