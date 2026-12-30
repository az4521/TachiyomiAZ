package eu.kanade.tachiyomi.ui.manga.chapter

import android.os.Bundle
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.database.DatabaseHelper
import eu.kanade.tachiyomi.data.database.models.Chapter
import eu.kanade.tachiyomi.data.database.models.Manga
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.domain.chapter.filterAndSortChapters
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.base.presenter.BasePresenter
import eu.kanade.tachiyomi.ui.manga.MangaUpdateCoordinator
import eu.kanade.tachiyomi.util.chapter.NoChaptersException
import eu.kanade.tachiyomi.util.chapter.updateTrackChapterMarkedRead
import eu.kanade.tachiyomi.util.shouldDownloadNewChapters
import eu.kanade.tachiyomi.util.system.launchIO
import eu.kanade.tachiyomi.util.system.withIOContext
import exh.EH_SOURCE_ID
import exh.EXH_SOURCE_ID
import exh.debug.DebugToggles
import exh.eh.EHentaiUpdateHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import rx.schedulers.Schedulers
import timber.log.Timber
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.util.Date

/**
 * Presenter of [ChaptersController].
 */
class ChaptersPresenter(
    val manga: Manga,
    val source: Source,
    private val chapterCountFlow: MutableSharedFlow<Float>,
    private val lastUpdateFlow: MutableSharedFlow<Date>,
    private val mangaFavoriteFlow: MutableSharedFlow<Boolean>,
    private val updateCoordinator: MangaUpdateCoordinator,
    val preferences: PreferencesHelper = Injekt.get(),
    private val db: DatabaseHelper = Injekt.get(),
    private val downloadManager: DownloadManager = Injekt.get(),
    private val chapterCache: ChapterCache = Injekt.get()
) : BasePresenter<ChaptersController>() {
    /**
     * List of chapters of the manga. It's always unfiltered and unsorted.
     */
    var chapters: List<ChapterItem> = emptyList()
        private set

    /**
     * Subject of list of chapters to allow updating the view without going to DB.
     */
    /**
     * replay = 1, and deliberately NOT a StateFlow.
     *
     * StateFlow conflates by equality, and [ChapterItem.equals] compares only the chapter id --
     * on purpose, so FlexibleAdapter can diff. Two lists holding the same chapters therefore
     * compare equal however much their read state, bookmarks or download status differ, so a
     * StateFlow silently dropped the list the reader had just updated and the chapter list kept
     * showing stale read markers until the screen was rebuilt.
     *
     * replay = 1 keeps the property that made StateFlow attractive here -- a collector that
     * subscribes late still gets the current list, so a burst of database notifications cannot
     * leave the list empty -- without conflating.
     */
    val chaptersFlow: MutableSharedFlow<List<ChapterItem>>
        by lazy {
            MutableSharedFlow(
                replay = 1,
                onBufferOverflow = BufferOverflow.DROP_OLDEST
            )
        }

    /**
     * Whether the chapter list has been requested to the source.
     */
    var hasRequested = false
        private set

    /**
     * Subscription to retrieve the new list of chapters from the source.
     */
    private var fetchChaptersJob: Job? = null

    /**
     * Subscription to observe download status changes.
     */
    private var observeDownloadsJob: Job? = null

    // EXH -->
    private val updateHelper: EHentaiUpdateHelper by injectLazy()

    val redirectUserFlow = MutableSharedFlow<EXHRedirect>(replay = 1, extraBufferCapacity = 4)

    data class EXHRedirect(val manga: Manga, val update: Boolean)
    // EXH <--

    override fun onCreate(savedState: Bundle?) {
        super.onCreate(savedState)

        // Prepare the flow.
        chaptersFlow
            // Filtering and sorting walk the whole chapter list, which the previous
            // subscribeOn(Schedulers.io()) kept off the main thread.
            .map { withIOContext { applyChapterFilters(it) } }
            .collectLatestCache(ChaptersController::onNextChapters) { _, error -> Timber.e(error) }

        // Add the subscription that retrieves the chapters from the database, keeps subscribed to
        // changes, and sends the list of chapters to the relay.
        db.getChaptersByMangaIdAsFlow(manga.id)
            .map { chapters ->
                // Convert every chapter to a model and find downloaded chapters in the background
                withIOContext {
                    chapters.map { it.toModel() }.also { setDownloadedChapters(it) }
                }
            }
            .onEach { chapters ->
                // Store the last emission
                this.chapters = chapters

                // Listen for download status changes
                observeDownloads()

                // Emit the number of chapters to the info tab.
                chapterCountFlow.tryEmit(
                    chapters.maxByOrNull { it.chapter_number }?.chapter_number
                        ?: 0f
                )

                // Emit the upload date of the most recent chapter
                lastUpdateFlow.tryEmit(
                    Date(
                        chapters.maxByOrNull { it.date_upload }?.date_upload
                            ?: 0
                    )
                )

                // EXH -->
                if (chapters.isNotEmpty() &&
                    (source.id == EXH_SOURCE_ID || source.id == EH_SOURCE_ID) &&
                    DebugToggles.ENABLE_EXH_ROOT_REDIRECT.enabled
                ) {
                    // Check for gallery in library and accept manga with lowest id
                    // Find chapters sharing same root
                    add(
                        updateHelper.findAcceptedRootAndDiscardOthers(manga.source, chapters)
                            .subscribeOn(Schedulers.io())
                            .subscribe { (acceptedChain, _) ->
                                // Redirect if we are not the accepted root
                                if (manga.id != acceptedChain.manga.id) {
                                    // Update if any of our chapters are not in accepted manga's chapters
                                    val ourChapterUrls = chapters.map { it.url }.toSet()
                                    val acceptedChapterUrls = acceptedChain.chapters.map { it.url }.toSet()
                                    val update = (ourChapterUrls - acceptedChapterUrls).isNotEmpty()
                                    redirectUserFlow.tryEmit(EXHRedirect(acceptedChain.manga, update))
                                }
                            }
                    )
                }
                // EXH <--
            }
            .onEach { chaptersFlow.tryEmit(it) }
            .launchIn(presenterScope)
    }

    private fun observeDownloads() {
        observeDownloadsJob?.cancel()
        observeDownloadsJob =
            downloadManager.queue.getStatusFlow()
                .filter { download -> download.manga.id == manga.id }
                .onEach { onDownloadStatusChange(it) }
                .collectLatestCache(ChaptersController::onChapterStatusChange) { _, error ->
                    Timber.e(error)
                }
    }

    /**
     * Converts a chapter from the database to an extended model, allowing to store new fields.
     */
    private fun Chapter.toModel(): ChapterItem {
        // Create the model object.
        val model = ChapterItem(this, manga)

        // Find an active download for this chapter.
        val download = downloadManager.queue.find { it.chapter.id == id }

        if (download != null) {
            // If there's an active download, assign it.
            model.download = download
        }
        return model
    }

    /**
     * Finds and assigns the list of downloaded chapters.
     *
     * @param chapters the list of chapter from the database.
     */
    private fun setDownloadedChapters(chapters: List<ChapterItem>) {
        // Download cache not ready yet, check just this manga's folder instead.
        if (!downloadManager.isCacheReady()) {
            val downloaded = downloadManager.getDownloadedChapterIdsFromDisk(chapters.map { manga to it })
            chapters.forEach { if (it.id in downloaded) it.status = Download.DOWNLOADED }
            return
        }

        for (chapter in chapters) {
            if (downloadManager.isChapterDownloaded(chapter, manga)) {
                chapter.status = Download.DOWNLOADED
            }
        }
    }

    /**
     * Requests an updated list of chapters from the source.
     */
    fun fetchChaptersFromSource(manualFetch: Boolean = false) {
        hasRequested = true

        if (fetchChaptersJob?.isActive == true) return
        fetchChaptersJob =
            presenterScope.launch {
                try {
                    val chapters =
                        withIOContext {
                            // The coordinator fetches and syncs; a source that returns nothing at
                            // all is still an error worth surfacing on this tab.
                            // A refresh from this tab is a request for chapters, so the metadata
                            // that comes back with them is only persisted if the user asked for
                            // metadata to be refreshed alongside chapter fetches. Off (the
                            // default), only the memo is kept.
                            updateCoordinator
                                .awaitUpdate(
                                    force = manualFetch,
                                    updateMetadata = preferences.autoUpdateMetadata()
                                )
                                .chapters
                                ?: throw NoChaptersException()
                        }
                    if (manualFetch) {
                        downloadNewChapters(chapters.first)
                    }
                    deliverToView { it.onFetchChaptersDone() }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    deliverToView { it.onFetchChaptersError(error) }
                }
            }
    }

    /**
     * Updates the UI after applying the filters.
     */
    private fun refreshChapters() {
        chaptersFlow.tryEmit(chapters)
    }

    /**
     * Applies the view filters to the list of chapters obtained from the database.
     * @param chapters the list of chapters from the database
     * @return an observable of the list of chapters filtered and sorted.
     */
    private fun applyChapterFilters(chapters: List<ChapterItem>): List<ChapterItem> =
        filterAndSortChapters(
            chapters = chapters,
            manga = manga,
            forceDownloaded = forceDownloaded(),
            isDownloaded = { it.isDownloaded }
        )

    /**
     * Called when a download for the active manga changes status.
     * @param download the download whose status changed.
     */
    fun onDownloadStatusChange(download: Download) {
        // Assign the download to the model object.
        if (download.status == Download.QUEUE) {
            chapters.find { it.id == download.chapter.id }?.let {
                if (it.download == null) {
                    it.download = download
                }
            }
        }

        // Force UI update if downloaded filter active and download finished.
        if (onlyDownloaded() && download.status == Download.DOWNLOADED) {
            refreshChapters()
        }
    }

    /**
     * Returns the next unread chapter or null if everything is read.
     */
    fun getNextUnreadChapter(): ChapterItem? {
        return chapters.sortedByDescending { it.source_order }.find { !it.read && !it.chapter_hidden }
    }

    /**
     * Mark the selected chapter list as read/unread.
     * @param selectedChapters the list of selected chapters.
     * @param read whether to mark chapters as read or unread.
     */
    fun markChaptersRead(
        selectedChapters: List<ChapterItem>,
        read: Boolean
    ) {
        val chapters =
            selectedChapters.map { chapter ->
                chapter.read = read
                if (!read /* --> EH */ &&
                    !preferences
                        .eh_preserveReadingPosition()
                        .get() // <-- EH
                ) {
                    chapter.last_page_read = 0
                }
                chapter
            }

        launchIO {
            db.updateChaptersProgress(chapters)

            if (read && preferences.autoUpdateTrack() && preferences.trackMarkedAsRead()) {
                chapters.maxOfOrNull { it.chapter_number }
                    ?.takeIf { it > 0 }
                    ?.let { updateTrackChapterMarkedRead(manga, it.toInt()) }
            }

            if (preferences.removeAfterMarkedAsRead()) {
                deleteChapters(chapters)
            }
        }
    }

    /**
     * Downloads the given list of chapters with the manager.
     * @param chapters the list of chapters to download.
     */
    fun downloadChapters(chapters: List<Chapter>) {
        downloadManager.downloadChapters(manga, chapters)
    }

    /**
     * Removes the page cache for the given list of chapters.
     * @param chapters the list of chapters from which to purge the page cache
     */
    fun removePageCache(
        chapters: List<ChapterItem>
    ) {
        chapters.forEach {
            chapterCache.removePageListFromCache(it.chapter)
        }
    }

    /**
     * Bookmarks the given list of chapters.
     * @param selectedChapters the list of chapters to bookmark.
     */
    fun bookmarkChapters(
        selectedChapters: List<ChapterItem>,
        bookmarked: Boolean
    ) {
        launchIO {
            selectedChapters.forEach { chapter ->
                chapter.bookmark = bookmarked
            }
            db.updateChaptersProgress(selectedChapters)
        }
    }

    /**
     * Hides or unhides the given list of chapters.
     * @param selectedChapters the list of chapters to change.
     * @param hidden whether to hide or unhide the chapters.
     */
    fun hideChapters(
        selectedChapters: List<ChapterItem>,
        hidden: Boolean
    ) {
        launchIO {
            selectedChapters.forEach { chapter ->
                chapter.chapter_hidden = hidden
            }
            db.updateChaptersHidden(selectedChapters)
        }
    }

    /**
     * Deletes the given list of chapter.
     * @param chapters the list of chapters to delete.
     */
    fun deleteChapters(chapters: List<ChapterItem>) {
        presenterScope.launch {
            try {
                withIOContext {
                    deleteChaptersInternal(chapters)
                    if (onlyDownloaded()) refreshChapters()
                }
                deliverToView { it.onChaptersDeleted(chapters) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                deliverToView { it.onChaptersDeletedError(error) }
            }
        }
    }

    private fun downloadNewChapters(chapters: List<Chapter>) {
        if (chapters.isEmpty() || !manga.shouldDownloadNewChapters(db, preferences)) return

        downloadChapters(chapters)
    }

    /**
     * Deletes a list of chapters from disk. This method is called in a background thread.
     * @param chapters the chapters to delete.
     */
    private fun deleteChaptersInternal(chapters: List<ChapterItem>) {
        downloadManager.deleteChapters(chapters, manga, source)
        chapters.forEach {
            it.status = Download.NOT_DOWNLOADED
            it.download = null
        }
    }

    /**
     * Reverses the sorting and requests an UI update.
     */
    fun revertSortOrder() {
        manga.setChapterOrder(if (sortDescending()) Manga.SORT_ASC else Manga.SORT_DESC)
        db.updateFlags(manga)
        refreshChapters()
    }

    /**
     * Sets the read filter and requests an UI update.
     * @param onlyUnread whether to display only unread chapters or all chapters.
     */
    fun setUnreadFilter(onlyUnread: Boolean) {
        manga.readFilter = if (onlyUnread) Manga.SHOW_UNREAD else Manga.SHOW_ALL
        db.updateFlags(manga)
        refreshChapters()
    }

    /**
     * Sets the read filter and requests an UI update.
     * @param onlyRead whether to display only read chapters or all chapters.
     */
    fun setReadFilter(onlyRead: Boolean) {
        manga.readFilter = if (onlyRead) Manga.SHOW_READ else Manga.SHOW_ALL
        db.updateFlags(manga)
        refreshChapters()
    }

    /**
     * Sets the download filter and requests an UI update.
     * @param onlyDownloaded whether to display only downloaded chapters or all chapters.
     */
    fun setDownloadedFilter(onlyDownloaded: Boolean) {
        manga.downloadedFilter = if (onlyDownloaded) Manga.SHOW_DOWNLOADED else Manga.SHOW_ALL
        db.updateFlags(manga)
        refreshChapters()
    }

    /**
     * Sets the bookmark filter and requests an UI update.
     * @param onlyBookmarked whether to display only bookmarked chapters or all chapters.
     */
    fun setBookmarkedFilter(onlyBookmarked: Boolean) {
        manga.bookmarkedFilter = if (onlyBookmarked) Manga.SHOW_BOOKMARKED else Manga.SHOW_ALL
        db.updateFlags(manga)
        refreshChapters()
    }

    /**
     * Sets whether hidden chapters are listed and requests an UI update.
     * @param showHidden whether to display hidden chapters along with the rest.
     */
    fun setHiddenFilter(showHidden: Boolean) {
        manga.hiddenFilter = if (showHidden) Manga.SHOW_HIDDEN else Manga.SHOW_ALL
        db.updateFlags(manga)
        refreshChapters()
    }

    /**
     * Removes all filters and requests an UI update.
     */
    fun removeFilters() {
        manga.readFilter = Manga.SHOW_ALL
        manga.downloadedFilter = Manga.SHOW_ALL
        manga.bookmarkedFilter = Manga.SHOW_ALL
        manga.hiddenFilter = Manga.SHOW_ALL
        db.updateFlags(manga)
        refreshChapters()
    }

    /**
     * Adds manga to library
     */
    fun addToLibrary() {
        mangaFavoriteFlow.tryEmit(true)
    }

    /**
     * Sets the active display mode.
     * @param mode the mode to set.
     */
    fun setDisplayMode(mode: Int) {
        manga.displayMode = mode
        db.updateFlags(manga)
    }

    /**
     * Sets the sorting method and requests an UI update.
     * @param sort the sorting mode.
     */
    fun setSorting(sort: Int) {
        manga.sorting = sort
        db.updateFlags(manga)
        refreshChapters()
    }

    /**
     * Whether downloaded only mode is enabled.
     */
    fun forceDownloaded(): Boolean {
        return manga.favorite && preferences.downloadedOnly().get()
    }

    /**
     * Whether the display only downloaded filter is enabled.
     */
    fun onlyDownloaded(): Boolean {
        return forceDownloaded() || manga.downloadedFilter == Manga.SHOW_DOWNLOADED
    }

    /**
     * Whether the display only downloaded filter is enabled.
     */
    fun onlyBookmarked(): Boolean {
        return manga.bookmarkedFilter == Manga.SHOW_BOOKMARKED
    }

    /**
     * Whether hidden chapters are displayed.
     */
    fun showHidden(): Boolean {
        return manga.hiddenFilter == Manga.SHOW_HIDDEN
    }

    /**
     * Whether the display only unread filter is enabled.
     */
    fun onlyUnread(): Boolean {
        return manga.readFilter == Manga.SHOW_UNREAD
    }

    /**
     * Whether the display only read filter is enabled.
     */
    fun onlyRead(): Boolean {
        return manga.readFilter == Manga.SHOW_READ
    }

    /**
     * Whether the sorting method is descending or ascending.
     */
    fun sortDescending(): Boolean {
        return manga.sortDescending()
    }
}
