package eu.kanade.tachiyomi.data.mangayomi

import java.net.URLDecoder

/**
 * How one value changed on the phone and on the PC becomes one. A side that did not touch it since
 * [base], the last version both had, gives way to the one that did. [conflict] settles the rest:
 * both changed it, or there is no base because the two were just linked.
 */
internal inline fun <T> merge(base: T?, local: T, remote: T, conflict: () -> T): T = when {
    local == remote -> local
    base != null && local == base -> remote
    base != null && remote == base -> local
    else -> conflict()
}

/** Just linked, the furthest wins, so nothing watched is lost. Afterwards, the newest does. */
internal fun mergeProgress(base: Progress?, local: Progress, remote: Progress, localIsNewer: Boolean): Progress =
    merge(base, local, remote) {
        when {
            base != null -> if (localIsNewer) local else remote
            local.done || remote.done -> Progress(true, 0)
            else -> maxOf(local, remote, compareBy { it.position })
        }
    }

/** What each side added stays and what each side took out goes. */
internal fun <T> mergeSets(base: Set<T>?, local: Set<T>, remote: Set<T>): Set<T> =
    (local + remote).filterTo(LinkedHashSet()) { (it in local && it in remote) || base == null || it !in base }

/** `lastPageRead` of the protocol: milliseconds for an episode, a page counted from 1 for a chapter. */
internal fun WireItem.progress(kind: MediaKind): Progress {
    val value = lastPageRead?.toDoubleOrNull()?.toLong() ?: 0
    val position = when (kind) {
        MediaKind.MANGA -> value - 1
        // Mangayomi writes "1" to mean the start.
        MediaKind.ANIME -> if (value < 1000) 0 else value
    }
    return Progress.of(isRead, position)
}

internal fun WireItem.withProgress(kind: MediaKind, progress: Progress): WireItem {
    if (progress(kind) == progress) return this
    val position = when {
        progress.done -> "1"
        progress.position == 0L -> ""
        kind == MediaKind.MANGA -> "${progress.position + 1}"
        else -> "${progress.position}"
    }
    return copy(isRead = progress.done, lastPageRead = position)
}

/**
 * An address as both apps can recognise it. Extensions keep addresses with or without their
 * domain, with or without the last slash.
 */
internal fun addressKey(url: String): String {
    val trimmed = url.trim()
    val path = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
        val afterHost = trimmed.substringAfter("://").indexOfAny(charArrayOf('/', '?', '#'))
        if (afterHost < 0) "" else trimmed.substringAfter("://").substring(afterHost)
    } else {
        trimmed
    }
    val decoded = if ('%' in path) {
        runCatching { URLDecoder.decode(path.replace("+", "%2B"), "UTF-8") }.getOrDefault(path)
    } else {
        path
    }
    return decoded.trim('/')
}

/** Matches a source of Mangayomi with one of this device: they go by name there, by id here. */
class SourceMatcher(private val sources: List<LocalSource>) {
    private val byName = sources.groupBy { plain(it.name) }

    fun find(name: String?, lang: String?): LocalSource? {
        val named = byName[plain(name ?: return null)] ?: return null
        val language = lang?.lowercase()?.substringBefore('-')
        return named.firstOrNull { it.lang.equals(lang, ignoreCase = true) }
            ?: named.firstOrNull { it.lang.lowercase().substringBefore('-') == language }
            ?: named.firstOrNull { it.lang == "all" }
            ?: named.singleOrNull()?.takeIf { language.isNullOrEmpty() || language == "all" }
    }

    companion object {
        fun plain(name: String) = name.lowercase().filter { it.isLetterOrDigit() }
    }
}
