package dz.mesrs.webetu.webetu_reservation.data

import org.json.JSONArray
import org.json.JSONObject

data class StudentContext(
    val uuid: String,
    val studentName: String = "",
    val anneeAcademiqueId: Int? = null,
    val diaId: Int? = null,
    val wilayaId: Int? = null,
    val residenceId: Int? = null
) {
    fun displayName(fallbackUsername: String = ""): String =
        studentName.trim().ifEmpty { fallbackUsername.ifEmpty { uuid } }

    fun toJson(): JSONObject = JSONObject().apply {
        put("uuid", uuid)
        put("studentName", studentName)
        put("anneeAcademiqueId", anneeAcademiqueId ?: JSONObject.NULL)
        put("diaId", diaId ?: JSONObject.NULL)
        put("wilayaId", wilayaId ?: JSONObject.NULL)
        put("residenceId", residenceId ?: JSONObject.NULL)
    }

    companion object {
        fun fromJson(json: JSONObject): StudentContext? {
            val uuid = json.optString("uuid", "").trim()
            if (uuid.isEmpty()) return null
            return StudentContext(
                uuid = uuid,
                studentName = json.optString("studentName", "").trim(),
                anneeAcademiqueId = optNullablePositiveInt(json, "anneeAcademiqueId"),
                diaId = optNullablePositiveInt(json, "diaId"),
                wilayaId = optNullablePositiveInt(json, "wilayaId"),
                residenceId = optNullablePositiveInt(json, "residenceId")
            )
        }

        private fun optNullablePositiveInt(json: JSONObject, key: String): Int? {
            if (!json.has(key) || json.isNull(key)) return null
            return when (val raw = json.opt(key)) {
                is Number -> raw.toInt().takeIf { it > 0 }
                is String -> raw.trim().toIntOrNull()?.takeIf { it > 0 }
                else -> null
            }
        }
    }
}

data class Restaurant(
    val id: Int,
    val nameFR: String,
    val nameAR: String
) {
    fun primaryTitle(): String = nameFR.trim().ifEmpty { nameAR.trim().ifEmpty { "Restaurant #$id" } }

    fun secondarySubtitle(): String =
        if (nameFR.trim().isNotEmpty() && nameAR.trim().isNotEmpty() && nameFR.trim() != nameAR.trim()) {
            nameAR.trim()
        } else {
            ""
        }

    fun matchesQuery(query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        return nameFR.lowercase().contains(q) || nameAR.lowercase().contains(q)
    }

    companion object {
        fun fromJson(json: JSONObject): Restaurant? {
            val id = optPositiveInt(json, "id") ?: optPositiveInt(json, "idDepot") ?: return null
            val fr = json.optString("nameFR", "").ifEmpty {
                json.optString("name_fr", "").ifEmpty {
                    json.optString("libelleFr", "").ifEmpty { json.optString("name", "") }
                }
            }
            val ar = json.optString("nameAR", "").ifEmpty {
                json.optString("name_ar", "").ifEmpty { json.optString("libelleAr", "") }
            }
            return Restaurant(id = id, nameFR = fr.trim(), nameAR = ar.trim())
        }

        private fun optPositiveInt(json: JSONObject, key: String): Int? {
            if (!json.has(key) || json.isNull(key)) return null
            return when (val raw = json.opt(key)) {
                is Number -> raw.toInt().takeIf { it > 0 }
                is String -> raw.trim().toIntOrNull()?.takeIf { it > 0 }
                else -> null
            }
        }
    }
}

data class Reservation(
    val id: Int,
    val dateReserve: String,
    val mealTypeFr: String,
    val mealTypeAr: String,
    val menuType: Int,
    val depotFr: String,
    val depotAr: String,
    val canDelete: Boolean
) {
    companion object {
        fun fromJson(json: JSONObject): Reservation {
            val rawMenu = parseMenuTypeId(json)
            val mealFr = json.optString("mealtype_fr", "").trim()
            val mealAr = json.optString("mealtype_ar", "").trim()
            val inferredMenu = rawMenu ?: inferMenuType(mealFr, mealAr)
            val canDeleteVal = when (val raw = json.opt("candelete")) {
                is Boolean -> raw
                is Number -> raw.toInt() != 0
                is String -> raw == "1" || raw.equals("true", ignoreCase = true)
                else -> false
            }
            return Reservation(
                id = json.optInt("id", 0),
                dateReserve = json.optString("date_reserve", "").take(10),
                mealTypeFr = mealFr.ifEmpty { MealTypes.frenchName(inferredMenu) },
                mealTypeAr = mealAr.ifEmpty { MealTypes.arabicName(inferredMenu) },
                menuType = inferredMenu,
                depotFr = json.optString("depot_fr", "").ifEmpty { json.optString("depotFR", "") }.trim(),
                depotAr = json.optString("depot_ar", "").ifEmpty { json.optString("depotAR", "") }.trim(),
                canDelete = canDeleteVal
            )
        }

        private fun parseMenuTypeId(json: JSONObject): Int? {
            for (key in listOf("menu_type", "meal_type", "mealtype_id", "id_mealtype")) {
                if (!json.has(key) || json.isNull(key)) continue
                val parsed = when (val raw = json.opt(key)) {
                    is Number -> raw.toInt()
                    is String -> raw.trim().toIntOrNull()
                    else -> null
                }
                if (parsed != null && parsed in 1..3) return parsed
            }
            return null
        }

        private fun inferMenuType(fr: String, ar: String): Int {
            val low = fr.lowercase()
            return when {
                low.contains("petit") || ar.contains("فطور") || ar.contains("إفطار") || ar.contains("افطار") ->
                    MealTypes.BREAKFAST
                low.contains("dîn") || low.contains("din") || low.contains("soir") || ar.contains("عشاء") ->
                    MealTypes.DINNER
                ((low.contains("déj") || low.contains("dej")) && !low.contains("petit")) || ar.contains("غداء") ->
                    MealTypes.LUNCH
                else -> MealTypes.LUNCH
            }
        }
    }
}

