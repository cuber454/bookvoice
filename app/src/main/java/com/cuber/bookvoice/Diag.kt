package com.cuber.bookvoice

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Лёгкий файловый лог диагностики медиа/аудиофокуса. Пишет построчно в
 * `filesDir/diag.log`, свежие строки — в конец. Файл держим небольшим:
 * перевалил за мегабайт — оставляем последние 600 КБ (см. [MAX_BYTES]).
 *
 * Зачем: разобраться раз и навсегда, кто получает медиа-кнопки гарнитуры и
 * «волшебное касание» TalkBack — наше приложение или чужой плеер. Лог виден
 * слепому пользователю не нужен: файл отправляется в чат кнопкой в
 * Настройках → «Отправить лог в Telegram».
 */
object Diag {
    /** Имя ТЕКУЩЕЙ пробной сборки. Нужно потому, что versionCode у пробных сборок
     *  не меняется (252): по присланному журналу нельзя понять, какая сборка
     *  проверялась, и разбор упирается в догадки (10.10.2026 — журнал с чужого
     *  телефона, по которому так и не удалось решить, есть ли в той сборке защита
     *  от «движок отвечает „готово“, не сказав ни слова»). Менять при КАЖДОЙ
     *  сборке, которую отправляем людям. */
    const val BUILD = "373"

    /** Порог, после которого журнал обрезаем, и сколько хвоста оставляем.
     *
     *  30.09.2026. Было «держим 8000 строк» — при средней строке 190 знаков это
     *  полтора мегабайта, то есть БОЛЬШЕ самого порога. Получалась ловушка: файл
     *  один раз перевалил за мегабайт, дальше КАЖДАЯ новая строка читала и
     *  переписывала весь файл целиком (1,5 МБ на диск, на потоке чтения), а сам
     *  журнал так и оставался полуторамегабайтным — тестер присылал именно такие,
     *  и чтение при этом подтормаживало. Теперь обрезка по байтам с запасом:
     *  пока порог не перевалили — файл не трогаем вовсе, после обрезки остаётся
     *  600 КБ, и следующий раз файл пишется целиком не раньше, чем наберётся
     *  ещё столько же. */
    private const val MAX_BYTES = 1_200_000L
    private const val KEEP_BYTES = 600_000

    /** Потолок длины ОДНОЙ СТРОКИ: в журнале попадаются простыни (например,
     *  «shelf: строка «…»» на 325 знаков), а для разбора хватает начала. */
    private const val MAX_LINE = 220

    /** Сколько СТРОК держим в одной записи журнала (19.12.2026). Нужен потолок
     *  именно по строкам: стек падения — это сорок строк, и обрезать его целиком
     *  до одного знака нельзя, иначе в присланном журнале остаётся слово «CRASH»
     *  без единой причины. Лишние строки помечаем словом, а не молчим. */
    private const val MAX_LINES = 40

    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** ЗЕРКАЛО ЖУРНАЛА В LOGCAT (24.10.2026). Нужно для САМОПРОВЕРКИ: файл
     *  журнала лежит в приватной папке приложения, а `run-as` на этом телефоне
     *  сломан (SELinux: `targetSdkVersion=36:fromRunAs`), поэтому журнал иначе
     *  видит только сам Серж и только из приложения.
     *
     *  Включается ТОЛЬКО командой из [TestHooks] и живёт в памяти процесса: у
     *  обычного человека logcat не засоряется, после перезапуска флаг снова
     *  false. Строки идут с тегом [LOGCAT_TAG]. */
    @Volatile var mirrorToLogcat = false

    /** Тег зеркала в logcat. Короткий: по нему фильтруем (`adb logcat -s BV`). */
    const val LOGCAT_TAG = "BV"

    @Volatile private var dir: File? = null

    private fun file(c: Context): File {
        var d = dir
        if (d == null) {
            d = c.filesDir
            dir = d
        }
        return File(d, "diag.log")
    }

    @Synchronized
    fun log(c: Context, tag: String, msg: String) {
        val d = dir
        if (d == null) {
            dir = c.filesDir
        }
        write(File(dir, "diag.log"), tag, msg)
    }

    /** Строка в журнал БЕЗ контекста: папку журнала помнит первый вызов [log].
     *  Нужна разбору книги ([PdfParser]): он контекста не знает, а написать о
     *  выброшенном мусоре обязан — иначе это гадание, а не проверка. Журнал ещё
     *  не открывали (папка неизвестна) — молчим. */
    @Synchronized
    fun log(tag: String, msg: String) {
        val d = dir ?: return
        write(File(d, "diag.log"), tag, msg)
    }

