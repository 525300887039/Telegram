# Expressive 消息呈现与历史缓存分页

状态：本轮实现、构建、API21/API36 检查及截图复核完成。承接用户“帮我按照推荐的继续补齐消息呈现、支持历史缓存分页”。实现位于 `TMessagesProj_App/src/debug/java/org/telegram/debug/`；仍从现有 debug 页的“真实会话（只读）”进入。真实账号验证继续留给后续真机。

后续已按用户要求增加 [本机媒体查看器与文字业务接入](telegram-media-business.md)，包含明确确认的真实文字发送入口。本文的只读边界和 APK 身份保留为历史阶段记录；当前产物与验证范围见后续文档。

## 消息呈现

| 类型 | 本轮行为 |
| --- | --- |
| 文本与富文本 | 保留段落、emoji；支持粗体、斜体、下划线、删除线、等宽代码、引用样式。校验 Telegram UTF-16 实体范围及代理对边界，非法范围显示原文。HTTP/HTTPS 链接在点击时交给系统打开；提及、命令、邮箱等仅做样式呈现。 |
| 回复引用 | 从同账号、同会话及同话题的本机表中查询引用，即使原消息不在当前页也可显示摘要；引用被删除、未缓存或跨会话时显示明确状态，不跨范围取正文。 |
| 转发与编辑 | 显示已缓存转发来源名称和编辑标记，尊重 `edit_hide`。姓名仅取已加载的用户/群资料，不为缺失资料发起请求。 |
| 图片 | 按当前账号查询文件路径库，显示已存在的本机图片和说明；缩略图缺失时显示未下载，解码失败显示错误。解码在 IO 线程执行，最长边采样至不超过 1024px。 |
| 文件、视频 | 显示名称、大小、MIME、时长及本机文件状态；已有图片缩略图可显示。此轮未接文件外部打开、视频播放、下载或上传。 |
| 语音、音频 | 显示本机文件、时长和大小；用独立 Android MediaPlayer 播放/暂停本机文件。离开组合或生命周期暂停时释放，音频焦点丢失时停止；不调用会更新收听状态的 Telegram MediaController。 |
| 服务消息 | 群组创建、成员变化、改名/改图、邀请链接/审批加入、频道创建/群迁移、置顶、历史清除、自动删除设置、通话等复用 Telegram 的纯文本格式化分支。话题创建/改名/图标/关闭/隐藏以文字展示。礼物、支付等其他特殊服务消息保留原会话提示，未启动相关购买、动态表情等子系统。 |
| 其他与受限内容 | 联系人、位置和网页有基本信息卡片。限时、剧透、受限消息保留占位，正文、引用摘要和媒体路径均不向 UI 暴露。自定义表情动画、投票交互、完整媒体查看器等仍待后续接入。 |

文件路径按 `FileLoader.getInstance(account).fileDatabase` 查询，再复用标准文件名及缓存目录。源码的 `getPathToAttach` 非强制缓存分支会读取全局 `UserConfig.selectedAccount`，所以本页不使用该分支查询账号路径；没有为本功能修改共享 FileLoader，也不临时切换全局账号。

## 分页和位置

- 普通会话读取 `messages_v2`，话题读取 `messages_topics`。查询继续在账号的 storageQueue 上执行，使用参数绑定。
- 每页显示 100 条，以 `(date, mid)` 为游标并多读 1 条判定后页；相同时间用消息 ID 确定顺序，不用 OFFSET。到达边缘自动读下一页，同时保留“加载更早/较新缓存”按钮供点击和无障碍操作。
- 草稿中的可见消息 ID 可直接定位旧消息。从该锚点读取最多一页开始恢复，较新历史按需加载；锚点不存在时回到最新缓存。草稿格式仍兼容上轮的文本、回复、锚点和像素偏移。
- 刷新重新核对当前已加载区间，处理旧页中的编辑、删除与新消息；使用稳定消息 ID 保持阅读位置。删除当前锚点后移到相邻缓存消息，避免保留已删除的卡片。
- 读取 `messages_holes` / `messages_holes_topics` 的已知缺口，在跨缺口的消息之间显示“部分消息未缓存”。到达本机起点也不声称已加载完整云端历史。
- 同一阅读窗口的请求使用协程 Mutex 顺序执行，防止并发追加；加载失败保留当前列表和草稿并提供原请求重试。离开/切换目标时取消接收结果，读取前与回到 UI 前均复核账号、用户 ID 和登录时期。
- 沿用账号级消息更新/删除通知，并补充媒体更新、文件完成/失败及资料更新的观察；观察者只刷新本机快照，不触发下载。刷新会重新判断两端是否出现可继续读取的缓存。
- 当前保留用户已加载区间在内存中，刷新也重读该区间；尚未做淘汰窗口或性能验收，源码有 `ponytail:` 上限说明。不会在打开很旧的锚点时从最新消息一路扫到该位置。

## 验证方法

