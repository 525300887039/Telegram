# 阶段 7 架构实施方案：彻底清除“请在原会话”残留与 11 类消息/交互平替（Parity）

> 历史方案。对应提交 `29aaea1e7`，下文的问题列表描述修改前的状态。 [当前基线](../README.md) · [阶段索引](README.md)

- **前置基线**：`aa7ae535b`（已完成 `restriction_reason` 平台与 `ignoreRestrictionReasons` 过滤、以及 `ApplicationLoaderImpl.isStandalone() = true` 修复）。
- **背景问题**：独立 Expressive 客户端已全面承载对话列表与聊天页，原版旧 Java UI（`org.telegram.ui`）已在 v2.0.0 物理移除，“原会话”在运行时已不存在。然而当前 `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/` 中仍有 **11 类消息读取、渲染占位与发送/转发拦截**残留了硬编码屏蔽或 `"请在原会话..."` 回退提示。
- **目标**：以“零 `请在原会话` 残留 + 全消息形态可阅读 + 不破坏隐私安全与并发状态机红线”为标准，将全部 11 类项目按 **Part A（1–6 项：消息阅读与内容渲染）** 与 **Part B（7–11 项：发送、草稿、转发与限额交互）** 完整落地，并通过 JVM 单测、`androidTest` 编译对齐、R8 跨模块符号检查与真机（`TB321FU`）实测验收。

---

## 1. 全量排查清单与目标态总览