    private fun write(f: File, tag: String, msg: String) {
        try {
            // 19.12.2026: прежняя обрезка считала знаки ВСЕЙ записи, а запись о
            // падении многострочная — шапка «падение в потоке ...» плюс стек.
            // 220 знаков съедались шапкой, и тестер присылал журнал, где из
            // падения видна только первая буква стека. Теперь потолок на каждую
            // строку, а всего строк — MAX_LINES: тип исключения и его первые
            // кадры доходят до журнала всегда.
            val parts = msg.split('\n')
            val sb = StringBuilder("[${fmt.format(Date())}] $tag: ")
            for (i in parts.indices) {
                if (i == MAX_LINES) {
                    sb.append('\n').append("... ещё ").append(parts.size - i).append(" строк не помещается")
                    break
                }
                if (i > 0) sb.append('\n')
                val l = parts[i]
                if (l.length > MAX_LINE) sb.append(l.take(MAX_LINE)).append('\u2026') else sb.append(l)
            }
            val line = sb.toString()
            FileOutputStream(f, true).use { it.write((line + "\n").toByteArray(Charsets.UTF_8)) }
            if (f.length() > MAX_BYTES) trim(f)
            // Зеркало для самопроверки (см. [mirrorToLogcat]): та же строка, только
            // в системный журнал, откуда её можно прочитать по кабелю.
            if (mirrorToLogcat) runCatching { android.util.Log.i(LOGCAT_TAG, line) }
        } catch (_: Exception) {
        }
    }

    /** Строка-заголовок нового запуска приложения — по ней в логе видно границу сеанса. */
    fun header(c: Context) {
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val info = runCatching {
            val pi = c.packageManager.getPackageInfo(c.packageName, 0)
            val code = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(pi)
            (pi.versionName ?: "?") to code
        }.getOrDefault("?" to 0L)
        log(
            c, "app",
            "=== BookVoice v${info.first} сборка ${info.second} (проба $BUILD) $day, " +
                "устройство ${android.os.Build.MODEL}, " +
                "Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT}) ===",
        )
        // 18.11.2026, разбор журнала тестера (Redmi Note 9 Pro): система гасила
        // наш процесс с причиной «нехватка памяти», и в логе не было НИ ОДНОГО
        // числа, по которому можно сказать «мало» или «хватает». Теперь пишем
        // сразу: сколько памяти в телефоне, сколько свободно в этот момент,
        // считает ли система её низкой, и сколько максимум может занять наш
        // кучевой heap. Разбор «у неё слабый телефон или это мы» теперь идёт по
        // этим цифрам, а не по догадкам.
        val mem = runCatching {
            val am = c.getSystemService(android.content.Context.ACTIVITY_SERVICE)
                as? android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo()
            if (am == null) null else {
                am.getMemoryInfo(mi)
                val rt = Runtime.getRuntime()
                Triple(
                    mi.totalMem / 1048576,
                    mi.availMem / 1048576,
                    "куча ${rt.totalMemory() / 1048576}/${rt.maxMemory() / 1048576} МБ" +
                        (if (mi.lowMemory) ", система считает память низкой" else "")
                )
            }
        }.getOrNull()
        if (mem == null) {
            log(c, "app", "память телефона прочитать не удалось")
        } else {
            log(
                c, "app",
                "память: всего ${mem.first} МБ, свободно ${mem.second} МБ, ${mem.third}"
            )
        }
    }

    /** Короткая память-строка для журнала: сколько свободно и сколько держим мы.
     *  Нужна там, где что-то срывается, чтобы по журналу отличить «телефону не
     *  хватило» от «мы сами тормозим». (18.11.2026, разбор журнала тестера.) */
    fun memoryLine(c: Context): String = runCatching {
        val am = c.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            ?: return "память не прочитать"
        val mi = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val rt = Runtime.getRuntime()
        "свободно ${mi.availMem / 1048576} из ${mi.totalMem / 1048576} МБ" +
            (if (mi.lowMemory) ", память низкая" else "") +
            "; наша куча ${rt.totalMemory() / 1048576} из ${rt.maxMemory() / 1048576} МБ"
    }.getOrDefault("память не прочитать")

    fun clear(c: Context) {
        file(c).delete()
        // 30.09.2026: вместе с журналом забываем и след заминок (StallLog) —
        // человек, нажавший «Очистить журнал», ждёт пустого листа и в окне
        // «Не засыпать».
        StallLog.clear(c)
    }

    fun fileUri(c: Context): File = file(c)

    /** Оставить хвост [KEEP_BYTES] байт — по границе строки, чтобы файл не
     *  начинался с огрызка. Считаем именно байты, а не знаки: журнал русский,
     *  и знак занимает два байта. Первой строкой пишем отметку об обрезке —
     *  иначе в присланном журнале непонятно, почему он начинается с середины. */
    private fun trim(f: File) {
        val bytes = f.readBytes()
        if (bytes.size <= KEEP_BYTES) return
        var from = (bytes.size - KEEP_BYTES).coerceAtLeast(0)
        var nl = from
        while (nl < bytes.size && bytes[nl] != '\n'.code.toByte()) nl++
        from = if (nl < bytes.size) nl + 1
        else (bytes.size - KEEP_BYTES / 2).coerceAtLeast(0)
        val keep = bytes.copyOfRange(from, bytes.size)
        val head = ("[${fmt.format(Date())}] diag: журнал обрезан по размеру " +
            "(оставлено ${keep.size / 1024} КБ)\n").toByteArray(Charsets.UTF_8)
        FileOutputStream(f, false).use {
            it.write(head)
            it.write(keep)
        }
    }
}
