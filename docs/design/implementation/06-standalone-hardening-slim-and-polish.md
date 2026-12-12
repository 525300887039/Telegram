# 阶段 6 架构实施方案：工程加固、深度瘦身与体验收口（P0 / P1 / P2 → `release/v2.1.0-standalone`）

> 历史方案。阶段成果见 `release/v2.1.0-standalone`，包体数据不用于判断新版 APK 是否达标。 [当前基线](../README.md) · [阶段索引](README.md)

- **前置基线**：`d5b8fa4eb`（`release/v2.0.0-standalone`），六阶段旧 UI 剥离（Phase A → F）已全部收官：
  - `org.telegram.ui` 1,474 个旧 Java 文件与 4,736 个孤立旧资源已物理清除；
  - `afatRelease` 安装包为 `58.42 MB`（`61,255,280 bytes`），较 `76.19 MB` 基线下降 `23.3%`；
  - 纯 Compose Material 3 Expressive UI 共 `38` 个 `.kt` 文件（`16,544` 行）；
  - Lenovo TB321FU 真机（Android 16）冷启动中位数 `275ms`，滑动掉帧率 `1.66%`（`P50=5ms`, `P90=8ms`, `P95=9ms`）。
- **目标**：在 `v2.0.0-standalone` 基础上完成 **P0（CI 恢复与脚本对齐）→ P1（`arm64` 专属包体、废弃模块与重型依赖剥离、内建语种收敛）→ P2（VoIP Compose 通话 UI、GIF 面板扩展、大文件模块化重构与 JVM 单测闭环）**，并封板发布 `release/v2.1.0-standalone`。

---

## 1. 现状待收敛清单（基线诊断）

| 优先级 | 现状诊断 | 影响 |
| --- | --- | --- |
| **P0** | [.github/workflows/build.yml](../../../.github/workflows/build.yml) 使用 `android-actions/setup-android@v3`，在 `sdkmanager tools` 环节失败（退出码 1）；部分 `docs/design/check-*.mjs` 仍引用已删除的 `org.telegram.ui.LaunchActivity` | GitHub Actions 无法跑通构建与 R8/APK 校验；本地部分自动化脚本失效 |
| **P1** | 1. 通用 `afat` 包同时内嵌 4 个 ABI Native（`35.81 MB`，其中非 `arm64-v8a` 占 `27.08 MB`）；<br>2. `settings.gradle` 仍挂接已不可编译的 `AppHuawei`/`AppHockeyApp`/`AppStandalone`/`AppTests`；<br>3. `TMessagesProj/build.gradle` 仍保留 Maps/Cast/Car/Wallet/Stripe/Billing/MLKit 视觉/Markwon/JLatexMath 等无用重型依赖与死类（`car/`、`chromecast/`、`BillingUtilities`、`MrzRecognizer`、`GoogleMapsProvider`）；<br>4. `res/values-*` 仍保留 9 套旧 UI 非 `en`/`zh-rCN` 静态语言 XML 及 80+ AAR 语言资源表 | 包体与 DEX/ARSC 仍有大幅下探空间；多模块同步报错、依赖解析冗余 |
| **P2** | 1. `VoIPService` 已完整保留，但旧 `VoIPFragment` 删除后聊天/资料页发起通话仅提示占位 Toast；<br>2. 表情/贴纸面板尚无独立 `GIF` 分栏发送能力；<br>3. `CachedChat.kt`（1,352 行）、`ExpressiveRoot.kt`（1,138 行）、`ReadOnlyDialogs.kt`（1,005 行）体量较大；<br>4. `:TMessagesProj_App` 仅有真机 `androidTest`，缺乏毫秒级本地 JVM 单测 | 1v1 语音/视频通话闭环缺失；GIF 发送缺口；单文件过大不利维护；逻辑回归缺少 CI 快测 |

---

## 2. 演进路线图（P0 → P1 → P2）

