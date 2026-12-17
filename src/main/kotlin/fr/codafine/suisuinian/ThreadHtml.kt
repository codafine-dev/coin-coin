package fr.codafine.suisuinian

import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.util.ui.UIUtil

/**
 * One thread as HTML — the same card in the dock, the hover popup and the side panel.
 * STATUS color = the stripe on the left and the status label. AUTHOR color = the dot and name of each message.
 */
object ThreadHtml {
    /** A 🟢 thread you already approved: your last message is the approval. */
    fun approvedChange(t: ReviewThread): Boolean {
        if (t.status != Status.CHANGED) return false
        val i = t.messages.indexOfLast { it.authorKind == AuthorKind.ME }
        // Your last word is the approval, and after it only the Before / After the plugin added.
        return i >= 0 && t.messages[i].type == MsgType.APPROVE && t.messages.drop(i + 1).all { it.type == MsgType.CHANGE }
    }

    /** A change note without its words: "Applied 2 edits: …" / "The change you approved:" go, the Before / After stays. */
    fun stripChangeWords(html: String): String =
        html.replace(Regex("""^\s*<p>(Applied \d+ edits?:.*?|The change you approved:)</p>""", RegexOption.DOT_MATCHES_ALL), "").trim()

    /** Extra space between lines of text (Swing ignores CSS line-height). */
    const val LINE_SPACING = 0.6f

    // One resolver per project; its cache is dropped when the threads change (files may have moved).
    private val resolvers = java.util.WeakHashMap<Project, PathResolver>()
    private fun resolver(project: Project) = synchronized(resolvers) {
        resolvers.getOrPut(project) {
            project.messageBus.connect(project).subscribe(ReviewStore.TOPIC, ReviewListener { synchronized(resolvers) { resolvers.remove(project) } })
            PathResolver(project)
        }
    }

    /** Only Claude's own replies are HTML. Everything else is plain text. */
    private fun isHtml(m: Message) = m.authorKind == AuthorKind.AI &&
        (m.type == null || m.type in setOf(MsgType.REPLY, MsgType.PROPOSAL, MsgType.CHANGE)) && m.author.equals("claude", true)

    private fun typeLabel(t: MsgType?) = when (t) {
        MsgType.QUESTION -> "question"; MsgType.REQUEST -> "asks for a change"; MsgType.REPLY -> "reply"
        MsgType.PROPOSAL -> "proposal"; MsgType.APPROVE -> "approved"; MsgType.REJECT -> "rejected"
        MsgType.CHANGE -> "changed the code"; MsgType.DONE -> "[DONE]"; MsgType.ACK -> "[ACK]"
        MsgType.COMMENT -> "comment"; MsgType.REFERENCE -> "reference"; null -> ""
    }

