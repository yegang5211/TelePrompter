# 随行提词 · Android 提词器 App

一个面向**手机口播视频录制**的提词器。录制时，半透明提词层悬浮在你自己的相机画面上方供跟读，**文字只显示在你屏幕上，不会录进视频**；语音识别会监听你的朗读，文稿自动高亮、滚动跟随，帮你避免忘词。

> 本工程已提供编译好的签名 APK（`release/` 目录下最新文件，当前 v1.8.1），可直接安装；源码也可用 Android Studio 打开重新编译，或执行 `bash skills/build-apk/scripts/build_apk.sh` 一键出包（需 JDK 17+，产物落到 `release/`）。安装新版建议用 `bash skills/build-apk/scripts/install_apk.sh`，遇到旧签名冲突会自动卸载旧包再装。
>
> GitHub 仓库：<https://github.com/yegang5211/TelePrompter> · 更新清单：<https://github.com/yegang5211/TelePrompter/releases/latest/download/update.json>

---

## 更新日志

### v1.8.1（本次）
- **修复录制画面“雾蒙蒙”与过曝发白**：
  - 原因一：补光着色器使用 `1-(1-c)^gamma` 强力抬升整体亮度，同时相机又叠加最高 `1.2 EV` 曝光补偿，亮背景和皮肤被推成一片白、对比度下降，看起来像蒙了一层雾。
  - 原因二：美颜磨皮混合强度较高，且额外给肤色加白，低对比度画面会显得发虚。
  - 修复：补光改为只温和提亮中间调、黑场和白场保持不动的曲线；相机曝光补偿上限从 `1.2 EV` 降到 `0.4 EV`；美颜磨皮混合强度与半径下调；默认补光从 35% 降为 25%、美颜从 30% 降为 20%。
  - 设置页新增「恢复默认补光/美颜」按钮；录制页右上方滑块可实时调整或调到 0 关闭。
- **新增 Root 静默安装通道**：
  - 设置页新增「Root 静默安装（需手机已 root）」开关，默认开启；
  - 自动下载并校验 APK 后，检测到 root 就通过 `su -c` 执行 `cp → chmod → pm install -r --user <当前用户>` 直接静默安装，不再出现系统安装页确认；
  - 首次使用会由 Root 管理器弹出授权提示，选择允许后即可自动安装；
  - 安装完成后应用自动以新版本启动；临时文件 `/data/local/tmp/teleprompter_update.apk` 自动清理；
  - 未 root、关闭开关或 Root 安装失败时，自动回退到原来的系统安装页流程。
- **自动检查 + 自动下载 + 自动调起安装**：
  - 应用前台期间每 10 分钟自动检查一次 GitHub 新版本（启动/回到前台也会立即检查）；
  - 发现新版本后**不再询问“是否更新”**，直接自动下载（显示进度）。已下载并校验通过的安装包会复用，不会重复下载；
  - 下载完成后**自动调起系统安装页**；首次需要“安装未知应用”权限时会自动打开授权页，授权返回后继续自动安装；
  - 正在录制页时不会弹出更新界面或切走，离开录制页后继续自动安装；
  - Android 系统安全限制：普通应用无法静默安装 APK，系统安装页仍需要用户最后点一次「安装」；若要完全无确认安装，需要设备已 root 或设备管理员授权。
- **修复"没说话也自己匀速往下走 / 说话反而不跟随"**：
  - 定位到 v1.4.1/v1.5.0 的 `ScriptFollower.feed()` 只返回更新结果，却**没有调用 `onUpdate` 回调**，`RecordViewModel` 又丢弃了返回值，导致识别结果从未真正驱动界面（说话不动）；而旧版 APK（≤v1.4.0）仍带有"1.2 秒无识别就 4 字/秒保底匀速滚动"，所以手机会看到不说话也匀速走。
  - 现在 `feed()` 每次都会通过 `onUpdate` 通知位置，并补齐单元测试验证回调确实触发。
  - 跟随算法增加防噪声保护：识别片段少于 4 字不推进；至少命中 4 字且匹配比例 ≥75% 才推进；停顿后全文重锚定要求 ≥6 字且匹配 ≥80%，避免环境噪声让提词乱跑。
  - 手机请确认首页顶部显示 `v1.6.0`（旧版无自动更新，需先手动装一次 v1.6.0）。
