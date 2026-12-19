package eu.kanade.tachiyomi.extension.util

import eu.kanade.tachiyomi.data.database.DatabaseHelper
import eu.kanade.tachiyomi.data.database.models.Manga
import eu.kanade.tachiyomi.data.database.models.MangaCategory
import eu.kanade.tachiyomi.domain.migration.MigrationFlags
import eu.kanade.tachiyomi.domain.migration.migrateMangaData
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceManager
import eu.kanade.tachiyomi.source.SourceMigrator
import eu.kanade.tachiyomi.source.fetchMangaUpdate
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.util.chapter.syncChaptersWithSource
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Runs the [SourceMigrator]s of extensions over the library (tachiyomix 1.7).
 *
 * For each migrator, in ascending [SourceMigrator.version], it offers the library entries of its source and of
 * its allowed [SourceMigrator.fromSourceIds] that have not gone through that version yet. The versions are kept in
 * the `source_migrations` table, one row per entry with the highest version it went through.
 *
 * If a migrator fails, the run for that extension stops and nothing else is recorded for it, so it is retried the
 * next time the extension is installed, updated or the app starts.
 */
class SourceMigrationRunner(
    private val sourceManager: SourceManager,
    private val db: DatabaseHelper = Injekt.get()
) {
    /** Shared by all runs so two extensions never migrate the library at the same time. */
    private val mutex = Mutex()

    /**
     * Runs the migrators of [extension] that the library entries haven't gone through yet.
     *
     * @param installedExtensions every installed extension, used to refuse sources that belong to other extensions.
     */
    suspend fun run(
        extension: Extension.Installed,
        installedExtensions: List<Extension.Installed>
    ) {
        if (extension.migrators.isEmpty()) return

        mutex.withLock {
            try {
                migrate(extension, installedExtensions)
            } catch (e: Exception) {
                Timber.e(e, "Source migration of ${extension.pkgName} stopped, it will be retried")
            }
        }
    }

    private suspend fun migrate(
        extension: Extension.Installed,
        installedExtensions: List<Extension.Installed>
    ) {
        db.executeSQL(
            "CREATE TABLE IF NOT EXISTS source_migrations(manga_id INTEGER NOT NULL PRIMARY KEY, version INTEGER NOT NULL)"
        )

        val otherExtensionSourceIds =
            installedExtensions
                .filter { it.pkgName != extension.pkgName }
                .flatMap { other -> other.sources.map { it.id } }
                .toSet()

        for (migrator in extension.migrators.sortedBy { it.version }) {
            val allowedFromIds =
                migrator.fromSourceIds.filterTo(mutableSetOf()) { id ->
                    if (id in otherExtensionSourceIds) {
                        Timber.w("Migrator ${migrator.version} of ${extension.pkgName} may not take source $id of another extension")
                        false
                    } else {
                        true
                    }
                }
            val sourceIds = allowedFromIds + migrator.sourceId

            val doneIds =
                db.rawQueryIds(
                    "SELECT manga_id FROM source_migrations WHERE version >= ?",
                    listOf(migrator.version.toLong()),
                    "manga_id"
                ).toSet()

            val candidates =
                db.getFavoriteMangas().filter { manga ->
                    val id = manga.id
                    id != null && manga.source in sourceIds && id !in doneIds
                }
            if (candidates.isEmpty()) continue

            val results =
                migrator.migrate(candidates.map { SourceMigrator.Entry(it.source, it) })
            check(results.size == candidates.size) {
                "Migrator ${migrator.version} of ${extension.pkgName} returned ${results.size} results for ${candidates.size} entries"
            }

            var moved = 0
            var kept = 0
            candidates.zip(results).forEach { (manga, result) ->
                val mangaId = checkNotNull(manga.id) { "Library entry without id" }
                if (result == null) {
                    recordVersion(mangaId, migrator.version)
                    kept++
                    return@forEach
                }

                val existing = db.getManga(result.url, migrator.sourceId)
                if (existing?.id == mangaId) {
                    // The entry itself, already on the migrator's source.
                    manga.copyFrom(result)
                    db.insertManga(manga)
                    recordVersion(mangaId, migrator.version)
                    kept++
                } else {
                    val source =
                        sourceManager.get(migrator.sourceId)
                            ?: error("Source ${migrator.sourceId} of migrator ${migrator.version} is not installed")
                    val targetId = moveInto(manga, result, existing, source, migrator)
                    recordVersion(mangaId, migrator.version)
                    recordVersion(targetId, migrator.version)
                    moved++
                }
            }

            Timber.i(
                "Migrator ${migrator.version} of ${extension.pkgName}: ${candidates.size} entries, " +
                    "$moved moved into another entry, $kept kept"
            )
        }
    }

    /**
     * Moves [manga] into the library copy of [result] on the migrator's source, creating that copy when it doesn't
     * exist yet. Chapters are fetched before any database write, so a failed fetch leaves nothing behind.
     *
     * @return the id of the entry [manga] was merged into.
     */
    private suspend fun moveInto(
        manga: Manga,
        result: SManga,
        existing: Manga?,
        source: Source,
        migrator: SourceMigrator
    ): Long {
        val target =
            existing ?: Manga.create(result.url, result.title, migrator.sourceId).apply {
                copyFrom(result)
            }

        val chapters =
            source.fetchMangaUpdate(
                target,
                emptyList(),
                fetchDetails = false,
                fetchChapters = true
            ).chapters
        check(chapters.isNotEmpty()) { "No chapters for ${result.url}, the migration of it is retried later" }

        db.inTransaction {
            if (existing == null) {
                db.insertManga(target)
            }
            syncChaptersWithSource(db, chapters, target, source)

            // Read before migrateMangaData, which replaces the categories of the target.
            val targetCategories = db.getCategoriesForManga(target)
            val mangaCategories = db.getCategoriesForManga(manga)
            val targetTracks = db.getTracks(target)
            val mangaTracks = db.getTracks(manga)

            // Chapters only: categories and trackers are combined below instead of replaced.
            migrateMangaData(db, manga, target, MigrationFlags.CHAPTERS, replace = true)

            val combinedCategories = (targetCategories + mangaCategories).distinctBy { it.id }
            db.setMangaCategories(
                combinedCategories.map { MangaCategory.create(target, it) },
                listOf(target)
            )

            // The target keeps its own tracker entry when both have one for the same service.
            val trackedServices = targetTracks.map { it.sync_id }.toSet()
            val tracksToCopy = mangaTracks.filter { it.sync_id !in trackedServices }
            tracksToCopy.forEach { track ->
                track.id = null
                track.manga_id = checkNotNull(target.id)
            }
            db.insertTracks(tracksToCopy)
        }

        return checkNotNull(target.id) { "Migration target without id" }
    }

    /** Keeps the highest version an entry went through, so a later record never lowers it. */
    private fun recordVersion(
        mangaId: Long,
        version: Int
    ) {
        db.executeSQL(
            "INSERT OR REPLACE INTO source_migrations(manga_id, version) VALUES (" +
                "$mangaId, MAX($version, COALESCE((SELECT version FROM source_migrations WHERE manga_id = $mangaId), 0)))"
        )
    }
}
