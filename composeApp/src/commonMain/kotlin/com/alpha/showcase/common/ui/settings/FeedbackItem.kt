package com.alpha.showcase.common.ui.settings

import EmailDraft
import FeedbackDeviceInfo
import PLATFORM_TYPE
import Platform
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Feedback
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.alpha.showcase.common.email as supportEmail
import com.alpha.showcase.common.ui.view.IconItem
import com.alpha.showcase.common.versionCode
import com.alpha.showcase.common.versionName
import getPlatform
import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.rememberResourceEnvironment
import org.jetbrains.compose.resources.stringResource
import showcaseapp.composeapp.generated.resources.Res
import showcaseapp.composeapp.generated.resources.app_name
import showcaseapp.composeapp.generated.resources.feedback
import showcaseapp.composeapp.generated.resources.feedback_app_details
import showcaseapp.composeapp.generated.resources.feedback_device_details
import showcaseapp.composeapp.generated.resources.feedback_email_subject

internal enum class FeedbackMode { ShowAddress, ComposeEmail, InAppForm }

internal val Platform.feedbackMode: FeedbackMode
    get() = when {
        isTelevision -> FeedbackMode.ShowAddress
        platform == PLATFORM_TYPE.Android || platform == PLATFORM_TYPE.Ios -> FeedbackMode.ComposeEmail
        else -> FeedbackMode.InAppForm
    }

internal data class FeedbackEmailTemplate(
    val subject: String,
    val appVersion: String,
    val device: FeedbackDeviceInfo?,
    val emailFooter: String,
) {
    fun draft(message: String, subject: String = this.subject): EmailDraft {
        val body = "$message\n\n------------------------\n$emailFooter"
        return EmailDraft(
            recipient = supportEmail,
            subject = subject.lineSequence().joinToString(" "),
            body = body.lineSequence().joinToString("\r\n"),
        )
    }
}

internal suspend fun Platform.feedbackTemplate(environment: ResourceEnvironment): FeedbackEmailTemplate {
    val appName = getString(environment, Res.string.app_name)
    val appVersion = "$appName $versionName ($versionCode)"
    val device = feedbackDeviceInfo()?.let {
        it.copy(platform = it.platform.ifBlank { platform.platformName })
    }
    val platformName = device?.platform ?: platform.platformName
    val app = getString(environment, Res.string.feedback_app_details, appVersion)
    val details = device?.let {
        getString(environment, Res.string.feedback_device_details, platformName, it.osVersion, it.model)
    }
    return FeedbackEmailTemplate(
        subject = getString(environment, Res.string.feedback_email_subject, appName, platformName, versionName),
        appVersion = appVersion,
        device = device,
        emailFooter = listOfNotNull(app, details).joinToString("\n"),
    )
}

@Composable
internal fun FeedbackItem(platform: Platform = getPlatform(), onShowForm: () -> Unit) {
    val mode = platform.feedbackMode
    var showEditor by rememberSaveable { mutableStateOf(false) }
    val onClick: (() -> Unit)? = when (mode) {
        FeedbackMode.ShowAddress -> null
        FeedbackMode.ComposeEmail -> { { showEditor = true } }
        FeedbackMode.InAppForm -> onShowForm
    }
    IconItem(
        icon = Icons.Outlined.Feedback,
        desc = stringResource(Res.string.feedback),
        onClick = onClick,
    ) {
        if (mode == FeedbackMode.ShowAddress) Text(supportEmail)
    }

    if (showEditor && mode == FeedbackMode.ComposeEmail) {
        val environment = rememberResourceEnvironment()
        val template by produceState<FeedbackEmailTemplate?>(null, platform, environment) {
            value = platform.feedbackTemplate(environment)
        }
        template?.let {
            FeedbackEmailDialog(
                template = it,
                openEmail = platform::composeEmail,
                onDismiss = { showEditor = false },
            )
        }
    }
}