- **首页顶部版本号**：「随行提词」标题右侧用小字显示当前版本号。
- **应用内自动检查更新（人工确认）**：
  - 打开应用 / 回到前台时自动请求 GitHub Releases 的 `update.json`（10 分钟节流）；发现 `versionCode` 更大时弹窗提示新版本与更新说明；
  - 只有点击「立即更新」才开始下载 APK（显示下载进度，可取消）；下载完成后校验 SHA256，并调起 Android 系统安装确认；
  - 系统未允许「安装未知应用」时引导去设置授权，返回后自动继续调起安装；
  - 设置页新增「关于与更新」，显示当前版本，并可手动「检查更新」。
- **GitHub 发布自动化**：新增 `skills/release-github/scripts/publish_release.sh`，一键把 APK 和 `update.json` 发布到 GitHub Releases；详见 `skills/release-github/SKILL.md`。

### v1.4.1
- **修复"提词前进速度与说话速度不一致"**：
  - 移除固定 4 字/秒的"匀速保底滚动"——它会在停顿/慢速时自己往前冲，一旦冲超识别再也追不回来；
  - 识别引擎同一 partial 重复回调不再重复发事件，`ScriptFollower` 对相同文本不重复推进；
  - 跟随算法改为带跳字容忍的 LCS 动态对齐，识别结尾精确映射回文稿下标；对不上文稿时原地等待而非盲目前冲；识别修正允许小幅回退；停顿后跳读可全文重新锚定；
  - UI 高亮按识别位置每 50ms 平滑逼近、行内按朗读进度连续滚动（不再整行跳），**说话才走、停顿即停**，语速快慢完全由识别到的字数驱动。
- **新增画面补光与美颜（可调）**：录制页右上角魔棒按钮可展开「补光 / 美颜」滑块，设置页也可调节并持久化。通过 CameraX `CameraEffect` + OpenGL 着色器直接处理相机帧，预览与录制视频同步生效（提词文字仍不会入片）：
  - 补光：Gamma 提亮暗部/中间调并保护高光，同时叠加正向曝光补偿（最高 +1.2 EV，受机型支持范围限制），让暗环境背景更亮；
  - 美颜：按肤色蒙版对皮肤区域做 3×3 高斯柔化与轻微提亮，默认 30%，补光默认 35%；
  - 设备不支持 GL 效果管线时自动退回无美颜相机，不影响正常录制。
- **修复"录完找不到视频"**：此前 Toast 显示的目录「视频 / 随行提词」与文件名（`teleprompter_*.mp4`）和真正写入相册的位置/文件名不一致。现在统一为 MediaStore 相册目录 `Movies/TelePrompter`、文件名 `随行提词_<时间戳>.mp4`，Toast 显示真实目录与文件名；复制到相册改到后台线程执行（避免大文件阻塞主线程），成功后自动删除私有副本，失败才保留私有文件并提示完整路径。
- **根因**：离线识别喂音频时写成 `stream.acceptWaveform(buffer, n)`，而该 API 第二个参数是**采样率**，于是把"本次读到的样本数"(约 1600~2048) 当成采样率传给 sherpa。sherpa 以 2048Hz→16000Hz 建重采样器，把每 128ms 的音频拉长成约 1 秒，模型几乎识别不出文字（实测 5.3s 语音只吐出 2 个 partial，最后结果仅"啊"）。识别无输出 → 1.2 秒后匀速保底接管 → 表现为提词永远匀速走。
- 修复：`acceptWaveform(frame, 16000)`，并按本次真正读到的样本数传数组（JNI 按数组长度取样本，原先会把缓冲区里的残留数据一起喂进去）。
- 若两次读取长度不同，sherpa 会 `_Exit(-1)` 直接杀进程；修好后不再触发。
- 麦克风初始化失败/被占用/读取中断时，状态栏给出明确提示，不再静默空转。

