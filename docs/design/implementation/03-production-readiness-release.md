# 阶段 3 实现文档：工程化推进到“正式可用”与 Release 化

> 历史方案。本阶段的旧 UI 回退方案已在阶段 05 移除。 [当前基线](../README.md) · [阶段索引](README.md)

- **阶段定位**：打通“本地开发里程碑 → 远端 CI 护航 → 真机端到端验收 → 从 `src/debug` 迁入正式 Release（带受控开关与崩溃熔断）”的全工程链路，使 Expressive 界面达到主力机正式安装可用标准。
- **前置基线**：
  - 本地 `master` 当前位于 `7ac635f5c`（领先 `origin/master` 4 个里程碑提交）；
  - 完整 `afatRelease` 基线体积 `73.38 MB`（无 Compose，见 [telegram-route-a-plus.md](../telegram-route-a-plus.md)）；
  - 阶段 3.1（推远端 + CI 强化）可随时独立先做；阶段 3.2–3.3 建议在阶段 1（或阶段 1+2）完成后执行。

---

## 1. 子任务 3.1：远端同步与 GitHub Actions CI 升级

### 1.1 推送本地里程碑提交与标签
当前本地 `master` 有 4 个未推送提交（`68dec8ca1`、`6682d7b0d`、`e5eeb9199`、`7ac635f5c`）及对应 4 个 `milestone/*` tag：
1. 执行推送前自检：`git status --short`、`git diff --check`、`git log origin/master..HEAD --oneline`。
2. 推送主分支与里程碑标签：
   ```bash
   git push origin master
   git push origin milestone/expressive-launcher-permissions \
                   milestone/expressive-ui-polish \
                   milestone/expressive-route-a \
                   milestone/expressive-reactions-search-release
   ```
3. 核验 GitHub Actions 云端 `Build` workflow 绿灯通过。

### 1.2 升级 `.github/workflows/build.yml`
现状 [build.yml](../../../.github/workflows/build.yml) 仅编译 `:TMessagesProj_App:assembleAfatDebug` 并上传产物，存在测试代码失修与 Release 回归不可见的风险。建议拆分为以下 CI 检查步骤：

1. **常规 Push / PR Job（`build-debug-and-checks`）**：
   - `./gradlew :TMessagesProj_App:assembleAfatDebug :TMessagesProj_App:assembleAfatDebugAndroidTest --stacktrace`（确保业务与全部 Instrumentation 回归测试始终可编译）；
   - 若尚未迁出 `src/debug`：追加校验 `./gradlew :TMessagesProj_App:dependencies --configuration afatReleaseRuntimeClasspath` 断言输出中不含 `androidx.compose` 且无 `FAILED`；
   - 运行 Node 自动化脚本语法检查：`node --check docs/design/check-cached-chat.mjs docs/design/check-expressive-layout.mjs docs/design/check-readonly-dialogs.mjs`；
   - 上传 `telegram-afat-debug` APK 产物。
2. **Release 验证 Job（`build-release-verify`，在 `tag: milestone/*`、`release/*` 或手动 `workflow_dispatch` 触发）**：
   - 执行 `./gradlew :TMessagesProj_App:assembleAfatRelease --stacktrace`（签名前置：从 GitHub Secrets 注入 `RELEASE_STORE_PASSWORD` / `RELEASE_KEY_ALIAS` / `RELEASE_KEY_PASSWORD` 或使用仓库内调试签名配置并在日志显式标注签名指纹）；
   - 使用 Android SDK `apksigner verify --verbose` 校验 v1/v2 签名；
   - 输出 APK 字节数、SHA256 与基线对比（`73.38 MB`）至 `$GITHUB_STEP_SUMMARY`，超预算自动标黄预警。

---

## 2. 子任务 3.2：真机端到端验收清单（阻断 Release 化的必过门禁）

此前 API 21 / API 35 / API 36 自动化均在**未登录隔离 AVD** 运行，以下 6 类真实场景必须使用**真机 + 专用测试账号 / 私有测试群**人工完成并记录证据（归档至 `docs/design/evidence/real-device-uat/`）：

