# 发布随行提词到 GitHub Releases

仓库：<https://github.com/yegang5211/TelePrompter>

## 客户端如何发现新版本

应用（`UpdateViewModel` → `UpdateClient`）请求：

```text
https://github.com/yegang5211/TelePrompter/releases/latest/download/update.json
```

清单中包含 `version`、`versionCode`、`notes` 和 `apk.url` / `apk.sha256`。应用把 `versionCode` 与自身比较，发现更新后弹窗询问；用户点「立即更新」才下载 APK，完成后调起系统安装器（系统还会再确认一次）。

## 发布步骤

1. 修改 `app/build.gradle.kts` 的 `versionCode`（递增）和 `versionName`。
2. 在 `release-notes/v<version>.md` 写明更新说明（可选，也可用 `RELEASE_NOTES` 环境变量）。
3. 构建并验证：

   ```bash
   bash skills/build-apk/scripts/build_apk.sh
   ```

4. 提交并推送源码：

   ```bash
   git add -A && git commit -m "release v<version>" && git push origin main
   ```

5. 发布 Release：

   ```bash
   bash skills/release-github/scripts/publish_release.sh
   ```

   脚本会自动：
   - 确认工作区干净并推送到 `origin/main`
   - 取 `release/` 下当前版本的 APK（没有则自动调用构建脚本）
   - 把 APK 以 ASCII 资产名 `TelePrompter-v<version>.apk` 上传
   - 生成并上传 `update.json`
   - 校验 `releases/latest/download/update.json` 已指向新版本

鉴权优先读 `GITHUB_TOKEN`，未设置时尝试从 `git credential` 读取 github.com 凭据。

## 注意

- 不要提交 `signing/`（签名密钥）、`release/`（本地 APK）和 `*.onnx`（单文件超过 GitHub 普通仓库 100MB 限制；发布 APK 已内置模型）。
- APK 必须使用同一把 `signing/release.jks` 签名，否则手机无法覆盖安装。
- 同一版本重复发布会更新现有 Release 的资产；正式升级请递增 `versionCode`。
