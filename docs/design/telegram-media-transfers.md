# 媒体选择、发送与下载

状态：debug 实现、构建和隔离验证完成。API21/API36 新媒体收发检查通过；API21 既有视频播放仍明确标为阻塞，真实网络收发未验证。承接用户“1、2 先不做，先做3”；本轮不做真机项目或新增布局矩阵。上一阶段 APK/证据保留在 [本机媒体与文字业务](telegram-media-business.md)。

## 行为与范围

- 真实聊天新增“选择图片 / 视频 / 文件”。使用 Android `ACTION_OPEN_DOCUMENT`，每次选择一个附件，可连续提交多个；不请求相册全库或存储权限、不启动摄像头。取消选择不改变草稿。系统选择器请求本地文件；提供器可能自行访问云端，应用仅复制其授权内容流。
- 文件流在 IO 线程复制至本应用 files 目录，按账号槽位、用户、登录时期、会话、话题隔离。只接受 `content:` URI，类型匹配、文件非空、复制大小和最终大小均检查。当前每文件小于 Telegram 普通账号上限 2000 MiB；高级账号 4 GB、大文件优化和批量相册发送未接入。
- 选择后打开已有本机查看器预览，可返回、移除或重新选择。图片以 Telegram 原生照片路径压缩，视频以原文件构造视频属性，普通文件保留名称/MIME 并设置原生 `forceDocument`。不做视频剪辑、转码或封面编辑；不支持的本机视频可以从“文件”入口发送。普通文档预览仅显示文件信息。
- 原有文字框成为媒体说明，媒体说明最多 1024 UTF-16 字符，超过限制保留原文并拒绝提交。点击“发送附件…”后再次展示收件账号/会话/发送身份、附件信息、说明和回复，只有“确认发送”调用真实发送器。
- 复用上一阶段提交锁：先把附件路径、名称、类型、长度、说明、回复和 submission token 确认落盘，再交给 `SendMessagesHelper.sendMessage`。旧文字草稿兼容读取。明确交接前失败可编辑；不确定交接不自动重发。已提交副本保留附件信息，写新草稿后不携带旧附件。本页面不主动删除当前登录时期的导入文件（包括移除或替换的副本），退出时清理；原生发送成功后可能将交接文件移至 Telegram 缓存。提交副本保留的是附件信息，成功后的媒体以消息卡片为准；用户原文件不被修改。
- 发送前和异步回复/媒体准备结束后复核账号登录时期、锁定状态、全局当前账号、权限、原生草稿快照和发送身份。分别检查图片、视频、文件权限；原生草稿冲突仍保留双方，不自动覆盖。既有付费、慢速模式、关闭话题等限制沿用原提示。
- 正在上传的本页面消息显示账号通知提供的进度，未知进度显示等待，不把 100% 上传当成服务器发送成功。“取消本次发送”先确认，再调用原生 `cancelSendingMessage`，停止上传并移除待发消息；本机提交副本保留。已经交给服务器的消息可能取消不了，需以刷新后的消息状态为准。
- 失败消息沿用“重试原消息”，重读当前缓存、检查权限与原生发送队列，使用原 ID/random ID；不会新建一份相同附件。
- 未缓存消息媒体新增显式“下载 / 重试下载”、进度和“取消下载”。照片选最大可用尺寸，已有缩略图不会冒充原尺寸已下载；文件由指定账号 `FileLoader` 管理。开始前重读同一会话/话题中的消息，保护内容、限时/剧透占位、缺失来源不出现下载入口。下载不标记已读/已听，取消使用原生下载取消语义，随后可重新下载。
- 文件加载通知刷新已有缓存卡片，完成后可从原查看器打开。原 viewer 不发网络请求。上传/下载继续由 Telegram 原生队列持有，关闭此页面不会擅自取消；回到页面可接收后续进度。所有新增实现仅 debug/androidTest，无新依赖、无共享生产 Java 修改。

## 验证方式

`MediaTransferCheck.kt` 在未登录模拟器运行；真实系统 FileProvider 内容流、图片/视频/文件复制及真实媒体 `SendMessageParams` 构造，传输与发送由计数回调替代。导入副本使用 ContextWrapper 的独立 files 根，与生产账号附件清理完全隔离。系统选择器 Intent 已核对，UI 选择返回由回调注入；没有把此检查记作各厂商系统选择器界面验收。图片参数准备会使用 Telegram 原生照片缓存及本机 local ID 分配，不创建账号消息、不调用真实发送或下载。图片生成的缓存文件在检查结束清理。原消息媒体失败重试按钮另外断言回调收到原 ID/random ID，且不增加新的发送次数。

检查覆盖非法 URI、空文件、类型不匹配、跨话题/登录时期路径拒绝、持久化附件恢复、三类 TL 参数、媒体说明上限、权限撤销、原生草稿冲突、重复提交拒绝、附件副本、新草稿清空附件、文件移除拒绝；同组件选择/预览/移除/选择取消/发送确认取消/提交，以及下载进度/取消/失败重试和上传取消确认。

驱动 `check-cached-chat.mjs` 新增 `transfers`、`transfer-restore` 阶段，默认在上一轮四阶段之后执行。后者在 force-stop 后的新进程验证附件原始字节、说明、提交锁及拒绝重复交接，并清理 fixture。可只执行：

