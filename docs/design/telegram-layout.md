# Debug 页面字号与 RTL 适配

当前只读阶段已按用户决定通过，账号验证移至后续真机。本专项已完成：API21/API36 的 320dp 窄屏、200% 字号、LTR/RTL、输入区避让键盘与混排长名称检查通过；API36 常规字号宿主回归通过。

后续主 APK 已加入缓存聊天、分页及 [本机媒体查看器与文字业务接入](telegram-media-business.md)，最新身份和验证范围见该记录；本文保留当时适配版本的身份，字号/RTL 结果不自动覆盖后续新增页面。

## 实现

- Compose 根节点使用 Telegram 的 `LocaleController.isRTL`，与宿主自己管理语言方向的方式一致。未修改宿主 Manifest 的 `supportsRtl=false`。
- debug fragment 使用既有 `EdgeToEdgeSupportMode.FULL` 接口接收系统边距；Scaffold/TopAppBar 与输入区分别处理系统栏和 IME，传递并消费 padding，避免重复留白。
- 标题与副标题保持单行，超长省略，避免窄屏 200% 字号将副标题挤成三行。
- Android 21–22 的状态栏、21–25 的导航栏只支持浅色图标，debug 页为这些系统栏保留黑色底色。
- `LocaleController` 的语言切换和远程语言更新两处，改为复制当前 `Configuration` 再设置 locale；原来创建空配置会令旧版 Android 的应用字号回到 1.0。这是本轮唯一新增的共享源码改动，会影响这些语言配置路径的所有调用者；Compose UI 和测试依赖仍在 debug 范围。

首次检查捕获状态栏区域侵入：可用区域顶部为 24px，关闭文字顶部为 22px；标题也进入状态栏。原因是宿主默认 NONE 模式消耗系统边距，Compose 无法为自绘顶部栏留出状态栏空间。首次失败结果和截图保存在 [证据目录](evidence/telegram-layout/)。

## 复现

沿用已有 Instrumentation，通过 `-e layout ltr` / `-e layout rtl` 选择字号布局检查。检查在载入配置后拒绝已登录设备，不改账号或语言包；待宿主初始化后再临时设置 RTL 标志、打开新的 debug 页，结束时恢复。布局中的会话样本是纯内存数据。

安装主 APK 和测试 APK 后运行：

```text
node docs/design/check-expressive-layout.mjs <adb路径> emulator-5582
```

脚本将系统字号设为 2.0，分别检查 LTR/RTL 的实际 debug 页面与同组件长文本列表，保存结果和截图。API21 修改字号后需重启以应用到 Resources，脚本会完成重启。为防止远程语言回调覆盖临时 RTL 标志，测试期间关闭设备网络，结束后恢复原字号和网络开关并重新打开正常 debug 页面。检查覆盖：

- 启动前和宿主页面初始化后，实际 `Resources.Configuration.fontScale` 均为 2.0，不能仅以 settings 数据库数值代替渲染验证。

- 关闭/主题按钮与标题位于系统可用区域，无重叠，RTL 下位置对调。
- 输入框与发送按钮位于实际可见 IME 上方，RTL 下发送按钮移到左侧；返回先收键盘并保留聊天。
- 中文、阿拉伯文、希伯来文混排长名称与五位未读数量不相互覆盖，账号顺序和徽标随 RTL 对调。

结果、设备环境和截图记录在 [telegram-layout](evidence/telegram-layout/)。API21 早期 LTR 检查只断言启动前字号，页面初始化后实际已被重置，旧 PASS 结果标为 `superseded-ltr-insufficient-font-assertion.txt`，不计入通过；新版断言与共享配置修复针对这一问题。RTL 启动检查的早期失败也保留。

## 最终结果与产物

| 检查 | API21 | API36 |
| --- | --- | --- |
| 宿主启动后实际字号为 2.0，顶部控件不进入系统栏 | 通过 | 通过 |
| LTR/RTL 导航、输入框/发送按钮、账号/未读徽标方向 | 通过 | 通过 |
| 可见 IME 上方保留输入框与发送按钮，返回先收键盘 | 通过 | 通过 |
| 混排长会话名称与五位未读数不重叠 | 通过（内存数据） | 通过（内存数据） |
| 常规字号下原有草稿/回复、关闭、重开、模拟发送 | 本轮未跑全流程 | 通过 |

[API21 LTR](evidence/telegram-layout/api21/ltr-result.txt) / [RTL](evidence/telegram-layout/api21/rtl-result.txt)，[API36 LTR](evidence/telegram-layout/ltr-result.txt) / [RTL](evidence/telegram-layout/rtl-result.txt)，[常规字号宿主回归](evidence/telegram-layout/host/result.txt)。截图已人工复查：API21 使用浅色主题，API36 使用深色主题；列表自动截图可能保留搜索框焦点与 IME，键盘和纯列表组件截图分别记录各自状态。未在本轮重复做两设备的完整主题交叉矩阵。

最终主 APK 135,631,272 bytes，SHA256 `94d81af30fa710e6d1ee98cee7ba2e5bf8ffffb22ae7835f281ffe4ab49c8689`；测试 APK 58,080 bytes，SHA256 `fc8f8eb5b4f1c9b065d8d921cbca0d686b0f3186b438cad626f1ac861776b8ed`。最终增量构建 36 秒成功（118 tasks，13 executed / 105 up-to-date）；共享语言源码改动首次构建耗时 3 分 26 秒。记录：[构建](evidence/telegram-layout/build.log)、[主 APK 身份](evidence/telegram-layout/app-apk.json)、[测试 APK 身份](evidence/telegram-layout/test-apk.json)、[签名](evidence/telegram-layout/signature.txt)。v1/v2 签名验证通过，构建仍有 SDK XML 版本与测试中旧 Android checked 属性的非致命警告。

两个设备 AndroidRuntime 日志均无错误条目。脚本结束时已恢复原字号 1.0 和各自网络开关；临时 RTL 标志随测试结束恢复，并重新打开正常 debug 页。`git diff --check` 与 Node 脚本语法检查通过。

当前检查不等同于完整翻译、TalkBack 导航、横屏/平板、真机或真实业务验证；远程语言更新分支采用同样的配置保留修复，但未模拟服务器推送验收。API21 此 AVD 未显示屏幕导航按钮；旧版导航栏深色底色路径仍需有软件导航栏的真机检查。未构建或验收完整 release APK。