### v1.2.0（本次）
- **修复"说话时提词不跟随"**：
  1. 修正离线识别引擎的解码顺序（先 `decode` 再取结果），partial 结果现在能正常实时输出；
  2. 跟随算法增加"识别增量推进"兜底——即使模糊匹配分数不够，只要识别在输出文字，高亮就会前进；
  3. 新增**匀速滚动保底**：识别超过 1.2 秒无输出时，自动按预估语速匀速推进提词，保证一定能跟随；
  4. 界面新增诊断条，实时显示"我听到了…"和当前跟随模式（语音识别 / 匀速滚动）。
- **修复"停止录制不知存哪里"**：视频改存到公共相册的「视频 / 随行提词」目录，停止录制后 Toast 明确提示文件名和位置，相册里可直接找到。
- 音频采集改用 `VOICE_RECOGNITION` 音源，降低与录像音频的冲突。

### v1.1.0
- 内置 sherpa-onnx 离线中文语音识别，不依赖系统语音服务（解决部分国产 ROM"设备不支持语音识别"）。

---

## 一、功能特性

| 功能 | 说明 |
| --- | --- |
| 相机录制 | 基于 CameraX，前置/后置摄像头切换，视频保存到公共相册「视频 / TelePrompter」，停止后提示位置 |
| 提词不入片 | 提词层是 Compose UI 覆盖层，视频由 CameraX 直接从相机硬件编码，**天然不含提词文字** |
| 美颜补光 | 可调补光/亮度与美颜磨皮（录制页实时微调 + 设置页持久化），GL 管线同时作用于预览与录制视频 |
| 语音跟随 | 内置离线语音识别实时转写 + LCS 对齐，说话才走/停顿即停，当前朗读处高亮并随语速连续平滑滚动 |
| 文稿管理 | 新建、编辑、删除文稿；支持 `.txt` / `.md` / `.docx` 文件导入（系统文件选择器 SAF） |
| 版本与更新 | 首页显示版本号；自动检查 GitHub 新版本，人工确认后下载并安装（SHA256 校验 + 系统安装确认） |
| 提词设置 | 字号、透明度、行距、镜像文字、高亮开关、自动滚动开关、补光/美颜强度 |
| 手动兜底 | 可用手指上下拖动提词区微调位置；点"重头"回到开头 |

---

## 二、快速开始

### 1. 环境要求
- Android Studio（建议 Hedgehog 2023.1 及以上）
- JDK 17（Android Studio 自带即可）
- Android SDK 35（首次打开会提示安装）
- 真机或模拟器（**语音识别建议用真机测试**）

### 2. 导入与运行
1. 打开 Android Studio → `File` → `Open`，选择本工程目录：`E:\自媒体运营\技术部门\垂直类应用程序\TelePrompter`。
2. 等待 Gradle Sync 完成（首次需下载依赖）。
3. 用数据线连接 Android 手机，开启"开发者选项 → USB 调试"。
4. 点击运行按钮（▶），App 安装到手机。
5. 首次进入会申请**相机**和**麦克风**权限，请允许。

### 3. 使用流程
1. 在「文稿」页新建或导入口播稿（也可直接用内置示例）。
2. 点击文稿卡片进入录制页。
3. 点击底部蓝色按钮开始录制 → 开始照着提词朗读；右上角魔棒按钮可实时调节「补光 / 美颜」。
4. 文字会随你的语速自动高亮滚动；录完点击红色停止按钮。
5. 视频默认保存到手机相册：`Movies/TelePrompter`（相册里显示为「视频 / TelePrompter」），文件名 `随行提词_<时间戳>.mp4`；停止后 Toast 会提示完整位置。

> 安装新版：推荐 `bash skills/build-apk/scripts/install_apk.sh`（默认取 `release/` 最新 APK）。若手机上的旧应用签名不同，脚本会自动卸载旧包再安装（旧包内数据会被清除）。手动传 APK 到手机安装时无法自动卸载，只能先手动卸载旧应用。

---

## 三、项目结构

