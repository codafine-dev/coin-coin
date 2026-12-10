package fr.codafine.suisuinian

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project

/**
 * 🟠 → 🟢. The AI only proposes edits (exact "replace this text with that text").
 * Nothing changes in the code until you press Approve. The card never draws a diff:
 * "Preview" opens PyCharm's own diff window.
 */
object Proposals {
    private data class Planned(val rel: String, val doc: Document, val before: String, val after: String)

    private fun codeAlreadyChanged(project: Project, p: Proposal): Boolean =
        alreadyApplied(p.edits) { rel -> CodeEdits.document(project, rel)?.text }

    /**
     * True only when every edit is visibly in its file: the old text is gone AND the new text is there.
     * "Old text gone" alone is not proof: an old text copied wrong (’ for ', a space) matches nothing,
     * and the thread would close with [DONE] while nothing changed. A deletion (empty new text) can't be
     * proven this way, so it never counts as already applied.
     */
    fun alreadyApplied(edits: List<Edit>, textOf: (String) -> String?): Boolean = edits.isNotEmpty() && edits.all { e ->
        val text = textOf(e.file) ?: return false
        e.oldString.isNotEmpty() && e.newString.isNotBlank() &&
            !text.contains(e.oldString) && text.contains(e.newString)
    }

    /** Checks every edit (old text must be in the file exactly once) and computes the new text. */
    private fun plan(project: Project, p: Proposal): Result<List<Planned>> {
        val byFile = p.edits.groupBy { it.file }
        val out = mutableListOf<Planned>()
        for ((rel, edits) in byFile) {
            val doc = CodeEdits.document(project, rel) ?: return Result.failure(Exception("file not found: $rel"))
            var text = doc.text
            for (e in edits) {
                val first = text.indexOf(e.oldString)
                if (e.oldString.isEmpty() || first < 0) return Result.failure(Exception("$rel: the code to replace is not there any more"))
                if (text.indexOf(e.oldString, first + 1) >= 0) return Result.failure(Exception("$rel: the code to replace appears more than once"))
                text = text.substring(0, first) + e.newString + text.substring(first + e.oldString.length)
            }
            out += Planned(rel, doc, doc.text, text)
        }
        return Result.success(out)
    }

    fun preview(project: Project, t: ReviewThread) {
        val p = t.proposal ?: return
        val planned = plan(project, p).getOrElse { notify(project, "Can't preview: ${it.message}", NotificationType.WARNING); return }
        val f = DiffContentFactory.getInstance()
        val requests = planned.map { pl ->
            val vf = CodeEdits.vfile(project, pl.rel)
            SimpleDiffRequest("Coin-coin proposal — ${pl.rel}",
                f.create(project, pl.before, vf), f.create(project, pl.after, vf), "Now", "After approve")
        }
        DiffManager.getInstance().showDiff(project, SimpleDiffRequestChain(requests), com.intellij.diff.DiffDialogHints.DEFAULT)
    }

    /** The AI's one-line summary for `[DONE]`/`[ACK]`; for old threads without one, the start of its last reply. */
    fun decisionOf(t: ReviewThread): String = t.decision?.takeIf { it.isNotBlank() }
        ?: t.messages.lastOrNull { it.authorKind == AuthorKind.AI && it.type != MsgType.CHANGE }?.text
            ?.let { org.jsoup.Jsoup.parse(it).text() }?.split(Regex("(?<=[.。!！?？])\\s*"))?.firstOrNull()?.take(160)
        ?: "（无总结）"

