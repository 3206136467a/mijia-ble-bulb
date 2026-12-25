用途：保存桌面组件 BLE 开关协议的 JVM 自测。
创建时间：2026-12-21 23:05

测试不依赖 Android Runtime；从项目根目录用 JDK 8+ 执行以下命令，可核对 YGLC 开/关帧以及状态解析边界：

```powershell
$out = 'D:\dsh-data\build\apk_ble_bulb\widget-selftest'
New-Item -ItemType Directory -Force $out | Out-Null
javac --release 8 -encoding UTF-8 -d $out src\com\blebulb\app\mesh\MeshCrypto.java src\com\blebulb\app\mesh\MiotMeshControl.java tests\WidgetPowerSelfTest.java
java -cp $out WidgetPowerSelfTest
```
