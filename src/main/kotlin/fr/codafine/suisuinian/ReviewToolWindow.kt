package fr.codafine.suisuinian

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.util.messages.Topic
import com.intellij.util.ui.UIUtil
import javax.swing.JEditorPane
import javax.swing.event.HyperlinkEvent

/** The dock (right side): the history of every comment. */
class ReviewToolWindowFactory : ToolWindowFactory {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = ReviewPanel(project, toolWindow.disposable)
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(panel, "", false))
    }
}

/** "Show this thread in the dock": opens the dock, scrolls to the thread and frames it. */
object DockFocus {
    fun interface Listener { fun focus(id: String) }
    val TOPIC = Topic.create("SuiSuiNian focus", Listener::class.java)
    /** Kept for a dock that isn't built yet (first open). */
    val PENDING = Key.create<String>("suisuinian.pendingFocus")
    /** Set before a store change: the dock's next render goes back to the top (after Approve, after Submit). */
    val TOP = Key.create<Boolean>("suisuinian.scrollTop")

    fun toTop(project: Project) = project.putUserData(TOP, true)

    fun show(project: Project, id: String) {
        project.putUserData(PENDING, id)
        ToolWindowManager.getInstance(project).getToolWindow("Coin-coin")?.show {
            project.messageBus.syncPublisher(TOPIC).focus(id)
        }
    }
}

class ReviewPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true) {
    private val store = ReviewStore.get(project)
    private val expanded = mutableSetOf<String>()   // unfolded code blocks
    private var focusedId: String? = null
    private val view = JEditorPane().apply {
        editorKit = StatusStyle.spaciousKit(ThreadHtml.LINE_SPACING)
        isEditable = false
        // New text must not move the view (by default the caret goes to the end → scrolls to the bottom).
        (caret as? javax.swing.text.DefaultCaret)?.updatePolicy = javax.swing.text.DefaultCaret.NEVER_UPDATE
        addHyperlinkListener { if (it.eventType == HyperlinkEvent.EventType.ACTIVATED) onLink(it.description) }
    }
    private val scroll = JBScrollPane(view)

    init {
        val am = ActionManager.getInstance()
        val group = DefaultActionGroup().apply {
            add(am.getAction("SuiSuiNian.Submit"))
            add(am.getAction("SuiSuiNian.Pull"))
            add(am.getAction("SuiSuiNian.Sync"))
            addSeparator()
            add(am.getAction("SuiSuiNian.Import"))
            add(am.getAction("SuiSuiNian.ReviewPrompt"))
            add(am.getAction("SuiSuiNian.Cleanup"))
            add(am.getAction("SuiSuiNian.ExportNotes"))
            addSeparator()
            add(object : DumbAwareAction("Resolve All", "Mark every 🟢 changed thread as resolved", AllIcons.Actions.Checked) {
                override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.BGT
                override fun update(e: AnActionEvent) { e.presentation.isEnabled = store.threads.any { it.status == Status.CHANGED } }
                override fun actionPerformed(e: AnActionEvent) = resolve(project, store.threads)
            })
            add(object : DumbAwareAction("Clear Resolved", "Remove resolved threads", AllIcons.Actions.GC) {
                override fun actionPerformed(e: AnActionEvent) = store.clearResolved()
            })
            add(scopeToggle(ChangeContext.Scope.BRANCH, "Show Whole Branch",
                "Also show the threads of the other commits of this branch (upstream..HEAD)", AllIcons.Vcs.Branch))
            add(scopeToggle(ChangeContext.Scope.ALL, "Show All Commits",
                "Show every thread, from any commit or branch", AllIcons.Actions.ShowAsTree))
            add(object : DumbAwareAction("Reload", "Re-read .suisuinian/threads.json", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) { store.reload(); ChangeContext.get(project).refreshAsync() }
            })
        }
        val toolbar = am.createActionToolbar("SuiSuiNian", group, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        setContent(scroll)
        val bus = project.messageBus.connect(parent)
        bus.subscribe(ReviewStore.TOPIC, ReviewListener {
            ApplicationManager.getApplication().invokeLater { if (!project.isDisposed) render() }
        })
        bus.subscribe(DockFocus.TOPIC, DockFocus.Listener { id -> focus(id) })
        project.getUserData(DockFocus.PENDING)?.let { focusedId = it }
        render()
        focusedId?.let { id -> ApplicationManager.getApplication().invokeLater { scrollTo(id) } }
    }

