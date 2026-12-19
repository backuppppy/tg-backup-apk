package org.tgbackup.app.engine

/**
 * Send errors that mean the sender has no right to write in the target: Telegram's codes (as TDLib passes them on and
 * as the export session's RpcError carries them) and TDLib's own texts for a chat it already knows it cannot post in.
 */
private val NO_WRITE_RIGHT = listOf(
    "CHAT_WRITE_FORBIDDEN",
    "CHAT_ADMIN_REQUIRED",
    "CHAT_GUEST_SEND_FORBIDDEN",
    "USER_BANNED_IN_CHANNEL",
    "CHANNEL_PUBLIC_GROUP_NA",
    // The sender was removed from the target (or it became private to it): it cannot write there any more.
    "CHANNEL_PRIVATE",
    "Have no rights to send",
    "Have no write access to the chat",
    "Not enough rights",
    "need administrator rights",
)

/** CHAT_SEND_MEDIA_FORBIDDEN, CHAT_SEND_PLAIN_FORBIDDEN, CHAT_SEND_PHOTOS_FORBIDDEN, … */
private val CHAT_SEND_FORBIDDEN = Regex("CHAT_SEND_[A-Z_]*FORBIDDEN", RegexOption.IGNORE_CASE)

/** Whether a send failed because the sender may not write in the target (a FloodWait, network or caption error is not). */
fun isNoWriteRight(error: String): Boolean =
    NO_WRITE_RIGHT.any { error.contains(it, ignoreCase = true) } || CHAT_SEND_FORBIDDEN.containsMatchIn(error)

/** A sender of the job cannot write in the target: the run stops with [reason] and does not restart by itself. */
class SenderCannotPost(val senderName: String, val isBot: Boolean) : Exception(reasonFor(senderName, isBot)) {
    val reason: String get() = reasonFor(senderName, isBot)

    private companion object {
        fun reasonFor(name: String, isBot: Boolean) =
            if (isBot) "הבוט $name לא יכול לכתוב ביעד" else "החשבון $name לא יכול לכתוב ביעד"
    }
}

/**
 * No bot of a bots-only job found the source and the target and saw a message in the source: the run stops with
 * [reason] and does not restart.
 */
class NoSenderSeesSource : Exception(REASON) {
    val reason: String get() = REASON

    private companion object {
        const val REASON = "אף בוט לא רואה את המקור או את היעד"
    }
}

private val INVITE_LINK = Regex("""(t\.me|telegram\.me|telegram\.dog)/(\+|joinchat/)""", RegexOption.IGNORE_CASE)

/** Whether [raw] (a job's source or target as typed) is an invite link (t.me/+… or t.me/joinchat/…). */
fun isInviteLink(raw: String): Boolean = INVITE_LINK.containsMatchIn(raw)

/**
 * The end of a bot's "cannot find the source or the target" line: a bot cannot join by an invite link, so when either
 * one is such a link the line says what a bot needs instead. Empty otherwise.
 */
fun inviteLinkHint(source: String, target: String): String =
    if (isInviteLink(source) || isInviteLink(target)) " — בוט צריך מספר ערוץ או @username, לא קישור הזמנה" else ""

/**
 * Whether a send was refused because TDLib does not know the target chat (400 "Chat not found"), e.g. right after its
 * message database was reset. Not a failure of the message: the run restarts and finds the chat again.
 */
fun isChatNotKnown(code: Int, message: String): Boolean = code == 400 && message.contains("Chat not found", ignoreCase = true)

/** A send of [senderName] answered "Chat not found": the run restarts (the error path), the message is neither failed nor skipped. */
class ChatNotKnown(val senderName: String) : Exception("החשבון $senderName לא מכיר את היעד (Chat not found) — מאתר מחדש")
