package com.alpha.showcase.common.ui.settings

import EmailDraft
import FeedbackDeviceInfo
import PLATFORM_TYPE
import Platform
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.alpha.showcase.common.versionCode
import com.alpha.showcase.common.versionName
import getPlatform
import io.ktor.http.decodeURLQueryComponent
import java.util.Locale
import kotlinx.coroutines.test.runTest
import org.jetbrains.compose.resources.getSystemResourceEnvironment
import org.jetbrains.compose.resources.stringResource
import showcaseapp.composeapp.generated.resources.Res
import showcaseapp.composeapp.generated.resources.close
import showcaseapp.composeapp.generated.resources.feedback
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class FeedbackItemTest {
    private class TestPlatform(
        override val platform: PLATFORM_TYPE,
        override val isTelevision: Boolean = false,
        val emailAvailable: Boolean = true,
        val info: FeedbackDeviceInfo? = null,
    ) : Platform by getPlatform() {
        val drafts = mutableListOf<EmailDraft>()
        var infoRequests = 0

        override fun feedbackDeviceInfo(): FeedbackDeviceInfo? {
            infoRequests++
            return info
        }

        override fun composeEmail(draft: EmailDraft, onUnavailable: () -> Unit) {
            drafts += draft
            if (!emailAvailable) onUnavailable()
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

    private fun checkMobile(type: PLATFORM_TYPE, info: FeedbackDeviceInfo) = runDesktopComposeUiTest {
        val mobile = TestPlatform(type, info = info)
        lateinit var feedback: String
        setContent {
            feedback = stringResource(Res.string.feedback)
            FeedbackItem(mobile) { error("Unexpected feedback form") }
        }
        waitForIdle()
        assertEquals(0, mobile.infoRequests)
        onNodeWithText(feedback).performClick()
        waitForIdle()
        val draft = mobile.drafts.single()
        assertEquals(1, mobile.infoRequests)
        val prefix = if (feedback == "反馈") "【反馈】" else "[Feedback]"
        assertEquals("$prefix Showcase ${info.platform} $versionName", draft.subject)
        val (writingArea, footer) = draft.body.split("------------------------\r\n")
        assertEquals("\r\n".repeat(4), writingArea)
        val lines = footer.split("\r\n")
        assertEquals(4, lines.size)
        assertTrue(lines[0].endsWith("Showcase $versionName ($versionCode)"))
        assertTrue(lines[1].endsWith(info.platform))
        assertTrue(lines[2].endsWith(info.osVersion))
        assertTrue(lines[3].endsWith(info.model))
        assertTrue(draft.mailtoUri.startsWith("mailto:support@joechen.space?subject="))
        assertEquals(draft.subject, draft.mailtoUri.substringAfter("?subject=").substringBefore("&body=").decodeURLQueryComponent())
        assertEquals(draft.body, draft.mailtoUri.substringAfter("&body=").decodeURLQueryComponent())
    }

    @Test fun missingEmailAppShowsDismissibleAddress() = runDesktopComposeUiTest {
        val mobile = TestPlatform(PLATFORM_TYPE.Ios, emailAvailable = false)
        lateinit var close: String
        setContent {
            close = stringResource(Res.string.close)
            FeedbackItem(mobile) { error("Unexpected feedback form") }
        }
        onNode(hasClickAction()).performClick()
        waitForIdle()
        assertTrue(mobile.drafts.single().subject.endsWith(" Showcase iOS $versionName"))
        onNodeWithText("support@joechen.space").assertIsDisplayed()
        onNodeWithText(close).performClick()
        onNodeWithText("support@joechen.space").assertDoesNotExist()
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

    @Test fun localizedDraftKeepsWritingSpaceEvenWithoutDeviceDetails() = runTest {
        val mobile = TestPlatform(PLATFORM_TYPE.Android)
        for ((locale, prefix) in listOf(Locale.SIMPLIFIED_CHINESE to "【反馈】", Locale.US to "[Feedback]")) {
            val environment = synchronized(Locale::class.java) {
                val original = Locale.getDefault()
                try {
                    Locale.setDefault(locale)
                    getSystemResourceEnvironment()
                } finally {
                    Locale.setDefault(original)
                }
            }
            val draft = mobile.feedbackDraft(environment)
            assertEquals("$prefix Showcase Android $versionName", draft.subject)
            val encodedSubject = draft.mailtoUri.substringAfter("?subject=").substringBefore("&body=")
            assertEquals(draft.subject, encodedSubject.decodeURLQueryComponent())
            val appLabel = if (locale == Locale.SIMPLIFIED_CHINESE) "应用：" else "App: "
            assertEquals(
                "\r\n\r\n\r\n\r\n------------------------\r\n${appLabel}Showcase $versionName ($versionCode)",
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
