package fr.codafine.suisuinian

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * "Before / After" of an applied change, shown in the thread once you approve it.
 * Words taken out are red and struck through in Before; words put in are green and bold in After.
 * For HTML files (the slides) the text you read is compared, not the tags around it.
 */
object BeforeAfter {
    private const val RED = "#d1242f"
    private const val GREEN = "#1a7f37"

    /** One block per change. Empty when nothing differs. */
    fun html(file: String, pairs: List<Pair<String, String>>): String {
        val blocks = pairs.mapNotNull { (b, a) ->
            val before = readable(file, b)
            val after = readable(file, a)
            if (before == after) null else block(before, after)
        }
        if (blocks.isEmpty()) return ""
        return blocks.joinToString("")
    }

    private fun readable(file: String, s: String): String {
        val html = file.endsWith(".html", true) || file.endsWith(".htm", true)
        val text = if (html) org.jsoup.Jsoup.parseBodyFragment(s).text() else s
        return text.replace(' ', ' ').trim()
    }

    private fun block(before: String, after: String): String {
        val a = tokens(before)
        val b = tokens(after)
        // LCS on words: what is in both stays plain.
        val n = a.size; val m = b.size
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0)
            dp[i][j] = if (a[i] == b[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
        val out1 = StringBuilder(); val out2 = StringBuilder()
        var i = 0; var j = 0
        while (i < n || j < m) when {
            i < n && j < m && a[i] == b[j] -> { out1.append(esc(a[i])); out2.append(esc(b[j])); i++; j++ }
            j < m && (i == n || dp[i][j + 1] >= dp[i + 1][j]) -> { out2.append(ins(b[j])); j++ }
            else -> { out1.append(del(a[i])); i++ }
        }
        return "<div style='margin-top:6px'><b style='color:$RED'>Before</b></div><div>$out1</div>" +
            "<div style='margin-top:4px'><b style='color:$GREEN'>After</b></div><div>$out2</div>"
    }

    /** Words and the spaces between them, so the text comes back exactly. */
    private fun tokens(s: String) = Regex("\\s+|[^\\s]+").findAll(s).map { it.value }.toList()
    private fun esc(s: String) = ReplyRenderer.esc(s)
    private fun del(s: String) = if (s.isBlank()) s else "<s style='color:$RED'>${esc(s)}</s>"
    private fun ins(s: String) = if (s.isBlank()) s else "<b style='color:$GREEN'>${esc(s)}</b>"

    /**
     * For a change already in the file (🟢 made by Claude): the lines [start]..[end] of [rel] against git.
     * First what is not committed yet; if that is empty, the last commit that touched those lines.
     */
    fun fromGit(base: String, rel: String, start: Int, end: Int): List<Pair<String, String>> {
        if (start <= 0) return emptyList()
        val work = git(base, "diff", "-U0", "HEAD", "--", rel)?.let { hunks(it, start, end) }.orEmpty()
        if (work.isNotEmpty()) return work
        return git(base, "log", "-1", "--format=", "-L", "$start,$end:$rel")?.let { hunks(it, 0, Int.MAX_VALUE) }.orEmpty()
    }

    /** The "-" and "+" lines of each hunk whose new lines touch [start]..[end]. */
    private fun hunks(diff: String, start: Int, end: Int): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val head = Regex("^@@ -\\d+(?:,\\d+)? \\+(\\d+)(?:,(\\d+))? @@")
        var keep = false
        val minus = StringBuilder(); val plus = StringBuilder()
        fun flush() {
            if (keep && (minus.isNotEmpty() || plus.isNotEmpty())) out += minus.toString().trimEnd() to plus.toString().trimEnd()
            minus.clear(); plus.clear()
        }
        for (line in diff.lines()) {
            val h = head.find(line)
            when {
                h != null -> {
                    flush()
                    val s = h.groupValues[1].toInt()
                    val c = h.groupValues[2].ifEmpty { "1" }.toInt()
                    val e = s + maxOf(c, 1) - 1
                    keep = e.toLong() >= start - 1L && s.toLong() <= end + 1L
                }
                line.startsWith("---") || line.startsWith("+++") -> {}
                line.startsWith("-") -> minus.append(line.substring(1)).append('\n')
                line.startsWith("+") -> plus.append(line.substring(1)).append('\n')
            }
        }
        flush()
        return out
    }

    private fun git(base: String, vararg args: String): String? = try {
        val p = ProcessBuilder(listOf("git") + args).directory(File(base)).redirectErrorStream(false).start()
        val text = p.inputStream.bufferedReader(Charsets.UTF_8).readText()
        if (p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0) text else null
    } catch (e: Exception) { null }
}
