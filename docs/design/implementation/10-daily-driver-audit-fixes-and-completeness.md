# 10 · 全量审计修复与主力体验完整度实现文档（P0 / P1 / P2）

> 历史方案。下文的 38 项单测和 7 项真机检查是 `802cf0ec4` 的历史基线。13.4.4 的正式包只读结果见[第一阶段报告](../evidence/telegram-tablet-tb321fu/13.4.4-c8f58e1e7.md)；消息、通知和媒体回归见[第二阶段报告](../evidence/telegram-tablet-tb321fu/13.4.4-46de590fc.md)；中断重试、通知持久化与已读范围见[第三阶段报告](../evidence/telegram-tablet-tb321fu/13.4.4-cdf85ff96.md)。 [当前基线](../README.md) · [阶段索引](README.md)

本文档承接 [09-daily-driver-completeness-p0-p1-p2.md](09-daily-driver-completeness-p0-p1-p2.md)（基线提交 `802cf0ec4`），针对独立版 Compose Material 3 Expressive 客户端（53 个 `.kt` 源码文件）与 `TMessagesProj` 底层桥接开展全量源码审计后，系统性整理出 **11 项 P0 阻断与安全缺陷、12 项 P1 交互断层与假开关缺陷、6 项 P2-A 性能与稳定性加固、8 项 P2-B 日常主力缺失能力补齐**，给出可直接落地的工程方案、分阶段实施路线与验收门禁。

---

## 零、审计基线与跨模块修改边界

### 0.1 已核验工程基线（`802cf0ec4`）
- **旧版 UI 清零状态**：`TMessagesProj/src/main/java/org/telegram/ui` 目录保持 **0 文件**；`TMessagesProj/` 内零 `LaunchActivity` 残留；独立宿主唯一入口为 [ExpressiveActivity.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt)。
- **Compose 源码规模**：`TMessagesProj_App/src/main/java/org/telegram/ui/expressive/` 下共 `53` 个 `.kt` 文件。
- **R8 跨模块符号审计**：对 `arm64Release` 执行 [check-r8-cross-module-symbols.mjs](../check-r8-cross-module-symbols.mjs) 通过（`1768 Expressive .class files -> 435 TMessagesProj classes, 1207 member refs, 3 reflective bridge signatures: 0 stripped symbols`）。
- **构建产物与测试基线**：
  - `arm64Release` 包体 `35.82 MB`（`37,558,449` bytes，构建于 `802cf0ec4` 最终提交前；待本阶段落地后统一与 `afatRelease` 重新产出）；
  - 双 ABI JVM 单元测试（`testArm64DebugUnitTest` / `testAfatDebugUnitTest`）：**38/38 PASS**；
  - `TB321FU` 仪器化回归：已过 **5/7**，待空闲补跑 `navigation`（已在 [LauncherNavigationCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/LauncherNavigationCheck.kt) 修复隐式启动匹配问题）与 `business`（受前台应用抢占超时）。

