package org.telegram.ui.expressive

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account

internal fun encodeBase64UrlNoPadding(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    val out = StringBuilder((bytes.size + 2) / 3 * 4)
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i++].toInt() and 0xFF
        val hasB1 = i < bytes.size
        val b1 = if (hasB1) bytes[i++].toInt() and 0xFF else 0
        val hasB2 = i < bytes.size
        val b2 = if (hasB2) bytes[i++].toInt() and 0xFF else 0
        out.append(alphabet[b0 ushr 2])
        out.append(alphabet[((b0 and 0x03) shl 4) or (b1 ushr 4)])
        if (hasB1) out.append(alphabet[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
        if (hasB2) out.append(alphabet[b2 and 0x3F])
    }
    return out.toString()
}

internal fun encodeQrLoginUrl(token: ByteArray): String =
    "tg://login?token=${encodeBase64UrlNoPadding(token)}"

private fun renderQrBitmap(url: String, sizePx: Int = 512): ImageBitmap =
    TelegramQRCodeWriter.encodeBitmap(url, sizePx).asImageBitmap()

@Composable
internal fun ExpressiveQrAuthPanel(
    accountSlot: Int,
    onAuthenticated: (Int) -> Unit,
    onRequire2faPassword: (TL_account.Password) -> Unit
) {
    var qrImage by remember(accountSlot) { mutableStateOf<ImageBitmap?>(null) }
    var lastToken by remember(accountSlot) { mutableStateOf<ByteArray?>(null) }
    var statusText by remember(accountSlot) { mutableStateOf("正在生成登录二维码…") }
    var errorText by remember(accountSlot) { mutableStateOf<String?>(null) }
    var refreshNonce by remember(accountSlot) { mutableIntStateOf(0) }

    LaunchedEffect(accountSlot, refreshNonce) {
        ConnectionsManager.getInstance(accountSlot).cleanup(false)
        errorText = null
        val exceptIds = ArrayList<Long>()
        for (slot in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            if (slot != accountSlot) {
                UserConfig.getInstance(slot).currentUser?.id?.takeIf { it > 0L }?.let { exceptIds.add(it) }
            }
        }
        while (isActive) {
            try {
                val req = TLRPC.TL_auth_exportLoginToken().apply {
                    api_id = BuildVars.APP_ID
                    api_hash = BuildVars.APP_HASH
                    except_ids.addAll(exceptIds)
                }
                val res = sendAuthRpc(accountSlot, req)
                when (res) {
                    is TLRPC.TL_auth_loginToken -> {
                        val tokenBytes = res.token ?: ByteArray(0)
                        if (tokenBytes.isNotEmpty() && !tokenBytes.contentEquals(lastToken)) {
                            lastToken = tokenBytes
                            val loginUrl = encodeQrLoginUrl(tokenBytes)
                            qrImage = withContext(Dispatchers.Default) { renderQrBitmap(loginUrl) }
                        }
                        statusText = "请使用手机端 Telegram「设置 -> 设备 -> 关联桌面设备」扫描此二维码"
                        errorText = null
                    }
                    is TLRPC.TL_auth_loginTokenMigrateTo -> {
                        ConnectionsManager.native_moveDatacenter(accountSlot, res.dc_id)
                        val imported = sendAuthRpc(
                            accountSlot,
                            TLRPC.TL_auth_importLoginToken().apply { token = res.token }
                        )
                        if (imported is TLRPC.TL_auth_loginTokenSuccess &&
                            imported.authorization is TLRPC.TL_auth_authorization
                        ) {
                            activateExpressiveAccount(accountSlot, imported.authorization as TLRPC.TL_auth_authorization)
                            onAuthenticated(accountSlot)
                            return@LaunchedEffect
                        }
                    }
                    is TLRPC.TL_auth_loginTokenSuccess -> {
                        if (res.authorization is TLRPC.TL_auth_authorization) {
                            activateExpressiveAccount(accountSlot, res.authorization as TLRPC.TL_auth_authorization)
                            onAuthenticated(accountSlot)
                            return@LaunchedEffect
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (err: Exception) {
                val raw = (err as? AuthRpcException)?.rpcText.orEmpty()
                if (raw.contains("SESSION_PASSWORD_NEEDED")) {
                    val pwd = runCatching {
                        sendAuthRpc(accountSlot, TL_account.getPassword()) as TL_account.Password
                    }.getOrNull()
                    if (pwd != null) {
                        onRequire2faPassword(pwd)
                        return@LaunchedEffect
                    }
                }
                errorText = formatAuthError(err)
            }
            delay(2500L)
        }
    }

    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            Modifier
                .size(220.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Color.White),
            contentAlignment = Alignment.Center
        ) {
            if (qrImage != null) {
                Image(
                    bitmap = qrImage!!,
                    contentDescription = "Telegram 登录二维码",
                    modifier = Modifier.fillMaxSize().padding(10.dp),
                    contentScale = ContentScale.Fit
                )
            } else {
                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp)
            }
        }
        Text(
            statusText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        errorText?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
        }
        FilledTonalButton(
            onClick = {
                lastToken = null
                qrImage = null
                refreshNonce++
            },
            shape = RoundedCornerShape(16.dp)
        ) { Text("刷新二维码") }
    }
}
