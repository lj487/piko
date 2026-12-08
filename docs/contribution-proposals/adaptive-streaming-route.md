# 基于网络状况的智能播放线路回退

> 贡献准备草稿 / proposal only。尚未提交上游、未完成移植或编译验证。
> Base: d0cd2b63617e44906656138966c2c4005738a98e (NihilDigit/piko main)

## Issue 标题
基于网络状况的智能播放线路回退

## 使用场景
原版已有多连接代理播放，适合评估在兼容格式上使用直连降低额外开销，并在卡顿时回退。

## 拟定实现
将 DirectMemory 的按网络类型失败记忆抽为不依赖 Viewer 的策略，接入原版现有直连和 loopback proxy 管线。只有实际存在直连能力且授权、Range、格式都支持时才尝试。回退保留位置、播放状态、字幕和音轨。

## 安全、兼容性与范围
有界超时和冷却，防止反复重试、双音频或资源泄漏；不记录签名 URL；切换网络重新评估。默认保留原版代理优先行为，直连策略先作为可选实验。

## 验收测试
Wi-Fi/蜂窝、直连超时、Range 失败、签名过期、暂停/拖动、切集、后台、代理也失败、网络切换、耗电与吞吐对照。

## 现有实现来源（个人分支，仅供移植参考）
- [shared/src/commonMain/kotlin/dev/piko/shared/viewer/player/DirectMemory.kt](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/shared/src/commonMain/kotlin/dev/piko/shared/viewer/player/DirectMemory.kt)
- [shared/src/commonMain/kotlin/dev/piko/shared/viewer/player/SourceWatch.kt](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/shared/src/commonMain/kotlin/dev/piko/shared/viewer/player/SourceWatch.kt)
- [shared/src/commonMain/kotlin/dev/piko/shared/viewer/player/SpeedMeter.kt](https://github.com/lj487/piko/blob/codex/publish-viewer-1.8.2/shared/src/commonMain/kotlin/dev/piko/shared/viewer/player/SpeedMeter.kt)

## 提交条件
- 检查上游当前实现、路线图 #10 和已有 Issue/PR，避免重复。
- 新增功能或架构改动先提交 Issue 并取得维护者方向确认；小型 bugfix 先在当前上游复现。
- 不引入 Viewer、个人路径、账号数据或私有整理规则。
- 按 CONTRIBUTING.md 完成 Android、桌面编译及适用测试，iOS 相关功能在真机验证。
- 确认依赖和移植代码许可；贡献者本人按 CLA.md 完成签署。
