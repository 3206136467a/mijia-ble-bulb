# 米家 BLE Mesh 灯泡独立控制 App (`com.blebulb.app`)

轻量级纯原生 Android 控制端（零第三方依赖、零 Gradle、约 150 KB），专为 **米家 LED 灯泡蓝牙 Mesh 版 (`yeelink.light.mbulb3`)** 打造，复刻米家三页界面，并通过 **FE95 `miot-mesh-login` + `mi.miot.ble` (`0101`/`0102`) AES-CCM YGLC 协议** 实现手机直连控灯与真实状态回读，内置 **GitHub Releases 自动更新**。

## 核心功能

- **米家风格三页 UI**
  - **主控页**：随色温/亮度实时渲染的动态环境光渐变背景、连接状态条、电源开关、无滑块圆角胶囊亮度条、色温入口、「我的模式」4 组可自定义预设、定时（延时关灯）与情景模式入口。
  - **情景模式页**：完整内置官方 8 种预设（亮度50%、亮度25%、婴儿模式、阅读模式、夜间阅读、高效工作、家的温暖、防蓝光）。
  - **色温调节底部弹窗**：2D 斜向 2700K–6500K 渐变拾色板，支持实时拖动调节与「我的模式」亮度+色温编辑持久化。
- **完整灯光协议与设置（右上角 `⋮`）**
  - 开关 (`03 06`)、亮度 1–100% (`03 01`)、色温 2700–6500K (`03 02`)
  - 延时关灯 0–60 分钟 (`03 03`)、凌动™开关 (`03 05`)、通电默认状态 (`03 0B`)
  - 小米账号登录（账号密码 / 短信 OTP / 米家扫码）：复用 OTP `identity_session/context`、支持图形验证码输入、展示 70022 会话诊断；本地持久化会话并自动拉取 `gatt_ltmk` 与设备列表
- **桌面快捷组件**：两格宽的主屏小组件，分别提供“开灯”和“关灯”；点击后由 `connectedDevice` 前台服务直接连接已保存设备并发送明确电源指令，不启动主界面，也不依赖当前灯光状态。通知显示连接和执行结果；组件操作需要先在 App 中完成设备配置并授予蓝牙连接权限。YGLC 帧构造和通知解析可用 `tests/WidgetPowerSelfTest.java` 做 JVM 自测。
- **离家自动关灯（实验）**：固定绑定已选灯泡，每 30 秒核对并续写灯泡自身 2–10 分钟倒计时；只在真实回读确认灯泡已开时续期，灯泡关闭时只轮询、不自动开灯。手动关灯会清除并回读设备倒计时；前后台交接使用同一个 BLE 前台服务。Android Doze、厂商省电策略、蓝牙断连或服务被系统停止时仍可能中断，页面和通知会显示最后确认状态。
- **GitHub 自动更新**
  - 启动时静默检查（可在「设置 -> 应用更新」中开关），也支持手动检查更新
  - 三层查询兜底：GitHub Releases REST API → 仓库 `raw` `update.json` → `/releases/latest` 302 重定向解析
  - 流式下载实时进度 + APK 魔数与 **SHA-256 完整性校验**；校验通过后由只读 APK Provider 授权系统安装器读取，并由前台 Activity 通过 `startActivityForResult` 打开 `INSTALL_PACKAGE` 安装确认页（Android 8+ 需允许本应用安装未知应用）

## 通过 GitHub 推送更新（两种方式）

仓库已配置 `.github/workflows/release.yml` 与统一签名 Secrets，推送后会自动编译、使用与现有安装一致的证书签名（覆盖安装保留登录态）、发布 GitHub Release 并同步 `update.json`。

### 方式 1：本地一条命令推送（推荐）

```powershell
  pwsh -File scripts/publish-release.ps1 -VersionName 1.0.16 -VersionCode 17 -Notes "桌面组件改为前台服务直接执行 BLE 开关"
```

### 方式 2：在 GitHub 网页直接点按钮推送

