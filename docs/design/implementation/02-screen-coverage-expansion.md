# 阶段 2 实现文档：扩展新版页面覆盖面

> 历史方案。阶段 02 的导航设计基于旧 Debug 宿主。 [当前基线](../README.md) · [阶段索引](README.md)

- **阶段定位**：将 Expressive 界面从“仅有会话列表 + 聊天页”扩展到完整的高频闭环页面，减少日常使用中向原版 UI 的来回割裂跳转。
- **前置依赖**：阶段 1（[01-daily-chat-experience.md](01-daily-chat-experience.md)）完成，特别是 `ChatSelection`、`DialogListActions` 与返回栈钩子就绪。
- **对应设计基线**：HTML [v0.4 群组/话题/频道管理原型](../../../designs/tg-expressive/v4/README.md)，总计划 [expressive-redesign-plan.md](../expressive-redesign-plan.md) 的 F01 / F04 / F05 / F06 / F07 / F12 / F13 / F15 模块。

---

## 1. 现状缺口与路由重构前置

### 1.1 当前页面覆盖缺口
当前 [ExpressiveDebugFragment.kt](https://github.com/525300887039/Telegram/blob/7ac635f5ca42d9a19c3fefa29701576c91f6bf16/TMessagesProj_App/src/debug/java/org/telegram/debug/ExpressiveDebugFragment.kt) 仅通过两个状态变量（`inChat: Boolean`、`cachedChat: ChatSelection?`）驱动单级页面切换：
- 底部导航栏「联系人」「设置」点击后直接调用 `presentFragment(ContactsActivity(...))` / `presentFragment(SettingsActivity())` 跳回原版；
- 聊天顶部头像/标题不可点击，没有会话/群组/频道资料页、共享媒体页、成员/话题管理页或频道评论区。

### 1.2 统一导航栈设计（前置重构）
新增 `TMessagesProj_App/src/debug/java/org/telegram/debug/ExpressiveNavigation.kt`，将页面导航收敛为强类型、可保存的路由栈，为阶段 4 的大屏双栏布局打下基础：

```kotlin
internal enum class HomeTab { Chats, Contacts, Settings }

internal sealed interface ExpressiveDestination {
    data object Home : ExpressiveDestination
    data class Chat(val selection: ChatSelection, val initialAnchorId: Int = 0) : ExpressiveDestination
    data class Profile(val selection: ChatSelection) : ExpressiveDestination
    data class GroupManagement(val selection: ChatSelection, val initialSection: ManageSection = ManageSection.Members) : ExpressiveDestination
    data class ChannelComments(val selection: ChatSelection, val channelMessageId: Int, val discussionDialogId: Long) : ExpressiveDestination
}

internal enum class ManageSection { Members, Requests, Topics }
```

- **返回键统一调度**：`ExpressiveDebugFragment.onBackPressed` 按固定优先级处理：`软键盘 → 页面内弹层/多选/查看器 → Expressive 路由栈出栈 → 首页切回 Chats Tab 或移至后台（launcherHome）`。
- **原版二级页桥接原则**：对于复杂且低频的原生流程（如通话、Stories 发布、二维码扫码、WebView Mini Apps、两步验证设置等），保留显式入口通过 `presentFragment(...)` 打开原版页面，返回后精确恢复当前 `ExpressiveDestination` 栈。

---

## 2. 子任务 2.1：会话 / 群组 / 频道资料页与共享媒体

### 2.1 涉及文件
- **新增**：`TMessagesProj_App/src/debug/java/org/telegram/debug/ExpressiveProfile.kt`
- **新增**：`TMessagesProj_App/src/debug/java/org/telegram/debug/SharedMediaRepository.kt`
- **修改**：`ExpressiveDebugFragment.kt`、`ExpressiveDesign.kt`

### 2.2 资料页信息结构（按 `PeerKind` 自适应）
点击聊天页 `TopAppBar` 标题/头像进入 `ExpressiveDestination.Profile(selection)`：

1. **顶部英雄卡（Expressive 大圆角卡片）**：
   - 大尺寸 `ExpressiveAvatar`（`76.dp`，点击放大查看高清本地头像）、名称、身份徽标（机器人/认证/频道/话题群）、实时状态（私聊在线状态 / 群成员数 / 频道订阅数）。
   - 快捷操作胶囊行（`FlowRow`，均保持 `>= 48.dp` 触达高度）：
     - **静音 / 取消静音**：复用 `NotificationsController.muteDialog`；
     - **会话内搜索**：返回聊天页并自动展开搜索框；
     - **语音通话 / 视频通话**（私聊/群组可用时）：桥接原生 `VoIPHelper.startCall(...)`；
     - **群管理**（仅管理员可见）：跳转 `ExpressiveDestination.GroupManagement`；
     - **Reaction 排行**（仅频道可见）：打开 `ChannelReactionRankActivity`。
2. **基础信息卡片**：
   - 私聊：用户名 `@username`（点击复制）、简介 `UserFull.about`、手机号（存在时）、共同群组数量（`UserFull.common_chats_count`）。
   - 群组/频道：简介 `ChatFull.about`、公开链接或邀请链接（权限允许时）、关联讨论群入口（频道 `ChatFull.linked_chat_id != 0` 时直接可进）。
   - 危险操作区：私聊「屏蔽/解除屏蔽」（`MessagesController.blockPeer` / `unblockPeer`）、群组/频道「退出群组/取消订阅」（二次红色确认弹窗）。
3. **共享媒体分页区（`SharedMediaRepository.kt`）**：
   - Tab 分栏：`图片与视频` / `文件` / `链接` / `语音`。
   - 计数拉取：调用 `TLRPC.TL_messages_getSearchCounters`（传入 `TL_inputMessagesFilterPhotoVideo`、`TL_inputMessagesFilterDocument`、`TL_inputMessagesFilterUrl`、`TL_inputMessagesFilterVoice`）。
   - 分页内容拉取：调用 `TLRPC.TL_messages_search`（`offset_id` 翻页，每页 30 条），复用 `CloudHistoryLoader` 的 20s 超时、协程取消与账号身份校验模式。
   - 点击图片/视频：复用 `LocalMediaViewer`（未缓存则展示显式下载按钮，不静默偷跑流量）；点击文件/链接/语音：展示下载/播放或提供「定位到原消息」跳回聊天并锚定该 `messageId`。

---

## 3. 子任务 2.2：群组、话题与频道管理（对齐 HTML v0.4）

### 3.1 涉及文件
- **新增**：`TMessagesProj_App/src/debug/java/org/telegram/debug/GroupManagement.kt`
- **新增**：`TMessagesProj_App/src/debug/java/org/telegram/debug/ChannelComments.kt`

### 3.2 权限驱动渲染规则（核心不变量）
严格按照 v0.4 设计规范，按角色与细粒度权限动态显隐操作，且后端提交前再次复核权限：
- 角色判定：`creator`（所有者）、`admin_rights != null`（管理员）、普通成员；
- 4 项独立权限开关对应原生辅助函数：
  1. 封禁/禁言成员：`ChatObject.canBlockUsers(chat)`
  2. 审批加入申请：`ChatObject.canAddUsers(chat)`
  3. 管理话题：`ChatObject.canManageTopics(chat)`
  4. 频道发布/编辑：`ChatObject.canPost(chat)`

### 3.3 管理能力模块
1. **成员列表与禁言管理（`ManageSection.Members`）**：
   - 分页拉取 `TLRPC.TL_channels_getParticipants`（支持关键词搜索 `TL_channelParticipantsSearch` 与角色筛选：全部/管理员/受限成员）；基础普通群直接读 `ChatFull.participants`。
   - 具备 `canBlockUsers` 权限时，点击普通成员弹出 Expressive 操作面板：
     - **禁言 1 小时 / 24 小时 / 永久** 或 **解除限制**：构造 `TLRPC.TL_channels_editBanned`（设置 `TLRPC.TL_chatBannedRights` 的全部 `send_*` 子项与 `until_date`；只设 `send_messages` 会在序列化时被重算成空限制），二次确认后提交并通过 `MessagesController.processUpdates` 同步。
     - **移出群组**：红色确认弹窗后提交 `view_messages = true`。
   - 失败/离线保护：请求失败时保留当前列表与搜索词，给出明确错误原因与重试按钮，不篡改本地状态。
2. **加入申请审批（`ManageSection.Requests`）**：
   - 拉取待审列表：`TLRPC.TL_messages_getChatInviteImporters`（`requested = true`，`limit = 30`）。
   - 每条申请展示头像、姓名、简介、申请时间与「同意 / 拒绝」按钮。
   - 提交调用 `TLRPC.TL_messages_hideChatJoinRequest`（`approved = true/false`），成功后局部移除并更新待审计数；失败保留原记录并提示重试。
3. **话题群管理（`ManageSection.Topics`）**：
   - 仅当 `ChatObject.isForum(chat) && !ChatObject.isMonoForum(chat)` 时显示。
   - 复用 `MessagesController.topicsController.getTopics(chat.id)`，展示话题列表（置顶/已关闭/未读数）。
   - 具备 `canManageTopics` 时支持：**重命名话题**、**关闭/重新开放话题**、**置顶话题**，提交 `TL_forum.TL_messages_editForumTopic`（同步更新 `TopicsController` 并触发 `NotificationCenter.topicsDidLoaded`）。
4. **频道评论与关联讨论上下文（`ChannelComments.kt`）**：
   - 在频道消息气泡底部，若存在 `message.replies?.comments == true` 且 `replies.channel_id != 0L`，展示 `评论 · N` 胶囊按钮。
   - 点击后通过 `TLRPC.TL_messages_getDiscussionMessage` 获取讨论群锚点消息，进入 `ExpressiveDestination.ChannelComments`，复用 `CachedChatBody` 的气泡、云端分页与发送确认能力；返回后精确还原频道原滚动位置。

---

## 4. 子任务 2.3：Expressive 联系人页

### 4.1 涉及文件
- **新增**：`TMessagesProj_App/src/debug/java/org/telegram/debug/ExpressiveContacts.kt`
- **修改**：`ExpressiveDebugFragment.kt`

### 4.2 功能与数据来源
点击底栏「联系人」切换至 `HomeTab.Contacts`（不再直接跳转原版 `ContactsActivity`）：
- **数据源**：读取 `ContactsController.getInstance(selected.slot).contacts`（监听 `NotificationCenter.contactsDidLoad` 与 `updateInterfaces`），零主动网络请求即可离线展示已同步联系人。
- **顶部快捷入口**：
  - 胶囊搜索框（按姓名、用户名、手机号过滤）；
  - 排序切换 Chip：`按最近上线` / `按姓名首字母`；
  - 快捷操作行：`新建群组`、`新建频道`、`添加联系人`（先桥接原生 `GroupCreateActivity` / `ChannelCreateActivity` / 添加联系人弹窗，创建完成后自动打开对应会话）。
- **联系人行**：`ExpressiveAvatar` + 姓名 + 在线状态（`LocaleController.formatUserStatus`），点击直接进入 `ExpressiveDestination.Chat`。
- **空态与权限提示**：未同步通讯录或无联系人时展示友好空态与「前往原生同步/邀请」入口。

---

## 5. 子任务 2.4：Expressive 设置页与账号中心

### 5.1 涉及文件
- **新增**：`TMessagesProj_App/src/debug/java/org/telegram/debug/ExpressiveSettings.kt`
- **修改**：`ExpressiveDebugFragment.kt`

### 5.2 模块分组（Expressive 分组卡片布局）
点击底栏「设置」切换至 `HomeTab.Settings`，采用 Material 3 Expressive 分组容器卡片：

1. **当前账号与多账号管理卡**：
   - 展示当前登录账号头像、昵称、手机号、`@username`、简介；
   - 多账号槽位快速切换列表（调用宿主 `LaunchActivity.switchToAccount(slot, true)`，严格遵守现有账号切换不越权修改 `UserConfig.selectedAccount` 的原则）；
   - 「添加账号」（跳转原生 `LoginActivity`）与「打开原版完整首页」（复用 `ExpressiveLauncher.openNative`）。
2. **Expressive 界面偏好卡**：
   - 主题模式：`跟随系统` / `浅色` / `深色`（替换原先顶栏临时「浅色/深色」文字按钮，顶栏更清爽）；
   - 动态取色（Android 12+ 可见）：开关控制 `ExpressiveTheme(dynamicColor = ...)`；
   - （阶段 3 上线后在此挂载）「默认使用 Expressive 界面」主开关。
3. **本分支增强功能专卡（直接读写 `SharedConfig`）**：
   将本仓库已合入的 4 大自定义能力统一收拢到 Expressive 原生开关卡中，无需再去原版设置深层查找：
   - **去广告模式**：`SharedConfig.adFreeEnabled`（复用 `SharedConfig.setAdFreeEnabled(...)`）；
   - **下载速度提升**：分段按钮 `关闭 / 均衡 / 极速`（对应 `DOWNLOAD_SPEED_BOOST_NONE / AVERAGE / EXTREME`）；
   - **隐私控制子面板**：
     - 防撤回开关（`SharedConfig.antiDeleteEnabled`）与保留被删媒体（`keepDeletedMediaEnabled`）；
     - 阅后即焚重复查看（`repeatViewOnceEnabled`）；
     - 受保护内容允许复制保存（`protectedContentCopySaveEnabled`）与转发副本（`protectedContentSendCopyEnabled`）；
     - 禁用截屏保护 `FLAG_SECURE`（`disableFlagSecureEnabled`）；
     - 本地归档保留天数（`localArchiveRetentionDays`）。
4. **Telegram 系统设置入口卡（精准桥接原生二级页）**：
   - `通知与声音` → `NotificationsSettingsActivity()`
   - `隐私与安全` → `PrivacySettingsActivity()`
   - `数据与存储` → `DataSettingsActivity()`
   - `设备与登录会话` → `SessionsActivity(0)`
   - `代理设置` → `ProxyListActivity()`
   - `语言` → `LanguageSelectActivity()`
   - 点击后使用 `presentFragment(...)` 打开对应原生二级页，返回直接回到 Expressive 设置 Tab。

---

## 6. 测试与验收计划

### 6.1 自动化测试扩展
在 `TMessagesProj_App/src/androidTest/java/org/telegram/debug/` 新增 `ScreenCoverageCheck.kt`，并在 `ReadOnlyDialogsCheck.kt` 与 `check-cached-chat.mjs` 新增阶段 `screens`：
1. **统一导航栈与返回键**：验证 `Home → Chat → Profile → GroupManagement` 多级压栈与逐级出栈、账号变化自动清栈回到安全态。
2. **资料页与共享媒体**：离线注入用户/群组/频道三种资料 fixture 与共享媒体分页数据，验证角色权限差异显示、空态/错误重试态。
3. **群组/话题/频道管理状态机**：模拟所有者/管理员/普通成员 3 种角色与 4 项权限开关切换，验证禁言确认、加入申请同意/拒绝失败保留原项、话题关闭/重命名状态刷新。
4. **联系人页与设置页**：验证联系人搜索与排序切换、设置页主题/动态取色及 `SharedConfig` 增强开关读取（离线 fixture 模式不污染持久化真机配置）。

### 6.2 完成定义（DoD）
- [ ] 底栏 `消息 / 联系人 / 设置` 全部由 Expressive 原生 Compose 承接，且原生二级页往返无栈错乱。
- [ ] 聊天 → 资料页 → 共享媒体 / 群管理 / 频道评论全链路在离线 fixture 回归通过。
- [ ] `:TMessagesProj_App:assembleAfatDebug`、`assembleAfatDebugAndroidTest` 与 `afatReleaseRuntimeClasspath` 零 Compose 检查通过。
- [ ] 截图证据归档至 `docs/design/evidence/telegram-screen-coverage/`，并完成 200% 字号 LTR/RTL 布局复核。
