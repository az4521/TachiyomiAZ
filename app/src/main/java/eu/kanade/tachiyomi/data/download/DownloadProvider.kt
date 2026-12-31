package eu.kanade.tachiyomi.data.download

import android.content.ContentResolver
import android.content.Context
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.database.models.Chapter
import eu.kanade.tachiyomi.data.database.models.Manga
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import timber.log.Timber
import uy.kohesive.injekt.injectLazy

/**
 * This class is used to provide the directories where the downloads should be saved.
 * It uses the following path scheme: /<root downloads dir>/<source name>/<manga>/<chapter>
 *
 * @param context the application context.
 */
class DownloadProvider(private val context: Context) {
    private val preferences: PreferencesHelper by injectLazy()

    private val scope = CoroutineScope(Job() + Dispatchers.Main)

    /**
     * The root directory for downloads.
     */
    private var downloadsDir =
        preferences.downloadsDirectory().get().let {
            val dir = UniFile.fromUri(context, it.toUri())
            DiskUtil.createNoMediaFile(dir, context)
            dir
        }

    init {
        preferences.downloadsDirectory().asFlow()
            .onEach { downloadsDir = UniFile.fromUri(context, it.toUri()) }
            .launchIn(scope)
    }

    /**
     * Returns the download directory for a manga. For internal use only.
     *
     * @param manga the manga to query.
     * @param source the source of the manga.
     */
    internal fun getMangaDir(
        manga: Manga,
        source: Source
    ): UniFile {
        try {
            return downloadsDir
                .createDirectory(getSourceDirName(source))
                .createDirectory(getMangaDirName(manga))
        } catch (_: NullPointerException) {
            throw Exception(context.getString(R.string.invalid_download_dir))
        }
    }

    /**
     * Returns everything in the root directory for downloads, which is a directory for each source.
     */
    fun listSourceDirs(): List<UniFile> = downloadsDir.listFiles().orEmpty().toList()

