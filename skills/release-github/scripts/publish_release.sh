#!/usr/bin/env bash
# 把当前版本的「随行提词」发布到 GitHub Releases：
#   1) 校验工作区已提交并推送到 main
#   2) 上传 APK（ASCII 资产名 TelePrompter-v<version>.apk）
#   3) 上传 update.json（应用内检查更新读取的清单）
#
# 用法:
#   bash skills/release-github/scripts/publish_release.sh [APK路径]
#
# 不传 APK 路径时，自动取 release/ 下当前版本最新的 APK；找不到则自动执行构建。
# 鉴权：优先使用环境变量 GITHUB_TOKEN；未设置时尝试从 git credential 读取 github.com 口令。
# 可选环境变量:
#   GITHUB_REPO=yegang5211/TelePrompter
#   RELEASE_NOTES="..."（未设置时读取 release-notes/v<version>.md）
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
APP_GRADLE="$ROOT/app/build.gradle.kts"
REPO="${GITHUB_REPO:-yegang5211/TelePrompter}"

say()  { printf '%s\n' "$*"; }
warn() { printf '警告：%s\n' "$*" >&2; }
die()  { printf '错误：%s\n' "$*" >&2; exit 1; }

[[ -f "$APP_GRADLE" ]] || die "找不到 $APP_GRADLE"

PY=""
for cand in python3 python; do
  if command -v "$cand" >/dev/null 2>&1 && "$cand" -c 'import sys' >/dev/null 2>&1; then
    PY="$cand"
    break
  fi
done
[[ -n "$PY" ]] || die "找不到可用的 python3/python"
command -v curl >/dev/null 2>&1 || die "找不到 curl"

VERSION="$(awk -F'"' '/versionName *=/{print $2; exit}' "$APP_GRADLE")"
VERSION_CODE="$(awk -F'=' '/versionCode *=/{gsub(/[^0-9]/,"",$2); print $2; exit}' "$APP_GRADLE")"
[[ -n "$VERSION" && -n "$VERSION_CODE" ]] || die "无法从 app/build.gradle.kts 读取版本号"
TAG="v$VERSION"
say "版本：$TAG（versionCode=$VERSION_CODE）  仓库：$REPO"

# ---------- 1. 找 APK / 必要时构建 ----------
APK="${1:-}"
if [[ -z "$APK" ]]; then
  APK="$(ls -t "$ROOT"/release/随行提词-v"$VERSION"-*.apk 2>/dev/null | head -1 || true)"
fi
if [[ -z "$APK" || ! -f "$APK" ]]; then
  say "未找到 v$VERSION 的 APK，开始构建…"
  bash "$ROOT/skills/build-apk/scripts/build_apk.sh"
  APK="$(ls -t "$ROOT"/release/随行提词-v"$VERSION"-*.apk | head -1)"
fi
[[ -f "$APK" ]] || die "找不到 APK：$APK"

# ---------- 2. 鉴权 ----------
TOKEN="${GITHUB_TOKEN:-}"
if [[ -z "$TOKEN" ]]; then
  TOKEN="$(printf 'protocol=https\nhost=github.com\n\n' | git credential fill 2>/dev/null | sed -n 's/^password=//p' || true)"
fi
[[ -n "$TOKEN" ]] || die "缺少 GITHUB_TOKEN，且 git credential 中没有 github.com 凭据"

# ---------- 3. 要求源码已提交并推送（保证 tag 与源码一致） ----------
git -C "$ROOT" rev-parse --is-inside-work-tree >/dev/null 2>&1 \
  || die "当前目录不是 git 仓库：$ROOT"
if [[ -n "$(git -C "$ROOT" status --porcelain)" ]]; then
  git -C "$ROOT" status --short >&2
  die "工作区有未提交的改动，请先 git commit 再发布"
fi
if git -C "$ROOT" remote get-url origin >/dev/null 2>&1; then
  git -C "$ROOT" fetch origin main --quiet 2>/dev/null || true
  AHEAD="$(git -C "$ROOT" rev-list --count origin/main..HEAD 2>/dev/null || echo 1)"
  if [[ "$AHEAD" != "0" ]]; then
    say "[git] 推送 $AHEAD 个提交到 origin/main…"
    git -C "$ROOT" push origin HEAD:main
  else
    say "[git] origin/main 已是当前提交"
  fi
else
  die "未配置 origin 远端"
fi

# ---------- 4. 准备发布资产 ----------
NOTES="${RELEASE_NOTES:-}"
if [[ -z "$NOTES" && -f "$ROOT/release-notes/$TAG.md" ]]; then
  NOTES="$(cat "$ROOT/release-notes/$TAG.md")"
fi
[[ -n "$NOTES" ]] || NOTES="随行提词 $TAG"

WORK="$ROOT/release/.publish-$TAG-$$"
mkdir -p "$WORK"
trap 'rm -rf "$WORK"' EXIT

ASSET_APK="TelePrompter-$TAG.apk"
cp "$APK" "$WORK/$ASSET_APK"
SHA="$(sha256sum "$WORK/$ASSET_APK" | cut -d' ' -f1)"
SIZE="$(wc -c < "$WORK/$ASSET_APK" | tr -d ' ')"
RELEASED_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
APK_URL="https://github.com/$REPO/releases/download/$TAG/$ASSET_APK"

