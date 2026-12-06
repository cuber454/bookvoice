package com.cuber.bookvoice

import android.content.Context
import android.util.Base64
import org.json.JSONObject

/**
 * Вход в сетевую библиотеку (#20, msg4240).
 *
 * Механика выяснена вживую (curl по живому OPDS): «Моя полка» на flibusta
 * (`/opds/polka`) без входа отвечает `HTTP 401` и заголовком
 * `www-authenticate: Basic realm="Flibusta authentication"` — это стандартная
 * HTTP Basic-авторизация OPDS, ровно её и показывает FBReader. Значит для входа
 * достаточно приложить к запросу заголовок `Authorization: Basic base64(логин:пароль)`.
 * Куки и формы не нужны: другие разделы каталога публичные и работают как раньше.
 *
 * 06.12.2026 (из правки участника): вход теперь СВОЙ ДЛЯ КАЖДОЙ библиотеки.
 * Раньше хранилась одна пара логин-пароль, и вход в другую библиотеку стирал
 * прежний: человек с двумя каталогами входил в один, терял другой и вводил
 * пароли заново. Теперь карта «хост → пара»; старая единственная пара
 * переносится в неё при первом обращении.
 *
 * Где живёт пароль: в приватном хранилище приложения (файл настроек «reader», там
 * же остальные настройки). Шифрования нет — но файл недоступен другим приложениям
 * (песочница Android). В diag.log и в Telegram пароль не попадает никогда, пишем
 * только «вход сохранён» и хост. В файл резервной копии ключ тоже не попадает
 * (см. `BackupStore.secretKey`: ключи `opds_auth_*` не копируются).
 *
 * Кому уходит заголовок: ТОЛЬКО тому хосту, которому логин дали. В списке может
 * быть несколько библиотек, и отдавать пароль flibusta чужому серверу нельзя.
 */
object OpdsAuth {

    /** Карта входов: хост → {login, pass}. */
    private const val KEY_MAP = "opds_auth_map"

    /** Прежняя ОДНА пара (до 06.12.2026) — переносим в карту и стираем. */
    private const val KEY_HOST = "opds_auth_host"
    private const val KEY_LOGIN = "opds_auth_login"
    private const val KEY_PASS = "opds_auth_pass"

    /** Хосты, которые сами попросили вход (ответили 401). По ним в меню библиотеки
     *  показываем «Войти»: у публичных библиотек этого пункта не будет. */
    private const val KEY_ASKED = "opds_auth_asked"

    private data class Entry(val login: String, val pass: String)

    private fun prefs(c: Context) = c.getSharedPreferences("reader", Context.MODE_PRIVATE)

    /** Один и тот же хост в адресах бывает с www и в разном регистре. */
    private fun hostKey(url: String): String =
        OpdsPrefs.hostOf(url).trim().lowercase().removePrefix("www.")

    /** Вся карта входов (с переносом старой единственной пары). */
    @Synchronized
    private fun map(c: Context): LinkedHashMap<String, Entry> {
        val p = prefs(c)
        val out = LinkedHashMap<String, Entry>()
        val raw = p.getString(KEY_MAP, null)
        if (!raw.isNullOrBlank()) {
            runCatching {
                val o = JSONObject(raw)
                for (k in o.keys()) {
                    val e = o.optJSONObject(k) ?: continue
                    val login = e.optString("login")
                    if (login.isBlank()) continue
                    out[k.lowercase()] = Entry(login, e.optString("pass"))
                }
            }
        }
        // Перенос пары, сохранённой прежней версией: один хост, один логин.
        val oldHost = p.getString(KEY_HOST, "").orEmpty().trim().lowercase().removePrefix("www.")
        val oldLogin = p.getString(KEY_LOGIN, "").orEmpty()
        if (oldHost.isNotBlank() && oldLogin.isNotBlank()) {
            if (!out.containsKey(oldHost)) {
                out[oldHost] = Entry(oldLogin, p.getString(KEY_PASS, "").orEmpty())
            }
            p.edit().remove(KEY_HOST).remove(KEY_LOGIN).remove(KEY_PASS).apply()
            saveMap(c, out)
            Diag.log(c, "opds", "вход для $oldHost: перенёс в общий список библиотек")
        }
        return out
    }

    private fun saveMap(c: Context, m: Map<String, Entry>) {
        val o = JSONObject()
        m.forEach { (host, e) ->
            o.put(host, JSONObject().put("login", e.login).put("pass", e.pass))
        }
        prefs(c).edit().putString(KEY_MAP, o.toString()).apply()
    }

    /** Вход сохранён именно для этого адреса? */
    fun hasFor(c: Context, url: String): Boolean {
        val host = hostKey(url)
        return host.isNotBlank() && map(c).containsKey(host)
    }

    /** Сохранённый логин для адреса (пусто — входа нет). Пароль наружу не отдаём. */
    fun loginFor(c: Context, url: String): String = map(c)[hostKey(url)]?.login.orEmpty()

    /** Сколько библиотек с сохранённым входом — для строки в настройках. */
    fun savedCount(c: Context): Int = map(c).size

    fun save(c: Context, host: String, login: String, pass: String) {
        val key = host.trim().lowercase().removePrefix("www.")
        if (key.isBlank()) return
        val m = map(c)
        m[key] = Entry(login, pass)
        saveMap(c, m)
    }

    /** Выйти из ОДНОЙ библиотеки (06.12.2026): раньше стирался единственный вход,
     *  теперь — только вход этого хоста, остальные остаются. */
    fun clear(c: Context, host: String) {
        val key = host.trim().lowercase().removePrefix("www.")
        val m = map(c)
        if (m.remove(key) != null) saveMap(c, m)
    }

    /** Запомнить, что хост просил вход (для пункта меню «Войти»). */
    fun noteAsked(c: Context, url: String) {
        val host = OpdsPrefs.hostOf(url).lowercase()
        if (host.isBlank()) return
        val all = asked(c) + host
        prefs(c).edit().putString(KEY_ASKED, all.joinToString(",")).apply()
    }

    fun askedBefore(c: Context, url: String): Boolean =
        asked(c).contains(OpdsPrefs.hostOf(url).lowercase())

    private fun asked(c: Context): Set<String> =
        prefs(c).getString(KEY_ASKED, "").orEmpty()
            .split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

    /** Заголовок Authorization для адреса — или null, если входить нечем или это
     *  чужой хост (пароль уходит только тому, кому его дали). */
    fun headerFor(c: Context, url: String): String? {
        val e = map(c)[hostKey(url)] ?: return null
        if (e.login.isBlank()) return null
        val raw = "${e.login}:${e.pass}"
        val b64 = Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "Basic $b64"
    }
}
