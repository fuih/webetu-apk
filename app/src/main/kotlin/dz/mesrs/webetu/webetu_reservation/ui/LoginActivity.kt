package dz.mesrs.webetu.webetu_reservation.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import dz.mesrs.webetu.webetu_reservation.R
import dz.mesrs.webetu.webetu_reservation.data.AccountStore
import dz.mesrs.webetu.webetu_reservation.data.MealTypes
import dz.mesrs.webetu.webetu_reservation.data.StoredAccount
import dz.mesrs.webetu.webetu_reservation.network.InvalidCredentialsException
import dz.mesrs.webetu.webetu_reservation.network.MfaRequiredException
import dz.mesrs.webetu.webetu_reservation.network.WebetuApiClient
import dz.mesrs.webetu.webetu_reservation.util.DeviceHelper
import dz.mesrs.webetu.webetu_reservation.worker.WorkScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LoginActivity : AppCompatActivity() {

    private lateinit var store: AccountStore
    private lateinit var etUsername: TextInputEditText
    private lateinit var etPassword: TextInputEditText
    private lateinit var mfaContainer: LinearLayout
    private lateinit var etMfaCode: TextInputEditText
    private lateinit var cbRememberMe: CheckBox
    private lateinit var tvLoginError: TextView
    private lateinit var btnLogin: MaterialButton
    private lateinit var pbLogin: ProgressBar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)

        store = AccountStore.create(applicationContext)

        val addAccountTopBar = findViewById<LinearLayout>(R.id.addAccountTopBar)
        val btnBackLogin = findViewById<ImageButton>(R.id.btnBackLogin)
        val cardMfaFriendNotice = findViewById<LinearLayout>(R.id.cardMfaFriendNotice)

        etUsername = findViewById(R.id.etUsername)
        etPassword = findViewById(R.id.etPassword)
        mfaContainer = findViewById(R.id.mfaContainer)
        etMfaCode = findViewById(R.id.etMfaCode)
        cbRememberMe = findViewById(R.id.cbRememberMe)
        tvLoginError = findViewById(R.id.tvLoginError)
        btnLogin = findViewById(R.id.btnLogin)
        pbLogin = findViewById(R.id.pbLogin)

        val isAddMode = intent.getBooleanExtra(EXTRA_ADD_ACCOUNT, false) || store.getAccounts().isNotEmpty()
        if (isAddMode) {
            addAccountTopBar.visibility = View.VISIBLE
            cardMfaFriendNotice.visibility = View.VISIBLE
            btnBackLogin.setOnClickListener { finish() }
        }

        val prefill = intent.getStringExtra(EXTRA_PREFILL_USERNAME).orEmpty().trim()
        if (prefill.isNotEmpty()) {
            val existing = store.getAccount(prefill)
            etUsername.setText(existing?.username ?: prefill)
            existing?.let { acc ->
                if (acc.password.isNotEmpty()) {
                    etPassword.setText(acc.password)
                }
            }
        }

        etUsername.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (mfaContainer.visibility == View.VISIBLE) {
                    mfaContainer.visibility = View.GONE
                    etMfaCode.setText("")
                    tvLoginError.visibility = View.GONE
                }
            }
        })

        btnLogin.setOnClickListener { attemptLogin() }
    }

    private fun attemptLogin() {
        val username = etUsername.text?.toString()?.trim().orEmpty()
        val password = etPassword.text?.toString().orEmpty()
        val mfaCode = if (mfaContainer.visibility == View.VISIBLE) {
            etMfaCode.text?.toString()?.trim()
        } else {
            null
        }
        val rememberMe = cbRememberMe.isChecked

        if (username.isEmpty() || password.isEmpty()) {
            showError("Veuillez entrer votre matricule BAC et votre mot de passe.")
            return
        }
        if (mfaContainer.visibility == View.VISIBLE && mfaCode.isNullOrEmpty()) {
            showError("Entrez le code de vérification 2FA à 6 chiffres.")
            return
        }

        setLoading(true)
        tvLoginError.visibility = View.GONE

        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                try {
                    val client = WebetuApiClient()
                    client.fetchConfiguration()
                    val login = client.loginProgres(username, password, mfaCode)
                    val ctx = client.fetchStudentContext(login.uuid)
                    val onouToken = client.loginOnou(ctx)

                    val existing = store.getAccount(username) ?: store.getAccount(login.uuid)
                    var depotId = existing?.defaultDepotId ?: 0
                    var depotName = existing?.defaultDepotName.orEmpty()
                    var depotNameAr = existing?.defaultDepotNameAr.orEmpty()
                    if (depotId <= 0) {
                        val restos = runCatching { client.getRestaurants(ctx) }.getOrDefault(emptyList())
                        restos.firstOrNull()?.let { first ->
                            depotId = first.id
                            depotName = first.primaryTitle()
                            depotNameAr = first.nameAR
                        }
                    }

                    val savedAccount = StoredAccount(
                        id = existing?.id ?: username,
                        username = username,
                        studentUuid = login.uuid,
                        password = if (rememberMe) password else "",
                        progresToken = login.token,
                        onouToken = onouToken,
                        studentContext = ctx,
                        defaultDepotId = depotId,
                        defaultDepotName = depotName,
                        defaultDepotNameAr = depotNameAr,
                        defaultMeals = existing?.defaultMeals ?: MealTypes.ALL,
                        activeDays = existing?.activeDays ?: StoredAccount.DEFAULT_ACTIVE_DAYS,
                        autoWindowDays = existing?.autoWindowDays ?: 3,
                        bgAutoReserve = existing?.bgAutoReserve ?: true,
                        lastBgRunTime = existing?.lastBgRunTime.orEmpty(),
                        lastBgRunStatus = existing?.lastBgRunStatus.orEmpty(),
                        lastBgRunMessage = existing?.lastBgRunMessage.orEmpty(),
                        lastAlertTs = existing?.lastAlertTs ?: 0L,
                        needsReauth = false
                    )

                    store.upsertAccount(savedAccount, setActive = true, preservePasswordIfBlank = false)
                    WorkScheduler.syncPeriodicSchedule(applicationContext, store)
                    Result.success(savedAccount)
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            }

            if (isFinishing || isDestroyed) return@launch
            setLoading(false)
            outcome.onSuccess {
                val next = if (!DeviceHelper.areMandatoryPermissionsGranted(this@LoginActivity, store)) {
                    Intent(this@LoginActivity, PermissionsActivity::class.java)
                } else {
                    Intent(this@LoginActivity, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                }
                startActivity(next)
                finish()
            }.onFailure { err ->
                when (err) {
                    is MfaRequiredException -> {
                        mfaContainer.visibility = View.VISIBLE
                        etMfaCode.requestFocus()
                        showError(err.message ?: "Code 2FA requis.")
                    }
                    is InvalidCredentialsException -> showError(err.message ?: "Identifiants invalides.")
                    else -> showError(err.message ?: "Erreur de connexion réseau ou serveur.")
                }
            }
        }
    }

    private fun setLoading(loading: Boolean) {
        btnLogin.isEnabled = !loading
        btnLogin.text = if (loading) "Connexion en cours..." else "Se connecter"
        pbLogin.visibility = if (loading) View.VISIBLE else View.GONE
    }

    private fun showError(msg: String) {
        tvLoginError.text = msg
        tvLoginError.visibility = View.VISIBLE
    }

    companion object {
        const val EXTRA_ADD_ACCOUNT = "extra_add_account"
        const val EXTRA_PREFILL_USERNAME = "extra_prefill_username"
    }
}
