package io.ymusic.ui

import io.ymusic.dynamicengine.DynamicEngineManager
import io.ymusic.dynamicengine.yt.YtFeedItem
import io.ymusic.dynamicengine.yt.YtFeedPage
import io.ymusic.dynamicengine.yt.playlistQueue
import io.ymusic.dynamicengine.yt.queueContinuation
import io.ymusic.dynamicengine.yt.search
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
    /** A radio's seed title: what to search for once none of the radio turns out to be open in NetFree. */
    private var seedTitle: String? = null,
) : QueueSource {
    private sealed interface Step {
        data class Radio(val videoId: String) : Step

        /** [url] is a playlist page's engine link, round-tripped verbatim. */
        data class Playlist(val url: String, val videoId: String, val index: Int) : Step

        data class Continue(val token: String) : Step
    }

    override var totalCount: Int? = totalCount
        private set

    private val seen = HashSet(queuedVideoIds)

    override val resumeToken: String?
        get() = step?.let { current ->
            buildJsonObject {
                when (current) {
                    is Step.Radio -> {
                        put("step", STEP_RADIO)
                        put("videoId", current.videoId)
                        put("title", seedTitle)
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
            }.toString()
        }

    override suspend fun loadMore(): QueueSource.Page {
        var hidden = false
        repeat(MAX_PAGES) {
            val current = step ?: return@repeat
            val page = logged { fetch(current) }
            step = page.continuation?.let(Step::Continue)
            page.pageHeader?.itemCount?.let { totalCount = it }
            val items = unseenVideos(page)
            if (items.isNotEmpty()) seedTitle = null
            if (items.isNotEmpty() || page.hiddenCount == 0 && !hidden) return QueueSource.Page(items, hasMore = step != null)
            hidden = true
        }
        val title = seedTitle ?: return QueueSource.Page(emptyList(), hasMore = step != null)
        val similar = logged { similarByTitle(title) }
        seedTitle = null
        return QueueSource.Page(similar, hasMore = step != null)
    }

    /** Open videos sharing the title's closing words, else its opening ones. */
    private suspend fun similarByTitle(title: String): List<PlayableItem> {
        val words = title.split(WHITESPACE).filter { TITLE_WORD.matches(it) }
        for (query in setOf(words.takeLast(2), words.take(2))) {
            if (query.isEmpty()) continue
            val items = unseenVideos(engines.search(query.joinToString(" "), logger = log))
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    private fun unseenVideos(page: YtFeedPage): List<PlayableItem> = page.sections.flatMap { it.items }
        .filter { it.kind == YtFeedItem.KIND_VIDEO && seen.add(it.id) }
        .map { it.toYtMedia() }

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
        private val WHITESPACE = Regex("""\s+""")
        private val TITLE_WORD = Regex("[a-zA-Z\\u0590-\\u05FF]+")

        /** [video]'s radio, after the video itself (already queued). */
        fun radio(engines: DynamicEngineManager, video: YtFeedItem, log: Logger?): QueueSource =
            NextQueueSource(engines, Step.Radio(video.id), null, listOf(video.id), log, video.title)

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
            return NextQueueSource(engines, step, json.intOrNull("total"), queuedIds, log, json.stringOrNull("title"))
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
