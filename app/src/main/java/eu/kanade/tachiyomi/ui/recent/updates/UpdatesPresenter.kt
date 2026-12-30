package eu.kanade.tachiyomi.ui.recent.updates

import android.os.Bundle
import eu.kanade.tachiyomi.data.database.DatabaseHelper
import eu.kanade.tachiyomi.data.database.models.MangaChapter
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.source.SourceManager
import eu.kanade.tachiyomi.ui.base.presenter.BasePresenter
import eu.kanade.tachiyomi.ui.recent.DateSectionItem
import eu.kanade.tachiyomi.util.chapter.updateTrackChapterMarkedRead
import eu.kanade.tachiyomi.util.lang.toDateKey
import eu.kanade.tachiyomi.util.system.launchIO
import eu.kanade.tachiyomi.util.system.withIOContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import timber.log.Timber
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Calendar
import java.util.Date
import java.util.TreeMap

class UpdatesPresenter(
    val preferences: PreferencesHelper = Injekt.get(),
    private val db: DatabaseHelper = Injekt.get(),
    private val downloadManager: DownloadManager = Injekt.get(),
    private val sourceManager: SourceManager = Injekt.get()
) : BasePresenter<UpdatesController>() {
    /**
     * List containing chapter and manga information
     */
    private var chapters: List<UpdatesItem> = emptyList()

    override fun onCreate(savedState: Bundle?) {
        super.onCreate(savedState)

        getUpdatesFlow()
            .collectLatestCache(UpdatesController::onNextRecentChapters)

        getChapterStatusFlow()
            .collectLatestCache(UpdatesController::onChapterStatusChange) { _, error ->
                Timber.e(error)
            }
    }

    /**
     * Get observable containing recent chapters and date
     *
     * @return observable containing recent chapters and date
     */
    private fun getUpdatesFlow(): Flow<List<UpdatesItem>> {
        // Set date limit for recent chapters
        val cal =
            Calendar.getInstance().apply {
                time = Date()
                add(Calendar.MONTH, -1)
            }

        return db.getRecentChaptersAsFlow(cal.timeInMillis)
            .combine(preferences.updatesShowHidden().asFlow()) { mangaChapters, showHidden ->
                if (showHidden) mangaChapters else mangaChapters.filterNot { it.chapter.chapter_hidden }
            }
            // Convert to a list of recent chapters.
            .map { mangaChapters ->
                val map = TreeMap<Date, MutableList<MangaChapter>> { d1, d2 -> d2.compareTo(d1) }
                val byDay =
                    mangaChapters
                        .groupByTo(map, { it.chapter.date_fetch.toDateKey() })
                byDay.flatMap { entry ->
                    val dateItem = DateSectionItem(entry.key)
                    entry.value
                        .sortedWith(compareBy({ it.chapter.date_fetch }, { it.chapter.chapter_number })).asReversed()
                        .map { UpdatesItem(it.chapter, it.manga, dateItem) }
                }
            }
            .onEach { list ->
                list.forEach { item ->
                    // Find an active download for this chapter.
                    val download = downloadManager.queue.find { it.chapter.id == item.chapter.id }

                    // If there's an active download, assign it, otherwise ask the manager if
                    // the chapter is downloaded and assign it to the status.
                    if (download != null) {
                        item.download = download
                    }
                }
                setDownloadedChapters(list)
                chapters = list
            }
            .flowOn(Dispatchers.IO)
    }

    /**
     * Returns observable containing chapter status.
     *
     * @return download object containing download progress.
     */
    private fun getChapterStatusFlow(): Flow<Download> {
        return downloadManager.queue.getStatusFlow()
            .onEach { download -> onDownloadStatusChange(download) }
    }

    /**
     * Finds and assigns the list of downloaded chapters.
     *
     * @param items the list of chapter from the database.
     */
    private fun setDownloadedChapters(items: List<UpdatesItem>) {
        // Download cache not ready yet, quickly check just the downloads of the mangas in this list instead
        if (!downloadManager.isCacheReady()) {
            val downloaded = downloadManager.getDownloadedChapterIdsFromDisk(items.map { it.manga to it.chapter })
            items.forEach { if (it.chapter.id in downloaded) it.status = Download.DOWNLOADED }
            return
        }

        for (item in items) {
            val manga = item.manga
            val chapter = item.chapter

            if (downloadManager.isChapterDownloaded(chapter, manga)) {
                item.status = Download.DOWNLOADED
            }
        }
    }

    /**
     * Update status of chapters.
     *
     * @param download download object containing progress.
     */
    private fun onDownloadStatusChange(download: Download) {
        // Assign the download to the model object.
        if (download.status == Download.QUEUE) {
            val chapter = chapters.find { it.chapter.id == download.chapter.id }
            if (chapter != null && chapter.download == null) {
                chapter.download = download
            }
        }
    }

    /**
     * Mark selected chapter as read
     *
     * @param items list of selected chapters
     * @param read read status
     */
    fun markChapterRead(
        items: List<UpdatesItem>,
        read: Boolean
    ) {
        val chapters = items.map { it.chapter }
        chapters.forEach {
            it.read = read
            if (!read) {
                it.last_page_read = 0
            }
        }

        launchIO { db.updateChaptersProgress(chapters) }

        if (read && preferences.autoUpdateTrack() && preferences.trackMarkedAsRead()) {
            // Chapters here can span several manga, so sync each one to its own highest chapter.
            items.groupBy { it.manga }
                .forEach { (manga, mangaItems) ->
                    mangaItems.maxOfOrNull { it.chapter.chapter_number }
                        ?.takeIf { it > 0 }
                        ?.let { updateTrackChapterMarkedRead(manga, it.toInt()) }
                }
        }
    }

    /**
     * Hide or unhide selected chapters
     *
     * @param items list of selected chapters
     * @param hidden hidden status
     */
    fun hideChapters(
        items: List<UpdatesItem>,
        hidden: Boolean
    ) {
        val chapters = items.map { it.chapter }
        chapters.forEach { it.chapter_hidden = hidden }

        launchIO { db.updateChaptersHidden(chapters) }
    }

    /**
     * Delete selected chapters
     *
     * @param chapters list of chapters
     */
    fun deleteChapters(chapters: List<UpdatesItem>) {
        presenterScope.launch {
            try {
                withIOContext { deleteChaptersInternal(chapters) }
                deliverToView { it.onChaptersDeleted() }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                deliverToView { it.onChaptersDeletedError(error) }
            }
        }
    }

    /**
     * Download selected chapters
     * @param items list of recent chapters seleted.
     */
    fun downloadChapters(items: List<UpdatesItem>) {
        items.forEach { downloadManager.downloadChapters(it.manga, listOf(it.chapter)) }
    }

    /**
     * Delete selected chapters
     *
     * @param items chapters selected
     */
    private fun deleteChaptersInternal(chapterItems: List<UpdatesItem>) {
        val itemsByManga = chapterItems.groupBy { it.manga.id }
        for ((_, items) in itemsByManga) {
            val manga = items.first().manga
            val source = sourceManager.get(manga.source) ?: continue
            val chapters = items.map { it.chapter }

            downloadManager.deleteChapters(chapters, manga, source)
            items.forEach {
                it.status = Download.NOT_DOWNLOADED
                it.download = null
            }
        }
    }
}