| 编号 | 验收场景 | 具体检查项 | 通过标准 |
| --- | --- | --- | --- |
| **UAT-01** | 登录、多账号与退出清理 | 冷启动登录（含两步验证）→ 自动进新版首页；添加第二账号并在多账号间切换；单账号退出与全账号退出 | 登录后直达真实会话列表；切换账号草稿/筛选/未读零串号；退出后 `expressive_chat_drafts` 与 `files/expressive-attachments/` 对应目录彻底清理 |
| **UAT-02** | 密码锁与生物识别门禁 | 开启应用密码锁 → 退后台锁屏 → 从桌面与通知栏唤醒 | 锁屏期间绝不展示新版聊天内容或自动跳过解锁页；解锁后精确恢复原停留页面或外部 Intent 目标 |
| **UAT-03** | 系统入口与外部 Intent | 点击系统通知消息、外部浏览器 `t.me/...` 链接、从相册分享图片到 Telegram（`ACTION_SEND`） | `LaunchActivity.isExpressiveHomeAllowed` 正确抑制自动首页接管，准确落到目标聊天/分享页；返回后可回到新版首页 |
| **UAT-04** | 真实网络写操作闭环 | 在「收藏消息」与专用测试群执行：文字发送、回复、多图/视频/文件/语音发送与中途取消、断网失败后重试原消息、编辑、转发、删除、Reaction 切换、拉取云端缺失历史、显式标为已读 | 每项与 Telegram 另一端（Desktop/Web）实时一致；失败重试复用原 `random_id` 无重复消息；原生富文本草稿冲突时不被覆盖 |
| **UAT-05** | 弱网与长时间驻留 | 飞行模式切换、切后台 30 分钟后进程被杀恢复、息屏播放音频与切前台恢复视频 | 离线可读缓存并清晰提示；进程重建后恢复阅读锚点、未提交草稿与附件队列；无 `ANR` 或 `AndroidRuntime` 异常 |
| **UAT-06** | 本分支自有功能联动 | 去广告开关、下载速度提升（对比实测下载速率）、防撤回/阅后即焚重复查看/受保护内容、频道 Reaction 排行（含未读范围） | 全部功能在 Expressive 入口与原版入口行为一致，无崩溃或配置不同步 |

---

## 3. 子任务 3.3：从 `src/debug` 迁移至正式 Release（受控 Feature Flag）

### 3.1 源码与资源迁移清单
1. **代码迁移与命名规范化**：
   - 将 `TMessagesProj_App/src/debug/java/org/telegram/debug/` 下的 14+ 个业务 Kotlin 文件迁移至 `TMessagesProj_App/src/main/java/org/telegram/ui/expressive/`，包名统一改为 `package org.telegram.ui.expressive`。
   - **类名清理**：`ExpressiveDebugFragment` 更名为 `ExpressiveHomeFragment`；将开发期的虚构“林晓”交互演示模式剥离至 `src/debug` 调试扩展或仅在 `BuildConfig.DEBUG` 下通过调试菜单可见，正式版不再暴露假数据 UI。
2. **API 21 兼容性资源同步迁移（关键防坑）**：
   - 将 `TMessagesProj_App/src/debug/res/drawable-{mdpi,hdpi,xhdpi,xxhdpi}/compose_panel_shadow.png` 同步迁移至 `TMessagesProj_App/src/main/res/`（背景：此前在 [telegram-launcher-navigation.md](../telegram-launcher-navigation.md) 证实 API 21 系统解码原生 20×1 lossless WebP 会返回 `null` 导致 `Theme.createChatResources` NPE）。
   - 同步验证 `TMessagesProj_App/src/main/res/` 与 `TMessagesProj` 资源合并无冲突。

### 3.2 受控 Feature Flag 与崩溃自愈熔断
1. **`SharedConfig.java` 新增持久化开关**：
   - 在 `TMessagesProj/src/main/java/org/telegram/messenger/SharedConfig.java` 中参照 `adFreeEnabled` 模式新增：
     ```java
     public static volatile boolean expressiveUiEnabled = false;
     public static void setExpressiveUiEnabled(boolean enabled) { ... }
     ```
   - 初期正式版默认 `false`（由用户在原版 `SettingsActivity` 顶层开关手动开启体验，或经完整 UAT 后再决定是否改为默认 `true`）；Debug 变体可保持默认 `true` 便于持续开发。
