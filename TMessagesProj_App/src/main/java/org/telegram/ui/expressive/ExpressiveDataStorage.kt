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
    Mobile(ExSettings.mobileData, "mobilePreset", "currentMobilePreset"),
    Wifi("Wi-Fi", "wifiPreset", "currentWifiPreset"),
    Roaming(ExSettings.roaming, "roamingPreset", "currentRoamingPreset");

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
        SettingsLine(ExSettings.proxy, value = if (SharedConfig.isProxyEnabled() && proxy != null) "${proxy.address}:${proxy.port}" else Ex.close, onClick = onOpenProxy)
        SettingsHeading(ExSettings.retentionPeriod)
        KeepMediaLines(accountSlot)
        AutoDownloadLines(accountSlot)
        SettingsHeading(ExSettings.playbackDownloads)
        var stream by remember { mutableStateOf(SharedConfig.streamMedia) }
        SwitchLine(ExSettings.streamWhileDownloading, stream) { SharedConfig.toggleStreamMedia(); stream = SharedConfig.streamMedia }
        var boost by remember { mutableIntStateOf(SharedConfig.downloadSpeedBoostMode) }
        MenuLine(ExSettings.downloadAcceleration, DOWNLOAD_BOOSTS.keys.toList(), boost, { DOWNLOAD_BOOSTS[it].orEmpty() }) { SharedConfig.setDownloadSpeedBoostMode(it); boost = it }
    }
}

private val DOWNLOAD_BOOSTS = linkedMapOf(
    SharedConfig.DOWNLOAD_SPEED_BOOST_NONE to Ex.close,
    SharedConfig.DOWNLOAD_SPEED_BOOST_AVERAGE to ExSettings.balanced,
    SharedConfig.DOWNLOAD_SPEED_BOOST_EXTREME to ExSettings.extreme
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
        ExSettings.cache,
        about = when {
            shared -> ExSettings.cannotClearWhileMultipleAccountsAre
            !busy && known == null -> ExSettings.couldnTCalculateSize
            else -> ""
        },
        value = if (known != null) AndroidUtilities.formatFileSize(total) else "",
        end = {
            if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else if (known == null) TextButton({ busy = true; scope.launch { scan() } }) { Text(Ex.retry) }
            else TextButton({ asking = true }, enabled = clearable) { Text(ExSettings.clear) }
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
                note.value = ActionNote(failureText(failure, ExSettings.cacheCleanupIncomplete), failed = true)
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
    AskDialog(ExSettings.clearCache, ExSettings.clear2(AndroidUtilities.formatFileSize(bytes)), onAction = { onClear(chosen) }, onDismiss = onDismiss, dangerous = true, enabled = bytes > 0L) {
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
            Text(ExSettings.pendingUploadsAndActiveDownloadsWon, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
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
            BarButton(ExpressiveIcons.MoreVert, ExSettings.more) { open = true }
            PageMenu(open, { open = false }) { DropdownMenuItem({ Text(ExSettings.resetAutoDownloadDefaults) }, { open = false; resetting = true }) }
        }
    }
    SettingsHeading(ExSettings.autoDownload)
    DownloadNetwork.entries.forEach { network ->
        SwitchLine(network.label, on.getValue(network)) { network.turn(accountSlot, it); changes++ }
    }
    if (resetting) AskDialog(ExSettings.resetAutoDownloadSettingsToDefaults, Ex.reset, onAction = {
        resetting = false
        DownloadNetwork.entries.forEach { it.reset(accountSlot) }
        changes++
    }, onDismiss = { resetting = false }) { Text(ExSettings.autoDownloadSettingsForMobileData) }
}
