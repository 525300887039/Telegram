# 08 · 日常主力可用性闭环与频道/社交体验精修（Phase 8 & Phase 9）

> 历史方案。对应提交 `ffe462d97`，文内 Phase 8 和 9 属于同一份方案。 [当前基线](../README.md) · [阶段索引](README.md)

本阶段承接 `29aaea1e7`（`feat(expressive): eliminate legacy chat fallbacks and add 11-item message parity`），将 Expressive 客户端从“功能完备”推进到“日常主力顺手可用”：在不修改 `TMessagesProj/` 底层模块的前提下，全部能力收敛在 `TMessagesProj_App/` 内完成。

---

## 一、Phase 8：日常主力可用性闭环

### 1.1 Expressive 体验偏好持久化（`ExpressivePreferences.kt`）
将日常对话与媒体的交互开关持久化在 `MessagesController.getGlobalMainSettings()` 中，并在 `ExpressiveSettingsScreen` 新增 **「聊天与媒体体验」** 卡片，同时提供纯 `SharedPreferences` 重载以便 JVM 单测隔离校验：

| Key | 默认值 | 设置项标题 | 行为说明 |
| --- | --- | --- | --- |
| `expressive_confirm_before_send` | `false` | 发送前二次确认 | 关闭时点击发送立即发出并清空当前草稿；开启时弹出确认核对弹窗（保留原生草稿变化校验） |
| `expressive_auto_download_media` | `true` | 自动下载可见媒体与头像 | 按需通过 `FileLoader` 预取列表/聊天中可见头像、照片、缩略图、贴纸与 GIF |
| `expressive_auto_mark_read` | `true` | 滚到底部自动标为已读 | 浏览至最新消息底部时经去抖动自动同步已读状态 |

### 1.2 Bot 内联按钮与回复键盘（`ChatBotKeyboards.kt`）
基于本仓库实际 `TL_keyboard` Schema 实现完整的解析、展示与交互：
- **内联按钮 (`TLRPC.TL_replyInlineMarkup`)**：遍历 `KeyboardInlineButtonRow` / `KeyboardInlineButton`，按 `InlineButtonType` 精确映射：
  - `TL_inlineButtonTypeCallback`：调用 `TLRPC.TL_messages_getBotCallbackAnswer` 并在聊天气泡/弹窗展示返回的通知、Alert 或跳转 URL。
  - `TL_inlineButtonTypeUrl` / `TL_inlineButtonTypeUrlAuth` / `TL_inlineButtonTypeWebView`：拉起链接打开回调。
  - `TL_inlineButtonTypeSwitchInline`：切换/预填 `@bot query` 到当前输入草稿。
  - `TL_inlineButtonTypeCopy`：复制到剪贴板并提示。
  - `TL_inlineButtonTypeUserProfile`：跳转到对应用户资料页。
  - `TL_inlineButtonTypeGame` / `TL_inlineButtonTypeBuy` / `TL_inlineButtonTypeDisabled`：展示明确提示或禁用态。
- **回复键盘 (`TLRPC.TL_replyKeyboardMarkup` / `Hide` / `ForceReply`)**：按时间倒序扫描最新入站消息的 `reply_markup`，支持 `resize`、`single_use`（点击后自动收起并发送文本）、`is_persistent` 与自定义 `placeholder`，对暂未支持的特权按钮（定位/手机号/投票/WebView）给出明确中文提示。

### 1.3 按需自动下载与贴纸/GIF 渲染（`ChatAutoDownload.kt` + `ChatAnimatedMedia.kt`）
- **可见项按需拉取**：
  - `ReadOnlyDialogs` 对话列表移除对 `null` 头像的负缓存，未命中本地文件时自动触发 `ChatAutoDownloadCoordinator.requestAvatarAutoDownload`。
  - `CachedChatBody` 对当前可见消息按策略触发 `requestMessageMediaAutoDownload`：照片、非条带缩略图、贴纸与 GIF（Wi-Fi 与移动网络区分上限）；严格禁止自动下载 `ttl_seconds > 0` 的限时私密媒体及非贴纸/非 GIF 大文件。
- **贴纸与 GIF 识别渲染**：
  - `CachedMessageContent.extractMedia` 优先识别 `TL_documentAttributeSticker`（静态 `.webp`、`RLottieNative` `.tgs`、`AnimatedFileNative` `.webm`）与 `TL_documentAttributeAnimated`（MP4/GIF 动图）。
  - `.webm` 带透明通道视频贴纸（`AV_PIX_FMT_YUVA420P`）严格按原始像素宽高分配 `Bitmap`，避免 `gifvideo.cpp` 跳过 `sws_scale` 导致尺寸不匹配；所有原生解码器采用双缓冲绘制并在前台失活/销毁时即时 `recycle()`。
  - 贴纸气泡采用无边框透明呈现，`LocalMediaViewer` 同步支持 GIF 与贴纸全屏查看及循环播放。

