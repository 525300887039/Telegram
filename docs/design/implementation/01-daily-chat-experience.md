# 阶段 1 实现文档：日常聊天体验补齐

> 历史方案。本阶段使用 Debug 专用入口；阶段 03 已迁入 `src/main`。 [当前基线](../README.md) · [阶段索引](README.md)

- **阶段定位**：将 Expressive 新界面从“可看、可搜、可单条收发”补齐到“高频日常沟通接近主力可用”。
- **前置基线**：`7ac635f5c`（`milestone/expressive-reactions-search-release`），代码仍位于 `TMessagesProj_App/src/debug/java/org/telegram/debug/`，保持对 Release 零侵入。
- **对应设计基线**：HTML [v0.2](../../../designs/tg-expressive/v2/README.md) / [v0.3](../../../designs/tg-expressive/v3/README.md) / [v0.5](../../../designs/tg-expressive/v5/README.md) 流程，[路线 A 扩展记录](../telegram-route-a-plus.md)。

---

## 1. 目标范围与拆分顺序

按用户高频触达与依赖关系分为 5 个子任务（1.1 → 1.5 可逐项合入、独立验收）：

| 子任务 | 能力模块 | 核心解决的痛点 | 风险等级 |
| --- | --- | --- | --- |
| **1.1** | 会话列表操作、新建入口与全局云端搜索 | 目前会话列表只能筛选/点击进入，不能置顶/静音/归档/标已读/删除，搜索仅限本机已加载列表 | 中 |
| **1.2** | 消息多选与批量操作 | 目前仅单条“操作”弹窗，无法像 v0.2/v0.3 那样批量转发、批量删除、批量复制 | 低 |
| **1.3** | 聊天交互细节与实时状态 | 顶部副标题写死 `"会话"`；缺少回复跳转、链接/`@` 响应、置顶消息条、滚到底部按钮、原生草稿回写 | 中 |
| **1.4** | 媒体输入升级（相册多选、语音录制、Emoji/贴纸面板） | 目前单次只能选 1 个附件，不支持多图相册、语音录制与常用表情输入 | 高 |
| **1.5** | 项目自有特色功能接入新版 UI | 频道 Reaction 排行（`ChannelReactionRankActivity`）及隐私/去广告状态需切回原版才能触达 | 低 |

---

## 2. 共同架构约束（必须继承）

1. **账号与锁屏门禁**：所有写入/网络请求前必须在主线程通过 `permissionIdentityValid(key)`（见 `ChatPermissions.kt`）并校验 `UserConfig.selectedAccount == account.slot`。
2. **回调隔离便于离线回归**：所有新增网络/控制器写入都通过带默认值的回调对象注入（沿用 `ChatBusiness`、`ChatMessageActions`、`CloudHistoryLoader` 模式），确保未登录隔离测试设备可零网络验证完整 UI 状态机。
3. **默认参数向后兼容**：修改 `ReadOnlyDialogRows`、`CachedChatBody`、`ChatMessageActions` 签名时，所有新增参数必须提供默认值，避免破坏已有 13 项自动化回归。
4. **隐私与安全掩码保留**：会话预览、全局搜索摘要、批量复制均需复用 `cachedMessage` 的安全掩码（限时/剧透/受限消息不泄露原文），同时在 `canForward` / `copyText` 场景明确对齐 `PrivacyControls.canIgnoreNoForwards(...)` 策略。

---

## 3. 子任务 1.1：会话列表操作、新建入口与全局云端搜索

### 3.1 涉及文件
- **新增**：`TMessagesProj_App/src/debug/java/org/telegram/debug/DialogListActions.kt`
- **新增**：`TMessagesProj_App/src/debug/java/org/telegram/debug/GlobalSearch.kt`
- **修改**：`ReadOnlyDialogs.kt`、`ExpressiveDebugFragment.kt`、`ExpressiveDesign.kt`（补充图标：`EditSquare` / `Unpin` / `Unmute` / `MarkUnread` / `Clear`）