### 0.2 `TMessagesProj/` 底层最小修改清单与红线
- **红线约束**：严禁运行 `:TMessagesProj:clean`，严禁修改 `TMessagesProj/jni/` C/C++ 源码（避免触发 4 ABI Native 全量重编；Opus Ogg EOS 尾包问题纯在 Kotlin 层收口）。
- **仅允许的 `TMessagesProj/` 精准修改点**：
  1. [TMessagesProj/config/release/AndroidManifest_SDK23.xml](../../../TMessagesProj/config/release/AndroidManifest_SDK23.xml)、[TMessagesProj/config/debug/AndroidManifest_SDK23.xml](../../../TMessagesProj/config/debug/AndroidManifest_SDK23.xml) 与 [TMessagesProj/src/main/AndroidManifest.xml](../../../TMessagesProj/src/main/AndroidManifest.xml)：补齐 `FOREGROUND_SERVICE_PHONE_CALL` 权限与 `VoIPService` 的 `phoneCall` 前台服务类型（与 `AndroidManifest_standalone.xml` 对齐），并在 [TMessagesProj_App/src/main/AndroidManifest.xml](../../../TMessagesProj_App/src/main/AndroidManifest.xml) 补齐 `www.t.me` / `www.telegram.me` / `www.telegram.dog` 与 `android:autoVerify="true"`；
  2. [VoIPPreNotificationService.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/voip/VoIPPreNotificationService.java) 与 [MessagesController.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java#L20153-L20161)：`answer()` 在缺少录音/相机权限时保留 `currentState` 并携带 `"voip_answer"` Action 拉起主界面；`MessagesController` 向 `VoIPService` Intent 透传 `"video"` 布尔标记；
  3. [Browser.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/browser/Browser.java#L379-L554)：从 `openInExternalApp` URL 重写路径中排除 `mailto:`（避免破坏成 `mailto:///`），并为不支持的 `t.me/*`/`tg://*` 内部链接增加外部回退或明确提示回调，消除黑洞回弹；
  4. [OpenChatReceiver.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/OpenChatReceiver.java) 与 [OpenAttachedMenuBotReceiver.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/OpenAttachedMenuBotReceiver.java)：异常或无效参数早退分支补全 `finish()`；
  5. **可选**：[SendMessagesHelper.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java#L10675-L10879) 透传 `SendingMediaInfo.params` 中的 `"expressive_submission"`；若选择保持零改动 `SendMessagesHelper`，则在 `TMessagesProj_App` 侧通过提交前记录本地待发 ID 窗口 + `ChatDraftStore` 完成分组相册取消/重试追踪。

---

## 一、全量问题与功能分级总览及路线图

### 1.1 分阶段演进路线图

```mermaid
flowchart LR
    Base["802cf0ec4 基线\n(53 Kotlin文件 / 38单测PASS)"] --> Sprint0["阶段0: 补跑测试与基线同步\n(TB321FU 7/7 回归)"]
    Sprint0 --> SprintA["阶段1: P0 11项阻断与安全止血\n(IME/过期引用/文件夹/锁屏/Opus/评论/分享/VoIP)"]
    SprintA --> SprintB["阶段2: P1 12项交互修复与假开关清零\n(已读双勾/防撤回/自动下载/投票/Bot/深链/列表/群管)"]
    SprintB --> SprintC["阶段3: P2-A 6项性能与稳定性加固\n(精准监听/去主线程IO/位图安全/清理回收/熔断)"]
    SprintC --> SprintD["阶段4: P2-B 8项主力功能完整度补齐\n(扫码授权PC/全局播放器/ExoPlayer/全群管/私密聊天/i18n)"]
```

### 1.2 全量条目分级索引表

| 分级 | 编号 | 核心主题 | 关键定位 | 目标阶段 |
| --- | --- | --- | --- | --- |
| **P0** | **P0-1** | 中文拼音 / CJK / 滑行输入法组合态破坏 | `ChatBusiness.kt:797-811` | 阶段 1 |
| **P0** | **P0-2** | 过期 `file_reference` 刷新失败致旧媒体/贴纸永久卡死 | `ChatTransfers.kt:49-50`, `ChatAutoDownload.kt`, `ChatEmojiPanel.kt`, `FileRefController.java:480-679` | 阶段 1 |
| **P0** | **P0-3** | `TL_dialogFilter` 序列化抹掉所有类型与排除规则 | `ExpressiveFoldersSettings.kt:136-138, 358-377`, `TLRPC.java:20642-20692` | 阶段 1 |
| **P0** | **P0-4** | 密码锁自动上锁失效与绕过、`FLAG_SECURE` 反转、重启溢出 | `ExpressiveActivity.kt:194-197, 312-324, 377-412`, `ExpressivePasscode.kt` | 阶段 1 |
| **P0** | **P0-5** | 原生 Opus 录音取消重录 `SIGSEGV` + 缺失 Ogg EOS 尾包 | `ChatVoiceRecorder.kt:76-80, 141-187`, `audio.c:234-298, 528-535` | 阶段 1 |
| **P0** | **P0-6** | 频道评论区被 Forum 校验锁死发送 + 零实时监听 | `ChannelComments.kt:155-207`, `ChatBusiness.kt:191-195` | 阶段 1 |
| **P0** | **P0-7** | 满账号槽位点“添加账号”销毁活跃登录会话 | `ExpressiveSettings.kt:181-185`, `ExpressiveAuth.kt:45-50`, `ExpressiveQrAuth.kt:67` | 阶段 1 |
| **P0** | **P0-8** | 外部 App 分享冷启动空列表 + 分享文档变无后缀 UUID | `ExpressiveShareSheet.kt:165, 284-335`, `SendMessagesHelper.java:8680-8728` | 阶段 1 |
| **P0** | **P0-9** | VoIP 来电无锁屏亮屏、无权限接听消失、FGS 与蓝牙路由缺失 | `ExpressiveActivity.kt`, `ExpressiveCallOverlay.kt`, `VoIPPreNotificationService.java:484-519` | 阶段 1 |
| **P0** | **P0-10** | 对话列表顶部多账号切换与全局账号脱节致写操作全报错 | `ReadOnlyDialogs.kt:276-319`, `ExpressiveRoot.kt:177-180` | 阶段 1 |
| **P0** | **P0-11** | 资料编辑误清简介 + 头像忽略 EXIF 旋转 + 隐私误删例外用户 | `ExpressiveAccountProfileEdit.kt`, `ExpressiveSettingsAccountPrivacy.kt:647-706` | 阶段 1 |
| **P1** | **P1-1** | 发出消息已读双勾（✓/✓✓）+ 反应/投票/置顶实时同步 + 话题输入状态 | `CachedHistory.kt:63`, `CachedChat.kt:89-95`, `ChatHeaderState.kt` | 阶段 2 |
| **P1** | **P1-2** | 编辑保留实体 & 网页预览修复 + 恢复外发链接预览 + 云端锚点跳转 | `ChatMessageActions.kt:274-317`, `ChatBusiness.kt:426`, `CachedChat.kt:492-578` | 阶段 2 |
| **P1** | **P1-3** | 防撤回/重复查看真正合并渲染 + `protectedContentSendCopyEnabled` 接线 | `CachedHistory.kt:146-157`, `LocalMessageArchive.java:198`, `PrivacyControls.java:81-89` | 阶段 2 |
| **P1** | **P1-4** | `DownloadController` 分网络预设联动 + 高清图与相册上传追踪修复 | `ChatAutoDownload.kt`, `ChatTransfers.kt:21-23`, `ChatAttachments.kt:201-229` | 阶段 2 |
| **P1** | **P1-5** | 裸 URL/`tg://`/邮箱/电话/网页卡片点击 + 消除 `Browser` 深链回弹黑洞 | `CachedMessageContent.kt:663-694`, `ExpressiveIntentRouter.kt`, `Browser.java` | 阶段 2 |
| **P1** | **P1-6** | 多选/撤回/测验投票 + Bot 回复键盘保护与 `SwitchInline` + 输入辅助补全 | `ChatBotKeyboards.kt`, `ChatInputAssist.kt`, `ChatMessageActions.kt:472-488` | 阶段 2 |
| **P1** | **P1-7** | `@gif` 在线缩略图实时刷新 + 本地 GIF/贴纸预览 + 单视频缩略图与流式标志 | `ChatEmojiPanel.kt`, `ChatAttachments.kt:254-292` | 阶段 2 |
| **P1** | **P1-8** | API 29+ 导出 MIME/扩展名修复与异步拷贝 + 圆形视频 + 阅后即焚倒计时销毁 | `ExpressiveFileExport.kt`, `CachedMessageContent.kt`, `LocalMediaViewer.kt` | 阶段 2 |
| **P1** | **P1-9** | 通知 `topicId` 透传与聚合切号 + Receiver 补 `finish()` + 保活与权限页实时刷新 | `ExpressiveRoot.kt:216-227`, `OpenChatReceiver.java`, `ExpressiveSettingsAccountPrivacy.kt` | 阶段 2 |
| **P1** | **P1-10** | 邮箱验证码/Firebase/迁移登录补齐 + 激活全链路同步 + 二维码退避轮询 | `ExpressiveAuth.kt`, `ExpressiveQrAuth.kt` | 阶段 2 |
| **P1** | **P1-11** | 自定义文件夹/仅未读分页防卡死 + 独立置顶排序 + 静音监听 + 排除/搜索 picker | `ReadOnlyDialogs.kt`, `DialogListActions.kt`, `ExpressiveFoldersSettings.kt` | 阶段 2 |
| **P1** | **P1-12** | 资料页动态加载 `UserFull`/`ChatFull`/大图 + Reaction 排行直通扫描 + 封禁解封 | `ExpressiveProfile.kt`, `ExpressiveReactionRank.kt`, `GroupManagement.kt` | 阶段 2 |
| **P2-A** | **P2-A1** | 聊天页精准按 `dialogId` 过滤事件，消除无关事件触发无上限 SQLite 重读 | `CachedChat.kt:96-115`, `CachedHistory.kt:159-162` | 阶段 3 |
| **P2-A** | **P2-A2** | 消除组合阶段主线程磁盘 `stat` 与每帧草稿 JSON 序列化 | `ChatTransfers.kt:134`, `CachedMessageContent.kt:910`, `CachedChat.kt:587-599` | 阶段 3 |
| **P2-A** | **P2-A3** | 动态贴纸/GIF 延迟安全回收防 RenderThread 崩溃 + 解码并发上限 + `onTrimMemory` | `ChatAnimatedMedia.kt:109-266`, `ExpressiveBitmapCache.kt` | 阶段 3 |
| **P2-A** | **P2-A4** | 临时附件目录自动 GC + 清理缓存保护公开相册并同步 `FileLoader` 路径库 | `ChatAttachments.kt`, `ExpressiveSettingsNetworkStorage.kt:521-567` | 阶段 3 |
| **P2-A** | **P2-A5** | `setTyping` 真正 4 秒节流 + 慢速倒计时防停走 + 生产路径接通 `ExpressiveCrashGuard` | `CachedChat.kt:388-401`, `ChatBusiness.kt:517-524`, `ExpressiveLauncher.kt` | 阶段 3 |
| **P2-A** | **P2-A6** | 群管搜索防抖、建群联系人与错误显式提示、密码限流、登出清理、Process-Death 恢复 | `GroupManagement.kt`, `ExpressiveCreateFlows.kt`, `ExpressiveAccountProfileEdit.kt`, `ExpressiveActivity.kt` | 阶段 3 |
| **P2-B** | **P2-B1** | 扫一扫授权桌面/网页端登录（`Camera2` + `ZXing` + `TL_auth_acceptLoginToken`） | `ExpressiveSettingsAccountPrivacy.kt`, `ExpressiveIntentRouter.kt` | 阶段 4 |
| **P2-B** | **P2-B2** | 全局/后台语音音频播放器 + 迷你播放条 + 按住说话/上滑锁定录音手势 | `MediaController.java`, `ExpressiveRoot.kt`, `ChatVoiceRecorder.kt` | 阶段 4 |
| **P2-B** | **P2-B3** | ExoPlayer 流式视频播放、全屏横屏与聊天媒体跨条 `HorizontalPager` 相册 | `LocalMediaViewer.kt`, `ExoPlayer` | 阶段 4 |
| **P2-B** | **P2-B4** | 完整群/频道管理（改资料/多邀请链/管理员/默认权限/慢速/自毁/解散/分页）+ 新建话题与投票 | `GroupManagement.kt`, `ChatBusiness.kt`, `TL_forum` | 阶段 4 |
| **P2-B** | **P2-B5** | 聊天云端搜索 + 划词引用 + 高级转发 + 静默/多置顶 + 定时选时 + 全量回应 + 贴纸包安装 | `CachedChat.kt`, `ChatMessageActions.kt`, `ChatEmojiPanel.kt` | 阶段 4 |
| **P2-B** | **P2-B6** | 加密私密对话（Secret Chat）全流程接入 | `SecretChatHelper.java`, `ReadOnlyDialogs.kt`, `CachedHistory.kt` | 阶段 4 |
| **P2-B** | **P2-B7** | 联系人增删改/同步、2FA 邮箱找回、Keep-Media 策略、外观定制、列表丰富指示器与 VoIP 校验 | `ExpressiveContacts.kt`, `ExpressiveTwoStepSettings.kt`, `ExpressiveSettings*`, `ReadOnlyDialogs.kt` | 阶段 4 |
| **P2-B** | **P2-B8** | 全量多语言国际化（`LocaleController.getString` + `LayoutDirection` 响应式切换） | `ExpressiveStrings.kt`, 53 个 Expressive `.kt` 文件 | 阶段 4 |

---

## 二、P0 阻断级修复详细实现规范（`P0-1` ~ `P0-11`）

### 2.1 `P0-1`：中文拼音 / CJK / 滑行输入法组合态（IME Composition）修复
- **问题定位**：[ChatBusiness.kt:508-515, 797-811](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt#L797-L811)。
- **根因**：`OutlinedTextField` 传入每次重组现算的 `TextFieldValue(draft.text, clampedSelection)`，始终把 `composition` 置为 `null`。中文拼音、日韩输入或 Gboard 滑行输入期间只要触发状态更新或重组，IME 正在组合的拼音选区会被强制重置，造成提前上屏、候选词消失或字符重复。
- **实现方案**：
  1. 在 `ChatComposerBar`（[ChatBusiness.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt)）内以会话和草稿身份持有完整的 `var textFieldValue by remember(key) { mutableStateOf(TextFieldValue(draft.text, TextRange(draft.text.length))) }`（同时保留 `composition` 字段）。
  2. `onValueChange` 直接更新 `textFieldValue = nextValue`（限制长度前保留 `nextValue.composition`），仅当 `nextValue.text != draft.text` 时计算 `adjustEntitySpansForTextEdit(draft.text, nextText, draft.entitySpans)` 并回调 `onDraft(...)`。
  3. 仅当检测到外部非输入法路径改写了 `draft.text`（如切换会话、发送后清空、表情面板插字、原生草稿导入、Inline Bot 回填、格式化变更）即 `draft.text != textFieldValue.text` 时，同步刷新 `textFieldValue = TextFieldValue(draft.text, clampedSelection)`；正常打字链路 `draft.text == textFieldValue.text`，绝不覆盖正在进行中的 `textFieldValue.composition`。
  4. 当表情面板插字或输入辅助替换片段时，应依据当前 `textFieldValue.selection` 插入/替换文本并把光标移到插入词尾部，不再无条件追加到末尾。
- **单测与验收**：在纯 Kotlin 测试验证外部文本同步 vs 同文本保持逻辑；真机使用中文全键盘拼音连续输入长句（含声调、词组联想、退格与标点切换）验证零断触、零重字。

### 2.2 `P0-2`：过期 `file_reference` 自动刷新机制修复
- **问题定位**：
  - [ChatTransfers.kt:49-50](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatTransfers.kt#L49-L50)
  - [ChatAutoDownload.kt:115, 128, 137](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAutoDownload.kt#L115)
  - [ChatEmojiPanel.kt:314, 321](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatEmojiPanel.kt#L314)
  - 对照原生：[FileRefController.java:480-679](../../../TMessagesProj/src/main/java/org/telegram/messenger/FileRefController.java#L480-L679)
- **根因**：`FileRefController.requestReferenceFromServer()` 仅识别 `MessageObject`（514 行）、`TL_messages_stickerSet`（658 行）、`StickerSetCovered`（665 行）、`InputStickerSet`（672 行）、`User`/`Chat`/`WebPage`/`String`（`"gif"` / `"recent"` / `"fav"`）等 `parentObject`。当前 Expressive 直接传入原始 `TLRPC.Message` 或 `TLRPC.Document`，全部落入 `else { sendErrorToObject(args, 0); }`（676 行），导致缓存数小时后的媒体下载、自动下载和贴纸缩略图全部永久失败；`ChatAutoDownloadCoordinator.requestedKeys` 还会把失败 Key 记死导致不再重试。
- **实现方案**：
  1. 提取共享辅助函数 `resolveFileRefParent(slot: Int, source: TLRPC.Message): MessageObject = MessageObject(slot, source, false, false)`（确保 `messageOwner.dialog_id`、`id` 与 `peer_id` 完整），在 `ChatTransfers.kt:49-50` 与 `ChatAutoDownload.kt:115, 128` 统一传入 `MessageObject` 作为 `parentObject`（注意 `ChatAutoDownload.kt:137` 的头像传输传 `TLRPC.User` / `TLRPC.Chat`，已在 `FileRefController` 白名单内）。
  2. 在 `ChatEmojiPanel.kt` 中：
     - 贴纸包缩略图与贴纸加载：`parentObject` 优先传对应的 `TLRPC.TL_messages_stickerSet`（最近/收藏贴纸传 `"recent"` / `"fav"`，其余通过 `MediaDataController.getStickerSetById` 或 `InputStickerSet` 构造 `TL_inputStickerSetID`）；
     - 已保存动图：`parentObject` 传 `"gif"`（若来自消息搜索则保留 `"gif"` / 对应消息对象）。
  3. `ChatAutoDownloadCoordinator` 监听 `NotificationCenter.fileLoadFailed`：若失败文件对应 Key 属于可恢复错误，从 `requestedKeys` 中按有限重试次数（如最多 2 次）移除或延迟重试窗口，避免一次 `FILE_REFERENCE_EXPIRED` 永久锁定。
- **单测与验收**：补充 `resolveFileRefParent` 单测；真机找 24 小时前未下载媒体、过期缓存贴纸验证点击下载可自动触发 `FileRefController` 刷新并成功落盘。

### 2.3 `P0-3`：文件夹 `TL_dialogFilter` 序列化与标志位修复
- **问题定位**：
  - [ExpressiveFoldersSettings.kt:136-138, 358-377](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveFoldersSettings.kt#L358-L377)
  - 对照原生：[TLRPC.java:20642-20692](../../../TMessagesProj/src/main/java/org/telegram/tgnet/TLRPC.java#L20642-L20692)、[MessagesController.java:1404-1416](../../../TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java#L1404-L1416)
- **根因**：`TL_dialogFilter.serializeToStream()` 会由布尔成员变量（`contacts`, `non_contacts`, `groups`, `broadcasts`, `bots`, `exclude_muted`, `exclude_read`, `exclude_archived`, `title_noanimate`）重新计算覆盖 `FLAG_0..4` 与 `FLAG_11..13`；而 `MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_*` 是内部掩码 `0x20/0x40/0x80`，和 TL 协议位 `FLAG_11/12/13` 完全不同。此外 `existing.color > 0` 错误忽略了合法颜色索引 `0`（`-1` 才表示未设置），排序接口漏传默认全部会话 ID `0`，编辑分享文件夹（`TL_dialogFilterChatlist`）会降级覆盖 `emoticon`/`title_noanimate`。
- **实现方案**：
  1. 在 `ExpressiveFoldersSettings.kt` 抽出纯函数 `buildTlDialogFilterFromInternalFlags(...)`：
     - 根据 `MessagesController.DIALOG_FILTER_FLAG_*` 精确映射赋值布尔属性：`contacts`、`non_contacts`、`groups`、`broadcasts`、`bots`、`exclude_muted`、`exclude_read`、`exclude_archived`；
     - 不再把 `MessagesController` 内部 `flags` 整数直接塞进 `tlFilter.flags`；
     - 若 `existing != null`：保留 `existing.emoticon`（非空时设置 `FLAG_25`）、保留 `existing.title_noanimate`（`FLAG_28`）、保留 `existing.title` 的 `entities`，并在 `existing.color >= 0` 时设置 `color = existing.color` 与 `FLAG_27`；
     - 若原 `DialogFilter` 对应本地已标记 `isChatlist`（或服务端返回为 `TL_dialogFilterChatlist`），保留现有 `TL_dialogFilterChatlist` 结构更新名称与固定会话，避免降级丢失分享链接能力。
  2. 排序请求 `TL_messages_updateDialogFiltersOrder`：参照 `MessagesController.dialogFilters` 的真实排序序列包含默认文件夹 ID `0`（或从控制器读取完整 `dialogFilters` ID 序列表后重排非零项再保持 `0` 的相对位置提交）。
- **单测与验收**：在 `ExpressiveAuditP0Test.kt` 中构造 `TL_dialogFilter` 写入 `ByteBuffer` 再反序列化 round-trip 断言所有类型与排除开关、颜色 `0`、`emoticon` 100% 保留。

### 2.4 `P0-4`：密码锁自动上锁、防绕过、`FLAG_SECURE` 逻辑反转与重启溢出修复
- **问题定位**：
  - [ExpressiveActivity.kt:194-197, 312-324, 377-412](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt#L377-L412)
  - [ExpressivePasscode.kt:23-43, 82-85](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressivePasscode.kt#L23-L43)
  - [ChatPermissions.kt:58](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatPermissions.kt#L58)、[DialogListActions.kt:20](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/DialogListActions.kt#L20)
  - 对照原生：[AndroidUtilities.java:3380-3397](../../../TMessagesProj/src/main/java/org/telegram/messenger/AndroidUtilities.java#L3380-L3397)
- **根因**：
  1. `AndroidUtilities.needShowPasscode(true)` 会把 `ForegroundDetector` 的 `wasInBackground` 清零；定时器和 `refreshLockState()` 连续两次调用 `needShowPasscode(true)` 导致第二次必返 `false`；同时从未将 `SharedConfig.appLocked = true` 与 `isWaitingForPasscodeEnter = true` 落盘，且 `onResume()` 无条件把 `lastPauseTime` 清零，导致切出再返回即可绕过密码锁；`ChatPermissions.kt:58` 和 `DialogListActions.kt:20` 也错误传入 `reset = true` 消费掉了后台状态。
  2. `ExpressiveActivity.kt:195-196` 条件反转：开启 `SharedConfig.disableFlagSecureEnabled` 后解锁分支 `!SharedConfig.disableFlagSecureEnabled` 为 `false`，反而不清除 `FLAG_SECURE`。
  3. 设备重启后 `SystemClock.elapsedRealtime() - SharedConfig.lastUptimeMillis < 0`，造成密码错误锁定时长溢出。
- **实现方案**：
  1. 修改 `isExpressivePasscodeLocked(reset: Boolean = false)`：默认使用 `AndroidUtilities.needShowPasscode(false)`；在 `ExpressiveActivity` 中抽取 `evaluateAndLatchPasscodeLock()`：当 `SharedConfig.passcodeHash.isNotEmpty()` 且 `(SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter || AndroidUtilities.needShowPasscode(true))` 时，**立即设置并持久化 `SharedConfig.appLocked = true; SharedConfig.isWaitingForPasscodeEnter = true; SharedConfig.saveConfig()`**，再更新 `passcodeLocked = true`；仅当评估结果为 **未锁定** 时才清零 `SharedConfig.lastPauseTime = 0`。
  2. 将 `ChatPermissions.kt:58`、`DialogListActions.kt:20` 统一改为 `AndroidUtilities.needShowPasscode(false)`（只读判断）。
  3. 修正 `FLAG_SECURE` 响应逻辑（监听 `locked` 与 `SharedConfig.disableFlagSecureEnabled` 变化）：
     - 若 `SharedConfig.disableFlagSecureEnabled` 为 `true` -> `window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)`；
     - 否则若 `locked` 或 `(SharedConfig.passcodeHash.isNotEmpty() && !SharedConfig.allowScreenCapture)` -> `window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)`；
     - 在 `onPause()` 中，若开启密码锁且 `!SharedConfig.allowScreenCapture && !SharedConfig.disableFlagSecureEnabled`，立即添加 `FLAG_SECURE` 防止 Android 最近任务缩略图泄露聊天内容。
  4. 提取纯函数 `computePasscodeRetrySeconds(retryInMs: Long, lastUptimeMs: Long, nowUptimeMs: Long)`：当 `nowUptimeMs < lastUptimeMs`（设备刚重启）时重置基准或按 `[0L, retryInMs]` 截断，禁止出现超长溢出锁定。

### 2.5 `P0-5`：原生 Opus 录音竞态防 `SIGSEGV` + Ogg EOS 尾包 + 音频焦点
- **问题定位**：
  - [ChatVoiceRecorder.kt:52-191, 217-291](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatVoiceRecorder.kt#L52-L191)
  - [MediaController.java:125-149](../../../TMessagesProj/src/main/java/org/telegram/messenger/MediaController.java#L125-L149)
  - [audio.c:234-298, 437-535, 621-686](../../../TMessagesProj/jni/audio.c#L234-L298)
- **根因**：`audio.c` 的 `_encoder`/`_fileOs`/`os` 是进程级全局静态变量，而 `cancelQuick()` 未等待旧录音线程 `worker` 退出就立即允许用户开启下一次录音，旧线程 `finally` 调 `cleanupRecorder()` 会销毁新录音正在使用的编码器触发 `opus_encode(NULL, ...)` `SIGSEGV`；同时 `readBuffer` 和 `frameBuffer` 同为 1920 字节导致正常停止时 `frameBuffer.position() == 0` 跳过结束帧，生成缺失 Ogg `e_o_s = 1` 的残缺流；此外 `startNativeOpusEngine` 在主线程执行 JNI 初始化且未申请音频焦点、`getWaveform` 未互斥。
- **实现方案**：
  1. 在 `ExpressiveOpusCoordinator` 单例内维护单线程调度器/会话锁及递增 `sessionToken: AtomicLong`（不改 C/C++ `audio.c`）：
     - `startNativeOpusEngine` 整体切至 `Dispatchers.IO` 执行，启动前若仍有上一任 `NativeOpusRecorderEngine` 正在退出，先 `join` 等待其 `cleanupRecorder()` 彻底完成再调用 `mc.startOpusRecord(...)`；
     - 在 `MediaController.java` 中为 `startOpusRecord`/`writeOpusFrame`/`stopOpusRecord` 增加 `expressiveOpusSessionId` 检查（或纯在 Kotlin `ExpressiveOpusCoordinator` 串行队列内保证同一时刻最多一个原生会话持有编码器），使过期会话绝不会调用 `stopOpusRecord()`；
     - `MediaController.getWaveform(path)` 封装进 `ExpressiveOpusCoordinator` 同一互斥锁下，避免与 `audio.c` 全局 `sampleBuffer` 并发竞争。
  2. **纯 Kotlin 修复 Ogg EOS 尾包**：在 `NativeOpusRecorderEngine` 循环退出且 `!deleteOnDiscard.get()` 时，无论 `frameBuffer.position()` 是 `0` 还是 `> 0`，**无条件调用一次 `mc.writeOpusFrame(frameBuffer, tailLen)`**（当 `tailLen == 0` 时 `audio.c:530` 计算 `end = (0 / 2 < 960) = 1`，只写带有精确最终 `granulepos` 的 `op.e_o_s = 1` 结束包并冲刷 Ogg 页）。
  3. 开始录音前请求 `AudioManager` 的 `AUDIOFOCUS_GAIN_TRANSIENT` 并暂停正在播放的站内语音/音乐；停止/取消后立即释放音频焦点。
  4. 若硬件或模拟环境回退至 AAC（`.m4a`）录音，发消息时不错误标记为需 Opus 波形的格式，或在播放/提示文案上与真 Opus 清晰区分。

### 2.6 `P0-6`：频道评论区发送解除 Forum 误判 + 补齐实时同步
- **问题定位**：[ChannelComments.kt:155-207](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChannelComments.kt#L155-L207)、[ChatBusiness.kt:191-195, 246-247, 294-295](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt#L191-L195)、[ChatPermissions.kt:132](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatPermissions.kt#L132)。
- **根因**：评论页使用 `ChatKey(account, discussionDialogId, rootMessageId.toLong())`，把帖子根消息 ID 塞进了 `topicId`。而普通频道关联讨论群并不是 Forum 群，`nativeSendRestriction` 只要 `topicId != 0L` 就去查 `topicsController.findTopic`，必然返回 `null` 并锁死输入框；`ChannelCommentsScreen` 也完全没注册 `NotificationCenter` 观察者。
- **实现方案**：
  1. 在 `ChatKey` 尾部增加 `val isCommentThread: Boolean = false`（保持向后兼容，原 `storageKey` 与 Forum 逻辑不受影响；评论区传入 `isCommentThread = true`）。
  2. 在 `ChatBusiness.kt` 与 `ChatPermissions.kt` 中区分 `key.isCommentThread` 与真实 Forum Topic：
     - `nativeSendRestriction` 仅在 `!key.isCommentThread && key.topicId != 0L` 时校验 `topicsController.findTopic`（若讨论群恰好是普通超级群，直接放行并校验普通群禁言/慢速权限）；
     - 构造 `replyToTopMsg` 时，当 `key.isCommentThread` 为 `true`，先从本地 SQLite `messages_v2` 或 `MessagesController` 查找 `key.topicId.toInt()` 对应的讨论根消息（或依据已解析的 `resolved.rootMessage` 构造轻量 `TLRPC.TL_message` + `MessageObject`），不再抛出 `"话题起始消息尚未缓存"`。
  3. 将 `CachedChat` 的 `NotificationCenter` 监听逻辑抽取为可复用的 `@Composable fun rememberChatNotificationGeneration(...)`，同时接入 `ChannelCommentsScreen` 与 `CachedChatScreen`，确保新评论、编辑、删除、回应、文件下载与服务器回执实时生效。

### 2.7 `P0-7`：满账号槽位禁止“添加账号”防止销毁活跃会话
- **问题定位**：[ExpressiveSettings.kt:181-185](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettings.kt#L181-L185)、[ExpressiveAuth.kt:45-50, 163](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveAuth.kt#L45-L50)、[ExpressiveQrAuth.kt:67](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveQrAuth.kt#L67)。
- **根因**：`findAvailableAuthSlot()` 在所有 `MAX_ACCOUNT_COUNT` 个槽位都已激活时回退返回 `UserConfig.selectedAccount`，随后切换二维码或请求验证码会直接调用 `ConnectionsManager.getInstance(accountSlot).cleanup(false)` 清空当前活跃账号的授权密钥。
- **实现方案**：
  1. 将 `findAvailableAuthSlot()` 返回类型改为 `Int?`，无空闲槽位时明确返回 `null`。
  2. `ExpressiveSettingsScreen` 检查 `findAvailableAuthSlot() != null` 才展示可点击的「添加账号」入口，已满时展示禁用态提示「已达客户端最大账号数上限（${UserConfig.MAX_ACCOUNT_COUNT}）」。
  3. 在 `ExpressiveAuthScreen` 与 `ExpressiveQrAuthPanel` 入口强制前置防御：`if (UserConfig.getInstance(accountSlot).isClientActivated)` 禁止执行任何 `cleanup(false)` 或重置动作，直接提示并返回。

### 2.8 `P0-8`：外部 App 分享冷启动空列表 + 分享文档保留文件名与扩展名 + 路径规避
- **问题定位**：[ExpressiveShareSheet.kt:55, 118-221, 284-335](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveShareSheet.kt#L165)、[SendMessagesHelper.java:8680-8728](../../../TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java#L8680-L8728)。
- **根因**：冷启动进入 `ShareSheet` 时 `ReadOnlyDialogAccounts` 不触发加载，`ExpressiveShareSheetScreen` 仅同步读一次空列表；且临时暂存文件直接命名为 `${idx}_${UUID}` 丢弃文件名与扩展名，部分机型位于 `/data/data/<pkg>/cache` 还会被 `AndroidUtilities.isInternalUri()` 拒绝。
- **实现方案**：
  1. 在 `ExpressiveShareSheetScreen` 内监听 `NotificationCenter.dialogsNeedReload` 与 `updateInterfaces`，且若首帧 `getDialogs(0)` 为空则主动调用 `controller.loadDialogs(0, 0, 100, true)` 并展示加载态。
  2. 修改 `stageShareUris` 存储目录与命名：
     - 将中转目录迁至外部缓存或 `FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE)` 下的 `expressive-share/${batchId}/`（确保路径不触发 `isInternalUri()` 拦截；若外部缓存不可用则使用 `filesDir/cache/` 并在调用前校验）；
     - 解析原始 `DISPLAY_NAME` 并按需要通过 `MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)` 补全扩展名，使用经过文件名净化（去路径分隔符与控制字符）的原始文件名落盘（重名时置于独立子目录 `batchDir/${idx}/<safeDisplayName>`），让 `SendMessagesHelper.prepareSendingDocuments` 完整保留原始文件名、扩展名和音频时长标签；
     - 大小限制改为 `maxAttachmentBytesForAccount(accountSlot)`；`image/gif` 按动态文档路线发送防止被压成静态图；支持 `Intent.EXTRA_SHORTCUT_ID`（解析 `did3_<peerId>`）完成 Android 10+ Direct Share 自动预选；针对 vCard 暂不支持或 `SendMessagesHelper` 失败场景给出明确报错横幅。

### 2.9 `P0-9`：VoIP 来电锁屏亮屏、无权限接听不消失、`onRequestPermissionsResult` 接续、Android 14+ FGS 与蓝牙路由
- **问题定位**：[ExpressiveActivity.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt)、[ExpressiveCallOverlay.kt:135-250, 352-422, 526-548](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveCallOverlay.kt#L135-L250)、[VoIPPreNotificationService.java:484-519](../../../TMessagesProj/src/main/java/org/telegram/messenger/voip/VoIPPreNotificationService.java#L484-L519)、[MessagesController.java:20153-20161](../../../TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java#L20153-L20161)。
- **实现方案**：
  1. **锁屏亮屏与全屏通知检查**：`ExpressiveActivity` 监听通话状态，当存在来电或活跃通话时动态开启 `setShowWhenLocked(true)` + `setTurnScreenOn(true)`（API 27+，低版本设置对应 Window Flag），结束通话后恢复；通知设置页在 Android 14+ 检查 `NotificationManager.canUseFullScreenIntent()` 并引导开启。
  2. **修复无权限接听消失**：修改 `VoIPPreNotificationService.answer()`，在检测 `RECORD_AUDIO`/`CAMERA` 权限**之后**才清除 `currentState = null`，若缺权限则拉起带 `"voip_answer"` Action 的 `ExpressiveActivity` Intent；同时在 `MessagesController.java:20153-20161` 为来电 Intent 写入 `intent.putExtra("video", call.video)`（含 `TL_phoneCallRequested.video`）。
  3. **响应式权限接续**：淘汰 `ExpressiveCallOverlay` 内无回调的 `ActivityCompat.requestPermissions(3102/3103/3104)`，统一通过 `ExpressiveActivity` 的 `ActivityResultContracts.RequestMultiplePermissions()` CompositionLocal 发起请求，授权后立即接续接听/拨号/开摄像头并通知 `VoIPService.updateCurrentForegroundType()`。
  4. **密码锁与来电共存**：[ExpressiveRoot.kt:131](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt#L131) 对 `ExpressiveIncomingAction.VoipCall` 放行不拦截 `passcodeLocked`，允许在未解锁密码锁的情况下接听来电（对话内容依然被 `ExpressivePasscodeGate` 遮挡）。
  5. **Android 14+ 前台服务与蓝牙音频路由**：在 `AndroidManifest.xml` 与 `AndroidManifest_SDK23.xml` 补齐 `FOREGROUND_SERVICE_PHONE_CALL` 与 `VoIPService` 的 `phoneCall` 类型，并在 `VoIPService.getCurrentForegroundType` 仅在视频激活或有摄像头权限且为视频通话时附带 `CAMERA` 类型；音频输出按钮增加 `BLUETOOTH_CONNECT`（API 31+）运行时请求，并在检测到 `svc.isBluetoothHeadsetConnected()` 时弹出路由选择弹窗（听筒 `AUDIO_ROUTE_EARPIECE` / 扬声器 `AUDIO_ROUTE_SPEAKER` / 蓝牙 `AUDIO_ROUTE_BLUETOOTH`，调用 `svc.setAudioOutput(...)`）。
  6. **Compose 视频生命周期与返回键**：修复 `ExpressiveCallOverlay.kt:420` 组合期间直接修改 `localRenderer = null` 的副作用（移入 `DisposableEffect`）；拆分本地与远端渲染器 `DisposableEffect` 避免开关本地摄像头闪烁中断远端画面；最小化通话卡时暂停本地相机采集；拦截系统返回键使全屏通话覆盖层优先收起而非退出页面。

### 2.10 `P0-10`：多账号列表顶部切换与全局账号状态同步
- **问题定位**：[ReadOnlyDialogs.kt:276-319](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt#L276-L319)、[ExpressiveRoot.kt:177-180](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt#L177-L180)。
- **实现方案**：
  1. 将 `ExpressiveHostCallbacks.onSwitchAccount` 传入 `ReadOnlyDialogAccounts`：点击顶部任一账号 Chip 时先调用 `onSwitchAccount(account.slot)` 正式切换 `UserConfig.selectedAccount`、更新 `ConnectionsManager.setAppPaused(...)` 并清空旧账号导航栈（`nav.clearForAccountChange()`），再同步刷新列表选中态。
  2. 将 `selectedKey` 改为响应外部 `activeAccountSlot`（`LaunchedEffect(activeAccountSlot)`），避免通过设置页或通知切换账号后列表顶部仍停留在旧账号。
  3. 通知跳转切号（[ExpressiveRoot.kt:179](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt#L179)）同步调用 `nav.clearForAccountChange()` 防止跨账号栈污染。

### 2.11 `P0-11`：资料编辑防清空简介、头像 EXIF 旋转校正 & 隐私例外防丢失
- **问题定位**：[ExpressiveAccountProfileEdit.kt:77, 90-106, 161-174, 238-244](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveAccountProfileEdit.kt#L161-L174)、[ExpressiveSettingsAccountPrivacy.kt:647-706, 868-915](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettingsAccountPrivacy.kt#L658-L706)。
- **实现方案**：
  1. `ExpressiveEditProfileScreen` 引入 `bioLoaded: Boolean` 与 `bioModified: Boolean`：仅当 `initialFull != null`（或 `userInfoDidLoad` 已返回）或用户显式编辑过 `bio` 时才在 `TL_account.updateProfile` 附带 `flags = flags or 4`；收到 `mainUserInfoChanged` 时仅在 `!bioModified && !bioLoaded` 时填充 `bio`，不再覆盖用户主动清空的内容。
  2. 上传头像解码后，读取 `ExifInterface` / `AndroidUtilities.getImageOrientation` 对 `Bitmap` 做旋转/镜像矩阵变换再交给 `ImageLoader.scaleAndSaveImage`。
  3. 隐私设置页未拉回规则前展示加载占位（不以 `Nobody` 误导渲染 `null`）；在 `buildPrivacyInputRules` 中遇到内存缺失的例外 `uid` 时，先在 `Dispatchers.IO` 调用 `MessagesStorage.getInstance(slot).getUsers(missingIds)` 补全 `TLRPC.User` 后再构造 `InputUser`；若仍有无法解析的 `uid`，中止本次覆盖提交并提示刷新，杜绝静默清空用户“总是允许/从不允许”名单。

---

## 三、P1 主力顺手度修复与假开关清零详细实现规范（`P1-1` ~ `P1-12`）

### 3.1 `P1-1`：已读双勾（✓ / ✓✓）+ 聊天实时同步全覆盖 + 话题输入状态
- **文件**：[CachedHistory.kt:63](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedHistory.kt#L63)、[CachedMessageContent.kt:83-97](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedMessageContent.kt#L83-L97)、[CachedChat.kt:89-95, 1177-1189](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt#L89-L95)、[ChatHeaderState.kt:42-98](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatHeaderState.kt#L42-L98)、[ExpressiveRoot.kt:453](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt#L453)。
- **实现要点**：
  1. `readCachedMessages` 的 SQL `SELECT` 增加 `read_state` 列，并在 `CachedMessage` 尾部新增 `val unread: Boolean = false`（仅 `mine && id > 0` 时对照 `dialog.read_outbox_max_id` 与 `read_state` 判断：`id <= readOutboxMaxId` 或 `read_state == 0` 展示 **「已读 ✓✓」**，未读展示 **「已送达 ✓」**）。
  2. `CachedChat`（及共享观察器）补齐 `NotificationCenter.messagesRead`、`NotificationCenter.threadMessagesRead`、`NotificationCenter.didUpdateReactions`、`NotificationCenter.didUpdatePollResults`、`NotificationCenter.didLoadPinnedMessages`、`NotificationCenter.pinnedInfoDidLoad` 监听。
  3. 修复 `readNativePinnedMessageId`：主动查询或缓存 `didLoadPinnedMessages` 最新置顶消息 ID（并在无 `ChatFull` 时读取本地 `chat_pinned_v2` 表或 `controller.pinnedMessage` 状态），确保自己置顶/取消置顶或远端变更时顶栏横幅立即刷新。
  4. 将 `CachedChat` 当前选中的 `activeTopicId` 回调同步给顶栏，使 `rememberChatHeaderSubtitle(sel, activeTopicId)` 在 Forum 话题内正确展示当前话题的对方输入态。

### 3.2 `P1-2`：消息编辑实体保留 + 网页预览与链接预览恢复 + 云端锚点跳转 + 复杂草稿放行
- **文件**：[ChatMessageActions.kt:274-317, 715-774](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageActions.kt#L274-L317)、[ChatBusiness.kt:339-353, 426, 455-457](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt#L426)、[CachedChat.kt:492-514, 572-578](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt#L492-L514)。
- **实现要点**：
  1. **编辑消息**：`MessageActionDialogs` 判断 `hasMedia` 时同样排除 `media.kind == "网页"`，使带网页预览消息恢复 4096 字上限与“编辑消息内容…”标题；`editMessage` 若用户未重写格式化且原消息带有 `source.entities`，或支持编辑框内启用 `ComposerFormatBar`，则将有效实体写入 `req.entities` 并置位 `req.flags = req.flags or TLObject.FLAG_14`，避免编辑后清空全部加粗/链接/剧透格式。
  2. **恢复外发链接预览**：`textSendParams` 将 `searchLinks` 改为 `true`（仅当用户在输入栏显式关闭本次链接预览时才置 `false`）。
  3. **跳转未缓存锚点**：当 `jumpToMessage(msgId)` 在当前窗口未命中且本机 SQLite 亦无该消息时，发起 `TLRPC.TL_messages_getHistory`（`offset_id = msgId + 1, add_offset = -15, limit = 30`）写入缓存并 `history.open(msgId)` 精准定位，若目标已被删除则提示并清空 `pendingJumpId`（不再遗留死悬跳转）；同时修改首次进入定位逻辑（`CachedChat.kt:574`）：当 `selection.initialAnchorId > 0` 时优先滚动到 `initialAnchorId` 并高亮目标气泡，而非被旧 `draft.anchor` 抢占。
  4. **非简单云端草稿**：检测到 `!native.simple` 时仅展示顶部提示条并提供「按纯文本导入 / 清空云端草稿」按钮，不再拦截当前会话的新消息发送。

### 3.3 `P1-3`：本分支特色功能真接线（防撤回归档合并 + 受保护内容转发副本）
- **文件**：[CachedHistory.kt:145-157](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedHistory.kt#L145-L157)、[ChatMessageActions.kt:211, 372, 442](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageActions.kt#L211)、[LocalMessageArchive.java:123-220](../../../TMessagesProj/src/main/java/org/telegram/messenger/LocalMessageArchive.java#L123-L220)、[PrivacyControls.java:81-89](../../../TMessagesProj/src/main/java/org/telegram/messenger/PrivacyControls.java#L81-L89)。
- **实现要点**：
  1. **防撤回 / 重复查看真正显示**：在 `loadCachedMessages` 中，当 `SharedConfig.antiDeleteEnabled || SharedConfig.repeatViewOnceEnabled` 开启且正在浏览最新页附近（移除 `rows.isNotEmpty()` 限制，若当前仅剩归档消息也可显示）时，使用 `archive.loadMessages(...)` 取回 `archived: ArrayList<TLRPC.Message>` 并通过 `archive.mergeMessages(key.dialogId, loaded, archived)` 得到归并后的全量消息及 `archivedIds`，将新插入的归档消息同样经 `cachedMessage(..., antiDeleted = true)` 转换并按时间/ID 重排插入列表。
  2. **`protectedContentSendCopyEnabled` 接线**：在 `canForward`、`forwardMessage`、`forwardBatch` 与气泡操作弹窗中检测 `PrivacyControls.canIgnoreNoForwards(PrivacyControls.ProtectedContentAction.SEND_COPY, messageObject)`。当原会话受 `noforwards` 保护但用户开启了“允许转发副本”时，UI 明确标示为 **「以无来源副本转发」**，执行时构造本地无转发头副本消息（文本+实体 via `SendMessageParams` 或已下载媒体重新上传）发送至目标会话，避免服务端因 `TL_messages_forwardMessages` 直接报错 `CHAT_FORWARDS_RESTRICTED`。

### 3.4 `P1-4`：自动下载分网络预设联动 + 高清图状态一致 + 分组相册进度/取消/重试
- **文件**：[ChatAutoDownload.kt:70-137](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAutoDownload.kt#L70-L137)、[ChatTransfers.kt:21-35](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatTransfers.kt#L21-L35)、[ChatAttachments.kt:144, 201-229, 352](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAttachments.kt#L201-L229)、[ChatBusiness.kt:804](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt#L804)。
- **实现要点**：
  1. `ChatAutoDownloadCoordinator` 在 `readExpressiveAutoDownload()` 总开关为 `true` 的基础上，进一步查询 `DownloadController.getInstance(slot).canDownloadMedia(source)` 与当前网络类型（Wi-Fi / 移动数据 / 漫游）及语音消息大小上限，使“数据与存储”页的三套预设开关真正生效；
  2. 统一照片尺寸选择规则：`ChatTransfers` 默认首选 `1280px`（与 `ChatAutoDownload` 对齐，只有当最大尺寸已被手动下载时才切换为原图，或在全屏查看器提供“加载原图”按钮），消除已自动下载高清图下面仍长期挂着“下载/重试下载”的错觉；
  3. 解决分组相册无法取消/重试的问题（在 `ChatDraftStore` 记录刚发出的多图 submission 到最新负 ID 范围的映射，或在 `SendMessagesHelper.prepareSendingMedia` 保留 `info.params` 中的 `"expressive_submission"`），同时支持相册多选界面混选图片与视频；
  4. 当 `draft.hasAttachments` 为 `true` 时，[ChatBusiness.kt:804](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt#L804) 输入框实时按 `1024` 字符提示媒体说明字数限制。

### 3.5 `P1-5`：消息实体点击补全与消除 `Browser` 深链死黑洞
- **文件**：[CachedMessageContent.kt:663-694, 951](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedMessageContent.kt#L663-L694)、[ExpressiveIntentRouter.kt:82-86, 225-313](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveIntentRouter.kt#L225-L313)、[Browser.java:379, 456-482, 548-554](../../../TMessagesProj/src/main/java/org/telegram/messenger/browser/Browser.java#L456-L482)。
- **实现要点**：
  1. `cachedRichText`：对无协议头 `TL_messageEntityUrl` 自动补 `https://`；放行 `tg://` 协议；宽容编码含中文/空格路径后再用 `Uri.parse` 验证；为 `TL_messageEntityEmail`（`mailto:`）、`TL_messageEntityPhone`（`tel:`）、`TL_messageEntityMentionName`（跳对应 `userId` 资料页）、`Code`/`Pre`（点击复制代码块）与网页预览卡片补齐点击交互。
  2. `ExpressiveIntentRouter`：
     - 将 `t.me/+<纯数字>` 识别为手机号解析（`TLRPC.TL_contacts_resolvePhone`）打开对话，不再误判成群邀请哈希；
     - 正确解析 Forum 帖子链接 `t.me/group/<topicId>/<msgId>` 与 `t.me/c/<cid>/<topicId>/<msgId>`，提取真实的 `topicId` 与 `anchorMessageId`，支持 `?comment=` 与 `?thread=` 参数；
     - 识别 `t.me/addstickers/...`、`t.me/addemoji/...`、`tg://addstickers?...` 与 `tg://login?token=...` 路由（或衔接 P2 实现，P1 至少给明晰提示而非无限回弹）。`tg://login` 链接只提示改用扫码，不授权登录，原因见第七节。
  3. `Browser.java`：`openInExternalApp` 跳过 `mailto:`/`tel:` 重写避免损坏；当 `Browser.openAsInternalIntent` 检测到外发目标仍为 `ExpressiveActivity` 但已被标记或确定不受内建路由器支持（防止自发自收死循环）时，给出明确 Toast 或交由系统外部浏览器打开。
  4. `TMessagesProj_App/src/main/AndroidManifest.xml` 补充 `www.t.me`、`www.telegram.me`、`www.telegram.dog` 及 `android:autoVerify="true"`（若无签名指纹需谨慎测试避免阻断常规浏览）。

### 3.6 `P1-6`：投票体验、Bot 键盘保护与输入辅助完善
- **文件**：[CachedMessageContent.kt:833-874](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedMessageContent.kt#L833-L874)、[ChatMessageActions.kt:472-488](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageActions.kt#L472-L488)、[ChatBotKeyboards.kt:71-134, 343](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBotKeyboards.kt#L90-L134)、[ChatInputAssist.kt:54-63, 327-415, 510-534](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatInputAssist.kt#L327-L415)、[ChatPermissions.kt:110-118](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatPermissions.kt#L110-L118)。
- **实现要点**：
  1. **投票**：`multipleChoice` 投票支持勾选多个选项后再点击「提交投票」一次提交全选 `List<ByteArray>`；普通已投投票增加「撤回投票」按钮发送空 `options`；测验（`quiz`）已投后锁止再次提交并标出正确答案与解释文案（`solution`）。
  2. **Bot 键盘**：`resolveActiveReplyKeyboard` 跳过 `TL_replyInlineMarkup`，防止普通内联按钮覆盖底部的回复键盘；`ReplyKeyboardPanel` 移除 `.take(6)` 硬截断改为可纵向滚动 `verticalScroll`；点击回复按钮时构造纯净文本草稿（清空附带草稿附件与 `entitySpans`）；`SwitchInline` 优先读取 `message.source?.via_bot_id`，当 `!action.samePeer` 时弹出目标会话选择窗；对 `UrlAuth`/`WebView` 接入 `TL_messages_requestUrlAuth` 获取授权跳转或给出边界说明。
  3. **输入辅助**：`loadPermissionMetadata` 拉回 `UserFull` 后写入 `MessagesController.putUserInfo`（或同步直供 `loadBotCommandCandidates`），解决 1v1 Bot `/` 命令为空；`sendInlineAssistResult` 透传 `key.topicId`、追加 `busy` 防连点并在发送成功后清空 `draft.replyId`；对 `@word ` 仅当本地可匹配为 Bot（或防抖 `600ms` 后确认 `user.bot == true`）才请求 `TL_messages_getInlineBotResults`，消除普通 `@好友 ` 每键闪烁。

### 3.7 `P1-7`：贴纸/GIF 面板缩略图与单视频发送质量修复
- **文件**：[ChatEmojiPanel.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatEmojiPanel.kt)、[ChatAttachments.kt:254-292](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAttachments.kt#L254-L292)。
- **实现要点**：
  1. `ChatEmojiPanel` 收到 `fileLoaded`/`mediaRevision` 更新后，同步刷新 `onlineGifs` 每个结果对应的本地缩略图与动图路径；本地已缓存 GIF 若只有 `.mp4` 主体而无独立图片缩略图时，调用 `MediaMetadataRetriever` 提取首帧（缓存入 `ExpressiveBitmapCache`）或使用 `AnimatedVideoFrameView`，绝不把 `.mp4` 丢给 `BitmapFactory`；对于无静态 `PhotoSize` 的 `.tgs`/`.webm` 贴纸，使用首帧静态解码并缓存；在线 `@gif` 发送尊重 `draft.replyId`、`send_as`，当 `key.topicId == 1L`（General 话题）时不额外填充 `reply_to_msg_id = 1`。
  2. 单视频发送（[ChatAttachments.kt:254-292](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAttachments.kt#L254-L292)）：优先委托 `SendMessagesHelper.prepareSendingVideo`（或补全 `MediaMetadataRetriever.getFrameAtTime` 压缩为 `90x90` / `320x320` JPEG `TL_photoSize` 写入 `document.thumbs`，并确保对符合 faststart 的 MP4/或经视频压缩管线设置 `supports_streaming = true`），解决收端空白封面与大视频无法流式播放的问题。

### 3.8 `P1-8`：导出保存修复、圆形视频识别与阅后即焚闭环
- **文件**：[ExpressiveFileExport.kt:37-195](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveFileExport.kt#L37-L195)、[CachedMessageContent.kt:209-254, 882-895](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedMessageContent.kt#L882-L895)、[LocalMediaViewer.kt:136-156](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/LocalMediaViewer.kt#L136-L156)、[ChatTransfers.kt:49-50](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatTransfers.kt#L49-L50)。
- **实现要点**：
  1. `ExpressiveFileExport`：`fallbackExt` 补齐 `"语音" -> "ogg"`、`"音频" -> "m4a"`，贴纸按文件魔数或 `mime` 区分 `webp` / `tgs` / `webm`；`resolveExportMime` 不再返回 `"audio/*"` / `"image/*"` 等通配类型进入 `MediaStore`（全部映射至具体标准 MIME）；`openFileWithSystemApp` 改为 `suspend` 并在 `Dispatchers.IO` 执行文件暂存；API 23–28 保存前校验/请求 `WRITE_EXTERNAL_STORAGE` 权限，拒绝时提示而非静默落入私有目录误导用户。
  2. `CachedMessageContent` 解析 `TL_documentAttributeVideo.round_message`，在聊天气泡中以圆形裁剪预览 + 时长角标呈现圆形视频消息。
  3. 阅后即焚限时媒体（`media.ttl_seconds > 0`）：`ChatTransfers` 下载时当 `secretMediaTtlSeconds > 0` 传 `cacheType = 1`（落入缓存区而非持久相册目录）；`LocalMediaViewer` 打开后启动真实倒计时，当 `!SharedConfig.repeatViewOnceEnabled` 时在倒计时结束（或退出查看）时调用 `TL_messages_readMessageContents` 并立即删除本机临时媒体文件。

### 3.9 `P1-9`：通知点击 `topicId` 透传、聚合切号、Receiver 收口与权限状态即时刷新
- **文件**：[ExpressiveRoot.kt:216-227](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt#L216-L227)、[ExpressiveActivity.kt:202](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt#L202)、[ExpressiveIntentRouter.kt:338-365](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveIntentRouter.kt#L338-L365)、[OpenChatReceiver.java:33-38](../../../TMessagesProj/src/main/java/org/telegram/messenger/OpenChatReceiver.java#L33-L38)、[OpenAttachedMenuBotReceiver.java:25-30](../../../TMessagesProj/src/main/java/org/telegram/messenger/OpenAttachedMenuBotReceiver.java#L25-L30)、[ExpressiveSettingsAccountPrivacy.kt:44-204](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettingsAccountPrivacy.kt#L44-L204)。
- **实现要点**：
  1. `OpenChatById` 把 `action.topicId` 传给 `resolveDialogSelectionById` 与 `nav.popToChatOrOpen`，并在 [ExpressiveActivity.kt:202](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt#L202) 按当前激活话题调用 `nc.setOpenedDialogId(active.dialogId, activeTopicId)`。
  2. 当多会话聚合通知携带 `currentAccount` 但无具体 `dialogId` 时，解析为 `SwitchAccount` 动作切到目标账号的对话列表；对本机尚未入库的推送新私聊/群，兜底调 `TL_users_getUsers` / `TL_channels_getChannels` 补全再打开。
  3. `OpenChatReceiver` 与 `OpenAttachedMenuBotReceiver` 在所有异常或 `id == 0` 返回前确保调用 `finish()`。
  4. 通知设置页绑定 `LifecycleEventEffect(Lifecycle.Event.ON_RESUME)` 自动刷新 `notificationsAllowed` 与电池白名单状态；同步检查确认关闭“后台长连接保活服务”时提交 `commit()` 或确保 `ApplicationLoader.startPushService()` 读取到 `pushService = false` 后正确停止 `NotificationsService`。

### 3.10 `P1-10`：现代 Telegram 登录与二维码登录加固
- **文件**：[ExpressiveAuth.kt:92-187, 386-444](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveAuth.kt#L161-L187)、[ExpressiveQrAuth.kt:75-132](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveQrAuth.kt#L75-L132)、[ExpressiveRoot.kt:421-425](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt#L421-L425)。
- **实现要点**：
  1. 适配 `TL_auth_sentCodeTypeEmailCode`（提交 `TLRPC.TL_emailVerificationCode`），补全 `SetUpEmailRequired`/`FirebaseSms`/`FragmentSms`/`MissedCall`/`FlashCall` 等状态文案提示；为 `signIn` 与 `resendCode` 补全多跳 `PHONE_MIGRATE_*` / `USER_MIGRATE_*` / `NETWORK_MIGRATE_*` 处理。
  2. `activateExpressiveAccount` 除保存当前槽位外，额外把 `UserConfig.selectedAccount` 落盘到槽位 `0` 的配置（`UserConfig.getInstance(0).saveConfig(false)`），恢复 `ConnectionsManager.getInstance(accountSlot).setAppPaused(false, false)`，投递 `NotificationCenter.activeAccountChanged`，触发 FCM token 上传，并在回调中递增 `ExpressiveActivity.accountRevision` 以自动触发 Android 13+ 通知权限申请。
  3. 二维码登录根据服务器返回的 `res.expires` 与指数退避/服务器 `FLOOD_WAIT_X` 控制 `exportLoginToken` 轮询节奏；若 `SESSION_PASSWORD_NEEDED` 后拉取 `TL_account.getPassword()` 异常，跳出轮询并展示显式重试按钮，避免死循环高频刷接口。

### 3.11 `P1-11`：对话列表分页、自定义文件夹排序与静音同步
- **文件**：[ReadOnlyDialogs.kt:40-240, 705-896](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt#L40-L240)、[DialogListActions.kt:34](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/DialogListActions.kt#L34)、[ExpressiveFoldersSettings.kt:311](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveFoldersSettings.kt#L311)。
- **实现要点**：
  1. 当 `activeFolderId > 0`（自定义文件夹）或勾选「仅未读」后筛选结果 `rows.isEmpty()` 且 `hasMore == true` 时，触发有上限的自动分页加载（如最多连续自动预加载 5 页直到有匹配或到 `endReached`），且列表空状态区始终保留「加载更多会话」按钮（移除 `rows.isNotEmpty()` 隐藏条件）。
  2. 修复 `CONFLATED` 120ms 防抖吞掉 `isLoadingDialogs = true -> false` 的状态变化：在触发 `loadDialogs` 时显式记录 `paginationEpoch++` 并监听 `NotificationCenter.dialogsNeedReload` 完成信号；当 `EXCLUDE_ARCHIVED` 启用时停止无关的归档列表分页；支持下拉或按钮重试恢复网络失败后的 `loadingDialogs` 状态。
  3. 自定义文件夹视图按 `filter.pinnedDialogs` 独立排序置顶且把主列表与归档列表按最后消息时间统一合并排序；在自定义文件夹内执行置顶/取消置顶时向 `controller.pinDialog` 传入当前 `activeFolderId`（`DialogListActions.kt:34`）；对过期 Premium 锁定的文件夹（`filter.locked`）显示锁定标识。
  4. 观察 `NotificationCenter.notificationsSettingsUpdated` 实时同步静音图标；[ExpressiveFoldersSettings.kt:311](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveFoldersSettings.kt#L311) 提供全量可搜索会话选择器（移除 `.take(15)` 硬截断）并增加「固定排除会话（`excludeDialogIds`）」编辑。

### 3.12 `P1-12`：资料页动态刷新、Reaction 排行直通与群管封禁解封
- **文件**：[ExpressiveProfile.kt:63-149, 335-348](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveProfile.kt#L63-L149)、[ExpressiveRoot.kt:928-933](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt#L928-L933)、[ExpressiveReactionRank.kt:46, 87](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveReactionRank.kt#L46)、[GroupManagement.kt:153, 220](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/GroupManagement.kt#L153)。
- **实现要点**：
  1. `ExpressiveProfileScreen` 进入时主动调用 `loadUserInfo` / `loadFullChat` 并监听 `userInfoDidLoad`、`chatInfoDidLoad`、`fileLoaded`、`blockedUsersDidLoad`、`updateInterfaces`，同时触发 `photo_big` 高清头像下载，确保点进陌生人/群成员/未缓存频道时简介、共同群、关联讨论群、邀请链接及头像全量就位；支持简介文本超链接/`@` 提及点击、点击共同群查看列表、普通成员只读查看成员列表。
  2. 从频道资料页点击「Reaction 排行」时（[ExpressiveRoot.kt:928-933](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt#L928-L933)），若 `initialMessages.isEmpty()`，自动将初始统计区间设为「近 7 天」并发起云端拉取统计（并把自定义表情反应展示为可见占位名称/贴纸标识而非全部折叠成 `"✨"`）。
  3. `GroupManagement` 增加 `MemberFilter.Kicked`（`TLRPC.TL_channelParticipantsKicked`）列表并支持一键解除封禁（`editBanned` 清除 `view_messages`）；基础群移出成员改为调用 `TLRPC.TL_messages_deleteChatUser`，仅针对超级群限制单独禁言修改。

---

## 四、P2 性能稳定性加固与缺失主力功能补齐详细实现规范

### Part A：性能与长期稳定性加固（`P2-A1` ~ `P2-A6`）

1. **`P2-A1` 聊天页精准事件过滤与异步消息富化**
   - **定位**：[CachedChat.kt:96-115](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt#L96-L115)、[CachedHistory.kt:159-162](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedHistory.kt#L159-L162)。
   - **方案**：在 `CachedChat` 事件过滤中不再对 `else -> true` 放行全量 SQLite 重读——针对 `updateInterfaces` 检查是否涉及当前会话 ID 或在场用户/置顶状态，`fileLoaded`/`fileLoadFailed` 仅驱动媒体状态版本号 `mediaRevision++` 而不触发整段 SQLite 重新查询（`history.refresh()`），`dialogsNeedReload`/`blockedUsersDidLoad` 精准按 `dialogId` 过滤；将 `enrichCachedMessage` 尽量移到后台队列批量完成，减少主线程构造 `MessageObject` 开销。
2. **`P2-A2` 消除组合期主线程磁盘 I/O 与逐帧草稿写入**
   - **定位**：[ChatTransfers.kt:134-136](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatTransfers.kt#L134-L136)、[CachedMessageContent.kt:910](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedMessageContent.kt#L910)、[CachedChat.kt:587-599, 1020](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt#L587-L599)、[ChatDraftStore.kt:52-55](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatDraftStore.kt#L52-L55)。
   - **方案**：`localAttachment` 与文件大小查询通过 `remember(message.id, mediaRevision)` 并在 `Dispatchers.IO` 缓存，不在 `@Composable` 每次重组直接调 `file.length()`/`fileDatabase`；滚动锚点监听增加 `debounce(300)` 且仅 `apply()`，离开会话或 `onPause` 再 `flush()`；复用 `ThreadLocal` / `remember` 的时间格式化器避免每条气泡重复创建 `DateFormat`。
3. **`P2-A3` 动态贴纸/GIF 位图安全回收、并发流控与内存响应**
   - **定位**：[ChatAnimatedMedia.kt:109-266, 305](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAnimatedMedia.kt#L109-L266)、[ExpressiveBitmapCache.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveBitmapCache.kt)、[ExpressiveActivity.kt:358-361](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt#L358-L361)。
   - **方案**：在 `ChatAnimatedMedia` 退出时仅将 `frameBitmap = null` 并等待下一帧重组脱离绘制树后再异步清理，或直接交由 GC 回收避免工作线程提前 `recycle()` 撞上 RenderThread 触发 `trying to use a recycled bitmap` 崩溃；增加 `Semaphore(permits = 3)` 限制同时运行的 `.tgs`/`.webm`/GIF 原生解码器并发数；按 `frameRotation` 修正旋转 GIF 的 `aspectRatio`；`ExpressiveBitmapCache` 接入并发解码去重并在 `ExpressiveActivity.onTrimMemory` 按级别清理缓存。
4. **`P2-A4` 附件目录垃圾回收与缓存清理保护公开相册**
   - **定位**：[ChatAttachments.kt:172-173](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAttachments.kt#L172-L173)、[ExpressiveSettingsNetworkStorage.kt:490, 521-567](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettingsNetworkStorage.kt#L521-L567)。
   - **方案**：`expressive-attachments` 在删除草稿附件、发送确认及定时启动清理时自动删掉已无引用且超过 7 天的旧副本；相机拍照导入完成后立即删除 `expressive-camera/` 临时文件；清理存储缓存时排除 `MEDIA_DIR_IMAGE_PUBLIC` 与 `MEDIA_DIR_VIDEO_PUBLIC`（不误删用户相册可见文件），清理后通知 `FileLoader`/`MessagesStorage` 重建路径状态。
5. **`P2-A5` 打字广播真正 4 秒节流、慢速模式不冻与生产熔断接通**
   - **定位**：[CachedChat.kt:388-401](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt#L388-L401)、[ChatBusiness.kt:517-524](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt#L517-L524)、[ExpressiveLauncher.kt:52-64](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveLauncher.kt#L52-L64)、[ExpressiveRoot.kt:57](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt#L57)。
   - **方案**：`CachedChat` 使用独立时间戳变量记录 `lastTypingSentMs`，在持续编辑期间距上次发送满 `4000ms` 才再次调用 `sendNativeTypingAction`（而非每次按键重启 `LaunchedEffect` 立即发 RPC）；`ChatBusiness` 慢速模式倒计时将 `slowmodeTick` 放入 `LaunchedEffect(key, slowmodeLeftInitial, slowmodeTick)`；在 `ExpressiveActivity.onCreate` 真实调用 `ExpressiveLauncher.guardFor(this).beginLaunch()` 并统一 `ExpressiveLauncher` 重置的目标 SharedPreferences 名称为 `"expressive_debug_study"`。
6. **`P2-A6` 其余并发/边界细节收敛**
   - `GroupManagement` 成员搜索加 `300ms` 防抖；`ExpressiveProfile` 共享媒体「加载更多」增加 `loadingMore` 锁并移到 `Dispatchers.IO`；`ExpressiveCreateFlows` 监听 `contactsDidLoad` 且在拉人遇 `USER_PRIVACY_RESTRICTED` 时显式提示；`PasscodeConfigDialog` 复用 `SharedConfig.increaseBadPasscodeTries()` 限流；`ExpressiveAccountProfileEdit` 登出时挂断活跃通话、恢复下一账号 `ConnectionsManager` 并在最后账号清除本地锁屏密码；`ExpressiveSettingsNetworkStorage` 离开代理页取消 `checkProxy` 请求；确认发消息仅在当前位于底部区域（`firstVisibleItemIndex <= 2`）时平滑滚动到底；`ExpressiveActivity` 利用 `onSaveInstanceState` 持久化拍照输出 URI 与待处理操作类型以抵御低内存 Process Death。

---

### Part B：缺失日常主力功能完整度补齐（`P2-B1` ~ `P2-B8`）

1. **`P2-B1` 扫一扫授权桌面 / 网页端登录（Scan QR to Authorize）**
   - **涉及文件**：[ExpressiveSettingsAccountPrivacy.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettingsAccountPrivacy.kt)、[ExpressiveIntentRouter.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveIntentRouter.kt)、新增 `ExpressiveQrScanner.kt`。
   - **实现细节**：
     - 在「设置 -> 活跃设备」页顶部增加 **「关联桌面端 / 网页端（扫描二维码）」**；
     - 基于 Android `Camera2` / `ImageReader` + 仓库已内置 `com.google.zxing:core:3.5.4`（`QRCodeReader` + `HybridBinarizer` + `PlanarYUVLuminanceSource`）实现轻量纯 Compose 扫码弹窗，并支持从系统相册选图离线解码二维码；
     - 只有扫码结果会解析 `tg://login?token=...`（URL-Safe Base64 解码为 `ByteArray`），弹二次确认后发送 `TLRPC.TL_auth_acceptLoginToken`，成功后立即刷新「活跃设备」列表并展示授权设备名与位置。从链接打开时不授权，见第七节。

2. **`P2-B2` 全局 / 后台语音与音频播放器 + 按住说话手势**
   - **涉及文件**：新增 `ExpressiveAudioPlayerBar.kt`、修改 [ExpressiveRoot.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt)、[CachedMessageContent.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedMessageContent.kt)、[ChatVoiceRecorder.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatVoiceRecorder.kt)。
   - **实现细节**：
     - 语音/音频气泡播放切换至底层 `MediaController.getInstance().playMessage(messageObject)` / `pauseMessage(...)` / `seekToProgress(...)` / `setPlaybackSpeed(...)`（自动联动 `MusicPlayerService` 通知栏控制、多条语音连续播放与听筒距离传感器切换）；
     - 监听 `NotificationCenter.messagePlayingDidStart`、`messagePlayingPlayStateChanged`、`messagePlayingProgressDidChanged`、`messagePlayingDidReset`、`messagePlayingSpeedChanged`，在 `ExpressiveRoot` 顶部挂载全局 **「迷你音频播放条」**（支持播放/暂停、倍速 `1x/1.5x/2x`、关闭与点击跳转回播放所在消息），离开聊天页面仍可持续后台收听；
     - 聊天输入框麦克风升级支持 **按住录音 / 上滑锁定继续录 / 左滑取消** 经典手势，同时保留单击展开试听模式作为辅助无障碍回退。

3. **`P2-B3` ExoPlayer 流式视频播放、全屏横屏与跨聊天媒体横滑相册**
   - **涉及文件**：[LocalMediaViewer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/LocalMediaViewer.kt)、[CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt)。
   - **实现细节**：
     - 将视频播放器从原生 `MediaPlayer` 升级为仓库内置的 `com.google.android.exoplayer2.ExoPlayer`，支持 `SharedConfig.streamMedia` 边下边播（配合 `FileStreamLoadOperation`）与硬件/软件均衡解码、静音开关、播放倍速、进度条拖动结束时再 `seekTo`（`onValueChangeFinished`）避免频繁拖动卡顿；
     - 增加全屏暗色沉浸式视频窗口与横竖屏切换按钮；
     - 用 `HorizontalPager` 升级 `LocalMediaViewer`，从任意图片/视频点开可左右横滑浏览当前聊天所有已加载媒体（不局限同 `grouped_id`），支持直接在查看器内点击下载未缓存媒体，并依据图片自然宽高比渲染并隔离缩放手势与 `HorizontalPager` 滑动冲突。

4. **`P2-B4` 完整群组 / 频道管理 + 新建话题与投票**
   - **涉及文件**：[GroupManagement.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/GroupManagement.kt)、[ChatBusiness.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt)、[CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt)。
   - **实现细节**：
     - **基础资料编辑**：修改群/频道名称（`TLRPC.TL_channels_editTitle` / `TLRPC.TL_messages_editChatTitle`）、简介（`TLRPC.TL_messages_editChatAbout`）、群头像及公开 `@username`；
     - **邀请链接全管理**：接入 `TLRPC.TL_messages_getExportedChatInvites`、`TL_messages_exportChatInvite`、`TL_messages_editExportedChatInvite`，支持新建/复制/吊销链接、设置有效期、使用人数上限与入群需管理员审批开关；
     - **成员与权限治理**：增加「添加成员」、成员列表和入群审批列表分页续载、管理员提拔与精细权限开关（`TLRPC.TL_channels_editAdmin`）、默认成员权限（`TLRPC.TL_messages_editChatDefaultBannedRights`）、慢速模式档位（`TLRPC.TL_channels_toggleSlowMode`）、消息自动删除周期（`TLRPC.TL_messages_setHistoryTTL`）与解散群/频道（`TLRPC.TL_channels_deleteChannel`）；
     - **新建 Forum 话题与发起投票**：Forum 管理页支持通过 `TL_forum.TL_messages_createForumTopic` 创建新话题；聊天 `+` 面板增加 **「发起投票」**，通过 `TLRPC.TL_inputMediaPoll` 支持普通单选/多选/匿名投票及问答测验模式（含正确答案与解析）。

5. **`P2-B5` 聊天进阶互动（云端搜索 / 划词引用 / 高级转发 / 静默与多置顶 / 自定义定时 / 全量回应 / 贴纸安装）**
   - **涉及文件**：[CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt)、[ChatMessageActions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageActions.kt)、[ChatBusiness.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt)、[ChatEmojiPanel.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatEmojiPanel.kt)、[ExpressiveIntentRouter.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveIntentRouter.kt)。
   - **实现细节**：
     - 聊天搜索升级支持 `TLRPC.TL_messages_search` 云端全文检索及「上一条/下一条」跳至任意历史消息；
     - 支持在消息详情弹窗选中部分文本生成 `ReplyQuote` 引用回复（带 `quote_text` / `quote_offset`）；
     - 转发面板支持搜索归档会话与联系人、切换「隐藏发送者姓名」/「隐藏媒体说明」、多选转发目标与附带转发留言；
     - 置顶对话框支持「仅提醒自己（私聊）」与「静默置顶（不通知全员）」，并支持查看/跳转群内多条置顶消息；
     - 定时发送面板增加系统日期+时间自定义选择器；
     - 气泡回应弹窗支持展开完整 Emoji（与 Premium 自定义表情 `TL_reactionCustomEmoji` 及多选回应）；
     - 对接 `TL_messages_getStickerSet` 与 `TL_messages_installStickerSet`，实现点击贴纸或打开 `t.me/addstickers/<shortName>` 弹窗预览并一键安装/移除整套贴纸包。

6. **`P2-B6` 加密私密对话（Secret Chat）支持**
   - **涉及文件**：[ExpressiveCreateFlows.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveCreateFlows.kt)、[ReadOnlyDialogs.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt)、[CachedHistory.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedHistory.kt)、[ChatBusiness.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt)、[ExpressiveIntentRouter.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveIntentRouter.kt)。
   - **实现细节**：
     - 在联系人资料页与新建页增加「发起私密加密聊天」入口，委托 `SecretChatHelper.getInstance(slot).startSecretChat(activity, user)` 发起密钥协商；
     - 解除 `ReadOnlyDialogs`、`CachedHistory`、`ChatBusiness`、`ExpressiveIntentRouter` 对 `DialogObject.isEncryptedDialog` 的硬屏蔽，在列表展示加密锁标并支持密钥指纹展示与端到端消息自毁计时器设置。

7. **`P2-B7` 联系人管理、2FA 邮箱找回、存储/外观完善与列表指示器**
   - **涉及文件**：[ExpressiveContacts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveContacts.kt)、[ExpressiveTwoStepSettings.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveTwoStepSettings.kt)、[ExpressiveSettingsNetworkStorage.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettingsNetworkStorage.kt)、[ExpressiveSettings.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettings.kt)、[ReadOnlyDialogs.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt)、[ExpressiveCallOverlay.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveCallOverlay.kt)。
   - **实现细节**：
     - **联系人**：申请 `READ_CONTACTS` 运行时权限同步通讯录；增加添加联系人（`TL_contacts_addContact`）、编辑备注姓名与删除联系人（`TL_contacts_deleteContacts`）；
     - **2FA 找回**：在登录与设置 2FA 页接入 `TLRPC.TL_auth_requestPasswordRecovery` 与 `TLRPC.TL_auth_recoverPassword`，并支持已开启 2FA 时补绑/修改恢复邮箱；
     - **存储与外观**：存储页接入 `Keep-Media` 保留周期（3 天/1 周/1 月/永久）与最大缓存占用限制；隐私页接入全局默认消息自毁定时器与陌生人自动归档静音；外观页支持全局字体缩放、气泡颜色与聊天背景调节；
     - **对话列表指示器与 Shared Media**：列表行补全草稿提示（`草稿：`）、正在输入状态、`@` 未读提及与未读回应角标、群消息发件人姓名、发出状态勾号、在线绿点及下拉刷新；`SharedMediaRepository` 补齐音乐（`TL_inputMessagesFilterMusic`）与 GIF（`TL_inputMessagesFilterGif`）分栏并支持列表内直下；`ExpressiveCallOverlay` 接入 `VoIPService` 4-Emoji 端到端加密校验显示与真实网络信号格。

8. **`P2-B8` 全量多语言国际化（i18n）与 RTL 实时响应**
   - **涉及文件**：新增 `ExpressiveStrings.kt`、`TMessagesProj_App/src/main/res/values/expressive_strings.xml`、`values-zh-rCN/expressive_strings.xml`、修改 [ExpressiveActivity.kt:256](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt#L256) 及 53 个 `.kt` 文案位置。
   - **实现细节**：
     - 统一抽取中文硬编码文案（按钮、对话框、状态提示、日期格式如“昨天/M月d日”）至 `ExpressiveStrings` 资源与 `LocaleController.getString(...)`（优先消费 Telegram 远端动态语言包，兜底应用内双语资源），监听语言切换事件实时重组界面；
     - `ExpressiveActivity` 响应式订阅 `LocaleController.isRTL`，支持切换 RTL 语言后即时翻转布局方向。

---

## 五、推荐分批实施路线图

| 实施批次 | 包含范围 | 建议里程碑标签 | 关键门禁 |
| --- | --- | --- | --- |
| **阶段 0（随时可做）** | 在 `TB321FU` 空闲时补跑 `navigation` 与 `business` 回归测试，核验基线 `802cf0ec4` 全通过 | — | `7/7 androidTest` 全绿 |
| **阶段 1（最高优先）** | 完成全部 **`P0-1` ~ `P0-11` 止血修复** | `milestone/expressive-p0-hotfix` | 双 ABI 单测 + R8 审计 + 真机核心流程/中文输入/来电/锁屏实测全过 |
| **阶段 2** | 完成全部 **`P1-1` ~ `P1-12` 主力体验与假开关清零** | `milestone/expressive-p1-parity` | 双 ABI 单测 + `arm64Release` & `afatRelease` 构建签名 + 防撤回/已读/深链/投票/群管实测 |
| **阶段 3** | 完成全部 **`P2-A1` ~ `P2-A6` 性能稳定性加固** | `milestone/expressive-p2-perf` | 长聊滚动 `bench-expressive-perf.mjs` `jankPct < 1%`、无内存泄漏/Bitmap 异常 |
| **阶段 4** | 按需分批推进 **`P2-B1` ~ `P2-B8` 缺失主力功能**（推荐顺序：`B1 扫码授权 PC -> B2 全局播放器 -> B3 ExoPlayer/横滑 -> B4/B5 群管与聊天高级能力 -> B6/B7/B8`） | `release/v2.2.0-standalone` | 完整 Release 包体达标（`arm64 <= 38 MB`, `afat <= 65 MB`）+ 7/7 自动化 + 人工 UAT 封板 |

---

## 六、测试、构建与验收矩阵

### 6.1 自动化测试扩展规划
- 新增 3 套纯 Kotlin/JVM 单元测试套件（位于 `TMessagesProj_App/src/test/java/org/telegram/ui/expressive/`）：
  1. `ExpressiveAuditP0Test.kt`：覆盖 `buildTlDialogFilterFromInternalFlags` 序列化回环（含 `color=0`/排除位）、`computePasscodeRetrySeconds` 负差值防溢出、`isExpressivePasscodeLocked` 锁态判定、`findAvailableAuthSlot` 满槽返回 `null`、`ExpressiveShareSheet` 文件名保留与后缀推断、`ChannelComments` 讨论区 `ChatKey` 限制逻辑；
  2. `ExpressiveAuditP1Test.kt`：覆盖 `LocalMessageArchive` 合并结果转换、`PrivacyControls.SEND_COPY` 判定、`parseExpressiveUri` 对 `t.me/+手机号` 与 Forum 多段链接识别、`Browser` 内部链接防死循环逻辑、投票多选/撤回状态机、文件导出 MIME 合法性校验；
  3. `ExpressiveAuditP2Test.kt`：覆盖 `tg://login?token=` Base64URL 解码与 `setTyping` 4 秒节流时间窗纯函数。

### 6.2 必过命令与验收门禁

```bash
# 1. 双 ABI JVM 单元测试（0 failures, 0 skipped）
./gradlew :TMessagesProj_App:testArm64DebugUnitTest :TMessagesProj_App:testAfatDebugUnitTest

# 2. Debug / 仪器测试包与双 ABI Release 编译
./gradlew :TMessagesProj_App:assembleArm64Debug :TMessagesProj_App:assembleArm64DebugAndroidTest \
          :TMessagesProj_App:assembleArm64Release :TMessagesProj_App:assembleAfatRelease

# 3. Release R8 跨模块符号完整性校验（必须 0 stripped symbols）
node docs/design/check-r8-cross-module-symbols.mjs --variant arm64Release
node docs/design/check-r8-cross-module-symbols.mjs --variant afatRelease

# 4. 签名校验与包体门禁（arm64 <= 38 MB, afat <= 65 MB）
apksigner verify --verbose --print-certs TMessagesProj_App/build/outputs/apk/arm64/release/app.apk
apksigner verify --verbose --print-certs TMessagesProj_App/build/outputs/apk/afat/release/app.apk
```

### 6.3 真机 `TB321FU` 重点人工 + 自动化 UAT 核查清单
1. **自动化回归 7/7 全绿**：`default`、`screens`、`daily`、`route-a`、`adaptive`、`navigation`、`business`；
2. **输入法与聊天核心**：中文全键盘拼音连续输入、旧媒体过期重新下载、已读 ✓✓ 同步、编辑含格式及网页预览消息、普通讨论群发评论、跳转未缓存历史引用；
3. **安全与特色开关**：密码锁自动定时锁定 & 重启防溢出、`FLAG_SECURE` 开关即时生效、防撤回删除恢复展示、受保护群转发副本、数据与存储分网络开关生效；
4. **音视频与跨端联动**：Opus 取消立即重录零崩溃且波形播放正常、锁屏来电亮屏接听与蓝牙路由、从相册/第三方 App 分享带完整扩展名文档、手机扫码授权桌面端登录成功。

---

## 七、2026-12-15 复查修复：界面显示成功、实际没有生效的操作

这 8 项的共同点是本机显示已完成，但服务器或对方没有收到，或者效果与界面文字不符。对应单元测试为 `ExpressiveTrustFixesTest.kt`；通话、私密聊天双端同步和登录确认尚未在真机上验证。

| 操作 | 原来的实际效果 | 现在的做法 | 主要文件 |
| --- | --- | --- | --- |
| 删除群组 / 频道会话、退出群组、取消订阅 | 超级群和频道只清掉本地会话，账号仍是成员 | 先请求 `messages.deleteChatUser` / `channels.leaveChannel`，成功后再删本地；超级群和频道的所有者不能这样退出，因为服务器会把所有权转给别人 | [DialogListActions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/DialogListActions.kt) |
| 禁言成员 | 只设 `send_messages`，序列化时被重算成空限制，等于解除限制 | 设置全部 `send_*` 子项，并保留已有的其他限制；时间按服务器时间计算 | [GroupManagement.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/GroupManagement.kt) |
| 删除私密聊天里的消息 | 没有传 `random_id`，对方设备上仍然保留 | 通过加密通道通知对方删除，弹窗写明对方也会删除 | [ChatMessageActions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageActions.kt) |
| 打开 `tg://login` 链接 | 确认一次就让另一台设备登录账号 | 只提示去「设备与登录会话」扫码；只有扫码结果能授权 | [ExpressiveIntentRouter.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveIntentRouter.kt) |
| 切换扬声器 / 听筒 / 蓝牙 | 把 `AUDIO_ROUTE_*` 传给编号不同的 `setAudioOutput` | 改用 `setAudioRoute` | [ExpressiveCallOverlay.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveCallOverlay.kt) |
| 视频通话中离开应用或锁屏 | 摄像头继续拍摄并发送 | 在 `ON_STOP` 暂停画面，回到通话界面后恢复 | [ExpressiveCallOverlay.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveCallOverlay.kt) |
| 新设备登录提醒 | 收到更新后直接丢弃 | 恢复 `UnconfirmedAuthController`，会话列表顶部和「设备与登录会话」都可确认或终止 | [ExpressiveUnconfirmedLogins.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveUnconfirmedLogins.kt) |
| 编辑管理员 | 没列出的权限（匿名、快拍、头衔等）被一并收回 | 在原有权限上只改列出的项；频道的「编辑消息」单独列出 | [GroupAdminTools.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/GroupAdminTools.kt) |

---

## 八、2026-12-15 第二批修复：日常使用中最容易碰到的六个问题

对应单元测试为 `ExpressiveEverydayFixesTest.kt`，覆盖其中的判断逻辑。点链接、边下边播和屏幕常亮已在 MuMu 的正式版上用官方频道验证；通话和多设备同步尚未在设备上验证。

| 现象 | 原因 | 现在的做法 | 主要文件 |
| --- | --- | --- | --- |
| 点 `telegra.ph`、`telegram.org/blog` 链接没有反应 | 独立版没有 Instant View 阅读器，`openArticle` 通知没有接收方；博客链接又被当成应用内链接退回 | 没有阅读器时直接交给浏览器打开 | [Browser.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/browser/Browser.java) |
| 点机器人键盘按钮后，输入框里没发出的草稿被清掉 | 按钮文字先写进输入框，再按普通消息发送 | 按钮文字单独发送，本机和云端草稿都保留；正在引用的消息随按钮文字发出 | [ChatBusiness.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt)、[CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt) |
| 边下边播的视频在下载完成时跳回开头 | 播放来源从 `tg://` 换成本地文件，播放器随之重建 | 一直沿用打开时的来源，只有本地文件被删除时才换 | [ExpressiveVideoPlayer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveVideoPlayer.kt) |
| 看视频或视频通话时屏幕自动熄灭 | 播放画面没有设置 `keepScreenOn` | 播放、缓冲和通话有画面时保持常亮，停止后恢复系统设置 | [ExpressiveVideoPlayer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveVideoPlayer.kt)、[LocalMediaViewer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/LocalMediaViewer.kt)、[ExpressiveCallOverlay.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveCallOverlay.kt) |
| 会话列表的 `@` 和回应角标一直清不掉 | 只上报已读位置，没有上报看过的提及和回应 | 见下方说明 | [ChatSeenContent.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatSeenContent.kt) |
| 黑名单只显示前 20 人 | 只请求第一页；请求失败后还会一直停在读取状态 | 滚到底自动读取下一页，失败时可点按重试 | [ExpressiveSettingsAccountPrivacy.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettingsAccountPrivacy.kt)、[MessagesController.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java) |

`@` 和回应按以下规则上报：

- 消息在屏幕上停留 0.6 秒算看过。语音和圆形视频要播放或点开，限时媒体在关闭时上报。
- 与「滚到底部自动标为已读」共用一个开关。应用在后台、上锁，或聊天被全屏通话、媒体查看器盖住时不上报。
- 角标先按本机数量减少，再以服务器返回的数量为准。论坛话题和其他设备上的已读不一定计入本机数量。
- 手动「标为已读」会同时清掉这两种角标；在话题里操作时只清该话题的部分。
- 防撤回保留的消息不上报，服务器上已经没有这条消息。

---

## 九、2026-12-15 MuMu 验证中发现的三个问题

第二批修复已在未登录的 MuMu（Android 12，x86_64）上用 [AuditFixesCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/AuditFixesCheck.kt) 逐项验证，过程中又发现并修复了下面三个问题。

| 现象 | 原因 | 现在的做法 | 主要文件 |
| --- | --- | --- | --- |
| 连续两次打开几秒就划掉，第三次打开时主题恢复默认，并提示「检测到界面状态异常」 | 崩溃保护把所有没撑过 5 秒的启动都算成崩溃 | Android 11 起查系统记录的退出原因，只有崩溃和无响应才计数；更早的系统没有这份记录，仍按原规则 | [ExpressiveLauncher.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveLauncher.kt) |
| 「仅未读」筛选看不到只有 `@` 或回应角标的会话 | 筛选只看未读条数和手动标记 | 与「标为已读」使用同一个判断 | [ReadOnlyDialogs.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt) |
| 登录页停留十几秒后二维码不再更新，扫码也没有反应 | 网络层把没有登录的账号当作在后台，约 10 秒后断开连接；上游登录页的唤醒步骤随旧界面一起被删 | 登录页显示期间保持连接，离开或切到后台后照常休眠 | [ExpressiveAuth.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveAuth.kt) |

---

## 十、2026-12-15 在正式版里阅读频道时发现的问题

正式版装到 MuMu 后，用真实账号只读浏览 Telegram 官方频道，发现并修复了下面这些问题。设备检查在 [ReadingFixesCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ReadingFixesCheck.kt)，随 `fixes` 套件运行；判断逻辑的单元测试是 `ExpressiveReadingFixesTest.kt`。

| 现象 | 原因 | 现在的做法 | 主要文件 |
| --- | --- | --- | --- |
| 聊天内搜索点云端结果后，列表又跳到别的消息 | 载入那段历史后，本机命中的行号变了，列表被滚回本机命中 | 只有输入和逐条跳转会移动列表。当前位置按消息记录，载入更多消息后计数随之更新。跳转途中又载入消息时，按新的位置继续滚动 | [CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt) |
| 第一次打开的频道有时一直空白 | 自动拉取第一页时，列表一刷新就把它取消，而且不再重试 | 刷新不打断拉取；中途离开的，回来后重新拉取。评论区相同 | [ChatCloudHistory.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatCloudHistory.kt) |
| 点聊天里的图片和视频没有反应 | 只有「打开本机媒体」按钮能点 | 点画面打开，长按选中消息；多选时点画面切换选中 | [CachedMessageContent.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedMessageContent.kt) |
| 每条频道评论都多一行「原消息不在本机缓存」 | 评论和话题消息用回复信息标明自己属于哪个帖子或话题，被当成了引用 | 只标明所属位置的回复信息不再显示成引用 | [CachedHistory.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedHistory.kt) |
| 重启后，缓存消息的发送者显示成「用户 123456」 | 名字只在内存里找，重启后大多数人还没有载入 | 读取消息时，从本机数据库一并载入相关的人和频道 | [CachedHistory.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedHistory.kt) |
| 没订阅的频道资料页也有「取消订阅频道」；有多个用户名的频道不显示用户名 | 没有判断是否已加入；只读旧的单个用户名字段 | 没有加入、会话列表里也没有的频道和群组不显示退出按钮；各处都取公开用户名 | [ExpressiveProfile.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveProfile.kt) |
| 自定义表情回应显示成 `✨#2528` | 没有取得表情的图片 | 从本机或服务器取得后画成图片；之前显示它代表的普通表情，未知时显示 `✨` | [ChatCustomEmoji.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatCustomEmoji.kt) |
| 打开聊天内搜索后还要再点一下才能输入 | 搜索框没有请求焦点 | 打开后直接输入 | [CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt) |
| 会话列表停在顶部时，来了新消息的会话排到最前面，却被挡在屏幕上方 | 列表按原来的第一行保持位置 | 停在顶部时始终显示最前面的会话；往下滚动后位置不变 | [ReadOnlyDialogs.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt) |
| 主列表往下滚后切到「归档」，归档停在中间 | 所有列表共用一个滚动位置 | 每个账号的每个文件夹各记各的位置 | [ReadOnlyDialogs.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt) |
| 系统是中文，「正在输入」、在线状态、系统提示和日期却是英文 | 见下方说明 | 见下方说明 | [LocaleController.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/LocaleController.java)、[strings.xml](../../../TMessagesProj/src/main/res/values-zh-rCN/strings.xml) |

中文系统上的语言按以下规则选择：

- Telegram 官方有「简体中文」语言包（`zh_hans`），但代码与系统语言对不上，不会自动选中。上游靠启动时的提示让用户选择，这个提示已随旧界面删除，现在由会话列表顶部的提示卡代替（[ExpressiveLanguageCard.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveLanguageCard.kt)）：提示服务器按系统语言建议的中文包，点「切换」后下载并启用，点「不用了」后不再出现。
- 用户在设置里选择语言之前，优先使用应用自带的中文，缺的才用当前语言。自带的中文只覆盖界面会显示的核心文字，通知栏等其余文字仍是英文。
- 在提示卡或「设置 → 语言」选择「简体中文」后，下载完成前仍用自带的中文，完成后全部改用官方语言包。
- 界面文字、核心文字和日期共用 `LocaleController.usesBundledChinese()` 这一个判断。`LocaleController.java` 是上游文件，合并上游时保留这个方法、`getBundledChinese()`，以及 `getStringV2` 和 `createFormatter` 开头的调用。

---

## 十一、2026-12-16 日常使用检查后的第一批修复

对照日常用法逐项检查后，先修阅读、发送、表情回应和媒体显示。设备检查随 `fixes` 套件运行，在 [ReadPositionCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ReadPositionCheck.kt)、[ComposerCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ComposerCheck.kt)、[ReactionCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ReactionCheck.kt) 和 [PictureCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/PictureCheck.kt)。

| 现象 | 原因 | 现在的做法 | 主要文件 |
| --- | --- | --- | --- |
| 打开有新消息的会话，停在上次离开的位置；新消息还没看到就标为已读 | 打开时总是恢复旧位置；离底部不到一行就算看过 | 从第一条新消息开始显示，上方有分隔线；只有在屏幕上停留过的消息才标为已读，话题也一样 | [ChatReadPosition.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatReadPosition.kt)、[CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt) |
| 频道历史中间缺几个月，没有任何提示 | 没有加入的频道和评论区不记录本机缺哪一段 | 记录缺口，翻到附近时自动向服务器补齐；前后各提前加载一页 | [CachedHistory.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedHistory.kt)、[ChatCloudHistory.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatCloudHistory.kt) |
| 点发送后输入框失去焦点，键盘收起 | 发送期间停用了输入框 | 输入框一直可用，期间输入的内容成为下一条草稿 | [ChatBusiness.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt)、[ChatComposerParts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatComposerParts.kt) |
| 其他设备上的旧草稿让消息发不出去 | 云端草稿与本机不同时禁止发送 | 本机没有改动时接着用云端草稿，有改动时以本机为准，都不影响发送 | [ChatDraftStore.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatDraftStore.kt) |
| GIF 只有约三分之一速度 | 每帧解码后还要再等一个固定时间 | 按文件里写明的时间播放 | [ChatAnimationClock.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAnimationClock.kt)、[ChatAnimatedMedia.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAnimatedMedia.kt) |
| 别人的回应不更新；菜单列出频道不允许的表情；星星回应不显示；旧系统上部分表情是方块 | 服务器只主动通知自己消息上的回应；没有读取频道的设置；只识别普通和自定义表情；系统字体太旧 | 聊天在前台时每 15 秒查询屏幕上的消息；只提供频道和消息允许的表情；显示星星回应；字体缺少的表情用应用自带的图片 | [ChatReactions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatReactions.kt)、[ChatCustomEmoji.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatCustomEmoji.kt) |
| 查看器里图片最多占半屏；「加载原图」没有反应 | 图片放在固定高度的框里；原图存在照片目录，却只到缓存目录找 | 图片占满整页，单击隐藏工具栏，双击放大；原图下载后立即换上 | [ViewerPicture.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ViewerPicture.kt)、[LocalMediaViewer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/LocalMediaViewer.kt) |
| 链接预览没有图片；资料页的媒体只有灰色图标 | 没有读取网页图片；未下载的媒体没有预览 | 显示网页图片；先显示消息自带的小预览，再下载缩略图 | [ChatLinkPreview.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatLinkPreview.kt)、[ExpressiveProfile.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveProfile.kt) |

聊天页的 `CachedChatBody` 是寄存器用得最多的方法，修改时注意：

- 方法超过 255 个寄存器时，D8 和 R8 会生成系统拒绝加载的类，打开聊天就会崩溃。编译和单元测试都不会报错，Debug 正常也不代表 Release 正常。
- 每次构建正式版后运行 [check-dex-registers.mjs](../check-dex-registers.mjs)，`0b2652b9c` 的结果是 239。
- 新的状态放进 [ChatScreenState.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatScreenState.kt)，新的界面放进 [ChatMessageParts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageParts.kt) 等单独的函数。每个参数约占三个寄存器，最费。

## 十二、2026-12-16 日常使用检查后的第二批修复

这一批修会话列表、通知、发送失败的消息，以及录音和播放。设备检查在 [ListsAndPlaybackCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ListsAndPlaybackCheck.kt)，随 `fixes` 套件运行；不需要设备的部分在 [ExpressiveListsAndPlaybackTest.kt](../../../TMessagesProj_App/src/test/java/org/telegram/ui/expressive/ExpressiveListsAndPlaybackTest.kt)。

| 现象 | 原因 | 现在的做法 | 主要文件 |
| --- | --- | --- | --- |
| 草稿盖住新消息；来电、加群、置顶只显示「系统通知」 | 有草稿就显示草稿，不比较时间；列表没有使用服务消息的完整文字 | 有更新的未读消息时显示消息；列表与聊天共用同一套服务消息文字 | [DialogModels.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/DialogModels.kt)、[CachedMessageContent.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedMessageContent.kt) |
| 找不到提到自己的消息和新回应 | 聊天里没有入口 | 右下角有两个按钮，从最早的一条开始逐条跳转，长按全部标为已读 | [ChatUnreadJumps.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatUnreadJumps.kt) |
| 话题群的未读数不准，读完也不消失 | 每个话题单独计数，读完一个话题不会减少会话的总数 | 列表显示有新内容的话题数；在「全部消息」里看到某个话题的最后一条，就把该话题标为已读 | [ForumTopicCounts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ForumTopicCounts.kt)、[ChatSeenContent.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatSeenContent.kt) |
| 打开聊天再回来，文件夹、搜索和筛选都没了；返回键直接退出应用 | 这些状态随列表一起销毁；返回键不知道列表里有什么 | 状态按账号单独保存；返回键依次取消多选、清空搜索、回到「全部」，最后才退出 | [DialogListView.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/DialogListView.kt)、[ReadOnlyDialogs.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt) |
| 断网时看不出来 | 界面没有显示连接状态 | 断开超过 0.8 秒，标题下显示「等待网络…」「连接中…」等 | [ChatHeaderState.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatHeaderState.kt) |
| 应用锁定后，在通知里回复的文字丢失 | 锁定时不发送，也没有提示 | 仍然不发送；文字放进该聊天的输入框，并发一条通知说明 | [WearReplyReceiver.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/WearReplyReceiver.java)、[NotificationsController.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/NotificationsController.java) |
| 「应用内横幅」和「联系人加入」两个开关不起作用 | 一个写入了没有代码读取的设置，另一个没有告诉服务器 | 改用正确的设置；服务器拒绝时开关退回并提示 | [ExpressiveSettingsAccountPrivacy.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettingsAccountPrivacy.kt) |
| 失败的消息不能删除；贴纸、GIF 和转发失败后不能重试 | 只认输入框发出的消息 | 所有没有发出的消息都能删除和重试，删除时取消上传；相册逐条重试 | [ChatMessageActions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageActions.kt)、[ChatBusiness.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt) |
| 转发到多个会话时离开应用会中断，再试一次又重复发送；对方不允许的类型被直接略过 | 转发随对话框一起取消；没有记录哪些会话已经成功 | 转发在后台做完；成功的会话从选择中移除；发送前先检查权限 | [ChatAdvancedActions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAdvancedActions.kt) |
| 旋转屏幕会关闭图片、停止视频、删除录音 | 窗口宽度变化时，列表和聊天全部重建 | 两个面板带着状态移动到新位置 | [ExpressiveWindowLayout.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveWindowLayout.kt) |
| 录音时离开聊天或应用，录音被删除；提示音会录进语音 | 录音属于界面，界面关闭就清理；播放提示音的代码不知道正在录音 | 停下并保存，回到聊天时再次显示「语音试听」；不会顶掉草稿里的其他附件；录音时不播放提示音 | [ChatVoiceRecorder.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatVoiceRecorder.kt)、[MediaController.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/MediaController.java) |
| 语音和音乐播完就停 | 每次只交给播放器一条消息 | 语音接着播下一条，音乐播放聊天里的其他音乐，播放条有「下一首」 | [ExpressiveAudioPlayerBar.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveAudioPlayerBar.kt) |
| 切换应用会关掉查看器 | 离开前台一律关闭 | 只有限时媒体才关闭，其他的暂停后保留 | [LocalMediaViewer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/LocalMediaViewer.kt) |
| 看一眼视频就会下载整个文件 | 关闭播放器时没有取消下载；读取线程被要求停止时又重新请求 | 关闭时取消；读取被打断时立即结束。用户主动下载的不受影响 | [ExpressiveVideoPlayer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveVideoPlayer.kt)、[FileStreamLoadOperation.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/FileStreamLoadOperation.java) |

修改这些地方时注意：

- `ExpressiveAdaptiveShell` 的三种布局都要通过 `list(listPane)` 和 `detail(detailPane)` 显示面板。直接调用 `listPane()`，或者把面板放进 `BoxWithConstraints`，旋转后状态又会丢失。
- 合并上游时保留 `FileStreamLoadOperation.read()` 里的 `InterruptedIOException`。上游在这里返回 0，播放器会当成「读到 0 字节」继续读，并重新发起下载。
- 界面自己的录音器不经过 `MediaController`，开始和结束时要设置 `MediaController.composerRecording`。
- `5f03bbe92` 的正式版里，寄存器最多的方法是 205 个。
- 没有做：播放语音时贴近耳朵切换到听筒。它需要在带距离传感器的真机上验证。

## 十三、2026-12-17 日常使用检查后的第三批修复

这一批修发送图片和动图、分享与转发的会话列表、置顶栏、名字和计数，以及拔掉耳机后的视频。设备检查在 [SendingAndReadingCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/SendingAndReadingCheck.kt)，随 `fixes` 套件运行；不需要设备的部分在 [ExpressiveSendingAndReadingTest.kt](../../../TMessagesProj_App/src/test/java/org/telegram/ui/expressive/ExpressiveSendingAndReadingTest.kt)。

| 现象 | 原因 | 现在的做法 | 主要文件 |
| --- | --- | --- | --- |
| 长截图发出去看不清 | 照片一律缩到长边 1280 像素，长截图只剩窄窄一条 | 缩小后短边不足 540 像素时，改为长边 2560；仍不足 360 像素，或长宽比超过 10，就按原图文件发送。不能发文件的群里用 2560。发送前有一行说明 | [ChatMediaSending.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMediaSending.kt)、[ChatAttachments.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAttachments.kt) |
| 相册里选的 GIF 发出去不会动 | 系统相册把 GIF 当作照片交给应用，发送时又和照片一起压缩 | 按文件类型识别；动图单独成为一条消息，其余的仍是相册，顺序不变 | [ChatMediaSending.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMediaSending.kt)、[ChatBusiness.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt) |
| 分享和转发时找不到较早的会话 | 只列出内存里的会话，也就是会话列表的第一页 | 滚到底继续加载；搜索时查本机数据库，包括还没有聊过的联系人 | [ChatTargets.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatTargets.kt)、[ExpressiveShareSheet.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveShareSheet.kt)、[ChatAdvancedActions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAdvancedActions.kt) |
| 同时分享图片和文件，顺序会乱 | 两者在不同的队列里准备，文件先准备好就先发 | 文件等前面的图片准备好再发；说明跟着第一条 | [ExpressiveShareSheet.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveShareSheet.kt)、[SendMessagesHelper.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java) |
| 置顶栏只有编号，没有内容 | 只在已经加载的消息里找，而置顶消息通常在很上面 | 先查本机数据库，没有就向服务器要一次；话题里只显示本话题的置顶 | [ChatPinned.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatPinned.kt) |
| 点群里的名字、「转发自」没有反应 | 没有接上点击 | 名字打开资料；「转发自」打开来源，并定位到原来那条。隐藏了来源的不能点 | [ChatMessageParts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageParts.kt)、[ExpressiveRoot.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt) |
| 看不到浏览数；投票结果和评论数不更新 | 浏览数没有显示；其余的只在加载时读一次 | 时间旁边显示浏览数；消息出现在屏幕上时计一次浏览，评论数随之更新；屏幕上的投票每 30 秒查询一次 | [ChatLiveMessages.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatLiveMessages.kt)、[CachedHistory.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedHistory.kt) |
| 打开链接、名字或来源再返回，位置会差一段，最多将近一屏 | 最下面那条有一半以上在屏幕外时，保存的是上一条的末尾 | 保存最下面那条，以及它被遮住多少 | [CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt) |
| 拔掉耳机，视频继续外放 | 视频查看器和本机媒体预览没有处理耳机断开。音乐、语音和圆视频本来就会停 | 立即暂停 | [ExpressiveVideoPlayer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveVideoPlayer.kt)、[LocalMediaViewer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/LocalMediaViewer.kt) |

修改这些地方时注意：

- 会话资料大多只在内存里。`loadPermissionMetadata` 用 `putChatFull` 保存，不写数据库，所以 `chat_settings_v2` 里经常没有这个会话。需要资料里的字段时先问 `MessagesController`，数据库只作后备。第一次做置顶栏时只读了数据库，用造好的数据库检查全部通过，在正式版里却完全不显示；`checkNamedPin` 现在覆盖「只有内存里有编号」的情况。
- 置顶消息不要改用 `MediaDataController.loadPinnedMessages`：请求失败时，它会清掉本机已有的置顶记录。
- `LONGEST_PHOTO` 必须与 `ImageLoader.shouldSendImageAsDocument` 的长宽比上限（10）一致，否则发送前的说明与实际结果不符。
- 合并上游时保留 `SendMessagesHelper.afterPreparedMedia`。
- GIF 要以 `groupMedia = false` 交给 `prepareSendingMedia`，路径以小写 `.gif` 结尾。带说明又放进相册的 GIF 会变成静态图。
- `24f921c9b` 的正式版里，寄存器最多的方法是 `CachedChatBody`，234 个，上限是 255。它每多一个参数，大约多占 3 个。不改它也可能变化：`996abb64c` 是 224 个，差别是 R8 有没有删掉一个 Compose 自动生成的参数。再加参数之前，先把 `onOpen…` 这类回调合成一个 data class。
- 发送部分只用替身发送器检查过，没有用真实账号发送。

## 十四、2026-12-22 视频和图片页，以及两处上游修复

打开视频就播放，视频和图片页只留必要的内容；另外从上游 13.4.6 挑了两处小修复。设备检查在 [ViewerCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ViewerCheck.kt)、[PictureCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/PictureCheck.kt) 和 [SendingAndReadingCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/SendingAndReadingCheck.kt)，随 `fixes` 套件运行。

| 现象 | 原因 | 现在的做法 | 主要文件 |
| --- | --- | --- | --- |
| 点开视频不播放，还要再点「播放视频」 | 播放器只准备，不开始 | 点开或滑到一个视频就播放；离开应用时停下，回来后不自动继续；播完可以重播。选好还没发送的视频也用同一个播放器 | [ExpressiveVideoPlayer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveVideoPlayer.kt) |
| 视频和图片页上的文字和按钮太多 | 标题、类型、大小、翻页和播放按钮都排在画面周围，画面只占一部分 | 画面占满屏幕，上面只有关闭、保存、「更多」、说明、进度和相册里的序号。视频播放 3 秒后这些自动消失，点一下再出现；图片点一下只剩画面。倍速、静音、横屏、加载原图、用其他应用打开和文件信息在「更多」里 | [LocalMediaViewer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/LocalMediaViewer.kt)、[ViewerStage.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ViewerStage.kt)、[ViewerPicture.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ViewerPicture.kt) |
| 账号需要验证 SIM 卡时，应用会退出登录并清掉本机数据 | 服务器返回 401 `SIM_BIND_REQUIRED`，被当成登录已经失效 | 忽略这个错误，保持登录。应用里没有验证 SIM 卡的页面，要在官方应用里完成 | [ConnectionsManager.cpp](../../../TMessagesProj/jni/tgnet/ConnectionsManager.cpp) |
| 在机器人的话题里直接发消息，消息会落到「全部」 | 直接发进话题的消息只带回复编号，没有带话题编号 | 机器人的话题带上编号，普通群的话题不变 | [SendMessagesHelper.java](../../../TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java) |

修改这些地方时注意：

- 用手势导航时，控件隐藏后仍留着底部的小横条。全部隐藏的话，第一次侧滑只会唤出系统栏，要滑两次才能返回。手机横屏时三键导航栏和刘海也在侧边，判断是不是手势导航要先减去它们。
- 视频的 `TextureView` 要保持 `isOpaque = false`。画面来不及更新时，不透明的视图会露出后面的聊天。
- 限时视频不边下边播，下载完才播放。
- 合并上游 13.4.6 或更新的版本时，后两处以上游的代码为准。
- 两处上游修复都没有用真实账号验证：SIM 卡那处只检查了编译结果，机器人话题那处检查的是发送前组装好的请求。

## 十五、2026-12-22 聊天页和其他页面：去掉多余的文字和空白

聊天页只留消息本身，其他页面去掉说明、计数、内部编号和空卡片。设备检查在 [ChatPagesCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ChatPagesCheck.kt)，随 `fixes` 套件运行。它会把看过的页面存成 `files/viewer-*.png`，改动前后各取一份就能对比。

| 现象 | 原因 | 现在的做法 | 主要文件 |
| --- | --- | --- | --- |
| 引用别人的消息时空出一大块 | 引用条单独占满一行，四周还有边距；气泡不管内容多少，都占满可用宽度 | 引用条只有一行，写明是谁、说了什么；引用的是选中的一段文字时最多三行。气泡的宽度由内容决定 | [ChatBubble.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBubble.kt) |
| 每条消息下面都多出一两行 | 时间、「回复」「操作」和评论按钮各占位置 | 时间接在最后一行文字后面，放不下才另起一行；图片的时间在图片上。左滑回复，点一下打开操作，长按多选。回应和评论在同一行 | [ChatBubble.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBubble.kt)、[CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt) |
| 标题栏下面还有一条工具条 | 搜索、标为已读、刷新等一直显示 | 搜索放进标题栏，其余在「更多会话操作」里 | [ChatTopBar.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatTopBar.kt) |
| 有人入群、退群时，提示占掉一屏 | 每条提示单独一行 | 同一天里连续的合成一条，点一下全部显示。只剩编号的空消息不显示 | [ExpressiveChatPresentation.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveChatPresentation.kt) |
| 文件、语音和音乐各占好几行 | 名称、大小、下载按钮和进度分开放 | 放在一行里。没下载的点一下就下载，进度在图标上 | [ChatMessageMedia.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageMedia.kt)、[ChatTransfers.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatTransfers.kt) |
| 只读频道底部和历史消息的顶端各有一条说明 | 一直写着「只读频道」「已到本机缓存起点」 | 去掉。更早的消息自动加载，中间缺消息时才显示提示 | [CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt) |
| 会话列表、联系人、资料、群管理、设置和分享页的内容要往下滑才看得到 | 每一块都有标题和说明，没有内容也留着卡片 | 没有内容就不显示那一块；标题和选项放在同一行；不常用的操作收进菜单。错误、确认和安全提示保留 | [ReadOnlyDialogs.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt)、[ExpressiveProfile.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveProfile.kt)、[GroupManagement.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/GroupManagement.kt)、[GroupAdminTools.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/GroupAdminTools.kt)、[ExpressiveSettings.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettings.kt) |
| 点在消息的文字上，却打开了旁边的链接、资料或评论，甚至发出回应、撤回投票 | 系统给手指的可点范围最少是 48 dp。名字、引用条、链接和回应按钮只有 20 dp 左右高，多出来的部分压在上下的文字上 | 这些控件放在 `TouchBesideWords` 里，可点范围只到周围的空隙 | [ChatMessageSwipe.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageSwipe.kt)、[ChatBubble.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBubble.kt) |
| 按住链接、回应、评论按钮或投票选项，松手就触发了它 | 它们只认识点击，不认识长按 | `heldAsMessage`：按住它们和按住消息一样，进入多选。多选时点它们只是勾选这条消息 | [ChatMessageSwipe.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageSwipe.kt)、[CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt) |
| 不能发言的频道里，菜单仍有「回复此消息」「引用部分文字回复」 | 菜单只看有没有正在发送的内容 | 菜单、多选栏和左滑用同一个判断：能发言才能回复 | [CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt) |

修改这些地方时注意：

- 消息里新增能点的小控件时，也放进 `TouchBesideWords`。检查误触要用标明是手指的触点（`TOOL_TYPE_FINGER`）：别的触点系统不会扩大范围，检查会一直通过。
- `BubbleLayout` 会先问引用条、链接卡片、投票和回应那一行需要多宽。这几处里面不能放 `BoxWithConstraints`、`LazyRow` 之类的 `SubcomposeLayout`，否则一显示就崩溃。
- 气泡里的新内容写成单独的 composable，不要加进 `CachedChatBody`。这次把气泡拆出去以后，正式版里寄存器最多的方法是 198 个，不再是它（改动前它是 234 个），上限是 255。
- 标题栏里的按钮由聊天页通过 `ChatBarTools` 放进去。没有标题栏的地方，例如测试页，它们显示在消息上方。
- 一屏能放的消息比以前多。检查里要用到「在屏幕外的消息」时，样本要留够：`checkSeenContent` 和 `checkLiveMessages` 现在各用 160 条。
- 输入区的引用条消失以后，消息在无障碍服务里的坐标不会更新，像是 Compose 的问题。检查左滑要一打开页面就做。

## 十六、2026-12-23 会话列表：一条标题栏，下面全是会话

原来第一个会话上面有标题、搜索框和筛选三行。现在只有标题栏，其余的用到时才出来。设备检查在 [ChatListCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ChatListCheck.kt)，随 `fixes` 套件运行，截图和第十五节一样存成 `files/viewer-list-*.png`。

| 现象 | 原因 | 现在的做法 | 主要文件 |
| --- | --- | --- | --- |
| 搜索框和「仅未读」「归档」一直占着两行 | 它们排在列表上方，不用时也显示 | 搜索是标题栏里的按钮，点开后标题栏变成输入框。两个筛选在列表顶部连续下拉三次才出来，往上滑就收起（2026-12-27 起，原来是一次）。打开的筛选一直看得到，返回键关掉它 | [DialogListBar.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/DialogListBar.kt)、[PulledRow.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/PulledRow.kt) |
| 有自定义文件夹时，文件夹、「归档」和「仅未读」挤在一行 | 都当成筛选 | 文件夹放在页面标题的位置，后面是有未读的会话数。「归档」和「仅未读」在一起，下拉才有 | [DialogListBar.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/DialogListBar.kt)、[ReadOnlyDialogs.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt) |
| 各行的时间不在一条线上，卡片之间有空隙 | 时间后面跟着图标和数字，位置随它们变 | 时间都靠右。未读数、@ 和 ❤ 在第二行末尾，图钉只在没有未读时显示。行与行相连，平板竖屏一屏从 10 个会话变成 13 个 | [DialogListRow.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/DialogListRow.kt) |
| 长按选会话时列表往下跳，手机横屏时列表被挤出屏幕 | 多选的按钮是列表上方的一张卡片 | 按钮放进标题栏，列表不动。归档、清空和删除在「更多操作」里 | [ReadOnlyDialogs.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt) |
| 平板横屏时，「新建聊天」悬在右边的空白上 | 按钮属于整个窗口 | 放在会话列表的右下角，搜索和多选时不显示 | [ExpressiveRoot.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt) |
| 搜索找不到已归档或其他文件夹里的会话 | 搜索沿用当前的文件夹 | 总是找全部会话。服务器找到的会话如果列表里已经有，就不再列一次 | [ReadOnlyDialogs.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt)、[OfflineDialogResults.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/OfflineDialogResults.kt) |
| 离开聊天页的按钮是「返回」「关闭」两个字 | — | 换成箭头和叉 | [ExpressiveRoot.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt) |

修改这些地方时注意：

- 标题栏里的内容由列表通过 `ListBar` 放进 `ListBarSlot`。`taken` 不为空，也就是正在搜索或多选时，整条标题栏归列表用。没有标题栏的地方，例如测试页，它们显示在列表上方。平板的做法见第十七节。
- 返回键按 `DialogListView` 里的顺序：先退出多选，再依次关掉搜索、「仅未读」和文件夹。新增筛选时也要加进 `stepBack()`。
- `pullToRefresh` 写在 `nestedScroll(filters)` 前面，这样往下拉先问筛选，剩下的才给刷新。顺序不能换。
- 会话列表的筛选要连续下拉三次（`pulls = 3`）：第一次照常刷新，第二次没有任何反应，第三次露出筛选并轻震一下，不刷新。每次都要从列表顶部开始，间隔不超过 1.5 秒；列表滚动过或打开了会话就重新数。联系人、群成员和回应排行仍是拉一次。
- 键盘弹出时，很矮的窗口里列表的高度会变成 0，筛选那一行仍要能量出来。`checkChatListPage` 有一段专门检查。
- 选中和打开的会话用 `surfaceContainerHighest` 做底色。系统的动态配色里，`primaryContainer` 可能很深，灰色的字在上面看不清。
- 检查里打开筛选用 `pullFilters()`，搜索用 `searchList()`。横屏时键盘弹出后只剩一两行，要先收起键盘再点会话。

## 十七、2026-12-23 平板：去掉首页的标题栏，搜索放进左侧栏

平板上左侧栏已经标出当前是哪一页，「消息」标题栏只剩一个搜索按钮，却占着整整一行。设备检查仍在 [ChatListCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ChatListCheck.kt)。

| 现象 | 原因 | 现在的做法 | 主要文件 |
| --- | --- | --- | --- |
| 平板的会话列表上方有一大块空白 | 标题栏横跨整个窗口，里面只有「消息」两个字和搜索 | 有左侧栏时，消息、联系人、设置三页都没有标题栏，第一个会话紧接状态栏。手机没有左侧栏，保持原样 | [ExpressiveRoot.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt)、[ExpressiveWindowLayout.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveWindowLayout.kt) |
| 搜索只能从会话列表打开 | 按钮在列表的标题栏里 | 放在左侧栏最上面，在哪一页都能点。再点一次可以接着输入，点「消息」回到完整的列表 | [ExpressiveWindowLayout.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveWindowLayout.kt)、[ExpressiveNavigation.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveNavigation.kt) |
| 没有标题栏后，多选的按钮没有位置 | — | 浮在列表底部，列表不动 | [DialogListBar.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/DialogListBar.kt) |
| 打开聊天、资料、设置子页时，标题栏一直伸到左侧栏上面，竖屏和横屏高度也不同 | 标题栏属于整个窗口 | 标题栏只在内容上方，都是 56 dp | [ExpressiveRoot.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt) |
| 搜名字时，只在最后一条消息里提到这个词的会话可能排在前面 | 按列表原来的顺序 | 名字完全相同的最前，其次是名字或用户名里有这个词的，最后是消息里提到的。同一档里仍按列表顺序 | [OfflineDialogResults.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/OfflineDialogResults.kt) |

修改这些地方时注意：

- 左侧栏一直到屏幕顶边，页面已经把状态栏的高度算掉了，所以要由 `top` 传给左侧栏和各个面板。
- 有左侧栏时，列表上方只在搜索中或有自定义文件夹时才有一行，见 `PaneBar`。
- 网络状态写在左侧栏底部，不会推动列表。打开聊天时不写，聊天的标题里已经有。
- 左侧栏的按钮只有文字能被读出来，检查里打开搜索用 `openListSearch()`。
- 检查里找一个节点的上一级要用 `andAround()`。系统给的上一级可能还是前一个画面的，会误报点不到。

## 十八、2026-12-23 全部页面检查：可以改的地方

七个子代理分别检查了聊天阅读、输入与发送、消息操作与查看器、资料与联系人、设置、登录与外框，以及各页是否一致，报告合并去重后逐条对照代码。**这 66 项当天都已改完**，现在的做法、清单以外一起改的和没有做的见第十九节。下面写的是改之前的样子。

- 「核对」一栏：「截图」是在模拟器的平板画面上看到的，「代码」是确认过代码确实如此、没有在设备上重现，「未复核」是只有子代理看过。
- 行号对应提交 `04525bf53`。
- 查看器、通话、录音、转发窗口、定时列表没有截图；没有用真实账号验证。

### 错误：点不到、丢内容、看不清

| 编号 | 页面和现象 | 建议 | 工作量 | 核对 | 位置 |
| --- | --- | --- | --- | --- | --- |
| A1 | 平板横屏点一条消息，操作窗口放不下，最后的「删除消息」看不到，也滚不过去 | 按 C3 缩短，并让内容可以滚动 | 小 | 截图 | `ChatMessageActions.kt:792-931` |
| A2 | 保存图片：文件名都是「图片.jpg」，存满 32 张后再存就失败，并显示英文错误；对相册点保存，只存其中一张 | 文件名用日期时间，相册整组保存 | 小 | 模拟器重现，相册看代码 | `CachedMessageContent.kt:653-658`、`ExpressiveFileExport.kt:186-209` |
| A3 | 长按相册里的图片不会选中，松手反而打开查看器 | 加上和单张图片一样的长按 | 小 | 代码 | `ExpressiveChatPresentation.kt:305-309` |
| A4 | 自己发的消息里，引用的人名和链接几乎看不清。「我的气泡颜色」选蓝、绿、粉等浅色后，正文也是白字 | 气泡里的强调色和底色配对；固定颜色按深浅选黑字或白字 | 小 | 截图、代码 | `ChatBubble.kt:189、205-216`、`CachedChat.kt:1508-1509`、`ExpressiveSettingsExtras.kt:160-225` |
| A5 | 附件面板开着时按返回，直接离开聊天；表情面板打开时键盘不收起 | 返回先关面板；键盘和各个面板同一时间只开一个 | 小 | 代码 | `CachedChat.kt:793-805、1919-1922`、`ChatBusiness.kt:930、998-1000` |
| A6 | 联系人页：点开一个人再返回，列表回到顶部，搜索和排序也没了 | 像会话列表那样按账号保存 | 小 | 代码 | `ExpressiveContacts.kt:231-232、293` |
| A7 | 联系人按「最近上线」排时，没有上线记录的人排在「最近」「一周内」前面；姓名不按拼音排 | 把「最近」「一周内」「一个月内」折算成时间；姓名用中文排序 | 小 | 代码 | `ExpressiveContacts.kt:103、241-244` |
| A8 | 新建群组：写好的简介，选了成员就消失，也不会写进新群 | 一律建超级群组，去掉那个开关 | 小 | 代码 | `ExpressiveCreateFlows.kt:217-233、254-263` |
| A9 | 从群资料点「关联频道」打开的频道，没有评论按钮和回应排行 | 打开前取真正的会话类型 | 小 | 代码 | `ExpressiveRoot.kt:988-990` |
| A10 | 编辑消息、文件夹、代理时，点到窗口外面，改的内容全没了 | 改动过就先问一句 | 小 | 代码 | `ChatMessageActions.kt:944-993`、`ExpressiveFoldersSettings.kt:329-345`、`ExpressiveSettingsNetworkStorage.kt:330-333` |
| A11 | 「吊销」邀请链接、「取消定时」点一下就生效；改媒体保留时间会立刻开始清理 | 先确认一次 | 小 | 代码 | `GroupAdminTools.kt:473-486`、`ChatScheduledQueue.kt:323-345`、`ExpressiveSettingsExtras.kt:39-80` |
| A12 | 有的开关拨了没有用，或互相矛盾：首页关掉自动下载后「数据与存储」仍显示开着；「所有视频都尝试边下边播」播放器不看；「去广告模式」在新界面里只影响搜索 | 自动下载只留按网络分的三个；另外两个去掉 | 小 | 代码 | `ExpressiveSettings.kt:227-249`、`ChatAutoDownload.kt:139-140`、`ExpressiveVideoPlayer.kt:138-140` |
| A13 | 网络不好时点链接没有反应；加入群组、授权登录的窗口在请求结束前关不掉 | 加时限，「取消」一直能点 | 小 | 代码 | `ExpressiveRoot.kt:244-307、399-465`、`ExpressiveLinkActions.kt:113-156` |
| A14 | 收起通话后，小条盖住标题栏，返回、搜索、菜单都点不到 | 放到播放条的位置，把页面往下推 | 小 | 代码 | `ExpressiveCallOverlay.kt:491-540` |
| A15 | 扫码窗口横屏时，画面把「从相册选择」和「取消」挤出屏幕 | 画面改成正方形，按剩余高度缩小 | 小 | 代码 | `ExpressiveQrScanner.kt:233-304` |
| A16 | 退出登录的说明没有写私密聊天会永久丢失 | 写明账号名和会丢的内容 | 小 | 代码、截图 | `ExpressiveSettings.kt:318-333` |
| A17 | 语言页勾着 English，界面却是中文 | 按界面实际显示的语言打勾，常用的三种放最上面 | 小 | 截图 | `ExpressiveSettingsNetworkStorage.kt:873-957` |

### 操作：要多点几下，或结果和预想的不一样

| 编号 | 页面和现象 | 建议 | 工作量 | 核对 | 位置 |
| --- | --- | --- | --- | --- | --- |
| B1 | 平板横屏从左边依次点开几个会话或设置项，返回键要一个一个退 | 从左边打开时替换右边的页面，不叠加 | 小 | 代码 | `ExpressiveNavigation.kt:121-135`、`ExpressiveRoot.kt:698-711、816-825` |
| B2 | 资料页没有「发消息」，群成员点了没反应，想私聊群里的人走不通 | 资料页第一个按钮放「发消息」；点成员打开资料，管理操作放到行尾 | 小 | 截图、代码 | `ExpressiveProfile.kt:602-647`、`GroupManagement.kt:733-742` |
| B3 | 点已下载的文件，先打开一整页「此文件暂不支持内置预览。」 | 直接交给系统打开 | 小 | 代码 | `LocalMediaViewer.kt:422-445`、`CachedChat.kt:1638-1645` |
| B4 | 按住录音，松手后没有发出去，还要再点发送 | 松手就发送；开了「发送前二次确认」时保持现在的做法 | 中 | 代码 | `ChatVoiceRecorder.kt:554-563、669-710` |
| B5 | 选好一张照片或一个文件，会自动弹出全屏预览，里面没有发送键；待发送的附件只有文件名，没有缩略图 | 不自动弹出；换成缩略图，角上小叉移除 | 中 | 代码 | `ChatAttachments.kt:546、649-688` |
| B6 | 选照片打开的是文件浏览器；一次选多于 10 张会整批作废；文件一次只能选一个 | 用系统照片选择器；超出时先收下前 10 张；文件可以多选 | 中 | 代码 | `ChatAttachments.kt:149-159、537` |
| B7 | 点引用、置顶或搜索结果后，那条消息贴在屏幕最底下 | 放到屏幕中间，长消息从开头显示 | 小 | 代码 | `CachedChat.kt:1011-1027、1202` |
| B8 | 看完引用的原消息，回不到刚才读到的地方；要取消息时几秒内没有任何反应 | 第一次点 ↓ 或按返回时回到原处；取消息时显示进度 | 中 | 代码 | `CachedChat.kt:1029-1061、1172-1180、1794-1807` |
| B9 | 聊天内搜索先写「无匹配消息」，再点「云端搜索」才真的去找，而且有两套按钮 | 停止输入后自动问服务器，结果合成一行「3 / 28 ↑ ↓」 | 中 | 代码 | `ChatSearchBar.kt:125-226` |
| B10 | 资料页的图片一行一张，第一次点只是下载，看的时候也不能左右翻 | 图片和视频改成方格，点一下直接看，可以左右翻 | 中 | 代码 | `ExpressiveProfile.kt:481-492、763-800` |
| B11 | 从回应排行或资料页跳到一条消息，返回时回不到原来的列表 | 聊天打开在它们上面，不删掉下面的页面 | 中 | 代码 | `ExpressiveNavigation.kt:163-177`、`ExpressiveRoot.kt:991-993、1100-1102` |
| B12 | 搜索结果里，消息排在全部会话和最多 20 个公开频道后面，也看不到搜的词；切到「媒体」时公开频道整段消失再出现 | 会话和频道先各显示几个；摘要从搜的词附近开始，并加亮；切换时保留已找到的 | 中 | 代码 | `ReadOnlyDialogs.kt:545-611、885-1028`、`GlobalSearch.kt:103-106` |
| B13 | 在聊天里点代理链接，还没确认就离开聊天，跳到设置 | 只弹窗，不换页面 | 小 | 代码 | `ExpressiveRoot.kt:149-160` |
| B14 | 看图片和视频时，不能转发，也不能分享到别的应用 | 「更多」里加「转发」「分享到其他应用」「在聊天中查看」 | 中 | 代码 | `LocalMediaViewer.kt:297-328` |
| B15 | 只想复制一段话时，只能整条复制 | 「引用部分文字回复」改成「选择文字」，里面可以复制，也可以引用 | 小 | 代码 | `ChatMessageActions.kt:877-882`、`ChatAdvancedActions.kt:310-343` |
| B16 | 密码锁、验证码、两步验证：不自动弹键盘，输满了也要再点按钮 | 进入就弹键盘，输满自动提交 | 小 | 代码 | `ExpressivePasscode.kt:141-184`、`ExpressiveAuth.kt:492-539` |
| B17 | 定时发送选好时间点「确定」后，还要再点一次发送；左边的「重置」在平时「取消」的位置 | 按钮写「定时发送」，点了就提交；左边改成「取消」 | 中 | 代码 | `ChatBusiness.kt:1555-1564` |
| B18 | 应用在后台被系统清掉后再打开，回到会话列表，不是刚才的会话 | 保存当前会话，重建后打开 | 小 | 代码 | `ExpressiveActivity.kt:186-201、241-245` |

### 多余和空白

| 编号 | 页面和现象 | 建议 | 工作量 | 核对 | 位置 |
| --- | --- | --- | --- | --- | --- |
| C1 | 平板横屏时右边六成是空白，只写「选择一个会话」，在联系人和设置页也这样写 | 没有打开内容时列表占满宽度，或设置页直接显示第一项 | 小 | 截图 | `ExpressiveWindowLayout.kt:87-106` |
| C2 | 附件面板有 10 个按钮，其中「原生草稿」「提交副本」看不懂，「选择视频」「录制语音」和别处重复 | 只留照片/视频、文件、拍照、录像、投票；草稿和副本移到右上角菜单，有内容时才出现 | 小 | 截图 | `ChatBusiness.kt:1366-1418` |
| C3 | 「消息操作」窗口的标题、摘要、「取消」「多选消息」都多余，「转发」排在倒数第二 | 去掉它们，顺序改为回复、复制、转发、编辑、保存、选择文字、置顶、删除 | 小 | 截图 | `ChatMessageActions.kt:795-931` |
| C4 | 联系人页还是搜索框、一排按钮加卡片，「按姓名首字母」在屏幕外 | 和会话列表一样平铺，搜索用左侧栏的按钮，新建放进「+」，排序下拉才出现 | 中 | 截图 | `ExpressiveContacts.kt:248-347` |
| C5 | 设置首页第一屏是「添加账号」「退出当前账号」和外观，通知、隐私、代理等入口在最底部 | 首页只留账号一行和入口列表；外观、聊天各成一页；退出放进菜单 | 中 | 截图 | `ExpressiveSettings.kt:139-315` |
| C6 | 断线时标题下写「等待网络…」，下面又多一行「等待连接，可继续输入。恢复后请手动发送。」 | 去掉下面那行，点发送时再说明 | 小 | 截图 | `ChatPermissions.kt:598-613` |
| C7 | 通知页第一张卡全是技术状态，却没说可能收不到消息 | 「消息通知」放最前；没有推送时只写一句「离开应用后可能收不到新消息」和「打开」 | 中 | 截图 | `ExpressiveSettingsAccountPrivacy.kt:165-243` |
| C8 | 数据与存储：缓存清单占掉半屏，0 KB 的类别也各占一行 | 只留大小和「清理」，类别放进确认窗口 | 中 | 截图 | `ExpressiveSettingsNetworkStorage.kt:656-727` |
| C9 | 普通成员也看到「群管理」，里面的加入申请、邀请链接、受限、封禁都用不了 | 普通成员只看成员名单 | 中 | 代码 | `ExpressiveProfile.kt:235-241`、`GroupManagement.kt:418-425` |
| C10 | 转发窗口的会话列表最高 240 dp，下面固定摆着三个勾选和留言框 | 列表用满剩余高度，三个勾选收进「选项」 | 小 | 代码 | `ChatAdvancedActions.kt:503-580` |
| C11 | 表情面板有两行分类，只有 68 个固定表情，没有删除键；横屏时消息只剩一行 | 合成一行，加删除键，补全表情 | 中 | 截图、代码 | `ChatEmojiPanel.kt:175-179、692-745` |
| C12 | 竖图配长文字时，文字被挤成窄窄一列 | 有文字的图片在平板上至少 360 dp 宽 | 小 | 代码 | `ChatBubble.kt:72-75`、`ChatPictures.kt:122` |
| C13 | 没确认发出的消息、录音时的卡片文字难懂：「保留提交副本，写新草稿」「正在封装语音…」「加入语音草稿」 | 写成「这条可能没发出」「已经发出」「放回输入框」等；可靠性的做法不变 | 小 | 代码 | `ChatComposerParts.kt:133-183`、`ChatVoiceRecorder.kt:650-710` |
| C14 | 聊天内搜索有两个叉，搜索框多占一行，消息输入框也没有收起 | 标题栏直接变成输入框，和会话列表一样 | 中 | 截图 | `ChatTopBar.kt:52-54`、`ChatSearchBar.kt:131-141` |
| C15 | 编辑个人资料有三个大按钮，没改也能点，失败时显示服务器代码 | 照群管理的做法：改过后右端才出现 ✓，用户名自动检查 | 小 | 代码、截图 | `ExpressiveAccountProfileEdit.kt:239-362` |
| C16 | 新建群组：「已选 0 人」写了两次，选完人要滑回顶部才能创建 | 「创建」放到标题栏右端 | 小 | 截图 | `ExpressiveCreateFlows.kt:334-340` |
| C17 | 机器人键盘上方有一行标题；按发送人筛选时，名字后面带一串编号；多选消息时空圆圈看不清 | 去掉标题行和编号；空圆圈加描边 | 小 | 代码 | `ChatBotKeyboards.kt:426-439`、`ChatSearchBar.kt:287`、`CachedChat.kt:1494-1499` |
| C18 | 从别的应用分享进来时，每勾选一个会话，列表就往下跳一行 | 已选的名字放到发送按钮上方 | 小 | 代码 | `ExpressiveShareSheet.kt:467-481` |
| C19 | 没有置顶消息的会话，菜单里也有「全部置顶消息」；置顶条一行字约 62 dp 高 | 有置顶时才出现，置顶条缩到约 40 dp | 小 | 代码、截图 | `ChatTopBar.kt:58`、`ChatPinned.kt:157-170` |
| C20 | 回应排行的第一条结果上面有四行控件，从聊天进去默认是看不懂的「已加载」 | 默认「近 7 天」，搜索改成按钮 | 小 | 代码 | `ExpressiveReactionRank.kt:23-52、168-250` |
| C21 | 资料页名字旁的「群组」和下面的「128 位成员」重复，空的分类也照样显示 | 去掉重复的标签，没有内容的分类不显示 | 小 | 截图 | `ExpressiveProfile.kt:223-234、718-727` |
| C22 | 登录页有 6 个国家按钮，外加区号框和重复的标题；多账号时列表上方多一行「账号 1」「账号 2」 | 去掉国家按钮和重复标题；当前账号的头像放进左侧栏 | 中 | 代码，登录页有截图 | `ExpressiveAuth.kt:288-363`、`ReadOnlyDialogs.kt:459-479` |

### 各页不一致：先定规则，改到哪一页就顺手统一

| 编号 | 页面和现象 | 建议 | 工作量 | 核对 | 位置 |
| --- | --- | --- | --- | --- | --- |
| D1 | 同一个人在会话列表、联系人、转发、分享、群成员里长得都不一样 | 人和会话的列表都用 `ChatRow` | 中 | 截图、代码 | `DialogListRow.kt:32-60` |
| D2 | 挑会话、挑人有的是整页，有的是小窗口 | 都用整页，确定按钮固定在底部 | 大 | 代码 | `ChatAdvancedActions.kt:503-549`、`GroupAdminTools.kt:792-857`、`ExpressiveFoldersSettings.kt:329-433` |
| D3 | 搜索框有七八种样子，有的叉是清空，有的是关闭 | 用同一种，叉只清空 | 中 | 截图，其余未复核 | `ChatSearchBar.kt:125-142`、`GroupManagement.kt:696-707` |
| D4 | 窗口按钮各写各的：「确认保存编辑」「确认批量删除」「确认执行」；危险的有的不红 | 右边直接写要做的事，危险的用红色，左边都是「取消」 | 小 | 未逐条复核 | `ChatMessageActions.kt:990、1223`、`GroupManagement.kt:590` |
| D5 | 失败和成功的提示颜色相同，有的一直不消失，有的看得出结果也提示 | 看得出结果的不提示，其余用 `ChatNote`，失败用红色 | 中 | 未逐条复核 | `ChatMessageParts.kt:38-53`、`GroupAdminTools.kt:244-257` |
| D6 | 加载中、失败、没有内容各有几种样子；邀请链接和「消息自毁与陌生人」读取失败后不能重试 | 做成三个公用的，先补这两处重试 | 中 | 未逐条复核 | `GroupAdminTools.kt:442-448`、`ExpressiveSettingsExtras.kt:96-130` |
| D7 | 页边距、圆角、单选的勾各页差一点 | 页边距 14 dp，输入框和按钮圆角 16 dp，单选不带勾 | 中 | 未逐条复核 | `ExpressiveDesign.kt:117` |
| D8 | 语音播放条的「播放」「暂停」「关闭」是文字，通话里的按钮也是文字 | 换成图标 | 小 | 代码 | `ExpressiveAudioPlayerBar.kt:225-236`、`ExpressiveCallOverlay.kt:755-869` |
| D9 | 错误里有服务器代码、几万秒和内部说法 | 等待时间写成小时或分钟，其余写「没有成功，请稍后重试」，代码放在括号里 | 小 | 未逐条复核 | `ExpressiveAuth.kt:94-109`、`ExpressiveCreateFlows.kt:103-119` |

## 十九、2026-12-23 第十八节的 66 项：现在的做法和没有做的

第十八节的 A1–D9 都已改完。下面按编号写现在的做法，文字和位置以代码为准。设备检查随 `fixes` 套件运行：聊天 [ChatMenusCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ChatMenusCheck.kt)，外框和搜索 [HomeFrameCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/HomeFrameCheck.kt)、[ChatListCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ChatListCheck.kt)，联系人 [ContactPagesCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ContactPagesCheck.kt)，资料和群 [ProfileAndGroupCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ProfileAndGroupCheck.kt)，设置和登录 [SettingsPagesCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/SettingsPagesCheck.kt)，输入框 [ComposerPanelsCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ComposerPanelsCheck.kt)。

### 聊天

| 编号 | 现在的做法 | 主要文件 |
| --- | --- | --- |
| A1、C3 | 点一条消息只列动作，没有标题、摘要和「取消」，放不下时可以滚动。顺序是回复、复制、转发、编辑、保存、选择文字、置顶、删除；有人回应过时，最上面是「查看回应的人」。多选用长按 | [MessageMenu.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/MessageMenu.kt)、[ChatMessageActions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageActions.kt) |
| B15 | 「选择文字」里可以复制，也可以引用选中的部分 | [MessageMenu.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/MessageMenu.kt) |
| A2 | 有名字的文件保留原名，图片用「Telegram_日期_时间_消息编号」。系统不再接受同名时换一个名字再存。相册整组保存 | [ExpressiveFileExport.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveFileExport.kt)、[ChatMessageActions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageActions.kt) |
| A3 | 相册里的每张图都能长按选中 | [ExpressiveChatPresentation.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveChatPresentation.kt) |
| A4 | 气泡里的字、链接和按钮按底色取色，对比度不低于 4.5 | [ChatBubble.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBubble.kt) |
| C12 | 说明超过 60 个字的图片至少 360 dp 宽 | [ChatPictures.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatPictures.kt) |
| B3 | 点已下载、这里又不能看的文件，直接用系统里的应用打开 | [CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt)、[LocalMediaViewer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/LocalMediaViewer.kt) |
| B14 | 查看器的「更多」里有「转发」「在聊天中查看」「分享到其他应用」「用其他应用打开」 | [LocalMediaViewer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/LocalMediaViewer.kt) |
| B7、B8 | 跳到的消息放在屏幕中间，长消息从开头显示。↓ 第一次回到刚才读到的地方，还停在那条消息上时返回键也一样。取消息超过 0.3 秒才显示一条进度线 | [ChatReadPosition.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatReadPosition.kt)、[ChatScreenState.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatScreenState.kt) |
| B9、C14 | 标题栏直接变成输入框，停下 0.35 秒后自动问服务器，本机和服务器的结果合在一起，写成「3 / 28」。搜索时收起消息输入框和置顶条 | [ChatSearchBar.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatSearchBar.kt)、[ChatSearchPaging.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatSearchPaging.kt) |
| C10 | 转发窗口的列表用满高度，三个选项收进「转发选项」 | [ChatAdvancedActions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAdvancedActions.kt)、[PickWindow.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/PickWindow.kt) |
| C19 | 有置顶消息时菜单里才有「全部置顶消息」，置顶条约 40 dp | [ChatPinned.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatPinned.kt)、[ChatTopBar.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatTopBar.kt) |
| C17 | 机器人键盘没有标题行，按发送人筛选时不带编号，多选的空圆圈有描边 | [ChatBotKeyboards.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBotKeyboards.kt)、[ChatSearchBar.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatSearchBar.kt)、[CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt) |

### 输入和发送

| 编号 | 现在的做法 | 主要文件 |
| --- | --- | --- |
| A5 | 附件、表情和机器人键盘共用 `screen.panel`，和键盘一起只开一个。返回键先关面板 | [ChatScreenState.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatScreenState.kt)、[ChatComposerPanels.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatComposerPanels.kt) |
| C2 | 附件面板只有照片和视频、文件、拍照、录像、投票。「没有发出的内容」在右上角菜单，有内容时才出现 | [ChatComposerPanels.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatComposerPanels.kt)、[ChatTopBar.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatTopBar.kt) |
| B5、B6 | 用系统的照片选择器，一次最多 10 个，再多就先收下前面的，并说明。文件可以多选，逐条发出，文字跟着第一条。选好后在输入框上方排成一排，点开看，小叉移除 | [ChatAttachmentStrip.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAttachmentStrip.kt)、[ChatAttachments.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAttachments.kt) |
| B4、C13 | 松手就发，不到 1 秒不发。开了「发送前二次确认」时先留在输入框上方。没确认发出的消息写成「这条可能没发出」「已经发出」「放回输入框」 | [ChatVoiceRecorder.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatVoiceRecorder.kt)、[ChatComposerParts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatComposerParts.kt) |
| B17、A11 | 选好时间后按钮就是「定时发送」，点一下就提交。已经排好的可以「改时间」，「取消定时」先问一次 | [ChatScheduledQueue.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatScheduledQueue.kt)、[ChatBusiness.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt) |
| C6 | 断线只写在标题下。点发送时再说明没有发出，文字还在 | [ChatPermissions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatPermissions.kt) |
| C11 | 表情只有一行分类，右端是删除键，按住连续删。表情用完整的列表，系统画不出的不显示。面板不高于窗口的 45% | [ChatEmojiPanel.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatEmojiPanel.kt)、[ChatEmojiCatalog.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatEmojiCatalog.kt) |

### 外框、搜索和通话

| 编号 | 现在的做法 | 主要文件 |
| --- | --- | --- |
| B1、C1 | 平板横屏从左边打开的内容替换右边的整叠页面，返回一次就关掉。右边没有内容时，列表占满窗口 | [ExpressiveNavigation.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveNavigation.kt)、[ExpressiveWindowLayout.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveWindowLayout.kt) |
| B11 | 从资料页、排行打开的消息叠在它们上面，返回时原来的列表还在原处 | [ExpressiveNavigation.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveNavigation.kt) |
| B12 | 会话、联系人和公开频道先各显示几个，矮的屏幕更少，其余点「全部 N 个」。摘要从搜的词附近开始，词用强调色。切换分类时留着已找到的 | [DialogSearch.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/DialogSearch.kt)、[ReadOnlyDialogs.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt) |
| A13、B13 | 链接最多等 12 秒，不成功会说明，窗口随时能关。代理链接只弹窗，不离开聊天 | [ExpressiveLinkActions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveLinkActions.kt) |
| A9 | 资料页里的关联频道按真正的类型打开 | [ExpressiveRoot.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt) |
| A14、D8 | 收起的通话和语音播放是同一种条，把页面往下推，不再盖住标题栏。通话和播放的按钮都是图标 | [ExpressiveCallOverlay.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveCallOverlay.kt)、[ExpressiveAudioPlayerBar.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveAudioPlayerBar.kt) |
| B18 | 应用被系统清掉后再打开，回到最后看的会话 | [ExpressiveActivity.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt)、[ExpressiveNavigation.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveNavigation.kt) |
| C18 | 分享进来时，已选的名字在发送按钮上方，列表不动 | [ExpressiveShareSheet.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveShareSheet.kt) |
| C22 | 有两个以上账号时，当前账号的头像在左侧栏，手机在标题栏 | [AccountButton.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/AccountButton.kt) |

### 联系人、资料和群

| 编号 | 现在的做法 | 主要文件 |
| --- | --- | --- |
| A6、A7、C4 | 联系人和会话列表一样平铺，两种排序下拉才出现。「最近」「一周内」「一个月内」按先后排，姓名按拼音排。排序和位置按账号保存 | [ExpressiveContacts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveContacts.kt) |
| A8、C16 | 建的都是超级群组，简介会写进去。「创建」「添加」在标题栏右端 | [ExpressiveCreateFlows.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveCreateFlows.kt) |
| C15 | 改过以后右端才出现 ✓，用户名边输入边检查，失败时写中文 | [ExpressiveAccountProfileEdit.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveAccountProfileEdit.kt) |
| B2、C21 | 资料页第一个按钮是「发消息」，群和频道是「打开」。点成员打开他的资料，点自己打开「编辑个人资料」。没有内容的分类不显示 | [ExpressiveProfile.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveProfile.kt)、[GroupMembers.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/GroupMembers.kt) |
| B10 | 图片和视频排成方格，点一下就看，左右可以翻，翻到头会接着加载 | [ProfileMedia.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ProfileMedia.kt)、[SharedMediaRepository.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/SharedMediaRepository.kt) |
| C9 | 普通成员只看到成员名单 | [GroupManagement.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/GroupManagement.kt) |
| A11 | 吊销邀请链接先问一次，读取失败可以重试 | [GroupInvites.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/GroupInvites.kt) |
| C20 | 默认「近 7 天」，搜索在标题栏，按回应筛选下拉才出现 | [ExpressiveReactionRank.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveReactionRank.kt) |

### 设置和登录

| 编号 | 现在的做法 | 主要文件 |
| --- | --- | --- |
| C5、A16 | 首页只有账号一行和入口。外观和聊天合成一页。退出登录会写明账号，以及私密聊天会丢失 | [ExpressiveSettingsHome.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettingsHome.kt)、[ExpressiveSettingsChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettingsChat.kt) |
| A12 | 自动下载只有移动网络、Wi-Fi、漫游三个开关。去掉了两个没有作用的开关 | [ExpressiveDataStorage.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveDataStorage.kt)、[ChatAutoDownload.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAutoDownload.kt) |
| C7 | 「消息通知」在最前。可能收不到消息时才有一行提示和「打开」，技术状态收在「诊断」里 | [ExpressiveNotificationSettings.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveNotificationSettings.kt) |
| C8、A11 | 缓存只写大小和「清理」，类别在确认窗口里，没有内容的不列。缩短保留时间、降低上限前先问 | [ExpressiveDataStorage.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveDataStorage.kt) |
| A17 | 勾在界面实际显示的语言上，简体、繁体、英文排在最前 | [ExpressiveLanguageSettings.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveLanguageSettings.kt) |
| A10 | 编辑消息、文件夹和代理时，改过内容要离开会先问 | [ExpressiveParts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveParts.kt)、[ExpressiveFoldersSettings.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveFoldersSettings.kt)、[ExpressiveSettingsNetworkStorage.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettingsNetworkStorage.kt) |
| B16 | 进入就弹键盘。密码满 4 位自动提交；验证码只在服务器给出位数时自动提交 | [ExpressivePasscode.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressivePasscode.kt)、[ExpressiveAuth.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveAuth.kt)、[ExpressiveTyping.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveTyping.kt) |
| C22 | 登录页只有一个手机号输入框，区号按 SIM 卡或系统地区填好 | [ExpressiveAuth.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveAuth.kt) |
| A15 | 横屏时相机画面是正方形，按钮一直看得到。画面跟着屏幕旋转，不拉伸 | [ExpressiveQrScanner.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveQrScanner.kt) |

### 各页统一的做法

以后改页面直接用这些，不要再写新的样子。

| 编号 | 做法 | 主要文件 |
| --- | --- | --- |
| D1 | 会话列表用 `ChatRow`，其他列人和会话的地方用 `PeerRow`，它的底层也是 `ChatRow` | [DialogListRow.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/DialogListRow.kt)、[ExpressiveParts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveParts.kt) |
| D2 | 挑会话、挑人用 `PickWindow`：手机是整页，平板是接近满高的窗口。确定按钮在底部，点窗口外面不会关 | [PickWindow.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/PickWindow.kt) |
| D3 | 搜索框用 `SearchField`，叉只清空。列表的位置用 `rememberFoundPosition(query)`：换了搜索词从头看，拖动时收起键盘 | [ExpressiveParts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveParts.kt) |
| D4 | 询问用 `AskDialog`：右边直接写要做的事，危险的是红色，左边都是「取消」。能输入内容的窗口用 `askingToLeave`，页面用 `AskBeforeLeaving` | [ExpressiveParts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveParts.kt)、[ExpressiveNavigation.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveNavigation.kt) |
| D5 | 看得出结果的不提示。其余用 `ChatNote` 或 `PageTask`，失败是红色 | [ChatMessageParts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageParts.kt)、[PageState.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/PageState.kt) |
| D6 | 加载中用 `PageLoading`，失败和没有内容用 `PageNote`，失败的带「重试」。整页读一次用 `rememberPageData`，分页的列表用 `RowList` | [ExpressiveParts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveParts.kt)、[PageState.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/PageState.kt) |
| D7 | 页边距 `PAGE_EDGE`（14 dp），输入框和按钮圆角 16 dp，单选不带勾 | [ExpressiveParts.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveParts.kt) |
| D9 | 失败的原因一律由 `failureText(error, "没有做成什么")` 写：服务器的代码译成中文，等待时间写成分钟或小时；这个应用自己写的原因原样显示；系统的英文报错不显示，只留类型 | [PageState.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/PageState.kt)、[ExpressiveCreateFlows.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveCreateFlows.kt) |

### 清单以外一起改的

- 会话列表的搜索也找联系人的姓名、用户名和手机号，没有聊过天、断网时都能找到。
- 编辑资料、群设置时，点左侧栏或列表里的另一行也会先问「放弃修改？」，以前只有返回键会问。
- 没有录指纹的设备，解锁时不再弹出系统的指纹窗口。
- 四处发送前的确认窗口（消息、机器人按钮、行内结果、停止发送）用同一种样子。
- 群管理里的话题没有加载出来时可以重试，以前一直转圈。
- 「查看回应的人」里每个人有头像，点一下打开他的资料，后面的人自动加载。
- 跳到一条还没有加载的消息时，等 0.3 秒才显示转圈，下面有「直接看聊天」。以前左上角是一行小字和「取消定位」。
- 评论区和贴纸包窗口没有加载出来时，写法和其他页一样，贴纸包最多等 12 秒，也能重试。
- 点待发送的文件，直接用系统里的应用打开，以前打开的是一个几乎空白的页面。
- 手机宽度时，「编辑文件夹」里标签放在选项上面，不再挤成竖排。
- 「我的气泡颜色」改名「气泡颜色」。

### 没有做的

- 在应用里直接申请「不受电池优化限制」：要在清单里加 `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 权限，由用户决定。现在是跳到系统的设置页。
- 图片和文件不能一起发，选了另一种会先问是否替换。慢速模式下一次选多个文件会被拒绝并说明。
- 私密聊天里只搜已加载的消息，服务器看不到内容。

### 没有用真实账号或真机验证的

- 建群、建频道、添加联系人、保存资料、换头像、添加成员、禁言、吊销链接，以及已排好的定时消息「改时间」。
- 登录的整个过程，包括验证码自动提交、两步验证和用邮箱找回。
- 真手按住录音的手感；系统照片选择器一次选多于 10 个；视频和 HEIC 的缩略图；横屏扫码时画面的方向。
- 图片方格滑动时的性能，阅读性能的检查只量文件列表。

### 修改这些地方时注意

- 从列表打开用 `nav.openFromList`，会替换右边的整叠；从页面里打开一条消息用 `nav.openMessage`，会叠在上面。两者不要混用。
- 换到别处一律经过 `nav.leaving { … }`，否则没保存的内容不会先问。
- 页面里加载的内容用 `rememberInPage` 保存，只要还能返回这一页就一直在。
- 标题栏的按钮和搜索由页面用 `ChatBarTools`、`TakeBar` 放进去，返回键用 `OnBack`。每个页面有自己的 `ChatBarSlot`，换页动画期间不会串到新的页面。
- 用 `TakeBar` 放进标题栏的输入框和页面是分开组合的。它的文字要在 `title` 里从状态读，不能由页面把值传进去：那样会晚一步，每输入一个字光标就回到最前面，打快了还会丢字。聊天内搜索的第一版就有这个问题，2026-12-23 在平板上发现并改正。
- 搜索框里已有文字时，光标在末尾，再次点「搜索」可以接着输入（`BareSearchField`）。
- 收起的通话、播放条在页面上方占位置，不要再用浮层。
- 搜索结果里，会话和其他人的数量由 `firstFound(height)` 决定。横屏时键盘弹出后只剩两行，所以拖动结果会收起键盘。
- `failureText` 的第二个参数只写没有做成的事，不带「请重试」和句号，它自己会加。自己抛出的原因写成一句中文。
- `androidx.activity` 写明 1.8.2，就是 Compose 带进应用的那个版本。没有这一行，编译时看到的是更旧的版本，里面没有系统照片选择器。

### 检查的写法

- 选字窗口和有的弹窗，横屏时系统报告的窗口位置比实际高约 13 dp，检查按报告的坐标点会偏。真实触摸不受影响。
- 模拟器有相机挖孔，顶部 137 px 归状态栏，在那里按下会抛出异常。没有发出「抬起」的触摸会一直留在系统里，之后所有触摸都点不到应用。回归脚本现在每套开始前先取消一次。
- `callActivityOnSaveInstanceState` 会让 Compose 的动画停下，检查里之后要把生命周期设回 `RESUMED`。
- 「设置」的检查会临时把测试版的密码锁设成 1234，结束时还原。中途崩溃时测试版会锁住，输入 1234 解开。
- `ACTION_SET_TEXT` 一次写完全部文字，看不出顺序和光标的问题。新的输入框要像 `checkTypedInOrder` 那样逐个字母输入，再模拟一次拼音选字。模拟拼音时用 `InterceptPlatformTextInput` 代替设备自带的输入法，否则它会提前提交正在拼的字。
- 回归脚本要知道 `fixes` 有多少项，现在由脚本自己数，不再写死。
