package dev.piko.ui.viewer

import dev.piko.shared.viewer.Operation
import dev.piko.shared.viewer.ViewerChoices
import dev.piko.ui.screens.settings.IosSettingsGroup

/** 路径只保存页面名，账号、搜索词和任务内容不写入路由。 */
internal enum class ProfilePage(
    val title: String,
    val keywords: String = "",
    val settings: IosSettingsGroup? = null,
) {
    Home("我的"),
    Search("搜索"),
    Account("账号管理", "账号与容量 添加账号 切换账号 重新登录 移除 退出登录 会员 今日额度 本月流量"),
    Drive("网盘管理", "文件整理"),
    Duplicates("重复文件", "查重 重复内容"),
    Library("片库管理", "更新片库 自动扫描 索引管理 人物索引 主动生成人物索引 同名人物审核 上传 读取最新索引 图片管理 封面与头像 头像候选 失败重试 人物识别 认脸 数据与同步 数据同步 云端同步 处理记录 修改记录"),
    Advanced("高级设置", "扩展功能 电脑协作"),
    Metadata("资料来源与模型", "元数据与识别 人物资料服务 TPDB 识别模型 从文件导入模型 GitHub 下载模型 模型管理"),
    Plugins("扩展功能", "插件管理 自动化与插件 插件权限 JS 脚本"),
    Player("播放与字幕", "播放设置 内置播放器 系统播放器 连续播放 默认清晰度 画质 兼容播放 VLC 视频加载方式 高速预读 下载引擎高速播放 省电播放 播放器记录 字幕语言 字幕样式"),
    Privacy("安全与隐私", "隐藏封面 应用查看权限 应用锁 Face ID Touch ID 设备密码 重新验证时间 立即锁定应用 网盘权限 写入权限 安全模式 完整权限 清空本机观看记录 清空观看记录"),
    Settings("应用设置", "外观与布局 外观与交互 主题 正常模式 黑夜模式 浅色 深色 语言 Language"),
    Display("布局与显示", "首页与海报墙 显示与交互 角标 列数 统一界面"),
    Modules("首页模块", "排序 隐藏 恢复"),
    Featured("精选样式", "恢复隐藏精选 双海报"),
    Browse("浏览与保存", "浏览与播放 文件名解析 信息流", IosSettingsGroup.Browse),
    Transfer("下载与传输", "任务通知 App 后台保持 后台运行", IosSettingsGroup.Transfer),
    TaskDisplay("任务详情显示", "显示与交互 精简显示 完整显示 步骤耗时 文件路径 详细错误原因 自动展开"),
    Storage("存储与缓存", "缓存管理", IosSettingsGroup.Storage),
    Network("网络与同步", "代理 同步与数据 服务器域名 解压密码", IosSettingsGroup.Network),
    About("关于 Piko", "关于与诊断 版本 项目源码 导出诊断 导出日志 清除日志", IosSettingsGroup.About),
    StorageMap("空间分布", "存储空间 容量"),
    Recent("最近添加"), Starred("星标", "收藏"), History("云端播放历史", "历史 PikPak"),
    Downloads("下载", "本地下载"), Trash("回收站"), Shares("我的分享"),
    Changes("文件操作记录", "操作记录 撤销"),
    PlayerLayout("播放器外观与手势", "自定义 双击 快进"),
    FileLayout("文件外观", "自定义 网格 瀑布流"),
    Background("后台与画中画", "后台播放 仅音频 锁屏 快进快退 系统媒体面板"),
    Computer("电脑任务", "服务管理 Jasna 远程回执 电脑审核"),
    Jobs("片库任务", "任务记录 进度 任务中心");

    fun matches(query: String, driveWrites: Boolean = true, fileWrites: Boolean = true): Boolean {
        val term = query.trim()
        val aliases = when {
            this == Drive && driveWrites -> "导入视频 链接导入 磁力 ED2K 种子 整理网盘 一键恢复整理前位置 自动化与插件 自动识别下载链接 剪贴板"
            this == Browse && fileWrites -> "保存与命名 保存配套字幕"
            else -> ""
        }
        return term.isNotEmpty() && (title.contains(term, true) || keywords.contains(term, true) || aliases.contains(term, true))
    }
}

internal val profileShortcuts = listOf(ProfilePage.Starred, ProfilePage.History, ProfilePage.Downloads, ProfilePage.Trash)
internal val profileMain = listOf(ProfilePage.Drive, ProfilePage.Library)
internal val profilePreferences = listOf(ProfilePage.Player, ProfilePage.Privacy, ProfilePage.Settings)

internal enum class LoadingMode(val label: String) {
    Default("默认加载"), Direct("省电直放"), Fast("高速预读");

    // 不改写旧配置。选择高速时保留省电偏好，供不支持高速的环境回退。
    fun applyTo(old: ViewerChoices): ViewerChoices = when (this) {
        Fast -> old.copy(fastPlayback = true)
        Direct -> old.copy(fastPlayback = false, directPlay = true)
        Default -> old.copy(fastPlayback = false, directPlay = false)
    }

    companion object {
        fun current(choices: ViewerChoices, supportsFast: Boolean): LoadingMode = when {
            choices.fastPlayback && supportsFast -> Fast
            choices.directPlay -> Direct
            else -> Default
        }
    }
}

internal fun profileTaskGroup(computer: Boolean): List<Operation> =
    Operation.entries.filter { (it == Operation.JASNA) == computer }
