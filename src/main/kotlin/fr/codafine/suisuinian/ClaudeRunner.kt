package fr.codafine.suisuinian

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.util.SystemInfo
import java.io.File

data class ClaudeReply(
    val id: String, val propose: Boolean, val html: String,
    val needsChoice: Boolean, val disagrees: Boolean, val worthNoting: Boolean, val edits: List<Edit>,
    val decision: String?,
    val options: List<String> = emptyList(),
    val changeDecision: String? = null,
)

data class ClaudeResult(val replies: Map<String, ClaudeReply>, val sessionId: String?, val raw: String,
                        val findings: List<Finding> = emptyList())

/** Runs `claude -p` in the project folder, read-only. Claude explains, or proposes edits it does NOT apply. */
object ClaudeRunner {
    private const val READ_ONLY_TOOLS =
        "Read Grep Glob Bash(git diff:*) Bash(git log:*) Bash(git show:*) Bash(git status:*) Bash(git blame:*)"

    private const val SCHEMA = """{"type":"object","properties":{"replies":{"type":"array","items":{"type":"object",
        "properties":{
          "id":{"type":"string"},
          "kind":{"type":"string","enum":["explain","propose"]},
          "reply":{"type":"string"},
          "decision":{"type":"string"},
          "change_decision":{"type":"string"},
          "options":{"type":"array","items":{"type":"string"}},
          "needs_choice":{"type":"boolean"},
          "disagrees":{"type":"boolean"},
          "worth_noting":{"type":"boolean"},
          "edits":{"type":"array","items":{"type":"object","properties":{
            "file":{"type":"string"},"old_string":{"type":"string"},"new_string":{"type":"string"},"option":{"type":"integer"}},
            "required":["file","old_string","new_string"]}}
        },"required":["id","kind","reply","decision"]}},
      "findings":{"type":"array","items":{"type":"object",
        "properties":{
          "file":{"type":"string"},
          "start_line":{"type":"integer"},
          "end_line":{"type":"integer"},
          "reply":{"type":"string"},
          "decision":{"type":"string"},
          "change_decision":{"type":"string"},
          "options":{"type":"array","items":{"type":"string"}},
          "needs_choice":{"type":"boolean"},
          "edits":{"type":"array","items":{"type":"object","properties":{
            "file":{"type":"string"},"old_string":{"type":"string"},"new_string":{"type":"string"},"option":{"type":"integer"}},
            "required":["file","old_string","new_string"]}}
        },"required":["file","start_line","reply","decision","edits"]}}},"required":["replies"]}"""

