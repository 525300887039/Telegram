package org.telegram.ui.expressive

import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import java.io.File

internal fun applyActiveProxyPrefs(info: SharedConfig.ProxyInfo?, enabled: Boolean, callsEnabled: Boolean) {
    val prefs = MessagesController.getGlobalMainSettings()
    val editor = prefs.edit()
    if (info != null) {
        SharedConfig.currentProxy = info
        info.settings.toSharedPreferences(editor)
    }
    val allowCalls = callsEnabled && (info?.secret.isNullOrEmpty())
    editor.putBoolean("proxy_enabled", enabled && info != null)
    editor.putBoolean("proxy_enabled_calls", allowCalls)
    editor.apply()
    if (enabled && info != null) {
        ConnectionsManager.setProxySettings(true, info.settings)
    } else {
        ConnectionsManager.setProxySettings(false, org.telegram.utils.proxy.ProxySettings.EMPTY)
    }
    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged)
}

@Composable
internal fun ExpressiveProxySettingsScreen(accountSlot: Int) {
    var revision by remember { mutableIntStateOf(0) }
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<SharedConfig.ProxyInfo?>(null) }
    var deleting by remember { mutableStateOf<SharedConfig.ProxyInfo?>(null) }

    // P2-A6: ignore late ping callbacks and reset local checking state when leaving the proxy page.
    val disposed = remember(accountSlot) { java.util.concurrent.atomic.AtomicBoolean(false) }
    DisposableEffect(accountSlot) {
        onDispose {
            disposed.set(true)
            SharedConfig.proxyList.toList().forEach { info ->
                if (info.checking || info.proxyCheckPingId != 0L) {
                    info.checking = false
                    info.proxyCheckPingId = 0L
                }
            }
        }
    }
    fun pingOne(info: SharedConfig.ProxyInfo) {
        if (info.address.isNullOrBlank()) return
        info.checking = true
        revision++
        info.proxyCheckPingId = ConnectionsManager.getInstance(accountSlot).checkProxy(info.settings) { time ->
            AndroidUtilities.runOnUIThread {
                info.checking = false
                info.proxyCheckPingId = 0L
                if (disposed.get()) return@runOnUIThread
                info.availableCheckTime = SystemClock.elapsedRealtime()
                if (time == -1L) {
                    info.available = false
                    info.ping = 0
                } else {
                    info.available = true
                    info.ping = time
                }
                SharedConfig.saveProxyList()
                revision++
            }
        }
    }

    fun pingAll(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        SharedConfig.proxyList.toList().forEach { info ->
            if (!info.checking && (force || now - info.availableCheckTime >= 2 * 60 * 1000L)) {
                pingOne(info)
            }
        }
    }

    DisposableEffect(accountSlot) {
        SharedConfig.loadProxyList()
        revision++
        pingAll(force = false)
        val global = NotificationCenter.getGlobalInstance()
        val accCenter = NotificationCenter.getInstance(accountSlot)
        val obs = NotificationCenter.NotificationCenterDelegate { _, _, _ -> revision++ }
        global.addObserver(obs, NotificationCenter.proxySettingsChanged)
        accCenter.addObserver(obs, NotificationCenter.didUpdateConnectionState)
        onDispose {
            global.removeObserver(obs, NotificationCenter.proxySettingsChanged)
            accCenter.removeObserver(obs, NotificationCenter.didUpdateConnectionState)
        }
    }

    // The proxies change in place, so that each change is counted.
    val proxies = remember(revision) { SharedConfig.proxyList.toList() }
    val current = remember(revision) { SharedConfig.currentProxy }
    val proxyEnabled = remember(revision) { SharedConfig.isProxyEnabled() }
    val callsEnabled = remember(revision) { MessagesController.getGlobalMainSettings().getBoolean("proxy_enabled_calls", false) }
    val connection = remember(revision) { ConnectionsManager.getInstance(accountSlot).connectionState }
    fun use(info: SharedConfig.ProxyInfo) {
        applyActiveProxyPrefs(info, true, callsEnabled)
        revision++
    }

    SettingsPage({ ChatBarTools { if (proxies.isNotEmpty()) BarButton(ExpressiveIcons.Refresh, ExSettings.pingAll) { pingAll(force = true) } } }) {
        SwitchLine(ExSettings.enableProxy, proxyEnabled) { want ->
            when {
                !want -> { applyActiveProxyPrefs(current, false, false); revision++ }
                current == null && proxies.isEmpty() -> adding = true
                else -> use(current ?: proxies.first())
            }
        }
        if (proxies.isNotEmpty() && current?.secret.isNullOrEmpty()) {
            SwitchLine(ExSettings.useProxyForCalls, callsEnabled && proxyEnabled, about = ExSettings.hidesYourIpAddressFromThe, enabled = proxyEnabled && current != null) { on ->
                applyActiveProxyPrefs(current, true, on)
                revision++
            }
        }
        proxies.forEach { info ->
            key(System.identityHashCode(info)) {
                val used = proxyEnabled && current === info
                ProxyLine(
                    "${info.address}:${info.port}", "${if (info.secret.isNullOrEmpty()) "SOCKS5" else "MTProto"} · ${proxyState(info, used, connection)}", used,
                    onUse = { use(info) }, onCheck = { pingOne(info) }, onEdit = { editing = info }, onDelete = { deleting = info }
                )
            }
        }
        SettingsLine(ExSettings.addProxy, tint = MaterialTheme.colorScheme.primary) { adding = true }
    }

    if (adding || editing != null) ExpressiveProxyEditorDialog(editing, onDismiss = { adding = false; editing = null }) { host, port, username, password, secret, activate ->
        val existing = editing
        if (existing != null) {
            existing.settings = buildProxySettings(host, port, username, password, secret)
            existing.availableCheckTime = 0L
            SharedConfig.saveProxyList()
            if (activate || (SharedConfig.currentProxy === existing && SharedConfig.isProxyEnabled())) applyActiveProxyPrefs(existing, true, callsEnabled)
            pingOne(existing)
        } else {
            val created = SharedConfig.addProxy(newProxyInfo(host, port, username, password, secret))
            if (activate) applyActiveProxyPrefs(created, true, callsEnabled)
            pingOne(created)
        }
        revision++
        adding = false
        editing = null
    }
    deleting?.let { victim ->
        AskDialog(ExSettings.deleteProxy(victim.address, victim.port), Ex.delete, onAction = {
            deleting = null
            SharedConfig.deleteProxy(victim)
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged)
            revision++
        }, onDismiss = { deleting = null }, dangerous = true)
    }
}

