package fr.codafine.suisuinian

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Two "computers" (clones) and a bare remote, real git, a fake store that writes threads.json like ReviewStore. */
class SyncTest {
    private class FakeStore(val dir: File) : ThreadsHolder {
        private val file = File(dir, ReviewStore.REL_PATH)
        var threads: MutableList<ReviewThread> = load()
        fun load() = ReviewStore.parse(if (file.exists()) file.readText() else null)?.threads ?: mutableListOf()
        fun reload() { threads = load() }
        override val allThreads get() = threads.toList()
        override fun replaceAll(threads: List<ReviewThread>) { this.threads = threads.toMutableList(); rewrite() }
        override fun rewrite() { file.parentFile.mkdirs(); file.writeText(ReviewStore.gson.toJson(StoreFile(threads))) }
        fun add(t: ReviewThread) { threads.add(t); rewrite() }
        fun update(id: String, f: (ReviewThread) -> Unit) { threads.first { it.id == id }.let(f); rewrite() }
    }

    private fun sh(dir: File, vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).directory(dir).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText(); p.waitFor()
        check(p.exitValue() == 0) { "${cmd.joinToString(" ")} → $out" }
        return out
    }

    private fun setup(): Triple<File, File, File> {
        val root = Files.createTempDirectory("coincoin-sync").toFile()
        val remote = File(root, "remote.git").apply { mkdirs() }
        sh(remote, "git", "init", "-q", "--bare", "-b", "main")
        val a = File(root, "a"); val b = File(root, "b")
        sh(root, "git", "clone", "-q", remote.path, a.path)
        for (d in listOf(a)) { sh(d, "git", "config", "user.email", "t@t"); sh(d, "git", "config", "user.name", "T") }
        File(a, "slide.html").writeText("line1\nline2\nline3\n")
        sh(a, "git", "add", "-A"); sh(a, "git", "commit", "-q", "-m", "init"); sh(a, "git", "push", "-q", "-u", "origin", "main")
        sh(root, "git", "clone", "-q", remote.path, b.path)
        sh(b, "git", "config", "user.email", "t@t"); sh(b, "git", "config", "user.name", "T")
        return Triple(root, a, b)
    }

    private fun thread(id: String, text: String, time: String) =
        ReviewThread(id = id, file = "slide.html", startLine = 1, endLine = 1, code = "line1",
            messages = mutableListOf(Message("Lin", text, time, AuthorKind.ME, MsgType.QUESTION)))

    @Test fun commentsFromBothComputersAreMergedNotLost() {
        val (_, a, b) = setup()
        val sa = FakeStore(a); val sb = FakeStore(b)
        // Both computers start from a shared thread.
        sa.add(thread("t0", "shared question", "2026-12-01 10:00"))
        assertTrue(GitSync(a.path, sa).run("a1") {}.ok)
        assertTrue(GitSync(b.path, sb).run("b-pull") {}.ok); sb.reload()
        assertEquals(listOf("t0"), sb.allThreads.map { it.id })

        // A: new thread t1 + a reply on t0. B (not pulled): new thread t2 + another reply on t0, and edits the slide.
        sa.add(thread("t1", "from A", "2026-12-01 11:00"))
        sa.update("t0") { it.messages += Message("Claude", "answer on A", "2026-12-01 11:05", AuthorKind.AI, MsgType.REPLY); it.status = Status.EXPLAINED }
        assertTrue(GitSync(a.path, sa).run("a2") {}.ok)

        sb.add(thread("t2", "from B", "2026-12-01 12:00"))
        sb.update("t0") { it.messages += Message("Lin", "follow-up on B", "2026-12-01 12:10", AuthorKind.ME, MsgType.QUESTION); it.status = Status.WAITING }
        File(b, "slide.html").writeText("line1\nline2 edited on B\nline3\n")
        val r = GitSync(b.path, sb).run("b2") {}
        assertTrue(r.text, r.ok)
        sb.reload()
        assertEquals(setOf("t0", "t1", "t2"), sb.allThreads.map { it.id }.toSet())
        val t0 = sb.allThreads.first { it.id == "t0" }
        assertEquals(listOf("shared question", "answer on A", "follow-up on B"), t0.messages.map { it.text })
        assertEquals(Status.WAITING, t0.status)   // B's message is the newest

        // A presses the button with nothing to commit: it gets everything.
        val ra = GitSync(a.path, sa).run("a3") {}
        assertTrue(ra.text, ra.ok); sa.reload()
        assertEquals(setOf("t0", "t1", "t2"), sa.allThreads.map { it.id }.toSet())
        assertEquals("line1\nline2 edited on B\nline3\n", File(a, "slide.html").readText())
        assertEquals("", sh(a, "git", "status", "--porcelain"))
        assertEquals(sh(a, "git", "rev-parse", "HEAD"), sh(a, "git", "rev-parse", "origin/main"))
    }

    @Test fun deletedOnOneSideStaysDeleted() {
        val (_, a, b) = setup()
        val sa = FakeStore(a); val sb = FakeStore(b)
        sa.add(thread("t0", "q", "2026-12-01 10:00")); sa.add(thread("t1", "q1", "2026-12-01 10:01"))
        assertTrue(GitSync(a.path, sa).run("a1") {}.ok)
        assertTrue(GitSync(b.path, sb).run("pull") {}.ok); sb.reload()
        sa.replaceAll(sa.allThreads.filter { it.id != "t0" })        // Clear Resolved on A
        assertTrue(GitSync(a.path, sa).run("a2") {}.ok)
        sb.add(thread("t2", "q2", "2026-12-01 12:00"))
        assertTrue(GitSync(b.path, sb).run("b") {}.ok); sb.reload()
        assertEquals(setOf("t1", "t2"), sb.allThreads.map { it.id }.toSet())
    }

    @Test fun conflictInAnotherFileStopsWithoutLosingTheCommit() {
        val (_, a, b) = setup()
        val sa = FakeStore(a); val sb = FakeStore(b)
        File(a, "slide.html").writeText("line1\nA\nline3\n"); assertTrue(GitSync(a.path, sa).run("a") {}.ok)
        File(b, "slide.html").writeText("line1\nB\nline3\n")
        val r = GitSync(b.path, sb).run("b") {}
        assertFalse(r.ok)
        assertTrue(r.text, r.text.contains("slide.html"))
        assertEquals("b", sh(b, "git", "log", "-1", "--format=%s").trim())     // the commit is still here
        assertFalse(File(b, ".git/rebase-merge").exists())
        assertEquals("line1\nB\nline3\n", File(b, "slide.html").readText())
    }

    @Test fun parseIgnoresConflictMarkers() {
        assertEquals(null, ReviewStore.parse("<<<<<<< HEAD\n{}\n=======\n{}\n>>>>>>> x\n"))
        assertEquals(null, ReviewStore.parse("{\"threads\": [\n<<<<<<< HEAD\n]}"))
    }

    @Test fun pullTakesCommitsKeepsUncommittedWorkAndMergesComments() {
        val (_, a, b) = setup()
        val sa = FakeStore(a); val sb = FakeStore(b)
        sa.add(thread("t0", "shared", "2026-12-01 10:00"))
        assertTrue(GitSync(a.path, sa).run("a1") {}.ok)
        assertTrue(GitSync(b.path, sb).pull {}.ok); sb.reload()
        assertEquals(listOf("t0"), sb.allThreads.map { it.id })

        // A pushes a new file and a thread. B has a local thread and an uncommitted edit, and no commit.
        File(a, "other.html").writeText("x\n")
        sa.add(thread("t1", "from A", "2026-12-01 11:00"))
        assertTrue(GitSync(a.path, sa).run("a2") {}.ok)
        sb.add(thread("t2", "from B", "2026-12-01 12:00"))
        File(b, "slide.html").writeText("line1\nline2 B\nline3\n")
        val headBefore = sh(b, "git", "rev-list", "--count", "HEAD")

        val r = GitSync(b.path, sb).pull {}
        assertTrue(r.text, r.ok); sb.reload()
        assertTrue(File(b, "other.html").exists())                                  // A's commit is here
        assertEquals("line1\nline2 B\nline3\n", File(b, "slide.html").readText())   // B's work is kept
        assertEquals(setOf("t0", "t1", "t2"), sb.allThreads.map { it.id }.toSet())  // both comments
        assertEquals(sh(b, "git", "rev-parse", "HEAD"), sh(b, "git", "rev-parse", "origin/main"))
        assertFalse(headBefore == sh(b, "git", "rev-list", "--count", "HEAD"))
        assertTrue(GitSync(b.path, sb).pull {}.text.contains("up to date"))
    }
}
