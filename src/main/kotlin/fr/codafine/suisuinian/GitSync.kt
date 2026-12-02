package fr.codafine.suisuinian

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.util.ExecUtil
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFileManager
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * One button when you stop working: save, commit everything, take the other computer's work, push.
 *
 *  1. `git fetch`, then merge the remote threads.json into the threads here, thread by thread ([ThreadMerge]),
 *     so comments written on the other computer are never lost and never overwrite yours.
 *  2. `git add -A` (except `.idea/`) and commit with your message.
 *  3. `git rebase` onto the remote branch. A conflict in threads.json is solved by writing the merged threads;
 *     a conflict in any other file stops the rebase (`--abort`): your commit stays here, nothing is pushed.
 *  4. `git push` (`-u origin HEAD` the first time).
 *
 * With nothing to commit it still pulls and pushes, so it is also the "get the other computer's comments" button.
 */
class SyncAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val p = e.project
        e.presentation.isEnabled = p != null && !running && p.basePath?.let { File(it, ".git").exists() } == true
    }

    override fun actionPerformed(e: AnActionEvent) { e.project?.let { askAndSync(it) } }

    companion object {
        @Volatile internal var running = false

        /** The dialog for the commit message, then [sync]. Also used by the Coin-coin Preview button. */
        fun askAndSync(project: Project) {
            if (running) return
            FileDocumentManager.getInstance().saveAllDocuments()
            val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
            val message = Messages.showInputDialog(project,
                "Commit message. The comments of the other computers are merged before pushing.",
                "Commit & Push", AllIcons.Vcs.Push, "Work and comments $stamp", null)?.trim()
            if (message.isNullOrEmpty()) return
            sync(project, message)
        }

        fun sync(project: Project, message: String) = background(project, "Commit & Push…") { g, step -> g.run(message, step) }

        /** Runs one git job in the background (never two at once), then reloads threads, files and the commit filter. */
        fun background(project: Project, title: String, job: (GitSync, (String) -> Unit) -> GitSync.Outcome) {
            val base = project.basePath ?: return
            if (running) return
            running = true
            object : Task.Backgroundable(project, title, false) {
                override fun run(indicator: ProgressIndicator) {
                    val store = ReviewStore.get(project)
                    store.syncing = true
                    try {
                        val r = job(GitSync(base, store)) { indicator.text = it }
                        notify(project, r.text, if (r.ok) NotificationType.INFORMATION else NotificationType.WARNING)
                    } finally {
                        store.syncing = false
                        store.reloadIfChangedOnDisk()
                        VirtualFileManager.getInstance().asyncRefresh(null)
                        ChangeContext.get(project).refreshAsync()
                        running = false
                    }
                }

                override fun onThrowable(error: Throwable) {
                    running = false
                    notify(project, "${title.removeSuffix("…")} failed: ${error.message}", NotificationType.ERROR)
                }
            }.queue()
        }
    }
}

/**
 * Pull: take the commits of the project from the remote (another computer, a colleague), without committing.
 * Your comments and the remote ones are merged thread by thread; your uncommitted work is kept (autostash).
 */
class PullAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        val p = e.project
        e.presentation.isEnabled = p != null && !SyncAction.running && p.basePath?.let { File(it, ".git").exists() } == true
    }
    override fun actionPerformed(e: AnActionEvent) { e.project?.let { pull(it) } }

    companion object {
        fun pull(project: Project) {
            FileDocumentManager.getInstance().saveAllDocuments()
            SyncAction.background(project, "Pull…") { g, step -> g.pull(step) }
        }
    }
}

/** What [GitSync] needs from the store (an interface, so tests can run it without PyCharm). */
interface ThreadsHolder {
    val allThreads: List<ReviewThread>
    fun replaceAll(threads: List<ReviewThread>)
    fun rewrite()
}

/** The git side of [SyncAction], without any UI. */
class GitSync(private val base: String, private val store: ThreadsHolder) {
    data class Res(val exit: Int, val out: String, val err: String) { val ok get() = exit == 0 }
    data class Outcome(val ok: Boolean, val text: String)

    private val path = ReviewStore.REL_PATH

