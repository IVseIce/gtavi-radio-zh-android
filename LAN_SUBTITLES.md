# 局域网字幕输出

安卓端仍用麦克风在本地识别。开启局域网输出后，前台运行的 App 会把已经识别的字幕文本发给指定接收端。该功能默认关闭。

## 在电视上接收手机字幕

1. 按 README 准备基础资源包，运行 `gradle assembleTvRelease`，在 Android TV、Google TV 或有兼容 Android 系统的显示器上安装 `app/build/outputs/apk/tv/release/app-tv-release.apk`。
2. 打开电视端 **GTA VI 电视字幕**，选择**接收手机字幕**。进入系统无障碍设置，开启 **GTA VI 电视字幕**服务。它仅用于显示叠层，不读取屏幕内容或按键。此模式无需在电视授予录音权限。
3. 手机和电视接入同一局域网。在手机版的**设置 → 局域网字幕输出**填入电视端显示的 IPv4。用**发送测试**检查电视桌面和 PS5 的 HDMI 画面，确认字幕在两个界面都可见后再启用。电视端可以设置透明字幕的位置和字号。

电视端一次使用一个来源。选择**关闭字幕**会停止接收和渲染。局域网模式只接收私网 IPv4 的数据包，建议仅在可信网络使用。

## 在 27U 上直接识别 HDMI 2

同一个电视 APK 可选择**27U HDMI 2 独立识别**。开启无障碍服务并授予录音权限后，只在选中 HDMI 2 时尝试采集确认过的 HDMI 音频路由。切走时停止取音并清除字幕。识别及渲染均在电视内完成。

应用对已有适配的设备标识（Xiaomi、`beekeeper`、`MiTV-MFFU1`、Android 14）提供该入口。实测设备是 Redmi G Pro 27U（XMI27B3，OS3.0.109.0.UFFMAMN）。适配依赖这台设备的 HDMI 信号源设置和音频路由。没有匹配的设备仍可尝试局域网接收。需要警用电台时，可在电视端选择**导入警用电台 ZIP**，通过固件的文件选择器导入[上游资源包](https://github.com/cuicui-V5/gtavi-radio-zh-android/releases/tag/packs-v1.0.0)。

## 在电脑上接收

1. 将安卓设备和电脑接入同一局域网，查到两台设备的 IPv4 地址。
2. 在电脑上运行 `python tools/receive_lan_subtitles.py --sender <安卓设备IPv4>`。需要 Python 3 和 Tk。可用 `--topmost` 将字幕窗口置于桌面其他窗口上方。
3. 在安卓 App 的**设置 → 局域网字幕输出**中填入电脑的局域网 IPv4，点**发送测试**。在电脑窗口看到字幕后点**保存并开启**。退出 App 前台时，接收端会清除当前字幕。可在同一设置中关闭输出。

若测试字幕未出现，检查地址、UDP 18765 的入站规则，以及无线网络是否开启了客户端隔离。测试按钮只确认本机已发包，接收结果以对方屏幕为准。

## 在 HDMI 游戏画面上显示的条件

接收端可以运行在电脑或其他设备上。若要把字幕直接盖在电视的 HDMI 游戏画面上，电视还须允许安装接收应用，并允许它在厂商的外部输入画面上保留可见叠层。电视自带的节目字幕或无障碍字幕设置并不能证明有这两项能力。

- **Android TV / Google TV**。Android 提供[无障碍叠层窗口](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#TYPE_ACCESSIBILITY_OVERLAY)，HDMI 输入由[设备厂商的 TV Input](https://source.android.com/docs/devices/tv) 提供。安装、启用叠层以及切换到 HDMI 后的表现需要逐机型、逐固件验证。
- **Samsung Tizen**。[三星开发者文档](https://developer.samsung.com/smarttv/develop/faq/other-features.html)明确注明不支持第三方覆盖应用。
- **LG webOS、Roku TV 等其他系统**。需要各自的接收和渲染实现，本文没有验证它们能覆盖外部 HDMI。

电视端叠层在 Redmi G Pro 27U 的 PS5/HDMI 2 上验证。其他电视仍需分别确认能启用无障碍服务，以及切到 HDMI 后能看见测试字幕。HDMI 本机识别还要求该输入有可用的数字音频路由。桌面参考接收器可单独使用。

## 接收协议

安卓端向指定的私网 IPv4、UDP **18765** 单播 UTF-8 JSON。每个数据报是一条消息，大小上限为 1200 字节。

```json
{"sequence":1730000000000,"text":"中文字幕","source":"Original line","durationMs":5000}
```

- `sequence` 在单个发送会话内递增。接收器应按发送设备忽略旧包和重复包。参考接收器一次接收一台发送设备。如果发送设备校时后序号倒退，可重启接收窗口开始新的会话。
- `text` 是主行，`source` 是双语模式的原文行。单语模式只填主行。两行都为空时立即清除字幕。
- `durationMs` 从收到消息开始计时。可见字幕每约 1.8 秒续发，接收端应在超时后自行清除，以应对关机、断网或清除包丢失。
- 协议没有配对、加密或确认回包，只在可信局域网内使用。桌面参考接收器只接受命令行指定的发送端 IPv4。
