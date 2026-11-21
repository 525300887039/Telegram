# 新版聊天权限资料加载

状态：debug 实现、构建、API21/API36隔离回归与已登录MuMu实际UI验证完成。承接用户要求补齐 [MuMu 已登录验证](telegram-mumu-account-validation.md) 中“请先打开原会话”的使用限制。授权读取必要会话权限元数据，不发送消息、不主动加载云端消息历史或下载媒体。

## 实现

新增 debug `ChatPermissions.kt`。进入新版聊天后，缺少完整用户/群组资料时自动请求；论坛缺少话题列表时读取首批最多100个话题，进入具体话题时按ID重新核对关闭/隐藏状态。显示加载状态，整体20秒超时，失败保留聊天/草稿并提供“重试加载权限”，不后台无限重试。资料尚未就绪时文字、媒体及原消息重试均不能交接发送器。

请求复用 Telegram TL `users.getFullUser`、`messages.getFullChat`、`channels.getFullChannel`、`messages.getForumTopics`/`getForumTopicsByID` 与指定账号 ConnectionsManager。检查原生 `loadFullUser/loadFullChat/loadTopics/reloadTopics` 后发现它们还会同步已读值、加载贴纸/其他媒体资料、持久化话题响应消息，且回调不核对登录时期。因此本轮采用 debug 内元数据专用请求，避免上述附加流程。

每次请求开始及回调交付均检查 slot/userId/loginTime 和锁定状态；ChatKey 包含 dialog/topic，离开目标取消协程和原生请求，响应返回后再次核对协程有效性才写入共享元数据。账户退出事件沿用现有页面观察，失效结果不交付UI。UI暂停取消自动加载；恢复后尚未完成的资料可重新加载。所有状态只存活于当前聊天，未改全局 selectedAccount。

完整群资料使用原生 `putChatFull`，用户/群基本资料用 `putUsers/putChats`。`putChatFull`可能更新本机翻译可见性缓存，不发送设置修改。`TL_community` 的 putChat 会触发完整原生loader，故不写入这种附带对象，该特殊社区保留原版入口提示。原生 UserFull 没有无副作用 setter，故新取的 UserFull 留在当前 ChatKey 的业务对象中，作为权限核对来源。已加载的原生完整资料继续复用；这不是每次发送前都强制联网刷新。

用户被屏蔽、Premium接收限制与收费限制取本轮响应和当前controller资料的限制并集，旧缓存不能覆盖新响应放宽权限，新通知资料也不能被本机快照掩盖。必要时离开重进可清除较保守的会话快照。群权限、频道发帖、慢速模式、话题关闭/隐藏、付费、发送身份、账号/锁定、原生草稿冲突和提交防重仍按原规则判断；发送前及异步准备后继续重新检查。新增 channelRightsUpdated 观察，禁用状态随原生权限通知重新计算。

话题响应可能附带 messages，本实现不读取或持久化这些 messages。新增话题通过 `onTopicCreated(..., false)` 只放入内存并通知；已存在话题保留真实 startMessage，仅更新 closed/hidden/title。新增 startMessage 与原生 `processTopics` 的回退方式相同，仅由服务端已返回的话题ID、目标peer和标题构造路由对象，不代表加载了历史正文。首批之外的话题分页/搜索不在本轮范围。

没有拿缺少资料当作允许发送；基本peer尚不可用或请求被服务器拒绝时明确失败。真实权限限制继续显示原说明。完整资料已有缓存时不重复请求，权限新鲜度仍依赖正常账号通知与最终服务器校验。

## 验证

`ReadOnlyDialogsCheck -e chat permissions` 调用新增 `ChatPermissionsCheck.kt`，两台未登录任务设备均通过：成功、失败、重试、20秒生产边界对应的短超时测试、取消、账号失效、目标销毁、重复并发加载去重，以及新/旧UserFull之间屏蔽、Premium和付费限制冲突。该检查不联网、不写真实账号controller。实际网络适配成功路径由下述MuMu检查覆盖；服务器故障、用户退出与晚到回调的真实网络竞态仍未端到端验证。

两设备另重跑 `fixture,restore,business,transfers,transfer-restore`，覆盖缓存聊天、本机草稿确认落盘后另进程恢复、原生草稿/提交锁、媒体参数和附件提交副本恢复。API21既有视频播放仍明确BLOCKED，其余适用项目通过；API36包括本机视频在内通过。本轮未重跑独立history/navigation全量或大字号矩阵，没有完整release构建。

[API21最终结果](evidence/telegram-permissions/api21/final-result.txt) · [API36最终结果](evidence/telegram-permissions/api36/final-result.txt)。两台设备均为320×640/density160/字号1.0，网络恢复原Wi-Fi关闭、虚拟数据开启；最终AndroidRuntime未见错误。

### 已登录 MuMu 实际验证

仅对用户现有账号执行主APK `install -r`，保留数据与登录；没有安装测试APK或运行Instrumentation。安装前在同一真实群记录“发送权限资料尚未加载，请先打开原会话”；安装后从桌面新版列表直接打开该群，元数据自动加载，旧提示消失，无需打开原版。第二个真实会话同样完成；第三个会话返回并显示“当前没有发送文字的权限”，证明真实限制继续生效。未输入文字，空草稿发送按钮仍禁用，不把消除缺资料提示说成真实发送通过。

MuMu API32、1440×2560、density360。新装包SHA与交付副本一致；当前Telegram进程AndroidRuntime无fatal记录；最后回到新版首页。未退出/清数据/修改通知权限或网络设置，未编辑草稿、发送消息、主动下载媒体。正常后台同步未关闭。包含真实账号内容的截图/XML/日志仅保存在本机Temp `tg-mumu-private-validation/permissions-*`，仓库仅保留[脱敏验证结果](evidence/telegram-permissions/mumu-result.json)，不写会话名称、账号ID、联系方式或消息内容。

真实用户私聊完整UserFull加载、论坛超过100话题、真实服务器超时/拒绝与账号切换竞态未在MuMu逐项验证；相关状态分支有隔离检查和代码校验，不能代替真实全场景验收。

## APK 与构建身份

[最终构建](evidence/telegram-permissions/build.log)52秒成功，118 tasks（16 executed / 102 up-to-date）；后续无产品或测试源码修改。[签名](evidence/telegram-permissions/signature.txt) v1/v2通过。首轮静态/实例 `getInputChannel` 参数类型编译错误已修复，未交付失败产物。

- 主APK：`TMessagesProj_App/build/outputs/apk/afat/debug/app-expressive-permissions.apk`，135,631,264 bytes，SHA256 `a162a43fae04ec598339fdf1059b87a86963f109c0f5143c747181789756c93c`。[身份记录](evidence/telegram-permissions/app-apk.json)。正常 `app.apk` 与命名副本字节一致，MuMu现已安装此版本。
- 测试APK：181,347 bytes，SHA256 `f3963feda9e9867ad1d0434945fb165dd2c405bcc9093e2656f7ffdb63d5e8c2`。[身份记录](evidence/telegram-permissions/test-apk.json)。仅供未登录任务设备。

本轮实现仅debug/androidTest及测试驱动/文档，无新依赖或共享生产Java改动；上一轮尚未提交的启动导航改动原样保留。未提交或暂存Git。先前 `app-expressive-launcher.apk` 仍为上一阶段副本，不应当作当前权限修复版本。