```
TelePrompter/
├── app/
│   ├── build.gradle.kts                # 模块依赖、签名之外的全部编译配置
│   └── src/main/
│       ├── AndroidManifest.xml         # 相机 / 麦克风 / 前台服务 / 通知权限
│       ├── assets/asr/                 # sherpa-onnx 中文流式模型：encoder.int8.onnx(165MB)、decoder.int8.onnx(72MB)、tokens.txt
│       ├── res/                        # 主题、图标、字符串
│       └── java/com/example/teleprompter/
│           ├── MainActivity.kt                 # 入口
│           ├── data/
│           │   ├── Script.kt                   # 文稿模型 + 归一化结构
│           │   ├── ScriptStore.kt              # 本地 JSON 存储
│           │   ├── FileImporter.kt             # txt / md / docx 导入解析
│           │   └── SettingsStore.kt            # DataStore 偏好设置
│           ├── recognition/
│           │   ├── RecognitionEngine.kt        # 引擎接口 + RecognitionEngineFactory（默认 SherpaOnnxEngine）
│           │   ├── SherpaOnnxEngine.kt         # 内置离线流式识别（sherpa-onnx + assets 模型）
│           │   ├── SystemSpeechEngine.kt       # 系统 SpeechRecognizer（备用实现）
│           │   ├── TextNormalizer.kt           # 文本归一化 + 索引映射
│           │   └── ScriptFollower.kt           # 核心：文稿跟随对齐算法（LCS 精确映射）
│           ├── camera/
│           │   ├── CameraController.kt         # CameraX 预览与录制、曝光补偿
│           │   ├── BeautyEffect.kt             # GL 美颜/补光 CameraEffect（预览+录制同步生效）
│           │   └── VideoStore.kt               # 存相册「视频 / TelePrompter」并回传保存位置
│           ├── update/
│           │   ├── AppUpdater.kt               # update.json 拉取、版本比较、APK 下载与 SHA256 校验
│           │   └── UpdateViewModel.kt          # 更新状态机（检查/确认/下载/安装）
│           ├── ui/
│           │   ├── components/PromptView.kt    # 提词显示层（高亮 + 滚动）
│           │   ├── home/HomeScreen.kt          # 文稿列表
│           │   ├── editor/EditorScreen.kt      # 文稿编辑
│           │   ├── record/RecordScreen.kt      # 录制页
│           │   ├── record/RecordViewModel.kt   # 录制 + 识别 + 跟随的状态中枢
│           │   ├── settings/SettingsScreen.kt  # 设置页（含版本/检查更新）
│           │   ├── update/UpdateHost.kt        # 更新弹窗 + 系统安装确认
│           │   ├── navigation/AppNav.kt        # 导航
│           │   └── theme/Theme.kt              # Material3 主题
│           └── util/Permissions.kt             # 权限申请
├── signing/
│   ├── release.jks                     # 发布密钥（勿删：删了新包无法覆盖安装）
│   └── keystore.properties             # 别名与口令，build_apk.sh 读取
├── release/                            # 签名好的 APK 产物（当前 v1.8.1）
├── release-notes/                      # 各版本 GitHub Release 更新说明
├── skills/build-apk/
│   ├── SKILL.md                        # 出包流程说明
│   └── scripts/                        # build_apk.sh + install_apk.sh + ensure_gradle/sdk/network.py
├── skills/release-github/
│   ├── SKILL.md                        # GitHub Release 发布说明
│   └── scripts/publish_release.sh      # 上传 APK + update.json 并校验
├── gradle/wrapper/                     # Gradle 8.7 wrapper（gradle-wrapper.jar / .properties）
├── gradlew / gradlew.bat
├── build.gradle.kts                    # 根构建脚本：AGP 8.5.2 / Kotlin 1.9.24
├── settings.gradle.kts                 # rootProject.name = "TelePrompter"
└── gradle.properties
```

---

## 四、核心原理

### 1. 提词为什么不进视频
相机预览（`PreviewView`）和视频录制（`VideoCapture`）走的是 CameraX 的原生采集与编码链路；提词层是绘制在预览之上的 Compose 界面元素，与编码流程完全隔离。因此**成片里只有你本人，没有提词文字**，无需任何"录屏排除悬浮窗"的 hack。

### 2. 语音如何跟随文稿
1. `TextNormalizer` 把文稿和识别结果统一去标点、转半角，同时记录归一化字符到原文的映射，保证高亮位置精确。
2. 识别引擎只在 partial 文本变化时推送事件；`ScriptFollower` 对相同文本直接忽略，不会重复累加位置。
3. 用识别文本尾部窗口与当前位置附近做 **LCS 动态对齐**（允许识别错漏字与少量跳读字），把识别结尾精确映射回文稿下标；对不上文稿时原地等待，不盲目前冲；识别修正允许小幅回退，停顿后跳读可全文重新锚定。
4. 完全由真实识别结果驱动，不做定时匀速推进——停顿就停、语速快慢随识别字数走；UI 以 50ms 节拍平滑逼近目标位置，行内按朗读进度连续滚动，避免整行跳和高亮来回跳。

