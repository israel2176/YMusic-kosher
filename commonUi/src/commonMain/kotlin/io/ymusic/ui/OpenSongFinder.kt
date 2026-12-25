package io.ymusic.ui

import io.ymusic.dynamicengine.DynamicEngineManager
import io.ymusic.dynamicengine.yt.YtFeedItem
import io.ymusic.dynamicengine.yt.YtFeedPage
import io.ymusic.dynamicengine.yt.musicSearch
import io.ymusic.dynamicengine.yt.search
import kmpcommon.log.Logger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import projectcommon.error.runSuspendCatching

/**
 * Finds what NetFree does open for a song it doesn't: every search here goes through the engine's gate,
 * so whatever comes back may be played.
 */
internal class OpenSongFinder(private val engines: DynamicEngineManager, private val log: Logger?) {

    /** Another upload of [song] itself; null when no open one is surely the same song. */
    suspend fun sameSong(song: SongIdentity): YtFeedItem? {
        val full = "${song.nameQuery} ${song.artistQuery}".trim()
        return searchBoth(full, full).ifEmpty { searchBoth(song.nameQuery, song.nameQuery) }
            .map { it to song.sameSong(it.identity()) }
            .filter { (_, sureness) -> sureness > 0.0 }
            .maxByOrNull { (_, sureness) -> sureness }?.first
    }

    /** Other songs to go on with after [song]: its performer's first, each song once. */
    suspend fun goingOnFrom(song: SongIdentity): List<YtFeedItem> {
        val found = searchBoth(song.artistQuery.ifEmpty { song.nameQuery }, "${song.nameQuery} ${song.artistQuery}".trim())
        val kept = mutableListOf<Pair<YtFeedItem, SongIdentity>>()
        for (item in found) {
            val length = item.durationMs
            if (length != null && length !in SONG_LENGTH_MS) continue
            val identity = item.identity()
            if (song.isPlainerThan(identity)) continue
            if (song.sameSong(identity) > 0.0 || kept.any { (_, other) -> other.sameSong(identity) > 0.0 }) continue
            kept += item to identity
        }
        return kept.sortedByDescending { (_, identity) -> song.sharesArtist(identity) }.map { it.first }.take(MAX_SONGS)
    }

    /** Both catalogues at once, YouTube Music's answers first; one failing leaves the other's. */
    private suspend fun searchBoth(musicQuery: String, query: String): List<YtFeedItem> = coroutineScope {
        if (musicQuery.isBlank() || query.isBlank()) return@coroutineScope emptyList()
        val results = listOf(
            async { runSuspendCatching { engines.musicSearch(musicQuery, logger = log) } },
            async { runSuspendCatching { engines.search(query, logger = log) } },
        ).awaitAll()
        results.forEach { result -> result.exceptionOrNull()?.let { log?.log(Logger.Level.WARN, "search failed", it) } }
        if (results.all { it.isFailure }) results.first().getOrThrow()
        results.flatMap { it.getOrNull()?.songs().orEmpty() }.distinctBy { it.id }
    }

    private companion object {
        const val MAX_SONGS = 25
        val SONG_LENGTH_MS = 60_000L..15 * 60_000L
    }
}

internal fun YtFeedPage.songs(): List<YtFeedItem> =
    sections.flatMap { it.items }.filter { it.kind == YtFeedItem.KIND_VIDEO && !it.live }

internal fun YtFeedItem.identity() = SongIdentity(title, channelTitle, durationMs)
