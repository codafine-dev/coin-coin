package fr.codafine.suisuinian

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

/** The result of reading the pasted text, before anything is added. */
data class ParsedImport(val format: String, val threads: List<ReviewThread>, val skipped: Int) {
    val comments get() = threads.sumOf { it.messages.size }
    val files get() = threads.map { it.file }.distinct().size
}

/**
 * Two formats, detected on their own:
 *  a) Gerrit JSON from  https://<gerrit>/changes/<n>/revisions/current/comments  (starts with )]}')
 *  b) AI review lines:  path:start-end | ? or ! | text
 */
object Importer {
    private val AI_LINE = Regex("""^\s*([^\s:|]+):(\d+)(?:-(\d+))?\s*\|\s*([?!])\s*\|\s*(.+)$""")

    fun parse(project: Project, raw: String, name: String?): ParsedImport? {
        val text = raw.trim().removePrefix(")]}'").trim()
        if (text.isEmpty()) return null
        return when {
            text.startsWith("{") -> runCatching { gerrit(project, text, name) }.getOrNull()
            FILE_HEADER.containsMatchIn(text) -> gerritText(project, text, name)
            else -> aiLines(project, text, name)
        }
    }

    // Gerrit's copied text:  "* File: path (Line 42)" / "(Line FILE)" / "(Lines 40-42)", then "Author Name:" and the message.
    private val FILE_HEADER = Regex("""(?m)^\*\s*File:\s*(.+?)\s*\((?:Lines?\s+(FILE|\d+)(?:\s*[-–]\s*(\d+))?)\)\s*$""")
    private val AUTHOR_LINE = Regex("""^(\S[^:]{0,60}):\s*$""")

    /**
     * Each "* File:" block is one thread. Inside it, a line "Name:" (right after the header or after an
     * empty line, max 6 words) starts a new message, so replies on the same line stay in the same thread.
     */
    private fun gerritText(project: Project, text: String, name: String?): ParsedImport? {
        val override = name?.takeIf { it.isNotBlank() }
        val threads = mutableListOf<ReviewThread>()
        val headers = FILE_HEADER.findAll(text).toList()
        headers.forEachIndexed { i, h ->
            val path = h.groupValues[1].trim()
            val start = h.groupValues[2].toIntOrNull() ?: 0          // FILE → 0 = whole file
            val end = h.groupValues[3].toIntOrNull() ?: start
            val body = text.substring(h.range.last + 1, if (i + 1 < headers.size) headers[i + 1].range.first else text.length)
            val msgs = mutableListOf<Pair<String, StringBuilder>>()
            var prevBlank = true
            for (line in body.lines()) {
                val a = AUTHOR_LINE.find(line)
                if (a != null && prevBlank && a.groupValues[1].trim().split(Regex("\\s+")).size <= 6) {
                    msgs += a.groupValues[1].trim() to StringBuilder()
                } else if (msgs.isNotEmpty()) msgs.last().second.appendLine(line)
                // Only an empty line opens the door for a new "Name:". The line after a name is always message text.
                prevBlank = line.isBlank() && msgs.isNotEmpty() || msgs.isEmpty()
            }
            if (msgs.isEmpty()) return@forEachIndexed
            val local = if (start > 0) localCode(project, path, start, end) else null
            threads += ReviewThread(file = path, startLine = start, endLine = end, code = local ?: "",
                stale = start > 0 && local == null).apply {
                for ((author, sb) in msgs) messages += Message(override ?: author, sb.toString().trim(),
                    kind = if (override != null) AuthorKind.AI else AuthorKind.GERRIT, type = MsgType.COMMENT)
            }
        }
        return if (threads.isEmpty()) null else ParsedImport("Gerrit text", threads, 0)
    }

    private fun localCode(project: Project, rel: String, start: Int, end: Int): String? {
        val doc = runCatching { CodeEdits.document(project, rel) }.getOrNull() ?: return null
        if (start < 1 || start > doc.lineCount) return null
        val e = end.coerceIn(start, doc.lineCount)
        return doc.getText(com.intellij.openapi.util.TextRange(doc.getLineStartOffset(start - 1), doc.getLineEndOffset(e - 1)))
    }

    private fun aiLines(project: Project, text: String, name: String?): ParsedImport? {
        val author = name?.takeIf { it.isNotBlank() } ?: "Claude"
        var skipped = 0
        val threads = text.lines().filter { it.isNotBlank() }.mapNotNull { line ->
            val m = AI_LINE.find(line) ?: run { skipped++; return@mapNotNull null }
            val (path, s, e, mark, body) = m.destructured
            val start = s.toInt(); val end = e.toIntOrNull() ?: start
            val code = localCode(project, path, start, end)
            ReviewThread(file = path, startLine = start, endLine = end, code = code ?: "", stale = code == null).apply {
                messages += Message(author, body.trim(), kind = AuthorKind.AI, type = if (mark == "!") MsgType.REQUEST else MsgType.QUESTION)
            }
        }
        return if (threads.isEmpty()) null else ParsedImport("AI review lines", threads, skipped)
    }

    private fun JsonObject.str(k: String) = get(k)?.takeIf { !it.isJsonNull }?.asString
    private fun JsonObject.int(k: String) = get(k)?.takeIf { !it.isJsonNull }?.asInt

