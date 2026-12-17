#!/usr/bin/env python3
"""预置 Gradle 发行包，避免 gradlew 从 services.gradle.org 慢速下载。

本机到官方源只有十几 KB/s，到腾讯云镜像约 7MB/s。脚本按 gradle-wrapper.properties
里的 distributionUrl 算出 wrapper 缓存目录（MD5 → base36），把镜像上的同版本 zip
放进缓存并解压，同时写 .ok 标记，之后 ./gradlew 直接复用。

可选环境变量:
    GRADLE_DIST_MIRROR  镜像根地址，默认 https://mirrors.cloud.tencent.com/gradle/
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.parse
import urllib.request


MIRROR = os.environ.get("GRADLE_DIST_MIRROR", "https://mirrors.cloud.tencent.com/gradle/")
DOH = "https://dns.alidns.com/resolve?name={host}&type=A"


def log(msg: str) -> None:
    print(f"[gradle] {msg}", flush=True)


def wrapper_hash(url: str) -> str:
    n = int.from_bytes(hashlib.md5(url.encode()).digest(), "big")
    digits = "0123456789abcdefghijklmnopqrstuvwxyz"
    out = ""
    while n:
        out = digits[n % 36] + out
        n //= 36
    return out


def read_dist_url(root: str) -> str:
    props = os.path.join(root, "gradle", "wrapper", "gradle-wrapper.properties")
    with open(props, encoding="utf-8") as f:
        for line in f:
            if line.startswith("distributionUrl="):
                raw = line.split("=", 1)[1].strip()
                return raw.replace("\\:", ":").replace("\\=", "=").replace("\\\\", "\\")
    raise RuntimeError(f"没在 {props} 找到 distributionUrl")


def doh(host: str) -> str | None:
    try:
        with urllib.request.urlopen(DOH.format(host=host), timeout=20) as r:
            data = json.load(r)
        for ans in data.get("Answer", []):
            if ans.get("type") == 1:
                return ans["data"]
    except Exception:  # noqa: BLE001
        pass
    return None


def download(url: str, dest: str) -> bool:
    proc = subprocess.run(
        ["curl", "-fsSL", "--retry", "2", "--max-time", "1800", "-o", dest, url],
        capture_output=True, text=True,
    )
    if proc.returncode == 0 and os.path.getsize(dest) > 1_000_000:
        return True
    host = urllib.parse.urlsplit(url).hostname
    ip = doh(host) if host else None
    if ip:
        log(f"{host} 直连失败，改用 {ip} 重试")
        proc = subprocess.run(
            ["curl", "-fsSL", "--retry", "2", "--max-time", "1800",
             "--resolve", f"{host}:443:{ip}", "-o", dest, url],
            capture_output=True, text=True,
        )
        if proc.returncode == 0 and os.path.getsize(dest) > 1_000_000:
            return True
    return False


def find_gradle_bin(dist_dir: str) -> str | None:
    try:
        for name in sorted(os.listdir(dist_dir)):
            cand = os.path.join(dist_dir, name, "bin", "gradle")
            if os.path.isfile(cand):
                return cand
    except OSError:
        pass
    return None


def main() -> int:
    root = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
    gradle_home = os.environ.get("GRADLE_USER_HOME") or os.path.expanduser("~/.gradle")
    dist_url = read_dist_url(root)
    zip_name = dist_url.rsplit("/", 1)[-1]
    dist_name = zip_name.removesuffix(".zip")

    dist_dir = os.path.join(gradle_home, "wrapper", "dists", dist_name, wrapper_hash(dist_url))
    marker = os.path.join(dist_dir, zip_name + ".ok")
    existing = find_gradle_bin(dist_dir)
    if os.path.isfile(marker) and existing:
        log(f"已就绪：{existing}")
        return 0

    os.makedirs(dist_dir, exist_ok=True)
    zip_path = os.path.join(dist_dir, zip_name)
    ok = os.path.isfile(zip_path) and os.path.getsize(zip_path) > 1_000_000
    if ok:
        log(f"复用已下载的 {zip_path}")
    else:
        for url in [MIRROR.rstrip("/") + "/" + zip_name, dist_url]:
            log(f"下载 {url}")
            if download(url, zip_path):
                ok = True
                break
            log("下载失败，换下一个源")
    if not ok:
        log("Gradle 发行包下载失败，gradlew 会尝试自行下载（可能很慢）")
        return 0

    with tempfile.TemporaryDirectory() as tmp:
        inner = os.path.join(tmp, "x")
        # 用 unzip 而不是 zipfile：保留 bin/gradle 的可执行位
        rc = subprocess.run(["unzip", "-q", "-o", zip_path, "-d", inner],
                            capture_output=True, text=True)
        if rc.returncode != 0:
            log(f"解压失败：{rc.stderr.strip()}")
            return 0
        tops = [p for p in os.listdir(inner) if os.path.isdir(os.path.join(inner, p))]
        if len(tops) != 1:
            log(f"压缩包结构异常（顶层目录：{tops}），放弃预置")
            return 0
        src = os.path.join(inner, tops[0])
        target = os.path.join(dist_dir, tops[0])
        if os.path.isdir(target):
            shutil.rmtree(target)
        shutil.move(src, target)

    for leftover in os.listdir(dist_dir):
        if leftover.endswith(".part"):
            os.unlink(os.path.join(dist_dir, leftover))
    with open(marker, "w", encoding="utf-8") as f:
        f.write("")
    log(f"预置完成：{find_gradle_bin(dist_dir)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