1. 打开仓库 **Actions** → **Build & Publish Update** → 点击 **Run workflow**
2. 填入新的 `version_name`、递增的 `version_code` 和更新日志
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

## v1.0.13 发布记录（安装流程调整）

- Release：<https://github.com/3206136467a/mijia-ble-bulb/releases/tag/v1.0.13>
- 版本：`1.0.13`（versionCode `14`），CI APK 大小 `140,410` 字节；SHA-256：`98eefd8c5a9eda4413288a848ceaf8e1810063af83672051a270d1dd18af48d0`。
- 本机独立重建包大小 `148,602` 字节（SHA-256 `cf58c29fe06292b41a76addd80e668d2794fb5d730a7f5f7f10c700270378795`）；交付目录以 CI 发布资产为准，使下载包与 `update.json` 哈希相符。
- 参考用户提供的安装器实现：不再创建后台 `PackageInstaller` session，而是从 Activity 主线程启动系统 `INSTALL_PACKAGE`；APK 通过非导出、只读、按 URI 授权的 Provider 暴露。
- 仍保留下载后 APK 魔数与清单 SHA-256 校验；未通过校验的 APK 不会被交给安装器。
- GitHub Actions 已成功构建并发布；当前 ADB 无在线设备，未做本轮真机安装回归；历史 BLE 控灯验证仍有效。

## v1.0.14 本地构建（桌面组件与 BLE 握手恢复）

- 版本：`1.0.14`（versionCode `15`）。新增两格宽 Android 主屏小组件，分别发送明确的开灯/关灯动作。
- FE95 直连设备不再订阅无关的 0017/0018/001B/001C 通知；没有 `mi.miot.ble` 直连通道时保留 Spec v2 需要的 001A/001B 通知，并在连接握手时请求高优先级。
- 针对 FlowPacket 发出后未收到 ACK 的情况增加最多两次有界重试；不跳过认证或密钥校验。
- APK：`ble-bulb-1.0.14.apk`，153,084 字节；SHA-256：`de91acb88aa59edd5ff2f685a1341ba8c00350cc7c421db65cf58d49a4d1df98`。签名证书指纹与此前构建所用证书一致。
- `aapt2`、`javac --release 8`、`d8`、`zipalign` 和 `apksigner verify` 均通过；已静态核对 APK 版本和 App Widget 注册。
- 当前 ADB 无在线设备，本轮未真机验证组件安装和握手重试；此版本尚未推送 GitHub 或发布 Release。

## v1.0.15 发布记录（组件恢复与连接等待优化）

- 版本：`1.0.15`（versionCode `16`）。桌面组件 Intent 在接收后即消费；BLE 连接/权限等待期间的开关动作会随 Activity 状态恢复，避免旧 Intent 重放。
- 组件开关命令在连接 ready 回调中优先入队，再读取其余灯泡状态；FlowPacket ACK 重试绑定到当前登录与 GATT 会话，旧连接定时器不会向新会话发帧。两次 ACK 重试仍无响应时立即关闭该连接尝试，不再额外等满 18 秒总超时。
- 对 BLE 命令队列改为主线程立即入队（非主线程仍切回主线程），防止连接 ready 时 6 条状态查询抢在组件动作之前。
- GitHub Release：<https://github.com/3206136467a/mijia-ble-bulb/releases/tag/v1.0.15>；Actions：<https://github.com/3206136467a/mijia-ble-bulb/actions/runs/50813360592>。
- CI 发布 APK `ble-bulb-1.0.15.apk`：144,892 字节；SHA-256 `4469e723679cf57bd2be3c065b271540380d38f7fb1f1aa83923ea57a84886d1`。发布包通过 apksigner 校验，证书指纹与本地安装密钥一致；`update.json` 已同步相同版本、大小及哈希。
- Windows 本地重建 APK：153,084 字节；SHA-256 `61ba7f9c5166a13b7e304e498774033d5b2134671d0ea2d81de033fefd953d34`。本地包与 CI 发布包是不同构建产物，交付目录使用 CI 发布资产作为正式 APK。
- 本地 FlowPacket 首次发送、两次重试与 ACK 状态迁移自测通过；本地 APK 编译、签名、zipalign 和组件元数据检查通过。当前 ADB 无在线设备，未做真机安装、组件点击或实体灯泡回归。

