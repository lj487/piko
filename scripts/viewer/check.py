# -*- coding: utf-8 -*-
"""
看片版发布前在电脑上跑一遍：桌面测试、几个界面场景（假网盘，真的点一遍）。

    python scripts/viewer/check.py              都跑
    python scripts/viewer/check.py tests        只跑测试
    python scripts/viewer/check.py alike faces  只跑这几个场景

要先设好 JAVA_HOME 和 ANDROID_HOME。iOS 和 Swift 只有 GitHub 能编，见 docs/RELEASING.md。
"""
import os
import re
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MODULES = ["shared", "ui", "ui-core", "ui-drive", "ui-player", "ui-settings"]
SCENARIOS = ["edit", "import", "faces", "alike", "portrait", "plugins"]
GRADLE = str(ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew"))


def gradle(*args):
    """这台电脑上 Gradle 偶尔连不上自己的后台进程（BindException），重来就好。"""
    for _ in range(4):
        done = subprocess.run([GRADLE, "--priority", "low", *args], cwd=ROOT, capture_output=True, text=True, encoding="utf-8", errors="replace")
        text = done.stdout + done.stderr
        if "BindException" not in text:
            break
        time.sleep(5)
    return done.returncode == 0, text


def why(text):
    return "\n".join(re.findall(r"^(?:e: .*|.* FAILED|Exception in .*|.*AssertionError.*)$", text, re.M)[:15])


def counted():
    total = skipped = failed = 0
    for module in MODULES:
        for report in (ROOT / module / "build/test-results/desktopTest").glob("*.xml"):
            m = re.search(r'tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"', report.read_text(encoding="utf-8"))
            total, skipped, failed = total + int(m[1]), skipped + int(m[2]), failed + int(m[3]) + int(m[4])
    return total, skipped, failed


def main(wanted):
    bad = []
    if not wanted or "tests" in wanted:
        ok, text = gradle(*[f":{m}:desktopTest" for m in MODULES])
        print("测试", "过" if ok else "没过", "共 %d，跳过 %d，失败 %d" % counted())
        if not ok:
            bad.append("tests")
            print(why(text))
    for name in SCENARIOS:
        if wanted and name not in wanted:
            continue
        ok, text = gradle(":shots:run", f"--args=verify-viewer-{name}")
        print("场景", name, "过" if ok else "没过")
        if not ok:
            bad.append(name)
            print(why(text))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
