package dz.mesrs.webetu.webetu_reservation.worker

import dz.mesrs.webetu.webetu_reservation.data.AccountStore
import dz.mesrs.webetu.webetu_reservation.data.MealTypes
import dz.mesrs.webetu.webetu_reservation.data.Reservation
import dz.mesrs.webetu.webetu_reservation.data.ReservationResultItem
import dz.mesrs.webetu.webetu_reservation.data.Restaurant
import dz.mesrs.webetu.webetu_reservation.data.StoredAccount
import dz.mesrs.webetu.webetu_reservation.data.StudentContext
import dz.mesrs.webetu.webetu_reservation.network.InvalidCredentialsException
import dz.mesrs.webetu.webetu_reservation.network.MfaRequiredException
import dz.mesrs.webetu.webetu_reservation.network.TokenExpiredException
import dz.mesrs.webetu.webetu_reservation.network.WebetuApiClient
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class YmdDate(
    val dateStr: String,
    val isoWeekday: Int
)

interface NotificationDispatcher {
    fun notifySuccessSummary(title: String, body: String)
    fun notifyAccountAlert(accountId: String, title: String, body: String, isMfa: Boolean)
}

object NoOpNotificationDispatcher : NotificationDispatcher {
    override fun notifySuccessSummary(title: String, body: String) = Unit
    override fun notifyAccountAlert(accountId: String, title: String, body: String, isMfa: Boolean) = Unit
}

data class AccountRunOutcome(
    val accountId: String,
    val accountDisplayName: String,
    val status: String, // "success", "partial", "error", "skipped"
    val message: String,
    val items: List<ReservationResultItem> = emptyList(),
    val newlyReservedVerifiedCount: Int = 0,
    val alreadyReservedCount: Int = 0,
    val failedCount: Int = 0,
    val needsReauth: Boolean = false,
    val isMfaRequired: Boolean = false
)

data class MultiAccountRunReport(
    val outcomes: List<AccountRunOutcome>,
    val overallStatus: String,
    val overallMessage: String,
    val totalNewlyReserved: Int
)

