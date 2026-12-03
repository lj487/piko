# 看片版怎么发布

电脑上能测的都在电脑上测，苹果的只有 GitHub 能编。一次大约两小时，多数时间在等机器。

## 步骤

1. 在 `viewer-<版本>` 上做。改动写进 [VIEWER.md](VIEWER.md)，挑了原版的提交记进 [UPSTREAM.md](UPSTREAM.md)。
   版本号（用户 2026-12-02 定的）：一两处修改、按反馈改的只升第三位（1.4.1、1.4.2）；一批新功能才升中间那位。构建号每次加一，不回头。
2. 电脑上：`python scripts/viewer/check.py`（桌面测试和五个界面场景，约十分钟；`PATH` 里要有 Python，发布说明的测试要用）。
   小版本可以先只跑改到的测试（`gradlew :shared:desktopTest --tests ...`），过了就推上去开始编，完整的这一遍和 GitHub 同时跑；没过就取消 GitHub 上的。
3. 推上去之前查有没有带出私人内容：电脑端仓库的 `tools/piko_privacy.py <上一版> <这一版>`，要全空。提交用 noreply 邮箱。
4. 推上去，同时开始：
   - 包：`gh workflow run ios-ipa.yml --ref viewer-<版本> -f version=<版本> -f version-code=<构建号> -f configuration=Release`（45 到 100 分钟）。
   - 自测：`python scripts/viewer/selftest_branch.py --push`，跑完 `python scripts/viewer/selftest_read.py <运行编号> <文件夹>`，看截图和 `SELFTEST` 的行。
   - 改了 `shared` 的 iOS 或公共代码时，再在 `viewer-<版本>` 上跑一次 `iOS Native validation`：单元测试要在苹果的正则引擎上过一遍。
     `IosPikoTreeDatabaseFactoryTest` 有一项原版就过不了，只看有没有别的。
5. 包编好：`gh api repos/lj487/piko/actions/artifacts/<编号>/zip > piko.ipa`，`python -I scripts/viewer/check_ipa.py piko.ipa <版本> <构建号>`，要全过。
6. 发布：标签 `viewer-<版本>`，设成 Latest；从公开的地址下载回来，核对 sha256。
7. 用户装上没问题以后并回 `viewer`。

## 要记得的

- 这个仓库是公开的：提交、说明、测试、截图里不能有片名、番号、人名、网盘内容、邮箱、电脑上的路径。
- gh 的令牌没有 `workflow` 权限：不能改流程文件，也不能在流程文件不同的提交上打标签。
- 同一个分支再触发一次会取消正在跑的那次；要并行就用另一个分支。
- 测试名里不要有逗号，苹果那边编不过。Swift 的属性名不要和系统的重名（比如 `next`），只有 GitHub 上才看得出来。
- GitHub 的苹果机器有时没空，任务一步没跑就被取消，重跑就好。因为用得太多被暂停时告诉用户，不换地方绕过。
- 人脸模型在 `face-models-1` 发布页，只有模型。换模型要新开一个标签，并改 `ViewerTab.kt` 里的地址。

## 和电脑端的约定

手机和电脑隔着网盘 `/_片库` 传东西，两边的程序可以不是同一天的：

- 改动（手机写、电脑读）：样例在 `shared/src/desktopTest/resources/viewer-contract/edits.jsonl`，电脑端有一模一样的一份，两边各自对着测。
  加一种改动、改字段时两份一起换，测试里的校验值也一起换。
- 索引、规则、查重结果、指纹表、样脸（电脑写、手机读）：都带 `version`；手机读不懂就说要更新，不猜。索引里的 `ops` 说电脑会读哪些改动，没有的手机不给按钮。
- 先部署电脑端，再发手机端。
