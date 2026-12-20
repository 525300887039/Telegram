# TG Expressive 日常可用性盘点与迭代计划

2026-12-20 盘点基线 · 第一阶段候选提交 `28bef2b513e7783af36b7249430e5cfea9976d47` · Telegram Android 客户端 13.4.4（74079）

**建议先用它读频道、试用普通聊天，重要通知保留一个可靠的接收端。** 第一阶段已经完成草稿、分享、评论确认和本机交接保护，并在未登录隔离设备上完成复验。作为唯一主力客户端之前，仍需用获授权的收件端及第二台设备核对真实送达、跨设备草稿和后台通知。

这里按中文用户日常在手机和平板之间切换、处理私聊、群组和频道的场景排序。若日常工作依赖通话，来电与蓝牙验收应与收发验收一起进行。文中的优先级和试用门槛是本轮建议，历史验收只适用于其标明的版本。

## 1. 当前能用到什么程度

| 使用方式 | 建议 | 主要依据与限制 |
| --- | --- | --- |
| 看频道、翻历史、从搜索或引用回到原文 | 优先试用 | 已有首条未读、历史补页、位置恢复和图片查看器。聊天内云端搜索只取首批结果，评论区返回原消息的能力较少 |
| 私聊、群聊、收藏消息、照片与语音 | 用可核对结果的会话试用 | 有发送状态、取消和失败重试。真实断网重连、相册部分成功和跨端草稿尚缺接收端记录 |
| 从系统分享、通知快捷回复、频道发评论 | 优先修复 | 这些入口与聊天输入框的草稿保护、附件检查和发送确认存在差异 |
| 依赖锁屏通知、多账号提醒、通话 | 暂时保留备用客户端 | 设备权限、FCM 令牌、账号注册和真实投递是四件事。现有测试没有覆盖从服务端发出到接听或回复的全过程 |
| 私密聊天、限时内容 | 先明确本机数据保留规则 | 发送后的本机提交副本有独立生命周期。清理媒体缓存、删除聊天消息和清理副本是不同操作 |
| 对外分发 | 暂缓 | 当前包用示例证书，应用标签仍为 `Telegram`。独立品牌、更新兼容性、API 与推送配置、远程构建和设备验收要单独完成 |

### 现在试用时，哪些设置最有用

