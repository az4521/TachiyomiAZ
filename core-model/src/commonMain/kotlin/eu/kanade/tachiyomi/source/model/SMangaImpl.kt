package eu.kanade.tachiyomi.source.model

import kotlinx.serialization.json.JsonObject

class SMangaImpl : SManga {
    override lateinit var url: String

    override var title: String = ""

    override var altTitles: List<String> = emptyList()

    override var artist: String? = null

    override var author: String? = null

    override var banner: String? = null

    override var description: String? = null

    override var genre: String? = null

    override var status: Int = 0

    override var language: String? = null

    override var originalLanguage: String? = null

    override var contentRating: SManga.ContentRating? = null

    override var rating: SManga.Rating? = null

    override var externalLinks: List<SManga.ExternalLink> = emptyList()

    override var extraInfo: List<SManga.ExtraInfo> = emptyList()

    override var trackers: Map<SManga.Tracker, String> = emptyMap()

    override var stats: SManga.Stats = SManga.Stats()

    override var readingMode: SManga.ReadingMode? = null

    override var thumbnail_url: String? = null

    override var update_strategy: UpdateStrategy = UpdateStrategy.ALWAYS_UPDATE

    override var initialized: Boolean = false

    override var memo: JsonObject = JsonObject(emptyMap())

    /** JavaBean ABI aliases for TachiyomiX's legacy snake-case properties. */
    fun setThumbnailUrl(value: String?) {
        thumbnail_url = value
    }

    fun getThumbnailUrl(): String? = thumbnail_url

    fun setUpdateStrategy(value: UpdateStrategy) {
        update_strategy = value
    }

    fun getUpdateStrategy(): UpdateStrategy = update_strategy
}
