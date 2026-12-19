package eu.kanade.tachiyomi.source.model

import kotlinx.serialization.json.JsonObject
import kotlin.time.Instant

interface SChapter : JavaSerializable {
    var url: String

    var name: String

    /**
     * Volume number in string format (e.g. "1", "1.5", "1a"), or null if unnumbered.
     *
     * @since tachiyomix 1.6
     */
    var volume: String?
        get() = null
        set(_) {}

    var chapter_number: Float

    /**
     * Chapter number in string format (e.g. "1", "1.5", "1a"), or null if unnumbered.
     * Bridges to [chapter_number] so existing storage and sources that only set
     * [chapter_number] keep working.
     *
     * @since tachiyomix 1.6
     */
    var number: String?
        get() = chapter_number.takeIf { it >= 0f }?.let {
            if (it == it.toLong().toFloat()) it.toLong().toString() else it.toString()
        }
        set(value) { chapter_number = value?.toFloatOrNull() ?: -1f }

    var scanlator: String?

    /**
     * Chapter scanlators in list form. Bridges to [scanlator] (comma separated).
     *
     * @since tachiyomix 1.6
     */
    var scanlators: List<String>
        get() = scanlator?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        set(value) { scanlator = value.joinToString(", ").ifBlank { null } }

    var date_upload: Long

    /**
     * Optional free-form note associated with the chapter (e.g. availability date or lock status).
     *
     * @since tachiyomix 1.6
     */
    var note: String?
        get() = null
        set(_) {}

    /**
     * Extra metadata associated with the chapter. Not visible to users; intended for
     * internal or source-specific purposes (apps may use namespaced keys like "mihon.*").
     *
     * @since tachiyomix 1.6
     */
    var memo: JsonObject
        get() = JsonObject(emptyMap())
        set(_) {}

    /**
     * Thumbnail image of the chapter.
     *
     * `null` if the source has none for it.
     *
     * @see Thumbnail
     * @since tachiyomix 1.7
     */
    var thumbnail: Thumbnail?
        get() = null
        set(_) {}

    /**
     * Language of the chapter content, as an IETF BCP 47 tag. `null` means the source's language.
     *
     * @since tachiyomix 1.7
     */
    var language: String?
        get() = null
        set(_) {}

    /**
     * Access state of the chapter. Defaults to [ContentAccess.Open].
     *
     * @since tachiyomix 1.7
     */
    var contentAccess: ContentAccess
        get() = ContentAccess.Open
        set(_) {}

    /**
     * Counts for the chapter. Defaults to [Stats] with all counts unknown.
     *
     * @since tachiyomix 1.7
     */
    var stats: Stats
        get() = Stats()
        set(_) {}

    /**
     * Whether the chapter has background music. Defaults to `false`.
     *
     * @see Page.musicKey
     * @since tachiyomix 1.7
     */
    var hasMusic: Boolean
        get() = false
        set(_) {}

    fun copyFrom(other: SChapter) {
        name = other.name
        url = other.url
        date_upload = other.date_upload
        chapter_number = other.chapter_number
        scanlator = other.scanlator
        memo = other.memo
        if (other.volume != null) {
            volume = other.volume
        }
        if (other.note != null) {
            note = other.note
        }
        thumbnail = other.thumbnail
        language = other.language
        contentAccess = other.contentAccess
        stats = other.stats
        hasMusic = other.hasMusic
    }

    /**
     * Thumbnail image of a chapter.
     *
     * @property url Absolute URL of the image.
     * @property aspectRatio Width divided by height of the image. The app clamps it between `0.5` and `2.0`.
     * @since tachiyomix 1.7
     */
    class Thumbnail(
        val url: String,
        val aspectRatio: Double = 1.0,
    ) : JavaSerializable

    /**
     * Counts for a chapter on the source. A count is `null` if the source does not provide it.
     *
     * @property views Number of times the chapter was viewed or read.
     * @property likes Number of likes the chapter received.
     * @since tachiyomix 1.7
     */
    data class Stats(
        val views: Long? = null,
        val likes: Long? = null,
    ) : JavaSerializable

    /**
     * Access state of a chapter.
     *
     * @since tachiyomix 1.7
     */
    @OptIn(kotlin.time.ExperimentalTime::class)
    sealed interface ContentAccess {
        /** Readable without unlocking. */
        data object Open : ContentAccess

        /** Unlocked by the user. */
        data object Unlocked : ContentAccess

        /** Needs unlocking before it can be read. */
        data object Locked : ContentAccess

        /** Locked, and unlocks on its own at [unlockAt]. */
        data class Scheduled(val unlockAt: Instant) : ContentAccess
    }

    companion object {
        fun create(): SChapter {
            return SChapterImpl()
        }
    }
}
