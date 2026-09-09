# 群组、话题与频道管理 v0.4

状态：用户明确反馈“通过”，v0.4 HTML 原型评审通过，作为后续设计基线。此确认不等于全量管理功能、Figma 原生交付或 Android 验收完成。保留 v0.1–v0.3 和 B/C 对照。预览：http://127.0.0.1:4312/tg-expressive/v4/

## 可操作范围

- 群资料、成员列表与名称搜索；普通成员只查看，具有管理成员权限的管理员可确认禁言普通成员或解除禁言。所有者与管理员不提供该操作。
- 加入申请批准/拒绝确认、完成空态；成功才更新申请与成员列表。模拟失败保留申请，可重试。
- 话题全部/未读列表、进入后清除话题未读、话题回复、关闭/重新开放、无发送权限；草稿按话题独立保留。
- 频道资料、关联讨论、返回原文时恢复阅读位置；讨论输入与返回保留草稿。
- 频道管理员正文编辑 → 预览确认 → 发布记录。发布权限单独开关；失败或离线保留草稿，不增加记录。
- 演示控制提供普通成员/管理员角色、四项独立管理权限、无发送权限、下次请求失败和离线。界面隐藏与动作提交时均检查相应权限。

## 源码核对与设计映射

| 设计流程 | 现有源码证据 | 本轮边界 |
| --- | --- | --- |
| 群成员及限制 | `TMessagesProj/src/main/java/org/telegram/ui/ChatUsersActivity.java` 1900–1931：canBlockUsers、canEditAdmin；`messenger/ChatObject.java` 2152 | 固定 24 小时禁言演示，不处理完整时间选择及服务器权限层级 |
| 申请审批 | `ui/Delegates/MemberRequestsDelegate.java` 469：TL_messages_hideChatJoinRequest，approved；成功后移除申请，失败调用错误处理 | 采用邀请权限作为演示准入；完整入口角色需在 Android 对接时再核对 |
| 发送权限 | `messenger/ChatObject.java` 2227 起 canSendMessages、canSendPlain | 本轮仅模拟文字发送受限，不覆盖加成豁免和全部媒体权限 |
| 话题管理 | `messenger/ChatObject.java` 2294：canManageTopics；canManageTopic 还允许自己的话题；`ui/TopicsFragment.java` 2064–2072：closed、toggleCloseTopic | 以“非自己创建的话题”验证管理员权限；未制作创建者例外与 General 删除规则 |
| 频道发布 | `messenger/ChatObject.java` 2243：canPost → ACTION_POST | 单独发布权限；不提供管理员默认全能假设 |
| 频道关联讨论 | 本轮为明确的原文/讨论导航设计 | 尚未审计 linked_chat_id、受限评论、加入关联群等完整业务路径 |

## 验证

`check-community.mjs` 已通过普通成员无管理入口、成员搜索、禁言解除、审批失败不移除申请、审批成功更新、拒绝、话题关闭/重开/发送限制与草稿、未读空态、讨论返回位置及草稿、发布失败重试和撤销权限、深色 360 边界与无 JS 错误。

`check.mjs` 已回归之前的六屏、消息回复、多选、附件与离线、搜索和组件状态。源码核对是静态读取，没有运行 Android 构建或真实 Telegram 操作。

本轮截图：group.png、topics.png、channel.png、requests.png、dark-360.png。

## 尚未完成

这是分阶段的群/频道首轮设计，不是全量管理模块验收。尚未制作管理员任命、权限模板、管理日志、举报/移除成员、邀请链接、群创建、慢速模式、群通话、话题创建/删除/置顶、频道统计及受保护内容等。禁言计时、请求时延、网络自动重连和真实后台状态不在本地模拟中运行。讨论与话题离线时保留输入，需要恢复网络后手动再次发送；此前私聊离线队列继续保留。

Figma 官方实例回填、Android 原生实现与业务行为验证仍未完成。
