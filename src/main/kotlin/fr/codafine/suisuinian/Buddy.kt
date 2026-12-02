package fr.codafine.suisuinian

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.SelectionEvent
import com.intellij.openapi.editor.event.SelectionListener
import com.intellij.openapi.editor.event.VisibleAreaListener
import com.intellij.openapi.util.IconLoader
import com.intellij.util.IconUtil
import java.awt.Cursor
import java.awt.Image
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import javax.imageio.ImageIO
import javax.swing.Icon
import javax.swing.ImageIcon
import javax.swing.JLabel
import javax.swing.JLayeredPane
import javax.swing.SwingUtilities

/**
 * The buddy: the picture that pops up next to a selection (Woody today, Buzz tomorrow…).
 * The picture is chosen in Settings → Tools → Coin-coin. No picture = the Coin-coin duck.
 */
object Buddy {
    private const val DUCK = "/icons/duck40.svg"
    private var cacheKey: String? = null
    private var cachedImage: BufferedImage? = null

    /** The user's picture scaled to [height] px, or null (no picture set, file gone, not an image). */
    private fun picture(height: Int): BufferedImage? {
        val path = CoinCoinSettings.get().state.buddyPath.trim()
        if (path.isEmpty()) return null
        val f = File(path)
        if (!f.isFile) return null
        val key = "$path|${f.lastModified()}|$height"
        if (key == cacheKey) return cachedImage
        val img = runCatching { ImageIO.read(f) }.getOrNull()?.let { scale(it, height) }
        cacheKey = key
        cachedImage = img
        return img
    }

    private fun scale(src: BufferedImage, height: Int): BufferedImage {
        val w = maxOf(1, src.width * height / maxOf(1, src.height))
        val out = BufferedImage(w, height, BufferedImage.TYPE_INT_ARGB)
        out.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            drawImage(src.getScaledInstance(w, height, Image.SCALE_SMOOTH), 0, 0, null)
            dispose()
        }
        return out
    }

    fun size(): Int = CoinCoinSettings.get().state.buddySize.coerceIn(24, 160)

    /** For Swing: the picture, or the duck. [height] defaults to the size in Settings. */
    fun icon(height: Int = size()): Icon {
        picture(height)?.let { return ImageIcon(it) }
        val duck = IconLoader.getIcon(DUCK, Buddy::class.java)
        return IconUtil.scale(duck, null, height / duck.iconHeight.toFloat())
    }

    /** For the HTML preview: a data: URL of the picture (twice the size, sharp on HiDPI), or of the duck SVG. */
    fun dataUrl(): String {
        picture(size() * 2)?.let { img ->
            val bytes = ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
            return "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes)
        }
        val svg = Buddy::class.java.getResourceAsStream(DUCK)?.use { it.readBytes() } ?: return ""
        return "data:image/svg+xml;base64," + Base64.getEncoder().encodeToString(svg)
    }

    /** True if the file can be read as an image (checked in Settings before saving). */
    fun isImage(path: String): Boolean = runCatching { ImageIO.read(File(path)) != null }.getOrDefault(false)
}

/**
 * Select lines with the mouse → the buddy pops up under the selection.
 * Click = Add Review Comment, right-click = Add Reference. Typing, scrolling or clicking elsewhere makes it go away.
 * Replaces the hard-to-type Ctrl+Alt+Shift+C (which still works).
 */
class BuddyEditorListener : EditorFactoryListener {
    override fun editorCreated(event: EditorFactoryEvent) {
        val editor = event.editor
        if (editor.project == null) return
        editor.addEditorMouseListener(BuddyPopup.mouse)
        editor.selectionModel.addSelectionListener(BuddyPopup.selection)
        editor.scrollingModel.addVisibleAreaListener(BuddyPopup.scroll)
        editor.contentComponent.addFocusListener(BuddyPopup.focus)
    }

    override fun editorReleased(event: EditorFactoryEvent) {
        if (BuddyPopup.owner === event.editor) BuddyPopup.hide()
    }
}

/**
 * The buddy is drawn on the window's layered pane, above the editor: no pop-up window,
 * so there is no frame or background and a transparent PNG stays transparent.
 */
object BuddyPopup {
    private var shown: JLabel? = null
    var owner: Editor? = null
        private set

    val mouse = object : EditorMouseListener {
        override fun mousePressed(event: EditorMouseEvent) { hide() }   // a click in the text: the buddy goes away

        override fun mouseReleased(event: EditorMouseEvent) {
            if (event.mouseEvent.button != MouseEvent.BUTTON1) return
            val editor = event.editor
            // After the release, so the selection is final.
            SwingUtilities.invokeLater { maybeShow(editor) }
        }
    }

    val selection = object : SelectionListener {
        override fun selectionChanged(e: SelectionEvent) {
            if (e.editor === owner && !e.editor.selectionModel.hasSelection()) hide()
        }
    }

    val scroll = VisibleAreaListener { e -> if (e.editor === owner) hide() }

    /** Focus leaves the editor (another panel, a dialog): hide, unless the dialog is our own comment box. */
    val focus = object : FocusAdapter() {
        override fun focusLost(e: FocusEvent) { if (!e.isTemporary) hide() }
    }

    private fun maybeShow(editor: Editor) {
        hide()
        if (!CoinCoinSettings.get().state.buddyEnabled) return
        val project = editor.project ?: return
        if (editor.isDisposed || editor.isViewer) return
        val sel = editor.selectionModel
        if (!sel.hasSelection() || sel.selectedText.isNullOrBlank()) return
        if (commentableFile(editor) == null) return     // old side of a diff, a console, …
        val layered = SwingUtilities.getRootPane(editor.contentComponent)?.layeredPane ?: return

        val label = JLabel(Buddy.icon()).apply {
            isOpaque = false
            border = null
            toolTipText = "<html>Click: comment on these lines (${aiName()} answers)<br>Right-click: reference, no reply</html>"
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
        label.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                val reference = SwingUtilities.isRightMouseButton(e)
                hide()
                commentOnSelection(project, editor, reference)
            }
        })

        // Just under the end of the selection.
        val end = editor.visualPositionToXY(editor.offsetToVisualPosition(sel.selectionEnd))
        val area = editor.scrollingModel.visibleArea
        if (area.isEmpty) return
        val size = label.preferredSize
        // Selection ending off screen (dragged past the bottom): keep the buddy inside the visible part.
        val at = Point((end.x + 4).coerceIn(area.x, maxOf(area.x, area.x + area.width - size.width)),
            (end.y + editor.lineHeight + 2).coerceIn(area.y, maxOf(area.y, area.y + area.height - size.height)))
        val p = SwingUtilities.convertPoint(editor.contentComponent, at, layered)
        label.setBounds(p.x, p.y, size.width, size.height)
        layered.add(label, JLayeredPane.POPUP_LAYER)
        layered.repaint(label.bounds)
        shown = label
        owner = editor
    }

    fun hide() {
        shown?.let { l -> l.parent?.let { it.remove(l); it.repaint(l.x, l.y, l.width, l.height) } }
        shown = null
        owner = null
    }
}
