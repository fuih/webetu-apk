package dz.mesrs.webetu.webetu_reservation.worker

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dz.mesrs.webetu.webetu_reservation.data.AccountStore
import java.util.concurrent.TimeUnit

object WorkScheduler {
    private val LEGACY_FLUTTER_JOBS = listOf(
        "dz.mesrs.webetu.daily_reservation",
        "dz.mesrs.webetu.immediate_sync",
        "dz.mesrs.webetu.manual_bg_test"
    )
    const val NATIVE_PERIODIC_WORK_NAME = "dz.mesrs.webetu.native.periodic_reservation"

    fun cleanupLegacyFlutterJobsIfNeeded(context: Context, accountStore: AccountStore) {
        if (accountStore.isLegacyWmCleaned()) return
        val wm = WorkManager.getInstance(context.applicationContext)
        for (legacyName in LEGACY_FLUTTER_JOBS) {
            wm.cancelUniqueWork(legacyName)
        }
        accountStore.setLegacyWmCleaned(true)
    }

    fun syncPeriodicSchedule(context: Context, accountStore: AccountStore) {
        val wm = WorkManager.getInstance(context.applicationContext)
        cleanupLegacyFlutterJobsIfNeeded(context, accountStore)

        val enabled = accountStore.getAutoReserveEnabledAccounts()
        if (enabled.isNotEmpty()) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<ReservationWorker>(4, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .build()

            wm.enqueueUniquePeriodicWork(
                NATIVE_PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        } else {
            wm.cancelUniqueWork(NATIVE_PERIODIC_WORK_NAME)
        }
    }

    fun isPeriodicWorkScheduled(context: Context): Boolean {
        return try {
            val infos = WorkManager.getInstance(context.applicationContext)
                .getWorkInfosForUniqueWork(NATIVE_PERIODIC_WORK_NAME)
                .get()
            infos.any {
                it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING
            }
        } catch (_: Exception) {
            false
        }
    }
}