    fun run(message: String, step: (String) -> Unit): Outcome {
        val branch = git("rev-parse", "--abbrev-ref", "HEAD").out.trim()
        if (branch.isEmpty() || branch == "HEAD") return Outcome(false, "Commit & Push: not on a branch (detached HEAD). Nothing done.")
        if (File(base, ".git/rebase-merge").exists() || File(base, ".git/rebase-apply").exists() || File(base, ".git/MERGE_HEAD").exists())
            return Outcome(false, "Commit & Push: a rebase or merge is already in progress. Finish it first.")

        var upstream = git("rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{upstream}").takeIf { it.ok }?.out?.trim()
        val hasOrigin = git("remote").out.lines().any { it.trim() == "origin" }
        val notes = mutableListOf<String>()

        // 1. Fetch, and merge the other computer's threads into ours before anything is committed.
        var fetched = false
        if (upstream != null || hasOrigin) {
            step("Fetching…")
            val f = git("fetch", "--quiet", timeoutMs = 120_000)
            fetched = f.ok
            if (!f.ok) notes += "fetch failed (${f.err.lines().firstOrNull { it.isNotBlank() } ?: "offline?"})"
            if (upstream == null && fetched && git("rev-parse", "--verify", "-q", "origin/$branch").ok) upstream = "origin/$branch"
        }
        if (fetched && upstream != null) {
            step("Merging comments…")
            val merged = mergeThreads(upstream)
            if (merged > 0) notes += "$merged comment thread(s) from the other computer"
        }

        // 2. Commit everything (not .idea/: PyCharm settings of this computer).
        step("Committing…")
        git("add", "-A", "--", ".", ":(exclude).idea")
        var committed = 0
        if (!git("diff", "--cached", "--quiet").ok) {
            committed = git("diff", "--cached", "--name-only").out.lines().count { it.isNotBlank() }
            val c = git("commit", "-q", "-m", message)
            if (!c.ok) return Outcome(false, "Commit failed: ${c.err.ifBlank { c.out }.take(300)}")
        }

        // 3. Put our commits on top of the remote ones.
        var pulled = 0
        if (fetched && upstream != null) {
            val counts = git("rev-list", "--left-right", "--count", "HEAD...$upstream").out.trim().split(Regex("\\s+"))
            pulled = counts.getOrNull(1)?.toIntOrNull() ?: 0
            if (pulled > 0) {
                step("Rebasing on $upstream…")
                val err = rebase(upstream)
                if (err != null) return Outcome(false, (if (committed > 0) "Committed here ($committed file(s)), but not pushed: " else "Not pushed: ") + err)
            }
        }

        // 4. Push.
        if (upstream == null && !hasOrigin) return Outcome(committed > 0,
            if (committed > 0) "Committed $committed file(s). No remote 'origin': nothing pushed." else "Nothing to commit, and no remote to push to.")
        if (!fetched) return Outcome(false, (if (committed > 0) "Committed $committed file(s) here. " else "") + "Not pushed: ${notes.joinToString()}.")
        val ahead = upstream?.let { git("rev-list", "--count", "$it..HEAD").out.trim().toIntOrNull() } ?: 1
        if (ahead > 0) {
            step("Pushing…")
            val p = if (git("rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{upstream}").ok) git("push", "--quiet", timeoutMs = 120_000)
                    else git("push", "--quiet", "-u", "origin", "HEAD", timeoutMs = 120_000)
            if (!p.ok) return Outcome(false, (if (committed > 0) "Committed $committed file(s) here, but the push failed: " else "Push failed: ") +
                p.err.lines().filter { it.isNotBlank() }.take(3).joinToString(" "))
        }
        val parts = buildList {
            if (committed > 0) add("committed $committed file(s)")
            if (pulled > 0) add("took $pulled commit(s) from the remote")
            addAll(notes)
            if (ahead > 0) add("pushed to ${upstream ?: "origin/$branch"}")
        }
        return Outcome(true, if (parts.isEmpty()) "Already up to date." else "Commit & Push: " + parts.joinToString(", ") + ".")
    }

