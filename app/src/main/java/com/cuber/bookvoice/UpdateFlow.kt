package com.cuber.bookvoice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlin.concurrent.thread
import androidx.core.content.edit

/**
 * UI автообновления (#35). Логика сети и файлов — в [Updater]; здесь — общие
 * диалоги «проверить / скачать / установить», которыми пользуются и кнопка в
 * Настройках (ручная проверка), и полка (тихая авто-проверка). Всё идёт через
 * окно-секцию [act] и показывает диалоги только пока окно живо.
 */
object UpdateFlow {

    private const val PREFS = "reader"
    private const val KEY_OFFERED = "update_offered_version"

    /** Найденная, но ещё не показанная версия (24.12.2026). Раньше, если GitHub
     *  отвечал «есть новая», а человек в этот момент уже читал открытую книгу,
     *  предложение молча терялось: день сверки уже записан, повтор в этом процессе
     *  отрезан — человек не узнавал об обновлении до завтра. Теперь находка
     *  запоминается и ждёт первого праздного показа полки, в этом запуске или
     *  следующем. */
    private const val KEY_PENDING = "update_pending_version"
    private const val KEY_PENDING_URL = "update_pending_url"

    /** Автопроверка обновлений: флажок «Проверять обновления автоматически» в
     *  «Разном», над кнопкой «Проверить обновление». Раньше здесь был выбор
     *  «Автоматически / Вручную» (0.3.91, msg1918); Сергей попросил простое
     *  «включено / не включено». Включено — тихая проверка при открытии полки, не
     *  чаще раза в день; выключено — только кнопка, GitHub зря не дёргаем. */
    const val KEY_AUTO = "update_auto"

    /** Старая запись режима (0.3.91) — только на чтение: у кого стояло «Вручную»,
     *  у того автопроверка не включится сама после обновления приложения. */
    private const val KEY_MODE = "update_mode"
    private const val MODE_MANUAL = "manual"
    private const val KEY_LAST_DAY = "update_auto_last_day"

    /** Включена ли автопроверка. Флажок важнее старой записи; если флажка ещё нет
     *  (обновились со старой версии и не трогали настройку) — считаем включённой,
     *  как было по умолчанию. */
    fun isAuto(c: Context): Boolean {
        val p = prefs(c)
        if (p.contains(KEY_AUTO)) return p.getBoolean(KEY_AUTO, true)
        return p.getString(KEY_MODE, null) != MODE_MANUAL
    }

    /** Ровно одна СЕТЕВАЯ авто-проверка за процесс: первый показ полки запускает
     *  её, дальше GitHub до перезапуска не дёргаем. Показ уже найденного
     *  предложения сетью не является и этого ограничения не касается. */
    @Volatile
    private var autoCheckedRun = false

    /** Предложение уже на экране или в очереди показа — второго такого же
     *  наставить нельзя. Трогается только с главной нитки. */
    private var offerQueued = false

