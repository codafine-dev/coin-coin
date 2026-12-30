package fr.codafine.suisuinian

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnCodeMarkersTest {
    private fun file(name: String, vararg lines: String) =
        "diff --git a/$name b/$name\nindex 1..2 100644\n--- a/$name\n+++ b/$name\n" + lines.joinToString("\n") + "\n"

    @Test fun markersOnlyMeansNothingToReview() {
        val deleted = file("a.py", "@@ -1,3 +1,1 @@", "-# [DONE] 决定：x", "-#   more", " a = 1")
        val added = file("b.py", "@@ -1,1 +1,2 @@", "+# [ACK] 决定：x", " a = 1")
        val reformatted = file("c.html", "@@ -1,3 +1,5 @@", " z = 1", "-<!-- [DONE] 决定：one two -->", "+< !-- [DONE]",
            "+决定：one", "+two -->", " b = 2")
        assertEquals("", OwnCode.withoutMarkers(deleted + added + reformatted))
    }

    @Test fun realCodeStays() {
        val d = file("a.py", "@@ -1,2 +1,3 @@", "+# [DONE] 决定：x", "-a = 1", "+a = 2", " b", "@@ -9,2 +10,1 @@", "-# [ACK] y", " c")
        assertEquals(file("a.py", "@@ -1,2 +1,3 @@", "-a = 1", "+a = 2", " b"), OwnCode.withoutMarkers(d))
        val plain = file("a.py", "@@ -1,1 +1,1 @@", "-# comment", "+# other", "\\ No newline at end of file")
        assertEquals(plain, OwnCode.withoutMarkers(plain))
        val rename = "diff --git a/x b/y\nsimilarity index 100%\nrename from x\nrename to y\n"
        assertEquals(rename, OwnCode.withoutMarkers(rename))
        assertEquals("", OwnCode.withoutMarkers(""))
    }

    @Test fun findingOnAMarkerIsDropped() {
        val ls = listOf("a = 1", "# [DONE] 决定：x", "#   more", "b = 2")
        assertTrue(OwnCode.isAboutMarkers(ls, 2, 3))
        assertTrue(OwnCode.isAboutMarkers(ls, 2, 2))
        assertFalse(OwnCode.isAboutMarkers(ls, 2, 4))
        assertFalse(OwnCode.isAboutMarkers(ls, 1, 1))
        assertFalse(OwnCode.isAboutMarkers(ls, 0, 0))
    }

    @Test fun kwykExerciseIsNotADjangoTemplate() {
        assertTrue(CodeEdits.isKwykExercise("<div>\n  <context>\n</context>\\dfrac{%(a)s}{2}"))
        assertFalse(CodeEdits.isKwykExercise("{% extends 'base.html' %}<p>context</p>"))
    }
}