### 3.2 会话长按/多选操作设计
- **交互入口**：
  - 长按 `ReadOnlyDialogRows` 中的任意会话卡片（`combinedClickable(onClick = ..., onLongClick = ...)`）进入多选模式，也可在单条右侧或长按底部弹出操作菜单。
  - 进入多选模式后，顶部临时替换为上下文工具栏（显示已选数量、取消全选），支持批量执行：
    1. **置顶 / 取消置顶**：`MessagesController.pinDialog(dialogId, pin, inputPeer, 0)`（注意检查置顶数量上限，超限时展示明确错误提示而非静默失败）。
    2. **静音 / 取消静音**：`NotificationsController.getInstance(slot).muteDialog(dialogId, 0, mute)`。
    3. **归档 / 移出归档**：`MessagesController.addDialogToFolder(dialogIds, folderId, 0, peers, 0)`（归档 `folderId = 1`，主列表 `folderId = 0`；过滤“收藏消息”等不允许归档的特殊会话）。
    4. **标为已读 / 标为未读**：
       - 已读：沿用 `nativeMarkDialogAsRead(...)` 逻辑；
       - 未读：`MessagesController.markDialogAsUnread(dialogId, inputPeer, 0)`。
    5. **清空记录 / 删除会话**：必须弹出二次红色警示确认弹窗（私聊提供“同时为对方删除”选项，群/频道提示“退出群组/频道”），确认后群组 / 频道先向服务器退出（`leaveAndDeleteDialog`），再调用 `MessagesController.deleteDialog(dialogId, onlyHistory, revoke)`；`deleteDialog` 本身不会退出超级群和频道。
- **状态接口定义**（`DialogListActions.kt`）：
  ```kotlin
  internal class DialogListActions(
      val pin: suspend (Long, Boolean) -> Unit = { _, _ -> },
      val mute: suspend (Long, Boolean) -> Unit = { _, _ -> },
      val archive: suspend (List<Long>, Boolean) -> Unit = { _, _ -> },
      val markRead: suspend (List<Long>, Boolean) -> Unit = { _, _ -> },
      val delete: suspend (Long, Boolean, Boolean) -> Unit = { _, _, _ -> }
  )
  ```
- **状态清理**：切换账号、切换文件夹或退出列表时自动清空 `selectedDialogIds`。

### 3.3 新建聊天 FAB
- 在 `ExpressiveDebugFragment.kt` 处于首页会话列表且非多选模式时，在 `Scaffold.floatingActionButton` 放置 Expressive 圆角 FAB（`FloatingActionButton`，`shape = RoundedCornerShape(18.dp)`）。
- 点击后优先打开原版 `ContactsActivity(Bundle().apply { putBoolean("destroyAfterSelect", true); putBoolean("returnAsResult", false) })`（待阶段 2 完成 Expressive 联系人页后再切换为新版页面）。

### 3.4 全局云端搜索（`GlobalSearch.kt`）
- **当前局限**：`ReadOnlyDialogRows` 的搜索框仅在 `rows.filter { ... }` 中过滤本机内存里已加载的主列表/归档列表。
- **扩展方案**：
  - 搜索框输入防抖 `350ms`，长度 `>= 2` 时提供分组展示：
    1. **本机会话命中**（即时返回，沿用现有过滤）。
    2. **全局联系人与公开频道**（按需点击或自动请求 `TLRPC.TL_contacts_search`，过滤 `TL_community` 并检查 `AdFreeController` 屏蔽推广结果）。
    3. **云端消息命中**（按需展开或筛选 Tab「消息 / 媒体 / 链接」，请求 `TLRPC.TL_messages_searchGlobal`，分页参数 `offset_rate`、`offset_peer`、`offset_id`，超时 20s，支持显式重试与取消）。
  - 点击云端消息命中结果时，先校验 `peer` 已写入 `controller.putUsers/putChats`，再构造 `ChatSelection` 并传入 `initialAnchorMessageId` 直接定位到目标消息上下文（需同步扩展 `ChatSelection` 支持 `initialAnchorId: Int = 0`）。
  - **离线隔离**：无网络时保留本机会话过滤结果，云端分区显示非阻断提示「离线状态 · 仅展示本机会话」。

---

## 4. 子任务 1.2：消息多选与批量操作

### 4.1 涉及文件
- **修改**：`CachedChat.kt`、`ChatMessageActions.kt`、`ExpressiveDesign.kt`

### 4.2 状态与交互设计
- 在 `CachedChatBody` 中新增状态：`var selectedIds by remember(target) { mutableStateOf<Set<Int>>(emptySet()) }`。
- **进入方式**：
  1. 在消息气泡上长按（`combinedClickable`）或点击「操作」弹窗中的「多选消息」进入多选模式；
  2. 仅允许选择 `id > 0 && !service` 的普通消息；
  3. 选中态气泡使用 `primary` 2dp 边框 + 左侧勾选圆圈指示（不仅依赖颜色，满足无障碍要求）。