    private fun today(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
            .format(java.util.Date())

    private val main = Handler(Looper.getMainLooper())

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun str(act: SectionActivity, res: Int, vararg args: Any): String =
        act.getString(res, *args)

    private fun toast(act: SectionActivity, msg: String) =
        Toast.makeText(act, msg, Toast.LENGTH_LONG).show()

    /** Результат — окном, которое висит (msg1942): тост и announceForAccessibility
     *  скринридер может оборвать или не успеть дочитать целиком. Модальный диалог
     *  с текстом ответа и кнопкой «Закрыть» остаётся на экране, пока юзер сам его
     *  не закроет, — ответ можно спокойно прочитать и переслушать пальцем. */
    private fun resultDialog(act: SectionActivity, msg: String) {
        if (act.isFinishing || act.isDestroyed) return
        MaterialAlertDialogBuilder(act)
            .setMessage(msg)
            .setPositiveButton(str(act, R.string.toc_close), null)
            .show()
    }

    /** Ручная проверка (кнопка в Настройках): всегда спрашивает GitHub и
     *  показывает результат — «последняя версия» либо предложение скачать. */
    fun manual(act: SectionActivity) {
        if (act.isFinishing || act.isDestroyed) return
        val loading = MaterialAlertDialogBuilder(act)
            .setMessage(str(act, R.string.update_checking))
            .setNegativeButton(str(act, R.string.toc_close), null)
            .show()
        thread {
            val release = Updater.latestRelease()
            val cur = Updater.currentVersion(act)
            val newer = release != null && Updater.isNewer(release.version, cur)
            act.runOnUiThread {
                runCatching { loading.dismiss() }
                if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                when {
                    release == null -> resultDialog(act, str(act, R.string.update_fail_net))
                    !newer -> resultDialog(act, str(act, R.string.update_latest, cur))
                    else -> offer(act, release)
                }
            }
        }
    }

    /** Тихая авто-проверка (полка). Зовётся при КАЖДОМ показе полки; сама решает,
     *  что сейчас сделать: показать отложенное предложение, запустить сетевую
     *  проверку или промолчать. Сетевая — раз в процесс и не чаще раза в день
     *  (KEY_LAST_DAY), выключенный флажок её отключает вовсе (#37): у GitHub
     *  без токена всего 60 запросов в час с адреса, а операторы сажают сотни
     *  людей за один — дёргать его на каждом старте значит ловить отказ вместо
     *  ответа. Каждое решение пишется в журнал словами: по чужому логу должно
     *  быть видно НЕ только «обновления не было», но и почему молчали. */
    fun auto(act: SectionActivity) {
        // Сначала — то, что нашли раньше и не смогли вставить между делами.
        showPending(act)
        if (autoCheckedRun) return
        autoCheckedRun = true
        if (!isAuto(act)) {
            Diag.log(act, "update", "авто: флажок «проверять автоматически» снят — GitHub не спрашиваю")
            return
        }
        thread {
            // Сегодня уже сверялись — повторный запрос до завтра не нужен.
            if (prefs(act).getString(KEY_LAST_DAY, null) == today()) {
                Diag.log(act, "update", "авто: сегодня уже сверялись — до завтра тихо")
                return@thread
            }
            val release = Updater.latestRelease()
            if (release == null) {
                // Сети не было — день НЕ запоминаем: в следующем запуске попробуем снова.
                Diag.log(act, "update", "авто: GitHub не ответил — проверю при следующем запуске")
                return@thread
            }
            // GitHub ответил — запомнили день.
            prefs(act).edit { putString(KEY_LAST_DAY, today()) }
            val cur = Updater.currentVersion(act)
            if (!Updater.isNewer(release.version, cur)) {
                Diag.log(act, "update", "авто: обновлений нет — на телефоне $cur, на GitHub ${release.version}")
                clearPending(act)
                return@thread
            }
            if (prefs(act).getString(KEY_OFFERED, null) == release.version) {
                Diag.log(act, "update", "авто: вышла ${release.version}, но её уже отклоняли — не навязываю")
                clearPending(act)
                return@thread
            }
            Diag.log(act, "update", "авто: вышла ${release.version} (телефон $cur) — жду праздной полки")
            savePending(act, release)
            main.post { showPending(act) }
        }
    }

    /** Показывает сохранённое предложение, если момент подходящий: полка жива,
     *  читалка закрыта (живой ридер = читает или вот-вот начнёт — не накрываем).
     *  Не подошёл — предложение остаётся лежать и дождётся следующего показа. */
    private fun showPending(act: SectionActivity) {
        if (offerQueued) return
        if (act.isFinishing || act.isDestroyed) return
        val p = prefs(act)
        val version = p.getString(KEY_PENDING, null).orEmpty()
        val url = p.getString(KEY_PENDING_URL, null).orEmpty()
        if (version.isBlank() || !url.startsWith("https://")) {
            if (version.isNotBlank()) clearPending(act)
            return
        }
        if (p.getString(KEY_OFFERED, null) == version ||
            !Updater.isNewer(version, Updater.currentVersion(act))
        ) {
            // Человек уже отклонил эту версию или сам обновился — держать нечего.
            clearPending(act)
            return
        }
        // Активность ридера ПРОВЕРЯЕТСЯ ПОСЛЕ ПАУЗЫ, а не здесь: на возврате с
        // книги окно-дом возобновляется раньше, чем читалка доживает до onDestroy,
        // и мгновенная проверка считала бы «книга ещё открыта» в упор (найдено на
        // эмуляторе 24.12.2026). Не дождёмся праздника — предложение останется
        // лежать и всплывёт на следующем показе полки.
        offerQueued = true
        // Пауза, как и раньше: не накрыть озвучку имени окна, на которое полка
        // только что вернулась. За паузу могла открыться книга — тогда снова
        // откладываем, предложение никуда не денется.
        main.postDelayed({
            if (act.isFinishing || act.isDestroyed || MainActivity.active != null) {
                offerQueued = false
                return@postDelayed
            }
            Diag.log(act, "update", "авто: полка праздная — показываю предложение $version")
            offer(act, Updater.Release(version, url))
        }, 1500)
    }

    private fun savePending(act: SectionActivity, release: Updater.Release) {
        prefs(act).edit {
            putString(KEY_PENDING, release.version)
            putString(KEY_PENDING_URL, release.apkUrl)
        }
    }

    private fun clearPending(act: SectionActivity) {
        prefs(act).edit { remove(KEY_PENDING).remove(KEY_PENDING_URL) }
    }

    /** Только для самопроверки (TestHooks): притвориться, что GitHub нашёл новый
     *  выпуск, не спрашивая GitHub. Дальше предложение идёт обычным путём —
     *  ждёт праздной полки, как настоящее. */
    fun testOffer(c: Context, version: String, url: String) {
        Diag.log(c, "update", "самопроверка: притворяюсь, что вышла $version")
        prefs(c).edit {
            putString(KEY_PENDING, version)
            putString(KEY_PENDING_URL, url)
        }
    }

    private fun offer(act: SectionActivity, release: Updater.Release) {
        if (act.isFinishing || act.isDestroyed) return
        clearPending(act)
        val dlg = MaterialAlertDialogBuilder(act)
            .setTitle(str(act, R.string.update_available_title))
            .setMessage(str(act, R.string.update_available_msg, release.version))
            .setPositiveButton(str(act, R.string.update_download)) { _, _ ->
                downloadAndInstall(act, release)
            }
            .setNegativeButton(str(act, R.string.update_later)) { _, _ ->
                // «Позже»: эту версию больше не навязываем — ни в этом запуске,
                // ни в следующих, пока не выйдет ещё новее.
                Diag.log(act, "update", "${release.version} отклонена кнопкой «Позже» — напомню только про следующую")
                prefs(act).edit { putString(KEY_OFFERED, release.version) }
            }
            .create()
        dlg.setOnDismissListener { offerQueued = false }
        dlg.show()
    }

    private fun downloadAndInstall(act: SectionActivity, release: Updater.Release) {
        if (act.isFinishing || act.isDestroyed) return
        // Android 8+: установка APK из «своего» источника требует разрешения.
        // Просим раньше, чем качать зря: качать 10 МБ и потом упереться в
        // запрет — плохо.
        if (!Updater.canInstallPackages(act)) {
            MaterialAlertDialogBuilder(act)
                .setTitle(str(act, R.string.update_available_title))
                .setMessage(str(act, R.string.update_perm_need))
                .setPositiveButton(str(act, R.string.update_perm_open)) { _, _ ->
                    Updater.openInstallSourceSettings(act)
                }
                .setNegativeButton(str(act, R.string.update_later), null)
                .show()
            return
        }
        val dlg = MaterialAlertDialogBuilder(act)
            .setMessage(str(act, R.string.update_downloading_wait))
            .setNegativeButton(str(act, R.string.toc_close), null)
            .setCancelable(false)
            .show()
        thread {
            var lastPct = -1
            val file = Updater.downloadApk(act, release.apkUrl) { done, total ->
                val pct = if (total > 0) (done * 100 / total).toInt() else -1
                if (pct != lastPct) {
                    lastPct = pct
                    act.runOnUiThread {
                        if (!dlg.isShowing) return@runOnUiThread
                        dlg.setMessage(
                            if (pct >= 0) str(act, R.string.update_downloading, pct)
                            else str(act, R.string.update_downloading_wait)
                        )
                    }
                }
            }
            act.runOnUiThread {
                runCatching { dlg.dismiss() }
                if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                if (file == null) {
                    resultDialog(act, str(act, R.string.update_fail_dl))
                    return@runOnUiThread
                }
                Vibra.confirm(act)
                toast(act, str(act, R.string.update_download_ok))
                if (!Updater.launchInstaller(act)) {
                    resultDialog(act, str(act, R.string.update_fail_install))
                }
            }
        }
    }
}
