package fr.codafine.suisuinian

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.TextEditorWithPreview
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.beans.PropertyChangeListener
import java.io.File
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.event.HyperlinkEvent
import javax.swing.text.html.HTML

/**
 * Files with comments open as code on the left and the conversations on the right,
 * each conversation lined up with its lines, like comments in a Google Doc.
 */
object SideBySide {
    const val TYPE_ID = "suisuinian-side"

    /** Open [relPath] at [line], in the side-by-side editor (reopen the file if it was open without it). */
    fun open(project: Project, relPath: String, line: Int) {
        val vf = LocalFileSystem.getInstance().findFileByIoFile(File(project.basePath, relPath)) ?: return
        val fem = FileEditorManager.getInstance(project)
        if (fem.isFileOpen(vf) && fem.getAllEditors(vf).none { it is SideBySideEditor } &&
            ReviewStore.get(project).threadsFor(relPath).isNotEmpty()) fem.closeFile(vf)
        OpenFileDescriptor(project, vf, maxOf(line - 1, 0), 0).navigate(true)
    }
}

class SideBySideProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile): Boolean =
        file.isInLocalFileSystem && !file.isDirectory &&
            ReviewStore.get(project).threadsFor(relativePath(project, file)).isNotEmpty()

    override fun createEditor(project: Project, file: VirtualFile): FileEditor {
        val text = TextEditorProvider.getInstance().createEditor(project, file) as TextEditor
        return SideBySideEditor(text, ThreadsSideEditor(project, file, text.editor))
    }

    override fun getEditorTypeId() = SideBySide.TYPE_ID
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/** Code + conversations. The toolbar at the top right switches: code only / both / conversations only. */
class SideBySideEditor(text: TextEditor, side: ThreadsSideEditor) :
    TextEditorWithPreview(text, side, "Coin-coin", Layout.SHOW_EDITOR_AND_PREVIEW)

class ThreadsSideEditor(project: Project, private val file: VirtualFile, editor: Editor) : UserDataHolderBase(), FileEditor {
    private val panel = ThreadsSidePanel(project, file, editor, this)
    override fun getComponent(): JComponent = panel
    override fun getPreferredFocusedComponent(): JComponent? = null
    override fun getName() = "Conversations"
    override fun getFile() = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = file.isValid
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {}
}

