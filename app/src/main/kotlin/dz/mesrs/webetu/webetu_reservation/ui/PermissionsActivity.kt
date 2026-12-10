package dz.mesrs.webetu.webetu_reservation.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import dz.mesrs.webetu.webetu_reservation.R
import dz.mesrs.webetu.webetu_reservation.data.AccountStore
import dz.mesrs.webetu.webetu_reservation.util.DeviceHelper

class PermissionsActivity : AppCompatActivity() {

    private lateinit var store: AccountStore

    private lateinit var tvBadgeNotif: TextView
    private lateinit var btnGrantNotif: MaterialButton
    private lateinit var tvBadgeBattery: TextView
    private lateinit var btnGrantBattery: MaterialButton
    private lateinit var cardOemAutostart: LinearLayout
    private lateinit var tvOemTitle: TextView
    private lateinit var tvBadgeAutostart: TextView
    private lateinit var btnOpenAutostart: MaterialButton
    private lateinit var btnConfirmAutostart: MaterialButton
    private lateinit var btnContinuePermissions: MaterialButton

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            DeviceHelper.openNotificationSettings(this)
        }
        refreshUiState()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_permissions)

        store = AccountStore.create(applicationContext)

        tvBadgeNotif = findViewById(R.id.tvBadgeNotif)
        btnGrantNotif = findViewById(R.id.btnGrantNotif)
        tvBadgeBattery = findViewById(R.id.tvBadgeBattery)
        btnGrantBattery = findViewById(R.id.btnGrantBattery)
        cardOemAutostart = findViewById(R.id.cardOemAutostart)
        tvOemTitle = findViewById(R.id.tvOemTitle)
        tvBadgeAutostart = findViewById(R.id.tvBadgeAutostart)
        btnOpenAutostart = findViewById(R.id.btnOpenAutostart)
        btnConfirmAutostart = findViewById(R.id.btnConfirmAutostart)
        btnContinuePermissions = findViewById(R.id.btnContinuePermissions)

        btnGrantNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                DeviceHelper.openNotificationSettings(this)
            }
        }

        btnGrantBattery.setOnClickListener {
            DeviceHelper.requestIgnoreBatteryOptimizations(this)
        }

        if (DeviceHelper.isRestrictedOem()) {
            cardOemAutostart.visibility = View.VISIBLE
            tvOemTitle.text = "3. Démarrage automatique (${DeviceHelper.oemBrandLabel()})"
            btnOpenAutostart.setOnClickListener {
                DeviceHelper.openAutoStartSettings(this)
            }
            btnConfirmAutostart.setOnClickListener {
                store.setOemAutoStartConfirmed(true)
                refreshUiState()
            }
        }

        btnContinuePermissions.setOnClickListener {
            if (DeviceHelper.areMandatoryPermissionsGranted(this, store)) {
                startActivity(Intent(this, MainActivity::class.java))
                finish()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUiState()
    }

    private fun refreshUiState() {
        val notifOk = DeviceHelper.isNotificationGranted(this)
        styleBadge(tvBadgeNotif, notifOk, "Accordée ✓", "Requise")
        btnGrantNotif.isEnabled = !notifOk

        val batteryOk = DeviceHelper.isBatteryOptimizationIgnored(this)
        styleBadge(tvBadgeBattery, batteryOk, "Accordée ✓", "Requise")
        btnGrantBattery.isEnabled = !batteryOk

        if (DeviceHelper.isRestrictedOem()) {
            val oemOk = store.isOemAutoStartConfirmed()
            styleBadge(tvBadgeAutostart, oemOk, "Confirmée ✓", "À confirmer")
            btnConfirmAutostart.isEnabled = !oemOk
        }

        val allGranted = DeviceHelper.areMandatoryPermissionsGranted(this, store)
        btnContinuePermissions.isEnabled = allGranted
    }

    private fun styleBadge(tv: TextView, granted: Boolean, okText: String, missingText: String) {
        if (granted) {
            tv.text = okText
            tv.setBackgroundResource(R.drawable.bg_pill_badge_success)
            tv.setTextColor(ContextCompat.getColor(this, R.color.success_text))
        } else {
            tv.text = missingText
            tv.setBackgroundResource(R.drawable.bg_pill_badge_warning)
            tv.setTextColor(ContextCompat.getColor(this, R.color.warning_text))
        }
    }
}
