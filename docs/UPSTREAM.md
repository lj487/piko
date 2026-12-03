# 看片版怎么跟原版

看片版只有一个人用，求稳不求新。原版更新很快，不整体合并，只挑有用的提交。

## 分支

- `main`：原版的样子，不在上面改。
- `viewer`：看片版。每次发布前在 `viewer-<版本>` 上做，测过、发布以后快进并回 `viewer`，再删掉 `viewer-<版本>`；发过的版本都有标签。
- `viewer-selftest`：模拟器自测，由 `scripts/viewer/selftest_branch.py` 每次从当前提交重做，不并回。
- `viewer-desktop-tv`：Windows 桌面版和安卓电视版，另外做，没有并回。
- 车屏测试图案包只剩标签 `viewer-0.4.0-pattern`，不跟着更新。

## 挑提交的办法

1. `git fetch upstream`，`git log --oneline <上次看到的提交>..upstream/main` 逐个看改了什么，不只看标题。
2. 值得要的：安全修复、iOS 上会碰到的崩溃和内存问题、网盘接口变了不跟就不能用的。
3. 不要的：还没正式发布的大改（目录数据库、缓存、下载那几块）、桌面和安卓、流程文件（推不上来，也用不着）、
   已经被看片版拿掉的功能（上传、改名、原版自绘的 iOS 播放器）。
4. `git cherry-pick -x`，冲突时保留看片版的闸门和一行接口；挑完跑 `Test`。
5. 在下面记一笔。

网盘接口的登录或签名变了、旧版登不上时，才考虑整体合并到新的正式版；那时把下面“接口”一节列的每一处都核对一遍。

## 看片版的代码在哪

自己的代码放在自己的目录，原版文件里只留一两行：

| 目录 | 内容 |
|---|---|
| `shared/.../viewer/` | 闸门、待删除、人物索引、观看记录、诊断、停车锁、手动改人物、目录、查重、海报（都有测试）；手机自己做的几样活在 `*Work.kt`，共用的在 `WorkContext.kt` |
| `shared/.../viewer/imports/` | 导入整理，照电脑的 `cloudimport.py` 搬的；对照答案由 pikpak-hub 的 `tools/phone_fixture.py` 生成 |
| `ui/.../ui/viewer/` | 人物、人物页、最近、“我的”里的几行、改人物和导入的面板 |
| `ui/src/iosMain/.../ios/Ios*.kt`、`SkiaPicture.kt`、`iosApp/Piko/*.swift` | 系统播放器、字幕叠层、车载、开屏锁、取画面找脸、打开磁力和种子 |
| `selftest/`、`scripts/viewer/` | 模拟器自测、发布前的检查（[RELEASING.md](RELEASING.md)） |
| `shots/.../Viewer*Scenario.kt` | `:shots:run --args=verify-viewer-edit`、`verify-viewer-import`：用假网盘把界面点一遍 |

## 接口（原版文件里改过的地方）

- `Destinations.kt`：`MainTab` 多了人物、最近两页；`MainTab.shown`、`home`、`inBar` 决定导航栏和第一页。
- `MainShellViews.kt`、`PikoMainScaffold.kt`：标签页内容和人物页交给 `ViewerTab`、`ViewerPersonScreen`。
- `ProfileScreen.kt`：`viewerRows` 换掉用不上的两组入口。
- 桌面 `Main.kt`、安卓 `PikoApplication.kt`：同样设闸门并传 `gated`；`PlayerScreenState.kt`、`VideoPlayerWindow.kt`、`MediampVideoPlayerScreen.kt` 各有一两行接看片版；`MainActivity.kt` 换成 `TvApp`。
- `IosServices.kt`：设 `ViewerMode.gate`（闸门）和 `ViewerMode.data`。**没设闸门就不是看片版，合并时这一行不能丢。**
- `DriveTreeIndex.kt`、`SqliteTreeStore.kt`：各多一个只读的 `realNodes`，看片版的目录从这里取（`viewer/TreeSource.kt`）；表结构变了要跟着改。
- 其余用 `ViewerMode.active` 判断的地方：`grep -rn ViewerMode --include=*.kt`。

## 记录

| 日期 | 看到 | 要了 | 没要 |
|---|---|---|---|
| 2026-11-30 | `84e41cd..upstream/main`，9 个 | `088aa39d`：图片解码太大的文件时不会把内存占满 | `5c5dcf93`、`68a32394`、`dc71efbe`、`cde8aa05`、`1597a94c`、`4bd8a234`：没发布的大改；`95797b14`：流程文件和已拿掉的播放器；`1fc8b615`：只是流程和依赖前面那些的测试 |
