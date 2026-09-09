# A 会话与输入 · 原生 Expressive 样例

独立 applicationId：`local.tg.expressive`。保留旧 `:app` 列表性能样例；此模块使用实际 Compose Material 3 Expressive API，不接入 Telegram 网络或账号。

## 候选版本依据

本轮固定 Material3 `1.5.0-alpha01`、Compose Foundation `1.8.1`、Activity Compose `1.10.1`、Kotlin 与 Compose 编译插件 `2.1.0`，AGP `8.10.1`、compile/targetSdk 36、minSdk 21。这是实验兼容方案，不是推荐长期冻结的生产版本。

已读取官方 Maven AAR：

- `material3-android:1.5.0-alpha01` 的 AndroidManifest.xml 声明 minSdk 21；aar-metadata 声明 minCompileSdk 35、minAGP 8.6.0。
- `javap androidx.compose.material3.MaterialThemeKt` 确认实际 classes.jar 包含 MaterialExpressiveTheme。
- POM 引用 Compose Foundation 1.8.1。另核对 1.4.0-alpha15 AAR 同样声明 minSdk 21。
- 以上仅是所检查版本的证据，不能推断所有新版本支持 API21；不得使用 overrideLibrary 绕过最低版本检查。最终应以完整依赖构建及 API21 设备运行补充核验。

来源：https://developer.android.com/jetpack/androidx/releases/compose-material3 ，以及 https://dl.google.com/dl/android/maven2/androidx/compose/material3/material3-android/1.5.0-alpha01/material3-android-1.5.0-alpha01.aar 。

## 本轮界面范围

A 会话列表沿用已批准的虚构内容、紫色比较基线、头像、分组圆角、未读徽标；提供搜索与未读筛选。仅林晓可进入聊天；联系人/设置入口禁用，其他会话为静态比较项。

聊天提供收发气泡、回复条与取消、多行输入、空白发送禁用、发送后滚动、系统栏与 IME Insets、列表返回及浅深主题。实际使用 MaterialExpressiveTheme、TopAppBar、FilterChip、Surface、Badge、OutlinedTextField、FilledTonalButton、NavigationBar 与 LazyColumn。

草稿、回复标志及主题写入应用私有 Preferences；模拟发送历史仅在页面/旋转间保留，进程重启不持久化，最多100条。紫色尚非最终品牌色。

没有复刻全部 HTML 功能；媒体、离线/错误、计划发送、多账号、富文本草稿及真实发送仍由后续 Telegram 集成处理。MaterialExpressiveTheme 并不代表每个组件已经完成动效或自适应验收。

## 构建与检查

从 Telegram 根目录、配置好 JDK/ANDROID_HOME 后运行：

```
java -classpath gradle/wrapper/gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain -p docs/design/android-feasibility :expressive:assembleDebug --no-daemon --console=plain
```

## 实际结果

- 构建成功，初次成功 34s；系统栏主题修复后重新构建 24s。见 `evidence/build.log`。Manifest 合并保留 minSdk 21，未使用 overrideLibrary。SDK XML 版本和未剥离原生库符号提示仍存在，未阻止 debug APK 生成。
- APK：`build/outputs/apk/debug/expressive-debug.apk`；已安装到 MuMu API 32，应用名 TG Expressive study。
- `../check-expressive.mjs` 的 API32 完整检查通过：会话入口、回复、草稿和回复状态跨进程恢复、发送后清除回复与持久化草稿、页面返回保留本次消息、主题持久化。首次测试经历命令超时及第三方“应用宝”崩溃弹窗，不能将这些中断算作通过；通过记录见 `evidence/check.txt`。
- 自动化未读检查仅确认过滤后没有可见收藏项，受虚拟列表可见范围影响，不单独作为完整筛选正确性证据。
- 截图复查发现深色主题系统栏图标对比不足，已通过 SystemBarStyle 随主题切换修正，后续限定为 LaunchedEffect(dark) 更新。
- 系统栏修复后在实际810像素宽 / density360（360dp）的竖屏画面再次完整运行检查并通过。`evidence/list.png`、`chat-draft.png`、`chat-dark.png` 为本次截图，输入区完整可见，深色系统栏图标已正常。检查后恢复设备原始分辨率和自动旋转设置。
- `evidence/landscape-before-systembar-fix.*` 是一次未成功切成竖屏的旧截图，不是360dp竖屏证据。

原有 :app 的性能与行为结果不能转用于此 Compose 页面。后续已完成官方API21/36模拟器的安装运行、可见系统键盘、返回顺序及中文组合输入连接检查，详见 [API与输入法结果](API-IME.md)。200%字号、RTL、第三方完整拼音输入法、Compose滚动帧性能、Telegram集成仍未验收。
