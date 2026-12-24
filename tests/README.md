用途：保存桌面组件 BLE 开关协议与离家倒计时状态机的 JVM 自测。
创建时间：2026-12-21 23:05

测试不依赖 Android Runtime；从项目根目录用 JDK 8+ 执行以下命令，可核对 YGLC 开/关帧、状态解析边界，以及离家倒计时回读、取消、手动关灯（拒绝旧倒计时回读）、超时重连和交接行为：

```powershell
$out = 'D:\dsh-data\build\apk_ble_bulb\widget-selftest'
New-Item -ItemType Directory -Force $out | Out-Null
javac --release 8 -Xlint:-options -encoding UTF-8 -d $out src\com\blebulb\app\mesh\MeshCrypto.java src\com\blebulb\app\mesh\MiotMeshControl.java tests\WidgetPowerSelfTest.java
java -cp $out WidgetPowerSelfTest

$out = 'D:\dsh-data\build\bulb-away-selftest'
New-Item -ItemType Directory -Force $out | Out-Null
javac --release 8 -Xlint:-options -encoding UTF-8 -d $out src\com\blebulb\app\automation\AwayTimer.java tests\com\blebulb\app\automation\AwayTimerSelfTest.java
java -cp $out com.blebulb.app.automation.AwayTimerSelfTest
```