```mermaid
flowchart LR
    Base["release/v2.0.0-standalone\n(58.42 MB afat)"] --> P0["P0：CI 恢复与脚本对齐\nsdkmanager 直配 + check-*.mjs 修复"]
    P0 --> P1["P1：arm64 分包与深度瘦身\n移废弃模块 + 剥离无用 SDK + locale 裁剪"]
    P1 --> P2["P2：体验补齐与工程化\nCompose 通话 UI + GIF 标签 + 拆分大文件 + JVM 单测"]
    P2 --> Rel["v2.1.0-standalone\n全量构建 + R8 审计 + 真机 E2E + CI 绿灯"]
```

---

## 3. 分级详细方案与验收标准

### P0：GitHub Actions CI 恢复与脚本入口对齐

1. **修复 [.github/workflows/build.yml](../../../.github/workflows/build.yml)**
   - 移除两个 job 中均失败的 `android-actions/setup-android@v3`，改用 Runner 预装 `sdkmanager` 接受协议并显式安装：
     `platforms;android-36`、`build-tools;36.0.0`、`ndk;27.2.12479018`、`cmake;3.22.1`。
   - `build-debug-and-checks`：
     - `node --check` 校验 6 个脚本（含 `check-telegram-expressive.mjs`）；
     - 断言 `TMessagesProj/src/main/java/org/telegram/ui` 目录不存在；
     - 运行 `:TMessagesProj_App:testArm64DebugUnitTest :TMessagesProj_App:assembleArm64Debug :TMessagesProj_App:assembleArm64DebugAndroidTest` 并上传 `telegram-arm64-debug`。
   - `build-release-verify`：
     - 构建 `:TMessagesProj_App:assembleArm64Release :TMessagesProj_App:assembleAfatRelease`；
     - 对 `arm64Release` 与 `afatRelease` 双变体运行 `check-r8-cross-module-symbols.mjs --variant <name>`；
     - 对两份产物执行 `apksigner verify`、统计字节数并上传 `telegram-arm64-release`。
2. **增强 [check-r8-cross-module-symbols.mjs](../check-r8-cross-module-symbols.mjs)**
   - 支持 `--variant <arm64Release|afatRelease>` 参数（默认 `afatRelease`，不存在时可回退扫描可用 Release Kotlin 编译目录）。
3. **清理历史脚本残留入口**
   - 将 [check-cached-chat.mjs](../check-cached-chat.mjs)、[check-expressive-layout.mjs](../check-expressive-layout.mjs)、[check-telegram-expressive.mjs](../check-telegram-expressive.mjs) 中的 `org.telegram.ui.LaunchActivity` 替换为 `org.telegram.ui.expressive.ExpressiveActivity`。
- **P0 验收标准**：`node --check` 全过；推送到 `origin` 后 GitHub Actions 成功跳过 `tools` 报错进入 SDK 安装与 Gradle 编译。

---

### P1：`arm64` 专属分包、废弃模块移出、无用依赖与资源精简

1. **Gradle 工程精简（[settings.gradle](../../../settings.gradle) / [build.gradle](../../../build.gradle)）**
   - `settings.gradle` 仅保留 `:TMessagesProj` 与 `:TMessagesProj_App`，移出已失效外围包装模块（`TMessagesProj_AppHuawei`、`TMessagesProj_AppHockeyApp`、`TMessagesProj_AppStandalone`、`TMessagesProj_AppTests`）与 `:jlatexmath`。
   - 根 `build.gradle` 移除 `agcp` Huawei 插件、`developer.huawei.com` 仓库及 JLatexMath font 过滤配置。
