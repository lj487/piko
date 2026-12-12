# Piko 2.0.0 双端整合记录

本地分支 `codex/piko-2.0`，Viewer 基线 `16f34df4`，iOS 构建号 `2000000`。按功能整合，版本发布快照与重复实现不逐个合并。下表的历史包含关系只说明 Git 祖先关系，不能证明每个功能已通过验收。

## 主要改动与验证范围

| 来源 | 入口与实现 | 平台 | 已检查 | 待验证 |
|---|---|---|---|---|
| Viewer 与统一方案 | 片库、最近、文件、任务、我的，MainTab 与 PikoMainScaffold | 双端共享 | 两种宽度导航、返回、切换经典布局 | iPhone、iPad 旋转和系统返回 |
| 统一方案 | ViewerPeople、ViewerRecent、ViewerSettings，按账号保存收藏，按别名、字幕、观看状态筛选 | 双端共享 | 本地索引和收藏测试、影片墙预览 | 大片库滚动、旧索引缺字段、全局跨页搜索 |
| 统一方案及 PR #40 通用部分 | ActionLayout、ItemDetailsSheet | 双端共享 | 操作集合与文件命令测试 | 全部悬浮菜单与键盘操作实测 |
| 855871dc、统一人物索引 | 我的 → 索引管理、图片管理，ViewerTab、ViewerPortrait、PeopleStore | 双端共享 | 统计与预览、头像确认编译、共享逻辑测试 | 云端上传读回、逐版本历史、多写入端冲突与接管 |
| 88e2f24b、29142d6c、7a0fa620 | 任务 → 片库与电脑任务、我的 → 服务管理，Hub、Jasna 桥接 | 双端及 Windows 服务 | 桥接、权限、异常恢复单测 | 真机远程回执、离线重放与跨端任务汇总 |
| upstream-stage2 至 stage4、upstream-base | SQLite、缓存、传输与文件操作 | 双端共享 | 共享层与文件操作测试 | 真实旧库升级、中断恢复压力测试 |
| batch-link-import、javascript-plugin-system、organization-rollback | 导入、插件、整理审核与撤回 | 双端共享 | 共享层测试 | 真实账号端到端审核及恢复 |
| e99a63f4 等历史 Windows 版本 | CastReceiver、BrowserShare、VideoFrames | Windows | 接收端、浏览器分享、TS 取帧单测 | 局域网广播、浏览器注册、真机投屏 |
| Viewer 原生播放器与旋转适配 | 继续使用平台播放宿主 | Windows、iOS | 桌面编译与单测 | iOS VLC、AirPlay、DLNA、手势和长时播放 |
| 语言策略 | 语言选择、系统解析、界面资源 | 双端共享 | 旧韩语偏好及韩语系统回退英文 | 部分管理文案仅中文，韩文文件名与字幕解码仍保留 |
| ipa-fast、Windows 打包 | piko-unified-ui-preview.yml 手动预览，产物与发布分离 | 双端 | YAML 解析、打包脚本语法 | Windows 安装和便携包、macOS 编译、IPA 安装 |

在“我的”关闭“统一界面”即可返回经典导航，原开关保留。收藏保存在本机当前账号。任务页沿用传输和片库两个分组，尚未实现所有任务共用的状态过滤器。索引管理展示当前数据，缺封面按映射缺失统计，不代表已远程核验图片。未执行云端清理或发布。

## 复测

使用 JDK 25。在仓库根目录执行以下命令，第二条用模拟网盘将预览图保存至 `build/unified-preview`。手机宽度截图由桌面渲染器生成。

```powershell
.\gradlew.bat :shared:desktopTest :ui-core:desktopTest :ui-drive:desktopTest :desktopApp:desktopTest
.\gradlew.bat :shots:run --args=verify-unified
```

## 远程分支快照

