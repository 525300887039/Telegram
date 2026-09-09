# Telegram debug 基线构建

状态：构建成功，APK已生成并通过签名验证。本轮仅构建与产物核验，未安装、登录或发送消息。

- 源码 HEAD：`105353c635d466c0357a5499e9de5c78b8ef03a4`，版本 12.10.1 (7038)。开始时 git status 仅 `?? designs/`、`?? docs/`，本轮没有修改应用源码、依赖版本、签名配置或 local.properties。
- 目标：`:TMessagesProj_App:assembleAfatDebug`。现有 variantFilter 仅保留 afat 的非 release 变体，ABI为 armeabi-v7a、arm64-v8a、x86、x86_64。
- 工具：Temurin 17.0.20.1、Gradle Wrapper 8.11.1、AGP8.10.1、SDK/build-tools36、NDK27.2.12479018、CMake3.22.1。安装在 `C:/Users/no525/AppData/Local/tg-android-tools`，仅进程内配置环境变量，未修改全局JAVA_HOME。
- 子模块全部初始化；现有签名、google-services、库文件存在。local.properties已有配置，不输出或复制敏感值。
- 此工作区已有 build/.cxx 缓存，任务输出含UP-TO-DATE；这是现有工作区增量基线，不是全新清理或可复现发布构建。

命令（从Telegram根目录运行）：

```text
java -classpath gradle/wrapper/gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain :TMessagesProj_App:assembleAfatDebug --no-daemon --console=plain "-Dorg.gradle.jvmargs=-Xmx8g -XX:MaxMetaspaceSize=1g -Dfile.encoding=UTF-8"
```

## 遇到的环境问题

1. 第一次根classpath下载 strict-version-matcher-plugin:1.2.4 发生 TLS bad_record_mac / Tag mismatch，构建失败；同命令重试后恢复，没有改依赖版本。
2. 缺NDK和CMake。按官方仓库下载并校验：NDKr27c Windows SHA1 `ac5f7762764b1f15341094e148ad4f847d050c38`，CMake3.22.1 Windows SHA1 `292778f32a7d5183e1c49c7897b870653f2d2c1b`。
3. Gradle试图自动安装相同NDK时暂停构建，避免并发写SDK。Windows移动解压目录造成NDK缺系统库，CMake测试报找不到crtbegin_dynamic.o/libc等；重新直接解压到最终路径（tar --strip-components 1）修复。
4. 修复后arm64原生编译完成，继续其他ABI。现有CMake project()、Jetifier混合AndroidX/support、D8和C++警告被保留；未为使基线变绿而修改应用代码。

## 最终结果

- `BUILD SUCCESSFUL in 34m 58s`，88 actionable tasks：31 executed / 57 up-to-date。耗时为最终成功一轮，不含此前下载与失败重试。
- APK：`TMessagesProj_App/build/outputs/apk/afat/debug/app.apk`，145,403,478 bytes（约138.7 MiB）。
- SHA-256：`3a2c05c7d0f2dcd37d35020302dba8efedc0ac2d6832842718682c98a24a5050`。
- aapt2确认：包名 `org.telegram.messenger.beta`，versionName `12.10.1`，versionCode `70389`，minSdk21，target/compileSdk36。
- APK包含 `lib/{arm64-v8a,armeabi-v7a,x86,x86_64}/libtmessages.49.so`，四ABI完整。
- apksigner verify：Verifies，v1/v2 true，1 signer；v3/v4未使用。工具同时报告META-INF条目在JAR签名范围外的警告，未隐去该提示，整体验证退出成功。
- 最终git status仍仅 `?? designs/`、`?? docs/`；没有已跟踪应用文件变更。
- 持久日志：[标准输出](evidence/telegram-debug-baseline/build-stdout.log)、[标准错误](evidence/telegram-debug-baseline/build-stderr.log)、[APK元数据](evidence/telegram-debug-baseline/output-metadata.json)。

这是后续界面接入前的可构建基线，未代表运行时业务、登录、API兼容或性能测试通过。APK位于忽略的构建目录，后续构建可能覆盖；校验值与日志保存在本记录中。
