# 09 · 日常主力体验完整度补齐（P0 / P1 / P2 专项实现文档）

> 历史方案。对应提交 `802cf0ec4`，下文的问题列表描述修改前的状态。 [当前基线](../README.md) · [阶段索引](README.md)

本文档承接 [08-expressive-daily-driver-and-channel-polish.md](08-expressive-daily-driver-and-channel-polish.md)（基线提交 `ffe462d97`），系统化梳理独立版 Telegram Expressive 客户端在代码审计中发现的 **P0 阻断项、P1 高频日常摩擦项、P2 细节收口项**，并给出可逐项落地实施、单元测试与真机回归的完整工程方案。

---

## 一、审计基线与问题分级总览

| 分级 | 编号 | 问题摘要 | 原代码定位 / 现状 | 解决目标 |
| --- | --- | --- | --- | --- |
| **P0** | **P0-1** | Android 13+ 未申请 `POST_NOTIFICATIONS` 运行时权限，新装机默认屏蔽推送与来电提醒 | `ExpressiveActivity.kt` 仅注册了 `RECORD_AUDIO`，从未请求通知权限 | 登录后首次自动引导授权，并提供通知页一键授权/系统跳转 |
| **P0** | **P0-2** | 对话列表硬截断在前 100 条，无法翻页加载更早会话 | `ReadOnlyDialogs.kt:109-112, 211` 仅空列表加载 `100` 条，无滚底分页 | 监听列表末项可见性，自动/手动触底调用 `loadDialogs(..., -1, 100, true)` 分页续载 |
| **P0** | **P0-3** | 缺少账号退出登录、编辑个人资料（头像/姓名/简介/用户名）与设置页 2FA 密码管理 | `ExpressiveSettings.kt` 账号中心仅有切换/添加，无登出与个人编辑；隐私页缺云端 2FA 设置 | 实现 `performExpressiveLogout`、`ExpressiveEditProfileScreen` 与 `TwoStepPasswordCard` |
| **P0** | **P0-4** | 语音录制输出 `.m4a`（AAC）且无波形，跨端播放存在兼容性风险 | `ChatVoiceRecorder.kt` 使用 `MediaRecorder(MPEG_4/AAC)`，`ChatAttachments.kt` 以 `voice=true` 发送 `audio/mp4` | 封装 `MediaController` 原生 JNI `Opus` 录音引擎输出 `audio/ogg` + 真实 5-bit `waveform`（失败平滑回退 AAC） |
| **P0** | **P0-5** | 视频通话无画面渲染、`voip_answer` 来电按钮未直通接听、群资料页误显无效通话按钮 | `ExpressiveCallOverlay.kt` 仅有语音控制卡；`ExpressiveIntentRouter.kt` 未处理 `voip`/`voip_answer`；`ExpressiveProfile.kt:143` | 接入 `TextureViewRenderer` 远端/本地预览与镜头控制；处理 `voip_answer` 一键接听；关闭群组无效通话按钮 |
| **P1** | **P1-1** | 贴纸/GIF 面板冷缓存空白、不会实时刷新，且无视 `expressive_confirm_before_send = false` | `ChatEmojiPanel.kt:84-158, 384-462` 截取前 5 套，无通知监听、无预取且必弹确认 | 监听 `stickersDidLoad`/`recentDocumentsDidLoad`/`fileLoaded`，按需预取缩略图，贴纸包全量 Tab 切换，`@gif` 在线搜索，尊重免确认直发 |
| **P1** | **P1-2** | 定时消息发出后无法查看队列、立即发送或取消删除 | `ChatBusiness.kt` 已发定时消息，缺 `TL_messages_getScheduledHistory` 队列 UI | 新增 `ChatScheduledQueueDialog` 与聊天页「定时消息 · N」入口，支持查看/立即发送/删除 |
| **P1** | **P1-3** | 缺少直接拍照/录像发送入口 | `ChatAttachments.kt:38-44` 仅 `ACTION_OPEN_DOCUMENT` 文件选择 | 在 `ExpressiveActivity` 注入 `LocalCameraCapturer`（`TakePicture`/`CaptureVideo` + `FileProvider`），在 `+` 面板提供拍照与录像 |
| **P1** | **P1-4** | 输入辅助（`@` 提及、`/` 命令、`@bot` Inline Bot、发送端富文本格式工具栏）缺失；平板双栏下体验开关不即时刷新 | `CachedChat.kt:238` 一次性读取偏好，缺提及/命令/格式实体构造 | `ExpressivePreferences` 内存响应式状态；`ChatInputAssist` 提供 `@` / `/` / `@bot` 补全与 UTF-16 安全富文本格式实体 |
| **P1** | **P1-5** | 对话文件夹仅只读、登录页缺少 QR 二维码扫码登录 | `ReadOnlyDialogs.kt` 仅展示文件夹；`ExpressiveAuth.kt` 仅手机号登录 | 新增 `ExpressiveFoldersSettingsScreen`（文件夹增删改排序）与 `ExpressiveQrAuthPanel`（`exportLoginToken` + `TelegramQRCodeWriter`） |
| **P2** | **P2-1** | 残留两处 `"原版"` 错误提示文案 | `ChatPermissions.kt:121`、`GroupManagement.kt:220` | 替换为独立版准确提示文案，源码扫描保持 0 处 `"原版"`/`"原会话"` 残留 |
| **P2** | **P2-2** | 无 GMS/国产后台限制下缺少推送通道状态可视化与省电白名单引导 | `ExpressiveSettingsAccountPrivacy.kt` 通知页未展示 FCM/保活与电池优化状态 | 在「通知与声音」顶卡展示系统权限、FCM 注册状态、`keepAliveService` 开关与一键忽略电池优化 |