private fun proxyState(info: SharedConfig.ProxyInfo, used: Boolean, connection: Int): String {
    val ping = if (info.ping > 0) " · ${info.ping} ms" else ""
    return when {
        used && (connection == ConnectionsManager.ConnectionStateConnected || connection == ConnectionsManager.ConnectionStateUpdating) -> ExSettings.connected(ping)
        used -> ExSettings.connecting
        info.checking -> ExSettings.testing
        info.available -> ExSettings.available(ping)
        info.availableCheckTime > 0L -> ExSettings.unavailable2
        else -> ExSettings.notTested
    }
}

/** A proxy. A tap uses it, and the rest is in its menu. */
@Composable
private fun ProxyLine(address: String, about: String, used: Boolean, onUse: () -> Unit, onCheck: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) = SettingsLine(
    address, about = about, onClick = onUse,
    end = {
        if (used) Icon(ExpressiveIcons.Check, contentDescription = ExSettings.currentlyActive, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Box {
            var open by remember { mutableStateOf(false) }
            BarButton(ExpressiveIcons.MoreVert, ExSettings.actionsFor(address)) { open = true }
            PageMenu(open, { open = false }) {
                DropdownMenuItem({ Text(ExSettings.ping) }, { open = false; onCheck() })
                DropdownMenuItem({ Text(Ex.edit) }, { open = false; onEdit() })
                DropdownMenuItem({ Text(Ex.delete, color = MaterialTheme.colorScheme.error) }, { open = false; onDelete() })
            }
        }
    }
)

@Composable
private fun ExpressiveProxyEditorDialog(
    existing: SharedConfig.ProxyInfo?,
    onDismiss: () -> Unit,
    onSave: (host: String, port: Int, username: String, password: String, secret: String, activate: Boolean) -> Unit
) {
    var isMtproto by rememberSaveable { mutableStateOf(existing?.secret?.isNotEmpty() == true) }
    var host by rememberSaveable { mutableStateOf(existing?.address.orEmpty()) }
    var portText by rememberSaveable { mutableStateOf((existing?.port ?: 1080).toString()) }
    var username by rememberSaveable { mutableStateOf(existing?.username.orEmpty()) }
    var password by rememberSaveable { mutableStateOf(existing?.password.orEmpty()) }
    var secret by rememberSaveable { mutableStateOf(existing?.secret.orEmpty()) }
    var linkPaste by rememberSaveable { mutableStateOf("") }
    var activateOnSave by rememberSaveable { mutableStateOf(existing == null || SharedConfig.currentProxy === existing) }
    var error by remember { mutableStateOf<String?>(null) }
    val changed = linkPaste.isNotEmpty() || host != existing?.address.orEmpty() || portText != (existing?.port ?: 1080).toString() ||
        username != existing?.username.orEmpty() || password != existing?.password.orEmpty() || secret != existing?.secret.orEmpty()
    val leave = askingToLeave(changed, onDismiss)

    @Composable
    fun Field(value: String, label: String, keyboard: KeyboardType = KeyboardType.Text, hidden: Boolean = false, onChange: (String) -> Unit) = OutlinedTextField(
        value, { onChange(it); error = null }, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true, shape = RoundedCornerShape(16.dp),
        keyboardOptions = KeyboardOptions(keyboardType = keyboard), visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None
    )

    /** Fills in the fields from a proxy link as they are shared. */
    fun readLink(raw: String) {
        linkPaste = raw
        val trimmed = raw.trim()
        if (!trimmed.startsWith("tg://") && !trimmed.startsWith("https://t.me/") && !trimmed.startsWith("http://t.me/")) return
        val parsed = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return
        val server = parsed.getQueryParameter("server")?.trim()
        if (server.isNullOrEmpty()) return
        host = server
        parsed.getQueryParameter("port")?.filter(Char::isDigit)?.take(5)?.takeIf { it.isNotEmpty() }?.let { portText = it }
        val linkSecret = parsed.getQueryParameter("secret")?.trim().orEmpty()
        isMtproto = linkSecret.isNotEmpty()
        if (isMtproto) secret = linkSecret
        else {
            username = parsed.getQueryParameter("user").orEmpty()
            password = parsed.getQueryParameter("pass").orEmpty()
        }
    }

    fun save() {
        val port = portText.toIntOrNull()
        error = when {
            host.isBlank() -> ExSettings.enterAServerAddress
            port == null || port !in 1..65535 -> ExSettings.portMustBeBetween1And
            isMtproto && secret.isBlank() -> ExSettings.mtprotoProxyRequiresASecretKey
            else -> null
        }
        if (error == null && port != null) onSave(
            host.trim(), port, if (isMtproto) "" else username.trim(), if (isMtproto) "" else password, if (isMtproto) secret.trim() else "", activateOnSave
        )
    }

    AlertDialog(
        onDismissRequest = leave,
        title = { Text(if (existing == null) ExSettings.addProxy else ExSettings.editProxy) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (existing == null) Field(linkPaste, ExSettings.pasteProxyLinkToAutoFill, onChange = ::readLink)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip("SOCKS5", !isMtproto) { isMtproto = false }
                    ChoiceChip("MTProto", isMtproto) { isMtproto = true }
                }
                Field(host, ExSettings.serverAddress) { host = it.trim() }
                Field(portText, ExSettings.port, KeyboardType.Number) { portText = it.filter(Char::isDigit).take(5) }
                if (isMtproto) Field(secret, ExSettings.secret) { secret = it.trim() }
                else {
                    Field(username, ExSettings.usernameOptional) { username = it }
                    Field(password, ExSettings.passwordOptional, KeyboardType.Password, hidden = true) { password = it }
                }
                SettingsSwitchRow(ExSettings.enableImmediatelyAfterSaving, checked = activateOnSave, onCheckedChange = { activateOnSave = it })
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(::save) { Text(Ex.save) } },
        dismissButton = { TextButton(leave) { Text(Ex.cancel) } }
    )
}