    private const val RULES = """You are Lin's code-review partner (the Coin-coin plugin in PyCharm).
Lin leaves review comments on lines, like Gerrit. Threads can also hold comments from Gerrit reviewers
or from other AIs (shown with their names). Each message has a type: QUESTION, REQUEST (wants a change),
REPLY, PROPOSAL, REJECT, CHANGE, COMMENT (a reviewer's point).

For each thread, look at the real code first (read the file, git diff, git log, grep). Don't guess.
Follow the project's own patterns. Before you suggest or write code, find 1-2 places in the repo that already do
the same kind of thing (same kind of view, form, template, JS, test) and do it their way: same helpers, names,
structure, style. Name the example you followed in your reply (a goto: link). Only invent when the repo has nothing
like it, and say so.
Answer the LAST message of the thread.

FIRST you only answer. Lin decides after reading, card by card:
  Approve → you write the code;  Acknowledge → no change, the thread is closed.
- kind = "explain" (the normal case, ALWAYS unless Lin approved): answer, explain, discuss.
  If a change would fix it, say what you would change, so Lin can Approve it, AND send the exact patch in "edits"
  (same rules as for "propose" below). It is NOT applied: Lin sees it on the card as a diff, and Approve applies
  exactly these edits, with no new round. Also set "change_decision" = the [DONE] line for when Lin approves.
  No change to suggest → no edits.
  ONE Approve applies EVERYTHING you describe, so describe the complete change:
  * the same problem in other places (same pattern, other template / view) → include them in the change. Never leave
    them as "only if you want": that costs Lin another round. Put them all in the edits too.
  * real alternatives (different ways, or a clear extra that changes behavior) → list them in "options", short labels
    in the thread's language, e.g. ["Seulement post_en_list.html", "post_en_list.html + landing.html"], and set
    needs_choice. Lin gets one Approve button per option. No options = one Approve for the whole change.
    With options, give each edit its "option" number (1 = first option); an edit every option needs has no number.
- kind = "propose": ONLY when the last message is Lin's approval ("Approved: change the code as you described…").
  (This happens when the patch you showed no longer fits the file.)
  Then send the edits for exactly the change you described before (the chosen option, when it names one):
  old_string = text copied EXACTLY from the current file, long enough to appear only once;
  new_string = the replacement. Keep edits small. In "reply", say in 2-3 sentences what you changed.
  You must NOT edit files yourself: the plugin applies your edits.
- After a REJECT, discuss; don't send the same patch again unless asked.
- decision: ONE short line (plain text, no HTML, SAME language as your reply — French thread → French line).
  It is written in the code above the lines, as a comment:
  For "explain": the line for when Lin acknowledges (no change): what was understood or decided, e.g.
    "Comportement voulu : le superuser voit tous les modes, couvert par test_news_superuser" → "# [ACK] 决定：…".
  For "propose" (and change_decision): what you changed and why, e.g. "« Lire la suite » dans un <p> pour qu'il passe à la ligne"
    → "# [DONE] 决定：…".
Marks (true/false):
- needs_choice: you give Lin several options to pick from.
- disagrees: Lin (or a reviewer) thought it was a problem, and you think it is not.
- worth_noting: the answer is a project rule, trap or convention worth writing into CLAUDE.md.
An HTML file can be a document Lin reads in the preview (a page, not code); "text Lin selected" tells you which words Lin means.
Same rule there: answer and investigate first. Change the document (colors, bold, tables, rewording) only after Lin approves.
"References" at the top of the prompt are context only: never reply to them, they have no thread id.
Lines like "# [DONE] 决定：…" / "# [ACK] 决定：…" in the code are past decisions. Respect them.

LIN'S NEW CODE ("findings"). The prompt may end with a diff of the code Lin wrote since the last Submit.
Check it like a careful reviewer: bugs, missing cases, things that break the project's rules or patterns, a clearly
simpler way. Not style the project allows, not taste.
- The code is fine → send no finding for it. Say nothing: no praise, no "looks good".
- Something should change → one finding per problem: file + start_line/end_line in the CURRENT file (re-read it),
  reply = what is wrong and why, and the fix (same writing rules as a reply), edits = the exact patch (same rules as
  for "propose"; NOT applied, Lin approves it), decision = the [ACK] line if Lin keeps the code as it is,
  change_decision = the [DONE] line if Lin approves the patch. Options / needs_choice work as in a reply.
- Skip the "[DONE] 决定：…" / "[ACK] 决定：…" lines and the code right under a [DONE]: Coin-coin wrote those from
  patches Lin already approved. Never a finding about such a line itself (its place, format, wording, or that it
  was changed or deleted). Skip lines a thread above already talks about.
- Write findings in the language of Lin's threads (French when unsure).
"findings" is empty when the prompt has no such diff.

Writing the reply:
- Small HTML, no markdown. Allowed tags only: <p> <br> <b> <i> <code> <pre> <ul> <ol> <li> <h4> <blockquote> <a>.
- EVERY time you name a place in the code, make it a link:
  <a href="goto:path/from/repo/root.py:35">TableauDoubleEntreeCocheWidget</a> (path from the repo root, 1-based line).
  This includes places you write as file:line in the text, e.g.
  <a href="goto:kwyk_templates/news/home.html:6">home.html:6</a> — never a bare file name without the link.
- Snippets in <pre>…</pre> (escape < and >), short.
- Answer in the language of the thread (EN / FR / 中文). Plain, short, B2-level English when in English.
- Return one reply per thread id you were given (none when no thread was given)."""

