package fr.codafine.suisuinian

import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.util.messages.Topic
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * The color says who moves next.
 *  WAITING (none)  → AI         EXPLAINED (purple) → me, read it
 *  PROPOSED (orange) → me, approve or reject    CHANGED (green) → me, look at the change
 *  RESOLVED (gray) → nobody, waits for cleanup ([DONE] / [ACK])
 *  REFERENCE (taupe) → nobody: code given to the AI as context, no reply
 * Old names from earlier versions are read through `alternate`.
 */
enum class Status {
    @SerializedName(value = "WAITING", alternate = ["DRAFT", "PENDING", "FAILED"]) WAITING,
    @SerializedName(value = "EXPLAINED", alternate = ["ANSWERED", "SEEN"]) EXPLAINED,
    PROPOSED,
    CHANGED,
    RESOLVED,
    REFERENCE,   // 📌 context only: sent with the questions, no reply expected
}

/** A choice you made on a card. Nothing happens until you press Submit. */
enum class Queued(val label: String) { ACK("Acknowledge → # [ACK]"), APPROVE("Approve the patch"), OK("✔ Looks good") }

/** Who wrote a message. Each kind has its own color (not the status color). */
enum class AuthorKind { ME, AI, GERRIT }

/** What a message is, for the history of a thread. */
enum class MsgType { QUESTION, REQUEST, REPLY, PROPOSAL, APPROVE, REJECT, CHANGE, DONE, ACK, COMMENT, REFERENCE }

data class Message(
    val author: String,                 // display name: "Lin", "Claude", "GPT", a Gerrit reviewer…
    val text: String,
    val time: String = now(),
    val kind: AuthorKind? = null,       // null in old files → guessed from author
    val type: MsgType? = null,
    val at: String? = null,             // "path:line" where this [DONE]/[ACK] sits in the code
    val also: List<String>? = null,     // the same [DONE] above the other changed blocks ("path:line")
) {
    val authorKind: AuthorKind get() = kind ?: if (author.equals("lin", true)) AuthorKind.ME else AuthorKind.AI
    val displayName: String get() = when {
        author.equals("lin", true) -> "Lin"
        author.equals("claude", true) -> aiName()
        else -> author
    }
}

/**
 * One change the AI wants to make: replace [oldString] (must appear exactly once) with [newString].
 * [option] = which of the thread's options it belongs to (1-based); null = the single change, or common to every option.
 */
data class Edit(val file: String, val oldString: String, val newString: String, val option: Int? = null)

data class Proposal(val summary: String, val edits: List<Edit>)

data class ReviewThread(
    val id: String = UUID.randomUUID().toString().take(8),
    val file: String,          // path relative to the project root
    var startLine: Int,        // 1-based, inclusive (re-anchored when the file moves around)
    var endLine: Int,
    var code: String,          // the selected code, used to re-anchor and to detect 💤
    var quote: String? = null,  // text selected in the HTML preview (what you meant inside those lines)
    val messages: MutableList<Message> = mutableListOf(),
    var status: Status = Status.WAITING,
    // small marks on top of the color
    var needsChoice: Boolean = false,   // ❓ AI gives options, I choose
    var disagrees: Boolean = false,     // ✋ AI thinks it's not a problem
    var worthNoting: Boolean = false,   // ⭐ a rule / trap / convention for CLAUDE.md
    var noted: Boolean = false,         // ⭐ already exported to CLAUDE.md
    var stale: Boolean = false,         // 💤 the stored code no longer matches the file
    var busy: Boolean = false,          // the AI is working on it right now
    var lastError: String? = null,
    var proposal: Proposal? = null,     // 🟠 the patch waiting for approve
    var queued: Queued? = null,         // your choice on the card, done at the next Submit
    var autoApply: Boolean = false,     // "Approve" on 🟣: apply Claude's patch as soon as it comes
    var options: List<String> = emptyList(),   // real alternatives Claude offers: one Approve button each
    var preview: List<Edit>? = null,    // 🟣 the exact patch Approve would apply, shown on the card before you approve
    var changeDecision: String? = null, // the # [DONE] 决定：… line if you approve the preview
    var chosenOption: Int? = null,      // the option you approved (queued with Queued.APPROVE on a 🟣 card)
    var decision: String? = null,       // the AI's one-line summary, written as # [DONE]/[ACK] 决定：…
    var commitTag: String? = null,      // "ssn-<id>", put in the commit message
    var gerritId: String? = null,       // to join imported replies (in_reply_to)
    var changeId: String? = null,       // Gerrit Change-Id of the commit it belongs to (survives rebase/amend)
)

internal data class StoreFile(
    var threads: MutableList<ReviewThread> = mutableListOf(),
    var claudeSession: String? = null,
)

fun now(): String = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

fun interface ReviewListener { fun changed() }

