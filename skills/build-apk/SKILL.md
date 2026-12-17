---
name: teleprompter-build-apk
description: 编译「随行提词」Android 工程（Kotlin + Compose + sherpa-onnx），产出可安装的签名 APK 并复制到 release/ 目录。Use when 需要打包/出安装包/构建 APK、改完代码要生成新版本、或要验证工程能否编译。
---

# 随行提词 · APK 构建

一条命令：环境自检 → 构建 → 对齐签名 → 校验 → 输出到 `release/`。

```bash
bash skills/build-apk/scripts/build_apk.sh
```

成功时结尾形如：

```
APK: /.../垂直类应用程序/TelePrompter/release/随行提词-v1.3.0-20261211-1140.apk
大小: 278M
SHA256: 5aa2...4bab
```

## 产物

| 路径 | 说明 |
| --- | --- |
| `release/随行提词-v<versionName>-<时间戳>.apk` | 已 zipalign + 已签名，可直接安装 |
| `skills/build-apk/scripts/install_apk.sh` | adb 安装脚本；传 APK 路径或默认取最新包，遇到签名冲突自动 `adb uninstall` 后重装 |
| `signing/release.jks`、`signing/keystore.properties` | 自动生成的签名密钥；**删除后新包无法覆盖安装** |
| `app/build/outputs/apk/release/` | AGP 原始未签名包，一般不用管 |

## 流程

1. `ensure_network.py`：探测 dl.google.com / jitpack / gradle 等域名，443 连不通就用 DoH（dns.alidns.com）结果刷新 `/etc/hosts` 标记块。本机 resolv.conf 常指向失效网关，症状是 JVM 报 `UnknownHostException` 而 curl 偶尔能通。
2. 校验 JDK ≥ 17（`JAVA_HOME` 或 PATH）。
3. `ensure_sdk.py`：`$ANDROID_HOME`（默认 `~/Android/Sdk`）缺 `platforms;android-35`、`build-tools;35.0.0`、`platform-tools` 时，直接按 `repository2-1.xml` 下载解压，不依赖 sdkmanager。
4. `ensure_gradle.py`：按 `gradle-wrapper.properties` 算出 wrapper 缓存目录，从腾讯云镜像下载同版本 Gradle 并写 `.ok` 标记（官方源在本机只有十几 KB/s，镜像约 7 MB/s）。
5. 无密钥则用 `keytool` 生成 PKCS12 密钥并写 `keystore.properties`。
6. `./gradlew assembleRelease` → `zipalign -p 4` → `apksigner`（v1/v2/v3）→ `apksigner verify`、`aapt2 dump badging`、确认 `assets/asr/encoder.int8.onnx` 已打包 → 复制到 `release/`。

## 环境要求

- JDK 17+
- `python3`、`curl`、`unzip`
- 磁盘 ≥ 3GB（SDK ~250MB、Gradle 发行包 134MB、依赖 ~300MB、APK ~250MB）
- 可选 `adb`（`platform-tools` 内）装机

## 常见问题

| 现象 | 处理 |
| --- | --- |
| `UnknownHostException: jitpack.io` | 重跑脚本让 `ensure_network.py` 刷新 hosts；也可先手动确认 `curl -I https://jitpack.io` 通 |
| `compressReleaseAssets ... Cannot allocate memory` | 236MB 模型资源压缩吃内存；脚本已传 `-Xmx4g`，机器内存很小时调小 `BUILD_MAX_WORKERS` |
| 卡在 `Downloading gradle-8.7-bin.zip` | `ensure_gradle.py` 未生效或镜像不可达；可直接删 `~/.gradle/wrapper/dists/gradle-8.7-bin` 后重跑 |
| `requires JDK 17` | `export JAVA_HOME=/path/to/jdk17` 后重跑 |
| 手机提示「应用未安装/签名冲突」 | 机上有旧签名的包。改用 `bash skills/build-apk/scripts/install_apk.sh` 会自动卸载旧包再安装（会清掉旧包数据）；手动安装则需先卸载旧应用；**勿删 `signing/release.jks`**，否则以后无法覆盖安装 |
| 构建很慢（首次） | 正常：SDK + 依赖首次下载；增量构建约 1~2 分钟 |

## 验收

```bash
BT="$HOME/Android/Sdk/build-tools/35.0.0"
"$BT/apksigner" verify release/随行提词-*.apk
"$BT/aapt2" dump badging release/随行提词-*.apk | head -3
bash skills/build-apk/scripts/install_apk.sh
# 等价于 adb install -r release/随行提词-*.apk；遇到签名冲突会自动卸载旧包再装
```

装机后进录制页看诊断条：显示「跟随模式：语音识别」并有「我听到了：…」即识别链路正常。
