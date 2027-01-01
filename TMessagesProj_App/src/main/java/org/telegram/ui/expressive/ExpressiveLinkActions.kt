package org.telegram.ui.expressive

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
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
    error(ExCommon.poorConnectionPleaseTryAgainLater(failed))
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
        invite.title, if (invite.requestNeeded) ExCommon.requestToJoin else ExCommon.join, enabled = !busy, onDismiss = onDismiss,
        onAction = {
            busy = true
            failure = null
            scope.launch {
                try {
                    onJoined(inTime(ExCommon.couldnTJoin) { joinOrAsk(account, invite.hash) })
                } catch (failed: IllegalStateException) {
                    if (failed is CancellationException) throw failed
                    failure = failed.message
                } finally { busy = false }
            }
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(ExCommon.members(if (invite.isChannel && invite.isBroadcast) ExSettings.channel else ExSettings.group, invite.participantsCount))
            if (invite.about.isNotBlank()) Text(invite.about)
            if (invite.requestNeeded) Text(ExCommon.adminApprovalIsRequiredToJoin)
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
    val input = remember(shortName, overrideKey) { inputOverride ?: TLRPC.TL_inputStickerSetShortName().apply { short_name = shortName } }
    val data = rememberPageData(input) {
        withTimeout(LINK_PATIENCE_MS) { sendExpressiveRpc(accountSlot, TLRPC.TL_messages_getStickerSet().apply { stickerset = input; hash = 0 }) } as? TLRPC.TL_messages_stickerSet
            ?: error(ExCommon.stickerPackDoesnTExistOr)
    }
    val pack = data.value
    var installed by remember(pack) { mutableStateOf(pack != null && MediaDataController.getInstance(accountSlot).isStickerPackInstalled(pack.set.id)) }
    var busy by remember(input) { mutableStateOf(false) }
    var error by remember(input) { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text(pack?.set?.title ?: if (emoji) ExCommon.stickerPack else ExMedia.stickerPack, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PageContent(data) { loaded ->
                    Text(ExCommon.str(loaded.documents.size, if (emoji || loaded.set.emojis) ExCommon.customEmoji else ExMedia.sticker, loaded.set.short_name ?: shortName), style = MaterialTheme.typography.bodySmall)
                    val emojis = loaded.packs.orEmpty().mapNotNull { it.emoticon?.takeIf { e -> e.isNotBlank() } }.distinct().take(40)
                    if (emojis.isNotEmpty()) Text(emojis.joinToString(" "), style = MaterialTheme.typography.titleMedium)
                    if (installed) Text(ExCommon.addedToYourStickerPanel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = pack != null && !busy,
                onClick = {
                    val target = pack ?: return@TextButton
                    busy = true
                    error = null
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
                            error = failureText(e, if (installed) ExCommon.notRemoved else ExCommon.notAdded)
                        } finally {
                            busy = false
                        }
                    }
                }
            ) { Text(if (busy) ExSettings.processing else if (installed) ExCommon.remove else Ex.add) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(Ex.close) } }
    )
}

private val UNSURE_LOGIN: String get() = ExCommon.noResponseReceivedTheNewDevice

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
        title = { Text(if (result != null) ExCommon.loggedInOnNewDevice else ExCommon.logInOnDesktopOrWeb, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val auth = result
                if (auth != null) {
                    Text(listOf(auth.app_name, auth.app_version).filter { !it.isNullOrBlank() }.joinToString(" "), style = MaterialTheme.typography.titleSmall)
                    Text(listOf(auth.device_model, auth.platform, auth.system_version).filter { !it.isNullOrBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                    Text(listOf(auth.country, auth.region, auth.ip).filter { !it.isNullOrBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                } else {
                    Text(ExCommon.confirmingWillLogThatDeviceInto, style = MaterialTheme.typography.bodySmall)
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
                                    ?: error(ExCommon.unexpectedServerResponseFormat)
                                NotificationCenter.getInstance(accountSlot).postNotificationName(NotificationCenter.newSessionReceived)
                            } catch (_: TimeoutCancellationException) {
                                error = UNSURE_LOGIN
                            } catch (c: CancellationException) {
                                throw c
                            } catch (e: Exception) {
                                error = if (e is ExpressiveRpcException) formatExpressiveRpcError(e, ExCommon.loginFailedQrCodeMayHave) else failureText(e, ExCommon.loginFailed)
                            } finally {
                                busy = false
                            }
                        }
                    }
                ) { Text(if (busy) ExCommon.loggingIn else ExAuth.logIn) }
            }
        },
        dismissButton = { if (result == null) TextButton(onClick = ::leave) { Text(Ex.cancel) } }
    )
}