    private fun gerrit(project: Project, text: String, name: String?): ParsedImport {
        val root = JsonParser.parseString(text).asJsonObject
        data class C(val path: String, val o: JsonObject)
        val all = root.entrySet().flatMap { (path, arr) -> arr.asJsonArray.map { C(path, it.asJsonObject) } }
            .sortedBy { it.o.str("updated") ?: "" }
        val byGerritId = mutableMapOf<String, ReviewThread>()   // any comment id → its thread
        val threads = mutableListOf<ReviewThread>()
        for (c in all) {
            val o = c.o
            val authorName = name?.takeIf { it.isNotBlank() } ?: o.getAsJsonObject("author")?.str("name") ?: "Gerrit"
            val msg = Message(authorName, o.str("message") ?: "", time = (o.str("updated") ?: now()).take(16),
                kind = if (name.isNullOrBlank()) AuthorKind.GERRIT else AuthorKind.AI, type = MsgType.COMMENT)
            val parent = o.str("in_reply_to")?.let { byGerritId[it] }
            val thread = parent ?: run {
                val range = o.getAsJsonObject("range")
                val start = range?.int("start_line") ?: o.int("line") ?: 0
                val end = range?.int("end_line") ?: start
                // Text of those lines in the patchset, when Gerrit sent it (?enable-context=true).
                val context = o.getAsJsonArray("context_lines")?.map { it.asJsonObject }
                    ?.filter { (it.int("line_number") ?: 0) in start..end }?.joinToString("\n") { it.str("context_line") ?: "" }
                val local = if (start > 0) localCode(project, c.path, start, end) else null
                val code = context?.takeIf { it.isNotBlank() } ?: local ?: ""
                ReviewThread(file = c.path, startLine = start, endLine = end, code = code,
                    stale = start > 0 && local == null, gerritId = o.str("id")).also { threads += it }
            }
            thread.messages += msg
            // The last comment decides: unresolved=false → ⚫ resolved.
            thread.status = if (o.get("unresolved")?.asBoolean == false) Status.RESOLVED else Status.WAITING
            o.str("id")?.let { byGerritId[it] = thread }
        }
        return ParsedImport("Gerrit JSON", threads, 0)
    }
}

class ImportDialog(private val project: Project) : DialogWrapper(project) {
    private val area = JBTextArea(18, 90).apply { lineWrap = false; font = JBUI.Fonts.create("Monospaced", 12) }
    private val name = JBTextField().apply { emptyText.text = "empty = use the Gerrit authors (AI lines: Claude)" }
    private val preview = JBLabel(" ")
    private var parsed: ParsedImport? = null

    init {
        title = "Import Comments"
        setOKButtonText("Import")
        area.document.addDocumentListener(object : DocumentAdapter() { override fun textChanged(e: DocumentEvent) = refresh() })
        name.document.addDocumentListener(object : DocumentAdapter() { override fun textChanged(e: DocumentEvent) = refresh() })
        init()
        refresh()
    }

    private fun refresh() {
        parsed = Importer.parse(project, area.text, name.text)
        val p = parsed
        preview.text = when {
            area.text.isBlank() -> "Paste Gerrit JSON or AI review lines."
            p == null -> "<html><font color='#e5484d'>Not recognized.</font> Expected Gerrit JSON, Gerrit text " +
                "(<code>* File: path (Line 42)</code>) or <code>path:12-20 | ? | text</code></html>"
            else -> "<html>${p.format}: found <b>${p.comments} comment(s)</b> in ${p.threads.size} thread(s), " +
                "<b>${p.files} file(s)</b>" +
                (if (p.threads.any { it.stale }) ", ${p.threads.count { it.stale }} 💤 not matched locally" else "") +
                (if (p.skipped > 0) ", ${p.skipped} line(s) skipped" else "") + "." +
                (ChangeContext.get(project).head?.let { "<br>They go with the change of the commit that wrote each line " +
                    "(HEAD: <i>${ReplyRenderer.esc(it.subject.take(60))}</i>)." } ?: "") + "</html>"
        }
        isOKActionEnabled = p != null
    }

    override fun createCenterPanel(): JComponent {
        val help = JBLabel("<html>Gerrit: open <code>https://&lt;gerrit&gt;/changes/&lt;n&gt;/revisions/current/comments?enable-context=true</code> " +
            "in your logged-in browser, select all, copy — or paste Gerrit's copied text (<code>* File: … (Line 42)</code>).<br>AI review: one comment per line, " +
            "<code>path:start-end | ? or ! | text</code> (? = question, ! = asks for a change).</html>")
        return FormBuilder.createFormBuilder()
            .addComponent(help)
            .addComponent(JBScrollPane(area).apply { preferredSize = Dimension(JBUI.scale(820), JBUI.scale(360)) })
            .addLabeledComponent("Reviewer name (optional):", name)
            .addComponent(preview)
            .panel
    }

    override fun doOKAction() {
        val p = parsed ?: return
        p.threads.forEach { it.changeId = ChangeContext.get(project).head?.changeId }
        ReviewStore.get(project).addAll(p.threads)
        ChangeContext.get(project).assign(p.threads)
        p.threads.map { it.file }.distinct().forEach { CodeEdits.resync(project, it) }
        notify(project, "Imported ${p.comments} comment(s) in ${p.files} file(s). 🟡 ones wait for the AI: press Submit.")
        super.doOKAction()
    }
}
