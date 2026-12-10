package dz.mesrs.webetu.webetu_reservation.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ObjectInputStream
import java.io.ObjectStreamClass

/**
 * Decodes preferences written by Flutter's `shared_preferences` plugin (`FlutterSharedPreferences`)
 * into a native [StoredAccount] and global flags.
 */
object FlutterPrefsMigrator {
    const val FLUTTER_PREFS_NAME = "FlutterSharedPreferences"
    private const val FLUTTER_PREFIX = "flutter."
    const val LIST_IDENTIFIER = "VGhpcyBpcyB0aGUgcHJlZml4IGZvciBhIGxpc3Qu"

    data class MigrationResult(
        val migratedAccount: StoredAccount?,
        val oemAutoStartConfirmed: Boolean
    )

    fun migrate(rawFlutterPrefs: Map<String, *>): MigrationResult {
        val oemConfirmed = readBoolean(rawFlutterPrefs, "webetu_oem_autostart_confirmed") ?: false

        val username = readString(rawFlutterPrefs, "webetu_username").trim()
        val password = readString(rawFlutterPrefs, "webetu_password")
        val progresToken = readString(rawFlutterPrefs, "webetu_progres_token").trim()
        val onouToken = readString(rawFlutterPrefs, "webetu_onou_token").trim()
        val flutterUuid = readString(rawFlutterPrefs, "webetu_student_uuid").trim()
        val rememberMe = readBoolean(rawFlutterPrefs, "webetu_remember_me") ?: false
        val contextStr = readString(rawFlutterPrefs, "webetu_student_context").trim()

        val studentContext = if (contextStr.isNotEmpty()) {
            try {
                StudentContext.fromJson(JSONObject(contextStr))
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }

        val hasUsableSession = progresToken.isNotEmpty() || (rememberMe && username.isNotEmpty() && password.isNotEmpty())
        val resolvedUsername = username.ifEmpty { flutterUuid.ifEmpty { studentContext?.uuid.orEmpty() } }
        val resolvedStudentUuid = flutterUuid.ifEmpty { studentContext?.uuid ?: resolvedUsername }
        if (resolvedUsername.isEmpty() || !hasUsableSession) {
            return MigrationResult(migratedAccount = null, oemAutoStartConfirmed = oemConfirmed)
        }

        val meals = decodeIntList(
            rawValue = rawFlutterPrefs["${FLUTTER_PREFIX}webetu_default_meals"],
            defaultList = MealTypes.ALL,
            validRange = 1..3
        )
        val activeDays = decodeIntList(
            rawValue = rawFlutterPrefs["${FLUTTER_PREFIX}webetu_active_days"],
            defaultList = StoredAccount.DEFAULT_ACTIVE_DAYS,
            validRange = 1..7
        )
        val defaultDepotId = readInt(rawFlutterPrefs, "webetu_default_depot") ?: 0
        val autoWindow = (readInt(rawFlutterPrefs, "webetu_auto_window") ?: 3).coerceIn(1, 7)
        val bgAutoReserve = readBoolean(rawFlutterPrefs, "webetu_bg_auto_reserve") ?: false
        val lastTime = readString(rawFlutterPrefs, "webetu_last_bg_run_time")
        val lastStatus = readString(rawFlutterPrefs, "webetu_last_bg_run_status")
        val lastMsg = readString(rawFlutterPrefs, "webetu_last_bg_run_message")
        val lastAlertTs = readLong(rawFlutterPrefs, "webetu_last_alert_ts") ?: 0L

        val account = StoredAccount(
            id = resolvedUsername,
            username = resolvedUsername,
            studentUuid = resolvedStudentUuid,
            password = if (rememberMe) password else "",
            progresToken = progresToken,
            onouToken = onouToken,
            studentContext = studentContext,
            defaultDepotId = defaultDepotId,
            defaultDepotName = "",
            defaultMeals = meals,
            activeDays = activeDays,
            autoWindowDays = autoWindow,
            bgAutoReserve = bgAutoReserve,
            lastBgRunTime = lastTime,
            lastBgRunStatus = lastStatus,
            lastBgRunMessage = lastMsg,
            lastAlertTs = lastAlertTs,
            needsReauth = false
        )

        return MigrationResult(migratedAccount = account, oemAutoStartConfirmed = oemConfirmed)
    }

    /**
     * Decodes both Flutter list encodings:
     * 1) Newer shared_preferences: `VGhpcyBpcyB0aGUgcHJlZml4IGZvciBhIGxpc3Qu!["1","2"]`
     * 2) Legacy shared_preferences: `VGhpcyBpcyB0aGUgcHJlZml4IGZvciBhIGxpc3Qu<Base64 ObjectInputStream List<String>>`
     * 3) Native Set<String> fallback if ever encountered.
     */
    fun decodeFlutterStringList(rawValue: Any?): List<String>? {
        if (rawValue == null) return null
        if (rawValue is Collection<*>) {
            return rawValue.mapNotNull { it?.toString() }
        }
        val raw = rawValue as? String ?: return null
        val jsonPrefix = "$LIST_IDENTIFIER!"
        if (raw.startsWith(jsonPrefix)) {
            return try {
                val arr = JSONArray(raw.removePrefix(jsonPrefix))
                (0 until arr.length()).map { arr.optString(it, "") }
            } catch (_: Exception) {
                null
            }
        }
        if (raw.startsWith(LIST_IDENTIFIER)) {
            val b64 = raw.removePrefix(LIST_IDENTIFIER)
            return try {
                val bytes = Base64Compat.decode(b64)
                if (bytes.isEmpty()) return emptyList()
                SafeListObjectInputStream(ByteArrayInputStream(bytes)).use { ois ->
                    val decoded = ois.readObject() as? List<*> ?: return null
                    decoded.mapNotNull { it?.toString() }
                }
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    private fun decodeIntList(rawValue: Any?, defaultList: List<Int>, validRange: IntRange): List<Int> {
        val strings = decodeFlutterStringList(rawValue) ?: return defaultList
        val parsed = strings.mapNotNull { it.trim().toIntOrNull() }.filter { it in validRange }.distinct()
        return parsed.ifEmpty { if (rawValue != null && strings.isEmpty()) emptyList() else defaultList }
    }

    private fun readString(map: Map<String, *>, key: String): String =
        (map["$FLUTTER_PREFIX$key"] as? String) ?: ""

    private fun readBoolean(map: Map<String, *>, key: String): Boolean? =
        map["$FLUTTER_PREFIX$key"] as? Boolean

    private fun readInt(map: Map<String, *>, key: String): Int? =
        when (val v = map["$FLUTTER_PREFIX$key"]) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }

    private fun readLong(map: Map<String, *>, key: String): Long? =
        when (val v = map["$FLUTTER_PREFIX$key"]) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull()
            else -> null
        }

    /**
     * Restricts Java deserialization exclusively to safe List/String classes when reading
     * legacy Flutter `shared_preferences` lists.
     */
    private class SafeListObjectInputStream(bais: ByteArrayInputStream) : ObjectInputStream(bais) {
        private val allowedClasses = setOf(
            "java.util.ArrayList",
            "java.lang.String",
            "java.util.Collections\$EmptyList",
            "java.util.Collections\$SingletonList",
            "java.util.Arrays\$ArrayList"
        )

        override fun resolveClass(desc: ObjectStreamClass): Class<*> {
            if (desc.name !in allowedClasses) {
                throw SecurityException("Disallowed class in Flutter prefs list: ${desc.name}")
            }
            return super.resolveClass(desc)
        }
    }
}
