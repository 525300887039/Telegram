# 本机媒体查看器与文字业务接入

后续：用户已授权先做 [媒体选择、发送与下载](telegram-media-transfers.md)，暂缓真机和适配项目。本文的“未接入媒体上传”与 APK 身份均为本阶段历史记录，最新能力和产物见后续文档。查看器在 2026-12-22 重做过，现在的行为见[修复记录第十四节](implementation/10-daily-driver-audit-fixes-and-completeness.md)。

状态：本轮 debug 实现、构建和证据归档完成；API36 本轮检查通过，API21 除视频播放被模拟器系统崩溃阻塞外，其余检查通过。真实账号和服务器发送尚未验证。

承接用户“下一步继续 本机媒体查看器、真实业务接入”。本轮继续在宿主 debug Compose 页面实现，固定原有 Material 3/Compose 版本，没有新增依赖。此前缓存阅读与分页证据保留在 [上一轮记录](telegram-history.md)。

## 本轮行为

- 图片卡片可打开全屏查看器，双指缩放/拖动，并提供可访问的“放大”“适合屏幕”按钮。复用 Telegram EXIF 方向解析修正旋转/镜像，解码尺寸上限由卡片 1024px 提高到查看器 2048px；更大的原图缩放不代表原像素精度。相同 `grouped_id` 的已加载缓存消息按时间/ID 排序，支持相册前后切换；尚未分页到的成员不冒充已加载。
- 视频、语音和音频使用本机文件路径交给 Android MediaPlayer；视频由 SurfaceView 承载，统一提供准备、播放/暂停、进度拖动、结束与失败重试。失去音频焦点或 Activity/宿主 fragment 暂停时停播，恢复页面不自动播放；fragment 暂停同时关闭查看器和业务弹窗，切换媒体/关闭查看器释放播放器。损坏或消失的文件有提示，文件恢复后可重试，不自动下载或流式播放。
- 系统返回先关闭查看器，保留底层会话、草稿及阅读位置。受保护会话/消息的查看器设置 FLAG_SECURE，其余继承宿主安全标志。原有受限、限时及 spoiler 占位规则保留。普通文档本轮仅提供文件信息，PDF/Office 预览、外部打开和导出未接入。
- 真实列表标签改为“真实会话”，会话副标题改为“本机缓存 · 确认后发送”。列表、缓存阅读及本机媒体查看继续不标记已读/已听，不发送输入状态。

## 原生草稿与发送

`ChatBusiness.kt` 通过当前账号的 `MediaDataController.getDraft(dialogId, topicId)` 读取原生草稿，用序列化快照发现确认期间的变化。用户可查看，并将简单的文字/回复草稿复制到空白本机草稿，或合并文字；不同回复目标、超过 4096 UTF-16 字符或特殊格式/引用/富内容会拒绝合并并保留双方。原生草稿不会被导入操作修改或同步。

发送入口为“发送文字…”→会话/发送身份、文字及回复的确认页→“确认发送”。发送前以及回复缓存读取完成后复核登录时期、当前全局账号、群/频道文字权限、屏蔽、付费/高级接收限制、慢速模式、话题状态及资料是否已加载。部分原生发送身份逻辑依赖 `UserConfig.selectedAccount`，因此只允许从 Telegram 主界面当前账号发送；本页面不改变全局账号。

本轮通过原生 `SendMessagesHelper.SendMessageParams` / `sendMessage` 接入正常文字发送和话题回复，默认有通知、不生成链接预览。正常发送会清理对应的原生草稿，因此只有原生草稿为空，或简单原生草稿与本机文字/回复完全一致时才允许提交；冲突时保留双方并提示去原会话处理。尚未提供原生草稿编辑回写、跨设备合并或草稿同步失败处理。

提交前先把随机 submission token、文字及回复与本机草稿一起确认落盘，立即锁住该副本。重复点击、重开页面或进程恢复不会自动重发不确定的提交。若调用原生发送器前已明确验证失败，恢复可编辑状态；若交接发生异常或被进程终止，保留记录供核对。本机“已记录本次提交”不表示服务器已接收。可保留提交副本后新建草稿，并从“提交副本”查看以前保留的文字；记录按账号/登录时期/会话/话题隔离，退出清理规则沿用本机草稿。

