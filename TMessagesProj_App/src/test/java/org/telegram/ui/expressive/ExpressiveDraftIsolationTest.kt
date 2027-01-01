package org.telegram.ui.expressive

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.tgnet.TLRPC

/**
 * Regression tests for draft state isolation in [ChatDraftHolder] / [CachedChatBody]
 * and rich-text cache stability in [MessageText].
 */
class ExpressiveDraftIsolationTest {

    private class UnitApplier : AbstractApplier<Any?>(Unit) {
        override fun insertTopDown(index: Int, instance: Any?) = Unit
        override fun insertBottomUp(index: Int, instance: Any?) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    private companion object {
        init {
            // Compose's LazyLayout PrefetchScheduler_androidKt.<clinit> reads Build.FINGERPRINT.lowercase().
            // Android's unit-test stub jar leaves Build.FINGERPRINT and TextDirectionHeuristics.* as null.
            runCatching {
                val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
                unsafeField.isAccessible = true
                val unsafe = unsafeField.get(null) as sun.misc.Unsafe

                fun setStaticFieldIfNull(clazz: Class<*>, name: String, value: Any) {
                    val field = clazz.getField(name)
                    field.isAccessible = true
                    if (field.get(null) == null) {
                        val base = unsafe.staticFieldBase(field)
                        val offset = unsafe.staticFieldOffset(field)
                        unsafe.putObject(base, offset, value)
                    }
                }

                setStaticFieldIfNull(android.os.Build::class.java, "FINGERPRINT", "robolectric")

                val ltrHeuristic = object : android.text.TextDirectionHeuristic {
                    override fun isRtl(array: CharArray?, start: Int, count: Int): Boolean = false
                    override fun isRtl(cs: CharSequence?, start: Int, count: Int): Boolean = false
                }
                val rtlHeuristic = object : android.text.TextDirectionHeuristic {
                    override fun isRtl(array: CharArray?, start: Int, count: Int): Boolean = true
                    override fun isRtl(cs: CharSequence?, start: Int, count: Int): Boolean = true
                }
                val heuristics = android.text.TextDirectionHeuristics::class.java
                setStaticFieldIfNull(heuristics, "LTR", ltrHeuristic)
                setStaticFieldIfNull(heuristics, "FIRSTSTRONG_LTR", ltrHeuristic)
                setStaticFieldIfNull(heuristics, "ANYRTL_LTR", ltrHeuristic)
                setStaticFieldIfNull(heuristics, "LOCALE", ltrHeuristic)
                setStaticFieldIfNull(heuristics, "RTL", rtlHeuristic)
                setStaticFieldIfNull(heuristics, "FIRSTSTRONG_RTL", rtlHeuristic)
            }
            org.telegram.messenger.BuildVars.DEBUG_VERSION = false
        }
    }

    private class ImmediateFrameClock : MonotonicFrameClock {
        private var nanos = 0L
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            nanos += 16_000_000L
            return onFrame(nanos)
        }
    }

