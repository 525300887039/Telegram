# TG Expressive 项目现状与文档导航

**13.4.4 稳定性回归通过，验收源码 `d4185c7dd`。** Lenovo TB321FU 上的未登录 Beta 横竖屏各通过 13 项检查，另完成 180 轮本地视频播放与释放。平板上的正式包仍是上次只读验收的 `b1609d16b`，本轮没有覆盖安装。

| 要做的事 | 从这里开始 |
| --- | --- |
| 搭建环境、构建 Debug 包 | [仓库说明](../../README.md)；Windows 命令见[真机测试流程](telegram-device-testing.md) |
| 核对版本、哈希和测试范围 | [稳定性：索引、播放器与群组邀请](evidence/telegram-tablet-tb321fu/13.4.4-d4185c7dd.md)；[复验：升级中断恢复与正式包性能](evidence/telegram-tablet-tb321fu/13.4.4-b1609d16b.md)；[第三阶段：发送中断、媒体与通知恢复](evidence/telegram-tablet-tb321fu/13.4.4-cdf85ff96.md)；[第二阶段：消息与日常体验](evidence/telegram-tablet-tb321fu/13.4.4-46de590fc.md)；[第一阶段：正式包只读与性能](evidence/telegram-tablet-tb321fu/13.4.4-c8f58e1e7.md) |
| 查找实现方案和对应提交 | [阶段 01–10 索引](implementation/README.md) |
| 回看设计依据 | [重设计计划](expressive-redesign-plan.md)、[HTML 原型](../../designs/tg-expressive/v5/README.md)、[早期媒体里程碑](MILESTONE.md) |

## 当前代码基线

- **版本**：`5d9acf83d` 合并上游 13.4.4（`APP_VERSION_CODE=7407`）。[构建插件](../../buildSrc/src/main/kotlin/org/telegram/plugin/TelegramBuildAppPlugin.kt)为 `arm64` 和 `afat` 生成的 APK 版本号均为 `74079`。发布标签 `release/v2.2.0-standalone` 指向合并前的 `ed2ae15ae`，不是这次验收的版本。
- **入口**：[ExpressiveActivity](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt) 承载 Debug 和 Release。旧 Java UI 已删除，没有切回旧版的开关。连续启动失败时，[启动保护](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveLauncher.kt)重置 Expressive 界面偏好。
- **兼容性**：[应用模块](../../TMessagesProj_App/build.gradle)最低支持 Android 6.0（API 23），编译及目标 SDK 均为 36。早期文档里的 API 21、`src/debug` 专用入口和旧版回退方案仅适用于当时的代码。

## 验收范围

| 项目 | 已验证 | 未验证 |
| --- | --- | --- |
| 构建 | arm64 和 afat 单测各 134/134，Release 验签和 R8 检查通过；两个包的 64 位原生库均为 16 KiB 对齐 | 远程 CI、16 KiB 页设备和其他 ABI 实机运行。当前签名使用仓库示例密钥，不能直接分发 |
| 未登录 Beta | 平板横竖屏[仪器化回归](../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ReadOnlyDialogsCheck.kt)均通过，含发送中断、媒体和通知恢复；[数据库回归](../../TMessagesProj_App/src/androidTest/java/org/telegram/messenger/DatabaseMigrationCheck.kt)覆盖 v177 正常升级、v179 两种中断恢复、索引替换失败和读写冲突 | 真实旧版账号库迁移、跨设备同步、外部相机进程死亡、系统推送和通话 |
| arm64 Release（`b1609d16b`） | 冷启动中位数 243 ms，3 次同进程前后台和横竖屏切换通过；横屏列表 3 组共 2,160 帧，P95 为 6–8 ms，总卡顿率 0.93% | 真实收发、长聊天及媒体密集页性能、进程死亡恢复和长期后台稳定性 |

## 下一轮建议

1. **消息可靠性**：用获授权的测试账号核对断网重连后是否重复发送、相册部分失败能否安全重试、跨设备编辑会不会覆盖新草稿。本机入队不代表服务器已确认。入口：[聊天页](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt)、[历史缓存](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedHistory.kt)、[草稿存储](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatDraftStore.kt)。
2. **通知与后台**：在两个获授权的账号上检查息屏和进程重启后的真实投递、点击跳转与未读同步。核对旧通知的已读动作是否保留新消息，切换登录或锁屏后能否阻止过期回复。入口：[通知控制器](../../TMessagesProj/src/main/java/org/telegram/messenger/NotificationsController.java)、[Intent 路由](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveIntentRouter.kt)。
3. **输入、媒体与通话**：实测中文输入法连续输入、外部相机打开期间进程重建、来电权限与音频路由。[群组邀请接听](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveCallOverlay.kt)已接入现有通话服务，隔离测试只构造并解析启动命令。真实邀请投递、权限弹窗和入会仍待授权验收。

主力账号只读，不打开未读会话。需要网络写入或实际通话的测试另用获授权的测试账号和会话；跨版本升级前先征得账号主人同意。仓库只保存脱敏结论。
