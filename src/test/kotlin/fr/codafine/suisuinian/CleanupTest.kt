package fr.codafine.suisuinian

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CleanupTest {
    private fun clean(text: String): String {
        val ls = text.split('\n')
        val flags = CodeEdits.markerLineFlags(ls)
        return ls.filterIndexed { i, _ -> !flags[i] }.joinToString("\n")
    }

    @Test fun commentBrokenByTheFormatter() {
        // The 30/12 produit_complexes_algebrique.html case: read as Python, one word per line.
        val text = "    from exercise.shortcuts import sAdd\n    < !-- [DONE]\n    决定：Noms\n    triés\n    dans\n" +
            "    l\n    'import utils.iterators -->\n    from utils.printers import myLatex"
        assertEquals("    from exercise.shortcuts import sAdd\n    from utils.printers import myLatex", clean(text))
        assertEquals("决定：Noms\ntriés\ndans\nl\n'import utils.iterators", CodeEdits.rawBlocks(text.split('\n')).single().text)
    }

    @Test fun longCommentWrappedOneWordPerLine() {
        // The 30/12 somme.html case.
        val words = "决定：Partie gauche gérée par w__left_part: plus de validation des égalités dans CalculComplexValidator, test_egalite retiré, somme sans partie gauche dans la réponse -->"
        val text = "        z = z1 + z2\n        < !-- [DONE]\n" + words.split(' ').joinToString("\n") { "        $it" } + "\n        z_ml = myLatex(z)\n    </context>"
        assertEquals("        z = z1 + z2\n        z_ml = myLatex(z)\n    </context>", clean(text))
    }

    @Test fun brokenContinuationLines() =
        assertEquals("a\nb", clean("a\n< !-- [ACK] 决定：one -->\n< !-- two\nwords -->\nb"))

    @Test fun usualFormsStillWork() {
        assertEquals("a\nb", clean("a\n# [DONE] 决定：x\n#   more\nb"))
        assertEquals("a\n<!-- normal -->\nb", clean("a\n<!-- [DONE] 决定：x -->\n<!--   more -->\n<!-- normal -->\nb"))
        assertEquals("a\n# normal\nb", clean("a\n{# [ACK] 决定：x #}\n# normal\nb"))
        assertEquals("a\nb", clean("a\n/* [DONE] 决定：x */\n// [ACK] y\nb"))
        assertEquals("b", clean("# [DONE] 决定：one\n# [ACK] 决定：two\nb"))
    }

    @Test fun neverDeletesCode() {
        for (t in listOf("<!-- [DONE] 决定：x --><div>\nb", "<!-- [DONE] 决定：never closed\n<div>\nb",
            "<!-- [DONE] 决定：x\nwords --> <p>\nb")) {
            assertEquals(t, clean(t))
            assertEquals(listOf(0), CodeEdits.leftovers(t.split('\n')))
        }
        // An unclosed one must not swallow the code up to the next marker.
        assertEquals("<!-- [DONE] 决定：x\n<div>\nb", clean("<!-- [DONE] 决定：x\n<div>\n<!-- [ACK] 决定：y -->\nb"))
    }

    @Test fun commentFitsTheEmbeddedLanguage() {
        val html = "<!--" to " -->"; val tpl = "{#" to " #}"
        assertEquals("#" to "", CodeEdits.embeddedSyntax("<div>\n<context>\n  x = 1\n", html))
        assertEquals("#" to "", CodeEdits.embeddedSyntax("<context>\n", tpl))
        assertNull(CodeEdits.embeddedSyntax("<context>\n x = 1\n</context>\n", html))
        assertEquals("//" to "", CodeEdits.embeddedSyntax("<script type='module'>\n", html))
        assertEquals("/*" to " */", CodeEdits.embeddedSyntax("<style>\n", html))
        assertNull(CodeEdits.embeddedSyntax("<script>\n", tpl))
        assertNull(CodeEdits.embeddedSyntax("<div>\n", html))
    }
}
