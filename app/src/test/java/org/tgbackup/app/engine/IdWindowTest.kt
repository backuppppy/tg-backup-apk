package org.tgbackup.app.engine

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IdWindowTest {
    @Test
    fun nextIdsUpToMaxAndLatest() {
        assertEquals(101L..150L, idWindow(after = 100, latest = 1000, max = 50))
        assertEquals(101L..120L, idWindow(after = 100, latest = 120, max = 50))
        assertEquals(1L..1L, idWindow(after = 0, latest = 1, max = 50))
    }

    @Test
    fun caughtUpIsEmpty() {
        assertTrue(idWindow(after = 120, latest = 120, max = 50).isEmpty())
        assertTrue(idWindow(after = 130, latest = 120, max = 50).isEmpty())
    }

    @Test
    fun serverIdsBecomeTdlibIds() {
        assertEquals(listOf(5L shl 20, 6L shl 20), tdlibIds(5L..6L).toList())
    }

    @Test
    fun sliceSizeFollowsTheLimit() {
        assertEquals(25, sliceSize(25))
        assertEquals(40, sliceSize(40))
        assertEquals(25, sliceSize(0))
        assertEquals(100, sliceSize(500))
        assertEquals(25, sliceSize(-3))
        assertEquals(1, sliceSize(1))
    }

    @Test
    fun aSavedWaveKeepsItsSize() {
        assertEquals(25, waveSliceSize(0))
        assertEquals(40, waveSliceSize(40))
    }

    private class FakeReader(private val existing: Set<Long>, private val failOn: Int = -1) {
        val ranges = mutableListOf<LongRange>()
        val read: suspend (LongRange) -> List<Long>? = { r ->
            ranges += r
            if (ranges.size == failOn) null else r.filter { it in existing }
        }
    }

    @Test
    fun scanForwardFindsFirstAfterBigGap() = runBlocking {
        val f = FakeReader(setOf(177506L, 177507L))
        assertEquals(ScanResult.Found(177506), scanForward(0, 268421, f.read))
        assertTrue(f.ranges.size <= 200, "requests: ${f.ranges.size}")
    }

    @Test
    fun scanForwardNeverSkipsALoneMessage() = runBlocking {
        val f = FakeReader(setOf(5000L + 1234))
        assertEquals(ScanResult.Found(6234), scanForward(0, 100000, f.read))
        val covered = f.ranges.flatMap { it.toList() }.toSet()
        for (id in 1L..6234L) assertTrue(id in covered, "id $id was never read")
    }

    @Test
    fun scanForwardNoneUpToLatest() = runBlocking {
        val f = FakeReader(setOf(900L))
        assertEquals(ScanResult.NoneUpTo, scanForward(0, 500, f.read))
        assertTrue(f.ranges.all { it.last <= 500 })
    }

    @Test
    fun scanForwardFailureIsFailed() = runBlocking {
        val f = FakeReader(emptySet(), failOn = 3)
        assertEquals(ScanResult.Failed, scanForward(0, 100000, f.read))
    }

    @Test
    fun probeLatestFindsTop() = runBlocking {
        val f = FakeReader((758273L..1008287L).toSet())
        assertEquals(1008287L, probeLatest(0, f.read))
    }

    @Test
    fun probeLatestStopsAtTopGapAndReturnsHighestSeen() = runBlocking {
        val existing = (1L..1000L).toSet() + (1150L..1160L).toSet()
        val f = FakeReader(existing)
        val r = probeLatest(0, f.read)
        assertTrue(r != null && r >= 1000 && r in existing, "result: $r")
        assertTrue(f.ranges.size <= 60, "requests: ${f.ranges.size}")
    }

    // The live channel: dense 758275..1008287 with holes wider than one window. The old search's binary step landed on
    // the empty window 998301..998400 and stopped at 998249; the newest id is 1008287.
    @Test
    fun probeLatestCrossesAHoleTheSearchLandedIn() = runBlocking {
        val existing = (758275L..1008287L).toSet() - (998250L..998450L).toSet()
        val f = FakeReader(existing)
        assertEquals(1008287L, probeLatest(0, f.read))
        assertTrue(f.ranges.size <= 200, "requests: ${f.ranges.size}")
    }

    // After crossing the first hole, the next round's doubling lands on the empty window 1004950..1005049 of a second
    // hole and its search stops below it: the second hole is crossed too.
    @Test
    fun probeLatestCrossesSeveralHolesNearTheTop() = runBlocking {
        val existing = (758275L..1008287L).toSet() - (998250L..998450L).toSet() - (1004900L..1005100L).toSet()
        val f = FakeReader(existing)
        assertEquals(1008287L, probeLatest(0, f.read))
        assertTrue(f.ranges.any { it.last == 1005049L }, "the second hole was read: ${f.ranges}")
        assertTrue(f.ranges.size <= 200, "requests: ${f.ranges.size}")
    }

    // A sparse channel (a message every 150 ids) looks like holes everywhere: without a budget the probe would read
    // 13,344 windows. It stops at its budget with an id that exists.
    @Test
    fun probeLatestStopsAtItsReadBudget() = runBlocking {
        val existing = (150L..1_000_000L step 150).toSet()
        val f = FakeReader(existing)
        val r = probeLatest(0, f.read)
        assertTrue(f.ranges.size <= 200, "requests: ${f.ranges.size}")
        assertTrue(r != null && r in existing, "result: $r")
    }

    @Test
    fun probeLatestNeverPassesMaxId() = runBlocking {
        val f = FakeReader((1L..1000L).toSet() + (3000L..3010L).toSet())
        assertEquals(1000L, probeLatest(0, f.read, maxId = 2500))
        assertTrue(f.ranges.all { it.last <= 2500 }, "ranges: ${f.ranges}")
    }

    @Test
    fun probeLatestNothingAboveFloor() = runBlocking {
        assertEquals(500L, probeLatest(500, FakeReader(emptySet()).read, maxId = 100_000))
        assertEquals(null, probeLatest(0, FakeReader(emptySet()).read, maxId = 100_000))
    }

    @Test
    fun pickNextAfterAllOlderAsksAgain() {
        assertEquals(null, pickNextAfter(after = 100, latest = 500, ids = listOf(90L, 95L, 100L)))
        assertEquals(null, pickNextAfter(after = 100, latest = 500, ids = emptyList()))
    }

    @Test
    fun pickNextAfterPastLatestIsNoneUpTo() {
        assertEquals(ScanResult.NoneUpTo, pickNextAfter(after = 100, latest = 150, ids = listOf(99L, 200L, 210L)))
    }

    @Test
    fun pickNextAfterTakesTheSmallestNewer() {
        assertEquals(ScanResult.Found(120), pickNextAfter(after = 100, latest = 500, ids = listOf(95L, 130L, 120L, 100L)))
        assertEquals(ScanResult.Found(150), pickNextAfter(after = 100, latest = 150, ids = listOf(150L, 160L)))
    }

    @Test
    fun afterEmptyWindowJumps() {
        assertEquals(177505L, afterEmptyWindow(2950, 268421, ScanResult.Found(177506)))
        assertEquals(268421L, afterEmptyWindow(2950, 268421, ScanResult.NoneUpTo))
        assertEquals(2950L, afterEmptyWindow(2950, 268421, ScanResult.Failed))
        assertEquals(2950L, afterEmptyWindow(2950, 268421, ScanResult.Found(2940)))
    }

    @Test
    fun scanForwardReportsEachEmptyWindowUpward() = runBlocking {
        val f = FakeReader(setOf(177506L))
        val seen = mutableListOf<Long>()
        assertEquals(ScanResult.Found(177506), scanForward(2950, 268421, f.read, onWindowEmpty = { seen += it }))
        // Every window but the last (which held the message) was empty and reported at its end, in order.
        assertEquals(f.ranges.dropLast(1).map { it.last }, seen)
        assertTrue(seen.zipWithNext().all { (a, b) -> b > a }, "upward: $seen")
        assertTrue(seen.all { it < 177506 })
        // Adjacent windows: each starts right after the previous report.
        f.ranges.zipWithNext().forEach { (a, b) -> assertEquals(a.last + 1, b.first) }
        assertEquals(2951L, f.ranges.first().first)

        val g = FakeReader(emptySet())
        val upTo = mutableListOf<Long>()
        assertEquals(ScanResult.NoneUpTo, scanForward(0, 500, g.read, onWindowEmpty = { upTo += it }))
        assertEquals(500L, upTo.last())
        assertTrue(upTo.all { it <= 500 })

        val h = FakeReader(emptySet(), failOn = 3)
        val beforeFail = mutableListOf<Long>()
        assertEquals(ScanResult.Failed, scanForward(0, 100000, h.read, onWindowEmpty = { beforeFail += it }))
        assertEquals(h.ranges.take(2).map { it.last }, beforeFail)
    }

    // C1: the history answer of a regular account left out 758273-4 and gave 758275. The jump lands ORDERED_WINDOW ids
    // early, so the next window (read by number) covers the ids the history may have left out.
    @Test
    fun afterEmptyWindowLandsAMarginBeforeTheFoundId() {
        assertEquals(758275L - 1 - 50, afterEmptyWindow(5000, 1_008_287, ScanResult.Found(758275), margin = 50))
        // Never back below the window already read.
        assertEquals(5000L, afterEmptyWindow(5000, 1_008_287, ScanResult.Found(5020), margin = 50))
        // The next window then holds the ids just below the found one.
        val last = afterEmptyWindow(5000, 1_008_287, ScanResult.Found(758275), margin = 50)
        val next = idWindow(last, 1_008_287, 50)
        assertTrue(758273L in next && 758274L in next, "window: $next")
        // Nothing found up to latest: the same margin before latest (future change 29), never below the window.
        assertEquals(1_008_287L - 50, afterEmptyWindow(5000, 1_008_287, ScanResult.NoneUpTo, margin = 50))
        assertEquals(1_008_260L, afterEmptyWindow(1_008_260, 1_008_287, ScanResult.NoneUpTo, margin = 50))
        // Failed: unchanged.
        assertEquals(5000L, afterEmptyWindow(5000, 1_008_287, ScanResult.Failed, margin = 50))
    }

    // I1: a failed read must be told from "read and saw nothing" (a bot leaves only on the second).
    @Test
    fun probeOutcomeTellsAFailedReadFromNothingSeen() = runBlocking {
        val nothing = probeLatestOutcome(0, FakeReader(emptySet()).read, maxId = 100_000)
        assertEquals(Probe(null, false), nothing)
        val failed = probeLatestOutcome(0, FakeReader((1L..1000L).toSet(), failOn = 1).read, maxId = 100_000)
        assertEquals(Probe(null, true), failed)
        // A failure after something was seen still reports the failure, with what was seen.
        val partly = probeLatestOutcome(0, FakeReader((1L..100_000L).toSet(), failOn = 3).read)
        assertTrue(partly.readFailed && partly.latest != null, "probe: $partly")
        // Running out of reads is no failure.
        val sparse = probeLatestOutcome(0, FakeReader((150L..1_000_000L step 150).toSet()).read)
        assertEquals(false, sparse.readFailed)
        assertEquals(probeLatest(0, FakeReader((1L..1000L).toSet()).read), probeLatestOutcome(0, FakeReader((1L..1000L).toSet()).read).latest)
    }

    // I3: only a message that has its server id counts as seen (a pending, scheduled or local one does not).
    @Test
    fun onlyServerMessageIdsCountAsSeen() {
        assertTrue(isServerMessageId(758275L shl 20))
        assertEquals(false, isServerMessageId((758275L shl 20) + 1))
        assertEquals(false, isServerMessageId((758275L shl 20) or 0x40000))
    }
}
