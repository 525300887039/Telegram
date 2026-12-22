# 真机测试环境与约束

本文是在主力平板上做回归和真实账号验收的固定流程。核心原则：真实账号只读，所有可写的自动化只在未登录的 Debug 隔离包里跑。示例命令按 Windows PowerShell 写，在仓库根目录 `C:\D-backup\code\tg\Telegram` 执行。

第二阶段候选版的提交、哈希、设备结果及未测项见[第二阶段发送与恢复复验](evidence/telegram-tablet-tb321fu/13.4.4-a6-5799491.md)和[第二阶段通知复验记录](evidence/telegram-tablet-tb321fu/13.4.4-a7-05f82a7.md)。

第一阶段候选提交 `28bef2b513e7783af36b7249430e5cfea9976d47` 的复验记录见[消息可靠性与交接复验](evidence/telegram-tablet-tb321fu/13.4.4-phase1-28bef2b.md)。历史 13.4.4 验收记录包括[稳定性：索引、播放器与群组邀请](evidence/telegram-tablet-tb321fu/13.4.4-d4185c7dd.md)、[复验：升级中断恢复与正式包性能](evidence/telegram-tablet-tb321fu/13.4.4-b1609d16b.md)、[第三阶段：发送中断、媒体与通知恢复](evidence/telegram-tablet-tb321fu/13.4.4-cdf85ff96.md)、[第二阶段：消息与日常体验](evidence/telegram-tablet-tb321fu/13.4.4-46de590fc.md)和[第一阶段：正式包只读与性能](evidence/telegram-tablet-tb321fu/13.4.4-c8f58e1e7.md)。

[第三阶段隔离验收记录](evidence/telegram-tablet-tb321fu/13.4.4-stage3-6ab4a3f.md)对应未登录 Beta `6ab4a3f05`。新的聊天和媒体性能检查独立于历史 Release 会话列表基准。

## 1. 构建

根目录没有 `gradlew.bat`，Gradle 一律这样调用：

```powershell
java -classpath gradle/wrapper/gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain <tasks> --no-daemon --console=plain "-Dorg.gradle.jvmargs=-Xmx8g -XX:MaxMetaspaceSize=1g -Dfile.encoding=UTF-8"
```

- `adb`、`java`、`node` 已在 PATH 中。Gradle 还需要 `ANDROID_HOME` 或根目录 `local.properties` 中的 `sdk.dir` 指向本机 SDK；仅把 `adb` 加入 PATH 不够。
- 只有 Gradle 退出码为 0 且日志包含 `BUILD SUCCESSFUL` 才能安装。失败后输出目录可能仍有旧 APK，文件存在不能证明构建成功。
- 严禁执行 `:TMessagesProj:clean`，严禁修改 `TMessagesProj/jni/`。

常用任务：

| 用途 | 任务 |
| --- | --- |
| JVM 双变体单测 | `:TMessagesProj_App:testArm64DebugUnitTest :TMessagesProj_App:testAfatDebugUnitTest` |
| Debug 隔离包 + 仪器化测试包 | `:TMessagesProj_App:assembleArm64Debug :TMessagesProj_App:assembleArm64DebugAndroidTest` |
| 平板 Release 正式包 | `:TMessagesProj_App:assembleArm64Release` |
| 通用 Release 包（完整验收时另建，不装到平板） | `:TMessagesProj_App:assembleAfatRelease` |

## 2. 设备

主力测试真机为 Lenovo TB321FU（Android 16 / API 36 / arm64-v8a / 1600×2560，平时横屏使用，当前方向为 2560×1600，400dpi）。它通过无线 ADB 连接，地址是 `192.168.8.215:<动态端口>`，端口每次都可能变化。同一台电脑上常常还连着 MuMu 模拟器（`127.0.0.1:16384`），所以每条命令都必须带 `-s <serial>`。

每次开始前先取当前 serial：

