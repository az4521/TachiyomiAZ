package eu.kanade.tachiyomi.ui.download

import android.app.Dialog
import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.afollestad.materialdialogs.MaterialDialog
import com.afollestad.materialdialogs.WhichButton
import com.afollestad.materialdialogs.actions.setActionButtonEnabled
import com.afollestad.materialdialogs.customview.customView
import com.bluelinelabs.conductor.Controller
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.database.DatabaseHelper
import eu.kanade.tachiyomi.data.database.models.Manga
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.OrphanedDownloadDeleteService
import eu.kanade.tachiyomi.data.download.model.OrphanedDownload
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.databinding.OrphanedDownloadsDialogBinding
import eu.kanade.tachiyomi.ui.base.controller.DialogController
import eu.kanade.tachiyomi.util.system.launchUI
import eu.kanade.tachiyomi.util.system.withIOContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import timber.log.Timber
import uy.kohesive.injekt.injectLazy

/**
 * Looks for orphaned downloads, then lists them and asks whether to delete them. Looks through the
 * whole downloads folder unless given the manga to look for.
 */
class OrphanedDownloadsDialog(bundle: Bundle? = null) : DialogController(bundle) {
    private val db: DatabaseHelper by injectLazy()
    private val downloadManager: DownloadManager by injectLazy()
    private val preferences: PreferencesHelper by injectLazy()

    private var scanJob: Job? = null

    private var orphans = emptyList<OrphanedDownload>()

    /**
     * @param target told when the deletion starts, if it's a [Listener].
     */
    constructor(mangas: List<Manga>, target: Controller? = null) : this(
        Bundle().apply { putLongArray(MANGA_IDS_KEY, mangas.mapNotNull { it.id }.toLongArray()) }
    ) {
        targetController = target
    }

    override fun onCreateDialog(savedViewState: Bundle?): Dialog {
        val binding = OrphanedDownloadsDialogBinding.inflate(LayoutInflater.from(activity!!))
        val dialog =
            MaterialDialog(activity!!)
                .title(R.string.delete_orphaned_downloads)
                .customView(view = binding.root, horizontalPadding = true)
                .positiveButton(R.string.action_delete) {
                    OrphanedDownloadDeleteService.start(it.context, orphans)
                    (targetController as? Listener)?.onDeleteOrphanedDownloads()
                }
                .negativeButton(android.R.string.cancel)
        dialog.setActionButtonEnabled(WhichButton.POSITIVE, false)

        // Posted, so that the scan doesn't wait for the screen.
        val showProgress = { done: Int, total: Int ->
            val percent = done * 100 / total
            val text = dialog.context.getString(R.string.orphaned_downloads_checking, percent, done, total)
            binding.status.post { binding.status.text = text }
            Unit
        }

        scanJob =
            launchUI {
                val message =
                    try {
                        orphans = withIOContext { findOrphans(showProgress) }
                        if (orphans.isEmpty()) {
                            dialog.context.getString(R.string.no_orphaned_downloads)
                        } else {
                            dialog.context.resources.getQuantityString(
                                R.plurals.orphaned_downloads_summary,
                                orphans.size,
                                orphans.size,
                                Formatter.formatFileSize(dialog.context, orphans.sumOf { it.size })
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.e(e, "Could not look for orphaned downloads")
                        dialog.context.getString(R.string.orphaned_downloads_error)
                    }

                binding.progress.isVisible = false
                binding.status.isVisible = false
                binding.summary.text = message
                binding.summary.isVisible = true
                if (orphans.isNotEmpty()) {
                    binding.recycler.layoutManager = LinearLayoutManager(dialog.context)
                    binding.recycler.adapter = Adapter(orphans)
                    binding.recycler.isVisible = true
                    dialog.setActionButtonEnabled(WhichButton.POSITIVE, true)
                }
            }
        return dialog
    }

    override fun onDestroyView(view: View) {
        scanJob?.cancel()
        scanJob = null
        super.onDestroyView(view)
    }

    private suspend fun findOrphans(onProgress: (done: Int, total: Int) -> Unit): List<OrphanedDownload> {
        val mangaIds = args.getLongArray(MANGA_IDS_KEY)
        return if (mangaIds != null) {
            downloadManager.findOrphanedDownloads(
                mangaIds.toList().mapNotNull { db.getManga(it) },
                onProgress = onProgress
            )
        } else {
            downloadManager.findOrphanedDownloads(
                includeMissingSources = preferences.treatMissingSourcesAsOrphaned().get(),
                onProgress = onProgress
            )
        }
    }

    interface Listener {
        fun onDeleteOrphanedDownloads()
    }

    private class Adapter(private val orphans: List<OrphanedDownload>) : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = orphans.size

        override fun onCreateViewHolder(
            parent: ViewGroup,
            viewType: Int
        ) = Holder(LayoutInflater.from(parent.context).inflate(R.layout.orphaned_downloads_item, parent, false))

        override fun onBindViewHolder(
            holder: Holder,
            position: Int
        ) = holder.bind(orphans[position])
    }

    private class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val chapter: TextView = view.findViewById(R.id.chapter)
        private val details: TextView = view.findViewById(R.id.details)

        fun bind(orphan: OrphanedDownload) {
            chapter.text = orphan.chapterDirName
            details.text =
                listOf(
                    orphan.mangaDirName,
                    orphan.sourceDirName,
                    Formatter.formatFileSize(itemView.context, orphan.size)
                ).joinToString(" • ")
        }
    }

    private companion object {
        const val MANGA_IDS_KEY = "manga_ids"
    }
}