    /**
     * Returns the total size of the files directly inside [dir], in bytes.
     *
     * With SAF, [UniFile.length] queries each file on its own, which is slow for a folder full of
     * pages. This asks for every size in a single query instead, and only reads them one by one if
     * that fails.
     */
    fun getDirSize(dir: UniFile): Long {
        val uri = dir.uri
        if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
            try {
                val childrenUri =
                    DocumentsContract.buildChildDocumentsUriUsingTree(uri, DocumentsContract.getDocumentId(uri))
                val columns = arrayOf(DocumentsContract.Document.COLUMN_SIZE)
                context.contentResolver.query(childrenUri, columns, null, null, null)?.use { cursor ->
                    var size = 0L
                    while (cursor.moveToNext()) {
                        size += cursor.getLong(0)
                    }
                    return size
                }
            } catch (e: Exception) {
                Timber.w(e, "Could not read the sizes in %s at once", dir.name)
            }
        }
        return dir.listFiles().orEmpty().sumOf { it.length() }
    }

    /**
     * Returns the download directory for a source if it exists.
     *
     * @param source the source to query.
     */
    fun findSourceDir(source: Source): UniFile? {
        return findSourceDirs(source).firstOrNull()
    }

    fun findSourceDirs(source: Source): List<UniFile> {
        return listOf(downloadsDir).findChildren(getValidSourceDirNames(source))
    }

    /**
     * Returns the download directory for a manga if it exists.
     *
     * @param manga the manga to query.
     * @param source the source of the manga.
     */
    fun findMangaDir(
        manga: Manga,
        source: Source
    ): UniFile? {
        return findMangaDirs(manga, source).firstOrNull()
    }

    fun findMangaDirs(
        manga: Manga,
        source: Source
    ): List<UniFile> {
        return findSourceDirs(source).findChildren(getValidMangaDirNames(manga))
    }

    /**
     * Returns the download directory for a chapter if it exists.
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
        return findMangaDirs(manga, source).findChildren(getValidChapterDirNames(chapter)).firstOrNull()
    }

    /**
     * Returns a list of downloaded directories for the chapters that exist.
     *
     * @param chapters the chapters to query.
     * @param manga the manga of the chapter.
     * @param source the source of the chapter.
     */
    fun findChapterDirs(
        chapters: List<Chapter>,
        manga: Manga,
        source: Source
    ): List<UniFile> {
        val mangaDirs = findMangaDirs(manga, source)
        if (mangaDirs.isEmpty()) return emptyList()

        val chapterDirs = mutableMapOf<String, UniFile>()
        mangaDirs.forEach { dir ->
            dir.listFiles().orEmpty().forEach { file ->
                file.name?.let { chapterDirs.putIfAbsent(it, file) }
            }
        }
        return chapters.mapNotNull { chapter ->
            getValidChapterDirNames(chapter).firstNotNullOfOrNull { chapterDirs[it] }
        }
    }

    /**
     * Returns the children of these directories named any of [names], ordered by [names].
     *
     * Every lookup on a SAF tree lists the whole directory, and a source directory can hold
     * thousands of galleries, so each directory is listed once and matched against every name,
     * instead of being listed once per name. Every name is still tried, so a download made under
     * either filename setting is found whichever setting is on now. Names are deduplicated only
     * because an all-ASCII title builds the same name both ways.
     */
    private fun List<UniFile>.findChildren(names: List<String>): List<UniFile> {
        val wanted = names.distinct()
        return flatMap { dir ->
            if (wanted.size == 1) {
                listOfNotNull(dir.findFile(wanted.single()))
            } else {
                val children = dir.listFiles().orEmpty().associateBy { it.name }
                wanted.mapNotNull { children[it] }
            }
        }.sortedBy { wanted.indexOf(it.name) }
    }

    /**
     * Returns the download directory name for a source.
     *
     * @param source the source to query.
     */
    fun getSourceDirName(source: Source, disallowNonAscii: Boolean = preferences.disallowNonAsciiFilenames().get()): String {
        return DiskUtil.buildValidFilename(source.toString(), disallowNonAscii = disallowNonAscii)
    }

    fun getValidSourceDirNames(source: Source): List<String> {
        return listOf(
            getSourceDirName(source, true),
            getSourceDirName(source, false)
        )
    }

    /**
     * Returns the download directory name for a manga.
     *
     * @param manga the manga to query.
     */
    fun getMangaDirName(manga: Manga, disallowNonAscii: Boolean = preferences.disallowNonAsciiFilenames().get()): String {
        return getMangaDirName(manga.title, disallowNonAscii)
    }

    /**
     * Returns the download directory name for a manga with this title.
     */
    private fun getMangaDirName(title: String, disallowNonAscii: Boolean): String {
        return DiskUtil.buildValidFilename(title, disallowNonAscii = disallowNonAscii)
    }

    fun getValidMangaDirNames(manga: Manga): List<String> = getValidMangaDirNames(manga.title)

    fun getValidMangaDirNames(title: String): List<String> {
        return listOf(
            getMangaDirName(title, true),
            getMangaDirName(title, false)
        )
    }

    /**
     * Returns the chapter directory name for a chapter.
     *
     * @param chapter the chapter to query.
     */
    fun getChapterDirName(chapter: Chapter, disallowNonAscii: Boolean = preferences.disallowNonAsciiFilenames().get()): String {
        return DiskUtil.buildValidFilename(
            when {
                chapter.scanlator != null -> "${chapter.scanlator}_${chapter.name}"
                else -> chapter.name
            },
            disallowNonAscii = disallowNonAscii
        )
    }

    /**
     * Returns valid downloaded chapter directory names.
     *
     * @param chapter the chapter to query.
     */
    fun getValidChapterDirNames(chapter: Chapter): List<String> {
        return listOfNotNull(
            getChapterDirName(chapter, true),
            getChapterDirName(chapter, false),
            // Legacy chapter directory name used in v0.9.2 and before
            DiskUtil.buildValidFilename(chapter.name),
            // Chapters with a blank scanlator were previously stored as an empty
            // string, producing a leading underscore (e.g. "_Ch.1"). Match those
            // folders too now that blank scanlators are normalized to null.
            if (chapter.scanlator == null) {
                DiskUtil.buildValidFilename("_${chapter.name}")
            } else {
                null
            }
        )
    }
}
