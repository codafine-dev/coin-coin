package fr.codafine.suisuinian

/**
 * Finds where one proposed edit goes in a file's text.
 *
 * First the exact old text. If it isn't there, it tries again while skipping the
 * `[DONE]`/`[ACK]` blocks Coin-coin wrote itself: when another thread is approved, its
 * block lands in the middle of code that a still-open proposal wants to replace, and
 * that proposal could never be applied any more. The blocks found inside the replaced
 * code are kept: each goes back above the same line in the new text (or at the top of
 * the new text when that line is gone).
 */
object EditMatch {
    /** Replace text[start, end) with [replacement]. */
    data class Op(val start: Int, val end: Int, val replacement: String)

    fun locate(text: String, old: String, new: String): Result<Op> {
        if (old.isEmpty()) return Result.failure(Exception("the code to replace is empty"))
        val first = text.indexOf(old)
        if (first >= 0) {
            if (text.indexOf(old, first + 1) >= 0) return Result.failure(Exception("the code to replace appears more than once"))
            return Result.success(Op(first, first + old.length, new))
        }
        return locateSkippingMarkers(text, old, new)
            ?: Result.failure(Exception("the code to replace is not there any more"))
    }

    private fun locateSkippingMarkers(text: String, old: String, new: String): Result<Op>? {
        val lines = text.split('\n')
        val marker = CodeEdits.markerLineFlags(lines)
        if (marker.none { it }) return null

        // Original start offset of each line.
        val lineStart = IntArray(lines.size)
        for (i in 1 until lines.size) lineStart[i] = lineStart[i - 1] + lines[i - 1].length + 1

        // The text without the marker lines, and for each kept line where it starts in both texts.
        val kept = lines.indices.filter { !marker[it] }
        val strippedStart = IntArray(kept.size)
        val stripped = buildString {
            kept.forEachIndexed { k, i ->
                if (k > 0) append('\n')
                strippedStart[k] = length
                append(lines[i])
            }
        }
        val s0 = stripped.indexOf(old)
        if (s0 < 0) return null
        if (stripped.indexOf(old, s0 + 1) >= 0) return Result.failure(Exception("the code to replace appears more than once"))
        val s1 = s0 + old.length

        // Stripped offset → original offset. An offset at the end of a line stays on that line.
        fun toOriginal(s: Int): Int {
            var k = strippedStart.indices.last { strippedStart[it] <= s }
            if (k > 0 && s == strippedStart[k] && s > 0 && stripped[s - 1] == '\n' && s == s1) {
                // End right after a newline: stop at the end of the line before (+ its newline),
                // so the marker lines after it stay outside the replaced range.
                k -= 1
                return lineStart[kept[k]] + lines[kept[k]].length + 1
            }
            return lineStart[kept[k]] + (s - strippedStart[k])
        }
        val o0 = toOriginal(s0)
        val o1 = toOriginal(s1)

        // Marker blocks inside the replaced range, each with the code line that followed it.
        data class Block(val text: String, val before: String?)
        val blocks = mutableListOf<Block>()
        var i = 0
        while (i < lines.size) {
            if (!marker[i] || lineStart[i] < o0 || lineStart[i] >= o1) { i++; continue }
            var j = i
            while (j + 1 < lines.size && marker[j + 1]) j++
            blocks += Block(lines.subList(i, j + 1).joinToString("\n") + "\n", lines.getOrNull(j + 1))
            i = j + 1
        }
        if (blocks.isEmpty()) return null

        // Put each block back above the same line in the new text.
        val out = StringBuilder(new)
        var from = 0
        var top = ""
        for (b in blocks) {
            val at = b.before?.takeIf { it.isNotBlank() }?.let { lineIn(out, it, from) }
            if (at == null) { top += b.text; continue }
            out.insert(at, b.text)
            from = at + b.text.length
        }
        return Result.success(Op(o0, o1, top + out))
    }

    /** Start offset of the first line of [s] (from [from]) equal to [line], ignoring spaces at the ends. */
    private fun lineIn(s: CharSequence, line: String, from: Int): Int? {
        val want = line.trim()
        var start = from
        while (start <= s.length) {
            if (start == 0 || s[start - 1] == '\n') {
                val end = s.indexOf('\n', start).let { if (it < 0) s.length else it }
                if (s.substring(start, end).trim() == want) return start
                start = end + 1
            } else {
                start = s.indexOf('\n', start).let { if (it < 0) return null else it + 1 }
            }
        }
        return null
    }

    /** All edits of one file, in order: the ops (each on the text left by the previous one) and the final text. */
    fun planFile(text: String, edits: List<Edit>): Result<Pair<List<Op>, String>> {
        var cur = text
        val ops = mutableListOf<Op>()
        for (e in edits) {
            val op = locate(cur, e.oldString, e.newString).getOrElse { return Result.failure(it) }
            cur = cur.substring(0, op.start) + op.replacement + cur.substring(op.end)
            ops += op
        }
        return Result.success(ops to cur)
    }
}

/** Where the changed code ends up, so a `[DONE]` can go above each changed block. */
object ChangedBlocks {
    /**
     * Offsets [start, end) of each op's replacement in the final text. Ops apply one after the other,
     * so a later op shifts (or swallows) the ranges of the earlier ones.
     */
    fun finalRanges(ops: List<EditMatch.Op>): List<Pair<Int, Int>> {
        val out = mutableListOf<IntArray>()
        for (op in ops) {
            val delta = op.replacement.length - (op.end - op.start)
            val it = out.iterator()
            while (it.hasNext()) {
                val r = it.next()
                when {
                    r[0] >= op.end -> { r[0] += delta; r[1] += delta }   // after the op: moves
                    r[1] <= op.start -> {}                                 // before the op: stays
                    else -> it.remove()                                    // overlapped: the later op covers it
                }
            }
            out += intArrayOf(op.start, op.start + op.replacement.length)
        }
        return out.map { it[0] to it[1] }
    }

    /**
     * 1-based line blocks [first, last] of the changed code in [text]. Blank lines at the top of a block
     * are skipped (the [DONE] goes right above the code, not above empty lines). Blocks that touch or
     * follow each other merge into one, so two edits next to each other get one [DONE].
     */
    fun lineBlocks(text: String, ranges: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
        val lineOf = { off: Int -> text.substring(0, off.coerceIn(0, text.length)).count { it == '\n' } + 1 }
        val blocks = ranges.map { (s, e) ->
            var start = s
            // Skip whole blank lines at the start of the replacement.
            while (true) {
                val nl = text.indexOf('\n', start)
                if (nl < 0 || nl >= e || text.substring(start, nl).isNotBlank()) break
                start = nl + 1
            }
            val l1 = lineOf(start)
            val l2 = maxOf(l1, lineOf(if (e > start && text.getOrNull(e - 1) == '\n') e - 1 else e))
            l1 to l2
        }.sortedBy { it.first }
        val merged = mutableListOf<Pair<Int, Int>>()
        for (b in blocks) {
            val last = merged.lastOrNull()
            if (last != null && b.first <= last.second + 1) merged[merged.size - 1] = last.first to maxOf(last.second, b.second)
            else merged += b
        }
        return merged
    }
}