internal enum class CacheBucket(val title: String) {
    Photos(ExChat.photo),
    Videos(ExChat.video),
    Documents(ExSettings.documentsFiles),
    Audio(ExSettings.voiceAudio),
    Stickers(ExSettings.stickersAnimatedCache),
    Other(ExSettings.otherCache)
}

/** Both operations enumerate the same direct files. Subdirectories can contain public albums or private app data. */
private fun cacheDirectories(): Map<CacheBucket, List<File>> {
    fun dirs(vararg types: Int) = types.asList().mapNotNull { FileLoader.checkDirectory(it) }
    val cache = FileLoader.checkDirectory(FileLoader.MEDIA_DIR_CACHE)
    return mapOf(
        CacheBucket.Photos to dirs(FileLoader.MEDIA_DIR_IMAGE),
        CacheBucket.Videos to dirs(FileLoader.MEDIA_DIR_VIDEO),
        CacheBucket.Documents to dirs(FileLoader.MEDIA_DIR_DOCUMENT, FileLoader.MEDIA_DIR_FILES),
        CacheBucket.Audio to dirs(FileLoader.MEDIA_DIR_AUDIO),
        CacheBucket.Stickers to listOfNotNull(cache?.let { File(it, "acache") }),
        CacheBucket.Other to dirs(FileLoader.MEDIA_DIR_CACHE, FileLoader.MEDIA_DIR_STORIES)
    )
}