使用现有平台 Instrumentation runner 新增的 `-e chat history` 检查，不添加测试框架或运行依赖。`CachedHistoryCheck.kt` 创建独立 SQLite 数据库、测试偏好，以及唯一命名的临时图片和合成 WAV；测试结束清理，拒绝覆盖已有媒体文件。所有账号必须未登录，fixture 不写入 Telegram 账号数据库或 controller。

```text
node docs/design/check-cached-chat.mjs <adb> <serial> <evidence-directory-url>
```

驱动先记录设备环境，临时关闭网络，依次运行旧聊天 fixture、另起进程草稿 restore，以及新 history 检查，再恢复网络并打开正常 debug 页。新检查覆盖：同时间分页边界、跨会话/话题隔离、跨页回复与受限占位、缓存缺口、编辑删除、失败重试、深层锚点、可见消息与像素偏移、富文本实体、图片解码、本机音频播放/暂停、媒体文件消失和草稿保留。

真实账号的数据、通知事件时序、第三方输入法、密码锁、系统后台生命周期和真机性能未被隔离样本替代。前一轮 200%/RTL 报告只对应当时页面，不自动覆盖本轮新增卡片。

## 本轮结果

| 验证项 | API21 | API36 |
| --- | --- | --- |
| 旧聊天隔离库、草稿/回复/话题、输入长度、可见 IME | 通过 | 通过 |
| 强制停止后另起进程恢复中文/emoji/换行草稿 | 通过 | 通过 |
| 235 条数据：日期并列、100 条分页、两方向读取、深层起点、重复请求、缺失锚点 | 通过 | 通过 |
| 同账号/会话/话题的回复边界、受限摘要与缓存缺口 | 通过 | 通过 |
| 已加载旧页的编辑/删除、新增缓存、失败保留/原请求重试 | 通过 | 通过 |
| 同组件自动翻页、刷新保持可见 ID＋像素偏移、删除锚点后邻近位置、重开恢复深层位置和草稿 | 通过 | 通过 |
| 富文本与安全链接实体、转发/编辑/服务消息、本机图片及损坏重试、文件状态 | 通过 | 通过 |
| 合成 WAV 本机播放/暂停、媒体文件移除后的状态 | 通过 | 通过 |
| 真实未登录入口检查 | Instrumentation 内通过 | Instrumentation＋Node 检查通过 |
| 原有宿主演示：入口、键盘、关闭/重开、回复/草稿、本地模拟发送 | 本轮未重跑完整流程 | 通过 |

[API21 汇总](evidence/telegram-history/api21/final-result.txt)和[API36 汇总](evidence/telegram-history/api36/final-result.txt)记录安装与各阶段结果。新检查详情：[API21](evidence/telegram-history/api21/history-result.txt)、[API36](evidence/telegram-history/api36/history-result.txt)。两设备均为 320×640、density 160、实际字号 1.0；结束恢复测试前的 Wi-Fi 关闭/虚拟移动数据开启。AndroidRuntime 无错误条目。

已人工复查[富文本/回复/转发](evidence/telegram-history/api36/history-rich.png)、[图片卡片](evidence/telegram-history/api36/history-image.png)、[API21 文件和语音卡片](evidence/telegram-history/api21/history-audio.png)、[深层位置恢复](evidence/telegram-history/api36/history-restored.png)，以及 API36 原有宿主键盘/深色截图。新增卡片图来自同组件的隔离样本；合成 WAV 验证播放状态和暂停行为，不代表真实 OGG/OPUS 全格式、听感或音频焦点中断已完成真机验证。

最终增量构建 46 秒成功，118 tasks（18 executed / 100 up-to-date）。主 APK 135,631,272 bytes，SHA256 `c13c6fe51ad69570717c07b749095c56a55d83ac2a0584ef3a03c0ca87567623`；测试 APK 112,767 bytes，SHA256 `93a81e6012ab57842684894bc4c6db82f891010c26e1f34eb35e55197e436875`。主 APK v1/v2 签名通过。[构建日志](evidence/telegram-history/build.log)、[主 APK 身份](evidence/telegram-history/app-apk.json)、[测试 APK 身份](evidence/telegram-history/test-apk.json)、[签名](evidence/telegram-history/signature.txt)。

新增功能和测试均在 debug/androidTest 源集，未新增依赖或本轮共享生产源码改动，未构建完整 release。仓库保留此前 LocaleController、LaunchActivity 和 Gradle 接入改动，未提交 Git。`git diff --check` 与 Node 脚本语法检查通过。

早期图片测试路径失败保存在各设备的 `before-photo-fixture-path-failure.txt`：TL_photoSize 序列化不保留手写 location，而会按 photo ID 与尺寸 type 重建路径；测试已改为按同一规则生成临时图片。最终通过结果来自修正后的 APK。

最新主 APK 输出仍为 `TMessagesProj_App/build/outputs/apk/afat/debug/app.apk`，已覆盖上轮产物；上轮 SHA 和证据仍保留在 `telegram-cached-chat/`。用户后续真机只需安装主 APK 并用既有 debug Intent 打开，在“真实会话（只读）”选择已有会话；无需安装测试 APK或登录模拟器。
