#!/usr/bin/env bash
# 安装「随行提词」APK 到手机；遇到旧签名的包时自动卸载旧版再重装。
#
# 用法:
#   bash skills/build-apk/scripts/install_apk.sh [APK路径]
#
# 不传 APK 路径时，自动取 release/ 目录下最新的 APK。
# 多台设备时可用 ANDROID_SERIAL=<serial> 指定目标设备。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
PACKAGE="com.example.teleprompter"

say() { printf '%s\n' "$*"; }
warn() { printf '警告：%s\n' "$*" >&2; }
die() { printf '错误：%s\n' "$*" >&2; exit 1; }

# ---------- 1. 找 adb ----------
ADB=""
for cand in \
  "${ANDROID_HOME:-}/platform-tools/adb" \
  "${ANDROID_SDK_ROOT:-}/platform-tools/adb" \
  "$HOME/Android/Sdk/platform-tools/adb" \
  "$HOME/.android-sdk/platform-tools/adb" \
  "/opt/android-sdk/platform-tools/adb"; do
  if [[ -n "$cand" && -x "$cand" ]]; then
    ADB="$cand"
    break
  fi
done
if [[ -z "$ADB" ]] && command -v adb >/dev/null 2>&1; then
  ADB="$(command -v adb)"
fi
[[ -n "$ADB" ]] || die "找不到 adb，请安装 Android SDK platform-tools 或设置 ANDROID_HOME"

# ---------- 2. 找 APK ----------
APK="${1:-}"
if [[ -z "$APK" ]]; then
  APK="$(ls -t "$ROOT"/release/*.apk 2>/dev/null | head -1 || true)"
fi
[[ -n "$APK" && -f "$APK" ]] || die "找不到 APK：请先执行 skills/build-apk/scripts/build_apk.sh，或传入 APK 路径"

say "设备:"
"$ADB" devices -l | sed 's/^/  /'
if ! "$ADB" get-state >/dev/null 2>&1; then
  die "没有已连接的设备（多台设备时请设置 ANDROID_SERIAL）"
fi

pkg_from_apk() {
  local bt=""
  for cand in \
    "${ANDROID_HOME:-}/build-tools/35.0.0/aapt2" \
    "${ANDROID_SDK_ROOT:-}/build-tools/35.0.0/aapt2" \
    "$HOME/Android/Sdk/build-tools/35.0.0/aapt2" \
    "/opt/android-sdk/build-tools/35.0.0/aapt2"; do
    if [[ -n "$cand" && -x "$cand" ]]; then
      bt="$cand"
      break
    fi
  done
  if [[ -n "$bt" ]]; then
    "$bt" dump badging "$APK" 2>/dev/null | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -1
  fi
}
APK_PACKAGE="$(pkg_from_apk || true)"
if [[ -n "$APK_PACKAGE" ]]; then
  PACKAGE="$APK_PACKAGE"
fi

# ---------- 3. 安装；签名冲突时自动卸载旧包重装 ----------
install_once() {
  local out status=0
  out="$("$ADB" install -r "$APK" 2>&1)" || status=$?
  printf '%s\n' "$out"
  if [[ $status -eq 0 ]] && ! printf '%s\n' "$out" | grep -qiE 'Failure|INSTALL_FAILED'; then
    return 0
  fi
  if printf '%s\n' "$out" | grep -qiE 'INSTALL_FAILED_UPDATE_INCOMPATIBLE|INSTALL_FAILED_SIGNATURE|INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES|INSTALL_FAILED_SHARED_USER_INCOMPATIBLE'; then
    return 2
  fi
  return 1
}

if install_once; then
  RC=0
else
  RC=$?
fi

if [[ $RC -eq 2 ]]; then
  warn "检测到签名冲突（手机上装的是不同签名的旧版本），自动卸载 $PACKAGE 后重装…"
  UNINSTALL_OUT="$("$ADB" uninstall "$PACKAGE" 2>&1)" || UNINSTALL_RC=$?
  UNINSTALL_RC="${UNINSTALL_RC:-0}"
  printf '%s\n' "$UNINSTALL_OUT"
  if [[ $UNINSTALL_RC -ne 0 ]]; then
    # 包本来就不存在（比如系统残留/多用户）时也继续尝试安装
    warn "卸载返回非零，继续尝试安装…"
  fi
  RC=0
  INSTALL_OUT2="$("$ADB" install "$APK" 2>&1)" || RC=$?
  printf '%s\n' "$INSTALL_OUT2"
fi

if [[ $RC -ne 0 ]]; then
  die "安装失败（上面是 adb 的原始输出）"
fi
say "安装成功：$APK"