    /** On = this scope. Off: Whole Branch (the default) → only the current commit; All Commits → back to the branch. */
    private fun scopeToggle(scope: ChangeContext.Scope, text: String, desc: String, icon: javax.swing.Icon) =
        object : com.intellij.openapi.actionSystem.ToggleAction(text, desc, icon) {
            override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.BGT
            override fun isSelected(e: AnActionEvent) = ChangeContext.get(project).scope == scope
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                ChangeContext.get(project).scope = when {
                    state -> scope
                    scope == ChangeContext.Scope.ALL -> ChangeContext.Scope.BRANCH
                    else -> ChangeContext.Scope.COMMIT
                }
            }
        }

    private fun focus(id: String) {
        project.putUserData(DockFocus.PENDING, null)
        focusedId = id
        render(keepScroll = false)
        ApplicationManager.getApplication().invokeLater { scrollTo(id) }
    }

    private fun scrollTo(id: String) = view.scrollToReference("t-$id")

    private fun render(keepScroll: Boolean = true) {
        val fg = StatusStyle.hex(UIUtil.getLabelForeground())
        // Top to bottom: your turn (🟣 🟠 🟢, you haven't answered) → you answered, the AI's turn (🟡) → references → resolved (⚫).
        // A choice clicked but not submitted yet (Acknowledge, Approve: ⏳) counts as answered → group 2.
        fun group(t: ReviewThread) = if (t.queued != null && t.status != Status.RESOLVED) 1 else when (t.status) {
            Status.PROPOSED, Status.EXPLAINED, Status.CHANGED -> 0
            Status.WAITING -> 1
            Status.REFERENCE -> 2
            Status.RESOLVED -> 3
        }
        val threads = store.threads.sortedWith(compareBy({ group(it) }, { it.file }, { it.startLine }))
        val html = buildString {
            append("<html><body style='font-family:sans-serif;color:$fg;margin:10px'>")
            val ctx = ChangeContext.get(project)
            ctx.head?.let { h ->
                val muted = if (com.intellij.ui.JBColor.isBright()) "#6e6e6e" else "#8c8c8c"
                append("<div style='color:$muted;margin-bottom:10px'>Commit: <b>${ReplyRenderer.esc(h.subject.take(70))}</b>")
                when (ctx.scope) {
                    ChangeContext.Scope.BRANCH -> append(" + the ${ctx.chain.size - 1} commit(s) below it in the branch")
                    ChangeContext.Scope.ALL -> append(" · showing every commit")
                    else -> {}
                }
                val hidden = store.hiddenCount
                if (hidden > 0) append("<br>$hidden thread(s) on other commits of this branch or on other branches are hidden (saved, they come back with their commit).")
                append("</div>")
            }
            val changed = threads.count { it.status == Status.CHANGED }
            if (changed > 0) {
                val green = StatusStyle.hex(StatusStyle.color(Status.CHANGED))
                append("<div style='margin-bottom:12px'><a href='resolveall:' style='color:$green'><b>✔ Resolve all</b></a>" +
                    " <span style='color:$fg'>($changed changed thread${if (changed > 1) "s" else ""})</span></div>")
            }
            if (threads.isEmpty()) append("<p>No comments yet.<br>Select lines in the editor → right-click → " +
                "<b>Add Review Comment…</b> (Ctrl+Alt+Shift+C), then <b>Submit</b>.</p>")
            for (t in threads) {
                append(ThreadHtml.render(project, t, expanded, focused = t.id == focusedId))
                append("<hr style='margin-top:14px;margin-bottom:14px'>")
            }
            append("</body></html>")
        }
        val viewport = scroll.viewport
        val pos = viewport.viewPosition
        view.text = html
        // Several renders can follow one change (each card choice applied…): all of them go to the top,
        // the flag is cleared once they're done.
        val top = project.getUserData(DockFocus.TOP) == true
        if (top || keepScroll) ApplicationManager.getApplication().invokeLater {
            if (top) { viewport.viewPosition = java.awt.Point(0, 0); project.putUserData(DockFocus.TOP, null) }
            else viewport.viewPosition = pos
        }
    }

    private fun onLink(link: String) {
        val (cmd, id) = link.split(':', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        if (cmd == "resolveall") { resolve(project, store.threads); return }
        if (cmd == "fold") { if (!expanded.remove(id)) expanded.add(id); render(); return }
        handleCommonLink(project, cmd, id)
    }
}
