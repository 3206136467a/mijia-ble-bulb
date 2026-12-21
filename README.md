# 米家 BLE Mesh 灯泡独立控制 App (`com.blebulb.app`)

轻量级纯原生 Android 控制端（零第三方依赖、零 Gradle、约 145 KB），专为 **米家 LED 灯泡蓝牙 Mesh 版 (`yeelink.light.mbulb3`)** 打造，复刻米家三页界面，并通过 **FE95 `miot-mesh-login` + `mi.miot.ble` (`0101`/`0102`) AES-CCM YGLC 协议** 实现手机直连控灯与真实状态回读，内置 **GitHub Releases 自动更新**。

## 核心功能

- **米家风格三页 UI**
  - **主控页**：随色温/亮度实时渲染的动态环境光渐变背景、连接状态条、电源开关、无滑块圆角胶囊亮度条、色温入口、「我的模式」4 组可自定义预设、定时（延时关灯）与情景模式入口。
  - **情景模式页**：完整内置官方 8 种预设（亮度50%、亮度25%、婴儿模式、阅读模式、夜间阅读、高效工作、家的温暖、防蓝光）。
  - **色温调节底部弹窗**：2D 斜向 2700K–6500K 渐变拾色板，支持实时拖动调节与「我的模式」亮度+色温编辑持久化。
- **完整灯光协议与设置（右上角 `⋮`）**
  - 开关 (`03 06`)、亮度 1–100% (`03 01`)、色温 2700–6500K (`03 02`)
  - 延时关灯 0–60 分钟 (`03 03`)、凌动™开关 (`03 05`)、通电默认状态 (`03 0B`)
  - 小米账号登录（账号密码 / 短信 OTP / 米家扫码）：复用 OTP `identity_session/context`、支持图形验证码输入、展示 70022 会话诊断；本地持久化会话并自动拉取 `gatt_ltmk` 与设备列表
- **GitHub 自动更新**
  - 启动时静默检查（可在「设置 -> 应用更新」中开关），也支持手动检查更新
  - 三层查询兜底：GitHub Releases REST API → 仓库 `raw` `update.json` → `/releases/latest` 302 重定向解析
  - 流式下载实时进度 + APK 魔数与 **SHA-256 完整性校验** + Android 原生 `PackageInstaller` 会话无感调起更新（兼容 Android 7–15 / `targetSdk 35`）

## 通过 GitHub 推送更新（两种方式）

仓库已配置 `.github/workflows/release.yml` 与统一签名 Secrets，推送后会自动编译、使用与现有安装一致的证书签名（覆盖安装保留登录态）、发布 GitHub Release 并同步 `update.json`。

### 方式 1：本地一条命令推送（推荐）

```powershell
pwsh -File scripts/publish-release.ps1 -VersionName 1.0.4 -VersionCode 5 -Notes "修复 OTP 会话复用与强化更新包哈希校验"
```

### 方式 2：在 GitHub 网页直接点按钮推送

1. 打开仓库 **Actions** → **Build & Publish Update** → 点击 **Run workflow**
2. 填入新的 `version_name`（如 `1.0.4`）、递增的 `version_code`（如 `5`）和更新日志
3. 点击运行，等待约 30 秒发布完成，手机端打开 App 即可收到自动更新弹窗

## 本地构建（无需 Gradle）

需要 JDK 17/21 与 Android SDK（`build-tools` + `platforms/android-34`）：

- **Windows (PowerShell 7+)**:
  ```powershell
  pwsh -File build.ps1
  ```
- **Linux / macOS**:
  ```bash
  export ANDROID_HOME=/path/to/android-sdk
  bash scripts/build.sh
  ```

> 签名说明：正式发布密钥不会提交到 Git 仓库。本地签名可通过环境变量 `ANDROID_KEYSTORE_PATH` / `ANDROID_KEYSTORE_PASS` / `ANDROID_KEY_ALIAS` 或未入库的 `keystore.local.env` 配置；GitHub Actions 通过仓库 Secrets（`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASS`、`ANDROID_KEY_ALIAS`）注入同一密钥。

## 本次本地构建记录

- APK：`蓝牙灯泡_ble-bulb-1.0.4.apk`；版本 `1.0.4`（versionCode `5`），大小 `148,602` 字节。
- SHA-256：`eb376e15d8fc525f7e3ea73f06a4800102adaa6cacd4c6701879f554bef0cbf6`。
- 本地 APK 不是 GitHub Release；`update.json` 保留远端 Release 元数据，不能将本地哈希误认为已发布版本。更新器现要求清单提供格式有效且匹配的 SHA-256，否则拒绝安装。
- 签名证书 SHA-256：`fbb61aefa72fb1e5d3a657e88c377e5de0b34e3273956ea687374f2d65eb765c`；已执行 `apksigner verify` 与 `zipalign -c`。
- 当前 ADB 没有在线设备（无线调试已关闭），本轮未重新安装真机；历史 BLE 控灯验证仍有效，本轮新增 OTP/图形验证码与更新器哈希严格校验改动尚未完成真机回归。

## 项目源码

完整工程位于同目录 `project`，包含 Android 原生源码、资源、构建脚本、发布工作流和更新器源码。`build/` 仅放本机临时测试代码，不属于交付源码。

## 免责声明

本项目仅用于个人智能家居设备本地控制与学习研究。
