package fr.codafine.suisuinian

import com.intellij.lang.LanguageCommenters
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import java.io.File

/** A `[DONE]` / `[ACK]` block found in the code. Lines are 0-based, inclusive. */
data class MarkerBlock(val file: VirtualFile, val firstLine: Int, val lastLine: Int, val kind: String, val text: String)

/**
 * Everything that touches the code itself:
 * re-anchoring threads (and 💤), writing `[DONE]`/`[ACK]` decisions, finding and cleaning them.
 */
object CodeEdits {
    // `# [DONE] 决定：…`, `// [ACK] …`, `<!-- [DONE] … -->`, `{# [ACK] … #}`
    private val PREFIXES = listOf("<!--", "{#", "/*", "//", "--", "#", ";")
    private val MARKER = Regex("""^(\s*)(<\s*!\s*--|\{#|/\*|//|--|#|;)\s*\[(DONE|ACK)]\s*(.*)$""")
    private val DECISION = Regex("""\[(DONE|ACK)]\s*决定""")
    /** `< !--`: an HTML comment a code formatter broke (it read it as Python: `a < !b`). Never valid code. */
    private val BROKEN_HTML = Regex("""^\s*<(\s+!\s*|!\s+)--\s*""")
    /** How far a formatter may have wrapped one decision (it can put one word per line). */
    private const val MAX_WRAPPED_LINES = 120

    fun vfile(project: Project, rel: String): VirtualFile? =
        LocalFileSystem.getInstance().findFileByIoFile(File(project.basePath, rel))

    fun document(project: Project, rel: String): Document? =
        vfile(project, rel)?.let { vf -> ReadAction.compute<Document?, Throwable> { FileDocumentManager.getInstance().getDocument(vf) } }

    private fun lines(doc: Document): List<String> = doc.text.split('\n')

    // ---------------------------------------------------------------- anchors and 💤

    /**
     * For every thread in [rel]: if its stored code is no longer at its line, look for it
     * elsewhere in the file (nearest match wins) and move the thread there. Not found → 💤.
     * Also notices a `[DONE]`/`[ACK]` block just above the code → ⚫ (except 🟢: the AI wrote [DONE]
     * when it changed the code, and you still have to look at the change).
     */
    fun resync(project: Project, rel: String) {
        val store = ReviewStore.get(project)
        val threads = store.threadsFor(rel).filter { it.startLine > 0 && it.code.isNotBlank() }
        if (threads.isEmpty()) return
        val doc = document(project, rel)
        val fileLines = doc?.let { lines(it) }
        val updates = mutableMapOf<String, (ReviewThread) -> Unit>()
        for (t in threads) {
            val snippet = t.code.trimEnd('\n').split('\n').map { it.trimEnd() }
            var start = t.startLine
            var stale = true
            if (fileLines != null) {
                fun matchesAt(i: Int) = i >= 0 && i + snippet.size <= fileLines.size &&
                    snippet.indices.all { fileLines[i + it].trimEnd() == snippet[it] }
                if (matchesAt(t.startLine - 1)) stale = false
                else {
                    val hits = (0..fileLines.size - snippet.size).filter { matchesAt(it) }
                    hits.minByOrNull { kotlin.math.abs(it - (t.startLine - 1)) }?.let { start = it + 1; stale = false }
                }
            }
            // 🟢 / 🟣: Claude already wrote [DONE] / [ACK] above the code, you still have to read it.
            val marker = if (!stale && fileLines != null && t.status !in setOf(Status.CHANGED, Status.EXPLAINED, Status.REFERENCE))
                markerAbove(fileLines, start - 1) else null
            val newStart = start
            val changed = newStart != t.startLine || stale != t.stale ||
                (marker != null && t.status != Status.RESOLVED)
            if (changed) updates[t.id] = { th ->
                th.endLine = newStart + (th.endLine - th.startLine)
                th.startLine = newStart
                th.stale = stale
                if (marker != null && th.status != Status.RESOLVED) {
                    th.status = Status.RESOLVED
                    if (th.messages.none { it.type == MsgType.DONE || it.type == MsgType.ACK })
                        th.messages += Message("Lin", "[${marker.first}] ${marker.second}", kind = AuthorKind.ME,
                            type = if (marker.first == "DONE") MsgType.DONE else MsgType.ACK)
                }
            }
        }
        if (updates.isNotEmpty()) store.updateAll { list -> list.forEach { t -> updates[t.id]?.invoke(t) } }
    }

