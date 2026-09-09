param([int]$ProxyPort = 7897)

$ErrorActionPreference = 'Stop'
$tools = Join-Path $env:LOCALAPPDATA 'tg-android-tools'
$env:ANDROID_HOME = Join-Path $tools 'sdk'
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:ANDROID_AVD_HOME = Join-Path $tools 'avd'

# Emulator-level proxy covers native TCP connections, including Telegram.
# Start when tg_api36 is stopped; existing AVD data is preserved.
# This AVD uses virtual mobile data with Wi-Fi disabled: its Wi-Fi proxy
# returned HTTP 502, while the mobile path passed HTTP 200/204 checks.
Start-Process (Join-Path $env:ANDROID_HOME 'emulator/emulator.exe') -ArgumentList @(
    '-avd', 'tg_api36', '-port', '5582', '-no-snapshot',
    '-gpu', 'swiftshader', '-no-audio',
    '-http-proxy', "http://127.0.0.1:$ProxyPort"
) -RedirectStandardOutput (Join-Path $env:TEMP 'tg-api36-login-out.log') `
  -RedirectStandardError (Join-Path $env:TEMP 'tg-api36-login-err.log')