### 3. 引擎可替换
`RecognitionEngine` 是接口，`RecognitionEngineFactory.create()` 当前返回 `SherpaOnnxEngine`——内置 sherpa-onnx 中文流式识别，模型随包打进 `assets/asr/`，完全离线、不依赖系统语音服务。`SystemSpeechEngine`（系统 `SpeechRecognizer`）保留为对照/备用实现，在工厂里改一行即可切换；若要换更强模型（Whisper 等），新增实现类并替换工厂返回值，UI 与算法层无需改动。

---

## 五、自动更新说明

- 清单地址（`UpdateManifest.URL`）：`https://github.com/yegang5211/TelePrompter/releases/latest/download/update.json`
- 应用启动 / 回到前台时检查，前台每 10 分钟再检查一次；发现新版本后自动下载 `apk.url`、校验 `apk.sha256`。
- 安装阶段：设置中「Root 静默安装」开启且检测到 root 时，通过 `su -c "cp ... /data/local/tmp/teleprompter_update.apk && pm install -r --user <userId> ..."` 静默安装并自动重启为新版本；未 root / 关闭 / 失败时回退系统安装页（系统页需用户最后确认一次「安装」）。录制页中不会弹出更新，离开录制页后继续。
- 发布新版本：
  1. 递增 `app/build.gradle.kts` 的 `versionCode` 和 `versionName`；
  2. 在 `release-notes/v<version>.md` 写更新说明；
  3. `bash skills/build-apk/scripts/build_apk.sh` 构建；
  4. `git add -A && git commit -m "release v<version>" && git push origin main`；
  5. `bash skills/release-github/scripts/publish_release.sh`（自动上传 APK + `update.json` 并校验线上清单）。
- GitHub 仓库不包含 `signing/`（签名密钥）、`release/`（本地 APK）以及 `app/src/main/assets/asr/*.onnx`（227MB 模型超过 GitHub 普通仓库单文件 100MB 限制）；发布用的 APK 已内置模型，本机构建请保留原 `assets/asr/` 文件。**不要删除或泄露 `signing/release.jks`**，否则已安装用户无法覆盖升级。

---

## 六、已知限制与注意事项

1. **语音识别完全离线（v1.1 起）**：已内置 sherpa-onnx 中文流式识别模型（`assets/asr/`），**不依赖系统语音服务**，任何国产 Rom 都能用。代价是安装包较大（约 291MB，其中模型约 237MB）。`SystemSpeechEngine` 保留为备用实现，可通过 `RecognitionEngineFactory` 切换。
2. **识别准确率受环境影响**：安静环境、普通话、正常语速效果最佳。算法对漏字错字有容错，但极端噪声下跟随可能偏移，可点"重头"重置或手动微调。
3. **首次加载模型**：进入录制页开始识别时会加载模型到内存，可能需要 1-3 秒，状态栏会显示"聆听中"。
4. **权限**：必须授予相机和麦克风权限；拒接权限将无法录制与识别。
5. **视频质量与方向**：默认 HD、跟随传感器方向。如需固定竖屏/分辨率，可在 `CameraController` 中调整 `QualitySelector` 与 Activity 方向配置。

---

## 七、可扩展方向

- 接入离线 ASR（sherpa-onnx / Whisper）实现完全离线、更高准确率
- 增加蓝牙翻页器/音量键控制滚动
- 提供字幕烧录开关（把文稿按识别时间戳渲染进视频）
- 文稿云同步、多语言识别
- 加录屏底座模式（把讲解内容 + 人像画中画合成进视频，需 MediaProjection + 合成渲染）

---

## 八、技术栈

Kotlin · Jetpack Compose · Material 3 · CameraX · Android SpeechRecognizer · DataStore · Navigation Compose · 协程

编译配置：`compileSdk 35` / `minSdk 26` / AGP 8.5.2 / Kotlin 1.9.24 / Gradle 8.7
