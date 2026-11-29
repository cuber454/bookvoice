package com.cuber.bookvoice

import android.content.Context
import androidx.core.content.edit
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** HTTP Basic для каждого адреса сервера отдельно, включая схему и порт. */
internal object OpdsAuth {
    private const val KEY_HOST = "opds_auth_host"
    private const val KEY_LOGIN = "opds_auth_login"
    private const val KEY_PASS = "opds_auth_pass"

    fun isLegacyCredentialKey(key: String): Boolean = key == KEY_HOST || key == KEY_LOGIN || key == KEY_PASS

    private fun prefs(c: Context) = c.getSharedPreferences("opds_credentials", Context.MODE_PRIVATE)

    fun origin(url: String): String? = url.toHttpUrlOrNull()?.let {
        HttpUrl.Builder().scheme(it.scheme).host(it.host).port(it.port).build().toString()
    }

    fun login(c: Context, url: String): String = credential(c, url)?.optString("login").orEmpty()

    fun hasFor(c: Context, url: String): Boolean = login(c, url).isNotEmpty()

    fun save(c: Context, url: String, login: String, pass: String) {
        val key = origin(url) ?: return
        val value = JSONObject().put("login", login).put("password", pass)
        prefs(c).edit { putString(key, value.toString()) }
    }

    fun clear(c: Context, url: String) {
        val key = origin(url) ?: return
        migrateLegacy(c, url)
        prefs(c).edit { remove(key) }
    }

    fun headerFor(c: Context, url: String): String? {
        val value = credential(c, url) ?: return null
        val user = value.optString("login").takeIf { it.isNotEmpty() } ?: return null
        return Credentials.basic(user, value.optString("password"), Charsets.UTF_8)
    }

    private fun credential(c: Context, url: String): JSONObject? {
        val key = origin(url) ?: return null
        migrateLegacy(c, url)
        val raw = prefs(c).getString(key, null) ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    @Synchronized
    private fun migrateLegacy(c: Context, url: String) {
        val old = c.getSharedPreferences("reader", Context.MODE_PRIVATE)
        val oldHost = old.getString(KEY_HOST, null) ?: return
        val savedSource = OpdsPrefs.sources(c).firstOrNull {
            OpdsPrefs.hostOf(it.url).equals(oldHost, ignoreCase = true)
        }
        val target = savedSource?.url ?: url.takeIf {
            val parsed = it.toHttpUrlOrNull() ?: return@takeIf false
            parsed.host.equals(oldHost, ignoreCase = true) && parsed.port == HttpUrl.defaultPort(parsed.scheme)
        } ?: return
        val key = origin(target) ?: return
        val login = old.getString(KEY_LOGIN, "").orEmpty()
        if (login.isNotEmpty() && !prefs(c).contains(key)) {
            save(c, target, login, old.getString(KEY_PASS, "").orEmpty())
        }
        old.edit {
            remove(KEY_HOST)
            remove(KEY_LOGIN)
            remove(KEY_PASS)
        }
    }
}