/** The right column. Cards follow the editor's scroll so each stays next to its lines. */
class ThreadsSidePanel(
    private val project: Project,
    file: VirtualFile,
    private val editor: Editor,
    parent: Disposable,
) : JPanel(null) {
    private val store = ReviewStore.get(project)
    private val rel = relativePath(project, file)
    private val code = CodeHtml(project)
    private val expanded = mutableSetOf<String>()
    private val cards = mutableListOf<Card>()
    private var hoverMark: RangeHighlighter? = null

    init {
        background = StatusStyle.mix(EditorColorsManager.getInstance().globalScheme.defaultBackground,
            UIUtil.getPanelBackground(), 0.5)
        border = JBUI.Borders.customLineLeft(JBColor.border())
        editor.scrollingModel.addVisibleAreaListener({ relayout() }, parent)
        editor.document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) = relayout()
        }, parent)
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) { cards.forEach { it.measured = -1 }; relayout() }
        })
        // Scrolling over the conversations scrolls the code too.
        addMouseWheelListener { e ->
            val sm = editor.scrollingModel
            sm.scrollVertically(sm.verticalScrollOffset + e.unitsToScroll * editor.lineHeight)
        }
        project.messageBus.connect(parent).subscribe(ReviewStore.TOPIC, ReviewListener {
            ApplicationManager.getApplication().invokeLater { if (!project.isDisposed) rebuild() }
        })
        rebuild()
    }

    private fun rebuild() {
        removeAll(); cards.clear()
        for (t in store.threadsFor(rel).sortedBy { it.startLine }) {
            val c = Card(t); cards += c; add(c)
        }
        relayout(); repaint()
    }

    private fun relayout() {
        val gap = JBUI.scale(8)
        val w = width - 2 * gap
        if (w <= 40) return
        val top = editor.scrollingModel.verticalScrollOffset
        var nextFree = Int.MIN_VALUE
        for (c in cards) {
            val line = (c.thread.startLine - 1).coerceIn(0, maxOf(0, editor.document.lineCount - 1))
            val want = editor.logicalPositionToXY(LogicalPosition(line, 0)).y - top
            val y = maxOf(want, nextFree)
            val h = c.heightFor(w)
            c.setBounds(gap, y, w, h)
            nextFree = y + h + gap
        }
        repaint()
    }

    private fun linesRange(t: ReviewThread): IntRange {
        val last = maxOf(0, editor.document.lineCount - 1)
        return (t.startLine - 1).coerceIn(0, last)..(t.endLine - 1).coerceIn(0, last)
    }

    private fun highlightLines(t: ReviewThread) {
        clearHover()
        val r = linesRange(t)
        val doc = editor.document
        val attrs = TextAttributes().apply {
            backgroundColor = StatusStyle.mix(editor.colorsScheme.defaultBackground, StatusStyle.color(t.status), 0.28)
        }
        hoverMark = editor.markupModel.addRangeHighlighter(doc.getLineStartOffset(r.first), doc.getLineEndOffset(r.last),
            HighlighterLayer.SELECTION - 1, attrs, HighlighterTargetArea.LINES_IN_RANGE)
    }

    private fun clearHover() { hoverMark?.let { editor.markupModel.removeHighlighter(it) }; hoverMark = null }

    private fun goTo(t: ReviewThread) {
        editor.caretModel.moveToLogicalPosition(LogicalPosition(linesRange(t).first, 0))
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
    }

    /** One conversation: status stripe on the left, messages, links. */
    private inner class Card(val thread: ReviewThread) : JPanel(BorderLayout()) {
        var measured = -1
        private var measuredWidth = -1
        private val accent: Color = StatusStyle.color(thread.status)
        private val pane = JEditorPane().apply {
            editorKit = StatusStyle.spaciousKit(ThreadHtml.LINE_SPACING)
            isEditable = false
            isOpaque = false
            (caret as? javax.swing.text.DefaultCaret)?.updatePolicy = javax.swing.text.DefaultCaret.NEVER_UPDATE
            text = html()
            addHyperlinkListener { e ->
                if (e.eventType != HyperlinkEvent.EventType.ACTIVATED) return@addHyperlinkListener
                val (cmd, id) = e.description.split(':', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                if (cmd == "fold") { if (!expanded.remove(id)) expanded.add(id); rebuild() }
                else handleCommonLink(project, cmd, id)
            }
        }

        init {
            isOpaque = false
            border = JBUI.Borders.empty(8, 14, 8, 10)
            add(pane, BorderLayout.CENTER)
            val mouse = object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) = highlightLines(thread)
                override fun mouseExited(e: MouseEvent) {
                    if (!this@Card.contains(javax.swing.SwingUtilities.convertPoint(e.component, e.point, this@Card))) clearHover()
                }
                override fun mouseClicked(e: MouseEvent) { if (!onLink(e)) goTo(thread) }
            }
            addMouseListener(mouse); pane.addMouseListener(mouse)
            toolTipText = null
        }

        private fun onLink(e: MouseEvent): Boolean {
            if (e.component !== pane) return false
            val pos = pane.viewToModel2D(e.point)
            val doc = pane.document as? javax.swing.text.html.HTMLDocument ?: return false
            val el = doc.getCharacterElement(pos)
            return el.attributes.getAttribute(HTML.Tag.A) != null
        }

        fun heightFor(w: Int): Int {
            if (measured < 0 || measuredWidth != w) {
                val ins = insets
                pane.setSize(Dimension(w - ins.left - ins.right, Short.MAX_VALUE.toInt()))
                measured = pane.preferredSize.height + ins.top + ins.bottom
                measuredWidth = w
            }
            return measured
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(10)
            val done = thread.status == Status.RESOLVED
            val base = EditorColorsManager.getInstance().globalScheme.defaultBackground
            g2.color = if (done) StatusStyle.mix(base, Color.GRAY, 0.12) else StatusStyle.mix(base, accent, 0.07)
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.color = StatusStyle.mix(base, accent, if (done) 0.25 else 0.45)
            g2.stroke = BasicStroke(1f)
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.color = accent
            g2.fillRoundRect(0, 0, JBUI.scale(5), height - 1, JBUI.scale(5), JBUI.scale(5))
            g2.dispose()
            super.paintComponent(g)
        }

        private fun html(): String {
            val fg = StatusStyle.hex(UIUtil.getLabelForeground())
            return "<html><body style='font-family:sans-serif;color:$fg;margin:0'>" +
                ThreadHtml.render(project, thread, expanded, compact = true) + "</body></html>"
        }
    }
}
