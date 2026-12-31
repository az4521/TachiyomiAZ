package eu.kanade.tachiyomi.data.download

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.database.models.Chapter
import eu.kanade.tachiyomi.data.database.models.Manga
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.download.model.DownloadQueue
import eu.kanade.tachiyomi.data.download.model.OrphanedDownload
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceManager
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import eu.kanade.tachiyomi.util.system.ImageUtil
import eu.kanade.tachiyomi.util.system.launchIO
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.system.withUIContext
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber
import uy.kohesive.injekt.injectLazy

/**
 * This class is used to manage chapter downloads in the application. It must be instantiated once
 * and retrieved through dependency injection. You can use this class to queue new chapters or query
 * downloaded chapters.
 *
 * @param context the application context.
 */
class DownloadManager(private val context: Context) {
    /**
     * The sources manager.
     */
    private val sourceManager by injectLazy<SourceManager>()

    /**
     * Downloads provider, used to retrieve the folders where the chapters are or should be stored.
     */
    private val provider = DownloadProvider(context)

    /**
     * Cache of downloaded chapters.
     */
    private val cache = DownloadCache(context, provider, sourceManager)

    /**
     * Downloader whose only task is to download chapters.
     */
    private val downloader = Downloader(context, provider, cache, sourceManager)

    /**
     * Finds and deletes the downloads that no longer match any chapter.
     */
    private val orphanedDownloadManager = OrphanedDownloadManager(provider, cache, sourceManager, downloader.queue)

    /**
     * Queue to delay the deletion of a list of chapters until triggered.
     */
    private val pendingDeleter = DownloadPendingDeleter(context)

    /**
     * Downloads queue, where the pending chapters are stored.
     */
    val queue: DownloadQueue
        get() = downloader.queue

    /**
     * Subject for subscribing to downloader status.
     */
    val runningFlow: StateFlow<Boolean>
        get() = downloader.runningFlow

    /**
     * Tells the downloader to begin downloads.
     *
     * @return true if it's started, false otherwise (empty queue).
     */
    fun startDownloads(): Boolean {
        return downloader.start()
    }

    /**
     * Tells the downloader to stop downloads.
     *
     * @param reason an optional reason for being stopped, used to notify the user.
     */
    fun stopDownloads(reason: String? = null) {
        downloader.stop(reason)
    }

    /**
     * Tells the downloader to pause downloads.
     */
    fun pauseDownloads() {
        downloader.pause()
    }

    /**
     * Empties the download queue.
     *
     * @param isNotification value that determines if status is set (needed for view updates)
     */
    fun clearQueue(isNotification: Boolean = false) {
        val downloads = queue.toList()
        downloader.clearQueue(isNotification)
        launchIO { deletePartialDownloads(downloads) }
    }

    /**
     * Reorders the download queue.
     *
     * @param downloads value to set the download queue to
     */
    fun reorderQueue(downloads: List<Download>) {
        val wasRunning = downloader.isRunning

        if (downloads.isEmpty()) {
            DownloadService.stop(context)
            downloader.clearQueue()
            return
        }

        downloader.pause()
        downloader.queue.clear()
        downloader.queue.addAll(downloads)

        if (wasRunning) {
            downloader.start()
        }
    }

    /**
     * Tells the downloader to enqueue the given list of chapters.
     *
     * @param manga the manga of the chapters.
     * @param chapters the list of chapters to enqueue.
     * @param autoStart whether to start the downloader after enqueing the chapters.
     */
    fun downloadChapters(
        manga: Manga,
        chapters: List<Chapter>,
        autoStart: Boolean = true
    ) {
        downloader.queueChapters(manga, chapters, autoStart)
    }

    /**
     * Returns the directory [chapter] is downloaded to, or null if it isn't downloaded. This checks
     * the filesystem, not the cache, so it is slow with SAF and must not run on the main thread.
     *
     * @param chapter the chapter to query.
     * @param manga the manga of the chapter.
     * @param source the source of the chapter.
     */
    fun findChapterDir(
        chapter: Chapter,
        manga: Manga,
        source: Source
    ): UniFile? {
        return provider.findChapterDir(chapter, manga, source)
    }

    /**
     * Builds the page list of a downloaded chapter.
     *
     * @param chapterDir the file where the chapter is downloaded.
     * @return an observable containing the list of pages from the chapter.
     */
    fun buildPageList(chapterDir: UniFile?): List<Page> {
        val files =
            chapterDir?.listFiles().orEmpty()
                .filter { "image" in it.type.orEmpty() || isImageFile(it) }

        if (files.isEmpty()) {
            throw Exception("Page list is empty")
        }

        // Natural order, not lexicographic: older downloads have unpadded names, where "1000.jpg"
        // would otherwise sort ahead of "999.jpg".
        return files
            .sortedWith { f1, f2 ->
                f1.name.orEmpty().compareToCaseInsensitiveNaturalOrder(f2.name.orEmpty())
            }
            .mapIndexed { i, file ->
                Page(i, uri = file.uri).apply { status = Page.READY }
            }
    }

