package fr.codafine.suisuinian

/**
 * Merges the threads of two computers, thread by thread (three-way, like git, but on the JSON).
 *
 *  - [base]: threads.json at the last common commit (what both sides started from), may be empty.
 *  - [local]: the threads in this PyCharm.  - [remote]: threads.json on the remote branch.
 *
 * A thread on one side only is new there → kept. If it was in [base] and the other side didn't touch it,
 * it was deleted (Clear Resolved) on this side → stays deleted.
 * A thread on both sides: the messages of both are kept (no reply is lost), the other fields (status,
 * proposal, decision…) come from the side with the newest message. Your choices on the cards (queued,
 * busy) always stay local.
 */
object ThreadMerge {
    data class Result(val threads: List<ReviewThread>, val fromRemote: Int)

    fun merge(base: List<ReviewThread>, local: List<ReviewThread>, remote: List<ReviewThread>): Result {
        val b = base.associateBy { it.id }
        val r = remote.associateBy { it.id }
        val l = local.associateBy { it.id }
        val out = mutableListOf<ReviewThread>()
        var fromRemote = 0
        for (lt in local) {
            val rt = r[lt.id]
            val bt = b[lt.id]
            when {
                rt != null -> { val m = mergeOne(lt, rt); if (!same(m, lt)) fromRemote++; out += m }
                bt != null && same(bt, lt) -> {}           // deleted on the other computer, untouched here
                else -> out += lt                          // new here (or changed here after a remote delete)
            }
        }
        for (rt in remote) {
            if (rt.id in l) continue
            val bt = b[rt.id]
            if (bt != null && same(bt, rt)) continue      // deleted here, untouched there
            out += rt.copy(busy = false, queued = null, chosenOption = null); fromRemote++
        }
        return Result(out, fromRemote)
    }

    private fun mergeOne(l: ReviewThread, r: ReviewThread): ReviewThread {
        if (same(l, r)) return l
        val key = { m: Message -> "${m.author}\u0000${m.time}\u0000${m.text}" }
        val seen = HashSet<String>()
        // Local order first, then the remote-only messages; a stable sort by time puts them in place.
        val messages = (l.messages + r.messages).filter { seen.add(key(it)) }.sortedBy { it.time }.toMutableList()
        val newer = if ((r.messages.maxOfOrNull { it.time } ?: "") > (l.messages.maxOfOrNull { it.time } ?: "")) r else l
        return newer.copy(messages = messages, busy = l.busy, queued = l.queued, chosenOption = l.chosenOption,
            noted = l.noted || r.noted, worthNoting = l.worthNoting || r.worthNoting)
    }

    private fun json(t: ReviewThread) = ReviewStore.gson.toJson(t.copy(busy = false, queued = null, chosenOption = null))
    private fun same(a: ReviewThread, b: ReviewThread) = json(a) == json(b)
}
