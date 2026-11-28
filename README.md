<p align="center">
  <img src="assets/netpilot_icon.svg" width="96" height="96" alt="NetPilot Icon" />
</p>

<h1 align="center">NetPilot</h1>

<p align="center">
  基于 Root 守护进程的 Android Wi-Fi 自动化 VPN 控制工具，主打适配 <strong>sing-box for Android (SFA)</strong>。
</p>

## 核心特性

- **纯 Root 后台常驻**：自动化引擎与网络监听运行在 `libsu` `CATEGORY_DAEMON_MODE`（`uid 0`）独立守护进程中；划掉应用卡片后仍持续生效，重新打开界面通过直连广播秒级回连。
- **事件驱动监听**：基于 `/system/bin/ip monitor link addr` 实时感知 `wlan` / `tun` 变化，配合 `cmd wifi status` 与 `dumpsys connectivity` 精确收敛状态。
- **按顺序匹配的 Wi-Fi 规则**：支持指定 SSID（多选 / 从已保存 Wi-Fi 选取）、任意其他 Wi-Fi、无 Wi-Fi 以及默认兜底规则，可为每条规则单独设置防抖延迟（`debounceSeconds`）。
- **人工操作让路**：检测到用户在规则外手动开关 VPN 时自动暂停该规则并让路，直到命中规则发生变化或手动恢复。
- **可扩展适配器**：默认适配 `sing-box for Android`（`io.nekohasekai.sfa`），核心状态机与接口以 `VpnAdapter` 抽象以便扩展更多客户端。
- **Material Design 3 界面**：Edge-to-Edge 动态取色、FlClash 风格概览卡片与快捷设置磁贴（QS Tile）。

## 运行前提

- Android 12+（`minSdk = 31`）
- 已授予 Root 权限（KernelSU / Magisk）
- 已安装 [sing-box for Android](https://github.com/SagerNet/sing-box-for-android)（`io.nekohasekai.sfa`）

## 目录结构

```text
├── app/        # Android UI、Root 守护进程、SFA 适配器与 AIDL 接口 (io.github.netpilot)
├── engine/     # 纯 Kotlin 规则求值、解析器与 Reconciler 状态机（附带 JVM 单元测试）
└── assets/     # 应用图标原始 SVG 资源
```

## 构建与测试

### 1. 环境准备

在项目根目录创建 `local.properties` 指定 Android SDK 路径（勿提交到版本库）：

```properties
sdk.dir=/path/to/Android/Sdk
```

如需为 Release / Debug 包配置签名，可在 `local.properties` 中追加：

```properties
signing.storeFile=/path/to/release.keystore
signing.storePassword=your_store_password
signing.keyAlias=your_key_alias
signing.keyPassword=your_key_password
```

也可通过环境变量 `NETPILOT_STORE_FILE`、`NETPILOT_STORE_PASSWORD`、`NETPILOT_KEY_ALIAS`、`NETPILOT_KEY_PASSWORD` 传入。

### 2. 运行命令

```bash
# 运行引擎单元测试
./gradlew :engine:test

# 构建 Debug APK 与 Lint 检查
./gradlew :app:assembleDebug :app:lintDebug

# 构建 Release APK（已启用 R8 混淆与资源压缩）
./gradlew :app:assembleRelease :app:lintVitalRelease
```

## GitHub Actions 自动构建与发布

- **CI（`.github/workflows/ci.yml`）**：每次推送或 PR 到 `main` 时自动运行 `:engine:test`、`:app:assembleDebug`、`:app:lintDebug` 并上传 Debug APK Artifact。
- **Release（`.github/workflows/release.yml`）**：推送 `v*` 标签或手动触发 `workflow_dispatch` 时构建 Release APK 并生成 `SHA256SUMS.txt`；携带版本标签时自动创建 GitHub Release。

如需自动签名发布的 Release APK，请在 GitHub 仓库的 **Settings → Secrets and variables → Actions** 中配置以下 Repository Secrets（未配置时默认产出 `-unsigned.apk`）：

- `NETPILOT_KEYSTORE_BASE64`：`base64 -w0 release.keystore` 的输出内容
- `NETPILOT_STORE_PASSWORD`：Keystore 密码
- `NETPILOT_KEY_ALIAS`：密钥别名
- `NETPILOT_KEY_PASSWORD`：密钥密码

触发发布示例：

```bash
git tag v0.1.0
git push origin v0.1.0
```
