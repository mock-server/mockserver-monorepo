package com.mockserver.jetbrains

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil

/**
 * Shared balloon-notification helper for the MockServer actions. It is the ONLY place
 * the plugin creates a notification, because IntelliJ renders notification content as
 * HTML and callers pass text MockServer (or a proxied service) sent back: every caller's
 * text is escaped and bounded here, so none can forget to.
 */
object MockServerNotifier {

    /** Longest text a balloon shows; a longer text is cut, and up to [MAX_LOGGED_LENGTH] of it goes to idea.log. */
    const val MAX_CONTENT_LENGTH = 500

    /** Longest text written to idea.log for one notification, after credential-named header values are masked. */
    const val MAX_LOGGED_LENGTH = 4 * 1024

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

    /** The HTML a balloon shows for [content]: cut to [MAX_CONTENT_LENGTH] and escaped, so it reads as plain text. */
    fun balloonContent(content: String): String {
        if (content.length <= MAX_CONTENT_LENGTH) {
            return StringUtil.escapeXmlEntities(content)
        }
        return StringUtil.escapeXmlEntities(cut(content, MAX_CONTENT_LENGTH)) + "… (truncated, more in idea.log)"
    }

    /**
     * The text idea.log gets for [content]: credential-named header values masked, cut to
     * [MAX_LOGGED_LENGTH]. Never throws; if masking fails, no text is logged.
     */
    fun loggedText(content: String): String {
        val masked = try {
            CredentialMask.maskCredentialHeaders(cut(content, 2 * MAX_LOGGED_LENGTH))
        } catch (e: RuntimeException) {
            null
        } catch (e: StackOverflowError) {
            null
        } ?: return "(${content.length} characters not logged: they could not be checked for credentials)"
        if (content.length <= MAX_LOGGED_LENGTH && masked.length <= MAX_LOGGED_LENGTH) return masked
        val kept = cut(masked, MAX_LOGGED_LENGTH)
        return "$kept… (${maxOf(content.length - kept.length, 0)} more characters not logged)"
    }

    private fun cut(text: String, max: Int): String {
        if (text.length <= max) return text
        val end = if (Character.isHighSurrogate(text[max - 1])) max - 1 else max
        return text.substring(0, end)
    }
}
