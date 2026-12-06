# GTAVI Radio Subtitles (Android 离线副屏版)

> **开发者 / AI 助手文档**：完整的系统架构、二进制格式、C++20 识别管线、JNI 协议及踩坑记录请查阅 [DEV_GUIDE.md](DEV_GUIDE.md)。

基于本地离线声学指纹识别（20-bit `audfprint` + `WVT1` DCT / `SPF1` 频谱校验）的 Android 横屏游戏音频双语字幕副屏应用。无需 PC 串流或云端 ASR，直接通过手机麦克风实时采集电视、音箱或游戏手柄外放音频，在本地零拷贝匹配并同步显示中英双语字幕（支持**电台节目 `radio`、电台音乐 `music`、路人对话 `npc` 以及可选的警用电台 `police`**）。

## 目录结构

- `app/src/main/cpp/`：C++20 NDK 核心识别引擎（`libgamesub_engine.so`）
  - `ring_buffer.hpp`：无锁 SPSC 环形缓冲（零堆分配音频采集通道）
  - `resampler.hpp`：有状态窗函数 Sinc 降采样器（`48000/44100/16000 Hz` → `11025 Hz`）
  - `audfprint_extractor.*`：20-bit `audfprint` 指纹提取 + `TargetExtractor('combined')` 时频白化与 4 子带分层剪枝
  - `fp_index.*`：`mmap(PROT_READ)` 零拷贝读取 `GSFPIDX1` 紧凑二进制索引，支持多库并行匹配与稀有度加权提名
  - `police_matcher.*`：警用电台双阶段精排引擎（`WVT1` DCT 波形模板解码 + 300–3500Hz 预加重 + 650Hz 抗引擎轰鸣高通 + 增益无关归一化互相关 NCC + `SPF1` 短片段频谱校验）
  - `tracker.*`：对齐 `BroadcastSpeechTracker` 的状态机（`SEARCHING / SWITCHING / LOCKED / LOST`、短音轨动态 `coast`、尾音去重）
  - `recognition_session.*` & `engine_jni.cpp`：4 级抗噪级联调度与 JNI 桥接
- `app/src/main/java/com/gtaviradio/subtitles/`：Kotlin + Jetpack Compose 纯黑 OLED 居中歌词滚动 UI、设置面板与 `.zip` 外部包导入器
- `tools/`：PC 端数据库转换与打包工具
  - `import_gamesub_pack.py`：从 `GameSub` 完整包生成内置基础包（`radio / music / npc`）
  - `build_police_pack.py`：从 `GameSub` 完整包生成可选外部警用电台扩展包 `police_pack.zip`（约 2.1 GB）
  - `convert_library.py` & `verify_index.py`：单库转换与一致性校验工具
- `resources/`（**不进 Git**，统一存放所有外部大型二进制资源）：
  - `resources/apk_assets/packs/{radio,music,npc}/`：编译时自动打包进 APK 的基础资源包（`fp_index.bin` + `subtitles.sqlite` + `manifest.json`）
  - `resources/police_pack.zip`：可选的警用电台外部扩展包（不打入 APK，由用户在 App 内选择 `.zip` 导入）

---

## 二次开发与构建指南

为保证 Git 仓库轻量（`< 1 MB`），所有 `*.bin`、`*.sqlite` 及 `resources/` 目录均已通过 `.gitignore` 排除，**不会提交到 Git**。

### 第一步：准备外部资源包到 `resources/`

克隆仓库后，请通过以下任一方式将基础资源包放入 `resources/apk_assets/packs/`（若缺失，Gradle 构建时会在 `preBuild` 阶段给出明确提示）：

1. **方式 A：从 `GameSub` 完整包本地生成（推荐）**
   ```powershell
   # 1. 生成内置进 APK 的基础包（radio + music + npc）
   python tools/import_gamesub_pack.py "<GameSub完整包目录>" resources/apk_assets/packs

   # 2. （可选）生成外部导入用的警用电台扩展包 resources/police_pack.zip（约 2.1 GB）
   "<GameSub完整包目录>\runtime\python.exe" tools/build_police_pack.py "<GameSub完整包目录>" resources
   ```
2. **方式 B：从 Releases 下载预构建资源包**
   - 下载 `base_packs.zip` 并解压至 `resources/apk_assets/packs/{radio,music,npc}/`；
   - 如需警用电台，下载 `police_pack.zip` 拷入手机并在 App 设置页导入即可。

### 第二步：编译 APK

```powershell
$env:JAVA_HOME = "D:\Android\jdk-17"
$env:ANDROID_HOME = "D:\Android\sdk"
D:\Android\gradle-8.5\bin\gradle.bat assembleDebug assembleRelease --no-daemon
```

构建产物位置：
- Debug APK：`app/build/outputs/apk/debug/app-debug.apk`
- Release APK：`app/build/outputs/apk/release/app-release.apk`

### 第三步：安装到设备（三星等支持应用分身的机型注意）

为避免在双开用户空间生成重复图标，建议使用 `--user 0` 安装：

```powershell
adb install -r --user 0 app/build/outputs/apk/debug/app-debug.apk
```
