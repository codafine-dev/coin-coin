package fr.codafine.suisuinian

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import java.awt.datatransfer.StringSelection

// Warnings and errors stay on screen until closed: a "Can't apply" that fades away
// looks like an Approve that did nothing.
fun notify(project: Project, text: String, type: NotificationType = NotificationType.INFORMATION) =
    NotificationGroupManager.getInstance()
        .getNotificationGroup(if (type == NotificationType.INFORMATION) "SuiSuiNian" else "SuiSuiNian.Sticky")
        .createNotification(text, type).notify(project)

fun relativePath(project: Project, file: VirtualFile): String {
    val base = project.basePath ?: return file.path
    return VfsUtilCore.getRelativePath(file, com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath(base) ?: return file.path)
        ?: file.path
}

fun showToolWindow(project: Project) = ToolWindowManager.getInstance(project).getToolWindow("Coin-coin")?.show()

/**
 * The file on disk behind this editor, or null if comments can't be anchored there.
 * Works in a normal editor and on the right side of a diff (Commit tool window, Git log):
 * that side edits the real document. The left side, or an old revision, is a copy in memory → null.
 */
fun commentableFile(editor: Editor): VirtualFile? {
    val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return null
    return file.takeIf { it.isInLocalFileSystem }
}

/** A message ending with "!" asks for a change; anything else is a question. */
fun intentOf(text: String) = if (text.trimEnd().endsWith("!")) MsgType.REQUEST else MsgType.QUESTION

/** Select lines → write a comment → a 🟡 thread (waits for the AI). */
class AddCommentAction : AddOnSelectionAction(reference = false)

/** Select lines → a 📌 reference: sent to the AI as context with the questions, no reply expected. */
class AddReferenceAction : AddOnSelectionAction(reference = true)

abstract class AddOnSelectionAction(private val reference: Boolean) : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        val target = editor?.let { commentableFile(it) }
        e.presentation.isEnabled = e.project != null && target != null
        // In a diff, the old side is a copy in memory: its line numbers don't match the file on disk.
        if (editor != null && target == null && editor.editorKind == EditorKind.DIFF)
            e.presentation.description = "Comment on the right side of the diff (the current version)"
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        commentOnSelection(project, editor, reference)
    }
}

/** Comment (or 📌 reference) on the selected lines of [editor], or on the caret line. Used by the menu and the buddy pop-up. */
fun commentOnSelection(project: Project, editor: Editor, reference: Boolean) {
    val vfile = commentableFile(editor) ?: return
    val inDiff = editor.editorKind == EditorKind.DIFF
    val doc = editor.document
    val sel = editor.selectionModel
    val startLine = doc.getLineNumber(if (sel.hasSelection()) sel.selectionStart else editor.caretModel.offset)
    var endLine = doc.getLineNumber(if (sel.hasSelection()) sel.selectionEnd else editor.caretModel.offset)
    // A selection that ends at column 0 of the next line doesn't really include that line.
    if (sel.hasSelection() && endLine > startLine && doc.getLineStartOffset(endLine) == sel.selectionEnd) endLine--
    // Not from a diff: you are reviewing the change there, so stay in the diff (the gutter shows the thread).
    addThread(project, vfile, doc, startLine, endLine, reference, openSideBySide = !inDiff)
}

/**
 * Asks for the comment, then saves the thread on lines [startLine]..[endLine] (0-based) of [vfile].
 * [quote] = the text selected in the HTML preview, kept so the preview can highlight it and Claude knows what you meant.
 */
fun addThread(project: Project, vfile: VirtualFile, doc: Document, startLine: Int, endLine: Int, reference: Boolean,
              quote: String? = null, openSideBySide: Boolean = true) {
    val code = doc.getText(com.intellij.openapi.util.TextRange(doc.getLineStartOffset(startLine), doc.getLineEndOffset(endLine)))
    val label = if (startLine == endLine) "line ${startLine + 1}" else "lines ${startLine + 1}-${endLine + 1}"
    val on = if (quote != null) "«${quote.take(80)}${if (quote.length > 80) "…" else ""}» (${vfile.name}, $label)" else "${vfile.name}, $label"
    val text = if (reference) askText(project,
        "Reference on $on. The AI gets this code as context, it won't reply to it.\n" +
            "Optional note (why it matters, e.g. \"same pattern as here\"):",
        "Add Reference")?.trim() ?: return
    else askText(project,
        "Your comment on $on.\nEnd with ? for a question, ! to ask for a change.",
        "Add Review Comment")?.trim()
    if (!reference && text.isNullOrEmpty()) return

    val thread = ReviewThread(file = relativePath(project, vfile), startLine = startLine + 1, endLine = endLine + 1, code = code,
        status = if (reference) Status.REFERENCE else Status.WAITING)
    thread.quote = quote
    thread.messages.add(if (reference) Message("Lin", text.orEmpty().ifEmpty { "(reference)" }, kind = AuthorKind.ME, type = MsgType.REFERENCE)
        else Message("Lin", text!!, kind = AuthorKind.ME, type = intentOf(text)))
    val firstInFile = ReviewStore.get(project).threadsFor(thread.file).isEmpty()
    thread.changeId = ChangeContext.get(project).head?.changeId
    ReviewStore.get(project).add(thread)
    ChangeContext.get(project).assign(listOf(thread))
    // First comment in this file: reopen it side by side so the comment shows next to the code.
    if (firstInFile && openSideBySide) SideBySide.open(project, thread.file, thread.startLine)
}

