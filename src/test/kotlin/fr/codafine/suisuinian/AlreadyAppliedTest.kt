package fr.codafine.suisuinian

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlreadyAppliedTest {
    private val files = mapOf(
        "a.html" to "<h2>Une appli à petit prix</h2>",
        "b.html" to "<p>Pratiqué en formation</p>",
    )
    private fun check(vararg e: Edit) = Proposals.alreadyApplied(e.toList()) { files[it] }

    @Test fun appliedByAnotherPatch() {
        // Old text gone, new text there: really done.
        assertTrue(check(Edit("a.html", "Trois payeurs", "Une appli à petit prix"), Edit("b.html", "Joué en formation", "Pratiqué en formation")))
    }

    @Test fun oldTextCopiedWrongIsNotDone() {
        // The 7/12 case: the old text never matched (’ vs '), so it is "gone", but the new text is not in the file.
        assertFalse(check(Edit("a.html", "l'appli", "Une appli au forfait")))
    }

    @Test fun oneEditMissingIsNotDone() {
        assertFalse(check(Edit("a.html", "Trois payeurs", "Une appli à petit prix"), Edit("b.html", "Joué", "Exercé en formation")))
    }

    @Test fun deletionOrMissingFileIsNotDone() {
        assertFalse(check(Edit("a.html", "Trois payeurs", "")))
        assertFalse(check(Edit("zzz.html", "x", "y")))
        assertFalse(check())
    }
}