    /** A marker block ending right above line [line0] (0-based)? Returns (DONE|ACK, decision text). */
    private fun markerAbove(lines: List<String>, line0: Int): Pair<String, String>? =
        rawBlocks(lines).find { it.last == line0 - 1 }?.let { it.kind to it.text }

    /** A block in plain lines (0-based, inclusive). */
    data class RawBlock(val first: Int, val last: Int, val kind: String, val text: String)

    /**
     * Every `[DONE]`/`[ACK]` block: the marker line and its continuation lines. A comment with an end
     * (HTML, template or CSS comment) that a formatter wrapped on several lines counts up to that end.
     * Never a block: a comment whose end is not found, or with code after its end on the same line
     * (deleting the lines would delete code).
     */
    fun rawBlocks(ls: List<String>): List<RawBlock> {
        val out = mutableListOf<RawBlock>()
        var i = 0
        while (i < ls.size) {
            val m = MARKER.find(ls[i])
            if (m == null) { i++; continue }
            val prefix = if (m.groupValues[2].startsWith("<")) "<!--" else m.groupValues[2]
            var j = commentEnd(ls, i, prefix)
            if (j == null) { i++; continue }
            val text = mutableListOf(clean(m.groupValues[4], prefix))
            for (k in i + 1..j) text += clean(ls[k], prefix)
            while (j!! + 1 < ls.size && MARKER.find(ls[j + 1]) == null) {
                val next = ls[j + 1]
                val broken = BROKEN_HTML.find(next)
                if (broken != null) {
                    val end = commentEnd(ls, j + 1, "<!--") ?: break
                    text += clean(next.substring(broken.value.length), "<!--")
                    for (k in j + 2..end) text += clean(ls[k], "<!--")
                    j = end
                } else {
                    text += continuation(next) ?: break
                    j++
                }
            }
            out += RawBlock(i, j, m.groupValues[3], text.filter { it.isNotEmpty() }.joinToString("\n"))
            i = j + 1
        }
        return out
    }

    private fun suffixOf(prefix: String) = when (prefix) { "<!--" -> "-->"; "{#" -> "#}"; "/*" -> "*/"; else -> "" }

    /** The line where the comment opened on line [i] ends, or null (see [rawBlocks]). */
    private fun commentEnd(ls: List<String>, i: Int, prefix: String): Int? {
        val suffix = suffixOf(prefix)
        if (suffix.isEmpty()) return i
        for (k in i..minOf(ls.lastIndex, i + MAX_WRAPPED_LINES)) {
            if (k > i && MARKER.find(ls[k]) != null) return null
            val at = ls[k].indexOf(suffix)
            if (at >= 0) return if (ls[k].substring(at + suffix.length).isBlank()) k else null
        }
        return null
    }

    /** Lines (0-based) with a decision Coin-coin can't delete safely: not in a block of [rawBlocks]. */
    fun leftovers(ls: List<String>): List<Int> {
        val flags = markerLineFlags(ls)
        return ls.indices.filter { !flags[it] && (MARKER.find(ls[it]) != null || DECISION.containsMatchIn(ls[it])) }
    }

