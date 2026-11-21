# Material 3 Expressive 视觉与交互精修（路线 B）

状态：debug 视觉系统、矢量图标、本地头像与会话元信息、气泡/媒体卡/输入栏/查看器升级、构建、签名、release 依赖隔离及 API 35 全套隔离回归完成。基线提交：`68dec8ca1`（tag `milestone/expressive-launcher-permissions`）。

## 升级内容

- **统一设计系统（`TMessagesProj_App/src/debug/java/org/telegram/debug/ExpressiveDesign.kt`）**：
  - 接入 Android 12+（API 31+）Material You 动态取色（`dynamicLightColorScheme` / `dynamicDarkColorScheme`），低版本自动回退至对齐 HTML v0.5 原型的 M3 Expressive 浅/深色调色板、圆角体系与中文阅读排版层级。
  - 新增零外部依赖的纯 Compose 矢量图标集 `ExpressiveIcons`（会话、联系人、设置、搜索、关闭、发送、回复、图片、视频、文件、收藏、频道、置顶、静音、刷新、下载、播放、暂停等），替换原先 `●`/`○` 文本占位符。
  - 新增 `ExpressiveAvatar`：异步读取本机已缓存头像（不发起任何网络下载），缺失时按会话类型展示语义形状（个人圆形、群组圆角矩形、频道不对称有机形、收藏消息书签徽标），并标记为装饰性语义以优化无障碍朗读。
- **真实会话列表增强（`ReadOnlyDialogs.kt`）**：
  - 在只读零网络前提下补充读取本机最后一条消息摘要（复用安全掩码，保护限时/剧透/受限消息）、格式化时间（`HH:mm` / `昨天` / `M月d日`）、置顶与静音状态、会话类型及本机缓存头像；保留 `DialogRow` 默认参数兼容所有既有测试。
  - 单账号登录时自动隐藏冗余“账号 1”切换条，多账号时展示 Expressive 账号切换 Chip；搜索框升级为胶囊形（含搜索图标与清除按钮），支持按名称和摘要检索，优化空态视觉。
- **壳层、聊天气泡、媒体卡、输入栏与查看器**：
  - `ExpressiveDebugFragment.kt`：升级底部 `NavigationBar` 图标、`TopAppBar` 迷你头像与清爽副标题（桌面首页模式隐藏调试文案），演示页同步采用同一套 Expressive 视觉组件。
  - `CachedChat.kt` / `CachedMessageContent.kt`：聊天区采用 `surfaceContainer` 托底，消息气泡采用不对称 Expressive 圆角（发出 `primaryContainer`、收到 `surface`、系统服务消息居中胶囊），引用回复加入主色竖条，图片裁剪圆角、文档/音视频卡片结构化展示，底部输入区收敛为圆角顶部托盘。
  - `ChatBusiness.kt` / `ChatAttachments.kt` / `ChatTransfers.kt` / `ChatPermissions.kt` / `LocalMediaViewer.kt`：统一圆角按钮、主发送 CTA 按钮、附件预览卡片、传输进度条卡片、权限加载提示条与全屏查看器顶部/底部控制条。

## 产物与验证

- **增量构建**：`:TMessagesProj_App:assembleAfatDebug`（37s，90 tasks：15 executed / 75 up-to-date）与 `:TMessagesProj_App:assembleAfatDebugAndroidTest` 均通过；无共享生产 Java 修改，无新增 Gradle 依赖。
- **release 依赖检查**：`:TMessagesProj_App:dependencies --configuration afatReleaseRuntimeClasspath` 报告成功，`androidx.compose` 与 `FAILED` 命中数为 `0`（未执行完整 release 构建）。
- **APK 身份与签名**：
  - 主 APK：`TMessagesProj_App/build/outputs/apk/afat/debug/app.apk`（副本 `app-expressive-ui-polish.apk`），SHA256 `d8c290dc5570f5a252d70ece9a3103d4a32afc77c997d2c6eac0c3d9db935e12`，v1/v2 签名验证通过。
  - 测试 APK：`TMessagesProj_App-afat-debug-androidTest.apk`，SHA256 `81bff5b1abbfa23f3f60052bab4598c7cd68ee5f83467c96123b094a61335b82`。
- **API 35 隔离回归（临时无登录 AVD，412×892 / density 160，未触动用户原有 AVD 与 MuMu）**：
  - 默认只读列表 fixture 检查：通过（`readonly-fixture-result.txt`）。
  - `check-cached-chat.mjs` 全部 8 阶段（`navigation,permissions,fixture,restore,history,business,transfers,transfer-restore`，含本地视频播放）：全部通过。
  - `check-expressive-layout.mjs` 200% 字号 LTR 与 RTL 布局及键盘避让：全部通过。
  - `check-readonly-dialogs.mjs` 未登录空态与隔离检查：通过。
  - 进程 `AndroidRuntime` 错误日志为 `0`；人工复核了浅色/深色聊天、列表、富文本气泡、发送确认、媒体预览、上传进度及 200% 字号截图，证据位于 `docs/design/evidence/telegram-ui-polish/api35/`。

## 边界说明

- 本轮仅升级 UI 呈现与本机已有元信息读取，不新增云端历史拉取或消息编辑/删除/转发业务。
- 已通过 `adb install -r` 覆盖安装至已登录的 MuMu 实例 0（`127.0.0.1:16384`，保留账号与数据），设备 `base.apk` 与本地构建 SHA256 一致，`MAIN/LAUNCHER` 冷启动耗时 2196ms，`AndroidRuntime` 日志中 Telegram 错误为 0；未执行真实发送或主动媒体下载。
- 尚未在真机验收；API 21 本轮未单独重跑（共享代码与 minSdk21 约束未变，API 21 视频播放仍为既有模拟器阻塞）。
