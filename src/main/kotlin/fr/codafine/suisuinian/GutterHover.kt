package fr.codafine.suisuinian

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.EditorMouseMotionListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Dimension
import java.awt.Point
import java.awt.event.MouseEvent
import javax.swing.JEditorPane
import javax.swing.Timer

/**
 * Hover the colored line numbers → the conversation pops up next to them.
 * Click them → the dock opens on that conversation, ready to reply.
 */
class GutterHover(private val editor: Editor) : EditorMouseMotionListener, EditorMouseListener {
    private var popup: JBPopup? = null
    private var shownId: String? = null
    private var waitingId: String? = null
    private val timer = Timer(300) { showPending() }.apply { isRepeats = false }
    private var lastEvent: MouseEvent? = null

    private fun threadAt(e: EditorMouseEvent): ReviewThread? {
        if (e.area == null || e.area == EditorMouseEventArea.EDITING_AREA) return null
        val project = editor.project ?: return null
        val vf = FileDocumentManager.getInstance().getFile(editor.document) ?: return null
        val line = editor.xyToLogicalPosition(e.mouseEvent.point).line + 1
        return ReviewStore.get(project).threadsFor(relativePath(project, vf))
            .filter { it.status != Status.RESOLVED && line in it.startLine..maxOf(it.startLine, it.endLine) }
            .minByOrNull { StatusStyle.urgency(it.status) }
    }

    override fun mouseMoved(e: EditorMouseEvent) {
        val t = threadAt(e)
        if (t == null) { hide(); return }
        if (t.id == shownId) return
        hide()
        waitingId = t.id
        lastEvent = e.mouseEvent
        timer.restart()
    }

    override fun mouseExited(e: EditorMouseEvent) = hide()

    override fun mousePressed(e: EditorMouseEvent) {
        val me = e.mouseEvent
        if (me.button != MouseEvent.BUTTON1 || me.clickCount != 1 || me.isShiftDown || me.isControlDown || me.isAltDown) return
        val t = threadAt(e) ?: return
        // Plain click on a commented line number: go to the conversation (and don't select the line).
        e.consume()
        hide()
        val project = editor.project ?: return
        DockFocus.show(project, t.id)
    }

    private fun showPending() {
        val id = waitingId ?: return
        val me = lastEvent ?: return
        val project = editor.project ?: return
        val t = ReviewStore.get(project).threads.find { it.id == id } ?: return
        val pane = JEditorPane().apply {
            editorKit = StatusStyle.spaciousKit(ThreadHtml.LINE_SPACING)
            isEditable = false
            background = UIUtil.getToolTipBackground()
            text = "<html><body style='font-family:sans-serif;margin:10px;color:" +
                StatusStyle.hex(UIUtil.getToolTipForeground()) + "'>" +
                ThreadHtml.render(project, t, emptySet(), withActions = false) +
                "<div style='margin-top:10px;color:#8c8c8c'>Click the line numbers to reply in the dock</div></body></html>"
        }
        val width = JBUI.scale(480)
        pane.setSize(width, Short.MAX_VALUE.toInt())
        val height = minOf(pane.preferredSize.height + 4, JBUI.scale(420))
        val scroll = JBScrollPane(pane).apply { preferredSize = Dimension(width, height); border = JBUI.Borders.empty() }
        val gutter = me.component
        val lineY = editor.logicalPositionToXY(LogicalPosition(t.startLine - 1, 0)).y
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(scroll, null)
            .setRequestFocus(false).setFocusable(false).setResizable(false).setMovable(false)
            .setCancelOnClickOutside(true).setCancelOnWindowDeactivation(true)
            .createPopup()
        popup!!.show(RelativePoint(gutter, Point(gutter.width + JBUI.scale(4), lineY)))
        shownId = id
    }

    private fun hide() {
        timer.stop()
        waitingId = null
        popup?.cancel()
        popup = null
        shownId = null
    }
}
