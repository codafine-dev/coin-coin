package fr.codafine.suisuinian

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditMatchTest {
    private fun apply(text: String, vararg e: Edit) = EditMatch.planFile(text, e.toList())

    @Test fun exactMatch() {
        assertEquals("a\nB\nc", apply("a\nb\nc", Edit("f", "b", "B")).getOrThrow().second)
    }

    @Test fun skipsDoneBlockAndKeepsItAboveTheSameLine() {
        // The 15/12 soft-delete case: another thread's [DONE] landed between the two lines to replace.
        val text = "        return self.order_by('-is_pin')\n\n\n" +
            "# [DONE] 决定：Règles d'affichage\n" +
            "class NewsPost(models.Model):\n    x = 1\n"
        val old = "        return self.order_by('-is_pin')\n\n\nclass NewsPost(models.Model):"
        val new = "        return self.order_by('-is_pin')\n\n\nclass NewsPostManager:\n    pass\n\n\nclass NewsPost(models.Model):"
        val out = apply(text, Edit("models.py", old, new)).getOrThrow().second
        assertEquals("        return self.order_by('-is_pin')\n\n\nclass NewsPostManager:\n    pass\n\n\n" +
            "# [DONE] 决定：Règles d'affichage\nclass NewsPost(models.Model):\n    x = 1\n", out)
    }

    @Test fun multiLineBlockGoesToTopWhenItsLineIsGone() {
        val text = "a\n# [ACK] 决定：one\n#   two\nb\nc"
        val out = apply(text, Edit("f", "a\nb", "A\nB")).getOrThrow().second
        assertEquals("# [ACK] 决定：one\n#   two\nA\nB\nc", out)
    }

    @Test fun blockAfterTheReplacedTextIsUntouched() {
        val text = "a\nb\n# [DONE] 决定：x\nc"
        assertEquals("a\nB\n# [DONE] 决定：x\nc", apply(text, Edit("f", "b\n", "B\n")).getOrThrow().second)
    }

    @Test fun stillFailsWhenTheCodeIsReallyGone() {
        val r = apply("a\n# [DONE] 决定：x\nb", Edit("f", "a\nz", "q"))
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("not there any more"))
    }

    @Test fun twiceIsStillRefused() {
        assertTrue(apply("b\nb", Edit("f", "b", "B")).isFailure)
    }
}
