# 桌面启动与 Expressive 导航接入

> 这是[媒体收发里程碑](MILESTONE.md)之后的历史接入记录（`68dec8ca1`）。当时已完成启动与导航、构建、API 21/36 隔离回归和截图归档。下文的旧版入口已由独立版 `ExpressiveActivity` 取代，见[项目现状](README.md)。

## 入口行为

- 普通桌面 MAIN/LAUNCHER 启动：未登录仍进入 Telegram 原 Intro/Login；已登录经原生首页初始化后，自动进入新版真实会话列表，不显示虚构演示数据。
- 既有登录/注册完成（含两步验证设置后）和账号切换都会恢复 `MainTabsActivity`，从这个共同生命周期调用 debug 反射桥，不分别改写各登录成功分支。
- 原生密码锁门禁保留。自动路由检查实际登录、锁定/等待解锁及 `needShowPasscode`；解锁回调恢复原 Intent 后再允许首页路由。
- 原生页面下方保留原首页；每个原首页实例自动进入一次新版。重复桌面入口从原版功能页返回已有新版实例，避免叠加。新版首页的系统返回移至后台，聊天内先处理键盘和聊天返回。
- 新版顶部“原版功能”打开原 MainTabs，联系人和设置使用原生页面；从原生页面返回可回到新版。原版功能页不会立即自动跳回新版。
- 外部 Intent 抑制自动首页导航，包括目标仍在原生首页的搜索。现有上层聊天/设置、平板的右侧和浮层目标保留；没有以新版替换通知或外链目标。
- 全退出沿用原生清空导航栈和 Intro；切到仍登录账号沿用原生账号切换及新首页实例。`BaseFragment.currentAccount` 创建时取 `UserConfig.selectedAccount`，宿主切换先更新 selectedAccount 再创建 MainTabs 和新版；没有在新版入口自行修改全局账号。Compose 原有账号身份隔离、草稿和媒体生命周期规则保留。
- 专用 `org.telegram.messenger.DEBUG_EXPRESSIVE` 仍打开独立演示/检查入口，兼容历史驱动；普通桌面不依赖该 Intent。

## 实现边界

共享 Java 只增加 `MainTabsActivity` 的 debug 反射调用，以及 `LaunchActivity` 的外部目标/栈门禁、桌面和解锁后的入口调度。实际 Compose 路由和 UI 仍在 app debug 源集；其他变体缺少实现时继续原生行为。debugImplementation 显式声明宿主早已解析的 `androidx.fragment:fragment:1.5.7`，让 Kotlin 可见 FragmentActivity 编译类型；没有升级或引入新的运行库，也没有 release Compose 依赖变更。未改签名/版本配置，也未完整构建 release。

`ExpressiveLauncher` 在原生导航栈更新完成后延迟调度，并等待现有动画完成；引用以 WeakHashMap 记录一次性访问，不保留销毁的首页实例。`ExpressiveDebugFragment` 的普通首页模式默认真实列表，演示模式保持旧行为。

## 检查方式和结果

`LauncherNavigationCheck.kt` 由现有拒绝已登录设备的 Instrumentation 以 `-e chat navigation` 运行。普通 MAIN/LAUNCHER 启动使用真实未登录状态；16 种激活/锁定/顶部/已访问输入组合，以及实际导航栈中新版默认内容、原版功能返回、重复入口复用使用合成路由输入。测试没有向 UserConfig/账号数据库插入身份，不登录或发送/下载消息。生产 `onHomeResumed` 使用真实 `UserConfig.isClientActivated` 和 SharedConfig/needShowPasscode 门禁，再调用同一个呈现函数；测试仅向 `presentHome` 传入合成 activated/locked/visited 参数，不能证明真实认证门禁的动态端到端行为。

```text
node docs/design/check-cached-chat.mjs <adb> <serial> file:///C:/D-backup/code/tg/Telegram/docs/design/evidence/telegram-launcher-navigation/api36/ navigation
```

驱动临时断网、恢复原网络状态，并在最后打开普通桌面入口。API33+ 导航检查临时授予 POST_NOTIFICATIONS，避免原生页面的系统通知权限框遮挡返回检查，结束恢复原 grant 和 user-set/user-fixed 标记（前后记录保留）；产品仍显示正常权限申请。设备保留原登录尝试进度，导出登录截图遮挡账号信息。真实账号登录完成、密码锁 UI、跨账号切换/退出、具体通知/外链目的地的端到端验证未执行；合成判断和栈检查不能替代这些真机验收。已有 API21 视频播放阻塞不属于本轮检查。

API21 新检查发现原生 DialogsActivity 初始化 `Theme.createChatResources` 必经的 `compose_panel_shadow.webp` 极小 lossless WebP 资源不能被该系统 Resources 解码（mdpi 为 20×1），返回 null 后抛出 NPE；API36 同入口可用。debug 资源覆盖四个密度为 PNG，解码后 RGBA 字节与原 WebP 完全相同，见 [像素校验](evidence/telegram-launcher-navigation/shadow-pixels.txt)。共享 Theme 和 release 资源不改，测试增加实际 drawable 可读取断言，并继续验证原版入口。

