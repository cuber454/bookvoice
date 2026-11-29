package com.cuber.bookvoice

import android.content.Context
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlin.concurrent.thread

/**
 * UI автообновления (#35). Логика сети и файлов — в [Updater]; здесь — общие
 * диалоги «проверить / скачать / установить», которыми пользуются и кнопка в
 * Настройках (ручная проверка), и полка (тихая авто-проверка). Всё идёт через
 * окно-секцию [act] и показывает диалоги только пока окно живо.
 */
object UpdateFlow {

    private const val PREFS = "reader"
    private const val KEY_OFFERED = "update_offered_version"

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

    /** Ровно одна авто-проверка за процесс: первый «тихий» показ полки или
     *  возврат из книги её запускает, дальше GitHub до перезапуска не дёргаем. */
    @Volatile
    private var autoCheckedRun = false
    private var pendingRelease: Updater.Release? = null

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

    private fun operationDialog(act: SectionActivity, message: Int, cancel: CancellationSignal): AlertDialog {
        val dialog = MaterialAlertDialogBuilder(act)
            .setMessage(message)
            .setNegativeButton(R.string.toc_close, null)
            .show()
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                cancel.cancel()
                dialog.dismiss()
            }
        }
        act.lifecycle.addObserver(observer)
        dialog.setOnDismissListener {
            cancel.cancel()
            act.lifecycle.removeObserver(observer)
        }
        return dialog
    }

    /** Ручная проверка (кнопка в Настройках): всегда спрашивает GitHub и
     *  показывает результат — «последняя версия» либо предложение скачать. */
    fun manual(act: SectionActivity) {
        if (act.isFinishing || act.isDestroyed) return
        val cancel = CancellationSignal()
        val loading = operationDialog(act, R.string.update_checking, cancel)
        val app = act.applicationContext
        thread {
            val release = Updater.latestRelease(cancel)
            val cur = Updater.currentVersion(app)
            val newer = release != null && Updater.isNewer(release.version, cur)
            act.runOnUiThread {
                val showResult = loading.isShowing && !cancel.isCanceled && !act.isFinishing && !act.isDestroyed
                runCatching { loading.dismiss() }
                if (!showResult) return@runOnUiThread
                when {
                    release == null -> resultDialog(act, str(act, R.string.update_fail_net))
                    !newer -> resultDialog(act, str(act, R.string.update_latest, cur))
                    else -> offer(act, release)
                }
            }
        }
    }

    /** Тихая авто-проверка (полка). Выключенный флажок её отключает (#37): GitHub
     *  зря не дёргаем. Иначе — не чаще раза в день (KEY_LAST_DAY) и только если эту
     *  версию ещё не предлагали («Позже»). Диалог — с паузой, чтобы не накрыть
     *  озвучку имени окна, на которую полка только что вернулась. */
    fun auto(act: SectionActivity) {
        if (!isAuto(act)) return
        pendingRelease?.let {
            offerWhenIdle(act, it)
            return
        }
        if (autoCheckedRun || prefs(act).getString(KEY_LAST_DAY, null) == today()) return
        autoCheckedRun = true
        val app = act.applicationContext
        thread {
            val release = Updater.latestRelease() ?: return@thread
            val cur = Updater.currentVersion(app)
            if (!Updater.isNewer(release.version, cur) ||
                prefs(app).getString(KEY_OFFERED, null) == release.version
            ) {
                prefs(app).edit { putString(KEY_LAST_DAY, today()) }
                return@thread
            }
            main.post {
                pendingRelease = release
                offerWhenIdle(act, release)
            }
        }
    }

    private fun offerWhenIdle(act: SectionActivity, release: Updater.Release) {
        main.postDelayed({
            if (pendingRelease != release || act.isFinishing || act.isDestroyed || !isAuto(act)) return@postDelayed
            if (!act.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || MainActivity.active != null) {
                return@postDelayed
            }
            pendingRelease = null
            prefs(act).edit { putString(KEY_LAST_DAY, today()) }
            offer(act, release)
        }, 1500)
    }

    private fun offer(act: SectionActivity, release: Updater.Release) {
        if (act.isFinishing || act.isDestroyed) return
        MaterialAlertDialogBuilder(act)
            .setTitle(str(act, R.string.update_available_title))
            .setMessage(str(act, R.string.update_available_msg, release.version))
            .setPositiveButton(str(act, R.string.update_download)) { _, _ ->
                downloadAndInstall(act, release)
            }
            .setNegativeButton(str(act, R.string.update_later)) { _, _ ->
                // «Позже»: эту версию больше не навязываем — ни в этом запуске,
                // ни в следующих, пока не выйдет ещё новее.
                prefs(act).edit { putString(KEY_OFFERED, release.version) }
            }
            .show()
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
        val cancel = CancellationSignal()
        val dlg = operationDialog(act, R.string.update_downloading_wait, cancel)
        val app = act.applicationContext
        thread {
            var lastPct = -1
            val file = Updater.downloadApk(app, release.apkUrl, cancel) { done, total ->
                val pct = if (total > 0) (done * 100 / total).toInt() else -1
                if (pct != lastPct) {
                    lastPct = pct
                    act.runOnUiThread {
                        if (!dlg.isShowing || cancel.isCanceled) return@runOnUiThread
                        dlg.setMessage(
                            if (pct >= 0) str(act, R.string.update_downloading, pct)
                            else str(act, R.string.update_downloading_wait)
                        )
                    }
                }
            }
            act.runOnUiThread {
                val showResult = dlg.isShowing && !cancel.isCanceled && !act.isFinishing && !act.isDestroyed
                runCatching { dlg.dismiss() }
                if (!showResult) {
                    file?.delete()
                    return@runOnUiThread
                }
                if (file == null) {
                    resultDialog(act, str(act, R.string.update_fail_dl))
                    return@runOnUiThread
                }
                Vibra.confirm(act)
                toast(act, str(act, R.string.update_download_ok))
                if (!Updater.launchInstaller(act, file)) {
                    file.delete()
                    resultDialog(act, str(act, R.string.update_fail_install))
                }
            }
        }
    }
}