object MealTypes {
    const val BREAKFAST = 1
    const val LUNCH = 2
    const val DINNER = 3
    val ALL = listOf(BREAKFAST, LUNCH, DINNER)

    fun frenchName(menuType: Int): String = when (menuType) {
        BREAKFAST -> "Petit-déjeuner"
        LUNCH -> "Déjeuner"
        DINNER -> "Dîner"
        else -> "Repas"
    }

    fun arabicName(menuType: Int): String = when (menuType) {
        BREAKFAST -> "فطور"
        LUNCH -> "غداء"
        DINNER -> "عشاء"
        else -> ""
    }
}

data class ReservationResultItem(
    val date: String,
    val mealType: Int,
    val depotId: Int,
    val success: Boolean,
    val alreadyReserved: Boolean,
    val verifiedOnServer: Boolean = false,
    val message: String
)

data class StoredAccount(
    val id: String,
    val username: String,
    val studentUuid: String = "",
    val password: String = "",
    val progresToken: String = "",
    val onouToken: String = "",
    val studentContext: StudentContext? = null,
    val defaultDepotId: Int = 0,
    val defaultDepotName: String = "",
    val defaultDepotNameAr: String = "",
    val defaultMeals: List<Int> = MealTypes.ALL,
    val activeDays: List<Int> = DEFAULT_ACTIVE_DAYS,
    val autoWindowDays: Int = 3,
    val bgAutoReserve: Boolean = false,
    val lastBgRunTime: String = "",
    val lastBgRunStatus: String = "",
    val lastBgRunMessage: String = "",
    val lastAlertTs: Long = 0L,
    val needsReauth: Boolean = false
) {
    fun displayName(): String = studentContext?.displayName(username) ?: username

    fun toJson(cipher: SecretCipher): JSONObject = JSONObject().apply {
        put("id", id)
        put("username", username)
        put("studentUuid", studentUuid)
        put("password", cipher.encrypt(password))
        put("progresToken", cipher.encrypt(progresToken))
        put("onouToken", cipher.encrypt(onouToken))
        if (studentContext != null) {
            put("studentContext", studentContext.toJson())
        }
        put("defaultDepotId", defaultDepotId)
        put("defaultDepotName", defaultDepotName)
        put("defaultDepotNameAr", defaultDepotNameAr)
        put("defaultMeals", JSONArray(defaultMeals))
        put("activeDays", JSONArray(activeDays))
        put("autoWindowDays", autoWindowDays.coerceIn(1, 7))
        put("bgAutoReserve", bgAutoReserve)
        put("lastBgRunTime", lastBgRunTime)
        put("lastBgRunStatus", lastBgRunStatus)
        put("lastBgRunMessage", lastBgRunMessage)
        put("lastAlertTs", lastAlertTs)
        put("needsReauth", needsReauth)
    }

    companion object {
        // ISO weekdays: 1=Mon .. 7=Sun. University week: Sun..Thu
        val DEFAULT_ACTIVE_DAYS = listOf(7, 1, 2, 3, 4)

        fun fromJson(json: JSONObject, cipher: SecretCipher): StoredAccount? {
            val id = json.optString("id", "").trim()
            val username = json.optString("username", "").trim()
            if (id.isEmpty() && username.isEmpty()) return null

            val resolvedId = id.ifEmpty { username }
            val resolvedUsername = username.ifEmpty { id }

            val mealsArr = json.optJSONArray("defaultMeals")
            val meals = if (mealsArr != null && mealsArr.length() > 0) {
                (0 until mealsArr.length()).mapNotNull { mealsArr.optInt(it, -1).takeIf { v -> v in 1..3 } }.distinct()
            } else {
                MealTypes.ALL
            }

            val daysArr = json.optJSONArray("activeDays")
            val days = if (daysArr != null) {
                (0 until daysArr.length()).mapNotNull { daysArr.optInt(it, -1).takeIf { v -> v in 1..7 } }.distinct()
            } else {
                DEFAULT_ACTIVE_DAYS
            }

            val ctxObj = json.optJSONObject("studentContext")
            val ctx = ctxObj?.let { StudentContext.fromJson(it) }
            val studentUuid = json.optString("studentUuid", "").trim()
                .ifEmpty { ctx?.uuid ?: resolvedUsername }

            return StoredAccount(
                id = resolvedId,
                username = resolvedUsername,
                studentUuid = studentUuid,
                password = cipher.decrypt(json.optString("password", "")),
                progresToken = cipher.decrypt(json.optString("progresToken", "")),
                onouToken = cipher.decrypt(json.optString("onouToken", "")),
                studentContext = ctx,
                defaultDepotId = json.optInt("defaultDepotId", 0),
                defaultDepotName = json.optString("defaultDepotName", ""),
                defaultDepotNameAr = json.optString("defaultDepotNameAr", ""),
                defaultMeals = meals.ifEmpty { MealTypes.ALL },
                activeDays = days,
                autoWindowDays = json.optInt("autoWindowDays", 3).coerceIn(1, 7),
                bgAutoReserve = json.optBoolean("bgAutoReserve", false),
                lastBgRunTime = json.optString("lastBgRunTime", ""),
                lastBgRunStatus = json.optString("lastBgRunStatus", ""),
                lastBgRunMessage = json.optString("lastBgRunMessage", ""),
                lastAlertTs = json.optLong("lastAlertTs", 0L),
                needsReauth = json.optBoolean("needsReauth", false)
            )
        }
    }
}
