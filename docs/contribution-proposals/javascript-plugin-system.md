# 受限 JavaScript 插件和 JSON 配置

> 贡献准备草稿 / proposal only。尚未提交上游、未完成移植或编译验证。
> Base: d0cd2b63617e44906656138966c2c4005738a98e (NihilDigit/piko main)

## Issue 标题
受限 JavaScript 插件和 JSON 配置

## 使用场景
让用户自定义文件列表、过滤、排序与批量操作计划，不为每个小规则重新编译。

## 拟定实现
参考 Viewer 的 JavaScriptCore/Rhino 和 JSON hook 契约；第一阶段仅纯数据输入输出、列表过滤排序，无文件写权限。第二阶段在原版确认计划机制完善后考虑移动、改名操作。与原版架构讨论统一平台支持（包括 Android）。

## 安全、兼容性与范围
新脚本默认禁用；没有网络、文件、凭据或宿主反射能力。仅协程超时不足以强制终止 CPU 死循环，必须证明引擎可中断并限制内存/数据大小；同步与插件信任边界、平台政策、依赖许可先审查；所有输出验证。禁止永久删除。

## 验收测试
跨引擎契约、死循环、内存耗尽、非法输出、路径穿越、账号隔离、脚本更新、禁用与异常回退、未确认零写入、Android/桌面编译和 iOS 真机。

## 现有实现来源（个人分支，仅供移植参考）
- [shared/src/commonMain/kotlin/dev/piko/shared/viewer/plugins/Plugins.kt](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/shared/src/commonMain/kotlin/dev/piko/shared/viewer/plugins/Plugins.kt)
- [shared/src/commonMain/kotlin/dev/piko/shared/viewer/PluginActions.kt](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/shared/src/commonMain/kotlin/dev/piko/shared/viewer/PluginActions.kt)
- [docs/plugins/README.md](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/docs/plugins/README.md)

## 提交条件
- 检查上游当前实现、路线图 #10 和已有 Issue/PR，避免重复。
- 新增功能或架构改动先提交 Issue 并取得维护者方向确认；小型 bugfix 先在当前上游复现。
- 不引入 Viewer、个人路径、账号数据或私有整理规则。
- 按 CONTRIBUTING.md 完成 Android、桌面编译及适用测试，iOS 相关功能在真机验证。
- 确认依赖和移植代码许可；贡献者本人按 CLA.md 完成签署。
