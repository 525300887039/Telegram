package org.telegram.ui.expressive

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.telegram.messenger.MediaDataController
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC

/** How long anybody waits for a link. What comes later would open when they are somewhere else already. */
private const val LINK_PATIENCE_MS = 12_000L

/** What [ask] brings, or an error that says in words why it does not. */
internal suspend fun <T> inTime(failed: String, ask: suspend () -> T): T = try {
    withTimeout(LINK_PATIENCE_MS) { ask() }
} catch (_: TimeoutCancellationException) {
    error("$failed。网络不好，请稍后重试。")
} catch (gone: CancellationException) {
    throw gone
} catch (failure: Exception) {
    error(failureText(failure, failed))
}

/** Finds out where a link leads, while the page stays as it is. The next one takes the place of one that is still on its way. */
@Stable
internal class LinkLookup(private val scope: CoroutineScope, private val say: (String) -> Unit) {
    private var job by mutableStateOf<Job?>(null)
    val busy: Boolean get() = job != null

    fun cancel() {
        job?.cancel()
        job = null
    }

    fun <T> start(failed: String, find: suspend () -> T, open: (T) -> Unit) {
        cancel()
        val next = scope.launch(start = CoroutineStart.LAZY) {
            try {
                open(inTime(failed, find))
            } catch (failure: IllegalStateException) {
                if (failure is CancellationException) throw failure
                say(failure.message ?: failed)
            }
        }
        job = next
        next.invokeOnCompletion { if (job === next) job = null }
        next.start()
    }
}

/** Where an invitation leads. Whoever closes the window gives up on what was asked for. */
@Composable
internal fun InviteDialog(account: DialogAccount, invite: ExpressiveInvitePreview, onJoined: (ChatSelection?) -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember(invite) { mutableStateOf(false) }
    var failure by remember(invite) { mutableStateOf<String?>(null) }
    AskDialog(
        invite.title, if (invite.requestNeeded) "申请加入" else "加入", enabled = !busy, onDismiss = onDismiss,
        onAction = {
            busy = true
            failure = null
            scope.launch {
                try {
                    onJoined(inTime("没有加入成功") { joinOrAsk(account, invite.hash) })
                } catch (failed: IllegalStateException) {
                    if (failed is CancellationException) throw failed
                    failure = failed.message
                } finally { busy = false }
            }
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${if (invite.isChannel && invite.isBroadcast) "频道" else "群组"} · ${invite.participantsCount} 位成员")
            if (invite.about.isNotBlank()) Text(invite.about)
            if (invite.requestNeeded) Text("管理员同意后才能加入。")
            failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            BusyLine(busy)
        }
    }
}

/** Null if somebody has to agree first. */
private suspend fun joinOrAsk(account: DialogAccount, hash: String): ChatSelection? = try {
    importExpressiveInvite(account, hash)
} catch (failure: ExpressiveRpcException) {
    if ("INVITE_REQUEST_SENT" in failure.message.orEmpty()) null else throw failure
}

/**
 * P2-B5: t.me/addstickers/<name> and t.me/addemoji/<name> preview with one-tap install / remove.
 */
