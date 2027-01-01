package org.telegram.ui.expressive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

class SendGuardedRpcTest {

    private class DummyObject : TLObject()

    @Test
    fun returnsResponseMarshalledOnUiThread() = runBlocking {
        val request = DummyObject()
        val expected = DummyObject()
        var uiRuns = 0
        val cancelled = mutableListOf<Int>()

        val result = sendGuardedRpc(
            slot = 0,
            request = request,
            failLabel = "请求失败",
            staleMessage = "账号已切换",
            isValid = { true },
            timeoutMillis = 5_000,
            sendRequest = { sent, cb ->
                assertSame(request, sent)
                cb(expected, null)
                42
            },
            cancelRequest = { cancelled += it },
            runOnUi = { block ->
                uiRuns++
                block()
            }
        )

        assertSame(expected, result)
        assertEquals(1, uiRuns)
        assertTrue(cancelled.isEmpty())
    }

    @Test
    fun nonNullStaleMessageThrowsBeforeSendingWhenInvalidAtEntry() = runBlocking {
        var sent = false
        try {
            sendGuardedRpc(
                slot = 0,
                request = DummyObject(),
                failLabel = "共享媒体加载失败",
                staleMessage = "账号或锁定状态已变化，请重新打开资料页。",
                isValid = { false },
                timeoutMillis = 5_000,
                sendRequest = { _, _ ->
                    sent = true
                    1
                },
                cancelRequest = {},
                runOnUi = { it() }
            )
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("账号或锁定状态已变化，请重新打开资料页。", e.message)
        }
        assertFalse(sent)
    }

    @Test
    fun nullStaleMessageCancelsSilentlyBeforeSendingWhenInvalidAtEntry() = runBlocking {
        var sent = false
        var cancelledSilently = false
        try {
            sendGuardedRpc(
                slot = 0,
                request = DummyObject(),
                failLabel = "评论区加载失败",
                staleMessage = null,
                isValid = { false },
                timeoutMillis = 5_000,
                sendRequest = { _, _ ->
                    sent = true
                    1
                },
                cancelRequest = {},
                runOnUi = { it() }
            )
        } catch (e: CancellationException) {
            assertFalse(e is TimeoutCancellationException)
            cancelledSilently = true
        }
        assertTrue(cancelledSilently)
        assertFalse(sent)
    }

