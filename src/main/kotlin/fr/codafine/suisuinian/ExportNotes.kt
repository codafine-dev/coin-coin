package fr.codafine.suisuinian

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import java.io.File
import javax.swing.JComponent

/**
 * ⭐ → CLAUDE.md in one click. Builds one bullet per starred thread (not exported yet),
 * lets you edit the text, then appends it under "## Notes from Coin-coin reviews" (one Ctrl+Z).
 * Exported threads show ★ and are not exported again.
 */
object ExportNotes {
    const val HEADING = "## Notes from Coin-coin reviews"

    fun pending(project: Project) = ReviewStore.get(project).threads.filter { it.worthNoting && !it.noted }

    fun draft(threads: List<ReviewThread>): String = threads.joinToString("\n") { t ->
        val where = if (t.startLine > 0) "${t.file}:${t.startLine}" else t.file
        // The decision if there is one, else the AI's last answer, else the first comment.
        val decision = t.messages.lastOrNull { it.type == MsgType.DONE || it.type == MsgType.ACK }?.text
            ?.substringAfter("决定：")
        val ai = t.messages.lastOrNull { it.authorKind == AuthorKind.AI }?.text?.let { org.jsoup.Jsoup.parse(it).text() }
        val text = (decision ?: ai ?: t.messages.firstOrNull()?.text ?: "").replace(Regex("\\s+"), " ").trim()
        "- ${text.take(400)} (`$where`)"
    }

    fun append(project: Project, threads: List<ReviewThread>, text: String) {
        val base = project.basePath ?: return
        val io = File(base, "CLAUDE.md")
        if (!io.exists()) io.writeText("# CLAUDE.md\n")
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(io) ?: return
        val doc = FileDocumentManager.getInstance().getDocument(vf) ?: return
        WriteCommandAction.runWriteCommandAction(project, "Coin-coin: export ⭐ to CLAUDE.md", null, {
            val cur = doc.text
            val block = text.trim() + "\n"
            val at = cur.indexOf(HEADING)
            if (at >= 0) {
                // Add at the end of that section (before the next "## " heading).
                val next = Regex("(?m)^## ").find(cur, at + HEADING.length)?.range?.first ?: cur.length
                val insertAt = next
                val before = cur.substring(0, insertAt)
                doc.insertString(insertAt, (if (before.endsWith("\n")) "" else "\n") + block + if (insertAt < cur.length) "\n" else "")
            } else {
                doc.insertString(cur.length, (if (cur.endsWith("\n")) "\n" else "\n\n") + HEADING + "\n\n" + block)
            }
        })
        FileDocumentManager.getInstance().saveDocument(doc)
        val ids = threads.map { it.id }.toSet()
        ReviewStore.get(project).updateAll { list -> list.filter { it.id in ids }.forEach { it.noted = true } }
        FileEditorManager.getInstance(project).openTextEditor(OpenFileDescriptor(project, vf, doc.textLength), true)
        notify(project, "Added ${threads.size} note(s) to CLAUDE.md. Ctrl+Z in that file to undo.")
    }
}

class ExportNotesAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val p = e.project
        e.presentation.isEnabled = p != null && ExportNotes.pending(p).isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val threads = ExportNotes.pending(project)
        if (threads.isEmpty()) { notify(project, "No ⭐ thread to export."); return }
        val dlg = ExportNotesDialog(project, threads.size, ExportNotes.draft(threads))
        if (dlg.showAndGet()) ExportNotes.append(project, threads, dlg.text)
    }
}

private class ExportNotesDialog(project: Project, private val n: Int, draft: String) : DialogWrapper(project) {
    private val area = JBTextArea(draft, 14, 90).apply { lineWrap = true; wrapStyleWord = true }
    val text: String get() = area.text

    init {
        title = "Export ⭐ to CLAUDE.md"
        setOKButtonText("Add to CLAUDE.md")
        init()
    }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
        .addComponent(JBLabel("<html>$n starred thread(s). Edit the notes as you want them in CLAUDE.md.<br>" +
            "They go under <code>${ExportNotes.HEADING}</code>.</html>"))
        .addComponent(JBScrollPane(area).apply { preferredSize = Dimension(JBUI.scale(760), JBUI.scale(300)) })
        .panel
}
