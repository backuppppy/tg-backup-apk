package org.tgbackup.app.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CannotPostTest {
    @Test
    fun noWriteRightErrorsAreRecognised() {
        listOf(
            "400: CHAT_WRITE_FORBIDDEN",
            "403 CHAT_WRITE_FORBIDDEN",
            "400 CHANNEL_PRIVATE",
            "400 CHAT_ADMIN_REQUIRED",
            "403 CHAT_SEND_MEDIA_FORBIDDEN",
            "403 CHAT_SEND_PLAIN_FORBIDDEN",
            "403 CHAT_SEND_PHOTOS_FORBIDDEN",
            "403 CHAT_GUEST_SEND_FORBIDDEN",
            "400 USER_BANNED_IN_CHANNEL",
            "400 CHANNEL_PUBLIC_GROUP_NA",
            "403: Have no rights to send a message",
            "400: Have no write access to the chat",
            "Not enough rights to send photos to the chat",
            "Bad Request: need administrator rights in the channel chat",
            "chat_write_forbidden",
        ).forEach { assertTrue(isNoWriteRight(it), it) }
    }

    @Test
    fun otherErrorsAreNot() {
        listOf(
            "420 FLOOD_WAIT_30",
            "Too Many Requests: retry after 30",
            "420 SLOWMODE_WAIT_10",
            "400 MEDIA_CAPTION_TOO_LONG",
            "Message caption is too long",
            "java.net.SocketTimeoutException: Read timed out",
            "Connection reset",
            "account disconnected",
            "send stuck, cancelled",
            "timeout",
            "400 CHAT_FORWARDS_RESTRICTED",
            "",
        ).forEach { assertFalse(isNoWriteRight(it), it) }
    }

    @Test
    fun reasonNamesTheSenderAndItsKind() {
        assertEquals("הבוט Copybot לא יכול לכתוב ביעד", SenderCannotPost("Copybot", isBot = true).reason)
        assertEquals("החשבון דנה לא יכול לכתוב ביעד", SenderCannotPost("דנה", isBot = false).reason)
        assertEquals("החשבון דנה לא יכול לכתוב ביעד", SenderCannotPost("דנה", isBot = false).message)
    }

    @Test
    fun noSenderSeesSourceReason() {
        assertEquals("אף בוט לא רואה את המקור או את היעד", NoSenderSeesSource().reason)
        assertEquals("אף בוט לא רואה את המקור או את היעד", NoSenderSeesSource().message)
    }

    // M4: a bot cannot join by an invite link; its "not found" line says so.
    @Test
    fun inviteLinksAreKnown() {
        assertTrue(isInviteLink("https://t.me/+AbCdEf123"))
        assertTrue(isInviteLink("t.me/joinchat/AbCdEf"))
        assertTrue(isInviteLink("https://telegram.me/+xyz"))
        assertFalse(isInviteLink("@somechannel"))
        assertFalse(isInviteLink("https://t.me/somechannel"))
        assertFalse(isInviteLink("-1001234567890"))
        assertEquals(" — בוט צריך מספר ערוץ או @username, לא קישור הזמנה", inviteLinkHint("https://t.me/+abc", "@x"))
        assertEquals(" — בוט צריך מספר ערוץ או @username, לא קישור הזמנה", inviteLinkHint("@x", "t.me/joinchat/abc"))
        assertEquals("", inviteLinkHint("@x", "-100123"))
    }

    @Test
    fun chatNotFoundIsAChatTdlibDoesNotKnow() {
        assertTrue(isChatNotKnown(400, "Chat not found"))
        assertTrue(isChatNotKnown(400, "chat NOT found"))
        // getChat of a cached chat after a db reset: dropped from the cache and found again; a network error is not.
        assertTrue(isChatNotKnown(400, "Chat not found"))
        assertFalse(isChatNotKnown(500, "Request aborted"))
        assertFalse(isChatNotKnown(-1, "timeout"))
        assertFalse(isChatNotKnown(403, "Chat not found"))
        assertFalse(isChatNotKnown(400, "CHAT_WRITE_FORBIDDEN"))
        assertFalse(isNoWriteRight("Chat not found"), "not a missing right: the run restarts instead of stopping")
        val e = ChatNotKnown("A")
        assertEquals("A", e.senderName)
    }
}
