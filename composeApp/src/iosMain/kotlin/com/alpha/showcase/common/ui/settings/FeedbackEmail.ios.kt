@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.alpha.showcase.common.ui.settings

import EmailComposeResult
import EmailDraft
import com.alpha.showcase.common.ui.source.galleryPresenter
import platform.Foundation.NSError
import platform.MessageUI.MFMailComposeResult
import platform.MessageUI.MFMailComposeViewController
import platform.MessageUI.MFMailComposeViewControllerDelegateProtocol
import platform.UIKit.UIAdaptivePresentationControllerDelegateProtocol
import platform.UIKit.UIPresentationController
import platform.UIKit.UIViewController
import platform.UIKit.presentationController
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

// MessageUI holds its delegate weakly. Keep it alive through the dismissal animation.
private var activeMailDelegate: FeedbackMailDelegate? = null

internal fun composeFeedbackEmail(draft: EmailDraft, onResult: (EmailComposeResult) -> Unit) {
    dispatch_async(dispatch_get_main_queue()) {
        presentFeedbackEmail(galleryPresenter(), draft, onResult)
    }
}

internal fun presentFeedbackEmail(
    presenter: UIViewController?,
    draft: EmailDraft,
    onResult: (EmailComposeResult) -> Unit,
) {
    if (activeMailDelegate != null) return onResult(EmailComposeResult.Cancelled)
    if (presenter == null || presenter.view.window == null ||
        presenter.isBeingPresented() || presenter.isBeingDismissed() ||
        !MFMailComposeViewController.canSendMail()
    ) {
        return onResult(EmailComposeResult.InAppUnavailable)
    }

    val delegate = FeedbackMailDelegate(onResult)
    val composer = MFMailComposeViewController().apply {
        mailComposeDelegate = delegate
        setToRecipients(listOf(draft.recipient))
        setSubject(draft.subject)
        setMessageBody(draft.body, isHTML = false)
    }
    activeMailDelegate = delegate
    presenter.presentViewController(composer, animated = true, completion = null)
    if (composer.presentingViewController == null) {
        delegate.finish(EmailComposeResult.InAppUnavailable)
    } else {
        composer.presentationController?.delegate = delegate
    }
}

internal fun MFMailComposeResult.toEmailComposeResult(): EmailComposeResult = when (this) {
    MFMailComposeResult.MFMailComposeResultSent,
    MFMailComposeResult.MFMailComposeResultSaved -> EmailComposeResult.Handled
    MFMailComposeResult.MFMailComposeResultCancelled -> EmailComposeResult.Cancelled
    else -> EmailComposeResult.Failed
}

private class FeedbackMailDelegate(
    private val onResult: (EmailComposeResult) -> Unit,
) : NSObject(), MFMailComposeViewControllerDelegateProtocol, UIAdaptivePresentationControllerDelegateProtocol {
    private var dismissing = false

    override fun mailComposeController(
        controller: MFMailComposeViewController,
        didFinishWithResult: MFMailComposeResult,
        error: NSError?,
    ) {
        if (dismissing || activeMailDelegate !== this) return
        dismissing = true
        val result = if (error != null) EmailComposeResult.Failed else didFinishWithResult.toEmailComposeResult()
        controller.dismissViewControllerAnimated(true) { finish(result) }
    }

    override fun presentationControllerDidDismiss(presentationController: UIPresentationController) {
        if (!dismissing) finish(EmailComposeResult.Cancelled)
    }

    fun finish(result: EmailComposeResult) {
        if (activeMailDelegate !== this) return
        activeMailDelegate = null
        onResult(result)
    }
}
