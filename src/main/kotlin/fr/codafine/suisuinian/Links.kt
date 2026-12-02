package fr.codafine.suisuinian

import com.intellij.openapi.project.Project

/** Links shared by the dock, the hover popup and the side panel. Returns true when handled. */
fun handleCommonLink(project: Project, cmd: String, id: String): Boolean {
    val store = ReviewStore.get(project)
    if (cmd == "goto") {   // goto:path/to/file.py:42
        SideBySide.open(project, id.substringBeforeLast(':'), id.substringAfterLast(':').toIntOrNull() ?: 1)
        return true
    }
    val t = store.find(id) ?: return false
    when (cmd) {
        "open" -> SideBySide.open(project, t.file, maxOf(1, t.startLine))
        "reply" -> {
            // A follow-up always goes back to ⚪: the AI moves next.
            val text = askText(project,
                "Your reply (end with ! to ask for a change). It waits for Submit.", "Reply")?.trim()
            if (text.isNullOrEmpty()) return true
            // From 🟢: the [DONE] summary the AI wrote is no longer final, take it out of the code.
            if (t.status == Status.CHANGED || t.status == Status.EXPLAINED) CodeEdits.removeDecisionAbove(project, t)
            store.update(id) {
                it.messages += Message("Lin", text, kind = AuthorKind.ME, type = intentOf(text))
                it.status = Status.WAITING; it.proposal = null; it.lastError = null
            }
        }
        "ack" -> store.update(id) { it.queued = Queued.ACK }
        "fixit", "fixit1", "fixit2", "fixit3", "fixit4", "fixit5", "fixit6" -> {
            val n = cmd.removePrefix("fixit").toIntOrNull()
            val choice = n?.let { t.options.getOrNull(it - 1) }
            val text = if (choice != null) "Approved: change the code as you described — option $n: $choice!"
                else "Approved: change the code as you described!"
            // 🟣 → ⚪ "I agree, change it". Sent at the next Submit. The click IS the approval: the patch is applied
            // when it comes back (🟢 + Claude's [DONE]). If it can't be applied, it stays 🟠 for you.
            CodeEdits.removeDecisionAbove(project, t)
            store.update(id) {
                it.messages += Message("Lin", text, kind = AuthorKind.ME, type = MsgType.APPROVE)
                it.status = Status.WAITING; it.proposal = null; it.lastError = null; it.autoApply = true
            }
        }
        // 🟢 → ⚫ right away: the code and the [DONE] are already written, nothing left for the AI.
        "resolve", "looksgood" -> resolve(project, listOf(t))
        // 🟢 → ⚫: you saw the change, without approving it as yours. The code is already changed: nothing written.
        "ackchange" -> if (t.status == Status.CHANGED) store.update(id) {
            it.messages += Message("Lin", "[ACK] Seen.", kind = AuthorKind.ME, type = MsgType.ACK)
            it.status = Status.RESOLVED; it.queued = null
        }
        // Any status → ⚫ now, nothing sent to the AI, nothing written in the code.
        "close" -> store.update(id) {
            it.status = Status.RESOLVED; it.queued = null; it.busy = false
            if (it.autoApply) { it.autoApply = false; if (it.messages.lastOrNull()?.type == MsgType.APPROVE) it.messages.removeAt(it.messages.size - 1) }
        }
        // 🟢 stays 🟢: you agree with the change Claude made, it is kept. Not finished: "Resolved" closes it.
        // The change is already in the file: its Before / After comes from git (not committed yet, or the last commit).
        "agree" -> if (t.status == Status.CHANGED && !ThreadHtml.approvedChange(t)) {
            val base = project.basePath
            com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
                val diff = base?.let { BeforeAfter.html(t.file, BeforeAfter.fromGit(it, t.file, t.startLine, t.endLine)) }.orEmpty()
                store.update(id) {
                    it.messages += Message("Lin", "Approved: I agree with this change.", kind = AuthorKind.ME, type = MsgType.APPROVE)
                    if (diff.isNotEmpty()) {
                        val ai = it.messages.lastOrNull { m -> m.authorKind == AuthorKind.AI }?.displayName ?: aiName()
                        it.messages += Message(ai, "<p>The change you approved:</p>$diff", kind = AuthorKind.AI, type = MsgType.CHANGE)
                    }
                    it.queued = null
                }
            }
        }
        "unqueue" -> store.update(id) { it.queued = null; if (it.autoApply && it.status == Status.WAITING) undoFix(it) }
        "preview" -> Proposals.preview(project, t)
        "approve" -> store.update(id) { it.queued = Queued.APPROVE }
        "reject" -> {
            val why = askText(project, "Why not? (optional — it becomes a discussion, 🟣)",
                "Reject Proposal") ?: return true
            Proposals.reject(project, t, why.trim())
        }
        "history" -> Proposals.history(project, t)
        "reopen" -> store.update(id) { it.status = Status.EXPLAINED }
        "star" -> store.update(id) { it.worthNoting = !it.worthNoting; if (!it.worthNoting) it.noted = false }
        "delete" -> if (com.intellij.openapi.ui.Messages.showYesNoDialog(project,
                "Delete this comment thread and all its messages? (Resolved keeps it; delete removes it.)",
                "Delete Thread", null) == com.intellij.openapi.ui.Messages.YES) store.remove(id)
        else -> return false
    }
    return true
}

