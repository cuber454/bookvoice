package com.cuber.bookvoice

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import androidx.core.net.toUri

/**
 * Запись библиотеки: одна книга. [uri] — content-uri (SAF), по нему же
 * хранится позиция чтения и статус. [name] — имя файла, [title]/[author] —
 * разобранные из FB2/EPUB, если доступны. [annotation] — текст из
 * <description><annotation> (FB2), если он есть; null = файл ради аннотации
 * ещё не читался, "" (пустая строка) = читался, аннотации в файле нет.
 * [sourceUrl] — прямая ссылка скачивания из каталога (для доскачивания, #100).
 * [voiceEngine]/[voice]/[voiceSpeed] — свой голос книги (#102): пишутся только
 * когда для книги включено «Запомнить для этой книги»; null = своего нет.
 */
data class BookRecord(
    val uri: String,
    val name: String,
    val title: String? = null,
    val author: String? = null,
    val annotation: String? = null,
    val sourceUrl: String? = null,
    val voiceEngine: String? = null,
    val voice: String? = null,
    val voiceSpeed: Float? = null,
    val addedAt: Long,
    val lastOpenedAt: Long = 0L,
    val status: Int = BookRecord.STATUS_NEW,
    val chapter: Int = 0,
    val sentence: Int = 0,
    // Сколько прочитано в процентах — по месту среди предложений книги, той же
    // «линейкой», что слайдер читалки (msg1380). Считает и сохраняет MainActivity
    // при открытии/паузе — библиотека только читает готовое значение и озвучивает
    // его, не открывая файл.
    val readPct: Int = 0,
    // «Избранное» (msg2555): пользовательская пометка, НЕ статус — книга может
    // стоять в любой статусной вкладке и одновременно в «Избранном». Вкладка
    // «Избранное» фильтрует по этому флагу; ставится/снимается из меню книги.
    val favorite: Boolean = false,
    // Ручное «название для полки» (msg2559): задаёт владелец в «Переименовать».
    // Показывается вместо [title]/[name] (см. [displayTitle]); файл и его имя
    // на диске не трогаются. null = своё название не задано.
    val customTitle: String? = null,
    // msg6042: серия книги и номер в ней (из fb2). null = «ещё не проверяли»,
    // "" = «проверено, серии нет» — та же разница, что у [annotation].
    val series: String? = null,
    val seriesNo: String? = null,
    // 16.12.2026 (просьба Сержа: «докачать все книги этой серии»): адрес ленты
    // серии, из которой книгу качали пачкой. По нему полка знает, где искать
    // недостающие книги и в какую библиотеку идти за входом. null — книгу качали
    // не из ленты серии (добавили файлом, скачали по одной, старая версия).
    val seriesFeed: String? = null,
) {
    // Своё название важнее метаданных из файла (title), те — важнее имени
    // файла. У ручного названия приоритет и оно не перезаписывается при чтении
    // файла: пишется в отдельное поле, title живёт своей жизнью.
    // 09.10.2026: название из метаданных берём, только если оно похоже на название
    // (см. [usableTitle]). У книги Сержа «Звонок для родителя» в title лежало
    // «(=^..^=)» — полка показывала ЭТО, а годное имя файла пряталось за ним.
    //
    // 18.12.2026 (жалоба тестера «полка падает» на пяти тысячах книг): название
    // ЗНАЧИМОЕ, но вычисляемое, и раньше считалось заново на каждое обращение —
    // а обращений на запись за один показ полки набегает десяток (сортировка,
    // склейка дублей, подпись серии, строка списка, номер в серии). Внутри у него
    // ещё и проверка [usableTitle] — два прохода по строке. Поле неизменное
    // (запись — data class, правки уходят через copy → новый объект), поэтому
    // ответ запоминаем на самом объекте: копия списка его честно пересчитает.
    @Volatile
    private var shownTitle: String? = null

    val displayTitle: String
        get() {
            shownTitle?.let { return it }
            val v = customTitle?.takeIf { it.isNotBlank() }
                ?: title?.takeIf { usableTitle(it) }
                ?: fileTitle
            shownTitle = v
            return v
        }

    /** Имя файла без расширения — запасное название строки полки: «.pdf» в
     *  названии книги не нужно (скринридер читает его как отдельное слово). */
    val fileTitle: String
        get() = name.substringBeforeLast('.', name).trim().ifBlank { name }

    companion object {
        const val STATUS_NEW = 0
        const val STATUS_READING = 1
        const val STATUS_FINISHED = 2

        /** Похоже ли название из метаданных файла на настоящее название. Требуем
         *  минимум три буквы и половину знаков буквами или цифрами: служебные
         *  строки сканов и PDF («(=^..^=)», «untitled», «Microsoft Word — 1»)
         *  названиями не считаем — лучше имя файла, чем мусор. Те же правила, что
         *  в `PdfParser.looksLikeTitle` (09.10.2026). */
        fun usableTitle(t: String?): Boolean {
            if (t.isNullOrBlank()) return false
            if (t.count { it.isLetter() } < 3) return false
            return t.count { it.isLetterOrDigit() } * 2 >= t.length
        }

        fun fromJson(o: JSONObject) = BookRecord(
            uri = o.getString("uri"),
            name = o.getString("name"),
            title = o.optString("title").ifBlank { null },
            author = o.optString("author").ifBlank { null },
            annotation = if (o.has("annotation")) o.optString("annotation") else null,
            sourceUrl = o.optString("sourceUrl").ifBlank { null },
            voiceEngine = o.optString("voiceEngine").ifBlank { null },
            voice = o.optString("voice").ifBlank { null },
            voiceSpeed = if (o.has("voiceSpeed"))
                o.optDouble("voiceSpeed", 0.0).toFloat().takeIf { it > 0f } else null,
            addedAt = o.optLong("addedAt"),
            lastOpenedAt = o.optLong("lastOpenedAt"),
            status = o.optInt("status", STATUS_NEW),
            chapter = o.optInt("chapter"),
            sentence = o.optInt("sentence"),
            readPct = o.optInt("readPct"),
            favorite = o.optBoolean("favorite"),
            customTitle = o.optString("customTitle").ifBlank { null },
            // Пустая строка здесь значима («проверено, серии нет») — в отличие от
            // названия, её не схлопываем в null (как annotation).
            series = if (o.has("series")) o.optString("series") else null,
            seriesNo = o.optString("seriesNo").ifBlank { null },
            seriesFeed = o.optString("seriesFeed").ifBlank { null },
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("uri", uri)
        put("name", name)
        title?.let { put("title", it) }
        author?.let { put("author", it) }
        annotation?.let { put("annotation", it) }
        sourceUrl?.let { put("sourceUrl", it) }
        voiceEngine?.let { put("voiceEngine", it) }
        voice?.let { put("voice", it) }
        voiceSpeed?.let { put("voiceSpeed", it) }
        put("addedAt", addedAt)
        put("lastOpenedAt", lastOpenedAt)
        put("status", status)
        put("chapter", chapter)
        put("sentence", sentence)
        put("readPct", readPct)
        put("favorite", favorite)
        customTitle?.let { put("customTitle", it) }
        series?.let { put("series", it) }
        seriesNo?.let { put("seriesNo", it) }
        seriesFeed?.let { put("seriesFeed", it) }
    }
}

/**
 * Реестр книг. Хранится в filesDir/library.json, держит кэш в памяти.
 * Все мутации — через [upsert]/[remove]; потокобезопасно через @Synchronized.
 */
object BookStore {

    /** Сколько самых свежих открывавшихся книг обязать проверять кнопке
     *  «Открыть книгу…» (см. [continueTarget]). Больше — значит на большой полке
     *  делать тысячи запросов к диску на главной нитке. */
    private const val CONTINUE_PROBE_MAX = 24

    @Volatile
    private var cache: List<BookRecord>? = null

    fun all(context: Context): List<BookRecord> {
        cache?.let { return it }
        // 18.12.2026, по жалобе тестера на долгую загрузку библиотеки: первый
        // вызов читает и разбирает весь `library.json`, и в старте окна его звали
        // из двух мест сразу (нитка показа полки и фоновая работа). Без блокировки обе
        // читали файл и обе парсили его целиком — в журнале вышло две строки
        // «реестр прочитан» по ~550 мс на пустом месте. Кэш проверяем дважды:
        // пока ждали блокировки, реестр мог уже прочитать тот, кто был раньше.
        synchronized(this) {
            cache?.let { return it }
            return load(context)
        }
    }

    private fun load(context: Context): List<BookRecord> {
        val t = android.os.SystemClock.elapsedRealtime()
        val f = file(context)
        // Осколок временного файла от попытки, у которой процессы не дождались
        // замены: сам по себе он не читается, но держит ~4 МБ в памяти телефона.
        runCatching { File(f.parentFile, TMP_NAME).delete() }
        // Разбор `library.json` — самое дорогое в холодном старте полки: на двух
        // тысячах записей это ~550 мс на эмуляторе. Числа в журнале нужны, чтобы
        // по присланному логу не путать холодный старт с медленной сборкой строк.
        val loaded = if (f.exists()) {
            runCatching {
                val arr = JSONArray(f.readText())
                (0 until arr.length()).map { BookRecord.fromJson(arr.getJSONObject(it)) }
            }.getOrElse { e ->
                // 19.12.2026. Молча отдать пустой список — это и есть жалоба
                // «пропала вся библиотека»: полка пустая, в журнале ни строки, а
                // первая же правка перезапишет испорченный файл пустотой. Поэтому
                // сначала читаем, что уцелело (при обрыве записи хвост массива —
                // обычное дело), потом откладываем файл в сторону, НЕ затирая
                // следы прошлой беды: старый огрызок может быть единственным,
                // что осталось от полки.
                val size = f.length()
                val text = runCatching { f.readText() }.getOrDefault("")
                val salvaged = runCatching {
                    val cut = text.lastIndexOf('}')
                    if (cut <= 0) emptyList() else {
                        val arr = JSONArray(text.substring(0, cut + 1) + "]")
                        (0 until arr.length()).map { i -> BookRecord.fromJson(arr.getJSONObject(i)) }
                    }
                }.getOrDefault(emptyList())
                val stashed = runCatching { stashBroken(f) }.getOrNull()
                Diag.log(
                    context, "lib",
                    // Числа идут В НАЧАЛО записи. Сообщение `JSONException`
                    // устроено как «Unterminated string at character N of [{…»:
                    // фрагмент файла съедал весь лимит строки журнала, и самого
                    // важного — сколько вернулось — в логе не оставалось.
                    "реестр не разобрался: вернуло записей ${salvaged.size}, файл " +
                        "$size байт" +
                        (if (stashed == null) ", отложить не удалось" else ", испорченное в $stashed") +
                        "; ${e.javaClass.simpleName}: " +
                        e.message?.substringBefore(" of [")?.take(70).orEmpty(),
                )
                if (salvaged.isNotEmpty()) {
                    // Восстанавливаем полку на диске сразу, а не после первой
                    // правки: иначе человек увидит пустой список и решит, что
                    // книги пропали.
                    cache = salvaged
                    writeNow(context)
                }
                // Про ноль тоже говорим: пустая полка без объяснения — это ровно
                // та же жалоба «у меня пропали все книги».
                recoveredFromBroken = salvaged.size to (stashed ?: "отложить не вышло")
                salvaged
            }
        } else {
            emptyList()
        }
        val tRead = android.os.SystemClock.elapsedRealtime()
        Diag.log(
            context, "lib",
            "реестр прочитан: записей ${loaded.size} за " +
                "${tRead - t} мс",
        )
        // 09.10.2026: чиним мусорные названия из метаданных, оставшиеся от старых
        // версий. Записи реестра живут своей жизнью: новый разбор такой мусор уже
        // не берёт, но у Сержа в title у «Звонка для родителя» лежало «(=^..^=)» и
        // полка показывала его вместо названия. Чистим при чтении, файл
        // переписываем один раз, в журнал пишем что и сколько.
        var healed = 0
        var sample: String? = null
        val list = loaded.map { r ->
            if (r.title != null && !BookRecord.usableTitle(r.title)) {
                healed++
                if (sample == null) sample = r.title
                r.copy(title = null)
            } else {
                r
            }
        }
        if (healed > 0) {
            Diag.log(
                "lib",
                "мусорных названий из метаданных убрано: $healed " +
                    "(например «${sample.orEmpty().take(40)}») — на полке будет имя файла",
            )
            save(context, list)
        }
        // 18.12.2026 (жалоба тестера «полка падает» на 5000 книгах): в журнале —
        // чем именно складывается холодное чтение реестра. Чтение файла с разбором
        // и возможная ПЕРЕЗАПИСЬ всего `library.json` (она и есть главная причина,
        // по которой «склейка дублей» на первом показе стоит секунду: чистка
        // мусорных названий трогает записи, а за ней — сохранение всей полки).
        Diag.log(
            "lib",
            "реестр подготовлен: чтение и разбор ${tRead - t} мс, правка названий " +
                "${android.os.SystemClock.elapsedRealtime() - tRead} мс (записей ${loaded.size})",
        )
        cache = list
        return list
    }

    fun byUri(context: Context, uri: String): BookRecord? =
        all(context).firstOrNull { it.uri == uri }

    /** Последние открывавшиеся книги (долгое нажатие «Продолжить»): с записью
     *  времени чтения, кроме [excludeUri] (её открывает обычный тап кнопки), по
     *  убыванию [BookRecord.lastOpenedAt], не больше [limit]. Служат быстрым
     *  доступом к другим читаемым книгам, не прячась в списке полки. */
    fun recent(context: Context, excludeUri: String?, limit: Int): List<BookRecord> =
        all(context)
            .filter { it.lastOpenedAt > 0L && it.uri != excludeUri }
            .sortedByDescending { it.lastOpenedAt }
            .take(limit)

    /** Жив ли файл книги по uri. file:// — путь существует на диске; content:// —
     *  документ доступен (query DISPLAY_NAME что-то вернул). Запись в реестре
     *  может пережить свой файл: msg3202 — удалили одну из сдвоенных копий,
     *  файл стёрся, вторая запись осталась, но книгу открыть нельзя. Кнопка
     *  «Открыть книгу…» и авто-старт должны на такую запись не вести. */
    fun openable(context: Context, uri: String): Boolean {
        val u = uri.toUri()
        return try {
            if (u.scheme == "file") {
                val p = u.path
                // 14.10.2026: без «Доступа ко всем файлам» про внешний файл
                // сказать нечего — File.exists() на разных версиях Android
                // отвечает то «нет», то «да» (журнал Сержа на Android 17: файл
                // «есть», а чтение падает). Молчание трактуем в пользу книги:
                // иначе полка предлагала бы УБРАТЬ запись живого файла — так
                // теряются место чтения, закладки и цитаты. Правду скажет
                // читалка: [MainActivity.openBook] отвечает «нет доступа» и
                // предлагает его включить.
                if (p != null && externalPath(p) && !AllFiles.granted(context)) return true
                p != null && File(p).exists()
            } else {
                // 07.11.2026 (журнал тестера, Samsung SM-S931B): спросить у
                // провайдера имя документа МАЛО. Часть проводников на такой запрос
                // отвечает пусто или отказом, хотя файл исправно отдаёт. Полка
                // тогда говорила «файла нет» про живую книгу: в журнале
                // «нажата запись без файла», а через минуту та же ссылка
                // открывалась в читалке, и fileGone (он смотрит ПОТОК)
                // пропавшей её не считал. Отсюда и жалоба «библиотека не видит
                // книгу». Поэтому пустой или упавший запрос — повод проверить сам
                // поток: книга жива, если провайдер открыл его.
                val byName = runCatching {
                    context.contentResolver.query(
                        u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                    )?.use { it.moveToFirst() }
                }.getOrNull() ?: false
                if (byName) {
                    true
                } else {
                    try {
                        context.contentResolver.openInputStream(u)?.close()
                        true
                    } catch (_: java.io.FileNotFoundException) {
                        // Честный ответ «документа нет» — как в fileGone.
                        false
                    } catch (_: SecurityException) {
                        // 07.11.2026: доступа к адресу больше нет. Файл может лежать
                        // на месте, но по этой ссылке его не открыть (жалоба Сержа:
                        // «нажимаю книгу — файла нет на месте», а книга в папке).
                        // Настоящее лечение — переписать адрес сканом (deadTwins),
                        // он ищет файл в папке книг заново и место чтения сохраняет.
                        false
                    } catch (e: Exception) {
                        // 23.11.2026: та же цепочка, что в fileGone: провайдер прячет
                        // «файла нет» внутри IllegalArgumentException. Не открываем
                        // то, чего нет; настоящую неизвестность трактуем в пользу
                        // книги, как и раньше.
                        var t: Throwable? = e
                        var chain = ""
                        while (t != null) {
                            chain += " " + t.javaClass.name + ": " + t.message
                            t = t.cause
                        }
                        !(chain.contains("FileNotFoundException") || chain.contains("Missing file"))
                    }
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    /** msg3206: книга, в которую ведёт кнопка «Открыть книгу…» (полка и каталог).
     *  Сначала [keyUri] — последняя открывавшаяся, пока её файл жив. Файл стёрли
     *  (удалили сдвоенную копию, msg3202) — самая свежая из остальных
     *  открывавшихся книг, чей файл ещё жив. Ни одной открывавшейся с живым
     *  файлом не осталось — null: кнопка остаётся видимой, но неактивной, с
     *  текстом «Нет открытых книг» (не исчезает). */
    fun continueTarget(context: Context, keyUri: String?): BookRecord? {
        keyUri?.let { u ->
            if (openable(context, u)) {
                return byUri(context, u) ?: BookRecord(
                    uri = u,
                    name = fileName(context, u),
                    addedAt = 0L,
                )
            }
        }
        // Открывавшиеся по убыванию свежести; первая с живым файлом. Проверка
        // файла у content:// — query к провайдеру, не дешёвая: firstOrNull
        // останавливается, как только нашлась живая, не гоняя по всей полке.
        //
        // 18.12.2026 (жалоба тестера «полка падает» на 5000 книгах). Это ОТСЮДА
        // попадало на главную нитку: `LibraryActivity.updateContinueButton` зовёт
        // нас из `refresh()`. Когда последней книги нет (первый запуск, книгу
        // удалили, разрешение на папку отозвали), перебор шёл ПО ВСЕЙ полке, а
        // каждая проверка — это запрос в файловую систему или IPC к чужому
        // провайдеру. На пяти тысячах записей это тысячи запросов подряд:
        // замер на эмуляторе — ~1,4 секунды, на слабом телефоне — десятки, то есть
        // «App isn't responding». Кнопка обязана отвечать за десятки
        // миллисекунд, поэтому смотрим только [CONTINUE_PROBE_MAX] самых свежих:
        // человек хочет вернуться к тому, что читал вчера, а не к книге десяти
        // лет давности, затерянной среди пяти тысяч.
        val candidates = all(context)
            .filter { it.lastOpenedAt > 0L && it.uri != keyUri }
            .sortedByDescending { it.lastOpenedAt }
            .take(CONTINUE_PROBE_MAX)
        val live = candidates.firstOrNull { openable(context, it.uri) }
        if (live == null && candidates.isNotEmpty()) {
            Diag.log(
                context, "lib",
                "живых книг не найдено среди последних ${candidates.size} открывавшихся " +
                    "(записей на полке ${all(context).size}) — дальше не ищем, это запросы к диску",
            )
        }
        return live
    }

    /** Имя файла по uri для записи без реестра (keyUri жив, записи уже нет):
     *  у content:// это DISPLAY_NAME, у file:// — последний сегмент пути. */
    private fun fileName(context: Context, uri: String): String {
        val u = uri.toUri()
        val fromResolver = if (u.scheme == "content") {
            try {
                context.contentResolver.query(
                    u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        return fromResolver ?: u.lastPathSegment ?: uri
    }

    /** Файла нет. Пропал ли он НАВЕРНЯЯ или просто «не видно»:
     *  23.11.2026 (разбор журнала Сержа, жалоба «удалил пачку файлов
     *  сторонним менеджером — записи на полке висят, скан их не убирает,
     *  приходится давить по одной»). Прежнее правило требовало, чтобы
     *  РОДИТЕЛЬСКАЯ ПАПКА файла осталась. Пачка же ложится в папку
     *  «Автор\Серия», и менеджер, убирая её целиком, стирает и папку:
     *  «папки нет» раньше считалось отключённым диском, запись оставалась
     *  навечно. Теперь вверх по пути ищем первый существующий предок:
     *  нашёлся — папки были, их удалили, запись мертва; не нашёлся вовсе —
     *  это правда отключённый том, не трогаем. Сменные карты (не
     *  «emulated») при отсутствии themselves тоже НЕ решаем: их корень —
     *  граница суждения (тома монтируются целиком, их отсутствие — не
     *  удаление книг). */
    private fun folderDeleted(path: String): Boolean {
        var d = File(path).parentFile
        while (d != null && !d.isDirectory) {
            val name = d.name
            val parent = d.parentFile
            // /storage/AAAA-1111/... без самого AAAA-1111 — карта не
            // примонтирована, не «удалена папка».
            if (parent != null && parent.name == "storage" &&
                parent.parentFile?.path == "/" && name != "emulated"
            ) return false
            d = parent ?: return false
        }
        return d?.isDirectory == true
    }

    /** Файла за записью больше нет — запись мёртвая (28.09.2026).
     *
     *  Отличаем «файла нет» от «проверить нечем»:
     *   — у file:// файла нет, но родительский каталог на месте — значит, книгу
     *     убрали или перенесли (это и есть мёртвая запись); если и каталога нет,
     *     том мог отключиться, и запись не трогаем;
     *   — у content:// верим только честному ответу провайдера «документа нет»
     *     (FileNotFoundException — так отвечает и проводник Mixplorer, проверено
     *     28.09.2026). Прочие ошибки и пустой поток считаем «не знаем»: облачная
     *     папка бывает недоступна минуту, а запись хранит место чтения. */
    fun fileGone(context: Context, uri: String): Boolean {
        val u = uri.toUri()
        return when (u.scheme) {
            "file" -> {
                val path = u.path ?: return false
                // 30.09.2026, найдено по журналу Сержа: без «Доступа ко всем файлам»
                // Android прячет от приложения чужие файлы, и File.exists() честно
                // отвечает «нет» про файл, который лежит на месте. В журнале это
                // выглядело так: «записей без файлов 27 из 47», хотя 42 из 44 путей
                // были на диске. Пока доступа нет, внешние пути НЕ считаем
                // пропавшими: иначе полка молча теряла бы записи с местом чтения,
                // закладками и цитатами (внутренние файлы приложения видны всегда —
                // их проверяем как раньше).
                if (externalPath(path) && !AllFiles.granted(context)) return false
                val f = File(path)
                if (f.exists()) false else folderDeleted(path)
            }
            "content" -> try {
                val stream = context.contentResolver.openInputStream(u)
                if (stream == null) false else {
                    stream.close()
                    false
                }
            } catch (_: java.io.FileNotFoundException) {
                true
            } catch (_: SecurityException) {
                // 07.11.2026 (жалоба Сержа: «нажимаю книгу — говорит, что файла нет,
                // предлагает убрать запись», хотя книга лежит в папке книг):
                // провайдер отказал в доступе, потому что наш грант на ЭТОТ адрес
                // кончился (книгу брали ссылкой из проводника, а такая ссылка живёт
                // до перезапуска). Файл при этом на месте, поэтому адрес надо не
                // оплакивать, а переписать: скан папки считает запись мёртвой
                // (deadTwins) и находит тот же файл заново, сохраняя место чтения.
                // «Не знаем» здесь означало бы мёртвую строку на полке навсегда.
                true
            } catch (e: Exception) {
                // 23.11.2026 (найдено на эмуляторе; жалоба Сержа «удалил файлы
                // сторонним менеджером — запись не убирается, надо по одной»):
                // проводник на СТЕРТЫЙ документ дерева отвечает НЕ
                // FileNotFoundException, а IllegalArgumentException, внутри которого
                // спрятан тот же FileNotFoundException («Missing file for
                // primary:…»). Это шло в «не знаем» — и мёртвая запись висела
                // вечно. Цепочка причин с «FileNotFoundException» / «Missing file»
                // — честная смерть файла; прочее и далее «не знаем».
                var t: Throwable? = e
                var chain = ""
                while (t != null) {
                    chain += " " + t.javaClass.name + ": " + t.message
                    t = t.cause
                }
                chain.contains("FileNotFoundException") || chain.contains("Missing file")
            }
            else -> false
        }
    }

    /** Путь лежит во внешнем хранилище — там Android прячет чужие файлы без
     *  «Доступа ко всем файлам» (см. [fileGone]). Внутренние файлы приложения
     *  (/data/user/0/…) видны всегда. Спрашивают и снаружи (MainActivity
     *  отличает «файла нет» от «файл есть, а читать нечем»). */
    // Линт советует не писать «/sdcard» словами и брать путь из
    // Environment.getExternalStorageDirectory(): здесь НИКАКОГО пути не строят —
    // это проверка уже записанного адреса книги, а на полке лежат и старые
    // записи, и чужие, и с /sdcard, и с /storage/emulated/0, и с /mnt. Подставлять
    // сюда реальный корень значило бы перестать узнавать те самые старые адреса.
    @android.annotation.SuppressLint("SdCardPath")
    fun externalPath(path: String): Boolean =
        path.startsWith("/storage/") || path.startsWith("/sdcard") || path.startsWith("/mnt/")

    /** Сколько записей полки лежит во внешнем хранилище (30.09.2026). Нужно,
     *  чтобы сказать вслух, сколько книг не видно, пока «Доступ ко всем файлам»
     *  выключен: иначе полка просто выглядит короче, и это похоже на пропажу. */
    fun externalCount(context: Context): Int = all(context).count { rec ->
        val u = rec.uri.toUri()
        u.scheme == "file" && externalPath(u.path ?: "")
    }

    @Synchronized
    fun upsert(context: Context, rec: BookRecord) {
        val current = all(context)
        val known = current.any { it.uri == rec.uri }
        val list = current.filterNot { it.uri == rec.uri }.toMutableList()
        list.add(rec)
        save(context, list)
        // 16.12.2026: книга вернулась на полку (скачали заново, добавили файлом,
        // нашли сканом) — память «он её читал и убрал» обязана уйти сама, иначе
        // докачка серии откажется предлагать то, что человек держит в руках.
        if (!known) RemovedLog.forget(context, rec.displayTitle, rec.author)
    }

    @Synchronized
    fun remove(context: Context, uri: String) {
        removeAll(context, listOf(uri))
    }

    /** Снять с полки сразу несколько адресов (06.12.2026, из правки участника):
     *  книга и её близнецы уходят ОДНИМ сохранением полки, а не по одному —
     *  иначе между снятиями файл полки успевал побывать промежуточным.
     *  Возвращает снятые записи: вызывающему нужны их адреса, чтобы убрать кэш
     *  разбора и спрятать файлы от скана. */
    @Synchronized
    fun removeAll(context: Context, uris: Collection<String>): List<BookRecord> {
        if (uris.isEmpty()) return emptyList()
        val set = uris.toHashSet()
        val current = all(context)
        val gone = current.filter { it.uri in set }
        if (gone.isEmpty()) return emptyList()
        // Книга уходит с полки — её книжные правила в словаре уходят вместе с ней
        // (28.09.2026, просьба Сержа: «чтобы это уходило вместе с книгой удаляемой»).
        gone.forEach { runCatching { Dict.forgetBook(context, it.name) } }
        save(context, current.filterNot { it.uri in set })
        return gone
    }

    /** Переписать адрес записи, оставив книгу на полке как была (30.09.2026).
     *  Так лечится умерший адрес: проводники вроде Mixplorer выдают адреса,
     *  живущие ровно столько, сколько живёт их грант на папку, а файл лежит на
     *  месте. Отдельный метод, а не remove + upsert: правила словаря за книгой
     *  забывать нельзя — книга-то никуда не ушла. */
    @Synchronized
    fun changeUri(context: Context, fromUri: String, rec: BookRecord) {
        val list = all(context)
            .filterNot { it.uri == fromUri || it.uri == rec.uri }
            .toMutableList()
        list.add(rec)
        save(context, list)
    }

    /** Склейка дублей скачанных книг (msg1333/1336). Записи с одинаковым
     *  [BookRecord.sourceUrl] — это одна и та же книга из каталога, попавшая
     *  в библиотеку дважды: раньше кнопка «Скачать» после первого открытия
     *  возвращалась (название/автор переписывались файловыми), повторное
     *  скачивание через [com.cuber.bookvoice.CatalogActivity] плодило копии
     *  «… (n)». Оставляем [betterForKeep]'шую запись, остальные убираем из
     *  реестра. Возвращает (чистый список, uri удалённых дублей — файлы на
     *  диске чистит вызывающий). */
    @Synchronized
    fun mergeSourceDuplicates(context: Context): Pair<List<BookRecord>, List<String>> {
        val list = all(context)
        val byUrl = HashMap<String, MutableList<BookRecord>>()
        list.forEach { r ->
            val u = r.sourceUrl
            if (!u.isNullOrBlank()) byUrl.getOrPut(u) { ArrayList() }.add(r)
        }
        val removed = ArrayList<String>()
        for (g in byUrl.values) {
            if (g.size < 2) continue
            var best = g[0]
            for (r in g) best = betterForKeep(best, r)
            for (r in g) if (r.uri != best.uri) removed.add(r.uri)
        }
        if (removed.isNotEmpty()) {
            val drop = removed.toSet()
            save(context, list.filterNot { it.uri in drop })
        }
        return all(context) to removed
    }

    /** Склейка записей, которые читатель не различит на слух: одно и то же
     *  название книги. msg4348: на полке «100 научных опытов…» стояла ДВУМЯ
     *  строками — с местом глава 21 (19%) и глава 0 (0%); обе звучали
     *  одинаково, и место чтения зависело от того, какую строку он откроет.
     *  Отсюда и «книга не запоминает место».
     *
     *  Сравниваем только настоящее название (из файла или заданное вручную) —
     *  записи без метаданных различаются хотя бы именем файла, их не трогаем.
     *  Файлы на диске не удаляем, убираем лишь лишнюю запись; её адрес от
     *  авто-скана прячет вызывающий. Возвращает (список, uri удалённых). */
    @Synchronized
    fun mergeSameTitleCopies(context: Context): Pair<List<BookRecord>, List<String>> {
        val list = all(context)
        val byTitle = HashMap<String, MutableList<BookRecord>>()
        list.forEach { r ->
            // Порядок как у displayTitle: своё название важнее метаданных.
            val t = r.customTitle?.takeIf { it.isNotBlank() }
                ?: r.title?.takeIf { BookRecord.usableTitle(it) }
                ?: return@forEach
            // 29.10.2026, найдено сверкой папки книг с полкой: склейка по ОДНОМУ
            // названию съедала ВТОРЫЕ ЧАСТИ учебников. У «Литературное чтение.
            // 2 класс. Часть 2» название в метаданных то же, что у части 1, и запись
            // второй части просто удалялась: файл лежит в папке, а книги на полке
            // нет. Поэтому склеиваем только НАСТОЯЩИЕ копии — те, у которых
            // совпадает и название, и имя файла без добавки « (1)», « (2)».
            byTitle.getOrPut(normTitle(t) + "\u0000" + copyBase(r.name)) { ArrayList() }
                .add(r)
        }
        val removed = ArrayList<String>()
        for (g in byTitle.values) {
            if (g.size < 2) continue
            var best = g[0]
            for (r in g) best = betterForKeep(best, r)
            for (r in g) if (r.uri != best.uri) removed.add(r.uri)
        }
        if (removed.isNotEmpty()) {
            val drop = removed.toSet()
            save(context, list.filterNot { it.uri in drop })
        }
        return all(context) to removed
    }

    /** Ключ сравнения названий: регистр и лишние пробелы не в счёт.
     *  18.12.2026 (жалоба тестера на 5000 книгах): на разборах названий стояло
     *  305 мс одной склейки. Сборка ключа идёт по КАЖДОЙ записи, поэтому лишние
     *  проходы по строке дорожи: сворачивание пробелов нужно только тогда, когда
     *  в строке действительно есть двойной пробел или табуляция. */
    private fun normTitle(s: String): String {
        var v = s.trim().lowercase(java.util.Locale.ROOT)
        if (hasExtraSpace(v)) v = v.replace(WS, " ")
        return v
    }

    /** Есть ли лишние пробелы (два подряд или не-пробельный пробел). */
    private fun hasExtraSpace(s: String): Boolean {
        var prevSpace = false
        for (c in s) {
            if (c == ' ') {
                if (prevSpace) return true
                prevSpace = true
            } else {
                prevSpace = false
                if (c == '\t' || c == '\n' || c == '\r') return true
            }
        }
        return false
    }

    /** Имя файла без добавки-копии « (1)», « (2)» перед расширением. По нему
     *  отличаем настоящую копию от ДРУГОЙ книги с тем же названием (вторые части
     *  учебников называются одинаково, а файлы у них разные). */
    private fun copyBase(name: String): String {
        val n = name.trim().lowercase(java.util.Locale.ROOT)
        // Скобки нет — копий «(n)» в этом имени быть не может, регулярку не гоняем.
        if (!n.contains('(')) return n
        return n.replace(COPY_SUFFIX, "")
    }

    // 18.12.2026 (жалоба тестера: «после обновления библиотека грузится дольше»,
    // записей около двух тысяч). Обе регулярки стояли внутри функций и
    // компилировались заново на КАЖДУЮ запись: склейка дублей вызывается при
    // каждом показе полки. Замер по жалобе — 852 мс на склейку, и почти всё это
    // была компиляция неизменных шаблонов. Правка была и в 0.9.2, просто там на
    // неё накладывались ещё и группы серий; чиним заодно.
    private val WS = Regex("\\s+")
    private val COPY_SUFFIX = Regex("\\s*\\(\\d+\\)(?=\\.[^.]+$)")

    /** Какая из двух записей-дублей одной книги ценнее для сохранения.
     *  Сначала прогресс чтения (статус, проценты, позиция — см. [dupRank]);
     *  затем избранное (msg2555): пометку «в избранном» пользователь ставил
     *  руками, дубль её потерять не должен; при равенстве — запись, связанная
     *  с каталогом ([sourceUrl] есть: каталог узнаёт книгу как скачанную, #100);
     *  дальше — открывавшуюся позже; и лишь потом — первую добавленную
     *  (исходный файл без « (n)»). */
    fun betterForKeep(a: BookRecord, b: BookRecord): BookRecord {
        val pa = dupRank(a)
        val pb = dupRank(b)
        if (pa != pb) return if (pa > pb) a else b
        if (a.favorite != b.favorite) return if (a.favorite) a else b
        // Ручное название задано руками (msg2559) — дубль его не должен терять.
        val ta = !a.customTitle.isNullOrBlank()
        val tb = !b.customTitle.isNullOrBlank()
        if (ta != tb) return if (ta) a else b
        val sa = !a.sourceUrl.isNullOrBlank()
        val sb = !b.sourceUrl.isNullOrBlank()
        if (sa != sb) return if (sa) a else b
        if (a.lastOpenedAt != b.lastOpenedAt) {
            return if (a.lastOpenedAt > b.lastOpenedAt) a else b
        }
        return if (a.addedAt <= b.addedAt) a else b
    }

    /** Насколько запись «ценнее» для сохранения из пары дублей. Выше — лучше:
     *  статус (дочитанная/читаемая ценнее новой), затем процент прочитанного,
     *  затем позиция внутри книги. */
    private fun dupRank(r: BookRecord): Long =
        r.status * 100_000_000L +
            r.readPct.coerceIn(0, 100) * 1_000_000L +
            r.chapter.coerceIn(0, 999_999) * 1_000L +
            r.sentence.coerceIn(0, 999)

    private fun save(context: Context, list: List<BookRecord>) {
        cache = list
        // Пакетный режим (см. [batch]): файл не трогается на каждую правку, а
        // дописывается один раз в конце. Без этого удаление серии из 68 книг на
        // полке в пять тысяч записей перезаписывало весь `library.json` 68 раз —
        // замер 18.12.2026: 240 мс на книгу, ~16 с главной нитки подряд.
        if (deferDepth > 0) {
            dirty = true
            return
        }
        writeNow(context)
    }

    @Volatile
    private var deferDepth = 0
    private var dirty = false

    /** Полка собрана из повреждённого реестра (число вернувшихся записей и имя
     *  отложенного огрызка). Ставится один раз при спасении в [load] и читается
     *  окном полки: человек обязан услышать, почему список стал короче, иначе
     *  следующая жалоба снова будет «у меня пропали книги» без единой зацепки
     *  (19.12.2026). */
    @Volatile
    var recoveredFromBroken: Pair<Int, String>? = null

    /** Сказать человеку о спасении полки и снять флаг (см.
     *  [recoveredFromBroken]). Зовёт ТОТ окно, которое показалось первым: при
     *  холодном старте прямо в читалку полка в этом сеансе не появляется, и если
     *  сообщение висело бы только на ней, человек про порчу не услышал бы вовсе
     *  (19.12.2026). Текст — из ресурсов, чтобы его можно было перевести. */
    fun takeRecoveryNote(context: Context): String? {
        val r = recoveredFromBroken ?: return null
        recoveredFromBroken = null
        val id = if (r.first == 0) R.string.lib_recovered_none else R.string.lib_recovered
        return runCatching {
            if (r.first == 0) context.getString(id, r.second)
            else context.getString(id, r.first, r.second)
        }.getOrNull()
    }

    /** Правки реестра пачкой: [save] внутри блока не пишет файл, а записывается
     *  ровно одна версия — та, что осталась к концу. Нужен там, где книга за
     *  книгой меняют полку циклом (удаление серии, дозаполнение названий при
     *  скане, память убранного). Вложения работают: счётчик, а не флаг.
     *  18.12.2026, жалоба тестера «полка падает» на 5000 книгах. */
    fun <T> batch(context: Context, block: () -> T): T {
        synchronized(this) { deferDepth++ }
        try {
            return block()
        } finally {
            synchronized(this) {
                deferDepth--
                if (deferDepth == 0 && dirty) {
                    dirty = false
                    writeNow(context.applicationContext)
                }
            }
        }
    }

    /** Один раз собрать JSON из кэша и положить в файл.
     *
     *  18.12.2026 (жалоба тестера «полка падает» на 5000 книгах). Сборка и запись
     *  `library.json` на пяти тысячах записей — это ~4 МБ текста: замер на
     *  эмуляторе 844 мс, на слабом телефоне секунды. Держать это на главной нитке
     *  нельзя: полка висит, система поднимает «App isn't responding». Кэш в памяти
     *  (`cache`) обновляется СРАЗУ — `save` делает это до постановки задачи, —
     *  поэтому любое чтение реестра внутри процесса видит свежие записи, а диск
     *  догоняет на своей нитке. Очередь длиной в одну задачу: если правки сыплются
     *  чаще, чем успевает диск, пишется последнее состояние, а не каждый шаг.
     *  Теряется только то, что не успело дописаться при внезапной смерти процесса,
     *  — тот же риск, что и у `apply()` в настройках; при штатном выходе окно
     *  вызывает [flush] и всё дописывается на месте. */
    private fun writeNow(context: Context) {
        val list = cache ?: return
        pending = list
        val app = context.applicationContext
        runCatching { writer.execute { drain(app) } }
            .onFailure { synchronized(writeLock) { drain(app) } }
    }

    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "lib-save").apply { isDaemon = true }
    }

    /** Самое новое ожидающее записи состояние полки: правки, пришедшие, пока диск
     *  занят, не складываются очередью — на диск уходит последнее. */
    @Volatile
    private var pending: List<BookRecord>? = null

    /** Замок на запись файла: фоновая нитка и [flush] не должны перетирать файл
     *  друг через друга. */
    private val writeLock = Any()

    private fun drain(context: Context) {
        synchronized(writeLock) {
            val list = pending ?: return
            pending = null
            val t = android.os.SystemClock.elapsedRealtime()
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            val text = arr.toString()
            // 19.12.2026: ~4 МБ пишутся на СВОЕЙ нитке, а процесс могут убить в
            // середине записи. Обрезанный `library.json` при следующем старте не
            // разбирается — человек теряет полку, и по жалобе «библиотека падает»
            // нельзя понять, было ли это падение или испорченный файл. Поэтому
            // запись идёт временным файлом с заменой: renameTo на своей файловой
            // системе атомен, файл либо прежний, либо новый. sync() до замены —
            // чтобы обрыв питания не оставил на диске пустой файл вместо целого.
            val f = file(context)
            val writeFailed = runCatching {
                val tmp = File(f.parentFile, TMP_NAME)
                java.io.FileOutputStream(tmp).use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                    runCatching { out.fd.sync() }
                }
                if (!tmp.renameTo(f)) {
                    // Замена не вышла. Хороший файл НЕ перетираем копированием:
                    // между удалением и копией процесс может умереть уже совсем
                    // без реестра. Правка остаётся в памяти и в журнале, на диске
                    // — прежний целый список.
                    tmp.delete()
                    throw java.io.IOException("renameTo не заменил файл")
                }
            }.exceptionOrNull()
            if (writeFailed != null) {
                // Отдельная строка и выход: прежний вариант писал «реестр не
                // записан» и следом «реестр сохранён», и в присланном журнале
                // легко было разобрать не ту строку (19.12.2026).
                Diag.log(
                    "lib",
                    "реестр не записан: правки остались в памяти, на диске прежний " +
                        "список; ${writeFailed.javaClass.simpleName}: " +
                        "${writeFailed.message?.take(120)}"
                )
                return
            }
            // Число нужно в журнале: на пяти тысячах записей это ~4 МБ за один раз,
            // и по нему видно, что дорогое место — именно сохранение, а не разбор.
            Diag.log(
                "lib",
                "реестр сохранён: записей ${list.size}, ${text.length} знаков за " +
                    "${android.os.SystemClock.elapsedRealtime() - t} мс"
            )
        }
    }

    /** Дописать ожидающее состояние полки на месте — для штатного выхода из окна,
     *  чтобы не полагаться на то, что фоновая нитка успеет до убийства процесса. */
    fun flush(context: Context) {
        val app = context.applicationContext
        synchronized(writeLock) { if (pending != null) drain(app) }
    }

    private fun file(context: Context): File = File(context.filesDir, "library.json")

    /** Временное имя для атомарной замены реестра (см. [drain]). */
    private const val TMP_NAME = "library.json.tmp"

    /** Имя испорченного реестра, который отложили при чтении (см. [load]). Их
     *  держим три: огрызки появляются в порядке очерёдности, и новый никогда не
     *  затирает прежний — прошлый может быть единственным, что осталось от полки
     *  (19.12.2026, проверка на эмуляторе: первая версия правки удаляла файл на
     *  3,5 МБ с 3342 уцелевшими записями и клала на его место огрызок в 200 байт). */
    private const val BAD_BASE = "library.bad"

    /** Сколько огрызков держать и каким общим весом (см. [stashBroken]). Три файла
     *  по пять мегабайт — это 15 МБ в приватной папке телефона, где и так тесно,
     *  поэтому вес ограничен явно. */
    private const val BAD_MAX_FILES = 3
    private const val BAD_MAX_BYTES = 12_000_000L

    /** Отложить неразобравшийся реестр, НЕ затирая следы прошлой беды.
     *
     *  Копируем, а не переименовываем (19.12.2026, замечание проверки): между
     *  порчей файла и спасительной записью — она теперь на своей нитке — процесс
     *  может умереть, и тогда `library.json` вообще исчез, а огрызок при старте
     *  никто не читает. Копия стоит ~5 МБ на редком пути, зато полка либо есть,
     *  либо есть откуда её достать.
     *
     *  Вытесняем при переполнении НЕ самый старый, а самый бесполезный огрызок:
     *  в прогоне первым по возрасту оказался файл на 3,5 МБ с тремя тысячами
     *  уцелевших записей, то как раз самое нужное. Возвращает имя, под которым лёг
     *  свежий, или null — если отложить не удалось (тогда испорченное остаётся на
     *  месте и будет видно при следующем разборе). */
    private fun stashBroken(f: File): String? {
        val dir = f.parentFile ?: return null
        val slots = (1..BAD_MAX_FILES).map {
            File(dir, if (it == 1) "$BAD_BASE.json" else "$BAD_BASE-$it.json")
        }
        val size = f.length()
        val target = slots.firstOrNull { !it.exists() } ?: run {
            val smallest = slots.minByOrNull { it.length() } ?: return null
            val overflow = slots.sumOf { it.length() } + size > BAD_MAX_BYTES
            if (overflow || smallest.length() <= size) smallest else null
        } ?: return null
        return if (runCatching { f.copyTo(target, overwrite = true) }.isSuccess) target.name else null
    }
}
