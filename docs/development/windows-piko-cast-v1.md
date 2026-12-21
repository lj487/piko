# Piko Cast v1 Windows 接收协议

Windows Piko 启动后通过 Bonjour 发布服务。iPhone 和 Windows 需位于可信的同一局域网，Windows 需登录有权访问目标文件的 PikPak 账号。在 Windows 主窗口可按 `Ctrl+Shift+C` 查看配对码或断开遥控。手机请求配对时 Windows 也会打开配对窗口。

## 发现与连接

- Bonjour 类型为 `_piko-cast._tcp`，域为 `local.`。SRV 记录提供实际主机名与动态 TCP 端口。实例名为 `Piko Windows (<电脑名>)`。多网卡可能出现同一接收端的多个结果，可按 TXT 的 `id` 合并，并保留可达端点。
- TXT 包含 `v=1`、`id=<接收端 UUID>`、`platform=windows`、`path=/v1`、`pairing=code`。首版使用 IPv4。iOS 本地网络声明继续包含 `_piko-cast._tcp`。发现列表需保留原始 Bonjour 端点供解析或连接。
- v1 使用局域网明文 HTTP。码、遥控令牌和文件 ID 在传输时没有 TLS 保护。仅用于可信网络，保持 Windows 防火墙规则限定在专用网络，勿转发端口。PikPak 密码、会话、签名取流地址均不进入协议。

## HTTP 接口

路径区分大小写。POST 发送 UTF-8 JSON 对象及 `Content-Type: application/json`，无参数时发送 `{}`，请求体上限 4096 字节。JSON 时间戳为 Unix 毫秒，媒体进度为非负整数毫秒，最大 604800000。会话接口使用 `Authorization: Bearer <token>`。处理超时为 20 秒，建议客户端设置略长的单次请求超时，控制请求串行发送。

| 方法和路径 | 请求 | 返回 |
| --- | --- | --- |
| `GET /v1/info` | 无 | 200，`protocolVersion`、`deviceId`、`name`、`signedIn`、`pairing: "one-time-code"` |
| `POST /v1/pairing/request` | `{}` | 202，`expiresAt`。六位码仅显示在 Windows，保留前导零 |
| `POST /v1/pair` | `{"code":"012345"}` | 200，`token` 和 `expiresAt` |
| `POST /v1/play` | `{"fileId":"<PikPak 文件 ID>","positionMillis":13500}` | 202，返回状态及新 `playbackId`。从片头播放请传 0 |
| `GET /v1/status` | 无 | 200，返回当前状态 |
| `POST /v1/pause`、`POST /v1/resume` | `{"playbackId":"<当前 ID>"}` | 200，返回命令提交时的播放器快照 |
| `POST /v1/seek` | `{"playbackId":"<当前 ID>","positionMillis":32000}` | 200，返回已接受的目标进度。定位完成以随后回读为准 |
| `POST /v1/disconnect` | `{}` | 200，`{"disconnected":true}`。撤销遥控，Windows 上的视频可继续播放 |

前三项为公开接口。配对码有效 2 分钟，成功后一次性销毁，连续输错 5 次锁定该码。请求已有的有效码会返回同一过期时间，新码有 30 秒的远程请求间隔。本机关闭配对窗口会取消待输入的码。一次只保留一个有效遥控会话，重新配对替换前一个。遥控令牌最长有效 8 小时，仅存内存，退出 Piko、换号、退出登录或断开遥控都会失效。

播放请求只接受普通 PikPak 文件 ID（1–128 位 ASCII 字母、数字、下划线或连字符）。Windows 用当前账号校验文件，复用独立播放窗、云端取流和同目录队列。每条成功接收的播放请求产生新 `playbackId`。旧 ID 的控制指令会被拒绝。播放器本地换集后状态中的 `fileId` 跟随当前媒体，旧影片的遥控请求会返回 `stale_playback`。投屏窗口关闭或被 Windows 的窗口复用设置替换后，应视为原投屏结束。

## 播放状态

```json
{"state":"playing","playbackId":"<UUID>","fileId":"<文件 ID>","positionMillis":14042,"durationMillis":88000,"buffering":false,"error":null,"sampledAt":1796600000000}
```

`state` 为 `idle`、`preparing`、`playing`、`paused`、`ended` 或 `error`。建议播放期间每秒读取一次，`positionMillis` 为 Windows 播放器实际读数。准备过程中可能为 0，时长未知时 `durationMillis` 为 0。空闲时 `playbackId` 和 `fileId` 为 null。播放器自动播放下一项时可能直接进入下一项的 `preparing`。暂缓、恢复和定位的指令响应可能发生在播放器反馈之前。状态为 `error` 时可读 `playback_failed` 或 `player_start_timeout`。

## 失败处理

HTTP 错误响应格式为 `{"error":"<code>"}`。

| 代码 | 处理 |
| --- | --- |
| 400 `invalid_file_id`、`invalid_position`、`invalid_code_format`、`invalid_json` 等 | 核对字段及类型，保留配对码前导零 |
| 401 `invalid_code` | 核对 Windows 屏幕上的码 |
| 401 `unauthorized`、`session_expired` | 检查携带的令牌，重新配对 |
| 409 `login_required`、`account_changed` | 让用户检查 Windows 登录状态并重新配对 |
| 409 `pairing_required`、410 `pairing_expired` | 重新申请配对码 |
| 409 `stale_playback`、`player_not_ready` | 重新读取状态，等待播放器就绪，按当前节目和会话决定是否重发 |
| 422 `file_unavailable`、`unsupported_media` | 检查目标文件是否存在、Windows 账号权限及媒体类型 |
| 429 `pairing_rate_limited`、`pairing_locked` | 等待旧码失效或在 Windows 上关闭配对窗口后重新打开 |
| 403 `lan_only`、`browser_not_allowed` | 在可信局域网使用原生客户端 |
| 404 `not_found`、405 `method_not_allowed`、413 `body_too_large`、415 `json_required` | 校验请求接口、体积及内容类型 |
| 500 `receiver_error`、504 `receiver_timeout` | 先回读状态，再决定是否重试 |

找不到设备时，检查 iOS 的本地网络权限、Windows 专用网络防火墙及接入点隔离。能发现但请求超时时，重新解析 SRV，检查 Windows TCP 端口是否允许。Windows 显示配对码后，先用可访问的测试视频验证指定进度起播，再逐项核对暂停、定位、恢复和实际进度。关闭 Windows 播放窗或切换账号后，检查旧指令是否失效。

## 首轮验证

- Windows 本机收到实际的 mDNS 公告，核对了服务类型、实例名、TXT 和动态 SRV 端口，并通过公告端口连接接收服务。两组 Windows 定向测试共 9 项通过，覆盖 HTTP 回环配对、起播请求、暂停、定位、恢复、模拟进度回读、账号失效及播放窗口队列。共享播放器冒烟 19 项通过。
- iPhone 真机发现及跨设备配对尚未验证。Windows 用真实 PikPak 文件取流、解码和暂停后定位的链路仍待实机联调。iOS 2.0.6 已有配对、暂停、继续和前后 10 秒按钮，约每两秒回读状态。手机提交的是目标毫秒数，电脑不再加减 10 秒。

本机组播验证可在有活动的 IPv4 局域网网卡时运行。

```powershell
$env:PIKO_TEST_CAST_MDNS = '1'
.\gradlew.bat :desktopApp:desktopTest --tests '*CastReceiverTest' --tests '*PlayerWindowSlotTest' :shared:desktopTest --tests '*PlayerScreenStateSmokeTest' '-Ppiko.keepDevInstance=true'
```