/**
 * Send every 🟡 thread to Claude in one run. Replies land as 🟣 (explained) or 🟠 (proposed change).
 * Claude also checks the code you wrote since the last Submit: fine → nothing; to change → a new 🟣 thread + patch.
 */
class SubmitAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val p = e.project
        // Always on: even with no thread waiting, Submit checks the code you wrote since the last one.
        e.presentation.isEnabled = p != null && ReviewStore.get(p).threads.none { it.busy }
        e.presentation.text = "Submit Comments to ${aiName()}"
    }

    override fun actionPerformed(e: AnActionEvent) { submit(e.project ?: return) }

    companion object {
        fun submit(project: Project) {
            val store = ReviewStore.get(project)
            val base = project.basePath ?: return
            FileDocumentManager.getInstance().saveAllDocuments()
            // Your choices on the cards first (Acknowledge, Approve the patch, Looks good): they need no AI.
            if (store.threads.any { it.queued != null || it.autoApply }) DockFocus.toTop(project)
            val done = applyQueued(project)
            // Re-anchor first, so Claude gets the right lines and the 💤 marks are fresh.
            store.threads.filter { it.status == Status.WAITING || it.status == Status.REFERENCE }.map { it.file }.distinct().forEach { CodeEdits.resync(project, it) }
            val todo = store.threads.filter { it.status == Status.WAITING && !it.busy }
            store.updateAll { list -> list.filter { t -> todo.any { it.id == t.id } }.forEach { it.busy = true; it.lastError = null } }

            if (done > 0 && todo.isNotEmpty()) notify(project, "$done choice(s) applied. ${aiName()} is now reading ${todo.size} comment(s)…")
            val title = if (todo.isEmpty()) "${aiName()} is checking your new code…" else "${aiName()} is reading ${todo.size} comment(s) and your new code…"
            object : Task.Backgroundable(project, title, true) {
                override fun run(indicator: ProgressIndicator) {
                    // Your code since the last Submit (first time: since the review branch).
                    val tree = OwnCode.snapshot(base)
                    val newCode = tree?.let { OwnCode.diffSince(project, base, it) }.orEmpty()
                    if (todo.isEmpty() && newCode.isBlank()) {
                        tree?.let { OwnCode.saveSnapshot(project, it) }
                        notify(project, if (done > 0) "Done: $done choice(s) applied." else "Nothing is waiting for the AI, and no new code since the last Submit.")
                        return
                    }
                    val prompt = ClaudeRunner.promptForThreads(todo, store.threads.filter { it.status == Status.REFERENCE }) +
                        OwnCode.promptSection(newCode)
                    val result = try {
                        ClaudeRunner.run(base, prompt, store.claudeSession, indicator)
                    } catch (first: Exception) {
                        // An old session may be gone: try once more as a fresh conversation.
                        if (store.claudeSession == null || indicator.isCanceled) throw first
                        store.claudeSession = null
                        ClaudeRunner.run(base, prompt, null, indicator)
                    }
                    result.sessionId?.let { store.claudeSession = it }
                    DockFocus.toTop(project)
                    store.updateAll { list ->
                        for (t in list.filter { th -> todo.any { it.id == th.id } }) {
                            t.busy = false
                            val r = result.replies[t.id]
                            if (r == null) { t.lastError = "${aiName()} didn't answer this one. Submit again."; continue }
                            t.messages += Message("Claude", r.html, kind = AuthorKind.AI, type = if (r.propose) MsgType.PROPOSAL else MsgType.REPLY)
                            t.needsChoice = r.needsChoice; t.disagrees = r.disagrees
                            t.decision = r.decision
                            t.options = if (r.propose) emptyList() else r.options
                            // An explanation with edits = the patch Approve would apply, shown on the card now.
                            t.preview = if (!r.propose && r.edits.isNotEmpty()) r.edits else null
                            t.changeDecision = if (t.preview != null) r.changeDecision else null
                            t.chosenOption = null
                            t.worthNoting = t.worthNoting || r.worthNoting
                            if (r.propose) {
                                t.proposal = Proposal(org.jsoup.Jsoup.parse(r.html).text().take(200), r.edits)
                                t.status = Status.PROPOSED
                            } else t.status = Status.EXPLAINED
                        }
                    }
                    // Your new code: only what should change comes back, as new 🟣 threads with their patch.
                    val found = com.intellij.openapi.application.ReadAction.compute<List<ReviewThread>, Throwable> {
                        OwnCode.threads(project, result.findings)
                    }
                    if (found.isNotEmpty()) store.addAll(found)
                    tree?.let { OwnCode.saveSnapshot(project, it) }
                    // "Approve" was already clicked: apply the patch now (→ 🟢 + Claude's [DONE]).
                    val agreed = todo.filter { it.autoApply }.map { it.id }
                    store.updateAll { list -> list.filter { it.id in agreed }.forEach { it.autoApply = false } }
                    ApplicationManager.getApplication().invokeLater {
                        if (project.isDisposed) return@invokeLater
                        if (agreed.isNotEmpty()) DockFocus.toTop(project)
                        for (id in agreed) store.find(id)?.let {
                            when (it.status) {
                                Status.PROPOSED -> Proposals.approve(project, it)
                                Status.EXPLAINED -> closeApproved(project, it)   // no patch: nothing left to do
                                else -> {}
                            }
                        }
                    }
                    val missed = todo.count { it.id !in result.replies }
                    val proposed = result.replies.values.count { it.propose }
                    val codeNote = when {
                        newCode.isBlank() -> ""
                        found.isEmpty() -> " Your new code: nothing to change."
                        else -> " Your new code: ${found.size} thing(s) to change, see the new 🟣 thread(s)."
                    }
                    notify(project, (if (todo.isEmpty()) "${aiName()} checked your new code." else
                        "${aiName()} answered ${todo.size - missed} comment(s)" +
                        (if (proposed > 0) ", $proposed with a change to approve" else "") +
                        (if (missed > 0) ". Missed $missed, Submit again." else ".")) + codeNote)
                }

                override fun onThrowable(error: Throwable) {
                    store.updateAll { list -> list.filter { it.busy }.forEach { it.busy = false; it.lastError = error.message } }
                    notify(project, "${aiName()} failed: ${error.message}", NotificationType.ERROR)
                }

                override fun onCancel() {
                    store.updateAll { list -> list.filter { it.busy }.forEach { it.busy = false } }
                }
            }.queue()
        }
    }
}

