package fr.codafine.suisuinian

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.ColorUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import com.intellij.util.Alarm
import com.intellij.util.ui.JBUI
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.parser.MarkdownParser
import org.jsoup.Jsoup
import org.jsoup.nodes.DataNode
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.awt.BorderLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * Coin-coin Preview: the HTML file rendered in a browser panel on the right.
 * Select text in the page → buddy picture (🦆 by default) → a thread on the source lines of that block.
 * Commented passages are highlighted, with a dot in the status color; a click on the dot jumps to the code.
 */
object HtmlPreview {
    const val TOOL_WINDOW_ID = "Coin-coin Preview"

    fun isHtml(vf: VirtualFile?) = vf != null && vf.isInLocalFileSystem && vf.extension?.lowercase() in setOf("html", "htm")
    fun isMarkdown(vf: VirtualFile?) = vf != null && vf.isInLocalFileSystem && vf.extension?.lowercase() in setOf("md", "markdown")
    fun isPreviewable(vf: VirtualFile?) = isHtml(vf) || isMarkdown(vf)

    /**
     * Markdown → a full HTML page where every element carries data-cc-l / data-cc-e (lines in the .md file).
     * The JetBrains parser marks each tag with md-src-pos="start..end" (offsets in the source); we turn those into lines.
     */
    fun markdownPage(md: String, baseUri: String): org.jsoup.nodes.Document {
        val flavour = GFMFlavourDescriptor()
        val tree = MarkdownParser(flavour).buildMarkdownTreeFromString(md)
        val body = HtmlGenerator(md, tree, flavour, true).generateHtml()
        val doc = Jsoup.parse("<!doctype html><html><head><meta charset=\"utf-8\"></head>$body</html>", baseUri)
        doc.outputSettings().prettyPrint(false)
        doc.head().appendElement("style").appendChild(DataNode(MD_CSS))
        val lineStarts = mutableListOf(0).apply { md.forEachIndexed { i, c -> if (c == '\n') add(i + 1) } }
        fun lineOf(offset: Int): Int {               // 1-based
            val i = lineStarts.binarySearch(offset.coerceIn(0, md.length))
            return (if (i >= 0) i else -i - 2) + 1
        }
        for (el in doc.body().allElements) {
            val pos = el.attr("md-src-pos").takeIf { it.contains("..") } ?: continue
            el.removeAttr("md-src-pos")
            if (el === doc.body()) continue
            val (a, b) = pos.split("..").map { it.trim().toIntOrNull() ?: 0 }
            el.attr("data-cc-l", lineOf(a).toString())
            el.attr("data-cc-e", lineOf(maxOf(a, b - 1)).toString())
        }
        return doc
    }

    private val MD_CSS = """
        body { font: 15px/1.6 system-ui, -apple-system, "Segoe UI", sans-serif; color: #1f2328; background: #fff;
          max-width: 860px; margin: 0 auto; padding: 16px 28px 48px; }
        h1, h2 { border-bottom: 1px solid #d8dee4; padding-bottom: .3em; }
        code { background: #f3f4f6; padding: .1em .35em; border-radius: 4px; font-size: 90%; }
        pre { background: #f6f8fa; padding: 12px; border-radius: 6px; overflow: auto; }
        pre code { background: none; padding: 0; }
        blockquote { margin: 0; padding: 0 1em; color: #59636e; border-left: 4px solid #d1d9e0; }
        table { border-collapse: collapse; } th, td { border: 1px solid #d1d9e0; padding: 6px 12px; }
        img { max-width: 100%; }
    """.trimIndent()

    fun open(project: Project, vf: VirtualFile) {
        val tw = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
        tw.show { panel(tw)?.show(vf) }
    }

    fun panel(tw: ToolWindow): HtmlPreviewPanel? = tw.contentManager.contents.firstOrNull()?.component as? HtmlPreviewPanel