| 分支 | 提交 | 处理方式 |
|---|---|---|
| `codex/ios-artwork-reliability` | `58b237ab` | 已纳入提交历史 |
| `codex/ios-dlna-airplay` | `c2ed18b6` | 已纳入提交历史 |
| `codex/ios-duplicate-crash-fix` | `4b1946b4` | 已纳入提交历史 |
| `codex/ios-format-compat` | `9f890ed1` | 已纳入提交历史 |
| `codex/ios-import-account` | `fd84bb67` | 已纳入提交历史 |
| `codex/ios-index-dedupe` | `da1862b6` | 已纳入提交历史 |
| `codex/ios-japanese-person-translation` | `4e7750cd` | 已纳入提交历史 |
| `codex/ios-library-scan` | `a7369e03` | 已纳入提交历史 |
| `codex/ios-people-index-manual-publish` | `0b98b2a3` | 已纳入提交历史 |
| `codex/ios-person-names` | `ff3e4d39` | 已纳入提交历史 |
| `codex/ios-piko-tv-discovery` | `6e19df2a` | 已纳入提交历史 |
| `codex/ios-player-pinch-zoom` | `af0e9e92` | 已纳入提交历史 |
| `codex/ios-plugin-permissions` | `70385f6a` | 已纳入提交历史 |
| `codex/ios-prefer-compatibility` | `d5edef41` | 已纳入提交历史 |
| `codex/ios-transport-audio` | `b4666441` | 已纳入提交历史 |
| `codex/ios-view-access-privacy` | `98619ef9` | 已纳入提交历史 |
| `codex/ios-vlc-cloud` | `a8fde077` | 已纳入提交历史 |
| `codex/ios-vlc-controls` | `5ccbccee` | 已纳入提交历史 |
| `codex/ios-vlc-integration` | `cbf5e5f9` | 已纳入提交历史 |
| `codex/ios-vlc-local` | `19a1ebd5` | 已纳入提交历史 |
| `codex/ios-vlc-local-seek` | `d53bbab1` | 已纳入提交历史 |
| `codex/ios-vlc-manual` | `5efbf420` | 已纳入提交历史 |
| `codex/ios-vlc-pause-timeline` | `0602808e` | 已纳入提交历史 |
| `codex/ios-vlc-playback` | `8cc653d2` | 已纳入提交历史 |
| `codex/ios-vlc-seek-resume` | `5c572c5f` | 已纳入提交历史 |
| `codex/ios-vlc-seekability` | `49d72251` | 已纳入提交历史 |
| `codex/organization-review-restore-desktop` | `2c44fb1a` | 已纳入提交历史 |
| `codex/organization-review-restore-ios` | `8d1a7872` | 已纳入提交历史 |
| `codex/publish-desktop-1.8.0` | `6b97c44f` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.1` | `96cd8ab7` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.1-fix1` | `758fd176` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.1-fix2` | `5c3b7a9c` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.1-fix3` | `d6ec2347` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.10` | `64540a0f` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.11` | `44b2a74a` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.12` | `3e79016b` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.2` | `4c681296` | 已纳入提交历史 |
| `codex/publish-desktop-1.8.3` | `91e57409` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.4` | `b96fc16e` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.4-fix1` | `4fc2122a` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.5` | `8b9557c3` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.6` | `220d9072` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.7` | `7472a816` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.8` | `b30c57eb` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-desktop-1.8.9` | `fe087439` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-viewer-1.7.0` | `cc3c32a1` | 已纳入提交历史 |
| `codex/publish-viewer-1.7.0-rc.2` | `29534b33` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-viewer-1.8.0` | `38ee8876` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-viewer-1.8.1` | `28514991` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-viewer-1.8.1-fix1` | `acda9913` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-viewer-1.8.1-fix2` | `e092a158` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-viewer-1.8.1-fix3` | `480b8061` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-viewer-1.8.2` | `86736fa7` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-viewer-1.8.3` | `c8aecd5e` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-viewer-1.8.4` | `3c614c4f` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-viewer-1.8.4-fix1` | `e42b4b30` | 已纳入提交历史 |
| `codex/publish-viewer-1.8.5` | `ceb3cd28` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/publish-windows-1.8.7-verified` | `03829671` | 历史发布快照，按功能取舍，未合入旧发布配置 |
| `codex/viewer-1.6.1-rc1` | `dee63542` | 已纳入提交历史 |
| `codex/viewer-1.7.0-rc.2` | `38321f00` | 已纳入提交历史 |
| `codex/viewer-1.7.0-rc1` | `9f890ed1` | 已纳入提交历史 |
| `codex/viewer-1.7.0-rc2` | `840082e0` | 沿用较新 Viewer 人物、播放和插件实现 |
| `codex/viewer-import-rule-parity` | `7aabb23c` | 已纳入提交历史 |
| `codex/viewer-scan-progress` | `1568610b` | 已纳入提交历史 |
| `codex/windows-artwork-reliability` | `21292744` | 已纳入提交历史 |
| `codex/windows-people-home` | `3534d770` | 沿用较新 Viewer 人物、播放和插件实现 |
| `codex/windows-people-index-manual-publish` | `39ca82b8` | 已纳入提交历史 |
| `codex/windows-plugin-permissions` | `de6d1c74` | 沿用较新 Viewer 人物、播放和插件实现 |
| `codex/windows-viewer-parity-1.8.1` | `c2a9c7df` | 已纳入提交历史 |
| `contrib/adaptive-streaming-route` | `ed503a49` | 保留 Viewer 对应实现或单独移植，未整体合并 |
| `contrib/batch-link-import` | `da26ac6c` | 已纳入提交历史 |
| `contrib/ios-dlna-casting` | `d198860e` | 保留 Viewer 对应实现或单独移植，未整体合并 |
| `contrib/ios-privacy-lock` | `2e95fd2b` | 保留 Viewer 对应实现或单独移植，未整体合并 |
| `contrib/ios-rotation-fix` | `768a3ecc` | 保留 Viewer 对应实现或单独移植，未整体合并 |
| `contrib/ios-vlc-compatibility` | `108d51b8` | 保留 Viewer 对应实现或单独移植，未整体合并 |
| `contrib/javascript-plugin-system` | `668f1ff8` | 已纳入提交历史 |
| `contrib/organization-rollback` | `cb4ef946` | 已纳入提交历史 |
| `contrib/playback-crash-recovery` | `9dddb46b` | 保留 Viewer 对应实现或单独移植，未整体合并 |
| `contrib/upstream-base` | `d0cd2b63` | 已纳入提交历史 |
| `feature/jasna-download-bridge` | `d2cfb0a0` | 沿用主线桥接、恢复与打包实现，未整体合并 |
| `feature/jasna-upload-bridge` | `665b9d32` | 已纳入提交历史 |
| `feature/javdb-hub-takeover-20261212` | `88e2f24b` | 已纳入提交历史 |
| `feature/unified-artwork-20261212` | `855871dc` | 已纳入提交历史 |
| `feature/unified-artwork-windows-20261212` | `16f34df4` | 已纳入提交历史 |
| `feature/unified-people-index-20261212` | `efd0fa71` | 已纳入提交历史 |
| `fix/desktop-bridge-handshake-20261209` | `7a0fa620` | 已纳入提交历史 |
| `fix/desktop-data-dns-20261209` | `cf2360e0` | 已纳入提交历史 |
| `fix/desktop-download-pressure-20261209` | `e9d28257` | 已纳入提交历史 |
| `fix/download-diagnostics-20261209` | `7b049860` | 已纳入提交历史 |
| `fix/upload-recovery-20261211` | `5ea3517b` | 沿用主线桥接、恢复与打包实现，未整体合并 |
| `fix/windows-1.2-upload-watchdog` | `b317f1f2` | 沿用主线桥接、恢复与打包实现，未整体合并 |
| `fix/windows-jasna-service-recovery-20261210` | `9dbd7df7` | 已纳入提交历史 |
| `main` | `29142d6c` | 已纳入提交历史 |
| `migration/ios-frontend-simplify` | `3b37eef4` | 排除分支，仅按方案复用通用动作布局与测试 |
| `migration/ipa-fast-build` | `a1e964d6` | 已纳入提交历史 |
| `migration/upstream-1.7-staged` | `435e4f78` | 已纳入提交历史 |
| `migration/upstream-stage2-sqlite` | `f7fa9282` | 已纳入提交历史 |
| `migration/upstream-stage3-cache` | `bf40d1ca` | 已纳入提交历史 |
| `migration/upstream-stage4-transfers` | `0503d8e0` | 已纳入提交历史 |
| `migration/windows-gradle-cleanup` | `34f939e1` | 已纳入提交历史 |
| `optimize/jasna-collaboration` | `fd89c919` | 已纳入提交历史 |
| `viewer` | `827d41c9` | 已纳入提交历史 |
| `viewer-desktop-tv` | `2e11a8b4` | 仅取双端相关能力，不引入独立产品入口 |
| `viewer-selftest` | `afd0376d` | 仅取双端相关能力，不引入独立产品入口 |
