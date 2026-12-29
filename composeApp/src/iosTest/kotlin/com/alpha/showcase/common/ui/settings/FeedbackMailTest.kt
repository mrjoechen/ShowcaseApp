@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.alpha.showcase.common.ui.settings

import EmailComposeResult
import EmailDraft
import platform.MessageUI.MFMailComposeResult
import kotlin.test.Test
import kotlin.test.assertEquals

class FeedbackMailTest {
    @Test
    fun missingPresenterOffersTheInAppFallback() {
        val results = mutableListOf<EmailComposeResult>()
        val draft = EmailDraft("support@example.com", "Subject", "Feedback")
        presentFeedbackEmail(null, draft) { results += it }
        assertEquals(listOf(EmailComposeResult.InAppUnavailable), results)
    }

    @Test
    fun sendingOrSavingFinishesTheFeedbackFlow() {
        assertEquals(EmailComposeResult.Handled, MFMailComposeResult.MFMailComposeResultSent.toEmailComposeResult())
        assertEquals(EmailComposeResult.Handled, MFMailComposeResult.MFMailComposeResultSaved.toEmailComposeResult())
    }

    @Test
    fun cancellationAndFailureKeepTheOriginalDraft() {
        assertEquals(EmailComposeResult.Cancelled, MFMailComposeResult.MFMailComposeResultCancelled.toEmailComposeResult())
        assertEquals(EmailComposeResult.Failed, MFMailComposeResult.MFMailComposeResultFailed.toEmailComposeResult())
    }
}
