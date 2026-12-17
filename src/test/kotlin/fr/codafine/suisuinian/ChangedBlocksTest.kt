package fr.codafine.suisuinian

import org.junit.Assert.assertEquals
import org.junit.Test

class ChangedBlocksTest {
    private fun blocks(text: String, vararg e: Edit): List<Pair<Int, Int>> {
        val (ops, after) = EditMatch.planFile(text, e.toList()).getOrThrow()
        return ChangedBlocks.lineBlocks(after, ChangedBlocks.finalRanges(ops))
    }

    @Test fun oneBlockPerSeparateEdit() {
        // The article_category.html case: two far-apart changes → two [DONE]s.
        val text = (1..10).joinToString("\n") { "l$it" }
        assertEquals(listOf(2 to 2, 8 to 9), blocks(text, Edit("f", "l2", "L2"), Edit("f", "l8", "L8\nnew")))
    }

    @Test fun laterEditShiftsEarlierOne() {
        val text = (1..6).joinToString("\n") { "l$it" }
        // Second edit is ABOVE the first and adds 2 lines: the first block moves down.
        assertEquals(listOf(1 to 3, 7 to 7), blocks(text, Edit("f", "l5", "L5"), Edit("f", "l1", "a\nb\nc")))
    }

    @Test fun neighbourEditsMerge() {
        val text = (1..6).joinToString("\n") { "l$it" }
        assertEquals(listOf(2 to 3), blocks(text, Edit("f", "l2", "L2"), Edit("f", "l3", "L3")))
    }

    @Test fun blankLinesAtTopSkipped() {
        val text = "a\n\n\nclass X:\n    pass"
        assertEquals(listOf(4 to 5), blocks(text, Edit("f", "\n\nclass X:\n    pass", "\n\nclass Y:\n    pass")))
    }
}
