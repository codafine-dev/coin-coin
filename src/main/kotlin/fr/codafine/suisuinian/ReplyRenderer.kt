package fr.codafine.suisuinian

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.safety.Safelist
import java.io.File

/**
 * Turns a message (Claude's small HTML, or older markdown) into styled Swing HTML:
 * - code blocks get a dark box and fold when they are long,
 * - goto: links, `path:line` and "(line 35)" become clickable,
 * - everything is sanitized to a small tag list, so the look stays the same.
 */
class ReplyRenderer(
    private val basePath: String?,
    private val c: Theme,
    private val expanded: Set<String>,
    /** Optional syntax highlighter for code blocks: plain code in, colored HTML out. */
    private val highlight: ((String) -> String)? = null,
    /** Written path (maybe only a file name) + the thread's file → path from the repo root, or null. */
    private val resolve: ((String, String?) -> String?)? = null,
) {
    data class Theme(
        val codeBg: String, val codeFg: String, val link: String, val muted: String,
    )

    companion object {
        const val FOLD_OVER = 12   // fold code blocks longer than this
        const val FOLD_SHOW = 6    // lines shown when folded

        private val SAFE: Safelist = Safelist.none()
            .addTags("p", "br", "b", "strong", "i", "em", "code", "pre", "ul", "ol", "li", "a", "h4", "blockquote")
            .addAttributes("a", "href")
            .addProtocols("a", "href", "goto")
            .preserveRelativeLinks(true)

        private val LOC = Regex("""(?<![\w/.-])([\w.\-]+(?:/[\w.\-]+)*\.\w+):(\d+)(?:[-–]\d+)?(?:,\s?\d+(?:[-–]\d+)?)*""")
        // "TableauDoubleEntreeCocheWidget (line 35)" -> link the name too
        private val LINE_REF = Regex("""(?:\b[A-Za-z_][\w.]*\(?\)?\s+)?\((?:line|ligne|l\.)\s*(\d+)\)""", RegexOption.IGNORE_CASE)

        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        private fun looksLikeHtml(s: String) = Regex("""</?(p|pre|code|ul|li|b|a|br)\b""").containsMatchIn(s)
    }

    /** [key] is unique per message, used to remember which blocks are unfolded. [threadFile] is the default for "(line N)". */
    fun render(text: String, key: String, threadFile: String?): String {
        val clean = text.replace(Regex("^\\s*\\[REPONSE\\]\\s*"), "")
        val html = if (looksLikeHtml(clean)) clean else markdownToHtml(clean)
        val doc = Jsoup.parseBodyFragment(Jsoup.clean(html, "goto://x/", SAFE))
        doc.outputSettings().prettyPrint(false)

        doc.select("pre").forEachIndexed { i, pre -> stylePre(pre, "$key:$i") }
        doc.select("code").forEach {
            it.attr("style", "font-family:monospace;background-color:${c.codeBg};color:${c.codeFg}")
        }
        linkifyText(doc, threadFile)
        doc.select("a[href]").forEach { a ->
            var href = a.attr("href").removePrefix("goto://x/")
            if (href.startsWith("goto:")) {
                val loc = href.removePrefix("goto:")
                val p = loc.substringBeforeLast(':').takeIf { loc.contains(':') } ?: loc
                val line = if (loc.contains(':')) loc.substringAfterLast(':').takeWhile { it.isDigit() }.ifEmpty { "1" } else "1"
                where(p, threadFile)?.let { href = "goto:$it:$line" }
            }
            a.attr("href", href)
            if (href.startsWith("goto:")) a.attr("style", "color:${c.link}")
        }
        doc.select("p").attr("style", "margin-top:4px;margin-bottom:10px")
        doc.select("li").attr("style", "margin-bottom:6px")
        return doc.body().html()
    }

    /** A code block from a thread's selection. */
    fun renderSnippet(code: String, key: String): String =
        render("<pre>${esc(code)}</pre>", key, null)

    private fun stylePre(pre: Element, key: String) {
        val lines = pre.wholeText().trimEnd('\n').lines()
        val long = lines.size > FOLD_OVER
        val open = key in expanded
        val shown = if (long && !open) lines.take(FOLD_SHOW) else lines
        val box = Element("table").attr("width", "100%").attr("cellpadding", "6").attr("cellspacing", "0")
        val td = box.appendElement("tr").appendElement("td").attr("bgcolor", c.codeBg)
        val codePre = td.appendElement("pre").attr("style", "margin:0;font-family:monospace;color:${c.codeFg}")
        val joined = shown.joinToString("\n")
        if (highlight != null) codePre.html(highlight.invoke(joined)) else codePre.appendChild(TextNode(joined))
        if (long) {
            val label = if (open) "▾ fold" else "▸ show all ${lines.size} lines"
            td.appendElement("a").attr("href", "fold:$key").attr("style", "color:${c.muted}").text(label)
        }
        pre.replaceWith(box)
    }

    /** Make plain-text locations clickable, outside code blocks and existing links. */
    private fun linkifyText(doc: Document, threadFile: String?) {
        val nodes = doc.body().select("*").flatMap { it.textNodes() }
            .filter { n ->
                val parent = n.parent() as? Element ?: return@filter false
                (listOf(parent) + parent.parents()).none { it.tagName() == "a" || it.tagName() == "pre" }
            }
        for (node in nodes) {
            val text = node.text()
            var html = esc(text)
            html = LOC.replace(html) { m ->
                val path = where(m.groupValues[1], threadFile)
                if (path != null) "<a href=\"goto:$path:${m.groupValues[2]}\">${m.value}</a>" else m.value
            }
            if (threadFile != null && exists(threadFile))
                html = LINE_REF.replace(html) { m -> "<a href=\"goto:$threadFile:${m.groupValues[1]}\">${m.value}</a>" }
            if (html != esc(text)) {
                val span = Element("span").html(html)
                node.replaceWith(span)
            }
        }
    }

    private fun where(written: String, threadFile: String?): String? =
        if (exists(written)) written else resolve?.invoke(written, threadFile)

    private fun exists(path: String) = basePath != null && File(basePath, path).isFile

    /** Older replies were markdown: fenced blocks, `code`, **bold**, "- " lists. */
    private fun markdownToHtml(md: String): String {
        val out = StringBuilder()
        val lines = md.lines()
        var i = 0
        var inList = false
        fun closeList() { if (inList) { out.append("</ul>"); inList = false } }
        fun inline(t: String): String {
            val parts = t.split('`')
            return parts.mapIndexed { idx, p ->
                if (idx % 2 == 1 && idx < parts.size - 1) "<code>${esc(p)}</code>"
                else esc(p).replace(Regex("\\*\\*(.+?)\\*\\*"), "<b>$1</b>")
            }.joinToString("")
        }
        var para = StringBuilder()
        fun closePara() { if (para.isNotEmpty()) { out.append("<p>").append(para).append("</p>"); para = StringBuilder() } }
        while (i < lines.size) {
            val line = lines[i]
            if (line.trimStart().startsWith("```")) {
                closePara(); closeList()
                val code = StringBuilder(); i++
                while (i < lines.size && !lines[i].trimStart().startsWith("```")) { code.appendLine(lines[i]); i++ }
                i++
                out.append("<pre>").append(esc(code.toString())).append("</pre>")
                continue
            }
            val bullet = Regex("^\\s*[-*•]\\s+(.*)").find(line)
            when {
                bullet != null -> { closePara(); if (!inList) { out.append("<ul>"); inList = true }
                    out.append("<li>").append(inline(bullet.groupValues[1])).append("</li>") }
                line.isBlank() -> { closePara(); closeList() }
                else -> { closeList(); if (para.isNotEmpty()) para.append("<br>"); para.append(inline(line)) }
            }
            i++
        }
        closePara(); closeList()
        return out.toString()
    }
}
