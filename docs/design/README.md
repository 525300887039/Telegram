# TG Expressive 项目现状与文档导航

**13.4.4 已通过第一阶段验收。** 2026-12-13 在 Lenovo TB321FU 上验证的是提交 `c8f58e1e7` 的 arm64 正式包。测试涵盖隔离回归、真实账号只读浏览和列表性能，不代表所有业务场景都已验收。

| 要做的事 | 从这里开始 |
| --- | --- |
| 搭建环境、构建 Debug 包 | [仓库说明](../../README.md)；Windows 命令见[真机测试流程](telegram-device-testing.md) |
| 核对包版本、哈希、耗时、卡顿和测试范围 | [13.4.4 验收报告](evidence/telegram-tablet-tb321fu/13.4.4-c8f58e1e7.md) |
| 查找实现方案和对应提交 | [阶段 01–10 索引](implementation/README.md) |
| 回看设计依据 | [重设计计划](expressive-redesign-plan.md)、[HTML 原型](../../designs/tg-expressive/v5/README.md)、[早期媒体里程碑](MILESTONE.md) |

## 当前代码基线

- **版本**：`5d9acf83d` 合并上游 13.4.4（`APP_VERSION_CODE=7407`）。[构建插件](../../buildSrc/src/main/kotlin/org/telegram/plugin/TelegramBuildAppPlugin.kt)为 `arm64` 和 `afat` 生成的 APK 版本号均为 `74079`。发布标签 `release/v2.2.0-standalone` 指向合并前的 `ed2ae15ae`，不是这次验收的版本。
- **入口**：[ExpressiveActivity](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt) 承载 Debug 和 Release。旧 Java UI 已删除，没有切回旧版的开关。连续启动失败时，[启动保护](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveLauncher.kt)重置 Expressive 界面偏好。
- **兼容性**：[应用模块](../../TMessagesProj_App/build.gradle)最低支持 Android 6.0（API 23），编译及目标 SDK 均为 36。早期文档里的 API 21、`src/debug` 专用入口和旧版回退方案仅适用于当时的代码。

## 验收范围

| 项目 | 本轮结果 | 未验证 |
| --- | --- | --- |
| 构建和 JVM 测试 | 两个变体各 117/117，签名及 R8 检查通过 | afat 在其他架构上的运行情况、对外发布密钥是否合规 |
| 未登录 Debug 包 | [13 项仪器化回归](../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ReadOnlyDialogsCheck.kt)全部通过 | 真实网络收发、上传和下载 |
| arm64 Release | 同版覆盖安装、3 次冷启动、只读浏览通过；验收时段未见崩溃或 ANR | 跨版本数据库迁移、长时间后台运行 |
| 横屏会话列表 | 730 帧，P95 6 ms，卡顿率 0.27% | 长聊天、媒体密集页面和其他设备的性能 |

## 下一轮建议

1. **消息可靠性**：先用隔离数据复现断网重试、历史分页重叠、草稿冲突和切换账号，检查是否丢失、重复或串号。入口：[聊天页](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt)、[历史缓存](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedHistory.kt)、[草稿存储](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatDraftStore.kt)。
2. **通知与后台**：检查息屏和进程重启后的通知到达、点击跳转、未读同步。入口：[通知控制器](../../TMessagesProj/src/main/java/org/telegram/messenger/NotificationsController.java)、[Intent 路由](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveIntentRouter.kt)。
3. **补测场景**：长聊天与媒体播放、真实来电和音频路由、跨版本升级、其他 ABI 设备。逐项记录设备、版本、操作和结果。

主力账号只读，不打开未读会话。需要网络写入或实际通话的测试另用获授权的测试账号和会话；跨版本升级前先征得账号主人同意。仓库只保存脱敏结论。