2. **`arm64` ProductFlavor 与资源语种收敛（[TMessagesProj_App/build.gradle](../../../TMessagesProj_App/build.gradle)）**
   - 新增 `arm64` Flavor：`abiFilters "arm64-v8a"`、`minSdkVersion 23`、`abiVersionCode = 9`（与 `afat` 保持同 `versionCode` `70389`，支持在已装 `afatRelease` 真机上无损 `adb install -r` 覆盖升级而不触发降级拒绝或清除用户会话）。
   - `defaultConfig` 增加 `resourceConfigurations += ["en", "zh-rCN"]`，裁剪第三方 AAR 附带的 80+ 语种资源表；Telegram 远端多语言包仍按需通过 `LocaleController.loadRemoteLanguages` 动态拉取生效。
   - 新增 `testImplementation 'junit:junit:4.13.2'` 与 `testOptions { unitTests.returnDefaultValues = true }` 支持 JVM 单元测试。
3. **剥离无用第三方 SDK 与死代码**
   - 物理删除 0 外部调用的遗产类：
     - `org/telegram/messenger/car/`（4 文件，Android Auto）
     - `org/telegram/messenger/chromecast/`（4 文件，Cast/NanoHTTPD）
     - `org/telegram/messenger/utils/BillingUtilities.java`（Play Billing）
     - `org/telegram/messenger/MrzRecognizer.java`（GMS Vision MRZ）
     - `org/telegram/messenger/GoogleMapsProvider.java`（GMS Maps，`ApplicationLoader.onCreateMapsProvider()` 改为返回 `null`）
   - 清理 [TMessagesProj/build.gradle](../../../TMessagesProj/build.gradle) 中对应无用重型依赖：Cast、MediaRouter（替换为直接轻量的 `androidx.media:media:1.7.0` 供给 `MediaSessionCompat` / `MusicPlayerService` / ExoPlayer `MediaSessionConnector`）、Android Auto (`car.app`)、NanoHTTPD、Firebase AppIndexing、Play Services Maps/Vision/Wallet、Stripe、Billing、SafetyNet、MLKit Vision Subject-Segmentation/Image-Labeling、Credentials、Markwon 全家桶与 `project(':jlatexmath')`。
   - 保留真机运行核心必需依赖：`androidx.media:media:1.7.0`、Firebase Messaging/DataTransport、GMS Auth（SMS Retriever）/Wearable/Location、MLKit LanguageID（离线语种识别）、Play Integrity、reCAPTCHA、ZXing（登录/扫码 QR 生成）、MP4Parser（视频合成）。
   - 清理 [TMessagesProj/src/main/AndroidManifest.xml](../../../TMessagesProj/src/main/AndroidManifest.xml)、[TMessagesProj_App/src/main/AndroidManifest.xml](../../../TMessagesProj_App/src/main/AndroidManifest.xml) 与 [TMessagesProj/proguard-rules.pro](../../../TMessagesProj/proguard-rules.pro) 中对应声明和规则。
4. **移除旧 UI 非 `en`/`zh-rCN` 静态 `strings.xml` 与注释死分支**
   - 删除 `TMessagesProj/src/main/res/values-{ar,de,es,it,ko,nl,pt-rBR,ru,uk}`，保留 `values/`（英文默认）与 `values-zh-rCN/`；在 `LocaleController.java` 中同步移除这 9 组 `builtIn = true` 占位注册（远端语言列表依然完整加载）。
   - 清理 `TranslateController.java` 与 `VoIPService.java` 中残留的 `LaunchActivity` 注释死代码。
- **P1 验收标准**：`:TMessagesProj` 与 `arm64Release`/`afatRelease` 编译全绿；移除冗余 DEX/ARSC 后 `arm64Release`（`extractNativeLibs=false` 页面对齐存储）与 `afatRelease` 较基线大幅缩减。

---

### P2：Compose VoIP 通话覆盖层、GIF 面板、大文件模块化与 JVM 单测