    /**
     * Returns true if the contents of [file] are an image. The storage provider's type for a file
     * comes from its extension, and the provider doesn't know newer formats like AVIF on every
     * Android version, so those pages would otherwise be left out.
     */
    private fun isImageFile(file: UniFile): Boolean {
        if (!file.isFile) return false
        return runCatching { ImageUtil.findImageType { file.openInputStream() } }.getOrNull() != null
    }

    /**
     * Returns true if the chapter is downloaded.
     *
     * @param chapter the chapter to check.
     * @param manga the manga of the chapter.
     * @param skipCache whether to skip the directory cache and check in the filesystem.
     */
    fun isChapterDownloaded(
        chapter: Chapter,
        manga: Manga,
        skipCache: Boolean = false
    ): Boolean {
        return cache.isChapterDownloaded(chapter, manga, skipCache)
    }

    /**
     * Returns true if the download cache is built, so [isChapterDownloaded] answers without
     * scanning the whole downloads folder first.
     */
    fun isCacheReady(): Boolean = cache.isReady()

    /**
     * Returns the ids of the downloaded chapters among [chapters], read from the folders of their
     * manga instead of the cache. Only the manga named here are looked at, so this is much quicker
     * than building the cache when it would mean walking every title in the downloads folder.
     *
     * Also starts building the cache in the background, once done reading so the two don't compete
     * for the disk. Otherwise nothing might ever build it, and every call would read the disk.
     */
    fun getDownloadedChapterIdsFromDisk(chapters: List<Pair<Manga, Chapter>>): Set<Long> {
        val downloaded = HashSet<Long>()
        chapters.groupBy { it.first.source }.forEach { (sourceId, sourceChapters) ->
            val source = sourceManager.get(sourceId) ?: return@forEach
            val mangaDirsByName =
                provider.findSourceDirs(source)
                    .flatMap { it.listFiles().orEmpty().toList() }
                    .groupBy { it.name }

            sourceChapters.groupBy { it.first.id }.values.forEach mangas@{ mangaChapters ->
                val manga = mangaChapters.first().first
                val chapterDirNames =
                    provider.getValidMangaDirNames(manga).distinct()
                        .flatMap { mangaDirsByName[it].orEmpty() }
                        .flatMapTo(HashSet()) { dir -> dir.listFiles().orEmpty().mapNotNull { it.name } }
                if (chapterDirNames.isEmpty()) return@mangas

                mangaChapters.forEach { (_, chapter) ->
                    val id = chapter.id
                    if (id != null && provider.getValidChapterDirNames(chapter).any { it in chapterDirNames }) {
                        downloaded += id
                    }
                }
            }
        }
        cache.renewInBackground()
        return downloaded
    }

    /**
     * Returns true if the manga has any downloaded chapters. Reads the manga's folders if the cache
     * isn't ready, rather than waiting for it, so this must not run on the main thread.
     *
     * @param manga the manga to check.
     * @param source the source of the manga.
     */
    fun hasDownloads(
        manga: Manga,
        source: Source
    ): Boolean {
        if (cache.isReady()) return cache.getDownloadCount(manga) > 0

        return provider.findMangaDirs(manga, source).any { dir ->
            dir.listFiles().orEmpty().any { it.name?.endsWith(Downloader.TMP_DIR_SUFFIX) == false }
        }
    }

    /**
     * Returns the amount of downloaded chapters
     */
    fun getDownloadCount(): Int {
        return cache.getDownloadCount()
    }

    /**
     * Returns the amount of downloaded chapters for a manga.
     *
     * @param manga the manga to check.
     */
    fun getDownloadCount(manga: Manga): Int {
        return cache.getDownloadCount(manga)
    }

    /**
     * Calls delete chapter, which deletes a temp download.
     *
     * @param download the download to cancel.
     */
    suspend fun deletePendingDownload(download: Download) {
        deletePartialDownloads(listOf(download))
        deleteChapters(listOf(download.chapter), download.manga, download.source)
    }

