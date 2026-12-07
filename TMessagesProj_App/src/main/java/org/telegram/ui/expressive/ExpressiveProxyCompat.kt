package org.telegram.ui.expressive

import org.telegram.messenger.SharedConfig
import org.telegram.utils.proxy.ProxySettings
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
