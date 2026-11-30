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
}
