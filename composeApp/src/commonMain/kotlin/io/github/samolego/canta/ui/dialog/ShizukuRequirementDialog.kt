package io.github.samolego.canta.ui.dialog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import io.github.samolego.canta.core.CantaHandler
import io.github.samolego.canta.core.CantaPlatform
import io.github.samolego.canta.core.PrivilegeStatus
import io.github.samolego.canta.core.RootAccess
import io.github.samolego.canta.generated.resources.Res
import io.github.samolego.canta.generated.resources.checking_root
import io.github.samolego.canta.generated.resources.close
import io.github.samolego.canta.generated.resources.grant_shizuku_permission_to_canta
import io.github.samolego.canta.generated.resources.install_shizuku
import io.github.samolego.canta.generated.resources.root_denied
import io.github.samolego.canta.generated.resources.root_failed
import io.github.samolego.canta.generated.resources.root_failed_description
import io.github.samolego.canta.generated.resources.root_helper_failed
import io.github.samolego.canta.generated.resources.shizuku_required
import io.github.samolego.canta.generated.resources.shizuku_requirement_description
import io.github.samolego.canta.generated.resources.start_shizuku_service
import io.github.samolego.canta.generated.resources.take_action
import io.github.samolego.canta.generated.resources.try_root_again
import io.github.samolego.canta.generated.resources.use_root_instead
import io.github.samolego.canta.generated.resources.use_shizuku
import io.github.samolego.canta.ui.component.CantaDialog
import io.github.samolego.canta.ui.component.WIDE_DIALOG_WIDTH
import io.github.samolego.canta.ui.theme.GreenOk
import io.github.samolego.canta.ui.theme.Orange
import io.github.samolego.canta.ui.viewmodel.MainDialog
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

private const val SHIZUKU_PLAY_STORE_URL = "https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api"
private const val SHIZUKU_GITHUB_URL = "https://github.com/RikkaApps/Shizuku/releases"

/**
 * Walks the user through the Shizuku setup, or lets them use root access
 * instead ([onTryRoot]). [onClose] with `true` means
 * "request authorization and continue"; `false` means the user dismissed it.
 *
 * Android-only in practice (other targets pick a device instead of using
 * Shizuku), with Android-only steps filled in per target; see the actuals.
 */
@Composable
expect fun ShizukuRequirementDialog(
    setup: MainDialog.ShizukuSetup,
    onTryRoot: () -> Unit,
    onClose: (shouldProceed: Boolean) -> Unit,
    handler: CantaHandler,
    platform: CantaPlatform,
)

/**
 * The shared Shizuku setup UI. [usbRequirementRow] is an Android-only slot
 * rendered first in the requirements list; other targets leave it empty.
 */
@Composable
internal fun ShizukuRequirementDialogContent(
    setup: MainDialog.ShizukuSetup,
    onTryRoot: () -> Unit,
    onClose: (shouldProceed: Boolean) -> Unit,
    handler: CantaHandler,
    platform: CantaPlatform,
    usbRequirementRow: @Composable () -> Unit = {},
) {
    // Re-read on resume: the user fixes these steps in the Shizuku app and comes back.
    var status by remember { mutableStateOf(handler.privilegeStatus) }
    LifecycleResumeEffect(handler) {
        status = handler.privilegeStatus
        onPauseOrDispose {}
    }

    CantaDialog(
        onDismissRequest = { onClose(false) },
        title = stringResource(if (setup.rootLost) Res.string.root_failed else Res.string.shizuku_required),
        widthFraction = WIDE_DIALOG_WIDTH,
        buttons = {
            TextButton(onClick = { onClose(false) }) { Text(stringResource(Res.string.close)) }
            // All the steps below are done then, so none of them offers to continue.
            if (setup.rootLost && status == PrivilegeStatus.ACTIVE) {
                TextButton(onClick = { onClose(true) }) { Text(stringResource(Res.string.use_shizuku)) }
            }
        },
    ) {
        Text(
            text = stringResource(
                if (setup.rootLost) Res.string.root_failed_description else Res.string.shizuku_requirement_description
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 24.dp)
        )
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            usbRequirementRow()
            RequirementItem(
                text = stringResource(Res.string.install_shizuku),
                isCompleted = status != PrivilegeStatus.NOT_AVAILABLE,
                onActionClick = { platform.openUrl(SHIZUKU_PLAY_STORE_URL) },
            )
            RequirementItem(
                text = stringResource(Res.string.start_shizuku_service),
                isCompleted = status == PrivilegeStatus.ACTIVE || status == PrivilegeStatus.NOT_AUTHORIZED,
                onActionClick = { platform.openUrl(SHIZUKU_GITHUB_URL) },
            )
            RequirementItem(
                text = stringResource(Res.string.grant_shizuku_permission_to_canta),
                isCompleted = status == PrivilegeStatus.ACTIVE,
                onActionClick = { onClose(true) },
            )
        }
        if (handler.supportsRoot) RootOption(setup, onTryRoot)
    }
}

/** Offers root access; whether there is any is only known after trying. */
@Composable
private fun RootOption(setup: MainDialog.ShizukuSetup, onTryRoot: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 16.dp)) {
        setup.rootFailure?.let { failure ->
            Text(
                text = stringResource(failure.failureMessage),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
        TextButton(onClick = onTryRoot, enabled = !setup.checkingRoot) {
            if (setup.checkingRoot) {
                CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp).size(16.dp), strokeWidth = 2.dp)
            }
            Text(
                stringResource(
                    when {
                        setup.checkingRoot -> Res.string.checking_root
                        setup.rootLost || setup.rootFailure != null -> Res.string.try_root_again
                        else -> Res.string.use_root_instead
                    }
                )
            )
        }
    }
}

/** What to tell the user when root access couldn't be used. */
internal val RootAccess.failureMessage: StringResource
    get() = when (this) {
        RootAccess.Denied -> Res.string.root_denied
        RootAccess.HelperFailed -> Res.string.root_helper_failed
        RootAccess.Granted -> error("Root access was granted")
    }

@Composable
internal fun RequirementItem(
    text: String,
    isCompleted: Boolean,
    enabled: Boolean = true,
    onActionClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.4f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = if (isCompleted) Icons.Default.Check else Icons.Default.Circle,
            contentDescription = null,
            tint = if (isCompleted) GreenOk else Orange,
            modifier = Modifier.size(16.dp)
        )

        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color =
            if (isCompleted) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.onSurface,
            textDecoration = if (isCompleted) TextDecoration.LineThrough else null,
            modifier = Modifier.weight(1f)
        )

        if (!isCompleted) {
            IconButton(onClick = onActionClick, modifier = Modifier.size(32.dp)) {
                Icon(
                    imageVector = Icons.AutoMirrored.Default.ArrowForward,
                    contentDescription = stringResource(Res.string.take_action),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
