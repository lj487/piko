# -*- coding: utf-8 -*-
"""
从现在的提交做出自测分支 `viewer-selftest`（只有它，每次重做），推上去以后手动跑 `iOS Native validation`。

    python scripts/viewer/selftest_branch.py            只在本机做
    python scripts/viewer/selftest_branch.py --push     做好、强制推上去、开始跑

这个分支不并回任何地方。流程只在失败时上传日志，所以自测分支故意让启动检查失败；跑完用 selftest_read.py 看。
只看界面的那次不跑单元测试（省半小时）；单元测试另外直接在要发布的分支上跑（有一个原版就有的失败）。
"""
import argparse
import shutil
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BRANCH = "viewer-selftest"
IOS = "ui/src/iosMain/kotlin/dev/piko/ui/ios/"


def git(*args, cwd=ROOT):
    return subprocess.run(["git", *args], cwd=cwd, check=True, capture_output=True, text=True, encoding="utf-8").stdout.strip()


def edit(path, *pairs):
    raw = path.read_bytes().decode("utf-8")
    nl = "\r\n" if "\r\n" in raw else "\n"
    text = raw.replace("\r\n", "\n")
    for old, new in pairs:
        if text.count(old) != 1:
            raise SystemExit(f"{path.name}：要改的地方有 {text.count(old)} 处：{old[:60]}")
        text = text.replace(old, new)
    path.write_bytes(text.replace("\n", nl).encode("utf-8"))


def apply(work):
    shutil.copy(ROOT / "selftest/IosSelfTest.kt", work / IOS / "IosSelfTest.kt")
    shutil.copy(ROOT / "selftest/video", work / "iosApp/Piko/selftest.mp4")
    edit(work / IOS / "MainViewController.kt",
         ('"App started: Piko', '"App begun: Piko'),
         ("    val videoPlayer: VideoPlayerHost = iosVideoPlayerHost(services, playerScope, platform = platform)\n",
          "    val videoPlayer: VideoPlayerHost = iosVideoPlayerHost(services, playerScope, platform = platform)\n\n    init {\n        IosSelfTest.start(videoPlayer, playerScope)\n    }\n"),
         ("    KeepLayersInPlace()\n}", "    KeepLayersInPlace()\n    SelfTestSheet()\n}"))
    edit(work / "iosApp/Piko/PikoApp.swift",
         ("scene.requestGeometryUpdate(preferences) { _ in }", 'scene.requestGeometryUpdate(preferences) { error in print("SELFTEST geometry \\(error.localizedDescription)") }'))
    with (work / "build.gradle.kts").open("a", encoding="utf-8", newline="\n") as out:
        out.write('\n// 自测分支不跑单元测试\nsubprojects {\n    tasks.configureEach {\n'
                  '        if (name in setOf("iosSimulatorArm64Test", "linkDebugTestIosSimulatorArm64", "compileTestKotlinIosSimulatorArm64")) enabled = false\n    }\n}\n')


def main():
    args = argparse.ArgumentParser()
    args.add_argument("--push", action="store_true")
    push = args.parse_args().push
    head = git("rev-parse", "HEAD")
    work = Path(tempfile.mkdtemp(prefix="selftest-")) / "tree"
    git("worktree", "add", "--detach", str(work), head)
    try:
        apply(work)
        git("add", "-A", cwd=work)
        git("commit", "-q", "-m", f"自测 {head[:8]}（不并回）", cwd=work)
        made = git("rev-parse", "HEAD", cwd=work)
        git("update-ref", f"refs/heads/{BRANCH}", made)
        print(BRANCH, made[:8], "来自", head[:8])
        if push:
            git("push", "-q", "--force", "origin", f"{made}:refs/heads/{BRANCH}")
            subprocess.run(["gh", "workflow", "run", "ios-native.yml", "-R", "lj487/piko", "--ref", BRANCH, "-f", "sdk-main=false"], check=True)
    finally:
        git("worktree", "remove", "--force", str(work))


if __name__ == "__main__":
    main()
