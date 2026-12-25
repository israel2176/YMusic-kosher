package io.ymusic.dynamicengine.netfree

import io.ymusic.dynamicengine.yt.YtFeedItem
import io.ymusic.dynamicengine.yt.YtFeedPage
import io.ymusic.dynamicengine.yt.YtPageHeader
import io.ymusic.dynamicengine.yt.YtThumb
import kmpcommon.io.buffer
import kmpcommon.log.Logger
import kmphttp.KmpHttpClient
import kmphttp.RequestBuilder
import kmphttp.asyncSource
import kmphttp.json.JsonReader
import kmphttp.toHttpUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import okio.IOException
import projectcommon.error.CodedError
import projectcommon.error.runSuspendCatching
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** What NetFree answers for a url. Only [Open] is ever shown or played. */
enum class NetFreeVerdict { Open, Denied, Unreviewed }

/** NetFree has not opened this video — a well-known category the UI words. */
class NetFreeBlockedException(videoId: String, verdict: NetFreeVerdict) :
    Exception("NetFree: $videoId is $verdict"),
    CodedError {
    override val code: String = NETFREE_BLOCKED_CODE
    override val userMessage: String? = null
}

/** The connection has no NetFree check to ask, so nothing can be known to be open. */
class NetFreeUnavailableException(message: String, cause: Throwable? = null) :
    Exception(message, cause),
    CodedError {
    override val code: String = NETFREE_UNAVAILABLE_CODE
    override val userMessage: String? = null
}

const val NETFREE_BLOCKED_CODE = "netfree_blocked"
const val NETFREE_UNAVAILABLE_CODE = "netfree_unavailable"

/**
 * Asks NetFree, per url, whether the user's own connection opens it, and drops everything else. The
 * check is served by the filter itself on a path under google.com, so it exists only behind NetFree;
 * it fails closed. Protocol and design: dynamic-engine/README.md "NetFree".
 */