- **底部批量操作栏**（替换输入区）：
  - **批量复制**：按时间升序拼接所有选中消息的非空正文（含发送者前缀，遵循 `canForward` / `PrivacyControls.canIgnoreNoForwards(COPY, ...)` 校验），一次性写入剪贴板。
  - **批量转发**：仅当所选消息全部满足 `canForward` 时启用；复用 `ChatMessageActions.kt` 中已有的目标会话选择弹窗与二次确认弹窗，将 `ArrayList<MessageObject>` 按时间升序传给 `SendMessagesHelper.getInstance(slot).sendMessage(messages, targetDialogId, ...)`。
  - **批量删除**：仅当所选消息全部满足 `canDelete` 时启用；复用红色确认弹窗，收集 `ArrayList<Integer>` 后一次性调用 `MessagesController.deleteMessages(ids, randoms, encryptedChat, dialogId, ...)`，并支持 `canDeleteForAll` 全选判定。
- **退出与保护**：按系统返回键时优先退出多选模式（需在 `ExpressiveDebugFragment.onBackPressed` 中增加回调注册，顺序为：`键盘 → 媒体查看器 → 多选模式 → 聊天搜索 → 返回会话列表`）。

---

## 5. 子任务 1.3：聊天交互细节与实时状态

### 5.1 涉及文件
- **修改**：`ExpressiveDebugFragment.kt`、`CachedChat.kt`、`CachedMessageContent.kt`、`ChatBusiness.kt`、`ChatCloudHistory.kt`
- **新增**：`TMessagesProj_App/src/debug/java/org/telegram/debug/ChatHeaderState.kt`

### 5.2 具体能力拆解

1. **真实顶部状态副标题（`ChatHeaderState.kt`）**
   - 监听 `NotificationCenter.updateInterfaces` 与 `NotificationCenter.userInfoDidLoad` / `chatInfoDidLoad`：
     - **正在输入优先**：调用 `MessagesController.getInstance(slot).getPrintingString(dialogId, topicId, false)`，非空时高亮显示（如 `"林晓 正在输入…"`）。
     - **私聊**：根据 `TLRPC.User` 状态调用 `LocaleController.formatUserStatus(slot, user)`（在线、最近上线、最后上线时间、机器人标识）。
     - **群组/频道**：结合 `ChatFull.participants_count` / `online_count` 显示 `"X 位成员 · Y 人在线"` 或 `"X 位订阅者"`。
     - **收藏消息**：显示 `"个人云端收藏"`。
2. **回复引用点击跳转原消息**
   - 在 `CachedMessage` 补充 `replyToMsgId: Int = 0`（从 `message.reply_to?.reply_to_msg_id` 提取）。
   - `CachedMessageContent` 的回复引用卡片支持点击：
     - 若目标 `replyToMsgId` 已在当前 `messages` 中：平滑滚动 `position.animateScrollToItem(...)` 并赋予 2 秒临时高亮边框（`highlightMessageId`）。
     - 若不在当前窗口：调用 `history.open(replyToMsgId)` 从本地 SQLite 定位；若本地也不存在则提示「原消息未缓存，可先拉取云端历史」或按 `TL_messages_getMessages` 单条拉取。
3. **消息内实体交互（链接 / `@提及` / `#标签` / `/命令`）**
   - `CachedMessageContent.kt` 目前仅给 `http/https` 添加了 `LinkAnnotation.Url`。
   - 补齐 `LinkAnnotation.Clickable` 处理：
     - `@username`：通过 `MessagesController.openByUserName(...)` 或解析本地缓存用户进入会话；
     - `#hashtag`：展开会话内搜索并填入该标签；
     - `/bot_command`：在机器人/群聊中填充到输入草稿（不静默发送，遵循显式发送原则）；
     - `t.me` 链接：走安全的 `Browser.openUrl` / `LaunchActivity` 路由校验。