    /**
     * Adds data-cc-l / data-cc-e (first and last source line, 1-based) to every element in the body,
     * so a selection in the page can be traced back to lines in the file.
     * An element with no written end tag (`<li>` without `</li>`) ends where its last child ends.
     */
    fun annotate(html: String, baseUri: String): org.jsoup.nodes.Document {
        val doc = Jsoup.parse(html, baseUri, Parser.htmlParser().setTrackPosition(true))
        doc.outputSettings().prettyPrint(false)
        val ends = HashMap<Element, Int>()
        for (el in doc.body().allElements.reversed()) {      // children before their parents
            if (el === doc.body()) continue
            val r = el.sourceRange()
            if (!r.isTracked) continue
            val start = r.start().lineNumber()
            // A written end tag has a length; an implied one (`<li>` closed by the next `<li>`) has none.
            val endTag = el.endSourceRange()
            var end = if (endTag.isTracked && endTag.end().pos() > endTag.start().pos()) endTag.end().lineNumber() else start
            el.children().forEach { c -> ends[c]?.let { end = maxOf(end, it) } }
            ends[el] = end
            el.attr("data-cc-l", start.toString())
            el.attr("data-cc-e", end.toString())
        }
        return doc
    }

    /**
     * Points the page's own files (CSS, scripts, pictures) at the right file on disk, with its modification time
     * added (`guide.css?v=…`), so the preview never shows an old copy from the browser's cache.
     *
     * A built site writes `href="/styles.css"`: from the site root, not the disk root. Opened as a file,
     * `/styles.css` would mean `file:///styles.css` and the page would lose its styles. So a root path is looked
     * up in the folders above the page (nearest first, e.g. `dist/`). A relative path is read from the page's folder.
     * A path found nowhere, another host, and links (`<a>`) are left as they are.
     * Returns the files used, so the preview can reload when one of them changes.
     */
    fun fixRootPaths(doc: org.jsoup.nodes.Document, pageDir: java.io.File): List<java.io.File> {
        val roots = generateSequence(pageDir) { it.parentFile }.take(12).toList()
        val used = mutableListOf<java.io.File>()
        for ((sel, attr) in listOf("link[href]" to "href", "script[src]" to "src", "img[src]" to "src", "source[src]" to "src")) {
            for (el in doc.select(sel)) {
                val v = el.attr(attr)
                if (v.isEmpty() || v.startsWith("//") || v.startsWith("#") || Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(v)) continue
                val path = v.substringBefore('?').substringBefore('#')
                val f = if (path.startsWith("/")) roots.map { java.io.File(it, path) }.firstOrNull { it.isFile }
                        else java.io.File(pageDir, path).takeIf { it.isFile }
                if (f == null) continue
                val rest = v.substring(path.length)
                val version = "v=" + f.lastModified()
                val withV = when {
                    rest.startsWith("?") -> "?" + version + "&" + rest.drop(1)
                    else -> "?$version$rest"
                }
                el.attr(attr, f.toURI().toString() + withV)
                used += f.canonicalFile
            }
        }
        return used
    }
}

class HtmlPreviewToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val content = if (JBCefApp.isSupported()) {
            val panel = HtmlPreviewPanel(project)
            ContentFactory.getInstance().createContent(panel, "", false).also { Disposer.register(it, panel) }
        } else {
            ContentFactory.getInstance().createContent(
                JBLabel("This PyCharm has no built-in browser (JCEF), so the preview can't run.", SwingConstants.CENTER), "", false)
        }
        toolWindow.contentManager.addContent(content)
        // Opened from the tool window bar: show the HTML file you are on.
        FileEditorManager.getInstance(project).selectedFiles.firstOrNull { HtmlPreview.isPreviewable(it) }?.let { HtmlPreview.panel(toolWindow)?.show(it) }
    }
}

/** "Coin-coin Preview" in the editor bar, only on .html and .md files. */
class PreviewHtmlAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && HtmlPreview.isPreviewable(e.getData(CommonDataKeys.VIRTUAL_FILE))
    }
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val vf = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        HtmlPreview.open(project, vf)
    }
}

class HtmlPreviewPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    private val browser = JBCefBrowser.createBuilder().build()
    private val query = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    private val empty = JBLabel("Open an .html or .md file and press Coin-coin Preview.", SwingConstants.CENTER)
    private var file: VirtualFile? = null
    /** The page's own CSS, scripts and pictures on disk: one of them changes → reload. */
    private var assets: Set<String> = emptySet()
    private var scrollY = 0
    private val gson = Gson()

    // Top bar: what is waiting + Submit, so you don't have to go back to the Coin-coin window.
    private val status = JBLabel()
    // A plain Swing click has no write-intent lock (Submit saves documents) → go through the platform's invokeLater.
    private val submit = JButton().apply {
        addActionListener { ApplicationManager.getApplication().invokeLater { if (!project.isDisposed) SubmitAction.submit(project) } }
    }
    // Reloads happen by themselves (page or one of its CSS saved); this one is for anything else.
    private val reload = JButton("Reload", com.intellij.icons.AllIcons.Actions.Refresh).apply {
        toolTipText = "Draw the page again, with fresh CSS, scripts and pictures"
        addActionListener { if (file != null) render() }
    }
    private val pull = JButton("Pull", com.intellij.icons.AllIcons.Actions.CheckOut).apply {
        toolTipText = "Take the project's new commits from the remote (your comments and the remote ones are merged)"
        addActionListener { ApplicationManager.getApplication().invokeLater { if (!project.isDisposed) PullAction.pull(project) } }
    }
    private val push = JButton("Commit & Push", com.intellij.icons.AllIcons.Vcs.Push).apply {
        toolTipText = "Commit everything, merge the comments of your other computers, push"
        addActionListener { ApplicationManager.getApplication().invokeLater { if (!project.isDisposed) SyncAction.askAndSync(project) } }
    }
    private val bar = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(com.intellij.ui.JBColor.border()), JBUI.Borders.empty(4, 8))
        add(status, BorderLayout.CENTER)
        // Pull · Commit & Push · Submit: the git buttons too, so the preview is enough to work on a deck.
        add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(reload); add(pull); add(push); add(submit)
        }, BorderLayout.EAST)
    }
    private var lastCount = -1
    /** Folded / unfolded blocks inside the hover cards ("fold:" links). */
    private val expanded = mutableSetOf<String>()

    init {
        add(bar, BorderLayout.NORTH)
        updateBar()
        add(empty, BorderLayout.CENTER)
        Disposer.register(this, browser)
        Disposer.register(this, query)
        query.addHandler { payload -> onMessage(payload); null }

        val bus = project.messageBus.connect(this)
        // Saved (or changed on disk) → reload, with a small delay so typing doesn't reload all the time.
        bus.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (file != null && events.any { it.file == file || it.path in assets }) schedule(400)
            }
        })
        // Thread added, answered, resolved → redraw the dots.
        // Thread added, answered, resolved → redraw the marks in the open page (no reload, so it shows at once).
        bus.subscribe(ReviewStore.TOPIC, ReviewListener {
            ApplicationManager.getApplication().invokeLater { if (!project.isDisposed) { updateBar(); pushThreads() } }
        })
        // Switch to another HTML file while the preview is open → follow it.
        bus.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun selectionChanged(event: FileEditorManagerEvent) {
                val vf = event.newFile ?: return
                val tw = ToolWindowManager.getInstance(project).getToolWindow(HtmlPreview.TOOL_WINDOW_ID) ?: return
                if (tw.isVisible && HtmlPreview.isPreviewable(vf) && vf != file) show(vf)
            }
        })
    }

    /** Same rule as the Submit action: 🟡 threads not yet sent, or choices queued on cards. */
    private fun updateBar() {
        val all = ReviewStore.get(project).threads
        val waiting = all.count { it.status == Status.WAITING && !it.busy }
        val queued = all.count { it.queued != null }
        val busy = all.count { it.busy }
        val added = lastCount >= 0 && waiting > lastCount
        lastCount = waiting
        val onPage = file?.takeIf { it.isValid }?.let { pageThreads(it).size } ?: 0
        val pagePrefix = if (onPage > 0) "$onPage comment(s) on this page · " else ""
        status.text = pagePrefix + when {
            busy > 0 -> "${aiName()} is reading $busy comment(s)…"
            waiting + queued == 0 -> "Select text, then click the buddy to comment."
            else -> (if (added) "✓ Comment added. " else "") +
                "$waiting comment(s) waiting" + (if (queued > 0) ", $queued choice(s) queued" else "") + "."
        }
        submit.text = "Submit to ${aiName()}" + (if (waiting + queued > 0) " (${waiting + queued})" else "")
        submit.isEnabled = waiting + queued > 0
    }

    fun show(vf: VirtualFile) {
        if (vf != file) scrollY = 0
        file = vf
        updateBar()
        if (empty.parent != null) { remove(empty); add(browser.component, BorderLayout.CENTER); revalidate() }
        render()
    }

    private fun schedule(ms: Int) {
        alarm.cancelAllRequests()
        alarm.addRequest({ render() }, ms)
    }

    private fun render() {
        val vf = file ?: return
        if (!vf.isValid) return
        // The document, not the disk: same thing after a save, and threads follow the document's lines.
        val text = FileDocumentManager.getInstance().getDocument(vf)?.text ?: VfsUtilCore.loadText(vf)
        val doc = if (HtmlPreview.isMarkdown(vf)) HtmlPreview.markdownPage(text, vf.url)
                  else HtmlPreview.annotate(text, vf.url).also { d ->
                      assets = vf.parent?.let { HtmlPreview.fixRootPaths(d, java.io.File(it.path)).map { f -> f.path }.toSet() }.orEmpty()
                  }
        // DataNode, not text: jsoup would escape & and < inside <script> and break the code.
        doc.head().appendElement("style").appendChild(DataNode(CSS + statusCss()))
        doc.body().appendElement("script").appendChild(DataNode(
            "window.__cc = " + gson.toJson(pageData(vf)).replace("</", "<\\/") + ";\n" +
                "function __ccSend(o){ var payload = JSON.stringify(o); " + query.inject("payload") + " }\n" + JS))
        // Served at the file's own file:// URL, so relative CSS, images and scripts load as in a browser.
        browser.loadHTML(doc.outerHtml(), vf.url)
    }

    /**
     * Every thread on this page, whatever commit it belongs to: the page is what you look at, so its comments
     * must all be there (the commit filter of the Coin-coin window doesn't apply here). Resolved ones are left out.
     */
    private fun pageThreads(vf: VirtualFile): List<ReviewThread> {
        val rel = relativePath(project, vf)
        return ReviewStore.get(project).allThreads.filter { it.file == rel && it.startLine > 0 && it.status != Status.RESOLVED }
    }

    private fun threadsData(vf: VirtualFile) =
        pageThreads(vf).map { t ->
            mapOf("id" to t.id, "l" to t.startLine, "e" to t.endLine, "s" to highlightKey(t.status),
                "c" to "#" + ColorUtil.toHex(StatusStyle.color(t.status)), "q" to (t.quote ?: ""),
                "h" to "#" + ColorUtil.toHex(highlightColor(t.status)),
                // The same card as in the Coin-coin window (messages + reply / Approve / Acknowledge / star / delete).
                "html" to ThreadHtml.render(project, t, expanded, compact = true))
        }

    private fun pageData(vf: VirtualFile): Map<String, Any> =
        mapOf("threads" to threadsData(vf), "scroll" to scrollY, "buddy" to Buddy.dataUrl(), "buddySize" to Buddy.size(), "ai" to aiName(),
            "cardBg" to StatusStyle.hex(com.intellij.util.ui.UIUtil.getPanelBackground()),
            "cardFg" to StatusStyle.hex(com.intellij.util.ui.UIUtil.getLabelForeground()))

    /** Sends the current threads to the page already loaded; it redraws highlights and dots in place. */
    private fun pushThreads() {
        val vf = file ?: return
        if (!vf.isValid || empty.parent != null) return
        val cef = browser.cefBrowser
        cef.executeJavaScript("window.__ccSet && window.__ccSet(" + gson.toJson(threadsData(vf)) + ");", cef.url, 0)
    }

    /**
     * The highlight on the commented text says only one thing: yellow = waiting for the AI, purple = answered
     * (explained, change proposed or made). The dot next to it keeps the exact status color.
     */
    private fun highlightKey(s: Status) = when (s) {
        Status.WAITING -> "WAITING"
        Status.REFERENCE -> "REFERENCE"
        else -> "ANSWERED"
    }

    private fun highlightColor(s: Status) = when (highlightKey(s)) {
        "WAITING" -> StatusStyle.color(Status.WAITING)   // yellow: gray is only for resolved
        "REFERENCE" -> StatusStyle.color(Status.REFERENCE)
        else -> java.awt.Color(0x93, 0x33, 0xEA)
    }

    private fun statusCss() = listOf(Status.WAITING, Status.REFERENCE, Status.EXPLAINED).joinToString("\n") { s ->
        val hex = ColorUtil.toHex(highlightColor(s))
        "::highlight(cc-${highlightKey(s)}) { background-color: #${hex}40; text-decoration: underline 2px #${hex}; }"
    }

    /** Messages from the page: {type: comment | jump | scroll}. Runs on a CEF thread. */
    private fun onMessage(payload: String) {
        val o = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: return
        when (o.get("type")?.asString) {
            "scroll" -> scrollY = o.get("y")?.asInt ?: 0
            // The card was shown, moved or hidden: repaint the whole panel. In PyCharm the page is drawn off-screen
            // and copied by pieces; a piece repainted under the card (the highlights) could come back without it.
            "repaint" -> ApplicationManager.getApplication().invokeLater { browser.component.repaint() }
            "comment" -> ApplicationManager.getApplication().invokeLater {
                val vf = file ?: return@invokeLater
                val doc = FileDocumentManager.getInstance().getDocument(vf) ?: return@invokeLater
                if (doc.lineCount == 0) return@invokeLater
                val start = (o.get("start").asInt - 1).coerceIn(0, doc.lineCount - 1)
                val end = (o.get("end").asInt - 1).coerceIn(start, doc.lineCount - 1)
                val quote = o.get("text")?.asString?.trim()?.takeIf { it.isNotEmpty() }
                addThread(project, vf, doc, start, end, reference = false, quote = quote, openSideBySide = false)
            }
            // A link in a hover card: "reply:<id>", "fixit:<id>", "fold:<key>", "goto:<path>:<line>"…
            "link" -> ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                val href = o.get("href")?.asString ?: return@invokeLater
                if (href.startsWith("http://") || href.startsWith("https://")) { com.intellij.ide.BrowserUtil.browse(href); return@invokeLater }
                val (cmd, id) = href.split(':', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                if (cmd == "fold") { if (!expanded.remove(id)) expanded.add(id); pushThreads() }
                else handleCommonLink(project, cmd, id)
            }
            "jump" -> ApplicationManager.getApplication().invokeLater {
                val vf = file ?: return@invokeLater
                val t = ReviewStore.get(project).find(o.get("id").asString) ?: return@invokeLater
                OpenFileDescriptor(project, vf, (t.startLine - 1).coerceAtLeast(0), 0).navigate(true)
                DockFocus.show(project, t.id)
            }
        }
    }

    override fun dispose() {}

    companion object {
        internal val CSS = """
            #cc-btn { position: absolute; display: none; z-index: 2147483647; padding: 3px 9px; border-radius: 12px;
              background: #222; color: #fff; font: 13px system-ui, sans-serif; cursor: pointer; box-shadow: 0 2px 6px rgba(0,0,0,.3); }
            #cc-btn.cc-img { background: none; padding: 0; box-shadow: none; border-radius: 0; }
            #cc-btn.cc-img img { display: block; filter: drop-shadow(0 2px 4px rgba(0,0,0,.35)); }
            .cc-dot { position: absolute; width: 14px; height: 14px; border-radius: 50%; z-index: 2147483646; cursor: pointer;
              border: 2px solid #fff; box-shadow: 0 0 0 1px rgba(0,0,0,.45); }
            .cc-block { box-shadow: inset 3px 0 0 var(--cc); background-color: color-mix(in srgb, var(--cc) 22%, transparent); }
        """.trimIndent()

        /** Selection → 🦆 button (or C, or Ctrl+Alt+Shift+C), highlights and dots, scroll kept across reloads. */
        internal val JS = """
(function () {
  var CC = window.__cc || { threads: [] };
  function block(n) { while (n && n.nodeType !== 1) n = n.parentNode; return n ? n.closest('[data-cc-l]') : null; }
  function lines(el) { return [+el.getAttribute('data-cc-l'), +el.getAttribute('data-cc-e')]; }

  // ---- select text → comment
  var btn = document.createElement('div');
  btn.id = 'cc-btn'; btn.textContent = '🦆 Coin-coin';
  if (CC.buddy) {   // the picture from Settings → Tools → Coin-coin (the duck if none)
    var img = document.createElement('img');
    img.src = CC.buddy; img.style.height = (CC.buddySize || 48) + 'px'; img.draggable = false;
    btn.textContent = ''; btn.appendChild(img); btn.className = 'cc-img';
    btn.title = 'Comment on this (' + (CC.ai || 'Claude') + ' answers)';
  }
  document.body.appendChild(btn);
  function selection() {
    var s = window.getSelection();
    if (!s || s.isCollapsed || !s.rangeCount) return null;
    var text = s.toString().trim();
    if (!text) return null;
    var a = block(s.anchorNode), f = block(s.focusNode);
    if (!a || !f) return null;
    var la = lines(a), lf = lines(f);
    // A selection across several tags: from the first block's first line to the last block's last line.
    return { type: 'comment', start: Math.min(la[0], lf[0]), end: Math.max(la[1], lf[1]), text: text.slice(0, 2000) };
  }
  document.addEventListener('mouseup', function (e) {
    if (btn.contains(e.target) || e.target === card) return;
    setTimeout(function () {
      var info = selection();
      if (!info) { btn.style.display = 'none'; return; }
      var r = window.getSelection().getRangeAt(0).getBoundingClientRect();
      btn.style.top = (r.bottom + window.scrollY + 6) + 'px';
      btn.style.left = (r.left + window.scrollX) + 'px';
      btn.style.display = 'block';
    }, 0);
  });
  btn.addEventListener('mousedown', function (e) {
    e.preventDefault(); e.stopPropagation();
    var info = selection();
    btn.style.display = 'none';
    if (info) __ccSend(info);
  });
  document.addEventListener('keydown', function (e) {
    // C alone (Lin's habit) or Ctrl+Alt+Shift+C, with text selected. Not while typing in a field of the page.
    var plainC = e.code === 'KeyC' && !e.ctrlKey && !e.altKey && !e.metaKey && !e.shiftKey;
    var combo = e.code === 'KeyC' && e.ctrlKey && e.altKey && e.shiftKey;
    if (!plainC && !combo) return;
    var t = e.target;
    if (plainC && t && (t.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/.test(t.tagName))) return;
    var info = selection();
    if (info) { e.preventDefault(); btn.style.display = 'none'; __ccSend(info); }
  });

  // ---- scroll position, so a reload after save doesn't jump to the top
  var st = 0;
  window.addEventListener('scroll', function () {
    clearTimeout(st);
    st = setTimeout(function () { __ccSend({ type: 'scroll', y: Math.round(window.scrollY) }); }, 150);
  });

  // ---- find the quote inside an element (whitespace may differ between the page and the selection)
  function findText(root, quote) {
    var words = quote.trim().split(/\s+/).map(function (w) { return w.replace(/[.*+?^${'$'}{}()|[\]\\]/g, '\\${'$'}&'); });
    if (!words.length || !words[0]) return null;
    var nodes = [], all = '', w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT), n;
    while ((n = w.nextNode())) { nodes.push([n, all.length]); all += n.data; }
    var m = new RegExp(words.join('\\s+')).exec(all);
    if (!m) return null;
    function at(pos) {
      for (var i = nodes.length - 1; i >= 0; i--) if (nodes[i][1] <= pos) return [nodes[i][0], pos - nodes[i][1]];
      return null;
    }
    var s = at(m.index), e = at(m.index + m[0].length);
    if (!s || !e) return null;
    var range = document.createRange();
    range.setStart(s[0], s[1]);
    range.setEnd(e[0], Math.min(e[1], e[0].data.length));
    return range;
  }

  // ---- hover card: the conversation + its buttons, same as in the Coin-coin window.
  // In a shadow root, so the page's own CSS (tables, links…) doesn't change it.
  var card = document.createElement('cc-card');
  // Its own layer (will-change), so repainting the highlights under it can't paint over it.
  card.style.cssText = 'position:absolute;display:none;z-index:2147483647;will-change:transform;';
  var shadow = card.attachShadow({ mode: 'open' });
  shadow.innerHTML = '<style>' +
    '.box{box-sizing:border-box;width:460px;max-width:calc(100vw - 16px);max-height:60vh;overflow:auto;padding:6px;' +
    'border-radius:8px;border:1px solid rgba(0,0,0,.2);box-shadow:0 6px 24px rgba(0,0,0,.28);' +
    'font:13px/1.45 system-ui,-apple-system,"Segoe UI",sans-serif;background:' + (CC.cardBg || '#f7f8fa') + ';color:' + (CC.cardFg || '#1f2328') + '}' +
    'a{text-decoration:none;cursor:pointer}a:hover{text-decoration:underline}' +
    'pre{white-space:pre-wrap;overflow-wrap:anywhere}img{max-width:100%}p{margin:.3em 0}' +
    // The buttons (✔ Approve, reply…) stay in sight at the bottom of a long conversation.
    '.cc-actions{position:sticky;bottom:-6px;padding:6px 0 4px;background:' + (CC.cardBg || '#f7f8fa') + ';border-top:1px solid rgba(128,128,128,.25)}' +
    '.x{position:sticky;top:-6px;float:right;margin:-6px -6px 0 0;width:22px;height:22px;line-height:22px;text-align:center;' +
    'border-radius:0 8px 0 6px;cursor:pointer;font-size:15px;opacity:.6;background:' + (CC.cardBg || '#f7f8fa') + ';z-index:1}.x:hover{opacity:1}' +
    '</style><div class="box"></div>';
  var box = shadow.querySelector('.box');
  var closeX = '<div class="x" title="Close this card">✕</div>';
  document.body.appendChild(card);
  var cardId = null, hideTimer = 0, hits = [];
  var closedId = null;   // closed with ✕: stays closed until the mouse leaves that text

  // Repaint everything: a see-through layer over the whole page changes, so the page is drawn again in one piece,
  // and the plugin repaints the panel. Against pieces of an old frame (without the card) left on screen in PyCharm.
  var veil = document.createElement('div');
  veil.style.cssText = 'position:fixed;left:0;top:0;right:0;bottom:0;pointer-events:none;z-index:2147483645;background:rgba(0,0,0,0)';
  document.body.appendChild(veil);
  var flip = false, repaintTimer = 0;
  function repaintAll() {
    clearTimeout(repaintTimer);
    function once() { flip = !flip; veil.style.background = flip ? 'rgba(0,0,0,0.004)' : 'rgba(0,0,0,0)'; __ccSend({ type: 'repaint' }); }
    requestAnimationFrame(function () { requestAnimationFrame(once); });
    repaintTimer = setTimeout(once, 250);
  }
  function threadById(id) { for (var i = 0; i < CC.threads.length; i++) if (CC.threads[i].id === id) return CC.threads[i]; return null; }
  function showCard(t, rect) {
    clearTimeout(hideTimer);
    if (cardId === t.id && card.style.display === 'block') return;
    cardId = t.id;
    box.innerHTML = closeX + (t.html || '');
    box.scrollTop = 0;
    card.style.display = 'block';
    // Keep the whole card inside the panel, with a margin: the slide pages can't scroll (overflow: hidden),
    // so a card running past the bottom would be cut off. Below or above, whichever has more room;
    // if it's still too tall, it scrolls inside.
    var M = 16, below = window.innerHeight - rect.bottom - 6 - M, above = rect.top - 6 - M;
    box.style.maxHeight = Math.max(120, Math.min(window.innerHeight * 0.6, Math.max(below, above))) + 'px';
    var w = card.offsetWidth, h = card.offsetHeight;
    var left = Math.max(M, Math.min(rect.left, window.innerWidth - w - M));
    var top = (h <= below || below >= above) ? rect.bottom + 6 : rect.top - h - 6;
    top = Math.max(M, Math.min(top, window.innerHeight - h - M));
    card.style.left = (left + window.scrollX) + 'px';
    card.style.top = (top + window.scrollY) + 'px';
    repaintAll();
  }
  function hideCard() { if (card.style.display !== 'none') repaintAll(); card.style.display = 'none'; cardId = null; }
  function hideSoon() { clearTimeout(hideTimer); hideTimer = setTimeout(hideCard, 350); }
  card.addEventListener('mouseenter', function () { clearTimeout(hideTimer); });
  card.addEventListener('mouseleave', hideSoon);
  // Links in the card → the plugin (reply, ✔ Approve, Acknowledge, ⭐ star, delete…)
  shadow.addEventListener('click', function (e) {
    if (e.target.closest && e.target.closest('.x')) { e.preventDefault(); e.stopPropagation(); closedId = cardId; hideCard(); return; }
    var a = e.target.closest && e.target.closest('a[href]');
    if (!a) return;
    e.preventDefault(); e.stopPropagation();
    var href = a.getAttribute('href');
    if (href.charAt(0) === '#') return;
    if (!/^fold:/.test(href)) hideCard();   // the action may open a dialog; fold keeps the card open
    __ccSend({ type: 'link', href: href });
  }, true);
  // Hover the highlighted text (or a highlighted block) → its card.
  var rafPending = false, lastMove = null;
  document.addEventListener('mousemove', function (e) {
    lastMove = e;
    if (rafPending) return;
    rafPending = true;
    requestAnimationFrame(function () {
      rafPending = false;
      var ev = lastMove;
      if (ev.target === card || (ev.target.classList && ev.target.classList.contains('cc-dot'))) return;
      for (var i = 0; i < hits.length; i++) {
        var rs = hits[i].range ? hits[i].range.getClientRects() : [hits[i].el.getBoundingClientRect()];
        for (var j = 0; j < rs.length; j++) {
          var r = rs[j];
          if (ev.clientX >= r.left && ev.clientX <= r.right && ev.clientY >= r.top && ev.clientY <= r.bottom) {
            if (hits[i].t.id !== closedId) showCard(hits[i].t, r);
            return;
          }
        }
      }
      closedId = null;
      if (cardId) hideSoon();
    });
  });

  // ---- highlights and dots
  function draw() {
    hits = [];
    document.querySelectorAll('.cc-dot').forEach(function (d) { d.remove(); });
    document.querySelectorAll('.cc-block').forEach(function (d) { d.classList.remove('cc-block'); d.style.removeProperty('--cc'); });
    var marks = {}, perTop = {};
    var all = Array.prototype.slice.call(document.querySelectorAll('[data-cc-l]'));
    CC.threads.forEach(function (t) {
      // Blocks fully inside the thread's lines, outermost only.
      var inside = all.filter(function (el) { var x = lines(el); return x[0] >= t.l && x[1] <= t.e; });
      var targets = inside.filter(function (el) {
        var p = el.parentElement && el.parentElement.closest('[data-cc-l]');
        return !p || inside.indexOf(p) < 0;
      });
      if (!targets.length) {
        // Lines inside one big block: take the smallest block that contains them.
        var around = all.filter(function (el) { var x = lines(el); return x[0] <= t.l && x[1] >= t.e; });
        around.sort(function (a, b) { var x = lines(a), y = lines(b); return (x[1] - x[0]) - (y[1] - y[0]); });
        if (around.length) targets = [around[0]];
      }
      if (!targets.length) return;
      var range = null;
      if (t.q && window.CSS && CSS.highlights) {
        for (var i = 0; i < targets.length && !range; i++) range = findText(targets[i], t.q);
        if (!range && targets.length > 1) range = findText(targets[0].parentElement || document.body, t.q);
      }
      if (range) { (marks[t.s] = marks[t.s] || []).push(range); hits.push({ range: range, t: t }); }
      else targets.forEach(function (el) { el.classList.add('cc-block'); el.style.setProperty('--cc', t.h || t.c); hits.push({ el: el, t: t }); });

      var r = (range || targets[0]).getBoundingClientRect();
      var top = Math.round(r.top + window.scrollY);
      var k = perTop[top] = (perTop[top] || 0) + 1;
      var dot = document.createElement('div');
      dot.className = 'cc-dot';
      dot.style.background = t.c;
      dot.style.top = (top + 2) + 'px';
      dot.style.left = (2 + (k - 1) * 14) + 'px';
      dot.addEventListener('click', function () { __ccSend({ type: 'jump', id: t.id }); });
      dot.addEventListener('mouseenter', function () { showCard(t, dot.getBoundingClientRect()); });
      dot.addEventListener('mouseleave', hideSoon);
      document.body.appendChild(dot);
    });
    if (window.CSS && CSS.highlights) {
      CSS.highlights.clear();
      Object.keys(marks).forEach(function (s) { CSS.highlights.set('cc-' + s, new Highlight(...marks[s])); });
    }
    if (card.style.display === 'block') repaintAll();
  }
  draw();
  window.__ccSet = function (threads) {
    CC.threads = threads || [];
    draw();
    // Card open on a thread that changed (folded a block, Claude answered…) → refresh it in place.
    if (cardId) {
      var t = threadById(cardId);
      if (!t) hideCard(); else { var top = box.scrollTop; box.innerHTML = closeX + (t.html || ''); box.scrollTop = top; repaintAll(); }
    }
  };   // called by the plugin when threads change
  if (CC.scroll) window.scrollTo(0, CC.scroll);
  window.addEventListener('load', function () { draw(); if (CC.scroll) window.scrollTo(0, CC.scroll); });
  window.addEventListener('resize', draw);
  // Slides animate in (cards slide up): place the dots again once the movement is over.
  var animTimer = 0;
  document.addEventListener('animationend', function () { clearTimeout(animTimer); animTimer = setTimeout(draw, 50); });
})();
""".trimIndent()
    }
}
