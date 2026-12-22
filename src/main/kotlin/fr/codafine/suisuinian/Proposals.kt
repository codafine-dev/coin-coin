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
    private data class Planned(val rel: String, val doc: Document, val before: String, val after: String, val ops: List<EditMatch.Op>)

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
            val (ops, after) = EditMatch.planFile(doc.text, edits).getOrElse { return Result.failure(Exception("$rel: ${it.message}")) }
            out += Planned(rel, doc, doc.text, after, ops)
        }
        return Result.success(out)
    }

    /** True when every edit still fits its file (old text there exactly once). */
    fun canApply(project: Project, edits: List<Edit>): Boolean = plan(project, Proposal("", edits)).isSuccess

    fun preview(project: Project, t: ReviewThread) {
        val p = t.proposal ?: t.preview?.let { Proposal("", PatchPreview.editsFor(t, null)) } ?: return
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
        // Every [DONE] written: file, 1-based line where the block went, lines inserted.
        data class Put(val rel: String, val line: Int, val n: Int)
        val puts = mutableListOf<Put>()
        var newCode: String? = null
        var newStart = t.startLine
        var newEnd = t.endLine
        WriteCommandAction.runWriteCommandAction(project, "Coin-coin: apply $tag", null, {
            // Replace in place (not setText) so caret, folding and markers survive.
            // The ops were computed one after the other, so they apply in the same order.
            for (pl in planned) for (op in pl.ops) pl.doc.replaceString(op.start, op.end, op.replacement)
            // A [DONE] above EVERY changed block, in every file: reading any changed line later,
            // you see which decision made it. Plus one above the thread's own code when no edit is there.
            val blocks = planned.associate { pl -> pl.rel to ChangedBlocks.lineBlocks(pl.doc.text, ChangedBlocks.finalRanges(pl.ops)) }
            val own = blocks[t.file].orEmpty()
            if (own.isNotEmpty()) { newStart = own.first().first; newEnd = own.last().second }
            val targets = blocks.flatMap { (rel, bs) -> bs.map { rel to it.first } }.toMutableList()
            if (own.isEmpty() && !t.stale && t.startLine > 0) targets.add(0, t.file to t.startLine)
            // Bottom-up in each file, so the lines still to do don't move.
            for ((rel, line) in targets.sortedWith(compareBy<Pair<String, Int>> { it.first }.thenByDescending { it.second })) {
                val doc = CodeEdits.document(project, rel) ?: continue
                val vf = CodeEdits.vfile(project, rel) ?: continue
                if (line !in 1..doc.lineCount) continue
                puts += Put(rel, line, CodeEdits.insertDecisionRaw(doc, vf, line, "DONE", decision))
            }
            if (own.isNotEmpty() || (!t.stale && t.startLine > 0)) {
                val doc = CodeEdits.document(project, t.file)
                if (doc != null) {
                    // A block inserted at line X pushes every line >= X down.
                    val shiftOf = { l: Int -> puts.filter { it.rel == t.file && it.line <= l }.sumOf { it.n } }
                    newStart += shiftOf(newStart); newEnd += shiftOf(newEnd)
                    newEnd = newEnd.coerceIn(newStart, doc.lineCount)
                    newCode = doc.getText(com.intellij.openapi.util.TextRange(doc.getLineStartOffset(newStart - 1), doc.getLineEndOffset(newEnd - 1)))
                }
            }
        })
        // Other threads below a [DONE] block move down with it.
        if (puts.isNotEmpty()) ReviewStore.get(project).updateAll { list ->
            for (o in list) if (o.id != t.id) {
                val n = puts.filter { it.rel == o.file && it.line <= o.startLine }.sumOf { it.n }
                o.startLine += n; o.endLine += n
            }
        }
        // Final place of each block (the later inserts in the same file pushed the earlier ones down).
        val places = puts.map { p -> p.rel to p.line + puts.filter { it.rel == p.rel && it.line < p.line }.sumOf { it.n } }
            .sortedWith(compareBy({ it.first != t.file }, { it.first }, { it.second }))
            .map { (rel, line) -> "$rel:$line" }
        ReviewStore.get(project).update(t.id) {
            // Before / After of each edit (so you see what you agreed to), in Claude's bubble right after its proposal.
            // Then your [DONE] closes the thread: no "Applied …" note, the [DONE] says what changed.
            val diff = p.edits.joinToString("") { e -> BeforeAfter.html(e.file, listOf(e.oldString to e.newString)) }
            if (diff.isNotEmpty()) {
                val change = Message(lastAi(it), diff, kind = AuthorKind.AI, type = MsgType.CHANGE)
                val proposalAt = it.messages.indexOfLast { m -> m.type == MsgType.PROPOSAL }
                if (proposalAt >= 0) it.messages.add(proposalAt + 1, change) else it.messages += change
            }
            it.signDone(decision, places.firstOrNull(), places.drop(1))
            it.status = Status.RESOLVED
            it.proposal = null
            if (newCode != null) { it.startLine = newStart; it.endLine = newEnd; it.code = newCode!!; it.stale = false }
        }
        if (puts.isEmpty()) notify(project, "Applied, but the [DONE] couldn't be written in the code.", NotificationType.WARNING)
        // One undo point per batch: the files this patch wrote are committed (amended on a Gerrit change).
        AutoCommit.get(project).add((planned.map { it.rel } + puts.map { it.rel }).distinct(), decision)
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
