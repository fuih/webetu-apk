package dz.mesrs.webetu.webetu_reservation.ui

import android.Manifest
import android.content.Intent
import android.content.res.ColorStateList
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

    private lateinit var tvPermProgressPill: TextView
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
    private lateinit var btnRefreshPermissions: MaterialButton

    private var openedAutoStartSettings = false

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

        tvPermProgressPill = findViewById(R.id.tvPermProgressPill)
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
        btnRefreshPermissions = findViewById(R.id.btnRefreshPermissions)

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
            tvOemTitle.text = "Démarrage automatique (${DeviceHelper.oemBrandLabel()})"
            btnOpenAutostart.setOnClickListener {
                openedAutoStartSettings = true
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

        btnRefreshPermissions.setOnClickListener { refreshUiState() }
    }

    override fun onResume() {
        super.onResume()
        if (openedAutoStartSettings && !store.isOemAutoStartConfirmed()) {
            store.setOemAutoStartConfirmed(true)
            openedAutoStartSettings = false
        }
        refreshUiState()
    }

    private fun refreshUiState() {
        val notifOk = DeviceHelper.isNotificationGranted(this)
        styleBadge(tvBadgeNotif, notifOk, "Accordée ✓", "Requise")
        btnGrantNotif.isEnabled = !notifOk

        val batteryOk = DeviceHelper.isBatteryOptimizationIgnored(this)
        styleBadge(tvBadgeBattery, batteryOk, "Accordée ✓", "Requise")
        btnGrantBattery.isEnabled = !batteryOk

        val restricted = DeviceHelper.isRestrictedOem()
        val oemOk = !restricted || store.isOemAutoStartConfirmed()
        if (restricted) {
            styleBadge(tvBadgeAutostart, oemOk, "Configuré ✓", "À confirmer")
            btnConfirmAutostart.isEnabled = !oemOk
        }

        val total = if (restricted) 3 else 2
        val granted = (if (notifOk) 1 else 0) + (if (batteryOk) 1 else 0) + (if (restricted && oemOk) 1 else 0)
        val allGranted = DeviceHelper.areMandatoryPermissionsGranted(this, store)

        if (allGranted) {
            tvPermProgressPill.text = "✓ Toutes les autorisations sont actives ($granted/$total)"
            tvPermProgressPill.setBackgroundResource(R.drawable.bg_pill_badge_success)
            tvPermProgressPill.setTextColor(ContextCompat.getColor(this, R.color.success_text))
            btnContinuePermissions.isEnabled = true
            btnContinuePermissions.text = "Continuer vers WebEtu Resto"
            btnContinuePermissions.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
            btnContinuePermissions.setTextColor(ContextCompat.getColor(this, R.color.surface))
        } else {
            tvPermProgressPill.text = "$granted / $total autorisations accordées"
            tvPermProgressPill.setBackgroundResource(R.drawable.bg_pill_mint)
            tvPermProgressPill.setTextColor(ContextCompat.getColor(this, R.color.primary_dark))
            btnContinuePermissions.isEnabled = false
            btnContinuePermissions.text = "Accordez les autorisations pour continuer"
            btnContinuePermissions.backgroundTintList = ColorStateList.valueOf(0xFFD5DFDC.toInt())
            btnContinuePermissions.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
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
