package fr.codafine.suisuinian

import com.intellij.openapi.project.Project

/**
 * The patch Claude would apply, shown on a 🟣 card BEFORE you approve: lines taken out on red, lines put in
 * on green, unchanged lines plain, with the line numbers of the file as it is now. Approve applies exactly this.
 */
object PatchPreview {
    private const val MAX_LINES = 40   // per edit; longer edits are cut, Preview change shows them whole

    /** Line diff of [old] → [new]: ' ' kept, '-' taken out, '+' put in (LCS on whole lines). */
    fun lineDiff(old: String, new: String): List<Pair<Char, String>> {
        val a = old.split('\n'); val b = new.split('\n')
        val n = a.size; val m = b.size
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0)
            dp[i][j] = if (a[i] == b[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
        val out = mutableListOf<Pair<Char, String>>()
        var i = 0; var j = 0
        while (i < n || j < m) when {
            i < n && j < m && a[i] == b[j] -> { out += ' ' to a[i]; i++; j++ }
            i < n && (j == m || dp[i + 1][j] >= dp[i][j + 1]) -> { out += '-' to a[i]; i++ }
            else -> { out += '+' to b[j]; j++ }
        }
        return out
    }

    /** The edits for option [n] (1-based), or for the single change: edits without an option go with every option. */
    fun editsFor(t: ReviewThread, n: Int?): List<Edit> =
        t.preview.orEmpty().filter { it.option == null || n == null || it.option == n }

    /** 1-based line where [e] starts in the file now, or null when its old text isn't found (the code moved). */
    private fun lineOf(project: Project, e: Edit): Int? {
        val text = CodeEdits.document(project, e.file)?.text ?: return null
        val op = EditMatch.locate(text, e.oldString, e.newString).getOrNull() ?: return null
        return text.substring(0, op.start).count { it == '\n' } + 1
    }

    fun html(project: Project, t: ReviewThread, dark: Boolean, fg: String, link: String, muted: String): String {
        val edits = t.preview.orEmpty()
        if (edits.isEmpty()) return ""
        val red = if (dark) "#4b1f22" else "#ffebe9"
        val green = if (dark) "#1f3b26" else "#dafbe1"
        val groups: List<Pair<String?, List<Edit>>> =
            if (t.options.isEmpty() || edits.all { it.option == null }) listOf(null to edits)
            else t.options.take(6).mapIndexed { i, o -> "${i + 1}. $o" to editsFor(t, i + 1) }.filter { it.second.isNotEmpty() }
        return buildString {
            append("<div style='margin-top:10px'><b>What Approve changes</b> <span style='color:$muted'>(not applied yet)</span></div>")
            for ((label, list) in groups) {
                label?.let { append("<div style='margin-top:8px'><b>${ReplyRenderer.esc(it)}</b></div>") }
                for (e in list) {
                    val at = lineOf(project, e)
                    val where = ReplyRenderer.esc(e.file) + (at?.let { ":$it" } ?: "")
                    append("<div style='margin-top:6px'><a href='goto:${ReplyRenderer.esc(e.file)}:${at ?: 1}' style='color:$link'>$where</a>")
                    if (at == null) append(" <span style='color:#e5484d'>⚠ this code is not in the file any more: Approve will ask ${aiName()} again</span>")
                    append("</div>")
                    append("<table width='100%' cellspacing='0' cellpadding='1'>")
                    val line = at
                    val rows = lineDiff(e.oldString, e.newString)
                    for ((k, row) in rows.take(MAX_LINES).withIndex()) {
                        val (mark, s) = row
                        val bg = when (mark) { '-' -> " bgcolor='$red'"; '+' -> " bgcolor='$green'"; else -> "" }
                        val num = if (mark == '+' || line == null) "" else (line + k - rows.take(k).count { it.first == '+' }).toString()
                        append("<tr><td width='1' style='color:$muted;font-family:monospace'>$num</td>")
                        append("<td$bg style='color:$fg;font-family:monospace'>${if (mark == ' ') "&nbsp;" else mark} ${code(s)}</td></tr>")
                    }
                    if (rows.size > MAX_LINES) append("<tr><td></td><td style='color:$muted'>… ${rows.size - MAX_LINES} more lines</td></tr>")
                    append("</table>")
                }
            }
        }
    }

    /** Escaped, with the indentation kept (Swing HTML eats leading spaces). */
    private fun code(s: String): String {
        val indent = s.takeWhile { it == ' ' || it == '\t' }
        val pad = indent.sumOf { if (it == '\t') 4 else 1 }
        return "&nbsp;".repeat(pad) + ReplyRenderer.esc(s.substring(indent.length)).ifEmpty { "&nbsp;" }
    }
}
