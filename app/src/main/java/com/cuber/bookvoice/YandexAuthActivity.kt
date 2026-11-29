package com.cuber.bookvoice

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/**
 * Возврат из браузера после входа в Яндекс (msg6114).
 *
 * Ни своей кнопки, ни своего экрана у этого окна нет: владелец входит на
 * странице Яндекса, а система по адресу `bookvoice://oauth` открывает это окно —
 * код приходит в адресе. Меняем код на токен ([YandexDisk.exchange]) и сразу
 * закрываемся: владелец возвращается в Настройки, где строка «Яндекс.Диск»
 * покажет, что вход выполнен.
 *
 * Код и токен в журнал не пишем: журнал владелец отправляет нам в Telegram.
 */
class YandexAuthActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val data = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.data?.takeIf {
            it.isHierarchical && it.scheme == "bookvoice" && it.authority == "oauth" && it.path.isNullOrEmpty()
        }
        val code = data?.getQueryParameters("code")?.singleOrNull()
        val state = data?.getQueryParameters("state")?.singleOrNull()
        if (code.isNullOrBlank() || state.isNullOrBlank()) {
            Diag.log(this, "sync", "вход в Яндекс: неполный ответ на запрос")
            toast(getString(R.string.yandex_login_fail))
            finish()
            return
        }
        Thread {
            val fail = YandexDisk.exchange(applicationContext, code, state)
            runOnUiThread {
                toast(getString(if (fail == null) R.string.yandex_login_ok else R.string.yandex_login_fail))
                finish()
            }
        }.start()
    }

    private fun toast(msg: String) = Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
}