private fun publicMediaRoots() = listOfNotNull(
    FileLoader.checkDirectory(FileLoader.MEDIA_DIR_IMAGE_PUBLIC), FileLoader.checkDirectory(FileLoader.MEDIA_DIR_VIDEO_PUBLIC)
).mapTo(HashSet()) { it.canonicalFile }

private fun privateCacheRoots(): Set<File> {
    val context = ApplicationLoader.applicationContext
    return (listOf(context.cacheDir) + context.externalCacheDirs.filterNotNull() +
        context.getExternalFilesDirs(null).filterNotNull()).mapTo(HashSet()) { it.canonicalFile }
}

internal class MediaCacheFiles(
    private val directories: Map<CacheBucket, List<File>>, private val roots: Set<File>, private val publicRoots: Set<File>
) {
    private fun visit(bucket: CacheBucket, queued: Set<String>, inUse: (File) -> Boolean, accept: (File) -> Unit) {
        for (dir in directories[bucket].orEmpty()) visitMediaCache(dir, roots, publicRoots, queued, inUse, accept)
    }

    fun sizes() = directories.keys.associateWith { bucket ->
        var bytes = 0L
        visit(bucket, emptySet(), { false }) { bytes += it.length() }
        bytes
    }

    fun candidates(selected: Set<CacheBucket>, queued: Set<String>, inUse: (File) -> Boolean): List<File> = buildList {
        for (bucket in selected) visit(bucket, queued, inUse) { add(it) }
    }

    fun delete(
        batch: List<File>, revision: Long = SendMessagesHelper.mediaPreparationRevision(), inUse: (File) -> Boolean
    ): Int = batch.count { file ->
        !SendMessagesHelper.deleteUnusedMediaCacheFile(file) { candidate ->
            val busy = inUse(candidate)
            check(!SendMessagesHelper.isPreparingMedia() && revision == SendMessagesHelper.mediaPreparationRevision()) {
                ExSettings.mediaIsBeingPreparedOrUploaded
            }
            busy
        }
    }
}

private fun mediaCacheFiles() = MediaCacheFiles(cacheDirectories(), privateCacheRoots(), publicMediaRoots())
internal fun scanCacheBuckets() = mediaCacheFiles().sizes()

/** Called from the settings screen on the main thread. Revalidate the original owner across storage and IO waits. */
internal suspend fun clearCache(selected: Set<CacheBucket>, owner: DialogAccount = DialogAccount.of(UserConfig.selectedAccount)) {
    val slot = owner.slot
    val loader = FileLoader.getInstance(slot)
    val revision = SendMessagesHelper.mediaPreparationRevision()
    fun requireOwner(locked: Boolean) {
        val current = UserConfig.selectedAccount
        val reason = cacheScopeProblem(owner, current, DialogAccount.of(current),
            otherAccount = (0 until UserConfig.MAX_ACCOUNT_COUNT).any { it != slot && UserConfig.getInstance(it).isClientActivated },
            locked = locked)
        check(reason == null) { reason.orEmpty() }
    }
    fun requireScope() {
        requireOwner(appLocked())
        check(!hasActiveOutgoingTransfer(slot)) { ExSettings.mediaIsCurrentlySendingClearCache }
    }
    requireScope()
    val queued = checkNotNull(queuedAttachmentPathsForActiveAccounts()) { ExSettings.couldnTVerifyPendingMediaCache }
    requireScope()
    val (cache, files) = withContext(Dispatchers.IO) {
        val protectedPaths = queued.mapTo(HashSet()) { File(it).canonicalPath }
        val cache = mediaCacheFiles()
        cache to cache.candidates(selected, protectedPaths) { loader.isLoadingFile(it.name) }
    }
    var missed = 0
    for (batch in files.chunked(64)) {
        requireScope()
        withContext(Dispatchers.IO) {
            missed += cache.delete(batch, revision) { file ->
                ensureActive()
                requireOwner(appLocked())
                check(!loader.hasActiveUploads()) { ExSettings.mediaIsBeingPreparedOrUploaded }
                loader.isLoadingFile(file.name)
            }
        }
    }
    requireScope()
    ImageLoader.getInstance().clearMemory()
    ExpressiveBitmapCache.evictAll()
    CustomEmojiDocuments.forgetPictures()
    ChatAutoDownloadCoordinator.clear()
    loader.fileDatabase.clearMissing()
    NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.dialogsNeedReload)
    check(missed == 0) { ExSettings.cacheFilesCouldnTBeCleared(missed) }
}

