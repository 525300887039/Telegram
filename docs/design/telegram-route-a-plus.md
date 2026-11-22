# 快速 Reaction、会话内搜索与全量 Release 工程校验（路线 A 扩展 + 路线 C）

状态：聊天气泡快速 Reaction 展示与收发、会话内关键词搜索与定位高亮、完整 `assembleAfatRelease`（含 CMake Release 与 R8/ProGuard 混淆）构建与签名验证、release 依赖隔离检查，以及 API 35 全套 13 项隔离回归完成。基线提交：`e5eeb9199`（tag `milestone/expressive-route-a`）。

## 升级内容

- **气泡快速 Reaction（`CachedMessageContent.kt`、`ChatMessageActions.kt`、`CachedChat.kt`）**：
  - 新增 `MessageReactionChip` 与 `extractReactions(message)`，从本机缓存消息读取 `TLRPC.TL_reactionEmoji` 计数与当前用户选中状态（`chosen`），在气泡内以圆角胶囊行展示（已选为 `primary` 主色高亮），点击气泡内胶囊可直接切换反应。
  - 在「消息操作」弹窗顶部新增 6 枚快捷表情反应栏（优先读取群/频道 `ChatFull.available_reactions` 中的 `TL_chatReactionsSome` 允许列表，默认回退为 `👍 ❤️ 🔥 😂 🎉 👏`；若群组禁用反应 `TL_chatReactionsNone` 则自动隐藏）。
  - `toggleReaction` 校验主线程、账号/锁屏身份与选中账号槽位，经 `TL_messages_sendReaction` 提交添加/取消请求，并将返回的 `TLRPC.Updates` 交由 `MessagesController.processUpdates` 同步更新本地存储与界面。
- **会话内搜索与定位高亮（`CachedChat.kt`）**：
  - 聊天状态栏新增「搜索」开关按钮，展开后展示圆角关键词输入框，实时检索当前已加载消息的正文、发送者、转发来源、回复预览与媒体标题。
  - 展示命中计数（`命中 X / Y` 或 `无匹配消息`）与「更早一条 / 较新一条」定位按钮，自动平滑滚动至目标消息并为当前命中气泡添加 2dp `primary` 高亮描边。
- **完整 Release 构建与工程化验证（路线 C）**：
  - 执行完整 `:TMessagesProj_App:assembleAfatRelease`（含全部 4 ABI CMake Release 原生库编译与 R8/ProGuard 代码压缩混淆），零错误通过。
  - 验证 release APK 体积与签名，确认 Expressive debug 源码与 Compose 依赖对 release 产物的零侵入。

## 产物与验证

- **构建与签名**：
  - **Debug 主 APK**：`TMessagesProj_App/build/outputs/apk/afat/debug/app.apk`（副本 `app-expressive-route-a-plus.apk`），大小 `143.88 MB`，SHA256 `ac9e72bf46936ab2572dd09fdc96a9a5738dd265073b8d13ae9a671f567cc5f4`，`apksigner verify` v1/v2 验证通过。
  - **Debug 测试 APK**：`TMessagesProj_App-afat-debug-androidTest.apk`，SHA256 `c79261766c651116aa2f5523d678aaee6e7f457371880951fa863261bba3f2bd`。
  - **Release 主 APK**：`TMessagesProj_App/build/outputs/apk/afat/release/app.apk`，大小 `73.38 MB`，SHA256 `093db20278584af14b0b673c2f01db14951228a3d187102d678d9721264127fa`，`apksigner verify` v1/v2 验证通过。
- **release 依赖隔离**：`:TMessagesProj_App:dependencies --configuration afatReleaseRuntimeClasspath` 中 `androidx.compose` 与 `FAILED` 命中数为 `0`。
- **API 35 全套 13 项隔离回归（无登录临时 AVD，412×892 / density 160）**：
  - `RouteACheck.kt`（`route-a` 阶段）新增覆盖快捷表情反应添加、气泡反应胶囊展示与点击取消、会话内搜索命中计数与「更早一条」跳转高亮、收起搜索恢复，全部通过。
  - 既有全部 12 项回归（`navigation,permissions,fixture,restore,history,business,transfers,transfer-restore`、默认只读列表 fixture、200% 字号 LTR/RTL 与未登录空态）全部通过，`AndroidRuntime` 错误日志为 `0`。
  - 已目视复核 `route-a-actions.png`、`route-a-reactions.png`、`route-a-search.png` 等截图，证据位于 `docs/design/evidence/telegram-route-a-plus/api35/`。

## 边界说明

- 本轮隔离回归未对真实账号执行任何反应、编辑、删除、转发或发送网络写操作。
- 已通过 `adb install -r` 将最新 debug 主包覆盖安装至已登录的 MuMu 实例 0（`127.0.0.1:16384`，保留账号与数据），设备 `base.apk` 与本地构建 SHA256 一致（`ac9e72bf46936ab2572dd09fdc96a9a5738dd265073b8d13ae9a671f567cc5f4`），`MAIN/LAUNCHER` 冷启动耗时 `1550ms`，`AndroidRuntime` 日志中 Telegram 错误为 `0`。
- 当前 Expressive 新界面仍隔离在 `TMessagesProj_App/src/debug`，确保正式 release 包零侵入；后续迁出 `src/debug` 需结合受控功能开关与完整真机验收计划推进。
