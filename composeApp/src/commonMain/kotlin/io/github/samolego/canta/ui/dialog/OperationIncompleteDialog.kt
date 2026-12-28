package io.github.samolego.canta.ui.dialog

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.samolego.canta.generated.resources.Res
import io.github.samolego.canta.generated.resources.close
import io.github.samolego.canta.generated.resources.reinstall_incomplete
import io.github.samolego.canta.generated.resources.success_reinstalled
import io.github.samolego.canta.generated.resources.success_uninstalled
import io.github.samolego.canta.generated.resources.unconfirmed_packages
import io.github.samolego.canta.generated.resources.uninstall_incomplete
import io.github.samolego.canta.ui.component.CantaDialog
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Composable
fun OperationIncompleteDialog(
    succeeded: Int,
    unconfirmedPackages: List<String>,
    isReinstall: Boolean,
    onDismissRequest: () -> Unit,
) {
    CantaDialog(
        onDismissRequest = onDismissRequest,
        title = stringResource(if (isReinstall) Res.string.reinstall_incomplete else Res.string.uninstall_incomplete),
        scrollable = true,
        buttons = {
            TextButton(onClick = onDismissRequest) { Text(stringResource(Res.string.close)) }
        },
    ) {
        if (succeeded > 0) {
            Text(
                text = pluralStringResource(
                    if (isReinstall) Res.plurals.success_reinstalled else Res.plurals.success_uninstalled,
                    succeeded,
                    succeeded,
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(modifier = Modifier.height(16.dp))
        }
        Text(text = stringResource(Res.string.unconfirmed_packages), style = MaterialTheme.typography.bodyMedium)
        Spacer(modifier = Modifier.height(8.dp))
        Text(text = unconfirmedPackages.joinToString("\n"), style = MaterialTheme.typography.bodyMedium)
    }
}