| 编号 | 类别 | 现状痛点 / 残留提示 | 核心源码位置 | 目标态设计 |
| --- | --- | --- | --- | --- |
| **#1** | 限时消息 | `ttl > 0` / `ttl_period > 0`（普通自动删除群/私聊）与 `media.ttl_seconds > 0`（阅后即焚）一刀切显示 `限时消息，请在原会话查看` 并禁止下载 | `CachedMessageContent.kt`<br>`ChatTransfers.kt`<br>`LocalMediaViewer.kt` | **精确区分两类语义**：① 自动删除消息直接正常渲染全文/媒体并附带 `自动删除 <时长>` 角标；② 阅后即焚/限时媒体保留 `source`、允许下载、气泡内默认遮罩卡片点击进入 `LocalMediaViewer`（联动 `SharedConfig.repeatViewOnceEnabled` 与 `FLAG_SECURE`）；已过期（`TL_photoEmpty`/`TL_documentEmpty`）显示失效提示并禁下载 |
| **#2** | 剧透消息 | `TL_messageEntitySpoiler` 或 `media.spoiler == true` 整条消息被屏蔽为 `剧透消息，请在原会话查看` | `CachedMessageContent.kt`<br>`ExpressiveChatPresentation.kt`<br>`DialogModels.kt` | **原位遮罩 + 点击揭开**：列表预览/回复摘要仅对剧透分片脱敏为 `•••`；聊天页 `cachedRichText` 与媒体卡/相册瓦片分别提供独立「显示剧透 / 隐藏剧透」切换与点击揭开遮罩 |
| **#3** | 扩展媒体 | Poll 投票、Dice 骰子、Story 故事、Giveaway 抽奖、PaidMedia 付费内容、Game 游戏、Invoice 账单、ToDo 待办清单及无正文 WebPage 回退 `媒体消息，请在原会话查看` | `CachedMessageContent.kt`<br>`ChatMessageActions.kt` | 新增 `describeMediaFallback(...)` 覆盖全量已知 `MessageMedia` 子类；新增 `CachedPoll` 原生 Compose 投票/测验卡片 + `SendMessagesHelper.sendVote` 在线投票；其他扩展媒体以结构化信息卡展示 |
| **#4** | 服务消息 | 固定白名单外的 `MessageAction`（助力、抽奖、星币赠礼、背景/主题、自动删除变更、支付、小程序授权、位置接近等）回退 `服务消息，请在原会话查看` / `无法呈现` | `CachedMessageContent.kt` | 提取 `formatServiceActionFallback(action)`，覆盖 25+ 种常见 `TL_messageAction*`，未知扩展回退 `"系统通知"`（彻底消除 `"原会话"`） |
| **#5** | 特殊引用 | `reply_to_scheduled` 或 `reply_to_ephemeral` 直接屏蔽成 `特殊消息引用，请在原会话查看 #$replyId` | `CachedHistory.kt` | 优先展示 `quote_text` 引文；`reply_to_scheduled` 明确展示 `定时消息 #$replyId`；`reply_to_ephemeral` 尝试从本机缓存解析原文并标注 `限时消息：`（脱敏剧透分片），未命中缓存回退 `限时消息 #$replyId` |
| **#6** | 缓存空/缺口 | `onLoadCloudLatest == null` / `onLoadCloudOlder == null` 兜底提示仍含 `返回原会话加载` | `CachedChat.kt` | 更新为本机自洽指引（`"本机暂无消息缓存，可下拉或点击刷新重新加载。"` / `"部分历史消息尚未缓存，可拉取云端历史加载"`） |
| **#7** | 慢速模式 | 群启用 `slowmode_enabled` 且非管理员时直接禁发/禁转发（`请在原会话发送/转发`） | `ChatBusiness.kt`<br>`ChatMessageActions.kt` | 新增 `slowmodeRemainingSeconds(...)` 读取 `ChatFull.slowmode_next_send_date` 与 `ConnectionsManager.currentTime`：冷却归零时正常放行发送/转发；冷却期内展示动态倒计时并在归零后自动恢复发送按钮 |
| **#8** | 原生草稿合并 | `!native.simple` 直接报错 `请在原会话编辑`；冲突时仅提示 `在原会话处理` | `ChatBusiness.kt` | `mergeNativeDraft(..., allowPlainTextFallback)` 保留默认严格校验（单测兼容），UI 弹窗支持 **按纯文本导入** 与 **清空云端草稿**，解决冲突无需离开当前界面 |
| **#9** | 话题/频道私信发送转发 | 禁止转发到任何 `Forum` 话题群（`请在原会话处理`）；`MonoForum` / Bot Topic 提示带 `原会话` | `ChatBusiness.kt`<br>`ChatMessageActions.kt` | `ForwardTarget` 新增 `topicId` / `topicTitle`，为 Forum 群展开未关闭/未隐藏的已加载话题，使用 `SendMessagesHelper.sendMessage(..., replyToTopMsg, ...)` 支持直接转发至指定话题；MonoForum / Bot 话题改为清晰的独立版能力边界说明 |
| **#10** | 会话权限与屏蔽 | 屏蔽用户、仅限 Premium、关闭话题、付费 Stars 确认提示含 `请在原会话` | `ChatBusiness.kt`<br>`ChatMessageActions.kt` | 被屏蔽会话在限制条旁直接提供快捷 **「解除屏蔽」** 按钮（调用 `controller.unblockPeer`）；付费会话动态展示所需 Stars 数与独立版清晰说明；同步消除 `retry` / 回复缺失提示中的 `原会话` |
| **#11** | 大文件与重试上限 | 2000 MiB 硬编码限制提示 `请在原会话发送` | `ChatAttachments.kt` | 新增 `maxAttachmentBytes(isPremium)` 动态适配 Telegram 普通账号 `2000 MiB`（`DEFAULT_MAX_FILE_SIZE`）与 Premium 账号 `4000 MiB`（`DEFAULT_MAX_FILE_SIZE_PREMIUM`），超限给出明确压缩提示 |

---

## 2. 详细模块设计

