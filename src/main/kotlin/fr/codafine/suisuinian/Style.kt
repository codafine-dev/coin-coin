package fr.codafine.suisuinian

import com.intellij.ui.JBColor
import com.intellij.util.ui.ExtendableHTMLViewFactory
import com.intellij.util.ui.HTMLEditorKitBuilder
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.Icon
import javax.swing.text.Element
import javax.swing.text.View
import javax.swing.text.html.HTML
import javax.swing.text.html.HTMLEditorKit
import javax.swing.text.html.ParagraphView

/**
 * STATUS colors → gutter, scrollbar mark, card stripe/border ("what happens next").
 * AUTHOR colors → name label and avatar dot ("who said it"). The two palettes never share a hue.
 */
object StatusStyle {
    fun color(s: Status): JBColor = when (s) {
        Status.WAITING -> JBColor(0xD9A400, 0xFFD43B)    // 🟡 yellow: waiting for the AI (gray is only for resolved)
        Status.EXPLAINED -> JBColor(0x9333EA, 0xB57BFF)  // 🟣 purple: AI explained, I read
        Status.PROPOSED -> JBColor(0xE8590C, 0xFF922B)   // 🟠 orange: AI proposes a patch, I decide
        Status.CHANGED -> JBColor(0x2B8A3E, 0x51CF66)    // 🟢 green: changed, I look at the change
        Status.RESOLVED -> JBColor(0x868E96, 0x5C636A)   // ⚫ gray: [DONE] / [ACK], waits for cleanup
        Status.REFERENCE -> JBColor(0x9C7A4F, 0xC8A37A)  // 📌 taupe: context for the AI, no reply
    }

    fun label(s: Status) = when (s) {
        Status.WAITING -> "○ waiting for AI"
        Status.EXPLAINED -> "● explained — your turn"
        Status.PROPOSED -> "● change proposed — approve?"
        Status.CHANGED -> "● changed — look at it"
        Status.RESOLVED -> "✔ resolved"
        Status.REFERENCE -> "📌 reference — no reply needed"
    }

    /** The small marks that can sit on top of the color. */
    fun flags(t: ReviewThread): String = buildString {
        if (t.queued != null || (t.autoApply && t.status == Status.WAITING && !t.busy)) append("⏳")
        if (t.needsChoice) append("❓")
        if (t.disagrees) append("✋")
        if (t.worthNoting) append(if (t.noted) "★" else "⭐")
        if (t.stale) append("💤")
    }

    fun flagsLegend(t: ReviewThread): String = listOfNotNull(
        "⏳ your choice, done on Submit".takeIf { t.queued != null || (t.autoApply && t.status == Status.WAITING && !t.busy) },
        "❓ choose an option".takeIf { t.needsChoice }, "✋ AI disagrees".takeIf { t.disagrees },
        (if (t.noted) "★ in CLAUDE.md" else "⭐ worth noting").takeIf { t.worthNoting }, "💤 code changed since".takeIf { t.stale },
    ).joinToString(" · ")

    /** Lower = needs you more. Used to sort and to pick a file's color. */
    fun urgency(s: Status) = when (s) {
        Status.PROPOSED -> 0; Status.EXPLAINED -> 1; Status.CHANGED -> 2
        Status.WAITING -> 3; Status.RESOLVED -> 4; Status.REFERENCE -> 5
    }

    fun authorColor(kind: AuthorKind): JBColor = when (kind) {
        AuthorKind.ME -> JBColor(0x1C7ED6, 0x4DABF7)      // blue
        AuthorKind.AI -> JBColor(0x0B7285, 0x3BC9DB)      // cyan
        AuthorKind.GERRIT -> JBColor(0xC2255C, 0xF06595)  // pink
    }

    fun hex(c: Color) = String.format("#%02x%02x%02x", c.red, c.green, c.blue)

    fun mix(a: Color, b: Color, t: Double) = Color(
        (a.red + (b.red - a.red) * t).toInt(), (a.green + (b.green - a.green) * t).toInt(), (a.blue + (b.blue - a.blue) * t).toInt())

    /** Filled dot; [hollow] draws a ring (used for 🟡 waiting). */
    class Dot(private val color: Color, private val size: Int = 10, private val hollow: Boolean = false) : Icon {
        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = color
            if (hollow) { g2.stroke = BasicStroke(1.6f); g2.drawOval(x + 1, y + 1, size - 3, size - 3) }
            else g2.fillOval(x + 1, y + 1, size - 2, size - 2)
            g2.dispose()
        }
        override fun getIconWidth() = size
        override fun getIconHeight() = size
    }

    fun dot(s: Status, size: Int = 10) = Dot(color(s), size, hollow = s == Status.WAITING)

    /**
     * HTML kit with more space between lines. Swing ignores CSS line-height,
     * so we set the spacing on the paragraph views directly (not inside <pre>, code stays tight).
     */
    fun spaciousKit(lineSpacing: Float = 0.32f): HTMLEditorKit {
        // Must run BEFORE WORD_WRAP: the first extension that returns a view wins. null = "not mine".
        val spacing: (Element, View) -> View? = { elem, view ->
            if (view is ParagraphView && !insidePre(elem)) object : ParagraphView(elem) {
                override fun setPropertiesFromAttributes() { super.setPropertiesFromAttributes(); setLineSpacing(lineSpacing) }
            } else null
        }
        return HTMLEditorKitBuilder()
            .withViewFactoryExtensions(spacing, ExtendableHTMLViewFactory.Extensions.WORD_WRAP)
            .build()
    }

    private fun insidePre(elem: Element): Boolean {
        var e: Element? = elem
        while (e != null) {
            if (e.attributes.getAttribute(javax.swing.text.StyleConstants.NameAttribute) == HTML.Tag.PRE) return true
            e = e.parentElement
        }
        return false
    }
}
