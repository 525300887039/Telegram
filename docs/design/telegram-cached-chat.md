# Expressive 缓存聊天与本机草稿

状态：本轮 debug 实现、构建及 API21/API36 的缓存聊天/草稿检查完成；旧列表回归和 API36 原有聊天演示回归通过。本轮新增范围待评审。承接用户“继续下一步”：从已通过的真实会话只读列表进入缓存聊天，并按账号/会话/话题保存本机草稿。真实账号验证仍按用户决定留给后续真机，不等待模拟器登录。

后续已按用户指令增加 [消息呈现与历史缓存分页](telegram-history.md)：当前主 APK 支持 100 条分页、较旧位置恢复、富文本及本机媒体卡片。本文的“最新 100 条”和下方 APK 身份保留为上一轮阶段记录，最新实现及产物见 [本机媒体查看器与文字业务接入](telegram-media-business.md)，新版本已增加明确确认的文字发送入口。

## 本阶段实现

- 真实会话行新增“阅读本机缓存”动作，在同一 debug fragment 内打开 Expressive 聊天页。返回列表恢复原账号、搜索、未读筛选和滚动位置。系统返回先收键盘，再退出聊天。
- 在 Telegram 的 storageQueue 上读取当前账号 SQLite 中最新 100 条缓存，按日期/消息 ID 排序；使用参数化查询，以 dialog ID / topic ID 限定范围。普通会话读 `messages_v2`，话题读 `messages_topics`。
- 展示缓存中的文本、发送者和日期；已有话题来自 `TopicsController.getTopics` 内存快照。缺失缓存有空态，读取失败可重试；刷新不自动滚回底部。
- 限时和剧透内容使用占位提示。媒体/服务消息的完整呈现与交互未接入，文本说明之外的内容留在原会话查看；不访问加密会话、已删除消息归档、定时消息或网络历史。
- 草稿位于独立 `expressive_chat_drafts` 配置，以 `slot:userId:loginTime:dialogId:topicId` 为键。保存文本、回复消息 ID、可见消息 ID 和像素偏移；同槽位换用户或同用户重新登录不继承旧会话状态，`loginTime` 复用 `UserConfig.clearConfig()` 更新的登录时期。debug 页存活时监听退出并清理，不在页面内退出的旧数据会在下次打开 debug 页时清理。缓存读取前与回到 UI 前均重新核对账号及登录时期，页面离开后取消接收结果。
- 原回复消息离开当前缓存后保留引用 ID 并显示“回复源不在当前缓存”，可取消回复。超出 4096 个 UTF-16 字符的输入显示提示并保留原草稿；损坏的草稿不会被静默重置。退出聊天/切换话题不清空草稿；消息锚点已不在最近缓存时回到最新位置。
- 输入使用 SharedPreferences 异步写入，离开聊天、fragment 暂停/销毁时用 commit 等待待写内容落盘，失败时提供重试。此前仅 apply 的实现曾在 API36 的强制停止后丢失最后一次写入，此失败证据保留；新增落盘确认后的恢复检查独立记录。

## 接入边界

`MessagesStorage.getMessages()` 的结果会进入 `MessagesController.processLoadedMessages()`，缓存不足时可能联网；`MediaDataController.saveDraft()` 会发送 `TL_messages_saveDraft`。本轮使用独立的只读缓存查询与本机草稿存储，不走这两个入口。没有聊天发送按钮，不标记已读，不发送输入状态，不覆盖/导入原生 Telegram 草稿，不同步到其他设备。

缓存读取有明确的 100 条上限；分页、完整媒体/富文本、服务器历史、发送和已读状态、原生草稿合并、缺失话题主动加载均留待后续接入。UI 中的本机草稿是本阶段真实可用的本地功能，不能视为原生 Telegram 草稿同步已经完成。

## 验证方式

`CachedChatCheck.kt` 复用现有 Android Instrumentation，启动时拒绝已登录设备。临时 SQLite 文件使用 Telegram 的原生 SQLite/TL 编解码，在自己的测试库中核对范围、排序、100 条上限、限时/剧透屏蔽、空态及缺失数据错误；测试数据不写入 Telegram 账号数据库。