1. **P2.1 纯 Compose VoIP 语音/视频通话覆盖层（`ExpressiveCallOverlay.kt`）**
   - 新建 `ExpressiveCallOverlay.kt`：
     - 抽出纯 Kotlin 状态映射模型（`ExpressiveCallPhase`、`ExpressiveCallUiState`、`formatCallDuration`、`mapVoipCallState`），完整映射 `VoIPService.STATE_*`（等待来电、呼叫请求、振铃、密钥交换、通话中、重连中、忙线/失败/挂断）。
     - 实现 `startExpressiveVoipCall(activity, selection, video)`：校验单聊合法用户、`RECORD_AUDIO`（及视频 `CAMERA`）运行时权限申请提示，并通过 `VoIPService` Intent 启动前台通话服务，替换 [ExpressiveActivity.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt) 原先的“将在后续阶段接入”占位 Toast。
     - 挂载全局 `ExpressiveCallOverlay`：监听 `VoIPService.getSharedInstance()`（通过 `VoIPService.StateListener`）与 `VoIPPreNotificationService.getState()`，提供可收起顶部通话条与全屏 Material 3 Expressive 通话操作卡（来电：接听/拒接；去电与通话中：实时计时、静音切换、扬声器切换、收起、挂断）。
2. **P2.2 表情面板新增 GIF 标签（[ChatEmojiPanel.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatEmojiPanel.kt)）**
   - 扩展 `StickerPanelProvider`，接入 `MediaDataController.getInstance(slot).getRecentGifs()` 与 `ChatObject.canSendStickers(chat)` 权限校验；
   - 新增 `GifChoice`、`formatGifDuration` 与第 3 个 `FilterChip`（`Emoji` | `贴纸` | `GIF`），支持两列卡片预览、空状态引导及二次发送确认弹窗，复用 `SendMessagesHelper.sendSticker`（Telegram 统一文档发送接口）直接发送动图。
3. **P2.3 核心大文件模块化拆分（零行为变更）**
   - 将 [CachedChat.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt) 中的草稿模型与存储抽离为 `ChatDraftStore.kt`（`ChatSelection`、`ChatKey`、`CachedTopic`、`LocalChatDraft`、`ChatDraftStore`）；
   - 将 [ReadOnlyDialogs.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt) 中的会话数据模型与预览格式化抽离为 `DialogModels.kt`（`DialogFolder`、`DialogAccount`、`DialogRow`、`formatDialogPreview`）；
   - 将 [ExpressiveRoot.kt](../../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt) 中的宿主回调契约与演示组件抽离为 `ExpressiveRootSupport.kt`（`ExpressiveHostCallbacks`、`DemoBubble`）。
4. **P2.4 纯 JVM 单元测试闭环（`TMessagesProj_App/src/test/java/org/telegram/ui/expressive/`）**
   - `ExpressiveCallStateTest.kt`：覆盖通话计时格式化与全部 `VoIPService.STATE_*` 状态机映射。
   - `ExpressiveChatPresentationTest.kt`：覆盖 `ChatKey.storageKey`、多附件 `LocalChatDraft`、`formatGifDuration`、`formatChatHeaderSubtitle` 及平板三栏自适应布局计算。
   - `ExpressiveDialogModelsTest.kt`：覆盖账号模型、置顶/静音权重与文本摘要归一化等纯 Kotlin 逻辑（不依赖被桩化的 Android `Uri` 框架类）。

---

## 4. 风险与无损约束
- **严禁运行 `:TMessagesProj:clean` 与修改 `TMessagesProj/jni/`**：防止触发 4 ABI Native 全量重编。
- **真机无损验收**：仅在 Lenovo `TB321FU` 覆盖安装 `arm64/release/app.apk`（同 `versionCode=70389` 保活现有账号数据），**禁止对真实好友触发通话、禁止在收藏或群聊发送/删除测试消息**（GIF 与 VoIP 面板通过 UI 检查与 JVM 单测闭环验证）。

---

## 5. 实测验收结果（本地构建、单测、R8 与真机端到端验收通过）