## 最终验证

| 检查 | API21 | API36 |
| --- | --- | --- |
| 实际 MAIN/LAUNCHER 未登录启动 | 保留 Intro/Login，通过 | 保留 Intro/Login，通过 |
| 外部 VIEW 抑制/桌面 MAIN 重新允许自动首页 | 通过（无具体外链目标） | 通过（无具体外链目标） |
| 16 种激活/锁定/顶部/已访问条件 | 合成输入通过 | 合成输入通过 |
| 新版默认真实列表、不显示演示；重复调用不叠页 | 实际栈、合成身份输入通过 | 实际栈、合成身份输入通过 |
| 原版功能往返、已有新版实例复用 | 通过 | 通过 |
| 阴影 drawable 可解码 | PNG 兼容修复后通过 | 通过 |
| 原缓存聊天 fixture + fresh-process restore | 通过 | 通过 |
| 原宿主演示键盘/回复/关闭重开/模拟发送 | 本轮未重跑完整流程 | 通过 |
| 真实登录/密码锁/多账号/通知目的地端到端 | 未执行 | 未执行 |

[API21 导航原始结果](evidence/telegram-launcher-navigation/api21/navigation-result.txt)与[API36](evidence/telegram-launcher-navigation/api36/navigation-result.txt)明确记录合成范围。前一轮媒体收发、视频和大字号矩阵没有冒充本轮重跑。

## APK 与归档

最终增量构建 [build.log](evidence/telegram-launcher-navigation/build.log) **5 分 2 秒成功**，118 tasks（14 executed / 104 up-to-date）。最后将外部 Intent 门禁移动到所有早返回处理之前，重新编译主程序并用最终 APK 在两台设备重跑 navigation；原缓存/宿主演示回归此前已通过，最后此修改没有改变聊天或媒体代码。最终 [v1/v2 签名验证](evidence/telegram-launcher-navigation/signature.txt)通过。

- 主 APK：`TMessagesProj_App/build/outputs/apk/afat/debug/app.apk`，135,631,264 bytes；SHA256 `41778cb71af4b48fdcf4fd40a6865acf175a71b096cca9697bf802c0cc41982e`。完整[身份记录](evidence/telegram-launcher-navigation/app-apk.json)。另存交付文件 `TMessagesProj_App/build/outputs/apk/afat/debug/app-expressive-launcher.apk`，与 `app.apk` 字节/哈希相同，见[独立文件身份](evidence/telegram-launcher-navigation/app-expressive-launcher-apk.json)。
- 测试 APK：174,030 bytes；SHA256 `5670c1c6caf84a3048c6b3c64ee4c9ff81a6b1288f03c9e597f62d948f5f5311`。完整[身份记录](evidence/telegram-launcher-navigation/test-apk.json)。仅用于未登录任务设备。
- 两台设备 [API21 最终导航](evidence/telegram-launcher-navigation/api21/final-result.txt)、[API36 最终导航](evidence/telegram-launcher-navigation/api36/final-result.txt)通过；已有回归分别见 [API21](evidence/telegram-launcher-navigation/api21/regression-result.txt)、[API36](evidence/telegram-launcher-navigation/api36/regression-result.txt)。
- [release 运行依赖报告](evidence/telegram-launcher-navigation/release-dependencies.log) **15 秒成功**，无 `androidx.compose` 或 `FAILED`；未完整构建 release。显式 debug fragment 版本与原 release 报告中的已解析版本一致。
- 两设备 320×640、density160、实际字号1.0；最终恢复原 font/network，API36 通知授权及 user-set/user-fixed 标记前后相同。最终 AndroidRuntime 无错误条目，既有失败单独保留。

已复核 [API21 新版首页](evidence/telegram-launcher-navigation/api21/navigation-home.png)、[API36 新版首页](evidence/telegram-launcher-navigation/api36/navigation-home.png)、[API36 原版功能](evidence/telegram-launcher-navigation/api36/navigation-native.png)、两设备遮挡账号信息的登录截图，以及 API36 原演示键盘/深色截图。新版截图来自同组件合成路由下的真实未登录空态，不冒充登录账号。

失败证据保留：宿主 FragmentActivity 编译可见性、MAIN/startActivitySync 等待及启动栈初始化竞态、API21 原生 WebP 资源崩溃、API36 系统通知权限遮挡（栈实际正确），以及原版截图早于绘制。修复后通过对应检查，未通过延长等待掩盖路由错误。

`git diff --check` 与 Node 驱动语法通过；未提交/暂存 Git、未推送。旧里程碑和旧 APK 身份记录保留，当前输出路径已覆盖旧 APK。用户体验只需安装主 APK 后点击桌面图标；未登录仍先登录，登录后才显示真实会话。真实账号登录/密码锁/多账号和具体外链目标仍需后续真机验证。
