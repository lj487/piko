package dev.piko.shared

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TemporaryPortableHomeTest {
    @Test fun changingArchiveExtractionFoldersShareOneStableProfile() {
        val home = Path.of("test-home").toAbsolutePath()
        val temp = home.resolve("AppData/Local/Temp")
        val first = temp.resolve("BNZ.first/Piko")
        val second = temp.resolve("BNZ.second/Piko")
        assertTrue(PikoHome.isTemporaryPortableDirectory(first, listOf(temp)))
        assertTrue(PikoHome.isTemporaryPortableDirectory(second, listOf(temp)))
        assertEquals(home.resolve(".piko-portable"), PikoHome.temporaryPortableRoot(home))
        assertFalse(PikoHome.isTemporaryPortableDirectory(home.resolve("Piko"), listOf(temp)))
        assertFalse(PikoHome.isTemporaryPortableDirectory(home.resolve("AppData/Local/TempBackup/Piko"), listOf(temp)))
    }
}
