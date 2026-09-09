# API36 模拟器使用本地 Clash

2026-09-08：`tg_api36` / `emulator-5582` 已配置模拟器级 TCP 代理 `http://127.0.0.1:7897`，对应本机 Clash Verge 的 mixed-port。未修改 Clash 配置，也未清除 Telegram 或 AVD 数据。

代理地址由运行在 Windows 上的模拟器进程使用，因此这里使用 `127.0.0.1`。Android 的 `global http_proxy` 仍为空。模拟器级 HTTP CONNECT 转发涵盖 Telegram 原生 TCP 连接；本轮未验证 UDP/通话。

当前 AVD 开启虚拟移动数据、关闭 Wi-Fi。相同代理下，Wi-Fi 路径的普通 HTTP 检查返回 502；切换到移动数据路径后，设备内请求 example.com 返回 200，connectivitycheck.gstatic.com/generate_204 返回 204。未定位 Wi-Fi 路径内部缺陷，当前通过移动数据路径恢复连接。

Clash 的只读连接状态中，已观察到 `qemu-system-x86_64.exe` 连接 Telegram `149.154.175.55:443`，下载 356 bytes、上传 1012 bytes。这是连接层证据；未读取或记录验证码。用户随后反馈仍无法登录，确认当前阶段通过、账号验证改由后续真机完成，停止将模拟器登录作为开发前置条件。

模拟器关闭后，可用保存的启动脚本重新启动（需保持 Clash 运行）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File C:\D-backup\code\tg\Telegram\docs\design\start-api36.ps1
```

Wi-Fi 开关保存在 AVD 数据中。如果之后手动启用了 Wi-Fi，可以在启动完成后恢复本轮验证的通道：

```powershell
$adb = "$env:LOCALAPPDATA\tg-android-tools\sdk\platform-tools\adb.exe"
& $adb -s emulator-5582 shell svc data enable
& $adb -s emulator-5582 shell svc wifi disable
```
