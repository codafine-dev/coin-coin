package fr.codafine.suisuinian

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.options.Configurable
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import javax.swing.JComponent

/** Settings → Tools → Coin-coin. Saved for the whole IDE (all projects). */
@Service(Service.Level.APP)
@State(name = "CoinCoinSettings", storages = [Storage("coin-coin.xml")])
class CoinCoinSettings : PersistentStateComponent<CoinCoinSettings.State> {
    class State { var aiName: String = DEFAULT_AI_NAME }

    private var state = State()
    override fun getState() = state
    override fun loadState(s: State) { state = s }

    companion object {
        const val DEFAULT_AI_NAME = "Claude"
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
    private var field: JBTextField? = null

    override fun getDisplayName() = "Coin-coin"

    override fun createComponent(): JComponent {
        val f = JBTextField(aiName(), 20).also { field = it }
        return FormBuilder.createFormBuilder()
            .addLabeledComponent("AI name:", f)
            .addComponentToRightColumn(JBLabel("<html>Shown in threads, notifications and buttons, and told to the AI.<br>" +
                "It is still Claude Code that answers. Empty = Claude.</html>").apply { foreground = com.intellij.util.ui.UIUtil.getContextHelpForeground() })
            .addComponentFillVertically(javax.swing.JPanel(), 0)
            .panel
    }

    override fun isModified() = (field?.text?.trim() ?: "") != CoinCoinSettings.get().state.aiName.trim()

    override fun apply() {
        CoinCoinSettings.get().state.aiName = field?.text?.trim()?.ifEmpty { CoinCoinSettings.DEFAULT_AI_NAME } ?: CoinCoinSettings.DEFAULT_AI_NAME
    }

    override fun reset() { field?.text = aiName() }

    override fun disposeUIResources() { field = null }
}