---

## 二、P0 阻断级问题详细设计与实施规范

### 2.1 P0-1 + P2-2：Android 13+ 通知权限与推送/保活通道引导
- **涉及文件**：
  - `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt`
  - `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettingsAccountPrivacy.kt`
- **实现细节**：
  1. 在 `ExpressiveActivity` 新增 `LocalNotificationPermissionRequester` CompositionLocal 与 `notificationPermissionLauncher`（`ActivityResultContracts.RequestPermission()`）。
  2. 提供纯检查函数 `hasPostNotificationsPermission(context)`：`API < 33` 依据 `NotificationManagerCompat.from(context).areNotificationsEnabled()`，`API >= 33` 同时检查 `Manifest.permission.POST_NOTIFICATIONS`。
  3. 当存在已激活登录账号、系统未开启 `POST_NOTIFICATIONS`、非 `DEBUG_EXPRESSIVE` 调试入口且 `expressive_notif_perm_prompted_v1` 为 `false` 时，首屏进入后调用一次申请并记录已提示标记，避免拒绝对话框死循环骚扰。
  4. 在 `ExpressiveNotificationsSettingsScreen` 顶部添加 **「系统通知权限与推送通道」** 卡片：
     - 展示通知权限状态、FCM 注册态（`SharedConfig.pushString` / `pushStringStatus`）、`SharedConfig.keepAliveService` 后台常驻连接开关，以及 `PowerManager.isIgnoringBatteryOptimizations` 检测与一键跳转系统电池白名单设置（`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 回退 `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`）。

### 2.2 P0-2：对话列表无限滚动分页加载
- **涉及文件**：`TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt`
- **实现细节**：
  1. 抽取可单测函数 `shouldLoadMoreDialogs(totalCount: Int, lastVisibleIndex: Int, isLoading: Boolean, endReached: Boolean, threshold: Int = 12): Boolean`。
  2. 根据 `activeFolderId` 确定主分页目标 `targetFolderId`（`ARCHIVE_FOLDER_ID -> 1`，其他 `-> 0`）；同时在自定义文件夹视图下保持主列表续载。
  3. 分页触发调用 `controller.loadDialogs(targetFolderId, -1, 100, true)`（注意传 `offset = -1` 才会读取 `MessagesController.nextDialogsCacheOffset` 续载下一页本地缓存，缓存耗尽后由原生控制器自动发 `TL_messages_getDialogs` 拉取云端下一页）。
  4. 在 `ReadOnlyDialogRows` 中通过 `snapshotFlow { position.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }` 自动触发 `onLoadMore()`，列表尾部同时渲染加载状态与兜底「加载更多会话」按钮，并修复 `onRefresh()` 允许在已有会话时触发手动增量同步。

### 2.3 P0-3：账号退出登录、个人资料编辑与设置页 2FA 密码管理
- **涉及文件**：
  - 新增 `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveAccountProfileEdit.kt`
  - 新增 `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveTwoStepSettings.kt`
  - 修改 `ExpressiveNavigation.kt`、`ExpressiveSettings.kt`、`ExpressiveSettingsAccountPrivacy.kt`、`ExpressiveRoot.kt`
- **实现细节**：
  1. **退出登录 (`performExpressiveLogout`)**：清理对应账号本地草稿与 `ExpressiveBitmapCache`，调用 `MessagesController.getInstance(slot).performLogout(1)`，重置导航栈并递增 `accountRevision`（若无剩余账号则无缝进入登录界面，有其他账号则切至下一个激活槽位）。
  2. **个人资料编辑 (`ExpressiveEditProfileScreen`)**：
     - 姓名与简介调用 `TL_account.updateProfile`（`flags = 1 or 2 or 4`）更新并同步本地 `User`/`UserFull`；
     - 用户名实时校验规则 `validateTelegramUsername`（空或 `[A-Za-z][A-Za-z0-9_]{4,31}`），支持 `TL_account.checkUsername` 检查可用性与 `TL_account.updateUsername` 提交；
     - 头像更换通过 `LocalImageUriPicker` -> `ImageLoader.scaleAndSaveImage(bitmap, 800f, 800f, 80, false, 320, 320)` -> `MessagesController.getInstance(slot).uploadAndApplyUserAvatar(size.location)` 上传生效。
  3. **云端二步验证 (`TwoStepPasswordCard`)**：
     - 进入时拉取 `TL_account.getPassword`；
     - 使用 `buildSaltedKdfAlgo` 为服务端 `new_algo` 追加 32 字节安全随机盐；
     - 支持首次开启、修改密码/提示词、关闭 2FA 三种状态机，`SRPHelper.getX` / `startCheck` / `getVBytes` 严格在校验当前选定账号后执行，遇 `SRP_ID_INVALID` 自动重拉挑战重算一次。

### 2.4 P0-4：语音录制切换为原生 `audio/ogg`（Opus）+ 真实 Waveform
- **涉及文件**：
  - `TMessagesProj/src/main/java/org/telegram/messenger/MediaController.java`
  - `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAttachments.kt`
  - `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatVoiceRecorder.kt`
- **实现细节**：
  1. 在 `MediaController.java` 中暴露线程安全封装 `startOpusRecord(String, int)`、`writeOpusFrame(ByteBuffer, int)`、`stopOpusRecord()`（委托现有 native JNI `startRecord` / `writeFrame` / `stopRecord`）。
  2. `ChatVoiceRecorder.kt` 优先用 `AudioRecord`（48kHz / Mono / PCM16）配合 1920 字节 DirectByteBuffer 按 20ms 帧写入 `.ogg` 文件，停止后调用 `MediaController.getWaveform(path)` 提取真实 5-bit 波形数据（若设备或单元测试环境 JNI 不可用则自动回退 `MediaRecorder` `.m4a`）。
  3. `DraftAttachment` 增加可空字段 `val waveform: ByteArray? = null` 及纯 Kotlin Base64 草稿序列化兼容；`attachmentSendParams` 为 `TL_documentAttributeAudio` 写入 `voice = true`、精确 `duration` 与 `flags = flags or 4` + `waveform`。

### 2.5 P0-5：视频通话画面渲染、`voip_answer` 一键接听与群资料页修正
- **涉及文件**：
  - `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveIntentRouter.kt`
  - `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt`
  - `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveCallOverlay.kt`
  - `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveProfile.kt`
- **实现细节**：
  1. `ExpressiveIntentRouter` 解析 `action == "voip"` 与 `"voip_answer"` 为 `ExpressiveIncomingAction.VoipCall(autoAnswer)`；`ExpressiveRootScreen` 收到 `autoAnswer = true` 后先确认音频/相机权限并直接触发接听。
  2. `ExpressiveCallOverlay` 在非来电等待态且 `isVideo || localVideoActive || remoteVideoActive` 时，挂载全屏远端与右上角小窗本地 `org.webrtc.TextureViewRenderer`，绑定 `VideoCapturerDevice.getEglBase().eglBaseContext` 与 `VoIPService.setSinks(local, remote)`（销毁时先 `setSinks(null, null)` 再 `release()`）；并新增「开启/关闭摄像头」和「翻转镜头」按钮。
  3. `ExpressiveProfile.kt:143` 将群组 `canCall` 置为 `false`，仅私聊展示语音/视频通话按钮，杜绝无效弹窗报错。

---

## 三、P1 高频顺手度升级详细设计与实施规范

### 3.1 P1-1：贴纸 / GIF 面板改造（`ChatEmojiPanel.kt` + `CachedChat.kt`）
- **实时同步与预取**：监听 `NotificationCenter` 的 `stickersDidLoad`、`recentDocumentsDidLoad`、`fileLoaded`、`fileLoadFailed`，并对当前页可见缩略图与贴纸/GIF 文件调用 `FileLoader` 预取加载，彻底解决冷缓存空白。
- **全量贴纸包与 GIF 在线搜索**：顶部增加「最近」+ 全部已安装贴纸包横向切换芯片（移除前 5 套与 36 个截断）；GIF Tab 支持输入关键词通过 `@gif`（`TL_messages_getInlineBotResults`）检索在线动图，无网络时回退本地过滤；支持 `TL_messages_sendInlineBotResult` 或直发文档。
- **遵循发送确认开关**：传入响应式 `confirmBeforeSend`，为 `false` 时点击贴纸或 GIF 立即发送并给出轻提示，仅在开启时弹二次确认弹窗。

### 3.2 P1-2：定时消息队列管理（`ChatScheduledQueue.kt` + `CachedChat.kt`）
- 定义 `ScheduledMessageItem` 与可注入 `ScheduledMessagesProvider`（零网络单测/仪器测试友好）。
- 原生接入 `TL_messages_getScheduledHistory`、`TL_messages_sendScheduledMessages`、`TL_messages_deleteScheduledMessages`。
- 在聊天顶栏/输入框上方展示 **「定时消息 · N」** Chip（`count > 0` 时出现），点击打开管理弹窗支持逐条查看计划时间、立即发送或删除。

### 3.3 P1-3：直接拍照 / 录像发送入口（`ExpressiveActivity.kt` + `ChatAttachments.kt` + `CachedChat.kt`）
- `ExpressiveActivity` 新增 `LocalCameraCapturer` CompositionLocal，封装 `Manifest.permission.CAMERA` 请求、`ActivityResultContracts.TakePicture()`、`ActivityResultContracts.CaptureVideo()` 与 `FileProvider` 安全临时输出路径。
- 在 `+` 附件栏「图片 / 视频 / 文件」旁添加 **「拍照」** 与 **「录像」** 入口，拍完自动导入 `DraftAttachment` 并清理临时拍摄文件。

### 3.4 P1-4：聊天输入辅助（`@` 提及 / `/` 命令 / `@bot` Inline Bot / 富文本格式栏）与双栏偏好实时同步
- **偏好即时同步 (`ExpressivePreferences.kt`)**：维护带 Compose `mutableStateOf` 的全局内存状态快照，提供 `@Composable fun rememberExpressivePreferences()` 供 `CachedChat` 与 `ChatAutoDownloadCoordinator` 实时订阅，平板双栏修改设置后右侧会话立刻生效。
- **触发词补全 (`ChatInputAssist.kt`)**：
  - 纯函数 `parseInputAssistTrigger(text, cursor)` 精确识别 `@` 成员提及、`/` Bot 命令与 `@bot query` Inline 查询；
  - 分别从 `ChatFull`/`TL_channels_getParticipants`、`UserFull/ChatFull.bot_info` 与 `@bot` Inline API 拉取候选结果。
- **发送端富文本格式栏**：
  - 支持加粗、斜体、下划线、删除线、等宽代码、防剧透、引用与自定义链接 8 种常用样式；
  - 纯函数 `adjustEntitySpansForTextEdit` 随文本编辑自动平移/收缩选区实体，`buildTlMessageEntities` 校验并输出合法 `TLRPC.MessageEntity` 列表随 `SendMessageParams.entities` 发送；输入框同步渲染所见即所得 `AnnotatedString`。

### 3.5 P1-5：对话文件夹 CRUD 与登录页 QR 二维码扫码登录
- **文件夹管理 (`ExpressiveFoldersSettings.kt`)**：挂载于 `SettingsSubSection.Folders`，支持查看/排序（`TL_messages_updateDialogFiltersOrder`）、新建、编辑与删除（`TL_messages_updateDialogFilter`）文件夹（含名称、类型过滤、排除选项与指定包含/排除会话）。
- **QR 扫码登录 (`ExpressiveQrAuth.kt` + `ExpressiveAuth.kt`)**：登录页支持切换「手机号登录 / 二维码扫码登录」，以 `2.5s` 轮询 `TL_auth_exportLoginToken`（仅在 token 字节变更时经 `TelegramQRCodeWriter.encodeBitmap` 重绘二维码），编码 `tg://login?token=...`，并处理 DC 迁移（`TL_auth_loginTokenMigrateTo` -> `TL_auth_importLoginToken`）与 `SESSION_PASSWORD_NEEDED` 无缝转 2FA 密码页。