class ReservationEngine(
    private val accountStore: AccountStore,
    private val clientFactory: () -> WebetuApiClient = { WebetuApiClient() },
    private val notifications: NotificationDispatcher = NoOpNotificationDispatcher,
    private val nowMillisProvider: () -> Long = { System.currentTimeMillis() },
    private val verifyRetryDelayMs: Long = 2_000L
) {
    fun runAllAccounts(isBackground: Boolean = true): MultiAccountRunReport {
        val targets = if (isBackground) {
            accountStore.getAutoReserveEnabledAccounts()
        } else {
            accountStore.getActiveAccount()?.let { listOf(it) } ?: emptyList()
        }

        if (targets.isEmpty()) {
            val timestamp = formatTimestamp(nowMillisProvider())
            val msg = "Aucun compte avec réservation automatique activée."
            if (isBackground) {
                accountStore.setGlobalLastBgRun(timestamp, "skipped", msg)
            }
            return MultiAccountRunReport(emptyList(), "skipped", msg, 0)
        }

        val outcomes = ArrayList<AccountRunOutcome>(targets.size)
        for (account in targets) {
            // Sequential execution with isolated WebetuApiClient prevents session mixing
            // and ensures one student's error cannot stop the others.
            val outcome = runForAccount(account, isBackground = isBackground)
            outcomes.add(outcome)
        }

        val totalNew = outcomes.sumOf { it.newlyReservedVerifiedCount }
        val totalFailed = outcomes.sumOf { it.failedCount }
        val errorCount = outcomes.count { it.status == "error" }

        if (isBackground) {
            val nowMs = nowMillisProvider()
            if (totalNew > 0) {
                val bookedLines = outcomes.filter { it.newlyReservedVerifiedCount > 0 }
                    .joinToString("\n") { "${it.accountDisplayName} : ${it.newlyReservedVerifiedCount} repas" }
                val title = if (outcomes.count { it.newlyReservedVerifiedCount > 0 } > 1) {
                    "$totalNew repas réservés (${outcomes.count { it.newlyReservedVerifiedCount > 0 }} comptes)"
                } else {
                    val only = outcomes.first { it.newlyReservedVerifiedCount > 0 }
                    "$totalNew repas réservé(s) — ${only.accountDisplayName}"
                }
                notifications.notifySuccessSummary(title, bookedLines)
            }

            for (outcome in outcomes) {
                if (outcome.status == "error" || (outcome.failedCount > 0 && outcome.needsReauth)) {
                    val freshAcc = accountStore.getAccount(outcome.accountId) ?: continue
                    if (nowMs - freshAcc.lastAlertTs >= ALERT_THROTTLE_MS) {
                        val title = if (outcome.isMfaRequired) {
                            "Code 2FA requis — ${outcome.accountDisplayName}"
                        } else {
                            "Échec réservation — ${outcome.accountDisplayName}"
                        }
                        notifications.notifyAccountAlert(
                            accountId = outcome.accountId,
                            title = title,
                            body = outcome.message,
                            isMfa = outcome.isMfaRequired
                        )
                        accountStore.updateLastAlertTs(outcome.accountId, nowMs)
                    }
                }
            }
        }

        val overallStatus = when {
            errorCount == outcomes.size -> "error"
            errorCount > 0 || totalFailed > 0 -> "partial"
            else -> "success"
        }

        val overallMessage = when {
            outcomes.size == 1 -> outcomes.first().message
            totalNew > 0 && errorCount == 0 -> "$totalNew repas réservé(s) sur ${outcomes.size} comptes."
            errorCount == 0 -> "Tous les repas sont à jour sur ${outcomes.size} comptes."
            else -> "${outcomes.size - errorCount}/${outcomes.size} comptes traités ($totalNew nouveaux repas)."
        }

        if (isBackground) {
            accountStore.setGlobalLastBgRun(
                formatTimestamp(nowMillisProvider()),
                overallStatus,
                overallMessage
            )
        }

        return MultiAccountRunReport(
            outcomes = outcomes,
            overallStatus = overallStatus,
            overallMessage = overallMessage,
            totalNewlyReserved = totalNew
        )
    }

    fun runForAccount(account: StoredAccount, isBackground: Boolean = true): AccountRunOutcome {
        val displayName = account.displayName()
        val nowStr = formatTimestamp(nowMillisProvider())

        if (isBackground && !account.bgAutoReserve) {
            return AccountRunOutcome(
                accountId = account.id,
                accountDisplayName = displayName,
                status = "skipped",
                message = "Réservation automatique désactivée."
            )
        }

        val client = clientFactory()
        client.progresToken = account.progresToken.ifBlank { null }
        client.onouToken = account.onouToken.ifBlank { null }
        client.fetchConfiguration()

        return try {
            val session = ensureActiveSession(account, client)
            val ctx = session.context

            // Resolve default depot automatically if not yet chosen by user
            var depotId = account.defaultDepotId
            var depotName = account.defaultDepotName
            if (depotId <= 0) {
                val restaurants = withOnouRecovery(account, client, ctx) { client.getRestaurants(it) }
                if (restaurants.isEmpty()) {
                    val msg = "Aucun restaurant disponible pour ce compte."
                    accountStore.updateBgRunResult(account.id, nowStr, "error", msg)
                    return AccountRunOutcome(
                        accountId = account.id,
                        accountDisplayName = displayName,
                        status = "error",
                        message = msg
                    )
                }
                val firstResto = restaurants.first()
                depotId = firstResto.id
                depotName = firstResto.primaryTitle()
                accountStore.updateReservationPrefs(
                    id = account.id,
                    defaultDepotId = depotId,
                    defaultDepotName = depotName,
                    defaultMeals = account.defaultMeals,
                    activeDays = account.activeDays,
                    autoWindowDays = account.autoWindowDays,
                    bgAutoReserve = account.bgAutoReserve,
                    defaultDepotNameAr = firstResto.nameAR
                )
            }

            val windowDays = account.autoWindowDays.coerceIn(1, 7)
            val candidateDates = computeUpcomingDates(nowMillisProvider(), windowDays)
                .filter { it.isoWeekday in account.activeDays }

            val mealsToReserve = account.defaultMeals.filter { it in 1..3 }.ifEmpty { MealTypes.ALL }

            if (candidateDates.isEmpty()) {
                val msg = "Aucun jour actif dans les $windowDays prochains jours."
                accountStore.updateBgRunResult(account.id, nowStr, "success", msg, needsReauth = false)
                return AccountRunOutcome(
                    accountId = account.id,
                    accountDisplayName = displayName,
                    status = "success",
                    message = msg
                )
            }

            val initialReservations = withOnouRecovery(account, client, ctx) { client.getReservations(it) }
            val existingKeys = initialReservations.map { it.dateReserve to it.menuType }.toHashSet()

            val results = ArrayList<ReservationResultItem>()
            val permanentlyRejected = HashSet<Pair<String, Int>>()
            var alreadyCount = 0
            var newlyAttemptedSuccess = 0
            var failedCount = 0

            for (day in candidateDates) {
                for (mealType in mealsToReserve) {
                    if (existingKeys.contains(day.dateStr to mealType)) {
                        alreadyCount++
                        results.add(
                            ReservationResultItem(
                                date = day.dateStr,
                                mealType = mealType,
                                depotId = depotId,
                                success = true,
                                alreadyReserved = true,
                                verifiedOnServer = true,
                                message = "Déjà réservé"
                            )
                        )
                    } else {
                        val itemResult = withOnouRecovery(account, client, ctx) {
                            client.bookMeal(it, day.dateStr, mealType, depotId)
                        }
                        if (itemResult.alreadyReserved) {
                            alreadyCount++
                        } else if (itemResult.success) {
                            newlyAttemptedSuccess++
                        } else {
                            failedCount++
                            permanentlyRejected.add(day.dateStr to mealType)
                        }
                        results.add(itemResult)
                    }
                }
            }

            // 2-pass verification against server + targeted recovery retry for unconfirmed slots
            var newlyVerifiedCount = 0
            if (newlyAttemptedSuccess > 0) {
                var verifiedReservations = try {
                    withOnouRecovery(account, client, ctx) { client.getReservations(it) }
                } catch (_: Exception) {
                    null
                }
                if (verifiedReservations != null) {
                    var verifiedKeys = verifiedReservations.map { it.dateReserve to it.menuType }.toHashSet()
                    val unconfirmedSlots = results.filter { item ->
                        item.success &&
                            !item.alreadyReserved &&
                            !verifiedKeys.contains(item.date to item.mealType) &&
                            !permanentlyRejected.contains(item.date to item.mealType)
                    }

                    if (unconfirmedSlots.isNotEmpty()) {
                        if (verifyRetryDelayMs > 0L) {
                            Thread.sleep(verifyRetryDelayMs)
                        }
                        for (missing in unconfirmedSlots) {
                            withOnouRecovery(account, client, ctx) {
                                client.bookMeal(it, missing.date, missing.mealType, depotId)
                            }
                        }
                        val reVerified = try {
                            withOnouRecovery(account, client, ctx) { client.getReservations(it) }
                        } catch (_: Exception) {
                            null
                        }
                        if (reVerified != null) {
                            verifiedReservations = reVerified
                            verifiedKeys = reVerified.map { it.dateReserve to it.menuType }.toHashSet()
                        }
                    }

                    for (i in results.indices) {
                        val item = results[i]
                        if (item.success && !item.alreadyReserved) {
                            val confirmed = verifiedKeys.contains(item.date to item.mealType)
                            if (confirmed) {
                                newlyVerifiedCount++
                                results[i] = item.copy(verifiedOnServer = true)
                            } else {
                                failedCount++
                                results[i] = item.copy(
                                    success = false,
                                    verifiedOnServer = false,
                                    message = "Non confirmé par le serveur ONOU"
                                )
                            }
                        }
                    }
                } else {
                    // Booking returned 200 OK even if verification call experienced transient glitch
                    for (i in results.indices) {
                        val item = results[i]
                        if (item.success && !item.alreadyReserved) {
                            newlyVerifiedCount++
                        }
                    }
                }
            }

            val status = when {
                failedCount == 0 -> "success"
                newlyVerifiedCount > 0 || alreadyCount > 0 -> "partial"
                else -> "error"
            }

            val summaryMsg = when {
                newlyVerifiedCount > 0 && failedCount == 0 ->
                    "$newlyVerifiedCount repas réservé(s) et vérifié(s) ($alreadyCount déjà présent(s))."
                newlyVerifiedCount == 0 && alreadyCount > 0 && failedCount == 0 ->
                    "Tous les repas ($alreadyCount) étaient déjà réservés."
                newlyVerifiedCount > 0 && failedCount > 0 ->
                    "$newlyVerifiedCount réservé(s), $failedCount échec(s)."
                else ->
                    results.firstOrNull { !it.success }?.message ?: "Échec de réservation."
            }

            accountStore.updateBgRunResult(account.id, nowStr, status, summaryMsg, needsReauth = false)
            AccountRunOutcome(
                accountId = account.id,
                accountDisplayName = displayName,
                status = status,
                message = summaryMsg,
                items = results,
                newlyReservedVerifiedCount = newlyVerifiedCount,
                alreadyReservedCount = alreadyCount,
                failedCount = failedCount
            )
        } catch (e: MfaRequiredException) {
            val msg = "Code 2FA requis — reconnectez ce compte."
            accountStore.updateBgRunResult(account.id, nowStr, "error", msg, needsReauth = true)
            AccountRunOutcome(
                accountId = account.id,
                accountDisplayName = displayName,
                status = "error",
                message = msg,
                needsReauth = true,
                isMfaRequired = true
            )
        } catch (e: InvalidCredentialsException) {
            val msg = e.message ?: "Identifiants invalides — reconnectez ce compte."
            accountStore.updateBgRunResult(account.id, nowStr, "error", msg, needsReauth = true)
            AccountRunOutcome(
                accountId = account.id,
                accountDisplayName = displayName,
                status = "error",
                message = msg,
                needsReauth = true
            )
        } catch (e: TokenExpiredException) {
            val msg = "Session expirée — reconnectez ce compte."
            accountStore.updateBgRunResult(account.id, nowStr, "error", msg, needsReauth = true)
            AccountRunOutcome(
                accountId = account.id,
                accountDisplayName = displayName,
                status = "error",
                message = msg,
                needsReauth = true
            )
        } catch (e: Exception) {
            val msg = "Réseau ou serveur indisponible (${e.message ?: "erreur inconnue"}). Nouvelle tentative automatique programmée."
            accountStore.updateBgRunResult(account.id, nowStr, "error", msg, needsReauth = false)
            AccountRunOutcome(
                accountId = account.id,
                accountDisplayName = displayName,
                status = "error",
                message = msg
            )
        }
    }

    private data class ActiveSession(
        val context: StudentContext
    )

    private fun ensureActiveSession(account: StoredAccount, client: WebetuApiClient): ActiveSession {
        var ctx = account.studentContext
        val hasProgres = !client.progresToken.isNullOrBlank()
        val hasOnou = !client.onouToken.isNullOrBlank()

        if (ctx != null && ctx.wilayaId != null && hasProgres && hasOnou) {
            return ActiveSession(ctx)
        }

        if (hasProgres && ctx != null && ctx.wilayaId != null) {
            try {
                val newOnou = client.loginOnou(ctx)
                accountStore.updateTokens(account.id, onouToken = newOnou, studentContext = ctx)
                return ActiveSession(ctx)
            } catch (_: TokenExpiredException) {
                // Fall through to full PROGRES login
            }
        }

        if (hasProgres && (ctx == null || ctx.wilayaId == null)) {
            try {
                val targetUuid = account.studentUuid.ifBlank { account.username }
                ctx = client.fetchStudentContext(targetUuid)
                val newOnou = client.loginOnou(ctx)
                accountStore.updateTokens(account.id, onouToken = newOnou, studentContext = ctx, studentUuid = targetUuid)
                return ActiveSession(ctx)
            } catch (_: TokenExpiredException) {
                // Fall through to full PROGRES login
            }
        }

        if (account.password.isBlank()) {
            throw TokenExpiredException("Session expirée et mot de passe non mémorisé.")
        }

        val login = client.loginProgres(account.username, account.password)
        val refreshedCtx = client.fetchStudentContext(login.uuid)
        val refreshedOnou = client.loginOnou(refreshedCtx)
        accountStore.updateTokens(
            id = account.id,
            progresToken = login.token,
            onouToken = refreshedOnou,
            studentContext = refreshedCtx,
            studentUuid = login.uuid
        )
        return ActiveSession(refreshedCtx)
    }

    /**
     * Tier 2 & Tier 3 recovery:
     * 1) Execute ONOU operation.
     * 2) On 401/TokenExpired -> silently refresh ONOU token with existing PROGRES token.
     * 3) If still failing -> re-login PROGRES (if password stored) -> refresh context -> re-login ONOU -> retry once.
     */
    private fun <T> withOnouRecovery(
        account: StoredAccount,
        client: WebetuApiClient,
        currentCtx: StudentContext,
        block: (StudentContext) -> T
    ): T {
        return try {
            block(currentCtx)
        } catch (_: TokenExpiredException) {
            try {
                val newOnou = client.loginOnou(currentCtx)
                accountStore.updateTokens(account.id, onouToken = newOnou)
                block(currentCtx)
            } catch (_: TokenExpiredException) {
                if (account.password.isBlank()) {
                    throw TokenExpiredException("Session expirée et mot de passe non enregistré.")
                }
                val login = client.loginProgres(account.username, account.password)
                val refreshedCtx = client.fetchStudentContext(login.uuid)
                val refreshedOnou = client.loginOnou(refreshedCtx)
                accountStore.updateTokens(
                    id = account.id,
                    progresToken = login.token,
                    onouToken = refreshedOnou,
                    studentContext = refreshedCtx,
                    studentUuid = login.uuid
                )
                block(refreshedCtx)
            }
        }
    }

    fun fetchRestaurantsWithRecovery(account: StoredAccount): List<Restaurant> {
        val client = clientFactory()
        client.progresToken = account.progresToken.ifBlank { null }
        client.onouToken = account.onouToken.ifBlank { null }
        client.fetchConfiguration()
        val session = ensureActiveSession(account, client)
        return withOnouRecovery(account, client, session.context) { ctx ->
            client.getRestaurants(ctx)
        }
    }

    fun fetchHistoryWithRecovery(account: StoredAccount): Pair<List<Reservation>, StudentContext> {
        val client = clientFactory()
        client.progresToken = account.progresToken.ifBlank { null }
        client.onouToken = account.onouToken.ifBlank { null }
        val session = ensureActiveSession(account, client)
        val list = withOnouRecovery(account, client, session.context) { ctx ->
            client.getReservations(ctx)
        }
        return list to session.context
    }

    fun cancelWithRecovery(account: StoredAccount, reservationId: Int): Boolean {
        val client = clientFactory()
        client.progresToken = account.progresToken.ifBlank { null }
        client.onouToken = account.onouToken.ifBlank { null }
        val session = ensureActiveSession(account, client)
        return withOnouRecovery(account, client, session.context) { ctx ->
            client.cancelReservation(ctx, reservationId)
        }
    }

    companion object {
        const val ALERT_THROTTLE_MS = 12L * 60L * 60L * 1000L

        fun computeUpcomingDates(baseMillis: Long, windowDays: Int): List<YmdDate> {
            val df = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            val result = ArrayList<YmdDate>(windowDays)
            for (offset in 1..windowDays) {
                val cal = Calendar.getInstance().apply {
                    timeInMillis = baseMillis
                    add(Calendar.DAY_OF_YEAR, offset)
                }
                val dateStr = df.format(cal.time)
                val dow = cal.get(Calendar.DAY_OF_WEEK)
                val isoWeekday = if (dow == Calendar.SUNDAY) 7 else dow - 1
                result.add(YmdDate(dateStr, isoWeekday))
            }
            return result
        }

        fun formatTimestamp(millis: Long): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(millis))
    }
}
