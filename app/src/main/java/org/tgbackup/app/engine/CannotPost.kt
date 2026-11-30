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