    /**
     * [compact] = side panel next to the code: no file link, no snippet (the code is right there).
     * [withActions] = false in the hover popup.
     */
    fun render(project: Project, t: ReviewThread, expanded: Set<String>, focused: Boolean = false,
               withActions: Boolean = true, compact: Boolean = false): String {
        val dark = !JBColor.isBright()
        val fg = StatusStyle.hex(UIUtil.getLabelForeground())
        val muted = if (dark) "#8c8c8c" else "#6e6e6e"
        val done = t.status == Status.RESOLVED
        val link = if (done) muted else if (dark) "#7aa2ff" else "#2457d6"
        val theme = if (done) ReplyRenderer.Theme(if (dark) "#2a2a2a" else "#efefef", muted, muted, muted)
            else ReplyRenderer.Theme(if (dark) "#1e1f22" else "#e8eaef", if (dark) "#d6d6d6" else "#1f2328", link, muted)
        val r = ReplyRenderer(project.basePath, theme, expanded, resolve = resolver(project)::resolve)
        val statusHex = StatusStyle.hex(StatusStyle.color(t.status))
        val text = if (done) muted else fg
        val panel = UIUtil.getPanelBackground()
        val bubble = StatusStyle.hex(StatusStyle.mix(panel, if (dark) java.awt.Color.WHITE else java.awt.Color.BLACK, if (dark) 0.05 else 0.035))
        val lines = when {
            t.startLine == 0 -> ""
            t.startLine == t.endLine -> "${t.startLine}"
            else -> "${t.startLine}-${t.endLine}"
        }

        return buildString {
            append("<a name='t-${t.id}'></a>")
            val frame = if (focused) StatusStyle.hex(StatusStyle.mix(panel, StatusStyle.color(t.status), 0.16)) else null
            append("<table width='100%' cellspacing='0' cellpadding='4'><tr>")
            append("<td width='1' bgcolor='$statusHex'></td>")   // status stripe
            append("<td${frame?.let { " bgcolor='$it'" } ?: ""} style='color:$text'>")

            // header: where · status · marks
            append("<div style='margin-bottom:8px'>")
            if (!compact) append("<a href='open:${t.id}' style='color:$link'><b>${ReplyRenderer.esc(t.file)}${if (lines.isNotEmpty()) ":$lines" else ""}</b></a> &nbsp;")
            else if (lines.isNotEmpty()) append("<span style='color:$muted'>L$lines</span> &nbsp;")
            append("<b style='color:$statusHex'>${StatusStyle.label(t.status)}</b>")
            val flags = StatusStyle.flags(t)
            if (flags.isNotEmpty()) append(" &nbsp;$flags <span style='color:$muted'>${StatusStyle.flagsLegend(t)}</span>")
            val ctx = ChangeContext.get(project)
            if (!compact && t.changeId != null && ctx.scope != ChangeContext.Scope.COMMIT) {
                val subj = ctx.subjectOf(t.changeId)
                append("<br><span style='color:$muted'>change: ${ReplyRenderer.esc(subj?.take(60) ?: t.changeId!!.take(9) + "… (another commit)")}</span>")
            }
            if (t.busy) append("<br><span style='color:$muted'>⋯ ${aiName()} is working on it</span>")
            t.lastError?.let { append("<br><span style='color:#e5484d'>⚠ ${ReplyRenderer.esc(it.take(200))}</span>") }
            append("</div>")

            if (!compact && t.code.isNotBlank() && t.startLine > 0) append(r.renderSnippet(t.code, "${t.id}:code"))

            // messages: author color on the dot + name
            // Your Approve / Acknowledge shows as your own [DONE] / [ACK] line, the last one of the thread.
            // Claude's Before / After (and [DONE]/[ACK] in old threads) goes into the same bubble as its explanation.
            var open = false
            var prev: Message? = null
            val hasDone = t.messages.any { it.type == MsgType.DONE }
            t.messages.forEachIndexed { idx, m ->
                // The [DONE] says it all: no "Approved: …" request next to it, and of a change note only
                // the Before / After stays (the "Applied …" words repeat the [DONE]).
                if (hasDone && m.type == MsgType.APPROVE) return@forEachIndexed
                val shown = if (hasDone && m.type == MsgType.CHANGE) m.copy(text = stripChangeWords(m.text)) else m
                if (shown.type == MsgType.CHANGE && shown.text.isBlank()) return@forEachIndexed
                val followUp = open && prev?.authorKind == AuthorKind.AI && m.authorKind == AuthorKind.AI &&
                    m.displayName == prev?.displayName && m.type in setOf(MsgType.CHANGE, MsgType.DONE, MsgType.ACK)
                if (!followUp) {
                    if (open) append("</td></tr></table>")
                    val ac = StatusStyle.hex(if (done) java.awt.Color.GRAY else StatusStyle.authorColor(m.authorKind))
                    val kindNote = when (m.authorKind) { AuthorKind.GERRIT -> " (Gerrit)"; else -> "" }
                    append("<table width='100%' cellspacing='0' cellpadding='8' style='margin-top:8px'><tr><td bgcolor='$bubble' style='color:$text'>")
                    append("<span style='color:$ac'>●</span> <b style='color:$ac'>${ReplyRenderer.esc(m.displayName)}</b>")
                    val pending = m.type == MsgType.APPROVE && idx == t.messages.lastIndex && t.status == Status.WAITING
                    val label = if (pending) "approve → [DONE] on Submit" else typeLabel(m.type)
                    append("<span style='color:$muted'>$kindNote · $label · ${m.time}</span>")
                    open = true
                }
                append("<div style='margin-top:6px'>")
                when {
                    m.type == MsgType.DONE || m.type == MsgType.ACK -> {
                        append(r.render("<p><code>${ReplyRenderer.esc(m.text)}</code></p>", "${t.id}:$idx", null).removeSuffix("</p>"))
                        m.at?.let { at -> append(" &nbsp;<a href='goto:${ReplyRenderer.esc(at)}' style='color:$link'>${ReplyRenderer.esc(at)}</a>") }
                        if (m.text.isNotEmpty()) append("</p>")
                    }
                    isHtml(m) -> append(r.render(shown.text, "${t.id}:$idx", t.file))
                    // Plain text (you, Gerrit, imported AI lines): "<p>" stays visible as text.
                    else -> append(r.render("<p>${ReplyRenderer.esc(m.text).replace("\n", "<br>")}</p>", "${t.id}:$idx", t.file))
                }
                append("</div>")
                prev = m
            }
            if (open) append("</td></tr></table>")

            t.proposal?.takeIf { t.status == Status.PROPOSED }?.let { p ->
                val files = p.edits.map { it.file }.distinct().joinToString(", ")
                append("<div style='margin-top:8px;color:$statusHex'><b>Proposed change:</b> ${p.edits.size} edit(s) in ${ReplyRenderer.esc(files)}</div>")
            }

            if (t.status == Status.EXPLAINED && !t.alreadyApproved())
                append(PatchPreview.html(project, t, dark, text, link, muted))

            if (t.status == Status.EXPLAINED && t.alreadyApproved())
                append("<div style='margin-top:8px;color:$muted'>Already approved, ${aiName()} says it's done: " +
                    "<b>Approve</b> closes it now with <code>[DONE] 决定：${ReplyRenderer.esc(Proposals.decisionOf(t))}</code></div>")
            else if (t.status == Status.EXPLAINED && !t.preview.isNullOrEmpty())
                append("<div style='margin-top:8px;color:$muted'><b>Approve</b> → this change is applied on Submit + <code># [DONE] 决定：" +
                    "${ReplyRenderer.esc(t.changeDecision ?: Proposals.decisionOf(t))}</code><br>" +
                    "<b>Acknowledge</b> → <code># [ACK] 决定：${ReplyRenderer.esc(Proposals.decisionOf(t))}</code></div>")
            else if (t.status == Status.EXPLAINED)
                append("<div style='margin-top:8px;color:$muted'><b>Approve</b> → ${aiName()} writes the code + <code># [DONE] …</code><br>" +
                    "<b>Acknowledge</b> → <code># [ACK] 决定：${ReplyRenderer.esc(Proposals.decisionOf(t))}</code></div>")
            if (t.busy && t.autoApply) append("<div style='margin-top:8px;color:$muted'>You agreed: the change is applied as soon as ${aiName()} sends it.</div>")
            if (t.status == Status.PROPOSED)
                append("<div style='margin-top:8px;color:$muted'>On Approve, ${aiName()} writes: <code># [DONE] 决定：" +
                    "${ReplyRenderer.esc(Proposals.decisionOf(t))}</code></div>")

            if (withActions) {
                val a = { cmd: String, label: String -> "<a href='$cmd:${t.id}' style='color:$link'>$label</a>" }
                val strong = { cmd: String, label: String -> "<a href='$cmd:${t.id}' style='color:$statusHex'><b>$label</b></a>" }
                val items = mutableListOf<String>()
                val queuedLabel = (if (t.queued == Queued.APPROVE && t.status == Status.EXPLAINED)
                    "Approve" + (t.chosenOption?.let { n -> t.options.getOrNull(n - 1)?.let { " ($n. $it)" } } ?: "") + " → the change shown + # [DONE]"
                    else t.queued?.label) ?: if (t.autoApply && t.status == Status.WAITING && !t.busy)
                    "Approve" + (t.messages.lastOrNull()?.text?.substringAfter("— ", "")?.removeSuffix("!")?.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: "") +
                        " → ${aiName()} writes the code + # [DONE]" else null
                if (queuedLabel != null) {
                    items += "<span style='color:$statusHex'><b>⏳ $queuedLabel</b> — on Submit</span>"
                    items += a("unqueue", "undo")
                } else when (t.status) {
                    Status.WAITING -> {}
                    Status.EXPLAINED -> {
                        if (t.options.isEmpty()) items += strong("fixit", "✔ Approve")
                        else t.options.take(6).forEachIndexed { i, o -> items += strong("fixit${i + 1}", "✔ ${i + 1}. ${ReplyRenderer.esc(o)}") }
                        items += strong("ack", "Acknowledge")
                        // PyCharm's diff window, whole file. Only for a single change: options can't apply together.
                        if (!t.preview.isNullOrEmpty() && t.options.isEmpty()) items += a("preview", "Preview change")
                    }
                    Status.PROPOSED -> { items += strong("approve", "✔ Approve"); items += a("preview", "Preview change"); items += a("reject", "✗ Reject…") }
                    // Approve = "I agree with the change, keep it" → your [DONE], closed. Acknowledge = seen → your [ACK], closed.
                    Status.CHANGED -> {
                        if (approvedChange(t)) items += "<span style='color:$statusHex'><b>✔ approved</b></span>"
                        else items += strong("agree", "✔ Approve")
                        items += strong("ackchange", "Acknowledge"); items += a("history", "History for selection")
                    }
                    Status.RESOLVED -> items += a("reopen", "reopen")
                    Status.REFERENCE -> {}
                }
                items.add(0, a("reply", if (t.status == Status.REFERENCE) "ask about it" else "reply"))
                // Three different things: Approve (agree with the change, apply it) · Resolved (finished, nothing
                // left to do; reopen brings it back) · delete (the thread is gone).
                if (t.status != Status.RESOLVED) items += strong("close", "■ Resolved")
                items += a("star", if (t.worthNoting) "☆ unstar" else "⭐ star")
                items += a("delete", "🗑 delete")
                append("<div class='cc-actions' style='margin-top:10px'>").append(items.joinToString(" &nbsp;·&nbsp; ")).append("</div>")
            }
            append("</td></tr></table>")
        }
    }
}