UPDATE_JSON_PATH="$WORK/update.json" \
VERSION="$VERSION" VERSION_CODE="$VERSION_CODE" RELEASED_AT="$RELEASED_AT" \
NOTES="$NOTES" ASSET_APK="$ASSET_APK" APK_URL="$APK_URL" SHA="$SHA" SIZE="$SIZE" \
"$PY" - <<'PY'
import json, os
path = os.environ["UPDATE_JSON_PATH"]
data = {
    "version": os.environ["VERSION"],
    "versionCode": int(os.environ["VERSION_CODE"]),
    "releasedAt": os.environ["RELEASED_AT"],
    "notes": os.environ["NOTES"],
    "apk": {
        "file": os.environ["ASSET_APK"],
        "url": os.environ["APK_URL"],
        "sha256": os.environ["SHA"],
        "size": int(os.environ["SIZE"]),
        "versionCode": int(os.environ["VERSION_CODE"]),
        "versionName": os.environ["VERSION"],
    },
}
with open(path, "w", encoding="utf-8") as f:
    json.dump(data, f, ensure_ascii=False, indent=2)
    f.write("\n")
PY

# ---------- 5. 创建/更新 GitHub Release ----------
API="https://api.github.com/repos/$REPO"
AUTH="Authorization: token $TOKEN"

export MAKE_PAYLOAD="$WORK/payload.json"
RELEASE_NAME="随行提词 $TAG" NAME="$RELEASE_NAME" BODY="$NOTES" TAG="$TAG" \
"$PY" - <<'PY'
import json, os
with open(os.environ["MAKE_PAYLOAD"], "w", encoding="utf-8") as f:
    json.dump({
        "tag_name": os.environ["TAG"],
        "name": os.environ["NAME"],
        "body": os.environ["BODY"],
        "draft": False,
        "prerelease": False,
    }, f, ensure_ascii=False)
PY

CODE="$(curl -sS -m 60 -o "$WORK/release.json" -w "%{http_code}" -H "$AUTH" "$API/releases/tags/$TAG" || true)"
if [[ "$CODE" == "200" ]]; then
  REL_ID="$("$PY" -c 'import json,sys; print(json.load(open(sys.argv[1], encoding="utf-8"))["id"])' "$WORK/release.json")"
  say "[api] 已存在 Release $TAG，更新说明（id=$REL_ID）"
  CODE="$(curl -sS -m 60 -o "$WORK/release_resp.json" -w "%{http_code}" -X PATCH \
    -H "$AUTH" -H "Accept: application/vnd.github+json" -H "Content-Type: application/json" \
    --data-binary @"$MAKE_PAYLOAD" "$API/releases/$REL_ID" || true)"
  [[ "$CODE" == "200" ]] || { cat "$WORK/release_resp.json" >&2; die "更新 Release 失败（HTTP $CODE）"; }
else
  say "[api] 创建 Release $TAG"
  CODE="$(curl -sS -m 60 -o "$WORK/release.json" -w "%{http_code}" -X POST \
    -H "$AUTH" -H "Accept: application/vnd.github+json" -H "Content-Type: application/json" \
    --data-binary @"$MAKE_PAYLOAD" "$API/releases" || true)"
  [[ "$CODE" == "201" ]] || { cat "$WORK/release.json" >&2; die "创建 Release 失败（HTTP $CODE）"; }
  REL_ID="$("$PY" -c 'import json,sys; print(json.load(open(sys.argv[1], encoding="utf-8"))["id"])' "$WORK/release.json")"
fi

# 删除同名旧资产（便于重复发布同一版本）
curl -sS -m 60 -o "$WORK/assets.json" -H "$AUTH" "$API/releases/$REL_ID/assets"
while IFS='|' read -r aid aname; do
  [[ -n "$aid" ]] || continue
  if [[ "$aname" == "$ASSET_APK" || "$aname" == "update.json" ]]; then
    say "[api] 删除旧资产 $aname（id=$aid）"
    curl -sS -m 60 -o /dev/null -X DELETE -H "$AUTH" "$API/releases/assets/$aid"
  fi
done < <("$PY" -c 'import json,sys
for a in json.load(open(sys.argv[1], encoding="utf-8")):
    print("%s|%s" % (a.get("id"), a.get("name")))' "$WORK/assets.json")

upload_asset() {
  local file="$1" name="$2" ctype="$3"
  say "[upload] $name（$(du -h "$file" | cut -f1)）…"
  CODE="$(curl -sS --connect-timeout 20 -o "$WORK/upload_resp.json" -w "%{http_code}" \
    -X POST -H "$AUTH" -H "Content-Type: $ctype" --data-binary @"$file" \
    "https://uploads.github.com/repos/$REPO/releases/$REL_ID/assets?name=$name" || true)"
  if [[ "$CODE" != "201" ]]; then
    cat "$WORK/upload_resp.json" >&2
    die "上传 $name 失败（HTTP $CODE）"
  fi
  say "[upload] $name 完成"
}

# 先传 APK，再传 update.json，避免客户端看到新清单时 APK 还没传完
upload_asset "$WORK/$ASSET_APK" "$ASSET_APK" "application/vnd.android.package-archive"
upload_asset "$WORK/update.json" "update.json" "application/json"

# ---------- 6. 验证最新清单 ----------
say "验证 releases/latest/download/update.json …"
CODE="$(curl -sSL -m 60 -o "$WORK/remote-update.json" -w "%{http_code}" \
  "https://github.com/$REPO/releases/latest/download/update.json" || true)"
[[ "$CODE" == "200" ]] || die "无法下载最新 update.json（HTTP $CODE）"
REMOTE_VERSION="$("$PY" -c 'import json,sys; print(json.load(open(sys.argv[1], encoding="utf-8")).get("version",""))' "$WORK/remote-update.json")"
[[ "$REMOTE_VERSION" == "$VERSION" ]] || die "线上 update.json 版本为 $REMOTE_VERSION，期望 $VERSION"

say ""
say "发布完成：https://github.com/$REPO/releases/tag/$TAG"
say "更新清单：https://github.com/$REPO/releases/latest/download/update.json"
say "APK 资产：$ASSET_APK（$SHA）"
