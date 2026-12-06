# GTAVI Radio Subtitles (Android 离线副屏版)

基于本地离线声学指纹识别（20-bit `audfprint` 算法）的 Android 横屏游戏电台/播客双语字幕副屏应用。无需 PC 串流或云端 ASR，直接通过手机麦克风实时采集电视/桌面音箱外放音频，在本地零拷贝匹配声学指纹并同步显示双语字幕。

## 目录结构

- `app/src/main/cpp/`：C++20 NDK 核心识别引擎（`libgamesub_engine.so`）
  - `ring_buffer.hpp`：无锁 SPSC 环形缓冲（零堆分配音频采集通道）
  - `resampler.hpp`：有状态窗函数 Sinc 降采样器（`48000/44100/16000 Hz` → `11025 Hz`）
  - `audfprint_extractor.*`：对齐 `Veyra-LocalizationPlus` `vendor/landmark.py` 的 512-pt STFT + 对数高通 + 双向高斯衰减阈值峰值提取与 20-bit 指纹编码
  - `fp_index.*`：`mmap(PROT_READ)` 零拷贝读取 `GSFPIDX1` 紧凑二进制索引，支持双相位查询与热哈希上限过滤
  - `tracker.*`：对齐 `BroadcastSpeechTracker` 的状态机（`SEARCHING / SWITCHING / LOCKED / LOST`、`confirm=2` 锁定、`slew=0.07s` 平滑校时、`coast=1.3s` 抗干扰续播、静音清理）
  - `recognition_session.*` & `engine_jni.cpp`：会话调度与 JNI 桥接
- `app/src/main/java/com/gtaviradio/subtitles/`：Kotlin + Jetpack Compose 横屏极简 UI 与设置面板
- `app/src/main/assets/packs/gtavi-radio-chs/`：内置转换后的 `GTAVI-Radio-ZH`（`2026-12-03-r3`）资源包
  - `fp_index.bin`（约 38.7 MB）：9,098,220 条指纹的 `packed32` 倒排索引
  - `subtitles.sqlite`（约 5.2 MB）：5,056 条音轨与 33,397 条双语字幕
- `tools/`：PC 端预处理与校验工具
  - `convert_library.py`：将原版 `Radio_library_CHS.sqlite` / `CHT.sqlite` 转换为移动端紧凑资源包
  - `verify_index.py`：抽样校验 `fp_index.bin` 与原版 SQLite 的 100% 一致性

## 构建说明

环境变量指向 `D:\Android` 开发环境：

```powershell
$env:JAVA_HOME = "D:\Android\jdk-17"
$env:ANDROID_HOME = "D:\Android\sdk"
D:\Android\gradle-8.5\bin\gradle.bat assembleDebug assembleRelease
```

构建产物位置：
- Debug APK：`app/build/outputs/apk/debug/app-debug.apk`
- Release APK：`app/build/outputs/apk/release/app-release.apk`

## 扩展更多字幕资源包

使用 `tools/convert_library.py` 转换新的 SQLite 资源库：

```powershell
python tools/convert_library.py Radio_library_CHT.sqlite out_pack/gtavi-radio-cht
```

将生成的 `fp_index.bin`、`subtitles.sqlite`、`manifest.json` 放入应用私有目录 `files/packs/<pack_id>/` 即可在设置面板中切换。
