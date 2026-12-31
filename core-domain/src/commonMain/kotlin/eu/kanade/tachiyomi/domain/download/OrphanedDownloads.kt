package eu.kanade.tachiyomi.domain.download

/**
 * Which chapter folders on disk no longer belong to any chapter the app knows about.
 *
 * Sources remove chapters, upload them again or change their scanlator, and the folder downloaded
 * under the old name can then be neither read nor deleted from the app.
 *
 * The answer is used to delete files, so anything in doubt is kept.
 */
object OrphanedDownloads {
    private val sourceDirName = Regex(""".+ \([A-Z0-9_-]*\)""")

    /**
     * The form in which folder names are compared. Shared storage on Android ignores case, so names
     * differing only by it are the same folder.
     */
    fun normalize(name: String): String = name.lowercase()

    /**
     * Returns the names in [dirNames] that match none of [knownNames].
     *
     * A folder with [tmpSuffix] is an unfinished download, and belongs to the chapter named by the
     * rest of it. Hidden files are never chapters.
     *
     * @param knownNames every name a known chapter may be stored under, already normalized.
     */
    fun find(
        dirNames: Collection<String>,
        knownNames: Set<String>,
        tmpSuffix: String
    ): List<String> =
        dirNames.filter { dirName ->
            val name = normalize(dirName)
            !name.startsWith(".") &&
                name !in knownNames &&
                name.removeSuffix(normalize(tmpSuffix)) !in knownNames
        }

    /**
     * Whether a folder is named the way a source's folder is, "Name (LANG)". The download location
     * can be any folder the user picked, and may hold others that have nothing to do with downloads.
     */
    fun isSourceDirName(name: String): Boolean = sourceDirName.matches(name)
}