    /** `#   more text` (prefix + at least 2 spaces) continues a marker block. Plain `# comment` does not. */
    private fun continuation(line: String): String? {
        val t = line.trimStart()
        for (p in PREFIXES) if (t.startsWith(p)) {
            val rest = t.removePrefix(p)
            return if (rest.startsWith("  ") && rest.isNotBlank()) clean(rest.trim(), p) else null
        }
        return null
    }

    /**
     * For each line: true when it is part of a `[DONE]`/`[ACK]` block (the marker line or one of
     * its continuation lines). Same rules as [findMarkers], on plain text.
     */
    fun markerLineFlags(ls: List<String>): BooleanArray {
        val out = BooleanArray(ls.size)
        for (b in rawBlocks(ls)) for (k in b.first..b.last) out[k] = true
        return out
    }

    private fun clean(s: String, prefix: String) = s.trim().removeSuffix(suffixOf(prefix)).trim()

    // ---------------------------------------------------------------- writing decisions

    /** Line comment prefix and suffix for this file ("#", "") or ("<!--", " -->"). */
    fun commentSyntax(vf: VirtualFile): Pair<String, String> {
        // Django / Jinja templates: {# … #} never reaches the browser, <!-- … --> would.
        if (vf.extension?.lowercase() in setOf("html", "htm", "jinja", "j2", "txt") &&
            (vf.path.contains("/templates/") || vf.path.contains("_templates/") ||
                runCatching { VfsUtilCore.loadText(vf).contains("{%") }.getOrDefault(false)) &&
            !runCatching { isKwykExercise(VfsUtilCore.loadText(vf)) }.getOrDefault(false)) return "{#" to " #}"
        val lang = (vf.fileType as? LanguageFileType)?.language
        val c = lang?.let { LanguageCommenters.INSTANCE.forLanguage(it) }
        c?.lineCommentPrefix?.let { return it.trimEnd() to "" }
        if (c?.blockCommentPrefix != null) return c.blockCommentPrefix!!.trimEnd() to " " + (c.blockCommentSuffix ?: "").trim()
        return when (vf.extension?.lowercase()) {
            "html", "htm", "xml", "vue" -> "<!--" to " -->"
            "js", "ts", "java", "kt", "c", "cpp", "h", "go", "rs", "swift", "scss", "less" -> "//" to ""
            "css" -> "/*" to " */"
            "sql", "lua" -> "--" to ""
            else -> "#" to ""
        }
    }

    /**
     * A Kwyk exercise (it has a `<context>`) is filled with `%(…)s`, not by Django: `{# … #}` would show in the
     * exercise. Its LaTeX often has `{%(a)s}`, which looks like a template tag.
     */
    fun isKwykExercise(text: CharSequence): Boolean = Regex("""<context\b[^>]*>""").containsMatchIn(text)

    private val EMBEDDED = Regex("""<(/?)(context|script|style)\b[^>]*>""", RegexOption.IGNORE_CASE)

    /**
     * Comment syntax at the end of [before] (the text above the line) in an HTML file: Python in a Kwyk
     * `<context>`, JavaScript in `<script>`, CSS in `<style>`. There `<!-- … -->` would break the code.
     * Null = plain HTML. A template comment `{# … #}` stays fine in script and style, not in Python.
     */
    fun embeddedSyntax(before: String, html: Pair<String, String>): Pair<String, String>? {
        val tag = EMBEDDED.findAll(before).lastOrNull()?.takeIf { it.groupValues[1].isEmpty() } ?: return null
        return when (tag.groupValues[2].lowercase()) {
            "context" -> "#" to ""
            "script" -> if (html.first == "{#") null else "//" to ""
            else -> if (html.first == "{#") null else "/*" to " */"
        }
    }

