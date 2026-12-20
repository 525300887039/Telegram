# TG Expressive 项目现状与文档导航

**[2026-12-20 日常可用性盘点与迭代计划](daily-use-review-2026-12-20.md)** 覆盖 F01–F16。审查版本 `7a374a931` 的 arm64、afat 单测各 249/249 通过。近期优先处理草稿、分享、频道评论确认和通知。真实双端收发、息屏提醒及通话仍待验收。

| 要做的事 | 从这里开始 |
| --- | --- |
| 查看当前迭代与验收条件 | [11 日常主力候选版五阶段计划](implementation/11-daily-driver-roadmap.md) |
| 搭建环境、构建 Debug 包 | [仓库说明](../../README.md)；Windows 命令见[真机测试流程](telegram-device-testing.md) |
| 核对版本、哈希和测试范围 | [稳定性：索引、播放器与群组邀请](evidence/telegram-tablet-tb321fu/13.4.4-d4185c7dd.md)；[复验：升级中断恢复与正式包性能](evidence/telegram-tablet-tb321fu/13.4.4-b1609d16b.md)；[第三阶段：发送中断、媒体与通知恢复](evidence/telegram-tablet-tb321fu/13.4.4-cdf85ff96.md)；[第二阶段：消息与日常体验](evidence/telegram-tablet-tb321fu/13.4.4-46de590fc.md)；[第一阶段：正式包只读与性能](evidence/telegram-tablet-tb321fu/13.4.4-c8f58e1e7.md) |
| 查找实现方案和对应提交 | [阶段 01–10 索引](implementation/README.md) |
| 回看设计依据 | [重设计计划](expressive-redesign-plan.md)、[HTML 原型](../../designs/tg-expressive/v5/README.md)、[早期媒体里程碑](MILESTONE.md) |

## 当前代码基线

- **版本**：`5d9acf83d` 合并上游 13.4.4（`APP_VERSION_CODE=7407`）。[构建插件](../../buildSrc/src/main/kotlin/org/telegram/plugin/TelegramBuildAppPlugin.kt)为 `arm64` 和 `afat` 生成的 APK 版本号均为 `74079`。发布标签 `release/v2.2.0-standalone` 指向合并前的 `ed2ae15ae`，不是这次验收的版本。
- **入口**：[ExpressiveActivity](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveActivity.kt) 承载 Debug 和 Release。旧 Java UI 已删除，没有切回旧版的开关。连续启动失败时，[启动保护](../../TMessagesProj_App/src/main/java/org/telegram/ui/expressive/ExpressiveLauncher.kt)重置 Expressive 界面偏好。
- **兼容性**：[应用模块](../../TMessagesProj_App/build.gradle)最低支持 Android 6.0（API 23），编译及目标 SDK 均为 36。早期文档里的 API 21、`src/debug` 专用入口和旧版回退方案仅适用于当时的代码。

## 各版本验收范围

| 项目 | 已验证 | 未验证 |
| --- | --- | --- |
| 本机构建（`7a374a931`） | 两个变体的 Debug、AndroidTest 和 Release 均完成增量构建。Release 验签、R8 和 DEX 检查通过，最大方法 222 个寄存器，64 位原生库均为 16 KiB 对齐 | 当前提交的远程 CI、设备回归和真实收发。当前签名使用仓库示例密钥，不能直接分发 |
| 未登录 Beta（`d4185c7dd`） | TB321FU 横竖屏[仪器化回归](../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/ReadOnlyDialogsCheck.kt)各 13/13 通过，另完成 180 轮本地视频播放释放。[数据库回归](../../TMessagesProj_App/src/androidTest/java/org/telegram/messenger/DatabaseMigrationCheck.kt)覆盖 v177 正常升级、v179 两种中断恢复、索引替换失败和读写冲突 | 后续新增的 `fixes` 套件、真实旧版账号库迁移、跨设备同步、外部相机进程死亡、系统推送和通话 |
| arm64 Release（`b1609d16b`） | 冷启动中位数 243 ms，3 次同进程前后台和横竖屏切换通过；横屏列表 3 组共 2,160 帧，P95 为 6–8 ms，总卡顿率 0.93% | 真实收发、长聊天及媒体密集页性能、进程死亡恢复和长期后台稳定性 |

## 下一轮建议

1. 第一阶段修复及提交前验证见[五阶段计划](implementation/11-daily-driver-roadmap.md)。[日常问题清单](daily-use-review-2026-12-20.md#4-最值得先修的日常问题)保留盘点时的基线结论。
2. 在同一候选版本上跑未登录设备回归，再用获授权的测试账号核对收件端、另一台设备的草稿、锁屏推送和话题未读。
3. 按[执行顺序和验收清单](daily-use-review-2026-12-20.md#5-推荐执行顺序)复测搜索与返回、中文输入、拍摄、长聊天性能和通话。

主力账号只读，不打开未读会话。需要网络写入或实际通话的测试另用获授权的测试账号和会话；跨版本升级前先征得账号主人同意。仓库只保存脱敏结论。
