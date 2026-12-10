package fr.codafine.suisuinian

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.util.ExecUtil
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.wm.IdeFrame

/**
 * Threads follow the commit through Gerrit's `Change-Id`.
 *
 * A rebase or an amend gives the commit a new hash, but the `Change-Id: I…` line in its message stays,
 * and Gerrit uses it to tie every patchset to the same change. So each thread stores the Change-Id of
 * the commit that wrote its lines (found with `git blame`).
 *
 * By default only the threads of the commit you are on (HEAD) are shown: check out or rebase onto another
 * commit → its own threads (often 0). The others are kept in threads.json; coming back to that commit
 * (same Change-Id, even rebased or amended) shows them again. The toolbar can widen this to the whole
 * branch (upstream..HEAD) or to every thread.
 *
 * A commit without a Change-Id is known by its hash. Outside git, everything is shown.
 *
 * Threads must not get lost between computers, so the commit isn't the only key: a thread whose commit is
 * already shared (in HEAD's history below the branch: pushed, merged) is always shown, and so is a thread
 * whose commit can't be found (rewritten by an amend/rebase, or not fetched yet). Only a thread whose commit
 * is on another branch is hidden. See [shared].
 */
@Service(Service.Level.PROJECT)
class ChangeContext(private val project: Project) {
    companion object {
        fun get(project: Project): ChangeContext = project.getService(ChangeContext::class.java)
        private val CHANGE_ID_ONLY = Regex("I[0-9a-f]{40}")
        private val CHANGE_ID = Regex("""(?m)^Change-Id:\s*(I[0-9a-f]{40})\s*$""")
    }

    data class Change(val changeId: String, val hash: String, val parent: String, val subject: String)

    /** Which threads the dock, gutter and preview show. */
    enum class Scope { COMMIT, BRANCH, ALL }

    /** Commits of the current branch, HEAD first (always at least HEAD). Empty = not git → show everything. */
    @Volatile var chain: List<Change> = emptyList(); private set
    @Volatile var scope = Scope.COMMIT
        set(v) { field = v; ReviewStore.get(project).changed() }

    val head: Change? get() = chain.firstOrNull()

    /** Changes of the threads that are always shown: already in HEAD's history (shared), or not found in git. */
    @Volatile var shared: Set<String> = emptySet(); private set

    fun isVisible(t: ReviewThread): Boolean = when {
        scope == Scope.ALL || chain.isEmpty() -> true
        t.changeId != null && t.changeId in shared -> true
        scope == Scope.COMMIT -> t.changeId == head?.changeId
        else -> t.changeId == null || chain.any { it.changeId == t.changeId }
    }

    fun subjectOf(changeId: String?): String? = chain.find { it.changeId == changeId }?.subject

