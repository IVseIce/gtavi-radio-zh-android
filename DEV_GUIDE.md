# GTAVI Radio Subtitles — 开发者与 AI 二次开发技术手册 (`DEV_GUIDE.md`)

> 本文档面向需要接手本项目进行二次开发的工程师或 AI 编程助手，完整描述系统架构、二进制协议、C++20 识别管线、Android/Compose 交互逻辑、工具链约束及已知硬件/系统踩坑点。

---

## 1. 项目定位与核心约束

- **目标**：完全离线的 Android 横屏游戏音频双语字幕副屏（不依赖 PC 串流、云端 ASR 或网络请求）。
- **核心算法**：20-bit `audfprint` 声学指纹倒排检索 + 针对警用电台的 `TargetExtractor('combined')` 时频白化与 `WVT1` DCT / `SPF1` 频谱双阶段精排（移植并适配自 `Veyra-LocalizationPlus` / `GameSub 2.2.x`）。
- **音频库构成**：
  - **内置基础包（随 APK 打包，约 195 MB）**：
    - `radio`：电台节目与播客（5,056 音轨，33,397 字幕，`frame_bits=19`）
    - `music`：电台音乐歌词（798 音轨，32,172 字幕，`frame_bits=15`）
    - `npc`：路人 NPC 对话（35,485 音轨，82,134 字幕，`frame_bits=10`）
  - **外部可选扩展包（不进 APK，App 内 SAF 导入 `.zip`，约 2.1 GB）**：
    - `police`：警用电台（1,128,302 变体，1,112,193 字幕，`frame_bits=10`）

---

## 2. 构建环境与仓库规范

### 2.1 工具链版本（`app/build.gradle.kts`）
- **JDK**：17
- **Gradle**：8.5
- **Android SDK**：`compileSdk = 34`, `minSdk = 26`, `targetSdk = 34`
- **NDK / CMake**：`ndkVersion = "28.2.13676358"`, `cmake = "3.31.6"`, `C++20`, `ANDROID_STL = c++_shared`
- **ABI**：`arm64-v8a`, `armeabi-v7a`
- **APK 资源压缩策略**：`noCompress += listOf("bin", "sqlite")`（必须保持不压缩，否则无法直接提取或零拷贝读取）

### 2.2 Git 仓库与外部资源分离机制
- **`.gitignore` 排除**：`resources/`、`dist/`、`*.bin`、`*.sqlite` 均不进 Git，仓库体积 `< 150 KB`。
- **统一外部资源目录 `resources/`**：
  ```text
  resources/
  ├── apk_assets/packs/
  │   ├── radio/{fp_index.bin, subtitles.sqlite, manifest.json}
  │   ├── music/{fp_index.bin, subtitles.sqlite, manifest.json}
  │   └── npc/{fp_index.bin, subtitles.sqlite, manifest.json}
  └── police_pack.zip   (可选，供手机端导入)
  ```
- **Gradle 预检 (`checkExternalPacks`)**：`app/build.gradle.kts` 将 `../resources/apk_assets` 设为 `main.assets.srcDirs`，并在 `preBuild` 前校验 `radio / music / npc` 的三大件是否齐全。

### 2.3 常用构建与安装命令
```powershell
$env:JAVA_HOME = "D:\Android\jdk-17"
$env:ANDROID_HOME = "D:\Android\sdk"
D:\Android\gradle-8.5\bin\gradle.bat assemblePhoneDebug assemblePhoneRelease assembleTvRelease --no-daemon

# 注意：三星等支持应用分身 (User 95: DUAL_APP) 的设备必须带 --user 0，否则会出现双图标
adb install -r --user 0 app/build/outputs/apk/phone/debug/app-phone-debug.apk
```

---

## 3. 二进制数据格式规范