### 1.4 紧凑单行输入栏与一键直发（`CachedChat.kt` + `ChatVoiceRecorder.kt`）
- 折叠原先多行输入区域为单行输入栏：`+（附件与工具）` / `表情与贴纸` / `快捷键盘（若存在）` / 圆角输入框 / `发送`（有内容）或 `语音麦克风`（空输入）。
- 点击 `+` 展开紧凑工具面板，收纳 `选择图片`、`选择视频`、`选择文件`、`录制语音`、`定时/静音发送`，以及按需出现的 `原生草稿` 与 `提交副本`。
- 默认开启“一键直发”；当设置开启 `expressive_confirm_before_send = true` 时保留原有确认弹窗流程。

### 1.5 系统外部打开与保存到本地（`ExpressiveFileExport.kt` + `LocalMediaViewer.kt` + `ChatMessageActions.kt`）
- **系统打开 (`FileProvider`)**：复用现有 `${applicationId}.provider` 与 `provider_paths.xml` 中的 `<files-path name="cache" path="/cache/"/>`；若源文件位于私有目录外部，安全复制缓存至 `filesDir/cache/expressive-open/` 后调用 `Intent.ACTION_VIEW` + `FLAG_GRANT_READ_URI_PERMISSION`。
- **保存到本地 (`MediaStore`)**：API 29+ 写入 `MediaStore.Images` / `Video` / `Downloads`（`Telegram/` 子目录，`IS_PENDING` 事务提交）；API < 29 写入公开目录并触发媒体扫描。
- **受保护内容尊重**：严格联动 `message.source?.noforwards`、`MessagesController.isChatNoForwards` 与 `SharedConfig.protectedContentCopySaveEnabled`。

---

## 二、Phase 9：频道/社交体验精修

### 2.1 未加入公开频道/群组一键加入与 Bot `/start` 底部栏
- **状态判定 (`determineChatBottomBarMode`)**：当会话为未加入且未被封禁的公开频道/超级群（`chat.left && !chat.kicked && !chat.deactivated`）时，隐藏只读/禁用输入框，替换为 **「订阅频道」/「加入群组」** 底部操作条，调用 `TLRPC.TL_channels_joinChannel`（正确处理 `TL_chatInviteJoinResultOk` / `TL_chatInviteJoinResultWebView` 与 `INVITE_REQUEST_SENT` 审批提示）并自动刷新权限与列表。
- **Bot `/start` 入口**：扩展 `ExpressiveIntentRouter` 与 `ChatSelection` 透传 `t.me/<bot>?start=...` 参数；面对 Bot 且暂无历史消息或带有 `botStartParam` 时显示 **「开始 (`/start`)」** 按钮，支持 `TL_messages_startBot` 或直接发送 `/start`。

### 2.2 滚到底部自动标为已读与消除初始权限闪烁
- `ChatPermissions` 新增 `initialReady: Boolean = false` 与 `reload()`；进入会话时通过 `isPermissionMetadataCached` 同步检测收藏夹、`UserFull`、`ChatFull`（及未加入公开频道状态）是否已在本机就绪，命中则首帧直接 `ready = true`，彻底消除进入会话瞬间的 `"发送权限资料尚未就绪。"` 闪烁。
- `CachedChatBody` 在开启 `expressive_auto_mark_read`、页面前台激活、`!hasNewer`、滚至底部（`firstVisibleItemIndex <= 1`）且存在未读数/未读标记时，经 600ms 去抖与最近消息 ID 去重后静默调用已读同步。

### 2.3 静音/定时发送与正在输入状态广播
- `ChatBusiness` 引入 `SendOptions(notify, scheduleDate)` 与定时预设（10 分钟后 / 1 小时后 / 今晚 21:00 / 明天 09:00）及服务端范围校验（`[now + 60s, now + 365d]`），长按发送按钮或在 `+` 工具盘中选择静音/定时选项，贯穿文本消息 `SendMessageParams` 与媒体附件 `SendMessagesHelper.prepareSendingMedia`。
- 编辑文本时以 4 秒节流向 `MessagesController.sendTyping(..., 0, 0)` 广播“正在输入”状态（跳过收藏夹与纯广播频道），并在清空、发送、离开时调用 `cancelTyping`。
