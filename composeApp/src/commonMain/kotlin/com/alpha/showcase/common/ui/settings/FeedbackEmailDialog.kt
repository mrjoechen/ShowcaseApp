package com.alpha.showcase.common.ui.settings

import EmailComposeResult
import Platform
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.alpha.showcase.common.email as supportEmail
import org.jetbrains.compose.resources.stringResource
import showcaseapp.composeapp.generated.resources.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FeedbackEmailDialog(
    template: FeedbackEmailTemplate,
    platform: Platform,
    onDismiss: () -> Unit,
) {
    var subject by rememberSaveable(template.subject) { mutableStateOf(template.subject) }
    var message by rememberSaveable { mutableStateOf("") }
    var opening by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<EmailComposeResult?>(null) }
    val messageFocus = remember { FocusRequester() }

    fun send(external: Boolean = false) {
        if (opening || message.isBlank()) return
        opening = true
        problem = null
        val compose = if (external) platform::openEmailApp else platform::composeEmail
        compose(template.draft(message, subject)) { result ->
            opening = false
            when (result) {
                EmailComposeResult.Handled -> onDismiss()
                EmailComposeResult.Cancelled -> Unit
                else -> problem = result
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
            dismissOnBackPress = !opening,
        ),
    ) {
        Box(Modifier.imePadding().padding(horizontal = 16.dp, vertical = 12.dp)) {
            Surface(
                modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth(),
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(Modifier.padding(horizontal = 20.dp)) {
                    Column(
                        Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                            .padding(top = 20.dp, bottom = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(stringResource(Res.string.feedback), style = MaterialTheme.typography.titleLarge)
                        OutlinedTextField(
                            value = subject,
                            onValueChange = { subject = it },
                            modifier = Modifier.fillMaxWidth().testTag("feedback-subject"),
                            enabled = !opening,
                            singleLine = true,
                            label = { Text(stringResource(Res.string.feedback_subject)) },
                            shape = MaterialTheme.shapes.medium,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                            keyboardActions = KeyboardActions(onNext = { messageFocus.requestFocus() }),
                        )
                        OutlinedTextField(
                            value = message,
                            onValueChange = { message = it },
                            modifier = Modifier.fillMaxWidth().focusRequester(messageFocus).testTag("feedback-message"),
                            enabled = !opening,
                            label = { Text(stringResource(Res.string.feedback_message)) },
                            placeholder = { Text(stringResource(Res.string.feedback_message_hint)) },
                            shape = MaterialTheme.shapes.medium,
                            minLines = 3,
                            maxLines = 6,
                        )
                        FeedbackDeviceDetails(template)
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                    ) {
                        TextButton(onClick = onDismiss, enabled = !opening) {
                            Text(stringResource(Res.string.feedback_cancel))
                        }
                        Button(
                            onClick = { send() },
                            enabled = message.isNotBlank() && !opening,
                            modifier = Modifier.widthIn(min = 88.dp).testTag("feedback-send"),
                        ) {
                            Text(stringResource(Res.string.feedback_send))
                        }
                    }
                }
            }
        }
        LaunchedEffect(opening, problem) {
            if (!opening && problem == null) messageFocus.requestFocus()
        }
    }

    problem?.let { result ->
        val title = when (result) {
            EmailComposeResult.InAppUnavailable -> Res.string.feedback_in_app_unavailable
            EmailComposeResult.Failed -> Res.string.feedback_error_generic
            else -> Res.string.feedback_email_unavailable
        }
        AlertDialog(
            onDismissRequest = { problem = null },
            title = { Text(stringResource(title)) },
            text = { SelectionContainer { Text(supportEmail) } },
            confirmButton = {
                if (result == EmailComposeResult.InAppUnavailable) {
                    TextButton(onClick = { send(external = true) }) {
                        Text(stringResource(Res.string.feedback_open_email_app))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { problem = null }) {
                    Text(stringResource(Res.string.feedback_close))
                }
            },
        )
    }
}

@Composable
private fun FeedbackDeviceDetails(template: FeedbackEmailTemplate) {
    Column(
        modifier = Modifier.fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Outlined.Devices,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(stringResource(Res.string.feedback_device_info), style = MaterialTheme.typography.labelLarge)
        }
        Spacer(Modifier.height(8.dp))
        DeviceDetailRows(template)
    }
}

@Composable
private fun DeviceDetailRows(template: FeedbackEmailTemplate) {
    val rows = buildList {
        add(stringResource(Res.string.feedback_app_version) to template.appVersion)
        template.device?.let { device ->
            add(stringResource(Res.string.feedback_os) to "${device.platform} ${device.osVersion}")
            add(stringResource(Res.string.feedback_device_model) to device.model)
        }
    }
    val labelStyle = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Normal, lineHeight = 18.sp)
    val valueStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp)
    val measurer = rememberTextMeasurer()
    val labelWidth = with(LocalDensity.current) {
        rows.maxOf { (label, _) -> measurer.measure(label, labelStyle).size.width }.toDp()
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        rows.forEach { (label, value) ->
            Row(
                modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    label,
                    modifier = Modifier.width(labelWidth).alignByBaseline(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = labelStyle,
                )
                Text(value, modifier = Modifier.weight(1f).alignByBaseline(), style = valueStyle)
            }
        }
    }
}
