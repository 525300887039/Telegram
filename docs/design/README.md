# TG Expressive 项目现状与文档导航

**13.4.4 第三阶段的离线和未登录回归已通过。** 验收提交 `cdf85ff96`。Lenovo TB321FU 只更新了 Beta 和测试包。真实账号只读浏览与列表性能数据来自第一阶段的 `c8f58e1e7`，不用于评价新正式包。

| 要做的事 | 从这里开始 |
| --- | --- |
| 搭建环境、构建 Debug 包 | [仓库说明](../../README.md)；Windows 命令见[真机测试流程](telegram-device-testing.md) |
| 核对版本、哈希和测试范围 | [第三阶段：发送中断、媒体与通知恢复](evidence/telegram-tablet-tb321fu/13.4.4-cdf85ff96.md)；[第二阶段：消息与日常体验](evidence/telegram-tablet-tb321fu/13.4.4-46de590fc.md)；[第一阶段：正式包只读与性能](evidence/telegram-tablet-tb321fu/13.4.4-c8f58e1e7.md) |
| 查找实现方案和对应提交 | [阶段 01–10 索引](implementation/README.md) |
| 回看设计依据 | [重设计计划](expressive-redesign-plan.md)、[HTML 原型](../../designs/tg-expressive/v5/README.md)、[早期媒体里程碑](MILESTONE.md) |

## 当前代码基线

- **版本**：`5d9acf83d` 合并上游 13.4.4（`APP_VERSION_CODE=7407`）。[构建插件](../../buildSrc/src/main/kotlin/org/telegram/plugin/TelegramBuildAppPlugin.kt)为 `arm64` 和 `afat` 生成的 APK 版本号均为 `74079`。发布标签 `release/v2.2.0-standalone` 指向合并前的 `ed2ae15ae`，不是这次验收的版本。
- **入口**：[ExpressiveActivity](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt) 承载 Debug 和 Release。旧 Java UI 已删除，没有切回旧版的开关。连续启动失败时，[启动保护](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveLauncher.kt)重置 Expressive 界面偏好。
- **兼容性**：[应用模块](../../TMessagesProj_App/build.gradle)最低支持 Android 6.0（API 23），编译及目标 SDK 均为 36。早期文档里的 API 21、`src/debug` 专用入口和旧版回退方案仅适用于当时的代码。

## 验收范围

| 项目 | 已验证 | 未验证 |
| --- | --- | --- |
| 第三阶段构建 | arm64 和 afat 各 130/130，Release 验签和 R8 检查通过；本地逐个检查 42 个 JS / MJS 文件 | 远程 CI、其他 ABI 实机运行。当前签名使用仓库示例密钥，不能直接分发 |
| 第三阶段未登录 Beta | 平板[13 项仪器化回归](../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ReadOnlyDialogsCheck.kt)全部通过，含相册部分交接、上传重试、选择器取消、相机结果恢复、通知数据库与已读范围 | 真实收发、跨设备同步、外部相机进程死亡、系统推送和通话 |
| 第一阶段 arm64 Release | 同版覆盖安装、3 次冷启动、只读浏览通过；横屏列表 730 帧，P95 6 ms，卡顿率 0.27% | 第二、三阶段正式包的真机表现、跨版本迁移和长时间后台运行 |

## 下一轮建议

1. **消息可靠性**：用获授权的测试账号核对断网重连后是否重复发送、相册部分失败能否安全重试、跨设备编辑会不会覆盖新草稿。本机入队不代表服务器已确认。入口：[聊天页](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedChat.kt)、[历史缓存](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/CachedHistory.kt)、[草稿存储](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ChatDraftStore.kt)。
2. **通知与后台**：在两个获授权的账号上检查息屏和进程重启后的真实投递、点击跳转与未读同步。核对旧通知的已读动作是否保留新消息，切换登录或锁屏后能否阻止过期回复。入口：[通知控制器](../../TMessagesProj/src/main/java/org/telegram/messenger/NotificationsController.java)、[Intent 路由](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveIntentRouter.kt)。
3. **输入、媒体与通话**：实测中文输入法连续输入、外部相机打开期间进程重建、来电权限与音频路由。群组邀请目前只做了身份校验，接听入口还不能加入群组通话。

主力账号只读，不打开未读会话。需要网络写入或实际通话的测试另用获授权的测试账号和会话；跨版本升级前先征得账号主人同意。仓库只保存脱敏结论。
