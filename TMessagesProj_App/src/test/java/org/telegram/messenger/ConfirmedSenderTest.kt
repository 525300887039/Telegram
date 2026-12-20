package org.telegram.messenger

import org.junit.Assert.*
import org.junit.Test
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

class ConfirmedSenderTest {
    private fun TLObject.bytes(): ByteArray {
        val data = SerializedData()
        return try { serializeToStream(data); data.toByteArray() } finally { data.cleanup() }
    }

    @Test fun reviewedAlbumCanNeverAcquireAnUnconfirmedPrice() {
        val arguments = SendMessageChatArguments.Builder().apply { setRejectPaidMessages(true) }.build()
        for (group in listOf(true, false)) {
            assertTrue(SendMessagesHelperCompat.acceptsPrice(arguments, 0, 0, group, false))
            assertFalse(SendMessagesHelperCompat.acceptsPrice(arguments, 1, 0, group, false))
            assertFalse(SendMessagesHelperCompat.acceptsPrice(arguments, 1, 1, group, false))
            assertFalse(SendMessagesHelperCompat.acceptsPrice(arguments, 0, 1, group, false))
        }
    }

    @Test fun retriesKeepOriginalSenderWithoutChangingNewMessages() {
        val args = SendMessageChatArguments.Builder().apply { setConfirmedSender("0:20:1", 20) }.build()
        val params = hashMapOf("expressive_sender" to "-12")
        assertEquals(-12L, SendMessagesHelperCompat.senderForRequest(SendMessageChatArguments.EMPTY, true, params))
        assertEquals(20L, SendMessagesHelperCompat.senderForRequest(args, false, params))
        params["expressive_sender"] = "malformed"
        assertThrows(NumberFormatException::class.java) { SendMessagesHelperCompat.senderForRequest(args, true, params) }
    }

    @Test fun finalRequestsSerializeTheConfirmedSenderAndLeaveUnrelatedRequestsAlone() {
        val target = TLRPC.TL_inputPeerChannel().apply { channel_id = 100; access_hash = 1 }
        for (identity in listOf(TLRPC.TL_inputPeerSelf(), TLRPC.TL_inputPeerChannel().apply { channel_id = 200; access_hash = 2 })) {
            val requests = listOf(
                TLRPC.TL_messages_sendMessage().apply { peer = target; message = "text" },
                TLRPC.TL_messages_sendMedia().apply { peer = target; message = "caption"; media = TLRPC.TL_inputMediaEmpty() },
                TLRPC.TL_messages_sendMultiMedia().apply { peer = target },
                TLRPC.TL_messages_sendInlineBotResult().apply { peer = target; id = "inline" }
            )
            for (request in requests) {
                val before = request.bytes()
                SendMessagesHelperCompat.applyConfirmedSender(request, null)
                assertArrayEquals(before, request.bytes())
                SendMessagesHelperCompat.applyConfirmedSender(request, identity)
                val bytes = request.bytes()
                assertEquals(before.size + identity.bytes().size, bytes.size)
                assertArrayEquals(identity.bytes(), bytes.copyOfRange(before.size, bytes.size))
                assertTrue(bytes[5].toInt() and 0x20 != 0)
            }
        }
    }
}
