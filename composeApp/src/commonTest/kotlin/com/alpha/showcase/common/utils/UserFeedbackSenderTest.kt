package com.alpha.showcase.common.utils

import com.alpha.showcase.common.ui.settings.feedbackErrorResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import showcaseapp.composeapp.generated.resources.Res
import showcaseapp.composeapp.generated.resources.feedback_error_consent
import showcaseapp.composeapp.generated.resources.feedback_error_email_length
import showcaseapp.composeapp.generated.resources.feedback_error_generic
import showcaseapp.composeapp.generated.resources.feedback_error_message_length
import showcaseapp.composeapp.generated.resources.feedback_error_timeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UserFeedbackSenderTest {

    @Test
    fun disabledConsentReturnsFailureWithoutPreparingOrSendingFeedback() = runTest {
        var userIdRequested = false
        var insertCalled = false
        val sender = UserFeedbackSender(
            isAnonymousUsageEnabled = { false },
            getAuthenticatedUserId = {
                userIdRequested = true
                "user-id"
            },
            insertFeedback = { insertCalled = true },
        )

        val result = sender.send("feedback", "person@example.com")

        val error = assertIs<UserFeedbackConsentException>(result.exceptionOrNull())
        assertEquals(Res.string.feedback_error_consent, feedbackErrorResource(error))
        assertFalse(userIdRequested)
        assertFalse(insertCalled)
    }

    @Test
    fun successfulSendReturnsSuccessWithCompletePayload() = runTest {
        var insertedFeedback: UserFeedback? = null
        val sender = UserFeedbackSender(
            isAnonymousUsageEnabled = { true },
            getAuthenticatedUserId = { "authenticated-user-id" },
            insertFeedback = { insertedFeedback = it },
        )

        val result = sender.send("The slideshow looks great", "person@example.com")

        assertTrue(result.isSuccess)
        assertEquals(
            UserFeedback(
                feedbackType = "user_feedback",
                content = "The slideshow looks great",
                contactEmail = "person@example.com",
            ),
            insertedFeedback,
        )
    }

    @Test
    fun feedbackIsTrimmedAndBlankEmailIsNotUploaded() = runTest {
        var insertedFeedback: UserFeedback? = null
        val sender = UserFeedbackSender(
            isAnonymousUsageEnabled = { true },
            getAuthenticatedUserId = { "authenticated-user-id" },
            insertFeedback = { insertedFeedback = it },
        )

        val result = sender.send("  Useful feedback  ", "   ")

        assertTrue(result.isSuccess)
        assertEquals("Useful feedback", insertedFeedback?.content)
        assertEquals(null, insertedFeedback?.contactEmail)
    }

    @Test
    fun invalidLengthsShowFieldSpecificErrorsBeforeUpload() = runTest {
        var insertCalled = false
        val sender = UserFeedbackSender(
            isAnonymousUsageEnabled = { true },
            getAuthenticatedUserId = { "authenticated-user-id" },
            insertFeedback = { insertCalled = true },
        )

        for (message in listOf("   ", "a".repeat(5_001))) {
            val error = assertIs<UserFeedbackMessageLengthException>(sender.send(message, "").exceptionOrNull())
            assertEquals(Res.string.feedback_error_message_length, feedbackErrorResource(error))
        }
        val error = assertIs<UserFeedbackEmailLengthException>(sender.send("ok", "a".repeat(321)).exceptionOrNull())
        assertEquals(Res.string.feedback_error_email_length, feedbackErrorResource(error))
        assertFalse(insertCalled)
        assertTrue(sender.send("a".repeat(5_000), "b".repeat(320)).isSuccess)
        assertTrue(insertCalled)
    }

    @Test
    fun networkFailureIsReturnedToCallerButOnlyGenericErrorIsShown() = runTest {
        val networkFailure = IllegalStateException("network unavailable")
        val sender = UserFeedbackSender(
            isAnonymousUsageEnabled = { true },
            getAuthenticatedUserId = { "authenticated-user-id" },
            insertFeedback = { throw networkFailure },
        )

        val result = sender.send("feedback", "")

        assertEquals(networkFailure, result.exceptionOrNull())
        assertEquals(Res.string.feedback_error_generic, feedbackErrorResource(networkFailure))
    }

    @Test
    fun consentRevokedWhileAuthenticatingPreventsInsert() = runTest {
        var consentEnabled = true
        var insertCalled = false
        val sender = UserFeedbackSender(
            isAnonymousUsageEnabled = { consentEnabled },
            getAuthenticatedUserId = {
                "authenticated-user-id"
            },
            prepareFeedbackInsert = {
                consentEnabled = false
            },
            insertFeedback = { insertCalled = true },
        )

        val result = sender.send("feedback", "")

        assertIs<UserFeedbackConsentException>(result.exceptionOrNull())
        assertFalse(insertCalled)
    }

    @Test
    fun missingAuthenticatedUserPreventsUpload() = runTest {
        var consentEnabled = true
        var uploadCalled = false
        val sender = UserFeedbackSender(
            isAnonymousUsageEnabled = { consentEnabled },
            getAuthenticatedUserId = { null },
            insertFeedback = { uploadCalled = true },
        )

        val result = sender.send("feedback", "")

        val error = assertIs<IllegalStateException>(result.exceptionOrNull())
        assertEquals(Res.string.feedback_error_generic, feedbackErrorResource(error))
        assertFalse(uploadCalled)
    }

    @Test
    fun revokingConsentCancelsAnUploadAlreadyInProgress() = runTest {
        val feedbackScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var uploadStarted = false
        var uploadCompleted = false
        var uploadCancelled = false
        var observedCancellation: Throwable? = null
        val sender = UserFeedbackSender(
            isAnonymousUsageEnabled = { true },
            getAuthenticatedUserId = { "authenticated-user-id" },
            insertFeedback = {
                uploadStarted = true
                try {
                    awaitCancellation()
                } finally {
                    uploadCancelled = true
                }
                uploadCompleted = true
            },
        )
        val taskManager = UserFeedbackTaskManager(feedbackScope, sender)
        val caller = launch {
            try {
                taskManager.send("feedback", "")
            } catch (error: CancellationException) {
                observedCancellation = error
            }
        }
        runCurrent()
        assertTrue(uploadStarted)

        taskManager.cancelInFlight()
        runCurrent()

        caller.join()
        assertTrue(uploadCancelled)
        assertFalse(uploadCompleted)
        assertIs<CancellationException>(observedCancellation)
    }

    @Test
    fun cancellingCallerAlsoCancelsManagedUpload() = runTest {
        val feedbackScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var uploadStarted = false
        var uploadCancelled = false
        val sender = UserFeedbackSender(
            isAnonymousUsageEnabled = { true },
            getAuthenticatedUserId = { "authenticated-user-id" },
            insertFeedback = {
                uploadStarted = true
                try {
                    awaitCancellation()
                } finally {
                    uploadCancelled = true
                }
            },
        )
        val taskManager = UserFeedbackTaskManager(feedbackScope, sender)
        val caller = launch {
            taskManager.send("feedback", "")
        }
        runCurrent()
        assertTrue(uploadStarted)

        caller.cancel()
        caller.join()

        assertTrue(uploadCancelled)
        assertTrue(caller.isCancelled)
    }

    @Test
    fun totalDeadlineReturnsFailureAfterCancellingAndJoiningUpload() = runTest {
        val feedbackScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var uploadStarted = false
        var uploadCancelled = false
        val sender = UserFeedbackSender(
            isAnonymousUsageEnabled = { true },
            getAuthenticatedUserId = { "authenticated-user-id" },
            insertFeedback = {
                uploadStarted = true
                try {
                    awaitCancellation()
                } finally {
                    uploadCancelled = true
                }
            },
        )
        val taskManager = UserFeedbackTaskManager(
            scope = feedbackScope,
            sender = sender,
            timeoutMillis = 15_000,
        )

        val result = taskManager.send("feedback", "")

        assertTrue(uploadStarted)
        assertTrue(result.isFailure)
        val error = assertIs<UserFeedbackTimeoutException>(result.exceptionOrNull())
        assertEquals(Res.string.feedback_error_timeout, feedbackErrorResource(error))
        assertTrue(uploadCancelled)
        assertEquals(15_000L, currentTime)
    }

    @Test
    fun cancellationIgnoringCleanupCannotLockTheCallerForever() = runTest {
        val feedbackScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val releaseCleanup = CompletableDeferred<Unit>()
        var cleanupStarted = false
        val sender = UserFeedbackSender(
            isAnonymousUsageEnabled = { true },
            getAuthenticatedUserId = { "authenticated-user-id" },
            insertFeedback = {
                try {
                    awaitCancellation()
                } finally {
                    cleanupStarted = true
                    withContext(NonCancellable) {
                        releaseCleanup.await()
                    }
                }
            },
        )
        val taskManager = UserFeedbackTaskManager(
            scope = feedbackScope,
            sender = sender,
            timeoutMillis = 15_000,
            cleanupJoinTimeoutMillis = 500,
        )

        val result = taskManager.send("feedback", "")

        assertTrue(result.isFailure)
        assertIs<UserFeedbackTimeoutException>(result.exceptionOrNull())
        assertTrue(cleanupStarted)
        assertEquals(15_500L, currentTime)

        releaseCleanup.complete(Unit)
        runCurrent()
    }

    @Test
    fun cancellationIsPropagatedToCaller() = runTest {
        val cancellation = CancellationException("leave feedback screen")
        val sender = UserFeedbackSender(
            isAnonymousUsageEnabled = { true },
            getAuthenticatedUserId = { "authenticated-user-id" },
            prepareFeedbackInsert = { throw cancellation },
            insertFeedback = { error("cancelled feedback must not be inserted") },
        )

        val thrown = runCatching { sender.send("feedback", "") }.exceptionOrNull()

        assertSame(cancellation, thrown)
    }
}