    private fun runComposeTest(
        content: @Composable () -> Unit,
        block: suspend (flush: suspend () -> Unit) -> Unit
    ) = runBlocking(ImmediateFrameClock()) {
        val recomposer = Recomposer(coroutineContext)
        val runner = launch(start = CoroutineStart.UNDISPATCHED) {
            recomposer.runRecomposeAndApplyChanges()
        }
        val composition = Composition(UnitApplier(), recomposer)
        val stubResources = object : android.content.res.Resources(null, null, null) {
            override fun getString(id: Int): String = ""
            override fun getString(id: Int, vararg formatArgs: Any?): String = ""
        }
        val context = object : ContextWrapper(null) {
            override fun getResources(): android.content.res.Resources = stubResources
        }
        val graphicsContext = object : GraphicsContext {
            override fun createGraphicsLayer(): GraphicsLayer = error("unused in unit test")
            override fun releaseGraphicsLayer(layer: GraphicsLayer) = Unit
        }
        val uriHandler = object : UriHandler {
            override fun openUri(uri: String) = Unit
        }
        val haptic = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) = Unit
        }
        val viewConfig = object : ViewConfiguration {
            override val longPressTimeoutMillis: Long = 400L
            override val doubleTapTimeoutMillis: Long = 300L
            override val doubleTapMinTimeMillis: Long = 40L
            override val touchSlop: Float = 16f
        }
        val focusManager = object : FocusManager {
            override fun clearFocus(force: Boolean) = Unit
            override fun moveFocus(focusDirection: FocusDirection): Boolean = false
        }
        val textToolbar = object : TextToolbar {
            override val status: TextToolbarStatus = TextToolbarStatus.Hidden
            override fun showMenu(
                rect: Rect,
                onCopyRequested: (() -> Unit)?,
                onPasteRequested: (() -> Unit)?,
                onCutRequested: (() -> Unit)?,
                onSelectAllRequested: (() -> Unit)?
            ) = Unit
            override fun hide() = Unit
        }
        val windowInfo = object : WindowInfo {
            override val isWindowFocused: Boolean = true
        }
        val clipboard = object : Clipboard {
            override suspend fun getClipEntry(): ClipEntry? = null
            override suspend fun setClipEntry(clipEntry: ClipEntry?) = Unit
            override val nativeClipboard: android.content.ClipboardManager
                get() = error("unused in unit test")
        }
        val fontFamilyResolver = run {
            val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
            unsafeField.isAccessible = true
            val unsafe = unsafeField.get(null) as sun.misc.Unsafe
            val stubTypeface = unsafe.allocateInstance(android.graphics.Typeface::class.java) as android.graphics.Typeface
            val resolvedState = mutableStateOf<Any>(stubTypeface)
            java.lang.reflect.Proxy.newProxyInstance(
                FontFamily.Resolver::class.java.classLoader,
                arrayOf(FontFamily.Resolver::class.java)
            ) { proxy, method, args ->
                when (method.name) {
                    "equals" -> proxy === args?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "StubFontFamilyResolver"
                    else -> if (method.name.startsWith("resolve")) resolvedState else Unit
                }
            } as FontFamily.Resolver
        }
        try {
            composition.setContent {
                CompositionLocalProvider(
                    LocalContext provides context,
                    LocalView provides View(context),
                    LocalConfiguration provides Configuration(),
                    LocalDensity provides Density(1f),
                    LocalLayoutDirection provides LayoutDirection.Ltr,
                    LocalFontFamilyResolver provides fontFamilyResolver,
                    LocalGraphicsContext provides graphicsContext,
                    LocalUriHandler provides uriHandler,
                    LocalHapticFeedback provides haptic,
                    LocalViewConfiguration provides viewConfig,
                    LocalFocusManager provides focusManager,
                    LocalTextToolbar provides textToolbar,
                    LocalWindowInfo provides windowInfo,
                    LocalClipboard provides clipboard,
                    androidx.compose.material3.LocalTextStyle provides androidx.compose.ui.text.TextStyle(
                        localeList = androidx.compose.ui.text.intl.LocaleList("en"),
                        platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = true)
                    ),
                    LocalChatInView provides false
                ) {
                    content()
                }
            }
            val flush: suspend () -> Unit = {
                Snapshot.sendApplyNotifications()
                yield()
                Snapshot.sendApplyNotifications()
                yield()
            }
            flush()
            block(flush)
        } finally {
            composition.dispose()
            recomposer.cancel()
            runner.cancel()
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }

    private class InMemoryChatDraftStore : ChatDraftStore(InMemorySharedPreferences()) {
        private val drafts = HashMap<String, LocalChatDraft>()
        override fun read(key: ChatKey): LocalChatDraft = drafts[key.storageKey] ?: LocalChatDraft()
        override fun write(key: ChatKey, draft: LocalChatDraft) {
            drafts[key.storageKey] = draft
        }
        override fun flush(): Boolean = true
    }

    private fun entityRichMessages(): List<CachedMessage> {
        fun msg(id: Int, text: String, entities: List<TLRPC.MessageEntity>): CachedMessage {
            val raw = TLRPC.TL_message().apply {
                this.id = id
                this.message = text
                this.entities = ArrayList(entities)
            }
            return CachedMessage(
                id = id,
                text = text,
                date = 1_700_000_000 + id * 60,
                mine = id % 2 == 0,
                replyable = true,
                sender = "Alice",
                source = raw
            )
        }
        return listOf(
            msg(
                id = 101,
                text = "Check https://telegram.org and @telegram #news /start",
                entities = listOf(
                    TLRPC.TL_messageEntityUrl().apply { offset = 6; length = 20 },
                    TLRPC.TL_messageEntityMention().apply { offset = 31; length = 9 },
                    TLRPC.TL_messageEntityHashtag().apply { offset = 41; length = 5 },
                    TLRPC.TL_messageEntityBotCommand().apply { offset = 47; length = 6 }
                )
            ),
            msg(
                id = 102,
                text = "Run /status or visit https://core.telegram.org for docs",
                entities = listOf(
                    TLRPC.TL_messageEntityBotCommand().apply { offset = 4; length = 7 },
                    TLRPC.TL_messageEntityUrl().apply { offset = 21; length = 25 }
                )
            ),
            msg(
                id = 103,
                text = "Contact @support about #release and /help",
                entities = listOf(
                    TLRPC.TL_messageEntityMention().apply { offset = 8; length = 8 },
                    TLRPC.TL_messageEntityHashtag().apply { offset = 23; length = 8 },
                    TLRPC.TL_messageEntityBotCommand().apply { offset = 36; length = 5 }
                )
            )
        )
    }

    @Test
    fun typingTwentyCharactersDoesNotRecomposeChatContentOrVisibleMessages() {
        val key = ChatKey(DialogAccount(0, 42L, 1700), dialogId = 9001L)
        val store = InMemoryChatDraftStore()
        val messages = entityRichMessages()
        val displayItems = buildChatDisplayItems(messages)

        var chatContentCompositions = 0
        var composerFieldCompositions = 0
        var lastObservedComposerText = ""
        var onComposerValueChange: ((String) -> Unit)? = null
        var messageBodyCompositions = 0
        var richTextBuilds = 0
        var capturedHolder: ChatDraftHolder? = null

        onChatContentComposed = { holder ->
            chatContentCompositions++
            capturedHolder = holder
        }
        chatComposerFieldForTest = { value, onValueChange, _ ->
            composerFieldCompositions++
            lastObservedComposerText = value
            onComposerValueChange = onValueChange
        }
        onMessageBodyComposed = { _ -> messageBodyCompositions++ }
        onCachedRichTextBuilt = { richTextBuilds++ }

        try {
            runComposeTest(
                content = {
                    Column {
                        CachedChatBody(
                            target = key,
                            result = Result.success(messages),
                            store = store,
                            onRefresh = {}
                        )
                        // Also compose the visible entity-rich MessageBody rows in the same root
                        // so any accidental parent invalidation or rich-text rebuild is caught.
                        val holder = capturedHolder
                        displayItems.forEach { item ->
                            MessageBody(
                                item = item,
                                sender = item.lead.sender,
                                onSender = null,
                                onOrigin = null,
                                onReplied = null,
                                onHold = null,
                                onMedia = {},
                                onEntity = { click ->
                                    if (click is MessageEntityClick.BotCommand && holder != null) {
                                        val cur = holder.draft
                                        val next = cur.composerText.let { if (it.isBlank()) click.command else "${it.trimEnd()} ${click.command}" }
                                        holder.save(cur.withComposerText(next))
                                    }
                                },
                                onVote = null,
                                accountSlot = key.account.slot,
                                audioEnabled = false,
                                transfer = null,
                                chips = null,
                                stats = {}
                            )
                        }
                    }
                }
            ) { flush ->
                val holder = capturedHolder
                assertNotNull("ChatContent should have created a ChatDraftHolder", holder)
                assertNotNull("ChatComposerBar should have composed the composer field", onComposerValueChange)
                val initialChatContentCompositions = chatContentCompositions
                val initialComposerFieldCompositions = composerFieldCompositions
                val initialMessageBodyCompositions = messageBodyCompositions
                val initialRichTextBuilds = richTextBuilds

                assertEquals("Initial ChatContent composition count", 1, initialChatContentCompositions)
                assertEquals("Initial composer field composition count", 1, initialComposerFieldCompositions)
                assertEquals("Initial MessageBody composition count", displayItems.size, initialMessageBodyCompositions)
                assertEquals("Initial cachedRichText build count", displayItems.size, initialRichTextBuilds)

                // Type 20 characters one by one through ChatComposerBar's onValueChange callback.
                val typed = StringBuilder()
                for (i in 1..20) {
                    typed.append(('a' + (i - 1) % 26))
                    onComposerValueChange!!.invoke(typed.toString())
                    flush()
                }

                assertEquals("abcdefghijklmnopqrst", holder!!.draft.text)
                assertEquals("abcdefghijklmnopqrst", lastObservedComposerText)
                assertEquals(
                    "ChatComposerBar must recompose for each of the 20 typed characters",
                    initialComposerFieldCompositions + 20,
                    composerFieldCompositions
                )
                assertEquals(
                    "Typing 20 characters must trigger zero ChatContent recompositions",
                    initialChatContentCompositions,
                    chatContentCompositions
                )
                assertEquals(
                    "Typing 20 characters must trigger zero MessageBody recompositions",
                    initialMessageBodyCompositions,
                    messageBodyCompositions
                )
                assertEquals(
                    "Typing 20 characters must trigger zero extra cachedRichText builds",
                    initialRichTextBuilds,
                    richTextBuilds
                )
            }
        } finally {
            onChatContentComposed = null
            chatComposerFieldForTest = null
            onMessageBodyComposed = null
            onCachedRichTextBuilt = null
        }
    }

    @Test
    fun messageTextSkipsRichTextRebuildWhenOnEntityIdentityChangesAndUsesLatestCallback() {
        val message = entityRichMessages().first()
        var richTextBuilds = 0
        onCachedRichTextBuilt = { richTextBuilds++ }

        var tick by mutableIntStateOf(0)
        var handlerEnabled by mutableStateOf(true)
        val received = mutableListOf<String>()

        try {
            runComposeTest(
                content = {
                    val currentTick = tick
                    val onEntity: ((MessageEntityClick) -> Unit)? = if (handlerEnabled) {
                        { click -> received.add("tick=$currentTick:$click") }
                    } else null
                    MessageText(message = message, onEntity = onEntity, onHold = null)
                }
            ) { flush ->
                assertEquals("Initial cachedRichText build", 1, richTextBuilds)

                // Recompose 20 times with a fresh onEntity lambda instance each time.
                for (i in 1..20) {
                    tick = i
                    flush()
                }
                assertEquals(
                    "Changing onEntity identity must not invalidate MessageText remember cache",
                    1,
                    richTextBuilds
                )

                // Toggling onEntity between non-null and null must rebuild spans.
                handlerEnabled = false
                flush()
                assertEquals("Switching onEntity to null must rebuild cachedRichText", 2, richTextBuilds)

                handlerEnabled = true
                flush()
                assertEquals("Switching onEntity back to non-null must rebuild cachedRichText", 3, richTextBuilds)
            }
        } finally {
            onCachedRichTextBuilt = null
        }

        // Also verify delegating lambda routes LinkAnnotation clicks to the latest handler (e.g. multi-select toggle).
        var latestHandler: ((MessageEntityClick) -> Unit)? = { click -> received.add("first:$click") }
        val built = cachedRichText(
            text = message.text,
            entities = message.entities,
            accent = Color.Blue,
            onEntityClick = { click -> latestHandler?.invoke(click) }
        )
        val links = built.getLinkAnnotations(0, built.length)
        val botLink = links.first { (it.item as? LinkAnnotation.Clickable)?.tag == "command:/start" }
            .item as LinkAnnotation.Clickable

        latestHandler = { click -> received.add("second:$click") }
        botLink.linkInteractionListener?.onClick(botLink)
        assertEquals(listOf("second:${MessageEntityClick.BotCommand("/start")}"), received)
    }

    @Test
    fun botCommandEntityAppendsToCurrentTypedDraftText() {
        val key = ChatKey(DialogAccount(0, 42L, 1700), dialogId = 9002L)
        val store = InMemoryChatDraftStore()
        val holder = ChatDraftHolder(key, store, LocalChatDraft())

        fun tapBotCommand(command: String) {
            val current = holder.draft
            val nextText = current.composerText.let { if (it.isBlank()) command else "${it.trimEnd()} $command" }
            holder.save(current.withComposerText(nextText))
        }

        tapBotCommand("/start")
        assertEquals("/start", holder.draft.composerText)

        holder.save(holder.draft.withComposerText("hello world  "))
        tapBotCommand("/status")
        assertEquals("hello world /status", holder.draft.composerText)
        assertEquals("hello world /status", store.read(key).text)
    }

    @Test
    fun swipeToReplyAndDismissUpdateReplyIdAndToggleBannerState() {
        val key = ChatKey(DialogAccount(0, 42L, 1700), dialogId = 9003L)
        val store = InMemoryChatDraftStore()
        val holder = ChatDraftHolder(key, store, LocalChatDraft(text = "partial message"))

        assertFalse(holder.draft.replyId != 0 && holder.draft.submission.isEmpty())

        // Swipe message 77 to reply while keeping typed text intact.
        holder.save(holder.draft.withReply(77))
        assertEquals(77, holder.draft.replyId)
        assertEquals("partial message", holder.draft.text)
        assertTrue(holder.draft.replyId != 0 && holder.draft.submission.isEmpty())
        assertEquals(77, store.read(key).replyId)

        // Dismiss reply banner.
        holder.save(holder.draft.withReply(0))
        assertEquals(0, holder.draft.replyId)
        assertEquals("partial message", holder.draft.text)
        assertFalse(holder.draft.replyId != 0 && holder.draft.submission.isEmpty())
        assertEquals(0, store.read(key).replyId)
    }

    @Test
    fun chatDraftHolderPreservesSyncAndDerivedFlagsOnlyEmitOnTransitions() {
        val key = ChatKey(DialogAccount(0, 42L, 1700), dialogId = 9004L)
        val store = InMemoryChatDraftStore()
        var cloud = NativeDraft()
        val uploads = mutableListOf<String>()
        val business = ChatBusiness(
            { cloud }, { null }, { _, _, _ -> }, {},
            syncNativeDraft = { text, replyId ->
                uploads.add(text)
                cloud = NativeDraft(text, replyId, "v${uploads.size}")
            }
        )
        val holder = ChatDraftHolder(key, store, LocalChatDraft(), business)

        var hasSubmissionReads = 0
        var collapseReads = 0
        var lastHasSubmission = false
        var lastCollapse = false

        runComposeTest(
            content = {
                val hasSubmission by remember(holder) { derivedStateOf { holder.draft.submission.isNotEmpty() } }
                val collapseReadOnly by remember(holder) {
                    derivedStateOf {
                        holder.draft.let { it.text.isEmpty() && it.replyId == 0 && !it.hasAttachments && it.submission.isEmpty() }
                    }
                }
                @Suppress("UNUSED_EXPRESSION")
                hasSubmission.also { hasSubmissionReads++; lastHasSubmission = it }
                @Suppress("UNUSED_EXPRESSION")
                collapseReadOnly.also { collapseReads++; lastCollapse = it }
            }
        ) { flush ->
            assertEquals(1, hasSubmissionReads)
            assertEquals(1, collapseReads)
            assertFalse(lastHasSubmission)
            assertTrue(lastCollapse)

            // First keystroke transitions collapseReadOnly true -> false (1 recomposition).
            holder.save(holder.draft.withComposerText("a"))
            flush()
            assertEquals(2, collapseReads)
            assertFalse(lastCollapse)
            assertFalse(holder.draft.synced)

            // Subsequent 10 keystrokes must not trigger additional recompositions.
            for (i in 2..11) {
                holder.save(holder.draft.withComposerText("a".repeat(i)))
                flush()
            }
            assertEquals("Subsequent keystrokes must not re-emit collapseReadOnly", 2, collapseReads)
            assertEquals("hasSubmission stays false during typing", 2, hasSubmissionReads)

            // Syncing to cloud and calling markSynced() marks draft synced.
            business.syncEditedDraft(holder.draft)
            holder.markSynced()
            assertTrue(holder.draft.synced)
            assertTrue(store.read(key).synced)
        }
    }
}
