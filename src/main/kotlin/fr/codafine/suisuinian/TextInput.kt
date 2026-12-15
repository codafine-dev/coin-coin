package fr.codafine.suisuinian

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.WindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants

/**
 * Like Messages.showMultilineInputDialog, but long lines wrap at the edge of the box
 * instead of growing a horizontal scrollbar. Returns null on Cancel.
 */
fun askText(project: Project, message: String, title: String, initial: String = ""): String? {
    val dialog = TextInputDialog(project, message, title, initial)
    return if (dialog.showAndGet()) dialog.text else null
}

// The parent is the IDE window itself, not whatever popup or link opened the box.
// Under Wayland a program can't place its own windows: GNOME centres a dialog only
// on the window it is attached to, otherwise it puts it in the top-left corner.
private class TextInputDialog(project: Project, private val message: String, title: String, initial: String) :
    DialogWrapper(project, WindowManager.getInstance().getFrame(project)?.rootPane, true, IdeModalityType.IDE) {
    private val area = JBTextArea(initial, 3, 60).apply {
        lineWrap = true
        wrapStyleWord = true
    }
    val text: String get() = area.text

    init {
        this.title = title
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
        add(JBLabel("<html>" + StringUtil.escapeXmlEntities(message).replace("\n", "<br>") + "</html>"), BorderLayout.NORTH)
        add(JBScrollPane(area, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER).apply {
            preferredSize = Dimension(JBUI.scale(560), JBUI.scale(70))
        }, BorderLayout.CENTER)
    }

    override fun getPreferredFocusedComponent(): JComponent = area
}
