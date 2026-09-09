# 真实会话只读接入

状态：本阶段已获用户通过。用户反馈“没办法登录，这部分测试算通过，我后续真机测试”，确认继续推进；模拟器登录不再作为后续开发的前置条件。API21/API36 的测试数据回归已通过，真实账号验证按用户决定移至后续真机。

## 当前实现

`TMessagesProj_App/src/debug/java/org/telegram/debug/ReadOnlyDialogs.kt` 读取所选账号 `MessagesController.getDialogs(0)` 的现有内存快照。普通私聊、群与频道沿用原排序；名称复用 `DialogObject.getDialogTitle`（包括收藏消息等特殊名称），显示 `unread_count` 与 `unread_mark`。只读标题、未读数量与手动未读标记有独立文本/无障碍描述。

本阶段监听各账号 `dialogsNeedReload`、`updateInterfaces`、`mainUserInfoChanged`、`appDidLogout`。账号选择只影响测试页，不修改 `UserConfig.selectedAccount`。本阶段仅只读列表，不调用加载会话、打开原生聊天、标记已读或发送接口；归档、加密会话、文件夹未接入。

后续按用户“继续下一步”增加 [缓存聊天与本机草稿](telegram-cached-chat.md)：当前主 APK 的会话行可点击进入自有只读缓存页，读取本机消息正文和已加载的话题；未调用原生 ChatActivity。原阶段的不可点击断言保留在独立列表组件默认模式的回归中，不代表新 APK 的集成入口仍不可点击。

使用 Compose `SaveableStateHolder`，最初以“账号槽位＋用户 ID”为键，后续缓存聊天接入时增加 `UserConfig.loginTime`，分别保留搜索、未读筛选与滚动位置。切换演示时保留状态；账号退出后移除对应状态，同槽位换用户不会继承旧状态。观察者随组合销毁移除。这是测试页存活期间的状态恢复，不宣称已完成 Telegram 进程重建/多账号生命周期验收。

## 验证方法

`TMessagesProj_App/src/androidTest/java/org/telegram/debug/ReadOnlyDialogsCheck.kt` 是独立测试 APK 的 Android 平台 Instrumentation，无额外测试框架依赖。先加载配置并拒绝在已登录设备上运行，再检查实际数据入口的未登录空态；随后在 Telegram 宿主中挂载同一套列表组件，传入纯内存测试数据。

测试数据不写入 `UserConfig`、`MessagesController` 或消息存储。覆盖：

- 两账号分别保存搜索、未读筛选与滚动位置；返回演示再进入保留位置。
- 相同名称的不同 dialog ID 均显示；行不可点击。
- 未读数量/手动未读标记变化后，筛选和徽标更新。
- 在列表前插入会话后，当前可见会话保持稳定。
- 隐藏页期间退出账号，随后同身份重进清除旧状态；同槽位换用户隔离状态；全部退出显示空态。
- 测试结束时真实配置仍无登录账号，`selectedAccount` 未改变。

滚动回归注入真实触摸事件，等待 `LazyListState.isScrollInProgress` 为 false，再直接比对可见会话 key 与像素偏移。初版脚本选错滚动容器、依赖可能滞后的无障碍树及芯片属性，出现失败；最终刷新节点、兼容 checked/selected 状态，并改用 Compose 的列表状态作位置断言。早期失败日志保留。无障碍动作返回成功不算滚动证据；TalkBack 与无障碍滚动仍未专项验收。

构建沿用 [基线工具链](telegram-debug-baseline.md)：

```
:TMessagesProj_App:assembleAfatDebug :TMessagesProj_App:assembleAfatDebugAndroidTest
```

安装主 APK 与 `TMessagesProj_App/build/outputs/apk/androidTest/afat/debug/TMessagesProj_App-afat-debug-androidTest.apk` 后，在未登录的任务设备运行：

```
adb -s DEVICE shell am instrument -w org.telegram.messenger.beta.test/org.telegram.debug.ReadOnlyDialogsCheck
```

另外保留 `check-readonly-dialogs.mjs`（空态/只读标题/演示隔离）和 `check-telegram-expressive.mjs`（聊天演示、键盘、草稿、返回）。两者可传第三个参数指定证据目录的 file URL，避免覆盖已批准版本的截图。

## 证据与范围

最终增量构建成功 33 秒，118 tasks（13 executed / 105 up-to-date）。主 APK 135,631,272 bytes，SHA256 `1797cf5604cc1ff7b52dda10b144e6b555d6633257d989319504a081302aa54d`；独立测试 APK 49,222 bytes，SHA256 `3deaf75abf469d483cc17401eb24611978239993f7d763129709c7c2dec5fa14`。主 APK 的 v1/v2 签名验证通过。未改签名配置、现有依赖版本或真实消息业务。`git diff --check` 与 Node 检查脚本语法检查通过。

| 检查 | API21 | API36 |
| --- | --- | --- |
| Telegram 宿主内实际只读入口未登录空态 | 通过（Instrumentation） | 通过（Instrumentation 与 Node） |
| 多账号搜索/筛选/位置、未读变化、同名项、退出与槽位复用 | 通过（内存测试数据） | 通过（内存测试数据） |
| 原有演示：键盘、回复草稿、关闭返回、重新打开、模拟发送 | 本轮未测 | 通过，截图已人工复查 |
| 真实账号数据/通知驱动更新 | 转后续真机（用户确认） | 转后续真机（用户确认） |

本轮记录在 [state-v2](evidence/telegram-readonly/state-v2/)，按 API21/API36 分目录：[API21 结果](evidence/telegram-readonly/state-v2/api21/fixture-result.txt)、[API36 结果](evidence/telegram-readonly/state-v2/api36/fixture-result.txt)、[宿主回归](evidence/telegram-readonly/state-v2/api36/host/result.txt)、[只读空态](evidence/telegram-readonly/state-v2/api36/signed-out.png)、[构建](evidence/telegram-readonly/state-v2/build.log)、[APK 身份](evidence/telegram-readonly/state-v2/app-apk.json)。两设备采集的 AndroidRuntime 错误日志无错误条目（API21 仅缓冲区标题）。测试数据截图用于状态验证，宿主外观见独立的空态和 host 截图。初轮 44 秒构建与空态截图保留在上一级目录。

后续由用户在真机登录并验证：已有会话的名称/顺序与名称搜索；未读数量与手动未读筛选；有条件时检查多账号切换、通知驱动更新、退出清理和密码锁。当前页面只读，验证这些项目无需发送消息。此处保留实际执行记录，阶段通过依据为上述用户决定。

后续已完成 [200% 字号、RTL 与键盘避让专项](telegram-layout.md)，含 API21/API36 实际宿主和同组件内存列表；后续消息呈现和分页见 [消息与分页记录](telegram-history.md)，最新 APK 与明确确认的文字发送入口见 [本机媒体与业务记录](telegram-media-business.md)，上述 state-v2 身份仅属于本阶段获通过时的产物。完整中文输入法、TalkBack、性能和完整业务接入继续单独记录。
