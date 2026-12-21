#!/usr/bin/env bash
# 编译「随行提词」Android 工程，产出可安装的签名 APK 到 release/
#
# 用法:
#   bash skills/build-apk/scripts/build_apk.sh
#
# 可选环境变量:
#   ANDROID_HOME    Android SDK 路径（默认 ~/Android/Sdk，缺失会自动下载安装）
#   JAVA_HOME       JDK 17+（默认用 PATH 里的 java）
#   BUILD_SKIP_NETCHECK=1  跳过 DNS 自检
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
RELEASE_DIR="$ROOT/release"
BUILD_TOOLS_VERSION="35.0.0"
PLATFORM="android-35"

say()  { printf '%s\n' "$*"; }
warn() { printf '警告：%s\n' "$*" >&2; }
die()  { printf '错误：%s\n' "$*" >&2; exit 1; }

[[ -f "$ROOT/settings.gradle.kts" && -f "$ROOT/app/build.gradle.kts" ]] \
  || die "不在 TelePrompter 工程内：$ROOT"

# ---------- 1. 依赖域名解析自检（本机 DNS 时常失效） ----------
if [[ "${BUILD_SKIP_NETCHECK:-0}" != "1" ]]; then
  python3 "$SCRIPT_DIR/ensure_network.py" || warn "DNS 自检脚本异常，继续构建"
fi

# ---------- 2. JDK ----------
if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]]; then
  JAVA_BIN="$JAVA_HOME/bin/java"
else
  JAVA_BIN="$(command -v java || true)"
fi
[[ -n "$JAVA_BIN" ]] || die "找不到 java，请安装 JDK 17+ 或设置 JAVA_HOME"
JAVA_MAJOR="$("$JAVA_BIN" -version 2>&1 | awk -F'"' '/version/{print $2}' | cut -d. -f1)"
[[ "$JAVA_MAJOR" =~ ^[0-9]+$ ]] || die "无法识别 JDK 版本"
(( JAVA_MAJOR >= 17 )) || die "需要 JDK 17+，当前为 $JAVA_MAJOR"
say "[1/6] JDK $JAVA_MAJOR：$JAVA_BIN"

# ---------- 3. Android SDK ----------
if [[ -z "${ANDROID_HOME:-}" ]]; then
  for cand in "$HOME/Android/Sdk" "$HOME/.android-sdk" /opt/android-sdk; do
    [[ -f "$cand/platforms/$PLATFORM/android.jar" ]] && ANDROID_HOME="$cand" && break
  done
fi
ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export ANDROID_HOME
export ANDROID_SDK_ROOT="$ANDROID_HOME"
python3 "$SCRIPT_DIR/ensure_sdk.py" --sdk-root "$ANDROID_HOME" \
  --packages "platforms;$PLATFORM" "build-tools;$BUILD_TOOLS_VERSION" platform-tools
[[ -f "$ANDROID_HOME/platforms/$PLATFORM/android.jar" ]] || die "SDK 缺少 platforms;$PLATFORM"

BT_DIR="$ANDROID_HOME/build-tools/$BUILD_TOOLS_VERSION"
if [[ ! -x "$BT_DIR/apksigner" ]]; then
  BT_DIR="$(ls -d "$ANDROID_HOME"/build-tools/*/ 2>/dev/null | sort -V | tail -1)"
  BT_DIR="${BT_DIR%/}"
fi
[[ -x "$BT_DIR/apksigner" ]] || die "SDK 缺少 build-tools（需要 apksigner/zipalign）"
say "[2/6] Android SDK：$ANDROID_HOME（build-tools $(basename "$BT_DIR")）"

# ---------- 4. 签名密钥 ----------
SIGN_DIR="$ROOT/signing"
KEYSTORE="$SIGN_DIR/release.jks"
KEY_PROPS="$SIGN_DIR/keystore.properties"
mkdir -p "$SIGN_DIR"
if [[ ! -f "$KEYSTORE" || ! -f "$KEY_PROPS" ]]; then
  KEYTOOL="$(dirname "$JAVA_BIN")/keytool"
  [[ -x "$KEYTOOL" ]] || KEYTOOL="$(command -v keytool || true)"
  [[ -n "$KEYTOOL" ]] || die "找不到 keytool，无法生成签名密钥"
  STORE_PASS="$(python3 -c 'import secrets; print(secrets.token_urlsafe(24))')"
  "$KEYTOOL" -genkeypair -keystore "$KEYSTORE" -storetype PKCS12 \
    -alias teleprompter -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$STORE_PASS" -keypass "$STORE_PASS" \
    -dname "CN=TelePrompter, O=Personal, C=CN" >/dev/null
  umask 077
  printf 'storeFile=%s\nstorePassword=%s\nkeyAlias=teleprompter\nkeyPassword=%s\n' \
    "$KEYSTORE" "$STORE_PASS" "$STORE_PASS" > "$KEY_PROPS"
  say "已生成签名密钥：$KEYSTORE（请勿删除，否则无法覆盖安装升级）"
