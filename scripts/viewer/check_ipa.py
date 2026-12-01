# -*- coding: utf-8 -*-
"""
发布前看一眼编出来的 IPA：版本、没有签名、没有带出电脑上的路径。

    python -I scripts/viewer/check_ipa.py <文件> <版本> <构建号>
"""
import hashlib
import os
import plistlib
import struct
import sys
import zipfile


def main(path, version, build):
    raw = open(path, "rb").read()
    z = zipfile.ZipFile(path)
    names = z.namelist()
    info = plistlib.loads(z.read("Payload/Piko.app/Info.plist"))
    binary = z.read("Payload/Piko.app/Piko")
    count, at, commands = struct.unpack("<I", binary[16:20])[0], 32, []
    for _ in range(count):
        command, size = struct.unpack("<II", binary[at:at + 8])
        commands.append(command)
        at += size
    home = os.path.basename(os.path.expanduser("~"))
    checks = {
        "压缩包完好": z.testzip() is None,
        "版本": info.get("CFBundleShortVersionString") == version and info.get("CFBundleVersion") == build,
        "arm64": binary[:4] == b"\xcf\xfa\xed\xfe",
        "没有签名": 0x1D not in commands and not any("mobileprovision" in n or "_CodeSignature" in n for n in names),
        "路径正常": not any(n.startswith("/") or ".." in n for n in names),
        "是看片版": "只看模式".encode("utf-16-le") in binary and "_待删除".encode("utf-16-le") in binary,
        "没有本机路径": not any(w.encode() in binary for w in (f"C:\\Users\\{home}", f"/Users/{home}/")),
        "没有自测": not any("selftest" in n for n in names) and b"SELFTEST" not in binary and "SELFTEST".encode("utf-16-le") not in binary,
    }
    print("大小", len(raw), "sha256", hashlib.sha256(raw).hexdigest())
    print(info.get("CFBundleIdentifier"), info.get("CFBundleShortVersionString"), info.get("CFBundleVersion"), "iOS", info.get("MinimumOSVersion"))
    for name, ok in checks.items():
        print("过" if ok else "没过", name)
    return 0 if all(checks.values()) else 1


if __name__ == "__main__":
    if len(sys.argv) != 4:
        raise SystemExit(__doc__)
    sys.exit(main(*sys.argv[1:]))