```mermaid
flowchart TD
    Msg["TLRPC.Message / ChatFull / Draft"] --> PartA["Part A: 阅读与渲染 (CachedMessageContent / History / Transfers / Viewer)"]
    Msg --> PartB["Part B: 发送、草稿与转发 (ChatBusiness / ChatMessageActions / ChatAttachments)"]

    PartA --> TTL["#1 TTL 区分: autoDeleteSeconds vs secretMediaTtlSeconds"]
    PartA --> Spoiler["#2 Spoiler: maskSpoilerText + 点击揭开"]
    PartA --> Media["#3 Media/Poll: describeMediaFallback + 原生投票卡片"]
    PartA --> Service["#4/#5/#6 ServiceAction / 特殊引用 / 缓存空提示"]

    PartB --> Slowmode["#7 慢速模式: slowmode_next_send_date 倒计时与放行"]
    PartB --> Draft["#8 原生草稿: 按纯文本导入 + 清空云端草稿"]
    PartB --> Forward["#9 Forum 话题转发: ForwardTarget(topicId) + replyToTopMsg"]
    PartB --> Unblock["#10/#11 快捷解除屏蔽 + Premium 4000 MiB 上限"]
```

### Part A：消息阅读与内容渲染（Items #1–#6）

1. **模型兼容性扩展（[CachedMessageContent.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedMessageContent.kt)）**
   - `CachedMessage` 在尾部追加带默认值的状态字段：
     `autoDeleteSeconds: Int = 0`、`secretMediaTtlSeconds: Int = 0`、`hasTextSpoiler: Boolean = false`、`hasMediaSpoiler: Boolean = false`。
   - `CachedMedia` 在尾部追加：`spoiler: Boolean = false`、`secretTtlSeconds: Int = 0`、`poll: CachedPoll? = null`、`extraLines: List<String> = emptyList()`。
   - 新增不可变投票模型 `CachedPoll` 与 `CachedPollOption`，确保 Compose 重组稳定。
   - 提取纯 Kotlin 工具函数（JVM 零 Android 上下文可测）：`formatTtlDuration`、`isExpiredSecretMedia`、`maskSpoilerText`、`describeMediaFallback`、`formatServiceActionFallback`。

2. **自动删除与阅后即焚分离（#1）**
   - `ttl_period`（或 `messages_v2.ttl` 列）属于会话自动删除周期，不再进入 `hidden` 分支；正常解析文本与 `cachedMedia`，并在消息元数据栏追加 `· 自动删除 <时长>`。
   - `media.ttl_seconds > 0` 为阅后即焚 / 限时单条媒体：
     - 若后端已回收媒体本体（`isExpiredSecretMedia(media) == true`），渲染失效卡片且 `downloadAttachment(message)` 返回 `null`。
     - 若尚未过期，允许 [ChatTransfers.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatTransfers.kt) 下载原图/原文档；聊天流和相册网格不直接暴露明文缩略图，仅渲染隐私封条按钮；点击进入 [LocalMediaViewer.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/LocalMediaViewer.kt) 查看时默认开启 `SecureFlagPolicy.SecureOn`（尊重 `SharedConfig.disableFlagSecureEnabled`），并在顶部标明是否已开启 `SharedConfig.repeatViewOnceEnabled`。

3. **剧透文本与剧透媒体（#2）**
   - `cachedRichText(..., revealSpoilers: Boolean)` 支持 `TLRPC.TL_messageEntitySpoiler`：未揭开时设置透明字色 + 强调色底纹，点击「显示剧透内容」切换展示。
   - 媒体卡与 `AlbumMediaTile`（[ExpressiveChatPresentation.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveChatPresentation.kt)）检测到 `spoiler == true` 时默认渲染遮罩，点击后揭开或打开全屏查看器。
   - [DialogModels.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/DialogModels.kt) 的 `formatDialogPreview` 与 [CachedHistory.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedHistory.kt) 的回复摘要统一通过 `maskSpoilerText` 将剧透段落脱敏为 `•••`，避免首屏直接剧透。

4. **全量媒体类型、在线投票、服务消息与引用（#3–#6）**
   - [ChatMessageActions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageActions.kt) 新增 `votePoll: (suspend (CachedMessage, ByteArray) -> Unit)?`，复用 `SendMessagesHelper.sendVote` 提交选项并触发 `onRefresh()`。
   - `cachedMedia` 补充 Poll / Dice / Story / Giveaway / GiveawayResults / PaidMedia / Game / Invoice / ToDo 的信息提取与卡片排版；`CachedHistory.kt` 特殊引用优先读 `quote_text` / 本机缓存。

---