## v1.0.16 发布记录（组件后台直连控灯）

- GitHub Release：<https://github.com/3206136467a/mijia-ble-bulb/releases/tag/v1.0.16>；Actions：<https://github.com/3206136467a/mijia-ble-bulb/actions/runs/50833650159>。
- 版本 `1.0.16`（versionCode `17`）；正式 CI APK 为 `ble-bulb-1.0.16.apk`，148,988 字节，SHA-256 `46b44fcc26596eec7344043e447d57c46abb929bf228ee901a65462ddce7dec9`。
- 桌面组件开/关通过 `connectedDevice` 前台服务执行，直接复用已保存设备资料和 BLE Mesh 登录，不启动主界面；调用前检查设备、蓝牙连接权限和适配器状态。
- YGLC 开关帧、GET、开/关通知和截断色温通知的 JVM 自测 `PASS=6 FAIL=0`；本地 APK 编译、签名与 zipalign 检查通过。GitHub Actions Release 已成功，并将同一 APK 的版本、大小和 SHA-256 写入 `update.json`。
- 当前 ADB 无在线手机，本轮未真机安装或点击组件，实体灯泡上的后台直连行为尚待真机实测。

## v1.0.17 本地工作副本（离家倒计时续期，实验/未发布）

- `build.cfg`：versionName `1.0.17` / versionCode `18`。新增主界面离家开关、固定设备绑定、灯泡倒计时续期/回读、取消确认、后台连接交接和前台服务通知。
- JVM 自测：桌面组件协议 `PASS=6 FAIL=0`；离家计时器 `AwayTimerSelfTest OK`，覆盖设备状态回读、关灯不自动开灯、手动关灯清倒计时（拒绝迟到的旧倒计时正值回读）、取消停止、超时重连以及前后台交接时不另起竞争连接。
- 完整本地构建链（aapt2、`javac --release 8`、d8、zipalign、apksigner verify）通过，构建在 ASCII 临时副本执行。正式发布 keystore 当前不在本地工程/构建目录中；该临时构建使用开发测试证书，不可覆盖安装到既有正式签名 App，也未复制进正式交付 APK。
- ADB `devices -l` 当前无在线设备，未安装或真机验证该功能；不得将本地 JVM/构建通过表述为实体灯泡验收通过。
- 最新未发布测试构建 SHA-256：`f832cd94467475e7e774ee33cc9111d4cfa996e5ab6bfbdd168f86e432e348b3`；临时构建产物/BUILD-INFO/SHA256SUMS 位于 `D:\dsh-data\build\bulb-away-20261224`，未覆盖交付目录中的正式 v1.0.16 APK。

## 项目源码

完整工程位于同目录 `project`，包含 Android 原生源码、资源、构建脚本、发布工作流和更新器源码。`build/` 仅放本机临时测试代码，不属于交付源码。

## 免责声明

本项目仅用于个人智能家居设备本地控制与学习研究。

## v1.0.18 本地工作副本（连接阶梯：直连 -> 定向扫描 -> 刷新重连，未发布）

