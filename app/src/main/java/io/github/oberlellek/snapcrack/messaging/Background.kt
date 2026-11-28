package io.github.oberlellek.snapcrack.messaging

import android.app.Activity
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.oberlellek.snapcrack.SnapcrackApp
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import java.util.concurrent.TimeUnit

/** Fetches the inbox in the background (after a push, or periodically as a fallback). */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val messenger = SnapcrackApp.messenger(applicationContext)
        val result = messenger.sync()
        Push.recordBackgroundSync(
            applicationContext,
            result.fold({ "$it neu" }, { "Fehler: ${messenger.describe(it)}" }),
        )
        return if (result.isSuccess) Result.success() else Result.retry()
    }

    // Only used on Android 10/11, where expedited work runs as a foreground service.
    override suspend fun getForegroundInfo(): ForegroundInfo =
        ForegroundInfo(Notifier.SYNC_NOTIFICATION_ID, Notifier.syncNotification(applicationContext))

    companion object {
        private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun runNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(network)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("sync-now", ExistingWorkPolicy.REPLACE, request)
        }

        /** Without a push distributor this is how new snaps arrive while the app is closed. */
        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(30, TimeUnit.MINUTES)
                .setConstraints(network)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork("sync-periodic", ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork("sync-periodic")
            WorkManager.getInstance(context).cancelUniqueWork("sync-now")
        }
    }
}

/**
 * Receives UnifiedPush events from the distributor app (e.g. ntfy). A push only means "there is
 * something new"; the app then fetches and decrypts it itself.
 */
class SnapcrackPushService : PushService() {
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        Push.setStatus(this, Push.STATUS_ACTIVE)
        Push.setEndpoint(this, endpoint.url)
        SnapcrackApp.messenger(this).pushEndpointChanged()
    }

    override fun onMessage(message: PushMessage, instance: String) {
        Push.recordWakeUp(this)
        SyncWorker.runNow(this)
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        Log.w("Push", "Registration failed: $reason")
        Push.setStatus(this, Push.STATUS_FAILED)
    }

    override fun onUnregistered(instance: String) {
        Push.setStatus(this, Push.STATUS_OFF)
        Push.setEndpoint(this, "")
        SnapcrackApp.messenger(this).pushEndpointChanged()
    }
}

/** Small helper around the UnifiedPush connector. */
object Push {
    const val STATUS_OFF = "off"
    const val STATUS_ACTIVE = "active"
    const val STATUS_FAILED = "failed"
    const val STATUS_NO_DISTRIBUTOR = "none"

    private fun prefs(context: Context) = context.getSharedPreferences("push", Context.MODE_PRIVATE)

    fun status(context: Context): String = prefs(context).getString("status", STATUS_OFF) ?: STATUS_OFF

    fun setStatus(context: Context, status: String) = prefs(context).edit { putString("status", status) }

    fun endpoint(context: Context): String = prefs(context).getString("endpoint", "") ?: ""

    // Diagnostics shown in the settings: did a wake-up arrive, and what did the sync do?
    fun recordWakeUp(context: Context) = prefs(context).edit { putLong("last_wakeup", System.currentTimeMillis()) }

    fun recordBackgroundSync(context: Context, outcome: String) = prefs(context).edit {
        putLong("last_bg_sync", System.currentTimeMillis())
        putString("last_bg_sync_outcome", outcome)
    }

    fun lastWakeUp(context: Context): Long = prefs(context).getLong("last_wakeup", 0)
    fun lastBackgroundSync(context: Context): Pair<Long, String> =
        prefs(context).getLong("last_bg_sync", 0) to (prefs(context).getString("last_bg_sync_outcome", "") ?: "")

    fun setEndpoint(context: Context, endpoint: String) = prefs(context).edit { putString("endpoint", endpoint) }

    fun distributors(context: Context): List<String> = UnifiedPush.getDistributors(context)

    fun currentDistributor(context: Context): String? = UnifiedPush.getAckDistributor(context)

    /** Uses the saved or the system's default distributor; may show a picker if several exist. */
    fun setUp(activity: Activity, onResult: (Boolean) -> Unit = {}) {
        if (UnifiedPush.getDistributors(activity).isEmpty()) {
            setStatus(activity, STATUS_NO_DISTRIBUTOR)
            onResult(false)
            return
        }
        UnifiedPush.tryUseCurrentOrDefaultDistributor(activity) { success ->
            if (success) {
                UnifiedPush.register(activity, messageForDistributor = "Snapcrack")
            } else {
                setStatus(activity, STATUS_FAILED)
            }
            onResult(success)
        }
    }

    fun disable(context: Context) {
        runCatching { UnifiedPush.unregister(context) }
        setStatus(context, STATUS_OFF)
        setEndpoint(context, "")
    }

    /** Name of an app package for the UI, e.g. "io.heckel.ntfy" -> "ntfy". */
    fun label(context: Context, packageName: String): String =
        runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= 33) {
                pm.getApplicationInfo(packageName, android.content.pm.PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            pm.getApplicationLabel(info).toString()
        }.getOrDefault(packageName)
}