```powershell
adb devices -l
$serial = (adb devices | Select-String '^192\.168\.8\.215:\d+\s+device' | Select-Object -First 1).Line.Split()[0]
```

无线 ADB 真机上不要运行 `docs/design/check-cached-chat.mjs` 或 `docs/design/check-expressive-layout.mjs`。它们会执行 `svc wifi disable`，无线 ADB 会立即断开。`node --check <文件>` 只检查语法，不会执行脚本。每个文件须单独调用，命令行上第二个文件不会被检查。

## 3. 双包隔离

两个包在同一台平板上共存：

| | Release 正式包 | Debug 隔离测试包 |
| --- | --- | --- |
| 包名 | `org.telegram.messenger` | `org.telegram.messenger.beta`（测试包 `org.telegram.messenger.beta.test`） |
| 变体 | arm64Release | arm64Debug + arm64DebugAndroidTest |
| 账号 | 已登录真实账号 | 保持未登录 |
| 允许的安装 | 只能 `adb -s $serial install -r TMessagesProj_App/build/outputs/apk/arm64/release/app.apk` | `install -r -t` 两个 APK |
| 允许的测试 | 只读 UAT、3 次冷启动、Release 性能基准、logcat 零崩溃核查 | 全量仪器化回归 |

平板上的 `org.telegram.messenger.web` 不属于本流程，不要对它做任何操作。

Release 正式包有以下禁止事项：

- 严禁 `pm clear`、卸载、`install -d` 降级。
- 严禁自动化对真实账号做任何写操作：发消息、删消息、投票、转发、解封、拨号、改资料等。
- 只读浏览时不要点开有未读消息的会话，打开会话会把已读状态同步到服务器。

## 4. 上真机前必跑

1. JVM 双变体单测：`:TMessagesProj_App:testArm64DebugUnitTest :TMessagesProj_App:testAfatDebugUnitTest`。需要重新执行而非复用缓存时，在每个单测任务后分别加 `--rerun`。
2. 平板测试先构建 `arm64Release`；完整验收必须同时构建 `arm64Release` 和 `afatRelease`，不能直接使用上次留下的 APK。对本次构建的变体运行 R8 检查，结果必须是 `0 stripped symbols`：

   ```powershell
   node docs/design/check-r8-cross-module-symbols.mjs --variant arm64Release
   # 以下仅用于双变体完整验收
   node docs/design/check-r8-cross-module-symbols.mjs --variant afatRelease
   ```

   脚本只读取 `TMessagesProj_App/build/intermediates/built_in_kotlinc/` 下对应变体的 class。若目录缺失，按报错提示重新构建，不要使用旧工具链残留的 `build/tmp/kotlin-classes/`。

   再检查 APK 里有没有过大的方法，结果必须是 `OK`。超过 255 个寄存器的方法，编译和单测都能通过，装到设备上却会在用到它时崩溃；Release 会内联，所以 Debug 包正常不代表 Release 正常：

   ```powershell
   node docs/design/check-dex-registers.mjs TMessagesProj_App/build/outputs/apk/arm64/release/app.apk
   # 以下仅用于双变体完整验收
   node docs/design/check-dex-registers.mjs TMessagesProj_App/build/outputs/apk/afat/release/app.apk
   ```

   完整验收时，分别核对 `TMessagesProj_App/build/outputs/apk/{arm64,afat}/release/` 下的 `output-metadata.json` 和 `app.apk`。两个 APK 的 `versionName` 必须与 `gradle.properties` 中的 `APP_VERSION_NAME` 一致，`versionCode` 按[构建插件](../../buildSrc/src/main/kotlin/org/telegram/plugin/TelegramBuildAppPlugin.kt)计算，当前两者均为 `APP_VERSION_CODE × 10 + 9`。用 `apksigner verify --verbose --print-certs` 逐包验签，核对签名者和体积（arm64 ≤ 38 MiB，afat ≤ 65 MiB）。再对照 `git rev-parse HEAD` 检查两个 APK 内 `META-INF/version-control-info.textproto` 的 `revision`，版本或提交不符时停止验收。验签通过不代表可以分发，发布密钥不得使用仓库里的示例密钥。

