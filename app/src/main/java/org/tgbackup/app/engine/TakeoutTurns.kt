package org.tgbackup.app.engine

/** A message the takeout read marked as restricted (any reason, e.g. copyright): Telegram shows it blocked to a bot. */
fun isBlocked(reasons: List<*>?): Boolean = !reasons.isNullOrEmpty()

/**
 * The sender order of one "בלי הורדה" worker: 0 is the account with the export session, 1..[bots] are the job's bots.
 * Each sender sends [perTurn] messages, then the next one takes over; a resting bot (see [rest]) is skipped. A blocked
 * message always goes through the export session and does not use up the current sender's turn.
 */
class TakeoutTurns(
    private val bots: Int,
    perTurn: Int,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val perTurn = if (perTurn <= 0) 1 else perTurn
    private val restUntil = LongArray(bots + 1)
    private var current = 0
    private var used = 0

    /** Who sends the next message: 0 = the takeout account, k = bot k-1. */
    fun next(blocked: Boolean): Int {
        if (bots == 0 || blocked) return 0
        if (used >= perTurn || resting(current)) {
            do current = (current + 1) % (bots + 1) while (resting(current))
            used = 0
        }
        used++
        return current
    }

    /** Takes sender [bot] (1-based) out of the turns until [untilMs]. */
    fun rest(bot: Int, untilMs: Long) {
        if (bot in 1..bots) restUntil[bot] = untilMs
    }

    private fun resting(sender: Int): Boolean = sender != 0 && now() < restUntil[sender]
}
