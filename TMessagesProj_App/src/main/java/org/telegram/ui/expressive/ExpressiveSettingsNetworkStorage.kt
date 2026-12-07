package org.telegram.ui.expressive

import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import java.io.File

internal fun applyActiveProxyPrefs(info: SharedConfig.ProxyInfo?, enabled: Boolean, callsEnabled: Boolean) {
    val prefs = MessagesController.getGlobalMainSettings()
    val editor = prefs.edit()
    if (info != null) {
        SharedConfig.currentProxy = info
        editor.putString("proxy_ip", info.address.orEmpty())
        editor.putInt("proxy_port", info.port)
        editor.putString("proxy_user", info.username.orEmpty())
        editor.putString("proxy_pass", info.password.orEmpty())
        editor.putString("proxy_secret", info.secret.orEmpty())
    }
    val allowCalls = callsEnabled && (info?.secret.isNullOrEmpty())
    editor.putBoolean("proxy_enabled", enabled && info != null)
    editor.putBoolean("proxy_enabled_calls", allowCalls)
    editor.apply()
    if (enabled && info != null) {
        ConnectionsManager.setProxySettings(true, info.address, info.port, info.username, info.password, info.secret)
    } else {
        ConnectionsManager.setProxySettings(false, "", 0, "", "", "")
    }
    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged)
}

