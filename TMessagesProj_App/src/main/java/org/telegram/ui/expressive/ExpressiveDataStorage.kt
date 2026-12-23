package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.DownloadController
import org.telegram.messenger.MessagesController
import org.telegram.messenger.SharedConfig
import org.telegram.messenger.UserConfig
import java.io.IOException

/** The networks that files come by themselves on, each with a switch of its own. DownloadController keeps them under [key] and [chosenKey]. */
internal enum class DownloadNetwork(val label: String, private val key: String, private val chosenKey: String) {
    Mobile("移动网络", "mobilePreset", "currentMobilePreset"),
    Wifi("Wi-Fi", "wifiPreset", "currentWifiPreset"),
    Roaming("漫游", "roamingPreset", "currentRoamingPreset");

    fun preset(controller: DownloadController): DownloadController.Preset = when (this) {
        Mobile -> controller.mobilePreset
        Wifi -> controller.wifiPreset
        Roaming -> controller.roamingPreset
    }

    private fun usual(controller: DownloadController): DownloadController.Preset = when (this) {
        Mobile -> controller.mediumPreset
        Wifi -> controller.highPreset
        Roaming -> controller.lowPreset
    }

    /** Saves [change] of the preset for this account, and tells the server. */
    private fun save(slot: Int, change: (DownloadController.Preset, DownloadController.Preset) -> Unit) {
        val controller = DownloadController.getInstance(slot)
        val preset = preset(controller)
        change(preset, usual(controller))
        when (this) {
            Mobile -> controller.currentMobilePreset = OWN_PRESET
            Wifi -> controller.currentWifiPreset = OWN_PRESET
            Roaming -> controller.currentRoamingPreset = OWN_PRESET
        }
        MessagesController.getMainSettings(slot).edit().putString(key, preset.toString()).putInt(chosenKey, OWN_PRESET).apply()
        controller.checkAutodownloadSettings()
        controller.savePresetToServer(ordinal)
    }

    /** Turned on again it does what it did before, or what it does usually if that was nothing. */
    fun turn(slot: Int, on: Boolean) = save(slot) { preset, usual ->
        if (on && !preset.isEnabled()) preset.set(usual)
        preset.enabled = on
    }

    fun reset(slot: Int) = save(slot) { preset, usual ->
        preset.set(usual)
        preset.enabled = usual.isEnabled()
    }

    private companion object {
        /** Neither of the presets that come with the app, but the one in the settings. */
        const val OWN_PRESET = 3
    }
}

@Composable
internal fun ExpressiveDataStorageScreen(accountSlot: Int, onOpenProxy: () -> Unit) {
    val note = remember(accountSlot) { mutableStateOf<ActionNote?>(null) }
    SettingsPage({ ActionNoteLine(note) }) {
        CacheLine(accountSlot, note)
        CacheLimitLine()
        val proxy = SharedConfig.currentProxy
        SettingsLine("代理", value = if (SharedConfig.isProxyEnabled() && proxy != null) "${proxy.address}:${proxy.port}" else "关闭", onClick = onOpenProxy)
        SettingsHeading("保留时间")
        KeepMediaLines(accountSlot)
        AutoDownloadLines(accountSlot)
        SettingsHeading("播放和下载")
        var stream by remember { mutableStateOf(SharedConfig.streamMedia) }
        SwitchLine("边下边播", stream) { SharedConfig.toggleStreamMedia(); stream = SharedConfig.streamMedia }
        var boost by remember { mutableIntStateOf(SharedConfig.downloadSpeedBoostMode) }
        MenuLine("下载加速", DOWNLOAD_BOOSTS.keys.toList(), boost, { DOWNLOAD_BOOSTS[it].orEmpty() }) { SharedConfig.setDownloadSpeedBoostMode(it); boost = it }
    }
}

private val DOWNLOAD_BOOSTS = linkedMapOf(
    SharedConfig.DOWNLOAD_SPEED_BOOST_NONE to "关闭",
    SharedConfig.DOWNLOAD_SPEED_BOOST_AVERAGE to "均衡",
    SharedConfig.DOWNLOAD_SPEED_BOOST_EXTREME to "极速"
)

