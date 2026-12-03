package dev.piko.shared.viewer.imports

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** 用本机真实的片名再对照一遍；答案文件不在仓库里，没有就跳过。 */
class ImportRulesLocalTest {
    @Test
    fun `real names give the same answers as on the computer`() {
        val file = System.getenv("PIKO_IMPORT_RULES_REAL")?.let(::File)?.takeIf { it.exists() } ?: return
        val found = differences(file.readText())
        // 片名不写进报告，只写是哪一样、几处
        assertEquals(emptyMap(), found.groupingBy { it.substringBefore(' ') }.eachCount())
    }
}