    /**
     * Writes `# [DONE] 决定：…` (or [ACK]) above the thread's code, as one undoable command,
     * and moves the threads below it down by the number of inserted lines.
     */
    fun insertDecision(project: Project, t: ReviewThread, kind: String, decision: String): Boolean {
        val vf = vfile(project, t.file) ?: return false
        val doc = document(project, t.file) ?: return false
        if (t.startLine < 1 || t.startLine > doc.lineCount) return false
        var n = 0
        WriteCommandAction.runWriteCommandAction(project, "Coin-coin: [$kind]", null, {
            n = insertDecisionRaw(doc, vf, t.startLine, kind, decision)
        })
        shiftBelow(project, t.file, t.startLine, n)
        return true
    }

    /** Threads at or below [line] (1-based) in [rel] move down by [n] lines. */
    fun shiftBelow(project: Project, rel: String, line: Int, n: Int) {
        if (n == 0) return
        ReviewStore.get(project).updateAll { list ->
            list.filter { it.file == rel && it.startLine >= line }.forEach { it.startLine += n; it.endLine += n }
        }
    }

    /** Inserts the block above [startLine] (1-based). Call inside a write command. Returns the lines inserted. */
    fun insertDecisionRaw(doc: Document, vf: VirtualFile, startLine: Int, kind: String, decision: String): Int {
        val line0 = startLine - 1
        val syntax = commentSyntax(vf)
        val inHtml = syntax.first == "<!--" || syntax.first == "{#"
        val (prefix, suffix) = (if (inHtml) embeddedSyntax(doc.text.substring(0, doc.getLineStartOffset(line0)), syntax) else null) ?: syntax
        val indent = doc.getText(com.intellij.openapi.util.TextRange(doc.getLineStartOffset(line0), doc.getLineEndOffset(line0)))
            .takeWhile { it == ' ' || it == '\t' }
        val parts = decision.trim().lines().filter { it.isNotBlank() }.ifEmpty { listOf("") }
        val block = buildString {
            append(indent).append(prefix).append(" [").append(kind).append("] 决定：").append(parts.first().trim()).append(suffix).append('\n')
            parts.drop(1).forEach { append(indent).append(prefix).append("   ").append(it.trim()).append(suffix).append('\n') }
        }
        doc.insertString(doc.getLineStartOffset(line0), block)
        return parts.size
    }

    /**
     * Removes the `[DONE]`/`[ACK]` block right above the thread's code (when you reply to a 🟢 thread,
     * the summary is no longer final). One undoable command. Returns the lines removed.
     */
    fun hasDecisionAbove(project: Project, t: ReviewThread): Boolean {
        val doc = document(project, t.file) ?: return false
        val vf = vfile(project, t.file) ?: return false
        return findMarkers(doc, vf).any { it.lastLine == t.startLine - 2 }
    }

    fun removeDecisionAbove(project: Project, t: ReviewThread): Int {
        removeDecisionElsewhere(project, t)
        val doc = document(project, t.file) ?: return 0
        val vf = vfile(project, t.file) ?: return 0
        val block = findMarkers(doc, vf).find { it.lastLine == t.startLine - 2 } ?: return 0
        val n = block.lastLine - block.firstLine + 1
        WriteCommandAction.runWriteCommandAction(project, "Coin-coin: remove [${block.kind}]", null, {
            val start = doc.getLineStartOffset(block.firstLine)
            doc.deleteString(start, doc.getLineStartOffset(block.lastLine + 1))
        })
        shiftBelow(project, t.file, t.startLine, -n)
        return n
    }

