package dz.mesrs.webetu.webetu_reservation.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dz.mesrs.webetu.webetu_reservation.R
import dz.mesrs.webetu.webetu_reservation.data.AccountStore
import dz.mesrs.webetu.webetu_reservation.util.DeviceHelper
import dz.mesrs.webetu.webetu_reservation.worker.WorkScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SplashActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)

        lifecycleScope.launch {
            val store = withContext(Dispatchers.IO) {
                AccountStore.create(applicationContext).also { s ->
                    s.migrateFromFlutterIfNeeded()
                    WorkScheduler.syncPeriodicSchedule(applicationContext, s)
                }
            }

            val activeAccount = store.getActiveAccount()
            val targetIntent = when {
                activeAccount == null -> Intent(this@SplashActivity, LoginActivity::class.java)
                !DeviceHelper.areMandatoryPermissionsGranted(this@SplashActivity, store) ->
                    Intent(this@SplashActivity, PermissionsActivity::class.java)
                else -> Intent(this@SplashActivity, MainActivity::class.java)
            }
            startActivity(targetIntent)
            finish()
        }
    }
}
