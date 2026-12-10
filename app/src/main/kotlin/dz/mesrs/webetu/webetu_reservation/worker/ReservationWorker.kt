package dz.mesrs.webetu.webetu_reservation.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dz.mesrs.webetu.webetu_reservation.data.AccountStore
import dz.mesrs.webetu.webetu_reservation.network.WebetuApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ReservationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val store = AccountStore.create(applicationContext)
            store.migrateFromFlutterIfNeeded()
            val notifHelper = NotificationHelper(applicationContext)
            val engine = ReservationEngine(
                accountStore = store,
                clientFactory = { WebetuApiClient() },
                notifications = notifHelper
            )
            val report = engine.runAllAccounts(isBackground = true)

            val transientFailureOnly = report.overallStatus == "error" &&
                report.outcomes.isNotEmpty() &&
                report.outcomes.none { it.needsReauth }

            if (transientFailureOnly && runAttemptCount < 3) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (_: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }
}
