#!/usr/bin/env python3
"""按需安装 Android SDK（platforms / build-tools / platform-tools）。

不依赖 sdkmanager，也不依赖 dl.google.com 的正常 DNS：
先用 curl 直连下载，失败则查 DoH（dns.alidns.com）拿 IP 后 curl --resolve 重试。

用法:
    python3 ensure_sdk.py --sdk-root ~/Android/Sdk \
        --packages "platforms;android-35" "build-tools;35.0.0" "platform-tools"
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

BASE_URL = os.environ.get("ANDROID_REPO_URL", "https://dl.google.com/android/repository/")
REPO_XML = BASE_URL + "repository2-1.xml"
DOH_URL = "https://dns.alidns.com/resolve?name={host}&type=A"
LICENSE_HASH = "24333f8a63b6825ea9c5514f83c2829b004d1fee"


def log(msg: str) -> None:
    print(f"[ensure_sdk] {msg}", flush=True)


def run(cmd: list[str]) -> subprocess.CompletedProcess:
    return subprocess.run(cmd, capture_output=True, text=True, timeout=600)


def doh_resolve(host: str) -> str | None:
    try:
        with urllib.request.urlopen(DOH_URL.format(host=host), timeout=20) as r:
            data = json.load(r)
        for ans in data.get("Answer", []):
            if ans.get("type") == 1:
                return ans.get("data")
    except Exception as e:  # noqa: BLE001
        log(f"DoH 解析 {host} 失败：{e}")
    return None


def fetch(url: str, dest: str) -> None:
    """下载 url 到 dest；直连失败时用 DoH 得到的 IP 重试。"""
    proc = run(["curl", "-fsSL", "--retry", "2", "--max-time", "600", "-o", dest, url])
    if proc.returncode == 0 and os.path.getsize(dest) > 0:
        return
    host = urllib.parse.urlsplit(url).hostname
    ip = doh_resolve(host)
    if not ip:
        raise RuntimeError(f"下载失败且无法解析 {host}: {proc.stderr.strip()}")
    log(f"{host} 直连失败，改用 DoH 解析到的 {ip} 重试")
    proc = run([
        "curl", "-fsSL", "--retry", "2", "--max-time", "600",
        "--resolve", f"{host}:443:{ip}", "-o", dest, url,
    ])
    if proc.returncode != 0:
        raise RuntimeError(f"下载失败 {url}: {proc.stderr.strip()}")


def parse_revision(pkg: ET.Element) -> tuple[int, int, int]:
    rev = pkg.find("revision")
    if rev is None:
        return (0, 0, 0)
    return (
        int(rev.findtext("major") or 0),
        int(rev.findtext("minor") or 0),
        int(rev.findtext("micro") or 0),
    )


def pick_archive(root: ET.Element, path: str) -> str:
    """在 repository2-1.xml 里挑出该 package 的 linux 归档 URL（取最高 revision），
    同等 revision 下优先不带 ext 的正式版。"""
    candidates: list[tuple[tuple[int, int, int], int, str]] = []
    for pkg in root.findall("remotePackage"):
        if pkg.get("path") != path:
            continue
        rev = parse_revision(pkg)
        for archive in pkg.findall("archives/archive"):
            host_os = archive.findtext("host-os")
            if host_os not in (None, "linux"):
                continue
            url = archive.findtext("complete/url")
            if not url:
                continue
            ext_penalty = 1 if re.search(r"-ext\d+_", url) else 0
            candidates.append((rev, -ext_penalty, url))
    if not candidates:
        raise RuntimeError(f"仓库中找不到 {path}（linux）")
    candidates.sort()
    return candidates[-1][2]


def target_dir(sdk_root: str, path: str) -> str:
    if path.startswith("build-tools;") or path.startswith("platforms;"):
        group, ver = path.split(";", 1)
        return os.path.join(sdk_root, group, ver)
    return os.path.join(sdk_root, path.split(";")[0])


def installed(sdk_root: str, path: str) -> bool:
    d = target_dir(sdk_root, path)
    if not os.path.isdir(d):
        return False
    if path.startswith("platforms;"):
        return os.path.isfile(os.path.join(d, "android.jar"))
    if path.startswith("build-tools;"):
        return os.path.isfile(os.path.join(d, "aapt2"))
    return True


def install(sdk_root: str, path: str, url: str) -> None:
    dest = target_dir(sdk_root, path)
    log(f"安装 {path} ← {url}")
    with tempfile.TemporaryDirectory() as tmp:
        archive = os.path.join(tmp, "pkg.zip")
        fetch(BASE_URL + url, archive)
        with zipfile.ZipFile(archive) as zf:
            roots = {name.split("/")[0] for name in zf.namelist() if name.strip()}
            zf.extractall(os.path.join(tmp, "x"))
        src = os.path.join(tmp, "x", roots.pop()) if len(roots) == 1 else os.path.join(tmp, "x")
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        if os.path.exists(dest):
            shutil.rmtree(dest)
        shutil.move(src, dest)
    log(f"完成 {path} → {dest}")


def write_licenses(sdk_root: str) -> None:
    lic_dir = os.path.join(sdk_root, "licenses")
    os.makedirs(lic_dir, exist_ok=True)
    for name in ("android-sdk-license", "android-sdk-preview-license"):
        with open(os.path.join(lic_dir, name), "w", encoding="utf-8") as f:
            f.write(LICENSE_HASH + "\n")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--sdk-root", default=os.environ.get("ANDROID_HOME") or os.path.expanduser("~/Android/Sdk"))
    ap.add_argument("--packages", nargs="+",
                    default=["platforms;android-35", "build-tools;35.0.0", "platform-tools"])
    args = ap.parse_args()
    sdk_root = os.path.expanduser(args.sdk_root)

    missing = [p for p in args.packages if not installed(sdk_root, p)]
    if not missing:
        log(f"SDK 组件齐全：{sdk_root}")
        return 0

    log(f"缺少组件 {missing}，从 {REPO_XML} 安装到 {sdk_root}")
    os.makedirs(sdk_root, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        xml_path = os.path.join(tmp, "repository2-1.xml")
        fetch(REPO_XML, xml_path)
        root = ET.parse(xml_path).getroot()
    for path in missing:
        install(sdk_root, path, pick_archive(root, path))
    write_licenses(sdk_root)
    log("SDK 安装完成")
    return 0


if __name__ == "__main__":
    sys.exit(main())
