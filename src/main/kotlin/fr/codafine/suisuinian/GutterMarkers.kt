package fr.codafine.suisuinian

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.LineMarkerRendererEx
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import java.awt.AlphaComposite
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import javax.swing.Icon

/**
 * On every commented line: the line numbers get a band in the status color
 * (purple = new answer, amber = draft, …), a faint tint on the code, and a dot icon with the thread as tooltip.
 */
object GutterMarkers {
    private val KEY = Key.create<List<RangeHighlighter>>("suisuinian.markers")
    private val subscribed = mutableSetOf<String>()

    fun refresh(editor: Editor) {
        val project = editor.project ?: return
        if (editor.isDisposed) return
        editor.getUserData(KEY)?.forEach { editor.markupModel.removeHighlighter(it) }
        val vfile = commentableFile(editor) ?: return   // not the old side of a diff: its lines don't match
        val doc = editor.document
        val markers = mutableListOf<RangeHighlighter>()
        for (t in ReviewStore.get(project).threadsFor(relativePath(project, vfile))) {
            if (t.status == Status.RESOLVED || t.startLine !in 1..doc.lineCount) continue
            val first = t.startLine - 1
            val last = (t.endLine - 1).coerceIn(first, doc.lineCount - 1)
            val color = StatusStyle.color(t.status)
            val attrs = TextAttributes().apply {
                backgroundColor = StatusStyle.mix(editor.colorsScheme.defaultBackground, color, 0.10)
                errorStripeColor = color   // the mark on the scrollbar
            }
            markers += editor.markupModel.addRangeHighlighter(doc.getLineStartOffset(first), doc.getLineEndOffset(last),
                HighlighterLayer.ADDITIONAL_SYNTAX, attrs, HighlighterTargetArea.LINES_IN_RANGE).apply {
                lineMarkerRenderer = Band(t.status)
                gutterIconRenderer = Renderer(t)
                // A mark on the scrollbar, in the status color (purple = new answer), with the thread as tooltip.
                isThinErrorStripeMark = false
                errorStripeTooltip = "${StatusStyle.label(t.status)} ${StatusStyle.flags(t)} — " +
                    (t.messages.lastOrNull()?.text?.let { org.jsoup.Jsoup.parse(it).text() }?.take(120) ?: "")
            }
        }
        editor.putUserData(KEY, markers)
    }

    /** Paints the status color across the gutter, behind and over the line numbers. */
    private class Band(val status: Status) : LineMarkerRendererEx {
        override fun getPosition() = LineMarkerRendererEx.Position.CUSTOM
        override fun paint(editor: Editor, g: Graphics, r: Rectangle) {
            val gutterWidth = (editor as? EditorEx)?.gutterComponentEx?.width ?: r.width
            val g2 = g.create() as Graphics2D
            g2.color = StatusStyle.color(status)
            g2.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.30f)
            g2.fillRect(0, r.y, gutterWidth, r.height)
            g2.composite = AlphaComposite.SrcOver
            g2.fillRect(0, r.y, 3, r.height)
            g2.dispose()
        }
    }

    private class Renderer(val t: ReviewThread) : GutterIconRenderer() {
        override fun getIcon(): Icon = StatusStyle.dot(t.status, 12)
        override fun getTooltipText(): String = "<html><b>${StatusStyle.label(t.status)}</b> ${StatusStyle.flags(t)}<br><br>" +
            t.messages.joinToString("<br><br>") {
                "<b>${it.displayName}</b>: " +
                    org.jsoup.Jsoup.parse(it.text.replace(Regex("^\\s*\\[REPONSE\\]\\s*"), "")).text()
                        .take(300).replace("&", "&amp;").replace("<", "&lt;")
            } + "</html>"
        override fun getClickAction(): AnAction = object : AnAction() {
            override fun actionPerformed(e: AnActionEvent) {
                val p = e.project ?: return
                DockFocus.show(p, t.id)
            }
        }
        override fun equals(other: Any?) = other is Renderer && other.t == t
        override fun hashCode() = t.hashCode()
    }

    class EditorListener : EditorFactoryListener {
        override fun editorCreated(event: EditorFactoryEvent) {
            val editor = event.editor
            val project = editor.project ?: return
            refresh(editor)
            // Each time a file opens: re-anchor its threads and update 💤 (stored code vs file now).
            FileDocumentManager.getInstance().getFile(editor.document)?.let { vf ->
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) CodeEdits.resync(project, relativePath(project, vf))
                }
            }
            val hover = GutterHover(editor)
            editor.addEditorMouseMotionListener(hover)
            editor.addEditorMouseListener(hover)
            synchronized(subscribed) {
                if (!subscribed.add(project.locationHash)) return
            }
            Disposer.register(project) { synchronized(subscribed) { subscribed.remove(project.locationHash) } }
            project.messageBus.connect(project).subscribe(ReviewStore.TOPIC, ReviewListener {
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    EditorFactory.getInstance().allEditors.filter { it.project == project }.forEach(::refresh)
                }
            })
        }
    }
}