    /** Re-reads the branch off the EDT. When it changed: re-anchor the threads and refresh every view. */
    fun refreshAsync() = ApplicationManager.getApplication().executeOnPooledThread {
        if (project.isDisposed) return@executeOnPooledThread
        val old = chain.firstOrNull()
        val fresh = readChain()
        val freshShared = readShared(fresh)
        if (fresh == chain && freshShared == shared) return@executeOnPooledThread
        val moved = fresh != chain
        chain = fresh
        shared = freshShared
        if (moved) moveToNewCommit(old, fresh.firstOrNull())
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            ReviewStore.get(project).threads.map { it.file }.distinct().forEach { CodeEdits.resync(project, it) }
            ReviewStore.get(project).changed()
        }
    }

    /**
     * A new commit made on top of the old HEAD: the comments written before committing were given the old HEAD's
     * change (the lines weren't committed yet). Those whose lines the new commit wrote move to it, so they stay visible.
     * Runs on a pooled thread.
     */
    private fun moveToNewCommit(old: Change?, new: Change?) {
        if (old == null || new == null || new.parent != old.hash || new.changeId == old.changeId) return
        val candidates = ReviewStore.get(project).allThreads.filter { it.changeId == old.changeId && it.startLine > 0 }
        if (candidates.isEmpty()) return
        val moved = candidates.filter { t -> blamedCommits(t.file, t.startLine, t.endLine).let { it.isNotEmpty() && it.all { h -> h == new.hash } } }
            .map { it.id }.toSet()
        if (moved.isEmpty()) return
        ReviewStore.get(project).updateAll { list -> list.filter { it.id in moved }.forEach { it.changeId = new.changeId } }
    }

    /**
     * Which changes of the stored threads stay visible whatever the scope (see the class comment).
     * One or two git calls per change not in the branch; there are only a few. Runs on a pooled thread.
     */
    private fun readShared(chain: List<Change>): Set<String> {
        if (chain.isEmpty()) return emptySet()
        val inBranch = chain.map { it.changeId }.toSet()
        val ids = ReviewStore.get(project).allThreads.mapNotNull { it.changeId }.distinct().filter { it !in inBranch }
        return ids.filter { id ->
            if (CHANGE_ID_ONLY.matches(id)) {
                // Gerrit change: shared if a commit with this Change-Id is in HEAD's history; unknown → shown too.
                val inHistory = git("log", "-n", "1", "--format=%H", "--fixed-strings", "--grep=Change-Id: $id", "HEAD")
                inHistory == null || inHistory.isNotBlank() || git("log", "-n", "1", "--format=%H", "--all", "--fixed-strings", "--grep=Change-Id: $id").isNullOrBlank()
            } else when (gitExit("merge-base", "--is-ancestor", id, "HEAD")) {
                0 -> true                                                                 // pushed / merged: shared
                1 -> git("branch", "-a", "--contains", id).isNullOrBlank()               // on no branch: rewritten → shown
                else -> true                                                              // unknown commit → shown
            }
        }.toSet()
    }

    private fun blamedCommits(rel: String, start: Int, end: Int): List<String> {
        val blame = git("blame", "--porcelain", "-L", "$start,${maxOf(start, end)}", "HEAD", "--", rel) ?: return emptyList()
        return blame.lines().mapNotNull { Regex("^([0-9a-f]{40}) \\d+ \\d+").find(it)?.groupValues?.get(1) }
    }

    private fun readChain(): List<Change> {
        val upstream = listOf("@{upstream}", "origin/master", "origin/main").firstOrNull { git("rev-parse", "--verify", "-q", it) != null }
        fun log(vararg range: String) = git("log", "--format=%H%x00%P%x00%s%x00%B%x01", *range)
        // Just pushed (HEAD = upstream): the range is empty, but HEAD is still the commit you are on.
        val out = (if (upstream != null) log("$upstream..HEAD", "-n", "50") else null)?.takeIf { it.isNotBlank() }
            ?: log("HEAD", "-n", "1") ?: return emptyList()
        return out.split('\u0001').mapNotNull { rec ->
            val parts = rec.trim('\n').split('\u0000')
            if (parts.size < 4) return@mapNotNull null
            val id = CHANGE_ID.findAll(parts[3]).lastOrNull()?.groupValues?.get(1) ?: parts[0]   // no Change-Id: the hash
            Change(id, parts[0], parts[1].substringBefore(' '), parts[2])
        }
    }

    /**
     * The change a comment on these lines belongs to: the commit of the branch that wrote most of them
     * (`git blame`). Lines from master or not committed yet → HEAD's change (you'll amend it).
     * Runs git: call off the EDT.
     */
    fun changeForLines(rel: String, start: Int, end: Int): String? {
        val c = chain
        if (c.isEmpty()) return null
        if (start > 0) {
            val blame = git("blame", "--porcelain", "-L", "$start,${maxOf(start, end)}", "HEAD", "--", rel)
            if (blame != null) {
                val hashes = blame.lines().mapNotNull { Regex("^([0-9a-f]{40}) \\d+ \\d+").find(it)?.groupValues?.get(1) }
                val byChange = hashes.mapNotNull { h -> c.find { it.hash == h }?.changeId }
                byChange.groupingBy { it }.eachCount().maxByOrNull { it.value }?.let { return it.key }
            }
        }
        return c.first().changeId
    }

    /**
     * Gives new threads their change in the background (blame can take a moment).
     * [yours] = a comment you just wrote: while the dock shows only this commit, it goes to HEAD's change,
     * so it never disappears from where you wrote it (blame could pick an older commit of the branch, hidden).
     */
    fun assign(threads: List<ReviewThread>, yours: Boolean = false) {
        if (threads.isEmpty()) return
        ApplicationManager.getApplication().executeOnPooledThread {
            if (chain.isEmpty()) chain = readChain()
            if (chain.isEmpty()) return@executeOnPooledThread
            val ids = threads.associate {
                it.id to if (yours && scope == Scope.COMMIT) chain.first().changeId else changeForLines(it.file, it.startLine, it.endLine)
            }
            ReviewStore.get(project).updateAll { list -> list.filter { it.id in ids }.forEach { it.changeId = ids[it.id] } }
        }
    }

    private fun gitExit(vararg args: String): Int = runCatching {
        val base = project.basePath ?: return -1
        ExecUtil.execAndGetOutput(GeneralCommandLine("git", *args).withWorkDirectory(base).withCharset(Charsets.UTF_8), 15_000).exitCode
    }.getOrDefault(-1)

    private fun git(vararg args: String): String? = runCatching {
        val base = project.basePath ?: return null
        val out = ExecUtil.execAndGetOutput(GeneralCommandLine("git", *args).withWorkDirectory(base).withCharset(Charsets.UTF_8), 15_000)
        if (out.exitCode == 0) out.stdout else null
    }.getOrNull()
}

/** Reads the branch when the project opens. */
class ChangeContextStartup : ProjectActivity {
    override suspend fun execute(project: Project) { ChangeContext.get(project).refreshAsync() }
}

/** Checkout, rebase, amend, commit: git rewrites .git/HEAD or a ref → re-read the branch. */
class GitHeadListener : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        // threads.json changed on disk (git pull, a merge, the other computer's comments) → read it again.
        if (events.any { it.path.endsWith("/" + ReviewStore.REL_PATH) }) {
            ProjectManager.getInstance().openProjects.filter { !it.isDisposed }.forEach { p ->
                if (events.any { e -> p.basePath != null && e.path == p.basePath + "/" + ReviewStore.REL_PATH }) {
                    ApplicationManager.getApplication().executeOnPooledThread {
                        if (p.isDisposed) return@executeOnPooledThread
                        ReviewStore.get(p).reloadIfChangedOnDisk()
                        ChangeContext.get(p).refreshAsync()
                    }
                }
            }
        }
        if (events.none { e -> e.path.contains("/.git/") && (e.path.endsWith("/HEAD") || e.path.contains("/.git/refs/")) }) return
        ProjectManager.getInstance().openProjects.forEach { if (!it.isDisposed) ChangeContext.get(it).refreshAsync() }
    }
}

/** Back from the terminal (e.g. `git rebase` outside PyCharm) → re-read the branch. */
class GitActivationListener : ApplicationActivationListener {
    override fun applicationActivated(ideFrame: IdeFrame) {
        ideFrame.project?.takeIf { !it.isDisposed }?.let { ChangeContext.get(it).refreshAsync() }
    }
}
