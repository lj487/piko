# 多文件批量导入下载链接

> 贡献准备草稿 / proposal only。尚未提交上游、未完成移植或编译验证。
> Base: d0cd2b63617e44906656138966c2c4005738a98e (NihilDigit/piko main)

## Issue 标题
多文件批量导入下载链接

## 使用场景
在现有链接解析界面一次选择多个种子或 TXT 文件；不用逐个导入。先核对原版当前是否已经提供相同行为。

## 拟定实现
抽离 PickedLinks.kt 的文件大小限制、解析结果汇总与去重；复用原版已有 torrent、磁力和 ED2K 解析及确认入口，统一错误展示，不改变下载目标和提交逻辑。

## 安全、兼容性与范围
限制文件和总批量大小；解析单个失败不影响其他项；不同链接标识的规范化不能误合并；确认前无网络提交，不把本地文件内容写进日志。

## 验收测试
多个 TXT/种子、重复链接、空文件、损坏种子、编码差异、超限文件、选择取消、部分解析失败、确认前零提交、跨平台文件选择。

## 现有实现来源（个人分支，仅供移植参考）
- [shared/src/commonMain/kotlin/dev/piko/shared/viewer/imports/PickedLinks.kt](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/shared/src/commonMain/kotlin/dev/piko/shared/viewer/imports/PickedLinks.kt)
- [shared/src/desktopTest/kotlin/dev/piko/shared/viewer/imports/PickedLinksTest.kt](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/shared/src/desktopTest/kotlin/dev/piko/shared/viewer/imports/PickedLinksTest.kt)

## 提交条件
- 检查上游当前实现、路线图 #10 和已有 Issue/PR，避免重复。
- 新增功能或架构改动先提交 Issue 并取得维护者方向确认；小型 bugfix 先在当前上游复现。
- 不引入 Viewer、个人路径、账号数据或私有整理规则。
- 按 CONTRIBUTING.md 完成 Android、桌面编译及适用测试，iOS 相关功能在真机验证。
- 确认依赖和移植代码许可；贡献者本人按 CLA.md 完成签署。