@Composable
internal fun ExpressiveProxySettingsScreen(accountSlot: Int) {
    var revision by remember { mutableIntStateOf(0) }
    var editingTarget by remember { mutableStateOf<Pair<Boolean, SharedConfig.ProxyInfo?>?>(null) }
    var deleteCandidate by remember { mutableStateOf<SharedConfig.ProxyInfo?>(null) }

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
        info.proxyCheckPingId = ConnectionsManager.getInstance(accountSlot).checkProxy(
            info.address,
            info.port,
            info.username.orEmpty(),
            info.password.orEmpty(),
            info.secret.orEmpty()
        ) { time ->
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

    val proxies = remember(revision) { SharedConfig.proxyList.toList() }
    val current = remember(revision) { SharedConfig.currentProxy }
    val proxyEnabled = remember(revision) { SharedConfig.isProxyEnabled() }
    val callsEnabled = remember(revision) {
        MessagesController.getGlobalMainSettings().getBoolean("proxy_enabled_calls", false)
    }
    val connState = remember(revision) { ConnectionsManager.getInstance(accountSlot).connectionState }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item("proxy-master") {
            SettingsCard("代理连接") {
                SettingsSwitchRow(
                    title = "启用代理",
                    subtitle = current?.let { "${it.address}:${it.port}" } ?: "暂无已选代理，请先添加或选择代理",
                    checked = proxyEnabled,
                    onCheckedChange = { want ->
                        if (want) {
                            val target = current ?: proxies.firstOrNull()
                            if (target != null) {
                                applyActiveProxyPrefs(target, true, callsEnabled)
                                revision++
                            } else {
                                editingTarget = true to null
                            }
                        } else {
                            applyActiveProxyPrefs(current, false, false)
                            revision++
                        }
                    }
                )
                if (current == null || current.secret.isNullOrEmpty()) {
                    SettingsSwitchRow(
                        title = "通话使用代理",
                        subtitle = "仅对 SOCKS5 代理生效，可隐藏通话对方可见的真实 IP",
                        checked = callsEnabled && proxyEnabled,
                        onCheckedChange = { on ->
                            if (proxyEnabled && current != null) {
                                applyActiveProxyPrefs(current, true, on)
                                revision++
                            }
                        }
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { editingTarget = true to null },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                    ) {
                        Icon(ExpressiveIcons.Add, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("添加代理")
                    }
                    FilledTonalButton(
                        onClick = { pingAll(force = true) },
                        enabled = proxies.isNotEmpty(),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                    ) {
                        Icon(ExpressiveIcons.Refresh, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("全部测速")
                    }
                }
            }
        }

        if (proxies.isEmpty()) {
            item("proxy-empty") {
                SettingsCard("代理列表") {
                    Text(
                        "当前尚未保存任何代理服务器。点击上方「添加代理」可配置 SOCKS5 或 MTProto 代理，或粘贴 t.me/proxy 链接。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(proxies, key = { "${System.identityHashCode(it)}:${it.address}:${it.port}" }) { info ->
                val isCurrent = current === info
                val isMtproto = !info.secret.isNullOrEmpty()
                val statusLabel = when {
                    isCurrent && proxyEnabled -> when (connState) {
                        ConnectionsManager.ConnectionStateConnected,
                        ConnectionsManager.ConnectionStateUpdating -> if (info.ping > 0) "已连接 · ${info.ping} ms" else "已连接"
                        else -> "连接中…"
                    }
                    info.checking -> "检测中…"
                    info.available -> if (info.ping > 0) "可用 · ${info.ping} ms" else "可用"
                    else -> "不可用 / 未测试"
                }
                val statusColor = when {
                    isCurrent && proxyEnabled && (connState == ConnectionsManager.ConnectionStateConnected || connState == ConnectionsManager.ConnectionStateUpdating) -> MaterialTheme.colorScheme.primary
                    info.available -> MaterialTheme.colorScheme.tertiary
                    info.checking -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.error
                }
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = if (isCurrent && proxyEnabled) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f) else MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().clickable {
                        applyActiveProxyPrefs(info, true, callsEnabled)
                        revision++
                    }
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                                    Text(
                                        if (isMtproto) "MTProto" else "SOCKS5",
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                }
                                Text(
                                    "${info.address}:${info.port}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (isCurrent && proxyEnabled) {
                                Icon(ExpressiveIcons.Check, contentDescription = "当前使用", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(statusLabel, style = MaterialTheme.typography.bodySmall, color = statusColor)
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                TextButton(onClick = { pingOne(info) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                                    Text("测速", style = MaterialTheme.typography.labelMedium)
                                }
                                TextButton(onClick = { editingTarget = false to info }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                                    Text("编辑", style = MaterialTheme.typography.labelMedium)
                                }
                                TextButton(onClick = { deleteCandidate = info }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                                    Text("删除", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    editingTarget?.let { (isNew, existing) ->
        ExpressiveProxyEditorDialog(
            existing = if (isNew) null else existing,
            onDismiss = { editingTarget = null },
            onSave = { host, port, username, password, secret, activate ->
                if (existing != null && !isNew) {
                    existing.address = host
                    existing.port = port
                    existing.username = username
                    existing.password = password
                    existing.secret = secret
                    existing.availableCheckTime = 0L
                    SharedConfig.saveProxyList()
                    if (activate || (SharedConfig.currentProxy === existing && SharedConfig.isProxyEnabled())) {
                        applyActiveProxyPrefs(existing, true, callsEnabled)
                    }
                    pingOne(existing)
                } else {
                    val created = SharedConfig.addProxy(SharedConfig.ProxyInfo(host, port, username, password, secret))
                    if (activate) {
                        applyActiveProxyPrefs(created, true, callsEnabled)
                    }
                    pingOne(created)
                }
                revision++
                editingTarget = null
            }
        )
    }

    deleteCandidate?.let { victim ->
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text("删除代理") },
            text = { Text("确认删除代理 ${victim.address}:${victim.port}？") },
            confirmButton = {
                TextButton(onClick = {
                    SharedConfig.deleteProxy(victim)
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged)
                    revision++
                    deleteCandidate = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleteCandidate = null }) { Text(Ex.cancel) }
            }
        )
    }
}

@Composable
private fun ExpressiveProxyEditorDialog(
    existing: SharedConfig.ProxyInfo?,
    onDismiss: () -> Unit,
    onSave: (host: String, port: Int, username: String, password: String, secret: String, activate: Boolean) -> Unit
) {
    var isMtproto by remember { mutableStateOf(existing?.secret?.isNotEmpty() == true) }
    var host by remember { mutableStateOf(existing?.address.orEmpty()) }
    var portText by remember { mutableStateOf((existing?.port ?: 1080).toString()) }
    var username by remember { mutableStateOf(existing?.username.orEmpty()) }
    var password by remember { mutableStateOf(existing?.password.orEmpty()) }
    var secret by remember { mutableStateOf(existing?.secret.orEmpty()) }
    var linkPaste by remember { mutableStateOf("") }
    var activateOnSave by remember { mutableStateOf(existing == null || SharedConfig.currentProxy === existing) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text(if (existing == null) "添加代理" else "编辑代理") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !isMtproto,
                        onClick = { isMtproto = false },
                        label = { Text("SOCKS5") },
                        shape = RoundedCornerShape(14.dp)
                    )
                    FilterChip(
                        selected = isMtproto,
                        onClick = { isMtproto = true },
                        label = { Text("MTProto") },
                        shape = RoundedCornerShape(14.dp)
                    )
                }
                if (existing == null) {
                    OutlinedTextField(
                        value = linkPaste,
                        onValueChange = { raw ->
                            linkPaste = raw
                            val trimmed = raw.trim()
                            if (trimmed.startsWith("tg://") || trimmed.startsWith("https://t.me/") || trimmed.startsWith("http://t.me/")) {
                                val parsed = runCatching { Uri.parse(trimmed) }.getOrNull()
                                val srv = parsed?.getQueryParameter("server")
                                val prt = parsed?.getQueryParameter("port")
                                if (!srv.isNullOrBlank()) {
                                    host = srv.trim()
                                    if (!prt.isNullOrBlank()) portText = prt.filter(Char::isDigit).take(5)
                                    val sec = parsed.getQueryParameter("secret")
                                    if (!sec.isNullOrBlank()) {
                                        isMtproto = true
                                        secret = sec.trim()
                                    } else {
                                        isMtproto = false
                                        username = parsed.getQueryParameter("user").orEmpty()
                                        password = parsed.getQueryParameter("pass").orEmpty()
                                    }
                                    error = null
                                }
                            }
                        },
                        label = { Text("粘贴代理链接快速填充（可选）") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it.trim(); error = null },
                    label = { Text("服务器地址") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter(Char::isDigit).take(5); error = null },
                    label = { Text("端口") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                if (isMtproto) {
                    OutlinedTextField(
                        value = secret,
                        onValueChange = { secret = it.trim(); error = null },
                        label = { Text("Secret 密钥") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("用户名（可选）") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("密码（可选）") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                SettingsSwitchRow(
                    title = "保存后立即启用",
                    subtitle = "",
                    checked = activateOnSave,
                    onCheckedChange = { activateOnSave = it }
                )
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val cleanHost = host.trim()
                val port = portText.toIntOrNull()
                if (cleanHost.isEmpty()) {
                    error = "请输入服务器地址。"
                    return@TextButton
                }
                if (port == null || port !in 1..65535) {
                    error = "端口须在 1 至 65535 之间。"
                    return@TextButton
                }
                if (isMtproto && secret.trim().isEmpty()) {
                    error = "MTProto 代理必须填写 Secret 密钥。"
                    return@TextButton
                }
                onSave(
                    cleanHost,
                    port,
                    if (isMtproto) "" else username.trim(),
                    if (isMtproto) "" else password,
                    if (isMtproto) secret.trim() else "",
                    activateOnSave
                )
            }) { Text(Ex.save) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(Ex.cancel) }
        }
    )
}

private enum class CacheBucket(val title: String) {
    Photos("图片"),
    Videos("视频"),
    Documents("文档与文件"),
    Audio("语音与音频"),
    Stickers("贴纸与动态缓存"),
    Other("其他缓存")
}

private fun isProtectedCacheEntry(file: File): Boolean {
    val n = file.name
    return n == ".nomedia" ||
        n.startsWith("cache4.db") ||
        n.startsWith("tgnet.dat") ||
        n == "expressive-attachments"
}

private fun computeDirSize(dir: File?, excludedChildName: String? = null): Long {
    if (dir == null || !dir.exists()) return 0L
    if (dir.isFile) return if (isProtectedCacheEntry(dir)) 0L else dir.length()
    var sum = 0L
    val children = dir.listFiles() ?: return 0L
    for (child in children) {
        if (isProtectedCacheEntry(child)) continue
        if (excludedChildName != null && child.name == excludedChildName) continue
        sum += if (child.isDirectory) computeDirSize(child, null) else child.length()
    }
    return sum
}

private fun clearDirFiles(dir: File?, excludedChildName: String? = null) {
    if (dir == null || !dir.exists() || !dir.isDirectory) return
    val children = dir.listFiles() ?: return
    for (child in children) {
        if (isProtectedCacheEntry(child)) continue
        if (excludedChildName != null && child.name == excludedChildName) continue
        if (child.isDirectory) {
            clearDirFiles(child, null)
            child.delete()
        } else {
            child.delete()
        }
    }
}

/**
 * P2-A4: MEDIA_DIR_IMAGE_PUBLIC / MEDIA_DIR_VIDEO_PUBLIC are the user's gallery-visible saves; cache
 * cleanup never scans or deletes them.
 */
internal val CLEARABLE_MEDIA_DIR_TYPES: List<Int> = listOf(
    FileLoader.MEDIA_DIR_IMAGE, FileLoader.MEDIA_DIR_VIDEO, FileLoader.MEDIA_DIR_DOCUMENT,
    FileLoader.MEDIA_DIR_FILES, FileLoader.MEDIA_DIR_AUDIO, FileLoader.MEDIA_DIR_CACHE, FileLoader.MEDIA_DIR_STORIES
)

private fun scanCacheBuckets(): Map<CacheBucket, Long> {
    val photos = computeDirSize(FileLoader.checkDirectory(FileLoader.MEDIA_DIR_IMAGE))
    val videos = computeDirSize(FileLoader.checkDirectory(FileLoader.MEDIA_DIR_VIDEO))
    val docs = computeDirSize(FileLoader.checkDirectory(FileLoader.MEDIA_DIR_DOCUMENT)) +
        computeDirSize(FileLoader.checkDirectory(FileLoader.MEDIA_DIR_FILES))
    val audio = computeDirSize(FileLoader.checkDirectory(FileLoader.MEDIA_DIR_AUDIO))
    val cacheRoot = FileLoader.checkDirectory(FileLoader.MEDIA_DIR_CACHE)
    val stickers = computeDirSize(cacheRoot?.let { File(it, "acache") })
    val other = computeDirSize(cacheRoot, excludedChildName = "acache") +
        computeDirSize(FileLoader.checkDirectory(FileLoader.MEDIA_DIR_STORIES))
    return mapOf(
        CacheBucket.Photos to photos,
        CacheBucket.Videos to videos,
        CacheBucket.Documents to docs,
        CacheBucket.Audio to audio,
        CacheBucket.Stickers to stickers,
        CacheBucket.Other to other
    )
}

private fun clearSelectedCacheBuckets(selected: Set<CacheBucket>) {
    val publicDirs = listOfNotNull(
        FileLoader.checkDirectory(FileLoader.MEDIA_DIR_IMAGE_PUBLIC),
        FileLoader.checkDirectory(FileLoader.MEDIA_DIR_VIDEO_PUBLIC)
    ).map { it.absolutePath }
    fun clearPrivate(type: Int) {
        val dir = FileLoader.checkDirectory(type) ?: return
        // The public folders can live under the image/video roots; skip them by name.
        val excluded = publicDirs.firstOrNull { File(it).parentFile?.absolutePath == dir.absolutePath }?.let { File(it).name }
        clearDirFiles(dir, excluded)
    }
    if (CacheBucket.Photos in selected) {
        clearPrivate(FileLoader.MEDIA_DIR_IMAGE)
    }
    if (CacheBucket.Videos in selected) {
        clearPrivate(FileLoader.MEDIA_DIR_VIDEO)
    }
    if (CacheBucket.Documents in selected) {
        clearDirFiles(FileLoader.checkDirectory(FileLoader.MEDIA_DIR_DOCUMENT))
        clearDirFiles(FileLoader.checkDirectory(FileLoader.MEDIA_DIR_FILES))
    }
    if (CacheBucket.Audio in selected) {
        clearDirFiles(FileLoader.checkDirectory(FileLoader.MEDIA_DIR_AUDIO))
    }
    val cacheRoot = FileLoader.checkDirectory(FileLoader.MEDIA_DIR_CACHE)
    if (CacheBucket.Stickers in selected) {
        clearDirFiles(cacheRoot?.let { File(it, "acache") })
    }
    if (CacheBucket.Other in selected) {
        clearDirFiles(cacheRoot, excludedChildName = "acache")
        clearDirFiles(FileLoader.checkDirectory(FileLoader.MEDIA_DIR_STORIES))
    }
}

@Composable
internal fun ExpressiveDataStorageScreen(accountSlot: Int) {
    val scope = rememberCoroutineScope()
    var sizes by remember { mutableStateOf<Map<CacheBucket, Long>>(emptyMap()) }
    var scanning by remember { mutableStateOf(true) }
    var clearing by remember { mutableStateOf(false) }
    var confirmClearOpen by remember { mutableStateOf(false) }
    var confirmResetDownloadOpen by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    val selectedBuckets = remember { mutableStateListOf(*CacheBucket.entries.toTypedArray()) }
    var settingsGen by remember { mutableIntStateOf(0) }

    fun rescan() {
        scanning = true
        scope.launch {
            val scanned = withContext(Dispatchers.IO) { scanCacheBuckets() }
            sizes = scanned
            scanning = false
        }
    }

    LaunchedEffect(Unit) {
        rescan()
    }

    val totalBytes = sizes.values.sum()
    val selectedBytes = selectedBuckets.sumOf { sizes[it] ?: 0L }

    val downloadController = remember(accountSlot, settingsGen) { DownloadController.getInstance(accountSlot) }
    val mobileEnabled = remember(accountSlot, settingsGen) { downloadController.mobilePreset.enabled }
    val wifiEnabled = remember(accountSlot, settingsGen) { downloadController.wifiPreset.enabled }
    val roamingEnabled = remember(accountSlot, settingsGen) { downloadController.roamingPreset.enabled }
    val streamMedia = remember(settingsGen) { SharedConfig.streamMedia }
    val streamAllVideo = remember(settingsGen) { SharedConfig.streamAllVideo }

    fun toggleDownloadPreset(num: Int) {
        val dc = DownloadController.getInstance(accountSlot)
        val p: DownloadController.Preset
        val defP: DownloadController.Preset
        val key: String
        val key2: String
        when (num) {
            0 -> { p = dc.mobilePreset; defP = dc.mediumPreset; key = "mobilePreset"; key2 = "currentMobilePreset" }
            1 -> { p = dc.wifiPreset; defP = dc.highPreset; key = "wifiPreset"; key2 = "currentWifiPreset" }
            else -> { p = dc.roamingPreset; defP = dc.lowPreset; key = "roamingPreset"; key2 = "currentRoamingPreset" }
        }
        val currentlyChecked = p.enabled
        if (!currentlyChecked && !p.isEnabled()) {
            p.set(defP)
            p.enabled = true
        } else {
            p.enabled = !currentlyChecked
        }
        MessagesController.getMainSettings(accountSlot).edit()
            .putString(key, p.toString())
            .putInt(key2, 3)
            .apply()
        dc.checkAutodownloadSettings()
        dc.savePresetToServer(num)
        settingsGen++
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item("storage-cache") {
            SettingsCard("存储与缓存清理") {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            if (scanning) "正在统计缓存…" else "可清理缓存总计 ${AndroidUtilities.formatFileSize(totalBytes)}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "仅清理本地缓存文件，云端聊天记录与本机草稿附件不受影响",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = { if (!scanning && !clearing) rescan() }) {
                        Icon(ExpressiveIcons.Refresh, contentDescription = "重新扫描", modifier = Modifier.size(20.dp))
                    }
                }
                if (scanning || clearing) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                CacheBucket.entries.forEach { bucket ->
                    val bytes = sizes[bucket] ?: 0L
                    val checked = selectedBuckets.contains(bucket)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !clearing) {
                                if (checked) selectedBuckets.remove(bucket) else selectedBuckets.add(bucket)
                            }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Checkbox(
                            checked = checked,
                            enabled = !clearing,
                            onCheckedChange = { next ->
                                if (next) {
                                    if (!selectedBuckets.contains(bucket)) selectedBuckets.add(bucket)
                                } else {
                                    selectedBuckets.remove(bucket)
                                }
                            }
                        )
                        Text(bucket.title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Text(
                            AndroidUtilities.formatFileSize(bytes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                statusMessage?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                Button(
                    onClick = { confirmClearOpen = true },
                    enabled = !scanning && !clearing && selectedBuckets.isNotEmpty() && selectedBytes > 0L,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)
                ) {
                    Text(
                        if (clearing) "正在清理…"
                        else "清理所选缓存（${AndroidUtilities.formatFileSize(selectedBytes)}）"
                    )
                }
            }
        }

        item("storage-keep-media") {
            KeepMediaSettingsCard(accountSlot)
        }

        item("storage-autodownload") {
            SettingsCard("自动下载媒体") {
                SettingsSwitchRow(
                    title = "使用移动数据时自动下载",
                    subtitle = "依据推荐中等媒体预设自动缓存图片与短视频",
                    checked = mobileEnabled,
                    onCheckedChange = { toggleDownloadPreset(0) }
                )
                HorizontalDivider()
                SettingsSwitchRow(
                    title = "连接 Wi-Fi 时自动下载",
                    subtitle = "在 Wi-Fi 下自动预载图片、视频与常见文档",
                    checked = wifiEnabled,
                    onCheckedChange = { toggleDownloadPreset(1) }
                )
                HorizontalDivider()
                SettingsSwitchRow(
                    title = "漫游时自动下载",
                    subtitle = "仅在低流量预设范围内自动下载媒体",
                    checked = roamingEnabled,
                    onCheckedChange = { toggleDownloadPreset(2) }
                )
                TextButton(
                    onClick = { confirmResetDownloadOpen = true },
                    modifier = Modifier.align(Alignment.End)
                ) { Text("恢复默认自动下载设置") }
            }
        }

        item("storage-streaming") {
            SettingsCard("流媒体播放") {
                SettingsSwitchRow(
                    title = "边下边播媒体",
                    subtitle = "视频和音频未完整下载前允许即时播放",
                    checked = streamMedia,
                    onCheckedChange = {
                        SharedConfig.toggleStreamMedia()
                        settingsGen++
                    }
                )
                HorizontalDivider()
                SettingsSwitchRow(
                    title = "流式播放全部视频",
                    subtitle = "尽量避免等待大视频文件全部缓存",
                    checked = streamAllVideo,
                    onCheckedChange = {
                        SharedConfig.toggleStreamAllVideo()
                        settingsGen++
                    }
                )
            }
        }
    }

    if (confirmClearOpen) {
        AlertDialog(
            onDismissRequest = { confirmClearOpen = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text("确认清理缓存") },
            text = { Text("将删除所选分类共 ${AndroidUtilities.formatFileSize(selectedBytes)} 的本地缓存文件，已接收消息仍保留在云端。") },
            confirmButton = {
                TextButton(onClick = {
                    val targets = selectedBuckets.toSet()
                    confirmClearOpen = false
                    clearing = true
                    statusMessage = null
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            clearSelectedCacheBuckets(targets)
                        }
                        ImageLoader.getInstance().clearMemory()
                        ExpressiveBitmapCache.evictAll()
                        // P2-A4: drop the native path database so FileLoader re-resolves deleted files.
                        for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
                            if (UserConfig.getInstance(a).isClientActivated) {
                                runCatching { FileLoader.getInstance(a).fileDatabase.clear() }
                            }
                        }
                        sizes = withContext(Dispatchers.IO) { scanCacheBuckets() }
                        clearing = false
                        statusMessage = "缓存清理完成"
                    }
                }) { Text("清理") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearOpen = false }) { Text(Ex.cancel) }
            }
        )
    }

    if (confirmResetDownloadOpen) {
        AlertDialog(
            onDismissRequest = { confirmResetDownloadOpen = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text("重置自动下载设置") },
            text = { Text("是否将移动网络、Wi-Fi 与漫游自动下载策略恢复为默认预设？") },
            confirmButton = {
                TextButton(onClick = {
                    val dc = DownloadController.getInstance(accountSlot)
                    val editor = MessagesController.getMainSettings(accountSlot).edit()
                    listOf(
                        Triple(dc.mobilePreset, dc.mediumPreset, "mobilePreset" to "currentMobilePreset"),
                        Triple(dc.wifiPreset, dc.highPreset, "wifiPreset" to "currentWifiPreset"),
                        Triple(dc.roamingPreset, dc.lowPreset, "roamingPreset" to "currentRoamingPreset")
                    ).forEach { (preset, defPreset, keys) ->
                        preset.set(defPreset)
                        preset.enabled = defPreset.isEnabled()
                        editor.putInt(keys.second, 3)
                        editor.putString(keys.first, preset.toString())
                    }
                    dc.currentMobilePreset = 3
                    dc.currentWifiPreset = 3
                    dc.currentRoamingPreset = 3
                    editor.apply()
                    dc.checkAutodownloadSettings()
                    for (i in 0..2) dc.savePresetToServer(i)
                    settingsGen++
                    confirmResetDownloadOpen = false
                }) { Text(Ex.reset) }
            },
            dismissButton = {
                TextButton(onClick = { confirmResetDownloadOpen = false }) { Text(Ex.cancel) }
            }
        )
    }
}

@Composable
internal fun ExpressiveLanguageSettingsScreen(
    accountSlot: Int,
    onLanguageApplied: () -> Unit
) {
    var revision by remember { mutableIntStateOf(0) }
    var search by remember { mutableStateOf("") }
    var applyingKey by remember { mutableStateOf<String?>(null) }

    DisposableEffect(accountSlot) {
        LocaleController.getInstance().loadRemoteLanguages(accountSlot, false)
        val global = NotificationCenter.getGlobalInstance()
        val obs = NotificationCenter.NotificationCenterDelegate { _, _, _ -> revision++ }
        global.addObserver(obs, NotificationCenter.suggestedLangpack)
        global.addObserver(obs, NotificationCenter.reloadInterface)
        onDispose {
            global.removeObserver(obs, NotificationCenter.suggestedLangpack)
            global.removeObserver(obs, NotificationCenter.reloadInterface)
        }
    }

    val currentKey = remember(revision) { LocaleController.getInstance().currentLocaleInfo?.getKey().orEmpty() }
    val allLanguages = remember(revision) {
        val lc = LocaleController.getInstance()
        val seen = HashSet<String>()
        val merged = ArrayList<LocaleController.LocaleInfo>()
        (lc.languages.orEmpty() + lc.remoteLanguages.orEmpty()).forEach { info ->
            val key = info.getKey().orEmpty().ifBlank { info.shortName.orEmpty() }
            if (key.isNotBlank() && seen.add(key)) {
                merged.add(info)
            }
        }
        merged
    }
    val filtered = remember(allLanguages, search) {
        val needle = search.trim()
        if (needle.isEmpty()) allLanguages
        else allLanguages.filter { info ->
            info.name.orEmpty().contains(needle, ignoreCase = true) ||
                info.nameEnglish.orEmpty().contains(needle, ignoreCase = true) ||
                info.shortName.orEmpty().contains(needle, ignoreCase = true)
        }
    }

    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            placeholder = { Text("搜索语言名称或代码") },
            leadingIcon = { Icon(ExpressiveIcons.Search, null, Modifier.size(20.dp)) },
            trailingIcon = if (search.isNotEmpty()) ({
                IconButton(onClick = { search = "" }) {
                    Icon(ExpressiveIcons.Close, contentDescription = "清除", modifier = Modifier.size(18.dp))
                }
            }) else null,
            singleLine = true,
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)
        )
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(filtered, key = { it.getKey().orEmpty().ifBlank { it.shortName.orEmpty() } }) { info ->
                val itemKey = info.getKey().orEmpty()
                val selected = itemKey == currentKey
                val loadingThis = applyingKey == itemKey
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().clickable(enabled = applyingKey == null) {
                        applyingKey = itemKey
                        MessagesController.getGlobalMainSettings().edit()
                            .putString("expressive_explicit_language", info.shortName.orEmpty())
                            .apply()
                        val reqId = LocaleController.getInstance().applyLanguage(
                            info,
                            true,
                            false,
                            false,
                            true,
                            accountSlot
                        ) {
                            AndroidUtilities.runOnUIThread {
                                applyingKey = null
                                ExpressiveLocaleState.bump()
                                revision++
                                onLanguageApplied()
                            }
                        }
                        if (reqId == 0) {
                            applyingKey = null
                            ExpressiveLocaleState.bump()
                            revision++
                            onLanguageApplied()
                        }
                    }
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(info.name.orEmpty().ifBlank { info.shortName.orEmpty() }, style = MaterialTheme.typography.titleMedium)
                            val sub = listOfNotNull(
                                info.nameEnglish?.takeIf { it.isNotBlank() && it != info.name },
                                info.shortName?.takeIf { it.isNotBlank() }
                            ).joinToString(" · ")
                            if (sub.isNotBlank()) {
                                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (loadingThis) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else if (selected) {
                            Icon(ExpressiveIcons.Check, contentDescription = "当前语言", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }
        }
    }
}
