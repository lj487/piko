package dev.piko.shared.viewer

internal actual fun peopleIndexSource(): String {
    if (System.getProperty("java.vm.name", "").contains("Dalvik", ignoreCase = true)) return "android"
    val os = System.getProperty("os.name", "").lowercase()
    return when {
        os.startsWith("windows") -> "windows"
        os.startsWith("mac") -> "macos"
        os.startsWith("linux") -> "linux"
        else -> "desktop"
    }
}