3. 跑任何真机 UI 自动化之前，先确认平板前台没有被其他应用占用，并且屏幕亮着、已经解锁：

   ```powershell
   adb -s $serial shell dumpsys activity activities | Select-String topResumedActivity
   adb -s $serial shell dumpsys power | Select-String mWakefulness
   ```

   `mWakefulness` 必须是 `Awake`。这台平板的锁屏设有密码，息屏锁定后，仪器化会在第一步就以 `Timed out: debug page` 失败（三项一起失败就先查这个）。自动化不能也不应绕过锁屏，需要人工解锁。

## 5. Debug 隔离包全量回归

先确认目标为已解锁的 TB321FU，且 Beta 的所有账号槽位均未登录。用 `adb -s $serial shell wm user-rotation` 记录原方向；如需固定横屏，结束后恢复原值，失败退出时也要恢复。检查本地两个 `output-metadata.json` 的 `applicationId` 与下方包名一致，再覆盖安装。安装失败、设备端哈希不符或用例没有对应的 `PASS` 行时停止。仪器化即使打印 `FAIL`，ADB 也可能返回 0。

```powershell
$apks = 'TMessagesProj_App/build/outputs/apk'
$packages = [ordered]@{
    'org.telegram.messenger.beta' = "$apks/arm64/debug/app.apk"
    'org.telegram.messenger.beta.test' = "$apks/androidTest/arm64/debug/TMessagesProj_App-arm64-debug-androidTest.apk"
}
foreach ($pkg in $packages.Keys) {
    $apk = $packages[$pkg]
    $metadata = Join-Path (Split-Path $apk) 'output-metadata.json'
    $info = Get-Content -Raw -LiteralPath $metadata -ErrorAction Stop | ConvertFrom-Json -ErrorAction Stop
    if ($info.applicationId -cne $pkg) { throw "Unexpected APK: $apk" }
    $hash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256 -ErrorAction Stop).Hash
    adb -s $serial install -r -t $apk
    if ($LASTEXITCODE -ne 0) { throw "Install failed: $pkg" }
    $path = adb -s $serial shell pm path $pkg | Select-Object -First 1
    if ($LASTEXITCODE -ne 0 -or $path -notmatch '^package:(/.+\.apk)$') { throw "No APK: $pkg" }
    $installed = adb -s $serial shell sha256sum $($Matches[1])
    if ($LASTEXITCODE -ne 0 -or $installed -notmatch "^$hash\s") { throw "SHA-256 mismatch: $pkg" }
}
$suites = 'default','fixture','restore','history','business','transfers','transfer-restore','permissions','navigation','route-a','daily','screens','adaptive'
$seedPid = $null
$transferSeedPid = $null
foreach ($s in $suites) {
    $extra = if ($s -eq 'default') { @() } else { @('-e', 'chat', $s) }
    $out = @(adb -s $serial shell am instrument -w @extra org.telegram.messenger.beta.test/org.telegram.debug.ReadOnlyDialogsCheck)
    $expected = if ($s -eq 'default') { 'PASS fixture UI:' } else { "PASS cached chat $($s):" }
    $pass = @($out -match '^PASS ')
    if ($LASTEXITCODE -ne 0 -or $pass.Count -ne 1 -or !$pass[0].StartsWith($expected) -or
        $out -cmatch '^(FAIL|INSTRUMENTATION_FAILED|INSTRUMENTATION_STATUS: Error)|\b(BLOCKED|SKIPPED)\b|Process crashed|Exception|Throwable|Fixes: FAILED|FATAL EXCEPTION|ANR in ') {
        $out
        throw "Instrumentation failed: $s"
    }
    if ($s -eq 'fixes') {
        $parts = @($out -cmatch '^Fixes:')
        if ($parts.Count -ne 62 -or @($parts | Sort-Object -Unique).Count -ne 62) { throw 'Expected 62 distinct fixes' }
    }
    if ($s -eq 'transfers') {
        $transfer = @($out -cmatch '^Transfers: seed in PID ')
        if ($transfer.Count -ne 1 -or $transfer[0] -cnotmatch '^Transfers: seed in PID (\d+) ') { throw 'Missing transfer seed PID' }
        $transferSeedPid = $Matches[1]
        $transfer[0]
    }
    if ($s -eq 'transfer-restore') {
        $transfer = @($out -cmatch '^Transfers: restore in PID ')
        if ($transfer.Count -ne 1 -or $transfer[0] -cnotmatch '^Transfers: restore in PID (\d+) after PID (\d+) verified' -or
            $Matches[2] -ne $transferSeedPid -or $Matches[1] -eq $transferSeedPid) { throw 'Transfer process mismatch' }
        $transfer[0]
    }
    if ($s -eq 'reading-perf') {
        $frames = @($out -cmatch '^reading-perf page=\S+ count=\d+ phase=scroll ')
        if ($frames.Count -ne 6 -or @($frames -cmatch ' dropped=0 invalid=0 complete=true ').Count -ne 6) { throw 'Incomplete frame data' }
        $frames
        if ($frames -cmatch ' withinBudget=false ') { Write-Warning 'Check frame budget separately from functional results' }
    }
    if ($s -eq 'notification-seed') {
        $seed = @($out -cmatch '^Notification seed in PID ')
        if ($seed.Count -ne 1 -or $seed[0] -cnotmatch '^Notification seed in PID (\d+) ') { throw 'Missing seed PID' }
        $seedPid = $Matches[1]
        $seed[0]
    }
    if ($s -eq 'notification-restore') {
        $restore = @($out -cmatch '^Notification restore in PID ')
        if ($restore.Count -ne 1 -or $restore[0] -cnotmatch '^Notification restore in PID (\d+) after PID (\d+) verified' -or
            $Matches[2] -ne $seedPid -or $Matches[1] -eq $seedPid) { throw 'Expected two different processes' }
        $restore[0]
    }
    $pass[0]
}
```