/** Paste Gerrit comments (JSON) or another AI's review lines. */
class ImportAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        ImportDialog(project).show()
    }
}

/** Builds the prompt for another AI's review and copies it. */
class ReviewPromptAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        object : Task.Backgroundable(project, "Building the review prompt…", true) {
            override fun run(indicator: ProgressIndicator) {
                val text = ReviewPrompt.build(project)
                ApplicationManager.getApplication().invokeLater {
                    CopyPasteManager.getInstance().setContents(StringSelection(text))
                    notify(project, "Review prompt copied (${text.length / 1000}k characters). Paste it into the other AI, " +
                        "then bring its answer back with Import Comments.")
                }
            }
        }.queue()
    }
}

/** Deletes every `[DONE]` / `[ACK]` block: current file or whole project, one Ctrl+Z to undo. */
class CleanupAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val current = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
        val options = if (current != null) arrayOf("Current File", "Whole Project", "Cancel") else arrayOf("Whole Project", "Cancel")
        val pick = Messages.showDialog(project,
            "Delete every [DONE] / [ACK] comment block (with its continuation lines).\n" +
                "Normal comments are not touched. One Ctrl+Z brings everything back.",
            "Clean Up Decisions", options, 0, Messages.getQuestionIcon())
        val choice = options.getOrNull(pick) ?: return
        if (choice == "Cancel") return
        if (choice == "Current File") { clean(project, listOf(current!!)); return }
        object : Task.Backgroundable(project, "Looking for [DONE] / [ACK]…", true) {
            override fun run(indicator: ProgressIndicator) {
                val files = CodeEdits.filesWithMarkers(project)
                ApplicationManager.getApplication().invokeLater {
                    if (files.isEmpty()) { notify(project, "No [DONE] / [ACK] blocks in the project."); return@invokeLater }
                    if (Messages.showYesNoDialog(project, "Found markers in ${files.size} file(s). Delete them?",
                            "Clean Up Decisions", Messages.getQuestionIcon()) != Messages.YES) return@invokeLater
                    clean(project, files)
                }
            }
        }.queue()
    }

    private fun clean(project: Project, files: List<VirtualFile>) {
        val blocks = CodeEdits.cleanup(project, files)
        val left = CodeEdits.leftoverPlaces(project, files)
        val result = if (blocks == 0) "No [DONE] / [ACK] blocks deleted." else "Deleted $blocks block(s). Ctrl+Z to undo."
        if (left.isEmpty()) { notify(project, result); return }
        // Say what is left instead of looking finished: these need a look by hand.
        val more = if (left.size > 5) " and ${left.size - 5} more" else ""
        notify(project, "$result ${left.size} left, not safe to delete automatically: ${left.take(5).joinToString(", ")}$more", NotificationType.WARNING)
    }
}
