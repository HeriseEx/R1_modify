# Phicomm R1 蓝牙自动回连守护（`com.r1.btreconnect`）

专为 **斐讯 R1（原厂 Android 5.1.1 / API 22，未 Root）** 设计的极轻量蓝牙自动回连守护应用（约 29 KB）。

## 核心功能
- **自动记住上一次连接的蓝牙设备**：任意手机或电脑通过 A2DP 连接播放后，自动持久化记录其 MAC 与名称。
- **开机自动回连**：监听 `BOOT_COMPLETED`，音箱断电重启后自动拉起前台守护服务，通知原厂 `EchoService`（`msgcenter`）进入蓝牙模式并主动回连上次设备。
- **设备关机断开后自动搜寻重连**：
  - 断开后进入智能退避巡检（前 10 次每 12 秒，之后每 25 秒）；
  - 90 秒后原厂蓝灯自然熄灭，服务转入**静默巡检**（不反复闪灯），同时静默恢复蓝牙 `CONNECTABLE` 状态；
  - 当目标设备重新开机并响应连接时，在 `ACL_CONNECTED` 瞬间自动唤醒原厂 `EchoService` 接管音频通道（并内置“被瞬间踢断快速重连”兜底机制）。
- **蓝牙防关闭保护**：检测到蓝牙被关闭时自动重新打开。
- **原厂生态兼容**：不修改/不破坏原厂系统，免拆机、免 Root，保留哈曼卡顿调音、音量键、氛围灯以及 DLNA / AirPlay 功能。

## 投屏与操作（`scrcpy`）
斐讯 R1 原厂固件移除了系统剪贴板服务，需加 `--no-clipboard-autosync --no-audio`：

```powershell
scrcpy -s 192.168.31.202:5555 --no-clipboard-autosync --no-audio --force-adb-forward --max-fps=15
```

拉起本应用界面：
```powershell
adb -s 192.168.31.202:5555 shell "am start -n com.r1.btreconnect/.MainActivity"
```

## ADB 快捷控制命令
- **立即触发一次回连**：
  ```powershell
  adb -s 192.168.31.202:5555 shell "am broadcast -a com.r1.btreconnect.CONNECT_NOW"
  ```
- **手动进入原厂蓝牙配对/可发现模式**（配对新手机/电脑时使用）：
  ```powershell
  adb -s 192.168.31.202:5555 shell "am broadcast -a com.r1.btreconnect.ENTER_BT_MODE"
  ```
- **开启/关闭自动回连**：
  ```powershell
  adb -s 192.168.31.202:5555 shell "am broadcast -a com.r1.btreconnect.TOGGLE_AUTO --ez enabled true"
  adb -s 192.168.31.202:5555 shell "am broadcast -a com.r1.btreconnect.TOGGLE_AUTO --ez enabled false"
  ```
- **查看实时日志与状态**：
  ```powershell
  adb -s 192.168.31.202:5555 shell "am broadcast -a com.r1.btreconnect.DUMP_STATUS"
  adb -s 192.168.31.202:5555 shell "logcat -d -s R1BtReconnect"
  ```

## 重新编译与安装
```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
adb -s 192.168.31.202:5555 shell "settings put secure install_non_market_apps 1"
adb -s 192.168.31.202:5555 push .\r1-bt-reconnect.apk /data/local/tmp/r1-bt-reconnect.apk
adb -s 192.168.31.202:5555 shell "sh /system/bin/pm install -r -t /data/local/tmp/r1-bt-reconnect.apk"
```
> 注意：斐讯 R1 原厂固件直接执行 `adb shell pm ...` 会报 `error: closed`，必须写成 `adb shell "sh /system/bin/pm ..."`。
