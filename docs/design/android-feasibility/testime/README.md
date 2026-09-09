# 输入连接测试键盘

仅用于独立模拟器验证，无网络权限，不记录输入。不是拼音引擎，不替代搜狗/Gboard等真实输入法的候选词和词库兼容性检查。

六个按钮通过实际 InputConnection 调用 setComposingText("nihao")、setComposingText("你好")、commitText("你好")、换行、deleteSurroundingText(1,0) 和 requestHideSelf。标签使用英文，绕过 API21 uiautomator 将中文节点变成问号的问题。输入区是否上移必须看实际截图，不能仅依据 mInputShown=true。

构建 `:testime:assembleDebug`，安装后执行 `adb -s SERIAL shell ime enable local.tg.testime/.ProbeIme` 与 `ime set local.tg.testime/.ProbeIme`。只在任务独立设备启用，完成后恢复原系统输入法。
