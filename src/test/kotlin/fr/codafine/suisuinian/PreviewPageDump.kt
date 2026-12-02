package fr.codafine.suisuinian

import org.jsoup.nodes.DataNode
import org.junit.Test
import java.io.File

/** Not a real test: writes the preview page of one slide (as the plugin builds it) when -DdumpPreview is set. */
class PreviewPageDump {
    @Test fun dump() {
        val out = System.getProperty("dumpPreview") ?: return
        val root = File(System.getProperty("dumpRoot"))
        val rel = System.getProperty("dumpFile")
        val vf = File(root, rel)
        val store = ReviewStore.parse(File(root, ReviewStore.REL_PATH).readText())!!
        val colors = mapOf("WAITING" to "#A0A0A0", "EXPLAINED" to "#9333EA", "PROPOSED" to "#F59E0B", "CHANGED" to "#16A34A", "RESOLVED" to "#9CA3AF", "REFERENCE" to "#A3907A")
        val threads = store.threads.filter { it.file == rel && it.startLine > 0 }.map { t ->
            mapOf("id" to t.id, "l" to t.startLine, "e" to t.endLine, "s" to (if (t.status == Status.WAITING) "WAITING" else "ANSWERED"), "c" to colors[t.status.name], "h" to (if (t.status == Status.WAITING) "#8A8A8A" else "#9333EA"), "q" to (t.quote ?: ""),
                "html" to t.messages.joinToString("") { "<p><b>" + it.author + "</b>: " + it.text + "</p>" } + "<div class='cc-actions' style='margin-top:10px'><a href='agree:" + t.id + "'><b>✔ Approve</b></a> · <a href='reply:" + t.id + "'>reply</a> · <a href='close:" + t.id + "'>✕ Close</a></div>")
        }
        val doc = HtmlPreview.annotate(vf.readText(), vf.toURI().toString())
        val css = "::highlight(cc-WAITING) { background-color: #8A8A8A40; text-decoration: underline 2px #8A8A8A; }\n::highlight(cc-ANSWERED) { background-color: #9333EA40; text-decoration: underline 2px #9333EA; }"
        doc.head().appendElement("style").appendChild(DataNode(HtmlPreviewPanel.CSS + css))
        val data = mapOf("threads" to threads, "scroll" to 0, "ai" to "Claude")
        doc.body().appendElement("script").appendChild(DataNode("window.__cc = " + com.google.gson.Gson().toJson(data).replace("</", "<\\/") + ";\nfunction __ccSend(o){ console.log('send', JSON.stringify(o)); }\n" + HtmlPreviewPanel.JS))
        File(out).writeText(doc.outerHtml())
    }
}