```text
node docs/design/check-cached-chat.mjs <adb> emulator-5582 file:///C:/D-backup/code/tg/Telegram/docs/design/evidence/telegram-media-transfers/api36/ transfers,transfer-restore
```

全部测试拒绝已登录设备，临时断网后恢复。真实媒体上传下载、服务器结果、失败通知时序、用户系统文件提供器和离线重连留后续指定测试会话验证，未向任何真实会话发送消息。

API21 既有视频渲染器系统崩溃仍是阻塞项；仅 `business` 阶段用原有显式变量 `TG_API21_SKIP_VIDEO=known-api21-gldma-blocker` 跳过播放断言。视频元数据/参数构造不等于播放通过。新增页面大字号/RTL/平板与真机项目按用户要求暂缓。

## 最终产物与证据

| 检查 | API21 | API36 |
| --- | --- | --- |
| 旧缓存/草稿 fixture、确认落盘后另进程 restore、分页 history | 通过 | 通过 |
| 旧业务/查看器 business 回归 | 非视频项目通过；视频播放 **BLOCKED** | 通过，包括本机视频播放与 FD 读取 |
| 新图片/视频/文件 URI 流复制、隔离、校验、真实 TL 参数 | 通过 | 通过 |
| 附件持久化、权限/原生草稿冲突、1024 字符上限、重复提交拒绝 | 隔离检查通过 | 隔离检查通过 |
| 图片/文件选择返回、预览、移除、取消确认和一次交接 | 同组件回调检查通过 | 同组件回调检查通过 |
| 失败附件重试原 ID/random ID、不新建发送 | 回调断言通过 | 回调断言通过 |
| 下载/上传进度、下载取消/重试、上传取消确认 | 同组件假传输通过 | 同组件假传输通过 |
| force-stop 后附件原字节/说明/提交锁恢复，拒绝重发 | 通过 | 通过 |
| 未登录入口 / 原宿主演示 | Instrumentation 启动入口通过，未另重跑完整宿主演示 | Node 空态及完整宿主演示通过 |

产品源码稳定后，两设备先完成全部六阶段；最后只修改测试的截图等待和失败附件重试身份断言，又用最终测试 APK 重跑 `transfers`、`transfer-restore` 两阶段。主 APK 在这两轮之间没有变化。没有扩大到新布局或真机项目。

最终构建检查 [build.log](evidence/telegram-media-transfers/build.log) **28 秒成功**，118 tasks（9 executed / 109 up-to-date）；主程序构建与其他既有任务在该轮为 up-to-date，新增测试已在之前增量构建编译，本轮确认完整任务图。主 APK [v1/v2 签名验证通过](evidence/telegram-media-transfers/signature.txt)，未完整构建 release。

- 主 APK：`TMessagesProj_App/build/outputs/apk/afat/debug/app.apk`，135,631,272 bytes；SHA256 `73d90c35012bc837d9735c36e0af984ff4bbf43a9f5f478bcbcde25e3b176e02`。完整[身份记录](evidence/telegram-media-transfers/app-apk.json)。
- 测试 APK：167,587 bytes；SHA256 `864e33eeeaeff7baec0281cb84dc022e6749c4d1fc93d1486ee77450fea404e4`。完整[身份记录](evidence/telegram-media-transfers/test-apk.json)。测试 APK 只用于未登录任务设备。
- [API21 六阶段回归](evidence/telegram-media-transfers/api21/regression-result.txt)、[API36 六阶段与宿主回归](evidence/telegram-media-transfers/api36/regression-result.txt)。前者为 FINAL PARTIAL，明确保留视频渲染器阻塞。
- 最终两阶段：[API21](evidence/telegram-media-transfers/api21/final-result.txt)、[API36](evidence/telegram-media-transfers/api36/final-result.txt)。各阶段原始输出、运行错误和恢复设置同目录保存。

两设备为 320×640、density160、字号1.0，测试后恢复 fontScale1.0、Wi-Fi 关闭、虚拟移动数据开启。最终 AndroidRuntime 无错误。已复核最终[图片预览](evidence/telegram-media-transfers/api36/transfer-preview.png)、[发送确认](evidence/telegram-media-transfers/api36/transfer-confirm.png)、[下载进度](evidence/telegram-media-transfers/api21/transfer-download.png)、[上传进度](evidence/telegram-media-transfers/api36/transfer-upload.png)。图片和进度均为隔离样本，不能作为真实收发截图。

保留的故障证据：API36 `before-metadata-fd-failure.txt` 记录私有导入文件通过字符串路径读取元数据失败，改用 FD 后通过，共用 MediaPlayer 同样改为 FD；两设备 `before-fixture-path-cleanup.txt` 记录恢复测试附件误放入生产目录后被正常未登录清理删除，现使用独立 fixture 文件根；`before-frame-settle-upload.png` 记录截图早于最新绘制帧，新增 300ms 截图等待后复核上传60%画面正确。API21 原生视频崩溃仍见 [上一阶段阻塞记录](telegram-media-business.md)，本轮未重新尝试绕过。

未提交 Git、未暂存文件。`git diff --check`、新增源码空白检查和 Node 驱动语法检查通过。当前主 APK 已覆盖上一阶段 `f2acaf…` 输出，历史身份/证据不改写。

真机体验仍只安装主 APK，并通过既有 debug Intent 进入“真实会话”。“确认发送”会真实发送附件，“下载 / 重试下载”会真实请求媒体；本轮自动化没有执行这些网络动作。
