package fr.codafine.suisuinian

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.ui.TextBrowseFolderListener
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.UIUtil
import java.awt.FlowLayout
import java.io.File
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.event.DocumentEvent

/** Settings → Tools → Coin-coin. Saved for the whole IDE (all projects). */
@Service(Service.Level.APP)
@State(name = "CoinCoinSettings", storages = [Storage("coin-coin.xml")])
class CoinCoinSettings : PersistentStateComponent<CoinCoinSettings.State> {
    class State {
        var aiName: String = DEFAULT_AI_NAME
        /** Picture that pops up on a selection. Empty = the duck. */
        var buddyPath: String = ""
        var buddySize: Int = 48
        var buddyEnabled: Boolean = true
        /**
         * Skill / convention files given to the AI on every Submit, separated by ";".
         * Relative = from the project folder (e.g. .claude/skills/patch-review/SKILL.md), so one setting serves
         * every project; a file a project doesn't have is skipped.
         */
        var skillPaths: String = ""
        /**
         * Copy Review Prompt compares your work with one of these branches, separated by ";": the one closest to
         * your commit (fewest commits between it and HEAD) wins, the first listed on a tie. A branch the project
         * doesn't have is skipped (a project without recette → origin/main).
         */
        var reviewBase: String = DEFAULT_REVIEW_BASE
        /** After approved patches: commit the files they changed (GitHub) or amend your change (Gerrit). Never pushes. */
        var commitAfterBatch: Boolean = true
    }

    private var state = State()
    override fun getState() = state
    override fun loadState(s: State) { state = s }

    companion object {
        const val DEFAULT_AI_NAME = "Claude"
        const val DEFAULT_REVIEW_BASE = "origin/recette; origin/refonte; origin/master; origin/main"
        fun get(): CoinCoinSettings = ApplicationManager.getApplication().getService(CoinCoinSettings::class.java)
    }
}

/**
 * The name the AI goes by in the plugin: thread messages, notifications, buttons, and in the prompt.
 * Only the display changes: replies are still stored as "Claude", so a new name also shows on old threads.
 */
fun aiName(): String = runCatching { CoinCoinSettings.get().state.aiName.trim() }.getOrNull()
    ?.takeIf { it.isNotEmpty() } ?: CoinCoinSettings.DEFAULT_AI_NAME

class CoinCoinConfigurable : Configurable {
    private var name: JBTextField? = null
    private var picture: TextFieldWithBrowseButton? = null
    private var size: JSpinner? = null
    private var enabled: JBCheckBox? = null
    private var preview: JBLabel? = null
    private var skills: TextFieldWithBrowseButton? = null
    private var reviewBase: JBTextField? = null
    private var commitAfter: JBCheckBox? = null

    override fun getDisplayName() = "Coin-coin"

    private fun hint(text: String) = JBLabel("<html>$text</html>").apply { foreground = UIUtil.getContextHelpForeground() }

