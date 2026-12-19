package eu.kanade.tachiyomi.source.model

import kotlinx.serialization.json.JsonObject

interface SManga : JavaSerializable {
    var url: String

    var title: String

    /**
     * Alternative titles for the manga (official translations, romanizations, etc.).
     *
     * @since tachiyomix 1.7
     */
    var altTitles: List<String>
        get() = emptyList()
        set(_) {}

    var artist: String?

    var author: String?

    /**
     * URL of the manga's banner image, typically a wide image shown in headers. May be null.
     *
     * @since tachiyomix 1.7
     */
    var banner: String?
        get() = null
        set(_) {}

    var description: String?

    var genre: String?

    /**
     * Manga genres in list form. Bridges to [genre] (comma separated) so existing storage and
     * sources that only set [genre] keep working.
     *
     * @since tachiyomix 1.7
     */
    var genres: List<String>
        get() = genre?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        set(value) { genre = value.joinToString(", ").ifBlank { null } }

    var status: Int

    /**
     * Primary language of the manga, as an IETF BCP 47 tag. `null` means the source's language.
     *
     * @since tachiyomix 1.7
     */
    var language: String?
        get() = null
        set(_) {}

    /**
     * Language the manga was originally published in, as an IETF BCP 47 tag. `null` if unknown.
     *
     * @since tachiyomix 1.7
     */
    var originalLanguage: String?
        get() = null
        set(_) {}

    /**
     * Age-based content rating of the manga. `null` if unknown.
     *
     * Must match upstream exactly (nullable, same enum constant names): extensions detect this
     * property by reflection and then pass `null` or look constants up by name.
     *
     * @since tachiyomix 1.7
     */
    var contentRating: ContentRating?
        get() = null
        set(_) {}

    /**
     * Source-provided rating of the manga, or `null` if the source has none.
     *
     * @since tachiyomix 1.7
     */
    var rating: Rating?
        get() = null
        set(_) {}

    /**
     * Links to other sites about the manga.
     *
     * @since tachiyomix 1.7
     */
    var externalLinks: List<ExternalLink>
        get() = emptyList()
        set(_) {}

    /**
     * Labelled information about the manga that has no property of its own.
     *
     * @since tachiyomix 1.7
     */
    var extraInfo: List<ExtraInfo>
        get() = emptyList()
        set(_) {}

    /**
     * Ids of the manga on trackers, keyed by tracker.
     *
     * @since tachiyomix 1.7
     */
    var trackers: Map<Tracker, String>
        get() = emptyMap()
        set(_) {}

    /**
     * Counts for the whole manga.
     *
     * @since tachiyomix 1.7
     */
    var stats: Stats
        get() = Stats()
        set(_) {}

    /**
     * Preferred reading mode provided by the source, or null if the source mixes modes.
     *
     * @since tachiyomix 1.7
     */
    var readingMode: ReadingMode?
        get() = null
        set(_) {}

    var thumbnail_url: String?

    var update_strategy: UpdateStrategy

    var initialized: Boolean

    /**
     * Extra metadata associated with the manga. Not visible to users; intended for
     * internal or source-specific purposes (apps may use namespaced keys like "mihon.*").
     *
     * @since tachiyomix 1.6
     */
    var memo: JsonObject
        get() = JsonObject(emptyMap())
        set(_) {}

    fun copyFrom(other: SManga) {
        // EXH -->
        if (other.title.isNotBlank()) {
            title = other.title
        }
        // EXH <--

        if (other.author != null) {
            author = other.author
        }

        if (other.artist != null) {
            artist = other.artist
        }

        if (other.description != null) {
            description = other.description
        }

        if (other.genre != null) {
            genre = other.genre
        }

        if (other.altTitles.isNotEmpty()) {
            altTitles = other.altTitles
        }

        if (other.banner != null) {
            banner = other.banner
        }

        if (other.thumbnail_url != null) {
            thumbnail_url = other.thumbnail_url
        }

        if (other.language != null) {
            language = other.language
        }

        if (other.originalLanguage != null) {
            originalLanguage = other.originalLanguage
        }

        if (other.contentRating != null) {
            contentRating = other.contentRating
        }

        if (other.rating != null) {
            rating = other.rating
        }

        if (other.externalLinks.isNotEmpty()) {
            externalLinks = other.externalLinks
        }

        if (other.extraInfo.isNotEmpty()) {
            extraInfo = other.extraInfo
        }

        if (other.trackers.isNotEmpty()) {
            trackers = other.trackers
        }

        stats = other.stats

        if (other.readingMode != null) {
            readingMode = other.readingMode
        }

        // Memo is extension-owned state. An empty object is meaningful: it clears stale state.
        memo = other.memo

        status = other.status

        update_strategy = other.update_strategy

        if (!initialized) {
            initialized = other.initialized
        }
    }

    /** Returns a copy of this manga with every property, as upstream's `SManga.copy()`. */
    fun copy(): SManga = create().also {
        it.url = url
        it.title = title
        it.altTitles = altTitles
        it.artist = artist
        it.author = author
        it.description = description
        it.genre = genre
        it.status = status
        it.thumbnail_url = thumbnail_url
        it.banner = banner
        it.language = language
        it.originalLanguage = originalLanguage
        it.contentRating = contentRating
        it.rating = rating
        it.externalLinks = externalLinks
        it.extraInfo = extraInfo
        it.trackers = trackers
        it.stats = stats
        it.readingMode = readingMode
        it.update_strategy = update_strategy
        it.initialized = initialized
        it.memo = memo
    }

    /**
     * Rating of a manga on the source.
     *
     * @property score Percentile score, between 0 and 100.
     * @property votes Number of ratings behind [score], `null` if unknown.
     */
    class Rating(
        val score: Int,
        val votes: Int? = null
    ) : JavaSerializable

    /** Link to another site about a manga. */
    class ExternalLink(
        val label: String,
        val url: String,
        val language: String? = null
    ) : JavaSerializable

    /** Entry of [SManga.extraInfo]. */
    class ExtraInfo(
        val label: String,
        val value: String
    ) : JavaSerializable

    /** Trackers a source can give the manga's id for in [SManga.trackers]. Names match upstream. */
    enum class Tracker {
        AniList,
        Bangumi,
        Comick,
        Hikka,
        Kitsu,
        MangaBaka,
        MangaUpdates,
        MyAnimeList,
        Shikimori,
        AnimePlanet,
        NovelUpdates
    }

    /** Counts for a manga on the source. A count is `null` if the source does not provide it. */
    data class Stats(
        val views: Long? = null,
        val likes: Long? = null,
        val followers: Long? = null
    ) : JavaSerializable

    // Constant names must match upstream: extensions map their own enums onto these by name.
    enum class ContentRating {
        Everyone,
        Teen,
        Mature,
        Adults
    }

    enum class ReadingMode {
        RightToLeft,
        LeftToRight,
        LongStrip
    }

    companion object {
        const val UNKNOWN = 0
        const val ONGOING = 1
        const val COMPLETED = 2
        const val LICENSED = 3
        const val PUBLISHING_FINISHED = 4
        const val CANCELLED = 5
        const val ON_HIATUS = 6
        const val DROPPED = 7
        const val UPCOMING = 8

        const val RECOMMENDS = 69 // nice

        fun create(): SManga {
            return SMangaImpl()
        }
    }
}
