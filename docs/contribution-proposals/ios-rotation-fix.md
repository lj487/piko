# iOS 播放旋转后 Compose 弹层尺寸失效

> 贡献准备草稿 / proposal only。尚未提交上游、未完成移植或编译验证。
> Base: d0cd2b63617e44906656138966c2c4005738a98e (NihilDigit/piko main)

## Issue 标题
iOS 播放旋转后 Compose 弹层尺寸失效

## 使用场景
从横屏播放器返回后，弹层可能沿用旧窗口尺寸，产生错位或触摸区域异常。先在原版当前提交确认可复现；不要改变原版默认屏幕方向策略。

## 拟定实现
参考 IosLayers.kt：在旋转完成和根布局尺寸变化时刷新弹层布局。优先使用 Compose/UIKit 公开生命周期或尺寸更新能力；仅当验证有效且无副作用时采用短时不可聚焦 Popup 触发布局的备选方案。

## 安全、兼容性与范围
不要以固定延时掩盖竞态。记录实际 bounds 与方向；无需引入自定义 UIKit 播放器。若最新版已修复则不提交重复补丁。

## 验收测试
iPhone 横屏左右、竖屏、关闭播放器、快速旋转、打开菜单/对话框/底部面板、iPad 分屏与窗口尺寸变化，确认焦点和点击不受影响。

## 现有实现来源（个人分支，仅供移植参考）
- [ui/src/iosMain/kotlin/dev/piko/ui/ios/IosLayers.kt](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/ui/src/iosMain/kotlin/dev/piko/ui/ios/IosLayers.kt)
- [iosApp/Piko/PikoApp.swift](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/iosApp/Piko/PikoApp.swift)

## 提交条件
- 检查上游当前实现、路线图 #10 和已有 Issue/PR，避免重复。
- 新增功能或架构改动先提交 Issue 并取得维护者方向确认；小型 bugfix 先在当前上游复现。
- 不引入 Viewer、个人路径、账号数据或私有整理规则。
- 按 CONTRIBUTING.md 完成 Android、桌面编译及适用测试，iOS 相关功能在真机验证。
- 确认依赖和移植代码许可；贡献者本人按 CLA.md 完成签署。
