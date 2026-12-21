# TG Expressive 实现阶段索引

当前迭代见 [11 日常主力候选版五阶段计划](11-daily-driver-roadmap.md)，第一阶段已完成本机发送交接复验。[第二阶段发送与恢复复验](../evidence/telegram-tablet-tb321fu/13.4.4-a6-5799491.md)和[第二阶段通知复验记录](../evidence/telegram-tablet-tb321fu/13.4.4-a7-05f82a7.md)单列候选包、已验证的本机行为和仍需双端核验的项目。后续安排上游同步、七天试用和功能扩展。

[12 第三阶段任务与验收标准](12-phase3-daily-operations.md)按 B1–B5 列出入口、依赖和退出条件。[第三阶段隔离验收记录](../evidence/telegram-tablet-tb321fu/13.4.4-stage3-6ab4a3f.md)绑定候选 `6ab4a3f05`。真机、双端和长列表性能仍未验收通过。

## 历史方案 01–10

这十份文档从[路线 A 扩展](../telegram-route-a-plus.md)（`7ac635f5c`）开始，记录各阶段的设计、改动范围和当时的验收要求。下表按实际提交整理，方便回查代码。**提交记录不等于逐项验收结论。**

查看[当前项目基线](../README.md) · [真机测试流程](../telegram-device-testing.md) · [13.4.4 第一阶段](../evidence/telegram-tablet-tb321fu/13.4.4-c8f58e1e7.md) · [13.4.4 第二阶段](../evidence/telegram-tablet-tb321fu/13.4.4-46de590fc.md) · [13.4.4 第三阶段](../evidence/telegram-tablet-tb321fu/13.4.4-cdf85ff96.md) · [升级中断与正式包复验](../evidence/telegram-tablet-tb321fu/13.4.4-b1609d16b.md) · [索引、播放器与群组邀请](../evidence/telegram-tablet-tb321fu/13.4.4-d4185c7dd.md)

| 阶段 | 主要内容 | 对应提交或标签 |
| --- | --- | --- |
| [01 日常聊天](01-daily-chat-experience.md) | 会话与消息多选、搜索、回复跳转、草稿、相册和语音 | `da32f3c27` · `milestone/expressive-daily-experience` |
| [02 页面覆盖](02-screen-coverage-expansion.md) | 导航栈、资料、共享媒体、群组管理、联系人和设置 | `da32f3c27` · `milestone/expressive-screen-coverage` |
| [03 正式包接入](03-production-readiness-release.md) | CI、迁入 `src/main`、启动保护、R8 校验 | `f3cb098a1`、`fd132fe1c` · `milestone/expressive-production-ready` |
| [04 大屏与性能](04-adaptive-performance-compatibility.md) | 三档布局、位图缓存、刷新频率、兼容性与无障碍检查 | `fd132fe1c` · `milestone/expressive-adaptive-perf` |
| [05 移除旧 UI](05-standalone-legacy-ui-removal.md) | 独立宿主、登录和锁屏、系统入口切换、删除旧 Java UI 及冗余资源 | `d5b8fa4eb` · `release/v2.0.0-standalone` |
| [06 构建与瘦身](06-standalone-hardening-slim-and-polish.md) | arm64 分包、CI、依赖裁剪、通话页、GIF 面板和单测 | `641849803` · `release/v2.1.0-standalone` |
| [07 消息类型与交互](07-expressive-legacy-fallback-and-message-parity.md) | 移除旧会话提示，补充媒体、投票、剧透、引用和转发操作 | `29aaea1e7` |
| [08 聊天与频道](08-expressive-daily-driver-and-channel-polish.md) | Bot 键盘、按需下载、贴纸、频道订阅、已读与定时发送 | `ffe462d97` |
| [09 日常功能](09-daily-driver-completeness-p0-p1-p2.md) | 通知、分页、账号、语音、视频通话、拍摄、文件夹与扫码登录 | `802cf0ec4` |
| [10 审计与修复](10-daily-driver-audit-fixes-and-completeness.md) | 输入法、锁屏、分享、通话、播放器、群管理、私密聊天与国际化 | `fb53e7c99`、`ed2ae15ae` · `release/v2.2.0-standalone` |

## 阅读历史方案时注意

- 01–04 描述了从 Debug 试验入口到正式包的迁移。05 之后不再保留 `LaunchActivity`、`MainTabsActivity` 或切回原版的功能。旧代码链接指向相应历史版本。
- 10 中的 38 项 JVM 单测和 7 项真机检查是 `802cf0ec4` 时的基线。后续合并了上游 13.4.4，最低系统版本由 API 21 提升到 API 23。构建任务、测试数量和性能指标按对应版本的验收报告核对。
- 账号和锁屏隔离仍是硬性要求。写入前核对账号、会话和锁定状态；能用隔离数据验证的操作不要在真实账号上自动执行。
