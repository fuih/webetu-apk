package dz.mesrs.webetu.webetu_reservation.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray

interface KeyValueStorage {
    fun getString(key: String, default: String = ""): String
    fun putString(key: String, value: String)
    fun getBoolean(key: String, default: Boolean = false): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getAll(): Map<String, *>
}

class SharedPreferencesStorage(
    private val prefs: SharedPreferences
) : KeyValueStorage {
    override fun getString(key: String, default: String): String =
        prefs.getString(key, default) ?: default

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun getBoolean(key: String, default: Boolean): Boolean =
        prefs.getBoolean(key, default)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun getAll(): Map<String, *> = prefs.all
}

class InMemoryKeyValueStorage(
    initial: Map<String, Any?> = emptyMap()
) : KeyValueStorage {
    private val data = LinkedHashMap<String, Any?>(initial)

    override fun getString(key: String, default: String): String =
        data[key] as? String ?: default

    override fun putString(key: String, value: String) {
        data[key] = value
    }

    override fun getBoolean(key: String, default: Boolean): Boolean =
        data[key] as? Boolean ?: default

    override fun putBoolean(key: String, value: Boolean) {
        data[key] = value
    }

    override fun getAll(): Map<String, *> = HashMap(data)
}

/**
 * Thread-safe multi-account store persisting student accounts with Keystore-encrypted
 * credentials and tokens, plus seamless one-time migration from Flutter `v1.x`.
 */
