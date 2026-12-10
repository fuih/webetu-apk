package dz.mesrs.webetu.webetu_reservation.worker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dz.mesrs.webetu.webetu_reservation.R
import dz.mesrs.webetu.webetu_reservation.ui.LoginActivity
import dz.mesrs.webetu.webetu_reservation.ui.MainActivity
import kotlin.math.abs

class NotificationHelper(private val context: Context) : NotificationDispatcher {

    init {
        createChannels()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val summaryChannel = NotificationChannel(
                CHANNEL_SUMMARY,
                "Réservations automatiques",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Confirmations et vérifications des repas réservés en arrière-plan"
            }
            val alertChannel = NotificationChannel(
                CHANNEL_ALERTS,
                "Alertes compte et 2FA",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alertes lorsqu'un compte nécessite une reconnexion ou un code 2FA"
            }
            nm.createNotificationChannel(summaryChannel)
            nm.createNotificationChannel(alertChannel)
        }
    }

    private fun canPostNotifications(): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    override fun notifySuccessSummary(title: String, body: String) {
        if (!canPostNotifications()) return
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            1001,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, CHANNEL_SUMMARY)
            .setSmallIcon(R.drawable.ic_notif_resto)
            .setContentTitle(title)
            .setContentText(body.lines().firstOrNull().orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        NotificationManagerCompat.from(context).notify(NOTIF_ID_SUMMARY, notif)
    }

    override fun notifyAccountAlert(accountId: String, title: String, body: String, isMfa: Boolean) {
        if (!canPostNotifications()) return
        val intent = Intent(context, LoginActivity::class.java).apply {
            putExtra(LoginActivity.EXTRA_ADD_ACCOUNT, true)
            putExtra(LoginActivity.EXTRA_PREFILL_USERNAME, accountId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val requestCode = 2000 + abs(accountId.hashCode() % 10000)
        val pi = PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_resto)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        NotificationManagerCompat.from(context).notify(requestCode, notif)
    }

    fun notifyTestBackground() {
        if (!canPostNotifications()) return
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            1002,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_SUMMARY)
            .setSmallIcon(R.drawable.ic_notif_resto)
            .setContentTitle("WebEtu Resto — Test arrière-plan")
            .setContentText("Les notifications et le service en arrière-plan fonctionnent correctement.")
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        NotificationManagerCompat.from(context).notify(NOTIF_ID_TEST, notif)
    }

    companion object {
        const val CHANNEL_SUMMARY = "webetu_resto_reservations"
        const val CHANNEL_ALERTS = "webetu_resto_alerts"
        private const val NOTIF_ID_SUMMARY = 1001
        private const val NOTIF_ID_TEST = 1002
    }
}