    override fun createComponent(): JComponent {
        val s = CoinCoinSettings.get().state
        val n = JBTextField(aiName(), 20).also { name = it }
        val images = FileChooserDescriptor(true, false, false, false, false, false)
            .withTitle("Choose the Pop-Up Picture")
            .withFileFilter { it.extension?.lowercase() in setOf("png", "jpg", "jpeg", "gif", "bmp") }
        val pic = TextFieldWithBrowseButton().also { picture = it }
        pic.addBrowseFolderListener(TextBrowseFolderListener(images))
        pic.text = s.buddyPath
        val sz = JSpinner(SpinnerNumberModel(s.buddySize.coerceIn(24, 160), 24, 160, 8)).also { size = it }
        val on = JBCheckBox("Pop up when I select lines", s.buddyEnabled).also { enabled = it }
        val pv = JBLabel().also { preview = it }
        val duck = JButton("Back to the duck").apply { addActionListener { pic.text = "" } }

        pic.textField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refreshPreview()
        })
        sz.addChangeListener { refreshPreview() }

        val sk = TextFieldWithBrowseButton().also { skills = it }
        sk.text = s.skillPaths
        sk.addActionListener {
            val md = FileChooserDescriptor(true, false, false, false, false, false).withTitle("Choose a Skill File (SKILL.md)")
            com.intellij.openapi.fileChooser.FileChooser.chooseFile(md, null, null) { f ->
                sk.text = listOf(sk.text.trim(), f.path).filter { it.isNotEmpty() }.joinToString("; ")
            }
        }

        val rb = JBTextField(s.reviewBase, 30).also { reviewBase = it }
        val ca = JBCheckBox("Commit after each approved change", s.commitAfterBatch).also { commitAfter = it }

        val row = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(pv); add(javax.swing.Box.createHorizontalStrut(12)); add(duck) }
        refreshPreview()
        return FormBuilder.createFormBuilder()
            .addLabeledComponent("AI name:", n)
            .addComponentToRightColumn(hint("Shown in threads, notifications and buttons, and told to the AI.<br>" +
                "It is still Claude Code that answers. Empty = Claude."))
            .addLabeledComponent("Skills:", sk)
            .addComponentToRightColumn(hint("Files the AI reads on every Submit and follows (the project's conventions).<br>" +
                "Several: separate with ;. Relative = from the project folder, e.g. <code>.claude/skills/patch-review/SKILL.md</code>.<br>" +
                "A file a project doesn't have is skipped. … adds one more."))
            .addLabeledComponent("Review against:", rb)
            .addComponentToRightColumn(hint("Copy Review Prompt sends your work compared with one of these branches: your commits since it,<br>" +
                "plus what you haven't committed yet. Separate with ;. The branch closest to your commit wins (the first one on a tie)."))
            .addComponent(ca)
            .addComponentToRightColumn(hint("Only the files the patches changed. GitHub repo: a new commit <code>coin-coin: …</code>.<br>" +
                "Gerrit change (Change-Id, not merged yet): amended, so it stays one change. Nothing is pushed."))
            .addSeparator()
            .addComponent(on)
            .addLabeledComponent("Picture:", pic)
            .addComponentToRightColumn(hint("Select lines → this picture pops up. Click it = comment, right-click = reference.<br>" +
                "PNG, JPG or GIF. Change it whenever you like (Woody today, Buzz tomorrow). Empty = the duck."))
            .addLabeledComponent("Size (px):", sz)
            .addLabeledComponent("Preview:", row)
            .addComponentFillVertically(JPanel(), 0)
            .panel
    }

    /** Shows the picture from the field right away, before Apply. */
    private fun refreshPreview() {
        val pv = preview ?: return
        val path = picture?.text?.trim().orEmpty()
        val h = (size?.value as? Int) ?: 48
        pv.icon = null; pv.text = null
        when {
            path.isEmpty() -> pv.icon = duckIcon(h)
            !File(path).isFile -> pv.text = "File not found"
            !Buddy.isImage(path) -> pv.text = "Not a picture PyCharm can read"
            else -> pv.icon = runCatching {
                val img = javax.imageio.ImageIO.read(File(path))
                val w = maxOf(1, img.width * h / maxOf(1, img.height))
                javax.swing.ImageIcon(img.getScaledInstance(w, h, java.awt.Image.SCALE_SMOOTH))
            }.getOrNull()
        }
    }

    private fun duckIcon(h: Int): javax.swing.Icon {
        val duck = com.intellij.openapi.util.IconLoader.getIcon("/icons/duck40.svg", CoinCoinConfigurable::class.java)
        return com.intellij.util.IconUtil.scale(duck, null, h / duck.iconHeight.toFloat())
    }

    override fun isModified(): Boolean {
        val s = CoinCoinSettings.get().state
        return (name?.text?.trim() ?: "") != s.aiName.trim() ||
            (picture?.text?.trim() ?: "") != s.buddyPath.trim() ||
            (size?.value as? Int ?: s.buddySize) != s.buddySize ||
            (enabled?.isSelected ?: s.buddyEnabled) != s.buddyEnabled ||
            (skills?.text?.trim() ?: "") != s.skillPaths.trim() ||
            (reviewBase?.text?.trim() ?: "") != s.reviewBase.trim() ||
            (commitAfter?.isSelected ?: s.commitAfterBatch) != s.commitAfterBatch
    }

    override fun apply() {
        val s = CoinCoinSettings.get().state
        val path = picture?.text?.trim().orEmpty()
        if (path.isNotEmpty() && !Buddy.isImage(path)) throw ConfigurationException("The picture can't be read: $path")
        s.aiName = name?.text?.trim()?.ifEmpty { CoinCoinSettings.DEFAULT_AI_NAME } ?: CoinCoinSettings.DEFAULT_AI_NAME
        s.buddyPath = path
        s.buddySize = (size?.value as? Int) ?: s.buddySize
        s.buddyEnabled = enabled?.isSelected ?: s.buddyEnabled
        s.skillPaths = skills?.text?.trim().orEmpty()
        s.reviewBase = reviewBase?.text?.trim()?.ifEmpty { CoinCoinSettings.DEFAULT_REVIEW_BASE } ?: CoinCoinSettings.DEFAULT_REVIEW_BASE
        s.commitAfterBatch = commitAfter?.isSelected ?: s.commitAfterBatch
    }

    override fun reset() {
        val s = CoinCoinSettings.get().state
        name?.text = aiName()
        picture?.text = s.buddyPath
        size?.value = s.buddySize.coerceIn(24, 160)
        enabled?.isSelected = s.buddyEnabled
        skills?.text = s.skillPaths
        reviewBase?.text = s.reviewBase
        commitAfter?.isSelected = s.commitAfterBatch
        refreshPreview()
    }

    override fun disposeUIResources() { name = null; picture = null; size = null; enabled = null; preview = null; skills = null; reviewBase = null; commitAfter = null }
}