- `navigation` 在独立临时 SQLite 文件中验证[数据库升级和索引恢复](../../TMessagesProj_App/src/androidTest/java/org/telegram/messenger/DatabaseMigrationCheck.kt)：v177 正常升级、v179 在建完一张或两张组件表后重启，以及替换索引失败、写锁冲突、读游标占用时的回滚与重试。[通知已读回归](../../TMessagesProj_App/src/androidTest/java/org/telegram/messenger/NotificationReadCheck.kt)使用未登录 Beta 的槽位 3 及保留 ID，替换通知渲染器，调用实际存储、更新和通知队列。它还用合成回调检查补差期间的登录变化。无需登录，不向收件人发消息。
- 第三阶段与 A6、A7 分开选择。第三阶段在常规 13 套的循环前追加 `$suites += 'reliability','fixes','notification-seed','notification-restore','operations','unread','offline','forum','photo-save','forward-photo','cache-race','reading-perf'`，共 25 套，横竖屏分别执行。保持每组写入与恢复的顺序，先比对设备与本地两个 APK 哈希。每套须恰有一条匹配的 PASS，另查异常、跳过和进程崩溃。
- `forum` 会在全部未登录的 Beta 第 3 号槽使用预留合成论坛和真实存储队列，命中已有数据即拒绝。缓存清理只能使用专属临时根与独立路径表。照片故障检查只运行在未登录的隔离包。
- `compact-ops` 在 200% 系统字号下对 360dp 手机和平板各跑一次。每次检查 LTR 和 RTL 的 360dp、320dp 容器内按钮、读屏动作、单字搜索、缓存失败重试和原稿。系统分屏另跑一次，核对两个任务同时处于多窗口，并要求四组记录各自包含 `系统多窗口=true` 和 `系统字号=2.0`。TalkBack 朗读另验。
- `reading-perf` 需 API 24 以上的可见硬件加速窗口。每组往返滚动 168 步，至少 120 帧，逐一核对聊天与媒体各三种条数的采样完整性、刷新和插入后的消息 key 与偏移。PASS 只说明数据齐全和位置正确。性能另查每组 `withinBudget`，真机 Release 仍须独立测量。
- A6 和 A7 候选复验时在 `foreach` 前给常规 13 套追加 `$suites += 'reliability','fixes','notification-seed','notification-restore'`，共 17 套。下文按单项介绍的套件无需重复追加。其中 `notification-seed` 和 `notification-restore` 必须在同一个未登录 Beta 上连续运行，中间不要清数据。核对[跨进程测试](../../TMessagesProj_App/src/androidTest/java/org/telegram/messenger/NotificationRestartCheck.kt)输出中前后 PID 不同。后者检查频道清理、逐条删除、带符号话题、64 位用户、定时预览和回应。
- 后台受限检查只用隔离模拟器，记录 Beta 的 `RUN_ANY_IN_BACKGROUND` 初值。确认默认允许后临时设为 `ignore`，运行 `screens`，核对后台限制提示及电池优化白名单各自显示。在退出清理中恢复为 `default` 并重新查询。设备设置往返验证的是界面与开关，真实送达和系统回收需独立实测。
- `screens` 用私有文件和 Activity 重建检查相机结果，不打开外部相机。群组邀请用合成对象，只构造、解析接听和入会命令，不启动通话服务或请求权限。`transfers` 后紧接 `transfer-restore`。核对附件恢复日志引用了前一套的 PID，且两次 PID 不同。检查原文件字节、部分相册和下一条文字，旧版附件未明确确认放弃时应保留原稿。
- A6 另核对 `business` 中的长日志和交接标记冲突，`transfers` 中的相册失败、单项重试、缩略图迟到、同路径上传的取消和失败回调、删除查库期间前序组失败及媒体确认迟到，以及 `fixes` 中两个普通论坛话题和主会话草稿的隔离。论坛测试使用本地保存和请求序列化，第二台设备仍需单独验收。
- 可选的 [`stability`](../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/StabilityCheck.kt) 不计入上面的 13 项。确认没有通话、设备仍满足第 4 节条件后，在 `foreach` 前加一行 `$suites += 'stability'`。同一进程播放本地视频 180 轮，期间重建 Activity 36 次。保留该项的 `$out` 核对 `Soak:` 输出：基线、每 15 轮及请求 GC 后共 14 个样本，都应有 `players=0 videoFds=0`。总 FD 和内存另看趋势。
- [第一阶段可靠性回归 `reliability`](../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/DailyDriverCheck.kt) 独立于常规 13 项。执行日常主力候选版验收时，在 `foreach` 前加一行 `$suites += 'reliability'`。使用临时 SQLite 和本机草稿，覆盖部分提交、密聊序列化、回执、附件与评论确认。`transfers` 和 `transfer-restore` 另验证进程重启前后附件与下一条文字的归属。第一阶段候选提交 `28bef2b5` 已在 `emulator-5586` 上完成这三套以及 `business` 的复验，结果见[第一阶段复验记录](evidence/telegram-tablet-tb321fu/13.4.4-phase1-28bef2b.md)。
- 可选的 [`fixes`](../../TMessagesProj_App/src/androidTest/java/org/telegram/debug/AuditFixesCheck.kt#L68) 也不计入常规 13 项。在 `foreach` 前加一行 `$suites += 'fixes'` 即可执行。`7a374a931` 登记了 54 个分项，覆盖 12 月 15–17 日的外链、键盘、阅读、输入、发送、媒体、通知、登录和频道修复，含最近表情、分享卡片、回复原文、入群和清缓存。2026-12-22 加了查看页 3 项、机器人话题 1 项，聊天页和其他页面的排版 2 项，以及点在消息文字上 1 项；12 月 23 日加了会话列表 1 项，现在是 62 项。只跑名称里含某段文字的分项时加 `-e part <文字>`，例如 `-e part viewer`，此时的 PASS 只代表这几项。第一阶段候选提交已在 `emulator-5586` 上逐项通过 54 项。设备验收时保留分项输出，核对最后的 `PASS cached chat fixes:` 及中途的失败记录。详见[第一阶段复验记录](evidence/telegram-tablet-tb321fu/13.4.4-phase1-28bef2b.md)和[日常可用性盘点](daily-use-review-2026-12-20.md)。
- 在 MuMu 上改用 `afatDebug` 的两个 APK，并给每一项加 `-e ime known-mumu-no-keyboard-window`。它的输入法没有系统键盘窗口，`fixture` 和 `business` 会跳过键盘位置检查，输出中出现 `SKIPPED` 属于正常。
- MuMu 的音频输出比实际时间快一倍：`dumpsys media.audio_flinger` 标称 48000 Hz，每秒却消耗约 95500 帧。有声音的视频和音乐在它上面按两倍速度播放，不要当成应用的问题。

Runner 是 `org.telegram.messenger.beta.test/org.telegram.debug.ReadOnlyDialogsCheck`，不带 `-e chat` 时跑的是 default。部分失败路径会把截图写到应用私有目录。取回前核对文件时间，避免误用上次的截图：

```powershell
adb -s $serial exec-out run-as org.telegram.messenger.beta cat files/readonly-failure.png > failure.png
```

这台平板横屏只有 1600px 高，部分控件会落在可滚动区域之外。`route-a` 和 `business` 已改成先滚动再查找；新写的检查也要按这个方式处理，不能假设目标已经在屏幕上。

## 6. Release 正式包只读验收

### 6.1 覆盖安装前核对版本

```powershell
adb -s $serial shell dumpsys package org.telegram.messenger | Select-String versionCode
Get-Content TMessagesProj_App/build/outputs/apk/arm64/release/output-metadata.json | Select-String versionCode
```

- 新包的 versionCode 必须大于或等于已安装版本，否则 `install -r` 会以 `INSTALL_FAILED_VERSION_DOWNGRADE` 失败。失败后不要降级，也不要卸载。
- 跨版本升级（比如 12.10.1 → 13.4.4）会迁移真实账号的本地数据库。升级后不卸载就退不回旧版，所以先征得账号主人同意。
- 签名不一致时会以 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` 失败，此时同样停止，不要卸载。
- MuMu 上的正式版也登录了真实账号，同样只能覆盖安装和只读浏览，改用 `afatRelease` 的 APK 和 `--variant afatRelease` 的符号检查。
- 验收时只打开 Telegram 官方公开频道（`adb shell am start -a android.intent.action.VIEW -d 'tg://resolve?domain=telegram' -p org.telegram.messenger`），不订阅；不打开原有会话，也不播放其中的媒体。会话列表顶部的语言提示卡留给账号主人自己选。

### 6.2 冷启动 3 次

```powershell
$t0 = (adb -s $serial shell date +%s).Trim() + '.000'
$act = (adb -s $serial shell cmd package resolve-activity --brief org.telegram.messenger | Select-Object -Last 1).Trim()
1..3 | ForEach-Object {
    adb -s $serial shell am force-stop org.telegram.messenger
    Start-Sleep 2
    adb -s $serial shell am start -W -n $act | Select-String 'TotalTime|WaitTime'
    Start-Sleep 5
}
```

### 6.3 Release 性能基准

```powershell
$perf = ([uri]"$env:TEMP\tg-perf\").AbsoluteUri
node docs/design/bench-expressive-perf.mjs adb $serial org.telegram.messenger $perf --x=0.25
```

- 运行前，应用要停在会话列表首页。
- 每次采样用新的临时目录，避免误读上次的结果。脚本默认写入的 `docs/design/evidence/telegram-adaptive-perf/` 是已入库目录，不要覆盖。
- 横屏平板是多栏布局，屏幕中间是空白的会话详情区，所以要用 `--x=0.25` 把滑动位置放到左侧会话列表上。脚本会按当前屏幕方向换算坐标；如果一帧都没渲染，脚本会直接报错，这时说明滑动位置不对。
- 门槛：P90 ≤ 16.6 ms，P95 ≤ 22 ms，卡顿率 < 5%。用原始帧数计算比例后判定，不用四舍五入的展示值。只对非 debuggable 包下结论。
- 检查脚本退出码，不能只看 `perf-summary.json`。进程级帧统计或内存字段缺失、卡顿帧多于总帧数、分位数倒置时停止验收。不要用单个窗口的统计补齐进程数据。

### 6.4 只读 UAT

- 只查看会话列表、设置页（含去广告开关是否存在，不切换）、没有未读的会话（例如收藏夹）。
- 每一步都只用系统返回键退出。

### 6.5 零崩溃核查

不要用 `logcat -c` 清空系统日志，而是按冷启动前记录的 `$t0` 只看之后的日志：

```powershell
adb -s $serial logcat -b crash -d -T $t0 | Select-String 'Process: org\.telegram\.messenger,'
adb -s $serial logcat -b main,system -d -T $t0 | Select-String 'ANR in org\.telegram\.messenger |FATAL EXCEPTION'
```

这台平板的崩溃缓冲会被厂商服务 `vendor.qti.qvirt-service_rs` 的链接错误刷屏（那是系统问题，不算我们的崩溃），旧记录可能很快被挤掉。所以再查一次持久保存的 dropbox 记录，核对测试开始之后有没有本包的条目：

```powershell
# 多个过滤条件取交集；把三个互斥标签拼在同一条命令里会漏报。
foreach ($tag in 'data_app_crash','data_app_anr','data_app_native_crash') {
    adb -s $serial shell dumpsys dropbox --print $tag | Select-String '^\d{4}-\d\d-\d\d |^Process: org\.telegram\.messenger\s*$'
}
```

测试时段内不应出现 `org.telegram.messenger` 的崩溃或 ANR 条目。注意只看本包，`.beta`、`.web` 的条目要分开判断。

## 7. 证据存放

- 含真实聊天内容的截图、`uiautomator dump` 产生的 XML 和 logcat，只能放在临时目录（如 `$env:TEMP`），不入仓。
- 在平板上生成的文件（例如 `/sdcard/*.xml`、`/sdcard/*.png`），取回后立即删除。
- 用设备时间单独记录最终回归的起止点。对 Beta 同样分别查三个 DropBox 标签，并核对 logcat 和 `dumpsys activity exit-info org.telegram.messenger.beta` 的时间与原因。不要把修复前的断言失败或仪器化结束时的 `FORCE STOP` 当成本轮应用崩溃。
- 仓库只保存脱敏结论、验收提交和 APK 哈希，不提交原始设备日志。

## 8. 通过 ssh 远程执行时

- 把 bash 脚本通过标准输入交给 ssh 执行时（例如 `ssh host bash <<'SH'`），脚本里的 `adb shell` 会把后面剩下的脚本当作自己的输入读走，导致后续命令不执行。每条 `adb` 命令都要加上 `< /dev/null`。PowerShell 7 没有这个问题。
- 长时间的 Gradle 构建和全量回归不要挂在一次 ssh 会话上，交给能跨会话保持的后台任务执行。
