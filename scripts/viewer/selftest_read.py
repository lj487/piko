# -*- coding: utf-8 -*-
"""
看一次自测的结果：下载日志，打印 SELFTEST 的行，把截图存出来。

    python scripts/viewer/selftest_read.py <运行编号> <存到哪个文件夹>
"""
import base64
import io
import re
import subprocess
import sys
import zipfile
from collections import defaultdict
from pathlib import Path

REPO = "lj487/piko"


def main(run, out):
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    made = subprocess.run(["gh", "api", f"repos/{REPO}/actions/runs/{run}/artifacts", "-q", ".artifacts[0].id"], check=True, capture_output=True, text=True).stdout.strip()
    if not made:
        raise SystemExit("没有日志：可能没跑到，或者自测没有按设计失败")
    z = zipfile.ZipFile(io.BytesIO(subprocess.run(["gh", "api", f"repos/{REPO}/actions/artifacts/{made}/zip"], check=True, capture_output=True).stdout))
    texts = {name: z.read(name).decode("utf-8", "replace") for name in z.namelist() if name.endswith((".log", ".txt"))}
    build = next((t for n, t in texts.items() if n.endswith("piko-ios-build.log")), "")
    for line in re.findall(r"^.*error:.*$", build, re.M)[:20]:
        print("编译", line[-200:])
    log = next((t for n, t in texts.items() if n.endswith("piko-sim-stdout.log")), "")
    shots = defaultdict(dict)
    for line in log.splitlines():
        if line.startswith(("SELFTEST", "Piko geometry")):
            print(line[:400])
        elif m := re.match(r"SHOT (\S+) (\d+) (\S+)", line):
            shots[m[1]][int(m[2])] = m[3]
    for name, parts in shots.items():
        (out / f"{name}.jpg").write_bytes(base64.b64decode("".join(parts[i] for i in sorted(parts))))
        print("截图", out / f"{name}.jpg")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit(__doc__)
    main(sys.argv[1], sys.argv[2])
