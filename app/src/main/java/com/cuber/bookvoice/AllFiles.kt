package com.cuber.bookvoice

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.Settings
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import androidx.core.net.toUri

/** «Доступ ко всем файлам» (msg1170/1172): железная запись в любую папку.
 *
 *  Проблема: часть сторонних проводников (MixPlorer и т.п.) отдают SAF-tree,
 *  но их provider не умеет createDocument — любая запись через
 *  DocumentsContract падает (Invalid URI / «нет прав на запись»). Читать из
 *  такой папки можно, писать нельзя.
 *
 *  Решение: если у приложения включён «Доступ ко всем файлам»
 *  (MANAGE_EXTERNAL_STORAGE), выбранную SAF-папку можно сопоставить с реальным
 *  путём на диске (/storage/…) и писать туда обычными File — как пишет сам
 *  проводник. Это запасной путь: сначала всегда пробуем штатный SAF, и только
 *  когда он не вышел — реальный путь, а за ним внутренняя память приложения.
 */
object AllFiles {

    /** Есть ли полный доступ к файлам. До Android 11 scoped storage нет — тогда
     *  спрашиваем настоящие разрешения на хранилище (06.12.2026).
     *
     *  Раньше здесь стояло «до Android 11 доступ есть всегда», и это было
     *  неправдой: разрешений на хранилище в манифесте не было вовсе, поэтому на
     *  Android 7–10 прямая запись и чтение папки книг упирались в отказ доступа,
     *  а окна говорили «папка не пишет» и «файла нет». На телефоне Сержа
     *  (Android 17) это не видно: там работает «Доступ ко всем файлам». */
    fun granted(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Environment.isExternalStorageManager()
        else -> legacyGranted(context)
    }

    /** Разрешения на хранилище до Android 11 (API 24–29). */
    private fun legacyGranted(c: Context): Boolean =
        c.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            c.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    private val legacyPerms = arrayOf(
        android.Manifest.permission.READ_EXTERNAL_STORAGE,
        android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
    )

    private const val REQ_LEGACY_STORAGE = 4211

    /** Открыть системный экран «Доступ ко всем файлам» для нашего приложения.
     *
     *  24.10.2026 (у Сержа новая прошивка, и жалоба «приложение говорит, что
     *  разрешения нет, а само никуда не заходит»): теперь переходов несколько и
     *  каждый отказ пишется в журнал. Порядок: (1) страница доступа ИМЕННО нашего
     *  приложения — там один переключатель и название BookVoice; (2) общий список
     *  «Доступ ко всем файлам»; (3) страница приложения в системных настройках —
     *  оттуда до доступа два касания, но она есть всегда. Молча ничего не
     *  глотаем: без строки в журнале потом не отличить «система не дала» от
     *  «мы не позвали». */
    fun openSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // 06.12.2026: до Android 11 системного экрана «Доступ ко всем файлам»
            // нет. Раньше здесь стоял молчаливый return, и человек, у которого
            // папка не писала, не получал вообще ничего. Теперь просим обычные
            // разрешения на хранилище: окно есть, ответ системы учитывается.
            val act = context as? android.app.Activity
            if (act == null) {
                // Разрешение спрашивают только из окна: у контекста службы нет
                // права показать системный запрос.
                Diag.log(context, "settings", "разрешения на хранилище: контекст без окна, запрос невозможен")
                return
            }
            Diag.log(context, "settings", "прошу разрешения на хранилище (Android ${Build.VERSION.SDK_INT})")
            act.requestPermissions(legacyPerms, REQ_LEGACY_STORAGE)
            return
        }
        val attempts = listOf(
            "страница доступа приложения" to Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                .setData("package:${context.packageName}".toUri()),
            "общий список «Доступ ко всем файлам»" to
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
            "страница приложения в настройках" to Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData("package:${context.packageName}".toUri()),
        )
        for ((what, intent) in attempts) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val r = runCatching { context.startActivity(intent) }
            if (r.isSuccess) {
                Diag.log(context, "settings", "доступ ко всем файлам: открыл $what")
                return
            }
            Diag.log(context, "settings", "доступ ко всем файлам: $what НЕ открылся — ${r.exceptionOrNull()}")
        }
    }

    /** Сопоставить SAF-tree с реальным каталогом на диске. Tree внешнего
     *  хранилища имеет вид content://…/tree/<том>:<путь>; том «primary» — это
     *  /storage/emulated/0, остальные тома Android монтирует в /storage/<том>
     *  (так выглядит и карта MixPlorer: 0A99-3BD7:Books → /storage/0A99-3BD7/Books).
     *  Не можем сопоставить (чужой sandbox-провайдер) → null, остаёмся на SAF. */
    fun resolveDir(context: Context, tree: Uri): File? {
        return try {
            val doc = DocumentsContract.getTreeDocumentId(tree)
            val colon = doc.indexOf(':')
            if (colon <= 0) return null
            val volume = doc.substring(0, colon)
            var rel = doc.substring(colon + 1)
            val root = when {
                volume == "primary" -> primaryStorageDirectory(context) ?: return null
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                    context.getSystemService(StorageManager::class.java)?.storageVolumes
                        ?.firstOrNull { it.uuid.equals(volume, ignoreCase = true) }?.directory ?: return null
                else -> File("/storage/$volume")
            }
            if (!root.isDirectory) return null
            if (rel.contains("%")) rel = android.net.Uri.decode(rel)
            if (rel.isEmpty()) root else File(root, rel)
        } catch (_: Exception) {
            null
        }
    }

    internal fun primaryStorageDirectory(context: Context): File? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.getSystemService(StorageManager::class.java)?.primaryStorageVolume?.directory
        } else {
            // StorageVolume.directory доступен начиная с Android 11.
            Environment.getExternalStorageDirectory()
        }

    /** Записать файл реальным путём в папку выбранного дерева. Вернёт File или
     *  null (нет доступа / не сопоставилось / запись не удалась). */
    fun writeViaRealPath(context: Context, tree: Uri, name: String, bytes: ByteArray): File? {
        if (!granted(context)) return null
        val dir = resolveDir(context, tree) ?: return null
        return try {
            if (!dir.isDirectory) dir.mkdirs()
            val f = File(dir, name)
            f.writeBytes(bytes)
            f
        } catch (_: Exception) {
            null
        }
    }

    /** Проверка реальным путём: можем ли создать и удалить файл в папке дерева. */
    fun probeViaRealPath(context: Context, tree: Uri): Boolean {
        if (!granted(context)) return false
        val dir = resolveDir(context, tree) ?: return false
        return try {
            if (!dir.isDirectory) dir.mkdirs()
            val f = File.createTempFile("BookVoice_probe_", ".tmp", dir)
            try {
                f.writeBytes(byteArrayOf(1))
                true
            } finally {
                f.delete()
            }
        } catch (_: Exception) {
            false
        }
    }

    /** Спросить владельца: включить «Доступ ко всем файлам» — выбранная папка
     *  не даёт писать обычным SAF-способом, но заработает реальным путём. */
    fun ask(activity: android.app.Activity, explain: String) {
        if (granted(activity)) return
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.all_files_title)
            .setMessage(explain)
            .setPositiveButton(R.string.all_files_open) { _, _ -> openSettings(activity) }
            .setNegativeButton(R.string.all_files_later, null)
            .show()
    }
}
