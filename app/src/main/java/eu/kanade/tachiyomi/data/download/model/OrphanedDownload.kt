package eu.kanade.tachiyomi.data.download.model

import com.hippo.unifile.UniFile

/**
 * A downloaded chapter's folder that no longer matches any chapter in the database.
 *
 * @param size the size of the files in it, in bytes.
 */
class OrphanedDownload(
    val sourceDirName: String,
    val mangaDirName: String,
    val chapterDirName: String,
    val mangaDir: UniFile,
    val dir: UniFile,
    val size: Long
)
