package com.alpha.showcase.common.ui.settings

import EmailDraft
import PLATFORM_TYPE
import Platform
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Feedback
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.alpha.showcase.common.email as supportEmail
import com.alpha.showcase.common.ui.view.IconItem
import com.alpha.showcase.common.versionCode
import com.alpha.showcase.common.versionName
import getPlatform
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.rememberResourceEnvironment
import org.jetbrains.compose.resources.stringResource
import showcaseapp.composeapp.generated.resources.Res
import showcaseapp.composeapp.generated.resources.app_name
import showcaseapp.composeapp.generated.resources.close
import showcaseapp.composeapp.generated.resources.feedback
import showcaseapp.composeapp.generated.resources.feedback_app_details
import showcaseapp.composeapp.generated.resources.feedback_device_details
import showcaseapp.composeapp.generated.resources.feedback_email_subject
import showcaseapp.composeapp.generated.resources.feedback_email_unavailable

internal enum class FeedbackMode { ShowAddress, ComposeEmail, InAppForm }

internal val Platform.feedbackMode: FeedbackMode
    get() = when {
        isTelevision -> FeedbackMode.ShowAddress
        platform == PLATFORM_TYPE.Android || platform == PLATFORM_TYPE.Ios -> FeedbackMode.ComposeEmail
        else -> FeedbackMode.InAppForm
    }

internal suspend fun Platform.feedbackDraft(environment: ResourceEnvironment): EmailDraft {
    val appName = getString(environment, Res.string.app_name)
    val device = feedbackDeviceInfo()
    val platformName = device?.platform?.takeIf { it.isNotBlank() } ?: platform.platformName
    val app = getString(environment, Res.string.feedback_app_details, appName, versionName, versionCode)
    val details = device?.let {
        getString(environment, Res.string.feedback_device_details, it.platform, it.osVersion, it.model)
    }
    val footer = listOfNotNull("------------------------", app, details)
        .joinToString("\n").replace("\n", "\r\n")
    return EmailDraft(
        recipient = supportEmail,
        subject = getString(environment, Res.string.feedback_email_subject, appName, platformName, versionName),
        body = "\r\n".repeat(4) + footer,
    )
}

@Composable
internal fun FeedbackItem(platform: Platform = getPlatform(), onShowForm: () -> Unit) {
    val mode = platform.feedbackMode
    val environment = rememberResourceEnvironment()
    val scope = rememberCoroutineScope()
    var showAddressDialog by remember { mutableStateOf(false) }
    fun openEmail() {
        scope.launch {
            platform.composeEmail(platform.feedbackDraft(environment)) { showAddressDialog = true }
        }
    }
    val onClick: (() -> Unit)? = when (mode) {
        FeedbackMode.ShowAddress -> null
        FeedbackMode.ComposeEmail -> ::openEmail
        FeedbackMode.InAppForm -> onShowForm
    }
    IconItem(
        icon = Icons.Outlined.Feedback,
        desc = stringResource(Res.string.feedback),
        onClick = onClick,
    ) {
        if (mode == FeedbackMode.ShowAddress) Text(supportEmail)
    }

    if (showAddressDialog) {
        AlertDialog(
            onDismissRequest = { showAddressDialog = false },
            title = { Text(stringResource(Res.string.feedback_email_unavailable)) },
            text = { SelectionContainer { Text(supportEmail) } },
            confirmButton = {
                TextButton(onClick = { showAddressDialog = false }) {
                    Text(stringResource(Res.string.close))
                }
            }
        )
    }
}
