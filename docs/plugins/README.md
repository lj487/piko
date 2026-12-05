# 看片版插件

写插件的规则、交付流程和排错见 [HANDOFF.md](HANDOFF.md)。

1.6.0 起，小调整不用编译、不用装新版：把设置文件或脚本放进网盘 `/_片库/插件`（或者在「我的 → 插件」里「从文件导入」），下次打开就生效。
界面布局、播放器、新的系统功能插件改不了，仍要编译新版。代码在 `shared/src/commonMain/kotlin/dev/piko/shared/viewer/plugins/`。

## 设置文件（`*.json`）

放进去就生效。没写的照默认；写错的、超出范围的那一项不用，「我的 → 插件」里写着哪一项不对。几个设置文件按名字排，后面的盖前面的。

| 键 | 默认 | 范围 | 管什么 |
| --- | --- | --- | --- |
| `unsortedDays` | 30 | 1–3650 | 最近添加里列多少天以内的没整理视频 |
| `unsortedFolders` | `["", "/_导入中", "/My Pack", "/My Telegram"]` | 路径列表，`""` 是根目录 | 没整理的视频在哪几处 |
| `recentItems` | 60 | 10–500 | 最近添加最多列几个 |
| `warmEveryDays` | 7 | 1–365 | 唤醒：上一轮查完多少天再查 |
| `warmRecheckHours` | 12 | 1–720 | 唤醒：人物页多少小时内查过的不再查 |
| `warmPersonMost` | 300 | 1–2000 | 唤醒：人物页一次最多查几个 |
| `phoneIndexEveryHours` | 6 | 1–720 | 手机写人物索引最多几小时一次 |
| `phoneIndexStaleHours` | 24 | 1–720 | 电脑的人物索引多少小时没更新手机才写 |

以 `_` 开头的键当注释，不报错。例子见 [设置.json](设置.json)。

## 脚本（`*.js`）

新导入的脚本是关着的，要在「我的 → 插件」里打开才跑。iPhone 上用系统自带的 JavaScriptCore，电脑上的测试用 Rhino；写普通的 JavaScript（`var`、`function`），两边都认。
脚本不能联网、不能读手机上的文件，只能写下面这些全局函数，进出都是 JSON：

| 函数 | 给它的 | 要它回的 |
| --- | --- | --- |
| `sortPeople(people)` | 人物墙，照现在的排序、筛选排好：`[{id, name, count, latest, favourite, kinds}]` | id 的数组，少了的不显示 |
| `recentAdded(items)` | 最近添加：`[{id, name, path, created, size, unsorted}]` | id 的数组 |
| `personVideos(input)` | `{person: {id, name}, videos: [{id, name, created, size}]}` | id 的数组 |
| `classify(videos)` | 还没归到人物的视频：`[{id, name, path, created, size, code}]` | `{视频 id: [人名…]}`，没写的照原来的规则 |
| `actions()` | — | 「我的」里的按钮：`[{id, title, description}]` |
| `run(input)` | 点了按钮：`{action, videos: [{id, name, path, size, created, code}], folders: [路径…]}` | 要做的事：`[{op: "move", id, to}, {op: "rename", id, name}, {op: "pending", id}]` |

- `code` 是认得出的番号（认不出是空串），`created` 是加进网盘的时间。
- 几个插件都写了同一个函数，按文件名的顺序一个接一个，前一个的结果给后一个。
- 每次调用有引擎执行时限（列表 3 秒、按钮 30 秒）。出错、超时、回的格式不对，这个插件这次就停下，那一处照没有插件的样子，原因写在插件页上。iOS 系统缺少执行时限接口时，只加载 JSON 设置。
- 按钮回的单子先给人看，点「照做」才做：只许移到片库四个文件夹下面（没有的文件夹会建）、改名（扩展名不能变）、移到 `/_待删除/插件`，每一步照样过只看闸门。不会永久删除。
- 从「文件」导入同名插件时，先上传临时文件，再替换旧版。上传失败时，旧版仍留在插件目录。

样例：[最近7天.js](最近7天.js)、[人物按视频数.js](人物按视频数.js)、[整理MyPack.js](整理MyPack.js)。
