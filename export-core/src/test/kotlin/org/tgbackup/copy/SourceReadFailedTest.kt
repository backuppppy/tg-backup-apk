package org.tgbackup.copy

import org.tgbackup.mtproto.RpcError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class SourceReadFailedTest {
    @Test
    fun keepsTheRpcErrorsTextAndCause() {
        val rpc = RpcError(400, "CHAT_ADMIN_REQUIRED")
        val e = TakeoutCopier.SourceReadFailed(rpc)
        // The runner logs and counts it with the same text a bare RpcError had ("code type").
        assertEquals("400 CHAT_ADMIN_REQUIRED", e.message)
        assertSame(rpc, e.cause)
    }
}