    /**
     * Fetch, merge the remote threads into ours, then put the branch on the remote commits
     * (`rebase --autostash`: uncommitted work is put aside and back). threads.json is set aside during
     * the rebase and written again at the end with the merged threads, so it can't conflict.
     */
    fun pull(step: (String) -> Unit): Outcome {
        val branch = git("rev-parse", "--abbrev-ref", "HEAD").out.trim()
        if (branch.isEmpty() || branch == "HEAD") return Outcome(false, "Pull: not on a branch (detached HEAD). Nothing done.")
        if (rebasing() || File(base, ".git/MERGE_HEAD").exists()) return Outcome(false, "Pull: a rebase or merge is already in progress. Finish it first.")
        step("Fetching…")
        val f = git("fetch", "--quiet", timeoutMs = 120_000)
        if (!f.ok) return Outcome(false, "Pull: fetch failed (${f.err.lines().firstOrNull { it.isNotBlank() } ?: "offline?"}).")
        var upstream = git("rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{upstream}").takeIf { it.ok }?.out?.trim()
        if (upstream == null && git("rev-parse", "--verify", "-q", "origin/$branch").ok) upstream = "origin/$branch"
        if (upstream == null) return Outcome(false, "Pull: this branch ($branch) has no remote branch yet. Nothing to take.")

        step("Merging comments…")
        val merged = mergeThreads(upstream)
        val behind = git("rev-list", "--count", "HEAD..$upstream").out.trim().toIntOrNull() ?: 0
        if (behind == 0) {
            store.rewrite()
            return Outcome(true, if (merged > 0) "Pull: no new commit, $merged comment thread(s) from the other computer." else "Pull: already up to date.")
        }

        // threads.json out of the way: back to HEAD's version (or removed if git doesn't know it yet).
        val tracked = git("cat-file", "-e", "HEAD:$path").ok
        if (tracked) git("checkout", "HEAD", "--", path) else File(base, path).delete()
        step("Taking $behind commit(s) from $upstream…")
        val err = try { rebase(upstream) } finally { store.rewrite() }
        if (err != null) return Outcome(false, "Pull stopped: $err")
        return Outcome(true, "Pull: took $behind commit(s) from $upstream" + (if (merged > 0) ", $merged comment thread(s) merged" else "") + ".")
    }

    /** Merges the remote threads.json into the store. Returns how many threads came from (or changed on) the remote. */
    private fun mergeThreads(upstream: String): Int {
        val remote = git("show", "$upstream:$path").takeIf { it.ok }?.let { ReviewStore.parse(it.out) } ?: return 0
        val mb = git("merge-base", "HEAD", upstream).out.trim()
        val base = if (mb.isNotEmpty()) git("show", "$mb:$path").takeIf { it.ok }?.let { ReviewStore.parse(it.out) } else null
        val r = ThreadMerge.merge(base?.threads ?: emptyList(), store.allThreads, remote.threads)
        if (r.fromRemote > 0) store.replaceAll(r.threads)
        return r.fromRemote
    }

    /** Rebase onto [upstream]. threads.json conflicts are solved with the merged threads. Null = OK, else why it stopped. */
    private fun rebase(upstream: String): String? {
        var res = git("rebase", "--autostash", upstream, timeoutMs = 120_000)
        repeat(50) {
            if (res.ok && !rebasing()) return null
            val conflicts = git("diff", "--name-only", "--diff-filter=U").out.lines().filter { it.isNotBlank() }
            when {
                conflicts.isEmpty() && rebasing() ->                       // e.g. a commit that became empty
                    res = git("rebase", "--skip", timeoutMs = 120_000)
                conflicts == listOf(path) -> {
                    // Our threads already contain the remote ones (merged before the commit): write them over the conflict.
                    store.rewrite()
                    git("add", "--", path)
                    res = git("-c", "core.editor=true", "rebase", "--continue", timeoutMs = 120_000)
                }
                else -> {
                    git("rebase", "--abort")
                    val files = conflicts.filter { it != path }
                    return if (files.isEmpty()) "the rebase onto $upstream failed (${res.err.lines().firstOrNull { it.isNotBlank() } ?: "unknown error"}). Nothing was changed."
                           else "conflict with the remote in ${files.joinToString()}. Rebase cancelled, nothing lost: solve it with Git → Pull, then press Commit & Push again."
                }
            }
        }
        git("rebase", "--abort")
        return "the rebase did not finish. Cancelled."
    }

    private fun rebasing() = File(base, ".git/rebase-merge").exists() || File(base, ".git/rebase-apply").exists()

    private fun git(vararg args: String, timeoutMs: Int = 30_000): Res = try {
        val cmd = GeneralCommandLine("git", *args).withWorkDirectory(base).withCharset(Charsets.UTF_8)
            .withEnvironment(mapOf("GIT_TERMINAL_PROMPT" to "0", "GIT_EDITOR" to "true", "GIT_MERGE_AUTOEDIT" to "no"))
        val o = ExecUtil.execAndGetOutput(cmd, timeoutMs)
        Res(if (o.isTimeout) -1 else o.exitCode, o.stdout, o.stderr)
    } catch (e: Exception) { Res(-1, "", e.message ?: "git failed") }
}