    /**
     * Deletes the temporary folders of unfinished downloads, which [deleteChapters] doesn't look
     * for. Each manga's folder is only listed once, however many of its chapters are given.
     *
     * @param downloads the downloads to delete the temporary folders of.
     */
    private suspend fun deletePartialDownloads(downloads: List<Download>) {
        downloads.groupBy { it.manga.id }.values.forEach { mangaDownloads ->
            val tmpDirNames =
                mangaDownloads.flatMapTo(HashSet()) { download ->
                    provider.getValidChapterDirNames(download.chapter).map { it + Downloader.TMP_DIR_SUFFIX }
                }
            val download = mangaDownloads.first()
            downloader.withSourceIdle(download.source.id) {
                provider.findMangaDirs(download.manga, download.source)
                    .flatMap { it.listFiles().orEmpty().toList() }
                    .filter { it.name in tmpDirNames }
                    .forEach { it.delete() }
            }
        }
    }

    /**
     * Deletes the directories of a list of downloaded chapters.
     *
     * @param chapters the list of chapters to delete.
     * @param manga the manga of the chapters.
     * @param source the source of the chapters.
     */
    fun deleteChapters(
        chapters: List<Chapter>,
        manga: Manga,
        source: Source
    ) {
        queue.remove(chapters)
        val chapterDirs = provider.findChapterDirs(chapters, manga, source)
        chapterDirs.forEach { it.delete() }
        cache.removeChapters(chapters, manga)
        if (!hasDownloads(manga, source)) { // Delete manga directories if empty
            chapterDirs.mapNotNull { it.parentFile }.distinctBy { it.uri }.forEach { it.delete() }
        }
    }

    /**
     * Deletes the directory of a downloaded manga.
     *
     * @param manga the manga to delete.
     * @param source the source of the manga.
     */
    fun deleteManga(
        manga: Manga,
        source: Source
    ) {
        queue.remove(manga)
        // One folder for each filename setting the manga was downloaded under.
        provider.findMangaDirs(manga, source).forEach { it.delete() }
        cache.removeManga(manga)
    }

    /**
     * Returns the downloads that no longer match any chapter. This must not run on the main thread.
     *
     * @param mangas the manga whose downloads to check, or null for every download.
     * @param includeMissingSources whether to include every download of sources not installed.
     * @param onProgress called before each manga folder is checked, with how many are done out of
     * the total.
     */
    suspend fun findOrphanedDownloads(
        mangas: List<Manga>? = null,
        includeMissingSources: Boolean = false,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): List<OrphanedDownload> = orphanedDownloadManager.find(mangas, includeMissingSources, onProgress)

    /**
     * Deletes orphaned downloads in the background, and shows a toast when done.
     *
     * @param downloads the downloads to delete, from [findOrphanedDownloads].
     */
    fun deleteOrphanedDownloads(downloads: List<OrphanedDownload>) {
        launchIO {
            val deleted = orphanedDownloadManager.delete(downloads)
            withUIContext {
                context.toast(context.getString(R.string.orphaned_downloads_deleted, deleted, downloads.size))
            }
        }
    }

    /**
     * Adds a list of chapters to be deleted later.
     *
     * @param chapters the list of chapters to delete.
     * @param manga the manga of the chapters.
     */
    fun enqueueDeleteChapters(
        chapters: List<Chapter>,
        manga: Manga
    ) {
        pendingDeleter.addChapters(chapters, manga)
    }

    /**
     * Triggers the execution of the deletion of pending chapters.
     */
    fun deletePendingChapters() {
        val pendingChapters = pendingDeleter.getPendingChapters()
        for ((manga, chapters) in pendingChapters) {
            val source = sourceManager.get(manga.source) ?: continue
            deleteChapters(chapters, manga, source)
        }
    }

    /**
     * Renames an already downloaded chapter
     *
     * @param source the source of the manga.
     * @param manga the manga of the chapter.
     * @param oldChapter the existing chapter with the old name.
     * @param newChapter the target chapter with the new name.
     */
    fun renameChapter(
        source: Source,
        manga: Manga,
        oldChapter: Chapter,
        newChapter: Chapter
    ) {
        val newName = provider.getChapterDirName(newChapter)

        // Assume there's only 1 version of the chapter name formats present. It may be in the
        // manga folder of either filename setting, so rename it where it is.
        val oldFolder = provider.findChapterDir(oldChapter, manga, source)
        val mangaDir = oldFolder?.parentFile

        if (oldFolder != null && mangaDir != null && oldFolder.renameTo(newName)) {
            cache.removeChapter(oldChapter, manga)
            cache.addChapter(newName, mangaDir, manga)
        } else {
            Timber.e(
                "Could not rename downloaded chapter: %s.",
                provider.getValidChapterDirNames(oldChapter).joinToString()
            )
        }
    }
}