/** Keeps the threads in `.suisuinian/threads.json`, so Claude (or git) can see them too. */
@Service(Service.Level.PROJECT)
class ReviewStore(private val project: Project) : ThreadsHolder {
    companion object {
        val TOPIC = Topic.create("SuiSuiNian threads", ReviewListener::class.java)
        fun get(project: Project): ReviewStore = project.getService(ReviewStore::class.java)
        const val REL_PATH = ".suisuinian/threads.json"
        internal val gson = GsonBuilder().setPrettyPrinting().create()

        /** Reads a threads.json text (from disk or from `git show`). Null = not readable (missing, conflict markers…). */
        internal fun parse(json: String?): StoreFile? {
            if (json.isNullOrBlank() || json.contains("\n<<<<<<< ") || json.startsWith("<<<<<<< ")) return null
            return try {
                val s = gson.fromJson(json, StoreFile::class.java) ?: return null
                @Suppress("SENSELESS_COMPARISON")
                if (s.threads == null) s.threads = mutableListOf()
                @Suppress("SENSELESS_COMPARISON")
                s.threads.forEach { if (it.status == null) it.status = Status.WAITING; it.busy = false }
                s
            } catch (_: Exception) { null }
        }
    }
    private val file get() = File(project.basePath ?: ".", REL_PATH)
    /** The text we last read or wrote: a change on disk that differs from it came from outside (git pull, the other computer…). */
    @Volatile private var lastText: String? = null
    /** While Commit & Push runs, git rewrites the file (rebase, conflicts): don't reload half-way. */
    @Volatile var syncing = false
    private var data: StoreFile = load()

    /** Threads of the changes in the current branch (see [ChangeContext]). */
    val threads: List<ReviewThread> get() = allThreads.let { all -> val c = ChangeContext.get(project); all.filter(c::isVisible) }
    /** Every thread, all changes. */
    override val allThreads: List<ReviewThread> @Synchronized get() = data.threads.toList()
    /** Threads of other changes, hidden right now. */
    val hiddenCount: Int get() = allThreads.size - threads.size
    var claudeSession: String?
        @Synchronized get() = data.claudeSession
        @Synchronized set(v) { data.claudeSession = v; write() }

    fun threadsFor(relPath: String): List<ReviewThread> = threads.filter { it.file == relPath }
    fun find(id: String): ReviewThread? = allThreads.find { it.id == id }

    private fun load(): StoreFile {
        val text = runCatching { if (file.exists()) file.readText() else null }.getOrNull()
        lastText = text
        return parse(text) ?: StoreFile()
    }

    /**
     * threads.json changed on disk. If it isn't our own write, read it again (busy flags kept).
     * An unreadable file (git conflict markers, half-written) is ignored: the threads in memory stay.
     */
    fun reloadIfChangedOnDisk() {
        if (syncing) return
        val text = runCatching { if (file.exists()) file.readText() else null }.getOrNull() ?: return
        if (text == lastText) return
        val fresh = parse(text) ?: return
        synchronized(this) {
            val busy = data.threads.filter { it.busy }.map { it.id }.toSet()
            fresh.threads.forEach { if (it.id in busy) it.busy = true }
            data = fresh
            lastText = text
        }
        fire()
    }

    /** Puts a merged list in place of the current one (Commit & Push). */
    override fun replaceAll(threads: List<ReviewThread>) = mutate { data.threads = threads.toMutableList() }

    /** Writes the threads in memory to disk again (e.g. over a git conflict in threads.json). */
    override fun rewrite() = synchronized(this) { write() }

    // Change under the lock, then tell listeners after the lock is released.
    private fun mutate(change: () -> Unit) {
        synchronized(this) { change(); write() }
        fire()
    }

    /** Reads the file again. An unreadable file (git conflict markers…) leaves the threads in memory alone. */
    fun reload() {
        synchronized(this) {
            val text = runCatching { if (file.exists()) file.readText() else null }.getOrNull()
            val fresh = parse(text)
            if (fresh == null && !text.isNullOrBlank()) return@synchronized
            data = fresh ?: StoreFile()
            lastText = text
        }
        fire()
    }
    fun add(t: ReviewThread) = mutate { data.threads.add(t) }
    fun addAll(ts: List<ReviewThread>) = mutate { data.threads.addAll(ts) }
    fun update(id: String, change: (ReviewThread) -> Unit) = mutate { data.threads.find { it.id == id }?.let(change) }
    fun updateAll(change: (MutableList<ReviewThread>) -> Unit) = mutate { change(data.threads) }
    fun remove(id: String) = mutate { data.threads.removeIf { it.id == id } }
    fun clearResolved() = mutate { data.threads.removeIf { it.status == Status.RESOLVED } }

    private fun write() {
        file.parentFile.mkdirs()
        val text = gson.toJson(data)
        lastText = text
        file.writeText(text)
    }

    /** Redraw every view (e.g. the branch changed). */
    fun changed() = fire()

    private fun fire() = project.messageBus.syncPublisher(TOPIC).changed()
}
