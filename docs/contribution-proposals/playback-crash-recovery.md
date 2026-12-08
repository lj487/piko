# 播放异常结束后的安全恢复

> 贡献准备草稿 / proposal only。尚未提交上游、未完成移植或编译验证。
> Base: d0cd2b63617e44906656138966c2c4005738a98e (NihilDigit/piko main)

## Issue 标题
播放异常结束后的安全恢复

## 使用场景
播放后端异常退出可能导致用户反复遇到同一个故障。

## 拟定实现
提取 PlayerGuard 的持久化会话标记；仅记录后端、版本和有限阶段枚举，不记录文件名、账号、链接或 token。原版只有可用且已注册的备用后端时才能切换，否则提示安全重试或返回列表。

## 安全、兼容性与范围
不要把残留标记等同于已确认崩溃；系统强杀、内存压力、手动结束或后台终止均可能发生。清除后台标记，设一次性恢复上限，避免自动循环；提供用户重试。与原版异常日志衔接，不引入 OwnPlayer/Viewer。

## 验收测试
正常结束、异常中止、前后台切换、连续故障、无备用后端、设置重置、标记损坏、隐私检查。

## 现有实现来源（个人分支，仅供移植参考）
- [shared/src/commonMain/kotlin/dev/piko/shared/viewer/player/PlayerGuard.kt](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/shared/src/commonMain/kotlin/dev/piko/shared/viewer/player/PlayerGuard.kt)
- [shared/src/desktopTest/kotlin/dev/piko/shared/viewer/player/PlayerGuardTest.kt](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/shared/src/desktopTest/kotlin/dev/piko/shared/viewer/player/PlayerGuardTest.kt)

## 提交条件
- 检查上游当前实现、路线图 #10 和已有 Issue/PR，避免重复。
- 新增功能或架构改动先提交 Issue 并取得维护者方向确认；小型 bugfix 先在当前上游复现。
- 不引入 Viewer、个人路径、账号数据或私有整理规则。
- 按 CONTRIBUTING.md 完成 Android、桌面编译及适用测试，iOS 相关功能在真机验证。
- 确认依赖和移植代码许可；贡献者本人按 CLA.md 完成签署。