---

## 四、P2 收口项详细规范

1. **文案清理（P2-1）**：
   - 将 `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatPermissions.kt#L121` 的 `"此类社区请在原版功能中使用。"` 改为 `"当前客户端暂不支持在此类特殊社区发言。"`。
   - 将 `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/GroupManagement.kt#L220` 的 `"普通基础群禁言请在原版处理。"` 改为 `"普通基础群暂不支持单人禁言，升级为超级群后可使用完整权限管理。"`。
2. **推送与省电状态页（P2-2）**：按上文 §2.1 一并在通知设置页完成落地。

---

## 五、测试、构建与验收矩阵

| 验证维度 | 执行目标 | 通过标准 |
| --- | --- | --- |
| **JVM 单元测试** | 新增 `ExpressiveP0P1P2Test.kt` + 既有 5 套测试，同时覆盖 `arm64Debug` 与 `afatDebug` | 100% PASS，0 failed / 0 skipped，含静态源码无 `"原版"` / `"原会话"` 检查 |
| **Debug & 仪器包编译** | `assembleArm64Debug` + `assembleArm64DebugAndroidTest` | 零编译错误、零未解析引用 |
| **Release & R8 校验** | `assembleArm64Release`（`isMinifyEnabled = true`） | Release APK 产出，R8 无 `WebRTC` / `MediaController` / `TL_account` / Compose 缺失报错 |
| **真机自动化回归** | `TB321FU` 在线设备运行 `ReadOnlyDialogsCheck`、`ScreenCoverageCheck`、`DailyExperienceCheck` 等 | 全量通过，重点验证设置新增入口、对话框无限加载、通知卡片、无崩溃 |

