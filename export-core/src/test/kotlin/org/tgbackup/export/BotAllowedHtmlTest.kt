package org.tgbackup.export

import org.tgbackup.export.data.*
import org.tgbackup.export.output.*
import org.tgbackup.mtproto.tl.*
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The "bot allowed" service line follows export_output_html.cpp: appId -> opened app, else logged in on domain. */
class BotAllowedHtmlTest {
    private val noThumbs = object : ImageThumbs {
        override fun size(path: String): Pair<Int, Int>? = null
        override fun scaleAndSave(path: String, width: Int, height: Int, target: String, format: String?, quality: Int) = false
    }

    private fun htmlFor(content: ActionBotAllowed): String {
        val answer = MTPDmessages_channelMessages(
            vpts = 1,
            vcount = 1,
            vmessages = listOf(
                MTPDmessageService(
                    vid = 11,
                    vfrom_id = MTPDpeerUser(777),
                    vpeer_id = MTPDpeerChannel(123),
                    vdate = 1_700_000_200,
                    vaction = MTPDmessageActionPinMessage,
                ),
            ),
            vtopics = emptyList(),
            vchats = listOf(MTPDchannel(vid = 123, vtitle = "Group", vphoto = MTPDchatPhotoEmpty, vdate = 1_600_000_000, is_megagroup = true)),
            vusers = listOf(MTPDuser(vid = 777, vfirst_name = "John", vlast_name = "Preston")),
        )
        val parsed = TlReader(answer.toBytes()).obj() as MTPmessages_Messages
        val slice = MessagesSliceFromAnswer(ParseMediaContext(selfPeerId = Peer_.fromUser(1)), parsed, "chats/chat_123/")
        slice.list[0].action.content = content

        val previousZone = ExportTimeZone.zone
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            ExportTimeZone.zone = java.util.TimeZone.getTimeZone("Asia/Jerusalem")
            val settings = Settings()
            settings.path = dir.absolutePath + "/"
            settings.format = Format.Html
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
            return java.io.File(dir, "messages.html").readText()
        } finally {
            ExportTimeZone.zone = previousZone
            dir.deleteRecursively()
        }
    }

    @Test
    fun botAllowedTextLikeTelegramDesktop() {
        val app = htmlFor(ActionBotAllowed().apply { appId = 5; app = "Game" })
        assertTrue(app.contains("when you opened Game"), app)
        val site = htmlFor(ActionBotAllowed().apply { appId = 0; domain = "example.com" })
        assertTrue(site.contains("when you logged in on example.com"), site)
        assertFalse(site.contains("when you opened"), site)
    }
}