/**
 * 🟣 → ⚫: you agree with Claude's answer, no change. Claude then writes "# [ACK] 决定：…" above the code,
 * saying what you agreed to (its one-line summary).
 */
fun applyAck(project: Project, t: ReviewThread) {
    val decision = Proposals.decisionOf(t)
    val written = t.startLine > 0 && !t.stale &&
        (CodeEdits.hasDecisionAbove(project, t) || CodeEdits.insertDecision(project, t, "ACK", decision))
    val ai = t.messages.lastOrNull { it.authorKind == AuthorKind.AI }?.displayName ?: aiName()
    ReviewStore.get(project).update(t.id) {
        it.messages += Message(ai, "[ACK] 决定：$decision", kind = AuthorKind.AI, type = MsgType.ACK,
            at = if (written) "${it.file}:${maxOf(1, it.startLine - 1)}" else null)
        it.status = Status.RESOLVED
    }
    if (!written) notify(project, "Closed. Nothing written in the code (the lines can't be found: 💤 or no line).")
}

/** "Approve" taken back before Submit: back to 🟣, the request message removed. */
private fun undoFix(t: ReviewThread) {
    if (t.messages.lastOrNull()?.type == MsgType.APPROVE) t.messages.removeAt(t.messages.size - 1)
    t.autoApply = false
    t.status = Status.EXPLAINED
}

/** Runs the choices queued on the cards (Acknowledge / Approve the patch / Looks good). Returns how many. */
fun applyQueued(project: Project): Int {
    val store = ReviewStore.get(project)
    val todo = store.threads.filter { it.queued != null }
    for (t in todo) {
        val q = t.queued
        store.update(t.id) { it.queued = null }
        val fresh = store.find(t.id) ?: continue
        when (q) {
            Queued.ACK -> if (fresh.status == Status.EXPLAINED) applyAck(project, fresh)
            Queued.APPROVE -> if (fresh.status == Status.PROPOSED) Proposals.approve(project, fresh)
            Queued.OK -> if (fresh.status == Status.CHANGED) store.update(t.id) {
                it.messages += Message("Lin", "Looks good.", kind = AuthorKind.ME, type = MsgType.COMMENT)
                it.status = Status.RESOLVED
            }
            null -> {}
        }
    }
    return todo.size
}

/** 🟢 → ⚫ now (no Submit needed). "reopen" brings a thread back. */
fun resolve(project: Project, threads: List<ReviewThread>) {
    val ids = threads.filter { it.status == Status.CHANGED }.map { it.id }.toSet()
    if (ids.isEmpty()) return
    ReviewStore.get(project).updateAll { list -> list.filter { it.id in ids }.forEach { it.status = Status.RESOLVED; it.queued = null } }
}