    /**
     * The same [DONE] was also written above the other changed blocks (Message.also). Removes those too,
     * but only a block with exactly this decision, the nearest to where it was written (lines move).
     */
    private fun removeDecisionElsewhere(project: Project, t: ReviewThread) {
        val done = t.messages.lastOrNull { it.type == MsgType.DONE } ?: return
        val places = done.also.orEmpty()
        if (places.isEmpty()) return
        val decision = done.text.substringAfter("决定：", "").trim()
        if (decision.isEmpty()) return
        val norm = { s: String -> s.lines().joinToString(" ") { it.trim() }.trim() }
        for ((rel, items) in places.mapNotNull { p -> p.substringBeforeLast(':').let { r -> p.substringAfterLast(':').toIntOrNull()?.let { r to it } } }.groupBy { it.first }) {
            val doc = document(project, rel) ?: continue
            val vf = vfile(project, rel) ?: continue
            val candidates = findMarkers(doc, vf).filter { b -> b.kind == "DONE" && norm(b.text.substringAfter("决定：", "")) == norm(decision) }.toMutableList()
            val chosen = items.mapNotNull { (_, line) ->
                candidates.minByOrNull { kotlin.math.abs(it.firstLine + 1 - line) }?.also { candidates.remove(it) }
            }
            if (chosen.isEmpty()) continue
            WriteCommandAction.runWriteCommandAction(project, "Coin-coin: remove [DONE]", null, {
                for (b in chosen.sortedByDescending { it.firstLine })
                    doc.deleteString(doc.getLineStartOffset(b.firstLine), doc.getLineStartOffset(b.lastLine + 1))
            })
            for (b in chosen.sortedByDescending { it.firstLine }) shiftBelow(project, rel, b.firstLine + 1, -(b.lastLine - b.firstLine + 1))
        }
    }

    // ---------------------------------------------------------------- finding and cleaning

    fun findMarkers(doc: Document, vf: VirtualFile): List<MarkerBlock> =
        rawBlocks(lines(doc)).map { MarkerBlock(vf, it.first, it.last, it.kind, it.text) }

    /** "file:line" of the decisions left in [files] after a cleanup. */
    fun leftoverPlaces(project: Project, files: List<VirtualFile>): List<String> = files.flatMap { vf ->
        val doc = FileDocumentManager.getInstance().getDocument(vf) ?: return@flatMap emptyList<String>()
        leftovers(lines(doc)).map { "${relativePath(project, vf)}:${it + 1}" }
    }

    /** Project files (content, not libraries/excluded) whose text mentions [DONE] or [ACK]. Call off the EDT. */
    fun filesWithMarkers(project: Project): List<VirtualFile> {
        val out = mutableListOf<VirtualFile>()
        ReadAction.run<Throwable> {
            ProjectFileIndex.getInstance(project).iterateContent { vf ->
                if (!vf.isDirectory && !vf.fileType.isBinary && vf.length < 2_000_000) {
                    val text = runCatching {
                        // An open file may hold a [DONE] that is not saved to disk yet.
                        FileDocumentManager.getInstance().getCachedDocument(vf)?.text ?: VfsUtilCore.loadText(vf).toString()
                    }.getOrNull()
                    if (text != null && (text.contains("[DONE]") || text.contains("[ACK]"))) out += vf
                }
                true
            }
        }
        return out
    }

    /**
     * Deletes every `[DONE]`/`[ACK]` block (with its continuation lines) in [files],
     * in ONE command, so a single Ctrl+Z brings everything back. Returns the number of blocks.
     */
    fun cleanup(project: Project, files: List<VirtualFile>): Int {
        val fdm = FileDocumentManager.getInstance()
        val work = files.mapNotNull { vf -> fdm.getDocument(vf)?.let { d -> d to findMarkers(d, vf) } }.filter { it.second.isNotEmpty() }
        if (work.isEmpty()) return 0
        WriteCommandAction.runWriteCommandAction(project, "Coin-coin: clean up [DONE]/[ACK]", null, {
            for ((doc, blocks) in work) for (b in blocks.sortedByDescending { it.firstLine }) {
                val start = doc.getLineStartOffset(b.firstLine)
                val end = if (b.lastLine + 1 < doc.lineCount) doc.getLineStartOffset(b.lastLine + 1) else doc.textLength
                doc.deleteString(start, end)
            }
        })
        work.forEach { (_, blocks) -> resync(project, relativePath(project, blocks.first().file)) }
        return work.sumOf { it.second.size }
    }
}