    @Test
    fun invalidationInFlightCancelsSilentlyAndCancelsRequest() = runBlocking {
        var valid = true
        var callback: ((TLObject?, TLRPC.TL_error?) -> Unit)? = null
        val cancelled = mutableListOf<Int>()
        var cancelledSilently = false

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                sendGuardedRpc(
                    slot = 0,
                    request = DummyObject(),
                    failLabel = "云端历史拉取失败",
                    staleMessage = null,
                    isValid = { valid },
                    timeoutMillis = null,
                    sendRequest = { _, cb ->
                        callback = cb
                        77
                    },
                    cancelRequest = { cancelled += it },
                    runOnUi = { it() }
                )
            } catch (e: CancellationException) {
                assertFalse(e is TimeoutCancellationException)
                cancelledSilently = true
                throw e
            }
        }

        valid = false
        callback!!.invoke(DummyObject(), null)
        job.join()

        assertTrue(job.isCancelled)
        assertTrue(cancelledSilently)
        assertEquals(listOf(77), cancelled)
    }

    @Test
    fun defaultFormatErrorFormatsServerTextBlankTextAndNullResponse() = runBlocking {
        val withText = TLRPC.TL_error().apply { text = "CHANNEL_PRIVATE" }
        try {
            sendGuardedRpc(
                slot = 0,
                request = DummyObject(),
                failLabel = "评论区加载失败",
                staleMessage = null,
                isValid = { true },
                timeoutMillis = null,
                sendRequest = { _, cb ->
                    cb(null, withText)
                    1
                },
                cancelRequest = {},
                runOnUi = { it() }
            )
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("评论区加载失败（CHANNEL_PRIVATE），请重试。", e.message)
        }

        val blankText = TLRPC.TL_error().apply { text = "   " }
        try {
            sendGuardedRpc(
                slot = 0,
                request = DummyObject(),
                failLabel = "云端历史拉取失败",
                staleMessage = null,
                isValid = { true },
                timeoutMillis = null,
                sendRequest = { _, cb ->
                    cb(DummyObject(), blankText)
                    2
                },
                cancelRequest = {},
                runOnUi = { it() }
            )
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("云端历史拉取失败，请重试。", e.message)
        }

        try {
            sendGuardedRpc(
                slot = 0,
                request = DummyObject(),
                failLabel = "编辑失败",
                staleMessage = null,
                isValid = { true },
                timeoutMillis = null,
                sendRequest = { _, cb ->
                    cb(null, null)
                    3
                },
                cancelRequest = {},
                runOnUi = { it() }
            )
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("编辑失败，请重试。", e.message)
        }
    }

    @Test
    fun customFormatErrorOverridesDefaultFormattingForErrorAndNullResponse() = runBlocking {
        val fixedMessage = "权限资料加载失败，请检查网络或访问权限后重试。"
        val seenErrors = mutableListOf<TLRPC.TL_error?>()
        val serverError = TLRPC.TL_error().apply { text = "CHAT_ADMIN_REQUIRED" }

        for (err in listOf(serverError, null)) {
            try {
                sendGuardedRpc(
                    slot = 0,
                    request = DummyObject(),
                    staleMessage = null,
                    isValid = { true },
                    timeoutMillis = null,
                    formatError = {
                        seenErrors += it
                        fixedMessage
                    },
                    sendRequest = { _, cb ->
                        cb(null, err)
                        5
                    },
                    cancelRequest = {},
                    runOnUi = { it() }
                )
                fail("Expected IllegalStateException")
            } catch (e: IllegalStateException) {
                assertEquals(fixedMessage, e.message)
            }
        }
        assertEquals(listOf(serverError, null), seenErrors)
    }

    @Test
    fun nonNullTimeoutCancelsInFlightRequestAndThrowsTimeoutCancellationException() = runBlocking {
        val cancelled = mutableListOf<Int>()
        var timedOut = false
        try {
            sendGuardedRpc(
                slot = 0,
                request = DummyObject(),
                failLabel = "评论区加载失败",
                staleMessage = null,
                isValid = { true },
                timeoutMillis = 30L,
                sendRequest = { _, _ -> 99 },
                cancelRequest = { cancelled += it },
                runOnUi = { it() }
            )
        } catch (_: TimeoutCancellationException) {
            timedOut = true
        }
        assertTrue(timedOut)
        assertEquals(listOf(99), cancelled)
    }

    @Test
    fun nullTimeoutDoesNotTimeOutAndCompletesWhenCallbackArrives() = runBlocking {
        val expected = DummyObject()
        var callback: ((TLObject?, TLRPC.TL_error?) -> Unit)? = null
        val cancelled = mutableListOf<Int>()

        val responder = launch {
            delay(60L)
            callback!!.invoke(expected, null)
        }

        val result = sendGuardedRpc(
            slot = 0,
            request = DummyObject(),
            failLabel = "云端历史拉取失败",
            staleMessage = null,
            isValid = { true },
            timeoutMillis = null,
            sendRequest = { _, cb ->
                callback = cb
                105
            },
            cancelRequest = { cancelled += it },
            runOnUi = { it() }
        )

        responder.join()
        assertSame(expected, result)
        assertTrue(cancelled.isEmpty())
    }

    @Test
    fun externalCancellationCancelsRequestAndIgnoresLateCallback() = runBlocking {
        var callback: ((TLObject?, TLRPC.TL_error?) -> Unit)? = null
        val cancelled = mutableListOf<Int>()
        var resumed = false

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            sendGuardedRpc(
                slot = 0,
                request = DummyObject(),
                failLabel = "管理请求失败",
                staleMessage = "账号已切换",
                isValid = { true },
                timeoutMillis = 5_000,
                sendRequest = { _, cb ->
                    callback = cb
                    123
                },
                cancelRequest = { cancelled += it },
                runOnUi = { it() }
            )
            resumed = true
        }

        job.cancel()
        job.join()
        callback!!.invoke(DummyObject(), null)

        assertEquals(listOf(123), cancelled)
        assertFalse(resumed)
    }
}
