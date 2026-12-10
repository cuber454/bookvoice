package com.cuber.bookvoice

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request
import androidx.core.net.toUri

/**
 * Автообновление (задача #35). Спрашивает у GitHub последний релиз BookVoice
 * (репозиторий cuber454/bookvoice), сравнивает с установленной версией и, если
 * вышла новее, даёт ссылку на APK; качает его во внутреннее хранилище и
 * передаёт системному установщику.
 *
 * Где показывается — решают страницы: вручную из «Настроек» (кнопка
 * «Проверить обновление») и автоматически с полки, когда книга не читается.
 * Скачанный APK кладём в filesDir — FileProvider уже отдаёт эту папку наружу
 * (file_paths.xml), так что установщик получает наш файл через content://.
 *
 * ПРОВЕРКА ФАЙЛА (08.12.2026, взято из правки участника, pull request #1,
 * тема «проверка подписи APK»). Раньше установщику отдавалось ВСЁ, что
 * скачалось: подмена адреса или файла на путанице в зеркалах дала бы тестеру
 * чужой APK, и отказывал бы уже система — невнятно и после ожидания. Теперь
 * файл считается годным только по трём признакам: ТОТ ЖЕ пакет, версия КОДом
 * СТРОГО НОВЕЕ установленной и подпись СОВПАДАЕТ с подписью установленного
 * приложения (те же сертификаты — иначе система всё равно ответила бы
 * INSTALL_FAILED_UPDATE_INCOMPATIBLE). Проверка — до показа кнопки «Установить»:
 * не прошло — в журнал причина, файл стёрт, человеку обычная «не скачалось».
 * Ручка скачивания в каталоге (библиотека качает сама) этого касания НЕ трогает.
 */
object Updater {

    /** GitHub API: последний релиз репозитория. tag_name = "v0.3.90" и т.п. */
    private const val API_LATEST = "https://api.github.com/repos/cuber454/bookvoice/releases/latest"
    private const val UA = "Mozilla/5.0 (Linux; Android) BookVoice-Updater"
    private const val APK_FILE = "BookVoice-update.apk"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Одна качалка обновления за раз (см. [downloadApk]). */
    private val downloading = AtomicBoolean(false)

    /** Сведения о релизе: версия без "v" и прямая ссылка на APK-ассет. */
    data class Release(val version: String, val apkUrl: String)

    /** Текущая версия приложения (versionName), напр. "0.3.89". */
    fun currentVersion(c: Context): String = runCatching {
        c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: ""
    }.getOrDefault("")

    /** "0.3.90" > "0.3.89"? Сравнение по числовым сегментам. */
    fun isNewer(a: String, b: String): Boolean {
        val pa = a.split('.').mapNotNull { it.toIntOrNull() }
        val pb = b.split('.').mapNotNull { it.toIntOrNull() }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Последний релиз с APK; null — нет сети, релиза или APK в нём. */
    fun latestRelease(): Release? = runCatching {
        val req = Request.Builder()
            .url(API_LATEST)
            .header("User-Agent", UA)
            .header("Accept", "application/vnd.github+json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string() ?: return null
            val obj = JSONObject(body)
            val tag = obj.optString("tag_name", "").removePrefix("v")
            if (tag.isBlank()) return null
            val assets = obj.optJSONArray("assets") ?: return null
            var apk: String? = null
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                if (a.optString("name", "").endsWith(".apk")) {
                    apk = a.optString("browser_download_url", "")
                    break
                }
            }
            // 08.12.2026 (из правки участника): адрес APK обязан быть https —
            // GitHub отдаёт ассеты только так, иной адрес значит подмену.
            val url = apk?.takeIf { it.isNotBlank() && it.toUri().scheme == "https" }
                ?: return null
            Release(tag, url)
        }
    }.getOrNull()

