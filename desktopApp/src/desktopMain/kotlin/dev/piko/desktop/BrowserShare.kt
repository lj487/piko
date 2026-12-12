package dev.piko.desktop

import java.net.URI

/** A browser can hand off only a share ID and an optional PikPak passcode. */
internal fun incomingBrowserShare(argument: String): String? {
    if (argument.length > 256 || !argument.startsWith("piko-share:", ignoreCase = true)) return null
    val uri = runCatching { URI(argument) }.getOrNull() ?: return null
    if (uri.rawAuthority != "open" || uri.rawFragment != null) return null
    val id = SHARE_ID.matchEntire(uri.rawPath.orEmpty())?.groupValues?.get(1) ?: return null
    val query = uri.rawQuery
    if (query != null && !SHARE_PASSWORD.matches(query)) return null
    return "https://mypikpak.com/s/$id" + query?.let { "?$it" }.orEmpty()
}

private val SHARE_ID = Regex("/([A-Za-z0-9_-]{1,128})")
private val SHARE_PASSWORD = Regex("pwd=[A-Za-z0-9]{4,10}")