    /**
     * Applies the edits AND writes the AI's `# [DONE] 决定：…` above the thread's code, in one command
     * (one Ctrl+Z undoes both). The thread ends with your own [DONE] line → ⚫ (Claude adds nothing after it).
     */
    fun approve(project: Project, t: ReviewThread) {
        val p = t.proposal ?: return
        val planned = plan(project, p).getOrElse {
            // Every edit is already in the file (old text gone, new text there): another thread's patch did it.
            // Nothing to ask Claude again → close with your [DONE] (have a look at the code).
            // Otherwise it stays 🟠 with a warning: never [DONE] for a change that isn't in the file.
            if (codeAlreadyChanged(project, p)) {
                closeApproved(project, t)
                notify(project, "The code had already changed (another thread's patch?): closed with [DONE]. Check the code.")
                return
            }
            notify(project, "Can't apply: ${it.message}. Reply to ask for a new proposal.", NotificationType.WARNING); return
        }
        val tag = "ssn-${t.id}"
        val decision = decisionOf(t)
        data class Range(val rel: String, var l1: Int, var l2: Int)
        val ranges = mutableListOf<Range>()
        var doneAt: Pair<String, Int>? = null       // where the [DONE] block went (1-based line of the block)
        var inserted = 0
        var newCode: String? = null
        var newStart = t.startLine
        var newEnd = t.endLine
        WriteCommandAction.runWriteCommandAction(project, "Coin-coin: apply $tag", null, {
            // Replace in place (not setText) so caret, folding and markers survive.
            for (pl in planned) for (e in p.edits.filter { it.file == pl.rel }) {
                val at = pl.doc.text.indexOf(e.oldString)
                if (at >= 0) pl.doc.replaceString(at, at + e.oldString.length, e.newString)
            }
            // Where did each edit land? (after all of them, so the lines are final)
            for (pl in planned) for (e in p.edits.filter { it.file == pl.rel }) {
                val at = pl.doc.text.indexOf(e.newString).takeIf { it >= 0 && e.newString.isNotEmpty() } ?: continue
                ranges += Range(pl.rel, pl.doc.getLineNumber(at) + 1, pl.doc.getLineNumber(at + e.newString.length) + 1)
            }
            // The thread now points at the changed code. The [DONE] goes right above it:
            // edits in the thread's file → above them; else the thread's lines if still there; else above the first edit.
            val own = ranges.filter { it.rel == t.file }
            val target: Pair<String, Int>? = when {
                own.isNotEmpty() -> { newStart = own.minOf { it.l1 }; newEnd = own.maxOf { it.l2 }; t.file to newStart }
                !t.stale && t.startLine > 0 -> t.file to t.startLine
                else -> ranges.firstOrNull()?.let { it.rel to it.l1 }
            }
            if (target != null) {
                val doc = CodeEdits.document(project, target.first)
                val vf = CodeEdits.vfile(project, target.first)
                if (doc != null && vf != null && target.second in 1..doc.lineCount) {
                    inserted = CodeEdits.insertDecisionRaw(doc, vf, target.second, "DONE", decision)
                    doneAt = target
                    ranges.filter { it.rel == target.first && it.l1 >= target.second }.forEach { it.l1 += inserted; it.l2 += inserted }
                }
            }
            if (own.isNotEmpty() || (!t.stale && t.startLine > 0)) {
                val shift = if (doneAt?.first == t.file) inserted else 0
                val doc = CodeEdits.document(project, t.file)
                if (doc != null) {
                    newStart += shift; newEnd += shift
                    newEnd = newEnd.coerceIn(newStart, doc.lineCount)
                    newCode = doc.getText(com.intellij.openapi.util.TextRange(doc.getLineStartOffset(newStart - 1), doc.getLineEndOffset(newEnd - 1)))
                }
            }
        })
        // Other threads below the [DONE] block move down with it.
        doneAt?.let { (rel, line) ->
            ReviewStore.get(project).updateAll { list ->
                list.filter { it.id != t.id && it.file == rel && it.startLine >= line }.forEach { it.startLine += inserted; it.endLine += inserted }
            }
        }
        ReviewStore.get(project).update(t.id) {
            // Before / After of each edit (so you see what you agreed to), in Claude's bubble right after its proposal.
            // Then your [DONE] closes the thread: no "Applied …" note, the [DONE] says what changed.
            val diff = p.edits.joinToString("") { e -> BeforeAfter.html(e.file, listOf(e.oldString to e.newString)) }
            if (diff.isNotEmpty()) {
                val change = Message(lastAi(it), diff, kind = AuthorKind.AI, type = MsgType.CHANGE)
                val proposalAt = it.messages.indexOfLast { m -> m.type == MsgType.PROPOSAL }
                if (proposalAt >= 0) it.messages.add(proposalAt + 1, change) else it.messages += change
            }
            it.signDone(decision, doneAt?.let { (rel, line) -> "$rel:$line" })
            it.status = Status.RESOLVED
            it.proposal = null
            if (newCode != null) { it.startLine = newStart; it.endLine = newEnd; it.code = newCode!!; it.stale = false }
        }
        if (doneAt == null) notify(project, "Applied, but the [DONE] couldn't be written in the code.", NotificationType.WARNING)
    }

    fun reject(project: Project, t: ReviewThread, reason: String) {
        ReviewStore.get(project).update(t.id) {
            it.messages += Message("Lin", reason.ifBlank { "Rejected the proposal." }, kind = AuthorKind.ME, type = MsgType.REJECT)
            it.proposal = null
            it.status = Status.EXPLAINED
        }
    }

    /** Selects the thread's lines in the editor, then runs PyCharm's "Show History for Selection". */
    fun history(project: Project, t: ReviewThread) {
        val vf = CodeEdits.vfile(project, t.file) ?: return
        val editor = FileEditorManager.getInstance(project).openTextEditor(OpenFileDescriptor(project, vf, t.startLine - 1, 0), true) ?: return
        val doc = editor.document
        val s = (t.startLine - 1).coerceIn(0, doc.lineCount - 1)
        val e = (t.endLine - 1).coerceIn(s, doc.lineCount - 1)
        editor.selectionModel.setSelection(doc.getLineStartOffset(s), doc.getLineEndOffset(e))
        ApplicationManager.getApplication().invokeLater {
            val action = ActionManager.getInstance().getAction("Vcs.ShowHistoryForBlock") ?: return@invokeLater
            ActionManager.getInstance().tryToExecute(action, null, editor.contentComponent, ActionPlaces.EDITOR_POPUP, true)
        }
    }

    private fun lastAi(t: ReviewThread) = t.messages.lastOrNull { it.authorKind == AuthorKind.AI }?.displayName ?: aiName()
}
