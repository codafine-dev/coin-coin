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
 * the commit that wrote its lines (found with `git blame`), and only the threads of the changes in the
 * current branch (upstream..HEAD) are shown. Checking out another change hides the others; coming back,
 * even after a rebase, shows them again, re-anchored by their code.
 *
 * Threads with no Change-Id (old ones, or a repo without Gerrit) are always shown.
 */
@Service(Service.Level.PROJECT)
class ChangeContext(private val project: Project) {
    companion object {
        fun get(project: Project): ChangeContext = project.getService(ChangeContext::class.java)
        private val CHANGE_ID = Regex("""(?m)^Change-Id:\s*(I[0-9a-f]{40})\s*$""")
    }

    data class Change(val changeId: String, val hash: String, val subject: String)

    /** Changes of the current branch, HEAD first. Empty = not Gerrit / not git → show everything. */
    @Volatile var chain: List<Change> = emptyList(); private set
    @Volatile var showAll = false
        set(v) { field = v; ReviewStore.get(project).changed() }

    val head: Change? get() = chain.firstOrNull()

    fun isVisible(t: ReviewThread): Boolean =
        showAll || t.changeId == null || chain.isEmpty() || chain.any { it.changeId == t.changeId }

    fun subjectOf(changeId: String?): String? = chain.find { it.changeId == changeId }?.subject

    /** Re-reads the branch off the EDT. When it changed: re-anchor the threads and refresh every view. */
    fun refreshAsync() = ApplicationManager.getApplication().executeOnPooledThread {
        if (project.isDisposed) return@executeOnPooledThread
        val fresh = readChain()
        if (fresh == chain) return@executeOnPooledThread
        chain = fresh
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            ReviewStore.get(project).threads.map { it.file }.distinct().forEach { CodeEdits.resync(project, it) }
            ReviewStore.get(project).changed()
        }
    }

    private fun readChain(): List<Change> {
        val upstream = listOf("@{upstream}", "origin/master", "origin/main").firstOrNull { git("rev-parse", "--verify", "-q", it) != null }
        val range = if (upstream != null) arrayOf("$upstream..HEAD", "-n", "50") else arrayOf("HEAD", "-n", "1")
        val out = git("log", "--format=%H%x00%s%x00%B%x01", *range) ?: return emptyList()
        return out.split('\u0001').mapNotNull { rec ->
            val parts = rec.trim('\n').split('\u0000')
            if (parts.size < 3) return@mapNotNull null
            val id = CHANGE_ID.findAll(parts[2]).lastOrNull()?.groupValues?.get(1) ?: return@mapNotNull null
            Change(id, parts[0], parts[1])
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

    /** Gives new threads their change in the background (blame can take a moment). */
    fun assign(threads: List<ReviewThread>) {
        if (threads.isEmpty()) return
        ApplicationManager.getApplication().executeOnPooledThread {
            if (chain.isEmpty()) chain = readChain()
            if (chain.isEmpty()) return@executeOnPooledThread
            val ids = threads.associate { it.id to changeForLines(it.file, it.startLine, it.endLine) }
            ReviewStore.get(project).updateAll { list -> list.filter { it.id in ids }.forEach { it.changeId = ids[it.id] } }
        }
    }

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
