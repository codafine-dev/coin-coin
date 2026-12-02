package fr.codafine.suisuinian

import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BeforeAfterTest {
    @Test fun wordsMarked() {
        val h = BeforeAfter.html("s.html", listOf("<p>Les crèches embauchent des pros</p>" to "<p>Les crèches embauchent vite des futures pros</p>"))
        assertTrue(h, h.contains("<b style='color:#1a7f37'>vite</b>"))
        assertTrue(h, h.contains("<b style='color:#1a7f37'>futures</b>"))
        assertTrue(h, !h.contains("<p>"))
        assertEquals("", BeforeAfter.html("s.html", listOf("<p>a</p>" to "<p>a</p>")))
    }

    @Test fun fromGitUncommittedThenLastCommit() {
        val dir = Files.createTempDirectory("ba").toFile()
        fun git(vararg a: String) = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t") + a).directory(dir).start().waitFor()
        git("init", "-q")
        File(dir, "f.txt").writeText("one\ntwo\nthree\n"); git("add", "."); git("commit", "-qm", "a")
        File(dir, "f.txt").writeText("one\nTWO now\nthree\n")
        assertEquals(listOf("two" to "TWO now"), BeforeAfter.fromGit(dir.path, "f.txt", 2, 2))
        git("commit", "-qam", "b")
        assertEquals(listOf("two" to "TWO now"), BeforeAfter.fromGit(dir.path, "f.txt", 2, 2))
        dir.deleteRecursively()
    }
}