    /** Скачивает APK во временный файл, ПРОВЕРЯЕТ его (пакет, код версии,
     *  подпись — см. шапку) и только тогда перекладывает в filesDir/[APK_FILE].
     *  Прогресс — (готово, всего) байтов, всего может быть -1 (сервер размера
     *  не прислал). Возвращает проверенный файл или null; негодный файл
     *  стирается, в журнал идёт причина. */
    fun downloadApk(c: Context, url: String, onProgress: (done: Long, total: Long) -> Unit): File? {
        // Две качалки одного файла разом портят staging — вторая просто уходит.
        if (!downloading.compareAndSet(false, true)) {
            Diag.log(c, "update", "качание обновления уже идёт — повторный старт отброшен")
            return null
        }
        var staging: File? = null
        return try {
            if (url.toUri().scheme != "https") {
                // 08.12.2026 (из правки участника): GitHub отдаёт релизы только по
                // https; любой иной адрес — подмена, и качать его незачем.
                Diag.log(c, "update", "адрес APK не https — качание отменено")
                return null
            }
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            val verified = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val total = body.contentLength()
                // Staging — РЯДОМ с конечным файлом (та же папка): перенос
                // renameTo тогда надёжен, а FileProvider наружу не показывает
                // ничего: временное имя оканчивается на ".part", не ".apk".
                val out = File(c.filesDir, APK_FILE + ".part")
                staging = out
                body.byteStream().use { input ->
                    out.outputStream().use { fos ->
                        val buf = ByteArray(32 * 1024)
                        var done = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            fos.write(buf, 0, n)
                            done += n
                            onProgress(done, total)
                        }
                    }
                }
                // Обрыв по сети: сервер назвал размер, а пришло меньше — не файл.
                if (total >= 0 && out.length() != total) {
                    Diag.log(c, "update", "качание оборвалось: ${out.length()} из $total байтов")
                    return null
                }
                if (!isCompatibleUpdate(c, out)) return null
                val ready = File(c.filesDir, APK_FILE)
                runCatching { ready.delete() }
                if (!out.renameTo(ready)) {
                    Diag.log(c, "update", "проверенный APK не переложен в рабочую папку")
                    return null
                }
                staging = null
                ready
            }
            verified
        } catch (e: Exception) {
            null
        } finally {
            staging?.let { runCatching { it.delete() } }
            downloading.set(false)
        }
    }

    /** Годится ли скачанный файл как ОБНОВЛЕНИЕ именно этого приложения:
     *  тот же пакет, код версии строго новее, подпись как у установленного.
     *  Ложь — с причиной в журнал. Сверка подписи по образцу правки участника
     *  (08.12.2026): на новых Android — apkContentsSigners, при ротации ключа
     *  — история подписей; на Android 7 и 8 — массив signatures. */
    private fun isCompatibleUpdate(c: Context, file: File): Boolean {
        fun bad(why: String): Boolean {
            Diag.log(c, "update", "APK отвергнут: $why")
            return false
        }
        val pm = c.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            legacySigningFlag()
        }
        val installed = runCatching { pm.getPackageInfo(c.packageName, flags) }.getOrNull()
            ?: return bad("не читается установленное приложение")
        val update = runCatching {
            pm.getPackageArchiveInfo(file.absolutePath, flags)
        }.getOrNull() ?: return bad("скачанный файл не читается как APK")
        if (update.packageName != c.packageName) return bad("пакет не совпадает")
        val curCode = PackageInfoCompat.getLongVersionCode(installed)
        val newCode = PackageInfoCompat.getLongVersionCode(update)
        // Ровно тот же код установщик ставить НЕ станет (или это downgrade),
        // значит предлагать файл бессмысленно: релиз обязан поднимать versionCode.
        if (newCode <= curCode) return bad("код версии $newCode не новее установленного $curCode")
        val same = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val now = installed.signingInfo ?: return bad("нет подписи у установленного")
            val next = update.signingInfo ?: return bad("нет подписи у скачанного")
            val cur = now.apkContentsSigners?.toSet().orEmpty()
            if (cur.isEmpty()) return bad("пустой список сертификатов установленного")
            if (now.hasMultipleSigners() || next.hasMultipleSigners()) {
                cur == next.apkContentsSigners?.toSet()
            } else {
                // Один подписьант: при ротации ключа считаем годным и вход в
                // историю подписей нового файла.
                cur.singleOrNull() in next.signingCertificateHistory.orEmpty()
            }
        } else {
            sameLegacySigners(installed, update)
        }
        if (!same) return bad("подпись не совпадает с установленной")
        Diag.log(c, "update", "APK проверен: пакет тот же, код $newCode > $curCode, подпись совпала")
        return true
    }

    /** До Android 9 PackageManager выдаёт сертификаты APK по этому флагу. */
    @Suppress("DEPRECATION")
    private fun legacySigningFlag(): Int = PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun sameLegacySigners(installed: PackageInfo, update: PackageInfo): Boolean {
        val signers = installed.signatures?.toSet().orEmpty()
        return signers.isNotEmpty() && signers == update.signatures?.toSet()
    }

    /** Разрешено ли приложению ставить APK из «своего» источника (Android 8+). */
    fun canInstallPackages(c: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()

    /** Экран «Разрешить установку из этого источника» для нашего приложения. */
    fun openInstallSourceSettings(c: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            runCatching {
                val i = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${c.packageName}".toUri(),
                )
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                c.startActivity(i)
            }
        }
    }

    /** Передать скачанный APK системному установщику. */
    fun launchInstaller(act: Activity): Boolean = runCatching {
        val f = File(act.filesDir, APK_FILE)
        if (!f.exists()) return false
        val uri = FileProvider.getUriForFile(act, "${act.packageName}.fileprovider", f)
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        act.startActivity(i)
        true
    }.getOrDefault(false)
}
