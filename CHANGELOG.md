# 微信助手 Lite (`wx-helper-lite`) 更新日志

适用环境：**libxposed API 102** / 微信 `com.tencent.mm`（`arm64-v8a`）

---

## 版本演进记录

### v1.2.0 (`versionCode 4`)

- 修复微信 `8.0.81+` 防撤回已拦截但不显示灰字提示的问题：强化 `MsgInfoStorage` 高频捕获与 `doRevokeMsg` 内主动实例/字段扫描，兼容 1/2/3 参插入及直写本地 SQLite `message` 表兜底，自动触发 `doNotify()` 刷新聊天界面，兼容 `o61.u.d(6参)` 等新签名并跳过自己主动撤回，同时在运行状态与复制诊断中提供脱敏提示结果。
- 新增 **底栏净化**（默认关闭）：支持隐藏底部「发现」「通讯录」或隐藏整个底栏（保留微信原生左右滑动切换，不提供单独隐藏「微信」和「我」的选项），监听布局刷新防止红点反弹，关闭或热重载后立即恢复原样。
- 修复微信 `8.0.81+` 设置页入口回退右上角 ActionBar 的问题：补齐 `MainSettingsUI` 继承链与生命周期兜底，新增列表外层 `LinearLayout`/`FrameLayout` Wrapper 嵌入策略；并新增 **首页右上角「＋」菜单快捷入口**（默认开启，可独立开关）。
- 全量弹窗统一为 22dp 圆角卡片风格：重写防撤回提示文案页（支持 `+ {type}` 及默认/简洁/俏皮快捷预设胶囊）、运行状态详情页、底栏净化配置页与骰子/猜拳选择弹窗，彻底移除系统默认 `AlertDialog`，并完善热重载时的 Hook 卸载与视图清理。

### v1.1.1 (`versionCode 3`)

> **⚠️ 升级提示（已更新正式签名）**：自 `v1.1.1` 起已切换为固定正式签名，后续所有版本均可直接覆盖升级。若此前安装的是 `v1.0.0` / `v1.1.0`（临时 debug 签名），本次请**先卸载旧版模块再重新安装**，并在 LSPosed 管理器中重新启用模块、勾选微信作用域后重启微信（微信内已保存的模块开关与设置不会丢失）。

- 修复微信 8.0.76 等混淆版本下「语音转发」提示 `弹窗Hook失败` 的问题：在 `VoiceForwardHook` 中显式纳入通过 `"is swiping, PASS tryShow"` 定位到的混淆弹窗方法，与主菜单净化 Hook 保持一致。
- 强化语音转发 API 定位与回调链路：`stopRecord`/`startRecord`/`getAmrFullPath`/`SceneVoiceService` 增加类内锚点与多种参数形态回退，补充 `SubCoreVoice` 实例 getter 及唤醒结果校验；扩展语音气泡菜单标题与 `MsgInfo` 搜索深度，覆盖 `MMFragmentActivity`/`MMActivity`/`LauncherUI`/`ChattingUI`/`Activity` 的 `onActivityResult` 与 `Select_Contact` 提取；在运行状态中新增非隐私弹窗与 API 形态诊断信息。
- 新增 `CHANGELOG.md` 并在 Release 工作流中自动展示对应版本更新内容。

### v1.1.0 (`versionCode 2`)
- 新增 **语音转发**：聊天界面长按语音消息即可通过「转发语音」打开微信原生联系人选择页，一键单选或多选转发至好友/群聊。
- 新增 **骰子 / 猜拳自定义**：支持「发送时弹窗现选」与「固定预设值」双模式，自定义骰子点数与猜拳手势。
- 升级 `DexResolver` 支持字符串子串、多调用点与方法签名匹配。

### v1.0.0 (`versionCode 1`)
- 初始化开源精简版微信助手 Lite（独立包名 `com.wxhelper.lite`），基于 GNU GPL v3.0 协议开源。
- 集成 **微信防撤回**（支持 `{type}` 自定义文案与 `:push` 进程同步）、**朋友圈动态长截图（仿 WX 动态长截图体验）**、**朋友圈视频转发**、**聊天菜单净化**。
- 集成跨进程 `DexCacheStore` 版本缓存、原生「我 → 设置 → 微信助手 Lite」融合入口，以及一键 **「复制脱敏诊断」** 功能。
