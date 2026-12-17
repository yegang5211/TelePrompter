#!/usr/bin/env python3
"""构建前的 DNS 自检：关键域名解析不了时，用 DoH 解析结果写进 /etc/hosts。

本机（WSL）的 resolv.conf 经常指向已失效的网关 DNS，表现为 curl 能通、
JVM 报 java.net.UnknownHostException。这里只处理构建必需的几个域名，
写入 /etc/hosts 中带标记的一段，重复执行会整段刷新。

不阻塞构建：拿不到 sudo 或解析失败时只打印警告，返回 0。
"""
from __future__ import annotations

import json
import os
import socket
import subprocess
import sys
import tempfile
import urllib.request

HOSTS = [
    "dl.google.com",          # Android SDK 仓库
    "services.gradle.org",    # gradle wrapper 发行包
    "jitpack.io",             # sherpa-onnx
    "plugins.gradle.org",     # gradle 插件门户
    "repo1.maven.org",        # maven central
    "maven.aliyun.com",       # 国内镜像
]
MARK_BEGIN = "# >>> omp-dns-guard"
MARK_END = "# <<< omp-dns-guard"
DOH = "https://dns.alidns.com/resolve?name={host}&type=A"


def log(msg: str) -> None:
    print(f"[dns] {msg}", flush=True)


def resolves(host: str) -> bool:
    """能解析且 443 端口可连通才算正常（只看解析会被过期的 hosts 记录骗过）。"""
    for timeout in (6, 10):          # CDN 边缘偶尔首连慢，重试一次
        try:
            with socket.create_connection((host, 443), timeout=timeout):
                return True
        except Exception:  # noqa: BLE001
            continue
    return False


def doh(host: str) -> str | None:
    try:
        with urllib.request.urlopen(DOH.format(host=host), timeout=20) as r:
            data = json.load(r)
        for ans in data.get("Answer", []):
            if ans.get("type") == 1:
                return ans["data"]
    except Exception as e:  # noqa: BLE001
        log(f"DoH 解析 {host} 失败：{e}")
    return None


def rewrite_hosts(entries: dict[str, str]) -> bool:
    try:
        with open("/etc/hosts", encoding="utf-8") as f:
            lines = f.read().splitlines()
    except OSError as e:
        log(f"读取 /etc/hosts 失败：{e}")
        return False

    kept, skip = [], False
    for line in lines:
        if line.startswith(MARK_BEGIN):
            skip = True
            continue
        if line.startswith(MARK_END):
            skip = False
            continue
        if not skip:
            kept.append(line)
    kept.append("")
    kept.append(f"{MARK_BEGIN}")
    kept += [f"{ip} {host}" for host, ip in entries.items()]
    kept.append(MARK_END)

    try:
        with tempfile.NamedTemporaryFile("w", encoding="utf-8", delete=False) as tf:
            tf.write("\n".join(kept) + "\n")
            path = tf.name
        rc = subprocess.run(["sudo", "-n", "cp", path, "/etc/hosts"], capture_output=True, text=True)
        os.unlink(path)
        if rc.returncode != 0:
            log(f"写入 /etc/hosts 需要 sudo 免密：{rc.stderr.strip()}")
            return False
    except Exception as e:  # noqa: BLE001
        log(f"写入 /etc/hosts 失败：{e}")
        return False
    return True


def read_block() -> dict[str, str]:
    """读出 /etc/hosts 里本工具写过的标记块，供合并使用。"""
    entries: dict[str, str] = {}
    try:
        with open("/etc/hosts", encoding="utf-8") as f:
            inside = False
            for line in f:
                line = line.strip()
                if line.startswith(MARK_BEGIN):
                    inside = True
                    continue
                if line.startswith(MARK_END):
                    inside = False
                    continue
                if inside and line:
                    parts = line.split()
                    if len(parts) >= 2:
                        entries[parts[1]] = parts[0]
    except OSError:
        pass
    return entries


def main() -> int:
    missing = [h for h in HOSTS if not resolves(h)]
    if not missing:
        log("构建依赖域名解析正常")
        return 0
    log(f"解析/连接失败：{', '.join(missing)}，尝试用 DoH 结果更新 /etc/hosts")

    entries = read_block()          # 保留已有的可用记录
    for host in missing:
        ip = doh(host) or entries.get(host)
        if ip:
            entries[host] = ip
    if not entries:
        log("DoH 也没拿到 IP，构建可能因下载依赖失败")
        return 0
    if not rewrite_hosts(entries):
        log("未能自动修复，请手动检查 /etc/resolv.conf 或 /etc/hosts")
        return 0

    still = [h for h in HOSTS if not resolves(h)]
    log("修复后仍不可达：" + ", ".join(still) if still else f"已更新 {len(entries)} 条 hosts 记录")
    return 0


if __name__ == "__main__":
    sys.exit(main())
