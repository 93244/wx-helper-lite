# 微信助手 Lite (`wx-helper-lite`)

纯净、轻量、无侵入的微信体验增强 Xposed 模块，基于 **libxposed API 102** 与 **DexKit** 构建，专注于纯本地界面与交互优化，不涉及支付接口或网络伪造发包。

---

## 核心功能（均支持在设置页独立开关）

1. **微信防撤回**
   - 拦截消息撤回并保留原消息，自动写入本地灰字提示，支持同步至 `:push` 进程。
   - 支持自定义提示文案及 `{type}` 占位符，自动识别并替换为 `图片`、`语音`、`视频`、`表情`、`位置`、`名片`、`卡片/文件` 等消息类型。
2. **朋友圈动态长截图（仿 WX 动态长截图体验）**
   - 仿 WX 微信模块相关交互实现：在朋友圈长按带图或图文+视频动态，自动解密并竖向拼接高清原图。
   - 提供拼接进度提示、预览弹窗，以及一键发送给好友、发朋友圈或调用系统分享保存。
3. **朋友圈视频转发**
   - 在朋友圈长按纯视频或图文+视频动态，点击「转发给好友」，优先直取本地已缓存视频文件，免去重复下载。
4. **聊天菜单净化**
   - 支持按标题勾选隐藏聊天长按弹窗中不常用的原生按钮（内置「推荐隐藏」预设，并自动收集真实弹窗菜单项供后续配置）。
5. **语音转发**
   - 在聊天界面长按语音消息即可通过注入的「转发语音」菜单项，直接调用微信原生联系人选择页转发给单个或多个好友/群聊，保留原始语音气泡与时长显示。
6. **骰子 / 猜拳自定义**
   - 默认支持「发送时弹窗现选」，点击表情时自由指定骰子点数（1–6 点）或猜拳手势（剪刀/石头/布），亦可切换为「固定预设值」模式直接发出。

---

## 工程设计亮点

- **现代 Xposed 架构**：原生适配 `libxposed API 102`（支持 `staticScope` 与 `autoHotReload`）。
- **DexKit 动态适配 + 精准版本缓存**：
  - 按微信版本、APK 元数据及进程名分片隔离缓存（主进程 / `:push` 独立存储，互不覆盖）；
  - 方法缓存同时记录并匹配**返回类型 + 参数列表 + 非桥接优先**，精准还原混淆与泛型桥接方法；
  - 支持空结果负缓存（`__NONE__` 哨兵），版本未变更时冷启动 **0 次打开 DexKit**；
  - 所有模块共享同一个 `DexResolver` 会话，且初始化全程在后台守护线程异步执行，不阻塞微信主线程启动。
- **原生融合设置面板**：自动嵌入「微信 → 我 → 设置 → 微信助手 Lite」（深浅色模式自适应），并支持在「运行状态」弹窗中一键**复制脱敏诊断信息**（自动剔除 `talker`、`svrId` 等个人隐私标识，方便公开提 Issue 排查）。

---

## 环境要求

- **Android**：Android 8.1+（`minSdk 27`，`arm64-v8a`）
- **Xposed 框架**：支持 **libxposed API 102** 的现代 LSPosed / 衍生管理器
- **宿主微信**：`com.tencent.mm`（已实测至 Android 微信 8.0.76+）

---

## 安装与使用

1. 从 [Releases](https://github.com/93244/wx-helper-lite/releases) 下载最新 `WxHelperLite-api102-v*.apk` 安装（模块默认隐藏桌面图标）。
2. 在 LSPosed 管理器中启用「微信助手 Lite」，并确认仅勾选作用域 **微信（`com.tencent.mm`）**。
3. 强行停止并重新打开微信。
4. 进入微信 **「我 → 设置 → 微信助手 Lite」** 即可按需配置各项开关与隐藏菜单项。

---

## 本地构建与 CI 固定签名说明

### 本地编译 Release APK

需要 JDK 17/21 与 Android SDK（`compileSdk 35`）：

```bash
gradle assembleRelease --no-daemon
```

编译产物位于 `app/build/outputs/apk/release/app-release.apk`。

### GitHub Actions 自动发版（可选固定签名）

工作流 [`.github/workflows/release.yml`](.github/workflows/release.yml) 会在推送 `v*` 标签或手动触发 `workflow_dispatch` 时自动编译 APK，并从 [`CHANGELOG.md`](CHANGELOG.md) 自动提取对应版本更新内容发布至 Release 页面。

- 默认无需配置即可自动回退使用临时 `debug` 签名。
- 如希望公开发布版本支持用户直接覆盖升级，可在仓库 **Settings → Secrets and variables → Actions** 中添加以下 4 个 Secret：
  - `SIGNING_KEY_BASE64`（`.jks` / `.keystore` 文件的 Base64 字符串）
  - `SIGNING_STORE_PASSWORD`
  - `SIGNING_KEY_ALIAS`
  - `SIGNING_KEY_PASSWORD`

---

## 免责声明 & 开源协议

- 本项目仅供 Android Hook 技术学习、研究与个人体验优化使用，严禁用于任何商业用途或违反法律法规及第三方服务条款的行为。
- 本项目基于 [GNU General Public License v3.0](LICENSE) 开源，任何基于本项目的修改或再分发须遵循相同协议并开放源码。