    fun findClaude(): String {
        System.getenv("SUISUINIAN_CLAUDE")?.let { return it }
        val home = System.getProperty("user.home")
        val candidates = if (SystemInfo.isWindows)
            listOf("$home\\.local\\bin\\claude.exe", "$home\\AppData\\Roaming\\npm\\claude.cmd")
        else
            listOf("$home/.local/bin/claude", "/usr/local/bin/claude", "/opt/homebrew/bin/claude", "$home/.npm-global/bin/claude")
        candidates.firstOrNull { File(it).canExecute() }?.let { return it }
        // On PATH? (PyCharm started from the Dock has a short PATH, hence the list above.)
        System.getenv("PATH")?.split(File.pathSeparatorChar)?.map { File(it, if (SystemInfo.isWindows) "claude.exe" else "claude") }
            ?.firstOrNull { it.canExecute() }?.let { return it.path }
        // Last resort: the copy inside the Claude desktop app (newest version). It needs its own login: `claude` then /login.
        if (SystemInfo.isMac) File("$home/Library/Application Support/Claude/claude-code").listFiles()
            ?.flatMap { v -> v.listFiles()?.toList().orEmpty() }
            ?.map { File(it, "claude.app/Contents/MacOS/claude") }?.filter { it.canExecute() }
            ?.maxByOrNull { it.lastModified() }?.let { return it.path }
        throw IllegalStateException("Claude Code (the claude command) is not installed on this computer. " +
            "Install it in a terminal with: curl -fsSL https://claude.ai/install.sh | bash — then run claude once to log in, and Submit again.")
    }

    fun promptForThreads(threads: List<ReviewThread>, references: List<ReviewThread> = emptyList()): String = buildString {
        if (references.isNotEmpty()) {
            appendLine("References: code Lin marked as context for the threads below. Do NOT reply to these, use them when they help.\n")
            for (r in references) {
                appendLine("--- reference: ${r.file}, lines ${r.startLine}-${r.endLine}" + (if (r.stale) " (changed since, re-read the file)" else ""))
                r.messages.firstOrNull()?.text?.takeIf { it != "(reference)" }?.let { appendLine("note: $it") }
                appendLine("```"); appendLine(r.code.take(4000)); appendLine("```")
            }
            appendLine()
        }
        if (threads.isEmpty()) appendLine("No thread is waiting this time: only check Lin's new code below.\n")
        else appendLine("Reply to each of these review threads.\n")
        for (t in threads) {
            appendLine("=== thread id: ${t.id} ===")
            if (t.startLine > 0) appendLine("file: ${t.file}, lines ${t.startLine}-${t.endLine}") else appendLine("file: ${t.file} (whole file / change)")
            t.quote?.let { appendLine("text Lin selected in the rendered page (HTML preview): \"${it.take(1000)}\"") }
            if (t.stale) appendLine("NOTE: the code below no longer matches the file exactly (it changed since).")
            if (t.code.isNotBlank()) { appendLine("code:"); appendLine("```"); appendLine(t.code.take(4000)); appendLine("```") }
            for (m in t.messages) {
                val who = when (m.authorKind) { AuthorKind.ME -> "Lin (author)"; AuthorKind.AI -> "${m.displayName} (AI)"; AuthorKind.GERRIT -> "${m.displayName} (Gerrit reviewer)" }
                appendLine("[${m.type ?: if (m.authorKind == AuthorKind.ME) MsgType.QUESTION else MsgType.REPLY}] $who, ${m.time}: ${m.text}")
            }
            appendLine()
        }
    }

    /** Lin may give the AI another name in Settings → Tools → Coin-coin. */
    private fun nameRule(): String = aiName().let { n ->
        if (n == CoinCoinSettings.DEFAULT_AI_NAME) "" else "\nIn this plugin Lin calls you \"$n\". Answer to that name; you are still Claude underneath."
    }

