package org.telegram.debug

import android.content.Context
import android.os.Build
import android.view.View
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.EdgeToEdgeSupportMode
import org.telegram.ui.ActionBar.Theme
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.telegram.messenger.LocaleController

/** Debug-only study with an isolated local chat demo and a read-only controller view. */
class ExpressiveDebugFragment @JvmOverloads constructor(internal val launcherHome: Boolean = false) : BaseFragment() {
    private val prefs by lazy { parentActivity.getSharedPreferences("expressive_debug_study", Context.MODE_PRIVATE) }
    private var inChat by mutableStateOf(false)
    private var cachedChat by mutableStateOf<ChatSelection?>(null)
    private val chatDrafts by lazy { ChatDraftStore(parentActivity.getSharedPreferences("expressive_chat_drafts", Context.MODE_PRIVATE), java.io.File(parentActivity.filesDir, "expressive-attachments")) }
    private var imeVisible = false
    private var mediaActive by mutableStateOf(false)
    private var studyDark = Theme.isCurrentThemeDark()
    override fun isLightStatusBar(): Boolean = !studyDark
    override fun getEdgeToEdgeSupportMode() = EdgeToEdgeSupportMode.FULL
    override fun getNavigationBarColor(): Int = if (Build.VERSION.SDK_INT < 26) android.graphics.Color.BLACK else super.getNavigationBarColor()
    private var compose: ComposeView? = null
    private var attachmentResult: kotlinx.coroutines.CancellableContinuation<android.net.Uri?>? = null
    private var attachmentRequestCode = 7340
    private suspend fun pickAttachment(kind: String): android.net.Uri? {
        val selection = cachedChat ?: error("请先选择会话。")
        val identity = selection.account
        check(identity.isCurrent() && !org.telegram.messenger.SharedConfig.appLocked && !org.telegram.messenger.SharedConfig.isWaitingForPasscodeEnter)
        val uri = kotlinx.coroutines.suspendCancellableCoroutine<android.net.Uri?> { continuation ->
            check(attachmentResult == null) { "文件选择器已打开。" }
            attachmentResult = continuation
            continuation.invokeOnCancellation { if (attachmentResult === continuation) attachmentResult = null }
            try { startActivityForResult(attachmentIntent(kind), ++attachmentRequestCode) }
            catch (error: Exception) { attachmentResult = null; continuation.resumeWith(Result.failure(error)) }
        }
        check(cachedChat == selection && identity.isCurrent() && !org.telegram.messenger.SharedConfig.appLocked && !org.telegram.messenger.SharedConfig.isWaitingForPasscodeEnter) { "账号已变化，请重新选择。" }
        return uri
    }
    override fun onActivityResultFragment(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResultFragment(requestCode, resultCode, data)
        if (requestCode == attachmentRequestCode) {
            val continuation = attachmentResult; attachmentResult = null
            if (continuation?.isActive == true) continuation.resumeWith(Result.success(if (resultCode == android.app.Activity.RESULT_OK) data?.data else null))
        }
    }
    override fun createView(context: Context): View {
        actionBar.setAddToContainer(false)
        return ComposeView(context).also {
            compose = it
            fragmentView = it
            it.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            it.setContent {
                CompositionLocalProvider(LocalLayoutDirection provides if (LocaleController.isRTL) LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalChatMediaActive provides mediaActive, LocalAttachmentPicker provides ::pickAttachment) {
                    Study()
                }
            }
        }
    }
    override fun onBackPressed(invoked: Boolean): Boolean {
        if (imeVisible) {
            if (invoked) org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
            return false
        }
        if (inChat || cachedChat != null) {
            if (invoked) { inChat = false; cachedChat = null }
            return false
        }
        if (launcherHome) {
            if (invoked) parentActivity?.moveTaskToBack(true)
            return false
        }
        return true
    }
    override fun onResume() {
        super.onResume()
        mediaActive = true
    }
    override fun onPause() {
        mediaActive = false
        chatDrafts.flush()
        super.onPause()
    }
    override fun onFragmentDestroy() {
        attachmentResult?.cancel(); attachmentResult = null
        chatDrafts.flush()
        compose?.disposeComposition()
        compose = null
        super.onFragmentDestroy()
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
    @Composable private fun Study() {
        var dark by rememberSaveable { mutableStateOf(prefs.getBoolean("dark", Theme.isCurrentThemeDark())) }
        LaunchedEffect(dark) {
            studyDark = dark
            checkSystemBarColors()
        }
        var draft by rememberSaveable { mutableStateOf(prefs.getString("draft", "") ?: "") }
        var reply by rememberSaveable { mutableStateOf(prefs.getBoolean("reply", false)) }
        // ponytail: bounded local study history; real integration must use Telegram message storage.
        var sent by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
        var realDialogs by rememberSaveable { mutableStateOf(launcherHome) }
        var unread by rememberSaveable { mutableStateOf(false) }
        var query by rememberSaveable { mutableStateOf("") }
        val listState = rememberLazyListState()
        val chatState = rememberLazyListState()
        val scope = rememberCoroutineScope()
        val reading = cachedChat
        val inConversation = inChat || reading != null
        val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        SideEffect { imeVisible = keyboardVisible }
        fun saveDraft(value: String) { draft = value; prefs.edit().putString("draft", value).apply() }
        ExpressiveTheme(dark = dark) {
            Scaffold(
                // Older Android versions only support light system-bar icons.
                modifier = if (Build.VERSION.SDK_INT < 26) Modifier.background(Color.Black).windowInsetsPadding(
                    if (Build.VERSION.SDK_INT < 23) WindowInsets.systemBars else WindowInsets.navigationBars
                ) else Modifier,
                topBar = {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                            titleContentColor = MaterialTheme.colorScheme.onSurface
                        ),
                        title = {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (reading != null) {
                                    ExpressiveAvatar(reading.name, reading.dialogId, reading.kind, reading.avatarFile, size = 34.dp)
                                } else if (inChat) {
                                    ExpressiveAvatar("林晓", 1L, PeerKind.User, size = 34.dp)
                                }
                                Column {
                                    Text(
                                        reading?.name ?: if (inChat) "林晓" else "消息",
                                        style = MaterialTheme.typography.titleLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val subtitle = when {
                                        reading != null -> if (launcherHome) "会话" else "本机缓存 · 确认后发送"
                                        inChat -> "在线 · 本地演示"
                                        realDialogs -> if (launcherHome) "" else "Expressive · 本机会话列表"
                                        else -> "Expressive · 交互演示"
                                    }
                                    if (subtitle.isNotEmpty()) {
                                        Text(
                                            subtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        },
                        navigationIcon = {
                            TextButton(onClick = {
                                if (inConversation) {
                                    org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
                                    inChat = false
                                    cachedChat = null
                                } else if (launcherHome) {
                                    ExpressiveLauncher.openNative(this@ExpressiveDebugFragment)
                                } else {
                                    finishFragment()
                                }
                            }) {
                                Text(if (inConversation) "返回" else if (launcherHome) "原版功能" else "关闭")
                            }
                        },
                        actions = {
                            TextButton(onClick = { dark = !dark; prefs.edit().putBoolean("dark", dark).apply() }) {
                                Text(if (dark) "浅色" else "深色")
                            }
                        }
                    )
                },
                bottomBar = {
                    if (!inConversation) NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                        val navItems = listOf(
                            "消息" to ExpressiveIcons.Chat,
                            "联系人" to ExpressiveIcons.Contacts,
                            "设置" to ExpressiveIcons.Settings
                        )
                        navItems.forEach { (label, icon) ->
                            val selected = label == "消息"
                            NavigationBarItem(
                                selected = selected,
                                onClick = {
                                    if (label != "消息") presentFragment(
                                        if (label == "联系人") org.telegram.ui.ContactsActivity(android.os.Bundle())
                                        else org.telegram.ui.SettingsActivity()
                                    )
                                },
                                enabled = launcherHome || selected,
                                icon = { Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp)) },
                                label = { Text(label) }
                            )
                        }
                    }
                },
                containerColor = MaterialTheme.colorScheme.background
            ) { padding ->
                Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
                    if (!inConversation && !launcherHome) {
                        Row(Modifier.padding(horizontal = 16.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(!realDialogs, { realDialogs = false }, label = { Text("演示") }, shape = RoundedCornerShape(16.dp))
                            FilterChip(realDialogs, { realDialogs = true }, label = { Text("真实会话") }, shape = RoundedCornerShape(16.dp))
                        }
                    }
                    ReadOnlyDialogs(visible = !inConversation && realDialogs, drafts = chatDrafts) { account, row ->
                        org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
                        cachedChat = ChatSelection(account, row.id, row.name, row.kind, row.avatarFile)
                    }
                    if (reading != null) {
                        key(reading) { CachedChat(reading, chatDrafts) { org.telegram.messenger.AndroidUtilities.hideKeyboard(compose); cachedChat = null } }
                    } else if (!inChat && !realDialogs) {
                        OutlinedTextField(
                            query, { query = it },
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                            placeholder = { Text("搜索会话") },
                            leadingIcon = { Icon(ExpressiveIcons.Search, null, Modifier.size(20.dp)) },
                            singleLine = true,
                            shape = RoundedCornerShape(28.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )
                        )
                        Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(!unread, { unread = false }, label = { Text("全部") }, shape = RoundedCornerShape(16.dp))
                            FilterChip(unread, { unread = true }, label = { Text("未读") }, shape = RoundedCornerShape(16.dp))
                        }
                        LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            val people = listOf(
                                Triple("林晓", "这个版本，我们一起试试？", 2),
                                Triple("产品协作群", "陈越：双栏交互已经更新", 12),
                                Triple("Android 开发", "折叠屏上的双栏阅读", 48),
                                Triple("设计读书会", "动效与注意力 · 话题有新回复", 0),
                                Triple("收藏消息", "已保存：设计评审清单", 0)
                            ).filter { (!unread || it.third > 0) && (it.first.contains(query) || it.second.contains(query)) }
                            if (people.isEmpty()) item { Text("没有匹配的会话", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            items(people, key = { it.first }) { (name, preview, count) ->
                                val kind = when (name) {
                                    "收藏消息" -> PeerKind.Self
                                    "Android 开发" -> PeerKind.Channel
                                    "产品协作群", "设计读书会" -> PeerKind.Group
                                    else -> PeerKind.User
                                }
                                Surface(
                                    shape = RoundedCornerShape(22.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth().then(if (name == "林晓") Modifier.clickable { inChat = true } else Modifier)
                                ) {
                                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        ExpressiveAvatar(name, name.hashCode().toLong(), kind, size = 48.dp)
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                            Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(preview, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text("09:38", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            if (count > 0) Badge { Text("$count") }
                                        }
                                    }
                                }
                            }
                            item { Text("本轮仅林晓会话可进入", Modifier.padding(16.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                    } else if (inChat) {
                        Surface(Modifier.weight(1f).fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer) {
                            LazyColumn(Modifier.fillMaxSize(), state = chatState, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                item {
                                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                            Text("今天", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                                item { Bubble("把常用操作放近一点，交流会不会更轻松？", false) }
                                item { Bubble("我想先试试聊天与输入。", true) }
                                item { Bubble("这个版本，我们一起试试？", false) }
                                item { TextButton(onClick = { reply = true; prefs.edit().putBoolean("reply", true).apply() }) { Text("回复这条消息") } }
                                items(sent.size, key = { "sent$it" }) { i -> Bubble(sent[i], true) }
                            }
                        }
                        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), tonalElevation = 2.dp) {
                            Column(Modifier.fillMaxWidth()) {
                                if (reply) Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp).fillMaxWidth()) {
                                    Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text("回复林晓", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                                            Text("这个版本，我们一起试试？", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                                        }
                                        TextButton(onClick = { reply = false; prefs.edit().putBoolean("reply", false).apply() }) { Text("取消") }
                                    }
                                }
                                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(
                                        draft, { saveDraft(it) },
                                        Modifier.weight(1f),
                                        placeholder = { Text("写点什么…") },
                                        maxLines = 4,
                                        shape = RoundedCornerShape(26.dp),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedContainerColor = MaterialTheme.colorScheme.surface,
                                            unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                        )
                                    )
                                    Button(
                                        onClick = {
                                            if (draft.isNotBlank() && sent.size < 100) {
                                                sent = ArrayList(sent).apply { add((if (reply) "回复林晓：\n" else "") + draft.trim()) }
                                                saveDraft(""); reply = false; prefs.edit().putBoolean("reply", false).apply()
                                                scope.launch { chatState.animateScrollToItem(3 + sent.size) }
                                            }
                                        },
                                        enabled = draft.isNotBlank() && sent.size < 100,
                                        shape = RoundedCornerShape(20.dp),
                                        modifier = Modifier.heightIn(min = 52.dp)
                                    ) { Text("发送") }
                                }
                                if (sent.size >= 100) Text("本地样例已达 100 条，请重启样例", Modifier.padding(12.dp))
                            }
                        }
                    }
                }
            }
        }
    }
    @Composable private fun Bubble(text: String, mine: Boolean) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
            Surface(
                shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomEnd = if (mine) 6.dp else 22.dp, bottomStart = if (mine) 22.dp else 6.dp),
                color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                contentColor = if (mine) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.widthIn(max = 320.dp)
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(text, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        if (mine) "09:41 · 已发送" else "09:38",
                        Modifier.align(Alignment.End).padding(top = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (mine) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.72f) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
