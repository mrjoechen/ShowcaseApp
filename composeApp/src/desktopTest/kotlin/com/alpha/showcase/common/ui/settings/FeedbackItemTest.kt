package com.alpha.showcase.common.ui.settings

import EmailComposeResult
import EmailDraft
import FeedbackDeviceInfo
import PLATFORM_TYPE
import Platform
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import com.alpha.showcase.common.versionCode
import com.alpha.showcase.common.versionName
import getPlatform
import io.ktor.http.decodeURLQueryComponent
import java.util.Locale
import kotlinx.coroutines.test.runTest
import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.getSystemResourceEnvironment
import showcaseapp.composeapp.generated.resources.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class FeedbackItemTest {
    private val appVersion = "Showcase $versionName ($versionCode)"

    private class TestPlatform(
        override val platform: PLATFORM_TYPE,
        override val isTelevision: Boolean = false,
        val deferResult: Boolean = false,
        val info: FeedbackDeviceInfo? = null,
    ) : Platform by getPlatform() {
        val drafts = mutableListOf<EmailDraft>()
        val externalDrafts = mutableListOf<EmailDraft>()
        var infoRequests = 0
        private var pendingResult: ((EmailComposeResult) -> Unit)? = null

        override fun feedbackDeviceInfo(): FeedbackDeviceInfo? {
            infoRequests++
            return info
        }

        override fun composeEmail(draft: EmailDraft, onResult: (EmailComposeResult) -> Unit) {
            drafts += draft
            if (platform == PLATFORM_TYPE.Ios) respond(onResult) else super<Platform>.composeEmail(draft, onResult)
        }

        override fun openEmailApp(draft: EmailDraft, onResult: (EmailComposeResult) -> Unit) {
            externalDrafts += draft
            respond(onResult)
        }

        private fun respond(onResult: (EmailComposeResult) -> Unit) {
            check(pendingResult == null)
            if (deferResult) pendingResult = onResult else onResult(EmailComposeResult.Handled)
        }

        fun finishEmail(result: EmailComposeResult) {
            val callback = checkNotNull(pendingResult)
            pendingResult = null
            callback(result)
        }
    }

    @Test fun androidTvOnlyDisplaysAddress() = checkTelevision(PLATFORM_TYPE.Android)
    @Test fun appleTvOnlyDisplaysAddress() = checkTelevision(PLATFORM_TYPE.Tvos)

    private fun checkTelevision(type: PLATFORM_TYPE) = runDesktopComposeUiTest(width = 600, height = 200) {
        val tv = TestPlatform(type, isTelevision = true)
        setContent { FeedbackItem(tv) { error("Unexpected feedback form") } }
        onNodeWithText("support@joechen.space").assertIsDisplayed()
        onAllNodes(hasClickAction()).assertCountEquals(0)
        assertTrue(tv.drafts.isEmpty())
        assertTrue(tv.externalDrafts.isEmpty())
        assertEquals(0, tv.infoRequests)
    }

    @Test fun androidOpensEmail() = checkMobile(
        PLATFORM_TYPE.Android, FeedbackDeviceInfo("Android", "15 (API 35)", "Google Pixel 9")
    )
    @Test fun iphoneOpensEmail() = checkMobile(
        PLATFORM_TYPE.Ios, FeedbackDeviceInfo("iOS", "18.5", "iPhone (iPhone15,2)")
    )
    @Test fun ipadOpensEmail() = checkMobile(
        PLATFORM_TYPE.Ios, FeedbackDeviceInfo("iPadOS", "18.5", "iPad (iPad14,6)")
    )

    private suspend fun ComposeUiTest.openEditor(mobile: TestPlatform) {
        setContent { FeedbackItem(mobile) { error("Unexpected feedback form") } }
        waitForIdle()
        assertEquals(0, mobile.infoRequests)
        onNodeWithText(getString(Res.string.feedback)).performClick()
        onNodeWithTag("feedback-message").assertIsFocused().assertTextContains("")
        onNodeWithTag("feedback-send").assertTextContains(getString(Res.string.feedback_send)).assertIsNotEnabled()
        onNodeWithText("Confirm sending in your email app.").assertDoesNotExist()
        onNodeWithText("请在邮件应用中确认发送。").assertDoesNotExist()
        assertEquals(1, mobile.infoRequests)
        assertTrue(mobile.drafts.isEmpty())
        assertTrue(mobile.externalDrafts.isEmpty())
    }

    private fun checkMobile(type: PLATFORM_TYPE, info: FeedbackDeviceInfo) = runDesktopComposeUiTest {
        val mobile = TestPlatform(type, info = info)
        openEditor(mobile)
        val subject = getString(Res.string.feedback_email_subject, "Showcase", info.platform, versionName)
        val app = getString(Res.string.feedback_app_details, appVersion)
        val details = getString(Res.string.feedback_device_details, info.platform, info.osVersion, info.model)
        val footer = "$app\n$details"
        onNodeWithText(appVersion).assertIsDisplayed()
        onNodeWithText("${info.platform} ${info.osVersion}").assertIsDisplayed()
        onNodeWithText(info.model).assertIsDisplayed()
        onNodeWithTag("feedback-subject").assertTextContains(subject)
        val message = onNodeWithTag("feedback-message")
        message.performTextReplacement("   \n  ")
        onNodeWithTag("feedback-send").assertIsNotEnabled()
        message.performTextReplacement("相册 & Photos+?\n#42 = 100%")
        assertTrue(mobile.drafts.isEmpty())
        onNodeWithTag("feedback-send").assertIsEnabled().performClick()
        onNodeWithTag("feedback-message").assertDoesNotExist()
        val draft = mobile.drafts.single()
        assertEquals(if (type == PLATFORM_TYPE.Android) listOf(draft) else emptyList(), mobile.externalDrafts)
        assertEquals(subject, draft.subject)
        assertEquals(
            "相册 & Photos+?\r\n#42 = 100%\r\n\r\n------------------------\r\n" + footer.replace("\n", "\r\n"),
            draft.body,
        )
        assertTrue(draft.mailtoUri.startsWith("mailto:support@joechen.space?subject="))
        assertEquals(draft.subject, draft.mailtoUri.substringAfter("?subject=").substringBefore("&body=").decodeURLQueryComponent())
        assertEquals(draft.body, draft.mailtoUri.substringAfter("&body=").decodeURLQueryComponent())
    }

    @Test fun narrowScreenScrollsToFullModelWithoutHidingSend() =
        runDesktopComposeUiTest(width = 320, height = 380) {
            val model = "Super Long Device Model Name With Extra Details (ABC-1234567890-XYZ)"
            val mobile = TestPlatform(PLATFORM_TYPE.Android, info = FeedbackDeviceInfo("Android", "15", model))
            openEditor(mobile)
            onNodeWithTag("feedback-message").performTextReplacement("Test")
            val layouts = mutableListOf<TextLayoutResult>()
            onNodeWithText(model, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertTrue(layout.lineCount > 1 && !layout.hasVisualOverflow)
            assertEquals(model.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
            onNodeWithTag("feedback-send").assertIsDisplayed().assertIsEnabled().performClick()
            assertTrue(mobile.drafts.single().body.endsWith(model))
        }

    @Test fun cancelClosesEditorWithoutOpeningEmail() = runDesktopComposeUiTest {
        val mobile = TestPlatform(PLATFORM_TYPE.Android)
        openEditor(mobile)
        onNodeWithText(appVersion).assertIsDisplayed()
        onNodeWithTag("feedback-message").performTextReplacement("Not ready")
        onNodeWithText(getString(Res.string.feedback_cancel)).performClick()
        onNodeWithTag("feedback-message").assertDoesNotExist()
        assertTrue(mobile.drafts.isEmpty())
    }

    @Test fun nativeComposerBlocksDuplicatesAndKeepsEditsOnCancelOrFailure() = runDesktopComposeUiTest {
        val mobile = TestPlatform(PLATFORM_TYPE.Ios, deferResult = true)
        openEditor(mobile)
        val subject = "自定义主题 &body=test + ?"
        val message = "Line 1\n第二行 + #"
        onNodeWithTag("feedback-subject").performTextReplacement(subject)
        onNodeWithTag("feedback-message").performTextReplacement(message)
        val send = onNodeWithTag("feedback-send")
        send.assertIsEnabled().performClick()
        send.assertIsNotEnabled().performClick()
        val draft = mobile.drafts.single()
        assertEquals(subject, draft.subject)
        assertEquals(subject, draft.mailtoUri.substringAfter("?subject=").substringBefore("&body=").decodeURLQueryComponent())
        assertTrue(draft.body.startsWith("Line 1\r\n第二行 + #\r\n\r\n------------------------\r\n"))
        runOnIdle { mobile.finishEmail(EmailComposeResult.Cancelled) }
        onNodeWithText(getString(Res.string.feedback_close)).assertDoesNotExist()
        onNodeWithText(getString(Res.string.feedback_error_generic)).assertDoesNotExist()
        onNodeWithTag("feedback-subject").assertIsEnabled().assertTextContains(subject)
        onNodeWithTag("feedback-message").assertIsEnabled().assertIsFocused().assertTextContains(message)
        send.assertIsEnabled().performClick()
        runOnIdle { mobile.finishEmail(EmailComposeResult.Failed) }
        onNodeWithText(getString(Res.string.feedback_error_generic)).assertIsDisplayed()
        onNodeWithText(getString(Res.string.feedback_close)).performClick()
        onNodeWithTag("feedback-subject").assertTextContains(subject)
        onNodeWithTag("feedback-message").assertTextContains(message)
        send.assertIsEnabled().performClick()
        runOnIdle { mobile.finishEmail(EmailComposeResult.Handled) }
        onNodeWithTag("feedback-message").assertDoesNotExist()
        assertEquals(listOf(draft, draft, draft), mobile.drafts)
        assertTrue(mobile.externalDrafts.isEmpty())
    }

    @Test fun unconfiguredMailRequiresExplicitChoiceBeforeOpeningExternalApp() = runDesktopComposeUiTest {
        val mobile = TestPlatform(
            PLATFORM_TYPE.Ios,
            deferResult = true,
            info = FeedbackDeviceInfo("iPadOS", "18.5", "iPad (iPad14,6)"),
        )
        openEditor(mobile)
        val subject = "Custom subject"
        val message = "Keep these details"
        onNodeWithTag("feedback-subject").performTextReplacement(subject)
        onNodeWithTag("feedback-message").performTextReplacement(message)
        val send = onNodeWithTag("feedback-send")
        val openApp = onNodeWithText(getString(Res.string.feedback_open_email_app))
        val close = onNodeWithText(getString(Res.string.feedback_close))
        openApp.assertDoesNotExist()
        send.performClick()
        val draft = mobile.drafts.single()
        runOnIdle { mobile.finishEmail(EmailComposeResult.InAppUnavailable) }
        onNodeWithText(getString(Res.string.feedback_in_app_unavailable)).assertIsDisplayed()
        onNodeWithText("support@joechen.space").assertIsDisplayed()
        openApp.assertIsDisplayed()
        close.performClick()
        openApp.assertDoesNotExist()
        assertTrue(mobile.externalDrafts.isEmpty())
        onNodeWithTag("feedback-message").assertTextContains(message)

        send.performClick()
        runOnIdle { mobile.finishEmail(EmailComposeResult.InAppUnavailable) }
        openApp.performClick()
        assertEquals(listOf(draft), mobile.externalDrafts)
        send.assertIsNotEnabled()
        runOnIdle { mobile.finishEmail(EmailComposeResult.ExternalAppUnavailable) }
        onNodeWithText(getString(Res.string.feedback_email_unavailable)).assertIsDisplayed()
        onNodeWithText("support@joechen.space").assertIsDisplayed()
        openApp.assertDoesNotExist()
        close.performClick()
        onNodeWithTag("feedback-subject").assertTextContains(subject)
        onNodeWithTag("feedback-message").assertTextContains(message)

        send.performClick()
        runOnIdle { mobile.finishEmail(EmailComposeResult.InAppUnavailable) }
        openApp.performClick()
        runOnIdle { mobile.finishEmail(EmailComposeResult.Handled) }
        onNodeWithTag("feedback-message").assertDoesNotExist()
        assertEquals(listOf(draft, draft), mobile.externalDrafts)
    }

    @Test fun androidRetriesExternalEmailDirectlyWhenNoAppIsAvailable() = runDesktopComposeUiTest {
        val mobile = TestPlatform(PLATFORM_TYPE.Android, deferResult = true)
        openEditor(mobile)
        onNodeWithTag("feedback-message").performTextReplacement("Android feedback")
        val send = onNodeWithTag("feedback-send")
        send.performClick()
        val draft = mobile.externalDrafts.single()
        runOnIdle { mobile.finishEmail(EmailComposeResult.ExternalAppUnavailable) }
        onNodeWithText(getString(Res.string.feedback_email_unavailable)).assertIsDisplayed()
        onNodeWithText(getString(Res.string.feedback_open_email_app)).assertDoesNotExist()
        onNodeWithText("support@joechen.space").assertIsDisplayed()
        onNodeWithText(getString(Res.string.feedback_close)).performClick()
        onNodeWithTag("feedback-message").assertTextContains("Android feedback")
        send.assertIsEnabled().performClick()
        runOnIdle { mobile.finishEmail(EmailComposeResult.Handled) }
        onNodeWithTag("feedback-message").assertDoesNotExist()
        assertEquals(listOf(draft, draft), mobile.externalDrafts)
    }

    @Test fun desktopAndWebKeepTheForm() = runDesktopComposeUiTest {
        val desktop = TestPlatform(PLATFORM_TYPE.Desktop)
        assertEquals(FeedbackMode.InAppForm, TestPlatform(PLATFORM_TYPE.WebJS).feedbackMode)
        var opened = false
        setContent { FeedbackItem(desktop) { opened = true } }
        onNode(hasClickAction()).performClick()
        assertTrue(opened)
        assertTrue(desktop.drafts.isEmpty())
    }

    private fun environmentFor(locale: Locale): ResourceEnvironment = synchronized(Locale::class.java) {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(locale)
            getSystemResourceEnvironment()
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test fun feedbackControlsAndEmailUseTheSameLocale() = runTest {
        val mobile = TestPlatform(PLATFORM_TYPE.Android, info = FeedbackDeviceInfo("Android", "15", "Pixel 9"))
        val translations = listOf(
            Triple("en-US", "[Feedback]", "Send"),
            Triple("zh-CN", "【反馈】", "发送"),
            Triple("zh-TW", "【回饋】", "傳送"),
            Triple("de-DE", "[Feedback]", "Senden"),
            Triple("ja-JP", "【フィードバック】", "送信"),
            Triple("ko-KR", "[피드백]", "보내기"),
            Triple("ru-RU", "[Отзыв]", "Отправить"),
            Triple("uk-UA", "[Відгук]", "Надіслати"),
            Triple("fr-FR", "[Feedback]", "Send"),
        )
        for ((tag, prefix, send) in translations) {
            val environment = environmentFor(Locale.forLanguageTag(tag))
            val template = mobile.feedbackTemplate(environment)
            assertEquals(send, getString(environment, Res.string.feedback_send), tag)
            assertEquals("$prefix Showcase Android $versionName", template.subject, tag)
            val footer = template.emailFooter.lines()
            assertEquals(4, footer.size, tag)
            listOf(appVersion, "Android", "15", "Pixel 9").forEachIndexed { index, value ->
                assertTrue(footer[index].endsWith(value), "$tag: ${footer[index]}")
            }
            val modelLabel = getString(environment, Res.string.feedback_device_model)
            assertTrue(footer.last().contains(modelLabel, ignoreCase = true), "$tag: ${footer.last()}")
        }
    }

    @Test fun localizedDraftNormalizesLineEndingsEvenWithoutDeviceDetails() = runTest {
        val mobile = TestPlatform(PLATFORM_TYPE.Android)
        for ((locale, prefix) in listOf(Locale.SIMPLIFIED_CHINESE to "【反馈】", Locale.US to "[Feedback]")) {
            val template = mobile.feedbackTemplate(environmentFor(locale))
            val draft = template.draft("A\nB\r\nC\rD")
            assertEquals("$prefix Showcase Android $versionName", draft.subject)
            val encodedSubject = draft.mailtoUri.substringAfter("?subject=").substringBefore("&body=")
            assertEquals(draft.subject, encodedSubject.decodeURLQueryComponent())
            val appLabel = if (locale == Locale.SIMPLIFIED_CHINESE) "应用：" else "App: "
            assertEquals("$appLabel$appVersion", template.emailFooter)
            assertEquals(
                "A\r\nB\r\nC\r\nD\r\n\r\n------------------------\r\n${template.emailFooter}",
                draft.mailtoUri.substringAfter("&body=").decodeURLQueryComponent(),
            )
        }
    }

    @Test fun subjectAndBodyAreEncodedIndependently() {
        val draft = EmailDraft("support@joechen.space", "反馈 &body=test", "相册 & Photos+?subject=test")
        assertEquals(
            "mailto:support@joechen.space?subject=%E5%8F%8D%E9%A6%88%20%26body%3Dtest" +
                "&body=%E7%9B%B8%E5%86%8C%20%26%20Photos%2B%3Fsubject%3Dtest",
            draft.mailtoUri,
        )
    }
}
