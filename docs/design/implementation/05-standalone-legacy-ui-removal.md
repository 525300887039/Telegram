# 阶段 5 架构实施方案：彻底物理剥离原版旧 Java UI（Expressive Standalone）

> 历史方案。旧 Java UI 已在 `release/v2.0.0-standalone` 移除。 [当前基线](../README.md) · [阶段索引](README.md)

- **前置基线**：`edc1f8bd4`（`release/v1.0.0-expressive`），Expressive UI 已完成全量日常聊天、大屏三栏、深度路由与真账号 UAT。
- **目标**：将本仓库演进为**完全独立的纯 Compose Material 3 Expressive 客户端**，物理删除 `TMessagesProj/src/main/java/org/telegram/ui/` 下的原版旧 Java UI（含 `LaunchActivity`、`MainTabsActivity`、`DialogsActivity`、`ChatActivity`、`LoginActivity` 等），仅保留底层 MTProto 协议栈（`org.telegram.tgnet` + C++ `libtmessages.so`）与数据/网络业务层（`org.telegram.messenger`）。

---

## 1. 现状依赖基线（实测数据）

| 维度 | 实测规模 | 说明 |
| --- | --- | --- |
| `org.telegram.ui` 源码 | **1,474 个 Java 文件** | 待物理剥离的全部原版旧 UI 与组件 |
| `org.telegram.messenger` 源码 | **366 个 Java 文件** | 保留的核心引擎（Controller / Storage / FileLoader / SendMessagesHelper） |
| `org.telegram.tgnet` 源码 | **40 个 Java 文件** | 保留的 MTProto 网络与 TL 序列化层 |
| `Expressive → org.telegram.ui` 依赖 | **仅 19 个类** | 1 个根宿主 + 10 个二级页 + 1 个登录页 + 1 个跳板 + 1 个常量 + 1 个通话助手 + 4 个壳接口 |
| `messenger → org.telegram.ui` 反向依赖 | **194 个唯一类** | 物理删旧 UI 前必须先斩断的耦合点（前 5：`LaunchActivity` 31 处、`Theme` 25 处、`BaseFragment` 17 处、`ChatActivity` 12 处、`AlertDialog` 11 处） |
| `AndroidManifest.xml` 旧 UI 入口 | **11 个 Activity / Service** | `LaunchActivity`、`CallsActivity`、`BubbleActivity`、`ShareActivity`、`ExternalActionActivity`、`PopupNotificationActivity`、Widget/VoIP/Story 等 |

---

## 2. 六阶段“绞杀者”演进路线（每阶段均可编译、可装机验收）

```mermaid
flowchart LR
    Base["release/v1.0.0-expressive\n(edc1f8bd4)"] --> PA["阶段 A：纯 Compose 宿主\nExpressiveActivity + 登录页 + 密码锁\n移除原版首页入口"]
    PA --> PB["阶段 B：替换剩余 10 个\n二级原版页 + 分享选人页\n(Expressive 对 ui 0 依赖)"]
    PB --> PC["阶段 C：切换 Manifest 与\n通知/外链/分享至 ExpressiveActivity"]
    PC --> PD["阶段 D：斩断 messenger -> ui\n194 处反向依赖\n(抽离 HostBridge + 清死分支)"]
    PD --> PE["阶段 E：分批物理删除\norg.telegram.ui 1,474 文件"]
    PE --> PF["阶段 F：孤立资源清理\n全链路真机验收 + v2.0.0-standalone"]
```

---

### 阶段 A：独立纯 Compose 宿主 + Expressive 登录流 + 密码锁（消除 `LaunchActivity` / `MainTabsActivity` / `LoginActivity`）
- **里程碑标签**：`milestone/expressive-standalone-host-auth`
- **交付项**：
  1. 新建 `ExpressiveActivity`（纯 `ComponentActivity`，无 `BaseFragment` / `INavigationLayout` 依赖），承接冷启、横竖屏自适应、系统返回键、权限申请、文件选择回调与外部 Intent 分发。
  2. 实现纯 Compose **Expressive 登录模块**（`ExpressiveAuth.kt`）：
     - 国家/区号选择 + 手机号输入 + `TL_auth_sendCode`；
     - 验证码输入（支持 App 内码 / 短信码 / 邮箱码）+ `TL_auth_signIn`；
     - 两步验证（SRP 2FA 密码校验 `TL_account_getPassword` + `TL_auth_checkPassword`）；
     - 扫码登录（`TL_auth_exportLoginToken` + 二维码渲染 + DC 迁移）；
     - 新账号注册与多账号添加；
     - 登录页内置代理入口（方便无直连环境首次登录）。
  3. 实现纯 Compose **应用密码锁与生物识别门禁**（`ExpressivePasscode.kt`），校验 `SharedConfig.checkPasscode`。
  4. 彻底移除所有「原版功能 / 原版 / 打开原版首页 / 默认使用 Expressive 界面」按钮与开关，清理所有“请在原版查看”文案。
- **验收标准**：未登录全新安装可在纯 Compose 登录页完成真实账号登录（含 2FA），登录后直达 Expressive 首页，全流程不触发 `MainTabsActivity` 与 `LoginActivity`。

---

