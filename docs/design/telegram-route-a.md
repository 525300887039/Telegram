# 云端历史拉取、文件夹/归档与消息高频操作（路线 A）

状态：按需云端历史拉取与显式已读控制、会话列表文件夹/归档切换、聊天气泡复制/回复/编辑/转发/删除操作、增量构建、签名、release 依赖隔离及 API 35 全套 13 项隔离回归完成。基线提交：`6682d7b0d`（tag `milestone/expressive-ui-polish`）。

## 升级内容

- **云端历史按需拉取与显式已读（`TMessagesProj_App/src/debug/java/org/telegram/debug/ChatCloudHistory.kt`）**：
  - 新增 `CloudHistoryLoader` 状态控制器：沿用 `ChatPermissions.kt` 的账号/登录时期/应用锁身份校验（`permissionIdentityValid`）、20 秒超时、协程取消、并发去重、页面销毁隔离与显式错误重试。
  - `fetchNativeCloudHistory`：按会话类型发起只读 `TL_messages_getHistory`（普通会话）或 `TL_messages_getReplies`（话题群），不自动标记已读；收到响应后校验身份、安全写入用户/群组缓存（过滤 `TL_community`），调用 `MessagesStorage.putMessages(..., LOAD_BACKWARD, ...)` 落库并闭合缓存空洞，通过 `storageQueue` 同步屏障确保 SQLite 落库后再刷新界面。
  - 在 `CachedChat.kt` 中支持：本地缓存稀疏（`< 15` 条且无更早本机缓存）时自动执行一次只读云端拉取；状态栏提供「拉取云端」按钮，空态提供「从云端拉取消息」按钮，缓存缺口提供「部分消息未缓存 · 拉取缺失历史」按钮，缓存起点提供「加载更早云端消息」按钮（穷尽后显示「已加载全部云端历史」）。
  - 新增显式已读控制：不因打开会话而静默发送已读回执；仅在会话或话题存在未读计数/手动未读标记时，状态栏展示「标为已读」按钮，点击后校验账号与选中槽位再调用 `MessagesController.markDialogAsRead`。
- **会话列表文件夹与归档切换（`TMessagesProj_App/src/debug/java/org/telegram/debug/ReadOnlyDialogs.kt`）**：
  - 新增 `DialogFolder` 与 `ARCHIVE_FOLDER_ID`，监听 `NotificationCenter.dialogFiltersUpdated`，按只读快照聚合「全部」、用户 Telegram `DialogFilter` 文件夹（按 `order` 排序，统计未读数）与「归档」（`getDialogs(1)` 非空时显示）。
  - 文件夹选中态通过 `rememberSaveable` 隔离保存在每个账号的 `SaveableStateProvider` 中，切换账号或退出登录自动隔离/清理；`ReadOnlyDialogRows` 新参数全部带默认值，完全兼容既有只读列表测试。
- **消息高频操作（`TMessagesProj_App/src/debug/java/org/telegram/debug/ChatMessageActions.kt`）**：
  - 气泡底栏新增「操作」入口（`FlowRow` 防挤压布局），弹出 Expressive 操作面板：
    - **复制文字**：调用系统 `ClipboardManager` 复制正文，内联提示「已复制到剪贴板」（纯本机操作）。
    - **回复此消息**：写入本机草稿回复目标。
    - **编辑消息**：依据 `MessageObject.canEditMessage(chat)` 展示，打开编辑弹窗校验非空/字数上限（文字 4096 / 媒体说明 1024）与变更状态，点击「确认保存编辑」后经 `TL_messages_editMessage` 提交并将返回的 `TLRPC.Updates` 交由 `MessagesController.processUpdates` 刷新本地存储。
    - **转发消息**：依据 `noforwards` 与 `MessageObject.canForwardMessage()` 展示，打开可搜索目标会话选择器（置顶「收藏消息」），选择后进入二次确认弹窗「转发消息确认」并校验目标发送限制，点击「确认转发」调用 `SendMessagesHelper.sendMessage`。
    - **删除消息**：依据 `MessageObject.canDeleteMessage` 展示，打开红色警示确认弹窗（私聊/允许撤回的群组提供「同时为对方删除」勾选框），点击「确认删除」调用 `MessagesController.deleteMessages`。
  - 在 `ExpressiveDesign.kt` 补充零依赖矢量图标：`Cloud`、`DoneAll`、`MoreVert`、`Copy`、`Edit`、`Delete`、`Forward`、`Archive`。

## 产物与验证

- **增量构建**：`:TMessagesProj_App:assembleAfatDebug` 与 `:TMessagesProj_App:assembleAfatDebugAndroidTest` 均通过；**无共享生产 Java 修改，无新增 Gradle 依赖**。
- **release 依赖检查**：`:TMessagesProj_App:dependencies --configuration afatReleaseRuntimeClasspath` 报告成功，`androidx.compose` 与 `FAILED` 命中数为 `0`（未执行完整 release 构建）。
- **APK 身份与签名**：
  - 主 APK：`TMessagesProj_App/build/outputs/apk/afat/debug/app.apk`（副本 `app-expressive-route-a.apk`），SHA256 `8334ec8e336e5c89a453a7efaef449269443b8a7787fe7b57cb08c340b577a78`，`apksigner verify` v1/v2 签名验证通过。
  - 测试 APK：`TMessagesProj_App-afat-debug-androidTest.apk`，SHA256 `d3295e49648089f52d29d058f66cc374c300fe3888ef910faeeb29b33a90cec8`。
- **API 35 隔离回归（临时无登录 AVD，412×892 / density 160，未触动用户原有 AVD 与 MuMu）**：
  - 新增 `RouteACheck.kt`（`check-cached-chat.mjs` `route-a` 阶段）：覆盖 `CloudHistoryLoader` 全状态机、文件夹与归档切换、云端拉取/错误重试/缺口补拉/历史穷尽、显式标为已读、剪贴板复制、编辑保存、转发目标选择与确认、删除确认，全部通过。
  - 既有全部 12 项回归（`navigation,permissions,fixture,restore,history,business,transfers,transfer-restore`、默认只读列表 fixture、200% 字号 LTR/RTL 布局与键盘避让、未登录空态）全部通过。
  - 气泡底栏 `FlowRow` 优化后在最终 APK 上复跑了 `route-a,fixture,history,business,transfers` 并目视复核更新后的实机截图，证据位于 `docs/design/evidence/telegram-route-a/api35/`；进程 `AndroidRuntime` 错误日志为 `0`。

## 边界说明

- 本轮隔离自动化均在未登录隔离设备上运行，**未对真实账号执行任何云端编辑、删除、转发、标为已读或发送操作**。
- 已通过 `adb install -r` 覆盖安装至已登录的 MuMu 实例 0（`127.0.0.1:16384`，保留账号与数据），设备 `base.apk` 与本地构建 SHA256 一致（`8334ec8e336e5c89a453a7efaef449269443b8a7787fe7b57cb08c340b577a78`），`MAIN/LAUNCHER` 冷启动耗时 `1530ms`，`AndroidRuntime` 日志中 Telegram 错误为 `0`；未在真实账号自动执行写操作或媒体下载。
- 尚未在真机验收；API 21 本轮未单独重跑（共享生产代码与 minSdk 21 约束未变）。
