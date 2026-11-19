package fr.codafine.suisuinian

import com.intellij.lang.Language
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.richcopy.HtmlSyntaxInfoUtil
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.project.Project
import java.io.File

/** Syntax-highlighted code as Swing HTML, with line numbers and Gerrit-style context lines. */
class CodeHtml(private val project: Project) {
    private val scheme get() = EditorColorsManager.getInstance().globalScheme
    private fun hex(c: java.awt.Color) = String.format("#%02x%02x%02x", c.red, c.green, c.blue)

    val background: String get() = hex(scheme.defaultBackground)
    val foreground: String get() = hex(scheme.defaultForeground)
    val font: String get() = scheme.editorFontName

    fun language(fileName: String?): Language? =
        fileName?.let { (FileTypeManager.getInstance().getFileTypeByFileName(File(it).name) as? LanguageFileType)?.language }

    /** Escaped + colored HTML for [code] (no wrapper). Falls back to plain text. */
    fun highlight(code: String, language: Language?): String {
        if (language == null || code.isEmpty()) return ReplyRenderer.esc(code)
        return try {
            val sb = StringBuilder()
            runReadAction {
                HtmlSyntaxInfoUtil.appendHighlightedByLexerAndEncodedAsHtmlCodeSnippet(sb, project, language, code, 1.0f)
            }
            sb.toString().replace(Regex("<br\\s*/?>"), "\n")
        } catch (_: Throwable) { ReplyRenderer.esc(code) }
    }

    private fun String.isDark(): Boolean {
        val c = java.awt.Color.decode(this)
        return (c.red * 299 + c.green * 587 + c.blue * 114) / 1000 < 128
    }
}