### 阶段 B：替换剩余 10 个二级原版页与系统分享选人页
- **里程碑标签**：`milestone/expressive-zero-ui-imports`
- **交付项**：
  1. **新建与联系人**：Compose 版新建群组（`TL_messages_createChat`）、新建频道（`TL_channels_createChannel`）、添加联系人（`TL_contacts_importContacts`）。
  2. **系统设置 6 大子页**：
     - 代理设置（`SharedConfig.proxyList` 增删改、SOCKS5/MTProto 延迟测速、一键启用）；
     - 数据与存储（缓存目录体积统计与分类清理、自动下载开关）；
     - 通知与声音（全局私聊/群/频道开关与静音配置）；
     - 登录设备管理（`TL_account_getAuthorizations` / 踢出其他会话）；
     - 隐私与安全（密码锁设置、在线状态/手机号可见性、黑名单管理）；
     - 语言切换（`LocaleController` 实时切换）。
  3. **频道 Reaction 排行**：将 `ChannelReactionRankActivity` 迁入纯 Compose。
  4. **系统分享选人页**：Compose 版 `ExpressiveShareSheet` 承接 `ACTION_SEND` / `ACTION_SEND_MULTIPLE`，支持选会话 + 配文 + 发送。
  5. 替换 `ChatActivity.MODE_DEFAULT` 常量引用。
- **验收标准**：`TMessagesProj_App/src/main/java/org/telegram/ui/expressive/` 对 `org.telegram.ui.*`（非 `expressive`）的导入数为 **0**。

---

### 阶段 C：Manifest 与系统入口全面切换
- **里程碑标签**：`milestone/expressive-manifest-cutover`
- **交付项**：
  1. 将 `MAIN/LAUNCHER`、`t.me` / `tg://`、`ACTION_SEND`、`com.tmessages.openchat*` 等全部路由至 `ExpressiveActivity`。
  2. 修改 `NotificationsController` 通知 PendingIntent 指向 `ExpressiveActivity`。
  3. 移除 `Manifest` 中不再使用的旧 UI Activity/Service（`BubbleActivity`、`ShareActivity`、`ExternalActionActivity`、`PopupNotificationActivity`、Widget Config、Story Upload Service 等）。
- **验收标准**：通知点击、`t.me` 外链、系统分享、冷启动全链路直接由 `ExpressiveActivity` 承载。

---

### 阶段 D：斩断 `org.telegram.messenger → org.telegram.ui` 的 194 处反向依赖
- **里程碑标签**：`milestone/expressive-messenger-decoupled`
- **策略（按耦合类型分治）**：
  1. **引入精简宿主桥接口 `ExpressiveHostBridge`**（替代 31 处 `LaunchActivity` 静态引用）：提供当前 `Activity` / 前台状态 / Toast 提示 / 账号切换通知 / 链接打开回调。
  2. **抽离必须保留的纯工具/数据结构到 `org.telegram.messenger`**（~20 个轻量类）：`ForegroundDetector`、`ReplyQuote`、文本 Span（`TypefaceSpan` / `TextStyleSpan` / `URLSpan*`）、极简 `ThemePalette`（替代 25 处 `Theme` 常量调用）。
  3. **清理只为旧 UI 服务的死分支**：摘除 `messenger` 中对 `BulletinFactory`、`AlertsCreator`、`PremiumPreviewFragment`、`EditWidgetActivity`、`StoriesController`、`StarsController`、`ChatMessageCell` 等旧 UI 弹窗/渲染器的耦合调用。
- **验收标准**：`Select-String TMessagesProj/src/main/java/org/telegram/messenger/*.java '^import org\.telegram\.ui\.'` 结果为 **0**（VoIP 若保留则单独隔离）。

---

### 阶段 E：分批物理删除 `TMessagesProj/src/main/java/org/telegram/ui/`（1,474 个文件）
- **里程碑标签**：`milestone/expressive-legacy-ui-deleted`
- **删除顺序（从叶目录到根目录，每批编译验绿）**：
  1. `Stories/`、`Stars/`、`Business/`、`Bots/`、`Gifts/`、`Charts/`、`Statistic/`
  2. `Components/`、`Cells/`、`Adapters/`、`ActionBar/`
  3. 顶层旧 `*Activity.java`（含 `LoginActivity`、`ChatActivity`、`DialogsActivity`、`MainTabsActivity`、`SettingsActivity`、`ProfileActivity`、`LaunchActivity` 等）
- **验收标准**：`TMessagesProj/src/main/java/org/telegram/ui/` 彻底清空（或仅留精简 VoIP），`assembleAfatRelease` + `androidTest` 编译全绿。

---

### 阶段 F：废弃资源清理与 `release/v2.0.0-standalone` 封板
- **里程碑标签**：`release/v2.0.0-standalone`
- **交付项**：
  1. 清理仅被旧 Java UI 引用的 `res/layout`、`res/drawable`、`res/raw`（Lottie/图标）、多余 ProGuard 规则。
  2. 复测 APK 体积对比（较 `76.19 MB` 基线大幅下降）、冷启动耗时、内存占用。
  3. 平板真机全新登录 + 全套读写/外链/通知/分享/锁屏端到端 UAT 验收并打标推送。