4. **置顶消息条（Pinned Message Bar）与置顶操作**
   - 读取 `ChatFull.pinned_msg_id` / `UserFull.pinned_msg_id`（已在 `ChatPermissions.kt` 中加载），在聊天区顶部显示单行折叠置顶条，点击跳转至置顶消息（复用回复跳转逻辑）。
   - 在 `ChatMessageActions` 补充 `canPin` 与 `pinMessage`，权限依据 `ChatObject.canUserDoAction(chat, ChatObject.ACTION_PIN)` 或私聊条件，确认后调用 `MessagesController.pinMessage(chat, user, msgId, unpin, oneSide, notify)`。
5. **滚动到底部悬浮按钮 & 新消息体验**
   - 通过 `derivedStateOf { position.firstVisibleItemIndex > 2 || hasNewer }` 控制右下角 `SmallFloatingActionButton`（向下箭头 + 未读计数角标）。
   - 当用户处于底部（`firstVisibleItemIndex == 0 && !hasNewer`）且收到当前会话 `didReceiveNewMessages` 时自动保持贴底；若正在回看历史消息则不强制拉回，仅更新角标。
6. **原生草稿双向云端同步（受控开关）**
   - 现状：`ChatDraftStore` 保存在本地 `expressive_chat_drafts`，原生草稿仅支持单向读取/合并。
   - 升级：在 `ChatBusiness` 新增可选回调 `syncNativeDraft: ((String, Int) -> Unit)?`：
     - 用户在输入防抖（1.5 秒）或离开聊天页时，若**无原生草稿冲突**且当前草稿未处于 `submission` 锁定态，调用 `MediaDataController.getInstance(slot).saveDraft(dialogId, topicId.toInt(), text, null, replyMsg, false, 0)`；
     - 若检测到原生草稿含富文本/引用/特效（`!native.simple`），严禁覆盖，保持现有冲突提示保护。

---

## 6. 子任务 1.4：媒体输入升级

### 6.1 涉及文件
- **修改**：`ChatAttachments.kt`、`CachedChat.kt`、`ChatBusiness.kt`、`ExpressiveDebugFragment.kt`
- **新增**：`TMessagesProj_App/src/debug/java/org/telegram/debug/ChatVoiceRecorder.kt`
- **新增**：`TMessagesProj_App/src/debug/java/org/telegram/debug/ChatEmojiPanel.kt`

### 6.2 相册多选与带说明发送
- **选图扩展**：
  - `attachmentIntent("图片")` 增加 `putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)`，在 `ExpressiveDebugFragment.onActivityResultFragment` 同时读取 `data.clipData`（上限 10 张，匹配 Telegram 单组相册限制）与 `data.data`。
  - `LocalChatDraft` 将 `attachment: DraftAttachment?` 升级为 `attachments: List<DraftAttachment> = emptyList()`（JSON 序列化向后兼容旧版单数 `"attachment"` 字段，确保升级后旧草稿不丢失）。
  - 预览条改为横向缩略图队列，支持单张预览、调整顺序、单独移除，并显示总大小。
- **原生发送对接**：
  - 1 个附件：继续走现有 `attachmentSendParams` → `SendMessagesHelper.sendMessage(params)`（带 `caption = draft.text`）。
  - 2–10 个图片/视频附件：构建 `ArrayList<SendMessagesHelper.SendingMediaInfo>`（首项写入 `caption = draft.text`），最终身份复核通过后调用 `SendMessagesHelper.prepareSendingMedia(AccountInstance.getInstance(slot), mediaList, dialogId, replyMsg, topMsg, ..., groupMedia = true, ...)`。
  - 发送前同样执行 `submission` 落盘锁，防止崩溃重发。

### 6.3 语音消息录制与试听（`ChatVoiceRecorder.kt`）
- **权限门禁**：检查 `Manifest.permission.RECORD_AUDIO`；未授权时走运行时权限申请（API 23+），被永久拒绝时给出明确引导，不崩溃。
- **录制与试听流程**（对齐 HTML v0.5）：
  - 点击/长按输入区麦克风按钮进入录制态（展示计时、波形指示、取消按钮、停止并试听按钮）；
  - 优先复用 `MediaController.getInstance().startRecording(...)` / `stopRecording(send, ...)`（或先录制到 `expressive-attachments` 临时 Opus/M4A 并在确认试听后交由 `SendMessagesHelper` 发送，以保持“确认后再发出”的统一安全策略）；
  - 校验群组 `ChatObject.canSendVoice(chat)` 权限与 `LocalChatMediaActive` 前台生命周期（退后台自动安全暂停/保存）。

