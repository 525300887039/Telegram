# 阶段 4 实现文档：大屏适配、性能与兼容性补齐

> 历史方案。本阶段以 API 21 为兼容目标，当前独立版最低支持 API 23。 [当前基线](../README.md) · [阶段索引](README.md)

- **阶段定位**：消除大屏/折叠屏体验空白、补齐高帧率滚动与内存性能债务、完成 API 21 低版本回归复测与 TalkBack 无障碍达标，达到全场景高品质交付标准。
- **前置依赖**：阶段 2 的统一导航栈（`ExpressiveNavigation.kt`）就绪后可启动大屏双栏；性能优化与 API 21 回归可在阶段 3 Release 化前后并行推进。
- **对应历史债务**：
  - [core-directions.md](../core-directions.md#L45)：早期独立样例滚动 P95 为 `42ms`，性能未判定通过；
  - [telegram-route-a-plus.md](../telegram-route-a-plus.md) / [telegram-route-a.md](../telegram-route-a.md) / [telegram-ui-polish.md](../telegram-ui-polish.md)：连续三轮仅在 API 35 运行自动化，API 21 尚未重跑；
  - [expressive-redesign-plan.md](../expressive-redesign-plan.md#L249-L258)：平板/折叠屏/多窗口双栏、TalkBack 无障碍与滚动性能基线为全量重构必查条件。

---

## 1. 子任务 4.1：大屏、折叠屏、横屏与多窗口自适应布局

### 1.1 涉及文件
- **新增**：`ExpressiveWindowLayout.kt`（统一窗口断点与双栏壳层）
- **修改**：`ExpressiveHomeFragment.kt`（现 `ExpressiveDebugFragment.kt`）、`ExpressiveNavigation.kt`、`CachedChat.kt`、`ReadOnlyDialogs.kt`、`LaunchActivity.java`（平板容器协作）

### 1.2 解决宿主平板双栏冲突（关键前置）
目前 [LaunchActivity.java](https://github.com/525300887039/Telegram/blob/7ac635f5ca42d9a19c3fefa29701576c91f6bf16/TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java#L947) 在 `AndroidUtilities.isTablet() == true` 时将屏幕硬切为左侧 `actionBarLayout` + 右侧 `rightActionBarLayout`，且 `isExpressiveHomeAllowed`（line 1187）要求右侧栈为空。若直接把 Expressive 页面塞入窄左侧栏，无法渲染真正的自适应双栏。

**协调方案**：
- 在 `LaunchActivity` 中新增窄范围门禁：当 `SharedConfig.expressiveUiEnabled` 开启且顶层 Fragment 为 `ExpressiveHomeFragment`（`launcherHome == true`）时，允许其占据全宽主容器（由 Compose 自身根据实时窗口宽度驱动单栏/双栏），当用户点击“原版功能”或打开外部原生 Fragment 时恢复原有平板双栏布局；
- 严格遵循总计划原则：**按实时可用窗口宽度（`BoxWithConstraints` `maxWidth`）而非 `AndroidUtilities.isTablet()` 静态设备判断决定布局形态**，确保折叠屏开合、Android 自由分屏拖拽时实时平滑切换。

### 1.3 三档响应式断点规范

| 窗口宽度断点 | 典型形态 | 导航形态 | 内容区布局 | 气泡最大宽度 |
| --- | --- | --- | --- | --- |
| **Compact**（`< 600.dp`） | 竖屏手机、窄分屏 | 底部 `NavigationBar`（仅首页显示） | 单栏栈（列表 ↔ 聊天 ↔ 资料） | `320.dp`（当前值） |
| **Medium**（`600.dp .. 839.dp`） | 横屏手机、折叠屏半展、中分屏 | 左侧 `NavigationRail`（`72.dp`） | 单栏内容区（列表或聊天居中限宽 `<= 680.dp`） | `440.dp` |
| **Expanded**（`>= 840.dp`） | 平板、折叠屏展开、桌面窗口 | 左侧 `NavigationRail`（`72.dp`） | **双栏 List-Detail**：左栏列表 `340.dp` + 1dp 分隔线 + 右栏聊天/资料 `weight(1f)` | `520.dp`（上限不超过右栏 72%） |

### 1.4 跨断点状态连续性（零状态丢失）
- 将当前选中的 `ChatSelection`、路由栈、`ChatDraftStore` 与 `ReadOnlyDialogs` 的 `LazyListState` 统一提升至 `ExpressiveHomeFragment` 根级 `rememberSaveable`：
  - 当设备从 Compact 展开为 Expanded（折叠屏展开/横屏旋转）：正在阅读的聊天立即保持在右栏，左栏同时出现会话列表并高亮当前选中行，输入草稿、软键盘状态、滚动锚点、多选状态全部保留；
  - 当 Expanded 缩回 Compact（折叠屏合上/分屏变窄）：若当前选中了聊天，自动显示聊天单栏；按返回键回到会话列表。
  - Expanded 模式下未选中任何会话时，右栏展示 Expressive 空选择引导卡（图标 +「选择一个会话开始交流」+ 快捷新建入口）。

---

## 2. 子任务 4.2：性能基线建立与长列表深度优化

### 2.1 现有源码审查发现的 3 个确定性性能瓶颈

1. **瓶颈 A：头像与媒体缩略图无内存缓存（高频滑动重复磁盘 IO + 解码）**
   - 现状：[ExpressiveDesign.kt:188-190](https://github.com/525300887039/Telegram/blob/7ac635f5ca42d9a19c3fefa29701576c91f6bf16/TMessagesProj_App/src/debug/java/org/telegram/debug/ExpressiveDesign.kt#L188-L190) 中 `ExpressiveAvatar` 每次进入组合都经 `produceState` 调 `decodeCachedImage(avatarFile, 256)`；`CachedMessageContent.kt` 媒体图同样缺少进程内复用缓存。
   - **优化实现**：新增 `ExpressiveBitmapCache.kt`：
     - 基于 `android.util.LruCache<String, ImageBitmap>`，容量取 `min(24 MiB, maxMemory / 16)`；
     - 缓存键为 `"${file.absolutePath}:${file.lastModified()}:$maxPx"`；
     - 同步命中缓存时在首帧直接渲染（消除滑动闪白/占位符抖动），未命中再切 `Dispatchers.IO` 解码并回填；
     - 在 `ExpressiveHomeFragment.onLowMemory` / 账号登出时执行 `evictAll()` 防止内存驻留。

2. **瓶颈 B：全局 `NotificationCenter` 监听过于粗粒度导致主线程全量重算**
   - 现状：[ReadOnlyDialogs.kt:30-36](https://github.com/525300887039/Telegram/blob/7ac635f5ca42d9a19c3fefa29701576c91f6bf16/TMessagesProj_App/src/debug/java/org/telegram/debug/ReadOnlyDialogs.kt#L30-L36) 与 [CachedChat.kt:83-94](https://github.com/525300887039/Telegram/blob/7ac635f5ca42d9a19c3fefa29701576c91f6bf16/TMessagesProj_App/src/debug/java/org/telegram/debug/CachedChat.kt#L83-L94) 每次 `updateInterfaces` 或 `dialogsNeedReload` 都无条件 `generation++`；在 `ReadOnlyDialogs.kt:88-105` 中，每次 `generation` 变化都会在主线程对全部会话逐一执行 `localAvatarFile(...)`（触发磁盘 `File.isFile && File.length()`）与 `formatDialogPreview(...)`。
   - **优化实现**：
     - **事件节流合并**：引入 `120ms` 合并窗口（`Channel.CONFLATED` + `delay(120)`），将短时间内密集到达的 `updateInterfaces` / `fileLoaded` 合并为单次 UI 刷新；
     - **精准过滤事件**：在 `CachedChat` 中解析 `didReceiveNewMessages` / `messagesDeleted` / `chatInfoDidLoad` 的 `args[0]`（dialogId/chatId），忽略无关会话通知；
     - **异步/缓存构建快照**：将 `ReadOnlyDialogs` 的 `localAvatarFile` 查询缓存至内存 Map（仅在 `fileLoaded` / `updateInterfaces` 含头像标志时失效），并把超过 80 条会话的摘要映射移至 `Dispatchers.Default`。

3. **瓶颈 C：Compose 稳定性与 `LazyColumn` 槽位复用不足**
   - 现状：`CachedMessage` 直接持有 Java 易变对象 `val source: TLRPC.Message?` 和普通 `List<MessageReactionChip>`，`DialogRow` 持有 `java.io.File?`，导致 Compose 编译器将其判定为 **Unstable**，父级任意状态变化（如输入框打字）可能触发整个消息列表重组。
   - **优化实现**：
     - 在 `TMessagesProj_App/build.gradle` 增加可选参数 `-PenableComposeCompilerReports=true`，导出 Compose Compiler Metrics 核查所有 `@Composable` 函数的 `skippable` 与 `restartable` 比例；
     - 拆分 UI 展示快照类（标注 `@Immutable`，仅包含基础不可变字段与稳定集合）与原生引用映射（通过 `messageId -> TLRPC.Message` 旁路 Map 按需查找，不塞进 Compose 参数）；
     - 隔离输入区状态（`ComposerBar` 独立读取 `draft.text`，避免键盘每敲一个字符都触发消息列表区域重组）；
     - 为 `CachedChatBody` 的 `LazyColumn` `items` 增加 `contentType = { msg -> when { msg.service -> "service"; msg.media != null -> "media"; else -> "text" } }` 提升复用效率。

### 2.2 性能采集脚本与验收红线
新增 `docs/design/bench-expressive-perf.mjs`（**仅在 Release 或 `profileable` 非调试包上采样**，不拿 `debuggable=true` 帧率做性能结论）：
1. **滚动流畅度**：在 500 条仿真会话列表与 1000 条仿真图文混排聊天中执行 5 轮快速连续 fling（`adb shell input swipe`），前后执行 `adb shell dumpsys gfxinfo <pkg> reset` / `framestats` 解析：
   - **60Hz 红线**：`P50 <= 10ms`、`P90 <= 16.6ms`、`P95 <= 22ms`、`Janky frames < 5%`（彻底扭转早期原型 `42ms` 未通过的状态）。
2. **输入响应**：输入区连续输入 50 个字符，测量主线程重组次数（Compose 布局检查确认消息气泡重组为 `0`）。
3. **内存稳定性**：来回切换 10 个不同会话 + 打开关闭媒体查看器 10 次后执行 GC 与 `dumpsys meminfo <pkg>`，Java Heap 与 Graphics 内存增长在合理稳态范围内无单调爬坡。

---

## 3. 子任务 4.3：API 21 兼容性全量复测与低版本护栏

### 3.1 必须复测的范围
由于路线 B、路线 A、路线 A+ 三轮改动均只在 API 35 验证，必须在 API 21（Android 5.0）隔离 AVD 上补跑完整闭环：
1. **自动化功能回归**：
   ```bash
   TG_API21_SKIP_VIDEO=known-api21-gldma-blocker \
   node docs/design/check-cached-chat.mjs <adb> <api21-serial> \
     file:///C:/D-backup/code/tg/Telegram/docs/design/evidence/telegram-api21-audit/ \
     navigation,permissions,fixture,restore,history,business,transfers,transfer-restore,route-a,daily,screens
   ```
2. **200% 字号与 LTR/RTL 布局回归**（含 API 21 修改 `font_scale` 后的自动重启路径）：
   ```bash
   node docs/design/check-expressive-layout.mjs <adb> <api21-serial> \
     file:///C:/D-backup/code/tg/Telegram/docs/design/evidence/telegram-api21-audit/layout/
   ```
3. **重点核查项**：
   - `CoreLibraryDesugaring` 下 `java.time` / Lambda / 集合 API 在 ART 5.0 零 `NoSuchMethodError` / `VerifyError`；
   - `Build.VERSION.SDK_INT < 26` 状态栏与导航栏黑色兜底边距（[ExpressiveDebugFragment.kt:140-142](https://github.com/525300887039/Telegram/blob/7ac635f5ca42d9a19c3fefa29701576c91f6bf16/TMessagesProj_App/src/debug/java/org/telegram/debug/ExpressiveDebugFragment.kt#L140-L142)）在新建的资料页、管理页、设置页均生效；
   - `compose_panel_shadow.png` 迁入 `src/main/res` 后在 API 21 Release 与 Debug 下均能正确解码且无 NPE；
   - API 21 无动态取色时 `ExpressiveLightColors` / `ExpressiveDarkColors` 回退配色正确且对比度达标；
   - 若条件允许，在 API 23–26 真机上抽测视频播放，将“模拟器 goldfish_dma_write 崩溃”与真机播放能力清晰区分记录。

---

## 4. 子任务 4.4：无障碍（TalkBack）、键盘操作与极端排版矩阵

### 4.1 TalkBack 与触达区域审计
1. **触达区域达标（`>= 48.dp`）**：
   - 核查并修复当前气泡底栏中 `heightIn(min = 32.dp)` 的小按钮（如 [CachedChat.kt:574-589](https://github.com/525300887039/Telegram/blob/7ac635f5ca42d9a19c3fefa29701576c91f6bf16/TMessagesProj_App/src/debug/java/org/telegram/debug/CachedChat.kt#L574-L589)「回复到草稿」「操作」按钮、Reaction 胶囊芯片、折叠置顶条）：在保持视觉紧凑的同时使用 `minimumInteractiveComponentSize()` 或合并为气泡长按/辅助操作（`customActions`），确保无障碍触达全部 `>= 48dp` 且窄屏不重叠。
2. **语义合并与朗读顺序**：
   - 会话行：`semantics(mergeDescendants = true)`，按「名称、置顶/静音状态、未读数、最新消息预览、时间」自然朗读，并注册 `CustomAccessibilityAction`（如“置顶会话”“标为已读”）；
   - 消息气泡：`semantics(mergeDescendants = true)`，按「发送者（我/对方）、回复上下文、正文或媒体摘要、表情反应、时间与发送状态」朗读，注册自定义无障碍动作（回复、更多操作、切换反应）；
   - 补全所有纯图标 `IconButton` 的中文 `contentDescription`（搜索、关闭、返回、发送、下载、播放、暂停、移除附件等）。
3. **视觉无障碍与减少动画**：
   - 对比度核查：核验 `ExpressiveLightColors` / `ExpressiveDarkColors` 常规正文 `>= 4.5:1`、大字与图标 `>= 3:1`；所有错误/禁用/未读/选中态均结合文字或图标表达，不单靠颜色；
   - 减少动画适配：读取 `Settings.Global.getFloat(cr, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f`，在关闭系统动画时将过渡动画时长降为 `0ms`（直接切换状态，无晃动）。

### 4.2 硬件键盘与极端布局自动化检查
1. **外接键盘导航**：
   - 为会话行、气泡、输入框补全 `focusable()` 与清晰的焦点高亮环；
   - 输入框支持硬件键盘快捷键（如 `Ctrl + Enter` 触发发送确认，`Esc` 收起搜索/多选/返回列表）。
2. **扩展布局回归脚本**（`check-expressive-layout.mjs`）：
   - 扩充分辨率与状态矩阵：
     - `320×640`（超窄屏）+ `200%` 字号 + LTR/RTL；
     - `412×892`（标准屏）+ 正常与 `200%` 字号；
     - `1280×800`（平板横屏双栏）+ 模拟缩放至 `500×800`（多窗口动态切换单双栏不断链）；
   - 极端内容断言：100 字无空格英文/URL、超长中文群名 + Emoji、空列表、键盘弹起后输入区完全可见且无越界裁切。

---

## 5. 完成定义（DoD）

- [ ] Compact（`< 600dp`）、Medium（`600..839dp`）、Expanded（`>= 840dp`）三档布局均实现，动态窗口宽度切换不丢失当前会话与草稿，与 `LaunchActivity` 平板容器协作无冲突。
- [ ] 图片/头像 `LruCache`、`NotificationCenter` 节流过滤、Compose 稳定性优化完成；在 Release/profileable 包上运行 `bench-expressive-perf.mjs`，60Hz 设备达到 `P90 <= 16.6ms`、`P95 <= 22ms`、`Janky < 5%`。
- [ ] API 21 隔离 AVD 全量自动化回归与 200% LTR/RTL 布局检查通过并归档证据。
- [ ] TalkBack 关键任务（浏览会话 → 搜索 → 进入聊天 → 朗读消息 → 回复并确认发送 → 返回列表）人工开启 TalkBack 实测走通，无死循环焦点或未标注控件。
