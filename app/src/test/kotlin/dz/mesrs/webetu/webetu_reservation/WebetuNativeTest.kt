package dz.mesrs.webetu.webetu_reservation

import dz.mesrs.webetu.webetu_reservation.data.AccountStore
import dz.mesrs.webetu.webetu_reservation.data.Base64Compat
import dz.mesrs.webetu.webetu_reservation.data.FlutterPrefsMigrator
import dz.mesrs.webetu.webetu_reservation.data.InMemoryKeyValueStorage
import dz.mesrs.webetu.webetu_reservation.data.MealTypes
import dz.mesrs.webetu.webetu_reservation.data.PlaintextTestCipher
import dz.mesrs.webetu.webetu_reservation.data.Reservation
import dz.mesrs.webetu.webetu_reservation.data.SecretCipher
import dz.mesrs.webetu.webetu_reservation.data.StoredAccount
import dz.mesrs.webetu.webetu_reservation.data.StudentContext
import org.json.JSONObject
import dz.mesrs.webetu.webetu_reservation.network.HttpResponse
import dz.mesrs.webetu.webetu_reservation.network.HttpTransport
import dz.mesrs.webetu.webetu_reservation.network.InvalidCredentialsException
import dz.mesrs.webetu.webetu_reservation.network.MfaRequiredException
import dz.mesrs.webetu.webetu_reservation.network.NetworkServerException
import dz.mesrs.webetu.webetu_reservation.network.UrlConnectionHttpTransport
import dz.mesrs.webetu.webetu_reservation.network.WebetuApiClient
import dz.mesrs.webetu.webetu_reservation.update.AppUpdater
import dz.mesrs.webetu.webetu_reservation.worker.NotificationDispatcher
import dz.mesrs.webetu.webetu_reservation.worker.ReservationEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.ObjectOutputStream
import java.net.InetSocketAddress
import java.util.Calendar
import java.util.TimeZone

class WebetuNativeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeTransport(
        private val handler: (RecordedRequest) -> HttpResponse
    ) : HttpTransport {
        val requests = mutableListOf<RecordedRequest>()

        override fun execute(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: String?,
            timeoutMs: Int
        ): HttpResponse {
            val req = RecordedRequest(method, url, headers, body, timeoutMs)
            requests.add(req)
            return handler(req)
        }
    }

    private data class RecordedRequest(
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val body: String?,
        val timeoutMs: Int
    )

    private class RecordingNotifications : NotificationDispatcher {
        val summaries = mutableListOf<Pair<String, String>>()
        val alerts = mutableListOf<Triple<String, String, Boolean>>() // accountId, title, isMfa

        override fun notifySuccessSummary(title: String, body: String) {
            summaries.add(title to body)
        }

        override fun notifyAccountAlert(accountId: String, title: String, body: String, isMfa: Boolean) {
            alerts.add(Triple(accountId, title, isMfa))
        }
    }

    private class TrackingCipher : SecretCipher {
        var encryptCalls = 0
        var decryptCalls = 0
        override fun encrypt(plaintext: String): String {
            if (plaintext.isEmpty()) return ""
            encryptCalls++
            return "enc_v1_mock:$plaintext"
        }

        override fun decrypt(stored: String): String {
            if (stored.isEmpty()) return ""
            decryptCalls++
            return stored.removePrefix("enc_v1_mock:")
        }
    }

    private fun testContext(uuid: String = "202311112222", name: String = "AMINE TEST"): StudentContext =
        StudentContext(
            uuid = uuid,
            studentName = name,
            anneeAcademiqueId = 2025,
            diaId = 9001,
            wilayaId = 25,
            residenceId = 401
        )

    private fun noDelayClient(transport: HttpTransport): WebetuApiClient =
        WebetuApiClient(
            transport = transport,
            clockSeconds = { 1700000000L },
            nonceGenerator = { "0123456789abcdef0123456789abcdef" },
            sleeper = { }
        )

    // 1. HMAC header generation & raw PROGRES authorization header
    @Test
    fun test01_hmacSignatureAndRawProgresHeader() {
        val transport = FakeTransport { HttpResponse(200, """{"id": 2025}""") }
        val client = noDelayClient(transport)
        val headers = client.generateHmacHeaders("""{"a":1}""")
        assertEquals("1700000000", headers["X-Timestamp"])
        assertEquals("0123456789abcdef0123456789abcdef", headers["X-Nonce"])
        assertEquals(64, headers["X-Signature"]?.length)
        assertTrue(headers["X-Signature"]!!.all { it in '0'..'9' || it in 'a'..'f' })

        client.progresToken = "jwt.raw.token"
        client.fetchConfiguration()
        val req = transport.requests.first()
        assertFalse(req.headers.containsKey("authorization")) // config endpoint is unauthenticated

        // Authenticated PROGRES call checks raw token without Bearer prefix
        val authTransport = FakeTransport { req ->
            when {
                req.url.endsWith("/AnneeAcademiqueEncours") -> HttpResponse(200, """{"id":2025}""")
                req.url.endsWith("/dia") -> HttpResponse(200, """{"id":55,"hebergement":[{"idAnneeAcademique":2025,"idResidance":12}]}""")
                req.url.contains("/wilayaInscription/") -> HttpResponse(200, """{"id":25}""")
                else -> HttpResponse(404, "")
            }
        }
        val authClient = noDelayClient(authTransport).apply { progresToken = "jwt.raw.token" }
        val ctx = authClient.fetchStudentContext("20230001")
        assertEquals(2025, ctx.anneeAcademiqueId)
        assertEquals("jwt.raw.token", authTransport.requests.first().headers["authorization"])
        assertFalse(authTransport.requests.first().headers["authorization"]!!.startsWith("Bearer "))
    }

    // 2. PROGRES host failover when primary host fails
    @Test
    fun test02_progresFailoverToBackupHost() {
        val transport = FakeTransport { req ->
            if (req.url.startsWith("https://progres.mesrs.dz")) {
                throw IOException("Connection reset by peer")
            }
            HttpResponse(200, """{"token":"backup.jwt","uuid":"20239999"}""")
        }
        val client = noDelayClient(transport)
        val login = client.loginProgres("20239999", "secret")
        assertEquals("backup.jwt", login.token)
        assertTrue(transport.requests.any { it.url.startsWith("https://progres.mesrs.dz") })
        assertTrue(transport.requests.any { it.url.startsWith("https://api-webetu.mesrs.dz") })
    }

    // 3. Configuration discovery probes new PROGRES host before adopting
    @Test
    fun test03_configurationIgnoresDeadRemoteProgresHost() {
        val transport = FakeTransport { req ->
            when (req.url) {
                "https://progres.mesrs.dz/api/infos/configuration" ->
                    HttpResponse(
                        200,
                        """{"urlApiProgres":"https://dead-mirror.mesrs.dz","urlApiOnou":"https://new-onou.onou.dz/"}"""
                    )
                "https://dead-mirror.mesrs.dz/api/infos/configuration" ->
                    throw IOException("Host unreachable")
                else -> HttpResponse(404, "")
            }
        }
        val client = noDelayClient(transport)
        client.fetchConfiguration()
        assertFalse(client.progresHosts.contains("https://dead-mirror.mesrs.dz"))
        assertEquals("https://new-onou.onou.dz", client.baseOnou)
    }

    // 4. 2FA detection & wrong credentials exceptions
    @Test
    fun test04_loginMfaRequiredAndInvalidCredentials() {
        val mfaTransport = FakeTransport { req ->
            val body = req.body.orEmpty()
            if (body.contains("mfaKey")) {
                HttpResponse(200, """{"token":"mfa.jwt","uuid":"u1"}""")
            } else {
                HttpResponse(400, """{"error":"mfaKey is required"}""")
            }
        }
        val client = noDelayClient(mfaTransport)
        try {
            client.loginProgres("u1", "pass123")
            fail("Expected MfaRequiredException")
        } catch (_: MfaRequiredException) {
            // Expected
        }
        val res = client.loginProgres("u1", "pass123", mfaCode = "654321")
        assertEquals("mfa.jwt", res.token)

        val badTransport = FakeTransport { HttpResponse(401, """{"error":"Unauthorized"}""") }
        val badClient = noDelayClient(badTransport)
        try {
            badClient.loginProgres("u1", "wrong")
            fail("Expected InvalidCredentialsException")
        } catch (_: InvalidCredentialsException) {
            // Expected
        }
    }

    // 5. StudentContext fallback to demandesHebregement + array DIA + integer wilaya
    @Test
    fun test05_studentContextHebergementFallback() {
        val transport = FakeTransport { req ->
            when {
                req.url.endsWith("/AnneeAcademiqueEncours") -> HttpResponse(200, """{"id": 31}""")
                req.url.endsWith("/dia") -> HttpResponse(
                    200,
                    """[{"id":777,"individuPrenomLatin":"Karim","individuNomLatin":"Zidani","hebergement":[]}]"""
                )
                req.url.endsWith("/demandesHebregement") -> HttpResponse(
                    200,
                    """[{"idAnneeAcademique":31,"idResidence":888}]"""
                )
                req.url.endsWith("/wilayaInscription/777") -> HttpResponse(200, "16")
                else -> HttpResponse(404, "")
            }
        }
        val client = noDelayClient(transport).apply { progresToken = "p.tok" }
        val ctx = client.fetchStudentContext("20235555")
        assertEquals("Karim Zidani", ctx.studentName)
        assertEquals(777, ctx.diaId)
        assertEquals(888, ctx.residenceId)
        assertEquals(16, ctx.wilayaId)
    }

    // 6. Tier 2 recovery: ONOU token expires, refreshes silently via loginOnou without password/2FA
    @Test
    fun test06_silentOnouRefreshWorksWithoutPassword() {
        val cal = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 7, 9, 0, 0) }
        var onouTokenExpired = true
        var booked = false
        val transport = FakeTransport { req ->
            when {
                req.url.contains("/api/infos/configuration") -> HttpResponse(200, "{}")
                req.url.contains("/api/loginpwebetu") -> {
                    onouTokenExpired = false
                    HttpResponse(200, """{"token":"fresh.onou.jwt"}""")
                }
                req.url.contains("/api/meal-reservations/student") -> {
                    if (onouTokenExpired) {
                        HttpResponse(401, """{"error":"token expired"}""")
                    } else if (!booked) {
                        HttpResponse(200, """{"data":[]}""")
                    } else {
                        HttpResponse(200, """{"data":[{"id":1,"date_reserve":"2026-12-08","menu_type":2,"candelete":1}]}""")
                    }
                }
                req.url.contains("/api/reservemeal") -> {
                    booked = true
                    HttpResponse(200, """{"success":true}""")
                }
                else -> HttpResponse(404, "")
            }
        }

        val store = AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher())
        // Note: empty password (2FA account or not remembered)
        val acc = store.upsertAccount(
            StoredAccount(
                id = "u2fa",
                username = "u2fa",
                password = "",
                progresToken = "valid.progres.jwt",
                onouToken = "stale.onou.jwt",
                studentContext = testContext("u2fa"),
                defaultDepotId = 10,
                defaultMeals = listOf(MealTypes.LUNCH),
                activeDays = listOf(1, 2, 3, 4, 5, 6, 7),
                autoWindowDays = 1,
                bgAutoReserve = true
            )
        )

        val engine = ReservationEngine(store, { noDelayClient(transport) }, RecordingNotifications(), { cal.timeInMillis })
        val outcome = engine.runForAccount(acc, isBackground = true)

        assertEquals("success", outcome.status)
        assertFalse(transport.requests.any { it.url.contains("/api/authentication/v1/") })
        assertTrue(transport.requests.any { it.url.contains("/api/loginpwebetu") })
        assertEquals("fresh.onou.jwt", store.getAccount("u2fa")?.onouToken)
    }

    // 7. Tier 3 recovery: both ONOU & PROGRES expire -> full PROGRES login + context + ONOU refresh
    @Test
    fun test07_fullProgresRecoveryOn401() {
        val cal = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 7, 9, 0, 0) }
        var progresValid = false
        var onouValid = false
        var booked = false
        val transport = FakeTransport { req ->
            when {
                req.url.contains("/api/infos/configuration") -> HttpResponse(200, "{}")
                req.url.contains("/api/authentication/v1/") -> {
                    progresValid = true
                    HttpResponse(200, """{"token":"new.progres.jwt","uuid":"u3"}""")
                }
                req.url.endsWith("/AnneeAcademiqueEncours") -> HttpResponse(200, """{"id":2026}""")
                req.url.endsWith("/dia") -> HttpResponse(200, """{"id":301,"hebergement":[{"idAnneeAcademique":2026,"idResidance":99}]}""")
                req.url.contains("/wilayaInscription/") -> HttpResponse(200, """{"id":31}""")
                req.url.contains("/api/loginpwebetu") -> {
                    if (!progresValid) HttpResponse(401, "expired")
                    else {
                        onouValid = true
                        HttpResponse(200, """{"token":"new.onou.jwt"}""")
                    }
                }
                req.url.contains("/api/meal-reservations/student") -> {
                    if (!onouValid) HttpResponse(401, "expired")
                    else if (!booked) HttpResponse(200, """{"data":[]}""")
                    else HttpResponse(200, """{"data":[{"id":2,"date_reserve":"2026-12-08","menu_type":3,"candelete":1}]}""")
                }
                req.url.contains("/api/reservemeal") -> {
                    booked = true
                    HttpResponse(200, """{"success":true}""")
                }
                else -> HttpResponse(404, "")
            }
        }

        val store = AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher())
        val acc = store.upsertAccount(
            StoredAccount(
                id = "u3",
                username = "u3",
                password = "mySecretPassword",
                progresToken = "old.progres",
                onouToken = "old.onou",
                studentContext = testContext("u3"),
                defaultDepotId = 10,
                defaultMeals = listOf(MealTypes.DINNER),
                activeDays = listOf(1, 2, 3, 4, 5, 6, 7),
                autoWindowDays = 1,
                bgAutoReserve = true
            )
        )
        val engine = ReservationEngine(store, { noDelayClient(transport) }, RecordingNotifications(), { cal.timeInMillis })
        val outcome = engine.runForAccount(acc, isBackground = true)

        assertEquals("success", outcome.status)
        val updated = store.getAccount("u3")!!
        assertEquals("new.progres.jwt", updated.progresToken)
        assertEquals("new.onou.jwt", updated.onouToken)
    }

    // 8. Auto-depot selection picks first restaurant when defaultDepotId == 0
    @Test
    fun test08_autoDepotSelectionPersistsFirstRestaurant() {
        val cal = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 7, 9, 0, 0) }
        val bookedDepots = mutableListOf<Int>()
        val transport = FakeTransport { req ->
            when {
                req.url.contains("/api/infos/configuration") -> HttpResponse(200, "{}")
                req.url.contains("/api/getdepotres") -> HttpResponse(
                    200,
                    """{"depots":[{"id":77,"nameFR":"RU MENTOURI","nameAR":"الإقامة منتوري"}]}"""
                )
                req.url.contains("/api/meal-reservations/student") -> {
                    if (bookedDepots.isEmpty()) HttpResponse(200, """{"data":[]}""")
                    else HttpResponse(200, """{"data":[{"id":3,"date_reserve":"2026-12-08","menu_type":2,"candelete":1}]}""")
                }
                req.url.contains("/api/reservemeal") -> {
                    if (req.body?.contains("\\\"idDepot\\\":77") == true || req.body?.contains("\"idDepot\":77") == true) {
                        bookedDepots.add(77)
                    }
                    HttpResponse(200, """{"success":true}""")
                }
                else -> HttpResponse(404, "")
            }
        }
        val store = AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher())
        val acc = store.upsertAccount(
            StoredAccount(
                id = "uDepot",
                username = "uDepot",
                progresToken = "p.tok",
                onouToken = "o.tok",
                studentContext = testContext("uDepot"),
                defaultDepotId = 0,
                defaultMeals = listOf(MealTypes.LUNCH),
                activeDays = listOf(1, 2, 3, 4, 5, 6, 7),
                autoWindowDays = 1,
                bgAutoReserve = true
            )
        )
        val engine = ReservationEngine(store, { noDelayClient(transport) }, RecordingNotifications(), { cal.timeInMillis })
        val outcome = engine.runForAccount(acc)
        assertEquals("success", outcome.status)
        assertTrue(bookedDepots.isNotEmpty())
        assertEquals(77, store.getAccount("uDepot")?.defaultDepotId)
        assertEquals("RU MENTOURI", store.getAccount("uDepot")?.defaultDepotName)
    }

    // 9. Inactive weekday filtering (ISO weekday matching Dart)
    @Test
    fun test09_inactiveWeekdaysAreSkipped() {
        // Choose a Thursday in UTC/local -> +1 day is Friday (ISO 5), +2 days is Saturday (ISO 6)
        val cal = Calendar.getInstance(TimeZone.getDefault()).apply {
            set(2026, Calendar.DECEMBER, 10, 10, 0, 0) // Dec 10, 2026 is Thursday
        }
        val transport = FakeTransport { req ->
            when {
                req.url.contains("/api/infos/configuration") -> HttpResponse(200, "{}")
                else -> HttpResponse(200, """{"data":[]}""")
            }
        }
        val store = AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher())
        val acc = store.upsertAccount(
            StoredAccount(
                id = "uDays",
                username = "uDays",
                progresToken = "p.tok",
                onouToken = "o.tok",
                studentContext = testContext("uDays"),
                defaultDepotId = 5,
                defaultMeals = listOf(MealTypes.LUNCH),
                activeDays = listOf(7, 1, 2, 3, 4), // Sun..Thu only; Fri+Sat skipped
                autoWindowDays = 2,
                bgAutoReserve = true
            )
        )
        val engine = ReservationEngine(
            store,
            { noDelayClient(transport) },
            RecordingNotifications(),
            nowMillisProvider = { cal.timeInMillis }
        )
        val outcome = engine.runForAccount(acc)
        assertEquals("success", outcome.status)
        assertFalse(transport.requests.any { it.url.contains("/api/reservemeal") })
    }

    // 10. Duplicate responses (Arabic / French) & already existing meals are safe
    @Test
    fun test10_duplicateBookingTreatedAsAlreadyReserved() {
        val cal = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 7, 9, 0, 0) } // Monday -> Tue(+1)
        val engine = ReservationEngine(
            AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher()),
            {
                noDelayClient(
                    FakeTransport { req ->
                        when {
                            req.url.contains("/api/infos/configuration") -> HttpResponse(200, "{}")
                            req.url.contains("/api/meal-reservations/student") -> HttpResponse(200, """{"data":[]}""")
                            req.url.contains("/api/reservemeal") -> HttpResponse(400, """{"message":"الوجبة محجوزة مسبقا"}""")
                            else -> HttpResponse(404, "")
                        }
                    }
                )
            },
            nowMillisProvider = { cal.timeInMillis }
        )
        val acc = StoredAccount(
            id = "uDup",
            username = "uDup",
            progresToken = "p.tok",
            onouToken = "o.tok",
            studentContext = testContext("uDup"),
            defaultDepotId = 1,
            defaultMeals = listOf(MealTypes.BREAKFAST),
            activeDays = listOf(2), // Tuesday
            autoWindowDays = 1,
            bgAutoReserve = true
        )
        val out = engine.runForAccount(acc)
        assertEquals("success", out.status)
        assertEquals(1, out.alreadyReservedCount)
        assertEquals(0, out.failedCount)
    }

    // 11. Hidden HTTP 200 error response detected properly
    @Test
    fun test11_hiddenHttp200FailureDetected() {
        val cal = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 7, 9, 0, 0) }
        val transport = FakeTransport { req ->
            when {
                req.url.contains("/api/infos/configuration") -> HttpResponse(200, "{}")
                req.url.contains("/api/meal-reservations/student") -> HttpResponse(200, """{"data":[]}""")
                req.url.contains("/api/reservemeal") -> HttpResponse(200, """{"success":false,"message":"Quota dépassé"}""")
                else -> HttpResponse(404, "")
            }
        }
        val engine = ReservationEngine(
            AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher()),
            { noDelayClient(transport) },
            nowMillisProvider = { cal.timeInMillis }
        )
        val acc = StoredAccount(
            id = "u200Err",
            username = "u200Err",
            progresToken = "p.tok",
            onouToken = "o.tok",
            studentContext = testContext("u200Err"),
            defaultDepotId = 1,
            defaultMeals = listOf(MealTypes.LUNCH),
            activeDays = listOf(2),
            autoWindowDays = 1,
            bgAutoReserve = true
        )
        val out = engine.runForAccount(acc)
        assertEquals("error", out.status)
        assertEquals(1, out.failedCount)
        assertTrue(out.message.contains("Quota dépassé"))
    }

    // 12. 2-pass verification detects phantom 200 OK if reservation is absent from GET verification
    @Test
    fun test12_twoPassServerVerification() {
        val cal = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 7, 9, 0, 0) } // +1 is 2026-12-08
        var fetchCount = 0
        val verifiedTransport = FakeTransport { req ->
            when {
                req.url.contains("/api/infos/configuration") -> HttpResponse(200, "{}")
                req.url.contains("/api/meal-reservations/student") -> {
                    fetchCount++
                    if (fetchCount == 1) {
                        HttpResponse(200, """{"data":[]}""")
                    } else {
                        HttpResponse(
                            200,
                            """{"data":[{"id":1,"date_reserve":"2026-12-08","menu_type":2,"candelete":1}]}"""
                        )
                    }
                }
                req.url.contains("/api/reservemeal") -> HttpResponse(200, """{"success":true}""")
                else -> HttpResponse(404, "")
            }
        }
        val acc = StoredAccount(
            id = "uVer",
            username = "uVer",
            progresToken = "p.tok",
            onouToken = "o.tok",
            studentContext = testContext("uVer"),
            defaultDepotId = 1,
            defaultMeals = listOf(MealTypes.LUNCH),
            activeDays = listOf(2),
            autoWindowDays = 1,
            bgAutoReserve = true
        )
        val passOut = ReservationEngine(
            AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher()),
            { noDelayClient(verifiedTransport) },
            nowMillisProvider = { cal.timeInMillis },
            verifyRetryDelayMs = 0L
        ).runForAccount(acc)
        assertEquals(1, passOut.newlyReservedVerifiedCount)
        assertTrue(passOut.items.first().verifiedOnServer)

        // Phantom 200 where 2nd GET still shows empty
        val phantomTransport = FakeTransport { req ->
            when {
                req.url.contains("/api/infos/configuration") -> HttpResponse(200, "{}")
                req.url.contains("/api/meal-reservations/student") -> HttpResponse(200, """{"data":[]}""")
                req.url.contains("/api/reservemeal") -> HttpResponse(200, """{"success":true}""")
                else -> HttpResponse(404, "")
            }
        }
        val phantomOut = ReservationEngine(
            AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher()),
            { noDelayClient(phantomTransport) },
            nowMillisProvider = { cal.timeInMillis },
            verifyRetryDelayMs = 0L
        ).runForAccount(acc)
        assertEquals(0, phantomOut.newlyReservedVerifiedCount)
        assertEquals(1, phantomOut.failedCount)
        assertFalse(phantomOut.items.first().verifiedOnServer)
    }

    // 13. Alert notification throttle enforces 12-hour cooldown per account
    @Test
    fun test13_alertThrottleSuppressesWithin12Hours() {
        val store = AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher())
        store.upsertAccount(
            StoredAccount(
                id = "uThrottle",
                username = "uThrottle",
                password = "wrong",
                studentContext = testContext("uThrottle"),
                bgAutoReserve = true
            )
        )
        var currentMs = 1_700_000_000_000L
        val notif = RecordingNotifications()
        val transport = FakeTransport { req ->
            if (req.url.contains("/configuration")) HttpResponse(200, "{}")
            else HttpResponse(400, """{"error":"mfaKey is required"}""")
        }
        val engine = ReservationEngine(store, { noDelayClient(transport) }, notif, { currentMs })

        engine.runAllAccounts(isBackground = true)
        assertEquals(1, notif.alerts.size)

        // 4 hours later -> suppressed
        currentMs += 4L * 3600L * 1000L
        engine.runAllAccounts(isBackground = true)
        assertEquals(1, notif.alerts.size)

        // 13 hours after first alert -> sent again
        currentMs += 9L * 3600L * 1000L
        engine.runAllAccounts(isBackground = true)
        assertEquals(2, notif.alerts.size)
    }

    // 14. AppUpdater GitHub JSON parsing & SemVer comparisons
    @Test
    fun test14_updaterReleaseParsingAndSemVer() {
        assertTrue(AppUpdater.isVersionNewer("v2.0.1", "2.0.0"))
        assertTrue(AppUpdater.isVersionNewer("2.1.0", "1.9.9"))
        assertFalse(AppUpdater.isVersionNewer("v2.0.0", "2.0.0"))
        assertFalse(AppUpdater.isVersionNewer("1.4.1", "2.0.0"))

        val sampleJson = """
            {
              "tag_name": "v2.0.0",
              "html_url": "https://github.com/fuih/webetu-apk/releases/tag/v2.0.0",
              "body": "Native Kotlin release",
              "assets": [
                {
                  "name": "WebEtu-Resto-v2.0.0.apk",
                  "size": 4120000,
                  "digest": "sha256:0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF",
                  "browser_download_url": "https://github.com/fuih/webetu-apk/releases/download/v2.0.0/WebEtu-Resto-v2.0.0.apk"
                }
              ]
            }
        """.trimIndent()
        val info = AppUpdater.parseReleaseJson(sampleJson)
        assertNotNull(info)
        assertEquals("2.0.0", info!!.version)
        assertEquals("WebEtu-Resto-v2.0.0.apk", info.apkFileName)
        assertEquals(
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            info.expectedSha256
        )
    }

    // 15. SHA-256 verification succeeds for valid bytes and rejects modified APK bytes
    @Test
    fun test15_updaterSha256Verification() {
        val f = tempFolder.newFile("test_release.apk")
        f.writeBytes("APK_BINARY_CONTENT_V2".toByteArray(Charsets.UTF_8))
        val sha = AppUpdater.computeSha256(f)
        assertEquals(64, sha.length)
        assertTrue(AppUpdater.verifySha256(f, "sha256:$sha"))
        assertFalse(AppUpdater.verifySha256(f, "0".repeat(64)))

        f.appendBytes(byteArrayOf(0x01))
        assertFalse(AppUpdater.verifySha256(f, sha))
    }

    // 16. Multi-account sequential booking with isolated sessions + single grouped notification
    @Test
    fun test16_multiAccountSequentialIsolatedBooking() {
        val cal = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 7, 9, 0, 0) }
        val reservationsByUuid = mapOf("uA" to mutableSetOf<String>(), "uB" to mutableSetOf<String>())
        val bookedByUuid = mutableListOf<Pair<String, String>>()

        val transport = FakeTransport { req ->
            when {
                req.url.contains("/configuration") -> HttpResponse(200, "{}")
                req.url.contains("/meal-reservations/student") -> {
                    val uuid = if (req.url.contains("uuid=uA")) "uA" else "uB"
                    val expectedAuth = if (uuid == "uA") "Bearer onouA" else "Bearer onouB"
                    assertEquals(expectedAuth, req.headers["authorization"])
                    val listJson = reservationsByUuid[uuid]!!.joinToString(",") {
                        """{"id":1,"date_reserve":"$it","menu_type":2,"candelete":1}"""
                    }
                    HttpResponse(200, """{"data":[$listJson]}""")
                }
                req.url.contains("/api/reservemeal") -> {
                    val body = req.body.orEmpty()
                    val uuid = if (body.contains("\"uuid\":\"uA\"")) "uA" else "uB"
                    val expectedAuth = if (uuid == "uA") "Bearer onouA" else "Bearer onouB"
                    assertEquals(expectedAuth, req.headers["authorization"])
                    bookedByUuid.add(uuid to body)
                    reservationsByUuid[uuid]!!.add("2026-12-08")
                    HttpResponse(200, """{"success":true}""")
                }
                else -> HttpResponse(404, "")
            }
        }

        val store = AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher())
        store.upsertAccount(
            StoredAccount(
                id = "uA", username = "uA", progresToken = "progA", onouToken = "onouA",
                studentContext = testContext("uA", "Amine"),
                defaultDepotId = 10, defaultMeals = listOf(MealTypes.LUNCH),
                activeDays = listOf(2), autoWindowDays = 1, bgAutoReserve = true
            )
        )
        store.upsertAccount(
            StoredAccount(
                id = "uB", username = "uB", progresToken = "progB", onouToken = "onouB",
                studentContext = testContext("uB", "Yacine"),
                defaultDepotId = 20, defaultMeals = listOf(MealTypes.LUNCH),
                activeDays = listOf(2), autoWindowDays = 1, bgAutoReserve = true
            )
        )

        val notif = RecordingNotifications()
        val report = ReservationEngine(store, { noDelayClient(transport) }, notif, { cal.timeInMillis })
            .runAllAccounts(isBackground = true)

        assertEquals(2, report.outcomes.size)
        assertEquals(2, report.totalNewlyReserved)
        assertEquals(1, notif.summaries.size)
        assertTrue(notif.summaries.first().first.contains("2 comptes"))
        assertTrue(bookedByUuid.any { it.first == "uA" && it.second.contains("10") })
        assertTrue(bookedByUuid.any { it.first == "uB" && it.second.contains("20") })
    }

    // 17. Failure isolation: Account A fails 2FA -> Account B still reserves cleanly
    @Test
    fun test17_failureIsolationBetweenAccounts() {
        val cal = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 7, 9, 0, 0) }
        val bookedB = mutableListOf<String>()

        val transport = FakeTransport { req ->
            when {
                req.url.contains("/configuration") -> HttpResponse(200, "{}")
                req.url.contains("/api/authentication/v1/") -> {
                    HttpResponse(400, """{"error":"mfaKey is required"}""")
                }
                req.url.contains("/meal-reservations/student") -> {
                    if (bookedB.isEmpty()) HttpResponse(200, """{"data":[]}""")
                    else HttpResponse(200, """{"data":[{"id":1,"date_reserve":"2026-12-08","menu_type":2,"candelete":1}]}""")
                }
                req.url.contains("/api/reservemeal") -> {
                    bookedB.add(req.body.orEmpty())
                    HttpResponse(200, """{"success":true}""")
                }
                else -> HttpResponse(404, "")
            }
        }

        val store = AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher())
        store.upsertAccount(
            StoredAccount(
                id = "friend2fa", username = "friend2fa", password = "pw",
                progresToken = "", onouToken = "",
                studentContext = testContext("friend2fa", "Sami"),
                defaultDepotId = 10, bgAutoReserve = true
            )
        )
        store.upsertAccount(
            StoredAccount(
                id = "ownerOk", username = "ownerOk", progresToken = "pOk", onouToken = "oOk",
                studentContext = testContext("ownerOk", "Lina"),
                defaultDepotId = 15, defaultMeals = listOf(MealTypes.LUNCH),
                activeDays = listOf(2), autoWindowDays = 1, bgAutoReserve = true
            )
        )

        val notif = RecordingNotifications()
        val report = ReservationEngine(store, { noDelayClient(transport) }, notif, { cal.timeInMillis })
            .runAllAccounts(isBackground = true)

        assertEquals("partial", report.overallStatus)
        assertEquals(1, report.totalNewlyReserved)
        assertTrue(store.getAccount("friend2fa")!!.needsReauth)
        assertFalse(store.getAccount("ownerOk")!!.needsReauth)
        assertEquals(1, notif.alerts.size)
        assertEquals("friend2fa", notif.alerts.first().first)
        assertTrue(notif.alerts.first().third) // isMfa == true
    }

    // 18. Account toggle disables background booking & removeAccount reassigns active account
    @Test
    fun test18_accountToggleAndRemovalReassignsActive() {
        val store = AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher())
        store.upsertAccount(StoredAccount(id = "a1", username = "a1", bgAutoReserve = true), setActive = true)
        store.upsertAccount(StoredAccount(id = "a2", username = "a2", bgAutoReserve = false), setActive = false)

        assertEquals(1, store.getAutoReserveEnabledAccounts().size)
        assertEquals("a1", store.getActiveAccountId())

        store.removeAccount("a1")
        assertEquals("a2", store.getActiveAccountId())
        assertEquals(1, store.getAccounts().size)
    }

    // 19. FlutterPrefsMigrator handles Java Long ints AND both Flutter StringList formats
    @Test
    fun test19_flutterMigrationBothListFormatsAndLongs() {
        // Legacy format: VGhpcyBpcyB0aGUgcHJlZml4IGZvciBhIGxpc3Qu + Base64(ObjectOutputStream(ArrayList<String>))
        val baos = ByteArrayOutputStream()
        ObjectOutputStream(baos).use { oos ->
            oos.writeObject(arrayListOf("1", "3"))
        }
        val legacyMealsEncoded = FlutterPrefsMigrator.LIST_IDENTIFIER + Base64Compat.encode(baos.toByteArray())

        // Modern format: VGhpcyBpcyB0aGUgcHJlZml4IGZvciBhIGxpc3Qu! + JSON
        val modernDaysEncoded = "${FlutterPrefsMigrator.LIST_IDENTIFIER}![\"7\",\"2\",\"4\"]"

        val flutterMap = mapOf<String, Any?>(
            "flutter.webetu_username" to "202344445555",
            "flutter.webetu_password" to "passSecret",
            "flutter.webetu_remember_me" to true,
            "flutter.webetu_progres_token" to "migrated.prog.jwt",
            "flutter.webetu_onou_token" to "migrated.onou.jwt",
            "flutter.webetu_student_context" to testContext("202344445555", "Nabil").toJson().toString(),
            "flutter.webetu_default_depot" to 42L, // Flutter Android stores int as Long
            "flutter.webetu_auto_window" to 4L,
            "flutter.webetu_default_meals" to legacyMealsEncoded,
            "flutter.webetu_active_days" to modernDaysEncoded,
            "flutter.webetu_bg_auto_reserve" to true,
            "flutter.webetu_oem_autostart_confirmed" to true,
            "flutter.webetu_last_alert_ts" to 1234567890L
        )

        val result = FlutterPrefsMigrator.migrate(flutterMap)
        assertTrue(result.oemAutoStartConfirmed)
        val acc = result.migratedAccount
        assertNotNull(acc)
        assertEquals(42, acc!!.defaultDepotId)
        assertEquals(4, acc.autoWindowDays)
        assertEquals(listOf(1, 3), acc.defaultMeals)
        assertEquals(listOf(7, 2, 4), acc.activeDays)
        assertEquals("passSecret", acc.password)
        assertEquals(1234567890L, acc.lastAlertTs)
    }

    // 20. AccountStore one-time migration encrypts secrets and is idempotent
    @Test
    fun test20_accountStoreOneTimeMigrationAndCipherEncryption() {
        val nativeStorage = InMemoryKeyValueStorage()
        val legacyStorage = InMemoryKeyValueStorage(
            mapOf(
                "flutter.webetu_username" to "20230001",
                "flutter.webetu_password" to "topSecretPw",
                "flutter.webetu_remember_me" to true,
                "flutter.webetu_progres_token" to "progTokenValue",
                "flutter.webetu_onou_token" to "onouTokenValue",
                "flutter.webetu_bg_auto_reserve" to true
            )
        )
        val cipher = TrackingCipher()
        val store = AccountStore(nativeStorage, cipher, legacyStorage)

        assertTrue(store.migrateFromFlutterIfNeeded())
        assertTrue(store.isFlutterMigrationDone())
        assertFalse(store.migrateFromFlutterIfNeeded()) // Idempotent on 2nd launch

        // Verify raw stored JSON does NOT contain plaintext secrets
        val rawStoredJson = nativeStorage.getString("accounts_json_v1")
        assertFalse(rawStoredJson.contains("\"topSecretPw\""))
        assertTrue(rawStoredJson.contains("enc_v1_mock:topSecretPw"))
        assertTrue(cipher.encryptCalls >= 3)

        val restored = store.getActiveAccount()
        assertNotNull(restored)
        assertEquals("topSecretPw", restored!!.password)
        assertEquals("progTokenValue", restored.progresToken)
        assertEquals("onouTokenValue", restored.onouToken)
    }

    // 21. Non-resident (externe) student with residenceId = null is supported end-to-end
    @Test
    fun test21_nonResidentStudentNullResidenceSupported() {
        val cal = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 7, 9, 0, 0) }
        var booked = false
        val transport = FakeTransport { req ->
            when {
                req.url.contains("/api/infos/configuration") -> HttpResponse(200, "{}")
                req.url.endsWith("/AnneeAcademiqueEncours") -> HttpResponse(200, """{"id":2026}""")
                req.url.endsWith("/dia") -> HttpResponse(
                    200,
                    """{"id":512,"individuPrenomLatin":"Sara","individuNomLatin":"Boudiaf","hebergement":[]}"""
                )
                req.url.endsWith("/demandesHebregement") -> HttpResponse(200, "[]")
                req.url.endsWith("/wilayaInscription/512") -> HttpResponse(200, """{"id":25}""")
                req.url.contains("/api/loginpwebetu") -> HttpResponse(200, """{"token":"onou.externe.jwt"}""")
                req.url.contains("/api/meal-reservations/student") -> {
                    assertFalse(req.url.contains("residence="))
                    assertTrue(req.url.contains("wilaya=25"))
                    if (!booked) HttpResponse(200, """{"data":[]}""")
                    else HttpResponse(200, """{"data":[{"id":10,"date_reserve":"2026-12-08","menu_type":2,"candelete":1}]}""")
                }
                req.url.contains("/api/reservemeal") -> {
                    assertTrue(req.body!!.contains("\"residence\":null"))
                    booked = true
                    HttpResponse(200, """{"success":true}""")
                }
                else -> HttpResponse(404, "")
            }
        }

        val client = noDelayClient(transport).apply { progresToken = "p.externe" }
        val ctx = client.fetchStudentContext("20248888")
        assertNull(ctx.residenceId)
        assertEquals(25, ctx.wilayaId)

        // Verify JSON serialization round-trip keeps residenceId == null
        val roundTrip = StudentContext.fromJson(ctx.toJson())
        assertNotNull(roundTrip)
        assertNull(roundTrip!!.residenceId)
        assertEquals(25, roundTrip.wilayaId)

        val store = AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher())
        val acc = store.upsertAccount(
            StoredAccount(
                id = "20248888",
                username = "20248888",
                studentUuid = "20248888",
                progresToken = "p.externe",
                onouToken = "onou.externe.jwt",
                studentContext = roundTrip,
                defaultDepotId = 14,
                defaultMeals = listOf(MealTypes.LUNCH),
                activeDays = listOf(2),
                autoWindowDays = 1,
                bgAutoReserve = true
            )
        )
        val out = ReservationEngine(
            store,
            { noDelayClient(transport) },
            nowMillisProvider = { cal.timeInMillis },
            verifyRetryDelayMs = 0L
        ).runForAccount(acc)
        assertEquals("success", out.status)
        assertEquals(1, out.newlyReservedVerifiedCount)
    }

    // 22. HTTP 403 "Expired request" retries with a freshly generated HMAC nonce/signature
    @Test
    fun test22_expiredRequest403RetriesWithFreshHmacNonce() {
        var nonceCounter = 0
        var attempt = 0
        val transport = FakeTransport {
            attempt++
            if (attempt == 1) {
                HttpResponse(403, """{"error":"Expired request"}""")
            } else {
                HttpResponse(200, """{"data":[{"id":1,"date_reserve":"2026-12-08","menu_type":2,"candelete":1}]}""")
            }
        }
        val client = WebetuApiClient(
            transport = transport,
            clockSeconds = { 1700000000L + attempt },
            nonceGenerator = { "nonce-${++nonceCounter}" },
            sleeper = { }
        ).apply {
            progresToken = "p.tok"
            onouToken = "o.tok"
        }

        val list = client.getReservations(testContext())
        assertEquals(1, list.size)
        assertEquals(2, transport.requests.size)
        assertEquals("nonce-1", transport.requests[0].headers["X-Nonce"])
        assertEquals("nonce-2", transport.requests[1].headers["X-Nonce"])
        assertFalse(transport.requests[0].headers["X-Signature"] == transport.requests[1].headers["X-Signature"])
    }

    // 23. Reservation parsing supports mealtype_id/Arabic fallbacks AND Pass-2 retry heals phantom 200 OK
    @Test
    fun test23_reservationParsingMealtypeIdAndArabicFallback() {
        val r1 = Reservation.fromJson(JSONObject("""{"id":1,"date_reserve":"2026-12-08","mealtype_id":"1","candelete":1}"""))
        assertEquals(MealTypes.BREAKFAST, r1.menuType)

        val r2 = Reservation.fromJson(JSONObject("""{"id":2,"date_reserve":"2026-12-08","mealtype_ar":"فطور"}"""))
        assertEquals(MealTypes.BREAKFAST, r2.menuType)

        val r3 = Reservation.fromJson(JSONObject("""{"id":3,"date_reserve":"2026-12-08","mealtype_ar":"عشاء"}"""))
        assertEquals(MealTypes.DINNER, r3.menuType)

        val r4 = Reservation.fromJson(JSONObject("""{"id":4,"date_reserve":"2026-12-08","mealtype_ar":"غداء"}"""))
        assertEquals(MealTypes.LUNCH, r4.menuType)

        // First bookMeal succeeds with phantom 200 OK; 1st Pass-2 GET is still empty,
        // triggering targeted Pass-2 recovery retry which succeeds & gets confirmed on final GET.
        val cal = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 7, 9, 0, 0) }
        var bookCalls = 0
        val transport = FakeTransport { req ->
            when {
                req.url.contains("/configuration") -> HttpResponse(200, "{}")
                req.url.contains("/api/meal-reservations/student") -> {
                    if (bookCalls >= 2) {
                        HttpResponse(200, """{"data":[{"id":9,"date_reserve":"2026-12-08","mealtype_id":2,"candelete":1}]}""")
                    } else {
                        HttpResponse(200, """{"data":[]}""")
                    }
                }
                req.url.contains("/api/reservemeal") -> {
                    bookCalls++
                    HttpResponse(200, """{"success":true}""")
                }
                else -> HttpResponse(404, "")
            }
        }
        val store = AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher())
        val acc = store.upsertAccount(
            StoredAccount(
                id = "uHeal",
                username = "uHeal",
                progresToken = "p.tok",
                onouToken = "o.tok",
                studentContext = testContext("uHeal"),
                defaultDepotId = 1,
                defaultMeals = listOf(MealTypes.LUNCH),
                activeDays = listOf(2),
                autoWindowDays = 1,
                bgAutoReserve = true
            )
        )
        val out = ReservationEngine(
            store,
            { noDelayClient(transport) },
            nowMillisProvider = { cal.timeInMillis },
            verifyRetryDelayMs = 0L
        ).runForAccount(acc)
        assertEquals(2, bookCalls)
        assertEquals("success", out.status)
        assertEquals(1, out.newlyReservedVerifiedCount)
        assertTrue(out.items.first().verifiedOnServer)
    }

    // 24. Live PROGRES JSON-quoted wilayaInscription ("\"25\"") parses cleanly & auto-repairs stored wilayaId=null
    @Test
    fun test24_quotedWilayaJsonStringAndAutoRepairNullWilaya() {
        val cal = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 7, 9, 0, 0) }
        var booked = false
        val seenOnouPayloads = mutableListOf<String>()

        val transport = FakeTransport { req ->
            when {
                req.url.contains("/api/infos/configuration") -> HttpResponse(200, "{}")
                req.url.endsWith("/AnneeAcademiqueEncours") -> HttpResponse(200, """{"id":25}""")
                req.url.endsWith("/dia") -> HttpResponse(
                    200,
                    """{"id":41760517,"individuPrenomLatin":"Amine","individuNomLatin":"Test","hebergement":null}"""
                )
                req.url.endsWith("/demandesHebregement") -> HttpResponse(
                    200,
                    """[{"idAnneeAcademique":25,"idResidance":5185941}]"""
                )
                req.url.endsWith("/wilayaInscription/41760517") -> HttpResponse(200, "\"25\"")
                req.url.contains("/api/loginpwebetu") -> {
                    seenOnouPayloads.add(req.body.orEmpty())
                    val obj = JSONObject(req.body.orEmpty())
                    if (obj.isNull("wilaya")) {
                        HttpResponse(422, """{"message":"The wilaya field is required."}""")
                    } else {
                        HttpResponse(200, """{"token":"repaired.onou.jwt"}""")
                    }
                }
                req.url.contains("/api/meal-reservations/student") -> {
                    assertTrue(req.url.contains("wilaya=25"))
                    if (!booked) HttpResponse(200, """{"data":[]}""")
                    else HttpResponse(200, """{"data":[{"id":12,"date_reserve":"2026-12-08","menu_type":2,"candelete":1}]}""")
                }
                req.url.contains("/api/reservemeal") -> {
                    booked = true
                    HttpResponse(200, """{"success":true}""")
                }
                else -> HttpResponse(404, "")
            }
        }

        val client = noDelayClient(transport).apply { progresToken = "p.live.jwt" }
        val ctx = client.fetchStudentContext("uuid-25")
        assertEquals(25, ctx.wilayaId)
        assertEquals(5185941, ctx.residenceId)
        val tok = client.loginOnou(ctx)
        assertEquals("repaired.onou.jwt", tok)

        // Simulate an existing v2.0.1 account whose cached StudentContext had wilayaId = null
        val store = AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher())
        val brokenCtx = StudentContext(
            uuid = "uuid-broken",
            studentName = "Amine",
            anneeAcademiqueId = 25,
            diaId = 41760517,
            wilayaId = null,
            residenceId = 5185941
        )
        val brokenAcc = store.upsertAccount(
            StoredAccount(
                id = "202334440000",
                username = "202334440000",
                studentUuid = "uuid-broken",
                progresToken = "p.live.jwt",
                onouToken = "stale.onou.jwt",
                studentContext = brokenCtx,
                defaultDepotId = 312,
                defaultMeals = listOf(MealTypes.LUNCH),
                activeDays = listOf(2),
                autoWindowDays = 1,
                bgAutoReserve = true
            )
        )

        val out = ReservationEngine(
            store,
            { noDelayClient(transport) },
            nowMillisProvider = { cal.timeInMillis },
            verifyRetryDelayMs = 0L
        ).runForAccount(brokenAcc)

        assertEquals("success", out.status)
        assertEquals(1, out.newlyReservedVerifiedCount)
        val repairedAcc = store.getAccount("202334440000")!!
        assertEquals(25, repairedAcc.studentContext?.wilayaId)
        assertEquals("repaired.onou.jwt", repairedAcc.onouToken)
    }

    // 25. UrlConnectionHttpTransport sends DELETE with JSON body + Content-Length and reads empty 401/502 safely
    @Test
    fun test25_urlConnectionTransportDeleteWithBodyAndEmptyErrorBody() {
        var capturedMethod = ""
        var capturedBody = ""
        var capturedContentLength: String? = null

        val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/delete-meal") { ex ->
            capturedMethod = ex.requestMethod
            capturedContentLength = ex.requestHeaders.getFirst("Content-Length")
            capturedBody = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            val out = """{"deleted":true}""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.createContext("/empty-401") { ex ->
            ex.sendResponseHeaders(401, -1)
            ex.close()
        }
        server.createContext("/empty-502") { ex ->
            ex.sendResponseHeaders(502, -1)
            ex.close()
        }
        server.start()
        try {
            val port = server.address.port
            val transport = UrlConnectionHttpTransport()
            val payload = """{"data":{"token":"abc"}}"""
            val delResp = transport.execute(
                method = "DELETE",
                url = "http://127.0.0.1:$port/delete-meal",
                headers = mapOf("Content-Type" to "application/json"),
                body = payload,
                timeoutMs = 5_000
            )
            assertEquals(200, delResp.statusCode)
            assertEquals("DELETE", capturedMethod)
            assertEquals(payload, capturedBody)
            assertEquals(payload.toByteArray(Charsets.UTF_8).size.toString(), capturedContentLength)

            val resp401 = transport.execute("GET", "http://127.0.0.1:$port/empty-401", emptyMap(), null, 5_000)
            assertEquals(401, resp401.statusCode)
            assertEquals("", resp401.body)

            val resp502 = transport.execute("GET", "http://127.0.0.1:$port/empty-502", emptyMap(), null, 5_000)
            assertEquals(502, resp502.statusCode)
            assertEquals("", resp502.body)
        } finally {
            server.stop(0)
        }
    }

    // 26. HTML maintenance/proxy pages throw NetworkServerException instead of uncaught JSONException
    @Test
    fun test26_htmlMaintenancePagesThrowNetworkServerExceptionNotJsonException() {
        val htmlPage = "<!DOCTYPE html><html><body>502 Bad Gateway</body></html>"

        val loginClient = noDelayClient(FakeTransport { HttpResponse(200, htmlPage) })
        try {
            loginClient.loginProgres("2023", "pass")
            fail("Expected NetworkServerException")
        } catch (_: NetworkServerException) {
        }

        val ctxClient = noDelayClient(FakeTransport { HttpResponse(200, htmlPage) }).apply {
            progresToken = "tok"
        }
        try {
            ctxClient.fetchStudentContext("uuid-1")
            fail("Expected NetworkServerException")
        } catch (_: NetworkServerException) {
        }

        val onouClient = noDelayClient(FakeTransport { HttpResponse(200, htmlPage) }).apply {
            progresToken = "tok"
            onouToken = "onou"
        }
        try {
            onouClient.loginOnou(testContext())
            fail("Expected NetworkServerException")
        } catch (_: NetworkServerException) {
        }
        try {
            onouClient.getRestaurants(testContext())
            fail("Expected NetworkServerException")
        } catch (_: NetworkServerException) {
        }
        try {
            onouClient.getReservations(testContext())
            fail("Expected NetworkServerException")
        } catch (_: NetworkServerException) {
        }
    }

    // 27. getReservations follows ONOU pagination (meta.last_page) and deduplicates items
    @Test
    fun test27_getReservationsFollowsPaginationAndDeduplicates() {
        val transport = FakeTransport { req ->
            when {
                req.url.contains("page=2") -> HttpResponse(
                    200,
                    """
                    {
                      "data": [
                        {"id":102,"date_reserve":"2026-12-12","mealtype_fr":"Déjeuner","mealtype_ar":"غداء","candelete":1},
                        {"id":103,"date_reserve":"2026-12-13","mealtype_fr":"Dîner","mealtype_ar":"عشاء","candelete":1}
                      ],
                      "meta":{"current_page":2,"last_page":2}
                    }
                    """.trimIndent()
                )
                else -> HttpResponse(
                    200,
                    """
                    {
                      "data": [
                        {"id":101,"date_reserve":"2026-12-11","mealtype_fr":"Petit-déjeuner","mealtype_ar":"فطور","candelete":0},
                        {"id":102,"date_reserve":"2026-12-12","mealtype_fr":"Déjeuner","mealtype_ar":"غداء","candelete":1}
                      ],
                      "meta":{"current_page":1,"last_page":2}
                    }
                    """.trimIndent()
                )
            }
        }
        val client = noDelayClient(transport).apply {
            progresToken = "pTok"
            onouToken = "oTok"
        }
        val items = client.getReservations(testContext())
        assertEquals(3, items.size)
        assertEquals(listOf(101, 102, 103), items.map { it.id })
        assertTrue(transport.requests.any { it.url.contains("page=2") })
    }

    // 28. loginProgres distinguishes missing 2FA code vs wrong/expired 2FA code on HTTP 400
    @Test
    fun test28_loginProgresDistinguishesMissingVsWrong2faCode() {
        val client = noDelayClient(FakeTransport { HttpResponse(400, """{"error":"mfaKey is required"}""") })
        try {
            client.loginProgres("2023", "pass", mfaCode = null)
            fail("Expected MfaRequiredException")
        } catch (e: MfaRequiredException) {
            assertTrue(e.message!!.contains("requise"))
        }

        try {
            client.loginProgres("2023", "pass", mfaCode = "123456")
            fail("Expected MfaRequiredException")
        } catch (e: MfaRequiredException) {
            assertTrue(e.message!!.contains("invalide"))
        }
    }

    // 29. Tier-3 recovery propagates refreshed context and History/Cancel fetch config
    @Test
    fun test29_tier3RecoveryPropagatesRefreshedContextAndCallsFetchConfig() {
        val cal = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 7, 9, 0, 0) }
        var configCalls = 0
        var booked = false
        val seenBookPayloads = mutableListOf<String>()

        val transport = FakeTransport { req ->
            when {
                req.url.contains("/infos/configuration") -> {
                    configCalls++
                    HttpResponse(200, "{}")
                }
                req.url.contains("/authentication/v1/") -> HttpResponse(200, """{"token":"p-fresh","uuid":"uuid-new"}""")
                req.url.endsWith("/AnneeAcademiqueEncours") -> HttpResponse(200, """{"id":25}""")
                req.url.endsWith("/dia") -> HttpResponse(200, """{"id":555,"individuPrenomLatin":"Student","individuNomLatin":"Test"}""")
                req.url.endsWith("/demandesHebregement") -> HttpResponse(200, """[{"idAnneeAcademique":25,"idResidance":999}]""")
                req.url.endsWith("/wilayaInscription/555") -> HttpResponse(200, "\"31\"")
                req.url.contains("/api/loginpwebetu") -> {
                    val body = JSONObject(req.body.orEmpty())
                    if (body.optString("token") == "p-expired") {
                        HttpResponse(401, """{"error":"Invalid login"}""")
                    } else {
                        HttpResponse(200, """{"token":"o-fresh"}""")
                    }
                }
                req.url.contains("/api/meal-reservations/student") -> {
                    if (req.headers["authorization"] != "Bearer o-fresh") {
                        HttpResponse(401, """{"message":"Unauthenticated."}""")
                    } else if (!booked) {
                        HttpResponse(200, """{"data":[]}""")
                    } else {
                        assertTrue(req.url.contains("wilaya=31"))
                        assertTrue(req.url.contains("residence=999"))
                        HttpResponse(200, """{"data":[{"id":77,"date_reserve":"2026-12-08","menu_type":2,"candelete":1}]}""")
                    }
                }
                req.url.contains("/api/reservemeal/77") -> {
                    HttpResponse(200, """{"ok":true}""")
                }
                req.url.contains("/api/reservemeal") -> {
                    seenBookPayloads.add(req.body.orEmpty())
                    booked = true
                    HttpResponse(200, """{"success":true}""")
                }
                else -> HttpResponse(404, "")
            }
        }

        val store = AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher())
        val acc = store.upsertAccount(
            StoredAccount(
                id = "202399990000",
                username = "202399990000",
                password = "secret",
                progresToken = "p-expired",
                onouToken = "o-expired",
                studentContext = testContext("uuid-old"),
                defaultDepotId = 312,
                defaultMeals = listOf(MealTypes.LUNCH),
                activeDays = listOf(2),
                autoWindowDays = 1,
                bgAutoReserve = true
            )
        )

        val engine = ReservationEngine(
            store,
            { noDelayClient(transport) },
            nowMillisProvider = { cal.timeInMillis },
            verifyRetryDelayMs = 0L
        )
        val outcome = engine.runForAccount(acc)
        assertEquals("success", outcome.status)
        assertEquals(1, outcome.newlyReservedVerifiedCount)
        assertEquals(1, seenBookPayloads.size)
        val bookedJson = JSONObject(seenBookPayloads.first())
        assertEquals(31, bookedJson.getInt("wilaya"))
        assertEquals(999, bookedJson.getInt("residence"))

        val updatedAcc = store.getAccount("202399990000")!!
        val beforeHistConfig = configCalls
        val hist = engine.fetchHistoryWithRecovery(updatedAcc)
        assertEquals(1, hist.first.size)
        assertEquals(beforeHistConfig + 1, configCalls)

        val beforeCancelConfig = configCalls
        assertTrue(engine.cancelWithRecovery(updatedAcc, 77))
        assertEquals(beforeCancelConfig + 1, configCalls)
    }

    // 30. AccountStore updateDefaultDepot preserves prefs and unchecking rememberMe clears password
    @Test
    fun test30_accountStoreUpdateDefaultDepotAndRememberMeClearPassword() {
        val store = AccountStore(InMemoryKeyValueStorage(), PlaintextTestCipher())
        val initial = store.upsertAccount(
            StoredAccount(
                id = "acc1",
                username = "acc1",
                password = "saved-password",
                defaultDepotId = 10,
                defaultDepotName = "",
                defaultMeals = listOf(MealTypes.DINNER),
                activeDays = listOf(7, 2),
                autoWindowDays = 2,
                bgAutoReserve = true
            )
        )
        assertEquals("saved-password", initial.password)

        val updatedDepot = store.updateDefaultDepot("acc1", 10, "RU CONSTANTINE", "الإقامة")!!
        assertEquals("RU CONSTANTINE", updatedDepot.defaultDepotName)
        assertEquals(listOf(MealTypes.DINNER), updatedDepot.defaultMeals)
        assertEquals(listOf(7, 2), updatedDepot.activeDays)
        assertEquals(2, updatedDepot.autoWindowDays)
        assertTrue(updatedDepot.bgAutoReserve)

        val clearedPwd = store.upsertAccount(
            updatedDepot.copy(password = ""),
            setActive = true,
            preservePasswordIfBlank = false
        )
        assertEquals("", clearedPwd.password)
    }

    // 31. AppUpdater.checkForUpdate throws IOException on HTTP errors instead of claiming up-to-date
    @Test
    fun test31_appUpdaterCheckForUpdateThrowsOnHttpError() {
        val updater = AppUpdater(FakeTransport { HttpResponse(403, """{"message":"API rate limit exceeded"}""") })
        try {
            updater.checkForUpdate("2.0.2")
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("403"))
        }
    }
}
