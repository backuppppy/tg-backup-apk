package org.tgbackup.app.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TakeoutTurnsTest {
    @Test
    fun turnsRotateAfterPerTurnMessages() {
        val t = TakeoutTurns(bots = 2, perTurn = 2)
        assertEquals(listOf(0, 0, 1, 1, 2, 2), List(6) { t.next(false) })
    }

    @Test
    fun blockedMessagesAlwaysGoToTheTakeoutAccountAndKeepTheTurn() {
        val t = TakeoutTurns(bots = 1, perTurn = 2)
        assertEquals(0, t.next(false))
        assertEquals(0, t.next(true))
        assertEquals(0, t.next(false))
        assertEquals(1, t.next(false))
        assertEquals(0, t.next(true))
        assertEquals(1, t.next(false))
    }

    @Test
    fun aRestingBotIsSkippedUntilItsTime() {
        var clock = 0L
        val t = TakeoutTurns(bots = 2, perTurn = 1, now = { clock })
        t.rest(1, 1000)
        assertEquals(listOf(0, 2, 0), List(3) { t.next(false) })
        clock = 1000
        assertEquals(listOf(1, 2, 0), List(3) { t.next(false) })
    }

    @Test
    fun noBotsMeansTheTakeoutAccountSendsEverything() {
        val t = TakeoutTurns(bots = 0, perTurn = 3)
        assertEquals(List(7) { 0 }, List(7) { t.next(it % 2 == 0) })
    }

    @Test
    fun isBlockedOnlyForANonEmptyList() {
        assertFalse(isBlocked(null))
        assertFalse(isBlocked(emptyList<Any>()))
        assertTrue(isBlocked(listOf(Any())))
    }
}