### 6.4 Emoji 与基础贴纸/GIF 面板（`ChatEmojiPanel.kt`）
- 在输入框左侧提供表情图标按钮，点击切换软键盘与底部 Compose 面板（高度匹配 IME 或默认 `280.dp`，响应系统返回键优先收起面板）。
- **一期内容**：
  - **Emoji 标签**：常用分类 + 最近使用（读取 `Emoji.recentEmoji`）；点击直接插入 `draft.text` 光标位置。
  - **贴纸标签**：读取 `MediaDataController.getInstance(slot).getStickerSets(MediaDataController.TYPE_IMAGE)` 与最近贴纸 `getRecentStickers(MediaDataController.TYPE_IMAGE)`，展示缩略图网格，点击弹出预览并确认发送（校验 `ChatObject.canSendStickers(chat)`）。

---

## 7. 子任务 1.5：项目自有特色功能接入新版 UI

### 7.1 频道 Reaction 排行入口
- **触发条件**：`selection.kind == PeerKind.Channel`（且 `ChatObject.isChannelAndNotMegaGroup(chat)`）。
- **接入方式**：
  - 在 `CachedChat` 状态栏或顶部溢出菜单增加「Reaction 排行」入口（带图标与清晰文案）。
  - 点击时从当前已加载消息构建 `ArrayList<MessageObject>`（或直接传空列表由控制器拉取），通过宿主回调调用 `presentFragment(ChannelReactionRankActivity(-selection.dialogId, loadedMessageObjects))`（精确对齐 `ChatActivity.java:3978` 的构造签名）。
  - 从排行页点回或按返回键自动回到当前 Expressive 聊天页且保留原滚动位置与草稿。

### 7.2 隐私控制与去广告状态可见性
- 在 `CachedMessageContent.kt` / `ChatMessageActions.kt` 中：
  - 当会话存在 `chat.noforwards == true` 但 `PrivacyControls.canIgnoreNoForwards(COPY, msgObj)` 为真时，允许本机复制并显示小字提示「隐私控制已放行本机复制」；
  - 当 `SharedConfig.antiDeleteEnabled == true` 且本机归档 `LocalMessageArchive` 存在已撤回消息标记时，在气泡时间戳旁追加 `"· 已防撤回"` 徽标，与原版行为保持一致。

---

## 8. 测试与验收计划

### 8.1 自动化测试扩展
在 `TMessagesProj_App/src/androidTest/java/org/telegram/debug/` 新增 `DailyExperienceCheck.kt`，并在 `ReadOnlyDialogsCheck.kt` 与 `docs/design/check-cached-chat.mjs` 注册新阶段 `daily`：
1. **列表多选与操作状态机**：离线 fixture 验证长按多选、置顶/静音/归档/标已读/删除确认回调及账号切换清选态。
2. **全局搜索**：离线模拟本机命中 + 云端异步命中 + 离线降级态 + 点击跳转锚点定位。
3. **消息多选批量操作**：选中多条消息，验证批量复制剪贴板内容、批量转发确认、批量删除确认及系统返回退出多选。
4. **回复跳转与置顶条**：点击回复引用卡片与置顶条，验证 `LazyListState` 滚动与高亮状态；验证真实副标题格式化函数单元测试。
5. **多图草稿与向后兼容**：验证旧单图 JSON 反序列化迁移、多图（最多 10 张）增删与超限拒绝、退后台提交锁保留。
6. **回归保障**：既有 13 项检查（`navigation,permissions,fixture,restore,history,business,transfers,transfer-restore,route-a` + 200% LTR/RTL + 未登录空态）全部零回归通过。

### 8.2 完成定义（DoD）
- [ ] `:TMessagesProj_App:assembleAfatDebug` 与 `assembleAfatDebugAndroidTest` 零错误通过。
- [ ] `:TMessagesProj_App:dependencies --configuration afatReleaseRuntimeClasspath` 中 `androidx.compose` 命中为 `0`。
- [ ] API 35 隔离 AVD 全量阶段（含新增 `daily`）通过，`AndroidRuntime` 异常为 `0`，完成截图目视复核并归档至 `docs/design/evidence/telegram-daily-experience/`。
- [ ] 无未授权网络写操作；在已登录 MuMu 实例 0 上验证冷启动、顶部真实副标题、频道 Reaction 排行入口跳转与返回正常。
