# iOS DLNA 局域网投屏

> 贡献准备草稿 / proposal only。尚未提交上游、未完成移植或编译验证。
> Base: d0cd2b63617e44906656138966c2c4005738a98e (NihilDigit/piko main)

## Issue 标题
iOS DLNA 局域网投屏

## 使用场景
将原版播放内容投至支持 UPnP AVTransport 的电视或播放器，而不是替换本机播放器。

## 拟定实现
抽离 DLNARenderer.swift 的发现和控制，以及 DLNACastControls.swift 的状态；使用原版 Compose 播放器入口与现有媒体源。设备选择、播放/暂停、停止、进度查询、兼容错误提示。

## 安全、兼容性与范围
用户发起才发现；限制局域网设备及 URL，避免向任意外部端点泄露签名媒体 URL/凭据；不把 localhost URL 发给电视。明确网络访问权限、多播 entitlement 和不支持的设备；无可安全投放源时禁用。

## 验收测试
权限拒绝、多播不支持、手工设备地址校验、不同品牌电视、超时、设备断开、进度同步、音轨字幕限制、IPv4/IPv6、切换播放与停止。

## 现有实现来源（个人分支，仅供移植参考）
- [iosApp/Piko/DLNARenderer.swift](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/iosApp/Piko/DLNARenderer.swift)
- [iosApp/Piko/DLNACastControls.swift](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/iosApp/Piko/DLNACastControls.swift)
- [iosApp/Configuration/DLNAMulticast.entitlements](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/iosApp/Configuration/DLNAMulticast.entitlements)

## 提交条件
- 检查上游当前实现、路线图 #10 和已有 Issue/PR，避免重复。
- 新增功能或架构改动先提交 Issue 并取得维护者方向确认；小型 bugfix 先在当前上游复现。
- 不引入 Viewer、个人路径、账号数据或私有整理规则。
- 按 CONTRIBUTING.md 完成 Android、桌面编译及适用测试，iOS 相关功能在真机验证。
- 确认依赖和移植代码许可；贡献者本人按 CLA.md 完成签署。
