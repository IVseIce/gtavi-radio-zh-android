<div align="center">

# GTAVI Radio Subtitles · Android 离线副屏版

**基于本地离线声学指纹识别的 GTA 6 游戏音频双语字幕 Android 副屏应用**

[![Platform](https://img.shields.io/badge/Platform-Android%208.0%2B-3DDC84?logo=android&logoColor=white)](https://developer.android.com)
[![Core](https://img.shields.io/badge/Engine-C%2B%2B20%20NDK-00599C?logo=cplusplus&logoColor=white)](DEV_GUIDE.md)
[![UI](https://img.shields.io/badge/UI-Jetpack%20Compose%20OLED-4285F4?logo=jetpackcompose&logoColor=white)](DEV_GUIDE.md)
[![Upstream](https://img.shields.io/badge/Powered%20by-Veyra--LocalizationPlus-FF4D8D)](https://github.com/liusihang/Veyra-LocalizationPlus)
[![GitHub Stars](https://img.shields.io/github/stars/cuicui-V5/gtavi-radio-zh-android?style=social)](https://github.com/cuicui-V5/gtavi-radio-zh-android/stargazers)
[![GitHub Release](https://img.shields.io/github/v/release/cuicui-V5/gtavi-radio-zh-android?color=blue)](https://github.com/cuicui-V5/gtavi-radio-zh-android/releases)

</div>

---

## 💡 项目缘起与特别致谢 (Credits & Acknowledgements)

> **本项目的所有核心字幕数据库、声学指纹库与识别算法灵感均源自原作者 [liusihang](https://github.com/liusihang) 的开源项目 [Veyra-LocalizationPlus](https://github.com/liusihang/Veyra-LocalizationPlus)（GameSub 插件）与 [Veyra](https://github.com/liusihang/Veyra-LocalizationPlus)！**

- 📺 **灵感来源 B 站视频**：[https://www.bilibili.com/video/BV1fhCNzBEze/](https://www.bilibili.com/video/BV1fhCNzBEze/)
- 原项目原本是为 PC 端采集卡插帧软件 **Veyra** 打造的实时游戏字幕插件。因为我不想折腾采集卡，希望直接把闲置手机放在屏幕前充当**零延迟、纯离线的副屏字幕机**，于是参考原项目的识别方案与算法思想，将引擎完整移植到了 Android 端。
- **在此由衷感谢原作者付出的惊人工作量**：他为**数十万条乃至上百万条**游戏内音频（电台节目、电台音乐、路人 NPC 对话、以及海量警用无线电）整理了双语字幕、翻译润色并构建了极高精度的声学指纹与波形模板库——没有原作团队的底层积累，就没有这个手机副屏版！
- 再次感谢 **Veyra** 与 **Veyra-LocalizationPlus**！如果你在 PC 上使用采集卡方案，强烈推荐直接使用原版项目。

---

## ✨ 功能特性

- **完全离线识别**：手机麦克风实时采集电视/音箱/手柄外放音频，本地 `C++20 NDK` 引擎毫秒级检索，**无需 PC 串流、无需联网、无云端 ASR 费用**。
- **可选局域网字幕输出**：把识别后的字幕发送到同一局域网的接收端。参见[使用方式、接收协议和 HDMI 兼容范围](LAN_SUBTITLES.md)。
- **独立电视 APK**：可接收手机字幕，也可在已适配的 Redmi G Pro 27U 上读取 HDMI 2 音频并本机识别。参见[电视端安装和机型边界](LAN_SUBTITLES.md)。
- **四库同步覆盖 + 双域前景叠加**：
  - 内置基础库（随 APK 开箱即用）：**电台节目 (`radio`)**、**电台音乐 (`music`)**、**路人 NPC 对话 (`npc`)**；
  - 可选外部扩展包（App 内直接导入 `.zip`）：**警用电台 (`police`)**，涵盖 112 万余条警用语音变体（`durations.cache.bin` 缓存加速，二次加载约 `20–40ms` 秒开）；
  - **双域独立跟踪**：背景锁定电台/音乐时，若识别到路人 NPC 或警用突发短语音，主区域立即前景切入对话字幕，播完自动无缝切回背景电台/歌词。
- **全机型自适应多麦阵列与优雅降级（API 26–35+）**：
  - **8 级采集探测阶梯 + 自愈哨兵**：自动识别旗舰多麦（4ch/3ch/`FRONT|BACK`）、三星 OneUI `@:both`、`AudioDeviceCallback` USB/耳麦热插拔与后台占位静音；遇到伪立体声镜像、驱动异常或超时自动拉黑并毫秒级降级，最保守百元机亦可用通用单麦兜底。
  - **多麦波束与声学复原**：`48 kHz` `GCC-PHAT` 时延对齐波束成形、交叉谱相干去混响、`80 Hz` 防桌面震动高通、数字 `Soft Pre-AGC` 与 `MCRA` 在线稳态噪声维纳谱减。
- **重度游戏场景与 NPC 上下文强化**：
  - **`2.35s / 4.5s` 双尺度抗爆炸长窗** + **4 相位 STFT** + **4 子带均衡抽峰** + **TF-IDF 稀有度积分** + **热门桶 $O(\log K)$ 二分定向续命**；
  - **完整 C++ 移植 `conversations.json` (`GSCNV1`)**：将 3.5 万+ 句 NPC 语音实时收敛至当前对话话题上下文（`<= 256` 候选）并支持文本共识跨话题预测，大幅提升长距离/低音量外放识别率；
  - 针对警用电台新增 **3 频带包络 NCC (`verify_band_envelope_ncc`)** 声学复核与 `SPF1` 对齐修复，在保高灵敏度的同时严控误报；
  - **算力与温控自适应调度**：依据 CPU 核心数与步进耗时动态平衡并发 Pass，防发热降频掉帧。
- **OLED 副屏专属体验 & 开发者调试面板**：
  - 纯黑省电背景、居中歌词式滚动字幕（支持手势上下拖拽回看，松手 1 秒自动归位）、无操作 3.5 秒自动隐藏控件；
  - **居中状态防烧屏渐隐**：「信号丢失 / 监听中 / 切换节目中」在状态切换或触屏亮起 3.5 秒后自动 `fadeOut` 至 `#000000` 纯黑熄屏；
  - **内置调试面板（设置页入口）**：实时展示麦克风激活档位/黑名单/有效独立通道、命中视图与算法阶段、CPU/步进耗时及 250 行环形日志，支持**一键复制**方便排查调优。

---

## ⚠️ 识别效果说明与交流反馈

由于本方案采用**手机麦克风实时收音**（而非采集卡/电脑内录的纯数字音频流），实际识别准确率与响应速度会受到多种物理条件的影响：
- **外放音量大小**（特别是手柄扬声器声音较小时）
- **音箱 / 电视 / 手柄与手机的摆放距离与朝向**
- **手机本身的麦克风收音质量与降噪策略**
- **游戏内的引擎轰鸣、枪声、环境杂音**

因此，在复杂环境下识别效果**可能无法做到 100% 稳定或像 PC 采集卡方案那样精准**，敬请理解！建议将手机放在靠近发声源的位置，并可在 App 右上角 **设置** 中切换 **识别灵敏度**（默认「极限高敏」，亦可切回「增强均衡 / 标准省电」）、**麦克风策略**（自适应多麦阵列 / 强制单麦）、调节「麦克风增益」与「静音阈值」，或打开 **调试面板** 一键复制状态日志反馈问题。

**非常欢迎大家在 Issues 中提出使用意见与改进建议，也热烈欢迎各位开发者 Fork / PR 参与二次开发与算法调优！**

---

## 📥 下载与使用引导 (Releases)

本项目的 **[Releases 页面](https://github.com/cuicui-V5/gtavi-radio-zh-android/releases)** 分为 **APK 安装包** 与 **资源包** 两个独立发布版本，请按需下载：

> **国内网盘分流下载（夸克网盘）**
> - **链接**：[https://pan.quark.cn/s/598e614c31fb?pwd=cjbY](https://pan.quark.cn/s/598e614c31fb?pwd=cjbY)
> - **提取码**：`cjbY`

### 1. 普通玩家（直接装手机使用）
- **基础使用（电台 / 音乐 / NPC 对话）**：
  - 只需下载 **`APK` Release** 中的 `app-release.apk` 安装即可，**已内置全部基础库，开箱即用**，无需下载 `base_packs.zip`。
- **想要警用电台 (`police`)**：
  - 只需再从 **`资源包` Release** 中单独下载 **`police_pack.zip`**（约 2 GB）拷入手机；
  - 打开 App 右上角 **设置 → 外部扩展包 · 警用电台**，点击 **「选择 police_pack.zip 导入」** 即可。

### 2. 二次开发者（克隆源码编译）
- 需要从 **`资源包` Release** 下载 **`base_packs.zip`**（编译 APK 必需，若也要测试警用电台请把 `police_pack.zip` 也一并下载）。

---

## 🚀 二次开发与快速构建教程

> 完整的 C++20 引擎架构、二进制格式（`GSFPIDX1` / `WVT1` / `SPF1`）、JNI 协议及调试踩坑记录，请直接查阅 **[开发技术文档 DEV_GUIDE.md](DEV_GUIDE.md)**（专为开发者与 AI 助手编写）。

为了保持 Git 仓库轻量（`< 150 KB`），所有大型二进制指纹库与字幕数据库（`*.bin` / `*.sqlite` / `resources/`）均**未提交到 Git**。

### 1. 克隆仓库并下载资源包

1. 克隆本项目代码：
   ```bash
   git clone https://github.com/cuicui-V5/gtavi-radio-zh-android.git
   cd gtavi-radio-zh-android
   ```
2. 前往本项目的 **[Releases 页面](https://github.com/cuicui-V5/gtavi-radio-zh-android/releases)** 下载预构建资源包 `base_packs.zip`（包含 `radio`、`music`、`npc`），解压到仓库根目录的 `resources/` 文件夹下，保证目录结构如下：
   ```text
   resources/
   └── apk_assets/
       └── packs/
           ├── radio/   (fp_index.bin, subtitles.sqlite, manifest.json)
           ├── music/   (fp_index.bin, subtitles.sqlite, manifest.json)
           └── npc/     (fp_index.bin, subtitles.sqlite, conversations.bin, manifest.json)
   ```
   *(可选)* 若你本地已有原作者的 `GameSub` 完整包，也可以直接用 `tools/import_gamesub_pack.py` 与 `tools/build_police_pack.py` 一键生成上述资源及 `police_pack.zip`（详见 [DEV_GUIDE.md](DEV_GUIDE.md)）。

### 2. 编译 APK

配置好 JDK 17、Android SDK 34、NDK `28.2.13676358` 与 CMake `3.31.6` 后执行：

```powershell
$env:JAVA_HOME = "D:\Android\jdk-17"
$env:ANDROID_HOME = "D:\Android\sdk"
D:\Android\gradle-8.5\bin\gradle.bat assemblePhoneDebug assemblePhoneRelease assembleTvRelease --no-daemon
```

编译产物位于：
- 手机调试版 `app/build/outputs/apk/phone/debug/app-phone-debug.apk`
- 手机发布版 `app/build/outputs/apk/phone/release/app-phone-release.apk`
- 电视发布版 `app/build/outputs/apk/tv/release/app-tv-release.apk`

### 3. 安装到手机

```powershell
# 建议携带 --user 0，避免在支持应用分身的机型（如三星 One UI）上出现重复图标
adb install -r --user 0 app/build/outputs/apk/phone/debug/app-phone-debug.apk
```

如需启用**警用电台 (`police`)**，从 Releases 下载 `police_pack.zip` 拷入手机后，在 App 右上角 **设置 → 外部扩展包** 中选择该 `.zip` 导入即可。

---

## ⭐ Star 统计

如果这个副屏移植项目帮到了你，欢迎点个 **Star** 支持一下（也别忘了去给原作者的 [Veyra-LocalizationPlus](https://github.com/liusihang/Veyra-LocalizationPlus) 点个 Star！）：

[![Star History Chart](https://api.star-history.com/svg?repos=cuicui-V5/gtavi-radio-zh-android&type=Date)](https://star-history.com/#cuicui-V5/gtavi-radio-zh-android&Date)

---

## 📄 开源协议与致谢声明

- 声学指纹与字幕资源格式遵循上游项目 [Veyra-LocalizationPlus](https://github.com/liusihang/Veyra-LocalizationPlus) 的开源协议与署名要求。
- 再次向 **liusihang**、**Veyra** 及所有参与字幕听译润色的贡献者致以最诚挚的感谢！
