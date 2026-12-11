package dz.mesrs.webetu.webetu_reservation.network

import dz.mesrs.webetu.webetu_reservation.data.Reservation
import dz.mesrs.webetu.webetu_reservation.data.ReservationResultItem
import dz.mesrs.webetu.webetu_reservation.data.Restaurant
import dz.mesrs.webetu.webetu_reservation.data.StudentContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class HttpResponse(
    val statusCode: Int,
    val body: String
)

interface HttpTransport {
    @Throws(IOException::class)
    fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        timeoutMs: Int
    ): HttpResponse
}

/**
 * Standard Android HTTPS transport relying strictly on the platform TrustManager
 * and HostnameVerifier (no certificate trust bypasses).
 */
class UrlConnectionHttpTransport : HttpTransport {
    override fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        timeoutMs: Int
    ): HttpResponse {
        val bodyBytes = body?.toByteArray(Charsets.UTF_8)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            useCaches = false
            for ((k, v) in headers) {
                setRequestProperty(k, v)
            }
            if (bodyBytes != null) {
                doOutput = true
                setFixedLengthStreamingMode(bodyBytes.size)
            }
        }
        try {
            if (bodyBytes != null) {
                conn.outputStream.use { os ->
                    os.write(bodyBytes)
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) {
                try {
                    conn.inputStream
                } catch (_: IOException) {
                    null
                }
            } else {
                conn.errorStream
            }
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return HttpResponse(statusCode = code, body = text)
        } finally {
            conn.disconnect()
        }
    }
}

open class WebetuException(message: String, cause: Throwable? = null) : Exception(message, cause)
class MfaRequiredException(message: String = "Code de vérification 2FA requis.") : WebetuException(message)
class InvalidCredentialsException(message: String = "Matricule ou mot de passe incorrect.") : WebetuException(message)
class TokenExpiredException(message: String = "Session expirée.") : WebetuException(message)
class NetworkServerException(message: String, cause: Throwable? = null) : WebetuException(message, cause)

data class ProgresLoginResult(
    val token: String,
    val uuid: String
)

