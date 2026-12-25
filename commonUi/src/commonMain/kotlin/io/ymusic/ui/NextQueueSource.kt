package io.ymusic.ui

import io.ymusic.dynamicengine.DynamicEngineManager
import io.ymusic.dynamicengine.yt.YtFeedItem
import io.ymusic.dynamicengine.yt.YtFeedPage
import io.ymusic.dynamicengine.yt.playlistQueue
import io.ymusic.dynamicengine.yt.queueContinuation
import io.ymusic.dynamicengine.yt.startRadioQueue
import io.ymusic.player.PlayableItem
import io.ymusic.player.QueueSource
import kmpcommon.log.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import projectcommon.json.int
import projectcommon.json.intOrNull
import projectcommon.json.string
import projectcommon.json.stringOrNull

/**
 * A queue growing through the engine's `yt/queue` (/next) pages: a video's radio, or a playlist page's
 * list past what the page had loaded. Videos already queued are skipped; it ends when a page brings no
 * continuation (a radio YouTube can't start ends after its related videos).
 */
internal class NextQueueSource private constructor(
    private val engines: DynamicEngineManager,
    private var step: Step?,
    totalCount: Int?,
    queuedVideoIds: Collection<String>,
    private val log: Logger?,
    /** A radio's latest open song, to go on from by search where NetFree opens none of the radio. */
    private var seed: Seed? = null,
) : QueueSource {
    private sealed interface Step {
        data class Radio(val videoId: String) : Step

        /** [url] is a playlist page's engine link, round-tripped verbatim. */
        data class Playlist(val url: String, val videoId: String, val index: Int) : Step

        data class Continue(val token: String) : Step
    }

    private data class Seed(val title: String, val artist: String?)

    override var totalCount: Int? = totalCount
        private set

    private val seen = HashSet(queuedVideoIds)

    /** The radio's songs so far: a search must not bring one back in another upload. */
    private val heard = mutableListOf<SongIdentity>()

    init {
        seed?.let { heard += SongIdentity(it.title, it.artist, null) }
    }

    override val resumeToken: String?
        get() = step?.let { current ->
            buildJsonObject {
                when (current) {
                    is Step.Radio -> {
                        put("step", STEP_RADIO)
                        put("videoId", current.videoId)
                    }
                    is Step.Playlist -> {
                        put("step", STEP_PLAYLIST)
                        put("url", current.url)
                        put("videoId", current.videoId)
                        put("index", current.index)
                    }
                    is Step.Continue -> {
                        put("step", STEP_CONTINUE)
                        put("continuation", current.token)
                    }
                }
                put("total", totalCount)
                seed?.let {
                    put("seedTitle", it.title)
                    put("seedArtist", it.artist)
                }
            }.toString()
        }

    override suspend fun loadMore(): QueueSource.Page {
        var hidden = false
        repeat(MAX_PAGES) {
            val current = step ?: return@repeat
            val page = logged { fetch(current) }
            step = page.continuation?.let(Step::Continue)
            page.pageHeader?.itemCount?.let { totalCount = it }
            val items = page.sections.flatMap { it.items }.filter { it.kind == YtFeedItem.KIND_VIDEO && seen.add(it.id) }
            if (items.isNotEmpty() || page.hiddenCount == 0 && !hidden) {
                heardUpTo(items)
                // A filtered radio that ran out restarts from its last open song.
                if (step == null && page.hiddenCount > 0 && seed != null) step = items.lastOrNull()?.let { Step.Radio(it.id) }
                return QueueSource.Page(items.map { it.toYtMedia() }, hasMore = step != null)
            }
            hidden = true
        }
        val from = seed ?: return QueueSource.Page(emptyList(), hasMore = step != null)
        val found = logged { OpenSongFinder(engines, log).goingOnFrom(SongIdentity(from.title, from.artist, null)) }
            .filter { item -> heard.none { it.sameSong(item.identity()) > 0.0 } && seen.add(item.id) }
        heardUpTo(found)
        step = found.firstOrNull()?.let { Step.Radio(it.id) }
        return QueueSource.Page(found.map { it.toYtMedia() }, hasMore = step != null)
    }

    private fun heardUpTo(items: List<YtFeedItem>) {
        if (seed == null) return
        items.mapTo(heard) { it.identity() }
        items.lastOrNull()?.let { seed = Seed(it.title, it.channelTitle) }
    }

    private suspend fun <T> logged(block: suspend () -> T): T = try {
        block()
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        log?.log(Logger.Level.WARN, "queue page failed", e)
        throw e
    }

    private suspend fun fetch(current: Step): YtFeedPage = when (current) {
        is Step.Radio -> engines.startRadioQueue(current.videoId, log)
        is Step.Playlist -> engines.playlistQueue(current.url, current.videoId, current.index, log)
        is Step.Continue -> engines.queueContinuation(current.token, log)
    }

    companion object {
        private const val STEP_RADIO = "radio"
        private const val STEP_PLAYLIST = "playlist"
        private const val STEP_CONTINUE = "next"
        private const val MAX_PAGES = 5

        /** [video]'s radio, after the video itself (already queued). */
        fun radio(engines: DynamicEngineManager, video: YtFeedItem, log: Logger?): QueueSource =
            NextQueueSource(engines, Step.Radio(video.id), null, listOf(video.id), log, Seed(video.title, video.channelTitle))

        /** A playlist page's list past [loaded] (the page's videos, in order); null when nothing was loaded. */
        fun playlist(
            engines: DynamicEngineManager,
            url: String,
            loaded: List<YtFeedItem>,
            totalCount: Int?,
            log: Logger?,
        ): QueueSource? {
            val last = loaded.lastOrNull() ?: return null
            return NextQueueSource(engines, Step.Playlist(url, last.id, loaded.lastIndex), totalCount, loaded.map { it.id }, log)
        }

        /** The source a saved [QueueSource.resumeToken] describes, continuing past [queued]; null for a
         *  token this build can't read. */
        fun resume(token: String, engines: DynamicEngineManager, queued: List<PlayableItem>, log: Logger?): QueueSource? {
            val json = try {
                Json.parseToJsonElement(token) as JsonObject
            } catch (e: Exception) {
                log?.log(Logger.Level.WARN, "unreadable queue resume token", e)
                return null
            }
            val step = when (json.string("step")) {
                STEP_RADIO -> Step.Radio(json.string("videoId"))
                STEP_PLAYLIST -> Step.Playlist(json.string("url"), json.string("videoId"), json.int("index"))
                STEP_CONTINUE -> Step.Continue(json.string("continuation"))
                else -> return null
            }
            val queuedIds = queued.mapNotNull { (it as? PlayableItem.YtMedia)?.videoId }
            val seed = json.stringOrNull("seedTitle")?.let { Seed(it, json.stringOrNull("seedArtist")) }
            return NextQueueSource(engines, step, json.intOrNull("total"), queuedIds, log, seed)
        }
    }
}

/**
 * The queue source continuing this playlist page's list past [loaded]. Always given, whatever the
 * page's own paging reports: /next answers an empty page at the list's end.
 */
internal fun Pager.State.Ready?.queueSource(
    engines: DynamicEngineManager,
    url: String,
    loaded: List<YtFeedItem>,
    log: Logger?,
): QueueSource? = NextQueueSource.playlist(engines, url, loaded, this?.pageHeader?.itemCount, log?.fork("queue-source"))