/** What the files of all chats take up, and the way to give it back. */
@Composable
private fun CacheLine(accountSlot: Int, note: MutableState<ActionNote?>) {
    val scope = rememberCoroutineScope()
    val owner = remember(accountSlot) { DialogAccount.of(accountSlot) }
    var sizes by remember { mutableStateOf<Map<CacheBucket, Long>?>(null) }
    var busy by remember { mutableStateOf(true) }
    var asking by remember(owner) { mutableStateOf(false) }
    suspend fun scan() {
        sizes = try {
            withContext(Dispatchers.IO) { scanCacheBuckets() }
        } catch (_: IOException) {
            null
        }
        busy = false
    }
    LaunchedEffect(Unit) { scan() }
    // The cache is shared, and which account a file belongs to is not known.
    val shared = remember(accountSlot) { (0 until UserConfig.MAX_ACCOUNT_COUNT).any { it != accountSlot && UserConfig.getInstance(it).isClientActivated } }
    val known = sizes
    val total = known?.values?.sum() ?: 0L
    val clearable = !busy && !shared && total > 0L
    SettingsLine(
        "缓存",
        about = when {
            shared -> "登录了多个账号时不能清理，以免删掉其他账号的文件。"
            !busy && known == null -> "没能统计大小"
            else -> ""
        },
        value = if (known != null) AndroidUtilities.formatFileSize(total) else "",
        end = {
            if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else if (known == null) TextButton({ busy = true; scope.launch { scan() } }) { Text(Ex.retry) }
            else TextButton({ asking = true }, enabled = clearable) { Text("清理") }
        },
        onClick = if (clearable) ({ asking = true }) else null
    )
    if (asking && known != null) ClearCacheDialog(known, onDismiss = { asking = false }) { chosen ->
        asking = false
        busy = true
        scope.launch {
            try {
                clearCache(chosen, owner)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                note.value = ActionNote(failureText(failure, "缓存没有清理完"), failed = true)
            }
            scan()
        }
    }
}

/** What goes, chosen among the kinds of files that there are. */
@Composable
private fun ClearCacheDialog(sizes: Map<CacheBucket, Long>, onDismiss: () -> Unit, onClear: (Set<CacheBucket>) -> Unit) {
    val there = remember(sizes) { CacheBucket.entries.filter { (sizes[it] ?: 0L) > 0L } }
    var chosen by remember(there) { mutableStateOf(there.toSet()) }
    val bytes = chosen.sumOf { sizes[it] ?: 0L }
    AskDialog("清理缓存", "清理 ${AndroidUtilities.formatFileSize(bytes)}", onAction = { onClear(chosen) }, onDismiss = onDismiss, dangerous = true, enabled = bytes > 0L) {
        Column {
            there.forEach { bucket ->
                val on = bucket in chosen
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, role = Role.Checkbox) { chosen = if (it) chosen + bucket else chosen - bucket },
                    Arrangement.spacedBy(12.dp), Alignment.CenterVertically
                ) {
                    Checkbox(on, onCheckedChange = null)
                    Text(bucket.title, Modifier.weight(1f))
                    Text(AndroidUtilities.formatFileSize(sizes[bucket] ?: 0L), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text("待发送的文件和正在下载的文件不会动。清理后，有的文件可能无法重新下载。", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** What comes by itself, one switch for each kind of network. ChatAutoDownload reads the same presets. */
@Composable
private fun AutoDownloadLines(accountSlot: Int) {
    var changes by remember { mutableIntStateOf(0) }
    var resetting by remember { mutableStateOf(false) }
    val on = remember(accountSlot, changes) {
        val controller = DownloadController.getInstance(accountSlot)
        DownloadNetwork.entries.associateWith { network -> network.preset(controller).run { enabled && isEnabled() } }
    }
    ChatBarTools {
        Box {
            var open by remember { mutableStateOf(false) }
            BarButton(ExpressiveIcons.MoreVert, "更多") { open = true }
            DropdownMenu(open, { open = false }) { DropdownMenuItem({ Text("恢复自动下载的默认设置") }, { open = false; resetting = true }) }
        }
    }
    SettingsHeading("自动下载")
    DownloadNetwork.entries.forEach { network ->
        SwitchLine(network.label, on.getValue(network)) { network.turn(accountSlot, it); changes++ }
    }
    if (resetting) AskDialog("恢复自动下载的默认设置？", Ex.reset, onAction = {
        resetting = false
        DownloadNetwork.entries.forEach { it.reset(accountSlot) }
        changes++
    }, onDismiss = { resetting = false }) { Text("移动网络、Wi-Fi 和漫游时自动下载什么，都会恢复默认。") }
}