class NetFreeGate(
    private val client: KmpHttpClient,
    logger: Logger? = null,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private class Cached(val verdict: NetFreeVerdict, val expires: TimeMark)

    private val log = logger?.fork("netfree")
    private val lock = Mutex() // guards [cache] only
    private val cache = LinkedHashMap<String, Cached>()
    private val requests = Semaphore(MAX_PARALLEL)

    /** Throws [NetFreeBlockedException] unless NetFree opens [videoId]. */
    suspend fun requireOpen(videoId: String) {
        val verdict = verdict(videoUrl(videoId))
        if (verdict != NetFreeVerdict.Open) throw NetFreeBlockedException(videoId, verdict)
    }

    /** [page] with only what NetFree opens. A section emptied by this goes with its header. */
    suspend fun filter(page: YtFeedPage): YtFeedPage {
        val urls = buildSet {
            page.sections.forEach { section -> section.items.forEach { addAll(it.candidateUrls()) } }
            page.pageHeader?.let { addAll(it.candidateUrls()) }
            page.autoplayVideoId?.let { add(videoUrl(it)) }
        }
        val open = openAmong(urls)
        var hidden = 0
        return page.copy(
            sections = page.sections.mapNotNull { section ->
                val items = section.items.filter { item ->
                    item.kind == YtFeedItem.KIND_TAG || item.candidateUrls().any { it in open }
                }
                hidden += section.items.size - items.size
                if (items.isEmpty() && section.items.isNotEmpty()) return@mapNotNull null
                section.copy(items = items, header = section.header?.copy(iconThumbs = emptyList()))
            },
            pageHeader = page.pageHeader?.onlyOpenArt(open),
            autoplayVideoId = page.autoplayVideoId?.takeIf { videoUrl(it) in open },
            hiddenCount = hidden,
        )
    }

    /** One failed check hides its item; when none could be made the failure is the page's. */
    private suspend fun openAmong(urls: Set<String>): Set<String> = coroutineScope {
        val results = urls.map { url -> async { url to runSuspendCatching { verdict(url) } } }.awaitAll()
        val failures = results.mapNotNull { (_, result) -> result.exceptionOrNull() }
        if (failures.isNotEmpty()) {
            if (failures.size == results.size) throw failures.first()
            log?.log(Logger.Level.WARN, "${failures.size} of ${results.size} checks failed", failures.first())
        }
        results.filter { (_, result) -> result.getOrNull() == NetFreeVerdict.Open }.mapTo(HashSet()) { it.first }
    }

    private suspend fun verdict(url: String): NetFreeVerdict {
        lock.withLock { cache[url]?.takeIf { it.expires.hasNotPassedNow() } }?.let { return it.verdict }
        val verdict = requests.withPermit { ask(url) }
        lock.withLock {
            cache.remove(url)
            cache[url] = Cached(verdict, timeSource.markNow() + verdict.lifetime())
            if (cache.size > MAX_CACHED) cache.remove(cache.keys.first())
        }
        return verdict
    }

    private suspend fun ask(url: String): NetFreeVerdict {
        val request = RequestBuilder()
            .url(CHECK_URL.toHttpUrl().newBuilder().addQueryParameter("u", url).build())
            .header("Cache-Control", "no-store")
            .get()
            .build()
        val response = client.execute(request)
        try {
            if (response.code != 200) throw NetFreeUnavailableException("NetFree check answered HTTP ${response.code}")
            val answer = try {
                JsonReader(response.body.asyncSource().buffer()).readObject()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) { // the reader's syntax and token-type errors share no type
                throw NetFreeUnavailableException("NetFree check answered no JSON", e)
            }
            val block = answer["block"]
            return when {
                block == null || block is JsonNull -> NetFreeVerdict.Open
                block !is JsonPrimitive -> NetFreeVerdict.Denied
                block.content.isEmpty() -> NetFreeVerdict.Open
                block.content == "unknown-video" -> NetFreeVerdict.Unreviewed
                else -> NetFreeVerdict.Denied
            }
        } finally {
            response.close()
        }
    }

    private fun NetFreeVerdict.lifetime(): Duration = when (this) {
        NetFreeVerdict.Open -> 1.hours
        NetFreeVerdict.Denied -> 1.hours
        // Reviewed on request, often within minutes.
        NetFreeVerdict.Unreviewed -> 5.minutes
    }

    private companion object {
        const val CHECK_URL = "https://www.google.com/~netfree/test-url"
        const val MAX_PARALLEL = 8
        const val MAX_CACHED = 4096
    }
}

private fun videoUrl(videoId: String) = "https://www.youtube.com/watch?v=$videoId"

private fun channelUrl(channelId: String) = "https://www.youtube.com/channel/$channelId"

/** The urls any of which being open makes the item open; none = never shown. */
private fun YtFeedItem.candidateUrls(): List<String> = when (kind) {
    YtFeedItem.KIND_VIDEO -> listOf(videoUrl(id))
    YtFeedItem.KIND_CHANNEL -> listOf(channelUrl(id))
    // NetFree opens few playlist pages; one is also as open as the video it shows as its cover.
    YtFeedItem.KIND_PLAYLIST -> listOf(
        if (id.startsWith("MPRE")) "https://music.youtube.com/browse/$id" else "https://www.youtube.com/playlist?list=$id",
    ) + listOfNotNull(thumbs.firstNotNullOfOrNull { it.videoId() }?.let(::videoUrl))
    else -> emptyList()
}

private fun YtPageHeader.candidateUrls(): List<String> =
    listOfNotNull(channelId?.let(::channelUrl)) + thumbs.mapNotNull { thumb -> thumb.videoId()?.let(::videoUrl) }

private fun YtPageHeader.onlyOpenArt(open: Set<String>): YtPageHeader {
    if (channelId?.let(::channelUrl) in open) return this
    return copy(
        thumbs = thumbs.filter { thumb -> thumb.videoId()?.let(::videoUrl) in open },
        banner = emptyList(),
    )
}

private val VIDEO_THUMB = Regex("""ytimg\.com/(?:vi|vi_webp|an_webp)/([\w-]{11})/""")

private fun YtThumb.videoId(): String? = VIDEO_THUMB.find(url)?.groupValues?.get(1)