- 在[设置 → 聊天与媒体体验](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettings.kt#L247)可以调整三个[默认值](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressivePreferences.kt#L14)。发送前二次确认默认关闭，自动标为已读、自动下载可见媒体与头像默认开启。常切号时可开启发送确认，公开评论仍需自己核对身份与帖子，见 A4。
- 普通消息按[可见停留 300 毫秒](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatReadPosition.kt#L18)推进已读位置，提及和回应另有[600 毫秒规则](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatSeenContent.kt#L14)。关闭自动已读后，仍可手动标记。打开聊天时[移除系统通知](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt#L134)是另一项行为。
- 发送结果不明时先核对聊天记录与另一端。聊天工具中的“提交副本”只能帮助找回文字和附件名称，无法证明发送成功。对明确标为失败的消息，优先从原消息重试。

## 2. 版本、构建和设备证据

| 层次 | 截至盘点日能确认的结果 |
| --- | --- |
| 本地代码 | 盘点基线为 `7a374a931`。第一阶段候选提交为 `28bef2b513e7783af36b7249430e5cfea9976d47`，新增消息交接、草稿恢复、分享保护和对应测试。Expressive 主界面有 89 个 Kotlin 文件 |
| 远端仓库 | [分支列表](https://github.com/525300887039/Telegram/branches)未见本地修复分支。`release/v2.2.0-standalone` 指向合并 13.4.4 之前的 `ed2ae15ae`。按本地提交查询到 0 次 Actions 运行。[最近一次成功运行](https://github.com/525300887039/Telegram/actions/runs/47981039921)是 `c8f58e1e7` 的 Debug 检查，Release 作业跳过 |
| 上游 | 本地 `upstream/master` 在 `7606ec2c4`。在线核对[上游 13.4.6](https://github.com/TelegramMessenger/Telegram-Android/commit/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7)为 `4a0740dc2`（7421），中间还有 13.4.5。差异触及 `MessageObject`、`MessagesController`、`SendMessagesHelper`，建议单独验证合并 |
| 应用架构 | Debug 和 Release 都走 [ExpressiveActivity](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt) 和 Compose Material 3 Expressive，复用 Telegram 核心、SQLite、媒体与通话服务。主导航为消息、联系人、设置。旧 Java UI 已移除。最低 API 23，目标与编译 SDK 36 |
| 第一阶段本机验证 | Windows、JDK 17、Gradle 9.9.2。arm64、afat 各强制重跑 23 个 JVM 测试类，271/271 通过，失败、错误、跳过均为 0。Debug、AndroidTest 和双 Release 构建及静态检查成功。候选包 revision 为 `28bef2b5`，证据见[第一阶段复验记录](evidence/telegram-tablet-tb321fu/13.4.4-phase1-28bef2b.md) |
| 第一阶段未做 | 没有操作真实账号。真实服务器送达、跨设备草稿、锁屏推送、系统回收时序、实际付费行为、通话和连续七天稳定性仍待第二阶段。设备结果来自未登录隔离环境 |

### 当前 Release 产物

两包内的 Git revision 均为 `7a374a9316465a4659233ff890ed81f696f2dbfd`。包名均为 `org.telegram.messenger`。Beta 及其测试包分别为 `org.telegram.messenger.beta` 和 `org.telegram.messenger.beta.test`。

| 变体 | 体积 / 仓库预算 | R8 缺失符号 | DEX 最大寄存器数 / 仓库阈值 | SHA-256 |
| --- | --- | ---: | ---: | --- |
| arm64 | 23.69 / 38 MiB | 0 | 222 / 255 | `5cd2b5d8dadf170d1c16da63cdf205f2990091ec53ece4dcbf5441afe16aad51` |
| afat | 58.13 / 65 MiB | 0 | 222 / 255 | `40342702227fd7502bb6759bfdb637f639aeef7c3002fa8ffd0721d2387a1fb2` |

- [R8 检查](check-r8-cross-module-symbols.mjs)每个变体涉及 1,450 个 Expressive class、640 个核心类、1,939 个成员引用和 3 个反射桥接签名。[DEX 检查](check-dex-registers.mjs)每包扫描 52,787 个方法，最大方法位于 `CachedChatKt`。
- 两个 Release 均通过 v1/v2 验签和 `zipalign -c -P 16 4`。逐个核对 20 个原生库实例，64 位库的 ELF LOAD 段均为 16 KiB 对齐。afat 中 32 位 ARM 和 x86 的 `liblanguage_id_l2c_jni.so` 为 4 KiB。尚无本版在 16 KiB 页设备上的运行结论。
- Release 证书与[仓库示例证书](evidence/telegram-tablet-tb321fu/13.4.4-d4185c7dd.md)一致。构建仍提示核心库应用了 Google Services 插件、Jetifier 等配置弃用。需单独检查推送配置，构建警告本身无法判断推送是否可用。

### 哪些历史结果仍有参考价值

| 版本与环境 | 已有证据 | 还不能据此判断的事情 |
| --- | --- | --- |
| [`b1609d16b` 平板 Release](evidence/telegram-tablet-tb321fu/13.4.4-b1609d16b.md) | TB321FU、API 36，已登录只看列表和设置。3 次冷启动中位数 243 ms，横屏列表 2,160 帧中 20 帧卡顿，P95 为 6–8 ms，卡顿率 0.93%。当时通知权限未授予 | 当前提交的聊天滚动、中文打字、长时间内存和耗电、实际提醒 |
| [`d4185c7dd` 平板 Beta](evidence/telegram-tablet-tb321fu/13.4.4-d4185c7dd.md) | 未登录横竖屏各 13/13，另做 180 轮本地播放释放。临时库覆盖迁移和索引中断，群组邀请走到接听命令解析 | 新版实机结果、真实大库升级、播放器数小时稳定性、实际入会 |
| [12 月 15 日起的 MuMu 记录](implementation/10-daily-driver-audit-fixes-and-completeness.md#L447) | 有官方公开频道只读浏览、外链、播放及部分隔离检查记录。模拟器键盘和音频时钟有限制 | 12 月 17 日最后一批代码完整通过全部套件、第三方拼音输入、真机蓝牙和系统推送 |
| 当前 [测试入口](../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ReadOnlyDialogsCheck.kt#L72) | 常规 13 套外另有 `stability`、`reliability` 和 [`fixes`](../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/AuditFixesCheck.kt#L68)。第一阶段候选包上的 `reliability`、`transfers`、`transfer-restore`、`business` 和 54 个 `fixes` 分项均已通过 | 这些结果属于未登录隔离环境。真实服务器、跨设备和后台行为仍未验证 |

## 3. 全量功能盘点

沿用[原设计的 F01–F16 范围](expressive-redesign-plan.md#L84)。下表列的是当前独立界面能找到的能力及限制。底层有协议类、卡片能显示摘要、界面能提交、另一端实际生效，分别需要不同证据。

| 模块 | 已接入的常用能力 | 主要缺口或下一项实测 |
| --- | --- | --- |
| F01 登录与账号 | 手机号、验证码、扫码、两步验证与找回、多账号切换、设备会话和新登录确认 | [闪呼与首次绑定登录邮箱](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveAuth.kt#L114)有明确限制。需测代理切换、长时间停留、重登录后旧通知失效 |
| F02 会话组织 | 收藏消息、未读筛选、归档、文件夹与排序、多选、置顶、静音、草稿摘要、按账号和文件夹保存位置 | [首页本机搜索](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ReadOnlyDialogs.kt#L879)过滤当前列表，云端至少两字符。单个汉字和离线查旧会话容易漏结果 |
| F03 消息与输入 | 连续输入、格式、引用、编辑、删除、多选转发、回应、投票、静音及定时发送、失败重试 | 输入框提交与其他发送入口的草稿保护不同。相册失败项逐条重试，可能失去原有分组。需核对另一端收到的数量、顺序和归属 |
| F04 媒体与文件 | [最多 10 项相册](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAttachments.kt#L142)、拍照录像、文件、长图、GIF、贴纸、录音试听、连续播放、原图缩放、流播放、传输进度与取消 | 相机在外部时进程被回收、低磁盘空间、缓存清理与上传并发、听筒切换需实机。收到位置或联系人后可操作，系统直接分享 vCard 仍不支持 |
| F05 联系人与资料 | 联系人搜索和添加、编辑资料、共同群组、共享媒体分页、屏蔽与解除、从名字或名片进入资料 | 同名联系人辨别、拒绝权限后的恢复、旧链接和未缓存用户、举报入口完整性仍需检查 |
| F06 群组与话题 | 建群、邀请与审批、成员搜索和权限、慢速模式、话题切换与管理、提及和回应逐条跳转 | [未读话题处理](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ForumTopicCounts.kt#L36)依赖已加载话题。需测试超过一页、全部消息视图、多端已读和角色变化 |
| F07 频道与评论 | 加入与退出、阅读、发布、置顶摘要、浏览数、评论和讨论组、回应与投票更新 | 频道评论未继承发送确认，评论内引用跳转与主聊天不一致。[频道私信发送](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt#L290)尚不支持 |
| F08 搜索与定位 | 全局联系人、消息、媒体、链接，云端消息分页。聊天内搜索、来源定位、引用跳转、从资料返回 | 聊天内云端只查一页 50 条，全部置顶只查一页 100 条。补分页、日期和发送人筛选，避免过期请求把用户带走 |
| F09 通话 | [私聊语音与视频](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveCallOverlay.kt#L197)、来电浮层、音频路由、群组邀请接听命令 | 发起呼叫限私聊。未实测来电、锁屏接听、权限拒绝、蓝牙切换、断线恢复、会议入会 |
| F10 Stories | [消息内故事摘要](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedMessageContent.kt#L751)及部分底层推送处理 | 未找到完整浏览、发布、回复、隐私和归档流程 |
| F11 Bot 与 Mini Apps | 命令、键盘、回调、行内结果、链接授权等 | 行内查询可能覆盖原草稿。[游戏、购买、部分联系信息及网页按钮](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBotKeyboards.kt#L83)受限，Bot 话题发送和完整 Mini Apps 体验缺失 |
| F12 设置与个性化 | 主题、动态取色、字号、气泡、通知、代理、自动下载、缓存清理、语言包、手机与平板布局 | 中英文 Expressive 资源各 59 项，仍有直接写在界面中的中文。需复测中文输入、200% 字号、RTL、TalkBack 与窄屏，区分通知权限和投递能力 |
| F13 隐私与安全 | 应用锁、生物识别、登录会话、隐私例外、黑名单、私密聊天与自毁计时 | 提交副本保留范围和删除语义要收紧。需核对锁屏通知、切号、密聊双端删除和计时到期后的本机内容 |
| F14 Premium、Stars、礼物与商业功能 | 识别部分付费内容、账单及会员限制，依据账号调整附件上限 | [付费消息确认](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt#L306)与付费转发未接入，未找到完整购买、礼物、商业管理流程 |
| F15 分支扩展 | [频道回应排行](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveReactionRank.kt)、未读与日期范围、原文定位、下载与本地归档等选项 | 复核统计范围、空结果、过期原文和扩展设置的隐私说明。扩展功能独立于消息可靠性验收 |
| F16 系统入口 | 通知定位、快捷回复、标已读、系统分享、多目标、邀请、用户名、帖子、贴纸与代理链接 | 分享过程缺少逐目标结果和话题选择。需核对冷启动、后台回收、锁定、多账号、多次点击和过期操作 |

### 最近 33 个提交改变了什么

- **12 月 15–16 日早期修复**覆盖退群与取消订阅、禁言、密聊删除、新设备提醒、管理员权限、外链、机器人键盘、视频续播、黑名单分页、中文系统语言包提示。详见[第 10 份记录的复查章节](implementation/10-daily-driver-audit-fixes-and-completeness.md#L447)。
- **12 月 16 日**重点改善从首条未读开始阅读、历史缺口补齐、发送期间继续输入、草稿合并、回应与动图、图片查看、会话返回、录音恢复、失败消息重试和通知回复保留。见[第一、二批记录](implementation/10-daily-driver-audit-fixes-and-completeness.md#L526)。
- **12 月 17 日**改善长截图、GIF、分享目标搜索、置顶内容、来源跳转、浏览与投票计数、耳机断开。见[第三批记录](implementation/10-daily-driver-audit-fixes-and-completeness.md#L576)。
- **第三批记录之后还有 7 个提交**。`b308da50f` 最近表情、`be533228f` 位置与联系人操作、`c686fb967` 清缓存后重载、`8421ec1e7` 邀请入群后列表刷新、`0ffc95c12` 返回阅读位置、`56641c319` 补齐未加载的回复原文，`7a374a931` 增加[单测](../../TMessagesProj_App/src/test/java/org/telegram/ui/expressive/ExpressiveRepliesAndReturnsTest.kt)和[设备检查](../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/RepliesAndReturnsCheck.kt)。

## 4. 最值得先修的日常问题

以下将证据分为 **JVM 复现**、**代码可确认** 和 **待实测**。JVM 复现只指实际运行过的导航或数据处理逻辑。代码可确认指入口和分支可从源码核对。用户最终收到几条、哪台设备显示了什么，仍需在获授权的会话上核实。

### P0 · 防止丢内容、误发和重复发送

| 编号 | 场景与证据 | 推荐改动及完成条件 |
| --- | --- | --- |
| A1 | **写到一半，通知回复或系统分享后草稿可能被清。** [通知回复](../../TMessagesProj/src/main/java/org/telegram/messenger/WearReplyReceiver.java#L100)、[外部分享纯文本](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveShareSheet.kt#L291)、[转发附言](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageActions.kt#L538)没有传保留草稿标记。[发送器](../../TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java#L4139)据此设置[请求及本地清理](../../TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java#L5105)。JVM 分别核对了参数和[合并逻辑](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt#L243) | 明确只有发送当前匹配的输入框草稿才能消费它。其他入口默认保留。测已有普通草稿、格式、回复、带附件、另一端刚修改、不同话题和发送失败。解锁后能找回通知回复，原文、原引用和其他话题不变 |
| A2 | **从相册分享失败仍能只发说明。** [文件准备](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveShareSheet.kt#L443)整批失败后列表为空，改说明会[清错误](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveShareSheet.kt#L509)，[发送条件](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveShareSheet.kt#L606)只要求有文件或非空文字。多个目标循环分发，后一个抛错时没有记录前面已提交的目标。代码可确认 | 原来带文件时，全部准备完成才允许提交，或明确选择只发文字。标出失败文件，允许重选。逐目标显示账号、会话和话题，复核媒体权限，区分已入队、失败和状态未知。第二个目标失败后只重试失败项，收件端每项恰好一份 |
| A3 | **完成分享再按返回，会再次出现刚才的分享。** [分享完成回调](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt#L1173)调用[回到或打开聊天](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveNavigation.kt#L138)，目标聊天原先不在返回栈时，分享页留在下面。双变体 JVM 复现 | 在提交被接管后移除对应分享页，保留原来的浏览位置。分别从首页、其他聊天和已打开的目标聊天进入，成功后返回均不再出现本次分享。部分失败保留待处理项。复现的是页面再次出现，未观察到自动重发 |
| A4 | **开了发送前二次确认，频道评论仍会走直接发送。** [普通聊天](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt#L266)传入偏好，[评论区](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChannelComments.kt#L196)只传自动已读等参数，确认参数[默认关闭](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt#L338)。代码可确认 | 让公共评论遵守同一设置。确认框写清发送账号、实际身份和对应帖子。开关打开时，发送按钮与键盘快捷键均需确认，取消保留原稿，没有发送请求。关闭时一次提交 |
| A5 | **Bot 行内查询和重新选附件会替换已有内容。** [当前会话](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt#L1639)直接改文本并清附件与格式，[跨会话](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt#L1008)直接换目标草稿文本。[选择文件或单独选视频](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAttachments.kt#L452)时已有相册可能被整个替换。代码可确认 | 有原稿时允许取消、保留原稿或明确替换。不能让新查询带上旧会话里无关的附件或回复。验收覆盖行内查询、普通键盘按钮、文件与相册互换、录音草稿和返回取消 |

**两组可重复的本机检查。** 用本次两组测试各自的 classpath，在仓库外运行临时 JVM 程序。输入仅为虚构会话和样本文本，未调用发送服务。建议把下列对照加入回归测试。

| 检查 | 操作 | 两个变体的实际结果 |
| --- | --- | --- |
| 分享返回 | 创建 `ExpressiveNavState`，从首页压入 `ShareSheet`，按完成回调调用 `popToChatOrOpen`，再 `pop` | 首页 → 分享 → 聊天 → 返回分享。若起初目标聊天已在栈内，返回到首页 |
| 草稿清理 | 按上述入口创建 `SendMessageParams`，代入生产代码的 `clearDraft` 判断。另用空 `NativeDraft` 调用 `ChatBusiness.newerDraft` | 参数满足清草稿条件。对已有文字、无附件且标为已同步的本机简单草稿，合并返回空文本。未同步且有文字的对照组保持原稿。未运行真实通知、发送器网络请求或跨端同步 |

### P0 · 送达、通知和私密聊天

#### A6　消息最终结果和本地副本

[提交检查](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt#L618)发现本机已有匹配的发送中或已发送记录后，就允许提交下一条。收件端何时收到仍需单独核对。记录未出现时有[核对提示](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatComposerParts.kt#L114)，[重试](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt#L489)会重新检查原消息。还需实测已接管但上传失败、进程被回收、重连晚到回执，以及相册部分成功后再次提交。建议在正文之外明确显示等待网络、上传、服务端确认、失败或待核对。只有确认失败的项才提供重试，状态未知先核对记录。

[草稿存储](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatDraftStore.kt#L184)在正常接管和手动保留时都复制整份草稿 JSON，可能包含下一条正在输入的文字。副本随登录身份保存，[七天清理](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatDraftStore.kt#L234)针对无引用附件文件。[副本窗口](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatComposerParts.kt#L212)会一次展示该会话全部副本。没有查到按消息删除、按期限清理文本或私密聊天豁免。建议优先排除私密和限时内容，保留恢复所需的最少记录，提供可见的清理入口。迁移时保护未决提交，不能直接清掉待发草稿。用合成数据验证删除、清历史、到期和退出登录后的实际保留范围。

**话题草稿还有一个需要双端核对的场景。** 在同一群的两个普通话题分别写一段文字，都不引用消息。[输入框同步](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt#L513)传入了话题 ID，[原生保存逻辑](../../TMessagesProj/src/main/java/org/telegram/messenger/MediaDataController.java#L7804)在本机按话题保存，但构造云端请求时没有看到在这种情况下设置话题目标的步骤。用另一端检查两份草稿能否独立出现，清空一个后另一个仍在。还没有确认服务器上的行为。

#### A7　通知投递、跳转和已读范围

[通知设置](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettingsAccountPrivacy.kt#L171)有 Google Play 服务且有设备令牌就显示已就绪，无 GMS 时直接说正在保活。[账号注册](../../TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java#L13812)另有结果，[保活启停](../../TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java#L364)也有自己的开关。建议分开展示系统权限、当前账号注册、保活设置、后台限制及未验证投递状态，避免误判。

- [通知标已读](../../TMessagesProj/src/main/java/org/telegram/messenger/AutoMessageHeardReceiver.java#L30)为消息传入 `maxId`，随后[按整个会话或话题清回应](../../TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java#L19198)。[通知快捷回复](../../TMessagesProj/src/main/java/org/telegram/messenger/WearReplyReceiver.java#L108)只在非话题分支显式标记消息已读。建议用旧通知、新回应、新消息和相邻话题做对照，核对本机及另一端。历史测试覆盖新消息保留，尚未证明新回应也保留。
- 锁定后的通知回复走[原生草稿](../../TMessagesProj/src/main/java/org/telegram/messenger/WearReplyReceiver.java#L118)，普通聊天可触发[云端草稿保存](../../TMessagesProj/src/main/java/org/telegram/messenger/MediaDataController.java#L7902)。现有[隔离用例](../../TMessagesProj_App/src/androidTest/java/org/telegram/messenger/PushStorageCheck.kt#L54)直接使用本机密聊草稿测试保留逻辑。另测普通会话已有带引用草稿、本机附件和待提交内容时的恢复，明确是否仅存本机。

#### A8　限制私密聊天的云端搜索入口

[历史加载](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatCloudHistory.kt#L118)为密聊跳过云端请求，但[搜索入口](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt#L1178)只依赖跳转回调，普通聊天宿主也给密聊传了该回调。[搜索请求](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAdvancedActions.kt#L154)没有对应的密聊判断。建议隐藏密聊的云端入口，在请求层再次限制，用替身断言搜索词不会发出。此处只核查代码，没有使用真实密聊测试。

### P1 · 每天会碰到的操作

| 优先顺序 | 问题 | 建议的验收场景 |
| --- | --- | --- |
| B1 查找与返回 | [聊天内搜索](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt#L1194)只在现有命中数组中移动，换词或关闭后旧请求仍可能执行首次跳转。[全部置顶](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatAdvancedActions.kt#L320)只取前 100 条。首页搜索与分享使用不同的本地查找范围 | 搜含 51 条以上命中的中文关键词，定位第 51 条，再看第 101 条置顶。换词、收起搜索和切换话题时，延迟结果不带走阅读位置。离线时能查到尚未滚到的旧会话 |
| B2 频道与群组 | 评论页没有传入主聊天的未缓存目标加载与跳转回调。[跨会话引用](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveRoot.kt#L330)碰到用户类型目标会优先打开资料。话题角标取决于已加载集合 | 从评论跳到未加载原文，再返回原评论。区分点人名和点原文。用两个话题和一个未加载话题测试已读、提及、回应、文件夹总数和另一端同步 |
| B3 断网与输入 | [缺少发送权限资料](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatPermissions.kt#L28)时可能等待 20 秒，再手动重试。[发送按钮](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatBusiness.kt#L1107)要等上一条交给核心，期间可以继续输入 | 断网冷开已缓存会话，能先写字，清楚区分等待连接、正在核对权限和确实无权发送。恢复网络后自动重查权限，不自动发出草稿。真机用拼音连续发 20 条，中途切屏、选词、插表情、改引用和旋转 |
| B4 媒体与存储 | [长宽比大于 10 的图片](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMediaSending.kt#L37)即便禁止文件也走原图文件判断，和历史说明有差异。[清缓存](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveSettingsNetworkStorage.kt#L591)会处理多个已登录账号的下载 | 在禁文件群对比普通截图、长图和超长图，发送前就提示实际格式或不可发原因。测试相机期间进程回收、上传时清缓存、空间不足后重试、拔耳机、蓝牙与贴耳听筒 |
| B5 长聊天与小屏 | [历史分页](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedHistory.kt#L539)逐步累加，刷新会重读已加载区间。聊天顶部同时存在搜索、拉取云端、刷新缓存等操作。当前提交没有长聊天性能数据 | 分别在加载 100、1,000、5,000 条后滚动并插入新消息，记录刷新耗时、帧时间、内存和位置偏移。给 360dp 手机、200% 字号、平板分屏和读屏各跑一遍回复、重试、搜索。根据数据决定是否限制内存窗口，把诊断动作放进更多菜单 |

### 高频交互的三处减负

1. **看消息时把空间让给正文。** [顶部工具](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt#L1037)常驻“本机缓存”“拉取云端”“刷新缓存”。建议正常联网时只留搜索、未读和与当前会话有关的操作，出现缺口时就在对应位置提示重试。对比同一台手机上首屏能完整读到的消息数。
2. **回复时少找一次按钮。** [消息底部](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatMessageParts.kt#L151)反复出现“回复到草稿”和“操作”。建议把文案简化为“回复”，增加滑动回复，保留可点入口、长按多选和读屏操作。点回复后焦点进入输入框，取消引用保留正在写的文字。
3. **发出前先认清收件人。** 分享页固定显示当前账号、已选会话和话题。确认框优先展示人名、群名、帖子和实际发言身份，降低[内部编号](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatComposerParts.kt#L286)的视觉优先级。用两个同名会话分别测手机单栏和平板双栏。

## 5. 推荐执行顺序

以下保留盘点时的建议。后续以[五阶段实施计划](implementation/11-daily-driver-roadmap.md)为准，第一阶段同时处理提交副本保留和密聊隔离。

建议把下一个版本的目标定为 **连续一周处理日常聊天，关键消息能确认送达，失败后能安全恢复**。先固定当前代码和测试数据。每批都留下可复现的失败用例、修复和同版本复验结果。

| 批次 | 工作与先后关系 | 交付或退出条件 |
| --- | --- | --- |
| 第 1 批，先保护输入和发送意图 | 先补 A1–A5 和 A8 的反例，再改入口。第一项做“已有草稿 → 从通知或系统发其他内容 → 回到聊天”。同时给 [CI](../../.github/workflows/build.yml) 的 Release 作业加双包 DEX 检查，把包体超限从警告改为失败 | 每个问题都能用合成数据验证。取消或准备失败的发送请求为零，草稿及附件原样保留，完成的分享不再回到待发界面。双变体单测和打包通过 |
| 第 2 批，核对真实收发与通知 | A6–A7。未登录 Beta 按[设备流程](telegram-device-testing.md)在修复后的同一提交上横竖屏各跑常规 13 套及 `fixes`，另跑 `stability`。准备获授权的专用测试账号、收件端和同账号第二设备，验证下表 | 双端比对收发、草稿、账号与话题。把服务端已确认、明确失败和结果未知分开记录。关键用例未跑时保留待验状态 |
| 第 3 批，改善阅读与媒体 | 按 B1–B5 排序，先完成搜索分页、正确跳转和重连，再测中文输入、拍摄、播放与缓存。依赖通话的用户把来电验收提到第 2 批 | 手机上能单手完成未读回复、旧消息定位、媒体发送与失败恢复。平板切换窗口不丢位置。记录长聊天和媒体页的独立性能数据 |
| 第 4 批，持续试用和上游同步 | 用候选版试用 7 天。另开集成分支验证 13.4.5/13.4.6，逐项复核发送、已读、通知、数据库和媒体改动。涉及这些路径的合并要重跑对应验收 | 有可追溯的源码版本、包哈希、设备环境、失败记录和使用结论。按个人主力、通话、公开分发分别决定是否通过 |
| 后续功能 | 按实际依赖补翻译、日期与发送人筛选、下载管理、听筒体验等。完整 Stories、Mini Apps、付费和商业界面、Figma 原生交付单列 | 按实际使用频率调整。如果支付、频道私信或小程序是刚需，继续保留支持这些操作的客户端 |

### 主力候选版验收清单

主力账号沿用[只读约束](telegram-device-testing.md)，不打开未读会话。自动化只跑未登录的隔离包。真实写入与通话仅在明确获授权的测试账号和会话中人工核对。跨版本升级先取得账号主人同意。仅保存脱敏结果。

| 测试任务 | 需要观察的结果 |
| --- | --- |
| 私聊、收藏、群话题和频道评论各发一次，随后编辑、回复、撤销 | 收件端或同账号另一端显示正确的身份、位置、引用、内容与次数。取消确认时没有消息出现 |
| 断网前后连发，切换网络、切到后台、系统回收进程后再进 | 每项有清楚的最终结果。恢复时不重发已接管项，不用猜测是否再点一次。下一条输入不丢 |
| 相册混合照片、GIF、长图、视频和说明，制造单项失败。系统分享给两个目标，第二个不允许某一类型 | 已成功项收到一次，明确失败项可单独恢复，说明不丢、不单独误发。收件端核对顺序、质量、分组和数量 |
| 同一账号两端同时改草稿，一端再从通知回复或分享链接 | 旧草稿不覆盖新稿，冲突可恢复。无回复对象的两个论坛话题也分别验证，不把一条话题草稿写到另一处 |
| 两账号、两话题，在前台、后台、息屏 5 分钟、息屏 30 分钟和系统回收后分别发消息 | 记录预期提醒数、实际提醒数、延迟、重复数、点开位置及未读数。区分静音、权限关闭、无 GMS 和省电限制。系统回收与用户强制停止分开记录 |
| 旧通知标已读、旧通知回复、锁定后回复、登出后同槽位重新登录 | 只处理正确账号和原范围。后到消息与回应、相邻话题不被清除。锁定时不直接发出，解锁后能找到内容，旧登录动作失效 |
| 深翻频道后搜索、看图、看评论、看资料、返回，再清缓存重开 | 返回到刚读的消息和相对位置。失效目标有说明。弱网能重试，清掉的图可以重下，保留类别仍可打开 |
| 中文输入、外部相机、语音取消重录、短视频、蓝牙、真实来电和群组邀请 | 无错发、丢输入、录音丢失、重复导入或意外外放。通话需实际接通、双向听见、可挂断，后台摄像头行为符合预期 |
| 长时间使用、窄屏和大字号 | 记录崩溃、ANR、帧时间、内存、后台耗电和本机副本增长。列表沿用 P90 ≤ 16.6 ms、P95 ≤ 22 ms、卡顿率 < 5%。聊天页和媒体页单独建立基线 |

**建议的主力门槛**是在上述必测场景和 7 天试用内，错账号、错会话、非预期发送、重复送达、不可恢复的草稿丢失、无提示漏附件均为 0。逐条核对预期收到的提醒，不能有未解释的漏报。记录每种环境的样本数和延迟，区分通道未配置、系统拦截、应用错误和未测。存在可复现的崩溃、ANR 或无法恢复的待发状态时继续保留备用客户端。版本变更后复测受影响路径。

**公开分发独立验收。** 在受控环境准备专用签名、明确非官方的名称与图标、合适的应用 ID 和升级路径，核准 Telegram API 与 Firebase 配置、隐私行为、许可及源码发布。当前 `org.telegram.messenger` 与正式客户端同包名，换签名会影响覆盖安装。先用隔离环境验证迁移，避免以卸载主力端解决签名冲突。详见[仓库说明](../../README.md)和[设备流程](telegram-device-testing.md)。
