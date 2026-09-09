# Android 聊天列表与输入区可行性验证（启动记录）

状态：原始独立样例与新增 Compose Expressive 样例均已编译并在 MuMu Android 12L / API 32 安装运行，基础行为检查通过；性能和Telegram集成仍未通过验收；后续 [API21/36与输入法专项](expressive/API-IME.md) 已完成官方模拟器运行、可见系统键盘及中文输入连接检查。新增 [Expressive 原生视觉样例](expressive/README.md) 使用实际 MaterialExpressiveTheme，已完成360dp竖屏、浅深主题、回复与草稿的首轮检查。样例没有接入 Telegram、没有网络权限，也不是 Material 3 实现。

## 结论与接入边界

优先保留 Telegram 原有消息发送、录音、草稿、列表及返回处理，先在视图层逐步替换视觉。独立 Compose 视觉样例已能运行，但尚无证据支持生产聊天页直接迁移 Compose。

- `TMessagesProj/build.gradle`：minSdk 21，target/compileSdk 36，AGP 8.10.1（根 build.gradle），Gradle 8.11.1；项目排除了 androidx.recyclerview 依赖，使用仓库自有列表实现。模块未配置 Compose。Compose Material 3 Expressive 具体版本的最低 SDK、Kotlin/编译插件要求和互操作性能尚未验证，不能直接加入最新版并假设兼容。
- `ui/ChatActivity.java:4642`：实际聊天列表为 ChatListRecyclerView；`:7823` 创建 ChatActivityEnterView，`:8061` 设置业务 delegate。新列表不能仅替换布局而丢失滚动定位、消息状态和主题委托。
- `ui/Components/ChatActivityEnterView.java:290`：delegate 的发送回调含通知、计划发送与付费参数，输入区并非单一文本框；`:950` 调用 MediaController.startRecording，多处分支调用 stopRecording。
- `ui/ChatActivity.java:30040`：saveDraft 保存 entities、回复、引用、话题 ID、网页预览、效果等；独立样例的纯文字草稿不等价于生产草稿。
- `ui/ChatActivity.java:34761`：返回键依次处理媒体/预览、搜索、锁定录音、选择、表情面板等，最后才退出页面。替换输入区必须保留这一优先级。

## 实际执行及阻塞

在仓库执行 `./gradlew --version`，退出 1：

```
ERROR: JAVA_HOME is not set and no 'java' command could be found in your PATH.
```

`where.exe java` 和 `where.exe adb` 均无结果。JAVA_HOME、ANDROID_HOME、ANDROID_SDK_ROOT 均为空。常见 Android、Java、Adoptium、用户 Android SDK 和 .jdks 目录不存在。这是最初的环境检查结果；后续已解决工具链并完成下述样例构建与 API 32 检查。

## 独立样例

`app/src/main/java/local/tg/feasibility/ChatProbeActivity.java` 使用原生 ListView 回收一万条模拟消息，原生多行 EditText 和发送按钮；按系统栏/IME Insets 留空，保留草稿和列表位置，旋转时保留本次发送的模拟消息。应用退出重启后仅恢复草稿/位置，模拟发送记录不持久化。

样例是独立 Gradle 工程，不加入 Telegram settings.gradle，不要求 Telegram 的签名、API 凭据或 NDK。恢复 JDK 17+、SDK 36 和设备后，从 Telegram 根目录执行：

```sh
./gradlew -p docs/design/android-feasibility :app:assembleDebug
adb install -r docs/design/android-feasibility/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n local.tg.feasibility/.ChatProbeActivity
```

这里复用仓库 Gradle wrapper 下载约定；Java/SDK 未就绪前命令会失败。后续在用户授权继续后，将工具链安装到任务专属目录，未更改机器全局环境。

## v0.5 批准后的工具链推进

用户反馈“没问题，继续”，v0.5 HTML 已批准。补查其他目录发现 MuMu 自带 adb，但初次 `adb devices -l` 无设备。

已下载并验证 Temurin JDK 17.0.20.1（SHA-256 `e53a79c3c3d86865bd7e787903884331068e71321714ffd44f145785affc7cb0`）和 Google 命令行工具 16111833（官方仓库 SHA-1 `57d04f2d75eb8e8fffc5000a987e5de4b5a63e9d`）。安装位置为 `C:/Users/no525/AppData/Local/tg-android-tools`；`java -version` 与 SDK CLI 版本输出成功。sdkmanager 当前转发 Android CLI 1.0.16261425。

已启动 SDK 36 / build-tools 36.0.0 / platform-tools 安装及后续 assembleDebug 脚本。日志：`C:/Users/no525/AppData/Local/Temp/tg-build-probe.log`。环境变量仅设置在该进程，Gradle 缓存也位于任务目录。MuMu 0 已启动用于后续样例测试，不清除现有设备数据。

## 已取得的构建与设备证据

- `assembleDebug` 首次成功：2m17s，31 tasks；加入 UTF-8 JVM 设置后再次成功：10s，2 executed / 29 up-to-date。见 `evidence/build.log`。保留了 SDK XML 版本差异与旧 API 编译提示，未将警告误报为失败。
- Windows 仓库没有 gradlew.bat，用 `java -classpath gradle/wrapper/gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain -p docs/design/android-feasibility :app:assembleDebug --no-daemon --console=plain` 构建。
- SDK 新兼容脚本曾将分号包名拆开；改直接调用 Android CLI。CLI 安装仍返回非零，但 android.jar、aapt2、adb 均落盘，后续真实 Gradle 构建成功确认了构建所需工具可用。
- 包 `local.tg.feasibility` 安装成功，运行设备为 `127.0.0.1:16385`，MuMu 0，API 32，2560×1440 横屏、density 360。见 `evidence/api32.png`。
- `check-device.mjs` 通过：一万条列表末尾可见、空发送禁用、英文测试草稿在后台及进程重启后恢复、发送只新增一次、已发送草稿重启不恢复。测试只清理独立样例的数据。
- 返回检查以设备 `mInputShown=true` 为前提；有一次模拟器未显示软键盘导致原断言失败，脚本已改为明确检查前提，否则报告 SKIP。最终通过的一轮未触发 SKIP，但这不是全面 IME 验证。
- 六次 350ms 滑动后的 gfxinfo：292 帧，P50 19ms / P90 31ms / P95 42ms / P99 65ms；新口径 jank 0%，legacy 68.84%。原始数据见 `evidence/scroll-gfxinfo.txt`。模拟器两种口径明显分歧且耗时偏高，不能据此宣布性能通过，也不能代表 Telegram 列表。

运行检查：`node docs/design/android-feasibility/check-device.mjs <adb.exe> 127.0.0.1:16385`。APK 位于本目录 `app/build/outputs/apk/debug/app-debug.apk`（构建产物忽略入库）。

## 剩余设备与集成检查

1. Android 21 与 36 启动，竖屏/横屏和 200% 字号下输入框及发送按钮可见，系统栏无覆盖。
2. 滚动到消息 5000，输入中文及换行；展开/关闭键盘不丢草稿，列表不无故跳到底部。记录帧数据，不能凭肉眼宣称性能通过。
3. 第一次系统返回先收键盘，再返回退出；旋转、后台恢复及关闭重开后检查草稿与位置。
4. 发送空白禁止，普通文字只新增一次；输入清空后重启不得恢复旧草稿。
5. 下一阶段在 Telegram debug 入口上复核相同场景，再增加表情面板、附件、回复和话题草稿。独立 ListView 样例的结果不能替代 ChatListRecyclerView 和 ChatActivityEnterView 集成结果。
