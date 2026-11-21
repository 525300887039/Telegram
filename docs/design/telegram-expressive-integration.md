# Telegram debug 内部 Expressive 首轮接入

后续：[桌面启动与新版导航](telegram-launcher-navigation.md) 已接入普通桌面登录后的真实列表。下述专用 Intent 继续保留用于演示与历史检查，属于本阶段入口记录。

状态：首轮 debug 接入构建与 API36 本地演示检查通过；用户随后授权继续。本文保留首轮记录，后续已增加 [真实会话只读入口](telegram-readonly-dialogs.md)，并在 API21/API36 完成同组件测试数据回归。用户已通过当前阶段，真实账号验证移至后续真机，不再等待模拟器登录。

## 接入范围

- `TMessagesProj_App/src/debug/java/org/telegram/debug/ExpressiveDebugFragment.kt`：将批准样例的会话列表/林晓输入页移入真实 BaseFragment。继承 LaunchActivity 的 AndroidX 视图树生命周期，ComposeView 在离开视图树和 fragment 销毁时释放。
- `TMessagesProj_App/build.gradle`：Kotlin/Compose编译插件；Compose Material3 1.5.0-alpha01、Foundation1.8.1只使用 debugImplementation。release不含该源集或运行依赖。
- `LaunchActivity.handleIntent`：密码锁检查后才处理 `org.telegram.messenger.DEBUG_EXPRESSIVE`；BuildConfig.DEBUG为false时不进入，类名固定反射，不接受外部类名。顶部已是测试页时去重。其他app变体未包含实现时只记录反射异常，不创建页面。
- 页面首次默认跟随Telegram当前浅深主题，测试切换只保存到 `expressive_debug_study` 私有配置。独立状态栏回调告诉宿主当前图标外观，不修改全局主题。
- 返回先收键盘，再从本地聊天回列表，关闭测试页回宿主页。测试输入/回复保存到独立配置，发送只更新内存。

## 打开方式

安装 `TMessagesProj_App/build/outputs/apk/afat/debug/app.apk` 后：

```
adb -s DEVICE shell am start -W -n org.telegram.messenger.beta/org.telegram.ui.LaunchActivity -a org.telegram.messenger.DEBUG_EXPRESSIVE
```

本轮用专属官方API36模拟器 emulator-5582，无登录账号。入口不要求登录以便测试虚构页面，但不绕过用户已启用的密码锁。密码锁顺序经过静态核对，尚未在登录账号上做动态验收。

## 验证

构建命令沿用 telegram-debug-baseline.md 的 assembleAfatDebug。`check-telegram-expressive.mjs` 在任务设备运行：重复入口不叠页、输入与回复、键盘返回、关闭回宿主、重新打开恢复草稿、模拟发送。截图需人工核验键盘与主题；脚本不清理Telegram数据，不发送真实消息。

`afatReleaseRuntimeClasspath` 依赖报告成功，未出现androidx.compose或FAILED条目。未执行完整release APK构建，不据此宣称release产物完整验收。

已修复重复 Intent 叠加测试页，以及深色页面状态栏图标对比不足。独立样例仍保留，用于与宿主比较。后续 API21 宿主的只读空态/列表状态证据见只读接入记录；全量媒体/离线、真实多账号和话题草稿、API21 宿主键盘、生命周期压力/性能仍待各专项验证。

## 最终产物与证据

最终增量构建 `BUILD SUCCESSFUL in 39s`，90 tasks（14 executed / 76 up-to-date）。APK 135,631,272 bytes，SHA256 `ff3b7db9ec03551a4f3b6d2cf9e9e99ebf5c945a43716bd6f5cdd37a884fb6c7`。自动检查通过后人工复查键盘、深色系统栏、关闭回欢迎页截图；运行期间AndroidRuntime错误日志为空。`git diff --check`通过。

证据目录：[构建](evidence/telegram-expressive/build.log)、[检查](evidence/telegram-expressive/result.txt)、[release依赖](evidence/telegram-expressive/release-dependencies.log)、[键盘](evidence/telegram-expressive/keyboard.png)、[深色](evidence/telegram-expressive/dark.png)、[关闭](evidence/telegram-expressive/closed.png)、[APK身份](evidence/telegram-expressive/apk.json)。

上述 APK 身份属于首轮宿主演示版。输出路径随后已被只读版本覆盖，后续身份见 [只读接入记录](telegram-readonly-dialogs.md)、[字号/RTL 适配记录](telegram-layout.md)、[缓存聊天记录](telegram-cached-chat.md)、[消息与分页记录](telegram-history.md)、[本机媒体与业务记录](telegram-media-business.md)和最新 [媒体收发记录](telegram-media-transfers.md)；原始基线身份仍在 telegram-debug-baseline.md 保存。未提交 Git 变更。
