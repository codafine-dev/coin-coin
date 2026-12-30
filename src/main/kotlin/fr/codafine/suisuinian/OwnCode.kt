package fr.codafine.suisuinian

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.util.ExecUtil
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project
import java.io.File

/** A problem Claude found in code Lin wrote: becomes a new 🟣 thread with its patch. */
data class Finding(
    val file: String, val startLine: Int, val endLine: Int, val html: String,
    val decision: String?, val changeDecision: String?, val edits: List<Edit>,
    val options: List<String>, val needsChoice: Boolean,
)

/**
 * On Submit, Claude also checks the code Lin wrote since the last Submit.
 * "Since the last Submit" = a snapshot of the working tree (a git tree object, written with a separate index, so
 * Lin's own index and files are never touched), kept per project on this computer. The first time, the code is
 * compared with the review branch (Settings → Coin-coin → Review against), like Copy Review Prompt.
 */
object OwnCode {
    private const val KEY = "coin-coin.lastSubmitTree"
    private const val MAX_DIFF = 60_000

    /** Snapshot of every file git would see (tracked + new, .gitignore respected), or null when git fails. */
    fun snapshot(base: String): String? = runCatching {
        val index = git(base, "rev-parse", "--git-path", "index")?.trim() ?: return null
        val real = File(index).let { if (it.isAbsolute) it else File(base, index) }
        val tmp = File.createTempFile("coin-coin-index", null)
        try {
            if (real.isFile) real.copyTo(tmp, overwrite = true) else tmp.delete()   // copy = only changed files are hashed again
            val env = mapOf("GIT_INDEX_FILE" to tmp.path)
            git(base, "add", "-A", env = env) ?: return null
            git(base, "write-tree", env = env)?.trim()?.takeIf { it.isNotEmpty() }
        } finally { tmp.delete() }
    }.getOrNull()

    /** What changed from the last Submit's snapshot (or the review branch) to [tree]. Coin-coin's own folder is left out. */
    fun diffSince(project: Project, base: String, tree: String): String {
        val last = PropertiesComponent.getInstance(project).getValue(KEY)
        val from = last?.takeIf { git(base, "cat-file", "-e", it) != null } ?: ReviewPrompt.reviewBase(base).second
        val out = git(base, "diff", from, tree, "--", ".", ":(exclude).suisuinian").orEmpty().let(::withoutMarkers)
        return if (out.length > MAX_DIFF) out.take(MAX_DIFF) + "\n[…cut: the rest of the diff was too long]" else out
    }

    /**
     * The diff without the `[DONE]`/`[ACK]` blocks: written, reformatted, moved or cleaned up, they are never code
     * to review. A hunk or file where nothing else changed goes away, so a clean-up alone asks the AI nothing.
     */
    fun withoutMarkers(diff: String): String {
        if (diff.isBlank()) return diff
        val out = mutableListOf<String>()
        for (file in split(diff.trimEnd('\n').split('\n')) { it.startsWith("diff --git ") }) {
            val at = file.indexOfFirst { it.startsWith("@@ ") }
            if (at < 0) { out += file; continue }   // rename, binary, mode: no lines to look at
            val hunks = split(file.drop(at)) { it.startsWith("@@ ") }.mapNotNull(::hunkWithoutMarkers)
            if (hunks.isNotEmpty()) { out += file.take(at); hunks.forEach { out += it } }
        }
        return if (out.isEmpty()) "" else out.joinToString("\n") + "\n"
    }

    /** Cuts [lines] before each line where [starts] is true. */
    private fun split(lines: List<String>, starts: (String) -> Boolean): List<List<String>> {
        val parts = mutableListOf<MutableList<String>>()
        for (l in lines) if (parts.isEmpty() || starts(l)) parts += mutableListOf(l) else parts.last() += l
        return parts
    }

    /** Null = only markers changed here. The old and the new text are read apart, as each was in its file. */
    private fun hunkWithoutMarkers(hunk: List<String>): List<String>? {
        val drop = BooleanArray(hunk.size)
        for (other in listOf('-', '+')) {
            val side = (1 until hunk.size).filter { !hunk[it].startsWith(other) && !hunk[it].startsWith("\\") }
            val flags = CodeEdits.markerLineFlags(side.map { hunk[it].drop(1) })
            side.forEachIndexed { k, i -> if (flags[k]) drop[i] = true }
        }
        val kept = hunk.filterIndexed { i, _ -> !drop[i] }
        return kept.takeIf { k -> k.drop(1).any { it.startsWith("+") || it.startsWith("-") } }
    }

    /** A finding on lines [start]..[end] (1-based) that are only a `[DONE]`/`[ACK]` block: Coin-coin's own lines. */
    fun isAboutMarkers(ls: List<String>, start: Int, end: Int): Boolean {
        if (start < 1 || start > ls.size) return false
        val flags = CodeEdits.markerLineFlags(ls)
        val range = (start - 1..(end.coerceIn(start, ls.size) - 1)).filter { ls[it].isNotBlank() }
        return range.isNotEmpty() && range.all { flags[it] }
    }

    fun saveSnapshot(project: Project, tree: String) = PropertiesComponent.getInstance(project).setValue(KEY, tree)

    fun promptSection(diff: String): String = if (diff.isBlank()) "" else buildString {
        appendLine()
        appendLine("=== Lin's new code since the last Submit (check it, see the rules: findings) ===")
        appendLine("```diff"); appendLine(diff.trimEnd()); appendLine("```")
    }

    /** The new 🟣 threads, one per finding, on the lines Claude named. None on a `[DONE]`/`[ACK]` block. */
    fun threads(project: Project, findings: List<Finding>): List<ReviewThread> = findings.filterNot { f ->
        val doc = runCatching { CodeEdits.document(project, f.file) }.getOrNull()
        doc != null && isAboutMarkers(doc.text.split('\n'), f.startLine, f.endLine)
    }.map { f ->
        val code = lines(project, f.file, f.startLine, f.endLine)
        ReviewThread(file = f.file, startLine = f.startLine, endLine = f.endLine, code = code.orEmpty(),
            stale = f.startLine > 0 && code == null, status = Status.EXPLAINED).apply {
            messages += Message("Claude", f.html, kind = AuthorKind.AI, type = MsgType.REPLY)
            decision = f.decision
            preview = f.edits.ifEmpty { null }
            changeDecision = if (f.edits.isNotEmpty()) f.changeDecision else null
            options = f.options
            needsChoice = f.needsChoice
            changeId = ChangeContext.get(project).head?.changeId
        }
    }

    private fun lines(project: Project, rel: String, start: Int, end: Int): String? {
        val doc = runCatching { CodeEdits.document(project, rel) }.getOrNull() ?: return null
        if (start < 1 || start > doc.lineCount) return null
        val e = end.coerceIn(start, doc.lineCount)
        return doc.getText(com.intellij.openapi.util.TextRange(doc.getLineStartOffset(start - 1), doc.getLineEndOffset(e - 1)))
    }

    private fun git(base: String, vararg args: String, env: Map<String, String> = emptyMap()): String? = runCatching {
        val cmd = GeneralCommandLine("git", *args).withWorkDirectory(base).withCharset(Charsets.UTF_8).withEnvironment(env)
        val out = ExecUtil.execAndGetOutput(cmd, 60_000)
        if (out.exitCode == 0) out.stdout else null
    }.getOrNull()
}
