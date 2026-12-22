package fr.codafine.suisuinian

import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.util.Alarm
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * After a batch of approved patches, commit what Claude changed, so every batch is one undo point.
 *
 * One Submit can approve several patches: they are collected for a moment and committed together.
 * Only the files the patches wrote are committed (`git commit -- <files>`): your other changes, staged
 * or not, stay as they are. Each file goes to its own repo (a project folder inside the vault is its own repo).
 *
 * - GitHub-style repo (HEAD has no Change-Id) → a new commit `coin-coin: <decision>`, kept for the next push.
 * - Gerrit repo (HEAD has a Change-Id and isn't on the remote yet) → `--amend` that commit: still one change,
 *   same Change-Id, so the threads stay attached. You push to Gerrit yourself.
 * Nothing is ever pushed here.
 */
@Service(Service.Level.PROJECT)
class AutoCommit(private val project: Project) {
    companion object {
        fun get(project: Project): AutoCommit = project.getService(AutoCommit::class.java)
    }

    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, project)
    private val files = linkedSetOf<String>()
    private val decisions = mutableListOf<String>()

    /** A patch was applied to [rels] (paths from the project folder). Called on the EDT. */
    fun add(rels: Collection<String>, decision: String) {
        if (!CoinCoinSettings.get().state.commitAfterBatch || rels.isEmpty()) return
        synchronized(this) { files += rels; if (decision.isNotBlank()) decisions += decision.trim() }
        alarm.cancelAllRequests()
        alarm.addRequest({ flush() }, 1500)
    }

    private fun flush() {
        val (todo, msgs) = synchronized(this) { (files.toList() to decisions.toList()).also { files.clear(); decisions.clear() } }
        val base = project.basePath ?: return
        if (todo.isEmpty() || project.isDisposed) return
        // The patches are in the editor's documents: write them to disk first.
        ApplicationManager.getApplication().invokeAndWait { FileDocumentManager.getInstance().saveAllDocuments() }
        val notes = BatchCommit.commit(File(base), todo, BatchCommit.message(msgs))
        val failed = notes.any { !it.ok }
        if (notes.isNotEmpty()) notify(project, notes.joinToString(" ") { it.text },
            if (failed) NotificationType.WARNING else NotificationType.INFORMATION)
    }
}

/** The git side of [AutoCommit], without PyCharm (so tests run it on real repos). */
object BatchCommit {
    data class Note(val ok: Boolean, val text: String)
    private data class Res(val exit: Int, val out: String, val err: String) { val ok get() = exit == 0 }
    private val CHANGE_ID = Regex("""(?m)^Change-Id:\s*I[0-9a-f]{40}\s*$""")

    /** "coin-coin: <first decision>" (+ the others in the body). */
    fun message(decisions: List<String>): String {
        val d = decisions.map { it.lines().first().trim() }.filter { it.isNotEmpty() }.distinct()
        if (d.isEmpty()) return "coin-coin: approved change"
        val subject = "coin-coin: " + d.first().let { if (it.length > 72) it.take(71) + "…" else it }
        return if (d.size == 1) subject else subject + (if (d.size > 2) " (+${d.size - 1})" else " (+1)") +
            "\n\n" + d.joinToString("\n") { "- $it" }
    }

    /** Commits [rels] (paths from [base]) in the repo each one belongs to. One note per repo. */
    fun commit(base: File, rels: List<String>, message: String): List<Note> {
        val byRepo = rels.map { File(base, it).canonicalFile }.filter { it.exists() }
            .groupBy { f -> git(f.parentFile, "rev-parse", "--show-toplevel").takeIf { it.ok }?.out?.trim() }
        return byRepo.mapNotNull { (top, fs) -> top?.let { commitIn(File(it), fs, message) } }
    }

    private fun commitIn(repo: File, files: List<File>, message: String): Note? {
        val name = repo.name
        val gitDir = git(repo, "rev-parse", "--git-dir").out.trim().let { File(it).let { d -> if (d.isAbsolute) d else File(repo, it) } }
        if (File(gitDir, "rebase-merge").exists() || File(gitDir, "rebase-apply").exists() || File(gitDir, "MERGE_HEAD").exists())
            return Note(false, "$name: a rebase or merge is in progress, the change was not committed.")
        if (git(repo, "symbolic-ref", "-q", "HEAD").exit != 0)
            return Note(false, "$name: not on a branch (detached HEAD), the change was not committed.")
        val paths = files.map { it.relativeTo(repo).path }
        // Only files git sees as changed (an ignored file can't be committed: skip it quietly).
        val changed = git(repo, "status", "--porcelain", "--", *paths.toTypedArray()).out.lines().filter { it.isNotBlank() }
        if (changed.isEmpty()) return null
        val toCommit = paths.filter { p -> changed.any { it.drop(3).trim('"') == p || it.drop(3).endsWith(" -> $p") } }
        if (toCommit.isEmpty()) return null
        val hasHead = git(repo, "rev-parse", "--verify", "-q", "HEAD").ok
        val amend = hasHead && isOwnGerritChange(repo)
        git(repo, "add", "--", *toCommit.toTypedArray())   // new files must be known before `commit -- <files>`
        val args = if (amend) listOf("commit", "-q", "--amend", "--no-edit", "--only", "--") + toCommit
                   else listOf("commit", "-q", "-m", message, "--only", "--") + toCommit
        val c = git(repo, *args.toTypedArray())
        if (!c.ok) return Note(false, "$name: commit failed (${c.err.ifBlank { c.out }.lines().firstOrNull { it.isNotBlank() } ?: "unknown error"}).")
        val n = toCommit.size
        return Note(true, if (amend) "$name: amended your Gerrit change ($n file(s))."
                          else "$name: committed $n file(s), not pushed.")
    }

    /**
     * HEAD has a Change-Id and isn't on the remote yet → it's your change in review: amend it.
     * Already on the remote (merged), or no remote branch to compare with → never rewrite it, make a new commit.
     */
    private fun isOwnGerritChange(repo: File): Boolean {
        if (!CHANGE_ID.containsMatchIn(git(repo, "log", "-1", "--format=%B").out)) return false
        val upstream = listOf("@{upstream}", "origin/master", "origin/main")
            .firstOrNull { git(repo, "rev-parse", "--verify", "-q", it).ok } ?: return false
        return git(repo, "merge-base", "--is-ancestor", "HEAD", upstream).exit == 1
    }

    private fun git(dir: File, vararg args: String): Res = try {
        val p = ProcessBuilder(listOf("git") + args).directory(dir).start()
        val out = p.inputStream.bufferedReader().readText()
        val err = p.errorStream.bufferedReader().readText()
        if (!p.waitFor(60, TimeUnit.SECONDS)) { p.destroy(); Res(-1, out, "timed out") } else Res(p.exitValue(), out, err)
    } catch (e: Exception) { Res(-1, "", e.message ?: "git not found") }
}
