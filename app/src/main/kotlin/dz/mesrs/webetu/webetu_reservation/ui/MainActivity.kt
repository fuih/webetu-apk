package dz.mesrs.webetu.webetu_reservation.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import dz.mesrs.webetu.webetu_reservation.BuildConfig
import dz.mesrs.webetu.webetu_reservation.R
import dz.mesrs.webetu.webetu_reservation.data.AccountStore
import dz.mesrs.webetu.webetu_reservation.data.MealTypes
import dz.mesrs.webetu.webetu_reservation.data.Reservation
import dz.mesrs.webetu.webetu_reservation.data.Restaurant
import dz.mesrs.webetu.webetu_reservation.data.StoredAccount
import dz.mesrs.webetu.webetu_reservation.network.TokenExpiredException
import dz.mesrs.webetu.webetu_reservation.network.WebetuApiClient
import dz.mesrs.webetu.webetu_reservation.update.AppUpdater
import dz.mesrs.webetu.webetu_reservation.update.ReleaseInfo
import dz.mesrs.webetu.webetu_reservation.util.DeviceHelper
import dz.mesrs.webetu.webetu_reservation.worker.NotificationHelper
import dz.mesrs.webetu.webetu_reservation.worker.ReservationEngine
import dz.mesrs.webetu.webetu_reservation.worker.WorkScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var store: AccountStore
    private var activeAccount: StoredAccount? = null

    private var currentTab = TAB_AUTO
    private var latestRelease: ReleaseInfo? = null
    private var historySyncTime = "--:--"
    private var suppressSwitchCallbacks = false

    // Draft preferences for active account
    private var draftAutoReserve = true
    private val draftMeals = linkedSetOf(MealTypes.BREAKFAST, MealTypes.LUNCH, MealTypes.DINNER)
    private val draftDays = linkedSetOf(7, 1, 2, 3, 4)
    private var draftWindowDays = 3
    private var draftDepotId = 0
    private var draftDepotName = ""

    // Header & Switcher views
    private lateinit var tvHeaderEyebrow: TextView
    private lateinit var tvHeaderTitle: TextView
    private lateinit var btnHeaderUpdate: ImageButton
    private lateinit var btnHeaderRefresh: ImageButton
    private lateinit var btnHeaderAccounts: ImageButton
    private lateinit var pillAccountSwitcher: LinearLayout
    private lateinit var tvAccountInitials: TextView
    private lateinit var tvActiveAccountName: TextView
    private lateinit var tvActiveAccountMeta: TextView
    private lateinit var tvAccountAlertDot: TextView

    // Tab Containers & Bottom Nav
    private lateinit var tabAutoContainer: View
    private lateinit var tabHistoriqueContainer: View
    private lateinit var navAuto: LinearLayout
    private lateinit var navAutoPill: FrameLayout
    private lateinit var navAutoIcon: ImageView
    private lateinit var navAutoLabel: TextView
    private lateinit var navHistorique: LinearLayout
    private lateinit var navHistoriquePill: FrameLayout
    private lateinit var navHistoriqueIcon: ImageView
    private lateinit var navHistoriqueLabel: TextView

    // Auto Tab Views
    private lateinit var cardUpdateBanner: LinearLayout
    private lateinit var tvUpdateBannerTitle: TextView
    private lateinit var tvUpdateBannerBody: TextView
    private lateinit var btnBannerUpdateNow: MaterialButton
    private lateinit var cardReauthBanner: LinearLayout
    private lateinit var tvReauthMessage: TextView
    private lateinit var btnReconnectAccount: MaterialButton
    private lateinit var switchAutoReserve: MaterialSwitch
    private lateinit var switchMealBreakfast: MaterialSwitch
    private lateinit var switchMealLunch: MaterialSwitch
    private lateinit var switchMealDinner: MaterialSwitch
    private lateinit var dayButtons: Map<Int, TextView>
    private lateinit var tvDaysSummary: TextView
    private lateinit var windowButtons: Map<Int, TextView>
    private lateinit var cardRestaurantPicker: LinearLayout
    private lateinit var tvSelectedRestaurantName: TextView
    private lateinit var tvChipWorkManager: TextView
    private lateinit var tvChipNotifications: TextView
    private lateinit var tvChipBattery: TextView
    private lateinit var tvLastCheckTime: TextView
    private lateinit var tvLastCheckMessage: TextView
    private lateinit var btnTestBackground: MaterialButton
    private lateinit var btnOpenAutoStart: MaterialButton
    private lateinit var btnSavePreferences: MaterialButton
    private lateinit var btnReserveNow: MaterialButton
    private lateinit var pbReserveNow: ProgressBar
    private lateinit var tvAppVersion: TextView
    private lateinit var tvUpdateCheckStatus: TextView
    private lateinit var btnCheckUpdates: MaterialButton

    // Historique Tab Views
    private lateinit var tvHistoryMonthCount: TextView
    private lateinit var tvHistoryLastSync: TextView
    private lateinit var pbHistoryLoading: ProgressBar
    private lateinit var tvHistoryError: TextView
    private lateinit var llHistoryGroups: LinearLayout
    private lateinit var cardHistoryEmpty: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = AccountStore.create(applicationContext)
        store.migrateFromFlutterIfNeeded()

        if (!DeviceHelper.areMandatoryPermissionsGranted(this, store)) {
            startActivity(Intent(this, PermissionsActivity::class.java))
            finish()
            return
        }

        val initialAccount = store.getActiveAccount()
        if (initialAccount == null) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }

        bindViews()
        setupListeners()
        loadAccountIntoUi(initialAccount)
        switchTab(TAB_AUTO)

        WorkScheduler.syncPeriodicSchedule(applicationContext, store)
        checkForUpdatesSilently()
        refreshHistory(silent = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (!DeviceHelper.areMandatoryPermissionsGranted(this, store)) {
            startActivity(Intent(this, PermissionsActivity::class.java))
            finish()
            return
        }
        val current = store.getActiveAccount()
        if (current == null) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        val switchedAccount = activeAccount?.id != current.id
        if (switchedAccount || activeAccount != current) {
            loadAccountIntoUi(current)
            if (switchedAccount) {
                refreshHistory(silent = true)
            }
        } else {
            updateAccountPill()
            updateResilienceCard()
        }
    }

    private fun bindViews() {
        tvHeaderEyebrow = findViewById(R.id.tvHeaderEyebrow)
        tvHeaderTitle = findViewById(R.id.tvHeaderTitle)
        btnHeaderUpdate = findViewById(R.id.btnHeaderUpdate)
        btnHeaderRefresh = findViewById(R.id.btnHeaderRefresh)
        btnHeaderAccounts = findViewById(R.id.btnHeaderAccounts)
        pillAccountSwitcher = findViewById(R.id.pillAccountSwitcher)
        tvAccountInitials = findViewById(R.id.tvAccountInitials)
        tvActiveAccountName = findViewById(R.id.tvActiveAccountName)
        tvActiveAccountMeta = findViewById(R.id.tvActiveAccountMeta)
        tvAccountAlertDot = findViewById(R.id.tvAccountAlertDot)

        tabAutoContainer = findViewById(R.id.tabAutoContainer)
        tabHistoriqueContainer = findViewById(R.id.tabHistoriqueContainer)
        navAuto = findViewById(R.id.navAuto)
        navAutoPill = findViewById(R.id.navAutoPill)
        navAutoIcon = findViewById(R.id.navAutoIcon)
        navAutoLabel = findViewById(R.id.navAutoLabel)
        navHistorique = findViewById(R.id.navHistorique)
        navHistoriquePill = findViewById(R.id.navHistoriquePill)
        navHistoriqueIcon = findViewById(R.id.navHistoriqueIcon)
        navHistoriqueLabel = findViewById(R.id.navHistoriqueLabel)

        cardUpdateBanner = findViewById(R.id.cardUpdateBanner)
        tvUpdateBannerTitle = findViewById(R.id.tvUpdateBannerTitle)
        tvUpdateBannerBody = findViewById(R.id.tvUpdateBannerBody)
        btnBannerUpdateNow = findViewById(R.id.btnBannerUpdateNow)
        cardReauthBanner = findViewById(R.id.cardReauthBanner)
        tvReauthMessage = findViewById(R.id.tvReauthMessage)
        btnReconnectAccount = findViewById(R.id.btnReconnectAccount)
        switchAutoReserve = findViewById(R.id.switchAutoReserve)
        switchMealBreakfast = findViewById(R.id.switchMealBreakfast)
        switchMealLunch = findViewById(R.id.switchMealLunch)
        switchMealDinner = findViewById(R.id.switchMealDinner)

        dayButtons = linkedMapOf(
            7 to findViewById(R.id.btnDay7),
            1 to findViewById(R.id.btnDay1),
            2 to findViewById(R.id.btnDay2),
            3 to findViewById(R.id.btnDay3),
            4 to findViewById(R.id.btnDay4),
            5 to findViewById(R.id.btnDay5),
            6 to findViewById(R.id.btnDay6)
        )
        tvDaysSummary = findViewById(R.id.tvDaysSummary)

        windowButtons = linkedMapOf(
            1 to findViewById(R.id.btnWindow1),
            2 to findViewById(R.id.btnWindow2),
            3 to findViewById(R.id.btnWindow3)
        )

        cardRestaurantPicker = findViewById(R.id.cardRestaurantPicker)
        tvSelectedRestaurantName = findViewById(R.id.tvSelectedRestaurantName)
        tvChipWorkManager = findViewById(R.id.tvChipWorkManager)
        tvChipNotifications = findViewById(R.id.tvChipNotifications)
        tvChipBattery = findViewById(R.id.tvChipBattery)
        tvLastCheckTime = findViewById(R.id.tvLastCheckTime)
        tvLastCheckMessage = findViewById(R.id.tvLastCheckMessage)
        btnTestBackground = findViewById(R.id.btnTestBackground)
        btnOpenAutoStart = findViewById(R.id.btnOpenAutoStart)
        btnSavePreferences = findViewById(R.id.btnSavePreferences)
        btnReserveNow = findViewById(R.id.btnReserveNow)
        pbReserveNow = findViewById(R.id.pbReserveNow)
        tvAppVersion = findViewById(R.id.tvAppVersion)
        tvUpdateCheckStatus = findViewById(R.id.tvUpdateCheckStatus)
        btnCheckUpdates = findViewById(R.id.btnCheckUpdates)

        tvHistoryMonthCount = findViewById(R.id.tvHistoryMonthCount)
        tvHistoryLastSync = findViewById(R.id.tvHistoryLastSync)
        pbHistoryLoading = findViewById(R.id.pbHistoryLoading)
        tvHistoryError = findViewById(R.id.tvHistoryError)
        llHistoryGroups = findViewById(R.id.llHistoryGroups)
        cardHistoryEmpty = findViewById(R.id.cardHistoryEmpty)

        tvAppVersion.text = "Version ${BuildConfig.VERSION_NAME} (Native Kotlin)"
    }

    private fun setupListeners() {
        navAuto.setOnClickListener { switchTab(TAB_AUTO) }
        navHistorique.setOnClickListener {
            switchTab(TAB_HISTORIQUE)
            refreshHistory(silent = false)
        }

        pillAccountSwitcher.setOnClickListener { showAccountsBottomSheet() }
        btnHeaderAccounts.setOnClickListener { showAccountsBottomSheet() }
        btnHeaderRefresh.setOnClickListener {
            if (currentTab == TAB_HISTORIQUE) {
                refreshHistory(silent = false)
            } else {
                loadAccountIntoUi(store.getActiveAccount() ?: return@setOnClickListener)
                refreshHistory(silent = true)
                checkForUpdatesSilently()
                showToast("Synchronisation lancée")
            }
        }
        btnHeaderUpdate.setOnClickListener { latestRelease?.let { showUpdateDialog(it) } }
        btnBannerUpdateNow.setOnClickListener { latestRelease?.let { showUpdateDialog(it) } }

        btnReconnectAccount.setOnClickListener {
            val acc = activeAccount ?: return@setOnClickListener
            openReconnectLogin(acc.username)
        }

        switchAutoReserve.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressSwitchCallbacks) {
                draftAutoReserve = isChecked
            }
        }

        switchMealBreakfast.setOnCheckedChangeListener { _, checked ->
            if (!suppressSwitchCallbacks) {
                if (checked) draftMeals.add(MealTypes.BREAKFAST) else draftMeals.remove(MealTypes.BREAKFAST)
            }
        }
        switchMealLunch.setOnCheckedChangeListener { _, checked ->
            if (!suppressSwitchCallbacks) {
                if (checked) draftMeals.add(MealTypes.LUNCH) else draftMeals.remove(MealTypes.LUNCH)
            }
        }
        switchMealDinner.setOnCheckedChangeListener { _, checked ->
            if (!suppressSwitchCallbacks) {
                if (checked) draftMeals.add(MealTypes.DINNER) else draftMeals.remove(MealTypes.DINNER)
            }
        }

        for ((isoDay, btn) in dayButtons) {
            btn.setOnClickListener {
                if (draftDays.contains(isoDay)) draftDays.remove(isoDay) else draftDays.add(isoDay)
                renderDayCircles()
            }
        }

        for ((daysVal, btn) in windowButtons) {
            btn.setOnClickListener {
                draftWindowDays = daysVal
                renderWindowChips()
            }
        }

        cardRestaurantPicker.setOnClickListener { showRestaurantsBottomSheet() }

        btnTestBackground.setOnClickListener {
            NotificationHelper(applicationContext).notifyTestBackground()
            WorkScheduler.syncPeriodicSchedule(applicationContext, store)
            updateResilienceCard()
            showToast("Notification de test envoyée !")
        }

        btnOpenAutoStart.setOnClickListener {
            DeviceHelper.openAutoStartSettings(this)
        }

        btnSavePreferences.setOnClickListener {
            val saved = persistDraftPreferences()
            if (saved != null) {
                showToast("Préférences enregistrées pour ${saved.displayName()}")
            }
        }

        btnReserveNow.setOnClickListener {
            runReserveNowForActiveAccount()
        }

        btnCheckUpdates.setOnClickListener {
            checkForUpdatesManually()
        }
    }

    private fun switchTab(tab: Int) {
        currentTab = tab
        if (tab == TAB_AUTO) {
            tvHeaderEyebrow.text = "VOTRE PILOTE AUTOMATIQUE"
            tvHeaderTitle.text = "Automatisation"
            tabAutoContainer.visibility = View.VISIBLE
            tabHistoriqueContainer.visibility = View.GONE

            navAutoPill.setBackgroundResource(R.drawable.bg_pill_mint)
            navAutoIcon.setColorFilter(ContextCompat.getColor(this, R.color.primary))
            navAutoLabel.setTextColor(ContextCompat.getColor(this, R.color.primary))
            navAutoLabel.setTypeface(null, android.graphics.Typeface.BOLD)

            navHistoriquePill.background = null
            navHistoriqueIcon.setColorFilter(ContextCompat.getColor(this, R.color.text_secondary))
            navHistoriqueLabel.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            navHistoriqueLabel.setTypeface(null, android.graphics.Typeface.NORMAL)
        } else {
            tvHeaderEyebrow.text = "VOTRE SUIVI AU QUOTIDIEN"
            tvHeaderTitle.text = "Historique"
            tabAutoContainer.visibility = View.GONE
            tabHistoriqueContainer.visibility = View.VISIBLE

            navHistoriquePill.setBackgroundResource(R.drawable.bg_pill_mint)
            navHistoriqueIcon.setColorFilter(ContextCompat.getColor(this, R.color.primary))
            navHistoriqueLabel.setTextColor(ContextCompat.getColor(this, R.color.primary))
            navHistoriqueLabel.setTypeface(null, android.graphics.Typeface.BOLD)

            navAutoPill.background = null
            navAutoIcon.setColorFilter(ContextCompat.getColor(this, R.color.text_secondary))
            navAutoLabel.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            navAutoLabel.setTypeface(null, android.graphics.Typeface.NORMAL)
        }
    }

    private fun loadAccountIntoUi(account: StoredAccount) {
        activeAccount = account
        draftAutoReserve = account.bgAutoReserve
        draftMeals.clear()
        draftMeals.addAll(account.defaultMeals.ifEmpty { MealTypes.ALL })
        draftDays.clear()
        draftDays.addAll(account.activeDays)
        draftWindowDays = account.autoWindowDays.coerceIn(1, 7)
        draftDepotId = account.defaultDepotId
        draftDepotName = account.defaultDepotName

        suppressSwitchCallbacks = true
        switchAutoReserve.isChecked = draftAutoReserve
        switchMealBreakfast.isChecked = draftMeals.contains(MealTypes.BREAKFAST)
        switchMealLunch.isChecked = draftMeals.contains(MealTypes.LUNCH)
        switchMealDinner.isChecked = draftMeals.contains(MealTypes.DINNER)
        suppressSwitchCallbacks = false

        tvSelectedRestaurantName.text = draftDepotName.ifBlank {
            if (draftDepotId > 0) "Restaurant #$draftDepotId"
            else "Sélection automatique au prochain cycle"
        }

        if (account.needsReauth) {
            cardReauthBanner.visibility = View.VISIBLE
            tvReauthMessage.text = account.lastBgRunMessage.ifBlank {
                "Ce compte nécessite une reconnexion (session ou 2FA expirée)."
            }
        } else {
            cardReauthBanner.visibility = View.GONE
        }

        renderDayCircles()
        renderWindowChips()
        updateAccountPill()
        updateResilienceCard()
    }

    private fun updateAccountPill() {
        val acc = activeAccount ?: return
        val allAccounts = store.getAccounts()
        val display = acc.displayName()
        val words = display.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val initials = when {
            words.size >= 2 -> "${words[0].first()}${words[1].first()}".uppercase()
            display.length >= 2 -> display.take(2).uppercase()
            else -> display.take(1).uppercase().ifEmpty { "E" }
        }
        tvAccountInitials.text = initials
        tvActiveAccountName.text = display
        val autoLabel = if (acc.bgAutoReserve) "Auto actif" else "Auto en pause"
        tvActiveAccountMeta.text = "${acc.username} • ${allAccounts.size} compte(s) • $autoLabel"

        val anyNeedsReauth = allAccounts.any { it.needsReauth }
        tvAccountAlertDot.visibility = if (anyNeedsReauth) View.VISIBLE else View.GONE
    }

    private fun renderDayCircles() {
        for ((isoDay, tv) in dayButtons) {
            val selected = draftDays.contains(isoDay)
            if (selected) {
                tv.setBackgroundResource(R.drawable.bg_circle_day_selected)
                tv.setTextColor(ContextCompat.getColor(this, R.color.surface))
            } else {
                tv.setBackgroundResource(R.drawable.bg_circle_day_unselected)
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }
        tvDaysSummary.text = when {
            draftDays.isEmpty() -> "Aucun jour sélectionné (0j/7)"
            draftDays.size == 7 -> "Tous les jours de la semaine (7j/7)"
            draftDays.containsAll(listOf(7, 1, 2, 3, 4)) && draftDays.size == 5 ->
                "Dimanche à Jeudi (5j/7)"
            else -> "${draftDays.size} jour(s) actif(s) / 7"
        }
    }

    private fun renderWindowChips() {
        for ((daysVal, tv) in windowButtons) {
            val selected = draftWindowDays == daysVal
            if (selected) {
                tv.setBackgroundResource(R.drawable.bg_pill_mint)
                tv.setTextColor(ContextCompat.getColor(this, R.color.primary_dark))
            } else {
                tv.setBackgroundResource(R.drawable.bg_card_surface)
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }
    }

    private fun updateResilienceCard() {
        val acc = activeAccount ?: return
        val enabledFallback = store.getAutoReserveEnabledAccounts().isNotEmpty()
        styleChip(tvChipWorkManager, enabledFallback, "Planificateur actif ✓", "Planificateur inactif")
        lifecycleScope.launch {
            val scheduled = withContext(Dispatchers.IO) {
                WorkScheduler.isPeriodicWorkScheduled(applicationContext) || enabledFallback
            }
            if (!isFinishing && !isDestroyed) {
                styleChip(tvChipWorkManager, scheduled, "Planificateur actif ✓", "Planificateur inactif")
            }
        }
        styleChip(tvChipNotifications, DeviceHelper.isNotificationGranted(this), "Notifications ✓", "Notifications !")
        styleChip(tvChipBattery, DeviceHelper.isBatteryOptimizationIgnored(this), "Batterie libre ✓", "Batterie restreinte")

        val timeStr = acc.lastBgRunTime.ifBlank { store.getGlobalLastBgRunTime() }.ifBlank { "Aucune" }
        val msgStr = acc.lastBgRunMessage.ifBlank { store.getGlobalLastBgRunMessage() }
            .ifBlank { "En attente du prochain cycle automatique." }
        val statusStr = acc.lastBgRunStatus.ifBlank { store.getGlobalLastBgRunStatus() }

        tvLastCheckTime.text = "Dernière vérification : $timeStr"
        tvLastCheckMessage.text = msgStr
        val colorRes = when (statusStr) {
            "error" -> R.color.error_text
            "partial" -> R.color.warning_text
            "success" -> R.color.success_text
            else -> R.color.text_secondary
        }
        tvLastCheckMessage.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    private fun styleChip(tv: TextView, ok: Boolean, okText: String, failText: String) {
        if (ok) {
            tv.text = okText
            tv.setBackgroundResource(R.drawable.bg_pill_badge_success)
            tv.setTextColor(ContextCompat.getColor(this, R.color.success_text))
        } else {
            tv.text = failText
            tv.setBackgroundResource(R.drawable.bg_pill_badge_warning)
            tv.setTextColor(ContextCompat.getColor(this, R.color.warning_text))
        }
    }

    private fun persistDraftPreferences(): StoredAccount? {
        val current = activeAccount ?: return null
        if (draftMeals.isEmpty()) {
            showToast("Sélectionnez au moins un repas.")
            return null
        }
        val updated = store.updateReservationPrefs(
            id = current.id,
            defaultDepotId = draftDepotId,
            defaultDepotName = draftDepotName,
            defaultMeals = draftMeals.toList(),
            activeDays = draftDays.toList(),
            autoWindowDays = draftWindowDays,
            bgAutoReserve = draftAutoReserve
        ) ?: return null

        activeAccount = updated
        WorkScheduler.syncPeriodicSchedule(applicationContext, store)
        updateAccountPill()
        updateResilienceCard()
        return updated
    }

    private fun runReserveNowForActiveAccount() {
        val acc = persistDraftPreferences() ?: return
        btnReserveNow.isEnabled = false
        pbReserveNow.visibility = View.VISIBLE

        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                ReservationEngine(store, { WebetuApiClient() }, NotificationHelper(applicationContext))
                    .runForAccount(acc, isBackground = false)
            }

            btnReserveNow.isEnabled = true
            pbReserveNow.visibility = View.GONE

            store.getAccount(acc.id)?.let { loadAccountIntoUi(it) }
            refreshHistory(silent = true)

            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(
                    when (outcome.status) {
                        "success" -> "Réservation vérifiée"
                        "partial" -> "Réservation partielle"
                        else -> "Échec de réservation"
                    }
                )
                .setMessage(outcome.message)
                .setPositiveButton("OK", null)
                .apply {
                    if (outcome.needsReauth) {
                        setNeutralButton("Reconnecter") { _, _ ->
                            openReconnectLogin(acc.username)
                        }
                    }
                }
                .show()
        }
    }

    private fun refreshHistory(silent: Boolean) {
        val acc = activeAccount ?: return
        if (!silent) {
            pbHistoryLoading.visibility = View.VISIBLE
        }
        tvHistoryError.visibility = View.GONE

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val pair = ReservationEngine(store, { WebetuApiClient() })
                        .fetchHistoryWithRecovery(acc)
                    Result.success(pair.first)
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            }

            pbHistoryLoading.visibility = View.GONE
            store.getAccount(acc.id)?.let {
                activeAccount = it
                updateAccountPill()
            }

            result.onSuccess { list ->
                historySyncTime = SimpleDateFormat("HH:mm", Locale.US).format(Date())
                tvHistoryLastSync.text = historySyncTime
                renderHistoryList(list)
            }.onFailure { err ->
                tvHistoryError.text = when (err) {
                    is TokenExpiredException -> "Session expirée — veuillez reconnecter ce compte."
                    else -> err.message ?: "Impossible de charger l'historique ONOU."
                }
                tvHistoryError.visibility = View.VISIBLE
            }
        }
    }

    private fun renderHistoryList(reservations: List<Reservation>) {
        val monthPrefix = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())
        val monthCount = reservations.count { it.dateReserve.startsWith(monthPrefix) }
        tvHistoryMonthCount.text = monthCount.toString()

        llHistoryGroups.removeAllViews()
        if (reservations.isEmpty()) {
            cardHistoryEmpty.visibility = View.VISIBLE
            return
        }
        cardHistoryEmpty.visibility = View.GONE

        val grouped = reservations.groupBy { it.dateReserve }
            .toSortedMap(compareByDescending { it })

        val inputFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val frenchFmt = SimpleDateFormat("EEEE d MMMM", Locale.FRENCH)

        for ((dateStr, items) in grouped) {
            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(4, 18, 4, 8)
            }
            val prettyDate = try {
                val parsed = inputFmt.parse(dateStr)
                if (parsed != null) frenchFmt.format(parsed) else dateStr
            } catch (_: Exception) {
                dateStr
            }

            val tvDateLeft = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = prettyDate
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val tvDateRight = TextView(this).apply {
                text = dateStr
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                textSize = 12f
            }
            headerRow.addView(tvDateLeft)
            headerRow.addView(tvDateRight)
            llHistoryGroups.addView(headerRow)

            val groupCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card_surface)
                setPadding(16, 12, 16, 12)
            }

            val sortedItems = items.sortedBy { it.menuType }
            sortedItems.forEachIndexed { idx, res ->
                val row = buildReservationRow(res)
                groupCard.addView(row)
                if (idx < sortedItems.size - 1) {
                    val divider = View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            dp(1)
                        ).apply { setMargins(0, dp(10), 0, dp(10)) }
                        setBackgroundColor(ContextCompat.getColor(context, R.color.border))
                    }
                    groupCard.addView(divider)
                }
            }
            llHistoryGroups.addView(groupCard)
        }
    }

    private fun buildReservationRow(res: Reservation): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }

        val barColor = when (res.menuType) {
            MealTypes.BREAKFAST -> R.color.meal_breakfast
            MealTypes.LUNCH -> R.color.meal_lunch
            else -> R.color.meal_dinner
        }
        val colorBar = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(4), dp(36)).apply {
                setMargins(0, 0, dp(12), 0)
            }
            setBackgroundColor(ContextCompat.getColor(context, barColor))
        }
        row.addView(colorBar)

        val infoCol = LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            orientation = LinearLayout.VERTICAL
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val tvFr = TextView(this).apply {
            text = res.mealTypeFr
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val tvAr = TextView(this).apply {
            setPadding(dp(8), 0, 0, 0)
            text = res.mealTypeAr
            setTextColor(ContextCompat.getColor(context, barColor))
            textSize = 13f
        }
        titleRow.addView(tvFr)
        titleRow.addView(tvAr)

        val tvDepot = TextView(this).apply {
            text = res.depotFr.ifBlank { res.depotAr }.ifBlank { draftDepotName.ifBlank { "Restaurant universitaire" } }
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            textSize = 12f
        }
        infoCol.addView(titleRow)
        infoCol.addView(tvDepot)
        row.addView(infoCol)

        val tvBadge = TextView(this).apply {
            setBackgroundResource(R.drawable.bg_pill_badge_success)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            text = "✓ Réservé"
            setTextColor(ContextCompat.getColor(context, R.color.success_text))
            textSize = 11f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        row.addView(tvBadge)

        if (res.canDelete) {
            val btnDelete = ImageButton(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                    setMargins(dp(4), 0, 0, 0)
                }
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                setImageResource(R.drawable.ic_delete)
                setColorFilter(ContextCompat.getColor(context, R.color.text_secondary))
                contentDescription = "Annuler cette réservation"
                setOnClickListener { confirmCancelReservation(res) }
            }
            row.addView(btnDelete)
        }

        return row
    }

    private fun confirmCancelReservation(res: Reservation) {
        val acc = activeAccount ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle("Annuler la réservation ?")
            .setMessage("Voulez-vous annuler ${res.mealTypeFr} du ${res.dateReserve} ?")
            .setNegativeButton("Non", null)
            .setPositiveButton("Oui, annuler") { _, _ ->
                pbHistoryLoading.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        runCatching {
                            ReservationEngine(store, { WebetuApiClient() })
                                .cancelWithRecovery(acc, res.id)
                        }.getOrDefault(false)
                    }
                    showToast(if (ok) "Réservation annulée." else "Impossible d'annuler ce repas.")
                    refreshHistory(silent = false)
                }
            }
            .show()
    }

    private fun showAccountsBottomSheet() {
        val sheet = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_accounts, null)
        val llAccountsList = view.findViewById<LinearLayout>(R.id.llAccountsList)
        val btnAddAnotherAccount = view.findViewById<MaterialButton>(R.id.btnAddAnotherAccount)

        val accounts = store.getAccounts()
        val currentActiveId = activeAccount?.id

        for (acc in accounts) {
            val row = LayoutInflater.from(this).inflate(R.layout.item_account_row, llAccountsList, false)
            val tvName = row.findViewById<TextView>(R.id.tvRowAccountName)
            val tvActiveBadge = row.findViewById<TextView>(R.id.tvRowActiveBadge)
            val tvSub = row.findViewById<TextView>(R.id.tvRowAccountSub)
            val tvStatus = row.findViewById<TextView>(R.id.tvRowAccountStatus)
            val btnReconnect = row.findViewById<MaterialButton>(R.id.btnRowReconnect)
            val btnDelete = row.findViewById<ImageButton>(R.id.btnRowDeleteAccount)

            tvName.text = acc.displayName()
            tvActiveBadge.visibility = if (acc.id == currentActiveId) View.VISIBLE else View.GONE
            val restoLabel = acc.defaultDepotName.ifBlank { "Restaurant auto" }
            tvSub.text = "${acc.username} • $restoLabel"

            when {
                acc.needsReauth -> {
                    tvStatus.text = "Reconnexion / 2FA requise"
                    tvStatus.setBackgroundResource(R.drawable.bg_card_error)
                    tvStatus.setTextColor(ContextCompat.getColor(this, R.color.error_text))
                    btnReconnect.visibility = View.VISIBLE
                }
                acc.bgAutoReserve -> {
                    tvStatus.text = "Réservation auto activée ✓"
                    tvStatus.setBackgroundResource(R.drawable.bg_pill_badge_success)
                    tvStatus.setTextColor(ContextCompat.getColor(this, R.color.success_text))
                }
                else -> {
                    tvStatus.text = "Réservation auto en pause"
                    tvStatus.setBackgroundResource(R.drawable.bg_pill_badge_warning)
                    tvStatus.setTextColor(ContextCompat.getColor(this, R.color.warning_text))
                }
            }

            row.setOnClickListener {
                store.setActiveAccount(acc.id)
                sheet.dismiss()
                loadAccountIntoUi(acc)
                refreshHistory(silent = false)
            }

            btnReconnect.setOnClickListener {
                sheet.dismiss()
                openReconnectLogin(acc.username)
            }

            btnDelete.setOnClickListener {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Supprimer le compte ?")
                    .setMessage("Retirer ${acc.displayName()} (${acc.username}) de cet appareil ?")
                    .setNegativeButton("Annuler", null)
                    .setPositiveButton("Supprimer") { _, _ ->
                        store.removeAccount(acc.id)
                        WorkScheduler.syncPeriodicSchedule(applicationContext, store)
                        sheet.dismiss()
                        val remaining = store.getActiveAccount()
                        if (remaining == null) {
                            startActivity(Intent(this, LoginActivity::class.java))
                            finish()
                        } else {
                            loadAccountIntoUi(remaining)
                            refreshHistory(silent = false)
                        }
                    }
                    .show()
            }

            llAccountsList.addView(row)
        }

        btnAddAnotherAccount.setOnClickListener {
            sheet.dismiss()
            startActivity(
                Intent(this, LoginActivity::class.java).apply {
                    putExtra(LoginActivity.EXTRA_ADD_ACCOUNT, true)
                }
            )
        }

        sheet.setContentView(view)
        sheet.show()
    }

    private fun showRestaurantsBottomSheet() {
        val acc = activeAccount ?: return
        val sheet = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_restaurants, null)
        val etSearch = view.findViewById<TextInputEditText>(R.id.etSearchRestaurant)
        val pb = view.findViewById<ProgressBar>(R.id.pbRestaurants)
        val tvErr = view.findViewById<TextView>(R.id.tvRestaurantsError)
        val rv = view.findViewById<RecyclerView>(R.id.rvRestaurants)
        rv.layoutManager = LinearLayoutManager(this)

        var allRestaurants: List<Restaurant> = emptyList()
        val adapter = RestaurantAdapter(
            selectedId = draftDepotId,
            onSelect = { chosen ->
                draftDepotId = chosen.id
                draftDepotName = chosen.primaryTitle()
                tvSelectedRestaurantName.text = draftDepotName
                persistDraftPreferences()
                sheet.dismiss()
            }
        )
        rv.adapter = adapter

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString().orEmpty()
                adapter.submitList(allRestaurants.filter { it.matchesQuery(query) })
            }
        })

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val depots = ReservationEngine(store, { WebetuApiClient() })
                        .fetchRestaurantsWithRecovery(acc)
                    Result.success(depots)
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            }
            pb.visibility = View.GONE
            result.onSuccess { list ->
                allRestaurants = list
                adapter.submitList(list)
                if (list.isEmpty()) {
                    tvErr.text = "Aucun restaurant rattaché trouvé."
                    tvErr.visibility = View.VISIBLE
                }
            }.onFailure { err ->
                tvErr.text = err.message ?: "Impossible de charger la liste des restaurants."
                tvErr.visibility = View.VISIBLE
            }
        }

        sheet.setContentView(view)
        sheet.show()
    }

    private fun openReconnectLogin(username: String) {
        startActivity(
            Intent(this, LoginActivity::class.java).apply {
                putExtra(LoginActivity.EXTRA_ADD_ACCOUNT, true)
                putExtra(LoginActivity.EXTRA_PREFILL_USERNAME, username)
            }
        )
    }

    private fun checkForUpdatesSilently() {
        lifecycleScope.launch {
            val release = withContext(Dispatchers.IO) {
                runCatching { AppUpdater().checkForUpdate(BuildConfig.VERSION_NAME) }.getOrNull()
            }
            if (release != null) {
                applyAvailableUpdate(release)
            }
        }
    }

    private fun checkForUpdatesManually() {
        btnCheckUpdates.isEnabled = false
        tvUpdateCheckStatus.text = "Vérification en cours..."
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { AppUpdater().checkForUpdate(BuildConfig.VERSION_NAME) }
            }
            btnCheckUpdates.isEnabled = true
            result.onSuccess { release ->
                if (release != null) {
                    applyAvailableUpdate(release)
                    showUpdateDialog(release)
                } else {
                    tvUpdateCheckStatus.text = "Votre application est déjà à jour (v${BuildConfig.VERSION_NAME})."
                    showToast("Vous utilisez déjà la dernière version.")
                }
            }.onFailure {
                tvUpdateCheckStatus.text = "Vérification impossible (vérifiez votre connexion)."
            }
        }
    }

    private fun applyAvailableUpdate(release: ReleaseInfo) {
        latestRelease = release
        btnHeaderUpdate.visibility = View.VISIBLE
        cardUpdateBanner.visibility = View.VISIBLE
        tvUpdateBannerTitle.text = "Mise à jour disponible : v${release.version}"
        val sizeMb = if (release.apkSizeBytes > 0) {
            " (~%.1f Mo)".format(release.apkSizeBytes / (1024f * 1024f))
        } else {
            ""
        }
        tvUpdateBannerBody.text = "Téléchargez et installez v${release.version}$sizeMb directement dans l'application."
        tvUpdateCheckStatus.text = "Nouvelle version v${release.version} disponible !"
    }

    private fun showUpdateDialog(release: ReleaseInfo) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_update_progress, null)
        val tvSubtitle = view.findViewById<TextView>(R.id.tvUpdateDialogSubtitle)
        val tvNotes = view.findViewById<TextView>(R.id.tvUpdateNotes)
        val progressContainer = view.findViewById<LinearLayout>(R.id.updateProgressContainer)
        val pbApkDownload = view.findViewById<ProgressBar>(R.id.pbApkDownload)
        val tvApkProgressLabel = view.findViewById<TextView>(R.id.tvApkProgressLabel)

        val sizeText = if (release.apkSizeBytes > 0L) {
            " • %.1f Mo".format(release.apkSizeBytes / (1024f * 1024f))
        } else {
            ""
        }
        tvSubtitle.text = "Version ${release.version}$sizeText (vérification SHA-256 incluse)"
        tvNotes.text = release.releaseNotes.ifBlank { "Nouvelle mise à jour de WebEtu Resto." }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Mise à jour v${release.version}")
            .setView(view)
            .setNegativeButton("Plus tard", null)
            .setNeutralButton("Page GitHub") { _, _ ->
                DeviceHelper.openUrlInBrowser(this, release.releaseUrl)
            }
            .setPositiveButton(
                if (release.apkDownloadUrl != null) "Télécharger & installer" else "Ouvrir GitHub",
                null
            )
            .create()

        dialog.show()

        val posBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        posBtn.setOnClickListener {
            if (release.apkDownloadUrl == null) {
                DeviceHelper.openUrlInBrowser(this, release.releaseUrl)
                dialog.dismiss()
                return@setOnClickListener
            }

            posBtn.isEnabled = false
            dialog.setCancelable(false)
            progressContainer.visibility = View.VISIBLE
            pbApkDownload.progress = 0
            tvApkProgressLabel.text = "Connexion à GitHub..."

            lifecycleScope.launch {
                val apkTarget = File(File(cacheDir, "updates"), release.apkFileName ?: "WebEtu-Resto-update.apk")
                val dlResult = withContext(Dispatchers.IO) {
                    runCatching {
                        AppUpdater().downloadAndVerifyApk(release, apkTarget) { pct ->
                            runOnUiThread {
                                pbApkDownload.progress = pct
                                tvApkProgressLabel.text = "Téléchargement : $pct%"
                            }
                        }
                    }
                }

                dialog.setCancelable(true)
                dlResult.onSuccess { downloadedFile ->
                    tvApkProgressLabel.text = "Vérification SHA-256 réussie — lancement..."
                    val launched = DeviceHelper.installApkFile(this@MainActivity, downloadedFile)
                    if (launched) {
                        dialog.dismiss()
                    } else {
                        posBtn.isEnabled = true
                        posBtn.text = "Installer"
                        tvApkProgressLabel.text = "Autorisez les applis inconnues puis appuyez sur Installer."
                    }
                }.onFailure { err ->
                    posBtn.isEnabled = true
                    tvApkProgressLabel.text = "Erreur : ${err.message ?: "échec du téléchargement"}"
                }
            }
        }
    }

    private fun showToast(message: String) {
        Snackbar.make(findViewById(android.R.id.content), message, Snackbar.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private class RestaurantAdapter(
        private val selectedId: Int,
        private val onSelect: (Restaurant) -> Unit
    ) : RecyclerView.Adapter<RestaurantAdapter.Holder>() {

        private var items: List<Restaurant> = emptyList()

        fun submitList(newItems: List<Restaurant>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_restaurant_row, parent, false)
            return Holder(v)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.tvFr.text = item.primaryTitle()
            val sub = item.secondarySubtitle()
            holder.tvAr.text = sub
            holder.tvAr.visibility = if (sub.isNotEmpty()) View.VISIBLE else View.GONE
            holder.ivCheck.visibility = if (item.id == selectedId) View.VISIBLE else View.GONE
            holder.itemView.setOnClickListener { onSelect(item) }
        }

        override fun getItemCount(): Int = items.size

        class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val tvFr: TextView = v.findViewById(R.id.tvRestoFr)
            val tvAr: TextView = v.findViewById(R.id.tvRestoAr)
            val ivCheck: ImageView = v.findViewById(R.id.ivRestoCheck)
        }
    }

    companion object {
        private const val TAB_AUTO = 0
        private const val TAB_HISTORIQUE = 1
    }
}
