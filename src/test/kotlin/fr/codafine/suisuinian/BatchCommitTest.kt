package fr.codafine.suisuinian

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** BatchCommit on real git repos: new commit (GitHub), amend (Gerrit change), nested repos. */
class BatchCommitTest {
    private fun sh(dir: File, vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).directory(dir).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText(); p.waitFor()
        check(p.exitValue() == 0) { "${cmd.joinToString(" ")} → $out" }
        return out
    }

    private val changeId = "Change-Id: I" + "a".repeat(40)

    /** A clone of a bare remote, with one pushed commit. */
    private fun repo(root: File, name: String): File {
        val remote = File(root, "$name.git").apply { mkdirs() }
        sh(remote, "git", "init", "-q", "--bare", "-b", "main")
        val d = File(root, name)
        sh(root, "git", "clone", "-q", remote.path, d.path)
        sh(d, "git", "config", "user.email", "t@t"); sh(d, "git", "config", "user.name", "T")
        File(d, "a.py").writeText("x = 1\n"); File(d, "b.py").writeText("y = 1\n")
        sh(d, "git", "add", "-A"); sh(d, "git", "commit", "-q", "-m", "init"); sh(d, "git", "push", "-q", "-u", "origin", "main")
        return d
    }

    private fun count(d: File) = sh(d, "git", "rev-list", "--count", "HEAD").trim().toInt()
    private fun dirty(d: File) = sh(d, "git", "status", "--porcelain").lines().filter { it.isNotBlank() }.map { it.drop(3) }

    @Test fun githubRepoGetsANewCommitWithOnlyThePatchedFiles() {
        val d = repo(Files.createTempDirectory("cc-batch").toFile(), "gh")
        File(d, "a.py").writeText("x = 2\n")          // Claude's patch
        File(d, "b.py").writeText("y = 2\n")          // Lin's own work, not part of the batch
        sh(d, "git", "add", "b.py")                    // even staged, it must stay out
        val notes = BatchCommit.commit(d, listOf("a.py"), BatchCommit.message(listOf("rename x")))
        assertTrue(notes.single().ok)
        assertEquals(2, count(d))
        assertEquals("coin-coin: rename x", sh(d, "git", "log", "-1", "--format=%s").trim())
        assertEquals(listOf("b.py"), dirty(d))
        // A second batch = a second commit: all of them stay for the push.
        File(d, "a.py").writeText("x = 3\n")
        BatchCommit.commit(d, listOf("a.py"), "coin-coin: again")
        assertEquals(3, count(d))
    }

    @Test fun gerritChangeIsAmendedNotStacked() {
        val d = repo(Files.createTempDirectory("cc-batch").toFile(), "gerrit")
        File(d, "a.py").writeText("x = 2\n")
        sh(d, "git", "commit", "-q", "-am", "My feature\n\n$changeId")
        File(d, "a.py").writeText("x = 3\n")
        File(d, "c.py").writeText("new = 1\n")        // a new file the patch created
        val notes = BatchCommit.commit(d, listOf("a.py", "c.py"), "coin-coin: whatever")
        assertTrue(notes.single().text, notes.single().ok)
        assertEquals(2, count(d))                     // still init + one change
        val msg = sh(d, "git", "log", "-1", "--format=%B")
        assertTrue(msg.contains(changeId)); assertTrue(msg.startsWith("My feature"))
        assertEquals("x = 3\n", sh(d, "git", "show", "HEAD:a.py"))
        assertEquals("new = 1\n", sh(d, "git", "show", "HEAD:c.py"))
        assertEquals(emptyList<String>(), dirty(d))
    }

    @Test fun mergedGerritCommitIsNeverRewritten() {
        val d = repo(Files.createTempDirectory("cc-batch").toFile(), "merged")
        File(d, "a.py").writeText("x = 2\n")
        sh(d, "git", "commit", "-q", "-am", "Merged one\n\n$changeId")
        sh(d, "git", "push", "-q")                    // on the remote now
        File(d, "a.py").writeText("x = 3\n")
        BatchCommit.commit(d, listOf("a.py"), "coin-coin: new work")
        assertEquals(3, count(d))
    }

    @Test fun eachFileGoesToItsOwnRepo() {
        val root = Files.createTempDirectory("cc-batch").toFile()
        val vault = repo(root, "vault")
        val inner = repo(vault, "project")            // a project repo inside the vault, ignored by it
        File(vault, ".gitignore").writeText("project/\nproject.git/\n")
        sh(vault, "git", "add", ".gitignore"); sh(vault, "git", "commit", "-q", "-m", "ignore")
        File(vault, "a.py").writeText("x = 9\n")
        File(inner, "a.py").writeText("x = 8\n")
        val notes = BatchCommit.commit(vault, listOf("a.py", "project/a.py"), "coin-coin: both")
        assertEquals(2, notes.size)
        assertEquals(3, count(vault)); assertEquals(2, count(inner))
        assertEquals(emptyList<String>(), dirty(inner))
    }

    @Test fun messageListsEveryDecision() {
        assertEquals("coin-coin: approved change", BatchCommit.message(emptyList()))
        assertEquals("coin-coin: a (+1)\n\n- a\n- b", BatchCommit.message(listOf("a", "b")))
    }
}
