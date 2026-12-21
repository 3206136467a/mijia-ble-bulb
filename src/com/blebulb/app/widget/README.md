用途：Android 桌面灯泡开关小组件与无界面 BLE Mesh 前台服务。
创建时间：2026-12-21 20:16

`BulbPowerWidgetProvider` 为开灯/关灯分别创建显式前台服务 PendingIntent；`WidgetPowerService` 从已保存的本地或云端目标读取 MAC/LTMK，复用 FE95 登录及 mi.miot.ble YGLC 开关协议，不启动 Activity。通知显示连接、执行、回读结果或可操作的失败原因。

可按 `tests/README.md` 运行 JVM 自测，验证开/关帧、状态解析和截断通知处理。真机点击验证需 ADB 在线设备。