### 3.1 `fp_index.bin` (`GSFPIDX1`)
由 [import_gamesub_pack.py](file:///d:/myProject/gtavi-radio-zh-android/tools/import_gamesub_pack.py) 与 [build_police_pack.py](file:///d:/myProject/gtavi-radio-zh-android/tools/build_police_pack.py) 生成，C++ 端由 `FpIndex::open()` 通过 `mmap(PROT_READ, MAP_PRIVATE)` + `MADV_RANDOM` 零拷贝映射。
- **Header（64 字节，`IndexHeader`）**：
  - `magic[8] = "GSFPIDX1"`, `version = 1`
  - `sample_rate = 11025`, `n_fft = 512`, `n_hop = 256`, `density = 70`
  - `hash_bits = 20`（固定 $2^{20} = 1,048,576$ 桶）
  - `frame_bits`、`max_postings`、`track_count`、`total_postings`、`postings_offset`（8 字节对齐）
- **Offsets 表**：`uint32_t[2^20 + 1]`，前缀和偏移。
- **Postings 数组**：`uint32_t[total_postings]`，每项编码 `(track_n << frame_bits) | frame_time`。

### 3.2 `subtitles.sqlite` 两种 Schema
[SubtitleRepository.kt](file:///d:/myProject/gtavi-radio-zh-android/app/src/main/java/com/gtaviradio/subtitles/data/SubtitleRepository.kt) 在初始化时通过 `pragma_table_info('tracks')` 检测 `canon_id` 列自动兼容两套 Schema：
1. **标准 Schema（`radio / music / npc`）**：
   - `tracks(n INTEGER PRIMARY KEY, id TEXT UNIQUE, title TEXT, duration REAL, station_zh TEXT, station_en TEXT, category TEXT)`
   - `cue(n INTEGER, a REAL, b REAL, src TEXT, zh TEXT, speaker TEXT)`，索引 `cue_n_a(n, a)`
2. **警用去重 Schema（`police`）**：
   - 112.8 万变体共享规范源文本，转换期预关联 `canonical_source_id -> canon_id`，将体积从 779 MB 压缩至 ~222 MB：
   - `tracks(n INTEGER PRIMARY KEY, duration REAL, canon_id INTEGER)`
   - `cue(canon_id INTEGER, a REAL, b REAL, src TEXT, zh TEXT, speaker TEXT)`，索引 `cue_canon_a(canon_id, a)`

### 3.3 警用电台模板格式（`WVT1` 与 `SPF1`）
- **`dct.entries.bin` + `dct.packets.bin`（`WVT1`）**：
  - `entries` 为紧凑 `struct { uint64_t offset; uint32_t bytes; }`（12 字节/条，按 `n` 索引）。
  - Packet 头部 20 字节 `<4sBBHIIHH` + `zlib` 压缩负载（含 4-bit 量化 DCT-II 系数、float16 scale、`keep=176/width=176` 或 `keep=2/width=352`）。解码输出即为已预滤波（4 阶 300–3500Hz Butterworth + `[1, -0.9]` 预加重）的 11025 Hz `FilteredReference`。
- **`spectral.entries.bin` + `spectral.packets.bin`（`SPF1`，`< 2s` 短音频）**：
  - `entries` 为紧凑 `struct { uint32_t track; uint32_t offset; uint32_t bytes; }`（按 `track` 升序二分查找）。
  - Packet 头部 9 字节 `<4sIB` + `zlib` 压缩负载，编码每帧 17-band Bark 频谱对比度二值符号（`shape` 16 bit + `motion` 16 bit + `active` bit）。

---

## 4. C++20 核心引擎管线 (`app/src/main/cpp/`)

### 4.1 线程与缓冲模型
- **音频采集线程 (`AudioCapture`)**：Java `AudioRecord` 读取 `PCM16` → `nativePushPcm16` → 乘以 `micGain` 转 float 后写入无锁 `SpscRingBuffer`。
- **识别工作线程 (`RecognitionWorker`)**：
  - 默认每 **500ms** 调用一次 `nativeStep()`；
  - 当 `police` 已挂载且开启时，切换为固定 **250ms** 节拍（常规 `radio/music/npc` 降频为每 2 个 tick 执行一次即 500ms，兼顾功耗与响应）。
  - 滑窗长度固定 `2.35s`（`25,909` samples @ `11025 Hz`），`warmup = 1.5s`（`16,538` samples）。

### 4.2 常规库 4 级抗噪识别级联（`RecognitionSession::step`）
针对游戏外放的引擎声、喇叭、枪声与人声干扰，按计算开销由低到高依次尝试（命中即停）：
1. **Tier 1**：全频带尖峰脉冲抑制（`suppress_impulses`）+ `density = 70`。
2. **Tier 2**：`200 Hz` 高通滤波（剥离引擎低频轰鸣）+ 更强脉冲钳位 + `density = 120`。
3. **Tier 3**：`300–3400 Hz` 语音带通 + 脉冲钳位 + `density = 140`。
4. **Tier 4**：调用 `AudfprintExtractor::extract_combined()`（时域 21 帧中值滤波白化 + 频域 `sigma=5` 高斯白化 + `180–3800Hz` 语音先验 + 4 子带 `(250-750, 750-1500, 1500-2250, 2250-3500)` 分层独立剪枝，`density = 120`），防止强引擎低频抢占中高频峰值名额。

### 4.3 警用电台双阶段识别（`PoliceMatcher`）
专为 **短播报（0.8s–4s）+ 手柄小喇叭低音量 + 强背景噪音** 设计：
1. **Stage 1 提名 (`MatcherWorkspace::nominate_candidates`)**：
   - 双通道（`extract_combined` + `extract`）双相位（`0`, `hop/2`）提取哈希；
   - `min_votes = 5` + 稀有度加权 `1 + log((cap+1)/(1+cnt)) / log1p(cap)`，输出 Top-4 候选。
2. **Stage 2 精排 (`PoliceMatcher::match_window`)**：
   - **主校验 `verify_wvt1`**：对查询音频施加相同 4 阶 300–3500Hz Butterworth + `[1, -0.9]` 预加重，在 `±75ms` 窗口内计算**增益无关且极性无关**的归一化互相关（NCC），并与 4 个循环移位诱饵（`0.23s, 0.41s, 0.67s, 0.89s`）比对（阈值：长片段 `corr >= 0.14, ratio >= 2.4`；短片段 `<1.4s` `corr >= 0.44, ratio >= 3.2`）。
   - **引擎轰鸣重试**：若全频段未过，自动对查询与模板施加 `650 Hz` 二阶高通后重跑 `verify_wvt1`。
   - **短音频兜底 `verify_spf1`**：若仍未过且存在 `SPF1` 模板，计算 17-band Bark 频谱 `shape + motion` 余弦相似度（`quality >= 0.21`）。
   - 精排命中后强制提升 `matched_hashes >= 12` 以触发 `BroadcastTracker` **单次即锁（1-hit instant lock）**。

### 4.4 `BroadcastTracker` 状态机（`tracker.cpp`）
- 状态：`0=SEARCHING`, `1=SWITCHING`, `2=LOCKED`, `3=LOST`。
- **动态 `coast`**：长音轨（电台/音乐）`coast = 12.0s` 抗短暂遮挡；短音轨（`< 15s`，如警用/NPC）播完后仅保留 `1.5s` 阅读缓冲即释放。
- **尾音去重**：音轨结束后的 `2.5s` 内拦截同 `track_n` 的尾部残留重锁，防止进度条跳变。
- **静音防抖**：`silent_streak_ < 4` 允许短暂停顿（< 2s）滑行保持；默认 `silence_db = -70.0`。

### 4.5 JNI 协议 (`engine_jni.cpp` & `NativeEngine.kt`)
`nativeStep(sessionHandle, nowSec, outResult)` 输出长度 9 的 `DoubleArray`：
`[0]=state, [1]=trackN, [2]=posSec, [3]=confidence, [4]=votes, [5]=levelDb, [6]=matchMs, [7]=revision, [8]=libIndex`

---

## 5. Android / Compose 层核心设计

- **录音源选择（`RecognitionController.kt`）**：优先 `AudioSource.VOICE_RECOGNITION` (`source=6`)，其次 `DEFAULT` (`0`)、`MIC` (`1`)、`UNPROCESSED` (`9`)。*注：实测三星 S23 的 `UNPROCESSED` 增益偏低 ~20dB，`VOICE_RECOGNITION` 配合默认 `micGain = 2.5f` 最稳定。*
- **防字幕上下句跳动（`RecognitionController.kt`）**：
  - 滑行期（`LOCKED` 且 `posSec` 未变化）保留原基准时间戳 `lastStampSec`，不随 `250ms` 轮询覆盖；
  - 同一 `(libIdx, trackN)` 的 `interpPos` 施加 `1.5s` 内单调不回退钳位。
- **防烧屏纯黑 OLED UI（`SubtitleScreen.kt`）**：
  - 纯黑背景 `Color.Black`；
  - 居中歌词式 `LazyColumn`（中心放大高亮，前后句淡化）；
  - 仅在真实触摸（`PointerEventPass.Initial` + `DragInteraction`）时唤醒顶部状态栏/设置按钮，3.5 秒无操作渐隐；手动拖拽松手后 1 秒自动滚回当前字幕。
- **外部警用包导入（`PolicePackImporter.kt`）**：
  - 使用 `ActivityResultContracts.OpenDocument()` 导入 `police_pack.zip`（PC 端以 `ZIP_STORED` 无压缩打包，手机端流式写入 `packs/police.tmp/` 并原子重命名），支持 `StatFs` 剩余空间检查（`>= 2.24 GiB`）、进度回调及一键卸载。
- **实时日志排查**：
  - Kotlin 标签：`GameSub`
  - C++ 原生标签：`GameSubNative`（每步输出 `win / db / silent / exp / disc / cont / st / l / t / p / ms`）
  - 建议调试命令：`adb logcat -s GameSub GameSubNative`

---

## 6. 常见二开扩展点

1. **新增内置语言/电台库**：使用 `tools/import_gamesub_pack.py` 或 `tools/convert_library.py` 生成包目录至 `resources/apk_assets/packs/<id>/`，并在 `ResourcePackManager.kt`、`SettingsRepository.kt`、`SettingsSheet.kt`、`MainActivity.kt` 中注册对应开关。
2. **调整抗噪/灵敏度参数**：
   - 常规阈值：`fp_index.hpp` `MatchConfig`（`min_votes`, `margin`, `track_votes`）与 `recognition_session.cpp` 各 Tier 的滤波截止频率/脉冲阈值。
   - 警用阈值：`police_matcher.cpp` 中的 `min_votes=5`、`verify_wvt1` 的 `min_corr / min_ratio` 与 `highpass_650`。
3. **修改 UI 交互与样式**：所有字幕渲染逻辑集中于 `ui/SubtitleScreen.kt`，设置项持久化集中于 `data/SettingsRepository.kt`。