@Composable
internal fun StickerSetLinkDialog(
    accountSlot: Int,
    shortName: String,
    emoji: Boolean,
    onDismiss: () -> Unit,
    /** P2-B5: open by the set referenced from a sticker message (id + access hash). */
    inputOverride: TLRPC.InputStickerSet? = null
) {
    val scope = rememberCoroutineScope()
    val overrideKey = when (inputOverride) {
        is TLRPC.TL_inputStickerSetID -> "id:${inputOverride.id}"
        is TLRPC.TL_inputStickerSetShortName -> "sn:${inputOverride.short_name}"
        else -> ""
    }
    var set by remember(shortName, overrideKey) { mutableStateOf<TLRPC.TL_messages_stickerSet?>(null) }
    var error by remember(shortName, overrideKey) { mutableStateOf<String?>(null) }
    var busy by remember(shortName, overrideKey) { mutableStateOf(false) }
    var installed by remember(shortName, overrideKey) { mutableStateOf(false) }
    val input = remember(shortName, overrideKey) { inputOverride ?: TLRPC.TL_inputStickerSetShortName().apply { short_name = shortName } }
    LaunchedEffect(shortName, overrideKey) {
        runCatching {
            sendExpressiveRpc(accountSlot, TLRPC.TL_messages_getStickerSet().apply { stickerset = input; hash = 0 }) as? TLRPC.TL_messages_stickerSet
                ?: error("贴纸包不存在或已被删除。")
        }.onSuccess {
            set = it
            installed = MediaDataController.getInstance(accountSlot).isStickerPackInstalled(it.set.id)
        }.onFailure { error = failureText(it, "无法加载贴纸包") }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text(set?.set?.title ?: if (emoji) "表情包" else "贴纸包", fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val loaded = set
                when {
                    error != null -> Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    loaded == null -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("正在加载…", style = MaterialTheme.typography.bodySmall)
                    }
                    else -> {
                        Text("${loaded.documents.size} 个${if (emoji || loaded.set.emojis) "自定义表情" else "贴纸"} · @${loaded.set.short_name ?: shortName}", style = MaterialTheme.typography.bodySmall)
                        val emojis = loaded.packs.orEmpty().mapNotNull { it.emoticon?.takeIf { e -> e.isNotBlank() } }.distinct().take(40)
                        if (emojis.isNotEmpty()) Text(emojis.joinToString(" "), style = MaterialTheme.typography.titleMedium)
                        if (installed) Text("已添加到你的贴纸面板。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        },
        confirmButton = {
            val loaded = set
            TextButton(
                enabled = loaded != null && !busy,
                onClick = {
                    val target = loaded ?: return@TextButton
                    busy = true
                    scope.launch {
                        try {
                            if (installed) {
                                sendExpressiveRpc(accountSlot, TLRPC.TL_messages_uninstallStickerSet().apply { stickerset = input })
                            } else {
                                sendExpressiveRpc(accountSlot, TLRPC.TL_messages_installStickerSet().apply { stickerset = input; archived = false })
                            }
                            val type = if (target.set.emojis) MediaDataController.TYPE_EMOJIPACKS else MediaDataController.TYPE_IMAGE
                            MediaDataController.getInstance(accountSlot).loadStickers(type, false, true)
                            installed = !installed
                        } catch (c: CancellationException) {
                            throw c
                        } catch (e: Exception) {
                            error = failureText(e, if (installed) "移除失败" else "添加失败")
                        } finally {
                            busy = false
                        }
                    }
                }
            ) { Text(if (busy) "处理中…" else if (installed) "移除" else "添加") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(Ex.close) } }
    )
}

private const val UNSURE_LOGIN = "没有等到结果，新设备可能已经登录。请到「已登录的设备」里核对。"

/**
 * P2-B1: confirm and accept a desktop / web login whose QR code was just scanned (auth.acceptLoginToken).
 * Only the scanner may open this; a tapped link must not (see ExpressiveIncomingAction.LoginLink).
 */
@Composable
internal fun LoginTokenConfirmDialog(accountSlot: Int, token: ByteArray, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(token) { mutableStateOf(false) }
    var result by remember(token) { mutableStateOf<TLRPC.TL_authorization?>(null) }
    var error by remember(token) { mutableStateOf<String?>(null) }
    /** The device may be logged in even if nobody waited for the answer. */
    fun leave() {
        if (busy) Toast.makeText(context, UNSURE_LOGIN, Toast.LENGTH_LONG).show()
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = ::leave,
        shape = RoundedCornerShape(24.dp),
        title = { Text(if (result != null) "已登录新设备" else "登录电脑版或网页版？", fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val auth = result
                if (auth != null) {
                    Text(listOf(auth.app_name, auth.app_version).filter { !it.isNullOrBlank() }.joinToString(" "), style = MaterialTheme.typography.titleSmall)
                    Text(listOf(auth.device_model, auth.platform, auth.system_version).filter { !it.isNullOrBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                    Text(listOf(auth.country, auth.region, auth.ip).filter { !it.isNullOrBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                } else {
                    Text("确认后该设备将登录你的 Telegram 账号，可读取全部消息。仅在你本人扫描了自己电脑上的二维码时才确认。", style = MaterialTheme.typography.bodySmall)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            if (result != null) {
                TextButton(onClick = onDismiss) { Text(Ex.done) }
            } else {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                result = withTimeout(LINK_PATIENCE_MS) { sendExpressiveRpc(accountSlot, TLRPC.TL_auth_acceptLoginToken().apply { this.token = token }) } as? TLRPC.TL_authorization
                                    ?: error("服务器返回格式异常。")
                                NotificationCenter.getInstance(accountSlot).postNotificationName(NotificationCenter.newSessionReceived)
                            } catch (_: TimeoutCancellationException) {
                                error = UNSURE_LOGIN
                            } catch (c: CancellationException) {
                                throw c
                            } catch (e: Exception) {
                                error = if (e is ExpressiveRpcException) formatExpressiveRpcError(e, "没有登录成功，二维码可能已过期，请刷新后重新扫描") else failureText(e, "没有登录成功")
                            } finally {
                                busy = false
                            }
                        }
                    }
                ) { Text(if (busy) "正在登录…" else "登录") }
            }
        },
        dismissButton = { if (result == null) TextButton(onClick = ::leave) { Text(Ex.cancel) } }
    )
}