缓存查询增加 SQL `send_state`，对待发负 ID 从同一会话的 `randoms_v2` 读取原始 random ID。消息展示发送中/失败/已发送状态，只有本页面创建的失败消息显示“重试原消息”。重试重新读取当前状态、检查原生发送队列和权限后复用 `retrySendMessage` 的原 ID/random ID；不会新建一条相同文字。新增发送/失败通知只触发本机刷新。阅读较旧窗口时可点“最新消息”返回最新缓存。

付费、慢速模式、频道私信、特殊原生草稿、未加载的权限/话题资料仍提示在原会话处理。本轮没有接入媒体上传发送、定时消息、编辑/撤回消息或所有 Telegram 业务。

## 验证与边界

`MediaBusinessCheck.kt` 复用现有 Instrumentation，仅在全部账号未登录的任务模拟器上运行。使用隔离偏好、本机生成图片及离线生成的 6 秒 H.264 MP4。真实发送回调由计数器替代，验证同一 UI 与提交状态机；发送参数构造本身使用生产函数。不会给 Telegram 账号数据库插入消息或向服务器提交草稿/消息。

运行命令：

```text
node docs/design/check-cached-chat.mjs <adb> emulator-5582 file:///C:/D-backup/code/tg/Telegram/docs/design/evidence/telegram-media-business/api36/
```

默认运行 `fixture`、另起进程的 `restore`、`history` 和 `business`。可在最后加 `business` 单独定位新检查。驱动临时断网，最后恢复原网络并重开正常 debug 页。

API21 本轮视频播放存在模拟器阻塞：`/system/bin/mediaserver` 在 `goldfish_dma_write` → `gralloc.ranchu` → `SoftwareRenderer` 路径 SIGSEGV，应用收到 MediaPlayer 错误并显示失败。原 H.264 High 与改为 Baseline 的样本均失败，临时关闭 GLDMA/GLDMA2 仍失败；当前 emulator 37.1.11 已不接受 `-gpu off`，自动回退原渲染器。原生崩溃日志与失败截图保存在 `api21/`，最终回到原有 swiftshader 启动方式，未改全局工具链或 AVD 数据。

最终 API21 检查仅在显式环境变量 `TG_API21_SKIP_VIDEO=known-api21-gldma-blocker` 下跳过视频播放断言；结果与环境文件记录 **VIDEO PLAYBACK BLOCKED**，不记为通过。默认驱动仍要求视频检查。API36 完整运行视频播放/暂停/进度/生命周期及文件恢复；API21 实际视频兼容性继续留真机验证。

## 最终结果与产物

| 检查 | API21 | API36 |
| --- | --- | --- |
| 原缓存库/本机草稿/话题隔离、超长输入、可见 IME、另起进程恢复 | 通过 | 通过 |
| 原分页/更新删除/锚点/富文本/本机图片和 WAV 播放回归 | 通过 | 通过 |
| SQL send_state、负 ID 的同会话 random_id 与 submission 参数恢复 | 通过 | 通过 |
| 原生草稿快照/安全合并/回复冲突/长度/特殊内容拦截 | 隔离样本通过 | 隔离样本通过 |
| 实际 SendMessageParams 文字/回复/话题路由构造 | 通过；未调用发送器 | 通过；未调用发送器 |
| 权限/草稿变化拒绝、确认取消、提交前落盘、防重复、明确未提交时解锁 | 回调替代发送器，通过 | 回调替代发送器，通过 |
| 同组件原生草稿入口/导入/确认/保留副本/新草稿/原消息重试入口 | 通过 | 通过 |
| 新业务区实际可见键盘、输入和发送入口在 IME 上方 | 通过 | 通过 |
| 图片 EXIF 旋转、查看器按钮缩放/复位、相册前后切换、返回、损坏恢复 | 通过 | 通过 |
| 视频播放/暂停、进度值改变、生命周期暂停不自动恢复、文件删除/恢复 | **阻塞，未通过** | 通过（合成 Baseline H.264 MP4） |
| 宿主 fragment 暂停关闭查看器 | 合成宿主状态通过 | 合成宿主状态通过 |
| 原有未登录列表入口与宿主演示全流程 | Instrumentation 启动入口通过；未重跑完整宿主演示 | Node 空态与宿主演示通过 |

