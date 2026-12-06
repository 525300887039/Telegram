# TG Expressive 后续四阶段实现文档总览

本目录承接里程碑 `7ac635f5c`（`milestone/expressive-reactions-search-release`，见 [路线 A 扩展与 Release 校验记录](../telegram-route-a-plus.md)），将后续最核心的四项演进工作按推荐实施顺序拆分为可直接落地执行的工程文档。

---

## 推荐执行顺序与文档索引

| 顺序 | 实现文档 | 核心目标 | 建议里程碑标签 | 前置依赖 |
| --- | --- | --- | --- | --- |
| **1** | [01-daily-chat-experience.md](01-daily-chat-experience.md)<br>日常聊天体验补齐 | 会话长按/多选操作、新建 FAB、全局云端搜索、消息多选批量操作、真实副标题/回复跳转/置顶条/滚底按钮/草稿回写、相册多选与语音/表情面板、频道 Reaction 排行与隐私控制挂载 | `milestone/expressive-daily-experience` | 当前基线 `7ac635f5c` |
| **2** | [02-screen-coverage-expansion.md](02-screen-coverage-expansion.md)<br>扩展新版页面覆盖面 | 强类型 `ExpressiveDestination` 导航栈、会话/群/频道资料页与共享媒体、群组/话题/频道管理（对齐 HTML v0.4）、Expressive 联系人页、Expressive 设置页与本分支增强开关专卡 | `milestone/expressive-screen-coverage` | 阶段 1（建议） |
| **3** | [03-production-readiness-release.md](03-production-readiness-release.md)<br>工程化推进到正式可用与 Release 化 | 推送 4 个本地里程碑与强化 CI、真机 6 大场景 UAT 验收、源码与 API 21 阴影 PNG 迁入 `src/main`、`SharedConfig.expressiveUiEnabled` 开关、启动崩溃熔断、R8 Keep 规则与体积/冷启动门禁 | `milestone/expressive-release-ready` | 3.1 可随时先做；3.2–3.3 建议在阶段 1 或 1+2 后执行 |
| **4** | [04-adaptive-performance-compatibility.md](04-adaptive-performance-compatibility.md)<br>大屏适配、性能与兼容性补齐 | 实时窗口宽度三档布局（含 `>= 840dp` 双栏及 `LaunchActivity` 平板容器协作）、Bitmap `LruCache` / 通知节流 / Compose 稳定性优化与 Release 帧率基线、API 21 全量回归复测、TalkBack 与硬件键盘审计 | `milestone/expressive-adaptive-perf` | 阶段 2 导航栈（双栏依赖）；性能与 API 21 可与阶段 3 并行 |

---

## 阶段间依赖关系

```mermaid
flowchart LR
    Base["当前基线 7ac635f5c\n(src/debug + 13项API35回归)"] --> P1["阶段 1：日常聊天体验补齐"]
    Base -. "可随时独立先做" .-> P3_1["阶段 3.1：推远端 + CI强化"]
    P1 --> P2["阶段 2：扩展新版页面覆盖面\n(统一导航栈 + 资料/管理/联系人/设置)"]
    P1 --> P3_2["阶段 3.2–3.3：真机 UAT + 迁入 src/main\n(Feature Flag + 崩溃熔断 + R8)"]
    P2 --> P3_2
    P2 --> P4_1["阶段 4.1：大屏/折叠屏三档双栏"]
    P3_2 --> P4_2["阶段 4.2–4.4：Release 性能基线\nAPI21 全量复测 + TalkBack 无障碍"]
    P4_1 --> P4_2
```

---

## 全局红线（所有阶段共同遵守）

1. **账号与锁屏安全**：任何控制器写入或 TL 网络请求前，必须在主线程校验 `permissionIdentityValid(key)` 与 `UserConfig.selectedAccount == slot`；严禁跨账号串草稿/串数据或绕过密码锁。
2. **可测试性一致**：新业务能力统一通过回调注入接口接入 UI，确保未登录隔离 AVD 可零网络跑通全状态机自动化测试，不在真实账号上自动执行写操作。
3. **API 21 向下兼容**：严格遵守 `minSdkVersion 21` 与 `CoreLibraryDesugaring` 边界；迁入 `src/main` 时必须一并迁移 `compose_panel_shadow.png` 四套密度资源。
4. **可回退与零锁死**：阶段 3 之前保持 Release 依赖零 Compose；阶段 3 正式接入后提供 `SharedConfig.expressiveUiEnabled` 一键切回原版与连续崩溃自动熔断保护。
5. **证据驱动验收**：每个阶段封板前均需通过构建、签名校验、自动化回归（含截图目视复核）并打上对应 `milestone/*` 标签。
