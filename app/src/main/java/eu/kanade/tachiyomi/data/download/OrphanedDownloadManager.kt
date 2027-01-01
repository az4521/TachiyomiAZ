package eu.kanade.tachiyomi.data.download

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.database.DatabaseHelper
import eu.kanade.tachiyomi.data.database.GetMangaTitles
import eu.kanade.tachiyomi.data.database.models.Manga
import eu.kanade.tachiyomi.data.download.model.DownloadQueue
import eu.kanade.tachiyomi.data.download.model.OrphanedDownload
import eu.kanade.tachiyomi.domain.download.OrphanedDownloads
import eu.kanade.tachiyomi.domain.download.OrphanedDownloads.normalize
import eu.kanade.tachiyomi.source.SourceManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import timber.log.Timber
import uy.kohesive.injekt.injectLazy

/**
 * Finds and deletes the downloads that no longer match any chapter in the database.
 *
 * @param provider the downloads directories provider.
 * @param cache the downloads cache, updated as folders are deleted.
 * @param sourceManager the source manager.
 * @param queue the downloads queue, whose chapters are never orphaned.
 */
class OrphanedDownloadManager(
    private val provider: DownloadProvider,
    private val cache: DownloadCache,
    private val sourceManager: SourceManager,
    private val queue: DownloadQueue
) {
    private val db: DatabaseHelper by injectLazy()

    /**
     * Returns the orphaned downloads. Reads the disk, so this must not run on the main thread.
     *
     * @param mangas the manga whose folders to look in, or null for the whole downloads folder.
     * @param includeMissingSources whether everything downloaded from a source that isn't installed
     * is orphaned. Those folders are skipped otherwise.
     * @param onProgress called before each manga folder is checked, with how many are done out of
     * the total. The total is the amount of [mangas] if given, and those without a folder of their
     * own count as done.
     */
    suspend fun find(
        mangas: List<Manga>?,
        includeMissingSources: Boolean,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): List<OrphanedDownload> {
        val known = KnownDownloads()
        val tmpSuffix = getTmpSuffix()
        val wantedMangaDirs = mangas?.let(::mangaDirNamesBySource)

        // Every folder to check by the name of its source's folder, listed first to know how many.
        val mangaDirs =
            provider.listSourceDirs().flatMap { sourceDir ->
                currentCoroutineContext().ensureActive()
                val sourceDirName = sourceDir.name ?: return@flatMap emptyList()
                val wanted =
                    if (wantedMangaDirs != null) {
                        wantedMangaDirs[normalize(sourceDirName)] ?: return@flatMap emptyList()
                    } else {
                        null
                    }
                if (!known.isInstalled(sourceDirName) &&
                    !(includeMissingSources && OrphanedDownloads.isSourceDirName(sourceDirName))
                ) {
                    return@flatMap emptyList()
                }

                sourceDir.listFiles().orEmpty()
                    .filter { mangaDir ->
                        val mangaDirName = mangaDir.name
                        mangaDirName != null &&
                            !mangaDirName.startsWith(".") &&
                            (wanted == null || normalize(mangaDirName) in wanted)
                    }
                    .map { sourceDirName to it }
            }

        // A manga can have a folder for each filename setting, so there may be more folders than manga.
        val total = maxOf(mangas?.size ?: 0, mangaDirs.size)
        val alreadyDone = total - mangaDirs.size
        return mangaDirs.flatMapIndexed { index, (sourceDirName, mangaDir) ->
            currentCoroutineContext().ensureActive()
            onProgress(alreadyDone + index, total)
            findIn(mangaDir, sourceDirName, mangaDir.name!!, known, tmpSuffix)
        }
    }

    private suspend fun findIn(
        mangaDir: UniFile,
        sourceDirName: String,
        mangaDirName: String,
        known: KnownDownloads,
        tmpSuffix: String
    ): List<OrphanedDownload> {
        val dirsByName = mangaDir.listFiles().orEmpty().filter { it.name != null }.associateBy { it.name!! }
        if (dirsByName.isEmpty()) return emptyList()
        val knownNames = known.chapterDirNames(sourceDirName, mangaDirName)

        return OrphanedDownloads.find(dirsByName.keys, knownNames, tmpSuffix)
            .map { dirsByName.getValue(it) }
            .filter { it.isDirectory }
            .map { dir ->
                currentCoroutineContext().ensureActive()
                OrphanedDownload(
                    sourceDirName = sourceDirName,
                    mangaDirName = mangaDirName,
                    chapterDirName = dir.name!!,
                    mangaDir = mangaDir,
                    dir = dir,
                    size = provider.getDirSize(dir)
                )
            }
    }

    /**
     * Deletes [downloads], leaving out any that a chapter was added or queued for since they were
     * found. Also deletes the manga folders left empty by it.
     *
     * @param onProgress called after each download, with how many are done.
     * @param isCancelled checked before each download, to stop early.
     * @return the amount of downloads deleted.
     */
    fun delete(
        downloads: List<OrphanedDownload>,
        onProgress: (done: Int) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Int {
        val known = KnownDownloads()
        var doneCount = 0
        var deletedCount = 0
        downloads.groupBy { it.sourceDirName to it.mangaDirName }.forEach { (dirNames, mangaDownloads) ->
            if (isCancelled()) return deletedCount
            val (sourceDirName, mangaDirName) = dirNames
            try {
                val knownNames = known.chapterDirNames(sourceDirName, mangaDirName)
                val orphanedNames =
                    OrphanedDownloads.find(
                        mangaDownloads.map { it.chapterDirName },
                        knownNames,
                        getTmpSuffix()
                    ).toSet()
                val deleted =
                    mangaDownloads.filter {
                        val isDeleted = !isCancelled() && it.chapterDirName in orphanedNames && it.dir.delete()
                        onProgress(++doneCount)
                        isDeleted
                    }
                deletedCount += deleted.size
                cache.removeChapterDirs(sourceDirName, mangaDirName, deleted.map { it.chapterDirName })

                // A queued download may be about to create its folder in here.
                val mangaDir = mangaDownloads.first().mangaDir
                if (queuedChapterDirNames(mangaDirName).isEmpty() && mangaDir.listFiles()?.isEmpty() == true) {
                    mangaDir.delete()
                }
            } catch (e: Exception) {
                Timber.e(e, "Could not delete the orphaned downloads in $sourceDirName/$mangaDirName")
            }
        }
        return deletedCount
    }

    /**
     * Returns the names of the folders [mangas] may be in, by the name of their source's folder.
     */
    private fun mangaDirNamesBySource(mangas: List<Manga>): Map<String, Set<String>> {
        val names = HashMap<String, MutableSet<String>>()
        mangas.forEach { manga ->
            val source = sourceManager.get(manga.source) ?: return@forEach
            provider.getValidSourceDirNames(source).forEach { sourceDirName ->
                names.getOrPut(normalize(sourceDirName)) { HashSet() } +=
                    provider.getValidMangaDirNames(manga).map(::normalize)
            }
        }
        return names
    }

    /**
     * Returns the suffix of the unfinished downloads to keep if their chapter still exists. That is
     * none of them when nothing is queued, since they are all leftovers then.
     */
    private fun getTmpSuffix(): String = if (queue.isEmpty()) "" else Downloader.TMP_DIR_SUFFIX

    /**
     * Returns the names of the queued chapters of the manga in [mangaDirName]. A queued chapter may
     * have been renamed in the database since, and still downloads under its old name.
     */
    private fun queuedChapterDirNames(mangaDirName: String): List<String> {
        val name = normalize(mangaDirName)
        return queue.toList()
            .filter { download -> provider.getValidMangaDirNames(download.manga).any { normalize(it) == name } }
            .flatMap { provider.getValidChapterDirNames(it.chapter) }
            .map(::normalize)
    }

    /**
     * What the database says should be in the downloads folder, as of when this was created.
     */
    private inner class KnownDownloads {
        private val sourceIdsByDirName: Map<String, Set<Long>> =
            sourceManager.getOnlineSources()
                .flatMap { source -> provider.getValidSourceDirNames(source).map { normalize(it) to source.id } }
                .groupBy({ it.first }, { it.second })
                .mapValues { it.value.toSet() }

        /**
         * Every manga by the id of its source, or by null for all those from missing sources.
         */
        private val mangasBySource: Map<Long?, List<GetMangaTitles>> =
            db.getMangaTitles().groupBy { manga -> manga.source.takeIf { sourceManager.get(it) != null } }

        /**
         * The ids of the manga of each source by folder name. Filled in as sources are looked in,
         * since building the names of every manga is slow.
         */
        private val mangaIdsBySource = HashMap<Long?, Map<String, List<Long>>>()

        private fun mangaIds(
            sourceId: Long?,
            mangaDirName: String
        ): List<Long> {
            val idsByDirName =
                mangaIdsBySource.getOrPut(sourceId) {
                    mangasBySource[sourceId].orEmpty()
                        .flatMap { manga ->
                            provider.getValidMangaDirNames(manga.title).map(::normalize).distinct().map { it to manga._id }
                        }
                        .groupBy({ it.first }, { it.second })
                }
            return idsByDirName[normalize(mangaDirName)].orEmpty()
        }

        fun isInstalled(sourceDirName: String): Boolean = normalize(sourceDirName) in sourceIdsByDirName

        /**
         * Returns the names of the folders that belong to a chapter.
         *
         * Different manga can have the same title and so the same folder, which makes the chapters
         * of all of them known. That includes manga from missing sources, since a source can be
         * replaced by another of the same name.
         */
        fun chapterDirNames(
            sourceDirName: String,
            mangaDirName: String
        ): Set<String> {
            val names = queuedChapterDirNames(mangaDirName).toHashSet()
            val sourceIds = sourceIdsByDirName[normalize(sourceDirName)] ?: return names

            // Null stands for the missing sources.
            (sourceIds + null).flatMap { mangaIds(it, mangaDirName) }
                .mapNotNull { db.getManga(it) }
                .flatMap { db.getChapters(it) }
                .flatMapTo(names) { provider.getValidChapterDirNames(it).map(::normalize) }
            return names
        }
    }
}