测试没有登录账号，也没有发送真实消息。两台设备均为 320×640、density160、实际字号 1.0。结束恢复 fontScale1.0、Wi-Fi 关闭、虚拟移动数据开启。最终运行 AndroidRuntime 无错误；此前 API21 原生 mediaserver 崩溃和最初测试生命周期清理崩溃另存为失败证据，不能用最终清空后的日志抹去。

[API21 汇总](evidence/telegram-media-business/api21/final-result.txt)标为 FINAL PARTIAL，并注明视频阻塞；[API36 汇总](evidence/telegram-media-business/api36/final-result.txt)为 FINAL PASS。[API21 新检查](evidence/telegram-media-business/api21/business-result.txt)、[API36 新检查](evidence/telegram-media-business/api36/business-result.txt)。本轮未重跑独立默认列表 state-v2 全量回归或新增页面的大字号/RTL矩阵。

已人工复核[图片查看器](evidence/telegram-media-business/api21/business-image.png)、[视频及进度](evidence/telegram-media-business/api36/business-video.png)、[文件损坏](evidence/telegram-media-business/api36/business-missing.png)、[发送确认](evidence/telegram-media-business/api36/business-send-review.png)、[API21 业务区键盘](evidence/telegram-media-business/api21/business-keyboard.png)、[API36 业务区键盘](evidence/telegram-media-business/api36/business-keyboard.png)，以及原宿主演示深色/键盘截图。这些为同组件隔离样本，不代表真实聊天截图。

最终增量构建 **47 秒成功**，118 tasks（18 executed / 100 up-to-date）。[构建日志](evidence/telegram-media-business/build.log)、[签名](evidence/telegram-media-business/signature.txt)；主 APK v1/v2 验证通过，未完整构建 release。主 APK `TMessagesProj_App/build/outputs/apk/afat/debug/app.apk`，135,631,272 bytes，SHA256 `f2acaf31b70f60693691161b0c79af6318e37a1a003243db13a7417f72a9e476`；测试 APK 142,039 bytes，SHA256 `592efc4b42ad5fe23c4cfb5fd428b261abe5fc4b8b77aec9d597b4d73872623a`。完整[主 APK 身份](evidence/telegram-media-business/app-apk.json)和[测试 APK 身份](evidence/telegram-media-business/test-apk.json)已记录，输出覆盖上轮 APK，本阶段证据分目录保留。

新增/修改实现位于 debug/androidTest：`LocalMediaViewer.kt`、`ChatBusiness.kt`、`CachedChat.kt`、`CachedMessageContent.kt`、`CachedHistory.kt`、`ExpressiveDebugFragment.kt` 及对应检查。没有本轮共享生产 Java 源码修改、新依赖或签名配置变更。仓库仍保留此前共享 LocaleController/LaunchActivity 和 Gradle 改动，未提交 Git。`git diff --check` 与 Node 驱动语法检查通过。

早期测试失败保留：`first-business-failure.txt`/`first-runtime-errors.txt` 为测试清理时未创建生命周期便销毁的错误；`before-submit-action-failure.txt` 和 `before-submitted.png` 为提交已落盘但弹窗尚未关闭，测试过早点击下一步。修正清理生命周期和 UI 等待后，最终同一功能检查通过。

模拟器验证不替代已登录真机：真实原生草稿来源、服务器成功/失败/通知时序、发送权限变动、密码锁、收件人显示和账号切换仍由后续真机验证。真实发送测试尚未执行，须在用户明确指定的测试会话和授权范围内进行。200% 字号/RTL/横屏/平板、完整 TalkBack、音视频格式和焦点中断的完整设备矩阵尚未验收；原来的旧页面布局结果不覆盖本轮新增查看器及业务区域。

用户真机只需主 APK。打开既有 debug Intent，选择“真实会话”，进入已有会话后点击“打开本机媒体”或“原生草稿”。“确认发送”会实际进入 Telegram 发送流程，不能当作演示按钮。测试 APK 仅供未登录的任务模拟器使用。
