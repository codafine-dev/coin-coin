package fr.codafine.suisuinian

import org.junit.Assert.assertEquals
import org.junit.Test

class PatchPreviewTest {
    @Test fun oneLineChanged() {
        val d = PatchPreview.lineDiff(
            "{% bootstrap_form form layout=\"horizontal\" %}\n<button>",
            "{% bootstrap_form form layout=\"horizontal\" horizontal_field_offset_class=\"\" %}\n<button>")
        assertEquals(listOf('-', '+', ' '), d.map { it.first })
        assertEquals("<button>", d.last().second)
    }

    @Test fun linesAddedKeepTheRest() {
        val d = PatchPreview.lineDiff("a\nb", "a\nx\nb")
        assertEquals(listOf(' ' to "a", '+' to "x", ' ' to "b"), d)
    }

    @Test fun editsForAnOption() {
        val t = ReviewThread(file = "f", startLine = 1, endLine = 1, code = "")
        t.options = listOf("one", "two")
        t.preview = listOf(Edit("f", "a", "b", 1), Edit("f", "c", "d", 2), Edit("g", "e", "f"))
        assertEquals(listOf("a", "e"), PatchPreview.editsFor(t, 1).map { it.oldString })
        assertEquals(listOf("c", "e"), PatchPreview.editsFor(t, 2).map { it.oldString })
    }
}