同组件 UI 使用内存消息，检查可点击会话入口、本机草稿跨账号/话题隔离、回复引用、阅读位置、真实可见键盘下的输入区、读取失败重试、失效引用与超长输入。测试另起一轮 Instrumentation 进程，恢复含中文/换行/emoji 的文本、回复 ID、阅读锚点和偏移。测试配置与产品草稿分开，恢复检查成功后清除测试配置。

构建主 APK 与测试 APK 后，在未登录任务设备运行：

```text
node docs/design/check-cached-chat.mjs <adb路径> emulator-5582 file:///C:/D-backup/code/tg/Telegram/docs/design/evidence/telegram-cached-chat/api36/
```

脚本临时关闭设备网络，结束时恢复原开关并打开正常 debug 页。真实账号的数据范围、账号退出事件、网络消息变化、密码锁和真实设备体验仍由后续真机验证。

## 结果与产物

| 本轮检查 | API21 | API36 |
| --- | --- | --- |
| 独立 SQLite：参数范围、排序、100 条上限、话题隔离、受限内容占位、错误处理 | 通过 | 通过 |
| 未登录账号/旧登录时期不得读取缓存 | 通过（旧身份拒绝和存储隔离） | 通过（旧身份拒绝和存储隔离） |
| 同组件入口、草稿跨账号/话题、回复取消/失效引用、位置恢复、缓存重试、超长输入保留原文 | 通过（内存数据） | 通过（内存数据） |
| 新草稿输入区位于真实可见 IME 上方 | 通过（同组件） | 通过（同组件） |
| 确认落盘后另起进程恢复中文/emoji/换行、回复和位置 | 通过 | 通过 |
| 旧只读列表搜索/筛选/位置/退出清理回归 | 通过 | 通过 |
| 原有宿主入口、演示聊天草稿、键盘、关闭重开与本地模拟发送 | 本轮未重跑全流程 | 通过 |

[API21 汇总](evidence/telegram-cached-chat/api21/final-result.txt)、[API36 汇总](evidence/telegram-cached-chat/api36/final-result.txt)，各目录保存 fixture/restore/list-regression 结果和设备环境。[API21 新输入区](evidence/telegram-cached-chat/api21/keyboard.png)、[API36 新输入区](evidence/telegram-cached-chat/api36/keyboard.png)、[缓存聊天组件](evidence/telegram-cached-chat/api36/chat.png)和 API36 host 截图已人工复查；缓存聊天截图为同组件内存样本，不代表真实账号数据已核验。当前未对新增聊天页重跑 200%/RTL/平板完整矩阵，上一轮专项仅对应当时页面。

最终增量构建 35 秒成功，118 tasks（13 executed / 105 up-to-date）。主 APK 135,631,272 bytes，SHA256 `b87a9f979a4d1450e452ed89d1007d5d8e50aa5f1677a4cf844d7583177ee992`；测试 APK 79,601 bytes，SHA256 `f4818620e5137673e3e8b4c685b82d2a913d812a9fb84e885a796240822263cc`。主 APK 的 v1/v2 签名验证通过。记录：[构建](evidence/telegram-cached-chat/build.log)、[主 APK 身份](evidence/telegram-cached-chat/app-apk.json)、[测试 APK 身份](evidence/telegram-cached-chat/test-apk.json)、[签名](evidence/telegram-cached-chat/signature.txt)。

两设备 AndroidRuntime 日志无错误条目；字号维持 1.0，网络恢复为测试前 Wi-Fi 关闭/虚拟移动数据开启。测试数据库和测试偏好已清理，未登录、未真实发送、未改全局选择账号。`git diff --check` 和新增 Node 脚本语法检查通过；未新增依赖、未新增共享生产源码改动、未完整构建 release。

早期失败证据保留：TL 损坏数据弹窗遮挡测试、仅异步写入导致的 API36 最后一次草稿丢失、旧列表测试容器未避让系统栏，以及 API21 超长输入动作检查。最终测试用缺失数据触发读取错误、显式草稿落盘、正确的测试容器边距，并在开启 IME 前核验超长语义输入动作。

## 真机体验入口

安装本轮主 APK 后，使用 `telegram-expressive-integration.md` 中的 debug Intent 打开页面，切换“真实会话（只读）”，点击已加载的会话。若缓存为空，先在原 Telegram 会话加载消息再回此页；话题选择只列出现有内存已加载的话题。输入内容保存为本机草稿，返回/重开可检查恢复。无需安装测试 APK，也不要在已登录的真机运行 Instrumentation。
