# iOS 可选应用锁与后台隐私遮罩

> 贡献准备草稿 / proposal only。尚未提交上游、未完成移植或编译验证。
> Base: d0cd2b63617e44906656138966c2c4005738a98e (NihilDigit/piko main)

## Issue 标题
iOS 可选应用锁与后台隐私遮罩

## 使用场景
原版作为通用云盘客户端，在共享手机或多任务预览时有保护文件列表的需求。

## 拟定实现
从 PrivacyLock.swift、IosPrivacyLock.kt 抽离 LocalAuthentication 验证和遮罩。原版设置新增本机开关，默认关闭；开启或关闭需系统认证。保留原版 Compose、账号切换、播放器及 PiP。将私有 Viewer 文案和偏好键替换为通用配置。

## 安全、兼容性与范围
以 scene 生命周期管理每个应用窗口，进入 inactive 即遮挡任务切换快照；系统认证造成的 inactive 不重复发起认证。无密码时清楚提示，认证失败或取消保留遮罩；不泄露文件名。

## 验收测试
Face ID、Touch ID、密码、无密码、认证取消、冷启动、后台返回、15 秒宽限、iPad 多窗口、PiP 和后台音频。

## 现有实现来源（个人分支，仅供移植参考）
- [iosApp/Piko/PrivacyLock.swift](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/iosApp/Piko/PrivacyLock.swift)
- [ui/src/iosMain/kotlin/dev/piko/ui/ios/IosPrivacyLock.kt](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/ui/src/iosMain/kotlin/dev/piko/ui/ios/IosPrivacyLock.kt)

## 提交条件
- 检查上游当前实现、路线图 #10 和已有 Issue/PR，避免重复。
- 新增功能或架构改动先提交 Issue 并取得维护者方向确认；小型 bugfix 先在当前上游复现。
- 不引入 Viewer、个人路径、账号数据或私有整理规则。
- 按 CONTRIBUTING.md 完成 Android、桌面编译及适用测试，iOS 相关功能在真机验证。
- 确认依赖和移植代码许可；贡献者本人按 CLA.md 完成签署。