class AccountStore(
    private val storage: KeyValueStorage,
    private val cipher: SecretCipher,
    private val legacyFlutterStorage: KeyValueStorage? = null
) {
    @Synchronized
    fun migrateFromFlutterIfNeeded(): Boolean {
        if (storage.getBoolean(KEY_FLUTTER_MIGRATION_DONE, false)) {
            return false
        }
        val legacyMap = legacyFlutterStorage?.getAll().orEmpty()
        var importedAccount = false
        if (legacyMap.isNotEmpty()) {
            val result = FlutterPrefsMigrator.migrate(legacyMap)
            if (result.oemAutoStartConfirmed && !isOemAutoStartConfirmed()) {
                setOemAutoStartConfirmed(true)
            }
            val account = result.migratedAccount
            if (account != null && getAccounts().isEmpty()) {
                upsertAccount(account, setActive = true)
                if (account.lastBgRunTime.isNotEmpty() || account.lastBgRunMessage.isNotEmpty()) {
                    setGlobalLastBgRun(
                        account.lastBgRunTime,
                        account.lastBgRunStatus,
                        account.lastBgRunMessage
                    )
                }
                importedAccount = true
            }
        }
        storage.putBoolean(KEY_FLUTTER_MIGRATION_DONE, true)
        return importedAccount
    }

    @Synchronized
    fun getAccounts(): List<StoredAccount> {
        val raw = storage.getString(KEY_ACCOUNTS_JSON, "")
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<StoredAccount>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                StoredAccount.fromJson(obj, cipher)?.let { list.add(it) }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    private fun saveAccounts(accounts: List<StoredAccount>) {
        val arr = JSONArray()
        for (account in accounts) {
            arr.put(account.toJson(cipher))
        }
        storage.putString(KEY_ACCOUNTS_JSON, arr.toString())
    }

    @Synchronized
    fun getAccount(id: String): StoredAccount? =
        getAccounts().firstOrNull { it.id == id || it.username == id }

    @Synchronized
    fun getActiveAccountId(): String? =
        storage.getString(KEY_ACTIVE_ACCOUNT_ID, "").trim().ifEmpty { null }

    @Synchronized
    fun getActiveAccount(): StoredAccount? {
        val all = getAccounts()
        if (all.isEmpty()) return null
        val activeId = getActiveAccountId()
        if (activeId != null) {
            all.firstOrNull { it.id == activeId }?.let { return it }
        }
        val fallback = all.first()
        storage.putString(KEY_ACTIVE_ACCOUNT_ID, fallback.id)
        return fallback
    }

    @Synchronized
    fun setActiveAccount(id: String): Boolean {
        val exists = getAccounts().any { it.id == id }
        if (!exists) return false
        storage.putString(KEY_ACTIVE_ACCOUNT_ID, id)
        return true
    }

    @Synchronized
    fun upsertAccount(
        account: StoredAccount,
        setActive: Boolean = true,
        preservePasswordIfBlank: Boolean = true
    ): StoredAccount {
        val list = getAccounts().toMutableList()
        val idx = list.indexOfFirst { it.id == account.id || it.username == account.username }
        val normalized = if (idx >= 0) {
            // Preserve existing non-empty password if an update omits password (unless explicitly cleared)
            val existing = list[idx]
            account.copy(
                id = existing.id,
                password = if (preservePasswordIfBlank) account.password.ifEmpty { existing.password } else account.password
            )
        } else {
            account
        }
        if (idx >= 0) {
            list[idx] = normalized
        } else {
            list.add(normalized)
        }
        saveAccounts(list)
        if (setActive || getActiveAccountId() == null) {
            storage.putString(KEY_ACTIVE_ACCOUNT_ID, normalized.id)
        }
        return normalized
    }

    @Synchronized
    fun removeAccount(id: String): Boolean {
        val list = getAccounts().toMutableList()
        val removed = list.removeAll { it.id == id }
        if (!removed) return false
        saveAccounts(list)
        if (getActiveAccountId() == id) {
            storage.putString(KEY_ACTIVE_ACCOUNT_ID, list.firstOrNull()?.id ?: "")
        }
        return true
    }

    @Synchronized
    fun updateTokens(
        id: String,
        progresToken: String? = null,
        onouToken: String? = null,
        studentContext: StudentContext? = null,
        studentUuid: String? = null,
        clearNeedsReauth: Boolean = true
    ): StoredAccount? = mutateAccount(id) { acc ->
        acc.copy(
            progresToken = progresToken ?: acc.progresToken,
            onouToken = onouToken ?: acc.onouToken,
            studentContext = studentContext ?: acc.studentContext,
            studentUuid = studentUuid?.takeIf { it.isNotBlank() } ?: acc.studentUuid,
            needsReauth = if (clearNeedsReauth) false else acc.needsReauth
        )
    }

    @Synchronized
    fun updateReservationPrefs(
        id: String,
        defaultDepotId: Int,
        defaultDepotName: String,
        defaultMeals: List<Int>,
        activeDays: List<Int>,
        autoWindowDays: Int,
        bgAutoReserve: Boolean,
        defaultDepotNameAr: String = ""
    ): StoredAccount? = mutateAccount(id) { acc ->
        acc.copy(
            defaultDepotId = defaultDepotId,
            defaultDepotName = defaultDepotName,
            defaultDepotNameAr = defaultDepotNameAr,
            defaultMeals = defaultMeals.filter { it in 1..3 }.distinct(),
            activeDays = activeDays.filter { it in 1..7 }.distinct(),
            autoWindowDays = autoWindowDays.coerceIn(1, 7),
            bgAutoReserve = bgAutoReserve
        )
    }

    @Synchronized
    fun updateDefaultDepot(
        id: String,
        defaultDepotId: Int,
        defaultDepotName: String,
        defaultDepotNameAr: String = ""
    ): StoredAccount? = mutateAccount(id) { acc ->
        acc.copy(
            defaultDepotId = defaultDepotId,
            defaultDepotName = defaultDepotName,
            defaultDepotNameAr = defaultDepotNameAr
        )
    }

    @Synchronized
    fun updateBgRunResult(
        id: String,
        time: String,
        status: String,
        message: String,
        needsReauth: Boolean = false
    ): StoredAccount? = mutateAccount(id) { acc ->
        acc.copy(
            lastBgRunTime = time,
            lastBgRunStatus = status,
            lastBgRunMessage = message,
            needsReauth = needsReauth
        )
    }

    @Synchronized
    fun updateLastAlertTs(id: String, ts: Long): StoredAccount? = mutateAccount(id) { acc ->
        acc.copy(lastAlertTs = ts)
    }

    @Synchronized
    private fun mutateAccount(id: String, transform: (StoredAccount) -> StoredAccount): StoredAccount? {
        val list = getAccounts().toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val updated = transform(list[idx])
        list[idx] = updated
        saveAccounts(list)
        return updated
    }

    fun isFlutterMigrationDone(): Boolean =
        storage.getBoolean(KEY_FLUTTER_MIGRATION_DONE, false)

    @Synchronized
    fun getAutoReserveEnabledAccounts(): List<StoredAccount> =
        getAccounts().filter { it.bgAutoReserve }

    fun isOemAutoStartConfirmed(): Boolean =
        storage.getBoolean(KEY_OEM_AUTOSTART_CONFIRMED, false)

    fun setOemAutoStartConfirmed(confirmed: Boolean) {
        storage.putBoolean(KEY_OEM_AUTOSTART_CONFIRMED, confirmed)
    }

    fun isLegacyWmCleaned(): Boolean =
        storage.getBoolean(KEY_LEGACY_WM_CLEANED, false)

    fun setLegacyWmCleaned(cleaned: Boolean) {
        storage.putBoolean(KEY_LEGACY_WM_CLEANED, cleaned)
    }

    fun getGlobalLastBgRunTime(): String = storage.getString(KEY_GLOBAL_LAST_BG_TIME, "")
    fun getGlobalLastBgRunStatus(): String = storage.getString(KEY_GLOBAL_LAST_BG_STATUS, "")
    fun getGlobalLastBgRunMessage(): String = storage.getString(KEY_GLOBAL_LAST_BG_MESSAGE, "")

    @Synchronized
    fun setGlobalLastBgRun(time: String, status: String, message: String) {
        storage.putString(KEY_GLOBAL_LAST_BG_TIME, time)
        storage.putString(KEY_GLOBAL_LAST_BG_STATUS, status)
        storage.putString(KEY_GLOBAL_LAST_BG_MESSAGE, message)
    }

    companion object {
        const val NATIVE_PREFS_NAME = "webetu_native_prefs"
        private const val KEY_ACCOUNTS_JSON = "accounts_json_v1"
        private const val KEY_ACTIVE_ACCOUNT_ID = "active_account_id"
        private const val KEY_FLUTTER_MIGRATION_DONE = "flutter_migration_done_v1"
        private const val KEY_OEM_AUTOSTART_CONFIRMED = "oem_autostart_confirmed"
        private const val KEY_LEGACY_WM_CLEANED = "legacy_wm_cleaned_v1"
        private const val KEY_GLOBAL_LAST_BG_TIME = "global_last_bg_time"
        private const val KEY_GLOBAL_LAST_BG_STATUS = "global_last_bg_status"
        private const val KEY_GLOBAL_LAST_BG_MESSAGE = "global_last_bg_message"

        fun create(context: Context): AccountStore {
            val appCtx = context.applicationContext
            val nativePrefs = appCtx.getSharedPreferences(NATIVE_PREFS_NAME, Context.MODE_PRIVATE)
            val flutterPrefs = appCtx.getSharedPreferences(FlutterPrefsMigrator.FLUTTER_PREFS_NAME, Context.MODE_PRIVATE)
            return AccountStore(
                storage = SharedPreferencesStorage(nativePrefs),
                cipher = AndroidKeyStoreCipher(),
                legacyFlutterStorage = SharedPreferencesStorage(flutterPrefs)
            )
        }
    }
}