- `build.cfg`：versionName `1.0.18` / versionCode `19`。
- 新增 `ble/ConnectionPolicy.java`：纯 Java 连接阶梯状态机——第 1 次直连预算 `6s`，失败后对单 MAC 定向扫描 `2s`，再以带 GATT 服务缓存刷新的方式重连 `10s`；最坏总耗时与改造前的单次 `18s` 预算一致（`TOTAL_BUDGET_MS` 断言）。
- `MainActivity` 接入：`connectMac` 改为走阶梯；连接超时、GATT 断开、`onError` 统一经 `advanceLadder` 推进；阶梯内部切换阶段以 `ladderAdvancing` 屏蔽瞬时断开噪声，避免 UI 闪回「已断开」；`onMiotBleReady` 立即清空阶梯。
- `BleBulbManager` 既有 `startTargetedScan / connectDevice(refreshCache) / refreshGattCache` 被真正调用。
- JVM 自测（本轮重跑）：`ConnectionPolicySelfTest PASS=23 FAIL=0`、`WidgetPowerSelfTest PASS=6 FAIL=0`、`AwayTimerSelfTest OK`。
- 本地构建链（`build.ps1`）本轮修复两处 Windows 中文路径问题并把临时镜像放到纯 ASCII 路径：`aapt2 compile` 用 ASCII 资源镜像、`d8` 用 ASCII classes 镜像；`build.ps1` 仍只构建不安装。
- 本地开发构建产物（**未发布**，开发测试证书）：`ble-bulb-1.0.18.apk`，`185,852` 字节，SHA-256 `818a31fb9ee130c2f5d85dddddd1f947c47d5318612c1fa2676af70d2aa6f48d`；开发证书 SHA-256 `7f699358ac8b8b32ee9e9307f9c0fcd896e88100def58bd60045435de9fc247b`（`debug.keystore`，正式发布密钥不在本机，不能覆盖安装已发布的 v1.0.16）。
- ADB 当前无在线设备（`adb devices -l` 为空、`adb connect <phone-lan-ip>:5555` 失败、mDNS 无服务），本轮**未做真机安装/验收**；请勿把 JVM 自测与本地构建通过表述为实体灯泡实测通过。
- 交付目录同步文件：`蓝牙灯泡_ble-bulb-1.0.18-dev.apk`（185,852 字节 / `818a31fb9ee130c2f5d85dddddd1f947c47d5318612c1fa2676af70d2aa6f48d`）、`ble-bulb-v1.0.18-dev-source.zip`（170,321 字节 / `65a9a19dc7aa257f8aa28fe6b866af476f8d2935716e493059c82e43512c81a9`）、`SHA256SUMS-v1.0.18-dev.txt`。

## v1.0.19 发布记录（连接提速：阶梯缩短 + 连接后参数收紧）

- GitHub Release：<https://github.com/3206136467a/mijia-ble-bulb/releases/tag/v1.0.19>；Actions：<https://github.com/3206136467a/mijia-ble-bulb/actions/runs/51804872317>（success）。
- 版本 `1.0.19`（versionCode `20`），正式 CI APK `ble-bulb-1.0.19.apk`，177,660 字节，SHA-256 `467c72b7f1dadb2e1f139c2f58d5454d513c23b510243c0a965363b29329fb45`。
- 签名证书 SHA-256 `fbb61aefa72fb1e5d3a657e88c377e5de0b34e3273956ea687374f2d65eb765c`，与 v1.0.16 / v1.0.18 正式包相同（v2/v3 校验通过），可直接覆盖安装旧正式版并保留登录态。
- 连接阶梯：直连 `3.5s` → 定向扫描 `1.2s` → 带 GATT 缓存刷新重连 `7s`，最坏 `11.7s`（原 18s）；`ConnectionSpeedPolicy` 集中管理：YGLC 命令间隙 `400ms -> 160ms`、0x50 登录重试 `300ms -> 160ms`、FlowPacket ACK 重试 `900ms -> 520ms`、MTU 看门狗 `1200ms -> 650ms`、GATT 帧间隙 `12ms -> 8ms`；离家前后台交接重连等待 `5s -> 0.6s`，允许 `OWNER_NONE` 触发自动重连，接管回收后先重置连接状态再立即重连。
- JVM 自测：`ConnectionPolicySelfTest PASS=23 FAIL=0`、`WidgetPowerSelfTest PASS=6 FAIL=0`、`AwayTimerSelfTest OK`。发布包经 `apksigner verify`（v2/v3）与 `aapt2 dump badging` 核对（versionName 1.0.19 / versionCode 20），dex 含 `ConnectionSpeedPolicy`。
- ADB 当前无在线设备，本轮未做真机安装与真实连接耗时测量；上述为 JVM 自测与发布构建校验，不代表实体灯泡实测。