fi
STORE_PASS="$(sed -n 's/^storePassword=//p' "$KEY_PROPS")"
KEY_ALIAS="$(sed -n 's/^keyAlias=//p' "$KEY_PROPS")"
KEY_PASS="$(sed -n 's/^keyPassword=//p' "$KEY_PROPS")"
[[ -n "$STORE_PASS" && -n "$KEY_ALIAS" ]] || die "签名配置不完整：$KEY_PROPS"
say "[3/6] 签名密钥：$KEYSTORE（alias=$KEY_ALIAS）"

# ---------- 5. 构建 release（AGP 输出未签名包） ----------
python3 "$SCRIPT_DIR/ensure_gradle.py" || warn "Gradle 预置失败，交给 gradlew 自行下载"
chmod +x "$ROOT/gradlew"
# 236MB 的 onnx 资源在 compressReleaseAssets 阶段很吃内存，2g 堆会报
# "Cannot allocate memory"，这里显式给 4g 并限制并行 worker
say "[4/6] 执行 :app:assembleRelease（首次构建需下载依赖）"
"$ROOT/gradlew" -p "$ROOT" --console=plain \
  --max-workers="${BUILD_MAX_WORKERS:-2}" \
  -Dorg.gradle.jvmargs="-Xmx${BUILD_JVM_XMX:-4g} -XX:MaxMetaspaceSize=1g" \
  :app:assembleRelease

APK_OUT_DIR="$ROOT/app/build/outputs/apk/release"
UNSIGNED=""
for cand in "$APK_OUT_DIR/app-release-unsigned.apk" "$APK_OUT_DIR/app-release.apk"; do
  if [[ -f "$cand" ]]; then
    UNSIGNED="$cand"
    break
  fi
done
if [[ -z "$UNSIGNED" ]]; then
  UNSIGNED="$(find "$APK_OUT_DIR" -maxdepth 1 -name '*.apk' -printf '%T@ %p\n' 2>/dev/null | sort -n | tail -1 | cut -d' ' -f2-)"
fi
[[ -n "$UNSIGNED" && -f "$UNSIGNED" ]] || die "构建结束但没找到 APK（$APK_OUT_DIR）"

# ---------- 6. 对齐 + 签名 + 校验 + 复制到 release/ ----------
VERSION="$(awk -F'"' '/versionName *=/{print $2; exit}' "$ROOT/app/build.gradle.kts")"
VERSION="${VERSION:-unknown}"
STAMP="$(date +%Y%m%d-%H%M)"
mkdir -p "$RELEASE_DIR"
OUT_NAME="随行提词-v${VERSION}-${STAMP}.apk"
OUT_APK="$RELEASE_DIR/$OUT_NAME"
TMP_ALIGNED="$(mktemp -t teleprompter-aligned-XXXXXX.apk)"
TMP_LIST="$(mktemp -t teleprompter-list-XXXXXX.txt)"
trap 'rm -f "$TMP_ALIGNED" "$TMP_LIST"' EXIT

say "[5/6] zipalign + apksigner（v1/v2/v3）"
"$BT_DIR/zipalign" -f -p 4 "$UNSIGNED" "$TMP_ALIGNED"
# apksigner 默认按 CPU 核数起并行线程；内核多的机器在 WSL 下容易内存不足导致签名失败。
# 限制到 2 个核（若 taskset 可用），签名仍只需数秒。
APKSIGNER=("$BT_DIR/apksigner")
if command -v taskset >/dev/null 2>&1 && taskset -c 0-1 true >/dev/null 2>&1; then
  APKSIGNER=(taskset -c 0-1 "$BT_DIR/apksigner")
fi
"${APKSIGNER[@]}" sign \
  --ks "$KEYSTORE" --ks-type PKCS12 --ks-pass "pass:$STORE_PASS" \
  --ks-key-alias "$KEY_ALIAS" --key-pass "pass:$KEY_PASS" --min-sdk-version 26 \
  --v4-signing-enabled false \
  --out "$OUT_APK" "$TMP_ALIGNED"
"$BT_DIR/apksigner" verify --verbose "$OUT_APK" >/dev/null \
  || die "签名校验失败：$OUT_APK"

# 模型必须打进包里，否则装上也识别不了（先落盘，避免 grep -q 提前退出触发 SIGPIPE）
unzip -l "$OUT_APK" > "$TMP_LIST" || die "无法读取 APK 内容：$OUT_APK"
grep -qF 'assets/asr/encoder.int8.onnx' "$TMP_LIST" || die "APK 缺少 assets/asr 模型文件"

say "[6/6] 产物校验"
BADGING_ALL="$("$BT_DIR/aapt2" dump badging "$OUT_APK" 2>/dev/null)" \
  || die "aapt2 无法解析 APK：$OUT_APK"
BADGING="$(printf '%s\n' "$BADGING_ALL" | sed -n '1,3p')"
SIZE_HUMAN="$(du -h "$OUT_APK" | cut -f1)"
SHA="$(sha256sum "$OUT_APK" | cut -d' ' -f1)"
say "$BADGING"
say ""
say "APK: $OUT_APK"
say "大小: $SIZE_HUMAN"
say "SHA256: $SHA"
say ""
say "安装：bash skills/build-apk/scripts/install_apk.sh \"$OUT_APK\""
say "      （遇到签名冲突会自动卸载旧包后重装；也可 adb install -r 或传到手机点安装）"