---

## 六、验证结果记录

- **JVM 双 ABI 单元测试（`ExpressiveP0P1P2Test` + 既有单元测试）**：
  - `testArm64DebugUnitTest`、`testAfatDebugUnitTest` 均实现 **38/38 PASS**（0 failures / 0 skipped）。
- **APK 与 Release R8 编译校验**：
  - `assembleArm64Debug`、`assembleArm64DebugAndroidTest` 与 `assembleArm64Release`（开启 R8 混淆与资源压缩）均零错误通过，核心新增类、Opus JNI 包装、WebRTC 与 ZXing 桥接未触发缺类或混淆告警。
- **真机 `TB321FU` (`192.168.8.215:38041`) 仪器化回归**：
  - 已通过 **5/7** 套件：`default`、`screens`、`daily`、`route-a`、`adaptive` 全部 PASS（含新增设置入口、`DraftAttachment` 波形序列化、`voip_answer` 路由及日常聊天交互检查）。
  - `navigation` 原先因 `am start` 隐式 `MAIN/LAUNCHER` Intent 未携带 `CATEGORY_DEFAULT` 而无法匹配无该 category 的 `DefaultIcon` `<activity-alias>`；已在 `LauncherNavigationCheck.kt` 修正为通过 `PackageManager.getLaunchIntentForPackage` 解析具体组件并校验其 `targetActivity` 为 `ExpressiveActivity` 后显式启动（待真机空闲时补跑 `navigation`）。
  - `business` 回归中途因测试平板被前台切换至其他应用（`com.kylin.read`）抢占焦点而触发 `UiAutomation.waitForIdle` 超时；为避免打扰当前设备前台使用，待平板空闲后补跑复测。
