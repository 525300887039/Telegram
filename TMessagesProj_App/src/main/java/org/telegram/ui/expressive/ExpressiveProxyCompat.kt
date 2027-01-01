package org.telegram.ui.expressive

import org.telegram.messenger.SharedConfig
import org.telegram.utils.proxy.ProxySettings
import java.net.URI
import java.net.URLDecoder
import java.util.Collections
import java.util.WeakHashMap

/*
 * Upstream 13.x keeps a proxy as an immutable [ProxySettings] inside [SharedConfig.ProxyInfo]
 * (with an explicit SOCKS5 / MTProto / Web type). The Expressive screens were written against the
 * old flat fields; these read-only views and factories keep them on the new model.
 */

internal val SharedConfig.ProxyInfo.address: String get() = settings.address
internal val SharedConfig.ProxyInfo.port: Int get() = settings.port
internal val SharedConfig.ProxyInfo.username: String get() = settings.user
internal val SharedConfig.ProxyInfo.password: String get() = settings.password
internal val SharedConfig.ProxyInfo.secret: String get() = settings.secret

private val proxyCheckPingIds: MutableMap<SharedConfig.ProxyInfo, Long> =
    Collections.synchronizedMap(WeakHashMap())

/** Request id of a running [org.telegram.tgnet.ConnectionsManager.checkProxy], 0 when none (UI-side bookkeeping). */
internal var SharedConfig.ProxyInfo.proxyCheckPingId: Long
    get() = proxyCheckPingIds[this] ?: 0L
    set(value) {
        if (value == 0L) proxyCheckPingIds.remove(this) else proxyCheckPingIds[this] = value
    }

/** SOCKS5 without a secret, MTProto with one (as the pre-13.x flat fields were interpreted). */
internal fun buildProxySettings(
    address: String?,
    port: Int,
    user: String?,
    password: String?,
    secret: String?
): ProxySettings = ProxySettings.builder()
    .setType(if (secret.isNullOrEmpty()) ProxySettings.Type.SOCKS5 else ProxySettings.Type.MTPROTO)
    .setAddress(address.orEmpty())
    .setPort(port)
    .setUser(user.orEmpty())
    .setPassword(password.orEmpty())
    .setSecret(secret.orEmpty())
    .build()

internal fun newProxyInfo(
    address: String?,
    port: Int,
    user: String?,
    password: String?,
    secret: String?
): SharedConfig.ProxyInfo = SharedConfig.ProxyInfo(buildProxySettings(address, port, user, password, secret))

/** Validates proxy editor inputs, returning a plain-language Chinese error or null when valid. */
internal fun validateProxyInput(
    host: String,
    portText: String,
    isMtproto: Boolean,
    secret: String
): String? {
    val port = portText.toIntOrNull()
    return when {
        host.isBlank() -> "请输入服务器地址。"
        port == null || port !in 1..65535 -> "端口须在 1 至 65535 之间。"
        isMtproto && secret.isBlank() -> "MTProto 代理必须填写 Secret 密钥。"
        else -> null
    }
}

internal data class ParsedProxyLink(
    val host: String,
    val portText: String?,
    val isMtproto: Boolean,
    val username: String = "",
    val password: String = "",
    val secret: String = ""
)

/** Parses a shared `tg://` or `t.me` proxy link into editor fields, or null if not a supported proxy link. */
internal fun parseProxyLink(raw: String): ParsedProxyLink? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("tg://", ignoreCase = true) &&
        !trimmed.startsWith("https://t.me/", ignoreCase = true) &&
        !trimmed.startsWith("http://t.me/", ignoreCase = true)
    ) return null
    val query = runCatching { URI(trimmed).rawQuery }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
    val params = LinkedHashMap<String, String>()
    for (pair in query.split('&')) {
        if (pair.isEmpty()) continue
        val idx = pair.indexOf('=')
        val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
        val rawVal = if (idx >= 0) pair.substring(idx + 1) else ""
        val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
        val value = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
        params[key] = value
    }
    val server = params["server"]?.trim().orEmpty()
    if (server.isEmpty()) return null
    val portText = params["port"]?.filter(Char::isDigit)?.take(5)?.takeIf { it.isNotEmpty() }
    val linkSecret = params["secret"]?.trim().orEmpty()
    val isMtproto = linkSecret.isNotEmpty()
    return ParsedProxyLink(
        host = server,
        portText = portText,
        isMtproto = isMtproto,
        username = if (isMtproto) "" else params["user"].orEmpty(),
        password = if (isMtproto) "" else params["pass"].orEmpty(),
        secret = if (isMtproto) linkSecret else ""
    )
}
