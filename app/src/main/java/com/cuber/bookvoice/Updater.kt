package com.cuber.bookvoice

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.CancellationSignal
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Автообновление (задача #35). Спрашивает у GitHub последний релиз BookVoice
 * (репозиторий cuber454/bookvoice), сравнивает с установленной версией и, если
 * вышла новее, даёт ссылку на APK; качает его во внутреннее хранилище и
 * передаёт системному установщику.
 *
 * Где показывается — решают страницы: вручную из «Настроек» (кнопка
 * «Проверить обновление») и автоматически с полки, когда книга не читается.
 * Скачанный APK кладём в кэш — FileProvider отдаёт его установщику
 * (file_paths.xml), так что установщик получает наш файл через content://.
 */
object Updater {

    /** GitHub API: последний релиз репозитория. tag_name = "v0.3.90" и т.п. */
    private const val API_LATEST = "https://api.github.com/repos/cuber454/bookvoice/releases/latest"
    private const val UA = "Mozilla/5.0 (Linux; Android) BookVoice-Updater"
    private const val UPDATE_DIR = "updates"
    private const val APK_PREFIX = "BookVoice-update-"
    private const val KEEP_MS = 24 * 60 * 60 * 1000L
    private val downloading = AtomicBoolean(false)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Сведения о релизе: версия без "v" и прямая ссылка на APK-ассет. */
    data class Release(val version: String, val apkUrl: String)

    /** Текущая версия приложения (versionName), напр. "0.3.89". */
    fun currentVersion(c: Context): String = runCatching {
        c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: ""
    }.getOrDefault("")

    /** "0.3.90" > "0.3.89"? Сравнение по числовым сегментам. */
    fun isNewer(a: String, b: String): Boolean {
        val pa = versionParts(a) ?: return false
        val pb = versionParts(b) ?: return false
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun versionParts(version: String): List<Int>? =
        version.split('.').map { part ->
            if (part.any { it !in '0'..'9' }) return null
            part.toIntOrNull() ?: return null
        }

    /** Последний релиз с APK; null — нет сети, релиза или APK в нём. */
    fun latestRelease(cancel: CancellationSignal? = null): Release? = runCatching {
        val req = Request.Builder()
            .url(API_LATEST)
            .header("User-Agent", UA)
            .header("Accept", "application/vnd.github+json")
            .build()
        val call = client.newCall(req)
        cancel?.setOnCancelListener { call.cancel() }
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val obj = JSONObject(body)
                val tag = obj.optString("tag_name", "").removePrefix("v")
                if (versionParts(tag) == null) return null
                val assets = obj.optJSONArray("assets") ?: return null
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name")
                    val url = asset.optString("browser_download_url")
                    if (name.endsWith(".apk", ignoreCase = true) && url.toUri().scheme == "https") {
                        return Release(tag, url)
                    }
                }
                null
            }
        } finally {
            cancel?.setOnCancelListener(null)
        }
    }.getOrNull()

    /** Возвращает полностью полученный APK с подходящими пакетом, версией и подписью. */
    fun downloadApk(
        c: Context, url: String, cancel: CancellationSignal, onProgress: (done: Long, total: Long) -> Unit,
    ): File? {
        if (!downloading.compareAndSet(false, true)) return null
        var staging: File? = null
        var ready = false
        try {
            cancel.throwIfCanceled()
            val dir = File(c.cacheDir, UPDATE_DIR).apply { mkdirs() }
            val cutoff = System.currentTimeMillis() - KEEP_MS
            dir.listFiles()?.forEach { file ->
                if (file.name.startsWith(APK_PREFIX) && file.extension == "apk" && file.lastModified() < cutoff) {
                    file.delete()
                }
            }
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            val call = client.newCall(req)
            cancel.setOnCancelListener { call.cancel() }
            val verified = call.execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val total = body.contentLength()
                val out = File.createTempFile(APK_PREFIX, ".apk", dir).also { staging = it }
                body.byteStream().use { input ->
                    out.outputStream().use { output ->
                        val buffer = ByteArray(32 * 1024)
                        var done = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            done += count
                            onProgress(done, total)
                        }
                    }
                }
                cancel.throwIfCanceled()
                if (total >= 0 && out.length() != total) return null
                if (!isCompatibleUpdate(c, out)) return null
                out
            }
            cancel.throwIfCanceled()
            ready = true
            return verified
        } catch (_: Exception) {
            return null
        } finally {
            cancel.setOnCancelListener(null)
            if (!ready) staging?.delete()
            downloading.set(false)
        }
    }

    @Suppress("DEPRECATION")
    private fun isCompatibleUpdate(c: Context, file: File): Boolean {
        val modern = Build.VERSION.SDK_INT >= 28
        val flags = if (modern) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val pm = c.packageManager
        val installed = pm.getPackageInfo(c.packageName, flags)
        val update = pm.getPackageArchiveInfo(file.path, flags) ?: return false
        if (update.packageName != c.packageName) return false
        if (modern) {
            if (update.longVersionCode <= installed.longVersionCode) return false
            val old = installed.signingInfo ?: return false
            val next = update.signingInfo ?: return false
            val current = old.apkContentsSigners?.toSet().orEmpty()
            if (current.isEmpty()) return false
            return if (old.hasMultipleSigners() || next.hasMultipleSigners()) {
                current == next.apkContentsSigners?.toSet()
            } else {
                current.singleOrNull() in next.signingCertificateHistory.orEmpty()
            }
        }
        val current = installed.signatures?.toSet().orEmpty()
        return update.versionCode > installed.versionCode && current.isNotEmpty() &&
            current == update.signatures?.toSet()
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
    fun launchInstaller(act: Activity, f: File): Boolean = runCatching {
        if (!f.isFile) return false
        val uri = FileProvider.getUriForFile(act, "${act.packageName}.fileprovider", f)
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        act.startActivity(i)
        true
    }.getOrDefault(false)
}