2. **宿主钩子去 `BuildConfig.DEBUG` 限制**：
   - 修改 [MainTabsActivity.java](https://github.com/525300887039/Telegram/blob/7ac635f5ca42d9a19c3fefa29701576c91f6bf16/TMessagesProj/src/main/java/org/telegram/ui/MainTabsActivity.java#L283-L294)：
     - 删除 `if (!BuildConfig.DEBUG) return;`，替换为 `if (!SharedConfig.expressiveUiEnabled) return;`；
     - 反射目标更新为 `org.telegram.ui.expressive.ExpressiveLauncher`；
     - 保留 `catch (ClassNotFoundException ignored)`，确保未包含 Expressive 模块的马甲模块（`TMessagesProj_AppHuawei`、`TMessagesProj_AppStandalone`、`TMessagesProj_AppHockeyApp`）继续零侵入运行原版。
   - 修改 [LaunchActivity.java](https://github.com/525300887039/Telegram/blob/7ac635f5ca42d9a19c3fefa29701576c91f6bf16/TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java#L1558-L1572)：
     - 保持 `org.telegram.messenger.DEBUG_EXPRESSIVE` Intent 仅在 `BuildConfig.DEBUG` 下响应，防止正式版被外部 Intent 调起调试模式。
3. **启动崩溃自动熔断机制（防锁死保护）**：
   - 在 `ExpressiveLauncher` 接入进程级保护：
     - 进入 `ExpressiveHomeFragment` 时在 `SharedPreferences("expressive_guard")` 写入 `pending_launch_ts = SystemClock.elapsedRealtime()`，首帧绘制完成并存活 `5 秒` 后清零计数；
     - 若下次启动发现未清零（说明上次在 5 秒内崩溃/强退），累加 `consecutive_crash_count`；当 `consecutive_crash_count >= 2` 时，自动调用 `SharedConfig.setExpressiveUiEnabled(false)` 回退至原版 Telegram 首页，并弹出 Toast 提示「检测到新版界面异常，已自动切回原版，可在设置中重新开启」。

### 3.3 Gradle 依赖与 Material 3 版本收敛
修改 [TMessagesProj_App/build.gradle](../../../TMessagesProj_App/build.gradle#L19-L27)：
1. 将以下依赖由 `debugImplementation` 调整为 `implementation`：
   - `androidx.compose.material3:material3`
   - `androidx.compose.foundation:foundation`
   - `androidx.fragment:fragment:1.5.7`（与宿主已解析版本严格一致）
2. **Material 3 版本评估与锁定**：
   - 当前为 `1.5.0-alpha01` + `foundation:1.8.1` + Kotlin `2.1.0`。
   - 迁移到正式版前，核对 Google Maven 是否有包含 Expressive API 的更高稳定版/Beta/RC 版本；升级前必须重跑 API 21 + API 35 全量回归与 minSdk 21 Dex/Desugaring 校验，绝不盲升破坏 API 21 兼容。
3. **关闭不必要调试工具进 Release**：
   - 确保 `ui-tooling` 等仅调试依赖绝不进入 `implementation`；确认 `buildFeatures.compose = true` 在 Release 构建下开启 Compose 编译器优化（Strong Skipping 默认随 Kotlin 2.1 启用）。

### 3.4 R8 / ProGuard 规则完善
核查 [TMessagesProj/proguard-rules.pro](../../../TMessagesProj/proguard-rules.pro)（注意当前配置有 `-dontoptimize` 与 `-dontobfuscate`，但 R8 **代码压缩 shrinking 仍然生效**）：
- 必须新增显式 `-keep` 规则保护反射入口与序列化模型，防止 R8 将看似未直接引用的 Expressive 入口裁掉：
  ```proguard
  # Expressive UI reflective bridge from TMessagesProj MainTabsActivity / LaunchActivity
  -keep class org.telegram.ui.expressive.ExpressiveLauncher {
      public static void onHomeResumed(org.telegram.ui.MainTabsActivity, boolean);
  }
  -keep class org.telegram.ui.expressive.ExpressiveHomeFragment {
      public <init>();
      public <init>(boolean);
  }
  ```
- 若后续评估启用混淆（移除 `-dontobfuscate`），额外补充 Compose `Composable` lambda 与 `kotlinx.coroutines` 规则并在 Release 包上实测全链路。

### 3.5 Release 打包体积与性能门禁
迁移完成后必须执行完整 Release 工程验收并记录对比表：

| 指标 | 迁移前基线（无 Compose） | 迁移后验收红线 | 验证命令 / 方法 |
| --- | --- | --- | --- |
| `afatRelease` APK 体积 | `73.38 MB` | `<= 78.5 MB`（Compose 增量控制在 `+5 MB` 以内） | `./gradlew :TMessagesProj_App:assembleAfatRelease` + `apkdiff.py` 逐项核对 Dex/资源增量 |
| 签名校验 | v1/v2 通过 | v1/v2/v3 通过 | `apksigner verify --verbose app.apk` |
| 关闭 Flag 时冷启动耗时 | 原版基线 | 零额外回归（Compose 类未初始化） | `adb shell am start -W` 采样 5 次中位数 |
| 开启 Flag 时冷启动耗时 | MuMu Debug `1550ms` | Release 显著低于 Debug 且不劣于原版 `+150ms` | 真机/模拟器 `am start -W` + `gfxinfo` |
| 无崩溃退出与开关往返 | — | 设置中开/关 `expressiveUiEnabled` 连续切换 10 次无泄漏、无 NPE | 人工 + `dumpsys meminfo` 复核 |

---

## 4. 完成定义（DoD）

- [ ] 本地全部里程碑提交与 tag 已推送至 `origin`，GitHub Actions 强化后的工作流绿灯通过。
- [ ] 真机端到端 UAT-01 至 UAT-06 全部通过并归档测试报告。
- [ ] Expressive 源码与 API 21 阴影 PNG 资源完成迁移至 `src/main`，接入 `SharedConfig.expressiveUiEnabled` 与崩溃自愈熔断。
- [ ] `:TMessagesProj_App:assembleAfatRelease` 构建、R8 压缩、`apksigner verify` 与 `apkdiff.py` 体积审计全部达标；在实机安装 **Release APK** 验证“开关关闭 → 原版无感知；开关开启 → Expressive 正常启动并可随时切回原版”。
