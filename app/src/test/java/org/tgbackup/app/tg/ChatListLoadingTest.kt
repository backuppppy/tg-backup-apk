package org.tgbackup.app.tg

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The warm-up after a db reset: which chats TDLib still does not know after loading the chat lists. */
class ChatListLoadingTest {
    /** A fake TDLib: [known] at first; each loaded page of list 0/1 makes the ids in [pages] known. */
    private class Fake(
        known: Set<Long>,
        private val pages: Map<Int, List<Set<Long>>>,
    ) {
        val known = known.toMutableSet()
        val loaded = mutableListOf<Int>()
        private val next = mutableMapOf(0 to 0, 1 to 0)

        fun load(list: Int): Boolean {
            loaded += list
            val p = pages[list].orEmpty()
            val i = next.getValue(list)
            if (i >= p.size) return false
            known += p[i]
            next[list] = i + 1
            return i + 1 < p.size
        }
    }

    private suspend fun unknown(f: Fake, ids: List<Long>, isBot: Boolean = false) =
        unknownAfterLoading(ids, isBot, { it in f.known }, { it in f.known }, { f.load(it) })

    @Test
    fun allKnownLoadsNothing() = runBlocking {
        val f = Fake(setOf(1, 2), emptyMap())
        assertEquals(emptySet(), unknown(f, listOf(1, 2, 2)))
        assertTrue(f.loaded.isEmpty())
    }

    @Test
    fun loadingStopsOnceAllAreKnown() = runBlocking {
        val f = Fake(setOf(1), mapOf(0 to listOf(setOf(5L), setOf(2L), setOf(9L)), 1 to listOf(setOf(3L))))
        assertEquals(emptySet(), unknown(f, listOf(1, 2)))
        assertEquals(listOf(0, 0), f.loaded, "stops after the page that had the last one")
    }

    @Test
    fun theArchiveIsLoadedAfterTheMainList() = runBlocking {
        val f = Fake(emptySet(), mapOf(0 to listOf(setOf(1L)), 1 to listOf(setOf(7L), setOf(8L))))
        assertEquals(emptySet(), unknown(f, listOf(1, 8)))
        assertEquals(listOf(0, 1, 1), f.loaded)
    }

    @Test
    fun whatIsNeverFoundIsReturned() = runBlocking {
        val f = Fake(emptySet(), mapOf(0 to listOf(setOf(1L)), 1 to emptyList()))
        assertEquals(setOf(4L, 6L), unknown(f, listOf(1, 4, 6)))
    }

    @Test
    fun aBotOnlyAsks() = runBlocking {
        val f = Fake(setOf(1), mapOf(0 to listOf(setOf(2L))))
        assertEquals(setOf(2L), unknown(f, listOf(1, 2), isBot = true))
        assertTrue(f.loaded.isEmpty(), "a bot has no chat lists to load")
    }

    @Test
    fun atMostThirtyPagesPerList() = runBlocking {
        var calls = 0
        val done = loadChatListsUntil({ calls++; true }) { false }
        assertFalse(done)
        assertEquals(60, calls)
    }
}
