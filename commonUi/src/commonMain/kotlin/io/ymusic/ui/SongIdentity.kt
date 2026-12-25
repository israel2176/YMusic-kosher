package io.ymusic.ui

import kotlin.math.abs

/**
 * What a video's title, uploader and length say about WHICH song it is, so two uploads of one song can
 * be told from two songs. Titles are read in Hebrew and English: vowel points, quote marks, "official
 * video" wording and the performer's own name don't count towards the song's name.
 */
internal class SongIdentity(title: String, artist: String?, private val durationMs: Long?) {
    private val artistWords: Set<String> = words(artist.orEmpty()).filterNotTo(LinkedHashSet()) { it in NOISE }
    private val titleWords: Set<String> = words(title).filterNotTo(LinkedHashSet()) { it in NOISE }
    private val variant: Set<String> = titleWords.filterTo(HashSet()) { it in VARIANTS }

    /** The song's name alone; the whole title when nothing else is left of it. */
    private val name: Set<String> = (titleWords - artistWords - variant).ifEmpty { titleWords }
    private val allWords: Set<String> = titleWords + artistWords

    val nameQuery: String get() = name.joinToString(" ")
    val artistQuery: String get() = artistWords.joinToString(" ")

    /** 0 = another song (or a karaoke / cover / live version of it); else how sure, up to 1. */
    fun sameSong(other: SongIdentity): Double {
        if (name.isEmpty() || other.name.isEmpty() || variant != other.variant) return 0.0
        val ours = coverage(name, other.allWords)
        val theirs = coverage(other.name, allWords)
        if (ours < 0.8 || theirs < 0.5) return 0.0
        val gap = durationGapMs(other)
        if (gap != null && gap > MAX_DURATION_GAP_MS) return 0.0
        val sameLength = gap != null && gap <= SAME_LENGTH_MS
        // One shared word ("Thanks") names many songs: the performer or the length has to agree too.
        if (name.size == 1 && !sameLength && !sharesArtist(other)) return 0.0
        val length = if (gap == null) 0.5 else 1.0 - gap.toDouble() / MAX_DURATION_GAP_MS
        return 0.4 * ours + 0.2 * theirs + 0.2 * length + if (sharesArtist(other)) 0.2 else 0.0
    }

    /** [other] is a karaoke / cover / live version while this is not. */
    fun isPlainerThan(other: SongIdentity): Boolean = !variant.containsAll(other.variant)

    /** One's uploader is named by the other — as its uploader, or in its title. */
    fun sharesArtist(other: SongIdentity): Boolean =
        artistWords.isNotEmpty() && coverage(artistWords, other.allWords) >= 0.99 ||
            other.artistWords.isNotEmpty() && coverage(other.artistWords, allWords) >= 0.99

    private fun durationGapMs(other: SongIdentity): Long? {
        return abs((durationMs ?: return null) - (other.durationMs ?: return null))
    }

    private companion object {
        const val SAME_LENGTH_MS = 3_000L
        const val MAX_DURATION_GAP_MS = 25_000L

        val NOISE = setOf(
            "official", "video", "clip", "music", "audio", "lyric", "lyrics", "visualizer", "hd", "hq", "4k", "mv",
            "topic", "vevo", "feat", "ft", "prod", "by", "channel", "the", "with",
            "הקליפ", "קליפ", "הרשמי", "רשמי", "הרשמית", "רשמית", "אודיו", "וידאו", "מילים", "עם", "ערוץ", "הערוץ",
        )
        val VARIANTS = setOf(
            "karaoke", "cover", "live", "remix", "instrumental", "playback", "acapella", "reaction", "slowed", "nightcore",
            "קריוקי", "קאבר", "לייב", "הופעה", "רמיקס", "פלייבק", "אקפלה", "ווקאלי", "גרסה", "מחרוזת",
        )

        fun coverage(words: Set<String>, among: Set<String>): Double = words.count { it in among }.toDouble() / words.size

        fun words(text: String): List<String> = buildList {
            val word = StringBuilder()
            for (c in text.lowercase()) {
                when {
                    c.isLetterOrDigit() -> word.append(c)
                    c.category == CharCategory.NON_SPACING_MARK || c in "'’\"״׳" -> Unit
                    word.isNotEmpty() -> {
                        add(word.toString())
                        word.clear()
                    }
                }
            }
            if (word.isNotEmpty()) add(word.toString())
        }
    }
}