class WebetuApiClient(
    private val transport: HttpTransport = UrlConnectionHttpTransport(),
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
    private val nonceGenerator: () -> String = { UUID.randomUUID().toString() },
    private val sleeper: (Long) -> Unit = { ms -> Thread.sleep(ms) }
) {
    val progresHosts: MutableList<String> = DEFAULT_PROGRES_HOSTS.toMutableList()
    var baseOnou: String = DEFAULT_BASE_ONOU
        private set

    var progresToken: String? = null
    var onouToken: String? = null

    fun generateHmacHeaders(dataStr: String): Map<String, String> {
        val ts = clockSeconds().toString()
        val nonce = nonceGenerator()
        val message = "$ts|$nonce|$dataStr"
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(HMAC_SECRET.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        }
        val sigBytes = mac.doFinal(message.toByteArray(Charsets.UTF_8))
        val signature = sigBytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return mapOf(
            "X-Timestamp" to ts,
            "X-Nonce" to nonce,
            "X-Signature" to signature
        )
    }

    private fun buildHeaders(dataStr: String, authHeader: String?): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json"
        headers["User-Agent"] = USER_AGENT
        headers.putAll(generateHmacHeaders(dataStr))
        if (!authHeader.isNullOrBlank()) {
            headers["authorization"] = authHeader
        }
        return headers
    }

    fun fetchConfiguration() {
        for (host in progresHosts.toList()) {
            try {
                val url = "$host/api/infos/configuration"
                val resp = transport.execute("GET", url, buildHeaders("", null), null, 8_000)
                if (resp.statusCode in 200..299 && resp.body.isNotBlank()) {
                    val json = JSONObject(resp.body)
                    val remoteProgres = json.optString("urlApiProgres", "").trim().trimEnd('/')
                    val remoteOnou = json.optString("urlApiOnou", "").trim().trimEnd('/')

                    if (remoteProgres.startsWith("https://") && !progresHosts.contains(remoteProgres)) {
                        if (probeHost("$remoteProgres/api/infos/configuration")) {
                            progresHosts.add(0, remoteProgres)
                        }
                    }
                    if (remoteOnou.startsWith("https://")) {
                        baseOnou = remoteOnou
                    }
                    return
                }
            } catch (_: Exception) {
                // Keep default known hosts if discovery fails on a host
            }
        }
    }

    private fun probeHost(probeUrl: String): Boolean {
        return try {
            val resp = transport.execute("GET", probeUrl, buildHeaders("", null), null, 5_000)
            resp.statusCode in 200..299
        } catch (_: Exception) {
            false
        }
    }

    private fun isExpiredRequest(resp: HttpResponse): Boolean =
        resp.statusCode == 403 && resp.body.lowercase().contains("expired request")

    private fun isRetryableHttpStatus(resp: HttpResponse): Boolean =
        resp.statusCode in 500..599 ||
            resp.statusCode == 408 ||
            resp.statusCode == 429 ||
            isExpiredRequest(resp)

    private fun progresRequest(
        method: String,
        path: String,
        body: String? = null,
        requiresAuth: Boolean = true,
        timeoutMs: Int = 15_000
    ): HttpResponse {
        val auth = if (requiresAuth) {
            progresToken?.takeIf { it.isNotBlank() } ?: throw TokenExpiredException("Jeton PROGRES absent.")
        } else {
            null
        }
        var lastError: Throwable? = null

        for (host in progresHosts.toList()) {
            val url = "$host$path"
            for (attempt in 0 until MAX_ATTEMPTS_PER_HOST) {
                try {
                    val headers = buildHeaders(body ?: "", auth)
                    val resp = transport.execute(method, url, headers, body, timeoutMs)
                    if (isRetryableHttpStatus(resp)) {
                        lastError = NetworkServerException("Serveur PROGRES indisponible (${resp.statusCode}) sur $host")
                        if (attempt < MAX_ATTEMPTS_PER_HOST - 1) {
                            sleeper(RETRY_DELAYS_MS[attempt])
                            continue
                        }
                        break
                    }
                    if (requiresAuth && (resp.statusCode == 401 || (resp.statusCode == 403 && !isExpiredRequest(resp)))) {
                        throw TokenExpiredException("Session PROGRES expirée (${resp.statusCode}).")
                    }
                    if (progresHosts.firstOrNull() != host) {
                        progresHosts.remove(host)
                        progresHosts.add(0, host)
                    }
                    return resp
                } catch (e: IOException) {
                    lastError = e
                    if (attempt < MAX_ATTEMPTS_PER_HOST - 1) {
                        sleeper(RETRY_DELAYS_MS[attempt])
                    }
                }
            }
        }

        throw NetworkServerException(
            "Impossible de joindre PROGRES : ${lastError?.message ?: "serveur inaccessible"}",
            lastError
        )
    }

    private fun onouRequest(
        method: String,
        pathWithQuery: String,
        body: String? = null,
        requiresAuth: Boolean = true,
        timeoutMs: Int = 15_000
    ): HttpResponse {
        val auth = if (requiresAuth) {
            val tok = onouToken?.takeIf { it.isNotBlank() } ?: throw TokenExpiredException("Jeton ONOU absent.")
            "Bearer $tok"
        } else {
            null
        }
        val url = "$baseOnou$pathWithQuery"
        var lastError: Throwable? = null

        for (attempt in 0 until MAX_ONOU_ATTEMPTS) {
            try {
                val headers = buildHeaders(body ?: "", auth)
                val resp = transport.execute(method, url, headers, body, timeoutMs)
                if (isRetryableHttpStatus(resp)) {
                    lastError = NetworkServerException("Serveur ONOU indisponible (${resp.statusCode})")
                    if (attempt < MAX_ONOU_ATTEMPTS - 1) {
                        sleeper(RETRY_DELAYS_MS[attempt])
                        continue
                    }
                    throw lastError
                }
                if (resp.statusCode == 401 || (resp.statusCode == 403 && !isExpiredRequest(resp))) {
                    throw TokenExpiredException("Session ONOU expirée (${resp.statusCode}).")
                }
                return resp
            } catch (e: IOException) {
                lastError = e
                if (attempt < MAX_ONOU_ATTEMPTS - 1) {
                    sleeper(RETRY_DELAYS_MS[attempt])
                }
            }
        }

        throw NetworkServerException(
            "Erreur réseau ONOU : ${lastError?.message ?: "délai dépassé"}",
            lastError
        )
    }

    fun loginProgres(username: String, password: String, mfaCode: String? = null): ProgresLoginResult {
        val payload = JSONObject().apply {
            put("username", username.trim())
            put("password", password)
            if (!mfaCode.isNullOrBlank()) {
                put("mfaKey", mfaCode.trim())
            }
        }.toString()

        val resp = progresRequest("POST", "/api/authentication/v1/", body = payload, requiresAuth = false)
        when (resp.statusCode) {
            in 200..299 -> {
                val json = parseJsonObjectOrThrow(resp.body, "authentification PROGRES")
                val token = json.optString("token", "").ifEmpty { json.optString("id_token", "") }.trim()
                val uuid = json.optString("uuid", "").ifEmpty { json.optString("userName", username.trim()) }.trim()
                if (token.isEmpty()) {
                    throw NetworkServerException("Réponse PROGRES incomplète (jeton manquant).")
                }
                this.progresToken = token
                return ProgresLoginResult(token = token, uuid = uuid)
            }
            400 -> {
                val low = resp.body.lowercase()
                if (low.contains("mfakey") || low.contains("mfa") || low.contains("required") || low.contains("otp")) {
                    if (!mfaCode.isNullOrBlank()) {
                        throw MfaRequiredException("Code 2FA invalide ou expiré.")
                    }
                    throw MfaRequiredException("Double authentification (2FA) requise.")
                }
                throw InvalidCredentialsException("Identifiants incorrects ou invalides (400).")
            }
            401, 403 -> {
                val low = resp.body.lowercase()
                if (low.contains("mfakey") || low.contains("otp")) {
                    throw MfaRequiredException("Code 2FA invalide ou expiré.")
                }
                throw InvalidCredentialsException("Matricule BAC ou mot de passe PROGRES incorrect.")
            }
            else -> throw NetworkServerException("Erreur PROGRES (${resp.statusCode}) : ${resp.body}")
        }
    }

    fun fetchStudentContext(uuid: String): StudentContext {
        val yearResp = progresRequest("GET", "/api/infos/AnneeAcademiqueEncours")
        if (yearResp.statusCode !in 200..299) {
            throw NetworkServerException("Impossible de lire l'année académique (${yearResp.statusCode}).")
        }
        val yearJson = parseJsonObjectOrThrow(yearResp.body, "année académique")
        val yearId = yearJson.optInt("id", 0)
        if (yearId == 0) {
            throw NetworkServerException("Année académique introuvable dans PROGRES.")
        }

        val diaResp = progresRequest("GET", "/api/infos/bac/$uuid/anneeAcademique/$yearId/dia")
        if (diaResp.statusCode !in 200..299) {
            throw NetworkServerException("Impossible de lire l'inscription DIA (${diaResp.statusCode}).")
        }
        val diaObj = parseFirstJsonObject(diaResp.body)
            ?: throw NetworkServerException("Données DIA introuvables pour ce compte.")

        val diaId = diaObj.optInt("id", 0)
        val firstName = diaObj.optString("individuPrenomLatin", "").trim()
        val lastName = diaObj.optString("individuNomLatin", "").trim()
        val fullName = listOf(firstName, lastName).filter { it.isNotEmpty() }.joinToString(" ")

        var residenceId = extractResidenceFromHebergementArray(diaObj.optJSONArray("hebergement"), yearId)

        if (residenceId == null || residenceId == 0) {
            val demResp = progresRequest("GET", "/api/infos/bac/$uuid/demandesHebregement")
            if (demResp.statusCode in 200..299 && demResp.body.isNotBlank()) {
                val demArr = extractJsonArray(demResp.body)
                residenceId = extractResidenceFromHebergementArray(demArr, yearId)
            }
        }

        val wilayaId = if (diaId > 0) {
            val wilayaResp = progresRequest("GET", "/api/infos/wilayaInscription/$diaId")
            if (wilayaResp.statusCode !in 200..299) {
                throw NetworkServerException("Impossible de lire la wilaya (${wilayaResp.statusCode}).")
            }
            parseWilayaId(wilayaResp.body)
        } else {
            null
        }

        return StudentContext(
            uuid = uuid,
            studentName = fullName,
            anneeAcademiqueId = yearId,
            diaId = diaId.takeIf { it > 0 },
            wilayaId = wilayaId,
            residenceId = residenceId?.takeIf { it > 0 }
        )
    }

    fun loginOnou(context: StudentContext): String {
        val pToken = progresToken?.takeIf { it.isNotBlank() }
            ?: throw TokenExpiredException("Jeton PROGRES requis pour l'authentification ONOU.")

        val body = JSONObject().apply {
            put("uuid", context.uuid)
            put("wilaya", context.wilayaId ?: JSONObject.NULL)
            put("residence", context.residenceId ?: JSONObject.NULL)
            put("token", pToken)
        }.toString()

        val resp = onouRequest("POST", "/api/loginpwebetu", body = body, requiresAuth = false)
        if (resp.statusCode == 400 || resp.statusCode == 422) {
            val low = resp.body.lowercase()
            if (!low.contains("wilaya") &&
                (low.contains("token") || low.contains("expired") || low.contains("unauthorized") || low.contains("invalid login"))
            ) {
                throw TokenExpiredException("Session PROGRES expirée ou rejetée par ONOU (${resp.statusCode}).")
            }
        }
        if (resp.statusCode !in 200..299) {
            val detail = extractErrorDetail(resp.body)
            val suffix = if (detail.isNotEmpty()) " : $detail" else ""
            throw NetworkServerException("Échec de connexion ONOU (${resp.statusCode})$suffix.")
        }
        val trimmed = resp.body.trim()
        val token = if (trimmed.startsWith("\"")) {
            trimmed.removeSurrounding("\"").trim()
        } else if (trimmed.startsWith("{")) {
            val json = parseJsonObjectOrThrow(trimmed, "connexion ONOU")
            json.optString("token", "")
                .ifEmpty { json.optJSONObject("data")?.optString("token", "").orEmpty() }
                .ifEmpty { json.optString("accessToken", "") }
                .trim()
        } else if (trimmed.startsWith("<")) {
            throw NetworkServerException("Réponse serveur invalide (connexion ONOU).")
        } else {
            trimmed
        }
        if (token.isEmpty()) {
            throw NetworkServerException("Jeton ONOU manquant dans la réponse.")
        }
        this.onouToken = token
        return token
    }

    fun getRestaurants(context: StudentContext): List<Restaurant> {
        val query = buildOnouQuery(context)
        val resp = onouRequest("GET", "/api/getdepotres?$query")
        if (resp.statusCode !in 200..299) {
            val detail = extractErrorDetail(resp.body)
            val suffix = if (detail.isNotEmpty()) " : $detail" else ""
            throw NetworkServerException("Erreur lors de la récupération des restaurants (${resp.statusCode})$suffix.")
        }
        val arr = extractArrayFromKeys(resp.body, listOf("depots", "data"))
            ?: throw NetworkServerException("Format de réponse restaurants inattendu.")
        val result = ArrayList<Restaurant>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            Restaurant.fromJson(obj)?.let { result.add(it) }
        }
        return result
    }

    fun getReservations(context: StudentContext): List<Reservation> {
        val query = buildOnouQuery(context)
        val resp = onouRequest("GET", "/api/meal-reservations/student?$query")
        if (resp.statusCode !in 200..299) {
            val detail = extractErrorDetail(resp.body)
            val suffix = if (detail.isNotEmpty()) " : $detail" else ""
            throw NetworkServerException("Erreur lors de la lecture de l'historique (${resp.statusCode})$suffix.")
        }
        val trimmed = resp.body.trim()
        if (trimmed.isEmpty()) return emptyList()
        val rootObj = when {
            trimmed.startsWith("{") -> parseJsonObjectOrThrow(trimmed, "historique ONOU")
            trimmed.startsWith("[") -> {
                safeJsonArrayOrNull(trimmed)
                    ?: throw NetworkServerException("Réponse serveur invalide (historique ONOU).")
                null
            }
            else -> throw NetworkServerException("Réponse serveur invalide (historique ONOU).")
        }
        val firstArr = extractArrayFromKeys(trimmed, listOf("data", "reservations"))
            ?: return emptyList()

        val result = ArrayList<Reservation>(firstArr.length())
        val seenKeys = HashSet<String>()

        fun appendArray(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val r = Reservation.fromJson(obj)
                val dedupKey = if (r.id > 0) "id:${r.id}" else "${r.dateReserve}|${r.menuType}"
                if (seenKeys.add(dedupKey)) {
                    result.add(r)
                }
            }
        }

        appendArray(firstArr)

        val lastPage = rootObj?.optJSONObject("meta")?.optInt("last_page", 1) ?: 1
        val maxPage = minOf(lastPage, MAX_RESERVATION_PAGES)
        for (page in 2..maxPage) {
            val pageResp = onouRequest("GET", "/api/meal-reservations/student?$query&page=$page")
            if (pageResp.statusCode !in 200..299) {
                val detail = extractErrorDetail(pageResp.body)
                val suffix = if (detail.isNotEmpty()) " : $detail" else ""
                throw NetworkServerException("Erreur lors de la lecture de l'historique (${pageResp.statusCode})$suffix.")
            }
            val pageArr = extractArrayFromKeys(pageResp.body, listOf("data", "reservations")) ?: break
            appendArray(pageArr)
        }

        return result
    }

    fun bookMeal(
        context: StudentContext,
        dateStr: String,
        mealType: Int,
        depotId: Int
    ): ReservationResultItem {
        val pToken = progresToken?.takeIf { it.isNotBlank() }
            ?: throw TokenExpiredException("Jeton PROGRES absent.")

        val detail = JSONObject().apply {
            put("date_reserve", dateStr)
            put("menu_type", mealType)
            put("idDepot", depotId)
        }
        val body = JSONObject().apply {
            put("uuid", context.uuid)
            put("wilaya", context.wilayaId ?: JSONObject.NULL)
            put("residence", context.residenceId ?: JSONObject.NULL)
            put("token", pToken)
            put("details", JSONArray().put(detail.toString()))
        }.toString()

        val resp = onouRequest("POST", "/api/reservemeal", body = body)
        val rawBody = resp.body
        val lower = rawBody.lowercase()

        if (isDuplicateMessage(lower)) {
            return ReservationResultItem(
                date = dateStr,
                mealType = mealType,
                depotId = depotId,
                success = true,
                alreadyReserved = true,
                verifiedOnServer = true,
                message = "Déjà réservé"
            )
        }

        val parsed = try {
            if (rawBody.trim().startsWith("{")) JSONObject(rawBody) else null
        } catch (_: Exception) {
            null
        }

        if (resp.statusCode in 200..299) {
            val hiddenFailure = checkHiddenBookingFailure(parsed)
            if (hiddenFailure != null) {
                if (isDuplicateMessage(hiddenFailure.lowercase())) {
                    return ReservationResultItem(
                        date = dateStr,
                        mealType = mealType,
                        depotId = depotId,
                        success = true,
                        alreadyReserved = true,
                        verifiedOnServer = true,
                        message = "Déjà réservé"
                    )
                }
                return ReservationResultItem(
                    date = dateStr,
                    mealType = mealType,
                    depotId = depotId,
                    success = false,
                    alreadyReserved = false,
                    verifiedOnServer = false,
                    message = hiddenFailure
                )
            }
            return ReservationResultItem(
                date = dateStr,
                mealType = mealType,
                depotId = depotId,
                success = true,
                alreadyReserved = false,
                verifiedOnServer = false,
                message = "Réservé"
            )
        }

        val errorMsg = parsed?.optString("message", "")
            ?.ifEmpty { parsed.optString("error", "") }
            ?.ifEmpty { "Erreur ONOU (${resp.statusCode})" }
            ?: "Erreur ONOU (${resp.statusCode})"

        return ReservationResultItem(
            date = dateStr,
            mealType = mealType,
            depotId = depotId,
            success = false,
            alreadyReserved = false,
            verifiedOnServer = false,
            message = errorMsg
        )
    }

    fun cancelReservation(context: StudentContext, reservationId: Int): Boolean {
        val pToken = progresToken?.takeIf { it.isNotBlank() }
            ?: throw TokenExpiredException("Jeton PROGRES absent.")
        val innerData = JSONObject().apply {
            put("uuid", context.uuid)
            put("wilaya", context.wilayaId ?: JSONObject.NULL)
            put("residence", context.residenceId ?: JSONObject.NULL)
            put("token", pToken)
        }
        val body = JSONObject().apply {
            put("data", innerData)
        }.toString()

        val resp = onouRequest("DELETE", "/api/reservemeal/$reservationId", body = body)
        return resp.statusCode in 200..299
    }

    private fun buildOnouQuery(context: StudentContext): String {
        val pToken = progresToken.orEmpty()
        val parts = mutableListOf("uuid=${urlEnc(context.uuid)}")
        if (context.wilayaId != null) {
            parts.add("wilaya=${context.wilayaId}")
        }
        if (context.residenceId != null) {
            parts.add("residence=${context.residenceId}")
        }
        parts.add("token=${urlEnc(pToken)}")
        return parts.joinToString("&")
    }

    private fun urlEnc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun checkHiddenBookingFailure(json: JSONObject?): String? {
        if (json == null) return null
        if (json.has("success") && !json.optBoolean("success", true)) {
            return json.optString("message", "").ifEmpty {
                json.optString("error", "Échec de réservation")
            }
        }
        val status = json.optString("status", "").lowercase()
        if (status == "error" || status == "failed") {
            return json.optString("message", "").ifEmpty {
                json.optString("error", "Échec de réservation")
            }
        }
        val err = json.optString("error", "").trim()
        if (err.isNotEmpty() && err != "null") {
            return err
        }
        return null
    }

    private fun isDuplicateMessage(lower: String): Boolean =
        DUPLICATE_PATTERNS.any { lower.contains(it) }

    private fun parseJsonObjectOrThrow(body: String, context: String): JSONObject {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) {
            throw NetworkServerException("Réponse serveur invalide ($context).")
        }
        return try {
            JSONObject(trimmed)
        } catch (e: Exception) {
            throw NetworkServerException("Réponse serveur invalide ($context).", e)
        }
    }

    private fun safeJsonObjectOrNull(body: String): JSONObject? {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            null
        }
    }

    private fun safeJsonArrayOrNull(body: String): JSONArray? {
        val trimmed = body.trim()
        if (!trimmed.startsWith("[")) return null
        return try {
            JSONArray(trimmed)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseFirstJsonObject(body: String): JSONObject? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("[") -> safeJsonArrayOrNull(trimmed)?.optJSONObject(0)
            trimmed.startsWith("{") -> safeJsonObjectOrNull(trimmed)
            else -> null
        }
    }

    private fun extractJsonArray(body: String): JSONArray? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("[") -> safeJsonArrayOrNull(trimmed)
            trimmed.startsWith("{") -> safeJsonObjectOrNull(trimmed)?.optJSONArray("data")
            else -> null
        }
    }

    private fun extractArrayFromKeys(body: String, keys: List<String>): JSONArray? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("[")) return safeJsonArrayOrNull(trimmed)
        if (!trimmed.startsWith("{")) return null
        val obj = safeJsonObjectOrNull(trimmed) ?: return null
        for (key in keys) {
            val direct = obj.optJSONArray(key)
            if (direct != null) return direct
        }
        val dataObj = obj.optJSONObject("data")
        if (dataObj != null) {
            for (key in keys) {
                val nested = dataObj.optJSONArray(key)
                if (nested != null) return nested
            }
        }
        return null
    }

    private fun extractResidenceFromHebergementArray(arr: JSONArray?, yearId: Int): Int? {
        if (arr == null || arr.length() == 0) return null
        var fallback: Int? = null
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val resId = optPositiveIntAny(item, "idResidance")
                ?: optPositiveIntAny(item, "idResidence")
                ?: continue
            if (fallback == null) fallback = resId
            if (optPositiveIntAny(item, "idAnneeAcademique") == yearId) {
                return resId
            }
        }
        return fallback
    }

    private fun parseWilayaId(body: String): Int? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        val unquoted = trimmed.removeSurrounding("\"").trim()
        unquoted.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
        if (trimmed.startsWith("{")) {
            val obj = safeJsonObjectOrNull(trimmed) ?: return null
            optPositiveIntAny(obj, "id")?.let { return it }
            optPositiveIntAny(obj, "wilayaId")?.let { return it }
            optPositiveIntAny(obj, "codeWilaya")?.let { return it }
            optPositiveIntAny(obj, "data")?.let { return it }
            obj.optJSONObject("data")?.let { nested ->
                optPositiveIntAny(nested, "id")?.let { return it }
                optPositiveIntAny(nested, "wilayaId")?.let { return it }
            }
        } else if (trimmed.startsWith("[")) {
            val arr = safeJsonArrayOrNull(trimmed) ?: return null
            if (arr.length() > 0) {
                when (val first = arr.opt(0)) {
                    is Number -> first.toInt().takeIf { it > 0 }?.let { return it }
                    is String -> first.trim().removeSurrounding("\"").trim().toIntOrNull()?.takeIf { it > 0 }?.let { return it }
                    is JSONObject -> {
                        optPositiveIntAny(first, "id")?.let { return it }
                        optPositiveIntAny(first, "wilayaId")?.let { return it }
                        optPositiveIntAny(first, "codeWilaya")?.let { return it }
                    }
                }
            }
        }
        return null
    }

    private fun optPositiveIntAny(json: JSONObject, key: String): Int? {
        if (!json.has(key) || json.isNull(key)) return null
        return when (val raw = json.opt(key)) {
            is Number -> raw.toInt().takeIf { it > 0 }
            is String -> raw.trim().removeSurrounding("\"").trim().toIntOrNull()?.takeIf { it > 0 }
            else -> null
        }
    }

    private fun extractErrorDetail(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        val extracted = try {
            if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                obj.optString("message", "").ifEmpty { obj.optString("error", "") }.trim().ifEmpty { trimmed }
            } else {
                trimmed
            }
        } catch (_: Exception) {
            trimmed
        }
        return extracted.replace(Regex("\\s+"), " ").trim().take(160)
    }

    companion object {
        const val HMAC_SECRET = "pUzHUW2WX54uCzhO8JC2eQ6g1Ol21upw"
        const val USER_AGENT = "okhttp/4.9.2 Webetu/2.5.0"
        const val DEFAULT_BASE_ONOU = "https://gs-api.onou.dz"
        val DEFAULT_PROGRES_HOSTS = listOf(
            "https://progres.mesrs.dz",
            "https://api-webetu.mesrs.dz"
        )
        private const val MAX_ATTEMPTS_PER_HOST = 2
        private const val MAX_ONOU_ATTEMPTS = 3
        private const val MAX_RESERVATION_PAGES = 5
        private val RETRY_DELAYS_MS = longArrayOf(500L, 1500L, 3000L)

        private val DUPLICATE_PATTERNS = listOf(
            "duplicate",
            "déjà une réservation",
            "deja une reservation",
            "déjà réservé",
            "deja reserve",
            "already reserved",
            "محجوز",
            "مسبقا"
        )
    }
}
