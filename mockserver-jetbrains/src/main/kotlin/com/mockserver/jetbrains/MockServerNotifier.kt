package com.mockserver.jetbrains

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil

/**
 * Shared balloon-notification helper for the MockServer actions. It is the ONLY place
 * the plugin creates a notification, because IntelliJ renders notification content as
 * HTML and callers pass text MockServer (or a proxied service) sent back: every caller's
 * text is escaped and bounded here, so none can forget to. A failed MockServer response
 * goes through [serverError], which also masks credentials in everything it shows.
 */
object MockServerNotifier {

    /** Longest text a balloon shows; a longer text is cut, and up to [MAX_LOGGED_LENGTH] of it goes to idea.log. */
    const val MAX_CONTENT_LENGTH = 500

    /** Longest text written to idea.log for one notification, after credential-named header values are masked. */
    const val MAX_LOGGED_LENGTH = 4 * 1024

    /** Longest full error text opened from a server-error notification, after masking. */
    const val MAX_DETAILS_LENGTH = 64 * 1024

    private val LOG = Logger.getInstance(MockServerNotifier::class.java)

    fun notify(project: Project, content: String, type: NotificationType) {
        if (content.length > MAX_CONTENT_LENGTH) {
            LOG.info("MockServer notification (longer text): ${loggedText(content)}")
        }
        NotificationGroupManager.getInstance()
            .getNotificationGroup("MockServer Notifications")
            .createNotification(balloonContent(content), type)
            .notify(project)
    }

    /** Shows the error in a failed MockServer [result]. */
    fun serverError(project: Project, result: MockServerRestClient.Result) = serverError(project, ServerError.of(result))

    /**
     * Shows [error] in the server's words, after [lead] if given: the balloon has [serverErrorText], and the
     * server's full text, masked, goes to idea.log and opens from the balloon's "Show Full Error" link.
     */
    fun serverError(project: Project, error: ServerError, type: NotificationType = NotificationType.ERROR, lead: String? = null) {
        val shown = serverErrorText(error, lead)
        val details = serverErrorDetails(error)
        if (details != null || shown.length > MAX_CONTENT_LENGTH) {
            LOG.info("MockServer error, HTTP ${error.status}: ${ServerError.visibleText(loggedText(error.details ?: shown))}")
        }
        val notification = NotificationGroupManager.getInstance()
            .getNotificationGroup("MockServer Notifications")
            .createNotification(balloonContent(shown), type)
        if (details != null) {
            notification.addAction(NotificationAction.createSimple("Show Full Error") {
                MockServerEditors.openTextInEditor(project, "mockserver-error.txt", details)
            })
        }
        notification.notify(project)
    }

    /**
     * The plain text a balloon shows for [error]: [lead] and [ServerError.summary] with credential values masked and
     * control and bidi characters escaped. If the text cannot be checked for credentials, only the status is shown.
     */
    fun serverErrorText(error: ServerError, lead: String? = null): String {
        val masked = masked(lead.orEmpty() + error.summary().replace("\r\n", "\n"), 2 * MAX_LOGGED_LENGTH)
            ?: return "${lead.orEmpty()}MockServer answered HTTP ${error.status} (the error is not shown: it could not be checked for credentials)"
        return ServerError.visibleText(masked)
    }

    /** The server's full text for [error], masked, bounded and with control and bidi characters escaped, or null if it says no more than the summary. */
    fun serverErrorDetails(error: ServerError): String? {
        val details = error.details?.replace("\r\n", "\n") ?: return null
        val masked = masked(details, 2 * MAX_DETAILS_LENGTH)
            ?: return "(${details.length} characters not shown: they could not be checked for credentials)"
        if (masked.length <= MAX_DETAILS_LENGTH) return ServerError.visibleText(masked)
        val kept = cut(masked, MAX_DETAILS_LENGTH)
        return ServerError.visibleText(kept) + "… (${maxOf(details.length - kept.length, 0)} more characters not shown)"
    }

    /**
     * The HTML a balloon shows for [content]: cut to [MAX_CONTENT_LENGTH] and escaped, so it reads as plain text,
     * with each line break kept.
     */
    fun balloonContent(content: String): String {
        if (content.length <= MAX_CONTENT_LENGTH) {
            return html(content)
        }
        return html(cut(content, MAX_CONTENT_LENGTH)) + "… (truncated, more in idea.log)"
    }

    /**
     * The text idea.log gets for [content]: credential-named header values masked, cut to
     * [MAX_LOGGED_LENGTH]. Never throws; if masking fails, no text is logged.
     */
    fun loggedText(content: String): String {
        val masked = masked(content, 2 * MAX_LOGGED_LENGTH)
            ?: return "(${content.length} characters not logged: they could not be checked for credentials)"
        if (content.length <= MAX_LOGGED_LENGTH && masked.length <= MAX_LOGGED_LENGTH) return masked
        val kept = cut(masked, MAX_LOGGED_LENGTH)
        return "$kept… (${maxOf(content.length - kept.length, 0)} more characters not logged)"
    }

    /** The first [checked] characters of [content] with credential values masked, or null if masking fails. */
    private fun masked(content: String, checked: Int): String? =
        try {
            CredentialMask.maskCredentialHeaders(cut(content, checked))
        } catch (e: RuntimeException) {
            null
        } catch (e: StackOverflowError) {
            null
        }

    private fun html(text: String): String = StringUtil.escapeXmlEntities(text).replace("\n", "<br>")

    private fun cut(text: String, max: Int): String {
        if (text.length <= max) return text
        val end = if (Character.isHighSurrogate(text[max - 1])) max - 1 else max
        return text.substring(0, end)
    }
}
