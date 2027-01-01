package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.utils.proxy.ProxySettings

class ExpressiveAuthAndProxyTest {
    private val rawRpcTokenPattern = Regex("""\b[A-Z]{2,}(?:_[A-Z0-9]+)+\b""")

    @Test
    fun formatAuthError_translatesApiIdPublishedFloodWithoutBuildJargon() {
        val message = formatAuthError(AuthRpcException(400, "API_ID_PUBLISHED_FLOOD"))
        assertFalse("must not mention local.properties: $message", "local.properties" in message)
        assertFalse("must not mention TELEGRAM_API_ID: $message", "TELEGRAM_API_ID" in message)
        assertFalse("must not mention APP_ID: $message", "APP_ID" in message)
        assertFalse("must not leak raw RPC tokens: $message", rawRpcTokenPattern.containsMatchIn(message))
        assertTrue("must give plain-language guidance: $message", message.isNotBlank())
    }

    @Test
    fun formatAuthError_preservesKnownMappingsAndFloodWait() {
        assertEquals("手机号格式无效，请检查国家区号与号码。", formatAuthError(AuthRpcException(400, "PHONE_NUMBER_INVALID")))
        assertEquals("验证码不正确，请重新输入。", formatAuthError(AuthRpcException(400, "PHONE_CODE_INVALID")))
        assertEquals("验证码已过期，请重新获取。", formatAuthError(AuthRpcException(400, "PHONE_CODE_EXPIRED")))
        assertEquals("验证码已过期，请重新获取。", formatAuthError(AuthRpcException(400, "EMAIL_VERIFY_EXPIRED")))
        assertEquals("两步验证密码错误，请重试。", formatAuthError(AuthRpcException(400, "PASSWORD_HASH_INVALID")))
        assertEquals("这个名字不能使用。", formatAuthError(AuthRpcException(400, "FIRSTNAME_INVALID")))
        assertEquals("操作过于频繁，请 2 分钟后再试。", formatAuthError(AuthRpcException(420, "FLOOD_WAIT_100")))
        assertEquals("网络请求失败，请检查代理或网络连接。", formatAuthError(AuthRpcException(-1, "")))
    }

    @Test
    fun formatAuthError_and_formatExpressiveRpcError_hideUnmappedRpcTokens() {
        val unmappedCodes = listOf("AUTH_RESTART", "INTERNAL_SERVER_ERROR", "CHANNEL_PRIVATE", "RPC_CALL_FAIL")
        for (code in unmappedCodes) {
            val authMsg = formatAuthError(AuthRpcException(500, code))
            assertFalse("auth message leaked $code: $authMsg", code in authMsg)
            assertFalse("auth message leaked raw token: $authMsg", rawRpcTokenPattern.containsMatchIn(authMsg))

            val rpcMsg = formatExpressiveRpcError(ExpressiveRpcException(500, code), "保存失败")
            assertFalse("rpc message leaked $code: $rpcMsg", code in rpcMsg)
            assertFalse("rpc message leaked raw token: $rpcMsg", rawRpcTokenPattern.containsMatchIn(rpcMsg))
            assertEquals("保存失败，请重试。", rpcMsg)

            val guardedMsg = formatExpressiveRpcError(ExpressiveRpcException(500, code), "云端搜索失败，请重试。")
            assertEquals("云端搜索失败，请重试。", guardedMsg)
        }
    }

    @Test
    fun formatExpressiveRpcError_handlesApiIdPublishedFloodAndBlankFallback() {
        val flood = formatExpressiveRpcError(ExpressiveRpcException(400, "API_ID_PUBLISHED_FLOOD"), "操作失败")
        assertFalse("must not mention local.properties: $flood", "local.properties" in flood)
        assertFalse("must not leak raw token: $flood", rawRpcTokenPattern.containsMatchIn(flood))
        assertEquals("保存失败", formatExpressiveRpcError(ExpressiveRpcException(-1, ""), "保存失败"))
    }

    @Test
    fun validateProxyInput_checksServerPortAndMtprotoSecret() {
        assertEquals("请输入服务器地址。", validateProxyInput("", "1080", isMtproto = false, secret = ""))
        assertEquals("请输入服务器地址。", validateProxyInput("   ", "1080", isMtproto = true, secret = "dd00"))
        assertEquals("端口须在 1 至 65535 之间。", validateProxyInput("127.0.0.1", "", isMtproto = false, secret = ""))
        assertEquals("端口须在 1 至 65535 之间。", validateProxyInput("127.0.0.1", "0", isMtproto = false, secret = ""))
        assertEquals("端口须在 1 至 65535 之间。", validateProxyInput("127.0.0.1", "65536", isMtproto = false, secret = ""))
        assertEquals("端口须在 1 至 65535 之间。", validateProxyInput("127.0.0.1", "abc", isMtproto = false, secret = ""))
        assertEquals("MTProto 代理必须填写 Secret 密钥。", validateProxyInput("proxy.example.com", "443", isMtproto = true, secret = "  "))

        assertNull(validateProxyInput("127.0.0.1", "1080", isMtproto = false, secret = ""))
        assertNull(validateProxyInput("proxy.example.com", "443", isMtproto = true, secret = "ee112233"))
    }

    @Test
    fun parseProxyLink_parsesMtprotoAndSocks5Links() {
        val mtproto = parseProxyLink("tg://proxy?server=mt.example.com&port=443&secret=dd0123456789abcdef")
        assertNotNull(mtproto)
        assertEquals("mt.example.com", mtproto!!.host)
        assertEquals("443", mtproto.portText)
        assertTrue(mtproto.isMtproto)
        assertEquals("dd0123456789abcdef", mtproto.secret)
        assertEquals("", mtproto.username)
        assertEquals("", mtproto.password)

        val socks = parseProxyLink("https://t.me/socks?server=127.0.0.1&port=7890&user=alice&pass=p%40ss")
        assertNotNull(socks)
        assertEquals("127.0.0.1", socks!!.host)
        assertEquals("7890", socks.portText)
        assertFalse(socks.isMtproto)
        assertEquals("alice", socks.username)
        assertEquals("p@ss", socks.password)
        assertEquals("", socks.secret)

        assertNull(parseProxyLink("https://example.com/proxy?server=1.2.3.4&port=443"))
        assertNull(parseProxyLink("tg://proxy?port=443"))
    }

    @Test
    fun buildProxySettings_and_newProxyInfo_preserveSocks5AndMtprotoFields() {
        val socks = newProxyInfo("127.0.0.1", 1080, "alice", "secretPass", "")
        assertEquals(ProxySettings.Type.SOCKS5, socks.settings.type)
        assertEquals("127.0.0.1", socks.address)
        assertEquals(1080, socks.port)
        assertEquals("alice", socks.username)
        assertEquals("secretPass", socks.password)
        assertEquals("", socks.secret)

        val mtproto = newProxyInfo("mt.example.com", 443, "ignoredUser", "ignoredPass", "ee112233")
        assertEquals(ProxySettings.Type.MTPROTO, mtproto.settings.type)
        assertEquals("mt.example.com", mtproto.address)
        assertEquals(443, mtproto.port)
        assertEquals("", mtproto.username)
        assertEquals("", mtproto.password)
        assertEquals("ee112233", mtproto.secret)
    }
}
