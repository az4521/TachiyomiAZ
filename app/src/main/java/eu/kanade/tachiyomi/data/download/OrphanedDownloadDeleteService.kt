package eu.kanade.tachiyomi.data.download

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.model.OrphanedDownload
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.acquireWakeLock
import eu.kanade.tachiyomi.util.system.notification
import eu.kanade.tachiyomi.util.system.notificationManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import uy.kohesive.injekt.injectLazy
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Deletes orphaned downloads while showing the progress in a notification. This is a service so that
 * it carries on when the app is closed.
 */
class OrphanedDownloadDeleteService : Service() {
    companion object {
        private const val ACTION_CANCEL = "cancel"

        private const val PROGRESS_INTERVAL_MS = 500L

        /**
         * What is left to delete. Kept here because it can be too big for an intent.
         */
        private val pending = ConcurrentLinkedQueue<List<OrphanedDownload>>()

        /**
         * Deletes [downloads], after any that are already being deleted.
         */
        fun start(
            context: Context,
            downloads: List<OrphanedDownload>
        ) {
            pending.add(downloads)
            ContextCompat.startForegroundService(context, Intent(context, OrphanedDownloadDeleteService::class.java))
        }
    }

    private val downloadManager: DownloadManager by injectLazy()

    private val scope = MainScope()

    private lateinit var wakeLock: PowerManager.WakeLock

    private var job: Job? = null

    private var latestStartId = 0

    @Volatile
    private var cancelled = false

    private var lastProgressTime = 0L

    override fun onCreate() {
        super.onCreate()
        startForeground(Notifications.ID_DELETE_ORPHANED_DOWNLOADS, progressNotification(0, 0))
        wakeLock = acquireWakeLock(javaClass.name)
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        latestStartId = startId
        if (intent?.action == ACTION_CANCEL) cancelDeletion()
        if (job?.isActive != true) {
            job = scope.launch { deletePending() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancelled = true
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? = null

    private suspend fun deletePending() {
        while (true) {
            val downloads = pending.poll() ?: break
            cancelled = false
            lastProgressTime = 0L
            val deleted =
                try {
                    withContext(Dispatchers.IO) {
                        downloadManager.deleteOrphanedDownloads(
                            downloads,
                            onProgress = { done -> showProgress(done, downloads.size) },
                            isCancelled = { cancelled }
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Could not delete the orphaned downloads")
                    0
                }
            showComplete(deleted, downloads.size)
        }
        // Does nothing if it was started again in the meantime.
        stopSelf(latestStartId)
    }

    /**
     * Stops after the download being deleted now, which can take a moment, so say so already.
     */
    @Synchronized
    private fun cancelDeletion() {
        pending.clear()
        cancelled = true
        val notification =
            notification(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
                setContentTitle(getString(R.string.deleting_orphaned_downloads))
                setContentText(getString(R.string.orphaned_downloads_cancelling))
                setSmallIcon(R.drawable.ic_delete_24dp)
                setProgress(0, 0, true)
                setOngoing(true)
                setOnlyAlertOnce(true)
            }
        notificationManager.notify(Notifications.ID_DELETE_ORPHANED_DOWNLOADS, notification)
    }

    /**
     * Updates the notification, but not so often that the system starts to ignore it.
     */
    @Synchronized
    private fun showProgress(
        done: Int,
        total: Int
    ) {
        val now = System.currentTimeMillis()
        if (cancelled || now - lastProgressTime < PROGRESS_INTERVAL_MS) return
        lastProgressTime = now
        notificationManager.notify(Notifications.ID_DELETE_ORPHANED_DOWNLOADS, progressNotification(done, total))
    }

    /**
     * Shows how many were deleted. Every deletion gets a notification of its own, which stays until
     * it's dismissed.
     */
    private fun showComplete(
        deleted: Int,
        total: Int
    ) {
        val notification =
            notification(Notifications.CHANNEL_DOWNLOADER_COMPLETE) {
                setContentTitle(getString(R.string.orphaned_downloads_deleted, deleted, total))
                setSmallIcon(R.drawable.ic_delete_24dp)
                setShowWhen(true)
            }
        // The tag keeps it from replacing the one of an earlier deletion.
        val tag = System.currentTimeMillis().toString()
        notificationManager.notify(tag, Notifications.ID_DELETE_ORPHANED_DOWNLOADS_COMPLETE, notification)
    }

    /**
     * @param total the amount of downloads to delete, or 0 if it hasn't started yet.
     */
    private fun progressNotification(
        done: Int,
        total: Int
    ): Notification {
        val cancelIntent = Intent(this, OrphanedDownloadDeleteService::class.java).setAction(ACTION_CANCEL)
        return notification(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
            setContentTitle(getString(R.string.deleting_orphaned_downloads))
            setContentText(if (total > 0) "$done/$total" else getString(R.string.orphaned_downloads_reading_database))
            setSmallIcon(R.drawable.ic_delete_24dp)
            setProgress(total, done, total == 0)
            setOngoing(true)
            setOnlyAlertOnce(true)
            addAction(
                R.drawable.ic_close_24dp,
                getString(android.R.string.cancel),
                PendingIntent.getService(
                    this@OrphanedDownloadDeleteService,
                    0,
                    cancelIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        }
    }
}