### 5.1 构建、JVM 单测与 R8 审计
- **全量构建与 JVM 单测**（`:TMessagesProj_App:testArm64DebugUnitTest`、`:TMessagesProj_App:testAfatDebugUnitTest`、`:TMessagesProj_App:assembleArm64Debug`、`:TMessagesProj_App:assembleArm64DebugAndroidTest`、`:TMessagesProj_App:assembleArm64Release`、`:TMessagesProj_App:assembleAfatRelease`）：`BUILD SUCCESSFUL`（退出码 `0`）。
  - `testArm64DebugUnitTest` & `testAfatDebugUnitTest`：**3 个测试类共 8 个用例双变体全部通过**（`ExpressiveCallStateTest` 2、`ExpressiveChatPresentationTest` 3、`ExpressiveDialogModelsTest` 3；0 失败、0 错误、0 跳过）。
- **R8 跨模块符号检查**（[check-r8-cross-module-symbols.mjs](../check-r8-cross-module-symbols.mjs)）：
  - `arm64Release` 与 `afatRelease` 均通过（各审计 `1400 Expressive .class -> 305 TMessagesProj classes, 896 member refs, 3 reflective bridge signatures: 0 stripped symbols`）。
  - 6 个 `.mjs` 脚本 `node --check` 全部退出码 `0`。
- **签名验证（`apksigner verify`）**：`arm64/release/app.apk` 与 `afat/release/app.apk` 均通过 V1 + V2 签名校验（SHA-256 `a08d7dc323ddf71ef3201944397e0d3cce7d40847263e11f328b68bbe19229ab`）。

### 5.2 安装包体积对比（实测）

| 产物 | 体积 | 精确字节数 | 说明 |
| --- | --- | --- | --- |
| 基线 (`release/v1.0.0-expressive`) | `76.19 MB` | — | 共存旧 UI（4 ABI） |
| Phase F (`v2.0.0-standalone afat`) | `58.42 MB` | `61,255,280` | 删旧 UI + 孤立资源（4 ABI） |
| **`v2.1.0-standalone afatRelease`** | **`51.80 MB`** | **`54,312,904`** | **4 ABI，`resources.arsc` 从 `5.60 -> 0.60 MB`，3 个 DEX（`-32.0%` vs 基线）** |
| **`v2.1.0-standalone arm64Release`** | **`35.58 MB`** | **`37,306,825`** | **仅 `arm64-v8a`（`minSdkVersion=23` 默认 `extractNativeLibs=false`，SO 页对齐未压缩 `19.60 MB`；`resources.arsc` `0.59 MB`）** |
| `v2.1.0-standalone arm64Debug` | `69.37 MB` | `72,736,602` | `arm64` Debug 包 |
| `v2.1.0-standalone arm64DebugAndroidTest` | `0.24 MB` | `247,518` | `androidTest` 包 |

### 5.3 真机性能与无损 UAT（Lenovo TB321FU，Android 16，`arm64Release`）
- **冷启动**（3 次 `am start -W`）：`256ms / 261ms / 275ms`（**中位数 `261ms`，均值 `264ms`**，较 `v2.0.0-standalone` 的 `275ms` 进一步缩短 `14ms`）。
- **滚动帧率与内存**（`bench-expressive-perf.mjs`）：`765` 帧仅 `4` 帧掉帧（**`jankPct=0.52%`**），`P50=5ms`、`P90=6ms`、`P95=7ms`（4 项门禁全绿），`Java Heap=25,524 KB`、`Graphics=88,036 KB`、`TOTAL PSS=212,332 KB`。
- **真机无损功能验真**：
  - 收藏消息表情面板 `Emoji | 贴纸 | GIF` 三标签切换渲染正常（未发送任何测试消息）；
  - 系统设置 → 语言页加载 `English`、`简体中文` 与全部远端语种无缺失；
  - `https://t.me/telegram` 深链直达 `Telegram News`；
  - `logcat` 15,328 行 `FATAL_COUNT=0`，设备零残留。
