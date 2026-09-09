# API21 / API36 与输入法验证

评审状态：用户明确反馈“通过”，本轮 API21/36 与基础输入连接验证已确认。确认不覆盖第三方完整拼音输入法或 Telegram 生产集成。

本轮范围已完成：独立 Expressive APK 在官方 AOSP API21、API36 模拟器安装启动，并验证系统键盘与中文 InputConnection 边界。不是 Telegram 生产集成验收，也不是第三方拼音输入法全量兼容认证。

| 检查 | API21 | API36 |
| --- | --- | --- |
| 设备 getprop 实际版本 | 21 / emulator-5580 | 36 / emulator-5582 |
| APK 安装、冷启动 | 成功 | 成功 |
| AOSP LatinIME 实际可见及英文输入 | 通过，截图 | 通过，截图 |
| 输入区位于键盘上方 | 通过，截图 | 通过，截图 |
| 第一次返回收键盘，第二次回列表 | 通过，逐步截图 | 通过，逐步截图 |
| nihao → 你好 组合替换 | 通过 | 通过 |
| commitText 后不重复 | 你好 | 你好 |
| 换行、再次提交、删除一字 | 你好\n你 | 你好\n你 |
| 收键盘、后台、force-stop、重启再入聊天 | 中文两行草稿恢复 | 中文两行草稿恢复 |
| 最终状态自动断言 | PASS | PASS |

证据在 `evidence/api21-ime/`、`evidence/api36-ime/`：system-keyboard.png、keyboard-hidden.png、back-list.png、chinese-composition.png、restored-draft.png、draft.xml、result.txt。截图为320×640设备画面，未据此宣称字体放大/平板适配完成。

## 方法及复现

系统键盘：进入林晓，点击输入框，观察真实 LatinIME 面板；输入 a，按返回一次确认键盘消失且聊天仍在，再按一次确认回列表。API36需在独立设备开启 show_ime_with_hard_keyboard=1，否则主机键盘模式会隐藏软键盘。

中文测试：启用本工程 `:testime`，选择 `local.tg.testime/.ProbeIme`。进入聊天清空英文草稿，依次点击 Compose、Candidate、Commit、Newline、Commit、Delete。每一步读取 debug 应用私有 Preferences 中的实际草稿核验替换与提交，不以截图替代状态检查。点击 Hide，回桌面，force-stop 应用后重新启动并进入林晓。预期草稿恰为 `你好\n你`。

`check-ime.mjs` 是最终状态的可运行检查，不是假装自动完成所有手势：

```
node docs/design/android-feasibility/check-ime.mjs <adb.exe> emulator-5580 21
node docs/design/android-feasibility/check-ime.mjs <adb.exe> emulator-5582 36
```

它核对真实API版本、前台应用和完整中文草稿，保存截图及原始XML。两条命令均通过。测试后两台独立设备已恢复 `com.android.inputmethod.latin/.LatinIME`，测试IME仍安装但不再选中。

## 工具和问题处理

- Android Emulator 37.1.11，WHPX可用；官方系统镜像 API21 x86_64 r05、API36 x86_64 r02。安装于任务目录 `C:/Users/no525/AppData/Local/tg-android-tools`，AVD名 tg_api21/tg_api36，无需修改Telegram minSdk。
- 下载使用官方仓库并校验SHA1：emulator `54fa750822ff462d57e04fc8e98e60f08df2bb61`，API21 `9078a095825a69e5e215713f0866c83cef65a342`，API36 `829c076e8ff448a336097ae25a355b495ba36e2c`。Windows curl曾TLS失败，Git自带curl成功；API36断点续传后整体校验通过。
- 手动解压 emulator 缺 package.xml，按官方版本信息补本地SDK登记；AVD由avdmanager创建。默认5555端口被MuMu占用，改用5580/5582并核验getprop版本，未将MuMu API32算成API21。
- API21 uiautomator将中文节点输出为问号，而且没有提供可用的IME节点；因此弃用原先依赖中文节点的全自动断言，采用截图定位的真实点击与私有草稿XML核验。未降低“中文必须正确保存”的要求。
- 样例系统栏更新从每次重组的SideEffect收窄到LaunchedEffect(dark)，已重新编译安装。此调整避免重复配置，不能声称它解决了MuMu键盘问题：MuMu修复后依然无可见键盘。
- MuMu的搜狗包实际为系统定制nemu-vinput-pack，mInputShown=true但截图无键盘；此前API32基于该标志的IME判断不构成可见键盘通过证据。官方API21/36证据补足本轮检查。
- 测试IME在API36的底行曾被导航栏覆盖，已添加测试面板底部留白；它无网络权限，无输入日志，不是完整拼音引擎。

## 保留边界

真实中文内容确实通过InputConnection组合与提交，但候选为测试键盘固定值；尚未测Gboard/搜狗完整拼音词库、联想、多候选选择、语音输入、emoji组合、RTL、硬件快捷键、折叠屏、200%字号及生产长列表性能。应用的中文IME基本连接路径已验证，这些扩展不能自动视为通过。
