package dev.piko.shared.viewer

import dev.piko.shared.data.ContentKey
import dev.piko.shared.data.DriveTreeIndex
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.viewer.imports.SUB_EXT
import dev.piko.shared.viewer.imports.VIDEO_EXT
import dev.piko.shared.viewer.imports.extOf

/** 原版已经存着、会自己跟着变的全盘目录。 */
interface TreeSource {
    /** 和网盘对一遍（[force] 时不管刚对过没有），返回现在是哪一版；还没列全、不是这个账号为 null。 */
    suspend fun sync(account: String, force: Boolean, incrementalOnly: Boolean = false): String?

    /** 文件夹、视频和字幕。 */
    fun rows(account: String): List<CatalogRow>?
}

/** 目录用「文件」页那一份（SQLite），不再自己存一份、同步一遍。 */
class RepositoryTree(private val repository: () -> PikoDriveRepository) : TreeSource {
    override suspend fun sync(account: String, force: Boolean, incrementalOnly: Boolean): String? {
        val repository = repository()
        val index = repository.driveTreeIndex
        // 第一次整个列要很久，不在这里等
        if (repository.currentAccount != account || !index.isPersistent || !index.isComplete) return null
        val checked = repository.probeRemoteChanges(force = force, incrementalOnly = incrementalOnly)
        if (force && checked.getOrThrow() == PikoDriveRepository.CanaryProbeResult.DEFERRED) return null
        val now = repository.driveTreeIndex
        if (repository.currentAccount != account || !now.isComplete) return null
        return "${now.currentMutationSeq}-${now.flow.value.revision}"
    }

    override fun rows(account: String): List<CatalogRow>? {
        val repository = repository()
        val index = repository.driveTreeIndex
        if (repository.currentAccount != account || !index.isPersistent || !index.isComplete) return null
        val rows = catalogRows(index)
        return rows.takeIf { repository.currentAccount == account && repository.driveTreeIndex === index && index.isComplete }
    }
}

internal fun catalogRows(index: DriveTreeIndex): List<CatalogRow> {
    val files = index.realNodes { name, folder -> folder || extOf(name).let { it in VIDEO_EXT || it in SUB_EXT } }
    // 宽高和时长按内容另存，一次取出来
    val content = index.contentMetadataBatch(files.filter { !it.isFolder && extOf(it.name) in VIDEO_EXT }.mapNotNull { ContentKey.of(it) })
    return files.map { file ->
        val row = rowOf(file)
        val known = ContentKey.of(file)?.let { content[it] } ?: return@map row
        CatalogRow(
            row.id, row.parent, row.name, row.isFolder, row.size, row.hash, row.created,
            if (row.duration > 0) row.duration else (known.durationMillis ?: 0L) / 1000.0,
            if (row.width > 0) row.width else known.width ?: 0,
            if (row.height > 0) row.height else known.height ?: 0,
        )
    }
}
