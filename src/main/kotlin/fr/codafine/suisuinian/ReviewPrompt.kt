package fr.codafine.suisuinian

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.util.ExecUtil
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import java.io.File

/**
 * The prompt you give another AI for a review. Its answer comes back through Import (format 7b).
 * Put your own base template in `.suisuinian/review-template.md` (e.g. Gerrit's review prompt);
 * the diff, project rules, past decisions and the output format are added after it.
 */
object ReviewPrompt {
    private const val DEFAULT_TEMPLATE = """You are reviewing a code change. Look for bugs, unclear code, missing cases,
and things that break the project's rules. Be concrete and short. Don't comment on style that the rules allow."""

    fun build(project: Project): String {
        val base = project.basePath ?: return ""
        val template = File(base, ".suisuinian/review-template.md").takeIf { it.isFile }?.readText() ?: DEFAULT_TEMPLATE
        val (diffCmd, diff) = diff(base)
        val rules = File(base, "CLAUDE.md").takeIf { it.isFile }?.readText()?.let { if (it.length > 12000) it.take(12000) + "\n[…cut]" else it }
        val decisions = decisions(project)
        return buildString {
            appendLine(template.trim()); appendLine()
            appendLine("## The change (`$diffCmd`)")
            appendLine("```diff"); appendLine(diff.ifBlank { "(empty diff)" }.let { if (it.length > 150_000) it.take(150_000) + "\n[…cut]" else it }); appendLine("```")
            appendLine()
            if (rules != null) { appendLine("## Project rules (CLAUDE.md)"); appendLine(rules.trim()); appendLine() }
            val refs = ReviewStore.get(project).threads.filter { it.status == Status.REFERENCE }
            if (refs.isNotEmpty()) {
                appendLine("## Reference code — context from the author, don't comment on it")
                refs.forEach { r ->
                    appendLine("${r.file}:${r.startLine}-${r.endLine}" + (r.messages.firstOrNull()?.text?.takeIf { it != "(reference)" }?.let { " — $it" } ?: ""))
                    appendLine("```"); appendLine(r.code.take(3000)); appendLine("```")
                }
                appendLine()
            }
            if (decisions.isNotEmpty()) {
                appendLine("## Decisions already taken — do NOT raise these again")
                decisions.forEach { appendLine("- $it") }
                appendLine()
            }
            appendLine("""## Output format — follow it exactly
One comment per line, nothing else (no titles, no lists, no code blocks):

path/from/repo/root:START-END | ? | your comment
path/from/repo/root:START | ! | your comment

- path from the repository root, line numbers in the NEW version of the file
- `?` = a question, `!` = you ask for a change
- the comment stays on ONE line
Example:
news/models.py:316-320 | ? | Why no display_mode filter here, unlike last_news_connected()?
news/views.py:97 | ! | Superusers get every display mode; add a comment or a test for it.""")
        }
    }

    /** `git diff origin/master...HEAD` (or main), else the uncommitted changes. */
    private fun diff(base: String): Pair<String, String> {
        for (b in listOf("origin/master", "origin/main")) {
            val out = git(base, "diff", "$b...HEAD") ?: continue
            if (out.isNotBlank()) return "git diff $b...HEAD" to out
        }
        return "git diff HEAD" to (git(base, "diff", "HEAD") ?: "")
    }

    private fun git(base: String, vararg args: String): String? = runCatching {
        val out = ExecUtil.execAndGetOutput(GeneralCommandLine("git", *args).withWorkDirectory(base).withCharset(Charsets.UTF_8), 30_000)
        if (out.exitCode == 0) out.stdout else null
    }.getOrNull()

    /** `[DONE]` / `[ACK]` blocks in the code + resolved threads in the store. */
    private fun decisions(project: Project): List<String> {
        val out = mutableListOf<String>()
        for (vf in CodeEdits.filesWithMarkers(project)) {
            val doc = ReadAction.compute<com.intellij.openapi.editor.Document?, Throwable> { FileDocumentManager.getInstance().getDocument(vf) } ?: continue
            CodeEdits.findMarkers(doc, vf).forEach { out += "${relativePath(project, vf)}:${it.lastLine + 2} [${it.kind}] ${it.text.replace('\n', ' ')}" }
        }
        ReviewStore.get(project).threads.forEach { t ->
            t.messages.lastOrNull { it.type == MsgType.DONE || it.type == MsgType.ACK }?.let { m ->
                val line = "${t.file}:${t.startLine} ${m.text.replace('\n', ' ')}"
                if (out.none { it.endsWith(m.text.replace('\n', ' ')) }) out += line
            }
        }
        return out
    }
}
