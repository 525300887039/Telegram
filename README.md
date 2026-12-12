# TG Expressive for Android

TG Expressive is an **unofficial fork** of [Telegram for Android](https://github.com/DrKLO/Telegram). It uses the Telegram core with a standalone Jetpack Compose / Material 3 Expressive interface. Both Debug and Release use `ExpressiveActivity` and require Android 6.0 (API 23) or newer.

[项目现状与文档导航](docs/design/README.md) · [构建与真机测试](docs/design/telegram-device-testing.md) · [历次实现方案](docs/design/implementation/README.md)

## Creating your Telegram Application

Telegram asks developers building third-party clients to follow these requirements:

1. [**Obtain your own api_id**](https://core.telegram.org/api/obtaining_api_id) for your application.
2. Avoid the Telegram name or make it clear that your app is unofficial.
3. Do not use the official logo (white paper plane in a blue circle) as your app's logo.
4. Follow Telegram's [security guidelines](https://core.telegram.org/mtproto/security_guidelines) and protect users' data and privacy.
5. Publish your source code in accordance with the [license](LICENSE).

### API, Protocol documentation

Telegram API manuals: https://core.telegram.org/api

MTproto protocol manuals: https://core.telegram.org/mtproto

### Compilation Guide

Use JDK 17, Android SDK 36, Build Tools 36.0.0, NDK 27.2.12479018 and CMake 3.22.1. Use the Gradle wrapper in this repository. For Windows PowerShell, see the [device testing guide](docs/design/telegram-device-testing.md).

1. Clone this fork with its submodules. If you already have a checkout, run only the last command from the repository root:
   ```bash
   git clone https://github.com/525300887039/Telegram.git
   cd Telegram
   git submodule update --init --recursive --depth=1
   ```
2. Set `ANDROID_HOME` or add `sdk.dir` to the root `local.properties`. Set `TELEGRAM_API_ID` and `TELEGRAM_API_HASH` in that ignored file or as Gradle project properties. [The core module](TMessagesProj/build.gradle) reads them at build time.
3. Build the isolated Debug APK and run its JVM tests:
   ```bash
   ./gradlew :TMessagesProj_App:assembleArm64Debug :TMessagesProj_App:testArm64DebugUnitTest
   ```
   The APK is `TMessagesProj_App/build/outputs/apk/arm64/debug/app.apk` (`org.telegram.messenger.beta`). Keep it signed out for instrumentation tests.

Before distributing an APK, replace the sample signing and Firebase configuration with your own. The [app module](TMessagesProj_App/build.gradle) uses `TMessagesProj/config/release.keystore` and the Gradle properties `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD` and `RELEASE_STORE_PASSWORD`. Register your Release and Debug application IDs in [Firebase](https://console.firebase.google.com/) for messaging and supply matching `google-services.json` files. Never commit private keys, passwords or API credentials.

### Localization

The Expressive UI has [English](TMessagesProj_App/src/main/res/values/expressive_strings.xml) and [Simplified Chinese](TMessagesProj_App/src/main/res/values-zh-rCN/expressive_strings.xml) resources. For upstream translations, see [Telegram Translations](https://translations.telegram.org/en/android/).
