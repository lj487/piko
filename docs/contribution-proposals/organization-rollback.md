# 批量文件操作预览与可恢复日志

> 贡献准备草稿 / proposal only。尚未提交上游、未完成移植或编译验证。
> Base: d0cd2b63617e44906656138966c2c4005738a98e (NihilDigit/piko main)

## Issue 标题
批量文件操作预览与可恢复日志

## 使用场景
大量文件移动或重命名时，一次误操作可能导致目录混乱；用户需要在执行前确认并恢复本批操作。

## 拟定实现
从 LibraryOrganization 的 OrganizationPlan、OrganizationProgress 和恢复日志抽离通用层。复用原版索引、FileMutations/批量改名操作；以文件 ID 和原/目标父目录及名称表达操作，预览不产生写入；先持久化恢复记录再执行。

## 安全、兼容性与范围
账户隔离、操作前校验当前状态、名称冲突与目录循环检测；恢复逆序且幂等，逐项显示无法恢复原因；不得覆盖其他文件或永久删除；仅恢复本批确认后的动作，不带私人规则或固定目录。

## 验收测试
取消预览零写入、并发移动、部分失败、崩溃重启、跨目录同名、冲突、恢复重试、账户切换、旧目录已不存在。

## 现有实现来源（个人分支，仅供移植参考）
- [shared/src/commonMain/kotlin/dev/piko/shared/viewer/LibraryOrganization.kt](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/shared/src/commonMain/kotlin/dev/piko/shared/viewer/LibraryOrganization.kt)
- [shared/src/desktopTest/kotlin/dev/piko/shared/viewer/LibraryOrganizationTest.kt](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/shared/src/desktopTest/kotlin/dev/piko/shared/viewer/LibraryOrganizationTest.kt)

## 提交条件
- 检查上游当前实现、路线图 #10 和已有 Issue/PR，避免重复。
- 新增功能或架构改动先提交 Issue 并取得维护者方向确认；小型 bugfix 先在当前上游复现。
- 不引入 Viewer、个人路径、账号数据或私有整理规则。
- 按 CONTRIBUTING.md 完成 Android、桌面编译及适用测试，iOS 相关功能在真机验证。
- 确认依赖和移植代码许可；贡献者本人按 CLA.md 完成签署。
