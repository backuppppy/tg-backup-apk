package org.tgbackup.export

import org.tgbackup.export.data.*
import org.tgbackup.export.output.*
import org.tgbackup.mtproto.tl.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The chat history is read with an empty messages.search (see requestChatMessages), whose
 * answer carries service messages next to regular ones. They must reach the export the way
 * Telegram Desktop writes them: a service line in messages.html, "type": "service" in result.json.
 */
class ServiceMessageExportTest {
    private val noThumbs = object : ImageThumbs {
        override fun size(path: String): Pair<Int, Int>? = null
        override fun scaleAndSave(path: String, width: Int, height: Int, target: String, format: String?, quality: Int) = false
    }

    private fun searchAnswer(): MTPmessages_Messages {
        val answer = MTPDmessages_channelMessages(
            vpts = 1,
            vcount = 2,
            // The server sends the newest message first.
            vmessages = listOf(
                MTPDmessageService(
                    vid = 11,
                    vfrom_id = MTPDpeerUser(777),
                    vpeer_id = MTPDpeerChannel(123),
                    vreply_to = MTPDmessageReplyHeader(vreply_to_msg_id = 10),
                    vdate = 1_700_000_200,
                    vaction = MTPDmessageActionPinMessage,
                ),
                MTPDmessage(
                    vid = 10,
                    vfrom_id = MTPDpeerUser(777),
                    vpeer_id = MTPDpeerChannel(123),
                    vdate = 1_700_000_100,
                    vmessage = "hello",
                ),
            ),
            vtopics = emptyList(),
            vchats = listOf(MTPDchannel(vid = 123, vtitle = "Group", vphoto = MTPDchatPhotoEmpty, vdate = 1_600_000_000, is_megagroup = true)),
            vusers = listOf(MTPDuser(vid = 777, vfirst_name = "John", vlast_name = "Preston")),
        )
        // Through the wire format, as the answer arrives from the server.
        return TlReader(answer.toBytes()).obj() as MTPmessages_Messages
    }

    @Test
    fun serviceMessageFromTheSearchAnswerReachesTheExport() {
        val slice = MessagesSliceFromAnswer(
            ParseMediaContext(selfPeerId = Peer_.fromUser(1)),
            searchAnswer(),
            "chats/chat_123/",
        )
        assertEquals(listOf(10, 11), slice.list.map { it.id })
        val service = slice.list[1]
        assertSame(ActionPinMessage, service.action.content)
        assertEquals(10, service.replyToMsgId)
        assertEquals(Peer_.fromUser(777), service.fromId)

        val previousZone = ExportTimeZone.zone
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            ExportTimeZone.zone = java.util.TimeZone.getTimeZone("Asia/Jerusalem")
            val settings = Settings()
            settings.path = dir.absolutePath + "/"
            settings.format = Format.HtmlAndJson
            settings.singlePeer = MTPDinputPeerChannel(123, 456)
            settings.types = Settings.Type.AnyChatsMask
            val writer = CreateWriter(settings.format, noThumbs)
            check(writer.start(settings, Environment(), Stats()).isSuccess())
            val dialog = DialogInfo().apply {
                type = DialogInfo.Type.PublicSupergroup
                name = "Group"
                peerId = Peer_.fromChannel(123)
            }
            check(writer.writeDialogsStart(DialogsInfo().apply { chats.add(dialog) }).isSuccess())
            check(writer.writeDialogStart(dialog).isSuccess())
            check(writer.writeDialogSlice(slice).isSuccess())
            check(writer.writeDialogEnd().isSuccess())
            check(writer.writeDialogsEnd().isSuccess())
            check(writer.finish().isSuccess())

            val html = java.io.File(dir, "messages.html").readText()
            assertTrue(html.contains("John Preston pinned "), html)
            assertTrue(html.contains("#go_to_message10\""), html)
            assertTrue(html.contains(">this message</a>"), html)
            assertTrue(html.contains("id=\"message11\""), html)

            val json = java.io.File(dir, "result.json").readText()
            assertTrue(json.contains("\"id\": 11,"), json)
            val pinned = json.substringAfter("\"id\": 11,")
            assertTrue(pinned.contains("\"type\": \"service\""), json)
            assertTrue(pinned.contains("\"actor\": \"John Preston\""), json)
            assertTrue(pinned.contains("\"actor_id\": \"user777\""), json)
            assertTrue(pinned.contains("\"action\": \"pin_message\""), json)
            assertTrue(pinned.contains("\"message_id\": 10"), json)
        } finally {
            ExportTimeZone.zone = previousZone
            dir.deleteRecursively()
        }
    }
}