    /**
     * The skill files from Settings → Tools → Coin-coin, read by the plugin and put in the rules: the AI follows
     * them without having to find or load them. Missing files are skipped; each is capped so the command stays short.
     */
    private fun skillRules(basePath: String): String {
        val paths = runCatching { CoinCoinSettings.get().state.skillPaths }.getOrNull().orEmpty()
            .split(';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        val parts = paths.mapNotNull { p ->
            val f = java.io.File(p).let { if (it.isAbsolute) it else java.io.File(basePath, p) }
            if (!f.isFile) return@mapNotNull null
            val text = runCatching { f.readText() }.getOrNull()?.take(30_000) ?: return@mapNotNull null
            "----- $p -----\n$text"
        }
        if (parts.isEmpty()) return ""
        return "\n\nPROJECT SKILLS (given by Lin). Apply their conventions and checks in every reply and every edit you propose.\n" +
            "Take only their rules about the code; for what you output and when you may change code, the rules above win\n" +
            "(e.g. a review skill that \"never writes code\" still gives its conventions to your proposed edits).\n" +
            parts.joinToString("\n")
    }

    fun run(basePath: String, prompt: String, resumeSession: String?, indicator: ProgressIndicator): ClaudeResult {
        val cmd = GeneralCommandLine(findClaude())
            .withWorkDirectory(basePath)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            .withCharset(Charsets.UTF_8)
        cmd.addParameters("-p", "--output-format", "json", "--json-schema", SCHEMA.replace(Regex("\\s+"), " "),
            "--append-system-prompt", RULES + nameRule() + skillRules(basePath), "--allowedTools", READ_ONLY_TOOLS)
        if (resumeSession != null) cmd.addParameters("--resume", resumeSession)

        val handler = CapturingProcessHandler(cmd)
        handler.processInput.use { it.write(prompt.toByteArray(Charsets.UTF_8)) }
        val out = handler.runProcessWithProgressIndicator(indicator)
        if (out.isCancelled) throw RuntimeException("Cancelled")
        if (out.exitCode != 0 && out.stdout.isBlank())
            throw RuntimeException("claude exited with ${out.exitCode}: ${out.stderr.take(800)}")
        return parse(out.stdout)
    }

    private fun JsonObject.bool(k: String) = get(k)?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false

    private fun parse(stdout: String): ClaudeResult {
        val json = JsonParser.parseString(stdout.trim()).asJsonObject
        if (json.get("is_error")?.asBoolean == true)
            throw RuntimeException("Claude error: " + (json.get("result")?.asString ?: stdout.take(500)))
        val session = json.get("session_id")?.asString
        val structured = json.getAsJsonObject("structured_output")
            ?: runCatching { JsonParser.parseString(json.get("result").asString).asJsonObject }.getOrNull()
            ?: throw RuntimeException("Claude gave no structured answer: " + (json.get("result")?.asString?.take(300) ?: ""))
        val replies = structured.getAsJsonArray("replies").map { it.asJsonObject }.associate { r ->
            val edits = r.getAsJsonArray("edits")?.map { e -> e.asJsonObject.let {
                Edit(it.get("file").asString, it.get("old_string").asString, it.get("new_string").asString,
                    it.get("option")?.takeIf { o -> o.isJsonPrimitive }?.asInt) } } ?: emptyList()
            val id = r.get("id").asString
            id to ClaudeReply(id, r.get("kind")?.asString == "propose" && edits.isNotEmpty(), r.get("reply").asString,
                r.bool("needs_choice"), r.bool("disagrees"), r.bool("worth_noting"), edits,
                r.get("decision")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() },
                r.getAsJsonArray("options")?.mapNotNull { o -> o.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() } } ?: emptyList(),
                r.get("change_decision")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() })
        }
        val findings = structured.getAsJsonArray("findings")?.mapNotNull { el -> runCatching {
            val f = el.asJsonObject
            val start = f.get("start_line").asInt
            Finding(f.get("file").asString, start, f.get("end_line")?.takeIf { it.isJsonPrimitive }?.asInt ?: start,
                f.get("reply").asString,
                f.get("decision")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() },
                f.get("change_decision")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() },
                f.getAsJsonArray("edits")?.map { e -> e.asJsonObject.let {
                    Edit(it.get("file").asString, it.get("old_string").asString, it.get("new_string").asString,
                        it.get("option")?.takeIf { o -> o.isJsonPrimitive }?.asInt) } } ?: emptyList(),
                f.getAsJsonArray("options")?.mapNotNull { o -> o.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() } } ?: emptyList(),
                f.bool("needs_choice"))
        }.getOrNull() }.orEmpty()
        return ClaudeResult(replies, session, stdout, findings)
    }
}
