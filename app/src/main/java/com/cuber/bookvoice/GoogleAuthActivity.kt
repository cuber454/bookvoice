package com.cuber.bookvoice

import android.app.Activity
import android.app.PendingIntent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.ResolvableApiException

/** Окно для запроса доступа к служебной папке Google Диска. */
class GoogleAuthActivity : ComponentActivity() {

    private var awaitingConsent = false
    private val consent = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { reply ->
        awaitingConsent = false
        val data = reply.data
        if (reply.resultCode != Activity.RESULT_OK || data == null) {
            Diag.log(this, "sync", "вход в Google: экран согласия закрылся без результата")
            fail()
            return@registerForActivityResult
        }
        runCatching { Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data) }
            .onSuccess(::onAuthorization)
            .onFailure(::authorizationFailed)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!GoogleDrive.available(this)) {
            Diag.log(this, "sync", "вход в Google: сервисы Google Play недоступны")
            toast(getString(R.string.google_no_play))
            finish()
            return
        }
        awaitingConsent = savedInstanceState?.getBoolean(AWAITING_CONSENT) == true
        if (!awaitingConsent) ask()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(AWAITING_CONSENT, awaitingConsent)
        super.onSaveInstanceState(outState)
    }

    private fun ask() {
        Identity.getAuthorizationClient(this).authorize(GoogleDrive.authorizationRequest())
            .addOnSuccessListener(::onAuthorization)
            .addOnFailureListener { error ->
                if (error is ResolvableApiException) launchConsent(error.resolution)
                else authorizationFailed(error)
            }
    }

    private fun onAuthorization(result: AuthorizationResult) {
        if (isFinishing || isDestroyed) return
        if (result.hasResolution()) {
            launchConsent(result.pendingIntent)
            return
        }
        val token = result.accessToken
        if (token.isNullOrBlank()) {
            Diag.log(this, "sync", "вход в Google: ответ без токена доступа")
            fail()
            return
        }
        val app = applicationContext
        Thread {
            val email = GoogleDrive.accountForToken(app, token)
            val error = if (email == null) app.getString(R.string.google_login_fail)
                        else GoogleDrive.checkAccess(app, token)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (email != null && error == null) {
                    GoogleDrive.saveAccount(app, email)
                    toast(getString(R.string.google_login_ok))
                } else {
                    toast(error ?: getString(R.string.google_login_fail))
                }
                finish()
            }
        }.start()
    }

    private fun launchConsent(pending: PendingIntent?) {
        if (isFinishing || isDestroyed || awaitingConsent) return
        if (pending == null) {
            Diag.log(this, "sync", "вход в Google: ответ просит согласие, а экрана нет")
            fail()
            return
        }
        awaitingConsent = true
        runCatching { consent.launch(IntentSenderRequest.Builder(pending).build()) }
            .onFailure {
                awaitingConsent = false
                authorizationFailed(it)
            }
    }

    private fun authorizationFailed(error: Throwable) {
        if (isFinishing || isDestroyed) return
        val status = (error as? ApiException)?.statusCode?.let { ", код $it" }.orEmpty()
        Diag.log(this, "sync", "вход в Google: ${error.javaClass.simpleName}$status")
        fail()
    }

    private fun fail() {
        toast(getString(R.string.google_login_fail))
        finish()
    }

    private fun toast(msg: String) = Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()

    private companion object {
        const val AWAITING_CONSENT = "awaiting_google_consent"
    }
}