### Part B：发送、草稿、转发与限额（Items #7–#11）

1. **慢速模式倒计时放行（#7）**
   - [ChatBusiness.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt) 新增 `slowmodeRemainingSeconds(slowmodeEnabled, isAdmin, nextSendDate, currentTimeSeconds)` 与 `formatSlowmodeNotice`。
   - 当 `remainingSeconds == 0` 时允许在 Expressive 直接发送与转发；`NativeChatActions` 内置每秒刷新 `LaunchedEffect`，冷却归零瞬间自动解锁发送按钮。

2. **原生草稿按纯文本导入与清空（#8）**
   - `mergeNativeDraft(local, native, allowPlainTextFallback = false)` 保持无参兼容既有失败边界单测；「原生草稿」弹窗对复杂原生草稿提供 **「按纯文本导入」**，对任意非空云端草稿提供 **「清空云端草稿」**（`MessagesDataController.saveDraft` 置空）。

3. **Forum 话题转发支持（#9）**
   - [ChatMessageActions.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageActions.kt) 将 `ForwardTarget` 扩展 `topicId` / `topicTitle`，列表 `key` 升级为 `"${dialogId}:${topicId}"`。
   - `nativeForwardRestriction` 仅拦截 `ChatObject.isMonoForum`，对 Forum 展开未关闭/未隐藏的已加载话题，并以 `SendMessagesHelper.sendMessage(objs, target.dialogId, false, false, true, 0, replyToTopMsg, -1, 0L)` 执行精确入题转发。

4. **快捷解除屏蔽与动态文件上限（#10–#11）**
   - `NativeChatActions` 检测到当前会话被屏蔽且注入了 `unblockPeer` 时，直接在限制说明下提供「解除屏蔽」按钮。
   - [ChatAttachments.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAttachments.kt) 通过 `maxAttachmentBytesForAccount(slot)` 动态读取 `UserConfig.isPremium`，将上限放宽至 Telegram 官方的 `2000 MiB`（普通） / `4000 MiB`（Premium）。

---

## 3. 验证策略与通过门禁

1. **静态字符串零残留检查**
   - `git grep -n "原会话" -- TMessagesProj_App/src/main/java/org/telegram/ui/expressive/` 返回 **0 条匹配**。
2. **JVM 单元测试（双 ABI）**
   - 更新 [ExpressiveDialogModelsTest.kt](../../../TMessagesProj_App/src/test/java/org/telegram/ui/expressive/ExpressiveDialogModelsTest.kt) 并新建 `ExpressiveMessageParityTest.kt`，完整覆盖全部 11 项逻辑。
   - 执行 `:TMessagesProj_App:testArm64DebugUnitTest :TMessagesProj_App:testAfatDebugUnitTest` 全绿通过。
3. **AndroidTest 对齐与编译 + R8 审计**
   - 同步更新 [CachedChatCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/CachedChatCheck.kt)、[CachedHistoryCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/CachedHistoryCheck.kt)、[MediaTransferCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/MediaTransferCheck.kt) 的旧断言以反映新预期行为（仍保持与 [ChatPermissionsCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ChatPermissionsCheck.kt)、[MediaBusinessCheck.kt](../../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/MediaBusinessCheck.kt) 接口兼容）。
   - 执行 `:TMessagesProj_App:assembleArm64Debug :TMessagesProj_App:assembleArm64DebugAndroidTest :TMessagesProj_App:assembleArm64Release` 及 `node docs/design/check-r8-cross-module-symbols.mjs --variant arm64Release`（`0 stripped symbols`）。
4. **真机只读验收（`TB321FU`）**
   - 无损覆盖安装 `arm64Release`，严格遵守 **零 `pm clear`、零发送/投票/转发/解封写操作**。
   - 验证首页列表与点开 `盒武器-基础教学` 等开启了自动删除的群聊时，消息正文与媒体均正常显示并带有 `自动删除` 标识，整页 UI XML 无 `限时消息，请在原会话查看` 或 `原会话` 残留，`org.telegram.messenger` 进程 0 致命崩溃。
