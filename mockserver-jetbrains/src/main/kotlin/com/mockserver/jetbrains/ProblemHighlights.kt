package com.mockserver.jetbrains

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.text.StringUtil
import javax.swing.Icon

/**
 * Marks, in an editor, each problem a rejected load placed in its text: an error highlight with a gutter icon and an
 * error-stripe mark, whose tooltip is the server's message and hint. The marks go at the next edit of the document or
 * the next load. Call on the EDT.
 */
object ProblemHighlights {

    private val SHOWN = Key.create<Disposable>("mockserver.problemHighlights")

    /** Replaces the marks in [editor] with one per [placed] problem; none when the list is empty. */
    fun show(project: Project, editor: Editor, placed: List<ProblemPlacement.Placed>) {
        clear(editor)
        if (placed.isEmpty() || editor.isDisposed) return
        val attributes = EditorColorsManager.getInstance().globalScheme.getAttributes(CodeInsightColors.ERRORS_ATTRIBUTES)
        val length = editor.document.textLength
        val highlighters = placed.map { problem ->
            val start = problem.start.coerceIn(0, length)
            val end = problem.end.coerceIn(start, length)
            val tooltip = tooltipHtml(problem.message)
            editor.markupModel.addRangeHighlighter(start, end, HighlighterLayer.ERROR, attributes, HighlighterTargetArea.EXACT_RANGE).apply {
                errorStripeTooltip = tooltip
                gutterIconRenderer = ProblemGutterIcon(tooltip)
            }
        }
        val shown = Disposer.newDisposable("MockServer problem highlights")
        Disposer.register(shown) {
            highlighters.filter(RangeHighlighter::isValid).forEach(editor.markupModel::removeHighlighter)
        }
        editor.document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) = clear(editor)
        }, shown)
        // the document outlives the editor, so the project bounds the listener when no edit comes
        Disposer.register(project, shown)
        editor.putUserData(SHOWN, shown)
    }

    /** Removes the marks [show] put in [editor]. */
    fun clear(editor: Editor) {
        val shown = editor.getUserData(SHOWN) ?: return
        editor.putUserData(SHOWN, null)
        Disposer.dispose(shown)
    }

    /** IntelliJ renders these tooltips as HTML, so the server's words are escaped to read as plain text. */
    fun tooltipHtml(message: String): String =
        StringUtil.escapeXmlEntities(MockServerNotifier.loggedText(message)).replace("\n", "<br>")

    private class ProblemGutterIcon(private val tooltip: String) : GutterIconRenderer() {
        override fun getIcon(): Icon = AllIcons.General.Error
        override fun getTooltipText(): String = tooltip
        override fun equals(other: Any?): Boolean = other is ProblemGutterIcon && other.tooltip == tooltip
        override fun hashCode(): Int = tooltip.hashCode()
    }
}
